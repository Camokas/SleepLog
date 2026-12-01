package dev.sleeplog.sync

import dev.sleeplog.core.Changes
import dev.sleeplog.core.Goal
import dev.sleeplog.core.SyncData
import dev.sleeplog.data.SaveFile
import dev.sleeplog.data.SaveFileException
import dev.sleeplog.data.SleepRepository
import dev.sleeplog.data.SyncApply
import dev.sleeplog.data.SyncChoice
import dev.sleeplog.data.SyncMark
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import java.time.Clock
import java.time.LocalDateTime

sealed interface SyncOutcome {
    /** Both sides already held the same data. */
    data object UpToDate : SyncOutcome

    /** [local]: what changed on this phone; [uploaded]: whether the cloud file was rewritten. */
    data class Done(val local: Changes, val uploaded: Boolean) : SyncOutcome

    /** Nothing was changed anywhere: the user has to decide. [rev] pins the question to one cloud version. */
    data class NeedsConfirmation(val rev: String, val local: Changes, val cloud: Changes) : SyncOutcome
}

/** The user's answer to [SyncOutcome.NeedsConfirmation]. */
data class SyncResolution(val rev: String, val choice: SyncChoice)

/**
 * One synchronisation: read the cloud file, merge it into the log, write the result back.
 *
 * The cloud file is only ever replaced if it is still the version that was just read, so
 * two devices syncing at once cannot overwrite each other; the loser reads again.
 * Nothing is written anywhere if the cloud file cannot be understood, and nothing readable
 * is ever uploaded while encryption is switched on.
 */
class SyncEngine(
    private val repo: SleepRepository,
    private val client: DropboxClient,
    private val encryption: EncryptionStore,
    private val clock: Clock,
    private val io: CoroutineDispatcher,
    /** Cost of turning a new password into a key. */
    private val iterations: Int = SyncCrypto.ITERATIONS,
) {
    suspend fun sync(resolution: SyncResolution? = null): SyncOutcome {
        repeat(ROUNDS) {
            val mode = withContext(io) { encryption.mode }
            val seal = sealingKey(mode)
            val (local, _) = repo.syncSnapshot()
            val mark = repo.syncMark()
            // While encryption is being switched, the file has to be looked at and rewritten.
            val unchanged = !mode.changing && mark.fingerprint == local.fingerprint()
            // With nothing new on this phone it is enough to ask whether the cloud moved.
            val remote = withContext(io) { client.download(PATH, if (unchanged) mark.etag else null) }
            when (remote) {
                Download.NotModified -> {
                    repo.setSyncMark(mark.copy(at = clock.millis()))
                    return SyncOutcome.UpToDate
                }
                Download.NotFound -> {
                    if (upload(local, rev = null, seal)) {
                        settle(mode)
                        return SyncOutcome.Done(NONE, uploaded = true)
                    }
                }
                is Download.File -> {
                    if (unchanged && mark.rev == remote.rev) {
                        repo.setSyncMark(mark.copy(etag = remote.etag, at = clock.millis()))
                        return SyncOutcome.UpToDate
                    }
                    val cloud = withContext(io) { open(remote.bytes, mode) }
                    // An answer only counts for the cloud version the user was asked about.
                    val choice = resolution?.takeIf { it.rev == remote.rev }?.choice
                    val applied = when (val result = repo.applySync(cloud.data, choice)) {
                        is SyncApply.NeedsConfirmation ->
                            return SyncOutcome.NeedsConfirmation(remote.rev, result.local, result.cloud)
                        is SyncApply.Applied -> result
                    }
                    val fingerprint = applied.merged.fingerprint()
                    val sealedAsWanted = if (seal == null) cloud.salt == null else seal.salt.contentEquals(cloud.salt)
                    if (fingerprint == cloud.data.fingerprint() && sealedAsWanted) {
                        settle(mode)
                        repo.setSyncMark(SyncMark(remote.rev, remote.etag, fingerprint, clock.millis()))
                        return if (applied.local.isEmpty) SyncOutcome.UpToDate else SyncOutcome.Done(applied.local, uploaded = false)
                    }
                    if (upload(applied.merged, remote.rev, seal)) {
                        settle(mode)
                        return SyncOutcome.Done(applied.local, uploaded = true)
                    }
                }
            }
            // The cloud file changed between reading and writing: start over.
        }
        throw SyncException(SyncProblem.OTHER, "файл в облаке постоянно меняется — повтори чуть позже")
    }

    /**
     * Replaces the cloud file with this phone's data, whatever is in it: the way out when it
     * is unreadable or its password is forgotten. Dropbox keeps the previous versions of
     * the file, so even this can be undone on dropbox.com.
     */
    suspend fun overwriteCloud() {
        repeat(ROUNDS) {
            val mode = withContext(io) { encryption.mode }
            val seal = sealingKey(mode)
            val (local, _) = repo.syncSnapshot()
            val rev = when (val remote = withContext(io) { client.download(PATH, null) }) {
                is Download.File -> remote.rev
                else -> null
            }
            if (upload(local, rev, seal)) {
                settle(mode)
                return
            }
        }
        throw SyncException(SyncProblem.OTHER, "файл в облаке постоянно меняется — повтори чуть позже")
    }

    // region passwords

    /**
     * Turns encryption on, or unlocks a file that another device encrypted. If the cloud
     * file is already encrypted the password must open it; otherwise it becomes the new one.
     * The next [sync] does the actual reading and writing.
     */
    suspend fun usePassword(password: String) {
        requireLongEnough(password)
        withContext(io) {
            // The wish is recorded first: if anything below fails, nothing readable goes out.
            if (!encryption.mode.sealsUploads) {
                encryption.mode = Encryption.ENABLING
                encryption.forgetKeys()
            }
            val remote = client.download(PATH, null)
            val envelope = (remote as? Download.File)?.let { SyncCrypto.envelope(it.bytes) }
            if (envelope != null) {
                val key = SyncCrypto.derive(password, envelope.salt, envelope.iterations)
                if (SyncCrypto.decrypt(envelope, key) == null) {
                    throw SyncException(SyncProblem.NEED_PASSWORD, "пароль не подходит")
                }
                encryption.mode = Encryption.ON
                encryption.saveKeys(key)
            } else {
                val key = SyncCrypto.derive(password, SyncCrypto.newSalt(), iterations)
                encryption.mode = Encryption.ENABLING
                encryption.saveKeys(key)
            }
        }
    }

    /** The next [sync] reads with the old key and writes with the new one. */
    suspend fun changePassword(password: String) {
        requireLongEnough(password)
        withContext(io) {
            val current = encryption.key
            if (!encryption.mode.sealsUploads || current == null) throw needPassword("сначала введи текущий пароль")
            // During an unfinished change the cloud still has the older of the two.
            val inCloud = encryption.previousKey ?: current
            val key = SyncCrypto.derive(password, SyncCrypto.newSalt(), iterations)
            encryption.saveKeys(key, previous = inCloud)
            encryption.mode = Encryption.ENABLING
        }
    }

    /** The next [sync] rewrites the cloud file in readable form. */
    suspend fun removePassword() = withContext(io) {
        if (encryption.mode != Encryption.OFF) encryption.mode = Encryption.DISABLING
    }

    /** Someone left a readable file in the cloud: encrypt it again with the known key. */
    suspend fun encryptAgain() = withContext(io) { encryption.mode = Encryption.ENABLING }

    /** Forgotten password: replace the cloud file, with a new password or with none. */
    suspend fun startOver(password: String?) {
        if (password != null) requireLongEnough(password)
        withContext(io) {
            if (password == null) {
                encryption.mode = Encryption.OFF
                encryption.forgetKeys()
            } else {
                val key = SyncCrypto.derive(password, SyncCrypto.newSalt(), iterations)
                encryption.mode = Encryption.ENABLING
                encryption.saveKeys(key)
            }
        }
        overwriteCloud()
    }

    /** Signing out: the keys go, the wish to encrypt stays, so it cannot be lost by accident. */
    suspend fun forgetKeys() = withContext(io) {
        encryption.mode = if (encryption.mode.sealsUploads) Encryption.ON else Encryption.OFF
        encryption.forgetKeys()
    }

    private fun requireLongEnough(password: String) {
        if (password.length < SyncCrypto.MIN_PASSWORD) {
            throw SyncException(SyncProblem.OTHER, "пароль — минимум ${SyncCrypto.MIN_PASSWORD} символов")
        }
    }

    // endregion

    private fun needPassword(message: String) = SyncException(SyncProblem.NEED_PASSWORD, message)

    /** The key uploads must be sealed with; null means uploads are readable. */
    private suspend fun sealingKey(mode: Encryption): SyncKey? {
        if (!mode.sealsUploads) return null
        return withContext(io) { encryption.key } ?: throw needPassword("введи пароль шифрования")
    }

    /** A switch is complete once the cloud file has the wanted form. */
    private suspend fun settle(mode: Encryption) = withContext(io) {
        when (mode) {
            Encryption.ENABLING -> {
                encryption.key?.let { encryption.saveKeys(it) }
                encryption.mode = Encryption.ON
            }
            Encryption.DISABLING -> {
                encryption.mode = Encryption.OFF
                encryption.forgetKeys()
            }
            Encryption.OFF, Encryption.ON -> Unit
        }
    }

    /** False if the cloud changed meanwhile. */
    private suspend fun upload(data: SyncData, rev: String?, seal: SyncKey?): Boolean {
        val (_, settings) = repo.syncSnapshot()
        val goal: Goal? = data.goal
        val text = SaveFile.encode(
            entries = data.entries,
            settings = if (goal == null) settings else settings.copy(targetBed = goal.bed, targetWake = goal.wake),
            now = LocalDateTime.now(clock),
            deleted = data.deleted,
            goalUpdatedAt = goal?.updatedAt ?: 0L,
        )
        val result = withContext(io) {
            val plain = text.toByteArray(Charsets.UTF_8)
            client.upload(PATH, if (seal == null) plain else SyncCrypto.encrypt(plain, seal), rev)
        }
        return when (result) {
            Upload.Conflict -> false
            is Upload.Done -> {
                // The fingerprint of what was sent: anything edited since counts as new.
                repo.setSyncMark(SyncMark(result.rev, null, data.fingerprint(), clock.millis()))
                true
            }
        }
    }

    /** The contents of the cloud file and, if it was encrypted, the salt of its key. */
    private class Opened(val data: SyncData, val salt: ByteArray?)

    private fun open(bytes: ByteArray, mode: Encryption): Opened {
        val envelope = SyncCrypto.envelope(bytes)
        if (envelope == null) {
            val data = read(bytes)
            if (mode == Encryption.ON) {
                throw SyncException(
                    SyncProblem.CLOUD_PLAINTEXT,
                    "в Dropbox лежит незашифрованный файл — шифрование выключили на другом устройстве?",
                )
            }
            return Opened(data, null)
        }
        if (mode == Encryption.OFF) throw needPassword("файл в Dropbox зашифрован — введи пароль")
        val key = listOfNotNull(encryption.key, encryption.previousKey).firstOrNull { it.fits(envelope) }
            ?: throw needPassword(
                if (encryption.key == null) "введи пароль шифрования" else "пароль изменён на другом устройстве — введи новый",
            )
        val plain = SyncCrypto.decrypt(envelope, key)
            ?: throw SyncException(SyncProblem.CLOUD_UNREADABLE, "файл в Dropbox не расшифровывается: он повреждён")
        return Opened(read(plain), envelope.salt)
    }

    private fun read(bytes: ByteArray): SyncData {
        val save = try {
            SaveFile.decode(String(bytes, Charsets.UTF_8))
        } catch (e: SaveFileException) {
            throw SyncException(SyncProblem.CLOUD_UNREADABLE, "файл в Dropbox не читается: ${e.message}", e)
        }
        // Syncing a partly broken file would silently drop the broken records everywhere.
        if (save.skipped > 0) {
            throw SyncException(
                SyncProblem.CLOUD_UNREADABLE,
                "в файле в Dropbox есть повреждённые записи (${save.skipped}) — исправь файл или перезапиши его",
            )
        }
        val goal = save.settings?.let { Goal(it.targetBed, it.targetWake, save.goalUpdatedAt) }
        return SyncData(save.entries, save.deleted, goal)
    }

    companion object {
        const val PATH = "/sleeplog-sync.json"
        private const val ROUNDS = 4
        private val NONE = Changes(0, 0, 0)
    }
}

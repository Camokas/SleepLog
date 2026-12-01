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
 * Nothing is written anywhere if the cloud file cannot be understood.
 */
class SyncEngine(
    private val repo: SleepRepository,
    private val client: DropboxClient,
    private val clock: Clock,
    private val io: CoroutineDispatcher,
) {
    suspend fun sync(resolution: SyncResolution? = null): SyncOutcome {
        repeat(ROUNDS) {
            val (local, _) = repo.syncSnapshot()
            val mark = repo.syncMark()
            val unchanged = mark.fingerprint == local.fingerprint()
            // With nothing new on this phone it is enough to ask whether the cloud moved.
            val remote = withContext(io) { client.download(PATH, if (unchanged) mark.etag else null) }
            when (remote) {
                Download.NotModified -> {
                    repo.setSyncMark(mark.copy(at = clock.millis()))
                    return SyncOutcome.UpToDate
                }
                Download.NotFound -> {
                    if (upload(local, rev = null)) return SyncOutcome.Done(NONE, uploaded = true)
                }
                is Download.File -> {
                    if (unchanged && mark.rev == remote.rev) {
                        repo.setSyncMark(mark.copy(etag = remote.etag, at = clock.millis()))
                        return SyncOutcome.UpToDate
                    }
                    val cloud = read(remote.bytes)
                    // An answer only counts for the cloud version the user was asked about.
                    val choice = resolution?.takeIf { it.rev == remote.rev }?.choice
                    val applied = when (val result = repo.applySync(cloud, choice)) {
                        is SyncApply.NeedsConfirmation ->
                            return SyncOutcome.NeedsConfirmation(remote.rev, result.local, result.cloud)
                        is SyncApply.Applied -> result
                    }
                    val fingerprint = applied.merged.fingerprint()
                    if (fingerprint == cloud.fingerprint()) {
                        repo.setSyncMark(SyncMark(remote.rev, remote.etag, fingerprint, clock.millis()))
                        return if (applied.local.isEmpty) SyncOutcome.UpToDate else SyncOutcome.Done(applied.local, uploaded = false)
                    }
                    if (upload(applied.merged, remote.rev)) return SyncOutcome.Done(applied.local, uploaded = true)
                }
            }
            // The cloud file changed between reading and writing: start over.
        }
        throw SyncException(SyncProblem.OTHER, "файл в облаке постоянно меняется — повтори чуть позже")
    }

    /**
     * Replaces an unreadable cloud file with this phone's data. Dropbox keeps the previous
     * versions of the file, so even this can be undone on dropbox.com.
     */
    suspend fun overwriteCloud() {
        repeat(ROUNDS) {
            val (local, _) = repo.syncSnapshot()
            val rev = when (val remote = withContext(io) { client.download(PATH, null) }) {
                is Download.File -> remote.rev
                else -> null
            }
            if (upload(local, rev)) return
        }
        throw SyncException(SyncProblem.OTHER, "файл в облаке постоянно меняется — повтори чуть позже")
    }

    /** False if the cloud changed meanwhile. */
    private suspend fun upload(data: SyncData, rev: String?): Boolean {
        val (_, settings) = repo.syncSnapshot()
        val goal: Goal? = data.goal
        val text = SaveFile.encode(
            entries = data.entries,
            settings = if (goal == null) settings else settings.copy(targetBed = goal.bed, targetWake = goal.wake),
            now = LocalDateTime.now(clock),
            deleted = data.deleted,
            goalUpdatedAt = goal?.updatedAt ?: 0L,
        )
        val bytes = text.toByteArray(Charsets.UTF_8)
        return when (val result = withContext(io) { client.upload(PATH, bytes, rev) }) {
            Upload.Conflict -> false
            is Upload.Done -> {
                // The fingerprint of what was sent: anything edited since counts as new.
                repo.setSyncMark(SyncMark(result.rev, null, data.fingerprint(), clock.millis()))
                true
            }
        }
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

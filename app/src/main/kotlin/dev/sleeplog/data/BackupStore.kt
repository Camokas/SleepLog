package dev.sleeplog.data

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

enum class BackupKind { AUTO, SAFETY }

data class BackupInfo(
    val name: String,
    val kind: BackupKind,
    val modified: Long,
    /** Number of records, or null if the file cannot be read. */
    val count: Int?,
)

/**
 * Local snapshots in the app's private storage.
 * - `auto-<date>.json`: rewritten after every change, one per day, the last [KEEP_AUTO] days kept.
 * - `safety-<time>-<reason>.json`: made right before anything destructive.
 */
class BackupStore(private val dir: File) {

    fun writeAuto(json: String, now: LocalDateTime) {
        val target = File(dir, "auto-${now.toLocalDate()}.json")
        write(target, json)
        prune("auto-", KEEP_AUTO, target.name)
    }

    fun writeSafety(json: String, reason: String, now: LocalDateTime) {
        val target = File(dir, "safety-${STAMP.format(now)}-$reason.json")
        write(target, json)
        prune("safety-", KEEP_SAFETY, target.name)
    }

    /** Made before synchronisation overwrites or removes something; has its own limit. */
    fun writeSync(json: String, now: LocalDateTime) {
        val target = File(dir, "sync-${STAMP.format(now)}-before-sync.json")
        write(target, json)
        prune("sync-", KEEP_SYNC, target.name)
    }

    /** Newest first. */
    fun list(): List<BackupInfo> = files()
        .map { f ->
            BackupInfo(
                name = f.name,
                kind = if (f.name.startsWith("auto-")) BackupKind.AUTO else BackupKind.SAFETY,
                modified = f.lastModified(),
                count = read(f.name)?.entries?.size,
            )
        }
        .sortedByDescending { it.modified }

    fun read(name: String): ParsedSave? = try {
        val file = File(dir, name)
        if (file.parentFile != dir || !file.isFile) null else SaveFile.decode(file.readText())
    } catch (e: Exception) {
        null
    }

    /** The most recent automatic snapshot that can still be parsed. */
    fun latestAuto(): ParsedSave? = files()
        .filter { it.name.startsWith("auto-") }
        // Write time first: it stays right even if the phone's date was once set wrong.
        .sortedWith(compareByDescending<File> { it.lastModified() }.thenByDescending { it.name })
        .firstNotNullOfOrNull { read(it.name) }

    private fun files(): List<File> =
        dir.listFiles { f -> f.isFile && f.name.endsWith(".json") }?.toList().orEmpty()

    /** All-or-nothing write: a crash or power loss never leaves a half-written snapshot. */
    private fun write(target: File, text: String) {
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("cannot create $dir")
        val tmp = File(dir, target.name + ".tmp")
        FileOutputStream(tmp).use { out ->
            out.write(text.toByteArray(Charsets.UTF_8))
            out.flush()
            out.fd.sync()
        }
        Files.move(
            tmp.toPath(),
            target.toPath(),
            StandardCopyOption.ATOMIC_MOVE,
            StandardCopyOption.REPLACE_EXISTING,
        )
    }

    private fun prune(prefix: String, keep: Int, justWritten: String) {
        // Names embed the date, so sorting by name is chronological even if file times change.
        // The file written a moment ago always stays, whatever the phone's clock says.
        files().filter { it.name.startsWith(prefix) && it.name != justWritten }
            .sortedByDescending { it.name }
            .drop(keep - 1)
            .forEach { it.delete() }
    }

    companion object {
        const val KEEP_AUTO = 14
        const val KEEP_SAFETY = 10
        const val KEEP_SYNC = 5
        private val STAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS")
    }
}

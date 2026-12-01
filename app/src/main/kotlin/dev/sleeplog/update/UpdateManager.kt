package dev.sleeplog.update

import android.content.SharedPreferences
import dev.sleeplog.net.HttpRequest
import dev.sleeplog.net.HttpTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.time.Clock

data class Release(
    val version: String,
    val notes: String,
    /** Direct download of the APK, or the release page if there is none. */
    val downloadUrl: String,
    val pageUrl: String,
)

data class UpdateStatus(
    /** Check when the app is opened. */
    val auto: Boolean = true,
    val checking: Boolean = false,
    val checkedAt: Long? = null,
    /** A release newer than the installed app. */
    val available: Release? = null,
    /** The user asked not to be reminded about [available]. */
    val hidden: Boolean = false,
    /** Outcome of the last check the user started. */
    val message: String? = null,
) {
    /** The release to remind about on the main screen. */
    val notice: Release? get() = available?.takeIf { !hidden }
}

/** "v1.10.2" → [1, 10, 2]; null if it does not start with a number. */
fun versionParts(text: String): List<Int>? {
    val core = text.trim().removePrefix("v").removePrefix("V").takeWhile { it.isDigit() || it == '.' }
    val parts = core.split('.').filter { it.isNotEmpty() }.map { it.toIntOrNull() ?: return null }
    return parts.ifEmpty { null }
}

fun isNewer(candidate: String, current: String): Boolean {
    val a = versionParts(candidate) ?: return false
    val b = versionParts(current) ?: return false
    for (i in 0 until maxOf(a.size, b.size)) {
        val x = a.getOrElse(i) { 0 }
        val y = b.getOrElse(i) { 0 }
        if (x != y) return x > y
    }
    return false
}

/**
 * Asks GitHub for the latest release. Only when the app is open: at start-up at most every
 * few hours, or on request. Nothing about the user is sent, and nothing is installed:
 * the app only points to the download.
 */
class UpdateManager(
    private val transport: HttpTransport,
    private val prefs: SharedPreferences,
    private val scope: CoroutineScope,
    private val clock: Clock,
    private val io: CoroutineDispatcher,
    private val current: String,
    private val repository: String = REPOSITORY,
    private val apiBase: String = "https://api.github.com",
) {
    private val _status = MutableStateFlow(restore())
    val status: StateFlow<UpdateStatus> = _status.asStateFlow()

    fun onForeground() {
        val s = _status.value
        val last = prefs.getLong(KEY_ATTEMPT, 0L)
        val age = clock.millis() - last
        if (s.auto && (age >= INTERVAL || age < 0)) check(manual = false)
    }

    fun check(manual: Boolean = true) {
        if (_status.value.checking) return
        _status.update { it.copy(checking = true, message = null) }
        scope.launch {
            prefs.edit().putLong(KEY_ATTEMPT, clock.millis()).apply()
            try {
                val release = withContext(io) { fetch() }
                store(release)
                if (manual) prefs.edit().remove(KEY_HIDDEN).apply()
                val message = if (!manual) null else if (release != null && isNewer(release.version, current)) {
                    "доступна версия ${release.version}"
                } else "установлена последняя версия"
                _status.value = restore().copy(message = message)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A check nobody asked for fails silently; the next start tries again.
                val message = when {
                    !manual -> null
                    e is IOException -> "нет связи с GitHub"
                    else -> e.message ?: "не удалось проверить обновления"
                }
                _status.value = restore().copy(message = message)
            }
        }
    }

    fun setAuto(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO, enabled).apply()
        _status.update { it.copy(auto = enabled) }
        if (enabled) onForeground()
    }

    /** Stops reminding about this version; a newer one will be announced again. */
    fun hide() {
        val version = _status.value.available?.version ?: return
        prefs.edit().putString(KEY_HIDDEN, version).apply()
        _status.update { it.copy(hidden = true) }
    }

    private fun fetch(): Release? {
        val response = transport.execute(
            HttpRequest(
                "GET",
                "$apiBase/repos/$repository/releases/latest",
                mapOf(
                    "Accept" to "application/vnd.github+json",
                    "User-Agent" to "sleeplog-app",
                    "X-GitHub-Api-Version" to "2022-11-28",
                ),
            ),
        )
        return when (response.code) {
            200 -> parse(JSONObject(response.text))
            // No release has been published.
            404 -> null
            403, 429 -> throw IllegalStateException("GitHub ограничил запросы — попробуй через час")
            else -> throw IllegalStateException("GitHub ответил ${response.code}")
        }
    }

    private fun parse(json: JSONObject): Release? {
        if (json.optBoolean("draft") || json.optBoolean("prerelease")) return null
        val tag = json.optString("tag_name")
        if (versionParts(tag) == null) throw IllegalStateException("непонятный номер версии: $tag")
        val page = json.optString("html_url").takeIf(::isOurs) ?: "https://github.com/$repository/releases"
        var apk: String? = null
        val assets = json.optJSONArray("assets")
        if (assets != null) {
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                if (!asset.optString("name").endsWith(".apk", ignoreCase = true)) continue
                apk = asset.optString("browser_download_url").takeIf(::isOurs)
                if (apk != null) break
            }
        }
        return Release(
            version = tag.removePrefix("v").removePrefix("V"),
            notes = (if (json.isNull("body")) "" else json.optString("body")).trim().take(NOTES_LIMIT),
            downloadUrl = apk ?: page,
            pageUrl = page,
        )
    }

    /** Only links into this project's own GitHub pages are ever opened. */
    private fun isOurs(url: String): Boolean =
        url.startsWith("https://github.com/$repository/", ignoreCase = true)

    private fun store(release: Release?) {
        prefs.edit().apply {
            putLong(KEY_CHECKED, clock.millis())
            if (release == null) {
                remove(KEY_VERSION)
            } else {
                putString(KEY_VERSION, release.version)
                putString(KEY_NOTES, release.notes)
                putString(KEY_DOWNLOAD, release.downloadUrl)
                putString(KEY_PAGE, release.pageUrl)
            }
        }.apply()
    }

    /** The last answer is remembered, so the reminder also shows without a connection. */
    private fun restore(): UpdateStatus {
        val version = prefs.getString(KEY_VERSION, null)
        val download = prefs.getString(KEY_DOWNLOAD, null)
        val page = prefs.getString(KEY_PAGE, null)
        // After installing the update the stored release is no longer newer.
        val release = if (version != null && download != null && page != null && isNewer(version, current)) {
            Release(version, prefs.getString(KEY_NOTES, "").orEmpty(), download, page)
        } else null
        return UpdateStatus(
            auto = prefs.getBoolean(KEY_AUTO, true),
            checkedAt = prefs.getLong(KEY_CHECKED, 0L).takeIf { it > 0 },
            available = release,
            hidden = release != null && prefs.getString(KEY_HIDDEN, null) == release.version,
        )
    }

    companion object {
        const val REPOSITORY = "Camokas/SleepLog"
        private const val INTERVAL = 6 * 60 * 60 * 1000L
        private const val NOTES_LIMIT = 4000
        private const val KEY_AUTO = "auto"
        private const val KEY_ATTEMPT = "attemptedAt"
        private const val KEY_CHECKED = "checkedAt"
        private const val KEY_VERSION = "version"
        private const val KEY_NOTES = "notes"
        private const val KEY_DOWNLOAD = "download"
        private const val KEY_PAGE = "page"
        private const val KEY_HIDDEN = "hidden"
    }
}

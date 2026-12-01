package dev.sleeplog.sync

import dev.sleeplog.net.HttpRequest
import dev.sleeplog.net.HttpResponse
import dev.sleeplog.net.HttpTransport
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Clock
import java.util.Base64

enum class SyncProblem {
    /** No connection: nothing to do but try later. */
    OFFLINE,
    /** The access was revoked or expired: connect again. */
    REAUTH,
    /** The file in the cloud cannot be read. */
    CLOUD_UNREADABLE,
    /** The cloud file is encrypted and this phone has no matching password. */
    NEED_PASSWORD,
    /** Encryption is on here, but the cloud file is readable. */
    CLOUD_PLAINTEXT,
    OTHER,
}

class SyncException(val problem: SyncProblem, message: String, cause: Throwable? = null) :
    Exception(message, cause)

data class DropboxEndpoints(
    val authorize: String = "https://www.dropbox.com/oauth2/authorize",
    val api: String = "https://api.dropboxapi.com",
    val content: String = "https://content.dropboxapi.com",
)

/** What is kept in the [TokenVault]. */
data class DropboxAccount(
    val appKey: String,
    /** Null while the sign-in has been started but not finished. */
    val refreshToken: String? = null,
    val accessToken: String? = null,
    val expiresAt: Long = 0,
    /** PKCE secret of a sign-in in progress; survives the app being closed meanwhile. */
    val verifier: String? = null,
) {
    fun encode(): String = JSONObject()
        .put("appKey", appKey)
        .put("refresh", refreshToken)
        .put("access", accessToken)
        .put("expires", expiresAt)
        .put("verifier", verifier)
        .toString()

    companion object {
        fun decode(text: String): DropboxAccount? = try {
            val o = JSONObject(text)
            fun value(key: String) = if (o.isNull(key)) null else o.optString(key).ifEmpty { null }
            value("appKey")?.let {
                DropboxAccount(it, value("refresh"), value("access"), o.optLong("expires"), value("verifier"))
            }
        } catch (e: JSONException) {
            null
        }
    }
}

sealed interface Download {
    /** The file is still the version identified by the ETag that was sent. */
    data object NotModified : Download
    data object NotFound : Download
    class File(val rev: String, val etag: String?, val bytes: ByteArray) : Download
}

sealed interface Upload {
    data class Done(val rev: String) : Upload
    /** Someone else changed the file in the meantime: read it again. */
    data object Conflict : Upload
}

/** Dropbox "content_hash": SHA-256 of the SHA-256 of every 4 MiB block. */
fun contentHash(bytes: ByteArray): String {
    val block = 4 * 1024 * 1024
    val outer = MessageDigest.getInstance("SHA-256")
    val inner = MessageDigest.getInstance("SHA-256")
    var offset = 0
    while (offset < bytes.size) {
        inner.update(bytes, offset, minOf(block, bytes.size - offset))
        outer.update(inner.digest())
        offset += block
    }
    return outer.digest().joinToString("") { "%02x".format(it) }
}

/**
 * The few Dropbox calls the app needs, signed in with OAuth 2 + PKCE (no app secret).
 * All functions block; call them off the main thread.
 */
class DropboxClient(
    private val transport: HttpTransport,
    private val vault: TokenVault,
    private val clock: Clock,
    private val endpoints: DropboxEndpoints = DropboxEndpoints(),
    private val pause: (Long) -> Unit = { Thread.sleep(it) },
) {
    fun account(): DropboxAccount? = vault.read()?.let(DropboxAccount::decode)

    // region signing in

    /** Remembers a new PKCE secret and returns the page where the user allows access. */
    fun startSignIn(appKey: String): String {
        val key = appKey.trim()
        if (!key.matches(Regex("[A-Za-z0-9]{10,32}"))) {
            throw SyncException(SyncProblem.OTHER, "это не похоже на App key (латинские буквы и цифры)")
        }
        val random = ByteArray(64).also { SecureRandom().nextBytes(it) }
        val verifier = base64(random)
        val challenge = base64(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))
        vault.write(DropboxAccount(key, verifier = verifier).encode())
        return endpoints.authorize + "?" + form(
            "client_id" to key,
            "response_type" to "code",
            "code_challenge" to challenge,
            "code_challenge_method" to "S256",
            "token_access_type" to "offline",
        )
    }

    /** Exchanges the code shown by Dropbox for long-lived access. */
    fun finishSignIn(code: String) {
        val pending = account()
        val verifier = pending?.verifier
            ?: throw SyncException(SyncProblem.REAUTH, "вход не начат — нажми «подключить» ещё раз")
        val clean = code.trim()
        if (clean.isEmpty()) throw SyncException(SyncProblem.OTHER, "вставь код из браузера")
        val response = send(
            tokenRequest("code" to clean, "grant_type" to "authorization_code", "code_verifier" to verifier, "client_id" to pending.appKey),
        )
        if (response.code != 200) throw tokenError(response, signingIn = true)
        val json = parse(response)
        val refresh = json.optString("refresh_token")
        val access = json.optString("access_token")
        if (refresh.isEmpty() || access.isEmpty()) {
            throw SyncException(SyncProblem.OTHER, "Dropbox не выдал постоянный доступ")
        }
        val scope = json.optString("scope")
        if (scope.isNotEmpty()) {
            val granted = scope.split(' ')
            val missing = REQUIRED_SCOPES.filter { it !in granted }
            if (missing.isNotEmpty()) throw SyncException(SyncProblem.OTHER, scopeMessage(missing.joinToString(", ")))
        }
        vault.write(DropboxAccount(pending.appKey, refresh, access, expiry(json)).encode())
    }

    /** Forgets the keys. Revoking them on the server is attempted but never blocks signing out. */
    fun signOut() {
        try {
            val account = account()
            if (account?.refreshToken != null) {
                authorized { token ->
                    HttpRequest(
                        "POST",
                        endpoints.api + "/2/auth/token/revoke",
                        mapOf("Authorization" to "Bearer $token", "Content-Type" to "application/json"),
                        "null".toByteArray(),
                    )
                }
            }
        } catch (e: Exception) {
            // Offline or already revoked: removing the local keys is what matters.
        } finally {
            vault.clear()
        }
    }

    // endregion

    // region files

    fun download(path: String, etag: String?): Download {
        val response = authorized { token ->
            val headers = mutableMapOf(
                "Authorization" to "Bearer $token",
                "Dropbox-API-Arg" to JSONObject().put("path", path).toString().replace("\\/", "/"),
            )
            if (etag != null) headers["If-None-Match"] = etag
            HttpRequest("GET", endpoints.content + "/2/files/download", headers)
        }
        return when (response.code) {
            304 -> Download.NotModified
            200 -> {
                val meta = response.header("Dropbox-API-Result")?.let(::json)
                    ?: throw SyncException(SyncProblem.OTHER, "в ответе Dropbox нет сведений о файле")
                val rev = meta.optString("rev")
                if (rev.isEmpty()) throw SyncException(SyncProblem.OTHER, "в ответе Dropbox нет версии файла")
                val expected = meta.optString("content_hash")
                if (expected.isNotEmpty() && expected != contentHash(response.body)) {
                    throw SyncException(SyncProblem.OFFLINE, "файл скачался с искажениями — повтори")
                }
                Download.File(rev, response.header("etag"), response.body)
            }
            409 -> if ("not_found" in summary(response)) Download.NotFound else throw apiError(response)
            else -> throw apiError(response)
        }
    }

    /** Writes only over the version [rev]; with null only if there is no file yet. */
    fun upload(path: String, bytes: ByteArray, rev: String?): Upload {
        val mode = JSONObject().put(".tag", if (rev == null) "add" else "update")
        if (rev != null) mode.put("update", rev)
        val argument = JSONObject()
            .put("path", path)
            .put("mode", mode)
            .put("autorename", false)
            .put("mute", true)
            .put("strict_conflict", true)
            .toString()
            .replace("\\/", "/")
        val response = authorized { token ->
            HttpRequest(
                "POST",
                endpoints.content + "/2/files/upload",
                mapOf(
                    "Authorization" to "Bearer $token",
                    "Dropbox-API-Arg" to argument,
                    "Content-Type" to "application/octet-stream",
                ),
                bytes,
            )
        }
        return when {
            response.code == 200 -> {
                val meta = parse(response)
                val newRev = meta.optString("rev")
                if (newRev.isEmpty()) throw SyncException(SyncProblem.OTHER, "Dropbox не подтвердил запись")
                val stored = meta.optString("content_hash")
                if (stored.isNotEmpty() && stored != contentHash(bytes)) {
                    throw SyncException(SyncProblem.OFFLINE, "файл записался с искажениями — повтори")
                }
                Upload.Done(newRev)
            }
            response.code == 409 && "conflict" in summary(response) -> Upload.Conflict
            else -> throw apiError(response)
        }
    }

    // endregion

    // region plumbing

    /** Sends a signed request, renewing the short-lived access token when needed. */
    private fun authorized(build: (String) -> HttpRequest): HttpResponse {
        var token = accessToken(forceRefresh = false)
        var response = send(build(token))
        if (response.code == 401 && "missing_scope" !in response.text) {
            token = accessToken(forceRefresh = true)
            response = send(build(token))
        }
        return response
    }

    private fun accessToken(forceRefresh: Boolean): String {
        val account = account()
        val refresh = account?.refreshToken
            ?: throw SyncException(SyncProblem.REAUTH, "Dropbox не подключён")
        val current = account.accessToken
        // Renew a few minutes early so a token never expires in the middle of a transfer.
        if (!forceRefresh && current != null && clock.millis() < account.expiresAt - EARLY_MILLIS) return current
        val response = send(
            tokenRequest("grant_type" to "refresh_token", "refresh_token" to refresh, "client_id" to account.appKey),
        )
        if (response.code != 200) throw tokenError(response, signingIn = false)
        val json = parse(response)
        val access = json.optString("access_token")
        if (access.isEmpty()) throw SyncException(SyncProblem.OTHER, "Dropbox не выдал доступ")
        vault.write(account.copy(accessToken = access, expiresAt = expiry(json)).encode())
        return access
    }

    private fun expiry(json: JSONObject): Long = clock.millis() + json.optLong("expires_in", 3600L) * 1000

    private fun tokenRequest(vararg fields: Pair<String, String>) = HttpRequest(
        "POST",
        endpoints.api + "/oauth2/token",
        mapOf("Content-Type" to "application/x-www-form-urlencoded"),
        form(*fields).toByteArray(),
    )

    /** Retries what is worth retrying: a dropped connection, server trouble, "slow down". */
    private fun send(request: HttpRequest): HttpResponse {
        var attempt = 0
        while (true) {
            attempt++
            val response = try {
                transport.execute(request)
            } catch (e: IOException) {
                // Repeating an upload is safe: it only ever replaces the exact version it read.
                if (attempt >= ATTEMPTS) throw SyncException(SyncProblem.OFFLINE, "нет связи с Dropbox", e)
                pause(attempt * 800L)
                continue
            }
            if (response.code == 429 || response.code >= 500) {
                val wait = response.header("Retry-After")?.toLongOrNull()
                if (attempt < ATTEMPTS && (wait == null || wait <= MAX_WAIT_SECONDS)) {
                    pause(wait?.let { it * 1000 } ?: (attempt * 1200L))
                    continue
                }
                throw SyncException(
                    SyncProblem.OFFLINE,
                    if (response.code == 429) "Dropbox просит подождать — повтори позже" else "Dropbox временно недоступен (${response.code})",
                )
            }
            return response
        }
    }

    private fun tokenError(response: HttpResponse, signingIn: Boolean): SyncException {
        val error = json(response.text)?.optString("error").orEmpty()
        return when {
            error == "invalid_grant" && signingIn ->
                SyncException(SyncProblem.OTHER, "код не подошёл: он действует один раз и недолго. Открой Dropbox заново")
            error == "invalid_grant" ->
                SyncException(SyncProblem.REAUTH, "доступ к Dropbox отозван — подключи заново")
            "invalid_client" in response.text || "client_id" in response.text ->
                SyncException(SyncProblem.OTHER, "Dropbox не знает такой App key — проверь его")
            else -> SyncException(SyncProblem.OTHER, "Dropbox отказал во входе (${response.code} $error)")
        }
    }

    private fun apiError(response: HttpResponse): SyncException {
        val text = response.text
        val summary = summary(response)
        return when {
            "missing_scope" in text || "required scope" in text -> {
                val scope = json(text)?.optJSONObject("error")?.optString("required_scope").orEmpty()
                SyncException(SyncProblem.REAUTH, scopeMessage(scope.ifEmpty { REQUIRED_SCOPES.joinToString(", ") }))
            }
            response.code == 401 -> SyncException(SyncProblem.REAUTH, "Dropbox больше не принимает доступ — подключи заново")
            "insufficient_space" in summary -> SyncException(SyncProblem.OTHER, "в Dropbox кончилось место")
            else -> SyncException(
                SyncProblem.OTHER,
                "ошибка Dropbox ${response.code}: ${summary.ifEmpty { text }.take(160)}",
            )
        }
    }

    private fun summary(response: HttpResponse): String = json(response.text)?.optString("error_summary").orEmpty()

    private fun parse(response: HttpResponse): JSONObject =
        json(response.text) ?: throw SyncException(SyncProblem.OTHER, "Dropbox прислал непонятный ответ")

    private fun json(text: String): JSONObject? = try {
        JSONObject(text)
    } catch (e: JSONException) {
        null
    }

    // endregion

    companion object {
        val REQUIRED_SCOPES = listOf("files.content.read", "files.content.write")
        private const val ATTEMPTS = 3
        private const val MAX_WAIT_SECONDS = 10L
        private const val EARLY_MILLIS = 5 * 60 * 1000L

        private fun scopeMessage(scopes: String) =
            "не хватает прав: в настройках Dropbox-приложения (вкладка Permissions) включи $scopes, " +
                "нажми Submit и подключи заново"

        private fun base64(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

        private fun form(vararg fields: Pair<String, String>): String =
            fields.joinToString("&") { (k, v) -> "$k=${URLEncoder.encode(v, "UTF-8")}" }
    }
}

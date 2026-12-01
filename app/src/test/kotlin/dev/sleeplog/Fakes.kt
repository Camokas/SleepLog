package dev.sleeplog

import dev.sleeplog.net.HttpResponse
import dev.sleeplog.net.HttpTransport
import dev.sleeplog.net.UrlTransport
import dev.sleeplog.sync.DropboxEndpoints
import dev.sleeplog.sync.TokenVault
import dev.sleeplog.sync.contentHash
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Base64
import java.util.Collections
import kotlin.concurrent.thread

class MemoryVault(private var value: String? = null) : TokenVault {
    override fun read(): String? = value
    override fun write(value: String) {
        this.value = value
    }
    override fun clear() {
        value = null
    }
}

/** A clock the test moves by hand. */
class TestClock(start: String = "2026-11-29T18:00:00Z") : Clock() {
    @Volatile
    var now: Instant = Instant.parse(start)
    override fun getZone(): ZoneId = ZoneOffset.UTC
    override fun withZone(zone: ZoneId): Clock = this
    override fun instant(): Instant = now
    fun advance(seconds: Long) {
        now = now.plusSeconds(seconds)
    }
}

/** No network at all. */
val OfflineTransport = HttpTransport { throw IOException("offline") }

class FakeRequest(val method: String, val path: String, val headers: Map<String, String>, val body: ByteArray)

class FakeResponse(val code: Int, val body: ByteArray = ByteArray(0), val headers: Map<String, String> = emptyMap()) {
    constructor(code: Int, json: String) : this(code, json.toByteArray())
}

/** A tiny real HTTP server on localhost, so the app's own networking code is exercised. */
class MiniServer(private val handler: (FakeRequest) -> FakeResponse) : AutoCloseable {
    private val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    val url = "http://127.0.0.1:${socket.localPort}"

    init {
        thread(isDaemon = true) {
            while (!socket.isClosed) {
                val client = try {
                    socket.accept()
                } catch (e: IOException) {
                    break
                }
                thread(isDaemon = true) { serve(client) }
            }
        }
    }

    private fun serve(client: Socket) {
        client.use {
            val input = it.getInputStream().buffered()
            val start = line(input)?.split(' ') ?: return
            val headers = HashMap<String, String>()
            while (true) {
                val header = line(input) ?: return
                if (header.isEmpty()) break
                val colon = header.indexOf(':')
                headers[header.substring(0, colon).trim().lowercase()] = header.substring(colon + 1).trim()
            }
            val length = headers["content-length"]?.toInt() ?: 0
            val body = ByteArray(length)
            var read = 0
            while (read < length) {
                val n = input.read(body, read, length - read)
                if (n < 0) return
                read += n
            }
            val response = handler(FakeRequest(start[0], start[1], headers, body))
            val out = it.getOutputStream()
            val head = StringBuilder("HTTP/1.1 ${response.code} X\r\n")
            response.headers.forEach { (name, value) -> head.append("$name: $value\r\n") }
            head.append("Content-Length: ${response.body.size}\r\nConnection: close\r\n\r\n")
            out.write(head.toString().toByteArray())
            out.write(response.body)
            out.flush()
        }
    }

    private fun line(input: InputStream): String? {
        val out = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) return null
            if (b == '\n'.code) break
            if (b != '\r'.code) out.write(b)
        }
        return out.toString("UTF-8")
    }

    override fun close() = socket.close()
}

/** Behaves like the parts of Dropbox the app uses, following the published API shapes. */
class FakeDropbox : AutoCloseable {
    @Volatile
    var file: ByteArray? = null
    private var revision = 0
    val rev: String get() = "00000000%04x".format(revision)

    private var tokenNumber = 0
    private val accessTokens = Collections.synchronizedSet(HashSet<String>())
    @Volatile
    var refreshValid = true
    /** Set from the authorize URL, to check the PKCE exchange. */
    var challenge: String? = null
    var grantedScope = "files.content.read files.content.write"

    /** Each queued answer replaces the normal one for a single request. */
    val failures: MutableList<FakeResponse> = Collections.synchronizedList(ArrayList())
    /** Runs once, right before the next upload is processed. */
    @Volatile
    var beforeUpload: (() -> Unit)? = null
    val requests: MutableList<FakeRequest> = Collections.synchronizedList(ArrayList())

    private val server = MiniServer(::handle)
    val endpoints = DropboxEndpoints(authorize = "https://www.dropbox.com/oauth2/authorize", api = server.url, content = server.url)
    val transport: HttpTransport = UrlTransport(connectTimeoutMillis = 5_000, readTimeoutMillis = 5_000)

    fun count(path: String) = requests.count { it.path == path }

    /** What a vault holds after a successful sign-in. */
    fun signedInVault(): MemoryVault =
        MemoryVault(JSONObject().put("appKey", "testappkey12345").put("refresh", "refresh-1").toString())

    @Synchronized
    fun put(bytes: ByteArray) {
        file = bytes
        revision++
    }

    fun expireAccessTokens() = accessTokens.clear()

    @Synchronized
    private fun handle(request: FakeRequest): FakeResponse {
        requests.add(request)
        if (failures.isNotEmpty()) return failures.removeAt(0)
        return when (request.path) {
            "/oauth2/token" -> token(request)
            "/2/files/download" -> signed(request) { download(request) }
            "/2/files/upload" -> signed(request) { upload(request) }
            "/2/auth/token/revoke" -> signed(request) {
                refreshValid = false
                FakeResponse(200, "null")
            }
            else -> FakeResponse(404, "{}")
        }
    }

    private fun token(request: FakeRequest): FakeResponse {
        if (request.headers["content-type"] != "application/x-www-form-urlencoded") return FakeResponse(400, "bad type")
        val form = String(request.body).split('&').associate {
            val (k, v) = it.split('=', limit = 2)
            k to URLDecoder.decode(v, "UTF-8")
        }
        val denied = FakeResponse(400, """{"error":"invalid_grant","error_description":"no"}""")
        if (form["client_secret"] != null) return denied
        val answer = JSONObject().put("token_type", "bearer").put("expires_in", 14400)
        when (form["grant_type"]) {
            "authorization_code" -> {
                val digest = MessageDigest.getInstance("SHA-256").digest(form["code_verifier"].orEmpty().toByteArray())
                val sent = Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
                if (form["code"] != "good-code" || sent != challenge) return denied
                refreshValid = true
                answer.put("refresh_token", "refresh-1").put("scope", grantedScope)
            }
            "refresh_token" -> if (!refreshValid || form["refresh_token"] != "refresh-1") return denied
            else -> return denied
        }
        val access = "access-${++tokenNumber}"
        accessTokens.add(access)
        return FakeResponse(200, answer.put("access_token", access).toString())
    }

    private fun signed(request: FakeRequest, block: () -> FakeResponse): FakeResponse {
        val token = request.headers["authorization"]?.removePrefix("Bearer ")
        return if (token in accessTokens) block() else {
            FakeResponse(401, """{"error_summary":"expired_access_token/..","error":{".tag":"expired_access_token"}}""")
        }
    }

    private fun notFound() = FakeResponse(409, """{"error_summary":"path/not_found/..","error":{".tag":"path","path":{".tag":"not_found"}}}""")

    private fun conflict() = FakeResponse(409, """{"error_summary":"path/conflict/file/..","error":{".tag":"path","reason":{".tag":"conflict"}}}""")

    private fun download(request: FakeRequest): FakeResponse {
        if (request.method != "GET") return FakeResponse(400, "use GET")
        val argument = JSONObject(request.headers.getValue("dropbox-api-arg"))
        require(argument.getString("path") == "/sleeplog-sync.json")
        val bytes = file ?: return notFound()
        val etag = "W/\"$rev\""
        if (request.headers["if-none-match"] == etag) return FakeResponse(304)
        val meta = JSONObject().put("rev", rev).put("size", bytes.size).put("content_hash", contentHash(bytes))
        return FakeResponse(200, bytes, mapOf("Dropbox-API-Result" to meta.toString(), "ETag" to etag))
    }

    private fun upload(request: FakeRequest): FakeResponse {
        beforeUpload?.let {
            beforeUpload = null
            it()
        }
        if (request.headers["content-type"] != "application/octet-stream") return FakeResponse(400, "Bad HTTP Content-Type header")
        val argument = JSONObject(request.headers.getValue("dropbox-api-arg"))
        require(argument.getString("path") == "/sleeplog-sync.json")
        require(!argument.getBoolean("autorename") && argument.getBoolean("strict_conflict"))
        val mode = argument.getJSONObject("mode")
        val allowed = when (mode.getString(".tag")) {
            "add" -> file == null
            "update" -> file != null && mode.getString("update") == rev
            else -> false
        }
        if (!allowed) return conflict()
        put(request.body)
        return FakeResponse(200, JSONObject().put("rev", rev).put("content_hash", contentHash(request.body)).toString())
    }

    override fun close() = server.close()
}

/** Canned answers for a single address, e.g. the GitHub releases API. */
class CannedTransport(@Volatile var code: Int = 200, @Volatile var body: String = "{}") : HttpTransport {
    @Volatile
    var offline = false
    @Volatile
    var calls = 0
    override fun execute(request: dev.sleeplog.net.HttpRequest): HttpResponse {
        calls++
        if (offline) throw IOException("offline")
        return HttpResponse(code, emptyMap(), body.toByteArray())
    }
}

fun releaseJson(tag: String, apk: String = "https://github.com/Camokas/SleepLog/releases/download/$tag/sleeplog.apk"): String =
    JSONObject()
        .put("tag_name", tag)
        .put("html_url", "https://github.com/Camokas/SleepLog/releases/tag/$tag")
        .put("body", "## What is new\n\n- **Sync** with Dropbox\n- Update checks")
        .put("draft", false)
        .put("prerelease", false)
        .put("assets", org.json.JSONArray().put(JSONObject().put("name", "sleeplog.apk").put("browser_download_url", apk)))
        .toString()

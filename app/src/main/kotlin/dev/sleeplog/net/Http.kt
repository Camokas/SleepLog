package dev.sleeplog.net

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

class HttpRequest(
    val method: String,
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val body: ByteArray? = null,
)

class HttpResponse(
    val code: Int,
    /** Header names are lower case. */
    val headers: Map<String, String>,
    val body: ByteArray,
) {
    val text: String get() = String(body, Charsets.UTF_8)
    fun header(name: String): String? = headers[name.lowercase()]
}

/** The one door to the network, so tests can stand in a fake server. */
fun interface HttpTransport {
    /** Returns any HTTP answer, including errors; throws [IOException] if there is none. */
    @Throws(IOException::class)
    fun execute(request: HttpRequest): HttpResponse
}

/** Plain HttpURLConnection: no third-party library, no connections kept in the background. */
class UrlTransport(
    private val connectTimeoutMillis: Int = 15_000,
    private val readTimeoutMillis: Int = 30_000,
    private val maxBytes: Int = 25 * 1024 * 1024,
) : HttpTransport {
    override fun execute(request: HttpRequest): HttpResponse {
        val connection = URL(request.url).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = request.method
            connection.connectTimeout = connectTimeoutMillis
            connection.readTimeout = readTimeoutMillis
            connection.useCaches = false
            // A redirect must never carry an access token to another address.
            connection.instanceFollowRedirects = request.headers.keys.none { it.equals("Authorization", true) }
            request.headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
            request.body?.let { body ->
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(body.size)
                connection.outputStream.use { it.write(body) }
            }
            val code = connection.responseCode
            if (code < 0) throw IOException("пустой ответ сервера")
            val headers = HashMap<String, String>()
            for ((name, values) in connection.headerFields) {
                if (name != null) headers[name.lowercase()] = values.joinToString(",")
            }
            val stream = if (code >= 400) connection.errorStream else connection.inputStream
            val body = if (code == 304 || stream == null) ByteArray(0) else stream.use(::readLimited)
            val declared = headers["content-length"]?.toLongOrNull()
            // A connection that drops mid-way must not pass for a complete answer.
            if (code == 200 && declared != null && headers["content-encoding"] == null && body.size.toLong() < declared) {
                throw IOException("ответ получен не полностью")
            }
            return HttpResponse(code, headers, body)
        } finally {
            connection.disconnect()
        }
    }

    private fun readLimited(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(32 * 1024)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            out.write(buffer, 0, n)
            if (out.size() > maxBytes) throw IOException("слишком большой ответ сервера")
        }
        return out.toByteArray()
    }
}

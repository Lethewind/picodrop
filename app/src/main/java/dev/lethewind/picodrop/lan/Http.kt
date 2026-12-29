package dev.lethewind.picodrop.lan

import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
import java.io.DataInputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.URLEncoder
import java.nio.charset.CharacterCodingException

internal const val BINARY = "application/octet-stream"
private const val MAX_CHUNK = 4_194_304L
private const val MAX_HEADERS = 16 * 1024
// Allow escaped JSON for a full 64 KiB message.
private const val MAX_JSON = 6 * 65_536L + 1024

internal class HttpError(val status: Int, val reason: String, val offset: Long?) : Exception()

internal fun fail(status: Int, reason: String, offset: Long? = null): Nothing =
    throw HttpError(status, reason, offset)

internal fun JSONObject.string(key: String) = opt(key) as? String ?: fail(400, "Expected string")

internal fun String.byteCount(): Long {
    if (isEmpty() || any { it !in '0'..'9' }) fail(400, "Invalid byte count")
    return toLongOrNull() ?: fail(400, "Invalid byte count")
}

internal fun InputStream.copyExactly(output: OutputStream, length: Long, progress: (Long) -> Unit) {
    val buffer = ByteArray(64 * 1024)
    var copied = 0L
    while (copied < length) {
        val count = read(buffer, 0, minOf(length - copied, buffer.size.toLong()).toInt())
        if (count < 0) throw EOFException()
        output.write(buffer, 0, count)
        copied += count
        progress(copied)
    }
}

// The protocol uses flat objects. Bound JSONTokener's recursion independently of the byte limit.
private class MetadataParser(source: String) : JSONTokener(source) {
    private var depth = 0

    override fun nextValue(): Any {
        if (depth >= 2) fail(400, "Nested metadata")
        depth++
        val value = super.nextValue()
        depth--
        return value
    }
}

internal class Request(
    val method: String,
    val target: String,
    val authorization: String?,
    val length: Long,
    val body: InputStream,
    val expectContinue: Boolean
) {
    fun json(): JSONObject {
        val bytes = ByteArray(length.toInt())
        DataInputStream(body).readFully(bytes)
        try {
            val parser = MetadataParser(bytes.decodeToString(throwOnInvalidSequence = true))
            val value = parser.nextValue()
            if (value is JSONObject && parser.nextClean() == '\u0000') return value
        } catch (_: JSONException) {
            fail(400, "Invalid JSON")
        } catch (_: CharacterCodingException) {
            fail(400, "Invalid UTF-8")
        }
        fail(400, "Expected JSON object")
    }
}

internal fun readRequest(input: InputStream): Request {
    val lines = readHeaders(input)
    val parts = lines.first().split(' ', limit = 3)
    if (parts.size != 3 || !parts[1].startsWith('/') || parts[2] !in listOf("HTTP/1.1", "HTTP/1.0")) {
        fail(400, "Invalid request line")
    }
    val (method, target) = parts
    val headers = mutableMapOf<String, String>()
    for (line in lines.drop(1)) {
        val colon = line.indexOf(':')
        if (colon <= 0) fail(400, "Invalid header")
        val name = line.substring(0, colon).lowercase()
        if (name.any { it !in 'a'..'z' && it !in '0'..'9' && it != '-' }) fail(400, "Invalid header")
        if (headers.put(name, line.substring(colon + 1).trim()) != null) fail(400, "Duplicate header")
    }
    if ("transfer-encoding" in headers) fail(400, "Unsupported transfer encoding")
    val origin = headers["origin"]
    if (origin != null && !origin.equals("http://${headers["host"].orEmpty()}", ignoreCase = true)) {
        fail(403, "Same origin required")
    }
    val limit = when (method) {
        "GET" -> 0L
        "DELETE" -> if (target.startsWith("/v1/uploads/")) 2L else 0L
        "POST" -> MAX_JSON
        "PUT" -> MAX_CHUNK
        else -> fail(405, "Method not allowed")
    }
    val length = headers["content-length"]?.byteCount()
        ?: if (method == "GET") 0L else fail(411, "Content-Length required")
    if (length > limit) fail(413, "Body too large")
    val expect = headers["expect"]
    if (expect != null && !expect.equals("100-continue", ignoreCase = true)) {
        fail(417, "Unsupported expectation")
    }
    return Request(method, target, headers["authorization"], length, input, expect != null)
}

private fun readHeaders(input: InputStream): List<String> {
    val block = StringBuilder()
    while (block.length < MAX_HEADERS) {
        val next = input.read()
        if (next == -1) throw EOFException()
        val char = next.toChar()
        if (char < ' ' && char != '\t' && char != '\r' && char != '\n') fail(400, "Invalid header")
        block.append(char)
        if (char == '\n' && block.endsWith("\r\n\r\n")) {
            val lines = block.substring(0, block.length - 4).split("\r\n", limit = 66)
            if (lines.size > 65) fail(431, "Too many headers")
            if (lines.any { '\r' in it || '\n' in it }) fail(400, "Invalid header")
            return lines
        }
    }
    fail(431, "Headers too large")
}

internal class Response(private val output: OutputStream, private val onWrite: () -> Unit = {}) {
    private var started = false

    fun sendContinue() {
        output.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray())
    }

    fun error(status: Int, reason: String, offset: Long? = null) {
        if (!started) json(JSONObject().put("error", reason).put("offset", offset), status)
    }

    fun json(value: JSONObject, status: Int = 200) {
        val bytes = value.toString().toByteArray()
        headers(status, "application/json; charset=utf-8", bytes.size.toLong())
        output.write(bytes)
    }

    /** A [download] name marks the body as an attachment, so no browser renders it on this origin. */
    fun stream(
        source: InputStream, type: String, length: Long, download: String? = null, progress: (Long) -> Unit
    ) {
        // Percent-encoding leaves nothing in the name that could end the header or form a path.
        val name = download?.let { URLEncoder.encode(it, "UTF-8").replace("+", "%20").replace("*", "%2A") }
        headers(200, type, length, name?.let { "Content-Disposition: attachment; filename*=UTF-8''$it\r\n" }.orEmpty())
        source.copyExactly(output, length) {
            onWrite()
            progress(it)
        }
    }

    private fun headers(status: Int, type: String, length: Long, extra: String = "") {
        started = true
        val reason = if (status == 200) "OK" else "Error"
        val block = "HTTP/1.1 $status $reason\r\n" +
            "Content-Type: $type\r\nContent-Length: $length\r\n$extra" +
            "Cache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\n" +
            "Referrer-Policy: no-referrer\r\nX-Frame-Options: DENY\r\nConnection: close\r\n\r\n"
        output.write(block.toByteArray())
    }
}

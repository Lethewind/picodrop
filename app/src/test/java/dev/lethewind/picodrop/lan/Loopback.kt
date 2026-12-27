package dev.lethewind.picodrop.lan

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import java.net.InetAddress
import java.net.Socket

internal class Reply(val status: Int, val headers: Map<String, String>, val body: ByteArray) {
    fun json(expected: Int = 200): JSONObject {
        assertEquals(expected, status)
        assertTrue(headers.getValue("content-type").startsWith("application/json"))
        val result = JSONObject(body.decodeToString())
        if (expected != 200) assertTrue(result.getString("error").isNotBlank())
        return result
    }
}

/** Use the wire directly to test truncated requests and framing that HTTP clients normalize. */
internal class Loopback(val port: Int) {
    fun connect() = Socket(InetAddress.getLoopbackAddress(), port).apply { soTimeout = 10_000 }

    fun post(path: String, data: JSONObject, token: String? = null) =
        send("POST", path, token, data.toString().toByteArray())

    fun send(
        method: String,
        path: String,
        token: String? = null,
        body: ByteArray = byteArrayOf(),
        length: String? = body.size.toString(),
        extra: String = ""
    ): Reply = connect().use { socket ->
        val headers = buildString {
            append("$method $path HTTP/1.1\r\nHost: localhost\r\n")
            if (token != null) append("Authorization: Bearer $token\r\n")
            if (length != null) append("Content-Length: $length\r\n")
            if (method == "POST") append("Content-Type: application/json\r\n")
            if (method == "PUT") append("Content-Type: application/octet-stream\r\n")
            append(extra)
            append("\r\n")
        }
        socket.getOutputStream().apply {
            write(headers.toByteArray())
            write(body)
        }
        socket.shutdownOutput()
        readReply(socket)
    }

    fun readReply(socket: Socket): Reply {
        val bytes = socket.getInputStream().readBytes()
        val boundary = bytes.toString(Charsets.ISO_8859_1).indexOf("\r\n\r\n")
        assertTrue("Missing HTTP response", boundary > 0)
        val lines = bytes.decodeToString(0, boundary).split("\r\n")
        val status = lines.first().split(' ')[1].toInt()
        val headers = lines.drop(1).associate {
            it.substringBefore(':').lowercase() to it.substringAfter(':').trim()
        }
        val body = bytes.copyOfRange(boundary + 4, bytes.size)
        assertEquals(body.size.toLong(), headers.getValue("content-length").toLong())
        assertEquals("close", headers["connection"])
        assertFalse(headers.keys.any { it.startsWith("access-control-") || it == "set-cookie" })
        return Reply(status, headers, body)
    }
}

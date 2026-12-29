package dev.lethewind.picodrop.lan

import android.annotation.SuppressLint
import dev.lethewind.picodrop.DropQueue
import dev.lethewind.picodrop.Lane
import dev.lethewind.picodrop.Transfer
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID

internal class Uploads(
    private val directory: File,
    private val queue: DropQueue,
    private val now: () -> Long,
    private val onProgress: (String, Transfer?) -> Unit
) {
    private class Upload(
        val owner: String,
        val name: String,
        val mime: String,
        val size: Long,
        val file: File,
        var touched: Long
    ) {
        val id = UUID.randomUUID().toString()
        var offset = 0L
        var activeBody: InputStream? = null
        @Volatile var cancelled = false

        fun checkActive() {
            if (cancelled) fail(401, "Upload cancelled")
        }

        fun cancel() {
            cancelled = true
            try {
                activeBody?.close()
            } catch (_: IOException) {
                // The worker also checks cancellation before handing the file to the queue.
            }
        }
    }

    private val pending = mutableMapOf<String, Upload>()

    fun prepare() {
        check(directory.isDirectory || directory.mkdirs())
        for (file in checkNotNull(directory.listFiles())) {
            if (file.isFile) check(file.delete())
        }
    }

    @Synchronized
    fun create(owner: String, metadata: JSONObject): JSONObject {
        val name = metadata.string("name")
        if (name.isBlank() || name == "." || name == ".." || name.toByteArray().size > 255 ||
            name.any { it.isISOControl() || it in "/\\:" }) {
            fail(400, "Invalid file name")
        }
        val value = metadata.opt("size")
        if (value !is Int && value !is Long) fail(400, "Invalid file size")
        val size = (value as Number).toLong()
        if (size < 0) fail(400, "Invalid file size")
        val mime = if (metadata.isNull("mime")) BINARY else metadata.string("mime").ifBlank { BINARY }
        if (mime.length > 255 || mime.any { it.isISOControl() }) fail(400, "Invalid media type")
        if (pending.size >= 4) fail(429, "Too many uploads")
        // Refuse up front: a batch should not send whole files that have no slot to land in.
        if (queue.remaining() <= pending.size) fail(507, "Tray full")
        val reserved = pending.values.sumOf { it.size - it.offset }
        // Budget temporary uploads against free space while keeping other apps' caches intact.
        @SuppressLint("UsableSpace")
        val available = directory.usableSpace - reserved - 8 * 1024 * 1024
        if (size > available) fail(507, "Insufficient space")
        val file = File.createTempFile("upload-", ".part", directory)
        val upload = Upload(owner, name, mime, size, file, now())
        pending[upload.id] = upload
        progress(upload, 0)
        return JSONObject().put("id", upload.id).put("offset", 0)
    }

    // Claim just one upload. Socket reads, hashing and the queue handoff run outside the monitor.
    fun handle(owner: String, request: Request): JSONObject {
        val resource = request.target.removePrefix("/v1/uploads/")
        val id = resource.takeWhile { it != '?' && it != '/' }
        val suffix = resource.substring(id.length)
        val upload = synchronized(this) {
            val current = pending[id]
            if (current == null || current.owner != owner || current.cancelled) fail(404, "Upload missing")
            if (current.activeBody != null) fail(409, "Upload busy", current.offset)
            current.activeBody = request.body
            current
        }
        try {
            return when {
                request.method == "GET" && suffix.isEmpty() -> JSONObject().put("offset", upload.offset)
                request.method == "PUT" -> {
                    if (!suffix.startsWith("?offset=")) fail(400, "Offset required")
                    append(upload, request, suffix.removePrefix("?offset=").byteCount())
                }
                request.method == "POST" && suffix == "/complete" ->
                    complete(upload, request.json().string("sha256"))
                request.method == "DELETE" && suffix.isEmpty() -> {
                    // Browser fetch uses {} to force a Content-Length, the CLI uses zero bytes.
                    if (request.length != 0L && (request.length != 2L ||
                        request.body.read() != '{'.code || request.body.read() != '}'.code)) {
                        fail(400, "Expected empty object")
                    }
                    discard(upload)
                    JSONObject().put("ok", true)
                }
                else -> fail(404, "Unknown path")
            }
        } finally {
            synchronized(this) {
                upload.activeBody = null
                upload.touched = now()
            }
            if (upload.cancelled) discard(upload)
        }
    }

    private fun append(upload: Upload, request: Request, offset: Long): JSONObject {
        if (offset != upload.offset) fail(409, "Offset mismatch", upload.offset)
        if (request.length == 0L || request.length > upload.size - offset) fail(400, "Invalid chunk size")
        try {
            check(upload.file.length() == offset)
            FileOutputStream(upload.file, true).use { output ->
                request.body.copyExactly(output, request.length) { written ->
                    upload.checkActive()
                    progress(upload, offset + written)
                }
            }
            synchronized(this) { upload.offset += request.length }
            return JSONObject().put("offset", upload.offset)
        } catch (error: Exception) {
            discard(upload)
            throw error
        }
    }

    private fun complete(upload: Upload, expected: String): JSONObject {
        if (upload.offset != upload.size) fail(409, "Incomplete upload", upload.offset)
        var moved = false
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            upload.file.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    upload.checkActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
            val actual = digest.digest().toHexString()
            if (upload.file.length() != upload.size || expected != actual) fail(422, "Digest mismatch")
            upload.checkActive()
            val item = queue.receiveFile(upload.file, upload.name, upload.mime, actual)
            moved = true
            return JSONObject().put("id", item.id).put("sha256", actual)
        } finally {
            discard(upload, moved)
        }
    }

    @Synchronized
    fun expire(time: Long, active: (String) -> Boolean) {
        for (upload in pending.values.toList()) {
            if (upload.activeBody == null) {
                if (!active(upload.owner) || time - upload.touched >= 15 * 60_000) discard(upload)
            } else if (!active(upload.owner)) {
                upload.cancel()
            }
        }
    }

    private fun discard(upload: Upload, moved: Boolean = false) {
        synchronized(this) {
            if (pending.remove(upload.id) == null) return
        }
        if (!moved) upload.file.delete()
        onProgress(upload.id, null)
    }

    private fun progress(upload: Upload, bytes: Long) {
        onProgress(upload.id, Transfer(upload.id, upload.name, bytes, upload.size, Lane.INBOX))
    }
}

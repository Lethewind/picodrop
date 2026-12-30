package dev.lethewind.picodrop.lan

import android.annotation.SuppressLint
import dev.lethewind.picodrop.DropItem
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
    private val onProgress: (String, Transfer?) -> Unit,
    /** The owner, the tray entry and whether that entry was already there. */
    private val onReceived: (String, DropItem, Boolean) -> Unit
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
        /** The queue is taking the file over, so it is too late to call the upload off. */
        var publishing = false
        /** The status a stopped worker answers with: 401 once access is gone, 410 after an abort. */
        @Volatile private var stopped = 0
        val cancelled get() = stopped != 0

        fun checkActive() {
            if (cancelled) fail(stopped, "Upload cancelled")
        }

        fun cancel(status: Int = 401) {
            if (!cancelled) stopped = status
            try {
                activeBody?.close()
            } catch (_: IOException) {
                // The worker also checks cancellation before handing the file to the queue.
            }
        }
    }

    private val pending = mutableMapOf<String, Upload>()
    // Looking for a twin and publishing are one step, so equal uploads cannot both land.
    private val publication = Any()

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
        // An upload whose sender went quiet can be resumed, but not at the expense of a live one.
        val time = now()
        val quiet = pending.values.filter { it.activeBody == null && time - it.touched >= QUIET }
            .sortedBy { it.touched }
        // Refuse up front: a batch should not send whole files that have no slot to land in.
        val excess = pending.size + 1 - queue.remaining()
        if (excess > quiet.size) fail(507, "Tray full")
        if (pending.size - 3 > quiet.size) fail(429, "Too many uploads")
        quiet.take(maxOf(excess, pending.size - 3, 0)).forEach { discard(it) }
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
        val abort = request.method == "DELETE" && suffix.isEmpty()
        // Browser fetch uses {} to force a Content-Length, the CLI uses zero bytes.
        if (abort && request.length != 0L && (request.length != 2L ||
            request.body.read() != '{'.code || request.body.read() != '}'.code)) {
            fail(400, "Expected empty object")
        }
        val upload = synchronized(this) {
            val current = pending[id]
            if (current == null || current.owner != owner || current.cancelled) fail(404, "Upload missing")
            if (abort && !current.publishing) {
                // A chunk may still be arriving on a dead connection. Its worker must not hold the slot.
                current.cancel(410)
                discard(current)
                return JSONObject().put("ok", true)
            }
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
                else -> fail(404, "Unknown path")
            }
        } finally {
            synchronized(this) {
                upload.activeBody = null
                upload.touched = now()
            }
            if (upload.cancelled) {
                discard(upload)
                // An abort can delete the file just before this worker opens it again.
                upload.file.delete()
            }
        }
    }

    /** The client never learned this id, so nobody could resume or abort it. */
    @Synchronized
    fun abandon(id: String) {
        pending[id]?.takeIf { it.activeBody == null }?.let { discard(it) }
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
            synchronized(this) {
                upload.checkActive()
                upload.offset += request.length
            }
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
            var known: DropItem? = null
            val item = synchronized(publication) {
                // Empty files are all alike, so only their names tell them apart.
                known = if (upload.size > 0) queue.findFile(upload.size, actual) else null
                known ?: run {
                    if (queue.remaining() <= 0) fail(507, "Tray full")
                    synchronized(this) {
                        upload.checkActive()
                        upload.publishing = true
                    }
                    queue.receiveFile(upload.file, upload.name, upload.mime, actual).also { moved = true }
                }
            }
            // A published file has arrived, whatever happens to the access afterwards.
            if (known != null) upload.checkActive()
            onReceived(upload.owner, item, known != null)
            val reply = JSONObject().put("id", item.id).put("sha256", actual)
            return if (known == null) reply else reply.put("duplicate", true).put("name", item.name)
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

    /** The file goes first, so a freed slot never comes with leftover bytes. */
    @Synchronized
    private fun discard(upload: Upload, moved: Boolean = false) {
        if (upload.id !in pending) return
        if (!moved) upload.file.delete()
        pending.remove(upload.id)
        onProgress(upload.id, null)
    }

    /** Reported under the monitor, so a late byte count cannot bring a finished row back. */
    @Synchronized
    private fun progress(upload: Upload, bytes: Long) {
        if (upload.id !in pending) return
        onProgress(upload.id, Transfer(upload.id, upload.name, bytes, upload.size, Lane.INBOX))
    }

    private companion object { const val QUIET = 60_000L }
}

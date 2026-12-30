package dev.lethewind.picodrop

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID

/** The document grant only has to live for this bounded-buffer copy. */
internal class LocalImport(
    private val resolver: ContentResolver,
    private val directory: File,
    private val queue: QueueStore,
    private val progress: (String, Transfer?) -> Unit
) {
    fun restore() {
        check(directory.isDirectory || directory.mkdirs())
        directory.listFiles()?.forEach { it.delete() }
    }

    /** Returns the entry that already waits with this content, or null when a new one was added. */
    fun send(uri: Uri): DropItem? {
        require(uri.scheme == ContentResolver.SCHEME_CONTENT)
        val columns = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val info = resolver.query(uri, columns, null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
            val name = if (nameIndex < 0) null else cursor.getString(nameIndex)
            val size = if (sizeIndex < 0 || cursor.isNull(sizeIndex)) -1 else cursor.getLong(sizeIndex)
            name to size
        }
        val name = info?.first?.substringAfterLast('/')?.substringAfterLast('\\')
            ?.takeIf { it.isNotBlank() } ?: "本地文件"
        val size = info?.second ?: -1L
        val mime = resolver.getType(uri) ?: "application/octet-stream"
        val id = UUID.randomUUID().toString()
        val file = File.createTempFile("send", ".partial", directory)
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            var written = 0L
            var lastUpdate = 0L
            val total = size.coerceAtLeast(0L)
            progress(id, Transfer(id, name, 0, total, Lane.OUTBOX))
            val source = resolver.openInputStream(uri) ?: throw IOException("Cannot open document")
            source.use { input ->
                file.outputStream().buffered().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                        digest.update(buffer, 0, count)
                        written += count
                        if (written - lastUpdate >= 1024 * 1024) {
                            progress(id, Transfer(id, name, written, total, Lane.OUTBOX))
                            lastUpdate = written
                        }
                    }
                }
            }
            if (size >= 0 && size != written) throw IOException("Incomplete document")
            val sha256 = digest.digest().toHexString()
            // Something the computer already fetched may well be wanted a second time.
            val waiting = if (written > 0) queue.findFile(written, sha256, Lane.OUTBOX)?.takeUnless { it.done } else null
            if (waiting == null) queue.addFile(file, name, mime, sha256, Lane.OUTBOX)
            return waiting
        } finally {
            file.delete()
            progress(id, null)
        }
    }
}

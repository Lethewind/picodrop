package dev.lethewind.picodrop

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.UUID

internal const val QUEUE_CAPACITY = 256

/**
 * A single store serializes mutations for the process. Blob names are generated locally.
 * Sending a file back adds a second reference to the same immutable bytes.
 */
internal class QueueStore(
    context: Context,
    private val onChange: (List<DropItem>) -> Unit
) : SQLiteOpenHelper(context, "tray.db", null, 2), DropQueue {
    private val directory = File(context.filesDir, "items")

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE drops (
                id TEXT PRIMARY KEY, kind TEXT NOT NULL, name TEXT NOT NULL,
                body TEXT, size INTEGER NOT NULL, mime TEXT NOT NULL, sha TEXT,
                lane TEXT NOT NULL, pinned INTEGER NOT NULL DEFAULT 0,
                created INTEGER NOT NULL, blob TEXT,
                done INTEGER NOT NULL DEFAULT 0
            )"""
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        check(oldVersion == 1 && newVersion == 2) { "Unsupported queue version" }
        db.execSQL("ALTER TABLE drops ADD COLUMN done INTEGER NOT NULL DEFAULT 0")
    }

    // A process can stop between a file rename and a database commit, or after a delete.
    @Synchronized
    fun restore() {
        check(directory.isDirectory || directory.mkdirs())
        collectUnusedFiles()
        publish()
    }

    private fun collectUnusedFiles() {
        val live = readableDatabase.rawQuery("SELECT DISTINCT blob FROM drops WHERE blob IS NOT NULL", null)
            .use { cursor -> buildSet { while (cursor.moveToNext()) add(cursor.getString(0)) } }
        directory.listFiles()?.filterNot { it.name in live }?.forEach { it.delete() }
    }

    private fun query(where: String? = null, args: Array<String>? = null): List<DropItem> {
        return readableDatabase.query(
            "drops", null, where, args, null, null, "pinned DESC, created DESC, rowid DESC"
        ).use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.item()) }
        }
    }

    private fun Cursor.item(): DropItem {
        fun string(column: String): String? = getString(getColumnIndexOrThrow(column))
        fun long(column: String) = getLong(getColumnIndexOrThrow(column))
        return DropItem(
            id = string("id")!!, kind = Kind.valueOf(string("kind")!!), name = string("name")!!,
            text = string("body"), size = long("size"), mime = string("mime")!!,
            sha256 = string("sha"), lane = Lane.valueOf(string("lane")!!),
            pinned = long("pinned") != 0L, createdAt = long("created"),
            done = long("done") != 0L, missing = string("blob")?.let { !File(directory, it).isFile } ?: false
        )
    }

    private fun publish() = onChange(query())

    private fun blobName(id: String): String? =
        readableDatabase.rawQuery("SELECT blob FROM drops WHERE id=?", arrayOf(id)).use {
            if (it.moveToFirst()) it.getString(0) else null
        }

    @Synchronized
    override fun remaining(): Int = QUEUE_CAPACITY -
        readableDatabase.compileStatement("SELECT count(*) FROM drops").use { it.simpleQueryForLong() }.toInt()

    @Synchronized
    override fun find(id: String): DropItem? = query("id=?", arrayOf(id)).singleOrNull()

    @Synchronized
    override fun findFile(size: Long, sha256: String?): DropItem? = findFile(size, sha256, Lane.INBOX)

    /** Entries whose bytes are lost do not count: the content has to be sent again. */
    @Synchronized
    fun findFile(size: Long, sha256: String?, lane: Lane): DropItem? = (
        if (sha256 == null) query("lane=? AND size=? AND sha IS NOT NULL", arrayOf(lane.name, "$size"))
        else query("lane=? AND size=? AND sha=?", arrayOf(lane.name, "$size", sha256))
    ).firstOrNull { !it.missing }

    private fun insert(item: DropItem, blob: String? = null) {
        if (remaining() <= 0) throw IOException("Queue full")
        val values = ContentValues().apply {
            put("id", item.id)
            put("kind", item.kind.name)
            put("name", item.name)
            put("body", item.text)
            put("size", item.size)
            put("mime", item.mime)
            put("sha", item.sha256)
            put("lane", item.lane.name)
            put("created", item.createdAt)
            put("blob", blob)
        }
        writableDatabase.insertOrThrow("drops", null, values)
    }

    @Synchronized
    override fun receiveText(kind: Kind, text: String) = addMessage(kind, text, Lane.INBOX)

    @Synchronized
    fun sendText(text: String) =
        addMessage(if (webLink(text)) Kind.URL else Kind.TEXT, text, Lane.OUTBOX)

    private fun addMessage(kind: Kind, text: String, lane: Lane): DropItem {
        val item = message(kind, text, lane)
        insert(item)
        publish()
        return item
    }

    override fun receiveFile(file: File, name: String, mime: String, sha256: String) =
        addFile(file, name, mime, sha256, Lane.INBOX)

    @Synchronized
    fun addFile(file: File, name: String, mime: String, sha256: String, lane: Lane): DropItem {
        require(file.isFile)
        val item = fileItem(name, mime, file.length(), sha256, lane)
        val extension = name.substringAfterLast('.', "").takeIf { it.matches(Regex("[a-zA-Z0-9]{1,12}")) }
        val target = File(directory, item.id + (extension?.let { ".$it" } ?: ""))
        if (!file.renameTo(target)) throw IOException("Cannot move incoming file")
        try {
            insert(item, target.name)
        } catch (failure: Exception) {
            if (!target.renameTo(file)) target.delete()
            throw failure
        }
        publish()
        return item
    }

    @Synchronized
    fun sendBack(id: String): DropItem {
        val source = query("id=? AND lane=?", arrayOf(id, Lane.INBOX.name)).singleOrNull()
            ?: throw IOException("Missing inbox item")
        if (source.missing) throw IOException("Missing file")
        val item = source.copy(
            id = UUID.randomUUID().toString(), lane = Lane.OUTBOX,
            pinned = false, createdAt = System.currentTimeMillis(), done = false
        )
        insert(item, blobName(id))
        if (!setDone(id)) publish()
        return item
    }

    /** Publishes and returns true only when the entry changes. */
    private fun setDone(id: String): Boolean {
        val values = ContentValues().apply { put("done", 1) }
        if (writableDatabase.update("drops", values, "id=? AND done=0", arrayOf(id)) == 0) return false
        publish()
        return true
    }

    @Synchronized
    fun markDone(id: String) {
        setDone(id)
    }

    override fun delivered(id: String) = markDone(id)

    /** Pinned entries and anything still waiting to be used or fetched stay. */
    @Synchronized
    fun clearFinished(lane: Lane) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (item in query("lane=? AND pinned=0", arrayOf(lane.name))) {
                if (item.finished) db.delete("drops", "id=?", arrayOf(item.id))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        collectUnusedFiles()
        publish()
    }

    @Synchronized
    fun pin(id: String) {
        writableDatabase.execSQL("UPDATE drops SET pinned=1-pinned WHERE id=?", arrayOf(id))
        publish()
    }

    @Synchronized
    fun clear() {
        writableDatabase.delete("drops", "pinned=0", null)
        collectUnusedFiles()
        publish()
    }

    @Synchronized
    fun fileFor(id: String): File? = blobName(id)?.let { File(directory, it) }?.takeIf { it.isFile }

    @Synchronized
    override fun outbox() = query("lane=?", arrayOf(Lane.OUTBOX.name))

    @Synchronized
    override fun openOutbox(id: String): InputStream? {
        val allowed = readableDatabase.rawQuery(
            "SELECT blob FROM drops WHERE id=? AND lane=?", arrayOf(id, Lane.OUTBOX.name)
        ).use { if (it.moveToFirst()) it.getString(0) else null } ?: return null
        return File(directory, allowed).takeIf { it.isFile }?.inputStream()
    }

    @Synchronized
    override fun acknowledge(id: String): Boolean {
        val removed = writableDatabase.delete("drops", "id=? AND lane=?", arrayOf(id, Lane.OUTBOX.name))
        if (removed == 0) return false
        collectUnusedFiles()
        publish()
        return true
    }
}

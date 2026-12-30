package dev.lethewind.picodrop

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.Executors
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class QueueStoreTest {
    private val app = RuntimeEnvironment.getApplication()
    private var items = emptyList<DropItem>()
    private lateinit var store: QueueStore
    private val bytes = "封面".toByteArray()
    private val digest = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()

    @Before
    fun load() {
        store = QueueStore(app) { items = it }
        store.restore()
    }

    @After fun close() = store.close()

    private fun receive(name: String): DropItem {
        val file = File.createTempFile("test", ".part", app.cacheDir)
        file.writeBytes(bytes)
        return store.receiveFile(file, name, "application/octet-stream", digest)
    }

    @Test fun mapsFileTypesAndProtectsPrivateDirectory() {
        val expected = mapOf(
            "books.CBZ" to Kind.CBZ, "notes.pdf" to Kind.PDF, "街景.mp4" to Kind.VIDEO,
            "movie.WEBM" to Kind.VIDEO, "capture.png" to Kind.IMAGE, "安装.apk" to Kind.APK,
            "archive.bin" to Kind.FILE
        )
        expected.forEach { (name, kind) -> assertEquals(kind, receive(name).kind) }
        assertThrows(IllegalArgumentException::class.java) { receive("../bad.pdf") }
        assertThrows(IllegalArgumentException::class.java) { receive("a\\bad.pdf") }
        assertEquals(expected.size, items.size)
        assertTrue(store.outbox().isEmpty())
    }

    @Test fun readingFormatsUseTheFinalExtensionAndPreserveTheZipQueueKind() {
        val pdf = receive("论文.PdF")
        val cbz = receive("vol.2.CBZ")
        val zip = receive("图集.ZiP")
        assertEquals("application/pdf", pdf.mime)
        assertEquals("application/vnd.comicbook+zip", cbz.mime)
        assertEquals("application/zip", zip.mime)
        assertEquals(Kind.FILE, zip.kind)
        assertEquals(ReadingFormat.PDF, pdf.readingFormat)
        assertEquals(ReadingFormat.CBZ, cbz.readingFormat)
        assertEquals(ReadingFormat.ZIP, zip.readingFormat)
        assertNull(receive("other.zip.bin").readingFormat)
        assertNull(store.receiveText(Kind.TEXT, "图集.zip").readingFormat)
        assertNull(receive("BV1aB2c3D4e5.txt").biliVideo)
    }

    @Test fun restartPreservesPinsAndRecoversUnreferencedFiles() {
        val saved = receive("册.cbz")
        store.pin(saved.id)
        store.receiveText(Kind.URL, "https://example.test/page")
        val dangling = File(app.filesDir, "items/unpublished").apply { writeBytes(bytes) }
        store.close()
        load()
        assertEquals(saved.copy(pinned = true), items.first())
        assertFalse(dangling.exists())
        store.clear()
        assertEquals(saved.copy(pinned = true), items.single())
        assertArrayEquals(bytes, store.fileFor(saved.id)!!.readBytes())
    }

    @Test fun sharesBytesAndOnlyAcknowledgesReturnedItems() {
        val source = receive("original.pdf")
        assertNull(store.openOutbox(source.id))
        assertFalse(store.acknowledge(source.id))
        val returned = store.sendBack(source.id)
        val shared = store.fileFor(returned.id)!!
        assertEquals(store.fileFor(source.id), shared)
        assertEquals(returned, store.outbox().single())
        assertArrayEquals(bytes, store.openOutbox(returned.id)!!.use { it.readBytes() })
        assertTrue(store.acknowledge(returned.id))
        assertFalse(store.acknowledge(returned.id))
        assertTrue(shared.isFile)
        store.clear()
        assertFalse(shared.exists())
    }

    @Test fun clearingAnInboxCopyKeepsPinnedReturnAlive() {
        val source = receive("keep.mov")
        val returned = store.sendBack(source.id)
        store.pin(returned.id)
        store.clear()
        assertNull(store.fileFor(source.id))
        assertArrayEquals(bytes, store.openOutbox(returned.id)!!.use { it.readBytes() })
        assertTrue(store.acknowledge(returned.id))
        assertTrue(items.isEmpty())
    }

    @Test fun validatesUtf8AndLimitsUrlSchemes() {
        assertThrows(IllegalArgumentException::class.java) { store.receiveText(Kind.URL, "file:///private") }
        assertThrows(IllegalArgumentException::class.java) { store.receiveText(Kind.URL, "https:///missing") }
        assertThrows(IllegalArgumentException::class.java) { store.sendText("甲".repeat(22000)) }
        assertThrows(IllegalArgumentException::class.java) { store.sendText("  ") }
        assertEquals(Kind.URL, store.sendText("https://example.test/阅读").kind)
        assertEquals(65536L, store.sendText("a".repeat(65536)).size)
        assertEquals(Kind.TEXT, store.sendText("一段笔记").kind)
    }

    @Test fun concurrentChangesPublishTheCompleteQueue() {
        val pool = Executors.newFixedThreadPool(4)
        try {
            val tasks = (1..24).map { i -> pool.submit<DropItem> { store.receiveText(Kind.TEXT, "note $i") } }
            assertEquals(tasks.map { it.get() }.toSet(), items.toSet())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun documentStreamBecomesADurableReturnAndReleasesProgress() {
        val uri = Uri.parse("content://example.test/screenshot")
        val events = mutableListOf<Transfer?>()
        val importer = LocalImport(app.contentResolver, File(app.filesDir, "imports"), store) { _, p ->
            events += p
        }
        importer.restore()
        shadowOf(app.contentResolver).registerInputStreamSupplier(uri) { bytes.inputStream() }
        importer.send(uri)
        val item = store.outbox().single()
        assertEquals(digest, item.sha256)
        assertEquals(bytes.size.toLong(), item.size)
        assertArrayEquals(bytes, store.openOutbox(item.id)!!.use { it.readBytes() })
        assertNotNull(events.first())
        assertNull(events.last())
        assertThrows(IllegalArgumentException::class.java) { importer.send(Uri.parse("file:///private")) }
    }

    @Test fun cleanupRemovesOnlyFinishedItemsOfOneLane() {
        val opened = receive("opened.pdf")
        val fresh = receive("fresh.pdf")
        val pinned = receive("pinned.pdf")
        val lost = receive("lost.pdf")
        val source = receive("source.pdf")
        val returned = store.sendBack(source.id)
        val waiting = store.sendText("还没取走")
        store.markDone(opened.id)
        store.markDone(pinned.id)
        store.pin(pinned.id)
        assertTrue(store.fileFor(lost.id)!!.delete())
        store.clearFinished(Lane.INBOX)
        // Sending back finishes the inbox copy, while the bytes live on in the outbox.
        assertEquals(setOf(fresh.id, pinned.id, returned.id, waiting.id), items.map { it.id }.toSet())
        assertArrayEquals(bytes, store.openOutbox(returned.id)!!.use { it.readBytes() })
        store.clearFinished(Lane.OUTBOX)
        assertEquals(2, store.outbox().size)
        store.delivered(returned.id)
        assertTrue(store.outbox().single { it.id == returned.id }.done)
        store.clearFinished(Lane.OUTBOX)
        assertEquals(waiting.id, store.outbox().single().id)
        store.close()
        load()
        assertTrue(items.single { it.id == pinned.id }.done)
    }

    @Test fun lostFilesAreFlaggedAndCannotBeSentBack() {
        val lost = receive("lost.pdf")
        val returned = store.sendBack(lost.id)
        assertTrue(store.fileFor(lost.id)!!.delete())
        store.restore()
        assertTrue(items.all { it.missing && it.finished })
        assertNull(store.openOutbox(returned.id))
        assertThrows(IOException::class.java) { store.sendBack(lost.id) }
    }

    @Test fun findsEqualContentOnlyWhileItsBytesExist() {
        val item = receive("a.pdf")
        val size = bytes.size.toLong()
        assertEquals(item, store.findFile(size, digest))
        assertEquals(item, store.findFile(size))
        assertNull(store.findFile(size, "0".repeat(64)))
        assertNull(store.findFile(size + 1, digest))
        assertNull(store.findFile(size, digest, Lane.OUTBOX))
        assertTrue(store.fileFor(item.id)!!.delete())
        assertNull(store.findFile(size, digest))
        assertTrue(store.find(item.id)!!.missing)
        assertNull(store.find("gone"))
    }

    @Test fun aWaitingReturnIsNotQueuedTwiceUntilItWasFetched() {
        val uri = Uri.parse("content://example.test/same")
        val importer = LocalImport(app.contentResolver, File(app.filesDir, "imports"), store) { _, _ -> }
        importer.restore()
        shadowOf(app.contentResolver).registerInputStreamSupplier(uri) { bytes.inputStream() }
        assertNull(importer.send(uri))
        val first = store.outbox().single()
        assertEquals(first, importer.send(uri))
        assertEquals(1, items.size)
        assertTrue(File(app.filesDir, "imports").listFiles()!!.isEmpty())
        store.delivered(first.id)
        assertNull(importer.send(uri))
        assertEquals(2, items.size)
    }

    @Test fun capacityIsReportedAndEnforced() {
        assertEquals(256, store.remaining())
        repeat(256) { store.receiveText(Kind.TEXT, "$it") }
        assertEquals(0, store.remaining())
        assertThrows(IOException::class.java) { store.receiveText(Kind.TEXT, "one more") }
    }

    @Test fun upgradesATrayFromTheFirstReleaseInPlace() {
        store.close()
        val path = app.getDatabasePath("tray.db")
        SQLiteDatabase.deleteDatabase(path)
        SQLiteDatabase.openOrCreateDatabase(path, null).use { db ->
            db.execSQL("""CREATE TABLE drops (
                id TEXT PRIMARY KEY, kind TEXT NOT NULL, name TEXT NOT NULL,
                body TEXT, size INTEGER NOT NULL, mime TEXT NOT NULL, sha TEXT,
                lane TEXT NOT NULL, pinned INTEGER NOT NULL DEFAULT 0,
                created INTEGER NOT NULL, blob TEXT)""")
            db.execSQL("INSERT INTO drops VALUES ('old','TEXT','文本','旧笔记',9,'text/plain',NULL,'INBOX',1,5,NULL)")
            db.version = 1
        }
        load()
        val old = items.single()
        assertEquals("旧笔记", old.text)
        assertTrue(old.pinned)
        assertFalse(old.done)
        store.markDone("old")
        assertTrue(items.single().done)
    }
}

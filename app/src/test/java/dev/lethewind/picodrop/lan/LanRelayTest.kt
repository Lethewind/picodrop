package dev.lethewind.picodrop.lan

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.res.AssetManager
import dev.lethewind.picodrop.DropItem
import dev.lethewind.picodrop.DropQueue
import dev.lethewind.picodrop.Kind
import dev.lethewind.picodrop.Lane
import dev.lethewind.picodrop.Pairing
import dev.lethewind.picodrop.Transfer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class LanRelayTest {
    private val time = AtomicLong(System.currentTimeMillis())
    private val events = CopyOnWriteArrayList<Pair<String, Transfer?>>()
    private val repeats = CopyOnWriteArrayList<String>()
    private val chunkStarted = CountDownLatch(1)
    private val transferCleared = CountDownLatch(1)
    @Volatile private var pairing = Pairing()
    private lateinit var context: Application
    private lateinit var queue: FakeQueue
    private lateinit var relay: LanRelay
    private lateinit var client: Loopback
    private val staging get() = File(context.filesDir, "staging")

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        queue = FakeQueue(context.filesDir)
        start()
    }

    private fun start() {
        relay = LanRelay(context, queue, { pairing = it }, ::progress, time::get, { repeats.add(it.id) })
        client = Loopback(relay.start(InetAddress.getLoopbackAddress(), 0))
        assertTrue(client.port > 0)
    }

    private fun progress(id: String, value: Transfer?) {
        events.add(id to value)
        if (value == null) transferCleared.countDown()
        if (value != null && value.bytes > 0) chunkStarted.countDown()
    }

    @After
    fun tearDown() {
        relay.close()
        assertTrue(staging.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun servesOnlyTheThreeAssetsAndPublicInfo() {
        relay.close()
        val fixtures = mapOf(
            "index.html" to "<main>传送</main>",
            "app.js" to "window.ready = true",
            "style.css" to "body { color: blue }",
            "private.txt" to "private"
        )
        val archive = File.createTempFile("web", ".apk")
        try {
            ZipOutputStream(archive.outputStream()).use { zip ->
                for ((name, content) in fixtures) {
                    zip.putNextEntry(ZipEntry("assets/$name"))
                    zip.write(content.toByteArray())
                    zip.closeEntry()
                }
            }
            val manager = AssetManager::class.java.getDeclaredConstructor().newInstance()
            val add = AssetManager::class.java.getMethod("addAssetPath", String::class.java)
            assertTrue((add.invoke(manager, archive.path) as Int) != 0)
            val webContext = object : ContextWrapper(context) {
                override fun getAssets() = manager
            }
            relay = LanRelay(webContext, queue, { pairing = it }) { _, _ -> }
            client = Loopback(relay.start(InetAddress.getLoopbackAddress(), 0))
            val types = mapOf("/" to "text/html", "/app.js" to "application/javascript", "/style.css" to "text/css")
            for ((path, type) in types) {
                val result = client.send("GET", path, length = null)
                assertEquals(200, result.status)
                assertTrue(result.headers.getValue("content-type").startsWith(type))
                val file = if (path == "/") "index.html" else path.drop(1)
                assertArrayEquals(fixtures.getValue(file).toByteArray(), result.body)
            }
            client.send("GET", "/private.txt").json(404)
            client.send("GET", "/../app.js").json(404)
            val info = client.send("GET", "/v1/info").json()
            assertEquals("headset", info.getString("mode"))
            assertEquals(1, info.length())
        } finally {
            archive.delete()
        }
    }

    @Test
    fun codeIsSingleUseEvenWithConcurrentRequestsAndIsNeverEchoed() {
        assertTrue(pairing.autoExpire)
        assertEquals(time.get() + 300_000, pairing.expiresAt)
        val code = pairing.code
        assertTrue(code.matches(Regex("[0-9]{6}")))
        val pool = Executors.newFixedThreadPool(2)
        val gate = CountDownLatch(1)
        try {
            val replies = List(2) {
                pool.submit<Reply> {
                    gate.await()
                    attempt(code)
                }
            }
            gate.countDown()
            val results = replies.map { it.get(10, TimeUnit.SECONDS) }
            assertEquals(listOf(200, 401), results.map { it.status }.sorted())
            assertTrue(pairing.code.isEmpty())
            assertEquals(0L, pairing.expiresAt)
            assertEquals(1, pairing.pairedCount)
            val token = results.single { it.status == 200 }.json().getString("token")
            assertTrue(token.length >= 32)
            assertFalse(results.single { it.status == 401 }.body.decodeToString().contains(code))
            client.send("GET", "/v1/outbox").json(401)
            val invalid = client.send("GET", "/v1/outbox", token + "x")
            invalid.json(401)
            assertFalse(invalid.body.decodeToString().contains(token))
            client.send("GET", "/v1/outbox", token).json()
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun expiresAndRotatesCodesAndThrottlesGuesses() {
        val old = pairing.code
        relay.newCode()
        assertTrue(pairing.code != old)
        attempt(old).json(401)
        attempt("１２３４５６").json(401)
        repeat(3) { attempt("x").json(401) }
        attempt(pairing.code).json(429)
        time.addAndGet(60_000)
        attempt(pairing.code).json()
        relay.newCode()
        val expired = pairing.code
        time.addAndGet(300_000)
        attempt(expired).json(401)
        assertTrue(pairing.code.isEmpty())
        relay.newCode()
        attempt(pairing.code).json()
    }

    @Test
    fun onlyTokenDigestsPersistAndExpiryIsPerIssuedToken() {
        val first = attempt(pairing.code).json()
        val token = first.getString("token")
        assertEquals(time.get() + 86_400_000, first.getLong("expiresAt"))
        val upload = create(token, 2)
        relay.autoExpire(false)
        relay.newCode()
        val permanent = attempt(pairing.code).json()
        assertEquals(0L, permanent.getLong("expiresAt"))
        val other = permanent.getString("token")
        val stored = context.getSharedPreferences("lan_pairing", Context.MODE_PRIVATE)
        assertEquals(setOf(sha(token.toByteArray()), sha(other.toByteArray()), "auto_expire"), stored.all.keys)
        assertTrue(stored.all.values.all { it is Boolean || it is Long })
        time.addAndGet(86_400_000)
        client.send("GET", "/v1/outbox", token).json(401)
        assertCleared(upload)
        assertEquals(1, pairing.pairedCount)
        relay.close()
        start()
        assertFalse(pairing.autoExpire)
        assertEquals(1, pairing.pairedCount)
        time.addAndGet(10L * 86_400_000)
        client.send("GET", "/v1/outbox", other).json()
        val pending = create(other, 8)
        relay.revokeAll()
        assertCleared(pending)
        assertEquals(0, pairing.pairedCount)
        client.send("GET", "/v1/outbox", other).json(401)
        relay.close()
        start()
        client.send("GET", "/v1/outbox", other).json(401)
    }

    @Test
    fun validatesUtf8MessagesAndAbsoluteWebUrlsBeforeDelivery() {
        val token = pair()
        val text = "界".repeat(21_845) + "!"
        val url = "https://example.org/路径?q=1"
        fun send(kind: String, value: String): Reply {
            val data = JSONObject().put("kind", kind).put("text", value)
            return client.post("/v1/messages", data, token)
        }
        assertEquals("text-1", send("text", text).json().getString("id"))
        send("url", url).json()
        send("text", text + "!").json(400)
        send("text", " \n\t").json(400)
        send("file", text).json(400)
        for (invalid in listOf("file:///a", "https:abc", "/relative", "http://", "https://a b", "http://a:65536/")) {
            send("url", invalid).json(400)
        }
        assertEquals(listOf(Kind.TEXT to text, Kind.URL to url), queue.texts.toList())
    }

    @Test
    fun checksFramingJsonAndMethodBeforeQueueWrites() {
        val token = pair()
        val path = "/v1/messages"
        client.send("POST", path, length = null).json(411)
        client.send("DELETE", "/v1/outbox/a", token, length = null).json(411)
        client.send("POST", path, token, length = "-1").json(400)
        client.send("POST", path, token, length = "9223372036854775808").json(400)
        client.send("POST", path, token, extra = "content-LENGTH: 0\r\n").json(400)
        client.send("POST", path, token, extra = "Transfer-Encoding: chunked\r\n").json(400)
        client.send("POST", path, token, length = "99999999").json(413)
        client.send("POST", path, token, "{}".toByteArray(), "9").json(400)
        client.send("POST", path, token, byteArrayOf(0xFF.toByte())).json(400)
        client.send("POST", path, token, """{"kind":"text","text":"ok"}{}""".toByteArray()).json(400)
        client.send("POST", path, token, """{"kind":"text","text":12}""".toByteArray()).json(400)
        val nested = """{"kind":"text","text":"ok","extra":{"key":"value"}}"""
        client.send("POST", path, token, nested.toByteArray()).json(400)
        client.send("GET", "/v1/info", length = "1").json(413)
        client.send("OPTIONS", path, length = null).json(405)
        val many = (0..64).joinToString("") { "X-$it: a\r\n" }
        client.send("GET", "/v1/info", extra = many).json(431)
        assertTrue(queue.texts.isEmpty())
    }

    @Test
    fun browserCancellationAcceptsAnEmptyObjectOnlyFromTheSameOrigin() {
        val token = pair()
        val id = create(token, 3)
        val path = "/v1/uploads/$id"
        val body = "{}".toByteArray()
        val origin = "Origin: http://localhost\r\nContent-Type: application/json\r\n"
        client.send("DELETE", path, token, body, extra = "Origin: http://elsewhere.test\r\n").json(403)
        client.send("DELETE", path, token, "[]".toByteArray(), extra = origin).json(400)
        client.send("DELETE", path, token, "123".toByteArray(), extra = origin).json(413)
        client.send("GET", path, token).json()
        client.send("DELETE", path, token, body, extra = origin).json()
        assertCleared(id)
        client.send("GET", path, token).json(404)
    }

    @Test
    fun multiChunkResumeChecksOwnershipOffsetSizeAndOnDiskDigest() {
        val token = pair()
        relay.newCode()
        val other = pair()
        val content = ByteArray(4_194_305) { it.toByte() }
        val id = create(token, content.size, "测试.pdf", "application/pdf")
        val path = "/v1/uploads/$id"
        client.send("GET", path, other).json(404)
        client.send("DELETE", path, other).json(404)
        put(other, id, 0, byteArrayOf(1)).json(404)
        complete(other, id, content).json(404)
        client.send("PUT", "$path?offset=0", token, length = "4194305").json(413)
        val pastEnd = client.send("PUT", "$path?offset=4294967296", token, byteArrayOf(1))
        assertEquals(0L, pastEnd.json(409).getLong("offset"))
        client.send("PUT", "$path?offset=-1", token, byteArrayOf(1)).json(400)
        put(token, id, 0, byteArrayOf()).json(400)
        val first = content.copyOfRange(0, 4_194_304)
        assertEquals(4_194_304L, put(token, id, 0, first).json().getLong("offset"))
        assertEquals(4_194_304L, staging.listFiles()!!.single().length())
        assertEquals(4_194_304L, client.send("GET", path, token).json().getLong("offset"))
        assertEquals(4_194_304L, put(token, id, 1, byteArrayOf(1)).json(409).getLong("offset"))
        complete(token, id, content).json(409)
        put(token, id, 4_194_304, byteArrayOf(1, 2)).json(400)
        assertTrue(queue.files.isEmpty())
        put(token, id, 4_194_304, content.takeLast(1).toByteArray()).json()
        val result = complete(token, id, content).json()
        assertEquals("received-1", result.getString("id"))
        assertEquals(sha(content), result.getString("sha256"))
        val item = queue.files.single()
        assertEquals("测试.pdf", item.name)
        assertEquals("application/pdf", item.mime)
        assertEquals(sha(content), item.sha256)
        assertArrayEquals(content, File(context.filesDir, item.id).readBytes())
        assertCleared(id)
        val progress = transfers(id)
        assertTrue(progress.all { it.total == content.size.toLong() && it.lane == Lane.INBOX })
        assertTrue(progress.zipWithNext().all { (a, b) -> a.bytes < b.bytes })
        assertTrue(progress.any { it.bytes == 4_194_304L })
        assertEquals(content.size.toLong(), progress.last().bytes)
        complete(token, id, content).json(404)
        assertEquals(1, queue.files.size)
    }

    @Test
    fun rejectsUnsafeMetadataAndBoundsStagingUntilAbort() {
        val token = pair()
        for (name in listOf(".", "..", "../a", "a\\b", "/tmp", "a\u0000z", "\r", " ", "界".repeat(86))) {
            client.post("/v1/uploads", metadata(1, name), token).json(400)
        }
        for (size in listOf(-1, 1.5, "2")) {
            client.post("/v1/uploads", metadata(1).put("size", size), token).json(400)
        }
        client.post("/v1/uploads", metadata(1).put("size", Long.MAX_VALUE), token).json(507)
        assertTrue(staging.listFiles()!!.isEmpty())
        val active = List(4) { create(token, 1) }
        client.post("/v1/uploads", metadata(1), token).json(429)
        assertEquals(4, staging.listFiles()!!.size)
        for (id in active) {
            assertTrue(client.send("DELETE", "/v1/uploads/$id", token).json().getBoolean("ok"))
            client.send("GET", "/v1/uploads/$id", token).json(404)
        }
        active.forEach { assertCleared(it) }
        val empty = create(token, 0)
        complete(token, empty, byteArrayOf()).json()
        assertCleared(empty)
        assertEquals("application/octet-stream", queue.files.single().mime)
        assertEquals(0L, queue.files.single().size)
    }

    @Test
    fun badDigestDiskCorruptionAndQueueFailureDiscardUnpublishedFiles() {
        val token = pair()
        val bytes = "payload".toByteArray()
        fun upload(): String {
            val id = create(token, bytes.size)
            put(token, id, 0, bytes).json()
            return id
        }
        val wrong = upload()
        complete(token, wrong, byteArrayOf()).json(422)
        assertCleared(wrong)
        client.send("GET", "/v1/uploads/$wrong", token).json(404)
        val damaged = upload()
        staging.listFiles()!!.single().writeBytes(ByteArray(bytes.size))
        complete(token, damaged, bytes).json(422)
        assertCleared(damaged)
        val refused = upload()
        queue.rejectFiles = true
        complete(token, refused, bytes).json(500)
        assertCleared(refused)
        assertTrue(queue.files.isEmpty())
    }

    @Test
    fun truncatedBodyIdleExpiryRestartAndCloseClearStagingAndProgress() {
        val token = pair()
        val truncated = create(token, 3)
        client.send("PUT", "/v1/uploads/$truncated?offset=0", token, byteArrayOf(1), "3").json(400)
        assertCleared(truncated)
        val idle = create(token, 3)
        put(token, idle, 0, byteArrayOf(1)).json()
        time.addAndGet(15 * 60_000L)
        client.send("GET", "/v1/uploads/$idle", token).json(404)
        assertCleared(idle)
        val pending = create(token, 3)
        relay.close()
        assertCleared(pending)
        File(staging, "orphan.part").writeText("orphan")
        start()
        assertTrue(staging.listFiles()!!.isEmpty())
        assertTrue(queue.files.isEmpty())
    }

    @Test
    fun busyWorkerLimitAndCrossThreadCloseReleaseAllConnections() {
        val clients = List(6) { client.connect() }
        val control = Executors.newSingleThreadExecutor()
        try {
            for (socket in clients) {
                val headers = "POST /v1/pair HTTP/1.1\r\nHost: localhost\r\n" +
                    "Content-Length: 1\r\nExpect: 100-continue\r\n\r\n"
                socket.getOutputStream().write(headers.toByteArray())
                val interim = "HTTP/1.1 100 Continue\r\n\r\n".toByteArray()
                assertArrayEquals(interim, socket.getInputStream().readNBytes(interim.size))
            }
            client.connect().use { client.readReply(it).json(503) }
            control.submit {
                relay.newCode()
                relay.autoExpire(false)
                relay.close()
                relay.close()
            }.get(5, TimeUnit.SECONDS)
            assertFalse(pairing.autoExpire)
            clients.forEach { assertEquals(-1, it.getInputStream().read()) }
            assertTrue(runCatching { client.connect().close() }.exceptionOrNull() is IOException)
        } finally {
            clients.forEach { it.close() }
            control.shutdownNow()
        }
    }

    @Test
    fun revokeInterruptsAnInFlightChunkAndPreventsConcurrentWrites() {
        val token = pair()
        val id = create(token, 2)
        val path = "/v1/uploads/$id?offset=0"
        client.connect().use { socket ->
            val headers = "PUT $path HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer $token\r\n" +
                "Content-Type: application/octet-stream\r\nContent-Length: 2\r\n\r\n"
            socket.getOutputStream().write((headers + "a").toByteArray())
            assertTrue(chunkStarted.await(5, TimeUnit.SECONDS))
            assertEquals(0L, client.send("PUT", path, token, length = "1").json(409).getLong("offset"))
            relay.revokeAll()
            assertTrue(transferCleared.await(5, TimeUnit.SECONDS))
            assertCleared(id)
            client.send("GET", "/v1/uploads/$id", token).json(401)
            assertTrue(queue.files.isEmpty())
        }
    }

    @Test
    fun idleSweepReclaimsFilesWithoutAnotherRequest() {
        val token = pair()
        val id = create(token, 2)
        time.addAndGet(15 * 60_000L)
        assertTrue(transferCleared.await(5, TimeUnit.SECONDS))
        assertCleared(id)
    }

    @Test
    fun outboxRequiresExplicitAcknowledgementAfterRawDownload() {
        val token = pair()
        val list = client.send("GET", "/v1/outbox", token).json().getJSONArray("items")
        assertEquals(2, list.length())
        val text = list.getJSONObject(0)
        assertEquals("text", text.getString("kind"))
        assertEquals("返回文本", text.getString("text"))
        assertTrue(text.isNull("sha256"))
        val file = list.getJSONObject(1)
        assertEquals("pdf", file.getString("kind"))
        assertEquals("demo.pdf", file.getString("name"))
        assertEquals("application/pdf", file.getString("mime"))
        assertEquals(queue.bytes.size.toLong(), file.getLong("size"))
        assertEquals(sha(queue.bytes), file.getString("sha256"))
        assertEquals(123L, file.getLong("createdAt"))
        assertTrue(file.isNull("text"))
        client.send("GET", "/v1/outbox/note", token).json(404)
        val path = "/v1/outbox/doc"
        val result = client.send("GET", path, token)
        assertEquals("application/octet-stream", result.headers["content-type"])
        assertArrayEquals(queue.bytes, result.body)
        assertEquals(2, queue.outbox().size)
        assertEquals(Lane.OUTBOX, transfers("doc").last().lane)
        assertEquals(queue.bytes.size.toLong(), transfers("doc").last().bytes)
        assertCleared("doc")
        client.send("DELETE", path).json(401)
        assertTrue(client.send("DELETE", path, token).json().getBoolean("ok"))
        client.send("DELETE", path, token).json(404)
        client.send("GET", path, token).json(404)
        client.send("DELETE", "/v1/outbox/note", token).json()
        assertTrue(queue.outbox().isEmpty())
    }

    @Test
    fun bundledPageIsServedWithoutAnyOutsideReference() {
        for (path in listOf("/", "/app.js", "/style.css")) {
            val text = client.send("GET", path, length = null).body.decodeToString()
            val links = Regex("(?:https?:)?//[\\w-]+(?:\\.[\\w-]+)+").findAll(text).map { it.value }.toList()
            assertEquals(path, emptyList<String>(), links.filterNot { it.endsWith("//www.w3.org") })
        }
    }

    @Test
    fun aFullTrayRefusesABatchBeforeItsBytesAreSent() {
        val token = pair()
        queue.free = 2
        val first = create(token, 1)
        val second = create(token, 1)
        val refused = client.post("/v1/uploads", metadata(1), token).json(507)
        assertEquals("Tray full", refused.getString("error"))
        assertEquals(2, staging.listFiles()!!.size)
        for (id in listOf(first, second)) client.send("DELETE", "/v1/uploads/$id", token).json()
        queue.free = 0
        client.post("/v1/messages", JSONObject().put("kind", "text").put("text", "x"), token).json(507)
        assertTrue(queue.texts.isEmpty())
    }

    @Test
    fun downloadsCarryAnEncodedAttachmentNameAndCountAsDelivered() {
        val token = pair()
        queue.rename("../季度 报告*\"; x=\r\nSet-Cookie: a.pdf")
        assertTrue(queue.delivered.isEmpty())
        val reply = client.send("GET", "/v1/outbox/doc", token)
        assertEquals(200, reply.status)
        assertArrayEquals(queue.bytes, reply.body)
        val header = reply.headers.getValue("content-disposition")
        assertTrue(header.matches(Regex("attachment; filename\\*=UTF-8''[A-Za-z0-9._%-]+")))
        assertEquals("nosniff", reply.headers["x-content-type-options"])
        // The transfer is recorded, but only an explicit acknowledgement removes the item.
        assertEquals(listOf("doc"), queue.delivered.toList())
        assertEquals(2, queue.outbox().size)
    }

    @Test
    fun outboxPathsCannotLeaveTheQueue() {
        val token = pair()
        for (id in listOf("..", ".", "../doc", "%2e%2e", "doc/..", "doc?x=1", "..%2fdoc", "doc%00", "", "missing")) {
            client.send("GET", "/v1/outbox/$id", token).json(404)
            client.send("DELETE", "/v1/outbox/$id", token).json(404)
        }
        client.send("GET", "/v1/outbox/doc").json(401)
        assertTrue(queue.delivered.isEmpty())
        assertEquals(2, queue.outbox().size)
    }

    @Test
    fun lostFilesAreNotOffered() {
        val token = pair()
        queue.lose()
        val list = client.send("GET", "/v1/outbox", token).json().getJSONArray("items")
        assertEquals(1, list.length())
        assertEquals("note", list.getJSONObject(0).getString("id"))
    }

    @Test
    fun revokingTurnsListAndDownloadFrom200To401AndCutsARunningDownload() {
        val token = pair()
        client.send("GET", "/v1/outbox", token).json(200)
        assertEquals(200, client.send("GET", "/v1/outbox/doc", token).status)
        queue.delivered.clear()
        queue.whileReading = { relay.revokeAll() }
        client.connect().use { socket ->
            socket.getOutputStream().write(("GET /v1/outbox/doc HTTP/1.1\r\nHost: localhost\r\n" +
                "Authorization: Bearer $token\r\n\r\n").toByteArray())
            assertTrue(socket.getInputStream().readBytes().size < queue.bytes.size)
        }
        assertTrue(queue.delivered.isEmpty())
        client.send("GET", "/v1/outbox", token).json(401)
        client.send("GET", "/v1/outbox/doc", token).json(401)
        client.send("DELETE", "/v1/outbox/doc", token).json(401)
        client.post("/v1/uploads", metadata(1), token).json(401)
    }

    private fun upload(token: String, bytes: ByteArray, name: String = "file.bin"): Reply {
        val id = create(token, bytes.size, name)
        put(token, id, 0, bytes).json()
        return complete(token, id, bytes).also { assertCleared(id) }
    }

    @Test
    fun abortWhileAChunkIsStalledFreesTheSlotAtOnce() {
        val token = pair()
        queue.free = 1
        val id = create(token, 2)
        client.connect().use { socket ->
            socket.getOutputStream().write(("PUT /v1/uploads/$id?offset=0 HTTP/1.1\r\nHost: localhost\r\n" +
                "Authorization: Bearer $token\r\nContent-Length: 2\r\n\r\na").toByteArray())
            assertTrue(chunkStarted.await(5, TimeUnit.SECONDS))
            client.send("DELETE", "/v1/uploads/$id", token).json()
            assertCleared(id)
            val next = create(token, 1)
            client.send("DELETE", "/v1/uploads/$next", token).json()
        }
        assertTrue(queue.files.isEmpty())
    }

    @Test
    fun disconnectingMidChunkRemovesThePartialFile() {
        val token = pair()
        val id = create(token, 9)
        client.connect().use { socket ->
            socket.getOutputStream().write(("PUT /v1/uploads/$id?offset=0 HTTP/1.1\r\nHost: localhost\r\n" +
                "Authorization: Bearer $token\r\nContent-Length: 9\r\n\r\nab").toByteArray())
            assertTrue(chunkStarted.await(5, TimeUnit.SECONDS))
        }
        assertTrue(transferCleared.await(5, TimeUnit.SECONDS))
        assertCleared(id)
        client.send("GET", "/v1/uploads/$id", token).json(404)
    }

    @Test
    fun quietUploadsGiveWayOnlyWhenThatMakesRoom() {
        val token = pair()
        val old = List(4) { create(token, 2) }
        client.post("/v1/uploads", metadata(1), token).json(429)
        time.addAndGet(60_000)
        queue.free = 0
        client.post("/v1/uploads", metadata(1), token).json(507)
        assertEquals(4, staging.listFiles()!!.size)
        queue.free = 256
        val fresh = create(token, 1)
        assertEquals(4, staging.listFiles()!!.size)
        val alive = old.filter { client.send("GET", "/v1/uploads/$it", token).status == 200 }
        assertEquals(3, alive.size)
        (alive + fresh).forEach { client.send("DELETE", "/v1/uploads/$it", token).json() }
    }

    @Test
    fun equalContentIsStoredOnceAndPointsToTheExistingEntry() {
        val token = pair()
        val bytes = "same".toByteArray()
        val first = upload(token, bytes, "first.omnipack").json()
        assertFalse(first.has("duplicate"))
        val again = upload(token, bytes, "again.omnipack").json()
        assertTrue(again.getBoolean("duplicate"))
        assertEquals(first.getString("id"), again.getString("id"))
        assertEquals("first.omnipack", again.getString("name"))
        assertEquals(1, queue.files.size)
        assertEquals(listOf(first.getString("id")), repeats.toList())
        // Empty files are not treated as the same document.
        repeat(2) {
            val id = create(token, 0)
            assertFalse(complete(token, id, byteArrayOf()).json().has("duplicate"))
        }
        assertEquals(3, queue.files.size)
    }

    @Test
    fun simultaneousEqualUploadsLandOnce() {
        val token = pair()
        val bytes = ByteArray(200_000) { it.toByte() }
        val ids = List(3) { create(token, bytes.size).also { id -> put(token, id, 0, bytes).json() } }
        val pool = Executors.newFixedThreadPool(3)
        try {
            val replies = ids.map { id -> pool.submit<Reply> { complete(token, id, bytes) } }
                .map { it.get(10, TimeUnit.SECONDS).json() }
            assertEquals(1, replies.map { it.getString("id") }.toSet().size)
            assertEquals(2, replies.count { it.has("duplicate") })
        } finally {
            pool.shutdownNow()
        }
        assertEquals(1, queue.files.size)
    }

    @Test
    fun lookupNeedsAccessAndTheDigestBeforeItNamesAnything() {
        val token = pair()
        val bytes = "known".toByteArray()
        val id = upload(token, bytes).json().getString("id")
        fun ask(size: Any?, digest: String?, key: String? = token) =
            client.post("/v1/duplicates", JSONObject().put("size", size).put("sha256", digest), key)
        ask(bytes.size, sha(bytes), null).json(401)
        val hint = ask(bytes.size, null).json()
        assertTrue(hint.getBoolean("found"))
        assertEquals(1, hint.length())
        assertEquals(id, ask(bytes.size, sha(bytes)).json().getString("id"))
        assertFalse(ask(bytes.size, "0".repeat(64)).json().getBoolean("found"))
        ask(bytes.size, "x").json(400)
        ask(0, null).json(400)
        ask("5", null).json(400)
    }

    @Test
    fun statusShowsOnlyTheOwnDeliveriesAndEndsWithAccess() {
        val token = pair()
        relay.newCode()
        val other = pair()
        queue.free = 200
        upload(token, "mine".toByteArray(), "mine.pdf").json()
        client.send("GET", "/v1/status").json(401)
        val status = client.send("GET", "/v1/status", token).json()
        assertEquals(256, status.getInt("capacity"))
        assertEquals(200, status.getInt("remaining"))
        val receipt = status.getJSONArray("receipts").getJSONObject(0)
        assertEquals("mine.pdf", receipt.getString("name"))
        assertEquals("waiting", receipt.getString("state"))
        assertEquals(0, client.send("GET", "/v1/status", other).json().getJSONArray("receipts").length())
        queue.files.clear()
        assertEquals("removed", client.send("GET", "/v1/status", token).json()
            .getJSONArray("receipts").getJSONObject(0).getString("state"))
        relay.revokeAll()
        client.send("GET", "/v1/status", token).json(401)
    }

    private fun attempt(code: String) = client.post("/v1/pair", JSONObject().put("code", code))
    private fun pair() = attempt(pairing.code).json().getString("token")

    private fun metadata(size: Int, name: String = "file.bin") =
        JSONObject().put("name", name).put("size", size)

    private fun create(token: String, size: Int, name: String = "file.bin", mime: String? = null): String {
        val data = metadata(size, name).put("mime", mime)
        val reply = client.post("/v1/uploads", data, token).json()
        assertEquals(0L, reply.getLong("offset"))
        return reply.getString("id")
    }

    private fun put(token: String, id: String, offset: Int, data: ByteArray) =
        client.send("PUT", "/v1/uploads/$id?offset=$offset", token, data)

    private fun complete(token: String, id: String, data: ByteArray) =
        client.post("/v1/uploads/$id/complete", JSONObject().put("sha256", sha(data)), token)

    private fun transfers(id: String) = events.filter { it.first == id }.mapNotNull { it.second }

    private fun assertCleared(id: String) {
        assertTrue(staging.listFiles()!!.isEmpty())
        val history = events.filter { it.first == id }
        assertNull(history.last().second)
        assertEquals(1, history.count { it.second == null })
    }

    private class FakeQueue(private val directory: File) : DropQueue {
        val texts = CopyOnWriteArrayList<Pair<Kind, String>>()
        val files = CopyOnWriteArrayList<DropItem>()
        @Volatile var rejectFiles = false
        val bytes = ByteArray(160_000) { it.toByte() }
        private val items = CopyOnWriteArrayList(
            listOf(
                DropItem("note", Kind.TEXT, "note", "返回文本", lane = Lane.OUTBOX),
                DropItem("doc", Kind.PDF, "demo.pdf", size = bytes.size.toLong(), mime = "application/pdf",
                    sha256 = sha(bytes), lane = Lane.OUTBOX, createdAt = 123)
            )
        )

        override fun receiveText(kind: Kind, text: String): DropItem {
            texts.add(kind to text)
            return DropItem("text-${texts.size}", kind, "message", text)
        }

        override fun receiveFile(file: File, name: String, mime: String, sha256: String): DropItem {
            check(file.parentFile == File(directory, "staging"))
            if (rejectFiles) throw IOException("Queue rejected file")
            val item = DropItem("received-${files.size + 1}", Kind.FILE, name,
                size = file.length(), mime = mime, sha256 = sha256)
            check(file.renameTo(File(directory, item.id)))
            files.add(item)
            return item
        }

        override fun outbox() = items.toList()
        val delivered = CopyOnWriteArrayList<String>()
        @Volatile var free = 256
        @Volatile var whileReading: (() -> Unit)? = null

        fun rename(name: String) { items[1] = items[1].copy(name = name) }
        fun lose() { items[1] = items[1].copy(missing = true) }

        override fun openOutbox(id: String): InputStream? {
            if (id != "doc") return null
            val interrupt = whileReading ?: return bytes.inputStream()
            return object : FilterInputStream(bytes.inputStream()) {
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    interrupt()
                    return super.read(b, off, len)
                }
            }
        }
        override fun delivered(id: String) { delivered.add(id) }
        override fun remaining() = free
        override fun find(id: String) = files.firstOrNull { it.id == id }
        override fun findFile(size: Long, sha256: String?) =
            files.firstOrNull { it.size == size && (sha256 == null || it.sha256 == sha256) }
        override fun acknowledge(id: String) = items.removeIf { it.id == id }
    }

    private companion object {
        fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
    }
}

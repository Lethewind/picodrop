package dev.lethewind.picodrop.omnipack

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import dev.lethewind.picodrop.Handoff
import dev.lethewind.picodrop.QueueStore
import dev.lethewind.picodrop.lan.LanRelay
import dev.lethewind.picodrop.lan.Loopback
import java.io.File
import java.net.InetAddress
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Upload over the LAN protocol, check, hand over, and read back what the receiver was granted. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class OmniPackE2ETest {
    private val app = RuntimeEnvironment.getApplication()

    @Test fun everyExchangeCaseTravelsFromUploadToReader() {
        val property = System.getProperty("omnipack.exchange").orEmpty()
        val exchange = File(property.ifEmpty { "build/omnipack-exchange" }).absoluteFile
        val inputs = if (property.isEmpty()) {
            listOf(Packs.sample(File(exchange, "in/paper.omnipack")))
        } else {
            File(exchange, "in").listFiles { file -> file.name.endsWith(".omnipack") }.orEmpty().sorted()
        }
        assertTrue("no inputs under $exchange/in", inputs.isNotEmpty())
        val device = Device(app)
        device.installReader()
        QueueStore(app) {}.use { store ->
            store.restore()
            var code = ""
            LanRelay(app, store, { code = it.code }) { _, _ -> }.use { relay ->
                val client = Loopback(relay.start(InetAddress.getLoopbackAddress(), 0))
                relay.newCode()
                val token = client.post("/v1/pair", JSONObject().put("code", code)).json().getString("token")
                val inspector = OmniInspector(CoroutineScope(Dispatchers.IO))
                for (input in inputs) exchange(device, store, client, token, inspector, input, exchange)
            }
        }
    }

    private fun upload(client: Loopback, token: String, input: File, inputSha: String): String {
        val start = JSONObject().put("name", input.name).put("size", input.length())
        val id = client.post("/v1/uploads", start, token).json().getString("id")
        val buffer = ByteArray(4 shl 20)
        var offset = 0L
        input.inputStream().use { stream ->
            while (true) {
                val n = stream.readNBytes(buffer, 0, buffer.size)
                if (n == 0) break
                client.send("PUT", "/v1/uploads/$id?offset=$offset", token, buffer.copyOf(n)).json()
                offset += n
            }
        }
        return client.post("/v1/uploads/$id/complete", JSONObject().put("sha256", inputSha), token)
            .json().getString("id")
    }

    private fun exchange(
        device: Device, store: QueueStore, client: Loopback, token: String,
        inspector: OmniInspector, input: File, root: File
    ) {
        val case = input.name.removeSuffix(".omnipack")
        val out = File(root, "handoff/$case").apply { deleteRecursively(); check(mkdirs()) }
        val inputSha = sha256(input)
        store.clear()
        val received = upload(client, token, input, inputSha)
        val item = store.fileFor(received).let { checkNotNull(it) }.let {
            assertEquals(case, inputSha, sha256(it))
            var found = emptyList<dev.lethewind.picodrop.DropItem>()
            QueueStore(app) { items -> found = items }.use { reader -> reader.restore() }
            found.single { item -> item.id == received }
        }
        val report = runBlocking { inspector.request(item.sha256!!) { store.fileFor(item.id) }.await() }
        assertNotEquals(case, OmniStatus.UNREADABLE, report.status)
        shadowOf(app).clearNextStartedActivities()
        Handoff(app).open(item, store.fileFor(item.id), report)
        val launched = checkNotNull(shadowOf(app).nextStartedActivity) { case }
        val delivered = launched.`package` == READER
        assertEquals(case, report.status != OmniStatus.REJECTED, delivered)
        val view = if (delivered) launched
            else launched.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)!!
        val uri = view.clipData!!.getItemAt(0).uri
        var payloadSha: String? = null
        if (delivered) {
            val granted = Uri.parse(view.data!!.getQueryParameter("uri"))
            assertEquals(uri, granted)
            val payload = File(out, "payload.bin")
            ParcelFileDescriptor.AutoCloseInputStream(device.provider.openFile(granted, "r")).use { stream ->
                payload.outputStream().use { stream.copyTo(it) }
            }
            payloadSha = sha256(payload)
            assertEquals(case, inputSha, payloadSha)
            File(out, "canonical.txt").writeBytes(OmniPack.canonical(OmniPack.read(payload)).toByteArray())
        }
        val result = JSONObject()
            .put("case", case)
            .put("status", report.status.name.lowercase())
            .put("code", report.code ?: JSONObject.NULL)
            .put("delivered", delivered)
            .put("inputSha256", inputSha)
            .put("payloadSha256", payloadSha ?: JSONObject.NULL)
            .put("action", launched.action)
            .put("data", view.dataString)
            // A deep link has no intent type, so this records the contract MIME, not an observed one.
            .put("mime", view.type ?: "application/zip")
            .put("displayName", uri.getQueryParameter("displayName"))
            .put("extras", if (!delivered) JSONObject.NULL else JSONObject()
                .put("contract", view.getIntExtra(OmniPack.EXTRA_CONTRACT, 0))
                .put("sha256", view.getStringExtra(OmniPack.EXTRA_SHA256)))
        File(out, "handoff.json").writeText(result.toString(2))
        File(out, "result.json").writeText(result.toString(2))
    }
}

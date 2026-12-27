package dev.lethewind.picodrop

import android.app.Application
import android.content.ComponentName
import android.net.ConnectivityManager
import android.net.LinkAddress
import android.net.LinkProperties
import androidx.activity.ComponentActivity
import dev.lethewind.picodrop.lan.LanRelay
import dev.lethewind.picodrop.lan.Loopback
import java.net.InetAddress
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

@RunWith(RobolectricTestRunner::class)
@Config(application = DropApp::class, sdk = [35], qualifiers = "zh-rCN-w1280dp-h800dp-land-mdpi")
class WindowFlowTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private val station get() = (app as DropApp).station

    @Test fun trayActionsReachTheSharedQueueAndDocumentPicker() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val window = DropWindow(activity.get())
            activity.get().setContentView(window)
            val clip = "https://example.test/drop"
            window.copy(message(Kind.URL, clip, Lane.INBOX))
            window.sendClipboard()
            val link = awaitItems { it.size == 1 }.single()
            assertEquals(Lane.OUTBOX, link.lane)
            assertEquals(Kind.URL, link.kind)
            assertEquals(clip, link.text)
            window.pin(link)
            awaitItems { it.first().pinned }
            window.sendText("回传笔记")
            awaitItems { it.size == 2 }
            window.clear()
            assertTrue(awaitItems { it.size == 1 }.single().pinned)
            window.pickFile()
            assertEquals(ComponentName(app, PickActivity::class.java), shadowOf(app).nextStartedActivity.component)
        } finally {
            activity.pause().stop().destroy()
        }
    }

    private fun awaitItems(condition: (List<DropItem>) -> Boolean) = runBlocking {
        withTimeout(5000) { station.state.first { condition(it.items) }.items }
    }

    @Test fun disconnectedWindowCanRevokeStoredAccessAndSetExpiry() = runBlocking {
        var code = ""
        QueueStore(app) {}.use { store ->
            LanRelay(app, store, { code = it.code }) { _, _ -> }.use { relay ->
                val client = Loopback(relay.start(InetAddress.getLoopbackAddress(), 0))
                relay.autoExpire(false)
                client.post("/v1/pair", JSONObject().put("code", code)).json()
            }
        }
        station.attach()
        try {
            withTimeout(5000) {
                val state = station.state.first { it.pairing.pairedCount == 1 }
                assertTrue(state.address.isEmpty() && state.pairing.code.isEmpty())
                assertFalse(state.pairing.autoExpire)
                station.pairing { autoExpire(true) }
                station.state.first { it.pairing.autoExpire }
                station.pairing { revokeAll() }
                station.state.first { it.pairing.pairedCount == 0 }
                val saved = app.getSharedPreferences("lan_pairing", Application.MODE_PRIVATE)
                assertEquals(mapOf("auto_expire" to true), saved.all)
            }
        } finally {
            station.detach()
        }
    }

    @Test fun networkChangesSelectOnlyALocalAddressAndReleaseTheCallback() = runBlocking {
        val manager = checkNotNull(app.getSystemService(ConnectivityManager::class.java))
        val shadow = shadowOf(manager)
        val before = shadow.networkCallbacks.toSet()
        val events = manager.lanAddresses().produceIn(this)
        try {
            withTimeout(5000) {
                assertNull(events.receive())
                val callback = (shadow.networkCallbacks - before).single()
                val network = ShadowNetwork.newInstance(1)
                val local = InetAddress.getByAddress(byteArrayOf(169.toByte(), 254.toByte(), 1, 2))
                val properties = LinkProperties()
                properties.setLinkAddresses(listOf(fakeLink(InetAddress.getLoopbackAddress()), fakeLink(local)))
                callback.onLinkPropertiesChanged(network, properties)
                assertEquals(local, events.receive())
                callback.onLost(network)
                assertNull(events.receive())
            }
        } finally {
            events.cancel()
        }
    }

    private fun fakeLink(address: InetAddress): LinkAddress = ReflectionHelpers.callConstructor(
        LinkAddress::class.java,
        ClassParameter.from(InetAddress::class.java, address),
        ClassParameter.from(Int::class.javaPrimitiveType, 16)
    )
}

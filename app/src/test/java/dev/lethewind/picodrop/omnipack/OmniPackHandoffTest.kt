package dev.lethewind.picodrop.omnipack

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.activity.ComponentActivity
import dev.lethewind.picodrop.DropApp
import dev.lethewind.picodrop.DropItem
import dev.lethewind.picodrop.DropStation
import dev.lethewind.picodrop.DropWindow
import dev.lethewind.picodrop.Handled
import dev.lethewind.picodrop.Handoff
import dev.lethewind.picodrop.Kind
import dev.lethewind.picodrop.Lane
import dev.lethewind.picodrop.Partner
import dev.lethewind.picodrop.QueueStore
import dev.lethewind.picodrop.TrayActions
import dev.lethewind.picodrop.TrayState
import dev.lethewind.picodrop.partner
import dev.lethewind.picodrop.ui.DropTray
import dev.lethewind.picodrop.ui.ItemCard
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@Config(application = DropApp::class, sdk = [35], qualifiers = "zh-rCN-w1280dp-h800dp-land-mdpi")
class OmniPackHandoffTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private lateinit var device: Device
    private lateinit var store: QueueStore
    private val handoff = Handoff(app)

    @Before fun open() {
        device = Device(app)
        store = QueueStore(app) {}
        store.restore()
    }

    @After fun close() = store.close()

    private fun scratch(name: String) = File(app.cacheDir, name).apply { parentFile!!.mkdirs() }

    private fun receive(source: File, name: String = "论文.omnipack"): Pair<DropItem, File> {
        val part = scratch("incoming.part")
        source.copyTo(part, overwrite = true)
        val item = store.receiveFile(part, name, "application/octet-stream", sha256(part))
        return item to store.fileFor(item.id)!!
    }

    private fun check(item: DropItem, file: File, inspector: OmniInspector = inspector()) =
        runBlocking { inspector.request(item.sha256!!) { file }.await() }

    private fun inspector() = OmniInspector(CoroutineScope(Dispatchers.IO))

    private fun started() = shadowOf(app).nextStartedActivity

    private fun sample() = receive(Packs.sample(scratch("sample.omnipack")))

    private fun assertDelivered(intent: Intent, item: DropItem) {
        assertEquals(OmniPack.CONTRACT, intent.getIntExtra(OmniPack.EXTRA_CONTRACT, 0))
        assertEquals(item.sha256, intent.getStringExtra(OmniPack.EXTRA_SHA256))
        assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, intent.flags and
            (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION))
        val uri = intent.clipData!!.getItemAt(0).uri
        val stream = android.os.ParcelFileDescriptor.AutoCloseInputStream(device.provider.openFile(uri, "r"))
        assertEquals(item.sha256, sha256(stream))
    }

    /** The view intent inside a chooser, which must never offer OmniRead the listed components. */
    private fun chosen(chooser: Intent, vararg hidden: String): Intent {
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        val excluded = chooser.getParcelableArrayExtra(Intent.EXTRA_EXCLUDE_COMPONENTS)
        assertEquals(hidden.toSet(), excluded.orEmpty().map { (it as ComponentName).packageName }.toSet())
        return chooser.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)!!
    }

    @Test fun recognisedByExtensionWithoutChangingWhatTheQueueStores() {
        val (item, _) = receive(Packs.sample(scratch("sample.omnipack")), "Paper.OmniPack")
        assertTrue(item.isOmniPack)
        assertEquals(Kind.FILE, item.kind)
        assertEquals("application/octet-stream", item.mime)
        assertEquals(Partner.OMNIREAD, item.recommended(true))
        assertNull(item.recommended(false))
        assertNull(item.partner)
        assertFalse(receive(Packs.sample(scratch("b.zip")), "paper.omnipack.zip").first.isOmniPack)
    }

    @Test fun normalPackGoesToACapableReaderByDeepLink() {
        device.installReader()
        val (item, file) = sample()
        val report = check(item, file)
        assertEquals(OmniStatus.OK, report.status)
        assertEquals(3, report.pages)
        assertEquals(Handled(null, true), handoff.open(item, file, report))
        val intent = started()
        assertEquals(READER, intent.`package`)
        assertEquals("open", intent.data!!.host)
        assertEquals("pdf", intent.data!!.getQueryParameter("kind"))
        assertEquals(item.name, intent.data!!.getQueryParameter("title"))
        assertEquals(intent.clipData!!.getItemAt(0).uri, Uri.parse(intent.data!!.getQueryParameter("uri")))
        assertDelivered(intent, item)
        assertNull(started())
    }

    @Test fun fileIntentIsTheFallbackAndCarriesTheSameExtras() {
        device.installReader(deepLink = false)
        val (item, file) = sample()
        handoff.open(item, file, check(item, file))
        val intent = started()
        assertEquals("application/zip", intent.type)
        assertEquals("content", intent.data!!.scheme)
        assertDelivered(intent, item)
    }

    @Test fun degradedPackIsDeliveredWithAWarning() {
        device.installReader()
        val (item, file) = receive(Packs.resigned(scratch("degraded.omnipack")) { it[OmniPack.BRIEF] = "{}".toByteArray() })
        val report = check(item, file)
        assertEquals(OmniStatus.DEGRADED, report.status)
        val result = handoff.open(item, file, report)
        assertTrue(result.done)
        assertTrue(result.notice!!.contains("知识简报不可用"))
        assertDelivered(started(), item)
    }

    private fun assertRejected(source: File, code: String) {
        val (item, file) = receive(source)
        val before = sha256(file)
        val report = check(item, file)
        assertEquals(OmniStatus.REJECTED, report.status)
        assertEquals(code, report.code)
        val result = handoff.open(item, file, report)
        assertFalse(result.done)
        assertTrue(result.notice!!.contains("未交给 OmniRead"))
        val view = chosen(started(), READER)
        assertEquals(item.mime, view.type)
        assertNull(view.`package`)
        assertNull(view.extras)
        assertNull(started())
        // The file is untouched and can still be sent back.
        assertEquals(before, sha256(store.fileFor(item.id)!!))
        assertEquals(item.sha256, store.sendBack(item.id).sha256)
    }

    @Test fun corruptPackIsNotHandedToOmniRead() {
        device.installReader()
        val good = Packs.sample(scratch("good.omnipack")).readBytes()
        val flipped = good.copyOf().also { it[good.size / 4] = (it[good.size / 4] + 1).toByte() }
        assertRejected(scratch("flipped.omnipack").apply { writeBytes(flipped) }, "structure")
        assertRejected(scratch("cut.omnipack").apply { writeBytes(good.copyOf(good.size - 100)) }, "structure")
        assertRejected(scratch("junk.omnipack").apply { writeText("not a zip archive at all, sorry") }, "structure")
    }

    @Test fun maliciousEntryNamesAreRejectedAndNothingIsWritten() {
        device.installReader()
        val entries = Packs.entries(Packs.sample(scratch("base.omnipack")))
        for (name in listOf("../x", "/etc/x", "a\\b", "sub/paper.pdf")) {
            val extra = LinkedHashMap(entries).apply { put(name, byteArrayOf(1)) }
            assertRejected(Packs.zip(scratch("extra.omnipack"), extra), "structure")
        }
        val renamed = LinkedHashMap(entries).apply { put("../paper.pdf", remove(OmniPack.PDF)!!) }
        assertRejected(Packs.zip(scratch("renamed.omnipack"), renamed), "structure")
        assertFalse(File(app.filesDir, "x").exists() || File(app.filesDir.parentFile, "paper.pdf").exists())
    }

    @Test fun largePackIsValidatedAndDelivered() {
        device.installReader()
        val (item, file) = receive(Packs.large(scratch("large.omnipack"), 101L shl 20))
        assertTrue(item.size > 100L shl 20)
        val report = check(item, file)
        assertEquals(OmniStatus.OK, report.status)
        assertEquals(Handled(null, true), handoff.open(item, file, report))
        assertDelivered(started(), item)
    }

    @Test fun oldReaderIsAskedToUpgradeAndReceivesNothing() {
        device.installReader(version = null)
        val (item, file) = sample()
        val result = handoff.open(item, file, check(item, file))
        assertEquals(Handled("请升级 OmniRead 后再打开知识包", false), result)
        assertNull(started())
    }

    @Test fun anOldReaderIsSkippedForANewerOne() {
        device.installReader(version = 0)
        device.installReader("$READER.compat3d")
        val (item, file) = sample()
        assertTrue(handoff.open(item, file, check(item, file)).done)
        assertEquals("$READER.compat3d", started().`package`)
        assertNull(started())
    }

    @Test fun aMissingReaderLeavesTheSystemChooser() {
        val (item, file) = sample()
        val result = handoff.open(item, file, check(item, file))
        assertEquals(Handled("未安装 OmniRead，请选择其他应用打开", false), result)
        assertEquals("application/zip", chosen(started()).type)
    }

    @Test fun nothingLaunchesWithoutAFinishedCheck() {
        device.installReader()
        val (item, file) = sample()
        for (report in listOf(null, OmniReport(OmniStatus.UNREADABLE))) {
            assertFalse(handoff.open(item, file, report).done)
            assertNull(started())
        }
    }

    @Test fun switchedOffAPackIsAnOrdinaryFileExactlyAsBefore() {
        device.installReader()
        OmniSettings(app).enabled = false
        val (item, file) = sample()
        assertEquals(Handled(null, true), handoff.open(item, file))
        val chooser = started()
        val view = chosen(chooser)
        val uri = view.data!!
        // The whole 1.3.0 intent, field by field: stored MIME, no package, no extras, one read grant.
        val baseline = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/octet-stream")
        assertTrue(view.filterEquals(baseline))
        assertNull(view.extras)
        assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, view.flags)
        assertEquals("打开方式", chooser.getStringExtra(Intent.EXTRA_TITLE))
        assertNull(started())
    }

    @Test fun otherReadingFormatsAreHandedOverAsBefore() {
        device.installReader(version = null)
        val (item, file) = receive(Packs.sample(scratch("comic.zip")), "图集.zip")
        assertEquals(Handled(null, true), handoff.open(item, file))
        val intent = started()
        assertEquals("comic", intent.data!!.getQueryParameter("kind"))
        assertNull(intent.extras)
    }

    @Test fun reportsAreCachedByContentAndRebuiltByANewProcess() {
        val (item, file) = sample()
        var reads = 0
        var offMain = true
        var locked = false
        fun counting() = OmniInspector(CoroutineScope(Dispatchers.IO), {
            reads++
            offMain = offMain && Looper.myLooper() != Looper.getMainLooper()
            locked = locked || Thread.holdsLock(store)
            OmniPack.read(it)
        })
        val first = counting()
        val report = check(item, file, first)
        assertEquals(report, check(item.copy(id = "other"), file, first))
        first.inspect(item.sha256!!) { file }
        assertEquals(1, reads)
        assertEquals(report, check(item, file, counting()))
        assertEquals(2, reads)
        assertTrue(offMain)
        assertFalse(locked)
    }

    @Test fun aVanishedOrUnreadableFileIsCheckedAgain() {
        val (item, file) = sample()
        var fail = true
        val inspector = OmniInspector(CoroutineScope(Dispatchers.IO), {
            if (fail) throw java.io.IOException("disk")
            OmniPack.read(it)
        })
        assertEquals(OmniStatus.UNREADABLE, runBlocking { inspector.request(item.sha256!!) { null }.await() }.status)
        assertEquals(OmniStatus.UNREADABLE, check(item, file, inspector).status)
        fail = false
        assertEquals(OmniStatus.OK, check(item, file, inspector).status)
    }

    private fun texts(view: View): List<String> = when {
        view.visibility != View.VISIBLE -> emptyList()
        view is TextView -> listOf(view.text.toString())
        view is ViewGroup -> (0 until view.childCount).flatMap { texts(view.getChildAt(it)) }
        else -> emptyList()
    }

    /** Runs main-looper work until [done] holds; station results arrive from background threads. */
    private fun pump(done: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (true) {
            shadowOf(Looper.getMainLooper()).idle()
            if (done()) return
            assertTrue("timed out", System.nanoTime() < deadline)
            Thread.sleep(10)
        }
    }

    @Test fun windowRebindsTheCardValidatesBeforeLaunchingAndKeepsTheSwitch() {
        device.installReader()
        val (item, _) = sample()
        val station = (app as DropApp).station
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val window = DropWindow(activity.get())
            activity.get().setContentView(window)
            fun shown() = texts(window)
            pump { shown().any { it.startsWith("知识包 · 3 页") } }
            assertTrue(shown().contains("在 OmniRead 打开"))
            var intent: Intent? = null
            window.open(item)
            window.open(item)
            pump { intent = intent ?: started(); intent != null }
            assertEquals(READER, intent!!.`package`)
            assertDelivered(intent!!, item)
            pump { station.state.value.items.single().done }
            assertNull(started())

            window.omniPack(false)
            assertFalse(OmniSettings(app).enabled)
            pump { shown().contains("打开") && shown().contains(item.name) }
            assertFalse(shown().any { it.startsWith("知识包 ·") || it == "在 OmniRead 打开" })
            assertTrue(shown().contains(".omnipack 按普通文件处理"))
            window.omniPack(true)
            pump { shown().contains("在 OmniRead 打开") }
        } finally {
            activity.pause().stop().destroy()
        }
    }

    @Test fun aFreshProcessChecksPacksOnceTheCardsAppear() {
        val (item, _) = sample()
        val station = (app as DropApp).station
        assertTrue(station.state.value.packs.isEmpty())
        station.attach()
        try {
            val items = runBlocking { withTimeout(10_000) { station.state.first { it.items.isNotEmpty() }.items } }
            station.inspect(items)
            val packs = runBlocking { withTimeout(10_000) { station.state.first { it.packs.isNotEmpty() }.packs } }
            assertEquals(OmniStatus.OK, packs.getValue(item.sha256!!).status)
        } finally {
            station.detach()
        }
    }

    /**
     * Holds the check of [item] open until the latch is released. It reads a spare copy, as a check
     * that already has the file open would, so it succeeds even if the card is cleared meanwhile.
     */
    private fun hold(station: DropStation, item: DropItem, file: File): CountDownLatch {
        val spare = file.copyTo(scratch("spare.omnipack"), overwrite = true)
        val release = CountDownLatch(1)
        station.inspector.request(item.sha256!!) {
            check(release.await(20, TimeUnit.SECONDS))
            spare
        }
        return release
    }

    /** The control dispatcher is serial, so this returns after every earlier tray action. */
    private fun settle(station: DropStation) {
        val reached = CountDownLatch(1)
        station.edit { reached.countDown() }
        assertTrue(reached.await(20, TimeUnit.SECONDS))
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun duringCheck(body: (DropWindow, DropStation, DropItem, CountDownLatch) -> Unit) {
        device.installReader()
        val (item, file) = sample()
        val station = (app as DropApp).station
        val release = hold(station, item, file)
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val window = DropWindow(activity.get())
            activity.get().setContentView(window)
            pump { texts(window).contains("知识包 · 正在校验…") }
            body(window, station, item, release)
        } finally {
            release.countDown()
            activity.pause().stop().destroy()
        }
    }

    /** Lets the released check reach the tray, then drains whatever followed from it. */
    private fun finishCheck(station: DropStation, release: CountDownLatch) {
        release.countDown()
        pump { station.state.value.packs.isNotEmpty() }
        repeat(20) {
            settle(station)
            Thread.sleep(10)
        }
    }

    @Test fun tappingTwiceDuringTheCheckLaunchesOnceAfterIt() = duringCheck { window, station, item, release ->
        window.open(item)
        window.open(item)
        settle(station)
        assertEquals("正在校验知识包…", ShadowToast.getTextOfLatestToast())
        assertNull(started())
        finishCheck(station, release)
        val intent = started()
        assertEquals(READER, intent.`package`)
        assertDelivered(intent, item)
        assertNull(started())
    }

    @Test fun aCardClearedDuringTheCheckIsNotLaunched() = duringCheck { window, station, item, release ->
        window.open(item)
        window.clear()
        settle(station)
        assertNull(store.fileFor(item.id))
        finishCheck(station, release)
        assertNull(started())
        assertTrue(ShadowToast.getTextOfLatestToast().startsWith("文件已失效"))
    }

    @Test fun aWindowClosedDuringTheCheckLaunchesNothing() = duringCheck { window, station, item, release ->
        window.open(item)
        settle(station)
        (window.parent as ViewGroup).removeView(window)
        finishCheck(station, release)
        assertNull(started())
    }

    @Test fun aTappedPackDoesNotWaitBehindBackgroundChecks() {
        val (item, file) = sample()
        val release = CountDownLatch(1)
        val busy = CountDownLatch(1)
        val reads = AtomicInteger()
        val other = scratch("other.omnipack").apply { writeText("other") }
        val background = CoroutineScope(Dispatchers.IO.limitedParallelism(1))
        val inspector = OmniInspector(background, {
            if (it == other) {
                busy.countDown()
                check(release.await(20, TimeUnit.SECONDS))
            } else reads.incrementAndGet()
            OmniPack.read(file)
        })
        try {
            inspector.inspect("other") { other }
            assertTrue(busy.await(10, TimeUnit.SECONDS))
            inspector.inspect(item.sha256!!) { file }
            val report = runBlocking { withTimeout(10_000) { inspector.request(item.sha256!!) { file }.await() } }
            assertEquals(OmniStatus.OK, report.status)
        } finally {
            release.countDown()
        }
        // The background lane is serial: once this runs, it has also passed the pack's queued turn.
        runBlocking { withTimeout(10_000) { background.launch {}.join() } }
        assertEquals(1, reads.get())
    }

    private fun tray(state: TrayState): DropTray {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        val actions = Proxy.newProxyInstance(TrayActions::class.java.classLoader,
            arrayOf(TrayActions::class.java)) { _, _, _ -> null } as TrayActions
        return DropTray(activity, actions).also { activity.setContentView(it); it.render(state) }
    }

    @Test fun aMissingPackSaysSoInsteadOfWaitingForACheck() {
        val (item, _) = sample()
        val tray = tray(TrayState(items = listOf(item.copy(missing = true))))
        fun cards(view: View): List<ItemCard> = if (view is ItemCard) listOf(view) else
            (view as? ViewGroup)?.let { group -> (0 until group.childCount).flatMap { cards(group.getChildAt(it)) } }.orEmpty()
        val shown = texts(cards(tray).single())
        assertTrue(shown.any { it.startsWith("已失效") })
        assertFalse(shown.any { it.startsWith("知识包") || it == "在 OmniRead 打开" })
        assertTrue(shown.contains("打开"))
    }

    @Test fun searchFindsTheTitleShownOnAPackCard() {
        val (item, file) = sample()
        val report = check(item, file)
        val title = report.title!!
        val tray = tray(TrayState(items = listOf(item), packs = mapOf(item.sha256!! to report)))
        assertTrue(texts(tray).contains(title))
        tray.filters.search.setText(title)
        assertTrue(texts(tray).contains(title))
        assertFalse(texts(tray).contains("没有符合条件的内容"))
        // Switched off, the title is not on the card and is not searched.
        tray.render(TrayState(items = listOf(item), packs = mapOf(item.sha256!! to report), omniPack = false))
        assertTrue(texts(tray).contains("没有符合条件的内容"))
    }
}

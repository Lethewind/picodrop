package dev.lethewind.picodrop.ui

import android.app.Application
import android.content.ClipData
import android.content.ClipDescription
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.Shader
import android.net.Uri
import android.os.Looper
import android.os.SystemClock
import android.view.DragEvent
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.graphics.ColorUtils
import androidx.core.view.descendants
import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import dev.lethewind.picodrop.DropItem
import dev.lethewind.picodrop.Kind
import dev.lethewind.picodrop.Lane
import dev.lethewind.picodrop.Pairing
import dev.lethewind.picodrop.Repeat
import dev.lethewind.picodrop.Transfer
import dev.lethewind.picodrop.TrayActions
import dev.lethewind.picodrop.TrayState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.Duration

/**
 * Renders the mounted tray with native graphics and drives it through real view dispatch.
 * Images go to -Ddrop.visualDir. All content is synthetic and links stay local to the test.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], qualifiers = "zh-rCN-w1280dp-h800dp-land-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DropTrayVisualTest {
    private val activity = Robolectric.buildActivity(ComponentActivity::class.java)
    private val calls = mutableListOf<String>()
    private lateinit var tray: DropTray
    private var width = 1280
    private var height = 800
    private var now = 1_800_000_000_000L

    private val actions = object : TrayActions {
        override fun newCode() { calls += "newCode" }
        override fun revokeAll() { calls += "revokeAll" }
        override fun autoExpire(enabled: Boolean) { calls += "autoExpire:$enabled" }
        override fun open(item: DropItem) { calls += "open:${item.id}" }
        override fun copy(item: DropItem) { calls += "copy:${item.id}" }
        override fun pin(item: DropItem) { calls += "pin:${item.id}" }
        override fun clear() { calls += "clear" }
        override fun clearFinished(lane: Lane) { calls += "clearFinished:$lane" }
        override fun sendBack(item: DropItem) { calls += "sendBack:${item.id}" }
        override fun sendText(text: String) { calls += "sendText:$text" }
        override fun sendClipboard() { calls += "sendClipboard" }
        override fun pickFile() { calls += "pickFile" }
        override fun sendUri(uri: Uri) { calls += "sendUri:$uri" }
    }

    private fun item(id: String, kind: Kind, name: String, minutes: Long, size: Long = 0, text: String? = null,
        pinned: Boolean = false, lane: Lane = Lane.INBOX) =
        DropItem(id, kind, name, text, size, lane = lane, pinned = pinned, createdAt = now - minutes * 60_000)

    private val items = listOf(
        item("cbz", Kind.CBZ, "星港邮差 第 12 话.cbz", 26, 48_600_000, pinned = true),
        item("text", Kind.TEXT, "文本", 1, 126, "周五下午三点对一下空间窗口的交互稿，重点看拖拽高亮和配对流程。会议室改到 B 座 3 层。"),
        item("url", Kind.URL, "链接", 3, 58, "https://docs.example.com/spatial/window-guidelines?from=desk"),
        item("video", Kind.VIDEO, "山间晨雾 4K 片段.mp4", 8, 734_003_200),
        item("image", Kind.IMAGE, "客厅布置参考.png", 12, 3_460_300),
        item("pdf", Kind.PDF, "季度设计评审（合成示例）.pdf", 19, 8_912_896),
        item("apk", Kind.APK, "sample-reader-1.4.apk", 43, 27_262_976),
        item("file", Kind.FILE, "scene-assets.zip", 125, 1_288_490_188),
        item("out1", Kind.TEXT, "文本", 2, 40, "头显里记下的要点：窗口默认放在正前方 1.2 米。", lane = Lane.OUTBOX),
        item("out2", Kind.IMAGE, "空间截图-0142.png", 5, 5_242_880, lane = Lane.OUTBOX)
    )
    private val moving = listOf(
        Transfer("t1", "纪录片样片-长文件名示例-第一集-未压缩版本.mkv", 1_503_238_553, 2_362_232_012, Lane.INBOX),
        Transfer("t2", "空间截图-0142.png", 1_468_006, 5_242_880, Lane.OUTBOX)
    )

    private fun state(items: List<DropItem> = this.items, transfers: List<Transfer> = emptyList(), code: String = "482915",
        left: Long = 272_000, paired: Int = 2, auto: Boolean = true) =
        TrayState(ADDRESS, Pairing(code, now + left, paired, auto), items, transfers, "局域网已就绪，等待接收")

    @Before fun mount() {
        val context = activity.setup().get()
        tray = DropTray(context, actions)
        tray.clock = { now }
        context.setContentView(tray)
        settle()
    }

    @After fun release() { activity.pause().stop().destroy() }

    private fun idle(millis: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(millis))

    private fun layout() {
        tray.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
        tray.layout(0, 0, width, height)
    }

    private fun settle(millis: Long = 900) {
        layout()
        idle(millis)
        layout()
    }

    private fun show(next: TrayState) { tray.render(next); settle() }
    private fun resize(w: Int, h: Int) { width = w; height = h; settle() }

    /** A made-up room behind the translucent window, so the glass is judged in context. */
    private fun room(canvas: Canvas, w: Float, h: Float) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.shader = LinearGradient(0f, 0f, 0f, h, 0xFFD9C7B4.toInt(), 0xFF7E6A5C.toInt(), Shader.TileMode.CLAMP)
        canvas.drawRect(0f, 0f, w, h, paint)
        paint.shader = RadialGradient(w * .8f, h * .15f, w * .4f, 0xFFFFF3DC.toInt(), 0x00FFF3DC, Shader.TileMode.CLAMP)
        canvas.drawRect(0f, 0f, w, h, paint)
        paint.shader = LinearGradient(0f, h * .74f, 0f, h, 0xFF8B6B50.toInt(), 0xFF4C392C.toInt(), Shader.TileMode.CLAMP)
        canvas.drawRect(0f, h * .74f, w, h, paint)
    }

    private fun paint(backdrop: (Canvas, Float, Float) -> Unit): Bitmap {
        layout()
        val margin = 32
        val image = Bitmap.createBitmap(width + margin * 2, height + margin * 2, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(image)
        backdrop(canvas, image.width.toFloat(), image.height.toFloat())
        canvas.translate(margin.toFloat(), margin.toFloat())
        tray.draw(canvas)
        return image
    }

    private fun snapshot(name: String): Bitmap {
        val image = paint(::room)
        val colors = HashSet<Int>()
        for (y in 0 until image.height step 9) for (x in 0 until image.width step 9) colors += image.getPixel(x, y)
        assertTrue("$name looks blank", colors.size > 200)
        val directory = File(System.getProperty("drop.visualDir") ?: "build/visual-checks/manual").apply { mkdirs() }
        File(directory, "$name.png").outputStream().buffered().use {
            assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
        assertNothingClipped(name)
        return image
    }

    /** Every visible control label must fit, and every touch target must be at least 48dp each way. */
    private fun assertNothingClipped(name: String) {
        visible().filter { it.isClickable && it.isEnabled && it !is ItemCard }.forEach { view ->
            val label = (view as? TextView)?.text?.toString() ?: view.contentDescription
            assertTrue("$name: small target $label ${view.width}x${view.height}",
                view.height >= tray.dp(48) && view.width >= tray.dp(48))
            if (view is TextView && view.layout != null && view !is android.widget.EditText) {
                assertEquals("$name: truncated $label", 0, view.layout.getEllipsisCount(0))
            }
        }
        // No label may lose part of a line to its own box, however tight the card.
        visible().filterIsInstance<TextView>().filter { it.layout != null && it !is android.widget.EditText }.forEach {
            assertTrue("$name: sliced ${it.text}", it.layout.height <= it.height - it.paddingTop - it.paddingBottom)
        }
    }

    private fun visible() = tray.descendants.filter { it.isShown }

    private fun find(label: String, within: View? = null): View {
        val pool = (within as? android.view.ViewGroup)?.descendants?.filter { it.isShown } ?: visible()
        return pool.firstOrNull { it.contentDescription?.toString() == label }
            ?: pool.filterIsInstance<TextView>().firstOrNull { it.text.toString() == label }
            ?: error("Missing $label")
    }

    private fun card(id: String) = visible().filterIsInstance<ItemCard>().first { it.item.id == id }

    private fun tap(view: View) {
        val bounds = Rect(0, 0, view.width, view.height)
        tray.offsetDescendantRectToMyCoords(view, bounds)
        tapAt(bounds.exactCenterX(), bounds.exactCenterY())
    }

    private fun tapAt(x: Float, y: Float) {
        assertTrue("outside window: $x,$y", x > 0 && y > 0 && x < width && y < height)
        val start = SystemClock.uptimeMillis()
        for (action in intArrayOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(start, start, action, x, y, 0)
            tray.dispatchTouchEvent(event)
            event.recycle()
        }
        settle(60)
    }

    private fun expect(vararg expected: String) {
        assertEquals(expected.toList(), calls.toList())
        calls.clear()
    }

    /** DragEvent has no public factory; fill the framework one by parameter type. */
    private fun drag(action: Int, clip: ClipData? = null): Boolean {
        val factory = DragEvent::class.java.declaredMethods
            .filter { it.name == "obtain" && it.parameterCount > 5 }.maxBy { it.parameterCount }
        factory.isAccessible = true
        var floats = 0
        val arguments = factory.parameterTypes.mapIndexed { index, type ->
            when {
                index == 0 -> action
                type == Float::class.javaPrimitiveType -> if (floats++ < 2) 400f else 0f
                type == Int::class.javaPrimitiveType -> 0
                type == Boolean::class.javaPrimitiveType -> false
                type == ClipDescription::class.java -> clip?.description ?: ClipDescription("", arrayOf("*/*"))
                type == ClipData::class.java -> clip
                else -> null
            }
        }
        return tray.dispatchDragEvent(factory.invoke(null, *arguments.toTypedArray()) as DragEvent)
    }

    private fun decodeQr(image: Bitmap): String {
        val pixels = IntArray(image.width * image.height)
        image.getPixels(pixels, 0, image.width, 0, 0, image.width, image.height)
        return QRCodeReader().decode(BinaryBitmap(HybridBinarizer(
            RGBLuminanceSource(image.width, image.height, pixels)))).text
    }

    @Test fun rendersEveryKindWithAScannableAddress() {
        show(state())
        val image = snapshot("01-tray-all-kinds")
        val qr = visible().filterIsInstance<QrView>().single()
        val bounds = Rect(0, 0, qr.width, qr.height)
        tray.offsetDescendantRectToMyCoords(qr, bounds)
        val text = decodeQr(Bitmap.createBitmap(image, bounds.left + 32, bounds.top + 32, bounds.width(), bounds.height()))
        assertEquals(ADDRESS, text)
        assertFalse(text.contains("482915"))
        assertEquals(Kind.entries.toSet(), visible().filterIsInstance<ItemCard>().map { it.item.kind }.toSet())
        assertEquals("cbz", visible().filterIsInstance<ItemCard>().minBy { it.top * 10_000 + it.left }.item.id)
        tap(find("待取回 2"))
        settle()
        assertEquals(setOf("out1", "out2"), visible().filterIsInstance<ItemCard>().map { it.item.id }.toSet())
        snapshot("02-outbox")
    }

    @Test fun lowerCardsRemainReachableByScrolling() {
        show(state())
        visible().filterIsInstance<android.widget.ScrollView>().first { it.descendants.any { child -> child is CardGrid } }
            .fullScroll(View.FOCUS_DOWN)
        settle()
        snapshot("03-tray-scrolled")
    }

    @Test fun cardButtonsReachTheirActions() {
        show(state())
        tap(card("cbz").art); expect("open:cbz")
        tap(card("text").art); expect("copy:text")
        tap(find("打开", card("url"))); expect("open:url")
        tap(find("复制", card("url"))); expect("copy:url")
        tap(find("取消置顶", card("cbz"))); expect("pin:cbz")
        tap(find("置顶", card("url"))); expect("pin:url")
        tap(find("甩回电脑", card("video"))); expect("sendBack:video")
        idle(1000)
        // Clearing asks once, names the scope and forgets the question after a while.
        tap(find("清空")); expect()
        assertNotNull(find("确认清空 9 项"))
        idle(4000)
        tap(find("清空")); expect()
        tap(find("确认清空 9 项")); expect("clear")
    }

    @Test fun handoffActionsFitAndKeepCopyAvailableOnVideoText() {
        val text = item("bv", Kind.TEXT, "文本", 1, 36, "分享视频 BV1aB2c3D4e5")
        val link = item("short", Kind.URL, "链接", 2, 20, "https://b23.tv/Ab3Yu")
        val docs = items.filter { it.id in listOf("cbz", "pdf", "file") }
        show(state(listOf(text, link) + docs))
        assertNotNull(find("文字 · B 站视频", card("bv")))
        snapshot("11-ecosystem")
        for (doc in docs) {
            tap(find("在 OmniRead 打开", card(doc.id)))
            expect("open:${doc.id}")
        }
        for (id in listOf("bv", "short")) {
            tap(find("在 BiliSpace 打开", card(id))); expect("open:$id")
            tap(find("复制", card(id))); expect("copy:$id")
        }
        resize(1100, 800)
        snapshot("12-ecosystem-narrow")
        tap(find("甩回电脑", card("bv"))); expect("sendBack:bv")
        resize(720, 480)
        assertNothingClipped("compact handoff")
        tap(card("bv").art); expect("open:bv")
        show(state(listOf(text.copy(text = "普通文字"))))
        tap(find("复制", card("bv"))); expect("copy:bv")
    }

    @Test fun pairingControlsAndExpiry() {
        show(state(left = 42_000))
        assertNotNull(find("配对码 4 8 2 9 1 5"))
        assertNotNull(find("0:42 后过期，只能用一次"))
        tap(find("重新生成")); expect("newCode")
        tap(find("授权自动过期").parent.parent as View); expect("autoExpire:false")
        tap(find("撤销全部")); expect()
        snapshot("04-code-expiring-revoke-confirm")
        tap(find("确认撤销")); expect("revokeAll")
        // The tick alone hides an expired code.
        now += 43_000
        settle(1100)
        assertNotNull(find("配对码已过期"))
        assertNotNull(find("没有可用的配对码"))
        tap(find("生成新码")); expect("newCode")
        show(state(code = "", left = 0, paired = 0, auto = false))
        assertFalse(find("撤销全部").isEnabled)
        tap(find("授权自动过期").parent.parent as View); expect("autoExpire:true")
    }

    @Test fun progressNeverDisturbsADraft() {
        show(state(transfers = moving))
        val input = tray.composer.input
        input.requestFocus()
        input.setText("会后把这段发到电脑：先看拖拽，再看配对")
        input.setSelection(5, 9)
        val before = visible().filterIsInstance<ItemCard>().toList()
        for (step in 1..40) {
            tray.render(state(transfers = moving.map { it.copy(bytes = it.bytes + step * 60_000L) }))
            idle(16)
        }
        settle()
        assertSame(input, tray.composer.input)
        assertTrue(input.isFocused)
        assertEquals("会后把这段发到电脑：先看拖拽，再看配对", input.text.toString())
        assertEquals(5 to 9, input.selectionStart to input.selectionEnd)
        assertEquals(before, visible().filterIsInstance<ItemCard>().toList())
        snapshot("05-transfers-with-draft")
        tap(find("发送")); expect("sendText:会后把这段发到电脑：先看拖拽，再看配对")
        assertEquals("", input.text.toString())
        tap(find("发送")); expect()
        input.setText("快捷键")
        input.dispatchKeyEvent(KeyEvent(0, 0, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 0, KeyEvent.META_CTRL_ON))
        expect("sendText:快捷键")
        input.setText("字".repeat(22_000))
        tap(find("发送")); expect()
        assertNotNull(find("文字超过 64 KB，请改用文件发送"))
        tap(find("把剪贴板发到电脑")); tap(find("选择本地文件发到电脑")); expect("sendClipboard", "pickFile")
        // Finished transfers leave without touching the rest.
        show(state())
        assertFalse(visible().any { it is TransferStrip })
    }

    @Test fun dragHighlightsAndDrops() {
        show(state())
        val quiet = paint(::room)
        assertTrue(drag(DragEvent.ACTION_DRAG_STARTED))
        settle()
        val ready = paint(::room)
        assertFalse("ready rim", quiet.sameAs(ready))
        drag(DragEvent.ACTION_DRAG_ENTERED)
        drag(DragEvent.ACTION_DRAG_LOCATION)
        settle()
        assertFalse("hover target", ready.sameAs(snapshot("06-drag-hover")))
        val clip = ClipData("合成", arrayOf("*/*"), ClipData.Item(Uri.parse("content://files.example.test/one.pdf")))
        clip.addItem(ClipData.Item("拖进来的一段文字"))
        clip.addItem(ClipData.Item(Uri.parse("https://www.example.com/a")))
        clip.addItem(ClipData.Item(Uri.parse("file:///data/private.db")))
        assertTrue(drag(DragEvent.ACTION_DROP, clip))
        expect("sendUri:content://files.example.test/one.pdf", "sendText:拖进来的一段文字", "sendText:https://www.example.com/a")
        drag(DragEvent.ACTION_DRAG_ENDED)
        settle()
        assertFalse(visible().any { it is DropOverlay })
        assertTrue("drop restores the tray", quiet.sameAs(paint(::room)))
        drag(DragEvent.ACTION_DRAG_STARTED)
        assertFalse(drag(DragEvent.ACTION_DROP, ClipData.newPlainText("", " ")))
        assertNotNull(find("没有可以发送的内容"))
        expect()
    }

    @Test fun compactWindowFloatsPairing() {
        resize(720, 480)
        show(state(transfers = moving))
        snapshot("07-compact-tray")
        tray.composer.input.setText("草稿")
        tap(find("配对"))
        settle()
        assertEquals(ADDRESS, decodeQr(snapshot("08-compact-pairing")))
        tapAt(20f, 460f)
        settle()
        assertFalse(visible().any { it is QrView })
        tap(find("配对"))
        tray.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ESCAPE))
        tray.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ESCAPE))
        settle()
        assertFalse(visible().any { it is QrView })
        expect()
        resize(1280, 800)
        assertTrue(visible().any { it is QrView })
        assertEquals("草稿", tray.composer.input.text.toString())
    }

    @Test fun emptyStates() {
        show(state(emptyList(), paired = 0))
        snapshot("09-empty")
        resize(720, 480)
        snapshot("10-compact-empty")
        tap(find("连接电脑"))
        assertTrue(visible().any { it is QrView })
        tray.render(TrayState())
        settle()
        assertNotNull(find("正在连接局域网"))
        assertNotNull(find("二维码尚未就绪"))
    }

    @Test fun fullQueueIsPagedAndReordersInPlace() {
        val many = List(256) { item("n$it", Kind.FILE, "合成文件 $it.bin", it + 1L, 2048) }
        show(state(many))
        assertEquals(60, visible().filterIsInstance<ItemCard>().count())
        val last = card("n59")
        show(state(many.map { if (it.id == "n59") it.copy(pinned = true) else it }))
        assertSame(last, card("n59"))
        assertEquals(0, last.top)
        assertEquals(0f, last.translationY, 0.01f)
        (find("再显示一些")).performClick()
        settle()
        assertEquals(120, visible().filterIsInstance<ItemCard>().count())
    }

    @Test fun textStaysLegibleOverABrightRoom() {
        show(state(emptyList()))
        val image = paint { canvas, _, _ -> canvas.drawColor(Color.WHITE) }
        // Empty glass near the four corners, clear of any text.
        for ((x, y) in listOf(60 to 400, 250 to 160, 700 to 650, 860 to 560)) {
            val glass = image.getPixel(x + 32, y + 32) or 0xFF000000.toInt()
            for (ink in intArrayOf(Ink.PRIMARY, Ink.SECONDARY)) {
                val ratio = ColorUtils.calculateContrast(ColorUtils.compositeColors(ink, glass), glass)
                assertTrue("contrast $ratio at $x,$y", ratio >= 4.5)
            }
        }
    }

    private fun shown() = visible().filterIsInstance<ItemCard>().map { it.item.id }.toSet()

    @Test fun typeChipsAndKeywordsNarrowTheCards() {
        show(state())
        for ((chip, expected) in mapOf(
            "视频" to setOf("video"), "文档" to setOf("cbz", "pdf", "file"), "图片" to setOf("image"),
            "文本与链接" to setOf("text", "url"), "全部" to items.filter { it.lane == Lane.INBOX }.map { it.id }.toSet()
        )) {
            tap(find(chip)); settle()
            assertEquals(chip, expected, shown())
        }
        val search = tray.filters.search
        for ((query, expected) in mapOf(
            "评审" to setOf("pdf"), " EXAMPLE.com " to setOf("url"), "omniread" to setOf("cbz", "pdf", "file"),
            "山间 4k" to setOf("video"), "拖拽高亮" to setOf("text")
        )) {
            search.setText(query); settle()
            assertEquals(query, expected, shown())
        }
        search.setText("omniread")
        tap(find("文档")); settle()
        snapshot("13-filtered")
        // Updates keep the filter, the keyword and the focus.
        search.requestFocus()
        show(state(items + item("new", Kind.PDF, "新到的.pdf", 0) + item("other", Kind.IMAGE, "新到的.png", 0)))
        assertEquals(setOf("cbz", "pdf", "file", "new"), shown())
        assertTrue(search.isFocused)
        tap(find("图片")); settle()
        assertNotNull(find("没有符合条件的内容"))
        snapshot("14-no-match")
        tap(find("清除筛选")); settle()
        assertEquals("", search.text.toString())
        assertEquals(10, shown().size)
        expect()
    }

    @Test fun cleanupCountsFinishedItemsOfTheCurrentLaneAndAsksOnce() {
        val used = items.map {
            when (it.id) {
                "cbz", "text", "out1" -> it.copy(done = true)
                "pdf", "out2" -> it.copy(missing = true)
                else -> it
            }
        }
        show(state())
        assertFalse(find("清理已完成").isEnabled)
        show(state(used))
        snapshot("15-finished")
        // The pinned comic is finished too, and stays.
        tap(find("清理已完成")); expect()
        tap(find("确认清理 2 项")); expect("clearFinished:INBOX")
        tap(find("待取回 2")); settle()
        assertNotNull(find("电脑已取过", card("out1")))
        assertNotNull(find("文件已失效", card("out2")))
        tap(find("清理已完成")); tap(find("确认清理 2 项")); expect("clearFinished:OUTBOX")
    }

    @Test fun anEmptyListHidesTheFiltersAndForgetsThem() {
        show(state())
        tap(find("视频"))
        tray.filters.search.setText("没有这个词")
        show(state(emptyList()))
        assertFalse(visible().any { it is FilterBar })
        assertNotNull(find("托盘还空着"))
        show(state())
        assertFalse(tray.filters.active)
        assertEquals(8, shown().size)
    }

    @Test fun recommendationsAndFiltersFitEveryWindow() {
        val mixed = listOf(
            item("clip", Kind.VIDEO, "山间晨雾.mp4", 1, 9_000), item("photo", Kind.IMAGE, "湖面.png", 2, 9_000).copy(mime = "image/png"),
            item("epub", Kind.FILE, "小说.epub", 3, 9_000), item("cbr", Kind.FILE, "漫画.cbr", 4, 9_000),
            item("bv", Kind.TEXT, "文本", 5, 12, "BV1aB2c3D4e5").copy(done = true)
        )
        show(state(mixed))
        for ((w, h) in listOf(1280 to 800, 1040 to 640, 1100 to 800, 720 to 480)) {
            resize(w, h)
            for (chip in Shelf.entries) assertNotNull(find(chip.label))
            assertNothingClipped("recommendations $w")
            tap(find("清理已完成"))
            assertNothingClipped("confirm $w")
            assertTrue("search width at $w", tray.filters.search.width >= tray.dp(60))
            idle(4000)
        }
        snapshot("16-compact-filters")
        resize(1280, 800)
        for (id in listOf("clip", "photo")) { tap(find("在 VibeWindow 打开", card(id))); expect("open:$id") }
        for (id in listOf("epub", "cbr")) { tap(find("在 OmniRead 打开", card(id))); expect("open:$id") }
        tap(card("photo").art); expect("open:photo")
        snapshot("17-recommendations")
    }

    @Test fun repeatedContentLeadsToTheExistingCard() {
        val many = List(130) { item("n$it", Kind.FILE, "合成文件 $it.bin", it + 1L, 2048) } + items.last()
        show(state(many))
        tray.filters.search.setText("文件 1")
        val repeat = Repeat("n100", "合成文件 100.bin", Lane.INBOX, now)
        show(state(many).copy(repeat = repeat))
        assertNotNull(find("托盘里已有相同内容：合成文件 100.bin"))
        snapshot("18-repeat")
        tap(find("定位")); settle()
        assertFalse(tray.filters.active)
        val bounds = Rect(0, 0, 1, 1)
        tray.offsetDescendantRectToMyCoords(card("n100"), bounds)
        assertTrue("on screen ${bounds.top}", bounds.top in 0 until height - 200)
        assertFalse(visible().any { (it as? TextView)?.text?.startsWith("托盘里已有") == true })
        // The other list, a compact window, an entry that is gone and a stale notice.
        resize(720, 480)
        show(state(many).copy(repeat = Repeat("out2", "空间截图-0142.png", Lane.OUTBOX, now)))
        assertNothingClipped("compact repeat")
        tap(find("定位")); settle()
        assertEquals(setOf("out2"), shown())
        show(state(many).copy(repeat = Repeat("gone", "旧.bin", Lane.INBOX, now)))
        tap(find("定位"))
        assertNotNull(find("这项内容已经不在托盘里"))
        show(state(many).copy(repeat = Repeat("n1", "旧.bin", Lane.INBOX, now - 60_000)))
        assertFalse(visible().any { (it as? TextView)?.text == "定位" })
        expect()
    }

    @Test fun transfersShowSpeedAndTimeLeft() {
        val mb = 1024L * 1024
        val began = SystemClock.elapsedRealtime()
        // Animation frames move the test clock too, so the bytes follow the clock: a steady 4 MB/s.
        fun moving() = state(transfers = listOf(Transfer("t", "长视频.mkv",
            (SystemClock.elapsedRealtime() - began) * 4 * mb / 1000, 400 * mb, Lane.INBOX)))
        tray.render(moving())
        repeat(24) {
            idle(250)
            tray.render(moving())
        }
        layout()
        println("speed test: 24 steps of 250 ms took ${SystemClock.elapsedRealtime() - began} ms")
        val text = visible().filterIsInstance<TextView>().map { it.text.toString() }.first { "B/s" in it }
        val parts = checkNotNull(Regex("([\\d.]+) MB / 400 MB · \\d+% · ([\\d.]+) MB/s · 约剩 (\\d+) 分钟").matchEntire(text)) { text }
        val speed = parts.groupValues[2].toDouble()
        assertTrue(text, speed in 3.6..4.4)
        assertEquals(text, (400 - parts.groupValues[1].toDouble()) / speed / 60, parts.groupValues[3].toDouble(), 1.1)
        snapshot("19-transfer-speed")
        idle(7000)
        assertTrue(visible().filterIsInstance<TextView>().any { it.text.endsWith("等待数据") })
    }

    @Test fun speedIsAveragedAndTimeLeftReadsNaturally() {
        val meter = RateMeter()
        meter.add(0, 0)
        assertEquals(null, meter.rate(500))
        // Bursts of four seconds' worth still average out to 1000 B/s.
        for (second in 1L..20L) meter.add(second / 2 * 2000, second * 1000)
        assertTrue("${meter.rate(20_000)}", meter.rate(20_000)!! in 700..1300)
        assertEquals(0L, meter.rate(26_000))
        meter.add(10, 27_000)
        assertEquals(null, meter.rate(27_100))
        assertEquals("约剩 1 秒", leftLabel(0))
        assertEquals("约剩 2 分钟", leftLabel(61))
        assertEquals("约剩 1.5 小时", leftLabel(5400))
    }

    @Test fun labelsAreExact() {
        assertEquals("0 B", sizeLabel(0))
        assertEquals("1.0 KB", sizeLabel(1024))
        assertEquals("1.0 MB", sizeLabel(1_048_575))
        assertEquals("2.2 GB", sizeLabel(2_362_232_012))
        assertEquals("刚刚", ageLabel(now + 5000, now))
        assertEquals("2 小时前", ageLabel(now - 125 * 60_000, now))
    }

    private companion object { const val ADDRESS = "http://headset.example.test:8765" }
}

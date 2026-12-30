package dev.lethewind.picodrop.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Space
import android.widget.TextView
import dev.lethewind.picodrop.DropItem
import dev.lethewind.picodrop.Kind
import dev.lethewind.picodrop.Lane
import dev.lethewind.picodrop.TrayActions
import dev.lethewind.picodrop.omnipack.OmniReport
import dev.lethewind.picodrop.omnipack.OmniStatus
import dev.lethewind.picodrop.omnipack.isOmniPack
import dev.lethewind.picodrop.omnipack.recommended
import java.util.Locale

/** Identity of a content type: name, a low-chroma dot, a line icon and what a tap does. */
internal enum class Look(val label: String, val dot: Int, val icon: Glyph, val verb: String, val glyph: Glyph) {
    TEXT("文字", 0xFFA3B5A8.toInt(), Glyph.TEXT, "复制", Glyph.COPY),
    URL("链接", 0xFF95A9BB.toInt(), Glyph.GLOBE, "打开", Glyph.OPEN),
    CBZ("漫画", 0xFFC4A3A6.toInt(), Glyph.BOOK, "阅读", Glyph.OPEN),
    PDF("PDF", 0xFFBE9482.toInt(), Glyph.PAGE, "阅读", Glyph.OPEN),
    VIDEO("视频", 0xFFA8A0B8.toInt(), Glyph.PLAY, "播放", Glyph.OPEN),
    IMAGE("图片", 0xFFC8B590.toInt(), Glyph.PICTURE, "查看", Glyph.OPEN),
    APK("应用", 0xFFA2AD8E.toInt(), Glyph.PACKAGE, "安装", Glyph.OPEN),
    FILE("文件", 0xFFA6A8AD.toInt(), Glyph.BLANK, "打开", Glyph.OPEN);

    companion object {
        fun of(kind: Kind) = when (kind) {
            Kind.TEXT -> TEXT
            Kind.URL -> URL
            Kind.CBZ -> CBZ
            Kind.PDF -> PDF
            Kind.VIDEO -> VIDEO
            Kind.IMAGE -> IMAGE
            Kind.APK -> APK
            Kind.FILE -> FILE
        }
    }
}

internal fun sizeLabel(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    var value = bytes.toDouble()
    var unit = -1
    while (value >= 1023.5 && unit < 3) {
        value /= 1024
        unit++
    }
    return String.format(Locale.ROOT, if (value < 99.95) "%.1f %s" else "%.0f %s", value, listOf("KB", "MB", "GB", "TB")[unit])
}

internal fun ageLabel(created: Long, now: Long): String {
    val minutes = (now - created).coerceAtLeast(0) / 60_000
    return when {
        minutes < 1 -> "刚刚"
        minutes < 60 -> "$minutes 分钟前"
        minutes < 24 * 60 -> "${minutes / 60} 小时前"
        else -> "${minutes / (24 * 60)} 天前"
    }
}

/** The reason leads, so a one-line row never hides it. */
internal fun packSummary(report: OmniReport?): String {
    if (report == null) return "知识包 · 正在校验…"
    val counts = listOfNotNull(report.pages?.let { "$it 页" }, report.blocks?.let { "$it 块" },
        report.tables?.let { "$it 表" }, report.refs?.let { "引用 $it" }).joinToString(" · ")
    return when (report.status) {
        OmniStatus.OK -> "知识包 · $counts"
        OmniStatus.DEGRADED -> "部分降级：${report.reason}\n$counts"
        OmniStatus.REJECTED -> "知识包无效：${report.reason}"
        OmniStatus.UNREADABLE -> "知识包 · ${report.reason}"
    }
}

/** One pane of lit glass with a hairline icon. Every type shares it, so a full tray stays calm. */
internal class KindArt(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var look = Look.FILE

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        background = Smoke(dp(18f), 0x1FFFFFFF, 0x0AFFFFFF, dp(1f), rimLight = 0.16f)
    }

    fun bind(look: Look) {
        if (this.look == look) return
        this.look = look
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val side = dp(26f)
        paint.color = 0xE6F5F5F7.toInt()
        look.icon.draw(canvas, (width - side) / 2, (height - side) / 2, side, paint, dp(1.5f))
    }
}

/** One stable card per item id. Rebinding never replaces its child views. */
@SuppressLint("ViewConstructor")
internal class ItemCard(context: Context, actions: TrayActions, onThrow: (ItemCard) -> Unit) : FrameLayout(context) {
    lateinit var item: DropItem
        private set
    val art = KindArt(context)
    private val title = context.label(17f)
    private val body = context.label(14f, Ink.SECONDARY, lines = 2).apply { setLineSpacing(dp(4f), 1f) }
    private val tint = GradientDrawable().apply { shape = GradientDrawable.OVAL }
    private val dot = View(context).apply { background = tint }
    private val kind = context.label(13f, Ink.SECONDARY)
    private val meta = context.label(13f, Ink.TERTIARY)
    // Short labels are narrower than the touch target; they still line up with the title.
    private val primary = context.pill("", tone = Tone.QUIET) { act(actions) }.apply {
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
    }
    private val copy = context.iconButton(Glyph.COPY, "复制") { actions.copy(item) }
    private val back = context.pill("甩回", Glyph.THROW, Tone.QUIET) {
        onThrow(this)
        actions.sendBack(item)
    }.apply {
        contentDescription = "甩回电脑"
        tooltipText = "放进待取回列表，等电脑来取"
    }
    private val waiting = context.label(13f, Ink.TERTIARY)
    private val pin = context.iconButton(Glyph.PIN, "置顶") { actions.pin(item) }
    private var bound: DropItem? = null
    private var report: OmniReport? = null
    private var omniPacks = true
    private var shallow: Boolean? = null
    private var narrow = false
    private val summary = LinearLayout(context)
    private val words = LinearLayout(context)
    private val buttons = LinearLayout(context)
    private val line = LinearLayout(context)

    init {
        isClickable = true
        isFocusable = true
        springy(1.012f, 0.985f)
        foreground = context.sheen(26f)
        clipChildren = false
        setOnClickListener { act(actions) }
        words.apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            addView(LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(dot, LinearLayout.LayoutParams(dp(6), dp(6)))
                addView(kind, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
                addView(meta, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(10) })
            }, LinearLayout.LayoutParams(-1, dp(18)).apply { marginEnd = dp(28) })
            addView(title, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(9) })
            addView(body, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(7) })
        }
        buttons.apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(primary, LinearLayout.LayoutParams(-2, dp(48)))
            addView(copy, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginStart = dp(4) })
            addView(Space(context), LinearLayout.LayoutParams(0, 1, 1f))
            addView(back, LinearLayout.LayoutParams(-2, dp(48)).apply { marginStart = dp(8) })
            addView(waiting, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(12); marginEnd = dp(12) })
        }
        summary.addView(art, LinearLayout.LayoutParams(dp(60), dp(60)))
        summary.addView(words, LinearLayout.LayoutParams(0, -1, 1f).apply { marginStart = dp(18) })
        line.clipChildren = false
        line.addView(summary)
        line.addView(buttons)
        addView(line)
        addView(pin)
        arrange(false)
    }

    /** Tall tile in a multi-column grid, or a shallow row when one card spans the window. */
    fun arrange(row: Boolean, compact: Boolean = false) {
        if (shallow == row && narrow == compact) return
        shallow = row
        narrow = compact
        line.orientation = if (row) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        summary.gravity = if (row) Gravity.CENTER_VERTICAL else Gravity.TOP
        summary.layoutParams = if (row) LinearLayout.LayoutParams(0, -1, 1f) else LinearLayout.LayoutParams(-1, 0, 1f).apply { marginEnd = dp(8) }
        words.gravity = if (row) Gravity.CENTER_VERTICAL else Gravity.TOP
        line.gravity = if (row) Gravity.CENTER_VERTICAL else Gravity.TOP
        line.layoutParams = LayoutParams(-1, -1).apply {
            if (row) setMargins(dp(20), dp(18), dp(12), dp(18)) else setMargins(dp(20), dp(20), dp(10), dp(8))
        }
        // Narrow tiles use the space below the artwork for the longer app names.
        buttons.layoutParams = LinearLayout.LayoutParams(if (row) -2 else -1, dp(48)).apply {
            if (row) {
                marginStart = dp(12)
                marginEnd = dp(48)
            } else {
                marginStart = dp(if (compact) -12 else 60 + 18 - 12)
            }
        }
        pin.layoutParams = if (row) LayoutParams(dp(48), dp(48), Gravity.CENTER_VERTICAL or Gravity.END).apply { marginEnd = dp(12) }
            else LayoutParams(dp(48), dp(48), Gravity.TOP or Gravity.END).apply { setMargins(0, dp(6), dp(8), 0) }
        fitLines()
    }

    private fun fitLines() {
        val kind = bound?.kind ?: return
        // A pack needs the height for its summary.
        title.maxLines = if (shallow == true || kind == Kind.URL || (omniPacks && item.isOmniPack)) 1 else 2
        body.maxLines = if (shallow == true) (if (kind == Kind.TEXT) 2 else 1) else if (kind == Kind.TEXT) 3 else 2
    }

    private fun act(actions: TrayActions) {
        if (item.kind == Kind.TEXT && item.biliVideo == null) actions.copy(item) else actions.open(item)
    }

    fun bind(next: DropItem, now: Long, pack: OmniReport? = report, packs: Boolean = omniPacks) {
        item = next
        // The state leads, so a narrow card shortens the age instead.
        val progress = if (next.missing) "已失效" else if (next.done && next.lane == Lane.INBOX) "已处理" else null
        meta.show(listOfNotNull(progress, sizeLabel(next.size).takeIf { next.kind != Kind.URL },
            ageLabel(next.createdAt, now)).joinToString(" · "))
        if (bound == next && report == pack && omniPacks == packs) return
        report = pack
        omniPacks = packs
        val look = Look.of(next.kind)
        val knowledge = packs && next.isOmniPack
        // Nothing checks a missing file, so it has no summary to wait for.
        val summarised = knowledge && !next.missing
        // A rejected pack is only ever offered as a plain file.
        val verb = next.recommended(packs)
            ?.takeUnless { knowledge && (next.missing || pack?.status == OmniStatus.REJECTED) }
            ?.let { "在 ${it.label} 打开" } ?: look.verb
        primary.show(verb)
        copy.visibility = if (next.kind == Kind.TEXT && next.biliVideo == null) GONE else VISIBLE
        if (bound?.kind != next.kind) {
            art.bind(look)
            tint.setColor(look.dot)
            primary.fade(Ink.PRIMARY)
        }
        // The link can sit far below the opening, so the card says that it found one.
        val type = if (next.biliVideo != null) "${look.label} · B 站视频" else look.label
        kind.show(type)
        // A message may hold 64 KB; a card only ever lays out its opening.
        val opening = next.text?.take(320)?.trim()?.replace(Regex("\\s+"), " ").orEmpty()
        when (next.kind) {
            Kind.TEXT -> {
                title.visibility = GONE
                body.visibility = VISIBLE
                body.textSize = 15f
                body.setTextColor(Ink.PRIMARY)
                body.show(opening.ifEmpty { next.name })
            }
            Kind.URL -> {
                val uri = Uri.parse(opening)
                title.visibility = VISIBLE
                title.show(uri.host ?: next.name)
                plain(opening.substringAfter("://"))
            }
            else -> {
                title.visibility = VISIBLE
                title.show(pack?.title?.takeIf { summarised } ?: next.name)
                plain(if (summarised) packSummary(pack) else "")
            }
        }
        val inbox = next.lane == Lane.INBOX
        back.visibility = if (inbox) VISIBLE else GONE
        waiting.visibility = if (inbox) GONE else VISIBLE
        waiting.show(if (next.missing) "文件已失效" else if (next.done) "电脑已取过" else "等电脑来取")
        pin.setImageDrawable(GlyphDrawable(if (next.pinned) Glyph.PINNED else Glyph.PIN,
            if (next.pinned) Ink.PRIMARY else Ink.TERTIARY, dp(18)))
        pin.contentDescription = if (next.pinned) "取消置顶" else "置顶"
        pin.tooltipText = pin.contentDescription
        // A pinned card sits a little closer to the light. No colour is needed to say so.
        background = if (next.pinned) Smoke(dp(26f), 0x21FFFFFF, 0x0FFFFFFF, dp(1f), lift = true, rimLight = 0.30f)
            else Smoke(dp(26f), 0x17FFFFFF, 0x0AFFFFFF, dp(1f), lift = true)
        contentDescription = listOf(type, if (next.kind == Kind.TEXT) opening.take(80) else title.text,
            if (summarised) body.text else "",
            if (next.pinned) "已置顶" else "", progress.orEmpty(), "点按$verb").filter { it.isNotEmpty() }.joinToString("，")
        bound = next
        fitLines()
    }

    /** Points the card out after a jump to it. */
    fun flash() {
        requestFocus()
        if (!android.animation.ValueAnimator.areAnimatorsEnabled()) return
        alpha = 0.3f
        animate().alpha(1f).setStartDelay(0).setDuration(900).start()
    }

    private fun plain(value: String) {
        body.textSize = 14f
        body.setTextColor(Ink.SECONDARY)
        body.visibility = if (value.isEmpty()) GONE else VISIBLE
        body.show(value)
    }
}

/** Fixed-height responsive grid. Cards glide to their new slot when order changes. */
internal class CardGrid(context: Context) : ViewGroup(context) {
    private val gap = dp(14)
    private var rowHeight = dp(176)
    private var columns = 1
    private var placedWidth = 0
    private var order = emptyList<ItemCard>()
    private val placed = HashMap<View, Pair<Int, Int>>()

    init { clipChildren = false; clipToPadding = false }

    fun arrange(next: List<ItemCard>) {
        val keep = next.toHashSet()
        order.filterNot { it in keep }.forEach(::dismiss)
        next.filter { it.parent == null }.forEach { addView(it) }
        order = next
        requestLayout()
    }

    private fun dismiss(view: View) {
        placed.remove(view)
        view.animate().cancel()
        removeView(view)
        if (!isShown || !android.animation.ValueAnimator.areAnimatorsEnabled()) return
        overlay.add(view)
        view.animate().alpha(0f).scaleX(0.9f).scaleY(0.9f).setStartDelay(0).setDuration(200).withEndAction {
            overlay.remove(view)
        }.start()
    }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val width = MeasureSpec.getSize(widthSpec)
        columns = ((width + gap) / (dp(340) + gap)).coerceIn(1, 3)
        val cell = (width - gap * (columns - 1)) / columns
        val shallow = columns == 1 && cell >= dp(560)
        rowHeight = dp(if (shallow) 112 else 176)
        order.forEach {
            it.arrange(shallow, compact = cell < dp(400))
            it.measure(MeasureSpec.makeMeasureSpec(cell, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(rowHeight, MeasureSpec.EXACTLY))
        }
        val rows = (order.size + columns - 1) / columns
        setMeasuredDimension(width, (rows * (rowHeight + gap) - gap).coerceAtLeast(0) + paddingTop + paddingBottom)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val resized = placedWidth != r - l
        placedWidth = r - l
        val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
        var entering = 0
        order.forEachIndexed { index, view ->
            val column = (index % columns).let { if (rtl) columns - 1 - it else it }
            val x = column * (view.measuredWidth + gap)
            val y = paddingTop + index / columns * (rowHeight + gap)
            view.layout(x, y, x + view.measuredWidth, y + view.measuredHeight)
            val old = placed.put(view, x to y)
            if (old == null) {
                view.alpha = 0f
                view.translationY = dp(22f)
                view.animate().alpha(1f).translationX(0f).translationY(0f)
                    .setStartDelay((entering++ * 35L).coerceAtMost(280)).setDuration(380).setInterpolator(EaseOut).start()
            } else if (old != x to y) {
                if (resized) {
                    view.animate().cancel()
                    view.alpha = 1f
                    view.translationX = 0f
                    view.translationY = 0f
                } else {
                    view.translationX += (old.first - x).toFloat()
                    view.translationY += (old.second - y).toFloat()
                    view.animate().alpha(1f).translationX(0f).translationY(0f)
                        .setStartDelay(0).setDuration(420).setInterpolator(EaseOut).start()
                }
            }
        }
    }
}

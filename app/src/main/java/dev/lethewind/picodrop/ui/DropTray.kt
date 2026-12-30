package dev.lethewind.picodrop.ui

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Shader
import android.graphics.drawable.GradientDrawable
import android.view.DragEvent
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import dev.lethewind.picodrop.DropItem
import dev.lethewind.picodrop.Lane
import dev.lethewind.picodrop.R
import dev.lethewind.picodrop.TrayActions
import dev.lethewind.picodrop.TrayState

/**
 * The whole tray, shared by both flavors. [render] is a main-thread diff: child views are built
 * once and cards are keyed by id, so frequent progress updates keep drafts, focus and scroll.
 *
 * Drops arrive here through the normal View dispatch. The host needs to hold drag permissions
 * before delegating ACTION_DROP, because [TrayActions.sendUri] is called synchronously from it.
 */
@SuppressLint("ViewConstructor")
internal class DropTray(context: Context, private val actions: TrayActions) : FrameLayout(context) {
    internal var clock: () -> Long = System::currentTimeMillis
    private var state = TrayState()
    private var lane = Lane.INBOX
    private var shownLimit = PAGE
    private var docked: Boolean? = null
    private var pairingOpen = false
    private var notice: String? = null
    private var lastAgeRefresh = 0L
    private val cards = HashMap<String, ItemCard>()

    private val status = context.label(13f, Ink.SECONDARY).apply {
        accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val beacon = View(context)
    private val inboxTab = tab { select(Lane.INBOX) }
    private val outboxTab = tab { select(Lane.OUTBOX) }
    private val pairButton = context.pill("配对", Glyph.LAPTOP) { showPairing(true) }
    private val clearView = context.pill("清空", Glyph.TRASH, Tone.QUIET) {}.apply { tooltipText = "清空两个列表里没有置顶的内容" }
    private val clear = ConfirmPill(clearView, Glyph.TRASH).apply { action = actions::clear }
    internal val filters = FilterBar(context, ::refilter) { actions.clearFinished(lane) }
    private val grid = CardGrid(context)
    private val more = context.pill("再显示一些") {
        shownLimit += PAGE
        renderItems()
    }
    private val scroll = FadeScroll(context)
    private val emptyTitle = context.label(20f, medium = true).apply { gravity = Gravity.CENTER }
    private val emptyHint = context.label(15f, Ink.SECONDARY, lines = 3).apply {
        gravity = Gravity.CENTER
        setLineSpacing(dp(5f), 1f)
    }
    private val emptyAction = context.pill("连接电脑", Glyph.LAPTOP, Tone.ACCENT) { showPairing(true) }
    private val resetFilters = context.pill("清除筛选", Glyph.CLOSE) { filters.reset() }
    private val emptyArt = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER
        setImageDrawable(GlyphDrawable(Glyph.TRAY, Ink.PRIMARY, dp(34), dp(1.5f)))
        background = Smoke(dp(28f), 0x1FFFFFFF, 0x0AFFFFFF, dp(1f), lift = true)
    }
    private val empty = LinearLayout(context)
    private val transfers = TransferStrip(context)
    private val repeatText = context.label(14f).apply {
        ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
        accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val repeatBar = LinearLayout(context)
    private val hideRepeat = Runnable { repeatBar.visibility = GONE }
    internal val composer = Composer(context, actions, ::notify)
    private val main = LinearLayout(context)
    private val scrim = View(context)
    private val pairing = PairingCard(context, actions) { showPairing(false) }
    private val overlayView = DropOverlay(context)

    private val clearNotice = Runnable {
        notice = null
        renderStatus()
    }
    private val ticker = object : Runnable {
        override fun run() {
            val now = clock()
            pairing.tick(now)
            transfers.tick()
            if (now - lastAgeRefresh >= 30_000 || now < lastAgeRefresh) refreshAges(now)
            postDelayed(this, 1000 - Math.floorMod(now, 1000L))
        }
    }

    init {
        background = Smoke(dp(40f), 0xF8141518.toInt(), 0xFA0B0C0F.toInt(), dp(1f), ambient = true, rimLight = 0.28f)
        clipToPadding = false
        clipChildren = false
        main.orientation = LinearLayout.VERTICAL
        main.clipChildren = false
        main.addView(header(), LinearLayout.LayoutParams(-1, dp(56)))
        main.addView(filters, LinearLayout.LayoutParams(-1, dp(48)).apply { topMargin = dp(12) })

        scroll.apply {
            clipToPadding = false
            clipChildren = false
            setPadding(dp(16), dp(6), dp(16), dp(24))
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                clipChildren = false
                addView(grid, LinearLayout.LayoutParams(-1, -2))
                addView(more, LinearLayout.LayoutParams(-2, dp(48)).apply { topMargin = dp(14) })
            })
        }
        empty.apply {
            clipChildren = false
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            addView(emptyArt, LinearLayout.LayoutParams(dp(88), dp(88)))
            addView(emptyTitle, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(18) })
            addView(emptyHint, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(10) })
            addView(emptyAction, LinearLayout.LayoutParams(-2, dp(48)).apply { topMargin = dp(16) })
            addView(resetFilters, LinearLayout.LayoutParams(-2, dp(48)).apply { topMargin = dp(16) })
        }
        main.addView(FrameLayout(context).apply {
            clipChildren = false
            // The viewport is wider than its content so card shadows fade out instead of being cut.
            addView(scroll, LayoutParams(-1, -1).apply { setMargins(dp(-16), 0, dp(-16), 0) })
            addView(empty, LayoutParams(-1, -1))
        }, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(12); bottomMargin = dp(12) })
        repeatBar.apply {
            gravity = Gravity.CENTER_VERTICAL
            visibility = GONE
            setPadding(dp(20), dp(4), dp(8), dp(4))
            background = Smoke(dp(28f), 0x14FFFFFF, 0x0AFFFFFF, dp(1f))
            addView(repeatText, LinearLayout.LayoutParams(0, -2, 1f))
            addView(context.pill("定位") { state.repeat?.let { locate(it.id) } },
                LinearLayout.LayoutParams(-2, dp(48)).apply { marginStart = dp(12) })
            addView(context.iconButton(Glyph.CLOSE, "关闭提示") { hideRepeat.run() },
                LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginStart = dp(4) })
        }
        main.addView(repeatBar, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
        main.addView(transfers, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
        main.addView(composer, LinearLayout.LayoutParams(-1, -2))
        addView(main, LayoutParams(-1, -1))

        scrim.background = GradientDrawable().apply { cornerRadius = dp(40f); setColor(0x99060708.toInt()) }
        scrim.contentDescription = "关闭配对卡片"
        scrim.visibility = GONE
        scrim.setOnClickListener { showPairing(false) }
        addView(scrim, LayoutParams(-1, -1))
        addView(pairing, LayoutParams(dp(336), -1, Gravity.END))
        addView(overlayView, LayoutParams(-1, -1))
        render(state)
    }

    private fun header() = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        addView(ImageView(context).apply {
            setImageResource(R.drawable.ic_drop)
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(dp(44), dp(44)))
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(context.label(20f, medium = true).apply { text = "PicoDrop" })
            addView(LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(beacon, LinearLayout.LayoutParams(dp(6), dp(6)))
                addView(status, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(8) })
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(14); marginEnd = dp(12) })
        addView(LinearLayout(context).apply {
            setPadding(dp(4), dp(4), dp(4), dp(4))
            background = GradientDrawable().apply { cornerRadius = dp(28f); setColor(Ink.WELL) }
            addView(inboxTab, LinearLayout.LayoutParams(-2, -1))
            addView(outboxTab, LinearLayout.LayoutParams(-2, -1))
        }, LinearLayout.LayoutParams(-2, dp(56)))
        addView(clearView, LinearLayout.LayoutParams(-2, dp(48)).apply { marginStart = dp(10) })
        addView(pairButton, LinearLayout.LayoutParams(-2, dp(48)).apply { marginStart = dp(8) })
    }

    private fun tab(onClick: () -> Unit) = context.label(15f).apply {
        gravity = Gravity.CENTER
        minWidth = dp(64)
        setPadding(dp(18), 0, dp(16), 0)
        isClickable = true
        isFocusable = true
        accessibilityDelegate = ButtonRole
        setOnClickListener { onClick() }
    }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        adapt(MeasureSpec.getSize(widthSpec), MeasureSpec.getSize(heightSpec))
        super.onMeasure(widthSpec, heightSpec)
    }

    /** Roomy windows dock the pairing card; compact ones float it on demand. */
    private fun adapt(width: Int, height: Int) {
        val dock = width >= dp(1040) && height >= dp(640)
        if (docked == dock) return
        docked = dock
        val edge = dp(if (dock) 24 else 16)
        setPadding(edge, edge, edge, edge)
        main.layoutParams = LayoutParams(-1, -1).apply { marginEnd = if (dock) dp(336 + 20) else 0 }
        (overlayView.layoutParams as LayoutParams).setMargins(-edge, -edge, -edge, -edge)
        (scrim.layoutParams as LayoutParams).setMargins(-edge, -edge, -edge, -edge)
        pairing.arrange(!dock)
        pairing.layoutParams = if (dock) LayoutParams(dp(336), -1, Gravity.END) else LayoutParams(dp(640), -2, Gravity.CENTER)
        pairButton.visibility = if (dock) GONE else VISIBLE
        transfers.limit = if (dock) 3 else 1
        syncPairing(false)
        renderItems()
    }

    private fun showPairing(open: Boolean) {
        pairingOpen = open
        syncPairing(true)
        if (!open && docked == false) pairButton.requestFocus()
    }

    private fun syncPairing(animate: Boolean) {
        val floating = docked == false
        val visible = !floating || pairingOpen
        scrim.visibility = if (floating && pairingOpen) VISIBLE else GONE
        pairing.animate().cancel()
        pairing.visibility = if (visible) VISIBLE else GONE
        // Focus and accessibility stay inside the floating card while it covers the tray.
        val covered = floating && pairingOpen
        main.importantForAccessibility =
            if (covered) IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS else IMPORTANT_FOR_ACCESSIBILITY_AUTO
        main.descendantFocusability = if (covered) FOCUS_BLOCK_DESCENDANTS else FOCUS_AFTER_DESCENDANTS
        if (animate && covered && ValueAnimator.areAnimatorsEnabled()) {
            pairing.alpha = 0f
            pairing.scaleX = 0.94f
            pairing.scaleY = 0.94f
            pairing.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(320).setInterpolator(EaseOut).start()
        } else {
            pairing.alpha = 1f
            pairing.scaleX = 1f
            pairing.scaleY = 1f
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (docked == false && pairingOpen && (event.keyCode == KeyEvent.KEYCODE_ESCAPE || event.keyCode == KeyEvent.KEYCODE_BACK)) {
            if (event.action == KeyEvent.ACTION_UP) showPairing(false)
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    fun render(state: TrayState) {
        val previous = this.state
        this.state = state
        val now = clock()
        renderStatus()
        pairing.render(state.address, state.pairing, now, state.omniPack)
        transfers.render(state.transfers)
        if (previous.items != state.items || previous.packs != state.packs || previous.omniPack != state.omniPack ||
            grid.childCount == 0) renderItems()
        // A window opened later has no use for an old notice.
        val repeat = state.repeat
        if (repeat != null && repeat != previous.repeat && now - repeat.at < REPEAT_TIME) {
            repeatText.show("${if (repeat.lane == Lane.INBOX) "托盘里已有" else "待取回里已有"}相同内容：${repeat.name}")
            repeatBar.visibility = VISIBLE
            removeCallbacks(hideRepeat)
            postDelayed(hideRepeat, REPEAT_TIME)
        }
    }

    /** Shows an entry wherever it is: the other list, behind a filter or on a later page. */
    private fun locate(id: String) {
        removeCallbacks(hideRepeat)
        hideRepeat.run()
        val target = state.items.firstOrNull { it.id == id }
        if (target == null) {
            notify("这项内容已经不在托盘里")
            return
        }
        lane = target.lane
        filters.reset(silent = true)
        val order = state.items.filter { it.lane == lane }
            .sortedWith(compareByDescending<DropItem> { it.pinned }.thenByDescending { it.createdAt })
        shownLimit = maxOf(PAGE, (order.indexOfFirst { it.id == id } / PAGE + 1) * PAGE)
        renderItems()
        // The card gets its place in the next layout pass.
        scroll.post {
            val card = cards[id] ?: return@post
            scroll.scrollTo(0, (grid.top + card.top - dp(12)).coerceAtLeast(0))
            card.flash()
        }
    }

    private fun renderStatus() {
        status.show(notice ?: state.status)
        val color = when {
            notice != null -> Ink.WARM
            state.address.isBlank() -> Ink.WARM
            else -> Ink.READY
        }
        (beacon.background as? GradientDrawable ?: GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            beacon.background = this
        }).setColor(color)
    }

    /** Local validation feedback; service results keep arriving through TrayState.status. */
    private fun notify(message: String) {
        notice = message
        renderStatus()
        removeCallbacks(clearNotice)
        postDelayed(clearNotice, 4000)
    }

    private fun select(next: Lane) {
        if (lane == next) return
        lane = next
        refilter()
    }

    private fun refilter() {
        shownLimit = PAGE
        renderItems()
        scroll.scrollTo(0, 0)
    }

    private fun renderItems() {
        val now = clock()
        val (inbox, outbox) = state.items.partition { it.lane == Lane.INBOX }
        styleTab(inboxTab, "收到", inbox.size, lane == Lane.INBOX)
        styleTab(outboxTab, "待取回", outbox.size, lane == Lane.OUTBOX)
        val loose = state.items.count { !it.pinned }
        clear.update("清空", "确认清空 $loose 项", loose > 0)

        val all = if (lane == Lane.INBOX) inbox else outbox
        // An empty list starts over, so a forgotten filter never hides the next arrival.
        if (all.isEmpty()) filters.reset(silent = true)
        filters.visibility = if (all.isEmpty()) GONE else VISIBLE
        filters.update(all.count { it.finished })
        val query = filters.query
        val current = all.filter { filters.shelf.holds(it) && it.matches(query, state.omniPack, state.packs[it.sha256]) }
            .sortedWith(compareByDescending<DropItem> { it.pinned }.thenByDescending { it.createdAt })
        val visible = current.take(shownLimit)
        val ids = visible.mapTo(hashSetOf()) { it.id }
        cards.keys.retainAll(ids)
        grid.arrange(visible.map { item ->
            cards.getOrPut(item.id) { ItemCard(context, actions, ::fly) }
                .apply { bind(item, now, state.packs[item.sha256], state.omniPack) }
        })
        lastAgeRefresh = now
        more.visibility = if (current.size > visible.size) VISIBLE else GONE

        val nothing = current.isEmpty()
        empty.visibility = if (nothing) VISIBLE else GONE
        scroll.visibility = if (nothing) GONE else VISIBLE
        if (!nothing) return
        val compact = docked == false
        val filtered = all.isNotEmpty()
        resetFilters.visibility = if (filtered) VISIBLE else GONE
        if (filtered) {
            emptyArt.visibility = if (compact) GONE else VISIBLE
            emptyAction.visibility = GONE
            emptyTitle.show("没有符合条件的内容")
            emptyHint.show("换个类型或关键词试试")
            return
        }
        emptyArt.visibility = if (compact && lane == Lane.INBOX) GONE else VISIBLE
        emptyTitle.show(if (lane == Lane.INBOX) "托盘还空着" else "没有等电脑取回的内容")
        emptyHint.show(if (lane == Lane.INBOX) "从电脑发来的文字、链接和文件会出现在这里\n也可以把内容直接拖进这个窗口，发到电脑"
            else "点卡片上的“甩回”，或把内容拖进这个窗口\n电脑运行 pico-drop pull 就能取走")
        emptyAction.visibility = if (compact && lane == Lane.INBOX) VISIBLE else GONE
    }

    private fun refreshAges(now: Long) {
        lastAgeRefresh = now
        cards.values.forEach { it.bind(it.item, now) }
    }

    private fun styleTab(view: android.widget.TextView, name: String, count: Int, selected: Boolean) {
        view.show(if (count > 0) "$name $count" else name)
        if (view.isSelected == selected && view.background != null) return
        view.isSelected = selected
        view.setTextColor(if (selected) Ink.PRIMARY else Ink.SECONDARY)
        view.background = context.plate(if (selected) 0x21FFFFFF else 0, 24f)
    }

    /** The artwork leaps from its card into the outbox tab. Purely decorative. */
    private fun fly(card: ItemCard) {
        if (!isShown || !ValueAnimator.areAnimatorsEnabled()) return
        val from = Rect(0, 0, card.art.width, card.art.height)
        offsetDescendantRectToMyCoords(card.art, from)
        val to = Rect(0, 0, outboxTab.width, outboxTab.height)
        offsetDescendantRectToMyCoords(outboxTab, to)
        val ghost = KindArt(context)
        ghost.measure(MeasureSpec.makeMeasureSpec(from.width(), MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(from.height(), MeasureSpec.EXACTLY))
        ghost.layout(from.left, from.top, from.right, from.bottom)
        ghost.bind(Look.of(card.item.kind))
        overlay.add(ghost)
        ghost.animate().translationX(to.exactCenterX() - from.exactCenterX())
            .translationY(to.exactCenterY() - from.exactCenterY())
            .scaleX(0.15f).scaleY(0.15f).rotation(14f).alpha(0.2f)
            .setDuration(520).setInterpolator(android.view.animation.AccelerateDecelerateInterpolator())
            .withEndAction {
                overlay.remove(ghost)
                outboxTab.animate().scaleX(1.1f).scaleY(1.1f).setDuration(110).withEndAction {
                    outboxTab.animate().scaleX(1f).scaleY(1f).setDuration(240).setInterpolator(EaseOut).start()
                }.start()
            }.start()
    }

    override fun onDragEvent(event: DragEvent): Boolean = when (event.action) {
        DragEvent.ACTION_DRAG_STARTED -> {
            overlayView.set(DropOverlay.READY)
            true
        }
        DragEvent.ACTION_DRAG_ENTERED -> {
            overlayView.set(DropOverlay.HOVER)
            true
        }
        DragEvent.ACTION_DRAG_LOCATION -> true
        DragEvent.ACTION_DRAG_EXITED -> {
            overlayView.set(DropOverlay.READY)
            true
        }
        DragEvent.ACTION_DROP -> {
            overlayView.set(DropOverlay.IDLE)
            accept(event.clipData)
        }
        DragEvent.ACTION_DRAG_ENDED -> {
            overlayView.set(DropOverlay.IDLE)
            true
        }
        else -> false
    }

    private fun accept(clip: ClipData?): Boolean {
        var sent = 0
        var tooLong = false
        fun text(value: String) {
            if (value.isBlank()) return
            if (fitsLimit(value)) {
                actions.sendText(value)
                sent++
            } else tooLong = true
        }
        for (index in 0 until (clip?.itemCount ?: 0)) {
            val item = clip!!.getItemAt(index)
            val uri = item.uri
            when (uri?.scheme?.lowercase()) {
                // Only provider-backed URIs are readable under a drag grant; raw file paths are refused.
                "content" -> {
                    actions.sendUri(uri)
                    sent++
                }
                "http", "https" -> text(uri.toString())
                else -> text(item.text?.toString().orEmpty())
            }
        }
        if (tooLong) notify("文字超过 64 KB，请改用文件发送")
        else if (sent == 0) notify("没有可以发送的内容")
        return sent > 0
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        syncTicker()
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(ticker)
        super.onDetachedFromWindow()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        syncTicker()
    }

    private fun syncTicker() {
        removeCallbacks(ticker)
        if (isAttachedToWindow && windowVisibility == VISIBLE) ticker.run()
    }

    private companion object {
        const val PAGE = 60
        const val REPEAT_TIME = 10_000L
    }
}

/** Window-wide drop affordance: a soft white rim while a drag is in flight, a full target on hover. */
internal class DropOverlay(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var level = IDLE
    private var goal = IDLE
    private var animator: ValueAnimator? = null
    private var wash: Shader? = null

    init {
        visibility = GONE
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun set(target: Float) {
        animator?.cancel()
        goal = target
        if (target > IDLE) visibility = VISIBLE
        if (!ValueAnimator.areAnimatorsEnabled()) {
            update(target)
            return
        }
        animator = ValueAnimator.ofFloat(level, target).apply {
            duration = 240
            interpolator = EaseOut
            addUpdateListener { update(it.animatedValue as Float) }
            start()
        }
    }

    private fun update(value: Float) {
        level = value
        if (value <= IDLE && goal <= IDLE) visibility = GONE
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        wash = LinearGradient(0f, 0f, w.toFloat(), h.toFloat(), 0xFF1B1B1C.toInt(), 0xFF0C0C0E.toInt(), Shader.TileMode.CLAMP)
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val hover = ((level - READY) / (HOVER - READY)).coerceIn(0f, 1f)
        val ready = (level / READY).coerceIn(0f, 1f)
        paint.style = Paint.Style.FILL
        paint.color = -1
        paint.shader = wash
        paint.alpha = (hover * 255).toInt()
        canvas.drawRoundRect(0f, 0f, w, h, dp(40f), dp(40f), paint)
        paint.shader = null

        val inset = dp(1f) + dp(17f) * hover
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = dp(1.5f)
        paint.color = Ink.ACCENT.withAlpha(ready * (0.62f - 0.34f * hover))
        canvas.drawRoundRect(inset, inset, w - inset, h - inset, dp(40f) - inset / 2, dp(40f) - inset / 2, paint)
        if (hover <= 0f) return

        val cx = w / 2
        val cy = h / 2 - dp(36f)
        paint.style = Paint.Style.FILL
        for (ring in 3 downTo 1) {
            paint.color = Ink.ACCENT.withAlpha(0.035f * hover)
            canvas.drawCircle(cx, cy, dp(36f + ring * 26f) * (0.7f + 0.3f * hover), paint)
        }
        paint.color = Ink.ACCENT.withAlpha(hover)
        canvas.drawCircle(cx, cy, dp(38f), paint)
        paint.color = Ink.DEEP.withAlpha(hover)
        Glyph.THROW.draw(canvas, cx - dp(15f), cy - dp(15f), dp(30f), paint, dp(1.75f))

        paint.style = Paint.Style.FILL
        paint.textAlign = Paint.Align.CENTER
        paint.typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
        val sp = android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP, 1f, resources.displayMetrics)
        paint.textSize = 26 * sp
        paint.color = Ink.PRIMARY.withAlpha(hover)
        canvas.drawText("松手，甩到电脑", cx, cy + dp(158f), paint)
        paint.textSize = 15 * sp
        paint.color = Ink.PRIMARY.withAlpha(0.72f * hover)
        canvas.drawText("支持文件、图片、文字和链接", cx, cy + dp(190f), paint)
    }

    companion object {
        const val IDLE = 0f
        const val READY = 1f
        const val HOVER = 2f
    }
}

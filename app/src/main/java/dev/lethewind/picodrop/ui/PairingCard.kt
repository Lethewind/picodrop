package dev.lethewind.picodrop.ui

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.core.graphics.ColorUtils
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.common.BitMatrix
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import dev.lethewind.picodrop.Pairing
import dev.lethewind.picodrop.TrayActions
import kotlin.math.floor

internal const val CODE_LIFETIME = 5 * 60_000L

/** Encodes the address verbatim. The pairing code is deliberately never passed in. */
internal class QrView(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var matrix: BitMatrix? = null
    private var address: String? = null

    init { background = Smoke(dp(20f), 0xFFEDEEF1.toInt(), 0xFFE4E6EA.toInt(), dp(1f), lift = true) }

    fun encode(value: String) {
        if (address == value) return
        address = value
        matrix = value.takeIf { it.isNotBlank() }?.let {
            runCatching {
                QRCodeWriter().encode(it, BarcodeFormat.QR_CODE, 0, 0,
                    mapOf(EncodeHintType.MARGIN to 0, EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M))
            }.getOrNull()
        }
        contentDescription = if (matrix == null) "二维码尚未就绪" else "访问地址二维码，$value"
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val code = matrix
        if (code == null) {
            paint.color = 0x66141518
            val size = dp(44f)
            Glyph.GLOBE.draw(canvas, (width - size) / 2, (height - size) / 2, size, paint)
            return
        }
        // Whole-pixel cells and a quiet zone of at least four modules keep the soft dots easy to scan.
        val cell = floor(width / (code.width + 8f)).coerceAtLeast(1f)
        val left = floor((width - cell * code.width) / 2)
        val top = floor((height - cell * code.height) / 2)
        paint.style = Paint.Style.FILL
        paint.color = MODULE
        val last = code.width - FINDER
        for (y in 0 until code.height) for (x in 0 until code.width) {
            val finder = (x < FINDER && y < FINDER) || (x >= last && y < FINDER) || (x < FINDER && y >= last)
            if (code[x, y] && !finder) {
                canvas.drawCircle(left + (x + 0.5f) * cell, top + (y + 0.5f) * cell, cell * 0.47f, paint)
            }
        }
        finder(canvas, left, top, cell)
        finder(canvas, left + last * cell, top, cell)
        finder(canvas, left, top + last * cell, cell)
    }

    /** The three locator marks keep their exact 1:1:3:1:1 rhythm; only their corners are softened. */
    private fun finder(canvas: Canvas, x: Float, y: Float, cell: Float) {
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = cell
        canvas.drawRoundRect(x + cell / 2, y + cell / 2, x + cell * 6.5f, y + cell * 6.5f, cell * 1.6f, cell * 1.6f, paint)
        paint.style = Paint.Style.FILL
        canvas.drawRoundRect(x + cell * 2, y + cell * 2, x + cell * 5, y + cell * 5, cell, cell, paint)
    }

    private companion object {
        const val FINDER = 7
        const val MODULE = 0xFF141518.toInt()
    }
}

/** Six light figures over hairlines; the row reads as a single value to accessibility services. */
internal class CodeView(context: Context) : LinearLayout(context) {
    private val digits = List(6) {
        context.label(34f).apply { typeface = Typeface.create("sans-serif-light", Typeface.NORMAL) }
    }
    private val rule = Paint()

    init {
        digits.forEachIndexed { index, view ->
            view.gravity = Gravity.CENTER
            view.fontFeatureSettings = "tnum"
            view.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            addView(view, LayoutParams(0, -1, 1f).apply { marginStart = dp(if (index == 0) 0 else if (index == 3) 22 else 10) })
        }
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        setWillNotDraw(false)
    }

    override fun onDraw(canvas: Canvas) {
        rule.color = if (shown.isNullOrEmpty()) 0x1FFFFFFF else 0x3DFFFFFF
        digits.forEach { canvas.drawRect(it.left.toFloat(), height - dp(1f), it.right.toFloat(), height.toFloat(), rule) }
    }

    private var shown: String? = null
    fun show(code: String?) {
        val value = code.orEmpty()
        if (shown == value) return
        val animate = shown != null && isShown && ValueAnimator.areAnimatorsEnabled()
        shown = value
        invalidate()
        digits.forEachIndexed { index, view ->
            view.show(value.getOrNull(index)?.toString() ?: "–")
            view.setTextColor(if (value.isEmpty()) 0x66FFFFFF else Ink.PRIMARY)
            if (animate) {
                view.alpha = 0f
                view.translationY = dp(10f)
                view.animate().alpha(1f).translationY(0f).setStartDelay(index * 35L).setDuration(300).setInterpolator(EaseOut).start()
            }
        }
        contentDescription = if (value.isEmpty()) "没有可用的配对码" else "配对码 " + value.toList().joinToString(" ")
    }
}

internal class CountdownRing(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private var fraction = 0f
    private var color = Ink.ACCENT

    fun set(fraction: Float, color: Int) {
        if (this.fraction == fraction && this.color == color) return
        this.fraction = fraction
        this.color = color
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        paint.strokeWidth = dp(1.75f)
        val inset = dp(1.5f)
        paint.color = 0x24FFFFFF
        canvas.drawArc(inset, inset, width - inset, height - inset, 0f, 360f, false, paint)
        paint.color = color
        if (fraction > 0) canvas.drawArc(inset, inset, width - inset, height - inset, -90f, 360 * fraction, false, paint)
    }
}

internal class Toggle(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var on = false
    private var position = 0f
    private var animator: ValueAnimator? = null

    fun set(value: Boolean) {
        if (on == value) return
        on = value
        animator?.cancel()
        if (isShown && ValueAnimator.areAnimatorsEnabled()) {
            animator = ValueAnimator.ofFloat(position, if (value) 1f else 0f).apply {
                duration = 220
                interpolator = EaseOut
                addUpdateListener { position = it.animatedValue as Float; invalidate() }
                start()
            }
        } else {
            position = if (value) 1f else 0f
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        val h = height.toFloat()
        paint.color = 0x2EFFFFFF
        canvas.drawRoundRect(0f, 0f, width.toFloat(), h, h / 2, h / 2, paint)
        paint.color = Ink.ACCENT.withAlpha(position)
        canvas.drawRoundRect(0f, 0f, width.toFloat(), h, h / 2, h / 2, paint)
        paint.color = ColorUtils.blendARGB(Ink.PRIMARY, Ink.DEEP, position)
        canvas.drawCircle(h / 2 + (width - h) * position, h / 2, h / 2 - dp(3f), paint)
    }
}

@SuppressLint("ViewConstructor")
internal class PairingCard(context: Context, actions: TrayActions, onClose: () -> Unit) : FrameLayout(context) {
    private val qr = QrView(context)
    private val address = context.label(14f, Ink.PRIMARY, lines = 2).apply { gravity = Gravity.CENTER }
    private val paired = context.label(13f, Ink.SECONDARY)
    private val code = CodeView(context)
    private val ring = CountdownRing(context)
    private val remaining = context.label(14f, Ink.SECONDARY).apply { fontFeatureSettings = "tnum" }
    private val renew = context.pill("重新生成", Glyph.REFRESH, Tone.ACCENT) { actions.newCode() }
    private val revokeView = context.pill("撤销全部", Glyph.REVOKE, Tone.QUIET) {}
    private val revoke = ConfirmPill(revokeView, Glyph.REVOKE).apply { action = actions::revokeAll }
    private val toggle = Toggle(context)
    private var pairing = Pairing()
    private val expiryHint = context.label(13f, Ink.TERTIARY)
    private val expiry = switchRow(context) { pairing.autoExpire }
    private var omniPacks = true
    private val packToggle = Toggle(context)
    private val packHint = context.label(13f, Ink.TERTIARY)
    private val packRow = switchRow(context) { omniPacks }
    private val close = context.iconButton(Glyph.CLOSE, "关闭", onClose)
    private val body = LinearLayout(context)
    private val scan = LinearLayout(context)
    private val access = LinearLayout(context)
    private val headline = LinearLayout(context)
    private var floating: Boolean? = null

    init {
        isClickable = true // Taps on the card must not reach the scrim underneath.
        headline.gravity = Gravity.CENTER_VERTICAL
        headline.minimumHeight = dp(48)
        headline.addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(context.label(20f, medium = true).apply { text = "连接电脑" })
            addView(paired, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        }, LinearLayout.LayoutParams(0, -2, 1f))
        headline.addView(close, LinearLayout.LayoutParams(dp(48), dp(48)))

        scan.clipChildren = false
        body.clipChildren = false
        scan.orientation = LinearLayout.VERTICAL
        scan.gravity = Gravity.CENTER_HORIZONTAL
        scan.addView(qr)
        scan.addView(address, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(18) })
        scan.addView(context.label(13f, Ink.TERTIARY).apply {
            text = "扫码或在浏览器打开，再输入配对码"
            gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })

        fillSwitch(expiry, "授权自动过期", expiryHint, toggle) { actions.autoExpire(!pairing.autoExpire) }
        fillSwitch(packRow, "知识包直达 OmniRead", packHint, packToggle) { actions.omniPack(!omniPacks) }

        access.orientation = LinearLayout.VERTICAL
        access.addView(code, LinearLayout.LayoutParams(-1, dp(56)))
        access.addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(ring, LinearLayout.LayoutParams(dp(16), dp(16)))
            addView(remaining, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(10) })
        }, LinearLayout.LayoutParams(-1, dp(24)).apply { topMargin = dp(16) })
        access.addView(LinearLayout(context).apply {
            addView(renew, LinearLayout.LayoutParams(0, dp(48), 1f))
            addView(revokeView, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginStart = dp(8) })
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(18) })
        access.addView(expiry, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
        access.addView(packRow, LinearLayout.LayoutParams(-1, -2))

        body.addView(scan)
        body.addView(access)
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(28), dp(22), dp(28), dp(22))
            addView(headline, LinearLayout.LayoutParams(-1, -2))
            addView(body, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(20) })
        }
        addView(ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = OVER_SCROLL_NEVER
            addView(content)
        }, LayoutParams(-1, -2, Gravity.CENTER_VERTICAL))
        arrange(false)
    }

    private fun switchRow(context: Context, checked: () -> Boolean) = object : LinearLayout(context) {
        override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(info)
            info.className = "android.widget.Switch"
            info.isCheckable = true
            @Suppress("DEPRECATION")
            info.isChecked = checked()
        }
    }

    private fun fillSwitch(row: LinearLayout, title: String, hint: View, switch: Toggle, onClick: () -> Unit) {
        row.gravity = Gravity.CENTER_VERTICAL
        row.minimumHeight = dp(60)
        row.setPadding(0, dp(8), 0, dp(8))
        row.background = context.plate(0, 18f)
        row.isClickable = true
        row.isFocusable = true
        row.setOnClickListener { onClick() }
        row.addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(context.label(15f).apply { text = title })
            addView(hint, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(5) })
        }, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(switch, LinearLayout.LayoutParams(dp(46), dp(28)).apply { marginStart = dp(10) })
    }

    /** Docked cards stack vertically; the floating compact card puts the code beside the QR. */
    fun arrange(float: Boolean) {
        if (floating == float) return
        floating = float
        close.visibility = if (float) VISIBLE else GONE
        body.orientation = if (float) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        body.gravity = if (float) Gravity.CENTER_VERTICAL else Gravity.TOP
        val side = dp(if (float) 184 else 200)
        qr.layoutParams = LinearLayout.LayoutParams(side, side)
        scan.layoutParams = LinearLayout.LayoutParams(if (float) dp(232) else -1, -2)
        access.layoutParams = LinearLayout.LayoutParams(if (float) 0 else -1, -2, if (float) 1f else 0f).apply {
            if (float) marginStart = dp(26) else topMargin = dp(26)
        }
        background = if (float) Smoke(dp(32f), 0xFC1D1E22.toInt(), 0xFC121317.toInt(), dp(1f), ambient = true, lift = true)
            else Smoke(dp(32f), 0x12FFFFFF, 0x08FFFFFF, dp(1f), lift = true)
    }

    fun render(url: String, next: Pairing, now: Long, packs: Boolean = true) {
        pairing = next
        omniPacks = packs
        packToggle.set(packs)
        packHint.show(if (packs) ".omnipack 校验后交给 OmniRead" else ".omnipack 按普通文件处理")
        qr.encode(url)
        address.show(url.ifBlank { "正在获取局域网地址" })
        paired.show(if (next.pairedCount > 0) "已授权 ${next.pairedCount} 台设备" else "还没有授权设备")
        paired.setTextColor(if (next.pairedCount > 0) Ink.SECONDARY else Ink.TERTIARY)
        revoke.update("撤销全部", "确认撤销", next.pairedCount > 0)
        toggle.set(next.autoExpire)
        expiryHint.show(if (next.autoExpire) "新授权 24 小时后失效" else "新授权长期有效，直到撤销")
        tick(now)
    }

    /** An expired code disappears on the next tick, without waiting for the service. */
    fun tick(now: Long) {
        val left = pairing.expiresAt - now
        val live = pairing.code.isNotEmpty() && left > 0
        code.show(pairing.code.takeIf { live })
        val warm = left <= 60_000
        ring.set(if (live) (left.toFloat() / CODE_LIFETIME).coerceAtMost(1f) else 0f, if (warm) Ink.WARM else Ink.ACCENT)
        val seconds = (left + 999) / 1000
        remaining.setTextColor(if (live && warm) Ink.WARM else Ink.SECONDARY)
        remaining.show(when {
            live -> "%d:%02d 后过期，只能用一次".format(seconds / 60, seconds % 60)
            pairing.code.isNotEmpty() -> "配对码已过期"
            else -> "需要新的配对码才能再连一台"
        })
        renew.show(if (live) "重新生成" else "生成新码")
    }
}

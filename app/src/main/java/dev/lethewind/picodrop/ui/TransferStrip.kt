package dev.lethewind.picodrop.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import dev.lethewind.picodrop.Lane
import dev.lethewind.picodrop.Transfer

/** A 3dp thread of white light with a faint warm bloom at its head. The view is taller to hold the bloom. */
internal class ProgressTrack(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var value = 0f
    private var target = -1f
    private val matrix = Matrix()
    private val tint = LinearGradient(0f, 0f, 1f, 0f, 0x7AF5F5F7, 0xFFFFFFFF.toInt(), Shader.TileMode.CLAMP)
    private val bloom = RadialGradient(0f, 0f, 1f, intArrayOf(0x57FFEFD9, 0x1FFFEFD9, 0x00FFEFD9),
        floatArrayOf(0f, 0.4f, 1f), Shader.TileMode.CLAMP)
    private val sweep = LinearGradient(0f, 0f, 1f, 0f,
        intArrayOf(0x00FFFFFF, 0x8CFFFFFF.toInt(), 0x00FFFFFF), null, Shader.TileMode.CLAMP)
    private var animator: ValueAnimator? = null

    fun set(fraction: Float) {
        if (fraction == target) return
        val first = target < 0
        target = fraction
        animator?.cancel()
        if (first || !ValueAnimator.areAnimatorsEnabled()) {
            value = fraction
            invalidate()
        } else animator = ValueAnimator.ofFloat(value, fraction).apply {
            duration = 420
            interpolator = EaseOut
            addUpdateListener { value = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val middle = height / 2f
        val half = dp(1.5f)
        val top = middle - half
        val bottom = middle + half
        paint.shader = null
        paint.color = 0x1FFFFFFF
        canvas.drawRoundRect(0f, top, w, bottom, half, half, paint)
        val end = (w * value).coerceAtLeast(half * 2)
        paint.color = -1
        // Wide and shallow, so the light spreads along the thread rather than forming a ball.
        matrix.setScale(dp(34f), middle)
        matrix.postTranslate(end - dp(6f), middle)
        bloom.setLocalMatrix(matrix)
        paint.shader = bloom
        canvas.drawRect((end - dp(40f)).coerceAtLeast(0f), 0f, (end + dp(28f)).coerceAtMost(w), height.toFloat(), paint)
        matrix.setScale(end, 1f)
        tint.setLocalMatrix(matrix)
        paint.shader = tint
        canvas.drawRoundRect(0f, top, end, bottom, half, half, paint)
        if (!ValueAnimator.areAnimatorsEnabled() || value >= 1f) return
        // A light sweep shows the transfer is alive between byte updates.
        val head = (SystemClock.uptimeMillis() % 1600) / 1600f * (end + dp(80f)) - dp(80f)
        matrix.setScale(dp(80f), 1f)
        matrix.postTranslate(head, 0f)
        sweep.setLocalMatrix(matrix)
        paint.shader = sweep
        canvas.drawRoundRect(0f, top, end, bottom, half, half, paint)
        postInvalidateOnAnimation()
    }
}

private class TransferRow(context: Context) : LinearLayout(context) {
    private val icon = ImageView(context).apply { scaleType = ImageView.ScaleType.CENTER }
    private val name = context.label(14f).apply { ellipsize = android.text.TextUtils.TruncateAt.MIDDLE }
    private val amount = context.label(13f, Ink.SECONDARY).apply { fontFeatureSettings = "tnum" }
    private val track = ProgressTrack(context)
    private var lane: Lane? = null

    init {
        gravity = Gravity.CENTER_VERTICAL
        addView(icon, LayoutParams(dp(24), dp(24)))
        addView(LinearLayout(context).apply {
            orientation = VERTICAL
            addView(LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(name, LayoutParams(0, -2, 1f))
                addView(amount, LayoutParams(-2, -2).apply { marginStart = dp(12) })
            })
            addView(track, LayoutParams(-1, dp(15)).apply { topMargin = dp(4) })
        }, LayoutParams(0, -2, 1f).apply { marginStart = dp(16) })
    }

    fun bind(next: Transfer) {
        val incoming = next.lane == Lane.INBOX
        if (lane != next.lane) {
            lane = next.lane
            icon.setImageDrawable(GlyphDrawable(if (incoming) Glyph.DOWN else Glyph.UP, Ink.SECONDARY, dp(20), dp(1.5f)))
        }
        val fraction = if (next.total <= 0) 0f else (next.bytes.toDouble() / next.total).coerceIn(0.0, 1.0).toFloat()
        val bytes = if (next.total > 0) next.bytes.coerceIn(0, next.total) else 0
        name.show(next.name)
        amount.show("${sizeLabel(bytes)} / ${sizeLabel(next.total)} · ${(fraction * 100).toInt()}%")
        track.set(fraction)
        contentDescription = "${if (incoming) "正在接收" else "电脑正在取回"} ${next.name}，${(fraction * 100).toInt()}%"
    }
}

/** Keyed rows: byte updates only move the bar and rewrite one label. */
internal class TransferStrip(context: Context) : LinearLayout(context) {
    private val rows = LinkedHashMap<String, TransferRow>()
    private val more = context.label(13f, Ink.TERTIARY).apply { gravity = Gravity.CENTER; visibility = GONE }
    private var latest = emptyList<Transfer>()
    var limit = 3
        set(value) {
            if (field == value) return
            field = value
            render(latest)
        }

    init {
        orientation = VERTICAL
        visibility = GONE
        setPadding(dp(20), dp(16), dp(22), dp(12))
        background = Smoke(dp(26f), 0x14FFFFFF, 0x0AFFFFFF, dp(1f))
        addView(more, LayoutParams(-1, -2).apply { topMargin = dp(10) })
    }

    fun render(transfers: List<Transfer>) {
        latest = transfers
        val visible = transfers.take(limit)
        val ids = visible.mapTo(hashSetOf()) { it.id }
        rows.keys.filterNot { it in ids }.forEach { removeView(rows.remove(it)) }
        visible.forEach { transfer ->
            rows.getOrPut(transfer.id) {
                TransferRow(context).also {
                    addView(it, childCount - 1, LayoutParams(-1, dp(38)))
                    if (ValueAnimator.areAnimatorsEnabled()) {
                        it.alpha = 0f
                        it.animate().alpha(1f).setDuration(260).start()
                    }
                }
            }.bind(transfer)
        }
        rows.values.forEachIndexed { index, row ->
            val margin = if (index == 0) 0 else dp(10)
            val params = row.layoutParams as LayoutParams
            if (params.topMargin != margin) row.layoutParams = params.apply { topMargin = margin }
        }
        val hidden = transfers.size - visible.size
        more.visibility = if (hidden > 0) VISIBLE else GONE
        more.show("另有 $hidden 个正在传输")
        visibility = if (transfers.isEmpty()) GONE else VISIBLE
    }
}

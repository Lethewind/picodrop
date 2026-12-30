package dev.lethewind.picodrop.ui

import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.animation.StateListAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.view.animation.PathInterpolator
import android.widget.ImageView
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.roundToInt

/**
 * Shared visual vocabulary. Everything here is plain android.view so both flavors can use it.
 * The skeleton is colourless: smoke, warm white and ink. Hue is reserved for [Look]'s small dots.
 */
internal object Ink {
    const val PRIMARY = 0xFFF5F5F7.toInt()
    const val SECONDARY = 0xB8F5F5F7.toInt()
    const val TERTIARY = 0x94F5F5F7.toInt()
    const val ACCENT = 0xFFF5F5F7.toInt()
    const val DEEP = 0xFF0D0E11.toInt()
    const val WARM = 0xFFDCC8A4.toInt()
    const val DANGER = 0xFFE3AFA6.toInt()
    const val READY = 0xFFA9BCAE.toInt()
    const val WELL = 0x0FFFFFFF
    const val PLATE = 0x17FFFFFF
}

internal val EaseOut = PathInterpolator(0.16f, 1f, 0.3f, 1f)

internal fun Context.dp(value: Float): Float = value * resources.displayMetrics.density
internal fun Context.dp(value: Int): Int = dp(value.toFloat()).roundToInt()
internal fun View.dp(value: Float): Float = context.dp(value)
internal fun View.dp(value: Int): Int = context.dp(value)

internal fun Int.withAlpha(alpha: Float): Int =
    (this and 0xFFFFFF) or ((alpha.coerceIn(0f, 1f) * 255).roundToInt() shl 24)

internal fun Context.label(size: Float, color: Int = Ink.PRIMARY, medium: Boolean = false, lines: Int = 1) =
    TextView(this).apply {
        textSize = size
        setTextColor(color)
        includeFontPadding = false
        typeface = Typeface.create(if (medium) "sans-serif-medium" else "sans-serif", Typeface.NORMAL)
        maxLines = lines
        // Latin-only and mixed labels share one line box, so neighbours sit on the same baseline.
        if (lines == 1) isFallbackLineSpacing = false
        ellipsize = android.text.TextUtils.TruncateAt.END
    }

internal fun TextView.show(value: CharSequence) {
    if (!android.text.TextUtils.equals(text, value)) text = value
}

/** Borderless rounded plate with a hover, focus and press response. */
internal fun Context.plate(color: Int, radius: Float): RippleDrawable {
    val shape = GradientDrawable().apply { setColor(color); cornerRadius = dp(radius) }
    return RippleDrawable(ColorStateList.valueOf(0x24FFFFFF), shape, mask(radius))
}

/** The same response on its own, for a view whose surface is drawn by [Smoke]. */
internal fun Context.sheen(radius: Float) = RippleDrawable(ColorStateList.valueOf(0x14FFFFFF), null, mask(radius))

private fun Context.mask(radius: Float) = GradientDrawable().apply { setColor(Color.WHITE); cornerRadius = dp(radius) }

/** Gentle lift that follows gaze or pointer hover, then settles under a press. */
internal fun View.springy(hover: Float = 1.03f, press: Float = 0.96f) {
    fun scale(value: Float, time: Long) = AnimatorSet().apply {
        playTogether(
            ObjectAnimator.ofFloat(null, View.SCALE_X, value), ObjectAnimator.ofFloat(null, View.SCALE_Y, value)
        )
        duration = time
        interpolator = EaseOut
    }
    stateListAnimator = StateListAnimator().apply {
        addState(intArrayOf(android.R.attr.state_pressed, android.R.attr.state_enabled), scale(press, 90))
        addState(intArrayOf(android.R.attr.state_hovered, android.R.attr.state_enabled), scale(hover, 220))
        addState(intArrayOf(), scale(1f, 260))
    }
}

/** QUIET has no plate until it is looked at; ACCENT is the one white capsule in its group. */
internal enum class Tone { QUIET, PLAIN, ACCENT, DANGER }

/** A capsule whose icon and label stay centred as one group at any width. */
@SuppressLint("AppCompatCustomView")
internal class Pill(context: Context) : TextView(context) {
    private var glyph: Glyph? = null
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val side = dp(17f)
    private val space = dp(8f)

    init {
        textSize = 15f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        includeFontPadding = false
        gravity = Gravity.CENTER
        maxLines = 1
        minHeight = dp(48)
        minWidth = dp(64)
        isClickable = true
        isFocusable = true
        accessibilityDelegate = ButtonRole
        springy()
    }

    fun style(tone: Tone, next: Glyph?) {
        glyph = next
        val color = when (tone) {
            Tone.QUIET -> Ink.SECONDARY
            Tone.PLAIN -> Ink.PRIMARY
            Tone.ACCENT -> Ink.DEEP
            Tone.DANGER -> Ink.DANGER
        }
        setTextColor(color)
        paint.color = color
        background = context.plate(
            when (tone) {
                Tone.QUIET -> Color.TRANSPARENT
                Tone.PLAIN -> Ink.PLATE
                Tone.ACCENT -> Ink.ACCENT
                Tone.DANGER -> Ink.DANGER.withAlpha(0.14f)
            }, 24f
        )
        val edge = dp(if (tone == Tone.QUIET) 12 else 18)
        setPadding(edge + if (next == null) 0 else (side + space).roundToInt(), 0, edge, 0)
    }

    /** Quietens the label and icon together, leaving the plate as it is. */
    fun fade(color: Int) {
        setTextColor(color)
        paint.color = color
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val text = layout ?: return
        val left = paddingLeft + text.getLineLeft(0) - space - side
        glyph?.draw(canvas, left, (height - side) / 2, side, paint)
    }
}

internal fun Context.pill(text: String, glyph: Glyph? = null, tone: Tone = Tone.PLAIN, onClick: () -> Unit) =
    Pill(this).apply {
        style(tone, glyph)
        show(text)
        setOnClickListener { onClick() }
    }

/** Fades content into the glass at whichever edge still has more to scroll. */
internal class FadeScroll(context: Context) : ScrollView(context) {
    private val top = Paint().apply { blendMode = BlendMode.DST_OUT }
    private val bottom = Paint().apply { blendMode = BlendMode.DST_OUT }
    private val reach = dp(28f)

    init {
        isVerticalScrollBarEnabled = false
        overScrollMode = OVER_SCROLL_NEVER
        top.shader = LinearGradient(0f, 0f, 0f, reach, Color.BLACK, 0, Shader.TileMode.CLAMP)
        bottom.shader = LinearGradient(0f, 0f, 0f, reach, 0, Color.BLACK, Shader.TileMode.CLAMP)
    }

    override fun draw(canvas: Canvas) {
        val above = canScrollVertically(-1)
        val below = canScrollVertically(1)
        if (!above && !below) return super.draw(canvas)
        val y = scrollY.toFloat()
        val w = width.toFloat()
        val layer = canvas.saveLayer(0f, y, w, y + height, null)
        super.draw(canvas)
        if (above) {
            canvas.translate(0f, y)
            canvas.drawRect(0f, 0f, w, reach, top)
            canvas.translate(0f, -y)
        }
        if (below) {
            canvas.translate(0f, y + height - reach)
            canvas.drawRect(0f, 0f, w, reach, bottom)
        }
        canvas.restoreToCount(layer)
    }
}

internal fun Context.iconButton(glyph: Glyph, name: String, onClick: () -> Unit) = ImageView(this).apply {
    scaleType = ImageView.ScaleType.CENTER
    setImageDrawable(GlyphDrawable(glyph, Ink.SECONDARY, dp(19)))
    background = plate(Color.TRANSPARENT, 24f)
    contentDescription = name
    tooltipText = name
    isClickable = true
    isFocusable = true
    accessibilityDelegate = ButtonRole
    springy(1.06f, 0.92f)
    setOnClickListener { onClick() }
}

internal object ButtonRole : View.AccessibilityDelegate() {
    override fun onInitializeAccessibilityNodeInfo(host: View, info: android.view.accessibility.AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(host, info)
        info.className = "android.widget.Button"
    }
}

/** A destructive button that asks once more in place, instead of opening a dialog. */
internal class ConfirmPill(private val view: Pill, private val glyph: Glyph) {
    private var idle = ""
    private var question = ""
    private var armed = false
    private val disarm = Runnable { arm(false) }
    var action: () -> Unit = {}

    init {
        view.setOnClickListener {
            if (armed) {
                arm(false)
                action()
            } else arm(true)
        }
        arm(false)
    }

    fun update(idle: String, question: String, enabled: Boolean) {
        // A changed scope invalidates a pending confirmation.
        val reset = armed && (question != this.question || !enabled)
        this.idle = idle
        this.question = question
        view.isEnabled = enabled
        view.alpha = if (enabled) 1f else 0.45f
        if (reset) arm(false) else view.show(if (armed) question else idle)
    }

    private fun arm(value: Boolean) {
        view.removeCallbacks(disarm)
        armed = value
        view.style(if (value) Tone.DANGER else Tone.QUIET, glyph)
        view.show(if (value) question else idle)
        if (value) view.postDelayed(disarm, 3500)
    }
}

/** Static grain, at most about two percent deep. It breaks up gradient banding and takes the plastic off the glass. */
private val grain: BitmapShader by lazy(LazyThreadSafetyMode.NONE) {
    val side = 192
    val random = java.util.Random(7)
    val pixels = IntArray(side * side) {
        val value = random.nextGaussian() * 0.012
        (if (value > 0) 0xFFFFFF else 0) or ((kotlin.math.abs(value) * 255).roundToInt().coerceAtMost(8) shl 24)
    }
    BitmapShader(Bitmap.createBitmap(pixels, side, side, Bitmap.Config.ARGB_8888), Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
}

/**
 * Smoked glass. Light falls from the top left at 45 degrees, so the rim is bright there and all but
 * gone at the bottom right. [ambient] marks a window body: it adds the room's soft reflections and the
 * grain, which then shows through every translucent pane above it. [lift] adds a layered shadow.
 */
internal class Smoke(
    private val radius: Float, private val top: Int, private val bottom: Int, private val density: Float,
    private val ambient: Boolean = false, private val lift: Boolean = false, private val rimLight: Float = 0.20f
) : Drawable() {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bounce = Paint(Paint.ANTI_ALIAS_FLAG)
    private val noise = Paint(Paint.ANTI_ALIAS_FLAG).apply { shader = grain }
    private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = density }
    private val shades = if (!lift) emptyList() else listOf(shade(1f, 3f, 0.22f), shade(10f, 22f, 0.26f))
    private val box = RectF()
    private val shape = Path()

    private fun shade(drop: Float, blur: Float, alpha: Float) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        setShadowLayer(blur * density, 0f, drop * density, Color.BLACK.withAlpha(alpha))
    }

    override fun onBoundsChange(bounds: Rect) {
        if (bounds.isEmpty) return
        box.set(bounds)
        shape.rewind()
        shape.addRoundRect(box, radius, radius, Path.Direction.CW)
        val w = box.width()
        val h = box.height()
        // Equal steps on both axes keep the light at a true 45 degrees whatever the proportions.
        val reach = (w + h) / 2
        fun slant(colors: IntArray, stops: FloatArray?) =
            LinearGradient(box.left, box.top, box.left + reach, box.top + reach, colors, stops, Shader.TileMode.CLAMP)
        fill.shader = slant(intArrayOf(top, bottom), null)
        rim.shader = slant(intArrayOf(Color.WHITE.withAlpha(rimLight), Color.WHITE.withAlpha(rimLight * 0.4f),
            Color.WHITE.withAlpha(0.03f)), floatArrayOf(0f, 0.4f, 1f))
        glow.shader = RadialGradient(box.left + w * 0.18f, box.top - h * 0.1f, w * 0.6f, 0x12FFF6EA, 0x00FFF6EA, Shader.TileMode.CLAMP)
        bounce.shader = RadialGradient(box.right - w * 0.1f, box.bottom + h * 0.1f, w * 0.45f, 0x0DFFEEDD, 0x00FFEEDD, Shader.TileMode.CLAMP)
    }

    override fun draw(canvas: Canvas) {
        if (lift) {
            // Only the shadow is kept: the translucent body must not darken over its own caster.
            canvas.save()
            canvas.clipOutPath(shape)
            shades.forEach { canvas.drawRoundRect(box, radius, radius, it) }
            canvas.restore()
        }
        canvas.drawRoundRect(box, radius, radius, fill)
        if (ambient) {
            canvas.drawRoundRect(box, radius, radius, glow)
            canvas.drawRoundRect(box, radius, radius, bounce)
            canvas.drawRoundRect(box, radius, radius, noise)
        }
        val inset = density / 2
        canvas.drawRoundRect(box.left + inset, box.top + inset, box.right - inset, box.bottom - inset,
            radius - inset, radius - inset, rim)
    }

    override fun getOutline(outline: Outline) = outline.setRoundRect(bounds, radius)
    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(filter: ColorFilter?) = Unit
    @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT
}

/** One 24-unit stroke icon family. */
internal enum class Glyph(val filled: Boolean = false, val trace: Path.() -> Unit) {
    COPY(trace = {
        addRoundRect(9f, 9f, 20f, 20f, 3f, 3f, Path.Direction.CW)
        moveTo(5.5f, 15f); cubicTo(4.6f, 15f, 4f, 14.2f, 4f, 13.2f); lineTo(4f, 7f)
        cubicTo(4f, 5.3f, 5.3f, 4f, 7f, 4f); lineTo(13.2f, 4f); cubicTo(14.2f, 4f, 15f, 4.6f, 15f, 5.5f)
    }),
    OPEN(trace = {
        moveTo(13.5f, 4f); lineTo(20f, 4f); lineTo(20f, 10.5f); moveTo(20f, 4f); lineTo(11.5f, 12.5f)
        moveTo(9.5f, 5f); lineTo(7f, 5f); cubicTo(5.3f, 5f, 4f, 6.3f, 4f, 8f); lineTo(4f, 17f)
        cubicTo(4f, 18.7f, 5.3f, 20f, 7f, 20f); lineTo(16f, 20f); cubicTo(17.7f, 20f, 19f, 18.7f, 19f, 17f); lineTo(19f, 14.5f)
    }),
    THROW(trace = {
        moveTo(20.5f, 3.5f); lineTo(3.8f, 9.6f); lineTo(10.6f, 13.4f); lineTo(14.4f, 20.2f); close()
        moveTo(20.5f, 3.5f); lineTo(10.6f, 13.4f)
    }),
    PIN(trace = { pinShape() }),
    PINNED(filled = true, trace = { pinShape() }),
    TRASH(trace = {
        moveTo(4.5f, 6.5f); lineTo(19.5f, 6.5f)
        moveTo(9f, 6.5f); lineTo(9.6f, 4f); lineTo(14.4f, 4f); lineTo(15f, 6.5f)
        moveTo(6.5f, 6.5f); lineTo(7.4f, 20f); lineTo(16.6f, 20f); lineTo(17.5f, 6.5f)
        moveTo(10.4f, 10.5f); lineTo(10.6f, 16f); moveTo(13.6f, 10.5f); lineTo(13.4f, 16f)
    }),
    CLIPBOARD(trace = {
        moveTo(8.5f, 5f); lineTo(7f, 5f); cubicTo(5.9f, 5f, 5f, 5.9f, 5f, 7f); lineTo(5f, 18.5f)
        cubicTo(5f, 19.6f, 5.9f, 20.5f, 7f, 20.5f); lineTo(17f, 20.5f); cubicTo(18.1f, 20.5f, 19f, 19.6f, 19f, 18.5f)
        lineTo(19f, 7f); cubicTo(19f, 5.9f, 18.1f, 5f, 17f, 5f); lineTo(15.5f, 5f)
        addRoundRect(8.5f, 3f, 15.5f, 7f, 1.4f, 1.4f, Path.Direction.CW)
        moveTo(8.8f, 12f); lineTo(15.2f, 12f); moveTo(8.8f, 16f); lineTo(13f, 16f)
    }),
    FOLDER(trace = {
        moveTo(3.5f, 8f); cubicTo(3.5f, 6.3f, 4.6f, 5f, 6.2f, 5f); lineTo(9.4f, 5f); lineTo(11.6f, 7.6f); lineTo(17.8f, 7.6f)
        cubicTo(19.4f, 7.6f, 20.5f, 8.8f, 20.5f, 10.4f); lineTo(20.5f, 16.4f); cubicTo(20.5f, 18f, 19.4f, 19.2f, 17.8f, 19.2f)
        lineTo(6.2f, 19.2f); cubicTo(4.6f, 19.2f, 3.5f, 18f, 3.5f, 16.4f); close()
        moveTo(12f, 10.8f); lineTo(12f, 16f); moveTo(9.4f, 13.4f); lineTo(14.6f, 13.4f)
    }),
    REFRESH(trace = {
        addArc(4.5f, 4.5f, 19.5f, 19.5f, -20f, -275f)
        moveTo(19.8f, 4.2f); lineTo(19.3f, 9.4f); lineTo(14.2f, 8.8f)
    }),
    REVOKE(trace = {
        moveTo(12f, 3.2f); lineTo(19f, 6f); lineTo(19f, 11.4f); cubicTo(19f, 16f, 16f, 19.2f, 12f, 20.8f)
        cubicTo(8f, 19.2f, 5f, 16f, 5f, 11.4f); lineTo(5f, 6f); close()
        moveTo(9.4f, 9.4f); lineTo(14.6f, 14.6f); moveTo(14.6f, 9.4f); lineTo(9.4f, 14.6f)
    }),
    CLOSE(trace = { moveTo(6f, 6f); lineTo(18f, 18f); moveTo(18f, 6f); lineTo(6f, 18f) }),
    SEARCH(trace = { addCircle(10.5f, 10.5f, 6.5f, Path.Direction.CW); moveTo(15.4f, 15.4f); lineTo(20.5f, 20.5f) }),
    DOWN(trace = { moveTo(12f, 4.5f); lineTo(12f, 19f); moveTo(6f, 13f); lineTo(12f, 19f); lineTo(18f, 13f) }),
    UP(trace = { moveTo(12f, 19.5f); lineTo(12f, 5f); moveTo(6f, 11f); lineTo(12f, 5f); lineTo(18f, 11f) }),
    LAPTOP(trace = {
        addRoundRect(5f, 5f, 19f, 15.5f, 2f, 2f, Path.Direction.CW); moveTo(2.8f, 19f); lineTo(21.2f, 19f)
    }),
    GLOBE(trace = {
        addCircle(12f, 12f, 8.5f, Path.Direction.CW); addOval(8.2f, 3.5f, 15.8f, 20.5f, Path.Direction.CW)
        moveTo(3.5f, 12f); lineTo(20.5f, 12f)
    }),
    TEXT(trace = {
        moveTo(5f, 6f); lineTo(19f, 6f); moveTo(5f, 10f); lineTo(19f, 10f)
        moveTo(5f, 14f); lineTo(19f, 14f); moveTo(5f, 18f); lineTo(13f, 18f)
    }),
    BOOK(trace = {
        moveTo(12f, 6.6f); cubicTo(9.8f, 5f, 7f, 4.6f, 3.6f, 4.8f); lineTo(3.6f, 17.8f)
        cubicTo(7f, 17.6f, 9.8f, 18f, 12f, 19.6f); cubicTo(14.2f, 18f, 17f, 17.6f, 20.4f, 17.8f)
        lineTo(20.4f, 4.8f); cubicTo(17f, 4.6f, 14.2f, 5f, 12f, 6.6f); lineTo(12f, 19.6f)
    }),
    PAGE(trace = {
        sheet()
        moveTo(8.8f, 12.6f); lineTo(15.2f, 12.6f); moveTo(8.8f, 16.2f); lineTo(13f, 16.2f)
    }),
    BLANK(trace = { sheet() }),
    PLAY(trace = {
        addRoundRect(3.2f, 5f, 20.8f, 19f, 3.4f, 3.4f, Path.Direction.CW)
        moveTo(10.2f, 9.2f); lineTo(14.8f, 12f); lineTo(10.2f, 14.8f); close()
    }),
    PICTURE(trace = {
        addRoundRect(3.6f, 4.4f, 20.4f, 19.6f, 3.4f, 3.4f, Path.Direction.CW)
        addCircle(8.8f, 9.4f, 1.6f, Path.Direction.CW)
        moveTo(4.4f, 17.6f); lineTo(9.6f, 13.4f); lineTo(12.4f, 15.6f); lineTo(16f, 11.8f); lineTo(20.4f, 15.8f)
    }),
    PACKAGE(trace = {
        moveTo(12f, 3.4f); lineTo(19.6f, 7.6f); lineTo(19.6f, 16.4f); lineTo(12f, 20.6f); lineTo(4.4f, 16.4f); lineTo(4.4f, 7.6f); close()
        moveTo(4.4f, 7.6f); lineTo(12f, 11.8f); lineTo(19.6f, 7.6f); moveTo(12f, 11.8f); lineTo(12f, 20.6f)
    }),
    TRAY(trace = {
        moveTo(12f, 3.6f); lineTo(12f, 12.4f); moveTo(8.6f, 9.2f); lineTo(12f, 12.6f); lineTo(15.4f, 9.2f)
        moveTo(3.8f, 13.4f); lineTo(3.8f, 16.6f); cubicTo(3.8f, 18.6f, 5.2f, 20f, 7.2f, 20f)
        lineTo(16.8f, 20f); cubicTo(18.8f, 20f, 20.2f, 18.6f, 20.2f, 16.6f); lineTo(20.2f, 13.4f)
    });

    /** [weight] is the stroke in pixels; by default it keeps the family's proportion to [size]. */
    fun draw(canvas: Canvas, left: Float, top: Float, size: Float, paint: Paint, weight: Float = size * 0.068f) {
        canvas.save()
        canvas.translate(left, top)
        canvas.scale(size / 24f, size / 24f)
        paint.style = if (filled) Paint.Style.FILL_AND_STROKE else Paint.Style.STROKE
        paint.strokeWidth = weight * 24f / size
        paint.strokeCap = Paint.Cap.ROUND
        paint.strokeJoin = Paint.Join.ROUND
        canvas.drawPath(path, paint)
        canvas.restore()
    }

    private val path by lazy(LazyThreadSafetyMode.NONE) { Path().apply(trace) }
}

private fun Path.sheet() {
    moveTo(13.6f, 3.6f); lineTo(7.6f, 3.6f); cubicTo(6f, 3.6f, 5f, 4.6f, 5f, 6.2f); lineTo(5f, 17.8f)
    cubicTo(5f, 19.4f, 6f, 20.4f, 7.6f, 20.4f); lineTo(16.4f, 20.4f); cubicTo(18f, 20.4f, 19f, 19.4f, 19f, 17.8f)
    lineTo(19f, 9f); close()
    moveTo(13.6f, 3.6f); lineTo(13.6f, 7.4f); cubicTo(13.6f, 8.4f, 14.2f, 9f, 15.2f, 9f); lineTo(19f, 9f)
}

private fun Path.pinShape() {
    moveTo(9f, 3.8f); lineTo(15f, 3.8f); lineTo(14.4f, 9.6f); lineTo(17.6f, 13.2f); lineTo(6.4f, 13.2f); lineTo(9.6f, 9.6f); close()
    moveTo(12f, 13.2f); lineTo(12f, 20.4f)
}

internal class GlyphDrawable(
    private val glyph: Glyph, color: Int, private val size: Int, private val weight: Float = size * 0.068f
) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }

    init { setBounds(0, 0, size, size) }

    override fun draw(canvas: Canvas) =
        glyph.draw(canvas, bounds.exactCenterX() - size / 2f, bounds.exactCenterY() - size / 2f, size.toFloat(), paint, weight)
    override fun getIntrinsicWidth() = size
    override fun getIntrinsicHeight() = size
    override fun setAlpha(alpha: Int) { paint.alpha = alpha }
    override fun setColorFilter(filter: ColorFilter?) { paint.colorFilter = filter }
    @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT
}

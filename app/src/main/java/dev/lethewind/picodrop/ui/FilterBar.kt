package dev.lethewind.picodrop.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.DragEvent
import android.view.Gravity
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import dev.lethewind.picodrop.DropItem
import dev.lethewind.picodrop.Kind
import dev.lethewind.picodrop.omnipack.OmniReport
import dev.lethewind.picodrop.omnipack.isOmniPack
import dev.lethewind.picodrop.omnipack.recommended
import dev.lethewind.picodrop.videoType

/** Type groups offered above the cards. Installers and other binaries only appear under ALL. */
internal enum class Shelf(val label: String) {
    ALL("全部"), VIDEO("视频"), DOCUMENT("文档"), IMAGE("图片"), MESSAGE("文本与链接");

    fun holds(item: DropItem): Boolean = when (this) {
        ALL -> true
        VIDEO -> item.videoType != null
        DOCUMENT -> item.videoType == null && item.kind in setOf(Kind.PDF, Kind.CBZ, Kind.FILE)
        IMAGE -> item.kind == Kind.IMAGE
        MESSAGE -> item.kind == Kind.TEXT || item.kind == Kind.URL
    }
}

/** Every word has to appear in the name, a pack's title, the message, the type or the recommended app. */
internal fun DropItem.matches(query: String, omniPacks: Boolean = true, pack: OmniReport? = null): Boolean {
    val words = query.split(Regex("\\s+")).filter { it.isNotEmpty() }
    if (words.isEmpty()) return true
    // The card shows a checked pack's title in place of its name.
    val title = pack?.title?.takeIf { omniPacks && isOmniPack && !missing }
    val fields = listOfNotNull(name, title, text, Look.of(kind).label, recommended(omniPacks)?.label)
    return words.all { word -> fields.any { it.contains(word, ignoreCase = true) } }
}

/** One row of type chips, a search field and the cleanup button. It keeps its own focus and text. */
@SuppressLint("ViewConstructor")
internal class FilterBar(context: Context, private val onChange: () -> Unit, onClean: () -> Unit) : LinearLayout(context) {
    var shelf = Shelf.ALL
        private set
    val query get() = search.text.toString().trim()
    val active get() = shelf != Shelf.ALL || query.isNotEmpty()

    private var quiet = false
    private val chips = Shelf.entries.associateWith { shelf -> chip(shelf) }
    // The tray owns drops for the whole window; the field must not claim them first.
    val search: EditText = @SuppressLint("AppCompatCustomView") object : EditText(context) {
        override fun onDragEvent(event: DragEvent) = false
    }
    private val erase = context.iconButton(Glyph.CLOSE, "清除关键词") { search.text.clear() }
    private val cleanView = context.pill("清理已完成", Glyph.TRASH, Tone.QUIET) {}.apply {
        tooltipText = "移除当前列表里已处理和已失效的内容，置顶的会保留"
    }
    private val clean = ConfirmPill(cleanView, Glyph.TRASH).apply { action = onClean }

    init {
        gravity = Gravity.CENTER_VERTICAL
        addView(LinearLayout(context).apply {
            background = GradientDrawable().apply { cornerRadius = dp(24f); setColor(Ink.WELL) }
            chips.values.forEach { addView(it, LayoutParams(-2, -1)) }
        }, LayoutParams(-2, dp(48)))
        search.apply {
            hint = "搜索"
            contentDescription = "搜索托盘内容"
            textSize = 15f
            setTextColor(Ink.PRIMARY)
            setHintTextColor(Ink.TERTIARY)
            background = null
            includeFontPadding = false
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            setPadding(dp(8), 0, dp(8), 0)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setSingleLine()
            imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun afterTextChanged(s: Editable) = changed()
            })
        }
        addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply { cornerRadius = dp(24f); setColor(Ink.WELL) }
            addView(ImageView(context).apply {
                scaleType = ImageView.ScaleType.CENTER
                setImageDrawable(GlyphDrawable(Glyph.SEARCH, Ink.TERTIARY, dp(17)))
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LayoutParams(dp(18), dp(48)).apply { marginStart = dp(14) })
            addView(search, LayoutParams(0, dp(48), 1f))
            addView(erase, LayoutParams(dp(48), dp(48)))
        }, LayoutParams(0, dp(48), 1f).apply { marginStart = dp(10) })
        addView(cleanView, LayoutParams(-2, dp(48)).apply { marginStart = dp(6) })
        style()
    }

    private fun chip(shelf: Shelf) = context.label(14f).apply {
        text = shelf.label
        gravity = Gravity.CENTER
        minWidth = dp(56)
        setPadding(dp(14), 0, dp(14), 0)
        isClickable = true
        isFocusable = true
        accessibilityDelegate = ButtonRole
        setOnClickListener {
            if (this@FilterBar.shelf != shelf) {
                this@FilterBar.shelf = shelf
                changed()
            }
        }
    }

    fun update(finished: Int) = clean.update("清理已完成", "确认清理 $finished 项", finished > 0)

    /** Back to everything. The caller is already rendering when it asks for a [silent] reset. */
    fun reset(silent: Boolean = false) {
        if (!active && search.text.isEmpty()) return
        quiet = true
        shelf = Shelf.ALL
        search.text.clear()
        quiet = false
        style()
        if (!silent) onChange()
    }

    private fun changed() {
        if (quiet) return
        style()
        onChange()
    }

    private fun style() {
        erase.visibility = if (search.text.isEmpty()) GONE else VISIBLE
        for ((shelf, view) in chips) paint(view, shelf == this.shelf)
    }

    private fun paint(view: TextView, selected: Boolean) {
        if (view.isSelected == selected && view.background != null) return
        view.isSelected = selected
        view.setTextColor(if (selected) Ink.PRIMARY else Ink.SECONDARY)
        view.background = context.plate(if (selected) 0x21FFFFFF else 0, 24f)
    }
}

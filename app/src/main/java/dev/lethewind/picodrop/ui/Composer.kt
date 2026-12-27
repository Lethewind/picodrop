package dev.lethewind.picodrop.ui

import android.annotation.SuppressLint
import android.content.Context
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.DragEvent
import android.view.Gravity
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import dev.lethewind.picodrop.TrayActions

internal const val TEXT_LIMIT = 65536

internal fun fitsLimit(text: CharSequence): Boolean =
    text.length <= TEXT_LIMIT && text.toString().toByteArray().size <= TEXT_LIMIT

/** Mounted once. State updates never touch it, so drafts, selection and focus survive progress. */
@SuppressLint("ViewConstructor")
internal class Composer(
    context: Context, private val actions: TrayActions, private val notice: (String) -> Unit
) : LinearLayout(context) {
    // The tray owns drops for the whole window; the field must not claim them first.
    val input: EditText = @SuppressLint("AppCompatCustomView") object : EditText(context) {
        override fun onDragEvent(event: DragEvent) = false
    }
    private val file = context.iconButton(Glyph.FOLDER, "选择本地文件发到电脑") { actions.pickFile() }
    private val clipboard = context.iconButton(Glyph.CLIPBOARD, "把剪贴板发到电脑") { actions.sendClipboard() }
    private val send = context.pill("发送", Glyph.UP, Tone.PLAIN, ::submit)

    init {
        gravity = Gravity.BOTTOM
        setPadding(dp(8), dp(8), dp(8), dp(8))
        background = Smoke(dp(32f), 0x14FFFFFF, 0x0AFFFFFF, dp(1f))
        input.apply {
            hint = "输入文字或链接，发到电脑"
            contentDescription = "要发到电脑的文字"
            textSize = 16f
            setTextColor(Ink.PRIMARY)
            setHintTextColor(Ink.TERTIARY)
            background = null
            includeFontPadding = false
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            minHeight = dp(48)
            setPadding(dp(14), dp(13), dp(10), dp(13))
            imeOptions = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            maxLines = 3
            setOnEditorActionListener { _, action, _ ->
                (action == EditorInfo.IME_ACTION_SEND).also { if (it) submit() }
            }
            setOnKeyListener { _, key, event ->
                (key == KeyEvent.KEYCODE_ENTER && event.isCtrlPressed).also {
                    if (it && event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) submit()
                }
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun afterTextChanged(s: Editable) = refresh()
            })
        }
        addView(file, LayoutParams(dp(48), dp(48)))
        addView(clipboard, LayoutParams(dp(48), dp(48)))
        addView(input, LayoutParams(0, -2, 1f).apply { marginStart = dp(4) })
        addView(send, LayoutParams(-2, dp(48)).apply { marginStart = dp(8) })
        refresh()
    }

    private fun refresh() {
        val ready = input.text.isNotBlank()
        if (send.isEnabled == ready && send.tag != null) return
        send.tag = ready
        send.isEnabled = ready
        send.style(if (ready) Tone.ACCENT else Tone.PLAIN, Glyph.UP)
        if (!ready) send.fade(Ink.TERTIARY)
    }

    private fun submit() {
        val text = input.text.toString()
        if (text.isBlank()) return
        if (!fitsLimit(text)) {
            notice("文字超过 64 KB，请改用文件发送")
            return
        }
        actions.sendText(text)
        input.text.clear()
    }
}

package jp.nuits.echomuse.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import jp.nuits.echomuse.R
import jp.nuits.echomuse.service.EchoMuseRuntime
import jp.nuits.muse.protocol.GadgetStateStore

/** Typing the SDK token. Everything stays in the upper part, because the system keyboard covers the rest. */
internal class TokenEntryView(
    context: Context,
    private val onOpenChanged: () -> Unit = {},
) : FrameLayout(context) {
    private val keyboard = context.getSystemService(InputMethodManager::class.java)
    private val count = context.text("", 20, Tone.text2, gravity = Gravity.END or Gravity.CENTER_VERTICAL)
    private val save = context.pill(context.getString(R.string.dialog_save), 22, 116, PillStyle.GO) { save() }
    private val field = EditText(context).apply {
        typeface = Typeface.MONOSPACE
        setTextSize(TypedValue.COMPLEX_UNIT_PX, 27f)
        setTextColor(Color.WHITE)
        background = shape(0x57000000, 20f, Tone.mint, 2)
        setPadding(18, 0, 18, 0)
        gravity = Gravity.CENTER_VERTICAL
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or
            InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_ACTION_DONE
        isSingleLine = true
        // All 48 characters stay in sight on the narrow panel. The keyboard still offers "done" instead of a new line.
        setHorizontallyScrolling(false)
        maxLines = 3
        contentDescription = context.getString(R.string.settings_row_token)
        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = check()
        })
        setOnEditorActionListener { _, _, _ ->
            if (save.isEnabled) save()
            true
        }
    }
    val isOpen get() = visibility == View.VISIBLE

    init {
        visibility = View.GONE
        isClickable = true
        addView(Backdrop(context), LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        place(context.roundButton(R.drawable.ic_close, context.getString(R.string.cd_close)) { close() }, 24, 12, 54, 54)
        place(context.text(context.getString(R.string.settings_row_token), 24, Tone.text2, bold = true).fit(236), 92, 12, 240, 54)
        place(count, 24, 72, 432, 32)
        place(save, 340, 12, 116, 54)
        place(field, 24, 108, 432, 120)
    }

    fun open() {
        val wasOpen = isOpen
        visibility = View.VISIBLE
        if (!wasOpen) onOpenChanged()
        field.setText("mgst_")
        field.setSelection(field.text.length)
        field.requestFocus()
        field.post { keyboard.showSoftInput(field, 0) }
    }

    fun close() {
        if (!isOpen) return
        keyboard.hideSoftInputFromWindow(windowToken, 0)
        visibility = View.GONE
        field.setText("")
        onOpenChanged()
    }

    private fun check() {
        val value = field.text.toString().trim()
        val valid = GadgetStateStore.isValidSdkToken(value)
        count.text = context.getString(R.string.dialog_token_counter_progress, value.length)
        count.setTextColor(if (valid) Tone.mint else Tone.text2)
        save.isEnabled = valid
        save.alpha = if (valid) 1f else .42f
    }

    private fun save() {
        val result = EchoMuseRuntime.setSdkToken(field.text.toString().trim())
        if (result.isSuccess) return close()
        Toast.makeText(context, R.string.cw_save_failed, Toast.LENGTH_LONG).show()
    }
}

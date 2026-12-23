package com.shomer.messages.ui

import android.content.Context
import android.util.AttributeSet
import android.view.KeyEvent
import androidx.appcompat.widget.AppCompatEditText

/**
 * The message box. The phone's keyboard (TT9) turns OK in a multi-line box
 * into ENTER on key-down, so a long press of OK only ever typed new lines
 * and never reached hold-to-record. This box offers OK to [preImeKeyHandler]
 * before the keyboard sees it.
 */
class OkHoldEditText @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = android.R.attr.editTextStyle
) : AppCompatEditText(context, attrs, defStyleAttr) {
    var preImeKeyHandler: ((KeyEvent) -> Boolean)? = null

    override fun dispatchKeyEventPreIme(event: KeyEvent): Boolean {
        if (preImeKeyHandler?.invoke(event) == true) return true
        return super.dispatchKeyEventPreIme(event)
    }
}

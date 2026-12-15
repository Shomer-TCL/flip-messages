package com.shomer.messages.ui.settings

import android.view.KeyEvent

/** What a key does while teaching the app a new softkey, not while using it. */
internal object SoftkeyCapturePolicy {
    enum class Result { BACK, NAVIGATION, IGNORE, REJECT, CAPTURE }

    private val navigation = setOf(
        KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
        KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
    )

    fun canCapture(code: Int, reserved: Set<Int>): Boolean =
        code > 0 && code != KeyEvent.KEYCODE_BACK && code !in navigation && code !in reserved

    fun physicalDown(code: Int, repeatCount: Int, canceled: Boolean, reserved: Set<Int>): Result = when {
        code == KeyEvent.KEYCODE_BACK -> Result.BACK
        code in navigation -> Result.NAVIGATION
        canceled || repeatCount != 0 -> Result.IGNORE
        canCapture(code, reserved) -> Result.CAPTURE
        else -> Result.REJECT
    }
}

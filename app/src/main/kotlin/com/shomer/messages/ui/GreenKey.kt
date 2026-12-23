package com.shomer.messages.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.telecom.TelecomManager
import android.telephony.PhoneNumberUtils
import android.telephony.TelephonyManager
import android.view.ActionMode
import android.view.KeyEvent
import android.view.KeyboardShortcutGroup
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.SearchEvent
import android.view.View
import android.view.Window
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import androidx.annotation.RequiresApi

/**
 * The green (Call) key. Inside Messages it never reaches Android's fallback, which would
 * start CALL_BUTTON (a dialer): every window of the app (each screen and each pop-up)
 * takes the key first. In a chat it sends from the text box or calls the sender of a
 * received bubble ([GreenKeyPolicy]); everywhere else it does nothing.
 */
object GreenKey {
    /** Take the green key in [window]; [onPress] runs once per press (first down, no repeats). */
    fun install(window: Window, onPress: (() -> Unit)? = null) {
        val inner = window.callback ?: return
        if (inner is Guard) return
        window.callback = Guard(inner, onPress)
    }

    /** A pop-up: the key is taken and does nothing. */
    fun guard(dialog: Dialog) {
        dialog.window?.let { install(it) }
    }

    fun isGreen(event: KeyEvent) = event.keyCode == KeyEvent.KEYCODE_CALL

    fun isPress(event: KeyEvent) =
        event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 && !event.isCanceled

    /**
     * Places a call to [number] through Telecom, so the phone's own call screen shows.
     * Needs CALL_PHONE. Without it, or for an emergency number (Telecom would hand those
     * to a dialer), it does nothing. Never opens a dialer.
     */
    @SuppressLint("MissingPermission")
    fun call(activity: Activity, number: String): Boolean {
        if (activity.checkSelfPermission(Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED) return false
        if (mayBeEmergency(activity, number)) return false
        val telecom = activity.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager ?: return false
        return try {
            telecom.placeCall(Uri.fromParts("tel", number, null), Bundle())
            true
        } catch (_: SecurityException) {
            false
        } catch (_: RuntimeException) {
            false
        }
    }

    private fun mayBeEmergency(context: Context, number: String): Boolean = try {
        if (Build.VERSION.SDK_INT >= 29) {
            (context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager)?.isEmergencyNumber(number) ?: true
        } else {
            @Suppress("DEPRECATION")
            PhoneNumberUtils.isEmergencyNumber(number)
        }
    } catch (_: RuntimeException) {
        true
    }

    private class Guard(val inner: Window.Callback, val onPress: (() -> Unit)?) : Window.Callback {
        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
            if (!isGreen(event)) return inner.dispatchKeyEvent(event)
            if (isPress(event)) onPress?.invoke()
            return true
        }

        override fun dispatchKeyShortcutEvent(event: KeyEvent) = inner.dispatchKeyShortcutEvent(event)
        override fun dispatchTouchEvent(event: MotionEvent) = inner.dispatchTouchEvent(event)
        override fun dispatchTrackballEvent(event: MotionEvent) = inner.dispatchTrackballEvent(event)
        override fun dispatchGenericMotionEvent(event: MotionEvent) = inner.dispatchGenericMotionEvent(event)
        override fun dispatchPopulateAccessibilityEvent(event: AccessibilityEvent) =
            inner.dispatchPopulateAccessibilityEvent(event)
        override fun onCreatePanelView(featureId: Int): View? = inner.onCreatePanelView(featureId)
        override fun onCreatePanelMenu(featureId: Int, menu: Menu) = inner.onCreatePanelMenu(featureId, menu)
        override fun onPreparePanel(featureId: Int, view: View?, menu: Menu) = inner.onPreparePanel(featureId, view, menu)
        override fun onMenuOpened(featureId: Int, menu: Menu) = inner.onMenuOpened(featureId, menu)
        override fun onMenuItemSelected(featureId: Int, item: MenuItem) = inner.onMenuItemSelected(featureId, item)
        override fun onWindowAttributesChanged(attrs: WindowManager.LayoutParams) = inner.onWindowAttributesChanged(attrs)
        override fun onContentChanged() = inner.onContentChanged()
        override fun onWindowFocusChanged(hasFocus: Boolean) = inner.onWindowFocusChanged(hasFocus)
        override fun onAttachedToWindow() = inner.onAttachedToWindow()
        override fun onDetachedFromWindow() = inner.onDetachedFromWindow()
        override fun onPanelClosed(featureId: Int, menu: Menu) = inner.onPanelClosed(featureId, menu)
        override fun onSearchRequested() = inner.onSearchRequested()
        override fun onSearchRequested(searchEvent: SearchEvent) = inner.onSearchRequested(searchEvent)
        override fun onWindowStartingActionMode(callback: ActionMode.Callback): ActionMode? =
            inner.onWindowStartingActionMode(callback)
        override fun onWindowStartingActionMode(callback: ActionMode.Callback, type: Int): ActionMode? =
            inner.onWindowStartingActionMode(callback, type)
        override fun onActionModeStarted(mode: ActionMode) = inner.onActionModeStarted(mode)
        override fun onActionModeFinished(mode: ActionMode) = inner.onActionModeFinished(mode)
        @RequiresApi(24)
        override fun onProvideKeyboardShortcuts(data: MutableList<KeyboardShortcutGroup>, menu: Menu?, deviceId: Int) =
            inner.onProvideKeyboardShortcuts(data, menu, deviceId)
        @RequiresApi(26)
        override fun onPointerCaptureChanged(hasCapture: Boolean) = inner.onPointerCaptureChanged(hasCapture)
    }
}

/** What the green key does in a chat. Pure, so it is unit tested. */
object GreenKeyPolicy {
    sealed class Action {
        object Send : Action()
        data class Call(val number: String) : Action()
        object None : Action()
    }

    /**
     * [inputFocused]: the text box has focus. [focused]: the message bubble that has focus,
     * if any. Only a bubble the other side sent calls, and only to a number.
     */
    fun inChat(inputFocused: Boolean, focused: MessageRow?): Action {
        if (inputFocused) return Action.Send
        val row = focused ?: return Action.None
        if (row.msg.isMine || row.isSystemLine) return Action.None
        return callableNumber(row.msg.address)?.let { Action.Call(it) } ?: Action.None
    }

    /** A sender address Telecom can dial: digits with + . ( ) - and spaces. Not names, mail, or * # codes. */
    fun callableNumber(address: String?): String? {
        val value = address?.trim().orEmpty()
        if (value.isEmpty() || value.none { it in '0'..'9' }) return null
        if (value.indexOf('+') > 0) return null
        return value.takeIf { v -> v.all { it in '0'..'9' || it in "+ .()-" } }
    }
}

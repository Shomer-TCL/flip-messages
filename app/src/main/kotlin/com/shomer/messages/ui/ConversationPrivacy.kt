package com.shomer.messages.ui

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.ContextWrapper
import android.view.Window
import android.view.WindowManager.LayoutParams.FLAG_SECURE
import java.lang.ref.WeakReference
import java.util.WeakHashMap

/** Unknown is secure. Once hidden, never relax a live surface that may still
 * contain a private row, dialog, thumbnail, or outgoing transition. */
internal class ConversationPrivacyPolicy(private var wasHidden: Boolean = false) {
    val pinned: Boolean get() = wasHidden

    fun secure(hidden: Boolean?): Boolean {
        if (hidden == true) wasHidden = true
        return wasHidden || hidden != false
    }
}

internal class ConversationPrivacy(activity: Activity, inherited: Boolean) {
    private val host = WeakReference(activity)
    private val policy = ConversationPrivacyPolicy(inherited)
    private val dialogs = WeakHashMap<Window, Unit>()
    private var secure = true

    init {
        guards[activity] = this
        update(null)
    }

    fun update(hidden: Boolean?) {
        secure = policy.secure(hidden)
        host.get()?.window?.let(::apply)
        dialogs.keys.toList().forEach(::apply)
    }

    fun protectsContent(): Boolean = secure
    fun hasPrivateHistory(): Boolean = policy.pinned

    private fun apply(window: Window) {
        if (secure) window.addFlags(FLAG_SECURE) else window.clearFlags(FLAG_SECURE)
    }

    companion object {
        const val EXTRA_SECURE_SOURCE = "conversation.secure_source"
        private val guards = WeakHashMap<Activity, ConversationPrivacy>()

        fun markHiding(activity: Activity) { guards[activity]?.update(true) }

        fun bind(dialog: Dialog) {
            var context: Context? = dialog.context
            while (context != null) {
                val activity = context as? Activity
                if (activity != null) {
                    val window = dialog.window ?: return
                    val guard = guards[activity]
                    if (guard != null) {
                        guard.dialogs[window] = Unit
                        guard.apply(window)
                    } else if (activity.window.attributes.flags and FLAG_SECURE != 0) {
                        window.addFlags(FLAG_SECURE)
                    }
                    return
                }
                val next = (context as? ContextWrapper)?.baseContext
                context = next?.takeIf { it !== context }
            }
        }
    }
}

package com.shomer.messages.ui

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import com.shomer.messages.R
import com.shomer.messages.databinding.ViewSoftkeyBarBinding
import java.io.File

/**
 * Plays an audio attachment in-app with MediaPlayer — no dependence on which
 * player apps the phone happens to have, or which uri schemes they accept.
 * (On Qualcomm keypad phones this can even decode carrier formats that
 * third-party apps refuse.)
 *
 * keypad layout driven by the soft keys, no buttons to walk:
 *   middle (OK)    = Play / Pause
 *   left soft key  = Earpiece on / off ("Ear: on/off"; accent badge too)
 *   right soft key = Options (Save, Open with…)
 *   D-pad Left / Right = back / forward 5 s;  BACK closes.
 * The labels go on the player's own soft-key bar (not behind the modal,
 * keys handed to the same Softkeys handler: mapped codes, MENU echo filter,
 * act on key-up). With the bar off (touch phones / "Never") the pop-up
 * shows its own bar at the bottom. Everything acts on key-up.
 */
object AudioPlayerDialog {

    private const val SEEK_MS = 5000

    /** "Voice_1102-1542.m4a" -> "Voice 11-02 15:42"; other names as they are. */
    fun shortTitle(name: String): String {
        val m = Regex("""^Voice_(\d{2})(\d{2})-(\d{2})(\d{2})(?:\.\w+)?$""").find(name)
            ?: return name
        val (mo, d, h, mi) = m.destructured
        return "Voice $mo-$d $h:$mi"
    }

    /** Rounded progress track in the accent color with a small knob. */
    private class ProgressBarView(ctx: Activity, private val accent: Int) : View(ctx) {
        var fraction = 0f
            set(v) { field = v.coerceIn(0f, 1f); invalidate() }
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rect = RectF()
        override fun onDraw(c: Canvas) {
            val h = height.toFloat()
            val track = h * 0.4f
            val r = track / 2
            val knob = h / 2
            val left = knob
            val right = width - knob
            val cy = h / 2
            paint.color = ColorUtils.setAlphaComponent(accent, 0x44)
            rect.set(left, cy - r, right, cy + r)
            c.drawRoundRect(rect, r, r, paint)
            val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
            val x = if (rtl) right - (right - left) * fraction else left + (right - left) * fraction
            paint.color = accent
            if (rtl) rect.set(x, cy - r, right, cy + r) else rect.set(left, cy - r, x, cy + r)
            c.drawRoundRect(rect, r, r, paint)
            c.drawCircle(x, cy, knob, paint)
        }
    }

    fun show(
        activity: Activity,
        path: String,
        title: String,
        onOpenExternal: () -> Unit,
        onSave: (() -> Unit)? = null
    ) {
        val dp = { v: Int -> (v * activity.resources.displayMetrics.density).toInt() }
        // the app Size setting scales the player too (text sp already follows it)
        val sc = com.shomer.messages.util.Prefs.get(activity).fontScale.coerceIn(0.8f, 1.6f)
        val dz = { v: Int -> dp((v * sc).toInt()) }
        val accent = ThemeUtils.accentColor(activity)
        val onAccent = ThemeUtils.onColor(accent)
        val grey = ThemeUtils.attrColor(activity, R.attr.dsmsTextDisabled, R.color.dialog_text_disabled)
        var playback = AudioPlaybackSession.Snapshot()
        var playRequested = false
        var changingRoute = false
        var closed = false
        val prefs = com.shomer.messages.util.Prefs.get(activity)
        var earpiece = prefs.voiceEarpiece
        var dialogRef: AlertDialog? = null
        var optionsRef: androidx.appcompat.app.AlertDialog? = null

        // ---- views: all fixed-size, so the pop-up opens at its final size
        val playIcon = TextView(activity).apply {
            text = "\u25B6"
            textSize = 28f
            gravity = Gravity.CENTER
            setTextColor(onAccent)
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(accent) }
            isFocusable = false
        }
        val bar = ProgressBarView(activity, accent)
        val elapsed = TextView(activity).apply {
            text = "0:00"; textSize = 17f; isSingleLine = true
            textAlignment = View.TEXT_ALIGNMENT_VIEW_START
        }
        val total = TextView(activity).apply {
            text = "0:00"; textSize = 17f; isSingleLine = true
            textAlignment = View.TEXT_ALIGNMENT_VIEW_END
        }
        val times = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(elapsed, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(total, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        val track = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dz(22)))
            addView(times)
        }
        val playerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(playIcon, LinearLayout.LayoutParams(dz(60), dz(60)).apply { marginEnd = dz(12) })
            addView(track, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        val badge = TextView(activity).apply {
            textSize = 15f
            isSingleLine = true
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(dp(10), dp(2), dp(10), dp(2))
            isFocusable = false
        }
        val badgeRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, 0)
            addView(badge, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val column = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dz(12), dz(4), dz(12), dz(10))
            addView(playerRow)
            addView(badgeRow)
        }

        // Real action labels belong inside the modal player, not dimmed behind it.
        val ownBar = ViewSoftkeyBarBinding.inflate(activity.layoutInflater).also { ThemeUtils.styleSoftkeyBar(it) }
        val outer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(column)
            addView(ownBar.root)
        }

        fun fmt(ms: Int): String {
            val s = (ms / 1000).coerceAtLeast(0)
            return String.format("%d:%02d", s / 60, s % 60)
        }
        fun isPlaying() = playback.playing

        fun refreshTime() {
            elapsed.text = fmt(playback.position)
            total.text = if (playback.preparing) "--:--" else fmt(playback.duration)
            bar.fraction = playback.position.toFloat() / playback.duration.coerceAtLeast(1)
        }

        lateinit var togglePlay: () -> Unit
        lateinit var toggleEar: () -> Unit
        lateinit var showOptions: () -> Unit

        fun refreshUi() {
            playIcon.text = if (isPlaying()) "\u2759\u2759" else "\u25B6"
            badge.text = activity.getString(if (earpiece) R.string.player_earpiece_on else R.string.player_speaker)
            badge.setTextColor(if (earpiece) onAccent else grey)
            badge.background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                if (earpiece) setColor(accent) else setStroke(dp(1), grey)
            }
            val left = activity.getString(if (earpiece) R.string.player_ear_key_on else R.string.player_ear_key_off)
            val mid = activity.getString(when {
                playRequested -> R.string.player_pause_key
                playback.preparing -> R.string.player_loading_key
                else -> R.string.player_play_key
            })
            val right = activity.getString(R.string.softkey_options)
            ownBar.apply {
                softLeft.text = left; softCenter.text = mid; softRight.text = right
                softLeft.setTextColor(if (earpiece) accent else grey)
            }
        }

        lateinit var session: AudioPlaybackSession
        lateinit var focus: AudioDialogFocus
        fun pausePlayback() {
            playRequested = false
            session.play(false) {
                if (!playRequested && !changingRoute) focus.end()
            }
            refreshUi()
        }

        fun showFailure() {
            if (closed || dialogRef?.isShowing != true) return
            dialogRef?.dismiss()
            if (!activity.isFinishing && !activity.isDestroyed) {
                DsmsAlertBuilder(activity)
                    .setMessage(R.string.player_cant_play_msg)
                    .setPositiveButton(android.R.string.ok, null)
                    .setNeutralButton(R.string.player_open_with) { _, _ -> onOpenExternal() }
                    .show()
            }
        }

        session = AudioPlaybackSession(path, report = { state ->
            if (!closed && dialogRef?.isShowing == true) {
                playback = state
                refreshTime()
                refreshUi()
            }
        }, finished = { failed ->
            if (failed) showFailure() else if (!closed) pausePlayback()
        })
        focus = AudioDialogFocus(activity, ::pausePlayback)

        fun startWithFocus() {
            if (focus.request(earpiece)) session.play(true)
            else {
                playRequested = false
                DsmsToast.makeText(activity, R.string.player_focus_unavailable,
                    android.widget.Toast.LENGTH_SHORT).show()
            }
            refreshUi()
        }

        togglePlay = {
            if (playRequested) pausePlayback()
            else {
                playRequested = true
                if (!changingRoute) startWithFocus() else refreshUi()
            }
        }

        fun seek(deltaMs: Int) { session.seek(deltaMs) }

        toggleEar = {
            earpiece = !earpiece
            prefs.voiceEarpiece = earpiece
            // Never restore the speaker route while the old decoder is still
            // audible. A switch or close invalidates a queued decoder callback.
            changingRoute = true
            session.open(earpiece) {
                if (!closed) {
                    focus.end()
                    changingRoute = false
                    if (playRequested) startWithFocus()
                }
            }
            refreshUi()
        }

        showOptions = showOptions@{
            val parent = dialogRef ?: return@showOptions
            if (!parent.isShowing || optionsRef?.isShowing == true) return@showOptions
            val returnFocus = parent.currentFocus
            val labels = ArrayList<String>()
            val actions = ArrayList<() -> Unit>()
            if (onSave != null) { labels.add(activity.getString(R.string.save)); actions.add(onSave) }
            labels.add(activity.getString(R.string.player_open_with)); actions.add(onOpenExternal)
            val options = DsmsAlertBuilder(activity)
                .setCustomTitle(Dialogs.title(activity, activity.getString(R.string.softkey_options)))
                .setItems(labels.toTypedArray()) { _, which ->
                    dialogRef?.dismiss()
                    actions[which]()
                }
                .setNegativeButton(android.R.string.cancel, null)
                .create()
            optionsRef = options
            options.setOnDismissListener {
                optionsRef = null
                // Cancel/Back closes only this window. Playback/ticks are untouched.
                if (parent.isShowing) {
                    if (returnFocus?.isAttachedToWindow == true && returnFocus.isShown) returnFocus.requestFocus()
                    else parent.window?.decorView?.requestFocus()
                }
            }
            alignOptionsBeforeFirstFrame(activity, parent, options)
            options.show()
        }

        // touch phones: the icon and the badge can be tapped too
        playIcon.setOnClickListener { togglePlay() }
        badge.setOnClickListener { toggleEar() }
        ownBar.apply {
            softLeft.setOnClickListener { toggleEar() }
            softCenter.setOnClickListener { togglePlay() }
            softRight.setOnClickListener { showOptions() }
        }

        val titleView = Dialogs.title(activity, shortTitle(title.ifBlank { File(path).name }))
        // one line; a long file name is trimmed in the middle
        (titleView as? ViewGroup)?.getChildAt(0)?.let { t ->
            (t as? TextView)?.apply {
                isSingleLine = true
                maxLines = 1
                textSize = 20f
                ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
            }
        }

        val dialog = DsmsFrameworkAlertBuilder(activity)
            .setCustomTitle(titleView)
            .setView(outer)
            .create()
        dialogRef = dialog

        fun isSoft(code: Int, mapped: Int, std: Int) = code == std ||
            (code == mapped && code != KeyEvent.KEYCODE_BACK &&
                code != KeyEvent.KEYCODE_DPAD_CENTER && code != KeyEvent.KEYCODE_ENTER)

        val playbackPress = PanelSoftkeyPress()
        outer.viewTreeObserver.addOnWindowFocusChangeListener { focused ->
            if (!focused) playbackPress.clear()
        }
        dialog.setOnKeyListener { _, code, event ->
            val action: (() -> Unit)? = when (code) {
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> togglePlay
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> ({
                    val rtl = activity.resources.configuration.layoutDirection == android.view.View.LAYOUT_DIRECTION_RTL
                    val back = (code == KeyEvent.KEYCODE_DPAD_LEFT) xor rtl
                    seek(if (back) -SEEK_MS else SEEK_MS)
                })
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> null
                else -> when {
                    isSoft(code, prefs.softkeyLeftCode, KeyEvent.KEYCODE_SOFT_LEFT) -> toggleEar
                    isSoft(code, prefs.softkeyRightCode, KeyEvent.KEYCODE_SOFT_RIGHT) -> showOptions
                    code == KeyEvent.KEYCODE_MENU -> return@setOnKeyListener true // firmware echo
                    else -> {
                        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) playbackPress.clear()
                        return@setOnKeyListener false
                    }
                }
            }
            val available = action != null && optionsRef?.isShowing != true && !closed &&
                dialog.isShowing && dialog.window?.decorView?.hasWindowFocus() == true
            val key = KeypadPressIdentity(code, event.deviceId, event.downTime)
            if (event.action == KeyEvent.ACTION_DOWN) {
                playbackPress.down(key, event.repeatCount, available && !event.isCanceled)
            } else if (event.action == KeyEvent.ACTION_UP &&
                playbackPress.up(key, event.isCanceled || event.repeatCount != 0, available)) {
                action?.invoke()
            }
            true
        }

        val noisy = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY && !closed) pausePlayback()
            }
        }
        val lifecycle = (activity as? LifecycleOwner)?.lifecycle
        val lifecycleObserver = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                playbackPress.clear()
                if (!closed) pausePlayback()
            }
            if (event == Lifecycle.Event.ON_DESTROY) dialog.dismiss()
        }
        var noisyRegistered = false
        fun dispose() {
            if (closed) return
            closed = true
            playbackPress.clear()
            optionsRef?.dismiss()
            lifecycle?.removeObserver(lifecycleObserver)
            if (noisyRegistered) runCatching { activity.unregisterReceiver(noisy) }
            session.close { focus.end() }
        }
        dialog.setOnDismissListener { dispose() }

        refreshTime()
        refreshUi()
        // Final bounds before the first frame; bar sits above the physical keys.
        dialog.window?.setGravity(Gravity.BOTTOM)
        dialog.window?.setLayout((activity.resources.displayMetrics.widthPixels * 0.96f).toInt(),
            ViewGroup.LayoutParams.WRAP_CONTENT)
        try {
            dialog.show()
            lifecycle?.addObserver(lifecycleObserver)
            noisyRegistered = runCatching {
                ContextCompat.registerReceiver(activity, noisy,
                    IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), ContextCompat.RECEIVER_NOT_EXPORTED)
                true
            }.getOrDefault(false)
            session.open(earpiece)
        } catch (e: RuntimeException) {
            runCatching { dialog.dismiss() }
            dispose()
            if (e !is android.view.WindowManager.BadTokenException) throw e
        }
    }

    /** Standard dialog polish runs first; suppress drawing until its fitted width
     * and our anchored position have both settled. No posted/on-show movement. */
    private fun alignOptionsBeforeFirstFrame(activity: Activity, parent: AlertDialog,
        options: androidx.appcompat.app.AlertDialog) {
        val parentDecor = parent.window?.decorView ?: return
        val win = options.window ?: return
        val decor = win.decorView
        val visible = android.graphics.Rect()
        val parentAt = IntArray(2)
        val childAt = IntArray(2)
        activity.window.decorView.getWindowVisibleDisplayFrame(visible)
        parentDecor.getLocationOnScreen(parentAt)
        win.setGravity(Gravity.CENTER)
        // Establish a useful center before attach, then use measured child bounds
        // below (including themed background insets) to clamp precisely.
        if (!visible.isEmpty) win.attributes = win.attributes.apply {
            y = parentAt[1] + parentDecor.height / 2 - visible.centerY()
        }
        win.setWindowAnimations(R.style.DSMS_AudioOptionsAnimation)
        decor.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                val listener = object : android.view.ViewTreeObserver.OnPreDrawListener {
                    private var passes = 0
                    override fun onPreDraw(): Boolean {
                        passes++
                        // Bound startup settling; never leave an invisible modal
                        // indefinitely if a vendor keeps requesting layout.
                        if (decor.isLayoutRequested && passes < 4) return false
                        activity.window.decorView.getWindowVisibleDisplayFrame(visible)
                        parentDecor.getLocationOnScreen(parentAt)
                        decor.getLocationOnScreen(childAt)
                        if (parent.isShowing && !visible.isEmpty && decor.height > 0) {
                            val top = AudioOptionsPosition.top(parentAt[1], parentDecor.height,
                                decor.height, visible.top, visible.bottom)
                            val delta = top - childAt[1]
                            if (delta != 0 && passes < 6) {
                                win.attributes = win.attributes.apply { y += delta }
                                return false // relayout before ANY content frame
                            }
                        }
                        decor.viewTreeObserver.removeOnPreDrawListener(this)
                        return true
                    }
                }
                decor.viewTreeObserver.addOnPreDrawListener(listener)
            }
            override fun onViewDetachedFromWindow(v: View) {}
        })
    }

}

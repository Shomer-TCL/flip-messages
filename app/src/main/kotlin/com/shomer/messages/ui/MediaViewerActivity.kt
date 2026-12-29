package com.shomer.messages.ui

import android.os.Bundle
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.DiffUtil
import androidx.room.invalidationTrackerFlow
import androidx.viewpager2.widget.ViewPager2
import coil.dispose
import coil.load
import coil.request.CachePolicy
import coil.request.videoFrameMillis
import com.shomer.messages.R
import com.shomer.messages.data.PartEntity
import com.shomer.messages.data.Repo
import com.shomer.messages.databinding.ActivityMediaBinding
import com.shomer.messages.databinding.ItemMediaPageBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * the picture viewer, redone.
 *
 * - The picture fills the whole screen (status bar hidden). It is decoded
 *   from the original file at up to 4x the screen size, and drawn through
 *   a matrix ([ZoomImageView]), so it is sharp at every zoom step.
 * - No big bars: a thin see-through counter strip on top and the soft-key
 *   strip at the bottom float over the picture and fade out after 2.5 s.
 *   Any key brings them back; while hidden, a soft-key press only shows
 *   them (so the labels are seen before acting).
 * - Keys (actions on key-up): * zoom in, # zoom out, OK zoom 2x / back.
 *   Not zoomed: Left / Right = previous / next picture. Zoomed: the D-pad
 *   pans (on key-down, repeats while held). BACK leaves zoom first, then
 *   the viewer.
 * - Soft keys: left "All" (choose a picture from a list, when there are
 *   several; else Back), center Play/Pause for videos, right "Save".
 */
class MediaViewerActivity : BaseActivity() {
    /** Always black, and it may be playing: a theme change never rebuilds it. */
    override val followsTheme get() = false

    companion object {
        const val EXTRA_CONVO_ID = "convo_id"
        const val EXTRA_PART_ID = "part_id"
        internal const val EXTRA_FILTERED_OWNER = "media.filtered_owner"
        internal const val EXTRA_FILTERED_GRANT = "media.filtered_grant"
        private const val STATE_PART_ID = "viewer.current_part_id"
    }

    private lateinit var binding: ActivityMediaBinding
    private lateinit var repo: Repo
    private var parts: List<PartEntity> = emptyList()
    private var mediaWindow = MediaWindow(emptyList(), 0, 0)
    private var galleryJob: Job? = null
    private var galleryGeneration = 0L
    private var galleryExplicit = false
    private var galleryDirty = false
    private var galleryFailure = false
    private var selectedId = -1L
    private var lastSelectedSource: AttachmentSource? = null
    private var applyingGallery = false
    private var initialPartId = -1L
    private var convoId = -1L
    private var filteredAuthorized = false
    private var roleReceiverRegistered = false
    private val roleReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == android.provider.Telephony.Sms.Intents.ACTION_DEFAULT_SMS_PACKAGE_CHANGED) {
                lifecycleScope.launch {
                    val allowed = withContext(Dispatchers.IO) {
                        android.provider.Telephony.Sms.getDefaultSmsPackage(applicationContext) == packageName
                    }
                    if (!allowed && !isFinishing) revokeMedia()
                }
            }
        }
    }
    private val pagePress = MediaPagePress()
    private var viewerDialog: android.app.Dialog? = null

    private lateinit var privacy: ConversationPrivacy

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        privacy = ConversationPrivacy(this, intent.getBooleanExtra(ConversationPrivacy.EXTRA_SECURE_SOURCE, false) ||
            savedInstanceState?.getBoolean(ConversationPrivacy.EXTRA_SECURE_SOURCE) == true)
        binding = ActivityMediaBinding.inflate(layoutInflater)
        setContentView(binding.root)
        repo = Repo.get(this)

        convoId = intent.getLongExtra(EXTRA_CONVO_ID, -1L)
        if (convoId <= 0) { finish(); return }
        filteredAuthorized = savedInstanceState == null && FilteredMediaAccess.consume(convoId,
            intent.getStringExtra(EXTRA_FILTERED_OWNER), intent.getStringExtra(EXTRA_FILTERED_GRANT))
        intent.removeExtra(EXTRA_FILTERED_OWNER)
        intent.removeExtra(EXTRA_FILTERED_GRANT)
        if (filteredAuthorized) privacy.update(true)
        lifecycleScope.launch {
            repo.db.conversations().observeHidden(convoId).collect {
                val wasSecure = privacy.protectsContent()
                privacy.update(it)
                if (wasSecure != privacy.protectsContent() && binding.pager.adapter != null) {
                    // VideoView owns a separate SurfaceView. Retire an attached
                    // surface before constructing one with the new capture policy.
                    val position = binding.pager.currentItem
                    stopPlayback()
                    binding.pager.adapter = PageAdapter(parts) { showBarsBriefly() }
                    binding.pager.setCurrentItem(position, false)
                }
            }
        }
        initialPartId = savedInstanceState?.getLong(STATE_PART_ID, -1L)?.takeIf { it > 0 }
            ?: intent.getLongExtra(EXTRA_PART_ID, -1L)
        selectedId = initialPartId

        binding.pager.isSaveFromParentEnabled = false
        binding.pager.orientation = ViewPager2.ORIENTATION_HORIZONTAL
        // keep the neighbours ready: Left / Right shows the next picture at once
        binding.pager.offscreenPageLimit = 1
        goFullScreen()

        // the soft-key strip is see-through over the picture: white labels
        // with a soft shadow read on any photo (the viewer stays dark on
        // purpose, whatever the app theme)
        val bar = binding.softkeyBar
        bar.root.setBackgroundColor(android.graphics.Color.TRANSPARENT)
        for (t in listOf(bar.softLeft, bar.softCenter, bar.softRight)) {
            t.setTextColor(android.graphics.Color.WHITE)
            t.setShadowLayer(3f * resources.displayMetrics.density, 0f, 0f, android.graphics.Color.BLACK)
            t.gravity = android.view.Gravity.CENTER
        }
        softkeys = Softkeys(this, binding.softkeyBar)

        binding.pager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                if (applyingGallery || position != binding.pager.currentItem) return
                val p = parts.getOrNull(position) ?: return
                val source = AttachmentSource.of(p)
                selectedId = p.id
                if (lastSelectedSource != source) {
                    pagePress.cancel()
                    stopPlayback()
                    resetOtherPages()
                    lastSelectedSource = source
                }
                onZoomChanged()
                updateMediaSoftkeys()
                // Fetch an overlapping bounded window before reaching an edge.
                if (position < 5 && mediaWindow.before > 0 ||
                    position >= parts.size - 5 && mediaWindow.after > 0) requestGallery(p.id)
            }

            override fun onPageScrollStateChanged(state: Int) {
                // An in-flight swipe invalidates keys captured on the previous frame.
                if (state != ViewPager2.SCROLL_STATE_IDLE) pagePress.cancel()
            }
        })

        binding.pager.visibility = View.INVISIBLE
        showGalleryStatus(failed = false)
        binding.mediaStatus.setOnClickListener {
            if (galleryFailure && !isFinishing) requestGallery(selectedId)
        }
        lifecycleScope.launch {
            repo.db.conversations().observeMediaPolicy(convoId).collect { policy ->
                if (policy == 0) filteredAuthorized = false
                if (policy != 0 && !(policy == 1 && filteredAuthorized) && !isFinishing) {
                    revokeMedia()
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                repo.db.invalidationTrackerFlow("parts", "messages", "conversations").collect {
                    if (galleryExplicit) galleryDirty = true else requestGallery(selectedId)
                }
            }
        }
    }

    /** Latest requested window wins; stable source identity preserves zoom and
     * the exact decoder when an unrelated message or media row changes. */
    private fun requestGallery(wanted: Long, step: Int = 0, reopenChooser: Boolean = false) {
        val generation = ++galleryGeneration
        galleryJob?.cancel()
        galleryExplicit = step != 0 || reopenChooser
        if (binding.pager.visibility != View.VISIBLE) showGalleryStatus(failed = false)
        galleryJob = lifecycleScope.launch {
            try {
                val role = withContext(Dispatchers.IO) {
                    android.provider.Telephony.Sms.getDefaultSmsPackage(applicationContext) == packageName
                }
                val next = if (role) repo.mediaWindow(convoId, wanted, filteredAuthorized) else null
                if (generation != galleryGeneration || isFinishing ||
                    !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return@launch
                if (next == null) {
                    stopPlayback()
                    binding.pager.adapter = null
                    parts = emptyList()
                    binding.pager.visibility = View.INVISIBLE
                    unavailable()
                    finish()
                    return@launch
                }
                val anchor = if (wanted > 0) next.index(wanted) else 0
                val target = (anchor + step).coerceIn(0, next.parts.lastIndex)
                val old = parts
                val oldSource = lastSelectedSource
                val source = AttachmentSource.of(next.parts[target])
                val diff = withContext(Dispatchers.Default) {
                    DiffUtil.calculateDiff(object : DiffUtil.Callback() {
                        override fun getOldListSize() = old.size
                        override fun getNewListSize() = next.parts.size
                        override fun areItemsTheSame(o: Int, n: Int) = old[o].id == next.parts[n].id
                        override fun areContentsTheSame(o: Int, n: Int) =
                            AttachmentSource.of(old[o]) == AttachmentSource.of(next.parts[n])
                    }, false)
                }
                if (generation != galleryGeneration || isFinishing ||
                    !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) ||
                    selectedId != wanted && wanted > 0) return@launch
                val wasHidden = binding.pager.visibility != View.VISIBLE
                applyingGallery = true
                try {
                    if (oldSource != null && oldSource != source) {
                        viewerDialog?.dismiss()
                        pagePress.cancel()
                        stopPlayback()
                    }
                    mediaWindow = next
                    parts = next.parts
                    selectedId = next.parts[target].id
                    lastSelectedSource = source
                    val existing = binding.pager.adapter as? PageAdapter
                    if (existing == null) binding.pager.adapter = PageAdapter(parts) { showBarsBriefly() }
                    else {
                        existing.applyWindow(parts, diff)
                        // A resumed page needs fresh file evidence even when
                        // its database row did not change. Rebind only it.
                        if (wasHidden && oldSource == source) existing.notifyItemChanged(target)
                    }
                    if (binding.pager.currentItem != target) binding.pager.setCurrentItem(target, false)
                    binding.pager.visibility = View.VISIBLE
                    hideGalleryStatus()
                    updateMediaSoftkeys()
                    onZoomChanged()
                } finally { applyingGallery = false }
                if (reopenChooser && hasWindowFocus()) chooseMedia()
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                if (generation == galleryGeneration && !isFinishing &&
                    lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                    // An unverified cache must not be shown as current after
                    // a failed privacy/metadata query. The exact selected ID
                    // remains available for an explicit retry.
                    stopPlayback()
                    binding.pager.visibility = View.INVISIBLE
                    binding.pager.adapter = null
                    parts = emptyList()
                    showGalleryStatus(failed = true)
                }
            } finally {
                if (generation == galleryGeneration) {
                    galleryExplicit = false
                    if (galleryDirty && !isFinishing && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                        galleryDirty = false
                        requestGallery(selectedId)
                    }
                }
            }
        }
    }

    private fun moveMedia(delta: Int) {
        val p = currentPart() ?: return
        val next = binding.pager.currentItem + delta
        if (next in parts.indices) binding.pager.setCurrentItem(next, true)
        else if (delta < 0 && mediaWindow.before > 0 || delta > 0 && mediaWindow.after > 0)
            requestGallery(p.id, delta)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(ConversationPrivacy.EXTRA_SECURE_SOURCE, privacy.hasPrivateHistory())
        currentPart()?.let { outState.putLong(STATE_PART_ID, it.id) }
        super.onSaveInstanceState(outState)
    }

    /** The status is not one of the auto-hiding bars, and never steals
     * keypad focus. A valid existing window stays visible on refresh. */
    private fun showGalleryStatus(failed: Boolean) {
        galleryFailure = failed
        binding.mediaStatus.setText(if (failed) R.string.viewer_read_error else R.string.media_loading)
        binding.mediaStatus.isClickable = failed
        binding.mediaStatus.visibility = View.VISIBLE
    }

    private fun hideGalleryStatus() {
        galleryFailure = false
        binding.mediaStatus.isClickable = false
        binding.mediaStatus.visibility = View.GONE
    }

    private fun revokeMedia() {
        ++galleryGeneration
        galleryJob?.cancel()
        stopPlayback()
        binding.pager.visibility = View.INVISIBLE
        binding.pager.adapter = null
        hideGalleryStatus()
        unavailable()
        finish()
    }

    override fun onStart() {
        super.onStart()
        if (!roleReceiverRegistered) {
            runCatching {
                ContextCompat.registerReceiver(this, roleReceiver,
                    IntentFilter(android.provider.Telephony.Sms.Intents.ACTION_DEFAULT_SMS_PACKAGE_CHANGED),
                    ContextCompat.RECEIVER_EXPORTED)
                roleReceiverRegistered = true
            }
        }
    }

    private fun unavailable() {
        DsmsToast.makeText(this, R.string.thread_attachment_unavailable,
            android.widget.Toast.LENGTH_SHORT).show()
    }

    private suspend fun visibleFile(candidate: PartEntity): PartEntity? {
        return VisibleAttachment.load(applicationContext, repo, convoId, candidate, exactSource = true,
            allowFiltered = filteredAuthorized)
    }

    // ---------------- thin auto-hiding bars ----------------
    private val barsHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var barsShown = true
    private val hideBarsRunnable = Runnable { setBars(false) }
    private val barsPress = MediaBarsPress()

    private fun goFullScreen() {
        androidx.core.view.WindowCompat.getInsetsController(window, window.decorView).apply {
            hide(androidx.core.view.WindowInsetsCompat.Type.statusBars())
            systemBarsBehavior = androidx.core.view.WindowInsetsControllerCompat
                .BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        scheduleHideBars()
    }

    private fun setBars(show: Boolean) {
        barsShown = show
        for (v in listOf(binding.mediaTopBar, binding.mediaBottomBar)) {
            v.animate().cancel()
            if (show) {
                v.visibility = View.VISIBLE
                v.animate().alpha(1f).setDuration(120).start()
            } else {
                v.animate().alpha(0f).setDuration(250)
                    .withEndAction { if (!barsShown) v.visibility = View.INVISIBLE }.start()
            }
        }
    }

    private fun scheduleHideBars() {
        barsHandler.removeCallbacks(hideBarsRunnable)
        // a playing video keeps its progress strip up
        barsHandler.postDelayed(hideBarsRunnable, 2500)
    }

    private fun showBarsBriefly() {
        if (!barsShown) setBars(true)
        scheduleHideBars()
    }

    private fun isRevealOnlyKey(code: Int): Boolean = code != KeyEvent.KEYCODE_BACK &&
        !isViewerOkKey(code) && (code == KeyEvent.KEYCODE_MENU || code == KeyEvent.KEYCODE_SOFT_LEFT ||
            code == KeyEvent.KEYCODE_SOFT_RIGHT || code == prefs.softkeyLeftCode || code == prefs.softkeyRightCode)

    private fun isViewerOkKey(code: Int): Boolean = code == KeyEvent.KEYCODE_DPAD_CENTER ||
        code == KeyEvent.KEYCODE_ENTER || code == KeyEvent.KEYCODE_NUMPAD_ENTER

    override fun onDestroy() {
        barsHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun updateCounter(position: Int) {
        val p = parts.getOrNull(position)
        val iv = if (p?.isImage() == true) currentImageView() else null
        // the zoom level shows next to the counter while zoomed
        val zoom = if (iv != null && (iv.isZoomedIn || iv.percent < 100))
            "  \u00B7  " + getString(R.string.viewer_zoom_pct, iv.percent) else ""
        binding.mediaCounter.text = getString(R.string.media_counter, mediaWindow.ordinal(position), mediaWindow.total) + zoom
        binding.mediaName.text = p?.fileName ?: ""
    }

    private fun currentPart(): PartEntity? = parts.getOrNull(binding.pager.currentItem)

    /** id of the part whose video session is active (playing OR paused) */
    private var activeVideoPartId = -1L
    private var activeVideoView: android.widget.VideoView? = null
    private var activePoster: android.widget.ImageView? = null
    private var activeBadge: android.widget.ImageView? = null
    private var playbackGeneration = 0L

    /** the live player behind the VideoView — needed for PRECISE seeking:
     *  default seeks snap BACKWARD to the previous keyframe, so a forward hop
     *  smaller than the keyframe gap lands where it started (looked dead) */
    private var activeMediaPlayer: android.media.MediaPlayer? = null

    private val progressHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val progressTicker = object : Runnable {
        override fun run() {
            updateVideoProgress()
            if (isVideoPlaying()) progressHandler.postDelayed(this, 500)
        }
    }

    private fun fmtTime(ms: Int): String {
        val total = (ms / 1000).coerceAtLeast(0)
        return "%d:%02d".format(total / 60, total % 60)
    }

    private fun updateVideoProgress() {
        val vv = currentVideoView()
        if (vv == null || activeVideoPartId == -1L) {
            binding.videoProgressRow.visibility = View.GONE
            return
        }
        try {
            val dur = vv.duration
            if (dur <= 0) return
            binding.videoProgressRow.visibility = View.VISIBLE
            binding.videoSeekBar.max = dur
            binding.videoSeekBar.progress = vv.currentPosition.coerceIn(0, dur)
            binding.videoElapsed.text = fmtTime(vv.currentPosition)
            binding.videoTotal.text = fmtTime(dur)
        } catch (_: Exception) {}
    }

    private fun startProgressTicker() {
        progressHandler.removeCallbacks(progressTicker)
        progressHandler.post(progressTicker)
    }

    private fun currentVideoView(): android.widget.VideoView? {
        val p = currentPart() ?: return null
        if (!p.isVideo()) return null
        return binding.pager.findViewWithTag("video_${p.id}")
    }

    private fun isVideoPlaying(): Boolean =
        try { currentVideoView()?.isPlaying == true } catch (_: Exception) { false }


    /** Soft keys: left "All" (several pictures) or Back, center Play/Pause
     *  for videos, right Save. */
    private fun updateMediaSoftkeys(forcePlaying: Boolean? = null) {
        val p = currentPart()
        val playing = forcePlaying ?: isVideoPlaying()
        val center = when {
            p != null && p.isVideo() && playing -> getString(R.string.pause)
            p != null && p.isVideo() -> getString(R.string.play)
            else -> ""
        }
        val several = mediaWindow.total > 1
        softkeys?.set(
            if (several) getString(R.string.viewer_all) else getString(R.string.back),
            center, getString(R.string.save),
            onLeft = { if (several) chooseMedia() else finish() },
            onCenter = { if (currentPart()?.isVideo() == true) playCurrent() },
            onRight = { saveCurrent() },
            onMenu = { viewerOptions() }
        )
        // the viewer's bar shows even with softkeys off
        binding.softkeyBar.root.visibility =
            if (com.shomer.messages.util.Prefs.get(this).touchMode)
                View.GONE else View.VISIBLE
        updateCounter(binding.pager.currentItem)
    }

    /** "All": pick which picture / video to show, as a themed list with
     *  small previews; the current one is preselected. */
    private fun chooseMedia() {
        val dp = { v: Int -> (v * resources.displayMetrics.density).toInt() }
        val snapshot = parts
        val newer = mediaWindow.before > 0
        val older = mediaWindow.after > 0
        val head = if (newer) 1 else 0
        val labels = snapshot.mapIndexed { i, p ->
            getString(R.string.media_counter, mediaWindow.ordinal(i), mediaWindow.total) +
                (if (p.isVideo()) "  \u25B6" else "")
        }
        val adapter = object : android.widget.BaseAdapter() {
            override fun getCount() = snapshot.size + head + if (older) 1 else 0
            override fun getItem(i: Int): Any = snapshot.getOrNull(i - head) ?: i
            override fun getItemId(i: Int) = snapshot.getOrNull(i - head)?.id ?: (-i - 1L)
            override fun getView(i: Int, convert: View?, parent: ViewGroup): View {
                val row = (convert as? android.widget.LinearLayout) ?: android.widget.LinearLayout(parent.context).apply {
                    orientation = android.widget.LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    setPadding(dp(12), dp(3), dp(12), dp(3))
                    background = androidx.core.content.ContextCompat.getDrawable(parent.context, R.drawable.bg_dialog_item)
                    addView(android.widget.ImageView(parent.context).apply {
                        scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
                    }, android.widget.LinearLayout.LayoutParams(dp(40), dp(40)))
                    addView(android.widget.TextView(parent.context).apply {
                        textSize = 15f
                        setPadding(dp(10), 0, 0, 0)
                        androidx.core.content.ContextCompat.getColorStateList(parent.context, R.color.dialog_item_text)
                            ?.let { setTextColor(it) }
                    })
                }
                val p = snapshot.getOrNull(i - head)
                val thumb = row.getChildAt(0) as android.widget.ImageView
                thumb.dispose()
                thumb.setImageDrawable(null)
                if (p != null) thumb.load(File(p.filePath)) {
                    size(dp(40), dp(40))
                    memoryCachePolicy(CachePolicy.DISABLED)
                    diskCachePolicy(CachePolicy.DISABLED)
                    if (p.isVideo()) videoFrameMillis(1000)
                }
                (row.getChildAt(1) as android.widget.TextView).text = if (p == null)
                    getString(if (i == 0 && newer) R.string.media_newer else R.string.media_older)
                    else labels[i - head]
                return row
            }
        }
        val d = DsmsAlertBuilder(this)
            .setCustomTitle(Dialogs.title(this, getString(R.string.viewer_all_title)))
            .setAdapter(adapter) { _, which ->
                val item = snapshot.getOrNull(which - head)
                if (item != null) {
                    val pos = parts.indexOfFirst { it.id == item.id }
                    if (pos >= 0) binding.pager.setCurrentItem(pos, false)
                } else {
                    val edge = if (which == 0 && newer) snapshot.first() else snapshot.last()
                    selectedId = edge.id
                    requestGallery(edge.id, if (which == 0 && newer) -1 else 1, reopenChooser = true)
                }
            }
            .create()
        // the cursor starts on the picture being viewed (DialogPolish)
        d.window?.decorView?.setTag(R.id.dsms_default_row, binding.pager.currentItem + head)
        viewerDialog = d
        d.show()
    }

    // ---------------- zoom ----------------
    private fun currentImageView(): ZoomImageView? {
        val rv = binding.pager.getChildAt(0) as? androidx.recyclerview.widget.RecyclerView
            ?: return null
        val page = rv.layoutManager?.findViewByPosition(binding.pager.currentItem) ?: return null
        return page.findViewById(R.id.pageImage)
    }

    private fun currentPicture(): ZoomImageView? =
        if (currentPart()?.isImage() == true) currentImageView() else null

    private fun resetOtherPages() {
        val rv = binding.pager.getChildAt(0) as? androidx.recyclerview.widget.RecyclerView ?: return
        for (i in 0 until rv.childCount) {
            val iv = rv.getChildAt(i).findViewById<ZoomImageView>(R.id.pageImage) ?: continue
            if (iv !== currentImageView()) iv.reset()
        }
    }

    /** zoomed pictures own the swipe (touch phones pan instead) */
    private fun onZoomChanged() {
        val z = currentPicture()?.isZoomedIn == true
        binding.pager.isUserInputEnabled = !z
        updateCounter(binding.pager.currentItem)
    }

    // touch phones: pinch / double tap zoom, drag pans while zoomed
    private var panLastX = 0f
    private var panLastY = 0f
    private val tapDetector by lazy {
        android.view.GestureDetector(this,
            object : android.view.GestureDetector.SimpleOnGestureListener() {
                override fun onDoubleTap(e: android.view.MotionEvent): Boolean {
                    currentPicture()?.toggle(); onZoomChanged(); return true
                }
            })
    }
    private val pinchDetector by lazy {
        android.view.ScaleGestureDetector(this,
            object : android.view.ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(d: android.view.ScaleGestureDetector): Boolean {
                    currentPicture()?.scaleBy(d.scaleFactor); onZoomChanged(); return true
                }
            })
    }

    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        if (ev.actionMasked == android.view.MotionEvent.ACTION_DOWN) showBarsBriefly()
        if (com.shomer.messages.util.Prefs.get(this).touchMode) {
            tapDetector.onTouchEvent(ev)
            pinchDetector.onTouchEvent(ev)
            if (pinchDetector.isInProgress) return true
            val iv = currentPicture()
            if (iv != null && iv.isZoomedIn) {
                when (ev.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN -> { panLastX = ev.x; panLastY = ev.y }
                    android.view.MotionEvent.ACTION_MOVE -> {
                        iv.pan(ev.x - panLastX, ev.y - panLastY)
                        panLastX = ev.x; panLastY = ev.y
                    }
                }
                return true
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun playCurrent() {
        val candidate = currentPart()?.takeIf { it.isVideo() } ?: return
        lifecycleScope.launch {
            val p = visibleFile(candidate)
            if (!hasWindowFocus() || currentPart()?.id != candidate.id) return@launch
            if (p == null) unavailable() else playVisible(p)
        }
    }

    private fun playVisible(p: PartEntity) {
        val vv = binding.pager.findViewWithTag<android.widget.VideoView>("video_${p.id}") ?: return
        val poster = binding.pager.findViewWithTag<android.widget.ImageView>("poster_${p.id}")
        val badge = binding.pager.findViewWithTag<android.widget.ImageView>("badge_${p.id}")
        try {
            if (vv.isPlaying) {
                // PAUSE, not stop: position is kept, poster stays hidden so the
                // paused frame remains visible
                vv.pause()
                updateMediaSoftkeys(forcePlaying = false)
                updateVideoProgress() // freeze the bar at the paused position
                return
            }
            if (activeVideoPartId == p.id && activeVideoView === vv) {
                // resume a paused session
                vv.start()
                updateMediaSoftkeys(forcePlaying = true)
                startProgressTicker()
                return
            }
            stopPlayback()
            val generation = ++playbackGeneration
            val source = AttachmentSource.of(p)
            activeVideoPartId = p.id
            activeVideoView = vv
            activePoster = poster
            activeBadge = badge
            fun owns(): Boolean = generation == playbackGeneration && activeVideoView === vv &&
                currentPart()?.let { AttachmentSource.of(it) } == source
            vv.setOnPreparedListener { mp ->
                if (!owns()) return@setOnPreparedListener
                activeMediaPlayer = mp
                // the still frame sits ABOVE the video surface — hide it now
                poster?.visibility = View.GONE
                badge?.visibility = View.GONE
                updateMediaSoftkeys(forcePlaying = true)
                // The first tick can run while VideoView is still preparing.
                // Queue a fresh tick after the current player becomes ready.
                startProgressTicker()
            }
            vv.setOnCompletionListener {
                if (!owns()) return@setOnCompletionListener
                poster?.visibility = View.VISIBLE
                badge?.visibility = View.VISIBLE
                stopPlayback()
                updateMediaSoftkeys()
                binding.videoProgressRow.visibility = View.GONE
            }
            vv.setOnErrorListener { _, _, _ ->
                if (!owns()) return@setOnErrorListener true
                poster?.visibility = View.VISIBLE
                stopPlayback()
                updateMediaSoftkeys()
                showInAppVideoFailure()
                true
            }
            vv.setVideoPath(p.filePath)
            vv.start()
            updateMediaSoftkeys(forcePlaying = true)
            startProgressTicker()
        } catch (_: Exception) {
            showInAppVideoFailure()
        }
    }

    private fun showInAppVideoFailure() {
        stopPlayback()
        DsmsToast.makeText(this, R.string.video_in_app_playback_failed, android.widget.Toast.LENGTH_LONG).show()
    }

    /** Skip a bit on a tap; hold for continuous fast-forward / rewind. */
    private fun seekBy(forward: Boolean, repeatCount: Int) {
        val vv = currentVideoView() ?: return
        try {
            // taps use a large stride because seeking snaps to keyframes — a
            // small hop can land back on the same frame and look like nothing
            val delta = if (repeatCount == 0) 10_000 else 15_000
            val dur = vv.duration
            if (dur <= 0) return
            // clamp short of the end: seeking TO the end fires the completion
            // handler, which resets to the poster — it looked like a restart
            val ceiling = (dur - 1500).coerceAtLeast(0)
            val target = (vv.currentPosition + if (forward) delta else -delta)
                .coerceIn(0, ceiling)
            val mp = activeMediaPlayer
            if (mp != null && android.os.Build.VERSION.SDK_INT >= 26) {
                // SEEK_CLOSEST decodes forward from the prior keyframe to land
                // exactly where asked — forward taps actually move now
                mp.seekTo(target.toLong(), android.media.MediaPlayer.SEEK_CLOSEST)
            } else {
                vv.seekTo(target)
            }
            updateVideoProgress()
        } catch (_: Exception) {}
    }

    private fun openWithSystemPlayer(candidate: PartEntity) {
        lifecycleScope.launch {
            val p = visibleFile(candidate)
            if (p == null) { unavailable(); return@launch }
            if (currentPart()?.id != candidate.id || isFinishing) return@launch
            try {
                val uri = androidx.core.content.FileProvider.getUriForFile(
                    this@MediaViewerActivity, "$packageName.fileprovider", File(p.filePath)
                )
                val view = android.content.Intent(android.content.Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, p.mimeType)
                    addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(android.content.Intent.createChooser(view, getString(R.string.open_with_system)))
            } catch (_: Exception) {
                unavailable()
            }
        }
    }

    /** MENU: fallback actions for files this phone's codecs struggle with. */
    private fun viewerOptions() {
        val p = currentPart() ?: return
        val dialog = DsmsAlertBuilder(this)
            .setItems(arrayOf(
                getString(R.string.open_with_system), getString(R.string.save)
            )) { _, which ->
                if (currentPart()?.id == p.id) when (which) {
                    0 -> openWithSystemPlayer(p)
                    1 -> saveCurrent(p)
                }
            }.create()
        viewerDialog = dialog
        dialog.show()
    }

    private fun stopPlayback() {
        // Retire the exact old player session before touching any surface.
        ++playbackGeneration
        activeVideoPartId = -1L
        activeMediaPlayer = null
        val vv = activeVideoView
        val poster = activePoster
        val badge = activeBadge
        activeVideoView = null
        activePoster = null
        activeBadge = null
        if (vv != null) runCatching {
            vv.setOnPreparedListener(null)
            vv.setOnCompletionListener(null)
            vv.setOnErrorListener(null)
            vv.stopPlayback()
        }
        poster?.visibility = View.VISIBLE
        badge?.visibility = View.VISIBLE
        updateMediaSoftkeys()
        progressHandler.removeCallbacks(progressTicker)
        binding.videoProgressRow.visibility = View.GONE
    }

    private fun saveCurrent(candidate: PartEntity? = currentPart()) {
        if (candidate == null) return
        lifecycleScope.launch {
            val p = visibleFile(candidate)
            if (p == null) { unavailable(); return@launch }
            if (currentPart()?.id != candidate.id || isFinishing) return@launch
            val loc = withContext(Dispatchers.IO) { Saver.save(this@MediaViewerActivity, File(p.filePath), p.fileName, p.mimeType) }
            com.shomer.messages.ui.DsmsToast.makeText(
                this@MediaViewerActivity,
                if (loc != null) getString(R.string.saved_to, loc) else getString(R.string.save_failed),
                android.widget.Toast.LENGTH_SHORT
            ).show()
        }
    }

    override fun onStop() {
        if (roleReceiverRegistered) {
            runCatching { unregisterReceiver(roleReceiver) }
            roleReceiverRegistered = false
        }
        ++galleryGeneration
        galleryJob?.cancel()
        galleryExplicit = false
        galleryDirty = false
        binding.pager.visibility = View.INVISIBLE
        hideGalleryStatus()
        super.onStop()
    }

    override fun onPause() {
        pagePress.cancel()
        barsPress.cancel()
        super.onPause()
        stopPlayback()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) {
            pagePress.cancel()
            barsPress.cancel()
        }
    }


    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN)
            return super.dispatchKeyEvent(event)
        val key = KeypadPressIdentity(code, event.deviceId, event.downTime)
        // Any key shows the bars. A reveal-only press and its MENU echo own distinct key events.
        if (event.action == KeyEvent.ACTION_DOWN) {
            val wasHidden = !barsShown
            showBarsBriefly()
            if (barsPress.down(key, event.eventTime, event.repeatCount != 0,
                    wasHidden, isRevealOnlyKey(code), code == KeyEvent.KEYCODE_MENU)) {
                pagePress.cancel()
                return true
            }
        } else if (event.action == KeyEvent.ACTION_UP && barsPress.up(key)) {
            return true
        }

        val iv = currentPicture()
        val zoomed = iv?.isZoomedIn == true
        val back = code == KeyEvent.KEYCODE_DPAD_LEFT
        val action = when (code) {
            KeyEvent.KEYCODE_STAR -> MediaPagePress.Action.ZOOM_IN
            KeyEvent.KEYCODE_POUND -> MediaPagePress.Action.ZOOM_OUT
            KeyEvent.KEYCODE_BACK -> MediaPagePress.Action.LEAVE_ZOOM.takeIf { zoomed || pagePress.owns(code) }
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN ->
                MediaPagePress.Action.PAN.takeIf { iv?.canPanY() == true || pagePress.owns(code) }
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> when {
                zoomed -> MediaPagePress.Action.PAN
                isVideoPlaying() -> MediaPagePress.Action.SEEK
                back -> MediaPagePress.Action.PREVIOUS
                else -> MediaPagePress.Action.NEXT
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER ->
                MediaPagePress.Action.PLAY_OR_ZOOM
            else -> null
        }
        if (action == MediaPagePress.Action.PLAY_OR_ZOOM && binding.pager.visibility != View.VISIBLE) {
            if (!galleryFailure) {
                pagePress.cancel()
                return true // query owns the pending state; repeated OK is not a retry
            }
            val retry = MediaPagePress.Action.RETRY
            val retryIdentity = selectedId.coerceAtLeast(0)
            if (event.action == KeyEvent.ACTION_DOWN)
                pagePress.down(key, retryIdentity, retry, event.repeatCount > 0, hasWindowFocus())
            else if (event.action == KeyEvent.ACTION_UP &&
                pagePress.up(key, retryIdentity, retry, event.isCanceled, hasWindowFocus()))
                requestGallery(selectedId)
            return true
        }
        if (action != null) {
            val partId = currentPart()?.id
            val active = hasWindowFocus() && binding.pager.scrollState == ViewPager2.SCROLL_STATE_IDLE
            val step = 48 * resources.displayMetrics.density
            if (event.action == KeyEvent.ACTION_DOWN &&
                pagePress.down(key, partId, action, event.repeatCount > 0, active)) {
                // Pan and seek remain repeatable; release actions never repeat.
                when (action) {
                    MediaPagePress.Action.PAN -> when (code) {
                        KeyEvent.KEYCODE_DPAD_UP -> iv?.pan(0f, step)
                        KeyEvent.KEYCODE_DPAD_DOWN -> iv?.pan(0f, -step)
                        else -> iv?.pan(if (back) step else -step, 0f)
                    }
                    MediaPagePress.Action.SEEK -> seekBy(!back, event.repeatCount)
                    else -> Unit
                }
            } else if (event.action == KeyEvent.ACTION_UP &&
                pagePress.up(key, partId, action, event.isCanceled, active)) {
                when (action) {
                    MediaPagePress.Action.PREVIOUS, MediaPagePress.Action.NEXT -> {
                        moveMedia(if (back) -1 else 1)
                    }
                    MediaPagePress.Action.PLAY_OR_ZOOM -> {
                        if (iv != null && iv.isShown) { iv.toggle(); onZoomChanged() }
                        else if (currentVideoView() != null) playCurrent()
                        else binding.pager.adapter?.notifyItemChanged(binding.pager.currentItem)
                    }
                    MediaPagePress.Action.ZOOM_IN -> { iv?.zoomIn(); onZoomChanged() }
                    MediaPagePress.Action.ZOOM_OUT -> { iv?.zoomOut(); onZoomChanged() }
                    MediaPagePress.Action.LEAVE_ZOOM -> { iv?.reset(); onZoomChanged() }
                    else -> Unit
                }
            }
            return true
        }
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) pagePress.cancel()
        if (softkeys?.handleKey(event) == true) return true
        return super.dispatchKeyEvent(event)
    }

    inner class PageAdapter(
        private var parts: List<PartEntity>,
        private val onTap: () -> Unit
    ) : RecyclerView.Adapter<PageAdapter.VH>() {

        init { setHasStableIds(true) }
        override fun getItemId(position: Int): Long = parts[position].id
        fun applyWindow(next: List<PartEntity>, diff: DiffUtil.DiffResult) {
            parts = next
            diff.dispatchUpdatesTo(this)
        }
        inner class VH(val b: ItemMediaPageBinding) : RecyclerView.ViewHolder(b.root) {
            var bindGeneration = 0L
            var loadJob: Job? = null
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
            VH(ItemMediaPageBinding.inflate(LayoutInflater.from(parent.context), parent, false).also {
                it.pageVideo.setSecure(privacy.protectsContent())
            })

        override fun getItemCount(): Int = parts.size

        private fun resetHolder(holder: VH) {
            ++holder.bindGeneration
            holder.loadJob?.cancel()
            holder.loadJob = null
            if (activeVideoView === holder.b.pageVideo) stopPlayback()
            else runCatching { holder.b.pageVideo.stopPlayback() }
            val img = holder.b.pageImage as ZoomImageView
            img.onChanged = null
            img.dispose()
            img.setImageDrawable(null)
            img.tag = null
            holder.b.pageVideo.tag = null
            holder.b.pagePlayBadge.tag = null
            holder.b.pagePlayBadge.visibility = View.GONE
            holder.b.pageImage.visibility = View.GONE
            holder.b.pageVideo.visibility = View.GONE
            holder.b.pageLabel.visibility = View.GONE
            holder.itemView.setOnClickListener(null)
        }

        override fun onViewRecycled(holder: VH) {
            resetHolder(holder)
            super.onViewRecycled(holder)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            resetHolder(holder)
            val p = parts[position]
            val source = AttachmentSource.of(p)
            val generation = holder.bindGeneration
            val img = holder.b.pageImage as ZoomImageView
            fun owns(): Boolean = holder.bindGeneration == generation &&
                binding.pager.adapter === this@PageAdapter &&
                parts.getOrNull(holder.bindingAdapterPosition)?.let { AttachmentSource.of(it) } == source &&
                !isFinishing && !isDestroyed
            holder.b.pageLabel.visibility = View.VISIBLE
            holder.b.pageLabel.setText(R.string.media_loading)
            holder.itemView.setOnClickListener { onTap() }
            holder.loadJob = lifecycleScope.launch {
                val available = VisibleAttachment.load(applicationContext, repo, convoId, p, exactSource = true,
                    allowFiltered = filteredAuthorized)
                if (!owns()) return@launch
                if (available == null) {
                    holder.b.pageLabel.setText(R.string.thread_attachment_unavailable)
                    holder.itemView.setOnClickListener {
                        if (owns()) notifyItemChanged(holder.bindingAdapterPosition)
                    }
                    return@launch
                }
                holder.b.pageLabel.visibility = View.GONE
                bindComplete(holder, available, img, ::owns)
            }
        }

        private fun bindComplete(holder: VH, p: PartEntity, img: ZoomImageView, owns: () -> Boolean) {
            when {
                p.isImage() -> {
                    holder.b.pagePlayBadge.visibility = View.GONE
                    img.visibility = View.VISIBLE
                    img.fillAllowed = true
                    // sharp — decode from the original file
                    // at up to 4x the screen's long side (room for full
                    // zoom), never upscaled, full colour, no crossfade blur
                    val dm = holder.itemView.resources.displayMetrics
                    val maxPx = (maxOf(dm.widthPixels, dm.heightPixels) * 4).coerceIn(960, 1600)
                    // SHARPNESS FIX. Real cause of the blurry,
                    // jagged look: the big decode (up to 1280 px, kept for
                    // zoom) was drawn at ~1/4-1/5 size through the image
                    // matrix as a HARDWARE bitmap. The GPU shrinks that with
                    // plain bilinear filtering and no mipmaps, which reads
                    // only 4 of every ~25 source pixels: thin text breaks
                    // up and edges stair-step. The phone's Gallery decodes
                    // to the screen size instead. Now: a normal (software)
                    // bitmap with MIPMAPS, so the GPU shrinks it from
                    // properly averaged smaller copies (sharp at the start
                    // size, like Gallery) and still has every original
                    // pixel when zooming in. The stored file is the
                    // original part as received (no recompression here).
                    img.load(File(p.filePath)) {
                        size(maxPx, maxPx)
                        scale(coil.size.Scale.FIT)
                        precision(coil.size.Precision.INEXACT)
                        allowRgb565(false)
                        allowHardware(false)          // mipmaps need a normal bitmap
                        crossfade(false)
                        // A private attachment path/id may be reused or its bytes
                        // replaced. Decode the actual file instead of keying a
                        // cache on its mutable metadata or reusing a thumbnail.
                        memoryCachePolicy(CachePolicy.DISABLED)
                        diskCachePolicy(CachePolicy.DISABLED)
                        listener(onSuccess = { _, r ->
                            if (!owns()) return@listener
                            (r.drawable as? android.graphics.drawable.BitmapDrawable)?.let { bd ->
                                bd.bitmap?.setHasMipMap(true)
                                bd.setFilterBitmap(true)
                                bd.setAntiAlias(true)
                                img.invalidate()
                            }
                        }, onError = { _, _ ->
                            if (owns()) {
                                img.visibility = View.GONE
                                holder.b.pageLabel.visibility = View.VISIBLE
                                holder.b.pageLabel.setText(R.string.thread_attachment_unavailable)
                            }
                        })
                    }
                    img.onChanged = {
                        if (owns() && binding.pager.currentItem == holder.bindingAdapterPosition) onZoomChanged()
                    }
                }
                p.isVideo() -> {
                    holder.b.pageVideo.visibility = View.VISIBLE
                    holder.b.pageVideo.tag = "video_${p.id}"
                    img.visibility = View.VISIBLE
                    img.tag = "poster_${p.id}"
                    img.fillAllowed = false
                    img.load(File(p.filePath)) {
                        videoFrameMillis(1000) // frame zero is often black
                        size(480, 480)
                        memoryCachePolicy(CachePolicy.DISABLED)
                        diskCachePolicy(CachePolicy.DISABLED)
                        crossfade(false)
                    }
                    // play badge on a DEDICATED overlay view, tagged so
                    // playback can hide it
                    holder.b.pagePlayBadge.visibility = View.VISIBLE
                    holder.b.pagePlayBadge.tag = "badge_${p.id}"
                }
                else -> {
                    holder.b.pageLabel.visibility = View.VISIBLE
                    holder.b.pageLabel.text = p.fileName
                }
            }
            holder.itemView.setOnClickListener { onTap() }
        }
    }
}

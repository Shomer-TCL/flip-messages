package com.shomer.messages.ui

import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import coil.dispose
import coil.load
import coil.request.videoFrameMillis
import kotlinx.coroutines.launch
import com.shomer.messages.R
import com.shomer.messages.data.ElementEntity
import com.shomer.messages.data.MessageEntity
import com.shomer.messages.data.MsgStatus
import com.shomer.messages.data.PartEntity
import com.shomer.messages.databinding.ItemMessageBinding
import com.shomer.messages.sms.Sender
import com.shomer.messages.util.Formatters
import com.shomer.messages.util.MessageReaction
import com.shomer.messages.util.MessageReactions
import com.shomer.messages.util.Prefs
import java.io.File

data class MessageRow(
    val msg: MessageEntity,
    val parts: List<PartEntity>,
    val elements: List<ElementEntity>,
    val senderName: String,
    val reactions: List<MessageReaction> = emptyList()
) {
    val isSystemLine: Boolean get() = msg.address == SYSTEM_ADDRESS

    companion object {
        const val SYSTEM_ADDRESS = "__system__"
    }
}

class MessageAdapter(
    private val isGroup: Boolean,
    private val onPress: (MessageRow) -> Unit,
    private val onHold: (MessageRow) -> Unit,
    private val isSelected: (Long) -> Boolean = { false },
    /** current chat backdrop as an opaque color (mid grey for photo bgs) —
     *  the selection ring must contrast with the backdrop AND the bubble */
    private val backdropColor: () -> Int = { Color.WHITE }
) : androidx.recyclerview.widget.RecyclerView.Adapter<MessageAdapter.VH>() {

    init {
        setHasStableIds(true)
    }

    var rows: List<MessageRow> = emptyList()
    private val thumbnailSizes = ThumbnailSizes()

    /** The first message that was unread when the conversation was opened —
     *  the "New messages" line renders above it for the whole visit. */
    var newDividerMessageId: Long = -1L

    /** Replace the data with a minimal diff — only genuinely changed rows
     *  rebind, so a status tick no longer repaints (and flashes) the screen. */
    companion object {
        internal fun prepareDiff(old: List<MessageRow>, newRows: List<MessageRow>): androidx.recyclerview.widget.DiffUtil.DiffResult = androidx.recyclerview.widget.DiffUtil.calculateDiff(
            object : androidx.recyclerview.widget.DiffUtil.Callback() {
                override fun getOldListSize() = old.size
                override fun getNewListSize() = newRows.size
                override fun areItemsTheSame(o: Int, n: Int) =
                    old[o].msg.id == newRows[n].msg.id
                override fun areContentsTheSame(o: Int, n: Int) =
                    old[o] == newRows[n]
                override fun getChangePayload(o: Int, n: Int): Any? {
                    // if everything EXCEPT the meta line (status/time) is equal,
                    // send a lightweight payload so only the meta text updates
                    val a = old[o]; val b = newRows[n]
                    return if (messageRowMetaOnly(a, b)) "meta" else null
                }
            }, false
        )
    }

    internal fun applyDiff(newRows: List<MessageRow>, diff: androidx.recyclerview.widget.DiffUtil.DiffResult) {
        rows = newRows
        diff.dispatchUpdatesTo(this)
    }

    fun submit(newRows: List<MessageRow>) = applyDiff(newRows, prepareDiff(rows, newRows))

    override fun getItemId(position: Int): Long = rows[position].msg.id

    class VH(val b: ItemMessageBinding) : androidx.recyclerview.widget.RecyclerView.ViewHolder(b.root) {
        var cancelPress: (() -> Unit)? = null
    }

    override fun onViewDetachedFromWindow(holder: VH) {
        holder.cancelPress?.invoke()
        super.onViewDetachedFromWindow(holder)
    }

    override fun onViewRecycled(holder: VH) {
        holder.cancelPress?.invoke()
        holder.cancelPress = null
        holder.b.attachLabel.setTag(R.id.dsms_vcard_part, null)
        clearThumbnail(holder)
        super.onViewRecycled(holder)
    }

    private fun clearThumbnail(holder: VH) {
        with(holder.b.thumb) {
            tag = null
            dispose()
            setImageDrawable(null)
            foreground = null
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val b = ItemMessageBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        b.root.isFocusable = true
        b.root.isFocusableInTouchMode = false
        return VH(b)
    }

    /** Time and status line under a bubble: readable on whatever is behind the chat. */
    private fun metaColor(status: Int?): Int {
        val light = androidx.core.graphics.ColorUtils.calculateLuminance(backdropColor()) > 0.5
        return when (status) {
            MsgStatus.FAILED, MsgStatus.CANCELED, MsgStatus.SEND_INTERRUPTED ->
                if (light) 0xFFB3261E.toInt() else 0xFFFF7B72.toInt()
            else -> if (light) 0xFF565E6B.toInt() else 0xFF9AA4B2.toInt()
        }
    }

    override fun getItemCount(): Int = rows.size

    override fun onBindViewHolder(holder: VH, position: Int, payloads: MutableList<Any>) {
        if (payloads.contains("meta")) {
            // status/time-only change: repaint just the meta line, leave the
            // bubble and thumbnail untouched so the row doesn't flash
            val row = rows[position]
            val m = row.msg
            val ctx = holder.itemView.context
            val time = if ((MsgStatus.isPendingSchedule(m.status)) && m.scheduledAt != null)
                ctx.getString(R.string.scheduled_for, Formatters.full(m.scheduledAt))
            else Formatters.messageStamp(m.date)
            val status = if (m.isMine) groupAwareStatus(ctx, m) else ""
            holder.b.metaLine.text = if (status.isNotBlank()) "$time \u00B7 $status" else time
            holder.b.metaLine.setTextColor(
                metaColor(m.status)
            )
            holder.b.iconScheduled.visibility =
                if (MsgStatus.isPendingSchedule(m.status)) View.VISIBLE else View.GONE
            return
        }
        onBindViewHolder(holder, position)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        holder.cancelPress?.invoke()
        holder.cancelPress = null
        holder.b.attachLabel.setTag(R.id.dsms_vcard_part, null)
        holder.itemView.onFocusChangeListener = null
        holder.itemView.isFocusable = !rows[position].isSystemLine
        holder.itemView.isClickable = !rows[position].isSystemLine
        val row = rows[position]
        val m = row.msg
        val ctx = holder.itemView.context
        holder.b.newDivider.visibility =
            if (m.id == newDividerMessageId) View.VISIBLE else View.GONE
        holder.b.newDivider.setTextColor(ThemeUtils.accentColor(ctx))
        val prefs = Prefs.get(ctx)
        val accent = ThemeUtils.accentColor(ctx)
        val pad = ThemeUtils.densityPad(ctx)
        val dp = { v: Int -> ThemeUtils.dp(ctx, v) }

        holder.b.root.setPadding(dp(8), pad / 2, dp(8), pad / 2)

        // ---- system line ----
        if (row.isSystemLine) {
            holder.itemView.setOnClickListener(null)
            holder.itemView.setOnLongClickListener(null)
            holder.itemView.setOnTouchListener(null)
            holder.itemView.setOnKeyListener(null)
            holder.b.senderName.visibility = View.GONE
            holder.b.thumb.visibility = View.GONE
            clearThumbnail(holder)
            holder.b.attachLabel.visibility = View.GONE
            holder.b.metaRow.visibility = View.GONE
            holder.b.reactionsLine.visibility = View.GONE
            holder.b.accentBar.visibility = View.GONE
            holder.b.bubbleBox.background = null
            val lp = holder.b.bubbleBox.layoutParams as LinearLayout.LayoutParams
            lp.width = ViewGroup.LayoutParams.WRAP_CONTENT
            lp.gravity = Gravity.CENTER_HORIZONTAL
            holder.b.bubbleBox.layoutParams = lp
            holder.b.body.visibility = View.VISIBLE
            holder.b.body.text = m.body
            holder.b.body.textSize = prefs.msgTextSp - 3f
            holder.b.body.setTypeface(null, Typeface.ITALIC)
            holder.b.body.setTextColor(metaColor(null))
            holder.itemView.setOnClickListener(null)
            holder.itemView.setOnLongClickListener(null)
            return
        }

        // ---- sender name (incoming group messages) ----
        if (isGroup && !m.isMine) {
            holder.b.senderName.visibility = View.VISIBLE
            holder.b.senderName.text = row.senderName.ifBlank { m.address }
            holder.b.senderName.textSize = prefs.timeTextSp
            holder.b.senderName.setTextColor(accent)
        } else {
            holder.b.senderName.visibility = View.GONE
        }

        // ---- direction styling ----
        val bubbleParams = holder.b.bubbleBox.layoutParams as LinearLayout.LayoutParams
        holder.b.body.setTypeface(null, Typeface.NORMAL)
        holder.b.body.setTextColor(
            ThemeUtils.attrColor(ctx, R.attr.dsmsText, R.color.text_primary)
        )
        when (prefs.messageStyle) {
            "accentbar" -> {
                // bar + tail drawn as the BACKGROUND, so long text can never
                // squeeze it out of the layout; padding keeps a gap to the text
                holder.b.accentBar.visibility = View.GONE
                val barColor = if (m.isMine) accent else Color.GRAY
                val tail = dp(6); val barW = dp(4); val gap = dp(7)
                val card = GradientDrawable().apply {
                    // fully square: the bar is a hard rectangle, and rounded card
                    // corners next to it read as a mistake (user-reported)
                    cornerRadius = 0f
                    setColor(cardColor(ctx))
                }
                // the white card must begin at the bar, not extend out under
                // the tail — inset the card past the tail + bar on the bar side
                val cardLayer = android.graphics.drawable.LayerDrawable(arrayOf(card)).apply {
                    val inset = tail + barW
                    if (m.isMine) setLayerInset(0, 0, 0, inset, 0)
                    else setLayerInset(0, inset, 0, 0, 0)
                }
                holder.b.bubbleBox.background = android.graphics.drawable.LayerDrawable(
                    arrayOf(
                        cardLayer,
                        AccentBarDrawable(
                            barColor, tailOnRight = m.isMine,
                            tailPx = tail.toFloat(), barPx = barW.toFloat(),
                            gapPx = gap.toFloat()
                        )
                    )
                )
                bubbleParams.width = ViewGroup.LayoutParams.WRAP_CONTENT
                bubbleParams.gravity = if (m.isMine) Gravity.END else Gravity.START
                bubbleParams.marginStart = if (m.isMine) dp(28) else 0
                bubbleParams.marginEnd = if (m.isMine) 0 else dp(28)
            }
            "plain" -> {
                holder.b.bubbleBox.background = GradientDrawable().apply {
                    cornerRadius = dp(6).toFloat()
                    setColor(cardColor(ctx))
                }
                holder.b.accentBar.visibility = View.GONE
                bubbleParams.width = ViewGroup.LayoutParams.WRAP_CONTENT
                bubbleParams.gravity = if (m.isMine) Gravity.END else Gravity.START
                bubbleParams.marginStart = if (m.isMine) dp(28) else 0
                bubbleParams.marginEnd = if (m.isMine) 0 else dp(28)
            }
            "square" -> { // square corners with a small side tail
                holder.b.accentBar.visibility = View.GONE
                val fill = bubbleFillColor(ctx, m.isMine, accent, if (isGroup) m.address else null)
                holder.b.bubbleBox.background = TailBubbleDrawable(
                    fill, dp(4).toFloat(), tailOnRight = m.isMine, tailPx = dp(7).toFloat()
                )
                bubbleParams.width = ViewGroup.LayoutParams.WRAP_CONTENT
                bubbleParams.gravity = if (m.isMine) Gravity.END else Gravity.START
                bubbleParams.marginStart = if (m.isMine) dp(28) else 0
                bubbleParams.marginEnd = if (m.isMine) 0 else dp(28)
            }
            "round", "outline", "blocks", "lines" -> {
                // newer styles: round = fill, big corners, no tail;
                // outline = no fill, thin accent (sent) / grey ring;
                // blocks = full-width flat fill; lines = no background,
                // full width, sent text marked by the accent side bar
                val style = prefs.messageStyle
                val fill = bubbleFillColor(ctx, m.isMine, accent, if (isGroup) m.address else null)
                holder.b.accentBar.visibility = View.GONE
                holder.b.bubbleBox.background = when (style) {
                    "round" -> GradientDrawable().apply { cornerRadius = dp(16).toFloat(); setColor(fill) }
                    "outline" -> GradientDrawable().apply {
                        cornerRadius = dp(10).toFloat()
                        setColor(Color.TRANSPARENT)
                        setStroke(maxOf(1, dp(1) + dp(1) / 2), if (m.isMine) accent else Color.GRAY)
                    }
                    "blocks" -> GradientDrawable().apply { cornerRadius = 0f; setColor(fill) }
                    else -> if (m.isMine) android.graphics.drawable.InsetDrawable(
                        GradientDrawable().apply { setColor(accent) }, 0, 0, 0, 0).let {
                            // a 3dp accent strip on the start side only
                            android.graphics.drawable.LayerDrawable(arrayOf(it)).apply {
                                setLayerWidth(0, dp(3))
                                setLayerGravity(0, Gravity.START or Gravity.FILL_VERTICAL)
                            }
                        } else null
                }
                val full = style == "blocks" || style == "lines"
                bubbleParams.width = if (full) ViewGroup.LayoutParams.MATCH_PARENT
                    else ViewGroup.LayoutParams.WRAP_CONTENT
                bubbleParams.gravity = if (full) Gravity.START
                    else if (m.isMine) Gravity.END else Gravity.START
                bubbleParams.marginStart = if (full) 0 else if (m.isMine) dp(28) else 0
                bubbleParams.marginEnd = if (full) 0 else if (m.isMine) 0 else dp(28)
            }
            else -> { // bubble: rounded body, the original bottom-corner tail
                holder.b.accentBar.visibility = View.GONE
                holder.b.bubbleBox.background = BottomTailBubbleDrawable(
                    bubbleFillColor(ctx, m.isMine, accent, if (isGroup) m.address else null), dp(10).toFloat(),
                    tailOnRight = m.isMine, tailPx = dp(7).toFloat()
                )
                bubbleParams.width = ViewGroup.LayoutParams.WRAP_CONTENT
                bubbleParams.gravity = if (m.isMine) Gravity.END else Gravity.START
                bubbleParams.marginStart = if (m.isMine) dp(28) else 0
                bubbleParams.marginEnd = if (m.isMine) 0 else dp(28)
            }
        }
        // custom sent-side color: white text when the chosen fill is dark
        // (light theme only; night uses fixed dark fills + light text_primary).
        // Guard on sentColored — with sent coloring OFF the bubble is the
        // neutral light fill, so forcing white text left it invisible.
        if (!ThemeUtils.isNight(ctx) && m.isMine && prefs.sentColored &&
            customSentColor(ctx) != null &&
            prefs.messageStyle !in setOf("plain", "accentbar", "outline", "lines")
        ) {
            val fill = customSentColor(ctx)!!
            if (androidx.core.graphics.ColorUtils.calculateLuminance(fill) < 0.5) {
                holder.b.body.setTextColor(Color.WHITE)
            }
        }
        // the effective fill this row sits on — drives adaptive text below
        val effectiveFill = when (prefs.messageStyle) {
            "plain", "accentbar" -> cardColor(ctx)
            // no fill of their own: the text sits on the chat background
            "outline", "lines" -> backdropColor()
            else -> if (!ThemeUtils.isNight(ctx) && m.isMine && prefs.sentColored &&
                customSentColor(ctx) != null)
                customSentColor(ctx)!!
            else bubbleFillColor(ctx, m.isMine, accent, if (isGroup) m.address else null)
        }
        holder.b.bubbleBox.layoutParams = bubbleParams
        // the background drawables (tails, accent bar) declare content insets;
        // a bare setPadding here ERASED them — that's why text touched the bar
        // and sat on the bubble tail. Merge them into the base padding instead.
        val bgPad = android.graphics.Rect()
        val hasBgPad = holder.b.bubbleBox.background?.getPadding(bgPad) == true
        if (!hasBgPad) bgPad.set(0, 0, 0, 0)
        // reaction badge: a fixed-height pill that overlaps the bubble's
        // bottom edge by half its height. Its size is known at bind time, so
        // the bubble gets just enough extra bottom room to keep the text clear
        // and nothing resizes later (no jump while scrolling or re-entering).
        val rxBadgeH = if (row.reactions.isNotEmpty()) reactionBadgeHeight(holder, prefs, dp) else 0
        val rxOverlap = rxBadgeH / 2
        val rxExtraPad = if (rxBadgeH > 0) (rxOverlap - dp(3)).coerceAtLeast(0) else 0
        holder.b.bubbleBox.setPadding(
            dp(8) + bgPad.left, dp(6) + bgPad.top,
            dp(8) + bgPad.right, dp(6) + bgPad.bottom + rxExtraPad
        )

        // ---- body ----
        holder.b.body.textSize = prefs.msgTextSp
        val stub = com.shomer.messages.data.MmsStub.isStub(m.body)
        if (stub) {
            // not-yet-downloaded MMS (auto-download off): a tap-to-download line
            holder.b.body.visibility = View.VISIBLE
            val label = ctx.getString(when (m.mmsTransferState) {
                com.shomer.messages.data.MmsTransferState.QUEUED -> R.string.mms_download_queued
                com.shomer.messages.data.MmsTransferState.DOWNLOADING -> R.string.mms_downloading
                com.shomer.messages.data.MmsTransferState.PROCESSING -> R.string.mms_download_processing
                com.shomer.messages.data.MmsTransferState.RETRY -> R.string.mms_download_retry
                com.shomer.messages.data.MmsTransferState.WAIT_SIM -> R.string.mms_download_wait_sim
                else -> R.string.mms_tap_to_download
            })
            val sp = android.text.SpannableString(label)
            sp.setSpan(android.text.style.UnderlineSpan(), 0, label.length, 0)
            holder.b.body.text = sp
            holder.b.body.setCompoundDrawablesWithIntrinsicBounds(
                R.drawable.ic_download_small, 0, 0, 0
            )
            holder.b.body.compoundDrawablePadding = dp(6)
        } else if (m.mmsIncomplete) {
            holder.b.body.visibility = View.VISIBLE
            val label = ctx.getString(R.string.mms_incomplete)
            holder.b.body.text = if (m.body.isBlank()) label else m.body + "\n" + label
            holder.b.body.setCompoundDrawablesWithIntrinsicBounds(0, 0, 0, 0)
            holder.b.body.compoundDrawablePadding = 0
        } else if (m.body.isNotBlank()) {
            holder.b.body.visibility = View.VISIBLE
            holder.b.body.text = m.body
            holder.b.body.setCompoundDrawablesWithIntrinsicBounds(0, 0, 0, 0)
            holder.b.body.compoundDrawablePadding = 0
        } else if (com.shomer.messages.data.MmsContentPolicy.emptyContent(m.isMms, m.body, row.parts.size)) {
            holder.b.body.visibility = View.VISIBLE
            holder.b.body.text = ctx.getString(if (m.status == MsgStatus.FAILED) R.string.mms_content_failed else R.string.mms_content_unavailable)
            holder.b.body.setCompoundDrawablesWithIntrinsicBounds(0, 0, 0, 0)
            holder.b.body.compoundDrawablePadding = 0
        } else {
            holder.b.body.visibility = View.GONE
            holder.b.body.setCompoundDrawablesWithIntrinsicBounds(0, 0, 0, 0)
        }

        // ---- attachment preview ----
        val visual = row.parts.firstOrNull { it.isImage() || it.isVideo() }
        val other = row.parts.firstOrNull { !it.isImage() && !it.isVideo() }
        if (visual != null) {
            holder.b.thumb.visibility = View.VISIBLE
            val tmax = dp(prefs.thumbMaxDp)
            holder.b.thumb.maxWidth = tmax
            holder.b.thumb.maxHeight = tmax
            // stable row heights around async decode, without forcing every
            // image square: each picture's real aspect is remembered after its
            // FIRST decode and rows are pre-sized exactly from then on — fast
            // scroll rebinds at the final size with zero shift. Never-decoded
            // pictures reserve the full box once (this is what keeps the top
            // edge honest: a still-loading top image can't collapse and let
            // the header arrive early). The blanket fixed-height + placeholder
            // approach caused jump/flash under fast scroll and is gone.
            // BOTH dimensions pre-size from the cache — height alone left the
            // width to adjustViewBounds, which snapped it when each drawable
            // landed. And the settle callback verifies the holder still shows
            // THIS part: during fast scroll the decode can complete after the
            // holder was recycled to a different row, and resizing that row
            // (then its own bind correcting it) was a visible jump loop.
            val source = ThumbnailSource.of(visual)
            if (holder.b.thumb.tag != source) clearThumbnail(holder)
            holder.b.thumb.tag = source
            // dims persisted at ingest beat the session cache: known before
            // the FIRST decode, so even a fresh install pre-sizes exactly
            val dims0 = if (visual.width > 0 && visual.height > 0)
                visual.width to visual.height
            else thumbnailSizes[source]
            val tw = thumbWidthFor(dims0, tmax)
            val th0 = thumbHeightFor(dims0, tmax)
            if (holder.b.thumb.layoutParams.height != th0 ||
                holder.b.thumb.layoutParams.width != tw
            ) {
                holder.b.thumb.layoutParams =
                    holder.b.thumb.layoutParams.apply { width = tw; height = th0 }
            }
            holder.b.thumb.load(File(visual.filePath)) {
                size(tmax, tmax)
                listener(onSuccess = { _, res ->
                    val d = res.drawable
                    val dims = d.intrinsicWidth to d.intrinsicHeight
                    if (holder.b.thumb.tag != source) return@listener
                    val first = (visual.width <= 0 || visual.height <= 0) &&
                        thumbnailSizes.remember(source, dims)
                    if (first) {
                        // legacy part (pre-dims schema): backfill the DB so
                        // every future session knows the size up front
                        com.shomer.messages.data.Repo
                            .get(holder.itemView.context).scope.launch {
                                com.shomer.messages.data.Repo
                                    .get(holder.itemView.context).db.parts()
                                    .backfillDims(source.id, source.messageId, source.path, source.size,
                                        source.mime, dims.first, dims.second)
                            }
                        val w2 = thumbWidthFor(dims, tmax)
                        val h2 = thumbHeightFor(dims, tmax)
                        if (holder.b.thumb.layoutParams.height != h2 ||
                            holder.b.thumb.layoutParams.width != w2
                        ) {
                            holder.b.thumb.post {
                                val rv = holder.itemView.parent
                                    as? androidx.recyclerview.widget.RecyclerView
                                // never resize mid-scroll: the cache (and now
                                // the DB) has the size — the next bind applies
                                // it without shifting anything under the user
                                if (holder.b.thumb.tag == source &&
                                    rv?.scrollState ==
                                    androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_IDLE
                                ) {
                                    holder.b.thumb.layoutParams = holder.b.thumb
                                        .layoutParams.apply { width = w2; height = h2 }
                                }
                            }
                        }
                    }
                })
                // videos: grab a frame from 1s in — frame zero is often black
                if (visual.isVideo()) videoFrameMillis(1000)
            }
            // play badge over video thumbnails
            if (visual.isVideo()) {
                val badge = androidx.core.content.ContextCompat.getDrawable(
                    ctx, com.shomer.messages.R.drawable.ic_play_badge
                )
                val layer = android.graphics.drawable.LayerDrawable(arrayOf(badge))
                val sz = dp(40)
                layer.setLayerGravity(0, Gravity.CENTER)
                layer.setLayerSize(0, sz, sz)
                holder.b.thumb.foreground = layer
            } else {
                holder.b.thumb.foreground = null
            }
        } else {
            holder.b.thumb.visibility = View.GONE
            clearThumbnail(holder)
        }
        val nonVisual = row.parts.filter { !it.isImage() && !it.isVideo() }
        val multiNonVisual = nonVisual.size > 1
        if (other != null || (visual != null && row.parts.size > 1)) {
            holder.b.attachLabel.visibility = View.VISIBLE
            holder.b.attachLabel.textSize = prefs.msgTextSp - 2f
            holder.b.attachLabel.maxLines = 1
            holder.b.attachLabel.ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
            // the label text (audio filename, contact card lines, file name)
            // follows the body text color for this bubble exactly — deriving
            // it from raw fill luminance went light-on-light on translucent
            // accent fills, whose raw color is dark but which render light
            val bodyColor = holder.b.body.currentTextColor
            holder.b.attachLabel.setTextColor(bodyColor)
            androidx.core.widget.TextViewCompat.setCompoundDrawableTintList(
                holder.b.attachLabel,
                android.content.res.ColorStateList.valueOf(bodyColor)
            )
            holder.b.attachLabel.text = when {
                // several non-visual parts collapse to a count; the tap opens
                // the chooser so each one is still reachable
                multiNonVisual -> ctx.getString(R.string.more_attachments, nonVisual.size)
                other == null -> ctx.getString(R.string.more_attachments, row.parts.size)
                other.isAudio() -> other.fileName
                other.isVCard() -> VCardCache.summary(ctx, other, holder.b.attachLabel)
                else -> ctx.getString(R.string.attach_file, other.fileName)
            }
            if (!multiNonVisual && other != null && other.isAudio()) {
                // headphones marker so an audio message is recognizable at a glance
                holder.b.attachLabel.background = null
                holder.b.attachLabel.setCompoundDrawablesWithIntrinsicBounds(
                    com.shomer.messages.R.drawable.ic_headphones_small, 0, 0, 0
                )
                holder.b.attachLabel.compoundDrawablePadding = dp(6)
                holder.b.attachLabel.setPadding(0, dp(2), 0, dp(2))
            } else if (!multiNonVisual && other != null && other.isVCard()) {
                // rounded contact card: icon + name / number / email
                holder.b.attachLabel.background = GradientDrawable().apply {
                    cornerRadius = dp(10).toFloat()
                    setColor(withAlpha(Color.GRAY, 40))
                    setStroke(1, withAlpha(Color.GRAY, 90))
                }
                holder.b.attachLabel.setCompoundDrawablesWithIntrinsicBounds(
                    com.shomer.messages.R.drawable.ic_person_small, 0, 0, 0
                )
                holder.b.attachLabel.compoundDrawablePadding = dp(8)
                holder.b.attachLabel.setPadding(dp(10), dp(8), dp(12), dp(8))
            } else {
                holder.b.attachLabel.background = null
                holder.b.attachLabel.setCompoundDrawablesWithIntrinsicBounds(0, 0, 0, 0)
                holder.b.attachLabel.setPadding(0, 0, 0, 0)
            }
        } else {
            holder.b.attachLabel.visibility = View.GONE
        }

        // ---- reaction badge (display-only; the fallback SMS stays in the store) ----
        // A "drop" overlapping the bubble's bottom edge, half on / half below:
        // bottom-left on incoming, bottom-right on sent. Opaque fill with a
        // ring in the chat background color so it separates from the bubble.
        if (rxBadgeH > 0) {
            val v = holder.b.reactionsLine
            v.visibility = View.VISIBLE
            v.text = MessageReactions.summarize(row.reactions)
            val backdrop = backdropColor()
            val fill = androidx.core.graphics.ColorUtils.compositeColors(
                withAlpha(accent, if (ThemeUtils.isNight(ctx)) 0x55 else 0x2E), backdrop
            )
            val textColor = if (androidx.core.graphics.ColorUtils.calculateContrast(
                    accent, fill) >= 3.0) accent
                else ThemeUtils.attrColor(ctx, R.attr.dsmsText, R.color.text_primary)
            v.setTextColor(textColor)
            v.background = GradientDrawable().apply {
                cornerRadius = rxBadgeH / 2f
                setColor(fill)
                setStroke(reactionRing(dp), backdrop)
            }
            val ring = reactionRing(dp)
            v.setPadding(dp(5) + ring, 0, dp(5) + ring, 0)
            val rlp = v.layoutParams as LinearLayout.LayoutParams
            val full = prefs.messageStyle in setOf("blocks", "lines")
            val mine = m.isMine && !full
            rlp.height = rxBadgeH
            rlp.topMargin = -rxOverlap
            rlp.gravity = if (mine) Gravity.END else Gravity.START
            // inset past the tail / bar so the badge sits under the bubble's
            // corner, not on the tail
            rlp.marginStart = if (mine) dp(28) + dp(8) else bgPad.left + dp(6)
            rlp.marginEnd = if (mine) bgPad.right + dp(6) else dp(28) + dp(8)
            v.layoutParams = rlp
        } else {
            holder.b.reactionsLine.visibility = View.GONE
        }

        // ---- meta line: time + status ----
        holder.b.metaRow.visibility = View.VISIBLE
        holder.b.iconAttach.visibility =
            if (row.parts.isNotEmpty()) View.VISIBLE else View.GONE
        holder.b.iconLock.visibility = if (m.locked) View.VISIBLE else View.GONE
        holder.b.iconScheduled.visibility =
            if (MsgStatus.isPendingSchedule(m.status)) View.VISIBLE else View.GONE
        holder.b.metaLine.textSize = prefs.timeTextSp
        val time = if ((MsgStatus.isPendingSchedule(m.status)) && m.scheduledAt != null)
            ctx.getString(R.string.scheduled_for, Formatters.full(m.scheduledAt))
        else Formatters.messageStamp(m.date)
        val status = if (m.isMine) groupAwareStatus(ctx, m) else ""
        holder.b.metaLine.text = if (status.isNotBlank()) "$time \u00B7 $status" else time
        holder.b.metaLine.setTextColor(
            metaColor(m.status)
        )
        // outgoing details sit with the outgoing side — the accent-bar
        // exception was a leftover from when both directions were left-aligned
        holder.b.metaRow.gravity = if (m.isMine) Gravity.END else Gravity.START

        // focus shade stays on the row; built from the BACKDROP's brightness,
        // not the theme — dark mode over a white custom background needs dark
        // shading, and vice versa. SELECTION outlines the bubble itself.
        run {
            val bd = backdropColor()
            val lightBd = androidx.core.graphics.ColorUtils.calculateLuminance(bd) > 0.5
            val c = if (lightBd) 0xFF2E2E36.toInt() else Color.WHITE
            // the shade that keeps the bubble's own edge visible: a lighter row round a grey
            // bubble, a darker one round a white bubble (no bubble edge to keep: the darker one)
            val solidBd = androidx.core.graphics.ColorUtils.setAlphaComponent(bd, 255)
            val bubble = androidx.core.graphics.ColorUtils.compositeColors(effectiveFill, solidBd)
            val shade = (if (lightBd) listOf(withAlpha(c, 24), withAlpha(Color.WHITE, 150))
                else listOf(withAlpha(c, 40), withAlpha(c, 14))).maxByOrNull {
                androidx.core.graphics.ColorUtils.calculateContrast(
                    bubble, androidx.core.graphics.ColorUtils.compositeColors(it, solidBd))
                    .let { r -> if (bubble == solidBd) 1.0 else r }
            }!!
            val focused = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(shade)
                // a thin ring round the whole row; the thick one round the bubble means selected
                val accent = ThemeUtils.accentColor(ctx)
                val seen = androidx.core.graphics.ColorUtils.calculateContrast(
                    accent, solidBd) >= 3.0
                setStroke(ThemeUtils.dp(ctx, 2), if (seen) accent else c)
            }
            holder.b.root.background = android.graphics.drawable.StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), focused)
                addState(
                    IntArray(0),
                    android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT)
                )
            }
        }
        holder.b.root.foreground = null
        if (isSelected(m.id)) {
            // single clean ring that adapts: accent when it reads against the
            // bubble fill, otherwise the on-fill contrast color; corner radius
            // follows the bubble shape so the ring hugs the message
            val density = ctx.resources.displayMetrics.density
            val radius = when (prefs.messageStyle) {
                "square" -> dp(4).toFloat()
                "plain" -> dp(6).toFloat()
                // accent-bar cards are squares — square corners, no rounding
                "accentbar", "blocks", "lines" -> 0f
                "round" -> dp(16).toFloat()
                else -> dp(10).toFloat()
            }
            // translucent fills (the accent-tinted sent bubble) must be
            // composited over the backdrop before judging brightness — raw
            // luminance of a 22%-alpha color says "dark" for what renders light
            val backdrop = backdropColor()
            val fillOnScreen = androidx.core.graphics.ColorUtils
                .compositeColors(effectiveFill, backdrop)
            // selection = the INVERSE of the bubble's on-screen color, so it
            // reads against any colored message — wrapped in black hairlines
            // on both edges so it stays visible even where the background
            // happens to match the inverse
            val inverse = Color.rgb(
                255 - Color.red(fillOnScreen),
                255 - Color.green(fillOnScreen),
                255 - Color.blue(fillOnScreen)
            )
            val hair = (1f * density).toInt().coerceAtLeast(1)
            val strokeW = (3.5f * density).toInt()
            val outer = GradientDrawable().apply {
                cornerRadius = radius
                setStroke(strokeW + 2 * hair, Color.BLACK)
            }
            val inner = GradientDrawable().apply {
                cornerRadius = radius
                setColor(withAlpha(inverse, 30))
                setStroke(strokeW, inverse)
            }
            val ring = android.graphics.drawable.LayerDrawable(arrayOf(outer, inner)).apply {
                setLayerInset(1, hair, hair, hair, hair)
            }
            holder.b.bubbleBox.foreground = ring
        } else {
            holder.b.bubbleBox.foreground = null
        }

        fun current() = rows.getOrNull(holder.bindingAdapterPosition)?.takeIf { it.msg.id == m.id && !it.isSystemLine }
        holder.itemView.setOnClickListener { current()?.let(onPress) }
        holder.itemView.setOnTouchListener(null)
        holder.itemView.setOnLongClickListener { view ->
            current()?.let {
                view.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                onHold(it)
                true
            } ?: false
        }
        var press: KeypadPressIdentity? = null
        var fired = false
        val fire = Runnable {
            val view = holder.itemView
            if (press != null && view.hasFocus() && view.hasWindowFocus() && view.isAttachedToWindow) {
                current()?.let {
                    fired = true
                    view.isPressed = false
                    view.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                    onHold(it)
                }
            }
        }
        fun cancel() {
            press = null
            holder.itemView.removeCallbacks(fire)
            holder.itemView.isPressed = false
        }
        holder.cancelPress = ::cancel
        holder.itemView.setOnFocusChangeListener { _, focus -> if (!focus) cancel() }
        holder.itemView.setOnKeyListener { view, code, ev ->
            if (!com.shomer.messages.dpad.Dpad.isOk(code)) {
                if (ev.action == android.view.KeyEvent.ACTION_DOWN) cancel()
                return@setOnKeyListener false
            }
            when (ev.action) {
                android.view.KeyEvent.ACTION_DOWN -> if (ev.repeatCount == 0) {
                    cancel()
                    if (!ev.isCanceled && current() != null && view.hasFocus() && view.hasWindowFocus()) {
                        press = KeypadPressIdentity(code, ev.deviceId, ev.downTime)
                        fired = false
                        view.isPressed = true
                        val timeout = android.view.ViewConfiguration.getLongPressTimeout().toLong()
                        view.postDelayed(fire, if (m.isMms) timeout else timeout / 2)
                    }
                }
                android.view.KeyEvent.ACTION_UP -> if (press?.acceptsRelease(code, ev.deviceId, ev.downTime, canceled = false) == true) {
                    val tap = !fired && !ev.isCanceled && view.hasFocus() && view.hasWindowFocus() && current() != null
                    cancel()
                    if (tap) view.performClick()
                }
            }
            true
        }

    }

}

fun MessageRow.toReactionItem(): MessageReactions.Item {
    val skip = isSystemLine ||
        MsgStatus.isPendingSchedule(msg.status) ||
        msg.status == MsgStatus.NOTE ||
        com.shomer.messages.data.MmsStub.isStub(msg.body)
    return MessageReactions.Item(
        id = msg.id,
        body = msg.body,
        date = msg.date,
        isMine = msg.isMine,
        address = msg.address,
        senderName = senderName,
        eligible = !skip,
        mimeTypes = parts.map { it.mimeType }
    )
}

/** Ring width around the reaction badge (about 1.5dp, at least 1px). */
private fun reactionRing(dp: (Int) -> Int): Int = maxOf(1, (dp(3) + 1) / 2)

/**
 * Fixed height of the reaction badge for the current text size: one line of
 * text (no font padding, no emoji fallback spacing) plus a small vertical pad
 * and the ring. Also applies those text settings to the badge view.
 */
private fun reactionBadgeHeight(
    holder: MessageAdapter.VH,
    prefs: com.shomer.messages.util.Prefs,
    dp: (Int) -> Int
): Int {
    val v = holder.b.reactionsLine
    v.textSize = prefs.timeTextSp.coerceAtLeast(11f)
    v.includeFontPadding = false
    if (android.os.Build.VERSION.SDK_INT >= 28) v.isFallbackLineSpacing = false
    v.maxLines = 1
    v.ellipsize = android.text.TextUtils.TruncateAt.END
    v.gravity = Gravity.CENTER_VERTICAL
    val fm = v.paint.fontMetricsInt
    return (fm.descent - fm.ascent) + dp(2) * 2 + reactionRing(dp) * 2
}

private fun withAlpha(color: Int, alpha: Int): Int =
    Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color))

private var sentColorCache: Pair<String, Int?>? = null

/** The user's custom sent-bubble color, or null for the default tint. */
private fun customSentColor(ctx: android.content.Context): Int? {
    val hex = com.shomer.messages.util.Prefs.get(ctx).sentColor
    sentColorCache?.let { if (it.first == hex) return it.second }
    val parsed = hex.takeIf { it.isNotBlank() }?.let {
        try { Color.parseColor(it) } catch (_: Exception) { null }
    }
    sentColorCache = hex to parsed
    return parsed
}

private var incomingColorCache: Pair<String, Int?>? = null

/** The user's custom incoming-bubble color, or null for the default.
 *  The sentinel "accent" means "follow the accent tint" and is handled by
 *  the caller (returns null here so the accent-tint path runs). */
private fun customIncomingColor(ctx: android.content.Context): Int? {
    val hex = com.shomer.messages.util.Prefs.get(ctx).incomingColor
    if (hex.isBlank() || hex == "accent") return null
    incomingColorCache?.let { if (it.first == hex) return it.second }
    val parsed = try { Color.parseColor(hex) } catch (_: Exception) { null }
    incomingColorCache = hex to parsed
    return parsed
}

/** "Delivered to 2 \u00b7 Read by 1" for group sends with per-recipient
 *  reports; falls back to the plain single status otherwise. */
private fun groupAwareStatus(
    ctx: android.content.Context,
    m: com.shomer.messages.data.MessageEntity
): String {
    val rs = m.recipientStatuses
    if (rs.isBlank() || m.status == MsgStatus.SEND_UNCONFIRMED || m.status == MsgStatus.SEND_INTERRUPTED)
        return Sender.statusLabel(ctx, m.status)
    // two formats share this field: D/R letters (MMS reports) and numeric
    // per-recipient statuses (SMS broadcast) — count both. Own-number entries
    // (legacy sends put the sender into the map) don't count as recipients.
    val own = com.shomer.messages.data.Repo.get(ctx).ownNumbersForDisplay()
    val marks = rs.split(",").filter { it.contains("=") }
        .filterNot { it.substringBeforeLast("=") in own }
        .map { it.substringAfterLast("=") }
    if (marks.isEmpty()) return Sender.statusLabel(ctx, m.status)
    val dSt = com.shomer.messages.data.MsgStatus.DELIVERED
    val rSt = com.shomer.messages.data.MsgStatus.READ_BY_RECIPIENT
    val read = marks.count { it == "R" || it.toIntOrNull() == rSt }
    val delivered = marks.count { it == "D" || it.toIntOrNull() == dSt } + read
    val parts = ArrayList<String>()
    if (delivered > 0) parts += ctx.getString(R.string.delivered_to_n, delivered)
    if (read > 0) parts += ctx.getString(R.string.read_by_n, read)
    return if (parts.isEmpty()) Sender.statusLabel(ctx, m.status)
    else parts.joinToString("  \u00b7  ")
}

/** The sent bubble in the light looks: enough of the accent to stand out from the chat page, less of
 *  it for deep accents, so the dark text on it always stays readable. */
private fun sentTint(accent: Int, base: Int): Int {
    var alpha = 110
    while (true) {
        val fill = androidx.core.graphics.ColorUtils.compositeColors(withAlpha(accent, alpha), base)
        if (alpha <= 56 || androidx.core.graphics.ColorUtils.calculateLuminance(fill) >= 0.5) return fill
        alpha -= 6
    }
}

private fun bubbleFillColor(
    ctx: android.content.Context, isMine: Boolean, accent: Int,
    senderKey: String? = null
): Int {
    val prefs = com.shomer.messages.util.Prefs.get(ctx)
    val night = ThemeUtils.isNight(ctx)
    // group member colors: a distinct bubble per sender
    if (!isMine && senderKey != null && prefs.groupMemberColors) {
        return MemberPalette.colorFor(senderKey, night)
    }
    val pal = ThemeUtils.palette(ctx)
    if (night) {
        if (pal != null) return if (isMine) pal.bubbleMine else pal.bubbleOther
        return if (isMine) 0xFF12766B.toInt() else 0xFF12325A.toInt()
    }
    // Paper (light full theme): tints sit on its warm surface, not white
    val base = pal?.surface ?: Color.WHITE
    if (pal != null && !isMine && !prefs.colorIncoming) return pal.bubbleOther
    if (pal != null && isMine && !prefs.sentColored) return pal.bubbleMine
    if (isMine) {
        if (!prefs.sentColored)
            return ThemeUtils.attrColor(ctx, R.attr.dsmsBubbleOther, R.color.bubble_other)
        customSentColor(ctx)?.let { return it }
    }
    if (!isMine && prefs.colorIncoming) {
        // a chosen incoming color takes precedence over the default accent tint
        customIncomingColor(ctx)?.let { return it }
        return androidx.core.graphics.ColorUtils
            .compositeColors(withAlpha(accent, 32), base)
    }
    // ALWAYS opaque: translucent fills let a busy chat background bleed
    // through the text — composite the tint over the surface instead
    return if (isMine) sentTint(if (accent == ThemeUtils.accentColor(ctx)) ThemeUtils.tintColor(ctx) else accent, base)
    else androidx.core.graphics.ColorUtils.compositeColors(
        ThemeUtils.attrColor(ctx, R.attr.dsmsBubbleOther, R.color.bubble_other),
        base
    )
}

/** The card behind plain / accent-bar messages: white over the light-grey
 *  chat background in light theme, dark grey in dark theme. */
private fun cardColor(ctx: android.content.Context): Int =
    ThemeUtils.palette(ctx)?.surface
        ?: if (ThemeUtils.isNight(ctx)) 0xFF12325A.toInt() else Color.WHITE

/** Text color that reads on the given fill. */
private fun onColor(fill: Int): Int =
    if (androidx.core.graphics.ColorUtils.calculateLuminance(fill) < 0.5) Color.WHITE
    else 0xDE000000.toInt()

/** Compute a content identity on the worker before taking anything from the cache.
 * A restored database can reuse both ids and file paths. Only exact bytes match,
 * and the completion is accepted only by the individual bind that requested it. */
private object VCardCache {
    private data class Key(val digest: String, val displayName: String, val densityDpi: Int)
    private val cache = android.util.LruCache<Key, CharSequence>(24)
    private val worker = java.util.concurrent.ThreadPoolExecutor(
        1, 1, 0L, java.util.concurrent.TimeUnit.MILLISECONDS,
        java.util.concurrent.ArrayBlockingQueue<Runnable>(32),
        java.util.concurrent.ThreadPoolExecutor.DiscardOldestPolicy()
    )
    private val main = android.os.Handler(android.os.Looper.getMainLooper())

    fun summary(ctx: android.content.Context, part: PartEntity, label: android.widget.TextView): CharSequence {
        val token = Any()
        label.setTag(R.id.dsms_vcard_part, token)
        val view = java.lang.ref.WeakReference(label)
        val app = ctx.applicationContext
        worker.execute {
            if (view.get() == null) return@execute
            val built = try {
                val eligible = ComposeAttachments.ownedPart(app, part.filePath)
                val bytes = eligible?.inputStream()?.use(VCardPreviewPolicy::readBounded)
                    ?: return@execute
                val key = Key(android.util.Base64.encodeToString(VCardPreviewPolicy.digest(bytes),
                    android.util.Base64.NO_WRAP), part.fileName, app.resources.displayMetrics.densityDpi)
                cache.get(key) ?: vcardSummary(app, bytes, part.fileName).also { cache.put(key, it) }
            } catch (_: Exception) {
                return@execute // filename is already shown
            }
            main.post {
                val live = view.get() ?: return@post
                if (live.getTag(R.id.dsms_vcard_part) === token) live.text = built
            }
        }
        return part.fileName
    }
}

/** Extract only vCard display fields and a bounded thumbnail; no remote picture lookup. */
private fun vcardSummary(ctx: android.content.Context, bytes: ByteArray, fileName: String): CharSequence {
    return try {
        val text = bytes.toString(Charsets.UTF_8).replace("\r\n", "\n")
            .replace("\n ", "").replace("\n\t", "")
        fun values(key: String, cap: Int): List<String> = text.lineSequence()
            .filter { VCardPreviewPolicy.property(it).equals(key, ignoreCase = true) }
            .map { VCardPreviewPolicy.propertyValue(it).take(240) }
            .filter { it.isNotBlank() }.take(cap).toList()
        val name = values("FN", 1).firstOrNull()
        val tels = values("TEL", 8)
        val emails = values("EMAIL", 8)
        val sb = android.text.SpannableStringBuilder()
        // contact photo, when the card carries one (base64-embedded)
        try {
            val photoLine = text.lineSequence().firstOrNull {
                VCardPreviewPolicy.property(it).equals("PHOTO", ignoreCase = true) &&
                    (it.contains("ENCODING=B", true) || it.contains(";base64,", true))
            }
            val b64 = photoLine?.let(VCardPreviewPolicy::propertyValue)
                ?.let { data -> data.substringAfter("base64,", data) }
            if (!b64.isNullOrBlank()) {
                val image = android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
                val size = (48 * ctx.resources.displayMetrics.density).toInt().coerceIn(1, 192)
                if (image.size <= VCardPreviewPolicy.MAX_EMBEDDED_IMAGE_BYTES) {
                    val opts = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    android.graphics.BitmapFactory.decodeByteArray(image, 0, image.size, opts)
                    val sample = VCardPreviewPolicy.imageSample(opts.outWidth, opts.outHeight, size)
                    if (sample != null) {
                        opts.inJustDecodeBounds = false
                        opts.inSampleSize = sample
                        val bmp = android.graphics.BitmapFactory.decodeByteArray(image, 0, image.size, opts)
                        if (bmp != null) {
                            // Bound the actual returned dimensions too (some codecs
                            // can round the requested downsample differently).
                            if (bmp.width > size * 4 || bmp.height > size * 4) bmp.recycle()
                            else {
                                val scaled = android.graphics.Bitmap.createScaledBitmap(bmp, size, size, true)
                                if (scaled !== bmp) bmp.recycle()
                                val at = sb.length
                                sb.append("\u2000")
                                sb.setSpan(android.text.style.ImageSpan(ctx, scaled),
                                    at, sb.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                                sb.append('\n')
                            }
                        }
                    }
                }
            }
        } catch (_: Exception) { /* a broken photo does not hide the card text */ }
        sb.append(name ?: fileName)
        fun iconLine(iconRes: Int, value: String) {
            sb.append('\n')
            val at = sb.length
            sb.append("\u2000 ")   // placeholder for the icon span + a space
            androidx.core.content.ContextCompat.getDrawable(ctx, iconRes)?.let { d ->
                d.setBounds(0, 0, d.intrinsicWidth, d.intrinsicHeight)
                sb.setSpan(
                    android.text.style.ImageSpan(d, android.text.style.ImageSpan.ALIGN_BASELINE),
                    at, at + 1, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
            sb.append(value)
        }
        tels.forEach { iconLine(com.shomer.messages.R.drawable.ic_phone_line, it) }
        emails.forEach { iconLine(com.shomer.messages.R.drawable.ic_mail_line, it) }
        sb
    } catch (_: Exception) { fileName }
}

/** Rounded rectangle with a small tail on the outer SIDE, near the top —
 *  the classic square-bubble look. Content is auto-padded off the tail. */
class TailBubbleDrawable(
    private val color: Int,
    private val radiusPx: Float,
    private val tailOnRight: Boolean,
    private val tailPx: Float
) : android.graphics.drawable.Drawable() {
    private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        this.color = this@TailBubbleDrawable.color
        style = android.graphics.Paint.Style.FILL
    }
    private val path = android.graphics.Path()

    override fun draw(canvas: android.graphics.Canvas) {
        val b = bounds
        val body = android.graphics.RectF(
            b.left + if (tailOnRight) 0f else tailPx,
            b.top.toFloat(),
            b.right - if (tailOnRight) tailPx else 0f,
            b.bottom.toFloat()
        )
        path.reset()
        path.addRoundRect(body, radiusPx, radiusPx, android.graphics.Path.Direction.CW)
        // reference shape: starts below the top, top edge almost horizontal,
        // bottom edge long and steep back to the bubble
        val t0 = body.top + radiusPx.coerceAtLeast(3f) + 2f
        if (tailOnRight) {
            path.moveTo(body.right, t0)
            path.lineTo(body.right + tailPx, t0 + tailPx * 0.22f)
            path.lineTo(body.right, t0 + tailPx * 2.1f)
        } else {
            path.moveTo(body.left, t0)
            path.lineTo(body.left - tailPx, t0 + tailPx * 0.22f)
            path.lineTo(body.left, t0 + tailPx * 2.1f)
        }
        path.close()
        canvas.drawPath(path, paint)
    }

    override fun getPadding(padding: android.graphics.Rect): Boolean {
        padding.set(if (tailOnRight) 0 else tailPx.toInt(), 0,
            if (tailOnRight) tailPx.toInt() else 0, 0)
        return true
    }

    override fun setAlpha(alpha: Int) { paint.alpha = alpha }
    override fun setColorFilter(cf: android.graphics.ColorFilter?) { paint.colorFilter = cf }
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
}

/** Accent-bar style background: a thin bar on the outer edge with an outward
 *  tail; getPadding keeps the text clear of both. */
class AccentBarDrawable(
    private val color: Int,
    private val tailOnRight: Boolean,
    private val tailPx: Float,
    private val barPx: Float,
    private val gapPx: Float
) : android.graphics.drawable.Drawable() {
    private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        this.color = this@AccentBarDrawable.color
        style = android.graphics.Paint.Style.FILL
    }
    private val path = android.graphics.Path()

    override fun draw(canvas: android.graphics.Canvas) {
        val b = bounds
        val bar = if (tailOnRight)
            android.graphics.RectF(b.right - tailPx - barPx, b.top.toFloat(),
                b.right - tailPx, b.bottom.toFloat())
        else
            android.graphics.RectF(b.left + tailPx, b.top.toFloat(),
                b.left + tailPx + barPx, b.bottom.toFloat())
        path.reset()
        path.addRect(bar, android.graphics.Path.Direction.CW)
        val t0 = b.top + 5f
        if (tailOnRight) {
            path.moveTo(bar.right, t0)
            path.lineTo(bar.right + tailPx, t0 + tailPx * 0.22f)
            path.lineTo(bar.right, t0 + tailPx * 2.1f)
        } else {
            path.moveTo(bar.left, t0)
            path.lineTo(bar.left - tailPx, t0 + tailPx * 0.22f)
            path.lineTo(bar.left, t0 + tailPx * 2.1f)
        }
        path.close()
        canvas.drawPath(path, paint)
    }

    override fun getPadding(padding: android.graphics.Rect): Boolean {
        val side = (tailPx + barPx + gapPx).toInt()
        padding.set(if (tailOnRight) 0 else side, 0, if (tailOnRight) side else 0, 0)
        return true
    }

    override fun setAlpha(alpha: Int) { paint.alpha = alpha }
    override fun setColorFilter(cf: android.graphics.ColorFilter?) { paint.colorFilter = cf }
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
}

/** The original bubble tail: a small triangle at the bottom outer corner. */
class BottomTailBubbleDrawable(
    private val color: Int,
    private val radiusPx: Float,
    private val tailOnRight: Boolean,
    private val tailPx: Float
) : android.graphics.drawable.Drawable() {
    private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        this.color = this@BottomTailBubbleDrawable.color
        style = android.graphics.Paint.Style.FILL
    }
    private val path = android.graphics.Path()

    override fun draw(canvas: android.graphics.Canvas) {
        val b = bounds
        val body = android.graphics.RectF(
            b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom - tailPx
        )
        // body + tail as a SINGLE union path, filled once — overlapping two
        // translucent fills darkened the seam on alpha bubbles (received side).
        // Path.op UNION merges them so the fill is uniform everywhere.
        path.reset()
        path.addRoundRect(body, radiusPx, radiusPx, android.graphics.Path.Direction.CW)
        val tail = android.graphics.Path()
        if (tailOnRight) {
            tail.moveTo(body.right - tailPx * 2.4f, body.bottom - radiusPx)
            tail.lineTo(body.right - tailPx * 0.2f, body.bottom + tailPx)
            tail.lineTo(body.right - tailPx * 0.2f, body.bottom - radiusPx)
        } else {
            tail.moveTo(body.left + tailPx * 2.4f, body.bottom - radiusPx)
            tail.lineTo(body.left + tailPx * 0.2f, body.bottom + tailPx)
            tail.lineTo(body.left + tailPx * 0.2f, body.bottom - radiusPx)
        }
        tail.close()
        path.op(tail, android.graphics.Path.Op.UNION)
        canvas.drawPath(path, paint)
    }

    override fun getPadding(padding: android.graphics.Rect): Boolean {
        padding.set(0, 0, 0, tailPx.toInt())
        return true
    }

    override fun setAlpha(alpha: Int) { paint.alpha = alpha }
    override fun setColorFilter(cf: android.graphics.ColorFilter?) { paint.colorFilter = cf }
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
}

private fun thumbHeightFor(dims: Pair<Int, Int>?, tmax: Int): Int {
    val (w, h) = dims ?: return tmax
    if (w <= 0 || h <= 0) return tmax
    // the decode fits within a tmax box; height follows the same rule
    return if (w >= h) (tmax.toLong() * h / w).toInt().coerceAtLeast(tmax / 4)
    else tmax
}

private fun thumbWidthFor(dims: Pair<Int, Int>?, tmax: Int): Int {
    val (w, h) = dims ?: return tmax
    if (w <= 0 || h <= 0) return tmax
    return if (h >= w) (tmax.toLong() * w / h).toInt().coerceAtLeast(tmax / 4)
    else tmax
}

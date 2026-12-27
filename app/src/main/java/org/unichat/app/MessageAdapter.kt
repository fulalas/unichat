package org.unichat.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.BitmapDrawable
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.text.Spannable
import android.text.SpannableString
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.text.style.URLSpan
import android.util.LruCache
import android.view.Gravity
import android.view.LayoutInflater
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.recyclerview.widget.AsyncListDiffer
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import java.io.File
import java.util.concurrent.Executors

class MessageAdapter(
    private val isGroup: Boolean,
    private val onNeedDownload: (MessageRow, Boolean) -> Unit,
    private val onImageClick: (MessageRow) -> Unit,
    private val onDocumentClick: (MessageRow) -> Unit,
    private val onVideoOpen: (MessageRow) -> Unit,
    private val onLocationClick: (MessageRow) -> Unit,
    private val onContactClick: (MessageRow) -> Unit,
    private val onContactMessage: (MessageRow) -> Unit,
    private val onMessageActions: (MessageRow) -> Unit,
    private val onCallLogClick: (MessageRow) -> Unit,
    private val onReactionsClick: (MessageRow) -> Unit,
    private val onQuoteClick: (MessageRow) -> Unit,
    private val onRetrySend: (MessageRow) -> Unit = {},
    private val onFailedTap: (MessageRow) -> Unit = {},
    private val onNeedLinkPreview: (String) -> Unit = {},
    private val onNeedFileSize: (MessageRow) -> Unit = {},
    private val onLinkPreviewClick: (String) -> Unit = {},
    private val onSelectionChanged: () -> Unit = {},
    private val onDragArm: () -> Unit = {},
    private val onPollPick: (MessageRow, Poll, Int) -> Unit = { _, _, _ -> },
    private val onSenderClick: (MessageRow) -> Unit = {},
    private val onLinkTap: (String) -> Boolean = { false },
) : RecyclerView.Adapter<MessageAdapter.Holder>(), DragSelectAdapter {

    companion object {
        private const val FLASH_WINDOW_MS = 6000L
        private const val FLASH_IN_MS = 250L
        private const val FLASH_HOLD_MS = 800L
        private const val FLASH_OUT_MS = 1450L
        private const val FLASH_TOTAL_MS = FLASH_IN_MS + FLASH_HOLD_MS + FLASH_OUT_MS

        private val EXTENSION = Regex("[A-Za-z0-9]{1,4}")

        private val DIFF = object : DiffUtil.ItemCallback<MessageRow>() {
            override fun areItemsTheSame(a: MessageRow, b: MessageRow) =
                if (a.rowId != 0L && b.rowId != 0L) a.rowId == b.rowId else a.id == b.id
            override fun areContentsTheSame(a: MessageRow, b: MessageRow): Boolean {
                if (!a.fromMe && a.isRead != b.isRead) return a == b.copy(isRead = a.isRead)
                return a == b
            }
        }
    }

    fun indexOfMessage(msgId: String): Int = messages.indexOfFirst { it.id == msgId }

    private val selection = Selection<MessageRow>(
        rows = { messages }, idOf = { it.id },
        notifyAt = { notifyItemChanged(it) }, onChanged = { onSelectionChanged() },
    )

    val selectionMode: Boolean get() = selection.active

    fun selectedCount(): Int = selection.count

    fun selectedMessages(): List<MessageRow> {
        val byId = rowsById ?: messages.associateBy { it.id }.also { rowsById = it }
        val order = orderById ?: HashMap<String, Int>(messages.size).also { m ->
            for (i in messages.indices) m[messages[i].id] = i
            orderById = m
        }
        return selection.values.map { byId[it.id] ?: it }
            .sortedWith(compareBy({ it.timeSent }, { order[it.id] ?: Int.MAX_VALUE }))
    }

    private var rowsById: Map<String, MessageRow>? = null
    private var orderById: Map<String, Int>? = null

    private fun isSelected(msg: MessageRow): Boolean = msg.id in selection

    fun startSelection(msg: MessageRow) { selection.start(msg) }

    fun toggleSelection(msg: MessageRow) = selection.toggle(msg)

    fun clearSelection() = selection.clear()

    override fun setSelectedAt(pos: Int, sel: Boolean) = selection.setSelectedAt(pos, sel)

    override fun commitDragSelection() = selection.commitDragSelection()

    override fun snapshotSelection(): Set<String> = selection.snapshotSelection()

    override fun idAt(pos: Int): String = selection.idAt(pos)

    private val differ = AsyncListDiffer(this, DIFF)
    private val messages: List<MessageRow> get() = differ.currentList
    private var submitted: List<MessageRow> = emptyList()
    private var names: Map<String, String> = emptyMap()

    var seekDragging = false
        private set
    var highlightQuery: String = ""
        set(value) {
            field = value
            foldedQuery = Search.fold(value)
        }
    private var foldedQuery: String = ""
    var flashMsgId: String = ""
        set(value) {
            field = value
            flashArmedAt = android.os.SystemClock.uptimeMillis()
            flashPlayedAt = 0L
        }
    private var flashArmedAt = 0L
    private var flashPlayedAt = 0L

    data class QuotedPreview(val name: String, val text: String, val msgType: String)

    fun submit(
        newMessages: List<MessageRow>,
        newNames: Map<String, String>,
        newQuoteNames: Map<String, QuotedPreview> = emptyMap(),
        onCommitted: (() -> Unit)? = null,
    ) {
        val hadRows = differ.currentList.isNotEmpty()
        val namesChanged = hadRows && newNames != names
        val staleQuotes = if (hadRows && !namesChanged) {
            (newQuoteNames.keys + quoteNames.keys)
                .filterTo(HashSet()) { newQuoteNames[it] != quoteNames[it] }
        } else {
            emptySet()
        }
        names = newNames
        quoteNames = newQuoteNames
        submitted = newMessages
        differ.submitList(newMessages) {
            rowsById = null
            orderById = null
            if (namesChanged && itemCount > 0) {
                notifyItemRangeChanged(0, itemCount)
            } else if (staleQuotes.isNotEmpty()) {
                messages.forEachIndexed { pos, m ->
                    if (m.quotedId in staleQuotes) notifyItemChanged(pos)
                }
            }
            onCommitted?.invoke()
        }
    }

    fun messagesSnapshot(): List<MessageRow> = messages

    fun refreshRows(fresh: Map<String, MessageRow>) {
        if (fresh.isEmpty() || submitted.isEmpty()) return
        if (submitted.none { it.id in fresh }) return
        submitted = submitted.map { fresh[it.id] ?: it }
        differ.submitList(submitted) { rowsById = null; orderById = null }
    }

    fun refreshAudioRows(recycler: RecyclerView) {
        for (i in 0 until recycler.childCount) {
            val holder = recycler.getChildViewHolder(recycler.getChildAt(i)) as? Holder ?: continue
            val msg = holder.current ?: continue
            if (msg.msgType !in PLAYABLE_TYPES) continue
            applyAudioState(holder, msg)
        }
    }

    private fun applyAudioState(holder: Holder, msg: MessageRow) {
        val current = AudioPlayer.currentMsgId == msg.id && AudioPlayer.currentChatId == msg.chatId
        val downloading = isDownloading(msg)
        holder.audioButton.visibility = if (downloading) View.GONE else View.VISIBLE
        holder.audioSpinner.visibility = if (downloading) View.VISIBLE else View.GONE
        val icon = when {
            msg.filePath.isEmpty() -> R.drawable.ic_download
            current && AudioPlayer.isPlaying -> R.drawable.ic_pause
            else -> R.drawable.ic_play
        }
        if (holder.audioIconRes != icon) {
            holder.audioIconRes = icon
            holder.audioButton.setImageResource(icon)
            holder.audioButtonFrame.contentDescription =
                holder.audioButton.context.getString(
                    when (icon) {
                        R.drawable.ic_download -> R.string.download
                        R.drawable.ic_pause -> R.string.pause
                        else -> R.string.play
                    }
                )
        }
        val speedLabel = AudioPlayer.speedLabel
        if (holder.audioSpeed.text != speedLabel) holder.audioSpeed.text = speedLabel
        val music = msg.msgType == "music"
        val duration = when {
            current -> fmtSecs(AudioPlayer.positionMs)
            !music -> msg.text
            msg.duration > 0 -> TimeFormat.duration(msg.duration)
            else -> ""
        }
        if (holder.audioDuration.text != duration) holder.audioDuration.text = duration
        if (!seekDragging) {
            val storedMs = if (music) msg.duration * 1000 else parseDurationMs(msg.text)
            holder.audioSeek.max = if (current) maxOf(AudioPlayer.durationMs, 1) else maxOf(storedMs, 1)
            holder.audioSeek.progress = if (current) AudioPlayer.positionMs else 0
        }
    }

    private fun applyWaveform(holder: Holder, msg: MessageRow) {
        val key = Bridge.msgKey(msg.chatId, msg.id)
        holder.waveKey = key
        if (msg.msgType != "audio") {
            holder.wave.bars = Waveform.EMPTY
            return
        }
        holder.wave.bars = Waveform.cached(msg) ?: Waveform.EMPTY.also {
            Waveform.load(msg) { bars -> if (holder.waveKey == key) holder.wave.bars = bars }
        }
    }

    private var quoteNames: Map<String, QuotedPreview> = emptyMap()

    private val downloadBytes = HashMap<String, Pair<Long, Long>>()

    fun setDownloadProgress(recycler: RecyclerView, msgId: String, done: Long, total: Long) {
        downloadBytes[msgId] = done to total
        refreshDownloadState(recycler, msgId)
    }

    fun refreshDownloadState(recycler: RecyclerView, msgId: String) {
        for (i in 0 until recycler.childCount) {
            val holder = recycler.getChildViewHolder(recycler.getChildAt(i)) as? Holder ?: continue
            val msg = holder.current ?: continue
            if (msg.id != msgId || msg.filePath.isNotEmpty()) continue
            when (msg.msgType) {
                "document", in VIDEO_TYPES -> applyFileState(holder, msg)
                in PLAYABLE_TYPES -> applyAudioState(holder, msg)
                in FRAMED_TYPES -> applyImageState(holder, msg)
            }
        }
    }

    private fun isDownloading(msg: MessageRow): Boolean {
        if (msg.filePath.isNotEmpty()) {
            downloadBytes.remove(msg.id)
            return false
        }
        return Bridge.isDownloading(msg.chatId, msg.id) || msg.fileStatus == 1
    }

    private fun applyImageState(holder: Holder, msg: MessageRow) {
        holder.imageSpinner.visibility = if (isDownloading(msg)) View.VISIBLE else View.GONE
    }

    private fun applyFileState(holder: Holder, msg: MessageRow) {
        val ctx = holder.fileName.context
        val downloaded = msg.filePath.isNotEmpty()
        val downloading = isDownloading(msg)
        val bytes = downloadBytes[msg.id] ?: storedProgress(msg)
        val playable = msg.msgType in VIDEO_TYPES
        val icon = when {
            downloading -> R.drawable.ic_close
            downloaded && playable -> R.drawable.ic_play
            downloaded -> R.drawable.ic_document
            else -> R.drawable.ic_download
        }
        if (holder.fileIconRes != icon) {
            holder.fileIconRes = icon
            holder.fileIcon.setImageResource(icon)
            holder.fileButton.contentDescription = ctx.getString(
                when (icon) {
                    R.drawable.ic_close -> R.string.cancel
                    R.drawable.ic_play -> R.string.play
                    R.drawable.ic_document -> R.string.open
                    else -> R.string.download
                }
            )
        }
        val known = bytes?.takeIf { it.second > 0 }
        holder.fileProgress.visibility =
            if ((known != null || downloading) && !downloaded) View.VISIBLE else View.GONE
        holder.fileProgress.isIndeterminate = downloading && known == null
        holder.fileProgress.progress = known?.let(::percentOf) ?: 0
        holder.fileMeta.text = metaLine(ctx, msg, downloading, bytes)
    }

    // Survives a restart: the live map is memory-only, the column is not.
    private fun storedProgress(msg: MessageRow): Pair<Long, Long>? {
        if (msg.filePath.isNotEmpty() || msg.fileDone <= 0) return null
        val total = fileSizeOf(msg)
        return if (total > 0) msg.fileDone to total else null
    }

    private fun percentOf(bytes: Pair<Long, Long>): Int {
        val (done, total) = bytes
        if (total <= 0) return 0
        return (done * 100 / total).toInt().coerceIn(0, 100)
    }

    private fun metaLine(
        ctx: android.content.Context, msg: MessageRow, downloading: Boolean,
        bytes: Pair<Long, Long>?,
    ): String {
        if (msg.filePath.isEmpty() && msg.fileStatus == 3) {
            return ctx.getString(R.string.download_failed)
        }
        if (msg.filePath.isEmpty() && bytes != null) {
            val total = if (bytes.second > 0) bytes.second else fileSizeOf(msg)
            if (total > 0) {
                return ctx.getString(
                    R.string.download_bytes, formatBytes(bytes.first), formatBytes(total)
                )
            }
        }
        if (downloading) {
            val total = fileSizeOf(msg)
            if (total <= 0) return ctx.getString(R.string.downloading)
            return ctx.getString(R.string.download_bytes, formatBytes(0), formatBytes(total))
        }
        val size = fileSizeOf(msg)
        val name = if (msg.msgType == "document") msg.text else File(msg.filePath).name
        val tail = name.substringAfterLast('.', "")
        val kind = if (EXTENSION.matches(tail)) tail.uppercase() else ""
        return listOf(if (size > 0) formatBytes(size) else "", kind)
            .filter { it.isNotEmpty() }.joinToString(" ")
    }

    private fun fileSizeOf(msg: MessageRow): Long {
        if (msg.fileSize > 0) return msg.fileSize
        if (msg.filePath.isEmpty()) return 0
        return File(msg.filePath).length()
    }

    private fun maybeAutoDownload(msg: MessageRow) {
        val gone = msg.filePath.isNotEmpty() && !File(msg.filePath).exists()
        val pending = msg.fileStatus == 0 || msg.fileStatus == 1 || msg.fileStatus == 3
        if (gone || (msg.filePath.isEmpty() && pending)) onNeedDownload(msg, false)
    }

    private fun fmtSecs(ms: Int): String = TimeFormat.mmss(ms / 1000)

    class Holder(view: View) : RecyclerView.ViewHolder(view) {
        val dateHeader: TextView = view.findViewById(R.id.dateHeader)
        val row: FrameLayout = view.findViewById(R.id.messageRow)
        val bubble: LinearLayout = view.findViewById(R.id.bubble)
        val eventLine: TextView = view.findViewById(R.id.eventLine)
        val senderName: TextView = view.findViewById(R.id.senderName)
        val imageFrame: FrameLayout = view.findViewById(R.id.imageFrame)
        val image: ImageView = view.findViewById(R.id.messageImage)
        val gifView: GifTextureView = view.findViewById(R.id.gifView)
        val gifBadge: TextView = view.findViewById(R.id.gifBadge)
        val gif = GifSlot(gifView)
        val imageTime: TextView = view.findViewById(R.id.imageTime)
        val imageSpinner: android.widget.ProgressBar = view.findViewById(R.id.imageSpinner)
        val forwardedLabel: TextView = view.findViewById(R.id.forwardedLabel)
        val quotePreview: TextView = view.findViewById(R.id.quotePreview)
        val audioTitle: TextView = view.findViewById(R.id.audioTitle)
        val audioRow: LinearLayout = view.findViewById(R.id.audioRow)
        val audioMeta: LinearLayout = view.findViewById(R.id.audioMeta)
        val audioButtonFrame: View = view.findViewById(R.id.audioButtonFrame)
        val audioButton: ImageView = view.findViewById(R.id.audioButton)
        val audioSpinner: android.widget.ProgressBar = view.findViewById(R.id.audioSpinner)
        val audioSeek: SeekBar = view.findViewById(R.id.audioSeek)
        val audioDuration: TextView = view.findViewById(R.id.audioDuration)
        val audioUnplayedDot: View = view.findViewById(R.id.audioUnplayedDot)
        val audioSpeed: TextView = view.findViewById(R.id.audioSpeed)
        val fileRow: LinearLayout = view.findViewById(R.id.fileRow)
        val fileButton: View = view.findViewById(R.id.fileButton)
        val fileIcon: ImageView = view.findViewById(R.id.fileIcon)
        val fileProgress: android.widget.ProgressBar = view.findViewById(R.id.fileProgress)
        val fileName: TextView = view.findViewById(R.id.fileName)
        val fileMeta: TextView = view.findViewById(R.id.fileMeta)
        var fileIconRes: Int = 0
        val text: TextView = view.findViewById(R.id.messageText)
        val time: TextView = view.findViewById(R.id.messageTime)
        val contactCard: LinearLayout = view.findViewById(R.id.contactCard)
        val contactBody: TextView = view.findViewById(R.id.contactBody)
        val contactActions: LinearLayout = view.findViewById(R.id.contactActions)
        val contactMessageBtn: TextView = view.findViewById(R.id.contactMessageBtn)
        val contactAddBtn: TextView = view.findViewById(R.id.contactAddBtn)
        val linkPreview: LinearLayout = view.findViewById(R.id.linkPreview)
        val linkSite: TextView = view.findViewById(R.id.linkSite)
        val linkTitle: TextView = view.findViewById(R.id.linkTitle)
        val linkDescription: TextView = view.findViewById(R.id.linkDescription)
        val linkImage: ImageView = view.findViewById(R.id.linkImage)
        val reactionPill: TextView = view.findViewById(R.id.reactionPill)
        val sendFailedBadge: ImageView = view.findViewById(R.id.sendFailedBadge)
        val pollBox: LinearLayout = view.findViewById(R.id.pollBox)
        var flashFade: Runnable? = null
        var current: MessageRow? = null
        internal val linkMovement = LinkPressMovement()
        var quoteDelegateRect: android.graphics.Rect? = null
        var audioIconRes: Int = 0
        var waveKey = ""
        val wave = WaveformDrawable(
            audioSeek.progressTintList?.defaultColor ?: android.graphics.Color.GRAY,
            audioSeek.progressBackgroundTintList?.defaultColor ?: android.graphics.Color.LTGRAY,
            view.resources.displayMetrics.density,
        ).also {
            audioSeek.progressTintList = null
            audioSeek.progressBackgroundTintList = null
            val height = (28 * view.resources.displayMetrics.density).toInt()
            audioSeek.minHeight = height
            audioSeek.maxHeight = height
            audioSeek.progressDrawable = it
        }
        var bubbleGravity: Int = -1
        var pillGravity: Int = -1
        var imageFrameBottomMargin: Int = -1
        var cappedForWidth: Int = -1
    }

    override fun onViewRecycled(holder: Holder) {
        super.onViewRecycled(holder)
        ImageLoader.clearAnimating(holder.image)
        holder.gif.play("")
    }

    private var gifsActive = true

    fun setGifsActive(recycler: RecyclerView, active: Boolean) {
        gifsActive = active
        for (i in 0 until recycler.childCount) {
            val holder = recycler.getChildViewHolder(recycler.getChildAt(i)) as? Holder ?: continue
            holder.current?.let { bindGif(holder, it) }
        }
    }

    private fun bindGif(holder: Holder, msg: MessageRow) {
        val gif = msg.msgType == "gif"
        holder.gifView.visibility = if (gif) View.VISIBLE else View.GONE
        holder.gif.play(if (gif && gifsActive && msg.filePath.isNotEmpty()) msg.filePath else "")
    }

    private fun applyWidthCaps(holder: Holder) {
        val metrics = holder.itemView.resources.displayMetrics
        val maxWidth = (metrics.widthPixels * 0.78f).toInt()
        if (holder.cappedForWidth == maxWidth) return
        holder.cappedForWidth = maxWidth
        holder.text.maxWidth = maxWidth
        holder.senderName.maxWidth = maxWidth
        holder.quotePreview.maxWidth = maxWidth
        holder.image.maxWidth = maxWidth
        holder.image.maxHeight = (metrics.heightPixels * 0.5f).toInt()
        holder.fileName.maxWidth = maxWidth - (72 * metrics.density).toInt()
        val cardWidth = maxWidth - (24 * metrics.density).toInt()
        holder.linkSite.maxWidth = cardWidth
        holder.linkTitle.maxWidth = cardWidth
        holder.linkDescription.maxWidth = cardWidth
    }

    override fun onAttachedToRecyclerView(recyclerView: RecyclerView) {
        super.onAttachedToRecyclerView(recyclerView)
        recyclerView.addOnLayoutChangeListener { v, left, _, right, _, oldLeft, _, oldRight, _ ->
            val oldWidth = oldRight - oldLeft
            if (oldWidth == 0 || right - left == oldWidth) return@addOnLayoutChangeListener
            v.post { if (itemCount > 0) notifyDataSetChanged() }
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_message, parent, false)
        val holder = Holder(view)
        val radius = 7f * parent.resources.displayMetrics.density
        holder.image.outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(view: View, outline: android.graphics.Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, radius)
            }
        }
        holder.image.clipToOutline = true
        holder.gifView.outlineProvider = holder.image.outlineProvider
        holder.gifView.clipToOutline = true
        holder.image.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            val gif = holder.gifView
            if (gif.visibility != View.VISIBLE) return@addOnLayoutChangeListener
            if (gif.width != v.width || gif.height != v.height) gif.post { gif.requestLayout() }
        }


        fun tappedRow(failedOpensMenu: Boolean = true): MessageRow? {
            val m = holder.current
            if (selectionMode) {
                m?.let { toggleSelection(it) }
                return null
            }
            if (failedOpensMenu && m != null && m.sendFailed) {
                onFailedTap(m)
                return null
            }
            return m
        }
        fun playableWhileFailed(h: Holder): Boolean {
            val m = h.current ?: return false
            return m.sendFailed && Bridge.fileOnDisk(m)
        }
        holder.sendFailedBadge.setOnClickListener {
            val m = holder.current ?: return@setOnClickListener
            if (selectionMode) toggleSelection(m) else onRetrySend(m)
        }
        val openActions = View.OnClickListener {
            tappedRow(failedOpensMenu = false)?.let(onMessageActions)
        }
        val routeByType = View.OnClickListener {
            val m = tappedRow() ?: return@OnClickListener
            when (m.msgType) {
                "document" -> onDocumentClick(m)
                in VIDEO_TYPES -> onVideoOpen(m)
                "location" -> onLocationClick(m)
                CALL_LOG_TYPE -> onCallLogClick(m)
                else -> onMessageActions(m)
            }
        }
        val longPress = View.OnLongClickListener {
            val m = holder.current ?: return@OnLongClickListener true
            startSelection(m)
            onDragArm()
            true
        }
        holder.linkMovement.selectionActive = { selectionMode }
        holder.linkMovement.interceptLink = onLinkTap
        holder.itemView.setOnClickListener(openActions)
        holder.itemView.setOnLongClickListener(longPress)
        holder.bubble.setOnClickListener(routeByType)
        holder.contactMessageBtn.setOnClickListener {
            tappedRow()?.let(onContactMessage)
        }
        holder.contactAddBtn.setOnClickListener {
            tappedRow()?.let(onContactClick)
        }
        holder.contactMessageBtn.setOnLongClickListener(longPress)
        holder.contactAddBtn.setOnLongClickListener(longPress)
        holder.bubble.setOnLongClickListener(longPress)
        val link = holder.linkMovement
        holder.text.movementMethod = link
        holder.text.setOnClickListener {
            if (link.openedLink) {
                link.openedLink = false
            } else {
                routeByType.onClick(it)
            }
        }
        holder.text.setOnLongClickListener {
            val url = link.pressedLink
            if (!selectionMode && url != null) {
                holder.text.context.copyToClipboard("url", url.url, R.string.link_copied)
                link.consumeUp = true
                holder.text.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            } else {
                val m = holder.current ?: return@setOnLongClickListener true
                startSelection(m)
                onDragArm()
            }
            true
        }
        holder.image.setOnLongClickListener(longPress)
        holder.audioRow.setOnLongClickListener(longPress)
        holder.image.setOnClickListener {
            val m = tappedRow() ?: return@setOnClickListener
            if (Bridge.fileOnDisk(m)) {
                if (m.msgType == "gif") onVideoOpen(m) else onImageClick(m)
            } else {
                onNeedDownload(m, true)
                applyImageState(holder, m)
            }
        }
        holder.quotePreview.setOnClickListener {
            tappedRow(failedOpensMenu = false)?.let(onQuoteClick)
        }
        holder.senderName.setOnClickListener {
            tappedRow(failedOpensMenu = false)?.let(onSenderClick)
        }
        holder.senderName.setOnLongClickListener(longPress)
        holder.quotePreview.setOnLongClickListener(longPress)
        holder.linkPreview.setOnClickListener {
            tappedRow(failedOpensMenu = false) ?: return@setOnClickListener
            (holder.linkPreview.tag as? String)?.let(onLinkPreviewClick)
        }
        holder.linkPreview.setOnLongClickListener(longPress)
        holder.bubble.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            val quote = holder.quotePreview
            if (quote.visibility == View.VISIBLE) {
                val hit = android.graphics.Rect()
                quote.getHitRect(hit)
                hit.left = 0
                hit.right = v.width
                if (hit != holder.quoteDelegateRect) {
                    holder.quoteDelegateRect = hit
                    v.touchDelegate = android.view.TouchDelegate(hit, quote)
                }
            } else if (holder.quoteDelegateRect != null) {
                holder.quoteDelegateRect = null
                v.touchDelegate = null
            }
        }
        fun openFile(m: MessageRow) =
            if (m.msgType in VIDEO_TYPES) onVideoOpen(m) else onDocumentClick(m)
        holder.fileButton.setOnClickListener {
            val m = tappedRow() ?: return@setOnClickListener
            if (isDownloading(m)) {
                Bridge.cancelDownload(m)
            } else {
                downloadBytes.remove(m.id)
                openFile(m)
                applyFileState(holder, m)
            }
        }
        holder.fileButton.setOnLongClickListener(longPress)
        holder.fileRow.setOnClickListener {
            tappedRow()?.let { openFile(it) }
        }
        holder.fileRow.setOnLongClickListener(longPress)
        holder.audioButtonFrame.setOnClickListener {
            val m = tappedRow(failedOpensMenu = !playableWhileFailed(holder))
                ?: return@setOnClickListener
            if (Bridge.fileOnDisk(m)) {
                Bridge.playPauseVoice(m)
            } else {
                onNeedDownload(m, true)
                applyAudioState(holder, m)
            }
        }
        holder.audioButtonFrame.setOnLongClickListener(longPress)
        holder.reactionPill.setOnClickListener {
            tappedRow(failedOpensMenu = false)?.let(onReactionsClick)
        }
        holder.reactionPill.setOnLongClickListener(longPress)
        holder.audioSpeed.setOnClickListener { AudioPlayer.cycleSpeed() }
        holder.audioSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {}
            override fun onStartTrackingTouch(sb: SeekBar?) { seekDragging = true }
            override fun onStopTrackingTouch(sb: SeekBar?) {
                seekDragging = false
                val m = tappedRow(failedOpensMenu = !playableWhileFailed(holder)) ?: return
                if (AudioPlayer.currentMsgId == m.id) {
                    AudioPlayer.seekTo(sb?.progress ?: 0)
                } else if (Bridge.fileOnDisk(m)) {
                    AudioPlayer.play(m.filePath, m.chatId, m.id, sb?.progress ?: 0)
                } else {
                    onNeedDownload(m, true)
                    applyAudioState(holder, m)
                }
            }
        })
        return holder
    }

    override fun getItemCount(): Int = messages.size

    private fun highlighted(ctx: android.content.Context, raw: String): CharSequence =
        searchHighlighted(ctx, Markup.render(resolveMentions(raw, names)))

    private fun searchHighlighted(ctx: android.content.Context, styled: CharSequence): CharSequence {
        val full = styled.toString()
        val q = foldedQuery
        if (q.isEmpty() || q.length > full.length) return styled
        var idx = Search.indexOf(full, q)
        if (idx < 0) return styled
        val sp = SpannableString(styled)
        val bg = ctx.themeColor(R.attr.chatAccent)
        while (idx >= 0) {
            val end = idx + q.length
            sp.setSpan(android.text.style.BackgroundColorSpan(bg), idx, end,
                Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            sp.setSpan(HighlightSpan(), idx, end,
                Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            idx = Search.indexOf(full, q, end)
        }
        return sp
    }

    private fun flashRow(holder: Holder, ctx: android.content.Context) {
        if (flashPlayedAt == 0L) flashPlayedAt = android.os.SystemClock.uptimeMillis()
        val start = flashPlayedAt
        if (android.os.SystemClock.uptimeMillis() - start >= FLASH_TOTAL_MS) {
            flashMsgId = ""
            return
        }
        val color = ctx.themeColor(R.attr.chatQuoteFlash)
        val maxAlpha = color ushr 24
        val rgb = color and 0x00FFFFFF
        val view = holder.itemView
        val tick = object : Runnable {
            override fun run() {
                if (holder.flashFade !== this) return
                val t = android.os.SystemClock.uptimeMillis() - start
                val alpha = when {
                    t < FLASH_IN_MS -> maxAlpha * t / FLASH_IN_MS
                    t < FLASH_IN_MS + FLASH_HOLD_MS -> maxAlpha.toLong()
                    t < FLASH_TOTAL_MS -> maxAlpha * (FLASH_TOTAL_MS - t) / FLASH_OUT_MS
                    else -> 0L
                }
                view.setBackgroundColor((alpha.toInt() shl 24) or rgb)
                if (t < FLASH_TOTAL_MS) {
                    view.postOnAnimation(this)
                } else {
                    holder.flashFade = null
                    if (flashPlayedAt == start) flashMsgId = ""
                }
            }
        }
        holder.flashFade = tick
        view.postOnAnimation(tick)
    }

    private fun reactionSummary(csv: String): String {
        var total = 0
        val emojis = LinkedHashSet<String>()
        for (row in csv.split(',')) {
            if (row.isEmpty()) continue
            val digits = row.takeLastWhile { it.isDigit() }
            val emoji = row.dropLast(digits.length)
            if (emoji.isEmpty()) continue
            emojis.add(emoji)
            total += digits.toIntOrNull() ?: 1
        }
        val shown = emojis.take(3).joinToString("")
        return if (total > 1) "$shown $total" else shown
    }

    private fun emojiOnlyCount(text: String): Int {
        val s = text.trim()
        if (s.isEmpty() || s.length > 40) return 0
        var count = 0
        var joined = false
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            val n = Character.charCount(cp)
            when {
                cp == 0x200D -> joined = true
                cp == 0xFE0F || cp == 0xFE0E || cp == 0x20E3 || cp in 0x1F3FB..0x1F3FF -> {}
                cp in 0x1F1E6..0x1F1FF -> {
                    count++
                    val next = i + n
                    if (next < s.length && s.codePointAt(next) in 0x1F1E6..0x1F1FF) {
                        i = next + Character.charCount(s.codePointAt(next))
                        continue
                    }
                }
                cp in 0x1F000..0x1FAFF || cp in 0x2600..0x27BF ||
                    cp in 0x2B1B..0x2B1C || cp == 0x2B50 || cp == 0x2B55 ||
                    cp in 0x25AA..0x25FE || cp in 0x3297..0x3299 -> {
                    if (joined) joined = false else count++
                }
                cp == 0x23 || cp == 0x2A || cp in 0x30..0x39 -> {
                    var j = i + n
                    if (j < s.length && s.codePointAt(j) == 0xFE0F) j += 1
                    if (j < s.length && s.codePointAt(j) == 0x20E3) {
                        count++
                        i = j + 1
                        continue
                    }
                    return 0
                }
                Character.isWhitespace(cp) -> {}
                else -> return 0
            }
            i += n
        }
        return count
    }

    private fun parseDurationMs(text: String): Int = TimeFormat.parseSeconds(text) * 1000

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val msg = messages[position]
        val ctx = holder.itemView.context
        holder.current = msg
        applyWidthCaps(holder)

        holder.row.setBackgroundColor(
            if (isSelected(msg)) ctx.themeColor(R.attr.chatMsgSelected)
            else android.graphics.Color.TRANSPARENT
        )

        holder.flashFade?.let { holder.itemView.removeCallbacks(it) }
        holder.flashFade = null
        holder.itemView.setBackgroundColor(android.graphics.Color.TRANSPARENT)
        val flashAge = android.os.SystemClock.uptimeMillis() - flashArmedAt
        if (msg.id == flashMsgId && flashAge < FLASH_WINDOW_MS) {
            flashRow(holder, ctx)
        }

        val newDay = position == 0 || !TimeFormat.sameDay(messages[position - 1].timeSent, msg.timeSent)
        if (newDay) {
            holder.dateHeader.visibility = View.VISIBLE
            holder.dateHeader.text = TimeFormat.dateSeparator(ctx, msg.timeSent)
        } else {
            holder.dateHeader.visibility = View.GONE
        }

        val event = msg.msgType in EVENT_TYPES
        holder.eventLine.visibility = if (event) View.VISIBLE else View.GONE
        holder.bubble.visibility = if (event) View.GONE else View.VISIBLE
        if (event) {
            val actor = eventActor(
                ctx, msg.fromMe, isGroup, msg.senderId, msg.chatId, senderLabel(names, msg.senderId, msg.senderName),
            )
            holder.eventLine.text = eventLabel(ctx, msg.msgType, msg.text, actor)
            holder.reactionPill.visibility = View.GONE
            holder.sendFailedBadge.visibility = View.GONE
            bindGif(holder, msg)
            ImageLoader.clearAnimating(holder.image)
            return
        }

        val clock = TimeFormat.clock(msg.timeSent)
        val label = listOfNotNull(
            R.string.edited.takeIf { msg.edited }, R.string.deleted.takeIf { msg.deleted },
        ).joinToString(" · ") { ctx.getString(it) }
        val timeStr = if (label.isEmpty()) clock else ctx.getString(R.string.label_time, label, clock)
        val showForwarded = msg.forwarded && !msg.fromMe
        val sticker = msg.msgType == "sticker"
        val overlayTime = (msg.msgType == "image" || msg.msgType == "gif") && msg.text.isEmpty()
        val bareSticker = sticker && msg.text.isEmpty() &&
            msg.quotedId.isEmpty() && msg.quotedText.isEmpty() && !showForwarded &&
            !(isGroup && !msg.fromMe)
        holder.time.visibility = if (overlayTime) View.GONE else View.VISIBLE
        holder.imageTime.visibility = if (overlayTime) View.VISIBLE else View.GONE
        val timeView = if (overlayTime) holder.imageTime else holder.time
        timeView.text = if (msg.fromMe) {
            Ticks.timeWithTick(
                ctx, timeStr, msg.isRead, timeView.textSize, tickFirst = false,
                pending = msg.sendPending || msg.sendFailed,
            )
        } else {
            timeStr
        }
        holder.sendFailedBadge.visibility = if (msg.sendFailed) View.VISIBLE else View.GONE

        val params = holder.bubble.layoutParams as FrameLayout.LayoutParams
        val gravity: Int
        if (msg.fromMe) {
            holder.bubble.setBackgroundResource(R.drawable.bubble_out)
            gravity = Gravity.END
            holder.senderName.visibility = View.GONE
        } else {
            holder.bubble.setBackgroundResource(R.drawable.bubble_in)
            gravity = Gravity.START
            if (isGroup) {
                holder.senderName.visibility = View.VISIBLE
                holder.senderName.text = senderLabel(names, msg.senderId, msg.senderName)
            } else {
                holder.senderName.visibility = View.GONE
            }
        }
        if (holder.bubbleGravity != gravity) {
            holder.bubbleGravity = gravity
            params.gravity = gravity
            holder.bubble.layoutParams = params
        }

        holder.imageFrame.visibility = View.GONE
        holder.gifBadge.visibility = if (msg.msgType == "gif") View.VISIBLE else View.GONE
        bindGif(holder, msg)
        if (msg.msgType !in PICTURE_TYPES) ImageLoader.clearAnimating(holder.image)
        holder.audioTitle.visibility = View.GONE
        holder.audioRow.visibility = View.GONE
        holder.audioMeta.visibility = View.GONE
        holder.fileRow.visibility = View.GONE
        holder.contactActions.visibility = View.GONE
        holder.contactCard.visibility = View.GONE
        holder.pollBox.visibility = View.GONE
        holder.text.visibility = View.VISIBLE
        holder.text.textSize = 15f
        val density = ctx.resources.displayMetrics.density
        val padH: Int; val padV: Int
        if (msg.msgType in FRAMED_TYPES) {
            val slim = if (bareSticker) 0 else (4 * density).toInt()
            padH = slim; padV = slim
        } else {
            padH = (10 * density).toInt(); padV = (6 * density).toInt()
        }
        holder.bubble.setPadding(padH, padV, padH, padV)
        val capPad = if (msg.msgType in FRAMED_TYPES) (6 * density).toInt() else 0
        holder.text.setPadding(capPad, if (capPad > 0) (2 * density).toInt() else 0, capPad, 0)

        holder.forwardedLabel.visibility = if (showForwarded) View.VISIBLE else View.GONE

        if (msg.reactions.isEmpty()) {
            holder.reactionPill.visibility = View.GONE
        } else {
            holder.reactionPill.visibility = View.VISIBLE
            holder.reactionPill.text = reactionSummary(msg.reactions)
            val pillGravity = if (msg.fromMe) Gravity.END else Gravity.START
            if (holder.pillGravity != pillGravity) {
                holder.pillGravity = pillGravity
                val pillParams = holder.reactionPill.layoutParams as LinearLayout.LayoutParams
                pillParams.gravity = pillGravity
                holder.reactionPill.layoutParams = pillParams
            }
        }

        if (msg.quotedText.isNotEmpty() || msg.quotedId.isNotEmpty()) {
            holder.quotePreview.visibility = View.VISIBLE
            val stored = quoteNames[msg.quotedId]
            val text = msg.quotedText.ifEmpty { stored?.text.orEmpty() }
            val type = msg.quotedType.ifEmpty { stored?.msgType.orEmpty() }
            val body = Markup.render(
                previewLabel(ctx, type, resolveMentions(text, names), emoji = false)
                    .ifEmpty { ctx.getString(R.string.message_label) }
            )
            val name = stored?.name.orEmpty()
            holder.quotePreview.text = if (name.isEmpty()) body else {
                val sp = SpannableString(TextUtils.concat(name, "\n", body))
                sp.setSpan(ForegroundColorSpan(ctx.themeColor(R.attr.chatAccent)), 0, name.length,
                    Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                sp.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD),
                    0, name.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                sp
            }
        } else {
            holder.quotePreview.visibility = View.GONE
        }

        when (msg.msgType) {
            in FRAMED_TYPES -> {
                holder.imageFrame.visibility = View.VISIBLE
                val bottomMargin = if (overlayTime) 0 else (2 * density).toInt()
                if (holder.imageFrameBottomMargin != bottomMargin) {
                    holder.imageFrameBottomMargin = bottomMargin
                    val frameLp = holder.imageFrame.layoutParams as LinearLayout.LayoutParams
                    frameLp.bottomMargin = bottomMargin
                    holder.imageFrame.layoutParams = frameLp
                }
                if (bareSticker) holder.bubble.background = null
                ImageLoader.load(msg, holder.image)
                maybeAutoDownload(msg)
                applyImageState(holder, msg)
                if (msg.text.isEmpty()) holder.text.visibility = View.GONE
                else holder.text.text = highlighted(ctx, msg.text)
            }
            in PLAYABLE_TYPES -> {
                val voice = msg.msgType == "audio"
                holder.audioRow.visibility = View.VISIBLE
                holder.audioMeta.visibility = View.VISIBLE
                if (msg.fileName.isNotEmpty()) {
                    holder.audioTitle.visibility = View.VISIBLE
                    holder.audioTitle.text = searchHighlighted(ctx, msg.fileName)
                }
                if (msg.bodyText().isEmpty()) holder.text.visibility = View.GONE
                else holder.text.text = highlighted(ctx, msg.text)
                holder.audioUnplayedDot.visibility = if (voice && !msg.played) View.VISIBLE else View.GONE
                holder.audioRow.minimumWidth = holder.text.maxWidth
                holder.audioSeek.isEnabled = msg.filePath.isNotEmpty()
                if (voice) maybeAutoDownload(msg)
                applyWaveform(holder, msg)
                applyAudioState(holder, msg)
            }
            "document", in VIDEO_TYPES -> {
                holder.text.visibility = View.GONE
                holder.fileRow.visibility = View.VISIBLE
                if (msg.fileSize == 0L && msg.filePath.isEmpty()) onNeedFileSize(msg)
                val fallback =
                    if (msg.msgType == "document") R.string.document_label else R.string.video_label
                holder.fileName.text =
                    highlighted(ctx, msg.text.ifEmpty { ctx.getString(fallback) })
                applyFileState(holder, msg)
            }
            "location" -> {
                val label = msg.text.ifEmpty { ctx.getString(R.string.location_label) }
                holder.text.text = highlighted(ctx, "📍 $label")
            }
            "contact" -> {
                if (msg.text.isEmpty()) {
                    holder.text.text = previewLabel(ctx, msg.msgType, "", emoji = true)
                } else {
                    holder.text.visibility = View.GONE
                    holder.contactCard.visibility = View.VISIBLE
                    holder.contactBody.text = highlighted(ctx, msg.text)
                    holder.contactActions.visibility = View.VISIBLE
                }
            }
            "poll" -> {
                val poll = msg.pollData
                holder.text.text = highlighted(ctx, previewLabel(ctx, "poll", msg.text, emoji = true))
                if (poll != null) bindPoll(holder, msg, poll)
            }
            in LABEL_ONLY_TYPES -> holder.text.text =
                previewLabel(ctx, msg.msgType, msg.text, emoji = true)
            else -> {
                holder.text.text = highlighted(ctx, msg.text)
                val emojiCount =
                    if (msg.quotedId.isEmpty() && msg.quotedText.isEmpty()) emojiOnlyCount(msg.text)
                    else 0
                when (emojiCount) {
                    1 -> holder.text.textSize = 42f
                    2 -> holder.text.textSize = 34f
                    3 -> holder.text.textSize = 26f
                }
                if (emojiCount in 1..3) holder.bubble.background = null
            }
        }

        val linkable = holder.text.visibility == View.VISIBLE && mayContainUrl(holder.text.text)
        if (linkable) {
            android.text.util.Linkify.addLinks(holder.text, android.text.util.Linkify.WEB_URLS)
            val sp = holder.text.text as? Spannable
            if (sp != null) {
                for (u in sp.getSpans(0, sp.length, URLSpan::class.java)) {
                    val start = sp.getSpanStart(u)
                    if (start < 0) continue
                    val end = sp.getSpanEnd(u)
                    val stretched = LinkPreview.quotedUrlEnd(sp, start, end)
                    if (stretched == end) continue
                    for (inner in sp.getSpans(end, stretched, URLSpan::class.java)) {
                        if (sp.getSpanStart(inner) >= end) sp.removeSpan(inner)
                    }
                    sp.removeSpan(u)
                    sp.setSpan(
                        URLSpan(u.url + sp.subSequence(end, stretched)), start, stretched,
                        Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                }
                for (s in sp.getSpans(0, sp.length, HighlightSpan::class.java)) {
                    val start = sp.getSpanStart(s)
                    val end = sp.getSpanEnd(s)
                    sp.removeSpan(s)
                    sp.setSpan(s, start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
        }
        bindLinkPreview(holder, msg, linkable)
    }

    private fun bindPoll(holder: Holder, msg: MessageRow, poll: Poll) {
        val ctx = holder.itemView.context
        val box = holder.pollBox
        box.visibility = View.VISIBLE
        val density = ctx.resources.displayMetrics.density
        val width = holder.text.maxWidth - (8 * density).toInt()
        val mine = poll.chosenBy(Bridge.selfIdOf(msg.chatId))
        val tally = poll.tally()
        val top = tally.maxOrNull()?.coerceAtLeast(1) ?: 1
        val rows = poll.options.size + 1
        if (box.childCount != rows) {
            box.removeAllViews()
            repeat(rows - 1) { box.addView(pollRow(ctx, density)) }
            box.addView(TextView(ctx).apply {
                textSize = 12f
                setTextColor(ctx.getColor(R.color.text_secondary))
                setPadding(0, (4 * density).toInt(), 0, 0)
            })
        }
        for ((i, option) in poll.options.withIndex()) {
            val row = box.getChildAt(i) as LinearLayout
            val label = row.getChildAt(0) as TextView
            val bar = row.getChildAt(1) as android.widget.ProgressBar
            val picked = i in mine
            val mark = when {
                poll.multi -> if (picked) "☑" else "☐"
                else -> if (picked) "◉" else "○"
            }
            label.text = "$mark  ${option.replace('\n', ' ')}  ·  ${tally[i]}"
            label.maxWidth = width
            row.minimumWidth = width.coerceAtMost((220 * density).toInt())
            bar.max = top
            bar.progress = tally[i]
            row.isEnabled = !poll.closed
            row.setOnClickListener {
                val m = holder.current ?: return@setOnClickListener
                if (selectionMode) toggleSelection(m) else onPollPick(m, poll, i)
            }
            row.setOnLongClickListener {
                holder.current?.let { startSelection(it); onDragArm() }
                true
            }
        }
        val voters = poll.voters()
        val footer = box.getChildAt(rows - 1) as TextView
        val count = ctx.resources.getQuantityString(R.plurals.poll_votes, voters, voters)
        footer.text = if (poll.closed) ctx.getString(R.string.poll_closed_footer, count) else count
    }

    private fun pollRow(ctx: android.content.Context, density: Float): LinearLayout {
        val row = LinearLayout(ctx)
        row.orientation = LinearLayout.VERTICAL
        val pad = (4 * density).toInt()
        row.setPadding(0, pad, 0, pad)
        val label = TextView(ctx)
        label.textSize = 15f
        label.setTextColor(ctx.getColor(R.color.text_primary))
        row.addView(label)
        val bar = android.widget.ProgressBar(ctx, null, android.R.attr.progressBarStyleHorizontal)
        bar.progressTintList = android.content.res.ColorStateList.valueOf(ctx.themeColor(R.attr.chatAccent))
        row.addView(bar, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, (4 * density).toInt()
        ).apply { topMargin = (3 * density).toInt() })
        return row
    }

    private fun bindLinkPreview(holder: Holder, msg: MessageRow, linkable: Boolean) {
        fun hide() {
            holder.linkPreview.visibility = View.GONE
            holder.linkPreview.tag = null
        }
        val url = if (linkable && msg.msgType.isEmpty()) urlOf(msg) else null
        if (url == null) {
            hide()
            return
        }
        val row = LinkPreview.cached(url)
        if (row == null) {
            hide()
            previewWaiters.getOrPut(url) { HashSet() }.add(msg.id)
            onNeedLinkPreview(url)
            return
        }
        previewWaiters[url]?.let {
            it.remove(msg.id)
            if (it.isEmpty()) previewWaiters.remove(url)
        }
        if (!row.hasPreview) {
            hide()
            return
        }
        holder.linkPreview.visibility = View.VISIBLE
        holder.linkPreview.tag = url
        bindPreviewLine(holder.linkSite, row.site)
        bindPreviewLine(holder.linkTitle, row.title)
        bindPreviewLine(holder.linkDescription, row.description)
        if (row.imagePath.isEmpty()) {
            holder.linkImage.visibility = View.GONE
            holder.linkImage.setImageDrawable(null)
        } else {
            holder.linkImage.visibility = View.VISIBLE
            LinkPreview.loadImage(row.imagePath, holder.linkImage, holder.linkTitle.maxWidth)
        }
    }

    private fun bindPreviewLine(view: TextView, text: String) {
        view.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
        if (text.isNotEmpty()) view.text = text
    }

    private val urlCache = LruCache<String, String>(512)

    private fun urlOf(msg: MessageRow): String? {
        urlCache.get(msg.text)?.let { return it.ifEmpty { null } }
        val found = LinkPreview.firstUrl(msg.text)
        urlCache.put(msg.text, found.orEmpty())
        return found
    }

    private val previewWaiters = HashMap<String, MutableSet<String>>()

    fun onLinkPreviewReady(url: String) {
        val waiting = previewWaiters.remove(url) ?: return
        for (id in waiting) {
            val i = indexOfMessage(id)
            if (i >= 0) notifyItemChanged(i)
        }
    }

    private fun mayContainUrl(text: CharSequence?): Boolean {
        if (text == null) return false
        for (i in text.indices) if (text[i] == '.') return true
        return false
    }
}

internal class HighlightSpan : ForegroundColorSpan(0xFFFFFFFF.toInt())

internal class LinkPressMovement : android.text.method.LinkMovementMethod() {
    var pressedLink: android.text.style.URLSpan? = null
        private set
    var consumeUp = false
    var openedLink = false
    var selectionActive: () -> Boolean = { false }
    var interceptLink: (String) -> Boolean = { false }

    private fun linkAt(
        widget: TextView, buffer: Spannable, event: android.view.MotionEvent,
    ): android.text.style.URLSpan? {
        val layout = widget.layout ?: return null
        val y = event.y.toInt() - widget.totalPaddingTop + widget.scrollY
        if (y < 0 || y >= layout.height) return null
        val line = layout.getLineForVertical(y)
        val x = (event.x.toInt() - widget.totalPaddingLeft + widget.scrollX).toFloat()
        if (x < layout.getLineLeft(line) || x > layout.getLineRight(line)) return null
        val off = layout.getOffsetForHorizontal(line, x)
        return buffer.getSpans(off, off, android.text.style.URLSpan::class.java).firstOrNull()
    }

    override fun onTouchEvent(
        widget: TextView, buffer: Spannable, event: android.view.MotionEvent,
    ): Boolean {
        if (selectionActive()) {
            pressedLink = null
            consumeUp = false
            openedLink = false
            return false
        }
        when (event.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> {
                pressedLink = linkAt(widget, buffer, event)
                consumeUp = false
                openedLink = false
            }
            android.view.MotionEvent.ACTION_UP -> {
                val eat = consumeUp
                consumeUp = false
                val link = pressedLink
                pressedLink = null
                if (eat) return true
                if (link != null && linkAt(widget, buffer, event) === link) {
                    openedLink = true
                    if (!interceptLink(link.url)) link.onClick(widget)
                    return true
                }
            }
            android.view.MotionEvent.ACTION_CANCEL -> {
                pressedLink = null
                consumeUp = false
                openedLink = false
            }
        }
        return false
    }
}

object ImageLoader {
    private val cache = newBitmapCache(12)
    private val animCache = object : LruCache<String, AnimatedImageDrawable>(8) {
        override fun entryRemoved(
            evicted: Boolean, key: String, oldValue: AnimatedImageDrawable,
            newValue: AnimatedImageDrawable?,
        ) {
            if (oldValue.callback == null) oldValue.stop()
        }
    }
    private val executor = Executors.newFixedThreadPool(2)
    private val main = Handler(Looper.getMainLooper())

    private data class Tag(val path: String, val key: String)

    private val waiting = PendingViews<Boolean>()

    private fun stillOn(view: ImageView, path: String) = (view.tag as? Tag)?.path == path

    private fun rowKey(msg: MessageRow) =
        if (msg.rowId != 0L) msg.rowId.toString() else msg.id

    private fun deliverBitmap(path: String, bitmap: Bitmap) {
        for (w in waiting.take(path)) {
            val view = w.view.get() ?: continue
            if (!stillOn(view, path)) continue
            clearAnimating(view)
            applyBounds(view, bitmap.width, bitmap.height, w.payload)
            view.setImageBitmap(bitmap)
        }
    }

    private fun deliverAnimated(path: String, drawable: AnimatedImageDrawable, targetPx: Int) {
        var served = false
        var claimed = false
        for (w in waiting.take(path)) {
            val view = w.view.get() ?: continue
            if (!stillOn(view, path)) continue
            if (served) {
                if (waiting.await(path, view, w.payload)) claimed = true
                continue
            }
            served = true
            clearAnimating(view)
            applyBounds(view, drawable.intrinsicWidth, drawable.intrinsicHeight, w.payload)
            view.setImageDrawable(drawable)
            drawable.start()
            animCache.put(path, drawable)
        }
        if (claimed) dispatchDecode(path, targetPx)
    }

    fun load(msg: MessageRow, imageView: ImageView) {
        val sticker = msg.msgType == "sticker"
        // Falls back to the inline preview the sender shipped with the message.
        val path = msg.filePath.ifEmpty {
            Thumbs.path(imageView.context, msg.chatId, msg.id)
        }
        val prev = imageView.tag as? Tag
        imageView.tag = Tag(path, rowKey(msg))
        if (sticker && path.endsWith(".tgs")) {
            if (prev?.path != path || imageView.drawable !is com.airbnb.lottie.LottieDrawable) loadLottie(path, imageView)
            return
        }
        if (path.isEmpty()) {
            clearAnimating(imageView)
            applyBounds(imageView, 0, 0, sticker)
            imageView.setImageResource(R.drawable.image_placeholder)
            return
        }
        if (prev?.path == path) {
            (imageView.drawable as? AnimatedImageDrawable)?.let { anim ->
                if (!anim.isRunning) anim.start()
                return
            }
        }

        val cached = cache.get(path)
        if (cached != null) {
            clearAnimating(imageView)
            applyBounds(imageView, cached.width, cached.height, sticker)
            imageView.setImageBitmap(cached)
            return
        }
        val reuse = animCache.get(path)
        if (reuse != null && reuse.callback == null) {
            clearAnimating(imageView)
            applyBounds(imageView, reuse.intrinsicWidth, reuse.intrinsicHeight, sticker)
            imageView.setImageDrawable(reuse)
            reuse.start()
            return
        }
        if (prev?.key != rowKey(msg) || imageView.drawable == null) {
            clearAnimating(imageView)
            applyBounds(imageView, 0, 0, sticker)
            imageView.setImageResource(R.drawable.image_placeholder)
        }
        val targetPx = if (sticker) 512 else imageView.maxWidth.coerceAtLeast(512)
        val video = msg.msgType == "gif" && msg.filePath.isNotEmpty()
        if (waiting.await(path, imageView, sticker)) dispatchDecode(path, targetPx, video)
    }

    private fun videoFrame(path: String, maxDim: Int): Bitmap? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(path)
            val w = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val h = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            if (w > maxDim || h > maxDim) {
                val scale = maxDim.toFloat() / maxOf(w, h)
                retriever.getScaledFrameAtTime(
                    0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    (w * scale).toInt().coerceAtLeast(1), (h * scale).toInt().coerceAtLeast(1),
                )
            } else {
                retriever.getFrameAtTime(0)
            }
        } catch (e: Exception) {
            android.util.Log.w("ImageLoader", "video frame failed for $path", e)
            null
        } finally {
            retriever.release()
        }
    }

    private fun dispatchDecode(path: String, targetPx: Int, video: Boolean = false) {
        executor.execute {
            var delivering = false
            val queued = waiting.peek(path)
            try {
                if (queued.isEmpty()) return@execute
                val ready = cache.get(path)
                if (ready != null) {
                    delivering = true
                    main.post { deliverBitmap(path, ready) }
                    return@execute
                }
                if (video && !GifVideo.isGif(path)) {
                    val frame = videoFrame(path, targetPx) ?: return@execute
                    cache.put(path, frame)
                    delivering = true
                    main.post { deliverBitmap(path, frame) }
                    return@execute
                }
                val drawable = try {
                    ImageDecoder.decodeDrawable(ImageDecoder.createSource(File(path))) { decoder, info, _ ->
                        val sample = sampleSize(info.size.width, info.size.height, targetPx)
                        if (sample > 1) decoder.setTargetSampleSize(sample)
                        if (!info.isAnimated) decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    }
                } catch (e: Throwable) {
                    android.util.Log.w("ImageLoader", "decode failed for $path", e)
                    return@execute
                }
                if (drawable is BitmapDrawable) {
                    cache.put(path, drawable.bitmap)
                    delivering = true
                    main.post { deliverBitmap(path, drawable.bitmap) }
                } else if (drawable is AnimatedImageDrawable) {
                    delivering = true
                    main.post { deliverAnimated(path, drawable, targetPx) }
                }
            } finally {
                if (!delivering && waiting.settle(path, queued).isNotEmpty()) {
                    dispatchDecode(path, targetPx, video)
                }
            }
        }
    }

    private fun applyBounds(imageView: ImageView, w: Int, h: Int, sticker: Boolean) {
        val lp = imageView.layoutParams ?: return
        var tw = ViewGroup.LayoutParams.WRAP_CONTENT
        var th = ViewGroup.LayoutParams.WRAP_CONTENT
        if (!sticker && w > 0 && h > 0) {
            tw = imageView.maxWidth
            th = tw * h / w
            if (th > imageView.maxHeight) {
                th = imageView.maxHeight
                tw = th * w / h
            }
            val density = imageView.resources.displayMetrics.density
            tw = tw.coerceAtLeast((120 * density).toInt())
            th = th.coerceAtLeast((72 * density).toInt())
        }
        if (lp.width != tw || lp.height != th) {
            lp.width = tw
            lp.height = th
            imageView.layoutParams = lp
        }
    }

    fun clearAnimating(imageView: ImageView) {
        val d = imageView.drawable
        if (d is AnimatedImageDrawable || d is com.airbnb.lottie.LottieDrawable) {
            (d as android.graphics.drawable.Animatable).stop()
            imageView.setImageDrawable(null)
        }
    }

    private val lottieCache = LruCache<String, com.airbnb.lottie.LottieComposition>(8)

    private fun loadLottie(path: String, imageView: ImageView) {
        val px = AvatarLoader.dp(imageView, 160)
        val show = { comp: com.airbnb.lottie.LottieComposition ->
            clearAnimating(imageView)
            applyBounds(imageView, px, px, true)
            val d = com.airbnb.lottie.LottieDrawable()
            d.composition = comp
            d.repeatCount = com.airbnb.lottie.LottieDrawable.INFINITE
            imageView.setImageDrawable(d)
            d.playAnimation()
        }
        lottieCache.get(path)?.let { show(it); return }
        clearAnimating(imageView)
        applyBounds(imageView, 0, 0, true)
        imageView.setImageResource(R.drawable.image_placeholder)
        val stream = runCatching { java.util.zip.GZIPInputStream(File(path).inputStream()) }.getOrNull() ?: return
        com.airbnb.lottie.LottieCompositionFactory.fromJsonInputStream(stream, path).addListener { comp ->
            lottieCache.put(path, comp)
            if (stillOn(imageView, path)) show(comp)
        }
    }

    private fun sampleSize(w: Int, h: Int, maxDim: Int): Int {
        var sample = 1
        while (w / (sample * 2) >= maxDim || h / (sample * 2) >= maxDim) sample *= 2
        return sample
    }

    fun decodeAsync(path: String, maxDim: Int, onDone: (Bitmap?) -> Unit) {
        executor.execute {
            val bitmap = decodeSampled(path, maxDim)
            main.post { onDone(bitmap) }
        }
    }

    fun decodeSampled(path: String, maxDim: Int): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight, maxDim)
            }
            BitmapFactory.decodeFile(path, opts)
        } catch (e: Throwable) {
            android.util.Log.w("ImageLoader", "decodeSampled failed for $path", e)
            null
        }
    }
}

class GifTextureView(context: android.content.Context, attrs: android.util.AttributeSet?) :
    TextureView(context, attrs) {
    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val image = (parent as? View)?.findViewById<View>(R.id.messageImage)
        if (image == null) super.onMeasure(widthSpec, heightSpec)
        else setMeasuredDimension(image.measuredWidth, image.measuredHeight)
    }
}

class GifSlot(private val view: TextureView) : TextureView.SurfaceTextureListener {
    private var path = ""
    private var player: MediaPlayer? = null
    private var surface: Surface? = null
    private var videoW = 0
    private var videoH = 0

    init {
        view.surfaceTextureListener = this
    }

    fun play(newPath: String) {
        if (newPath == path) return
        release()
        path = newPath
        if (path.isNotEmpty()) view.surfaceTexture?.let { start(it) }
    }

    private fun start(texture: android.graphics.SurfaceTexture) {
        val s = Surface(texture)
        val mp = MediaPlayer()
        surface = s
        player = mp
        try {
            mp.setSurface(s)
            mp.setDataSource(path)
            mp.isLooping = true
            mp.setVolume(0f, 0f)
            mp.setOnPreparedListener { it.start() }
            mp.setOnVideoSizeChangedListener { _, w, h ->
                videoW = w
                videoH = h
                fitVideo()
            }
            mp.setOnInfoListener { _, what, _ ->
                if (what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) view.alpha = 1f
                false
            }
            mp.setOnErrorListener { _, _, _ ->
                release()
                true
            }
            mp.prepareAsync()
        } catch (e: Exception) {
            android.util.Log.w("GifSlot", "play failed for $path", e)
            release()
        }
    }

    private fun fitVideo() {
        val vw = view.width.toFloat()
        val vh = view.height.toFloat()
        if (videoW <= 0 || videoH <= 0 || vw <= 0f || vh <= 0f) return
        val scale = minOf(vw / videoW, vh / videoH)
        val m = android.graphics.Matrix()
        m.setScale(videoW * scale / vw, videoH * scale / vh, vw / 2, vh / 2)
        view.setTransform(m)
    }

    private fun release() {
        view.alpha = 0f
        player?.release()
        player = null
        surface?.release()
        surface = null
    }

    override fun onSurfaceTextureAvailable(texture: android.graphics.SurfaceTexture, w: Int, h: Int) {
        if (path.isNotEmpty() && player == null) start(texture)
    }

    override fun onSurfaceTextureDestroyed(texture: android.graphics.SurfaceTexture): Boolean {
        release()
        return true
    }

    override fun onSurfaceTextureSizeChanged(texture: android.graphics.SurfaceTexture, w: Int, h: Int) {
        fitVideo()
    }

    override fun onSurfaceTextureUpdated(texture: android.graphics.SurfaceTexture) {}
}

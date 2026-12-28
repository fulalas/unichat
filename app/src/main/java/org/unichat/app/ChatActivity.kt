package org.unichat.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaRecorder
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.provider.ContactsContract
import android.widget.EditText
import android.widget.ImageButton
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.io.File

private class PendingRecording(
    val file: File, val duration: Int, val amps: List<Int>, val viewOnce: Boolean,
)

class ChatActivity : BaseActivity(), Bridge.UiListener {

    companion object {
        private const val MAX_SCROLL_STATES = 50
        private const val SEARCH_LOAD_LIMIT = 5000
        private const val SEARCH_REFRESH_MS = 300L
        private const val DEEP_TICK_MS = 8_000L
        private const val DEEP_IDLE_ROUNDS = 3
        private const val LOCAL_PAGE = 500
        private const val RECORD_WAKE_LOCK_MS = 30 * 60 * 1000L
        private const val QUOTE_CHARS = 300
        private const val STATE_PICK_VIEW_ONCE = "pickViewOnce"
        private const val MENTION_ROWS = 5
        private const val MENU_BOLD = 1001
        private const val MENU_ITALIC = 1002
        private const val MENU_STRIKE = 1003
        private const val MENU_MONO = 1004
        private const val M_FORWARD = 1
        private const val M_COPY = 2
        private const val M_DELETE = 3
        private const val MAX_SEEK_PAGES = 20
        private val SEEK_TIMEOUT_MS = MAX_SEEK_PAGES * Bridge.HISTORY_TIMEOUT_MS + 30_000L
        private const val SEEK_CONTEXT_ROWS = 20
        private const val HOLD_MAX_MS = 5000L
        private const val SETTLE_QUIET_MS = 400L
        private const val WINDOW_ALBUM_SPAN = 60
        private const val FOCUS_RECHECK_MS = 400L
        private const val PREVIEW_PROBE_DELAY_MS = 700L
        private val scrollStates =
            object : LinkedHashMap<String, android.os.Parcelable?>(16, 0.75f, true) {
                override fun removeEldestEntry(eldest: Map.Entry<String, android.os.Parcelable?>) =
                    size > MAX_SCROLL_STATES
            }

        private val pendingRecordings = HashMap<String, PendingRecording>()
    }

    private lateinit var chatId: String

    private val serverSearch get() = Accounts.ofChat(chatId).serverSearch
    private lateinit var messageList: RecyclerView
    private lateinit var composer: android.view.View
    private lateinit var lm: LinearLayoutManager
    private lateinit var scrollFab: android.view.View
    private lateinit var fabDot: android.view.View
    private lateinit var floatingDate: android.widget.TextView
    private lateinit var input: EditText
    private lateinit var mentionList: android.view.ViewGroup
    private lateinit var attachButton: ImageButton
    private lateinit var actionButton: ImageButton
    private lateinit var recordTimer: android.widget.TextView
    private lateinit var adapter: MessageAdapter
    private var dragSelect: DragSelectTouchListener? = null

    private val pickStickerImage = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri != null) io.execute {
            val ok = Stickers.import(this, uri)
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                if (ok) showStickerPicker()
                else Toast.makeText(this, R.string.sticker_import_failed, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private val pickFile = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.GetMultipleContents()
    ) { uris ->
        if (uris.isEmpty()) pickViewOnce = false else onFilesPicked(uris)
    }
    private val pickContact = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
    ) { result -> result.data?.data?.let { onContactPicked(it) } }
    private val createExportFile = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.CreateDocument("text/plain")
    ) { uri -> uri?.let { writeChatExport(it) } }
    private lateinit var contextBar: android.view.View
    private lateinit var contextText: android.widget.TextView
    private var restoredScroll = false
    private var hasNewBelow = false
    private val quoteJumpReturns = ArrayDeque<String>()
    @Volatile private var loadLimit = LOCAL_PAGE
    private var loadingMoreLocal = false

    private var seekQuotedId: String? = null
    private var seekOrigin: MessageRow? = null
    private var pendingJumpId: String? = null
    private var seekCenter = false
    private var seekFetching = false
    private val seekTimeout = Runnable { if (seekQuotedId != null) failSeek() }

    private var replyTarget: MessageRow? = null
        set(value) {
            field = value
            Prefs.setReplyTo(this, chatId, value?.id.orEmpty())
        }
    private var editTarget: MessageRow? = null
    private var previewProbe: Runnable? = null

    private lateinit var searchBar: android.view.View
    private lateinit var searchInput: EditText
    private lateinit var searchCount: android.widget.TextView
    private lateinit var searchCoverageRow: android.view.View
    private lateinit var searchCoverage: android.widget.TextView
    private lateinit var searchDeeper: android.widget.Button
    private var searchMatches: List<Int> = emptyList()
    private var currentMatch = -1
    private var searchActive = false
    private var serverHits: List<String> = emptyList()
    private var serverTotal = 0
    private var serverNextFrom = 0L
    private var currentHit = -1
    private var searchSeq = 0
    private var windowSeq = 0
    private var hitsLoading = false
    private var hitWindowLoading = false
    private var deepening = false
    private var idleRounds = 0
    private var searchLimit = SEARCH_LOAD_LIMIT
    private var deepOldest = 0L
    private val searchExec = java.util.concurrent.Executors.newSingleThreadExecutor()
    private var windowMode = false
    private var windowLoading = false
    private var windowTopDone = false
    private var windowBottomDone = false
    private val windowFetching = HashSet<String>()
    private val windowFailed = HashSet<String>()
    private val windowMedia = java.util.concurrent.Executors.newFixedThreadPool(2)
    private lateinit var toolbarTitle: android.widget.TextView
    private lateinit var toolbarSubtitle: android.widget.TextView
    private var chatDisplayName: String = ""
    private val io = Io.executor
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private val isGroup get() = isGroupId(chatId)

    private var recorder: MediaRecorder? = null
    private var recordFile: File? = null
    private var recordStart: Long = 0

    private var recordWakeLock: PowerManager.WakeLock? = null

    private var pendingAudio: File? = null
    private var pendingDuration: Int = 0
    private var recordViewOnce = false
    private var askedRecordViewOnce = false
    private var pickViewOnce = false

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_PICK_VIEW_ONCE, pickViewOnce)
    }

    private val recordTicker = object : Runnable {
        override fun run() {
            if (recorder == null) return
            val secs = ((SystemClock.elapsedRealtime() - recordStart) / 1000).toInt()
            recordTimer.text = recordPrefix() + "●  " + TimeFormat.mmss(secs)
            main.postDelayed(this, 500)
        }
    }

    private val recordAmps = ArrayList<Int>()
    private val ampTicker = object : Runnable {
        override fun run() {
            val r = recorder ?: return
            recordAmps.add(try { r.maxAmplitude } catch (e: Exception) { 0 })
            main.postDelayed(this, 100)
        }
    }

    private val audioListener: () -> Unit = {
        volumeControlStream = AudioPlayer.volumeStream
        adapter.refreshAudioRows(messageList)
    }

    private val openImage = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val target = result.data?.getStringExtra("jumpTo") ?: return@registerForActivityResult
        pendingJumpId = target
        if (searchActive) consumePendingJump()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        chatId = intent.getStringExtra("chatId") ?: run { finish(); return }
        pendingJumpId = intent.getStringExtra("jumpTo")
        intent.removeExtra("jumpTo")
        onBack {
            when {
                !::adapter.isInitialized -> return@onBack false
                adapter.selectionMode -> adapter.clearSelection()
                searchBar.visibility == android.view.View.VISIBLE -> closeSearch()
                else -> return@onBack false
            }
            true
        }
        pickViewOnce = savedInstanceState?.getBoolean(STATE_PICK_VIEW_ONCE) == true
        applyProtocolTheme(Accounts.ofChat(chatId))
        setContentView(R.layout.activity_chat)

        if (!Bridge.init(this)) { finish(); return }

        val toolbarView = layoutInflater.inflate(R.layout.chat_toolbar, null)
        toolbarTitle = toolbarView.findViewById(R.id.toolbarTitle)
        toolbarSubtitle = toolbarView.findViewById(R.id.toolbarSubtitle)
        val toolbarAvatar = toolbarView.findViewById<android.widget.ImageView>(R.id.toolbarAvatar)
        toolbarView.findViewById<ImageButton>(R.id.toolbarSearch).setOnClickListener { openSearch() }
        toolbarView.findViewById<ImageButton>(R.id.toolbarCall).apply {
            visibility = if (Calls.canCall(chatId)) android.view.View.VISIBLE else android.view.View.GONE
            setOnClickListener { startCall() }
        }
        toolbarView.findViewById<ImageButton>(R.id.toolbarMenu).setOnClickListener { showChatMenu(it) }
        supportActionBar?.apply {
            setDisplayHomeAsUpEnabled(true)
            setDisplayShowTitleEnabled(false)
            setDisplayShowCustomEnabled(true)
            setCustomView(
                toolbarView,
                androidx.appcompat.app.ActionBar.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
        }
        val extraName = intent.getStringExtra("chatName")
        chatDisplayName = extraName ?: chatId
        toolbarTitle.text = chatDisplayName
        toolbarAvatar.setOnClickListener { Bridge.openAvatar(this, chatId) }
        val openInfo = android.view.View.OnClickListener { openContactInfo() }
        toolbarTitle.setOnClickListener(openInfo)
        toolbarSubtitle.setOnClickListener(openInfo)
        io.execute {
            val name = displayNameWithProto(this, chatId)
            runOnUiThread {
                chatDisplayName = name
                toolbarTitle.text = name
                AvatarLoader.load(chatId, name, toolbarAvatar, AvatarLoader.dp(toolbarAvatar, 38))
            }
        }

        messageList = findViewById(R.id.messageList)
        input = findViewById(R.id.messageInput)
        composer = findViewById(R.id.composer)
        updateComposer()
        attachButton = findViewById(R.id.attachButton)
        actionButton = findViewById(R.id.actionButton)
        recordTimer = findViewById(R.id.recordTimer)
        contextBar = findViewById(R.id.contextBar)
        contextText = findViewById(R.id.contextText)
        scrollFab = findViewById(R.id.scrollFab)
        fabDot = findViewById(R.id.fabDot)
        floatingDate = findViewById(R.id.floatingDate)
        searchBar = findViewById(R.id.searchBar)
        searchInput = findViewById(R.id.searchInput)
        searchCount = findViewById(R.id.searchCount)
        findViewById<ImageButton>(R.id.contextCancel)
            .setOnClickListener { cancelComposeContext() }
        searchCoverageRow = findViewById(R.id.searchCoverageRow)
        searchCoverage = findViewById(R.id.searchCoverage)
        searchDeeper = findViewById(R.id.searchDeeper)
        searchDeeper.setOnClickListener { toggleDeepSearch() }
        findViewById<ImageButton>(R.id.searchClose).setOnClickListener { closeSearch() }
        findViewById<ImageButton>(R.id.searchUp).setOnClickListener { stepMatch(-1) }
        findViewById<ImageButton>(R.id.searchDown).setOnClickListener { stepMatch(1) }
        searchInput.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                main.removeCallbacks(searchDebounce)
                main.postDelayed(searchDebounce, 200)
            }
        })

        adapter = MessageAdapter(
            isGroup = isGroup,
            onNeedDownload = { msg, userInitiated ->
                if (windowMode) fetchWindowMedia(msg)
                else Bridge.downloadFile(msg, userInitiated)
            },
            onImageClick = { msg -> openImageViewer(msg) },
            onDocumentClick = { msg -> openDocument(msg) },
            onVideoOpen = { msg -> openDocument(msg) },
            onLocationClick = { msg -> openLocation(msg) },
            onContactClick = { msg -> addContact(msg) },
            onContactMessage = { msg -> messageContact(msg) },
            onMessageActions = { msg -> showMessageActions(msg) },
            onCallLogClick = { msg -> if (Calls.canCall(chatId)) startCall() else showMessageActions(msg) },
            onReactionsClick = { msg -> showReactionList(msg) },
            onQuoteClick = { msg -> onQuoteTapped(msg) },
            onRetrySend = { msg -> retrySend(msg) },
            onFailedTap = { msg -> showFailedActions(msg) },
            onNeedLinkPreview = { url -> requestLinkPreview(url) },
            onNeedFileSize = { msg -> Bridge.requestFileSize(msg) },
            onLinkPreviewClick = { url -> openLink(url) },
            onSelectionChanged = { onSelectionChanged() },
            onDragArm = { dragSelect?.arm() },
            onPollPick = { msg, poll, index -> pickPollOption(msg, poll, index) },
            onSenderClick = { msg -> openSenderInfo(msg) },
            onLinkTap = { url -> offerJoinGroup(url) },
        )
        lm = LinearLayoutManager(this)
        lm.stackFromEnd = true
        messageList.layoutManager = lm
        messageList.adapter = adapter
        dragSelect = DragSelectTouchListener(adapter, onDragFinished = { onDragSelectFinished() })
            .also { messageList.addOnItemTouchListener(it) }
        messageList.setItemViewCacheSize(24)
        messageList.itemAnimator = null

        scrollFab.setOnClickListener {
            cancelHold()
            val lastVisible = lm.findLastVisibleItemPosition()
            var returnId: String? = null
            while (quoteJumpReturns.isNotEmpty()) {
                val id = quoteJumpReturns.removeLast()
                if (adapter.indexOfMessage(id) > lastVisible) { returnId = id; break }
            }
            if (returnId != null) {
                scrollToMessage(returnId, toastIfMissing = false)
            } else {
                hasNewBelow = false
                messageList.scrollToPosition(adapter.itemCount - 1)
                messageList.post { saveScrollAnchor(isAtBottom()) }
            }
            updateScrollFab()
        }
        messageList.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                if (!messageList.canScrollVertically(1)) {
                    hasNewBelow = false
                    quoteJumpReturns.clear()
                }
                updateScrollFab()
                showFloatingDate()
                maybeLoadOlder()
                if (windowMode && nearWindowBottom()) extendWindow(older = false)
            }
            override fun onScrollStateChanged(rv: RecyclerView, newState: Int) {
                if (newState == RecyclerView.SCROLL_STATE_DRAGGING) cancelHold()
                if (newState == RecyclerView.SCROLL_STATE_IDLE) reportVisible()
                if (newState == RecyclerView.SCROLL_STATE_IDLE && restoredScroll &&
                    !searchActive && !windowMode
                ) {
                    saveScrollAnchor(isAtBottom())
                }
            }
        })

        attachButton.setOnClickListener {
            if (recorder != null || pendingAudio != null) finishRecording(send = false) else showAttachMenu()
        }
        attachButton.setOnLongClickListener {
            if (recorder != null || pendingAudio != null) false
            else askViewOnce(R.string.send_file, R.string.send_view_once, "image") {
                pickFileFor(viewOnce = it)
            }
        }
        actionButton.setOnClickListener {
            when {
                recorder != null || pendingAudio != null -> finishRecording(send = true)
                input.text.isNotBlank() -> sendCurrentText()
                else -> startRecording()
            }
        }
        actionButton.setOnLongClickListener {
            if (recorder != null || pendingAudio != null || input.text.isNotBlank()) false
            else askViewOnce(R.string.record_voice, R.string.record_view_once, "audio") {
                startRecording(viewOnce = it)
            }
        }
        mentionList = findViewById(R.id.mentionList)
        input.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                updateActionButton()
                updateMentions()
                prefetchLinkPreview(s?.toString().orEmpty())
            }
        })
        input.customSelectionActionModeCallback = formatMenu
        val draft = Prefs.draft(this, chatId)
        if (draft.isNotEmpty()) {
            input.setText(draft)
            input.setSelection(input.text.length)
            if (draft.contains('@')) loadMembers()
        }
        restoreReply()
        updateActionButton()

        Bridge.requestInitialHistory(chatId)
    }

    override fun onStart() {
        super.onStart()
        Bridge.addListener(this)
        Bridge.openChat(chatId, owner = this)
        reportedVisible = emptyList()
        AudioPlayer.addListener(audioListener)
        restoredScroll = false
        restorePendingRecording()
        if (!isGroup) main.post(presenceTicker)
        updateSubtitle()
        if (searchActive) Bridge.markChatRead(chatId) else reload(markRead = true)
        adapter.refreshAudioRows(messageList)
        adapter.setGifsActive(messageList, true)
    }

    override fun onDestroy() {
        super.onDestroy()
        previewProbe?.let { main.removeCallbacks(it) }
        searchExec.shutdownNow()
        windowMedia.shutdownNow()
    }

    override fun onPause() {
        super.onPause()
        captureRecordingAsPending()
    }

    override fun onStop() {
        super.onStop()
        Bridge.removeListener(this)
        Bridge.closeChat(chatId, owner = this)
        stopDeepening()
        val atBottomNow = isAtBottom()
        scrollStates[chatId] = if (atBottomNow) null else lm.onSaveInstanceState()
        saveScrollAnchor(atBottomNow)
        saveDraft()
        AudioPlayer.removeListener(audioListener)
        captureRecordingAsPending()
        releaseRecordWakeLock()
        adapter.setGifsActive(messageList, false)
        main.removeCallbacks(searchDebounce)
        main.removeCallbacks(searchRefresh)
        main.removeCallbacks(presenceTicker)
        releaseLocationRequests()
        if (seekQuotedId != null) clearSeek()
        dragSelect?.stopDrag()
        cancelHold()
    }

    private fun isAtBottom(): Boolean =
        !messageList.canScrollVertically(1) ||
            lm.findLastVisibleItemPosition() >= adapter.itemCount - 1

    @Volatile private var cachedContactNames: Map<String, String>? = null

    override fun onContactsChanged() {
        cachedContactNames = null
        updateComposer()
    }

    private fun updateComposer() {
        composer.visibility =
            if (Bridge.canPost(chatId)) android.view.View.VISIBLE else android.view.View.GONE
    }

    private fun contactNames(): Map<String, String> =
        cachedContactNames ?: Bridge.db.contactNames().also { cachedContactNames = it }

    private fun quoteNamesFor(
        messages: List<MessageRow>,
        names: Map<String, String>,
    ): Map<String, MessageAdapter.QuotedPreview> {
        val labels = HashMap<String, MessageAdapter.QuotedPreview>()
        for (m in messages) {
            val qid = m.quotedId
            if (qid.isEmpty() || labels.containsKey(qid)) continue
            val quoted = Bridge.db.quotedMessage(m.chatId, qid)
            val label = quoted?.sender?.let { s ->
                if (s.fromMe) getString(R.string.you)
                else senderLabel(names, s.senderId, s.senderName)
            } ?: ""
            labels[qid] = MessageAdapter.QuotedPreview(
                label, quoteSnippet(quoted?.text.orEmpty()), quoted?.msgType.orEmpty()
            )
        }
        return labels
    }

    private fun quoteSnippet(text: String): String {
        if (text.length <= QUOTE_CHARS) return text
        val end = if (Character.isHighSurrogate(text[QUOTE_CHARS - 1])) QUOTE_CHARS - 1
        else QUOTE_CHARS
        return text.substring(0, end)
    }

    private fun showFailedActions(msg: MessageRow) = showActionDialog(
        listOf(
            getString(R.string.resend) to { retrySend(msg) },
            getString(R.string.delete) to { confirmDelete(listOf(msg), everyone = false) },
        ),
        cancellable = true,
    )

    private fun retrySend(msg: MessageRow) = io.execute {
        if (Bridge.retrySend(msg)) return@execute
        runOnUiThread {
            Toast.makeText(this, R.string.resend_not_possible, Toast.LENGTH_SHORT).show()
        }
    }

    private fun reload(markRead: Boolean = false) {
        windowMode = false
        io.execute {
            if (!restoredScroll) widenForSavedAnchor()
            val messages = Bridge.db.messages(chatId, loadLimit)
            val names = contactNames()
            val quoteNames = quoteNamesFor(messages, names)
            val unreadJump = if (markRead) {
                Bridge.db.firstUnread(chatId)?.id?.takeIf { id ->
                    messages.indexOfFirst { it.id == id } in 0 until messages.size - 3
                }
            } else {
                null
            }
            val hasStored = storedScroll?.first?.let { id -> messages.any { it.id == id } } == true
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (unreadJump != null && !restoredScroll && pendingJumpId == null && !hasStored) {
                    pendingJumpId = unreadJump
                }
                val atBottom = isAtBottom()
                val newest = messages.lastOrNull()
                val newestChanged = newest != null &&
                    newest.id != adapter.messagesSnapshot().lastOrNull()?.id
                adapter.submit(messages, names, quoteNames) {
                    loadingMoreLocal = false
                    val pinned = pendingAnchor
                    pendingAnchor = null
                    when {
                        pinned != null && adapter.indexOfMessage(pinned.first) >= 0 -> {
                            restoredScroll = true
                            holdScrollToAnchor(
                                pinned.first, adapter.indexOfMessage(pinned.first), pinned.second
                            )
                        }
                        !restoredScroll -> {
                            restoredScroll = true
                            val saved = scrollStates[chatId]
                            when {
                                saved != null -> lm.onRestoreInstanceState(saved)
                                !scrollStates.containsKey(chatId) && restoreScrollAnchor() -> Unit
                                adapter.itemCount > 0 ->
                                    messageList.scrollToPosition(adapter.itemCount - 1)
                            }
                        }
                        newestChanged -> {
                            if (atBottom) {
                                messageList.scrollToPosition(adapter.itemCount - 1)
                            } else {
                                hasNewBelow = true
                            }
                        }
                    }
                    updateScrollFab()
                    consumePendingJump()
                    if (seekQuotedId != null) driveSeek()
                    reportVisibleAfterLayout()
                }
            }
            if (markRead) Bridge.markChatRead(chatId)
        }
    }

    private fun maybeLoadOlder() {
        if (windowMode) {
            if (lm.findFirstVisibleItemPosition() <= 5) extendWindow(older = true)
            return
        }
        if (!restoredScroll || searchActive || adapter.itemCount == 0) return
        if (dragSelect?.isDragging == true) return
        if (lm.findFirstVisibleItemPosition() > 5) return
        if (adapter.itemCount >= loadLimit) {
            if (loadingMoreLocal) return
            loadingMoreLocal = true
            loadLimit += LOCAL_PAGE
            reload()
        } else {
            Bridge.requestChatHistory(chatId)
        }
    }

    private val hideFloatingDate = Runnable {
        floatingDate.animate().alpha(0f).setDuration(200).withEndAction {
            floatingDate.visibility = android.view.View.GONE
        }
    }

    private var floatingDatePos = -1

    private fun showFloatingDate() {
        val pos = lm.findFirstVisibleItemPosition()
        val msgs = adapter.messagesSnapshot()
        if (pos < 0 || pos >= msgs.size) return
        if (pos != floatingDatePos) {
            floatingDatePos = pos
            floatingDate.text = TimeFormat.dateSeparator(this, msgs[pos].timeSent)
        }
        if (floatingDate.visibility != android.view.View.VISIBLE || floatingDate.alpha != 1f) {
            floatingDate.animate().cancel()
            floatingDate.alpha = 1f
            floatingDate.visibility = android.view.View.VISIBLE
        }
        main.removeCallbacks(hideFloatingDate)
        main.postDelayed(hideFloatingDate, 1200)
    }

    private fun updateScrollFab() {
        val canDown = messageList.canScrollVertically(1)
        scrollFab.visibility = if (canDown) android.view.View.VISIBLE else android.view.View.GONE
        fabDot.visibility =
            if (canDown && hasNewBelow) android.view.View.VISIBLE else android.view.View.GONE
    }

    private fun scrollToMessage(
        msgId: String, toastIfMissing: Boolean = true, center: Boolean = false,
    ): Boolean {
        if (msgId.isEmpty()) return false
        val index = adapter.indexOfMessage(msgId)
        return if (index >= 0) {
            adapter.flashMsgId = msgId
            adapter.notifyItemChanged(index, Unit)
            holdScrollToMessage(msgId, index, center)
            true
        } else {
            if (toastIfMissing) {
                Toast.makeText(this, R.string.message_not_loaded, Toast.LENGTH_SHORT).show()
            }
            false
        }
    }

    private var holdListener: android.view.ViewTreeObserver.OnGlobalLayoutListener? = null

    private fun holdScrollToMessage(msgId: String, index: Int, center: Boolean = false) {
        if (center) lm.scrollToPositionWithOffset(index, 0) else messageList.scrollToPosition(index)
        cancelHold()
        val start = SystemClock.uptimeMillis()
        var targetIndex = index
        var lastAdjust = start
        val listener = object : android.view.ViewTreeObserver.OnGlobalLayoutListener {
            override fun onGlobalLayout() {
                val now = SystemClock.uptimeMillis()
                if (now - start > HOLD_MAX_MS) { cancelHold(); return }
                if (targetIndex >= adapter.itemCount) {
                    targetIndex = adapter.indexOfMessage(msgId)
                    if (targetIndex < 0) { cancelHold(); return }
                }
                val first = lm.findFirstVisibleItemPosition()
                val last = lm.findLastVisibleItemPosition()
                if (targetIndex in first..last) {
                    if (!center) {
                        if (now - lastAdjust > SETTLE_QUIET_MS) cancelHold()
                        return
                    }
                    val view = lm.findViewByPosition(targetIndex)
                    if (view == null) {
                        lm.scrollToPositionWithOffset(targetIndex, 0)
                        lastAdjust = now
                        return
                    }
                    val visible = messageList.height -
                        messageList.paddingTop - messageList.paddingBottom
                    val wanted = (visible - view.height) / 2
                    if (kotlin.math.abs(view.top - messageList.paddingTop - wanted) <= 4) {
                        if (now - lastAdjust > SETTLE_QUIET_MS) cancelHold()
                        return
                    }
                    lm.scrollToPositionWithOffset(targetIndex, wanted)
                    lastAdjust = now
                    return
                }
                if (center) lm.scrollToPositionWithOffset(targetIndex, 0)
                else messageList.scrollToPosition(targetIndex)
                lastAdjust = now
            }
        }
        holdListener = listener
        messageList.viewTreeObserver.addOnGlobalLayoutListener(listener)
    }

    private fun cancelHold() {
        holdListener?.let { messageList.viewTreeObserver.removeOnGlobalLayoutListener(it) }
        holdListener = null
    }

    private fun onQuoteTapped(origin: MessageRow) {
        if (origin.quotedId.isEmpty()) return
        if (seekQuotedId != null) clearSeek()
        if (scrollToMessage(origin.quotedId, toastIfMissing = false, center = true)) {
            if (quoteJumpReturns.lastOrNull() != origin.id) quoteJumpReturns.addLast(origin.id)
            return
        }
        beginSeek(origin.quotedId, origin)
    }

    private fun beginSeek(target: String, origin: MessageRow?) {
        seekQuotedId = target
        seekOrigin = origin
        seekCenter = true
        seekFetching = false
        updateSubtitle()
        driveSeek()
    }

    private fun driveSeek() {
        val target = seekQuotedId ?: return
        if (adapter.indexOfMessage(target) >= 0) { completeSeek(); return }
        io.execute {
            val depth = Bridge.db.messageDepth(chatId, target)
            runOnUiThread {
                if (seekQuotedId != target) return@runOnUiThread
                if (depth > 0) {
                    val need = depth + SEEK_CONTEXT_ROWS
                    if (need > SEARCH_LOAD_LIMIT) return@runOnUiThread failSeek()
                    if (need > loadLimit) loadLimit = need
                    if (searchActive) resetLocalMatches()
                    reload()
                } else if (!seekFetching) {
                    seekFetching = true
                    Bridge.seekMessage(chatId, target, MAX_SEEK_PAGES)
                    main.removeCallbacks(seekTimeout)
                    main.postDelayed(seekTimeout, SEEK_TIMEOUT_MS)
                }
            }
        }
    }

    override fun onSeekResult(chatId: String, msgId: String, found: Boolean) {
        if (chatId != this.chatId || msgId != seekQuotedId) return
        if (found) driveSeek()
        else failSeek()
    }

    private fun consumePendingJump() {
        val target = pendingJumpId ?: return
        pendingJumpId = null
        if (scrollToMessage(target, toastIfMissing = false, center = true)) return
        if (seekQuotedId == target) return
        if (seekQuotedId != null) clearSeek()
        beginSeek(target, null)
    }

    private fun completeSeek() {
        val target = seekQuotedId ?: return
        val origin = seekOrigin?.id
        val center = seekCenter
        clearSeek()
        if (scrollToMessage(target, toastIfMissing = false, center = center) &&
            origin != null && quoteJumpReturns.lastOrNull() != origin
        ) {
            quoteJumpReturns.addLast(origin)
        }
    }

    private fun failSeek() {
        clearSeek()
        Toast.makeText(this, R.string.message_not_loaded, Toast.LENGTH_SHORT).show()
    }

    private fun clearSeek() {
        seekQuotedId = null
        seekOrigin = null
        seekCenter = false
        seekFetching = false
        main.removeCallbacks(seekTimeout)
        Bridge.cancelSeek()
        updateSubtitle()
    }

    override fun onDownloadProgress(chatId: String, msgId: String, done: Long, total: Long) {
        if (chatId != this.chatId) return
        adapter.setDownloadProgress(messageList, msgId, done, total)
    }

    override fun onChatMerged(fromId: String, toId: String) {
        if (fromId != this.chatId) return
        scrollStates.remove(fromId)?.let { scrollStates[toId] = it }
        Bridge.db.scroll(fromId)?.let { (id, off) -> Bridge.db.setScroll(toId, id, off) }
        Bridge.db.clearScroll(fromId)
        pendingRecordings.remove(fromId)?.let { pendingRecordings[toId] = it }
        chatId = toId
        Bridge.openChat(toId, owner = this)
        if (searchActive) resetLocalMatches()
        reload()
    }

    private fun resetLocalMatches() {
        searchMatches = emptyList()
        currentMatch = -1
        updateSearchCount()
    }

    override fun onMessagesChanged(chatId: String, rowIds: Set<String>?) {
        if (chatId != this.chatId) return
        if (rowIds == null) updateComposer()
        if (searchActive || windowMode) {
            Bridge.markChatRead(chatId)
            if (deepening && rowIds == null) {
                onDeepPage()
            } else if (rowIds != null) {
                refreshRows(rowIds)
            } else if (windowMode) {
                onWindowChanged()
            } else {
                if (serverSearch) {
                    if (!hitWindowLoading) reload()
                } else {
                    main.removeCallbacks(searchRefresh)
                    main.postDelayed(searchRefresh, SEARCH_REFRESH_MS)
                }
            }
            return
        }
        if (dragSelect?.isDragging == true) {
            reloadAfterDrag = true
            Bridge.markChatRead(chatId)
            return
        }
        if (rowIds != null && restoredScroll && adapter.itemCount > 0) {
            refreshRows(rowIds)
            Bridge.markChatRead(chatId)
            return
        }
        reload(markRead = true)
    }

    private fun refreshRows(ids: Set<String>) {
        io.execute {
            val fresh = Bridge.db.messagesByIds(chatId, ids).associateBy { it.id }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                adapter.refreshRows(fresh)
                // Download state lives outside MessageRow, so a row whose transfer
                // stopped diffs as unchanged and would never repaint on its own.
                for (id in ids) adapter.refreshDownloadState(messageList, id)
            }
        }
    }

    private var reloadAfterDrag = false

    fun onDragSelectFinished() {
        if (!reloadAfterDrag) return
        reloadAfterDrag = false
        reload(markRead = true)
    }

    private fun openSearch() {
        searchActive = true
        searchBar.visibility = android.view.View.VISIBLE
        searchInput.requestFocus()
        showKeyboard(searchInput)
        if (serverSearch) return
        updateCoverage()
        loadSearchWindow()
    }

    private val searchRefresh = Runnable { loadSearchWindow(keepPosition = true) }

    private fun loadSearchWindow(keepPosition: Boolean = false) {
        val atBottom = keepPosition && isAtBottom()
        io.execute {
            val all = Bridge.db.messages(chatId, searchLimit)
            val names = contactNames()
            val quoteNames = quoteNamesFor(all, names)
            runOnUiThread {
                if (!searchActive || windowMode || isFinishing || isDestroyed) return@runOnUiThread
                val q = searchInput.text?.toString().orEmpty()
                val newest = all.lastOrNull()
                val newestChanged = newest != null &&
                    newest.id != adapter.messagesSnapshot().lastOrNull()?.id
                val holdId = if (keepPosition || deepening) currentMatchId() else null
                adapter.submit(all, names, quoteNames) {
                    if (keepPosition && newestChanged) {
                        if (atBottom && adapter.itemCount > 0) {
                            messageList.scrollToPosition(adapter.itemCount - 1)
                        } else {
                            hasNewBelow = true
                        }
                        updateScrollFab()
                    }
                    if (q.isNotBlank()) runSearch(q, holdId)
                }
            }
        }
    }

    private fun closeSearch() {
        searchActive = false
        searchSeq++
        windowSeq++
        loadLimit = maxOf(loadLimit, adapter.itemCount)
        stopDeepening()
        searchBar.visibility = android.view.View.GONE
        searchCoverageRow.visibility = android.view.View.GONE
        searchInput.setText("")
        main.removeCallbacks(searchDebounce)
        main.removeCallbacks(searchRefresh)
        adapter.highlightQuery = ""
        rebindVisible()
        searchMatches = emptyList()
        currentMatch = -1
        serverHits = emptyList()
        serverTotal = 0
        serverNextFrom = 0L
        currentHit = -1
        hitsLoading = false
        hitWindowLoading = false
        windowFailed.clear()
        searchLimit = SEARCH_LOAD_LIMIT
        searchCount.text = ""
        hideKeyboard(searchInput)
        pendingAnchor = visibleAnchor()
        reload()
    }

    private var pendingAnchor: Pair<String, Int>? = null

    private fun visibleAnchor(): Pair<String, Int>? {
        val pos = lm.findFirstVisibleItemPosition()
        if (pos < 0) return null
        val id = adapter.idAt(pos)
        if (id.isEmpty()) return null
        return id to (lm.findViewByPosition(pos)?.top ?: 0)
    }

    private val searchDebounce = Runnable { runSearch(searchInput.text?.toString().orEmpty()) }

    private var reportedVisible: List<String> = emptyList()

    private fun reportVisibleAfterLayout() {
        messageList.viewTreeObserver.addOnPreDrawListener(
            object : android.view.ViewTreeObserver.OnPreDrawListener {
                override fun onPreDraw(): Boolean {
                    messageList.viewTreeObserver.removeOnPreDrawListener(this)
                    reportVisible()
                    return true
                }
            }
        )
    }

    private fun reportVisible() {
        val first = lm.findFirstVisibleItemPosition()
        val last = lm.findLastVisibleItemPosition()
        if (first < 0 || last < first) return
        val ids = ArrayList<String>(last - first + 1)
        for (pos in first..last) adapter.idAt(pos).takeIf { it.isNotEmpty() }?.let(ids::add)
        if (ids == reportedVisible) return
        reportedVisible = ids
        Bridge.reportVisible(chatId, ids)
    }

    private fun rebindVisible() {
        val first = lm.findFirstVisibleItemPosition()
        val last = lm.findLastVisibleItemPosition()
        if (first < 0 || last < first) return
        adapter.notifyItemRangeChanged(first, last - first + 1)
    }

    private fun runSearch(query: String, holdId: String? = null) {
        val q = query.trim()
        adapter.highlightQuery = q
        rebindVisible()
        if (q.isEmpty()) {
            searchSeq++
            val showingHit = windowMode
            searchMatches = emptyList()
            currentMatch = -1
            serverHits = emptyList()
            serverTotal = 0
            serverNextFrom = 0L
            currentHit = -1
            searchCount.text = ""
            updateCoverage()
            if (showingHit) reload()
            return
        }
        if (serverSearch) runServerSearch(q) else runLocalSearch(q, holdId)
    }

    private fun runLocalSearch(q: String, holdId: String?) {
        val msgs = adapter.messagesSnapshot()
        val folded = Search.fold(q)
        io.execute {
            val matches = msgs.indices.filter { i ->
                val m = msgs[i]
                Search.contains(m.bodyText(), folded) || Search.contains(m.fileName, folded)
            }
            runOnUiThread {
                if (adapter.highlightQuery != q) return@runOnUiThread
                searchMatches = matches
                val kept = if (holdId.isNullOrEmpty()) -1
                    else matches.indexOfFirst { adapter.idAt(it) == holdId }
                currentMatch = if (kept >= 0) kept else matches.size - 1
                if (holdId == null && currentMatch >= 0) {
                    messageList.scrollToPosition(matches[currentMatch])
                }
                updateSearchCount()
                updateCoverage()
            }
        }
    }

    private fun currentMatchId(): String =
        searchMatches.getOrNull(currentMatch)?.let { adapter.idAt(it) } ?: ""

    private fun runServerSearch(q: String) {
        val seq = ++searchSeq
        searchCount.setText(R.string.searching)
        searchExec.execute {
            val page = Bridge.searchServer(chatId, q, 0)
            runOnUiThread {
                if (seq != searchSeq || !searchActive || isFinishing || isDestroyed) {
                    return@runOnUiThread
                }
                if (page == null) {
                    searchCount.setText(R.string.search_failed)
                    return@runOnUiThread
                }
                serverHits = page.ids
                serverTotal = page.total
                serverNextFrom = page.nextFrom
                currentHit = if (serverHits.isEmpty()) -1 else 0
                updateSearchCount()
                if (currentHit >= 0) showHit(currentHit)
                else if (windowMode) reload()
            }
        }
    }

    private fun showHit(index: Int) {
        val id = serverHits.getOrNull(index) ?: return
        val seq = ++windowSeq
        hitWindowLoading = true
        searchExec.execute {
            val window = Bridge.searchContext(chatId, id)
            val newest = newestStoredId()
            val names = contactNames()
            val quoteNames = quoteNamesFor(window, names)
            runOnUiThread {
                if (seq != windowSeq || !searchActive || isFinishing || isDestroyed) {
                    return@runOnUiThread
                }
                hitWindowLoading = false
                if (window.isEmpty()) {
                    Toast.makeText(this, R.string.message_not_loaded, Toast.LENGTH_SHORT).show()
                    return@runOnUiThread
                }
                windowMode = true
                windowTopDone = false
                windowBottomDone = false
                windowNewArrived = false
                windowNewestSeen = newest
                adapter.submit(window, names, quoteNames) {
                    scrollToMessage(id, toastIfMissing = false, center = true)
                }
            }
        }
    }

    private var windowNewArrived = false
    private var windowNewestSeen = ""

    private fun nearWindowBottom() = lm.findLastVisibleItemPosition() >= adapter.itemCount - 6

    private fun newestStoredId() = Bridge.db.recentMessages(chatId, 1).firstOrNull()?.id.orEmpty()

    private fun onWindowChanged() {
        val ids = adapter.messagesSnapshot().map { it.id }
        val seq = windowSeq
        io.execute {
            val fresh = ids.chunked(500).flatMap { Bridge.db.messagesByIds(chatId, it) }
                .associateBy { it.id }
            val newest = newestStoredId()
            runOnUiThread {
                if (seq != windowSeq || !windowMode || isFinishing || isDestroyed) return@runOnUiThread
                adapter.refreshRows(fresh)
                if (newest.isEmpty() || newest == windowNewestSeen) return@runOnUiThread
                val reachedEnd = adapter.indexOfMessage(windowNewestSeen) >= 0
                windowNewestSeen = newest
                windowBottomDone = false
                if (reachedEnd && nearWindowBottom()) {
                    if (windowLoading) windowNewArrived = true
                    else extendWindow(older = false, follow = true)
                } else {
                    hasNewBelow = true
                    updateScrollFab()
                }
            }
        }
    }

    private fun recheckWindowBottom() {
        if (!windowMode || !nearWindowBottom()) return
        windowBottomDone = false
        extendWindow(older = false, follow = true)
    }

    private fun extendWindow(older: Boolean, follow: Boolean = false) {
        if (!windowMode || windowLoading) return
        if (if (older) windowTopDone else windowBottomDone) return
        val rows = adapter.messagesSnapshot()
        if (rows.isEmpty()) return
        val anchor = if (older) rows.first().id else rows.last().id
        windowLoading = true
        val seq = windowSeq
        searchExec.execute {
            val more = Bridge.searchSlice(chatId, anchor, newer = !older)
            val merged = if (more.isEmpty()) emptyList() else {
                (if (older) more + rows else rows + more)
                    .distinctBy { it.id }
                    .sortedWith(MESSAGE_ORDER)
            }
            val names = if (merged.isEmpty()) emptyMap() else contactNames()
            val quoteNames =
                if (merged.isEmpty()) emptyMap() else quoteNamesFor(merged, names)
            runOnUiThread {
                windowLoading = false
                if (seq != windowSeq || !windowMode || isFinishing || isDestroyed) {
                    return@runOnUiThread
                }
                val recheck = windowNewArrived
                windowNewArrived = false
                if (merged.isEmpty()) {
                    if (older) windowTopDone = true else windowBottomDone = true
                    if (recheck) messageList.post { recheckWindowBottom() }
                    return@runOnUiThread
                }
                val stick = follow && isAtBottom()
                adapter.submit(merged, names, quoteNames) {
                    if (stick) messageList.scrollToPosition(adapter.itemCount - 1)
                    if (recheck) messageList.post { recheckWindowBottom() }
                }
            }
        }
    }

    private fun fetchWindowMedia(msg: MessageRow, userInitiated: Boolean = false) {
        if (msg.fileId.isEmpty() || Bridge.fileOnDisk(msg)) return
        if (userInitiated) windowFailed.remove(msg.id)
        else if (msg.id in windowFailed) return
        if (!windowFetching.add(msg.id)) return
        adapter.refreshRows(mapOf(msg.id to msg.copy(fileStatus = 1)))
        windowMedia.execute {
            val path = Bridge.searchMedia(msg.chatId, msg.id)
            if (path.isNotEmpty()) Bridge.db.setFileState(msg.chatId, msg.id, path, 2)
            runOnUiThread {
                windowFetching.remove(msg.id)
                if (!windowMode || isFinishing || isDestroyed) return@runOnUiThread
                if (path.isEmpty()) windowFailed.add(msg.id)
                val fresh = if (path.isEmpty()) msg.copy(fileStatus = 3)
                    else msg.copy(filePath = path, fileStatus = 2)
                adapter.refreshRows(mapOf(msg.id to fresh))
            }
        }
    }

    private fun openImageViewer(msg: MessageRow) {
        val intent = Intent(this, ImageViewActivity::class.java)
        intent.putExtra("path", msg.filePath)
        intent.putExtra("chatId", chatId)
        if (windowMode) {
            val all = adapter.messagesSnapshot().filter { it.msgType in PICTURE_TYPES }
            val at = all.indexOfFirst { it.id == msg.id }.coerceAtLeast(0)
            val pictures = all.subList(
                (at - WINDOW_ALBUM_SPAN).coerceAtLeast(0),
                (at + WINDOW_ALBUM_SPAN + 1).coerceAtMost(all.size)
            )
            intent.putExtra("windowStartId", msg.id)
            intent.putStringArrayListExtra("windowIds", ArrayList(pictures.map { it.id }))
            intent.putStringArrayListExtra("windowPaths", ArrayList(pictures.map { it.filePath }))
        }
        openImage.launch(intent)
    }

    private fun stepHit(delta: Int) {
        if (serverHits.isEmpty()) return
        val next = currentHit + delta
        if (next < 0) return
        if (next >= serverHits.size) {
            if (serverNextFrom == 0L) return
            loadMoreHits()
            return
        }
        currentHit = next
        updateSearchCount()
        showHit(currentHit)
    }

    private fun loadMoreHits() {
        if (hitsLoading) return
        hitsLoading = true
        val seq = searchSeq
        val from = serverNextFrom
        val q = adapter.highlightQuery
        searchExec.execute {
            val page = Bridge.searchServer(chatId, q, from)
            runOnUiThread {
                hitsLoading = false
                if (seq != searchSeq || !searchActive || page == null ||
                    isFinishing || isDestroyed
                ) {
                    return@runOnUiThread
                }
                val fresh = page.ids.filterNot { it in serverHits }
                if (fresh.isEmpty()) {
                    serverNextFrom = 0L
                    return@runOnUiThread
                }
                serverHits = serverHits + fresh
                serverNextFrom = page.nextFrom
                currentHit++
                updateSearchCount()
                showHit(currentHit)
            }
        }
    }

    private fun updateCoverage() {
        if (!searchActive || serverSearch) {
            searchCoverageRow.visibility = android.view.View.GONE
            return
        }
        if (searchInput.text.isNullOrBlank() && !deepening) {
            searchCoverageRow.visibility = android.view.View.GONE
            return
        }
        searchCoverageRow.visibility = android.view.View.VISIBLE
        if (Bridge.isHistoryExhausted(chatId)) Prefs.setHistoryComplete(this, chatId)
        searchDeeper.setText(if (deepening) R.string.stop else R.string.search_older)
        val scanned = adapter.messagesSnapshot().firstOrNull()?.timeSent ?: 0L
        io.execute {
            val stored = Bridge.db.oldestMessage(chatId)?.timeSent ?: 0L
            runOnUiThread {
                if (!searchActive || isFinishing || isDestroyed) return@runOnUiThread
                val all = Prefs.historyComplete(this, chatId) && stored > 0 && scanned <= stored
                searchDeeper.visibility =
                    if (all) android.view.View.GONE else android.view.View.VISIBLE
                val since = if (scanned > 0) TimeFormat.dateSeparator(this, scanned) else ""
                searchCoverage.text = when {
                    all -> getString(R.string.searched_all)
                    since.isEmpty() -> ""
                    deepening -> getString(R.string.searching_older, since)
                    searchMatches.isEmpty() -> getString(R.string.no_matches_since, since)
                    else -> getString(R.string.searched_back_to, since)
                }
            }
        }
    }

    private fun toggleDeepSearch() {
        if (deepening) {
            stopDeepening()
            updateCoverage()
            return
        }
        deepening = true
        idleRounds = 0
        deepOldest = adapter.messagesSnapshot().firstOrNull()?.timeSent ?: 0L
        updateCoverage()
        pullOlderPage()
    }

    private fun pullOlderPage() {
        if (!deepening) return
        if (Bridge.isHistoryExhausted(chatId)) {
            Prefs.setHistoryComplete(this, chatId)
            stopDeepening()
            updateCoverage()
            return
        }
        Bridge.requestChatHistory(chatId)
        main.postDelayed(deepTick, DEEP_TICK_MS)
    }

    private val deepTick = Runnable {
        if (!deepening) return@Runnable
        idleRounds++
        if (idleRounds >= DEEP_IDLE_ROUNDS) {
            stopDeepening()
            searchCoverage.text = getString(R.string.phone_unreachable)
            searchDeeper.setText(R.string.search_older)
            return@Runnable
        }
        pullOlderPage()
    }

    private fun stopDeepening() {
        deepening = false
        idleRounds = 0
        main.removeCallbacks(deepTick)
    }

    private fun onDeepPage() {
        io.execute {
            val oldest = Bridge.db.oldestMessage(chatId)?.timeSent ?: 0L
            runOnUiThread {
                if (!deepening || isFinishing || isDestroyed) return@runOnUiThread
                if (deepOldest != 0L && oldest >= deepOldest) return@runOnUiThread
                deepOldest = oldest
                main.removeCallbacks(deepTick)
                idleRounds = 0
                searchLimit += LOCAL_PAGE
                loadSearchWindow()
                updateCoverage()
                pullOlderPage()
            }
        }
    }

    private fun saveScrollAnchor(atBottom: Boolean) {
        val (id, offset) = if (atBottom) "" to 0 else visibleAnchor() ?: return
        if (id == savedAnchorId && offset == savedAnchorOffset) return
        savedAnchorId = id
        savedAnchorOffset = offset
        Bridge.db.setScroll(chatId, id, offset)
    }

    private var savedAnchorId: String? = null
    private var savedAnchorOffset = 0

    private fun widenForSavedAnchor() {
        val stored = Bridge.db.scroll(chatId)
        storedScroll = stored
        val msgId = stored?.first.orEmpty()
        if (msgId.isEmpty()) return
        val depth = Bridge.db.messageDepth(chatId, msgId)
        val need = depth + SEEK_CONTEXT_ROWS
        if (depth > 0 && need > loadLimit && need <= SEARCH_LOAD_LIMIT) loadLimit = need
    }

    private var storedScroll: Pair<String, Int>? = null

    private fun restoreScrollAnchor(): Boolean {
        val (msgId, offset) = storedScroll ?: return false
        if (msgId.isEmpty()) return false
        val pos = adapter.indexOfMessage(msgId)
        if (pos < 0) return false
        holdScrollToAnchor(msgId, pos, offset)
        return true
    }

    private fun holdScrollToAnchor(msgId: String, index: Int, offset: Int) {
        lm.scrollToPositionWithOffset(index, offset)
        cancelHold()
        val start = SystemClock.uptimeMillis()
        var targetIndex = index
        var lastAdjust = start
        var lastTop: Int? = null
        val listener = object : android.view.ViewTreeObserver.OnGlobalLayoutListener {
            override fun onGlobalLayout() {
                val now = SystemClock.uptimeMillis()
                if (now - start > HOLD_MAX_MS) { cancelHold(); return }
                if (targetIndex >= adapter.itemCount) {
                    targetIndex = adapter.indexOfMessage(msgId)
                    if (targetIndex < 0) { cancelHold(); return }
                }
                val view = lm.findViewByPosition(targetIndex)
                val top = view?.top
                if (top != null && top == lastTop) {
                    if (now - lastAdjust > SETTLE_QUIET_MS) cancelHold()
                    return
                }
                lastTop = top
                lm.scrollToPositionWithOffset(targetIndex, offset)
                lastAdjust = now
            }
        }
        holdListener = listener
        messageList.viewTreeObserver.addOnGlobalLayoutListener(listener)
    }

    private fun stepMatch(delta: Int) {
        if (serverSearch) {
            stepHit(-delta)
            return
        }
        if (searchMatches.isEmpty()) return
        val n = searchMatches.size
        currentMatch = ((currentMatch + delta) % n + n) % n
        messageList.scrollToPosition(searchMatches[currentMatch])
        updateSearchCount()
    }

    private fun updateSearchCount() {
        if (serverSearch) {
            searchCount.text = if (serverHits.isEmpty()) getString(R.string.no_results)
                else "${currentHit + 1}/${maxOf(serverTotal, serverHits.size)}"
            return
        }
        searchCount.text = if (searchMatches.isEmpty()) getString(R.string.no_results)
            else "${currentMatch + 1}/${searchMatches.size}"
    }

    private fun showChatMenu(anchor: android.view.View) {
        val extras = ArrayList<Pair<Int, () -> Unit>>()
        if (Bridge.canSyncAllHistory(Accounts.ofChat(chatId).proto)) extras += R.string.sync_all to {
            if (!Bridge.syncAllHistory(chatId)) Toast.makeText(this, R.string.history_busy, Toast.LENGTH_SHORT).show()
        }
        extras += R.string.export_chat to { startChatExport() }
        val actions = chatActions(chatId, chatLabel(chatId, chatDisplayName), extras, { it.tracked() }) {
            input.text.clear()
            finish()
        }
        val popup = android.widget.PopupMenu(this, anchor)
        actions.forEachIndexed { i, (label, _) -> popup.menu.add(0, i, 0, label) }
        popup.setOnMenuItemClickListener { item -> actions[item.itemId].second(); true }
        showPopup(popup)
    }

    private fun startCall() {
        if (Calls.isBusy()) {
            Calls.openScreen(this)
            return
        }
        Calls.openScreen(this, chatId)
    }

    private fun startChatExport() {
        val proto = Accounts.ofChat(chatId).label(this)
        createExportFile.launch(
            getString(R.string.export_file_name, proto, safeDisplayFileName(chatDisplayName))
        )
    }

    private fun writeChatExport(uri: Uri) {
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        } catch (e: SecurityException) {
        }
        if (!Bridge.exportChat(chatId, uri)) {
            Toast.makeText(this, R.string.history_busy, Toast.LENGTH_SHORT).show()
        } else {
            updateSubtitle()
        }
    }

    override fun onChatExportProgress(chatId: String, fetched: Int) {
        if (chatId == this.chatId) updateSubtitle()
    }

    override fun onChatExportDone(chatId: String, messages: Int, complete: Boolean, success: Boolean) {
        if (chatId != this.chatId) return
        updateSubtitle()
        val text = when {
            !success -> getString(R.string.export_failed)
            complete -> resources.getQuantityString(R.plurals.export_done, messages, messages)
            else -> resources.getQuantityString(R.plurals.export_partial, messages, messages)
        }
        Toast.makeText(this, text, Toast.LENGTH_LONG).show()
    }

    override fun onChatSyncProgress(chatId: String, progress: Int) {
        if (chatId != this.chatId) return
        updateSubtitle()
        when {
            progress >= 100 -> Toast.makeText(this, R.string.sync_done, Toast.LENGTH_SHORT).show()
            progress < 0 -> Toast.makeText(this, R.string.sync_failed, Toast.LENGTH_SHORT).show()
        }
    }

    private fun updateSubtitle() {
        val exportCount = Bridge.exportProgress(chatId)
        val syncPct = Bridge.syncAllProgress(chatId)
        val self = isSelfChat(this, chatId)
        val state = if (self) null else Bridge.chatState(chatId)
        val seeking = seekQuotedId != null
        val transient =
            exportCount >= 0 || syncPct >= 0 || seeking || state == "typing" || state == "recording"
        val subtitle = when {
            exportCount >= 0 ->
                resources.getQuantityString(R.plurals.export_progress, exportCount, exportCount)
            syncPct >= 0 -> getString(R.string.state_syncing, syncPct)
            seeking -> getString(R.string.syncing_message)
            state == "typing" -> activityLine(getString(R.string.typing))
            state == "recording" -> activityLine(getString(R.string.recording_voice))
            isGroup || self -> null
            else -> Bridge.presenceLine(this, chatId)
        }
        toolbarSubtitle.text = subtitle
        toolbarSubtitle.setTextColor(
            if (transient) themeColor(R.attr.chatAccent) else getColor(R.color.text_secondary)
        )
        toolbarSubtitle.visibility =
            if (subtitle.isNullOrEmpty()) android.view.View.GONE else android.view.View.VISIBLE
    }

    private fun activityLine(activity: String): String {
        if (!isGroup) return activity
        val name = Bridge.chatStateName(chatId)
        if (name.isNullOrEmpty()) return activity
        val fmt = if (Bridge.chatStateActorCount(chatId) > 1)
            R.string.group_activity_plural else R.string.group_activity
        return getString(fmt, name, activity)
    }

    private val presenceTicker = object : Runnable {
        override fun run() {
            Bridge.subscribePresence(chatId)
            main.postDelayed(this, Bridge.PRESENCE_TICK_MS)
        }
    }

    override fun onChatState(chatId: String, state: String) {
        if (chatId == this.chatId) updateSubtitle()
    }

    override fun onPresence(userId: String, isOnline: Boolean, lastSeen: Long) {
        if (userId == chatId) updateSubtitle()
    }

    private var members: List<GroupMember> = emptyList()
    private var membersLoading = false
    private var membersTried = false

    private fun loadMembers() {
        if (!isGroup || membersLoading || membersTried) return
        membersLoading = true
        Io.lookup.execute {
            val loaded = Bridge.groupMembers(chatId)
            runOnUiThread {
                membersLoading = false
                membersTried = true
                if (isFinishing) return@runOnUiThread
                members = loaded
                updateMentions()
            }
        }
    }

    private fun mentionQuery(): String? {
        val caret = input.selectionStart
        if (caret <= 0 || input.selectionEnd != caret) return null
        val text = input.text
        var i = caret
        while (i > 0 && text[i - 1].isLetterOrDigit()) i--
        if (i == 0 || text[i - 1] != '@') return null
        if (i >= 2 && text[i - 2].isLetterOrDigit()) return null
        return text.subSequence(i, caret).toString()
    }

    private fun updateMentions() {
        val query = mentionQuery()
        if (query == null) {
            mentionList.visibility = android.view.View.GONE
            return
        }
        if (members.isEmpty()) {
            loadMembers()
            mentionList.visibility = android.view.View.GONE
            return
        }
        val folded = Search.fold(query)
        val matches = members
            .filter { folded.isEmpty() || Search.contains(it.name, folded) }
            .take(MENTION_ROWS)
        mentionList.removeAllViews()
        if (matches.isEmpty()) {
            mentionList.visibility = android.view.View.GONE
            return
        }
        for (member in matches) {
            val row = layoutInflater.inflate(R.layout.item_member, mentionList, false)
            val avatar = row.findViewById<android.widget.ImageView>(R.id.memberAvatar)
            row.findViewById<android.widget.TextView>(R.id.memberName).text = member.name
            AvatarLoader.load(member.chatId, member.name, avatar, AvatarLoader.dp(avatar, 40))
            row.setOnClickListener { insertMention(member) }
            mentionList.addView(row)
        }
        mentionList.visibility = android.view.View.VISIBLE
    }

    private fun insertMention(member: GroupMember) {
        val query = mentionQuery() ?: return
        val caret = input.selectionStart
        val at = caret - query.length - 1
        if (at < 0) return
        input.text.replace(at, caret, "@${member.name} ")
        mentionList.visibility = android.view.View.GONE
    }

    private fun composedMentions(text: String): List<Mention> {
        if (members.isEmpty() || !text.contains('@')) return emptyList()
        return members.map { Mention("@" + it.name, it.id) }
    }

    private val formatMenu = object : android.view.ActionMode.Callback {
        override fun onCreateActionMode(mode: android.view.ActionMode, menu: android.view.Menu): Boolean {
            menu.add(android.view.Menu.NONE, MENU_BOLD, 100, R.string.format_bold)
            menu.add(android.view.Menu.NONE, MENU_ITALIC, 101, R.string.format_italic)
            menu.add(android.view.Menu.NONE, MENU_STRIKE, 102, R.string.format_strikethrough)
            menu.add(android.view.Menu.NONE, MENU_MONO, 103, R.string.format_monospace)
            return true
        }

        override fun onPrepareActionMode(mode: android.view.ActionMode, menu: android.view.Menu) = false

        override fun onActionItemClicked(mode: android.view.ActionMode, item: android.view.MenuItem) =
            when (item.itemId) {
                MENU_BOLD -> { markSelection("*"); true }
                MENU_ITALIC -> { markSelection("_"); true }
                MENU_STRIKE -> { markSelection("~"); true }
                MENU_MONO -> { markSelection("`"); true }
                else -> false
            }

        override fun onDestroyActionMode(mode: android.view.ActionMode) {}
    }

    private fun monoMarker(e: android.text.Editable, start: Int, end: Int): String {
        val wrapped = start >= 3 && end + 3 <= e.length &&
            e.substring(start - 3, start) == "```" && e.substring(end, end + 3) == "```"
        val fenced = end - start > 6 && e.startsWith("```", start) && e.substring(end - 3, end) == "```"
        return if (wrapped || fenced || e.substring(start, end).contains('\n')) "```" else "`"
    }

    private fun markSelection(style: String) {
        val e = input.text
        val start = minOf(input.selectionStart, input.selectionEnd)
        val end = maxOf(input.selectionStart, input.selectionEnd)
        if (start < 0 || end <= start) return
        val m = if (style == "`") monoMarker(e, start, end) else style
        val n = m.length
        val marker = m[0]
        var left = start - 1
        while (left >= 0 && isMarker(e[left]) && e[left] != marker) left--
        var right = end
        while (right < e.length && isMarker(e[right]) && e[right] != marker) right++
        when {
            left - n + 1 >= 0 && right + n <= e.length &&
                e.substring(left - n + 1, left + 1) == m && e.substring(right, right + n) == m -> {
                e.delete(right, right + n)
                e.delete(left - n + 1, left + 1)
                input.setSelection(start - n, end - n)
            }
            end - start > 2 * n && e.startsWith(m, start) && e.substring(end - n, end) == m -> {
                e.delete(end - n, end)
                e.delete(start, start + n)
                input.setSelection(start, end - 2 * n)
            }
            else -> {
                e.insert(end, m)
                e.insert(start, m)
                input.setSelection(start + n, end + n)
            }
        }
    }

    private fun recordPrefix(): String = if (recordViewOnce) "🔒  " else ""

    private fun isMarker(c: Char): Boolean = c == '*' || c == '_' || c == '~' || c == '`'

    private fun saveDraft() {
        if (editTarget != null) return
        Prefs.setDraft(this, chatId, input.text.toString())
    }

    private fun updateActionButton() {
        if (recorder != null || pendingAudio != null) return
        val sends = input.text.isNotBlank()
        actionButton.setImageResource(if (sends) R.drawable.ic_send else R.drawable.ic_mic)
        actionButton.contentDescription =
            getString(if (sends) R.string.send else R.string.record_voice)
    }

    private fun sendCurrentText() {
        val text = input.text.toString().trim()
        if (text.isEmpty()) return
        val editing = editTarget
        if (editing != null && !Bridge.canEdit(editing)) {
            Toast.makeText(this, R.string.edit_expired, Toast.LENGTH_SHORT).show()
            return
        }
        val mentions = composedMentions(text)
        if (editing != null) {
            input.setText(draftBeforeEdit.orEmpty())
            input.setSelection(input.text.length)
            Prefs.setDraft(this, chatId, draftBeforeEdit.orEmpty())
        } else {
            input.text.clear()
            Prefs.setDraft(this, chatId, "")
        }
        mentionList.visibility = android.view.View.GONE
        val replying = replyTarget
        when {
            editing != null -> Bridge.editMessage(editing, text, mentions)
            replying != null -> Bridge.sendReply(chatId, text, replying, mentions)
            else -> Bridge.sendText(chatId, text, mentions)
        }
        clearComposeContext()
    }

    private fun onFilesPicked(uris: List<Uri>) {
        val quoted = replyTarget
        val asked = pickViewOnce
        pickViewOnce = false
        clearComposeContext()
        Io.files.execute {
            val picked = uris.map {
                PickedFile(it, uriDisplayName(it) ?: "file", contentResolver.getType(it) ?: "")
            }
            val (sendable, rejected) = picked.partition {
                !asked || Bridge.viewOnceSupported(chatId, viewOnceKind(it.mime))
            }
            var sent = 0
            var quote = quoted
            for ((index, file) in sendable.withIndex()) {
                val (uri, name, mime) = file
                val local = copyUriToCache(uri, "attach", "${index}_$name") ?: continue
                sent++
                Bridge.sendFile(
                    chatId, local.absolutePath, name, mime,
                    quoted = quote, viewOnce = asked, ordered = true,
                )
                quote = null
            }
            runOnUiThread {
                if (rejected.isNotEmpty()) {
                    Toast.makeText(this, R.string.view_once_unsupported, Toast.LENGTH_LONG).show()
                }
                when {
                    sendable.isEmpty() -> {}
                    sent == 0 -> Toast.makeText(this, R.string.share_failed, Toast.LENGTH_SHORT).show()
                    sent < sendable.size -> Toast.makeText(
                        this,
                        resources.getQuantityString(
                            R.plurals.attach_partial, sendable.size, sent, sendable.size,
                        ),
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private data class PickedFile(val uri: Uri, val name: String, val mime: String)

    private fun viewOnceKind(mime: String): String = when {
        mime.startsWith("image/") -> "image"
        mime.startsWith("video/") -> "video"
        else -> ""
    }

    private fun startRecording(viewOnce: Boolean = false) {
        recordViewOnce = viewOnce
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            askedRecordViewOnce = viewOnce
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 2)
            return
        }
        val file = stagingFile("rec", "voice.ogg")
        var fresh: MediaRecorder? = null
        try {
            @Suppress("DEPRECATION")
            val r = MediaRecorder()
            fresh = r
            r.setAudioSource(MediaRecorder.AudioSource.MIC)
            r.setOutputFormat(MediaRecorder.OutputFormat.OGG)
            r.setAudioEncoder(MediaRecorder.AudioEncoder.OPUS)
            r.setAudioSamplingRate(48000)
            r.setAudioEncodingBitRate(24000)
            r.setOutputFile(file.absolutePath)
            r.prepare()
            r.start()
            recorder = r
            fresh = null
            recordFile = file
            recordStart = SystemClock.elapsedRealtime()
            recordAmps.clear()
            acquireRecordWakeLock()
            main.post(ampTicker)
            input.visibility = android.view.View.GONE
            recordTimer.visibility = android.view.View.VISIBLE
            recordTimer.text = recordPrefix() + "●  0:00"
            showRecordingButtons()
            main.post(recordTicker)
            buzz()
        } catch (e: Exception) {
            Toast.makeText(this, R.string.recording_failed, Toast.LENGTH_SHORT).show()
            try { fresh?.release() } catch (e2: Exception) {}
            recorder = null
            file.delete()
        }
    }

    private fun buzz() {
        actionButton.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
    }

    private fun acquireRecordWakeLock() {
        if (recordWakeLock?.isHeld == true) return
        try {
            @Suppress("DEPRECATION")
            val wl = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "unichat:recording")
            wl.acquire(RECORD_WAKE_LOCK_MS)
            recordWakeLock = wl
        } catch (e: Exception) {
        }
    }

    private fun releaseRecordWakeLock() {
        val wl = recordWakeLock ?: return
        recordWakeLock = null
        try { if (wl.isHeld) wl.release() } catch (e: Exception) {}
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        if (code == 2 && results.isNotEmpty() && results[0] == PackageManager.PERMISSION_GRANTED) {
            startRecording(viewOnce = askedRecordViewOnce)
        }
        if (code == 3) {
            val fine = perms.indexOf(Manifest.permission.ACCESS_FINE_LOCATION)
                .let { i -> i >= 0 && results.getOrNull(i) == PackageManager.PERMISSION_GRANTED }
            val coarse = perms.indexOf(Manifest.permission.ACCESS_COARSE_LOCATION)
                .let { i -> i >= 0 && results.getOrNull(i) == PackageManager.PERMISSION_GRANTED }
            if (fine || coarse) acquireAndSendLocation(preciseAllowed = fine)
        }
    }

    private fun stopRecorder(): Pair<File, Int>? {
        val r = recorder ?: return null
        recorder = null
        releaseRecordWakeLock()
        main.removeCallbacks(recordTicker)
        main.removeCallbacks(ampTicker)
        val duration = ((SystemClock.elapsedRealtime() - recordStart) / 1000).toInt()
        try {
            r.stop()
        } catch (e: Exception) {
            recordFile?.delete()
            recordFile = null
        }
        r.release()
        val file = recordFile
        recordFile = null
        return file?.let { it to duration }
    }

    private fun captureRecordingAsPending() {
        val wasRecording = recorder != null
        val result = stopRecorder()
        if (result == null) {
            if (wasRecording) resetRecordingUi()
            return
        }
        val (file, duration) = result
        if (duration < 1) {
            file.delete()
            resetRecordingUi()
            return
        }
        pendingAudio = file
        pendingDuration = duration
        pendingRecordings[chatId] = PendingRecording(
            file, duration, recordAmps.toList(), recordViewOnce
        )
        showPausedLabel(duration)
    }

    private fun showPausedLabel(duration: Int) {
        recordTimer.text =
            recordPrefix() + getString(R.string.recording_paused, TimeFormat.mmss(duration))
    }

    private fun restorePendingRecording() {
        if (recorder != null || pendingAudio != null) return
        val pending = pendingRecordings[chatId] ?: return
        val file = pending.file
        if (!file.exists()) { pendingRecordings.remove(chatId); return }
        pendingAudio = file
        pendingDuration = pending.duration
        recordAmps.clear()
        recordAmps.addAll(pending.amps)
        recordViewOnce = pending.viewOnce
        input.visibility = android.view.View.GONE
        recordTimer.visibility = android.view.View.VISIBLE
        showPausedLabel(pending.duration)
        showRecordingButtons()
    }

    private fun showRecordingButtons() {
        attachButton.setImageResource(R.drawable.ic_close)
        attachButton.contentDescription = getString(R.string.cancel_recording)
        actionButton.setImageResource(R.drawable.ic_send)
        actionButton.contentDescription = getString(R.string.send)
    }

    private fun resetRecordingUi() {
        recordTimer.visibility = android.view.View.GONE
        input.visibility = android.view.View.VISIBLE
        attachButton.setImageResource(R.drawable.ic_attach)
        attachButton.contentDescription = getString(R.string.attach)
        updateActionButton()
    }

    private fun finishRecording(send: Boolean) {
        val file: File
        val duration: Int
        if (recorder != null) {
            val result = stopRecorder() ?: run { resetRecordingUi(); return }
            file = result.first
            duration = result.second
        } else {
            file = pendingAudio ?: return
            duration = pendingDuration
            pendingAudio = null
            pendingDuration = 0
            pendingRecordings.remove(chatId)
        }
        val viewOnce = recordViewOnce
        recordViewOnce = false
        resetRecordingUi()
        if (send && duration >= 1) {
            val quoted = replyTarget
            clearComposeContext()
            Bridge.sendAudio(
                chatId, file.absolutePath, duration, quoted, Waveform.fromAmplitudes(recordAmps),
                viewOnce = viewOnce && Bridge.viewOnceSupported(chatId, "audio"),
            )
            buzz()
        } else {
            if (send) Toast.makeText(this, R.string.recording_too_short, Toast.LENGTH_SHORT).show()
            file.delete()
        }
    }

    private fun askViewOnce(
        normalLabel: Int, viewOnceLabel: Int, kind: String, onPick: (Boolean) -> Unit,
    ): Boolean {
        if (!Bridge.viewOnceSupported(chatId, kind)) return false
        val items = arrayOf(getString(normalLabel), getString(viewOnceLabel))
        showDialog { setItems(items) { _, which -> onPick(which == 1) } }
        return true
    }

    private fun pickFileFor(viewOnce: Boolean) {
        pickViewOnce = viewOnce
        pickFile.launch("*/*")
    }

    private fun pickPollOption(msg: MessageRow, poll: Poll, index: Int) {
        if (poll.closed || msg.sendPending || msg.sendFailed) return
        val mine = poll.chosenBy(Bridge.selfIdOf(msg.chatId))
        val picked = when {
            poll.multi -> if (index in mine) mine - index else mine + index
            index in mine -> emptySet()
            else -> setOf(index)
        }
        Bridge.votePoll(msg, poll, picked)
    }

    private fun showPollVotes(msg: MessageRow, poll: Poll) {
        io.execute {
            val names = contactNames()
            val lines = ArrayList<String>()
            for ((i, option) in poll.options.withIndex()) {
                val who = poll.votes.filter { i in it.value }.keys.map { voter ->
                    Bridge.db.reactorLabel(msg.chatId, names, voter)
                        .ifEmpty { getString(R.string.unknown_sender) }
                }
                lines.add("${option.replace('\n', ' ')} (${who.size})" + if (who.isEmpty()) "" else "\n" + who.joinToString("\n") { "   $it" })
            }
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                showDialog {
                    setTitle(msg.text)
                    setMessage(lines.joinToString("\n\n"))
                    setPositiveButton(android.R.string.ok, null)
                }
            }
        }
    }

    private fun showPollComposer() {
        val density = resources.displayMetrics.density
        val pad = (20 * density).toInt()
        val column = android.widget.LinearLayout(this)
        column.orientation = android.widget.LinearLayout.VERTICAL
        column.setPadding(pad, pad / 2, pad, 0)
        val question = android.widget.EditText(this)
        question.setHint(R.string.poll_question)
        question.inputType = android.text.InputType.TYPE_CLASS_TEXT or
            android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        column.addView(question)
        val options = android.widget.LinearLayout(this)
        options.orientation = android.widget.LinearLayout.VERTICAL
        column.addView(options)
        val multi = android.widget.CheckBox(this)
        multi.setText(R.string.poll_multiple)
        multi.isChecked = true
        fun addOption() {
            if (options.childCount >= Poll.MAX_OPTIONS) return
            val field = android.widget.EditText(this)
            field.hint = getString(R.string.poll_option, options.childCount + 1)
            field.inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            field.addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: android.text.Editable?) {
                    if (!s.isNullOrBlank() && options.getChildAt(options.childCount - 1) === field) addOption()
                }
            })
            options.addView(field)
        }
        addOption()
        addOption()
        column.addView(multi)
        val scroll = android.widget.ScrollView(this)
        scroll.addView(column)
        val dialog = showDialog {
            setTitle(R.string.attach_poll)
            setView(scroll)
            setPositiveButton(R.string.send, null)
            setNegativeButton(android.R.string.cancel, null)
        }
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val q = question.text.toString().trim()
            val opts = (0 until options.childCount)
                .map { (options.getChildAt(it) as android.widget.EditText).text.toString().trim() }
                .filter { it.isNotEmpty() }.map { it.replace('\n', ' ') }.distinct()
            when {
                q.isEmpty() -> question.error = getString(R.string.poll_need_question)
                opts.size < 2 -> Toast.makeText(this, R.string.poll_need_options, Toast.LENGTH_SHORT).show()
                else -> {
                    Bridge.sendPoll(chatId, q, opts, multi.isChecked)
                    dialog.dismiss()
                }
            }
        }
        question.requestFocus()
    }

    private fun saveSticker(msg: MessageRow) {
        io.execute {
            val file = File(msg.filePath)
            val ok = if (msg.msgType == "sticker") Stickers.save(this, file)
            else Stickers.import(this, Uri.fromFile(file))
            runOnUiThread {
                Toast.makeText(
                    this, if (ok) R.string.sticker_saved else R.string.sticker_save_failed,
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    private val stickerThumbs by lazy { newBitmapCache(32) }

    private fun showStickerPicker() {
        io.execute {
            val stickers = Bridge.db.stickers()
            runOnUiThread { if (!isFinishing) showStickerGrid(stickers) }
        }
    }

    private fun showStickerGrid(stickers: List<StickerRow>) {
        val density = resources.displayMetrics.density
        val cell = (76 * density).toInt()
        var dialog: AlertDialog? = null
        val grid = android.widget.GridView(this)
        grid.numColumns = android.widget.GridView.AUTO_FIT
        grid.columnWidth = cell
        grid.stretchMode = android.widget.GridView.STRETCH_COLUMN_WIDTH
        val pad = (8 * density).toInt()
        grid.setPadding(pad, pad, pad, pad)
        grid.adapter = object : android.widget.BaseAdapter() {
            override fun getCount() = stickers.size
            override fun getItem(position: Int) = stickers[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, convertView: android.view.View?, parent: android.view.ViewGroup): android.view.View {
                val frame = convertView as? android.widget.FrameLayout ?: android.widget.FrameLayout(this@ChatActivity).apply {
                    layoutParams = android.widget.AbsListView.LayoutParams(cell, cell)
                    addView(android.widget.ImageView(this@ChatActivity).apply {
                        setPadding(pad / 2, pad / 2, pad / 2, pad / 2)
                        scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                    }, android.widget.FrameLayout.LayoutParams(cell, cell))
                    addView(android.widget.TextView(this@ChatActivity).apply {
                        text = "★"
                        textSize = 12f
                        setTextColor(themeColor(R.attr.chatAccent))
                    })
                }
                val sticker = stickers[position]
                val image = frame.getChildAt(0) as android.widget.ImageView
                frame.getChildAt(1).visibility =
                    if (sticker.favorite) android.view.View.VISIBLE else android.view.View.GONE
                image.tag = sticker.path
                val cached = stickerThumbs.get(sticker.path)
                image.setImageBitmap(cached)
                if (cached == null) ImageLoader.decodeAsync(sticker.path, cell) { bmp ->
                    if (bmp == null) return@decodeAsync
                    stickerThumbs.put(sticker.path, bmp)
                    if (image.tag == sticker.path) image.setImageBitmap(bmp)
                }
                return frame
            }
        }
        grid.setOnItemClickListener { _, _, position, _ ->
            Bridge.sendSticker(chatId, stickers[position].path, replyTarget)
            if (replyTarget != null) clearComposeContext()
            dialog?.dismiss()
        }
        grid.setOnItemLongClickListener { _, _, position, _ ->
            val sticker = stickers[position]
            val items = arrayOf(
                getString(if (sticker.favorite) R.string.sticker_unfavorite else R.string.sticker_favorite),
                getString(R.string.delete),
            )
            showDialog {
                setItems(items) { _, which ->
                    io.execute {
                        if (which == 0) Bridge.db.setStickerFavorite(sticker.path, !sticker.favorite)
                        else Stickers.remove(sticker.path)
                        runOnUiThread {
                            dialog?.dismiss()
                            showStickerPicker()
                        }
                    }
                }
            }
            true
        }
        dialog = showDialog {
            setTitle(R.string.attach_sticker)
            if (stickers.isEmpty()) setMessage(R.string.sticker_empty) else setView(grid)
            setNeutralButton(R.string.sticker_import) { _, _ -> pickStickerImage.launch("image/*") }
            setNegativeButton(android.R.string.cancel, null)
        }
    }

    private fun showAttachMenu() {
        val pollOk = Bridge.canSendPoll(chatId)
        val items = listOfNotNull(
            getString(R.string.attach_file),
            getString(R.string.attach_location),
            getString(R.string.attach_contact),
            getString(R.string.attach_poll).takeIf { pollOk },
            getString(R.string.attach_sticker),
        ).toTypedArray()
        showDialog {
            setItems(items) { _, picked ->
                val which = if (!pollOk && picked >= 3) picked + 1 else picked
                when (which) {
                    0 -> pickFileFor(viewOnce = false)
                    1 -> sendCurrentLocation()
                    2 -> try {
                        pickContact.launch(PhoneBook.pickIntent())
                    } catch (e: Exception) {
                        Toast.makeText(
                            this@ChatActivity, R.string.contact_read_failed, Toast.LENGTH_SHORT
                        ).show()
                    }
                    3 -> showPollComposer()
                    4 -> showStickerPicker()
                }
            }
        }
    }

    private fun onContactPicked(uri: Uri) {
        io.execute {
            val picked = PhoneBook.read(this, uri)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (picked == null || picked.numbers.isEmpty()) {
                    Toast.makeText(this, R.string.contact_read_failed, Toast.LENGTH_SHORT).show()
                    return@runOnUiThread
                }
                Bridge.sendContact(chatId, picked.name, picked.numbers)
            }
        }
    }

    private fun sendCurrentLocation() {
        val fine = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        val coarse = checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        if (!fine && !coarse) {
            requestPermissions(
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
                3
            )
            return
        }
        acquireAndSendLocation(preciseAllowed = fine)
    }

    private fun acquireAndSendLocation(preciseAllowed: Boolean) {
        releaseLocationRequests()
        val lm = getSystemService(android.location.LocationManager::class.java)
        val providers = if (preciseAllowed) listOf(
            android.location.LocationManager.GPS_PROVIDER,
            android.location.LocationManager.NETWORK_PROVIDER,
        ) else listOf(android.location.LocationManager.NETWORK_PROVIDER)
        var last: android.location.Location? = null
        for (p in providers) {
            val loc = try { lm.getLastKnownLocation(p) } catch (e: Exception) { null }
            if (loc != null && (last == null || loc.time > last.time)) last = loc
        }
        val fresh = last
        if (fresh != null && System.currentTimeMillis() - fresh.time < 30_000) {
            Bridge.sendLocation(chatId, fresh.latitude, fresh.longitude)
            return
        }

        val enabled = providers.filter { p -> try { lm.isProviderEnabled(p) } catch (e: Exception) { false } }
        if (enabled.isEmpty()) {
            Toast.makeText(this, R.string.location_failed, Toast.LENGTH_SHORT).show()
            return
        }
        Toast.makeText(this, R.string.getting_location, Toast.LENGTH_SHORT).show()
        var done = false
        val timeout = Runnable {
            done = true
            releaseLocationRequests()
            Toast.makeText(this, R.string.location_failed, Toast.LENGTH_SHORT).show()
        }
        locationTimeout = timeout
        val onFix = fun(loc: android.location.Location?) {
            if (done || loc == null) return
            done = true
            main.removeCallbacks(timeout)
            locationTimeout = null
            releaseLocationRequests()
            Bridge.sendLocation(chatId, loc.latitude, loc.longitude)
        }
        for (p in enabled) requestSingleFix(lm, p, onFix)
        main.postDelayed(timeout, 25_000)
    }

    private val locationListeners = ArrayList<android.location.LocationListener>()
    private val locationCancels = ArrayList<android.os.CancellationSignal>()
    private var locationTimeout: Runnable? = null

    private fun releaseLocationRequests() {
        val lm = getSystemService(android.location.LocationManager::class.java)
        for (l in locationListeners) runCatching { lm.removeUpdates(l) }
        locationListeners.clear()
        for (c in locationCancels) runCatching { c.cancel() }
        locationCancels.clear()
        locationTimeout?.let { main.removeCallbacks(it) }
        locationTimeout = null
    }

    private fun requestSingleFix(
        lm: android.location.LocationManager, provider: String,
        onFix: (android.location.Location?) -> Unit,
    ) {
        try {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                val cancel = android.os.CancellationSignal()
                locationCancels.add(cancel)
                lm.getCurrentLocation(provider, cancel, mainExecutor) { onFix(it) }
            } else {
                val listener = object : android.location.LocationListener {
                    override fun onLocationChanged(location: android.location.Location) =
                        onFix(location)
                    override fun onProviderEnabled(provider: String) {}
                    override fun onProviderDisabled(provider: String) {}
                    @Deprecated("Deprecated in Java")
                    override fun onStatusChanged(p: String?, status: Int, extras: android.os.Bundle?) {}
                }
                locationListeners.add(listener)
                @Suppress("DEPRECATION")
                lm.requestSingleUpdate(provider, listener, mainLooper)
            }
        } catch (e: SecurityException) {
            onFix(null)
        }
    }

    private fun startActivitySafely(intent: Intent) {
        try {
            startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(this, R.string.no_app_for_file, Toast.LENGTH_SHORT).show()
        }
    }

    private fun prefetchLinkPreview(text: String) {
        if (text.isEmpty()) return
        previewProbe?.let { main.removeCallbacks(it) }
        val probe = Runnable { LinkPreview.prefetch(this, text) }
        previewProbe = probe
        main.postDelayed(probe, PREVIEW_PROBE_DELAY_MS)
    }

    private fun requestLinkPreview(url: String) {
        LinkPreview.request(this, url) {
            main.post {
                if (!isFinishing && !isDestroyed) adapter.onLinkPreviewReady(url)
            }
        }
    }

    private fun openLink(url: String) {
        if (offerJoinGroup(url)) return
        startActivitySafely(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    }

    private fun openLocation(msg: MessageRow) {
        val coords = msg.coordinates()
        if (coords.isEmpty()) return
        startActivitySafely(Intent(Intent.ACTION_VIEW, Uri.parse("geo:$coords?q=$coords")))
    }

    private fun cardLines(msg: MessageRow): List<String> =
        msg.text.substringBefore("\n\n").lines().filter { it.isNotBlank() }

    private fun cardPhones(msg: MessageRow): List<String> =
        cardLines(msg).drop(1).filter { PhoneBook.digitsOf(it).length >= 5 }

    private fun addContact(msg: MessageRow) {
        val name = cardLines(msg).firstOrNull() ?: return
        val intent = Intent(ContactsContract.Intents.Insert.ACTION)
        intent.type = ContactsContract.RawContacts.CONTENT_TYPE
        intent.putExtra(ContactsContract.Intents.Insert.NAME, name)
        val slots = listOf(
            ContactsContract.Intents.Insert.PHONE,
            ContactsContract.Intents.Insert.SECONDARY_PHONE,
            ContactsContract.Intents.Insert.TERTIARY_PHONE,
        )
        cardPhones(msg).take(slots.size).forEachIndexed { i, p -> intent.putExtra(slots[i], p) }
        startActivitySafely(intent)
    }

    private fun messageContact(msg: MessageRow) =
        ProtoPicker.pick(this) { proto -> messageContactVia(proto, msg) }

    private fun messageContactVia(proto: String, msg: MessageRow) {
        val account = Accounts.of(proto)
        val name = cardLines(msg).firstOrNull().orEmpty()
        val cardId = msg.fileId.takeIf { Accounts.ofChat(chatId).proto == proto }.orEmpty()
        val number = cardPhones(msg).firstOrNull()?.let { PhoneBook.normalize(it) }.orEmpty()
        if (cardId.isEmpty() && number.isEmpty()) {
            Toast.makeText(this, R.string.number_check_failed, Toast.LENGTH_SHORT).show()
            return
        }
        resolveThenOpen(0, {
            val id = account.chatIdForCardId(cardId)
                .ifEmpty { if (number.isEmpty()) "" else account.chatIdForNumber(number) }
            when {
                id == Bridge.NUMBER_LOOKUP_FAILED -> R.string.number_check_failed
                id.isEmpty() && number.isEmpty() -> R.string.number_check_failed
                id.isEmpty() -> account.notOnNetworkRes
                else -> id
            }
        }) { id ->
            Bridge.rememberContact(id, name)
            openChatScreen(id, name)
        }
    }

    private fun withResolvedSender(senderId: String, open: (String) -> Unit) {
        if (senderId.isEmpty() || senderId == Bridge.selfIdOf(chatId)) return
        Io.lookup.execute {
            val target = Bridge.resolveChatId(senderId)
            runOnUiThread { if (!isFinishing) open(target) }
        }
    }

    private fun openSenderInfo(msg: MessageRow) =
        withResolvedSender(msg.senderId) { openContactInfo(it, msg.senderName, fromSender = true) }

    private fun openContactInfo(id: String = chatId, name: String = chatDisplayName, fromSender: Boolean = false) {
        startActivity(
            Intent(this, ContactInfoActivity::class.java)
                .putExtra("chatId", id)
                .putExtra("chatName", name)
                .putExtra("fromSender", fromSender)
        )
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getStringExtra("chatId") == chatId) {
            intent.getStringExtra("jumpTo")?.let {
                pendingJumpId = it
                if (::adapter.isInitialized) consumePendingJump()
            }
            return
        }
        setIntent(intent)
        recreate()
    }

    private fun openDocument(msg: MessageRow) {
        if (!Bridge.fileOnDisk(msg)) {
            downloadWithToast(msg)
            return
        }
        openMediaFile(msg)
    }

    private fun openMediaFile(msg: MessageRow) {
        val (uri, mime) = providedFile(File(msg.filePath), "*/*") ?: run {
            Toast.makeText(this, R.string.no_app_for_file, Toast.LENGTH_SHORT).show()
            return
        }
        val intent = Intent(Intent.ACTION_VIEW)
        intent.setDataAndType(uri, mime)
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startActivitySafely(intent)
    }

    private fun downloadWithToast(msg: MessageRow) {
        val running = if (windowMode) msg.id in windowFetching
        else Bridge.isDownloading(msg.chatId, msg.id)
        if (windowMode) fetchWindowMedia(msg, userInitiated = true)
        else Bridge.downloadFile(msg, userInitiated = true)
        adapter.refreshDownloadState(messageList, msg.id)
        if (!running) Toast.makeText(this, R.string.downloading, Toast.LENGTH_SHORT).show()
    }

    private fun showActionDialog(
        actions: List<Pair<String, () -> Unit>>,
        titleRes: Int? = null,
        cancellable: Boolean = false,
        customTitle: android.view.View? = null,
        onChosen: () -> Unit = {},
    ): AlertDialog = actionsDialog(
        actions, titleRes?.let { getString(it) }, customTitle, cancellable = cancellable, onChosen = onChosen,
    ).show().tracked()

    private fun showMessageActions(msg: MessageRow) {
        val actions = ArrayList<Pair<String, () -> Unit>>()
        fun add(res: Int, action: () -> Unit) = actions.add(getString(res) to action)

        if (msg.msgType in SYSTEM_TYPES) {
            add(R.string.delete_for_me) { confirmDelete(listOf(msg), everyone = false) }
            add(R.string.select_message) { adapter.startSelection(msg) }
            showActionDialog(actions)
            return
        }
        val labelOnly = msg.isLabelOnly()

        if (msg.fromMe && msg.sendFailed) add(R.string.resend) { retrySend(msg) }
        add(R.string.reply) { startReply(msg) }
        if (msg.bodyText().isNotEmpty()) add(R.string.copy) { copyText(msg.bodyText()) }
        if (msg.msgType in FILE_TYPES) add(R.string.save_to_downloads) { saveToDownloads(msg) }
        if (msg.msgType in PICTURE_TYPES && Bridge.fileOnDisk(msg)) add(R.string.sticker_save) { saveSticker(msg) }
        if (msg.msgType != "" && msg.msgType != "poll" && !labelOnly) add(R.string.share) { shareMessage(msg) }
        msg.pollData?.let { poll ->
            if (Bridge.pollVotersVisible(chatId)) add(R.string.poll_view_votes) { showPollVotes(msg, poll) }
            if (!poll.closed && !msg.sendPending && Bridge.canClosePoll(msg)) {
                add(R.string.poll_close) {
                    confirm(getString(R.string.poll_close_confirm), null, R.string.poll_close) { Bridge.closePoll(msg) }
                        .tracked()
                }
            }
        }
        if (!labelOnly) add(R.string.forward) { pickForwardTarget(msg) }
        val captionEditable = msg.msgType in CAPTION_TYPES && msg.fileId.isNotEmpty() &&
            !msg.sendPending && !msg.sendFailed && !msg.captionLocked && Bridge.canEditCaption(msg)
        if (msg.fromMe && (msg.msgType == "" || captionEditable) && Bridge.canEdit(msg)) {
            add(R.string.edit) { startEdit(msg) }
        }
        add(R.string.select_message) { adapter.startSelection(msg) }
        if (canDeleteForEveryone(listOf(msg))) {
            add(R.string.delete_for_everyone) { confirmDelete(listOf(msg), everyone = true) }
        }
        add(R.string.delete_for_me) { confirmDelete(listOf(msg), everyone = false) }

        lateinit var dialog: AlertDialog
        dialog = showActionDialog(actions, customTitle = reactionBar(msg) { dialog.dismiss() })
        dialog.fitWidth()
    }

    private fun saveToDownloads(msg: MessageRow) {
        if (Bridge.stagedFileInUse(msg)) {
            Toast.makeText(this, R.string.still_sending, Toast.LENGTH_SHORT).show()
            return
        }
        if (!Bridge.fileOnDisk(msg)) {
            downloadWithToast(msg)
            return
        }
        val file = File(msg.filePath)
        val name = downloadFileName(msg)
        io.execute {
            val saved = copyToDownloads(file, name)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (saved != null) {
                    Toast.makeText(this, getString(R.string.saved_to_downloads, saved), Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, R.string.save_failed, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun downloadFileName(msg: MessageRow): String {
        val ext = File(msg.filePath).extension.lowercase()
        fun withExt(base: String) =
            if (ext.isEmpty() || base.endsWith(".$ext", ignoreCase = true)) base else "$base.$ext"
        val named = when (msg.msgType) {
            "document" -> msg.text
            "music" -> msg.fileName
            else -> ""
        }
        if (named.isNotBlank()) return withExt(safeDisplayFileName(named))
        val prefix = when {
            msg.msgType in PICTURE_TYPES -> "IMG"
            msg.msgType in VIDEO_TYPES || msg.msgType == "gif" -> "VID"
            else -> "AUD"
        }
        val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US)
            .format(java.util.Date(msg.timeSent * 1000))
        return withExt("${prefix}_$stamp")
    }

    private fun showReactionList(msg: MessageRow) {
        io.execute {
            val reactions = Bridge.reactionsOf(msg)
            val names = contactNames()
            val who = reactions.map { (senderId, _) ->
                if (isCountReactor(senderId)) ""
                else Bridge.db.reactorLabel(msg.chatId, names, senderId)
                    .ifEmpty { getString(R.string.unknown_sender) }
            }
            val lines = reactions.mapIndexed { i, (_, emoji) -> "$emoji   ${who[i]}".trimEnd() }
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                if (lines.isEmpty()) {
                    Toast.makeText(this, R.string.reactions_unavailable, Toast.LENGTH_SHORT).show()
                    return@runOnUiThread
                }
                showDialog {
                    setTitle(R.string.reactions)
                    setItems(lines.toTypedArray()) { _, which ->
                        openReactorChat(reactions[which].first, who[which])
                    }
                }
            }
        }
    }

    private fun openReactorChat(senderId: String, name: String) {
        if (senderId == chatId || isCountReactor(senderId)) return
        withResolvedSender(senderId) { openChatScreen(it, name) }
    }

    private fun reactionBar(msg: MessageRow, close: () -> Unit): android.view.View {
        val pad = reactionPad
        val row = android.widget.LinearLayout(this)
        row.orientation = android.widget.LinearLayout.HORIZONTAL
        row.gravity = android.view.Gravity.CENTER
        row.setPadding(pad, pad * 2, pad, pad)
        row.minimumHeight = sampleReaction().measuredHeight + pad * 3
        val scroller = android.widget.HorizontalScrollView(this)
        scroller.isFillViewport = true
        scroller.isHorizontalScrollBarEnabled = false
        scroller.addView(row)
        io.execute {
            val self = Bridge.selfIdOf(msg.chatId)
            val reactions = Bridge.reactionsOf(msg)
            val mine = reactions.firstOrNull { it.first == self }?.second
            val unknownMine = mine == null && reactions.any { isCountReactor(it.first) }
            val choices = Bridge.reactionChoices(msg).let { if (mine == null || mine in it) it else listOf(mine) + it }
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                for (emoji in choices) {
                    val tv = reactionView(emoji)
                    if (emoji == mine) {
                        tv.background = android.graphics.drawable.GradientDrawable().apply {
                            cornerRadius = pad * 3f
                            setColor(0x40808080)
                        }
                    }
                    tv.setOnClickListener {
                        Bridge.sendReaction(msg, if (emoji == mine) "" else emoji)
                        close()
                    }
                    row.addView(tv)
                }
                if (unknownMine) {
                    val clear = reactionView("✕")
                    clear.contentDescription = getString(R.string.remove_reaction)
                    clear.setOnClickListener {
                        Bridge.sendReaction(msg, "")
                        close()
                    }
                    row.addView(clear)
                }
            }
        }
        return scroller
    }

    private val reactionPad get() = (8 * resources.displayMetrics.density).toInt()

    private fun sampleReaction(): android.widget.TextView = reactionView(Bridge.DEFAULT_REACTIONS.first()).apply {
        val any = android.view.View.MeasureSpec.makeMeasureSpec(0, android.view.View.MeasureSpec.UNSPECIFIED)
        measure(any, any)
    }

    private fun reactionView(emoji: String): android.widget.TextView {
        val pad = reactionPad
        val tv = android.widget.TextView(this)
        tv.text = emoji
        tv.textSize = 20f
        tv.setPadding(pad, pad / 2, pad, pad / 2)
        return tv
    }

    private fun AlertDialog.fitWidth() {
        val list = listView ?: return
        val items = list.adapter ?: return
        val win = window ?: return
        val any = android.view.View.MeasureSpec.makeMeasureSpec(0, android.view.View.MeasureSpec.UNSPECIFIED)
        var textW = 0
        var row: android.view.View? = null
        for (i in 0 until items.count) {
            row = items.getView(i, row, list).also { it.measure(any, any) }
            textW = maxOf(textW, row.measuredWidth)
        }
        val barW = sampleReaction().measuredWidth * Bridge.DEFAULT_REACTIONS.size + reactionPad * 2
        val inset = android.graphics.Rect().also { win.decorView.background?.getPadding(it) }
        val width = (maxOf(textW + list.paddingLeft + list.paddingRight, barW) + inset.left + inset.right)
            .coerceAtMost(resources.displayMetrics.widthPixels * 9 / 10)
        win.setLayout(width, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    private fun restoreReply() {
        val id = Prefs.replyTo(this, chatId).ifEmpty { return }
        val chat = chatId
        io.execute {
            val msg = Bridge.db.messagesByIds(chat, listOf(id)).firstOrNull()
            runOnUiThread {
                if (isFinishing || chat != chatId || replyTarget != null || editTarget != null) return@runOnUiThread
                if (msg == null) Prefs.setReplyTo(this, chat, "") else startReply(msg, focus = false)
            }
        }
    }

    private fun startReply(msg: MessageRow, focus: Boolean = true) {
        editTarget = null
        replyTarget = msg
        val preview = Bridge.quotedPreview(msg)
        contextBar.visibility = android.view.View.VISIBLE
        if (focus) focusComposer()
        if (msg.fromMe) {
            contextText.text = getString(R.string.replying_to, getString(R.string.you), preview)
            return
        }
        contextText.text = getString(
            R.string.replying_to, senderLabel(emptyMap(), msg.senderId, msg.senderName), preview
        )
        io.execute {
            val name = Bridge.db.contactName(msg.senderId)
                ?.let { mapOf(msg.senderId to it) } ?: emptyMap()
            val who = senderLabel(name, msg.senderId, msg.senderName)
            runOnUiThread {
                if (isFinishing || replyTarget?.id != msg.id) return@runOnUiThread
                contextText.text = getString(R.string.replying_to, who, preview)
            }
        }
    }

    private fun startEdit(msg: MessageRow) {
        replyTarget = null
        draftBeforeEdit = input.text.toString()
        editTarget = msg
        contextText.text = getString(R.string.editing_message)
        contextBar.visibility = android.view.View.VISIBLE
        input.setText(msg.text)
        input.setSelection(input.text.length)
        focusComposer()
    }

    private var pendingShowKeyboard = false

    private fun focusComposer() {
        input.requestFocus()
        if (hasWindowFocus()) showKeyboard() else pendingShowKeyboard = true
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && pendingShowKeyboard) {
            pendingShowKeyboard = false
            input.post { showKeyboard() }
        }
        if (!hasFocus && ownDialogs == 0) captureRecordingAsPending()
    }

    private var ownDialogs = 0

    private val recheckFocus = Runnable {
        if (ownDialogs == 0 && !hasWindowFocus()) captureRecordingAsPending()
    }

    private fun ownWindowClosed() {
        ownDialogs--
        if (recorder == null) return
        main.removeCallbacks(recheckFocus)
        main.postDelayed(recheckFocus, FOCUS_RECHECK_MS)
    }

    private fun <D : android.app.Dialog> D.tracked(): D {
        ownDialogs++
        setOnDismissListener { ownWindowClosed() }
        return this
    }

    private fun showDialog(build: AlertDialog.Builder.() -> Unit): AlertDialog =
        AlertDialog.Builder(this).apply(build).show().tracked()

    private fun showPopup(popup: android.widget.PopupMenu) {
        popup.setOnDismissListener { ownWindowClosed() }
        popup.show()
        ownDialogs++
    }

    private fun showKeyboard(target: android.view.View = input) {
        val imm = getSystemService(android.view.inputmethod.InputMethodManager::class.java)
        imm.showSoftInput(target, 0)
    }

    private fun hideKeyboard(target: android.view.View = input) {
        val imm = getSystemService(android.view.inputmethod.InputMethodManager::class.java)
        imm.hideSoftInputFromWindow(target.windowToken, 0)
    }

    private var draftBeforeEdit: String? = null

    private fun cancelComposeContext() {
        if (editTarget != null) {
            input.setText(draftBeforeEdit.orEmpty())
            input.setSelection(input.text.length)
        }
        clearComposeContext()
    }

    private fun clearComposeContext() {
        draftBeforeEdit = null
        replyTarget = null
        editTarget = null
        contextBar.visibility = android.view.View.GONE
    }

    private fun warnIfSending(msgs: List<MessageRow>): Boolean {
        if (msgs.none { Bridge.isSending(it) }) return false
        Toast.makeText(this, R.string.still_sending, Toast.LENGTH_SHORT).show()
        return true
    }

    private fun canDeleteForEveryone(msgs: List<MessageRow>): Boolean {
        val rest = msgs.filterNot { Bridge.isCancelable(it) }
        return rest.isNotEmpty() && rest.all { Bridge.canDeleteForEveryone(it) && !it.sendFailed }
    }

    private fun deleteSelected(msgs: List<MessageRow>, onDone: () -> Unit) {
        if (!canDeleteForEveryone(msgs)) {
            confirmDelete(msgs, everyone = false, onDone = onDone)
            return
        }
        showActionDialog(
            listOf(
                getString(R.string.delete_for_everyone) to { confirmDelete(msgs, everyone = true, onDone = onDone) },
                getString(R.string.delete_for_me) to { confirmDelete(msgs, everyone = false, onDone = onDone) },
            ),
            R.string.delete_message, cancellable = true,
        )
    }

    private fun confirmDelete(all: List<MessageRow>, everyone: Boolean, onDone: () -> Unit = {}) {
        val (sending, msgs) = all.partition { Bridge.isCancelable(it) }
        if (msgs.isEmpty()) {
            for (m in sending) Bridge.cancelSend(m)
            onDone()
            return
        }
        fun whenUnchanged(action: (List<MessageRow>) -> Unit): () -> Unit = {
            val chat = chatId
            io.execute {
                val fresh = Bridge.db.messagesByIds(chat, msgs.map { it.id })
                val failed = msgs.associate { it.id to it.sendFailed }
                runOnUiThread {
                    if (fresh.size != msgs.size || fresh.any { failed[it.id] != it.sendFailed }) {
                        Toast.makeText(this, R.string.still_sending, Toast.LENGTH_SHORT).show()
                    } else if (!warnIfSending(fresh)) {
                        for (m in sending) Bridge.cancelSend(m)
                        action(fresh)
                        onDone()
                    }
                }
            }
        }
        val forEveryone = everyone
        val title = if (all.size == 1) {
            getString(if (forEveryone) R.string.delete_for_everyone_title else R.string.delete_for_me_title)
        } else {
            resources.getQuantityString(
                if (forEveryone) R.plurals.delete_messages_for_everyone else R.plurals.delete_messages_for_me,
                all.size, all.size,
            )
        }
        val action = whenUnchanged { fresh ->
            if (forEveryone) for (m in fresh) Bridge.deleteForEveryone(m.chatId, m.id)
            else Bridge.deleteForMe(fresh)
        }
        confirm(title, null, R.string.delete) { action() }.tracked()
    }

    private fun shareMessage(msg: MessageRow) {
        if (msg.msgType == "location") {
            val coords = msg.coordinates()
            shareText(listOf(msg.text, coords, MAP_LINK_PREFIX + coords).filter { it.isNotEmpty() }.joinToString("\n"))
            return
        }
        if (msg.msgType == "" || msg.msgType == "contact") {
            shareText(msg.text)
            return
        }
        if (Bridge.stagedFileInUse(msg)) {
            Toast.makeText(this, R.string.still_sending, Toast.LENGTH_SHORT).show()
            return
        }
        if (!Bridge.fileOnDisk(msg)) {
            downloadWithToast(msg)
            return
        }
        val caption = if (msg.msgType in PICTURE_TYPES) msg.text else ""
        if (!shareFile(File(msg.filePath), "*/*", caption)) {
            Toast.makeText(this, R.string.share_failed, Toast.LENGTH_SHORT).show()
        }
    }

    private fun copyText(text: String) {
        copyToClipboard("message", text, R.string.copied)
    }

    private fun pickForwardTarget(msg: MessageRow) {
        showForwardPicker { targets -> forwardMessagesToTargets(listOf(msg), targets) }
    }

    private fun showForwardPicker(onPick: (List<String>) -> Unit) {
        io.execute {
            val (labels, ids) = targetChoices()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (ids.isEmpty()) {
                    Toast.makeText(this, R.string.no_targets, Toast.LENGTH_SHORT).show()
                    return@runOnUiThread
                }
                showTargetPicker(R.string.forward_to, labels, ids) { onPick(it) }.tracked()
            }
        }
    }

    private var actionMode: androidx.appcompat.view.ActionMode? = null

    private fun onSelectionChanged() {
        val count = adapter.selectedCount()
        if (count == 0) {
            actionMode?.finish()
            return
        }
        if (actionMode == null) actionMode = startSupportActionMode(selectionCallback)
        actionMode?.title = count.toString()
        actionMode?.invalidate()
    }

    private val selectionCallback = object : androidx.appcompat.view.ActionMode.Callback {
        override fun onCreateActionMode(mode: androidx.appcompat.view.ActionMode, menu: android.view.Menu): Boolean {
            menu.add(0, M_FORWARD, 0, R.string.forward).apply {
                setIcon(R.drawable.ic_forward)
                setShowAsAction(android.view.MenuItem.SHOW_AS_ACTION_ALWAYS)
            }
            menu.add(0, M_COPY, 1, R.string.copy).apply {
                setIcon(R.drawable.ic_copy)
                setShowAsAction(android.view.MenuItem.SHOW_AS_ACTION_ALWAYS)
            }
            menu.add(0, M_DELETE, 2, R.string.delete).apply {
                setIcon(R.drawable.ic_delete)
                setShowAsAction(android.view.MenuItem.SHOW_AS_ACTION_ALWAYS)
            }
            return true
        }

        override fun onPrepareActionMode(mode: androidx.appcompat.view.ActionMode, menu: android.view.Menu): Boolean {
            return false
        }

        override fun onActionItemClicked(mode: androidx.appcompat.view.ActionMode, item: android.view.MenuItem): Boolean {
            val msgs = adapter.selectedMessages()
            if (msgs.isEmpty()) return false
            when (item.itemId) {
                M_FORWARD -> forwardSelected(msgs)
                M_COPY -> { copySelected(msgs); mode.finish() }
                M_DELETE -> deleteSelected(msgs) { actionMode?.finish() }
            }
            return true
        }

        override fun onDestroyActionMode(mode: androidx.appcompat.view.ActionMode) {
            actionMode = null
            adapter.clearSelection()
        }
    }

    private fun copySelected(msgs: List<MessageRow>) {
        val text = msgs.map { it.bodyText() }.filter { it.isNotEmpty() }.joinToString("\n")
        if (text.isNotEmpty()) copyToClipboard("messages", text, R.string.copied)
        else Toast.makeText(this, R.string.nothing_to_copy, Toast.LENGTH_SHORT).show()
    }

    private fun forwardSelected(msgs: List<MessageRow>) {
        if (msgs.all { it.isLabelOnly() || it.msgType in SYSTEM_TYPES }) {
            Toast.makeText(this, R.string.nothing_to_forward, Toast.LENGTH_SHORT).show()
            return
        }
        showForwardPicker { targets ->
            forwardMessagesToTargets(msgs, targets)
            actionMode?.finish()
        }
    }

    private fun forwardMessagesToTargets(msgs: List<MessageRow>, targets: List<String>) {
        if (targets.isEmpty() || msgs.isEmpty()) return
        val ready = ArrayList<MessageRow>()
        var stillSending = false
        for (msg in msgs) {
            if (msg.isLabelOnly() || msg.msgType in SYSTEM_TYPES) continue
            if (msg.msgType in FILE_TYPES && Bridge.stagedFileInUse(msg)) {
                stillSending = true
                continue
            }
            ready.add(msg)
        }
        if (ready.isNotEmpty()) Bridge.forwardMessages(targets, ready) {}
        val toastRes = when {
            ready.isNotEmpty() -> R.string.forwarded
            stillSending -> R.string.still_sending
            else -> R.string.nothing_to_forward
        }
        Toast.makeText(this, toastRes, Toast.LENGTH_SHORT).show()
    }
}

package org.unichat.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log

import org.unichat.wmbridge.Wmbridge
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

object Bridge : BridgeListener {

    interface UiListener {
        fun onChatsChanged() {}
        fun onContactsChanged() {}
        fun onMessagesChanged(chatId: String, rowIds: Set<String>? = null) {}
        fun onChatMerged(fromId: String, toId: String) {}
        fun onAccountState(proto: String, state: String) {}
        fun onQrCode(proto: String, code: String) {}
        fun onPairCode(code: String) {}
        fun onPairError(proto: String, code: String) {}
        fun onSyncProgress(progress: Int) {}
        fun onDownloadProgress(chatId: String, msgId: String, done: Long, total: Long) {}
        fun onChatState(chatId: String, state: String) {}
        fun onPresence(userId: String, isOnline: Boolean, lastSeen: Long) {}
        fun onChatSyncProgress(chatId: String, progress: Int) {}
        fun onChatExportProgress(chatId: String, fetched: Int) {}
        fun onChatExportDone(chatId: String, messages: Int, complete: Boolean, success: Boolean) {}
        fun onSeekResult(chatId: String, msgId: String, found: Boolean) {}
        fun onTgAuth(state: String, message: String) {}
        fun onFullSyncProgress(proto: String) {}
    }

    private const val TAG = "UniChat"

    @Volatile private var connId: Long = -1

    private val wa get() = Rpc.wa(connId)

    private fun waCall(method: String, vararg p: Pair<String, Any?>): Rpc.Reply =
        if (connId < 0) Rpc.Reply(null, "offline", "") else Rpc.call(wa, method, Rpc.params(*p))

    private fun waOk(method: String, vararg p: Pair<String, Any?>) = waCall(method, *p).ok

    private fun mediaInfo(fileId: String) = Rpc.call(Rpc.SIGNAL, "media_info", Rpc.params("handle" to fileId)).obj
    @Volatile private var appContext: Context? = null
    @Volatile var activeChatId: String = ""
    @Volatile lateinit var db: Db
        private set
    @Volatile var state: String = "disconnected"
        private set
    @Volatile var syncProgress: Int = -1
        private set

    private val executor = Executors.newSingleThreadExecutor()
    private val sgExecutor = Executors.newSingleThreadExecutor()
    private val mediaExecutor = Executors.newFixedThreadPool(2)
    // Downloads occupy mediaExecutor for their whole run, so a cancel queued
    // there waits for the transfer it is meant to stop.
    private val cancelExecutor = Executors.newSingleThreadExecutor()
    private val lookupExecutor = Executors.newFixedThreadPool(2)
    private val notifyExecutor = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<UiListener>()
    private val downloading: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private val historyExhausted = CopyOnWriteArraySet<String>()
    private const val HISTORY_PAGE = 100L
    const val HISTORY_TIMEOUT_MS = 30_000L
    private const val INITIAL_HISTORY_MIN = 60
    private const val REFETCH_BATCH = 50
    private const val RESEND_GAP_DELAY_MS = 3_000L

    private data class ChatStateInfo(val state: String, val actorName: String, val actorCount: Int)
    private val chatStates = ConcurrentHashMap<String, ChatStateInfo>()
    private data class ActorState(val state: String, val name: String)
    private val chatActors = HashMap<String, LinkedHashMap<String, ActorState>>()
    private val online = ConcurrentHashMap<String, Boolean>()
    private val lastSeen = ConcurrentHashMap<String, Long>()

    fun chatState(chatId: String): String? = chatStates[chatId]?.state
    fun chatStateName(chatId: String): String? = chatStates[chatId]?.actorName
    fun chatStateActorCount(chatId: String): Int = chatStates[chatId]?.actorCount ?: 0
    fun isOnline(userId: String): Boolean = online[userId] == true
    fun lastSeenOf(userId: String): Long = lastSeen[userId] ?: 0L

    fun presenceLine(ctx: Context, chatId: String): String? = when {
        isOnline(chatId) -> ctx.getString(R.string.online)
        lastSeenOf(chatId) > 0 -> ctx.getString(
            R.string.last_seen, TimeFormat.compactWithTime(ctx, lastSeenOf(chatId))
        )
        lastSeenApproxOf(chatId) != 0 -> ctx.getString(lastSeenApproxOf(chatId))
        else -> null
    }

    fun lastSeenApproxOf(userId: String): Int = lastSeenApprox[userId] ?: 0

    private val lastSeenApprox = ConcurrentHashMap<String, Int>()

    internal fun postPresenceApprox(userId: String, labelRes: Int) {
        if (labelRes == 0) lastSeenApprox.remove(userId) else lastSeenApprox[userId] = labelRes
        notifyUi { it.onPresence(userId, isOnline(userId), lastSeenOf(userId)) }
    }

    private val changedChats = HashMap<String, MutableSet<String>?>()
    private var chatsChanged = false
    private var contactsChanged = false
    private var notifyPending = false

    fun warmUp(context: Context) {
        if (connId >= 0 || warmingUp) return
        warmingUp = true
        val ctx = context.applicationContext
        Thread({ init(ctx) }, "bridge-init").start()
    }

    @Volatile private var warmingUp = false

    private val runningJobs = ConcurrentHashMap.newKeySet<String>()

    private fun retypeOnce(ctx: Context, key: String, msgType: String, find: () -> List<Retype>?) {
        if (Prefs.jobDone(ctx, key) || !runningJobs.add(key)) return
        Thread({
            try {
                val rows = find() ?: return@Thread
                db.setMsgTypes(rows, msgType)
                Prefs.setJobDone(ctx, key)
                if (rows.isEmpty()) return@Thread
                for (chatId in rows.mapTo(HashSet()) { it.chatId }) notifyChat(chatId)
                notifyChatsChanged()
            } finally {
                runningJobs.remove(key)
            }
        }, key).start()
    }

    private fun waGifs(): List<Retype>? {
        val out = ArrayList<Retype>()
        for ((chatId, id, fileId) in db.waVideoFileIds()) {
            val info = mediaInfo(fileId) ?: return null
            if (info.optBoolean("gif")) out += Retype(chatId, id)
        }
        return out
    }

    private fun storedMusic(): List<Retype>? {
        val out = ArrayList<Retype>()
        for ((chatId, id, fileId) in db.storedAudio()) {
            val info = mediaInfo(fileId) ?: return null
            if (!info.optBoolean("voice", true)) {
                out += Retype(
                    chatId, id, if (fileId.startsWith("aud:")) "" else null,
                    info.optString("file_name"), info.optInt("duration_s"),
                )
            }
        }
        return out
    }

    private fun tgMusic(): List<Retype>? {
        val out = ArrayList<Retype>()
        for ((chatId, ids) in db.tgDocumentIds().groupBy({ it.first }, { it.second })) {
            for (chunk in ids.chunked(100)) {
                out += Tg.musicRows(chatId, chunk) ?: return null
            }
        }
        return out
    }

    internal fun onTgReady(ctx: Context) = retypeOnce(ctx, Prefs.JOB_TG_MUSIC, "music", ::tgMusic)
    private var pendingSwept = false

    @Synchronized
    fun init(context: Context): Boolean {
        if (connId >= 0) return true
        val appContext = context.applicationContext
        this.appContext = appContext
        AudioPlayer.init(appContext)
        Notifications.ensureChannel(appContext)
        db = Db(appContext)
        db.clearStaleDownloads()
        if (!pendingSwept) {
            pendingSwept = true
            db.failStalePending()
        }
        Tg.init(appContext)
        val dataDir = appContext.filesDir.absolutePath + "/wm"
        connId = Wmbridge.init(dataDir, this)
        if (connId >= 0) {
            AudioPlayer.onCompleted = { _, chatId, msgId ->
                if (Prefs.flag(appContext, Prefs.AUTOPLAY_VOICE)) chainNextVoice(chatId, msgId)
                else endChain(chatId, msgId)
            }
            AudioPlayer.onPlayStarted = { _, chatId, msgId -> markVoicePlayed(chatId, msgId) }
            AudioPlayer.onSessionEnded = { disarmAutoPlay() }
            executor.execute { cleanStaleCache(appContext) }
            retypeOnce(appContext, Prefs.JOB_WA_GIFS, "gif", ::waGifs)
            retypeOnce(appContext, Prefs.JOB_MUSIC, "music", ::storedMusic)
        }
        return connId >= 0
    }

    @Volatile private var autoPlayKey: String? = null

    private fun endChain(playingChatId: String = "", playingMsgId: String = "") = main.post {
        when {
            !AudioPlayer.hasCurrent -> AudioPlayer.endSession()
            AudioPlayer.currentChatId == playingChatId &&
                AudioPlayer.currentMsgId == playingMsgId -> AudioPlayer.stop()
        }
    }

    private val autoPlayTimeout = Runnable {
        if (autoPlayKey != null) {
            disarmAutoPlay()
            endChain()
        }
    }

    private fun disarmAutoPlay() {
        autoPlayKey = null
        main.removeCallbacks(autoPlayTimeout)
    }

    private fun chainNextVoice(chatId: String, finishedMsgId: String) {
        if (chatId.isEmpty() || connId < 0) { endChain(chatId, finishedMsgId); return }
        executor.execute {
            val next = db.nextAudioMessage(chatId, finishedMsgId)
            if (next == null) {
                endChain(chatId, finishedMsgId)
                return@execute
            }
            val (path, status) = db.fileState(next.chatId, next.id)
            if (status >= 2 && path.isNotEmpty()) {
                playChained(path, chatId, next.id)
            } else {
                autoPlayKey = next.chatId + "/" + next.id
                main.postDelayed(autoPlayTimeout, 15_000)
                if (!downloadFile(next)) {
                    main.post { disarmAutoPlay() }
                    endChain(chatId, finishedMsgId)
                }
            }
        }
    }

    private fun markVoicePlayed(chatId: String, msgId: String) {
        if (chatId.isEmpty() || msgId.isEmpty()) return
        executor.execute {
            val msg = db.audioMessage(chatId, msgId) ?: return@execute
            if (msg.fromMe || msg.played || msg.msgType !in PLAYABLE_TYPES) return@execute
            db.setPlayed(chatId, msg.id)
            proto(chatId).markVoicePlayed(msg)
            notifyChat(chatId)
        }
    }

    fun playPauseVoice(msg: MessageRow) {
        disarmAutoPlay()
        AudioPlayer.playPause(msg.filePath, msg.chatId, msg.id)
    }

    private fun playChained(path: String, chatId: String, msgId: String) = main.post {
        if (AudioPlayer.sessionActive) AudioPlayer.play(path, chatId, msgId)
    }

    fun skipToNextVoice() {
        val msgId = AudioPlayer.currentMsgId
        if (msgId.isEmpty()) return
        chainNextVoice(AudioPlayer.currentChatId, msgId)
    }

    fun hasSession(): Boolean = waCall("has_session").obj?.optBoolean("linked") == true

    fun hasAnySession(): Boolean = Accounts.ALL.any { it.isLinked() }

    private fun isTg(chatId: String) = Tg.isTgId(chatId)

    private interface Protocol {
        fun sendText(
            chatId: String, msgId: String, text: String, quoted: MessageRow?,
            mentions: List<Mention>,
        ): String
        fun sendImage(
            chatId: String, msgId: String, path: String, caption: String, quoted: MessageRow?,
            viewOnce: Boolean,
        ): String
        fun sendVideo(
            chatId: String, msgId: String, path: String, caption: String, quoted: MessageRow?,
            viewOnce: Boolean,
        ): String
        fun sendGif(
            chatId: String, msgId: String, path: String, caption: String, quoted: MessageRow?,
        ): String
        fun sendAudio(
            chatId: String, msgId: String, path: String, seconds: Int, quoted: MessageRow?,
            waveform: ByteArray, viewOnce: Boolean,
        ): String
        fun sendDocument(
            chatId: String, msgId: String, path: String, name: String, mime: String,
            quoted: MessageRow?, caption: String = "",
        ): String
        fun sendLocation(chatId: String, msgId: String, latitude: Double, longitude: Double): String
        fun sendContact(chatId: String, msgId: String, name: String, numbers: List<String>): String
        val gifAsVideo: Boolean get() = false
        fun embeddedWaveform(msg: MessageRow): ByteArray? = fileIdWaveform(msg)
        fun canReuseMedia(target: String, source: MessageRow): Boolean = false
        fun forwardMedia(target: String, msgId: String, source: MessageRow): String = ""

        fun newMessageId(): String

        val ackOnSend: Boolean

        val connected: Boolean

        fun edit(msg: MessageRow, newText: String, mentions: List<Mention>): Boolean

        fun canEditCaption(msg: MessageRow): Boolean = true
        val editWindowSeconds: Long
        val revokeWindowSeconds: Long

        fun deleteForEveryone(chatId: String, msgId: String)
        fun deleteForMe(chatId: String, msgs: List<MessageRow>)
        fun deleteChat(chatId: String, deleteMedia: Boolean, recent: List<MessageRow>)
        fun leaveChat(chatId: String, done: (Boolean) -> Unit)
        fun react(msg: MessageRow, emoji: String)

        fun setMuted(chatId: String, muted: Boolean)
        fun setArchived(chatId: String, archived: Boolean): Boolean = true
        fun setPinned(chatId: String, pinned: Boolean): Boolean = true
        fun markChatRead(chatId: String)
        fun reportVisible(chatId: String, msgIds: List<String>) {}
        fun markVoicePlayed(msg: MessageRow)
        fun openChat(chatId: String) {}
        fun closeChat(chatId: String) {}
        fun subscribePresence(userId: String) {}
        fun canPost(chatId: String): Boolean = true

        fun requestInitialHistory(chatId: String)
        fun requestHistoryPage(chatId: String)
        fun isHistoryExhausted(chatId: String): Boolean
        fun seekMessage(chatId: String, target: String, maxPages: Int)
        fun syncAllHistory(chatId: String): Boolean
        val canSyncAllHistory: Boolean get() = true
        fun syncAllProgress(chatId: String): Int
        fun exportChat(chatId: String, uri: android.net.Uri): Boolean
        fun exportProgress(chatId: String): Int

        fun startDownload(msg: MessageRow): Boolean
        fun cancelDownload(msg: MessageRow)
        fun fileSize(msg: MessageRow): Long
        fun avatarPath(chatId: String, big: Boolean, cachedOnly: Boolean): String

        val consumesStagingInput: Boolean

        fun searchServer(chatId: String, query: String, fromMessageId: Long): Tg.SearchPage? = null
        fun searchContext(chatId: String, msgId: String): List<MessageRow> = emptyList()
        fun searchSlice(chatId: String, msgId: String, newer: Boolean): List<MessageRow> = emptyList()
        fun chatPhotos(chatId: String, msgId: String, newer: Boolean?): List<MessageRow> = emptyList()
        fun searchMedia(chatId: String, msgId: String): String = ""

        fun reactionSenders(msg: MessageRow): List<Pair<String, String>>? = null
        fun reactionChoices(msg: MessageRow): List<String>? = null

        fun viewOnceKinds(chatId: String): Set<String>

        fun groupMembers(chatId: String): List<GroupMember> = groupDetails(chatId)?.members.orEmpty()
        fun peerInfo(chatId: String): PeerInfo = PeerInfo("", "", "")

        fun sendPoll(
            chatId: String, msgId: String, question: String, options: List<String>, multi: Boolean,
        ): String = ""
        fun sendSticker(chatId: String, msgId: String, path: String, quoted: MessageRow?): String =
            sendImage(chatId, msgId, path, "", quoted, false)
        fun votePoll(msg: MessageRow, poll: Poll, picked: Set<Int>, stamp: Long): Boolean = false
        fun canSendPoll(chatId: String): Boolean = true
        fun voteStamp(msg: MessageRow): Long = System.currentTimeMillis() / 1000
        fun canClosePoll(msg: MessageRow): Boolean = false
        fun closePoll(msg: MessageRow): Boolean = false
        val pollVotersVisible: Boolean get() = true

        fun groupDetails(chatId: String): GroupDetails? = null
        fun createGroup(name: String, memberIds: List<String>): String = ""
        fun changeMembers(chatId: String, ids: List<String>, change: MemberChange): List<String>? = null
        fun setGroupName(chatId: String, name: String): Boolean = false
        fun setGroupDescription(chatId: String, text: String): Boolean = false
        fun setGroupPhoto(chatId: String, jpegPath: String): Boolean = false
        fun setGroupFlag(chatId: String, flag: GroupFlag, on: Boolean): Boolean = false
        fun inviteLink(chatId: String, reset: Boolean): String = ""
        fun disableInviteLink(chatId: String): Boolean = false
        val inviteLinkOptional: Boolean get() = false
        fun linkPreview(link: String): GroupLink? = null
        fun joinByLink(link: String): JoinResult = JoinResult.Failed
        val groupPhotoSupported: Boolean get() = false
        fun canAddToGroup(id: String): Boolean = true
    }

    private fun memberName(names: Map<String, String>, chatId: String, id: String): String =
        names[chatId]?.takeIf { it.isNotEmpty() }
            ?: names[id]?.takeIf { it.isNotEmpty() }
            ?: if (isPhoneId(chatId)) phoneLabel(chatId) else chatId.substringBefore("@").removePrefix(Signal.PREFIX)

    private fun parseGroup(reply: Rpc.Reply): GroupDetails? {
        val json = reply.obj?.toString() ?: return null
        val names = db.contactNames()
        return Groups.parse(json) { chat, id -> memberName(names, chat, id) }
    }

    private fun protoExecutor(chatId: String) =
        if (Signal.isSgId(chatId)) sgExecutor else executor

    private val sgExporting = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private val WA_VIEW_ONCE = setOf("image", "video", "audio")
    private val SG_VIEW_ONCE = setOf("image", "video")
    private val TG_VIEW_ONCE = setOf("image", "video", "audio")

    private fun proto(chatId: String): Protocol = transport(Accounts.ofChat(chatId).proto)

    private fun transport(protoName: String): Protocol = when (protoName) {
        ProtoPicker.TG -> TgTransport
        ProtoPicker.SG -> SgTransport
        else -> WaTransport
    }

    private object SgTransport : Protocol {
        override fun sendText(
            chatId: String, msgId: String, text: String, quoted: MessageRow?,
            mentions: List<Mention>,
        ): String = Signal.sendText(chatId, msgId, text, quoted, mentions)

        override fun sendImage(
            chatId: String, msgId: String, path: String, caption: String, quoted: MessageRow?,
            viewOnce: Boolean,
        ): String =
            Signal.sendAttachment(chatId, msgId, path, caption, mimeOfPath(path, "image/jpeg"), viewOnce = viewOnce)
        override fun sendVideo(
            chatId: String, msgId: String, path: String, caption: String, quoted: MessageRow?,
            viewOnce: Boolean,
        ): String =
            Signal.sendAttachment(chatId, msgId, path, caption, mimeOfPath(path, "video/mp4"), viewOnce = viewOnce)
        override fun sendGif(
            chatId: String, msgId: String, path: String, caption: String, quoted: MessageRow?,
        ): String = Signal.sendAttachment(
            chatId, msgId, path, caption, mimeOfPath(path, "video/mp4"), gif = true,
        )
        override fun sendAudio(
            chatId: String, msgId: String, path: String, seconds: Int, quoted: MessageRow?,
            waveform: ByteArray, viewOnce: Boolean,
        ): String = Signal.sendAttachment(
            chatId, msgId, path, "", mimeOfPath(path, "audio/aac"), voiceNote = true,
            waveform = waveform, seconds = seconds,
        )
        override fun sendDocument(
            chatId: String, msgId: String, path: String, name: String, mime: String,
            quoted: MessageRow?, caption: String,
        ): String = Signal.sendAttachment(
            chatId, msgId, path, caption, mime.ifEmpty { "application/octet-stream" }
        )
        override fun sendLocation(
            chatId: String, msgId: String, latitude: Double, longitude: Double,
        ): String = Signal.sendLocation(chatId, msgId, latitude, longitude)

        override fun sendContact(
            chatId: String, msgId: String, name: String, numbers: List<String>,
        ): String = Signal.sendContact(chatId, msgId, name, numbers)

        override val connected get() = Signal.state != "disconnected"

        override fun newMessageId(): String {
            while (true) {
                val prev = sgLastStamp.get()
                val next = maxOf(System.currentTimeMillis(), prev + 1)
                if (sgLastStamp.compareAndSet(prev, next)) return next.toString()
            }
        }

        override val ackOnSend = true

        override fun edit(msg: MessageRow, newText: String, mentions: List<Mention>) =
            Signal.edit(msg.chatId, msg.id, newText, msg.fileId, mentions)

        override fun canEditCaption(msg: MessageRow) =
            msg.id.toLongOrNull() != null
        override val editWindowSeconds get() = Signal.windowSeconds
        override val revokeWindowSeconds get() = Signal.windowSeconds

        override fun deleteForEveryone(chatId: String, msgId: String) = Signal.delete(chatId, msgId)
        override fun deleteForMe(chatId: String, msgs: List<MessageRow>) {
            val synced = msgs.filter(::syncsDeleteForMe)
            if (synced.isNotEmpty()) Signal.deleteForMe(chatId, synced)
        }

        override fun deleteChat(chatId: String, deleteMedia: Boolean, recent: List<MessageRow>) =
            Signal.deleteChat(chatId, recent)
        override fun leaveChat(chatId: String, done: (Boolean) -> Unit) = Signal.leaveGroup(chatId, done)
        override fun react(msg: MessageRow, emoji: String) = Signal.react(msg, emoji)

        override fun setMuted(chatId: String, muted: Boolean) {
            if (db.setMuted(chatId, muted)) notifyChatsChanged()
        }
        override fun markChatRead(chatId: String) = Signal.markChatRead(chatId)
        override fun markVoicePlayed(msg: MessageRow) {}
        override fun closeChat(chatId: String) = Signal.setTyping(chatId, false)

        override fun requestInitialHistory(chatId: String) {}
        override fun requestHistoryPage(chatId: String) {}
        override fun isHistoryExhausted(chatId: String) = true
        override fun seekMessage(chatId: String, target: String, maxPages: Int) {}
        override fun syncAllHistory(chatId: String) = false
        override val canSyncAllHistory get() = false
        override fun syncAllProgress(chatId: String) = -1
        override fun exportChat(chatId: String, uri: android.net.Uri): Boolean {
            if (!sgExporting.add(chatId)) return false
            mediaExecutor.execute {
                writeExportRows(chatId, uri, complete = true,
                    onWritten = { sgExporting.remove(chatId) }) {
                    db.messages(chatId, Int.MAX_VALUE).sortedBy { it.timeSent }
                }
            }
            return true
        }

        override fun exportProgress(chatId: String) = -1

        override fun startDownload(msg: MessageRow) = Signal.startDownload(msg)
        override fun cancelDownload(msg: MessageRow) {
            Signal.sg("cancel_download", "chat_id" to msg.chatId, "message_id" to msg.id)
        }
        override fun fileSize(msg: MessageRow): Long = mediaInfo(msg.fileId)?.optLong("size") ?: 0
        override fun avatarPath(chatId: String, big: Boolean, cachedOnly: Boolean) = ""

        override val consumesStagingInput = false

        override fun viewOnceKinds(chatId: String) = SG_VIEW_ONCE

        override fun sendPoll(
            chatId: String, msgId: String, question: String, options: List<String>, multi: Boolean,
        ): String = Signal.send(
            "chat_id" to chatId, "message_id" to msgId, "file_kind" to "poll",
            "poll" to Rpc.params("question" to question, "options" to options, "multiple" to multi),
        )

        override fun votePoll(msg: MessageRow, poll: Poll, picked: Set<Int>, stamp: Long): Boolean =
            Signal.sg(
                "vote_poll", "chat_id" to msg.chatId, "message_id" to msg.id,
                "sender_id" to if (msg.fromMe) Signal.selfId() else msg.senderId,
                "choices" to picked.sorted(), "stamp" to stamp,
            ).ok

        override fun voteStamp(msg: MessageRow): Long =
            db.pollVoteStamp(msg.chatId, msg.id, Signal.selfId()) + 1

        override fun canClosePoll(msg: MessageRow) = msg.fromMe
        override fun closePoll(msg: MessageRow) =
            Signal.sg("close_poll", "chat_id" to msg.chatId, "message_id" to msg.id).ok

        private fun sg(method: String, vararg p: Pair<String, Any?>) = Signal.sg(method, *p)

        override fun groupDetails(chatId: String) = parseGroup(sg("group_info", "chat_id" to chatId))
        override fun createGroup(name: String, memberIds: List<String>) =
            sg("create_group", "name" to name, "user_ids" to memberIds).str("chat_id")
        override fun changeMembers(chatId: String, ids: List<String>, change: MemberChange) =
            Groups.failedIds(sg("change_members", "chat_id" to chatId, "user_ids" to ids, "change" to change.wire))
        override fun setGroupName(chatId: String, name: String) =
            sg("set_group_name", "chat_id" to chatId, "name" to name).ok
        override fun setGroupDescription(chatId: String, text: String) =
            sg("set_group_description", "chat_id" to chatId, "description" to text).ok
        override fun setGroupFlag(chatId: String, flag: GroupFlag, on: Boolean) =
            sg("set_group_flag", "chat_id" to chatId, "flag" to flag.wire, "enabled" to on).ok
        override fun inviteLink(chatId: String, reset: Boolean) =
            sg("invite_link", "chat_id" to chatId, "reset" to reset).str("link")
        override fun disableInviteLink(chatId: String) = sg("disable_invite_link", "chat_id" to chatId).ok
        override val inviteLinkOptional get() = true
        override fun canAddToGroup(id: String) = !Signal.isPniId(id)
    }


    private object WaTransport : Protocol {
        override fun sendText(
            chatId: String, msgId: String, text: String, quoted: MessageRow?,
            mentions: List<Mention>,
        ): String {
            val (body, jids) = waMentionText(text, mentions)
            return waSend(
                chatId, msgId, "", quoted, "text" to body, "mentions" to jids,
                "link_preview" to LinkPreview.outgoing(body),
            )
        }

        private fun waSend(
            chatId: String, msgId: String, kind: String, quoted: MessageRow?, vararg p: Pair<String, Any?>,
        ): String = waCall(
            "send", "chat_id" to chatId, "message_id" to msgId, "file_kind" to kind,
            "quote" to Rpc.quote(quoteArgs(quoted)), *p,
        ).str("message_id")

        override fun sendImage(
            chatId: String, msgId: String, path: String, caption: String, quoted: MessageRow?,
            viewOnce: Boolean,
        ): String {
            return waSend(chatId, msgId, "photo", quoted, "file_path" to path, "text" to caption, "view_once" to viewOnce)
        }

        override fun sendVideo(
            chatId: String, msgId: String, path: String, caption: String, quoted: MessageRow?,
            viewOnce: Boolean,
        ): String {
            return waSend(chatId, msgId, "video", quoted, "file_path" to path, "text" to caption, "view_once" to viewOnce)
        }

        override fun sendGif(
            chatId: String, msgId: String, path: String, caption: String, quoted: MessageRow?,
        ): String {
            if (!GifVideo.isGif(path)) {
                return waSend(chatId, msgId, "video", quoted, "file_path" to path, "text" to caption, "animated" to true)
            }
            val mp4 = gifAsVideo(path) ?: return sendImage(chatId, msgId, path, caption, quoted, false)
            return try { sendGif(chatId, msgId, mp4, caption, quoted) } finally { java.io.File(mp4).delete() }
        }

        override fun sendAudio(
            chatId: String, msgId: String, path: String, seconds: Int, quoted: MessageRow?,
            waveform: ByteArray, viewOnce: Boolean,
        ): String {
            return waSend(
                chatId, msgId, "voice", quoted, "file_path" to path, "duration_s" to seconds,
                "waveform" to waveform, "view_once" to viewOnce,
            )
        }

        override fun sendDocument(
            chatId: String, msgId: String, path: String, name: String, mime: String,
            quoted: MessageRow?, caption: String,
        ): String {
            return waSend(
                chatId, msgId, "document", quoted, "file_path" to path, "file_name" to name, "mime" to mime,
                "text" to caption,
            )
        }

        override fun sendLocation(
            chatId: String, msgId: String, latitude: Double, longitude: Double,
        ): String = waSend(chatId, msgId, "location", null, "latitude" to latitude, "longitude" to longitude)

        override fun sendContact(
            chatId: String, msgId: String, name: String, numbers: List<String>,
        ): String = waSend(
            chatId, msgId, "contact", null, "contact_name" to name, "vcard" to PhoneBook.vcard(name, numbers),
        )

        override val connected get() = state != "disconnected"

        override fun newMessageId(): String =
            waCall("new_message_id").str("message_id")

        override val ackOnSend = true

        override fun edit(msg: MessageRow, newText: String, mentions: List<Mention>): Boolean {
            val quoted = msg.quotedId.takeIf { it.isNotEmpty() }
                ?.let { db.messagesByIds(msg.chatId, listOf(it)).firstOrNull() }
            val (body, jids) = waMentionText(newText, mentions)
            val byDigits = LinkedHashMap<String, String>()
            for (m in storedMentions(body) { db.contactName(it) != null }) {
                byDigits[m.id.substringBefore('@')] = m.id
            }
            for (id in jids) byDigits[id.substringBefore('@')] = id
            val preview = if (msg.fileId.isEmpty()) LinkPreview.outgoing(body) else null
            return waOk(
                "edit", "chat_id" to msg.chatId, "message_id" to baseMessageId(msg.id), "text" to body,
                "timestamp" to msg.timeSent, "handle" to msg.fileId, "quote" to Rpc.quote(quoteArgs(quoted)),
                "mentions" to byDigits.values.toList(), "link_preview" to preview,
            )
        }

        override fun canEditCaption(msg: MessageRow) =
            msg.fileId.isEmpty() || mediaInfo(msg.fileId)?.optBoolean("editable") == true

        override val editWindowSeconds: Long get() = waEditWindowSeconds
        override val revokeWindowSeconds: Long = 60L * 60 * 60

        override fun deleteForEveryone(chatId: String, msgId: String) {
            if (!waOk("delete_for_everyone", "chat_id" to chatId, "messages" to listOf(Rpc.ref(msgId)))) {
                Log.w(TAG, "revoke failed")
            }
        }

        override fun deleteForMe(chatId: String, msgs: List<MessageRow>) {
            val synced = msgs.filter(::syncsDeleteForMe)
            if (synced.isNotEmpty()) waCall("delete_for_me", "chat_id" to chatId, "messages" to synced.map(Rpc::ref))
        }

        override fun deleteChat(chatId: String, deleteMedia: Boolean, recent: List<MessageRow>) {
            if (!waOk("delete_chat", "chat_id" to chatId, "messages" to recent.take(1).map(Rpc::ref), "delete_media" to deleteMedia)) {
                Log.w(TAG, "delete chat failed")
                toastUi(R.string.delete_chat_failed)
            }
        }

        override fun leaveChat(chatId: String, done: (Boolean) -> Unit) =
            done(waOk("leave_chat", "chat_id" to chatId))

        override fun react(msg: MessageRow, emoji: String) {
            if (isNewsletterId(msg.chatId)) {
                var serverId = db.serverIdOf(msg.chatId, msg.id)
                if (serverId == 0L) {
                    waCall("channel_page", "chat_id" to msg.chatId, "before" to 0, "limit" to NEWSLETTER_REFRESH)
                    serverId = db.serverIdOf(msg.chatId, msg.id)
                }
                if (serverId == 0L || !waOk("react", "chat_id" to msg.chatId, "server_id" to serverId, "emoji" to emoji)) {
                    toastUi(R.string.channel_react_failed)
                }
                return
            }
            if (!waOk(
                    "react", "chat_id" to msg.chatId, "message_id" to baseMessageId(msg.id),
                    "sender_id" to msg.senderId, "outgoing" to msg.fromMe, "emoji" to emoji,
                )
            ) {
                Log.w(TAG, "reaction failed for chat ${msg.chatId}")
                toastUi(R.string.reaction_failed)
            }
        }

        override fun setMuted(chatId: String, muted: Boolean) = setMutedWa(chatId, muted)

        override fun setArchived(chatId: String, archived: Boolean): Boolean {
            val last = db.newestSentMessage(chatId)?.let { Rpc.ref(it) }
            return waOk("set_archived", "chat_id" to chatId, "archived" to archived, "last" to last)
        }

        override fun setPinned(chatId: String, pinned: Boolean): Boolean =
            waOk("set_pinned", "chat_id" to chatId, "pinned" to pinned)

        override fun markChatRead(chatId: String) = markChatReadWa(chatId)

        override fun markVoicePlayed(msg: MessageRow) {
            waCall("mark_listened", "chat_id" to msg.chatId, "message_id" to msg.id, "sender_id" to msg.senderId)
        }

        override fun subscribePresence(userId: String) {
            executor.execute { waCall("watch_chats", "chat_ids" to listOf(userId)) }
        }

        override fun openChat(chatId: String) = subscribeChannel(chatId)

        override fun requestInitialHistory(chatId: String) {
            if (isNewsletterId(chatId)) {
                mediaExecutor.execute { if (db.messageCount(chatId) < INITIAL_HISTORY_MIN) newsletterPage(chatId) }
                return
            }
            executor.execute {
                if (db.messageCount(chatId) < INITIAL_HISTORY_MIN) requestHistoryPageWa(chatId)
            }
            refetchUnsupported(chatId)
        }

        override fun requestHistoryPage(chatId: String) {
            if (isNewsletterId(chatId)) {
                mediaExecutor.execute { newsletterPage(chatId) }
                return
            }
            executor.execute { requestHistoryPageWa(chatId) }
        }

        override fun isHistoryExhausted(chatId: String): Boolean = chatId in historyExhausted

        override fun seekMessage(chatId: String, target: String, maxPages: Int) =
            seekMessageWa(chatId, target, maxPages)

        override val gifAsVideo = true

        override fun canReuseMedia(target: String, source: MessageRow): Boolean =
            isWaId(source.chatId) && !isNewsletterId(target) && !isNewsletterId(source.chatId) &&
                System.currentTimeMillis() / 1000 - source.timeSent < REUSE_MEDIA_MAX_AGE_S &&
                mediaInfo(source.fileId)?.optBoolean("forwardable") == true

        override fun forwardMedia(target: String, msgId: String, source: MessageRow): String =
            waCall(
                "forward", "chat_id" to target, "message_id" to msgId,
                "contents" to org.json.JSONArray().put(
                    Rpc.params(
                        "text" to source.text,
                        "media" to Rpc.params("handle" to source.fileId, "local_path" to storedFile(source.chatId, source.id)),
                    )
                ),
            ).str("message_id")

        override fun syncAllHistory(chatId: String): Boolean = syncAllHistoryWa(chatId)

        override fun syncAllProgress(chatId: String): Int =
            if (syncAllChat != chatId) -1 else asymptoticProgress(syncAllRounds)

        override fun exportChat(chatId: String, uri: android.net.Uri): Boolean =
            exportChatWa(chatId, uri)

        override fun exportProgress(chatId: String): Int =
            chatExport?.takeIf { it.chatId == chatId }?.collected?.size ?: -1

        override fun cancelDownload(msg: MessageRow) {
            waCall("cancel_download", "chat_id" to msg.chatId, "message_id" to msg.id)
        }

        override fun fileSize(msg: MessageRow): Long = mediaInfo(msg.fileId)?.optLong("size") ?: 0

        override fun startDownload(msg: MessageRow): Boolean {
            mediaExecutor.execute {
                var dispatched = false
                try {
                    val (path, status) = db.fileState(msg.chatId, msg.id)
                    if (status >= 2 && path.isNotEmpty() && java.io.File(path).exists()) return@execute
                    db.setFileState(msg.chatId, msg.id, "", 1)
                    waCall(
                        "download", "chat_id" to msg.chatId, "message_id" to msg.id,
                        "media" to Rpc.params("handle" to msg.fileId), "outgoing" to msg.fromMe, "sender_id" to msg.senderId,
                    )
                    dispatched = true
                } finally {
                    if (!dispatched) downloading.remove(msg.chatId + "/" + msg.id)
                }
            }
            return true
        }

        override fun avatarPath(chatId: String, big: Boolean, cachedOnly: Boolean): String =
            waCall("contact_avatar", "user_id" to chatId, "cached" to cachedOnly, "full" to big).str("path")

        override val consumesStagingInput: Boolean = true

        override fun viewOnceKinds(chatId: String) = WA_VIEW_ONCE


        override fun canPost(chatId: String): Boolean =
            !isNewsletterId(chatId) || waCall("channel_can_post", "chat_id" to chatId).obj?.optBoolean("can_post") == true

        override fun sendPoll(
            chatId: String, msgId: String, question: String, options: List<String>, multi: Boolean,
        ): String = waSend(
            chatId, msgId, "poll", null,
            "poll" to Rpc.params("question" to question, "options" to options, "multiple" to multi),
        )

        override fun sendSticker(chatId: String, msgId: String, path: String, quoted: MessageRow?): String {
            val shape = Stickers.shape(path)
            return waSend(
                chatId, msgId, "sticker", quoted, "file_path" to path, "width" to shape.width,
                "height" to shape.height, "animated" to shape.animated,
            )
        }

        override fun groupDetails(chatId: String) =
            parseGroup(waCall("group_info", "chat_id" to chatId))
        override fun createGroup(name: String, memberIds: List<String>) =
            waCall("create_group", "name" to name, "user_ids" to memberIds).str("chat_id")
        override fun changeMembers(chatId: String, ids: List<String>, change: MemberChange) =
            Groups.failedIds(waCall("change_members", "chat_id" to chatId, "user_ids" to ids, "change" to change.wire))
        override fun setGroupName(chatId: String, name: String) =
            waOk("set_group_name", "chat_id" to chatId, "name" to name)
        override fun setGroupDescription(chatId: String, text: String) =
            waOk("set_group_description", "chat_id" to chatId, "description" to text)
        override fun setGroupPhoto(chatId: String, jpegPath: String) =
            waOk("set_group_photo", "chat_id" to chatId, "path" to jpegPath)
        override fun setGroupFlag(chatId: String, flag: GroupFlag, on: Boolean) =
            waOk("set_group_flag", "chat_id" to chatId, "flag" to flag.wire, "enabled" to on)
        override fun inviteLink(chatId: String, reset: Boolean) =
            waCall("invite_link", "chat_id" to chatId, "reset" to reset).str("link")
        override fun linkPreview(link: String) =
            Groups.linkInfo(waCall("link_preview", "link" to link))
        override fun joinByLink(link: String): JoinResult {
            val reply = waCall("join_link", "link" to link)
            return when {
                !reply.ok -> JoinResult.Failed
                reply.obj == null -> JoinResult.Requested
                else -> JoinResult.of(reply.str("chat_id"))
            }
        }
        override val groupPhotoSupported get() = true
        override fun canAddToGroup(id: String) = isPhoneId(id)

        override fun votePoll(msg: MessageRow, poll: Poll, picked: Set<Int>, stamp: Long): Boolean =
            waOk(
                "vote_poll", "chat_id" to msg.chatId, "message_id" to msg.id, "sender_id" to msg.senderId,
                "outgoing" to msg.fromMe, "options" to picked.sorted().map { poll.options[it] },
            )

        override fun peerInfo(chatId: String): PeerInfo {
            val phone = if (isPhoneId(chatId)) phoneLabel(chatId)
                else db.contactPhone(chatId).takeIf { it.isNotEmpty() }?.let { "+$it" }.orEmpty()
            val about = waCall("person", "user_id" to chatId).str("about")
            return PeerInfo(phone, "", about)
        }
    }

    private object TgTransport : Protocol {
        override fun embeddedWaveform(msg: MessageRow) = Tg.voiceWaveform(msg.chatId, msg.id)

        override fun canReuseMedia(target: String, source: MessageRow): Boolean =
            isTg(source.chatId) && source.msgType != "poll" && baseMessageId(source.id).toLongOrNull() != null

        override fun forwardMedia(target: String, msgId: String, source: MessageRow): String =
            Tg.forwardCopy(target, source.chatId, baseMessageId(source.id))

        override fun sendText(
            chatId: String, msgId: String, text: String, quoted: MessageRow?,
            mentions: List<Mention>,
        ): String = Tg.sendText(chatId, text, quoted?.id ?: "", mentions)

        override fun sendImage(
            chatId: String, msgId: String, path: String, caption: String, quoted: MessageRow?,
            viewOnce: Boolean,
        ): String = Tg.sendImage(chatId, path, caption, quoted?.id ?: "", viewOnce)

        override fun sendVideo(
            chatId: String, msgId: String, path: String, caption: String, quoted: MessageRow?,
            viewOnce: Boolean,
        ): String = Tg.sendVideo(chatId, path, caption, quoted?.id ?: "", viewOnce)

        override fun sendGif(
            chatId: String, msgId: String, path: String, caption: String, quoted: MessageRow?,
        ): String = Tg.sendGif(chatId, path, caption, quoted?.id ?: "")

        override fun sendAudio(
            chatId: String, msgId: String, path: String, seconds: Int, quoted: MessageRow?,
            waveform: ByteArray, viewOnce: Boolean,
        ): String = Tg.sendAudio(chatId, path, seconds, quoted?.id ?: "", waveform, viewOnce)

        override fun sendDocument(
            chatId: String, msgId: String, path: String, name: String, mime: String,
            quoted: MessageRow?, caption: String,
        ): String = Tg.sendDocument(chatId, path, name, quoted?.id ?: "", caption)

        override fun sendLocation(
            chatId: String, msgId: String, latitude: Double, longitude: Double,
        ): String = Tg.sendLocation(chatId, latitude, longitude)

        override fun sendContact(
            chatId: String, msgId: String, name: String, numbers: List<String>,
        ): String = Tg.sendContact(chatId, name, numbers)

        override fun newMessageId(): String = ""
        override val ackOnSend = false
        override val connected get() = Tg.state != "disconnected"

        override fun edit(msg: MessageRow, newText: String, mentions: List<Mention>): Boolean =
            if (msg.msgType == "") Tg.editMessageText(msg.chatId, msg.id, newText, mentions)
            else Tg.editMessageCaption(msg.chatId, msg.id, newText, mentions)

        override val editWindowSeconds: Long = 48L * 60 * 60
        override val revokeWindowSeconds: Long = 48L * 60 * 60

        override fun deleteForEveryone(chatId: String, msgId: String) =
            Tg.deleteMessages(chatId, listOf(msgId), revoke = true)

        override fun deleteForMe(chatId: String, msgs: List<MessageRow>) =
            Tg.deleteMessages(chatId, msgs.map { it.id }, revoke = false)

        override fun deleteChat(chatId: String, deleteMedia: Boolean, recent: List<MessageRow>) {
            Tg.deleteChatAsync(chatId)
        }

        override fun leaveChat(chatId: String, done: (Boolean) -> Unit) = Tg.leaveChatAsync(chatId, done)

        override fun react(msg: MessageRow, emoji: String) {
            Tg.sendReaction(msg.chatId, msg.id, emoji)
        }

        override fun setMuted(chatId: String, muted: Boolean) = Tg.setMuted(chatId, muted)
        override fun setArchived(chatId: String, archived: Boolean) = Tg.setArchived(chatId, archived)
        override fun setPinned(chatId: String, pinned: Boolean) = Tg.setPinned(chatId, pinned)
        override fun markChatRead(chatId: String) = Tg.markChatRead(chatId)
        override fun reportVisible(chatId: String, msgIds: List<String>) =
            Tg.reportVisible(chatId, msgIds)
        override fun markVoicePlayed(msg: MessageRow) = Tg.markVoicePlayed(msg.chatId, msg.id)
        override fun openChat(chatId: String) = Tg.openChat(chatId)
        override fun closeChat(chatId: String) = Tg.closeChat(chatId)

        override fun requestInitialHistory(chatId: String) = Tg.requestInitialHistory(chatId)
        override fun requestHistoryPage(chatId: String) = Tg.requestHistoryPage(chatId)
        override fun isHistoryExhausted(chatId: String): Boolean = Tg.isHistoryExhausted(chatId)

        override fun seekMessage(chatId: String, target: String, maxPages: Int) =
            Tg.seekMessage(chatId, target, maxPages)

        override fun syncAllHistory(chatId: String): Boolean = Tg.syncAllHistory(chatId)
        override fun syncAllProgress(chatId: String): Int = Tg.syncAllProgress(chatId)
        override fun exportChat(chatId: String, uri: android.net.Uri): Boolean =
            Tg.exportChat(chatId, uri)
        override fun exportProgress(chatId: String): Int = Tg.exportProgress(chatId)

        override fun startDownload(msg: MessageRow): Boolean = Tg.downloadFile(msg)
        override fun cancelDownload(msg: MessageRow) = Tg.cancelDownload(msg)
        override fun fileSize(msg: MessageRow): Long = Tg.fileSize(msg)

        override fun avatarPath(chatId: String, big: Boolean, cachedOnly: Boolean): String =
            Tg.avatarPath(chatId, big = big, cachedOnly = cachedOnly)

        override val consumesStagingInput: Boolean = false

        override fun searchServer(chatId: String, query: String, fromMessageId: Long) =
            Tg.searchChat(chatId, query, fromMessageId)
        override fun searchContext(chatId: String, msgId: String) =
            Tg.contextWindow(chatId, msgId)
        override fun searchSlice(chatId: String, msgId: String, newer: Boolean) =
            Tg.historySlice(chatId, msgId, newer)
        override fun chatPhotos(chatId: String, msgId: String, newer: Boolean?) =
            Tg.chatPhotos(chatId, msgId, newer)
        override fun searchMedia(chatId: String, msgId: String) = Tg.downloadNow(chatId, msgId)

        override fun reactionSenders(msg: MessageRow) = Tg.reactionSenders(msg.chatId, msg.id)
        override fun reactionChoices(msg: MessageRow) = Tg.reactionChoices(msg.chatId, msg.id)

        override fun viewOnceKinds(chatId: String): Set<String> =
            if (isGroupId(chatId) || isTgSelfChat(chatId)) emptySet() else TG_VIEW_ONCE

        override fun canPost(chatId: String): Boolean = Tg.canPost(chatId)


        override fun sendPoll(
            chatId: String, msgId: String, question: String, options: List<String>, multi: Boolean,
        ): String = Tg.sendPoll(chatId, question, options, multi)

        override fun votePoll(msg: MessageRow, poll: Poll, picked: Set<Int>, stamp: Long): Boolean =
            Tg.votePoll(msg.chatId, msg.id, picked)

        override fun canClosePoll(msg: MessageRow) = msg.fromMe
        override fun closePoll(msg: MessageRow) = Tg.stopPoll(msg.chatId, msg.id)
        override val pollVotersVisible get() = false
        override fun canSendPoll(chatId: String) =
            isGroupId(chatId) || isTgSelfChat(chatId) || Tg.isBot(chatId)

        override fun groupMembers(chatId: String) = Tg.groupMembers(chatId)

        override fun sendSticker(chatId: String, msgId: String, path: String, quoted: MessageRow?): String {
            val shape = Stickers.shape(path)
            return Tg.sendSticker(chatId, path, shape.width, shape.height, quoted?.id ?: "")
        }

        override fun groupDetails(chatId: String) = Tg.groupDetails(chatId)
        override fun createGroup(name: String, memberIds: List<String>) = Tg.createGroup(name, memberIds)
        override fun changeMembers(chatId: String, ids: List<String>, change: MemberChange) =
            Tg.changeMembers(chatId, ids, change)
        override fun setGroupName(chatId: String, name: String) = Tg.setGroupName(chatId, name)
        override fun setGroupDescription(chatId: String, text: String) = Tg.setGroupDescription(chatId, text)
        override fun setGroupPhoto(chatId: String, jpegPath: String) = Tg.setGroupPhoto(chatId, jpegPath)
        override fun setGroupFlag(chatId: String, flag: GroupFlag, on: Boolean) = Tg.setGroupFlag(chatId, flag, on)
        override fun inviteLink(chatId: String, reset: Boolean) = Tg.inviteLink(chatId, reset)
        override fun linkPreview(link: String) = Tg.linkPreview(link)
        override fun joinByLink(link: String) = Tg.joinByLink(link)
        override val groupPhotoSupported get() = true

        override fun peerInfo(chatId: String): PeerInfo {
            val info = Tg.peerInfo(chatId) ?: return PeerInfo("", "", "")
            return PeerInfo(
                phone = if (info.phone.isEmpty()) "" else "+" + info.phone.removePrefix("+"),
                nickname = if (info.username.isEmpty()) "" else "@" + info.username,
                about = info.bio,
            )
        }
    }

    @Volatile private var selfIdMemo: String = ""

    fun selfId(): String {
        selfIdMemo.let { if (it.isNotEmpty()) return it }
        if (connId < 0) return ""
        return waCall("self_id").str("user_id").also { selfIdMemo = it }
    }

    fun disconnect() = executor.execute {
        waCall("disconnect")
    }

    fun connect() = executor.execute {
        val ctx = appContext
        if (ctx != null && !Prefs.protoEnabled(ctx, ProtoPicker.WA)) return@execute
        if (state != "connected") {
            waCall("start").obj?.optLong("edit_window_s")?.takeIf { it > 0 }?.let { waEditWindowSeconds = it }
        }
    }

    fun startQrLogin() = executor.execute { waCall("start_login") }

    fun setFullHistoryOnLink(on: Boolean, restart: Boolean) = executor.execute {
        waCall("full_history_on_link", "enabled" to on)
        if (restart) {
            waCall("stop_login")
            waCall("start_login")
        }
    }

    fun stopLogin() = executor.execute { waCall("stop_login") }

    fun requestPairCode(phone: String) = Thread {
        waCall("pair_phone", "phone" to phone)
    }.start()

    private val stageExecutor = Executors.newSingleThreadExecutor()
    private val sgLastStamp = java.util.concurrent.atomic.AtomicLong()
    private val localIdSeq = java.util.concurrent.atomic.AtomicLong()

    private const val LOCAL_ID = "local:"

    private val localIdRun = java.lang.Long.toString(System.currentTimeMillis(), 36)

    private fun mintId(chatId: String): String = proto(chatId).newMessageId()
        .ifEmpty { LOCAL_ID + localIdRun + "-" + localIdSeq.incrementAndGet() }

    private fun wireId(msgId: String) = if (msgId.startsWith(LOCAL_ID)) "" else msgId

    private fun stagedTime(chatId: String, msgId: String): Long =
        if (Signal.isSgId(chatId)) (msgId.toLongOrNull() ?: 0L) / 1000
        else System.currentTimeMillis() / 1000

    private fun stage(
        chatId: String, msgId: String, text: String, msgType: String = "",
        filePath: String = "", quoted: MessageRow? = null,
        latitude: Double = 0.0, longitude: Double = 0.0, armWatchdog: Boolean = true,
        poll: Poll? = null, fileName: String = "", duration: Int = 0,
    ): MessageRow {
        val row = MessageRow(
            id = msgId, chatId = chatId, senderId = selfIdOf(chatId), text = text,
            fromMe = true, timeSent = stagedTime(chatId, msgId), isRead = false,
            msgType = msgType, filePath = filePath,
            fileStatus = if (filePath.isEmpty()) 0 else 2,
            fileSize = if (filePath.isEmpty()) 0 else java.io.File(filePath).length(),
            quotedId = quoted?.id ?: "", quotedText = quoted?.let { quotedPreview(it) } ?: "",
            quotedType = quoted?.msgType ?: "",
            latitude = latitude, longitude = longitude, sendPending = true,
            fileName = fileName, duration = duration,
        )
        db.stageOutgoing(row, poll)
        db.bumpChat(chatId, row.timeSent)
        sendQueued.add(msgKey(chatId, msgId))
        if (armWatchdog) armSendWatchdog(row)
        notifyChat(chatId)
        return row
    }

    private const val SEND_WATCHDOG_MS = 5_000L
    private const val MEDIA_WATCHDOG_MS = 60_000L
    private val watchdogs = ConcurrentHashMap<String, java.util.concurrent.ScheduledFuture<*>>()

    private fun armSendWatchdog(row: MessageRow) {
        val key = msgKey(row.chatId, row.id)
        val media = row.msgType in FILE_TYPES
        watchdogs.put(key, retryScheduler.schedule({
            watchdogs.remove(key)
            if (db.isSendPending(row.chatId, row.id)) {
                markSendFailed(
                    row.chatId, row.id,
                    retry = !media && !sendQueued.contains(key) && !sendInFlight.contains(key)
                )
            }
        }, if (media) MEDIA_WATCHDOG_MS else SEND_WATCHDOG_MS,
            java.util.concurrent.TimeUnit.MILLISECONDS))?.cancel(false)
    }

    private fun disarmSendWatchdog(chatId: String, msgId: String) {
        watchdogs.remove(msgKey(chatId, msgId))?.cancel(false)
    }

    private val sendInFlight = ConcurrentHashMap.newKeySet<String>()

    private val sendQueued = ConcurrentHashMap.newKeySet<String>()

    private val sendAcks = ConcurrentHashMap<String, CountDownLatch>()

    private const val SEND_ACK_WAIT_MS = 120_000L
    private const val SEND_ACK_POLL_MS = 1_000L

    private fun settleSendAck(chatId: String, msgId: String) {
        sendAcks[msgKey(chatId, msgId)]?.countDown()
        settleOrdered(chatId, msgId)
    }

    private fun awaitSendAck(chatId: String, msgId: String) {
        if (msgId.isEmpty() || proto(chatId).ackOnSend) return
        val key = msgKey(chatId, msgId)
        val latch = sendAcks.computeIfAbsent(key) { CountDownLatch(1) }
        try {
            val deadline = System.currentTimeMillis() + SEND_ACK_WAIT_MS
            while (System.currentTimeMillis() < deadline) {
                if (wiping || !db.isSendPending(chatId, msgId)) return
                if (latch.await(SEND_ACK_POLL_MS, TimeUnit.MILLISECONDS)) return
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            sendAcks.remove(key)
        }
    }

    private val sendCanceled = ConcurrentHashMap.newKeySet<String>()

    fun cancelSend(msg: MessageRow) {
        val key = msgKey(msg.chatId, msg.id)
        val live = synchronized(sendCanceled) {
            (key in sendQueued || key in sendInFlight).also { if (it) sendCanceled.add(key) }
        }
        if (!live) return
        forgetRetry(msg.chatId, msg.id)
        disarmSendWatchdog(msg.chatId, msg.id)
        retryWorker.execute {
            db.deleteMessage(msg.chatId, msg.id)
            notifyChat(msg.chatId)
        }
    }

    private fun undoCanceledSend(chatId: String, sentId: String) {
        val p = proto(chatId)
        if (p.revokeWindowSeconds > 0) p.deleteForEveryone(chatId, sentId)
        else p.deleteForMe(chatId, listOf(MessageRow(sentId, chatId, "", "", true, System.currentTimeMillis() / 1000, true)))
        db.revokeMessage(chatId, sentId)
        notifyChat(chatId)
    }

    private fun runSend(row: MessageRow, send: (String) -> String): String {
        val key = msgKey(row.chatId, row.id)
        val canceledEarly = synchronized(sendCanceled) {
            sendQueued.remove(key)
            sendCanceled.remove(key).also { if (!it) sendInFlight.add(key) }
        }
        if (canceledEarly) return ""
        if (!proto(row.chatId).connected) {
            synchronized(sendCanceled) { sendInFlight.remove(key); sendCanceled.remove(key) }
            onMessageSendFailed(row.chatId, row.id)
            return ""
        }
        val resultId = try {
            send(wireId(row.id))
        } catch (e: Exception) {
            Log.w(TAG, "send threw for ${row.chatId}", e)
            ""
        }
        val canceled = synchronized(sendCanceled) {
            sendInFlight.remove(key)
            sendCanceled.remove(key)
        }
        if (canceled) {
            if (resultId.isNotEmpty()) undoCanceledSend(row.chatId, resultId)
            return ""
        }
        if (resultId.isEmpty()) {
            onMessageSendFailed(row.chatId, row.id)
            return ""
        }
        if (resultId != row.id) {
            if (settledBeforeRekey == msgKey(row.chatId, resultId)) {
                settledBeforeRekey = ""
                forgetRetry(row.chatId, row.id)
                db.deleteMessage(row.chatId, row.id)
                notifyChat(row.chatId)
                return resultId
            }
            db.renameMessage(row.chatId, row.id, resultId)
            moveRetryKey(row.chatId, row.id, resultId)
            disarmSendWatchdog(row.chatId, row.id)
            armSendWatchdog(row.copy(id = resultId))
        }
        if (proto(row.chatId).ackOnSend) onMessageSendOk(row.chatId, resultId)
        notifyChat(row.chatId)
        return resultId
    }

    fun sendText(chatId: String, text: String, mentions: List<Mention> = emptyList()) =
        stageExecutor.execute {
            val row = stage(chatId, mintId(chatId), text)
            protoExecutor(chatId).execute {
                runSend(row) { id -> proto(chatId).sendText(chatId, id, text, null, mentions) }
            }
        }

    fun sendReply(
        chatId: String, text: String, quoted: MessageRow, mentions: List<Mention> = emptyList(),
    ) = stageExecutor.execute {
        val row = stage(chatId, mintId(chatId), text, quoted = quoted)
        protoExecutor(chatId).execute {
            runSend(row) { id -> proto(chatId).sendText(chatId, id, text, quoted, mentions) }
        }
    }

    @Volatile private var waEditWindowSeconds: Long = 20 * 60

    fun canEdit(msg: MessageRow): Boolean =
        System.currentTimeMillis() / 1000 - msg.timeSent < proto(msg.chatId).editWindowSeconds

    fun canEditCaption(msg: MessageRow): Boolean = proto(msg.chatId).canEditCaption(msg)

    fun canDeleteForEveryone(msg: MessageRow): Boolean = msg.fromMe &&
        msg.msgType !in SYSTEM_TYPES &&
        System.currentTimeMillis() / 1000 - msg.timeSent < proto(msg.chatId).revokeWindowSeconds

    internal fun toastUi(resId: Int) {
        val ctx = appContext ?: return
        main.post {
            android.widget.Toast.makeText(ctx, resId, android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    private fun notifyUi(block: (UiListener) -> Unit) {
        if (listeners.isEmpty()) return
        main.post { for (l in listeners) block(l) }
    }

    fun editMessage(msg: MessageRow, newText: String, mentions: List<Mention> = emptyList()) =
        protoExecutor(msg.chatId).execute {
            val ok = proto(msg.chatId).edit(msg, newText, mentions)
            if (!ok) {
                Log.w(TAG, "edit failed")
                toastUi(R.string.edit_failed)
            }
        }

    fun deleteForEveryone(chatId: String, msgId: String) {
        forgetRetry(chatId, msgId)
        protoExecutor(chatId).execute { proto(chatId).deleteForEveryone(chatId, msgId) }
    }

    fun sendReaction(msg: MessageRow, emoji: String) = protoExecutor(msg.chatId).execute {
        proto(msg.chatId).react(msg, emoji)
    }

    fun deleteForMe(msgs: List<MessageRow>) {
        for ((key, group) in msgs.groupBy { it.chatId to it.sendFailed }) {
            val (chatId, failed) = key
            for (m in group) {
                forgetRetry(chatId, m.id)
                deletedHere.add(msgKey(chatId, m.id))
            }
            val runner: java.util.concurrent.Executor = if (failed) retryWorker else protoExecutor(chatId)
            runner.execute {
                proto(chatId).deleteForMe(chatId, group)
                for (m in group) db.deleteMessageWithParts(chatId, m.id)
                notifyChat(chatId)
            }
        }
    }

    private fun syncsDeleteForMe(msg: MessageRow) =
        !msg.sendFailed && !msg.id.startsWith(LOCAL_ID) && albumParentId(msg.id) == null

    fun embeddedWaveform(msg: MessageRow): ByteArray? = proto(msg.chatId).embeddedWaveform(msg)

    private fun fileIdWaveform(msg: MessageRow): ByteArray? {
        if (msg.fileId.isEmpty()) return null
        val bars = mediaInfo(msg.fileId)?.optJSONArray("waveform") ?: return null
        return ByteArray(bars.length()) { bars.optInt(it).toByte() }.takeIf { it.isNotEmpty() }
    }

    fun storeWaveform(chatId: String, msgId: String, bars: ByteArray) {
        if (db.setWaveform(chatId, msgId, bars)) Waveform.forget(chatId, msgId)
    }

    override fun onMessageDeletedForMe(chatId: String, msgId: String) {
        if (wiping || msgId.isEmpty()) return
        db.deleteMessageWithParts(chatId, msgId)
        notifyChat(chatId)
        notifyChatsChanged()
    }

    fun deleteChat(chatId: String, deleteMedia: Boolean) = protoExecutor(chatId).execute {
        val recent = db.recentMessages(chatId, 5, remoteOnly = true)
        proto(chatId).deleteChat(chatId, deleteMedia, recent)
        executor.execute { forgetChat(chatId, deleteMedia) }
    }

    fun canLeave(chatId: String): Boolean =
        (isGroupId(chatId) || isNewsletterId(chatId)) && !db.hasLeft(chatId)

    fun isChannel(chatId: String): Boolean = isNewsletterId(chatId) || (isTg(chatId) && Tg.isChannel(chatId))

    fun leaveChat(chatId: String, delete: Boolean, deleteMedia: Boolean) = protoExecutor(chatId).execute {
        proto(chatId).leaveChat(chatId) { ok ->
            if (!ok) {
                toastUi(R.string.leave_chat_failed)
            } else {
                db.markLeft(chatId)
                if (delete) deleteChat(chatId, deleteMedia) else notifyChat(chatId)
            }
        }
    }

    fun onChatDeletedRemotely(chatId: String, deleteMedia: Boolean) = executor.execute {
        if (wiping) return@execute
        forgetChat(chatId, deleteMedia)
    }

    private fun forgetChat(chatId: String, deleteMedia: Boolean) {
        forgetChatRetries(chatId)
        val mediaPaths = if (deleteMedia) db.chatMediaPaths(chatId) else emptyList()
        db.deleteChat(chatId)
        db.clearScroll(chatId)
        historyAnchor.remove(chatId)
        historyExhausted.remove(chatId)
        appContext?.let {
            Prefs.clearHistoryComplete(it, chatId)
            Prefs.setDraft(it, chatId, "")
        }
        appContext?.let { ctx -> notifyExecutor.execute { Notifications.cancel(ctx, chatId) } }
        notifyChatsChanged()
        if (mediaPaths.isNotEmpty()) mediaExecutor.execute {
            for (path in mediaPaths) {
                if (path.isNotEmpty()) runCatching { java.io.File(path).delete() }
            }
        }
    }

    private val pendingMute = CopyOnWriteArraySet<String>()

    fun setMuted(chatId: String, muted: Boolean) = executor.execute {
        proto(chatId).setMuted(chatId, muted)
    }

    private val chatOps = Executors.newSingleThreadExecutor()

    private fun changeChat(apply: () -> Unit, sync: () -> Boolean, undo: () -> Unit) = chatOps.execute {
        apply()
        notifyChatsChanged()
        if (sync()) return@execute
        undo()
        notifyChatsChanged()
        toastUi(R.string.chat_change_not_synced)
    }

    fun setArchived(chatId: String, archived: Boolean) {
        if (archived && db.isPinned(chatId)) setPinned(chatId, false)
        changeChat(
            apply = { db.setArchived(chatId, archived) },
            sync = { proto(chatId).setArchived(chatId, archived) },
            undo = { db.setArchived(chatId, !archived) },
        )
    }

    fun setPinned(chatId: String, pinned: Boolean) {
        if (pinned && db.isArchived(chatId)) return
        changeChat(
            apply = { db.setPinned(chatId, pinned) },
            sync = { proto(chatId).setPinned(chatId, pinned) },
            undo = { db.setPinned(chatId, !pinned) },
        )
    }

    private fun setMutedWa(chatId: String, muted: Boolean) {
        val storedLocally = db.setMuted(chatId, muted)
        if (storedLocally) {
            pendingMute.add(chatId)
            main.postDelayed({ pendingMute.remove(chatId) }, PENDING_MUTE_TTL_MS)
            notifyChatsChanged()
        }
        if (!waOk("set_muted", "chat_id" to chatId, "muted" to muted)) {
            Log.w(TAG, "mute change not synced for $chatId (offline?)")
            toastUi(R.string.mute_not_synced)
            if (storedLocally) {
                pendingMute.remove(chatId)
            }
        }
    }

    private const val PENDING_MUTE_TTL_MS = 60_000L

    private fun reconcileMutes() = executor.execute {
        val flags = db.mutedFlags()
        val ids = flags.keys.filter { it !in pendingMute && isWaId(it) }
        if (ids.isEmpty()) return@execute
        val mutedNow = Rpc.strings(waCall("muted_chats", "chat_ids" to ids).obj?.optJSONArray("chat_ids")).toHashSet()
        var changed = false
        for (id in ids) {
            val serverMuted = id in mutedNow
            if (serverMuted != flags[id]) {
                db.setMuted(id, serverMuted)
                changed = true
            }
        }
        if (changed) notifyChatsChanged()
    }

    fun quotedPreview(m: MessageRow): String {
        val ctx = appContext ?: return m.text
        return previewLabel(ctx, m.msgType, m.text, emoji = false)
    }

    private fun quoteArgs(q: MessageRow?): Triple<String, String, String> =
        Triple(q?.id?.let(::baseMessageId) ?: "", q?.let { quotedPreview(it) } ?: "", q?.senderId ?: "")


    private fun sendMediaBlocking(row: MessageRow, send: (Protocol, String) -> String): String {
        val p = proto(row.chatId)
        val sentId = runSend(row) { id -> send(p, id) }
        if (sentId.isNotEmpty() && p.consumesStagingInput && isStagingPath(row.filePath)) {
            java.io.File(row.filePath).delete()
        }
        return sentId
    }

    fun sendAudio(
        chatId: String, filePath: String, durationSeconds: Int,
        quoted: MessageRow? = null, waveform: ByteArray = ByteArray(0),
        viewOnce: Boolean = false,
    ) = stageExecutor.execute {
        val id = mintId(chatId)
        if (waveform.isNotEmpty()) storeWaveform(chatId, id, waveform)
        val row = stage(chatId, id, TimeFormat.mmss(durationSeconds), "audio", filePath, quoted)
        mediaExecutor.execute {
            sendMediaBlocking(row) { p, id ->
                p.sendAudio(chatId, id, filePath, durationSeconds, quoted, waveform, viewOnce)
            }
        }
    }

    fun sendFile(
        chatId: String, filePath: String, fileName: String, mimeType: String,
        caption: String = "", quoted: MessageRow? = null, viewOnce: Boolean = false,
        ordered: Boolean = false,
    ) = stageExecutor.execute {
        val row = if (mimeType == "image/gif" && !viewOnce && proto(chatId).gifAsVideo) {
            stage(chatId, mintId(chatId), caption, "gif", filePath, quoted)
        } else stageFile(chatId, filePath, fileName, mimeType, caption, quoted)
        val send = { sendFileBlocking(row, fileName, mimeType, caption, quoted, viewOnce) }
        if (ordered) enqueueOrdered(row.chatId, send) else mediaExecutor.execute { send() }
    }

    private fun gifAsVideo(gifPath: String): String? {
        val out = appContext?.stagingFile("attach", "gif.mp4") ?: return null
        if (GifVideo.convert(java.io.File(gifPath), out)) return out.path
        out.delete()
        return null
    }

    private fun stageFile(
        chatId: String, filePath: String, fileName: String, mimeType: String,
        caption: String, quoted: MessageRow?,
    ): MessageRow = when {
        mimeType.startsWith("image/") ->
            stage(chatId, mintId(chatId), caption, "image", filePath, quoted)
        mimeType.startsWith("video/") ->
            stage(chatId, mintId(chatId), caption, "video", filePath, quoted)
        else -> stage(chatId, mintId(chatId), fileName, "document", filePath, quoted)
    }

    private fun sendFileBlocking(
        row: MessageRow, fileName: String, mimeType: String,
        caption: String, quoted: MessageRow?, viewOnce: Boolean,
    ): String {
        val chatId = row.chatId
        val filePath = row.filePath
        return when (row.msgType) {
            "image" -> sendMediaBlocking(row) { p, id ->
                p.sendImage(chatId, id, filePath, caption, quoted, viewOnce)
            }
            "video" -> sendMediaBlocking(row) { p, id ->
                p.sendVideo(chatId, id, filePath, caption, quoted, viewOnce)
            }
            "gif" -> sendMediaBlocking(row) { p, id -> p.sendGif(chatId, id, filePath, caption, quoted) }
            else -> sendMediaBlocking(row) { p, id ->
                p.sendDocument(chatId, id, filePath, fileName, mimeType, quoted)
            }
        }
    }

    fun viewOnceSupported(chatId: String, kind: String): Boolean =
        kind in proto(chatId).viewOnceKinds(chatId)

    private fun isTgSelfChat(chatId: String): Boolean {
        Tg.selfId().let { if (it.isNotEmpty()) return chatId == it }
        return db.isSelfContact(chatId)
    }

    val DEFAULT_REACTIONS = listOf("👍", "❤️", "😂", "😮", "😢", "🙏")

    fun reactionChoices(msg: MessageRow): List<String> =
        proto(msg.chatId).reactionChoices(msg) ?: DEFAULT_REACTIONS

    fun reactionsOf(msg: MessageRow): List<Pair<String, String>> =
        proto(msg.chatId).reactionSenders(msg) ?: db.reactionsOf(msg.chatId, msg.id)

    fun retrySend(msg: MessageRow): Boolean {
        if (!canResend(msg)) return false
        if (sendInFlight.contains(msgKey(msg.chatId, msg.id))) return true
        forgetRetry(msg.chatId, msg.id)
        resend(msg.chatId, msg.id)
        return true
    }

    private fun canResend(msg: MessageRow): Boolean {
        if (msg.msgType in FILE_TYPES && !fileOnDisk(msg)) return false
        if (msg.msgType == "poll" && msg.pollData == null) return false
        if (msg.msgType == "contact" && msg.text.lines().count { it.isNotBlank() } < 2) return false
        return true
    }

    private fun resend(chatId: String, msgId: String) {
        if (!retrying.add(msgKey(chatId, msgId))) return
        retryWorker.execute {
            try {
                val msg = db.messagesByIds(chatId, listOf(msgId)).firstOrNull() ?: return@execute
                if (msg.sendPending || !msg.sendFailed) return@execute
                if (!canResend(msg)) {
                    retryAttempts.remove(msgKey(chatId, msgId))
                    return@execute
                }
                if (isTg(chatId) && !msgId.startsWith(LOCAL_ID) &&
                    !Tg.cancelQueuedSend(chatId, msgId)
                ) {
                    return@execute
                }
                db.setSendPending(chatId, msgId)
                armSendWatchdog(msg)
                notifyChat(chatId)
                val quoted = msg.quotedId.takeIf { it.isNotEmpty() }
                    ?.let { db.messagesByIds(chatId, listOf(it)).firstOrNull() }
                val mentions = storedMentions(msg.text) { db.contactName(it) != null }
                sendMediaBlocking(msg) { p, id -> sendRow(p, chatId, id, msg, quoted, mentions) }
            } finally {
                retrying.remove(msgKey(chatId, msgId))
            }
        }
    }

    private fun sendRow(
        p: Protocol, target: String, msgId: String, row: MessageRow, quoted: MessageRow?,
        mentions: List<Mention>,
    ): String = forwardable(p, row).let { m -> sendRowAs(p, target, msgId, m, quoted, mentions) }

    private fun sendRowAs(
        p: Protocol, target: String, msgId: String, m: MessageRow, quoted: MessageRow?,
        mentions: List<Mention>,
    ): String = when (m.msgType) {
        "image" -> p.sendImage(target, msgId, m.filePath, m.text, quoted, false)
        "sticker" -> p.sendSticker(target, msgId, m.filePath, quoted)
        in VIDEO_TYPES -> p.sendVideo(target, msgId, m.filePath, m.text, quoted, false)
        "gif" -> p.sendGif(target, msgId, m.filePath, m.text, quoted)
        "audio" -> p.sendAudio(
            target, msgId, m.filePath, TimeFormat.parseSeconds(m.text), quoted, ByteArray(0), false
        )
        "document" -> p.sendDocument(
            target, msgId, m.filePath, m.text, mimeOfPath(m.filePath), quoted,
            rejectedPhotoCaptions[m.filePath] ?: "",
        )
        "music" -> p.sendDocument(
            target, msgId, m.filePath, m.fileName.ifEmpty { java.io.File(m.filePath).name },
            mimeOfPath(m.filePath), quoted, m.text,
        )
        "location" -> p.sendLocation(target, msgId, m.latitude, m.longitude)
        "contact" -> {
            val card = m.text.lines().filter { it.isNotBlank() }
            p.sendContact(target, msgId, card.first(), card.drop(1))
        }
        "poll" -> m.pollData?.let { p.sendPoll(target, msgId, m.text, it.options, it.multi) }.orEmpty()
        else -> p.sendText(target, msgId, m.text, quoted, mentions)
    }

    private val retrying = ConcurrentHashMap.newKeySet<String>()

    private val RETRY_DELAYS_SECONDS = longArrayOf(2, 4, 8, 16, 32, 64, 64, 64, 64, 64)
    private val retryScheduler = Executors.newSingleThreadScheduledExecutor()
    private val retryWorker = Executors.newSingleThreadExecutor()
    private val retryAttempts = ConcurrentHashMap<String, Int>()
    private val retryTasks = ConcurrentHashMap<String, java.util.concurrent.ScheduledFuture<*>>()

    private fun scheduleRetry(chatId: String, msgId: String) {
        val key = msgKey(chatId, msgId)
        if (retryTasks.containsKey(key)) return
        val attempt = (retryAttempts[key] ?: 0) + 1
        retryAttempts[key] = attempt
        if (attempt > RETRY_DELAYS_SECONDS.size) return
        retryTasks[key] = retryScheduler.schedule(
            { retryTasks.remove(key); resend(chatId, msgId) },
            RETRY_DELAYS_SECONDS[attempt - 1], java.util.concurrent.TimeUnit.SECONDS
        )
    }

    private fun cancelRetry(chatId: String, msgId: String) {
        retryTasks.remove(msgKey(chatId, msgId))?.cancel(false)
    }

    private fun forgetRetry(chatId: String, msgId: String) {
        cancelRetry(chatId, msgId)
        retryAttempts.remove(msgKey(chatId, msgId))
    }

    private fun forgetChatRetries(chatId: String) {
        val prefix = chatId + KEY_SEP
        retryTasks.keys.filter { it.startsWith(prefix) }
            .forEach { retryTasks.remove(it)?.cancel(false) }
        retryAttempts.keys.removeAll { it.startsWith(prefix) }
    }

    private fun moveRetryKey(chatId: String, oldId: String, newId: String) {
        val old = msgKey(chatId, oldId)
        retryTasks.remove(old)?.cancel(false)
        retryAttempts.remove(old)?.let { retryAttempts[msgKey(chatId, newId)] = it }
    }

    private fun isStagingPath(filePath: String): Boolean {
        val cacheDir = appContext?.cacheDir ?: return false
        return filePath.startsWith(cacheDir.path + "/")
    }

    fun isCancelable(msg: MessageRow): Boolean {
        val key = msgKey(msg.chatId, msg.id)
        return key in sendInFlight || key in sendQueued
    }

    fun isSending(msg: MessageRow): Boolean {
        val key = msgKey(msg.chatId, msg.id)
        return key in sendInFlight || key in sendQueued || key in retrying
    }

    fun stagedFileInUse(msg: MessageRow): Boolean =
        msg.fromMe && !msg.sendFailed &&
            proto(msg.chatId).consumesStagingInput && isStagingPath(msg.filePath)

    fun fileOnDisk(msg: MessageRow): Boolean =
        msg.filePath.isNotEmpty() && java.io.File(msg.filePath).exists()

    private fun cleanStaleCache(ctx: Context) {
        val cutoff = System.currentTimeMillis() - 24 * 60 * 60 * 1000L
        ctx.cacheDir.listFiles()?.forEach { f ->
            if (STAGING_PREFIXES.any { f.name.startsWith("${it}_") } && f.lastModified() < cutoff) {
                f.delete()
            }
        }
        java.io.File(ctx.cacheDir, "tgdoc").listFiles()?.forEach { dir ->
            if (dir.lastModified() < cutoff) dir.deleteRecursively()
        }
        java.io.File(ctx.cacheDir, LinkPreview.IMAGE_DIR).deleteRecursively()
        TgKept.sweep(ctx, db)
        val previewCutoff = System.currentTimeMillis() - 30L * 24 * 60 * 60 * 1000
        LinkPreview.imageDir(ctx).listFiles()?.forEach { f ->
            if (f.lastModified() < previewCutoff) f.delete()
        }
    }

    fun sendLocation(chatId: String, latitude: Double, longitude: Double) =
        stageExecutor.execute {
            val row = stage(
                chatId, mintId(chatId), "", "location",
                latitude = latitude, longitude = longitude
            )
            protoExecutor(chatId).execute {
                runSend(row) { id -> proto(chatId).sendLocation(chatId, id, latitude, longitude) }
            }
        }

    fun sendPoll(chatId: String, question: String, options: List<String>, multi: Boolean) =
        stageExecutor.execute {
            val poll = Poll(options, multi, closed = false, counts = null, votes = emptyMap())
            val row = stage(chatId, mintId(chatId), question, "poll", poll = poll)
            protoExecutor(chatId).execute {
                runSend(row) { wire -> proto(chatId).sendPoll(chatId, wire, question, options, multi) }
            }
        }

    fun votePoll(msg: MessageRow, poll: Poll, picked: Set<Int>) = protoExecutor(msg.chatId).execute {
        val self = selfIdOf(msg.chatId)
        val previous = poll.chosenBy(self)
        val p = proto(msg.chatId)
        val stamp = p.voteStamp(msg)
        db.upsertPollVote(msg.chatId, msg.id, self, picked.sorted().joinToString(","), stamp)
        notifyChatRow(msg.chatId, msg.id)
        if (!p.votePoll(msg, poll, picked, stamp)) {
            db.upsertPollVote(msg.chatId, msg.id, self, previous.sorted().joinToString(","), stamp)
            notifyChatRow(msg.chatId, msg.id)
            toastUi(R.string.poll_vote_failed)
        }
    }

    fun canClosePoll(msg: MessageRow): Boolean = proto(msg.chatId).canClosePoll(msg)

    fun closePoll(msg: MessageRow) = protoExecutor(msg.chatId).execute {
        if (proto(msg.chatId).closePoll(msg)) {
            db.closePoll(msg.chatId, msg.id)
            notifyChatRow(msg.chatId, msg.id)
        } else {
            toastUi(R.string.poll_close_failed)
        }
    }

    fun pollVotersVisible(chatId: String): Boolean = proto(chatId).pollVotersVisible

    fun canSendPoll(chatId: String): Boolean = proto(chatId).canSendPoll(chatId)

    fun sendSticker(chatId: String, libraryPath: String, quoted: MessageRow? = null) =
        stageExecutor.execute {
            val ctx = appContext ?: return@execute
            val copy = ctx.stagingFile("sticker", "sticker.webp")
            if (runCatching { java.io.File(libraryPath).copyTo(copy, overwrite = true) }.isFailure) {
                toastUi(R.string.sticker_send_failed)
                return@execute
            }
            db.touchSticker(libraryPath)
            val row = stage(chatId, mintId(chatId), "", "sticker", copy.absolutePath, quoted)
            mediaExecutor.execute {
                sendMediaBlocking(row) { p, id -> p.sendSticker(chatId, id, copy.absolutePath, quoted) }
            }
        }

    fun groupDetails(chatId: String): GroupDetails? = proto(chatId).groupDetails(chatId)

    fun createGroup(protoName: String, name: String, memberIds: List<String>): String =
        transport(protoName).createGroup(name, memberIds).also {
            if (it.isNotEmpty()) {
                onContact(it, name, "", isSelf = false, isGroup = true, isSaved = false)
                onChat(it, name, 0, false, System.currentTimeMillis() / 1000)
            }
        }

    fun canAddToGroup(protoName: String, id: String): Boolean = transport(protoName).canAddToGroup(id)

    fun changeMembers(chatId: String, ids: List<String>, change: MemberChange): List<String>? =
        proto(chatId).changeMembers(chatId, ids, change)

    fun setGroupName(chatId: String, name: String): Boolean =
        proto(chatId).setGroupName(chatId, name).also {
            if (it) {
                db.renameChat(chatId, name)
                db.upsertContact(chatId, name, "", isSelf = false, isGroup = true, isSaved = false)
                notifyChatsChanged()
            }
        }

    fun setGroupDescription(chatId: String, text: String): Boolean =
        proto(chatId).setGroupDescription(chatId, text)

    fun groupPhotoSupported(chatId: String): Boolean = proto(chatId).groupPhotoSupported

    fun setGroupPhoto(chatId: String, jpegPath: String): Boolean =
        proto(chatId).setGroupPhoto(chatId, jpegPath)

    fun setGroupFlag(chatId: String, flag: GroupFlag, on: Boolean): Boolean =
        proto(chatId).setGroupFlag(chatId, flag, on)

    fun inviteLink(chatId: String, reset: Boolean): String = proto(chatId).inviteLink(chatId, reset)

    fun inviteLinkOptional(chatId: String): Boolean = proto(chatId).inviteLinkOptional

    fun disableInviteLink(chatId: String): Boolean = proto(chatId).disableInviteLink(chatId)

    fun linkPreview(protoName: String, link: String): GroupLink? = transport(protoName).linkPreview(link)

    fun joinByLink(protoName: String, link: String): JoinResult = transport(protoName).joinByLink(link)

    fun sendContact(chatId: String, name: String, numbers: List<String>) =
        stageExecutor.execute {
            val body = (listOf(name) + numbers).joinToString("\n")
            val row = stage(chatId, mintId(chatId), body, "contact")
            protoExecutor(chatId).execute {
                runSend(row) { id -> proto(chatId).sendContact(chatId, id, name, numbers) }
            }
        }

    private class OrderedSends {
        val queued = java.util.ArrayDeque<() -> String>()
        var awaiting = ""
        var busy = false
        var timeout: java.util.concurrent.ScheduledFuture<*>? = null
    }

    private val orderedSends = ConcurrentHashMap<String, OrderedSends>()

    private fun enqueueOrdered(chatId: String, send: () -> String) {
        val q = orderedSends.computeIfAbsent(chatId) { OrderedSends() }
        synchronized(q) { q.queued.add(send) }
        pumpOrdered(chatId)
    }

    private fun pumpOrdered(chatId: String) {
        val q = orderedSends[chatId] ?: return
        val send = synchronized(q) {
            if (q.busy) return
            val next = q.queued.poll() ?: return
            q.busy = true
            next
        }
        mediaExecutor.execute {
            val sentId = try {
                send()
            } catch (e: Exception) {
                Log.w(TAG, "ordered send threw for $chatId", e)
                ""
            }
            awaitOrderedAck(chatId, sentId)
        }
    }

    private fun awaitOrderedAck(chatId: String, sentId: String) {
        val q = orderedSends[chatId] ?: return
        if (sentId.isEmpty() || wiping || proto(chatId).ackOnSend) {
            releaseOrdered(chatId)
            return
        }
        synchronized(q) {
            q.awaiting = sentId
            q.timeout = retryScheduler.schedule(
                { settleOrdered(chatId, sentId) }, SEND_ACK_WAIT_MS, TimeUnit.MILLISECONDS
            )
        }
        if (!db.isSendPending(chatId, sentId)) settleOrdered(chatId, sentId)
    }

    private fun settleOrdered(chatId: String, msgId: String) {
        val q = orderedSends[chatId] ?: return
        synchronized(q) { if (q.awaiting != msgId) return }
        releaseOrdered(chatId)
    }

    private fun releaseOrdered(chatId: String) {
        val q = orderedSends[chatId] ?: return
        synchronized(q) {
            if (!q.busy) return
            q.timeout?.cancel(false)
            q.timeout = null
            q.awaiting = ""
            q.busy = false
        }
        pumpOrdered(chatId)
    }

    private const val FORWARD_FILE_WAIT_MS = 120_000L
    private const val CATCH_UP_THROTTLE_MS = 10 * 60_000L
    private const val GAP_RETRY_MS = 2 * 60_000L
    private const val GAP_MAX_BATCHES = 50
    private const val GAP_MAX_RESUMES = 10
    private const val REUSE_MEDIA_MAX_AGE_S = 7 * 24 * 3600L

    private val fileWaits = ConcurrentHashMap<String, CountDownLatch>()

    private val forwardExecutor = Executors.newSingleThreadExecutor()

    fun forwardMessages(
        targetChatIds: List<String>, messages: List<MessageRow>, onDone: (Boolean) -> Unit,
    ) = forwardExecutor.execute {
        val sendable = messages.filter { fetchable(it) }
        val pollTargets = targetChatIds.filter { canSendPoll(it) }.toSet()
        val staged = ArrayList<Pair<MessageRow, MessageRow>>(targetChatIds.size * sendable.size)
        for (target in targetChatIds) {
            for (m in sendable) {
                if (m.msgType == "poll" && target !in pollTargets) continue
                staged.add(m to stage(
                    target, mintId(target), m.text, m.msgType, m.filePath,
                    latitude = m.latitude, longitude = m.longitude, armWatchdog = false, poll = m.pollData,
                    fileName = m.fileName, duration = m.duration,
                ))
            }
        }
        var sent = false
        for ((index, entry) in staged.withIndex()) {
            val (source, row) = entry
            val sentId = try {
                forwardStagedBlocking(source, row)
            } catch (e: Exception) {
                Log.w(TAG, "forward failed for ${row.chatId}", e)
                markSendFailed(row.chatId, row.id, retry = false)
                ""
            } finally {
                sendQueued.remove(msgKey(row.chatId, row.id))
            }
            if (sentId.isEmpty()) continue
            sent = true
            if (staged.getOrNull(index + 1)?.second?.chatId == row.chatId) {
                awaitSendAck(row.chatId, sentId)
            }
        }
        main.post { onDone(sent) }
    }

    private fun forwardStagedBlocking(source: MessageRow, row: MessageRow): String {
        val target = row.chatId
        val p = proto(target)
        if (p.canReuseMedia(target, source)) {
            armSendWatchdog(row)
            return runSend(row) { id -> p.forwardMedia(target, id, source) }
        }
        val ready = withLocalFile(source)
        if (ready == null) {
            markSendFailed(target, row.id, retry = false)
            return ""
        }
        if (ready.filePath != row.filePath) db.setFileState(target, row.id, ready.filePath, 2)
        // Only once the file is here: the watchdog would give up on a row whose
        // media is still coming down, and mark a send that has not started failed.
        armSendWatchdog(row)
        return sendMediaBlocking(row.copy(filePath = ready.filePath)) { p, id ->
            sendRow(p, target, id, ready, null, emptyList())
        }
    }

    private fun forwardable(p: Protocol, m: MessageRow): MessageRow {
        if (p === TgTransport) return m
        val ext = m.filePath.substringAfterLast('.', "").lowercase()
        if (ext != "tgs" && ext != "webm") return m
        return m.copy(msgType = "document", text = java.io.File(m.filePath).name)
    }

    private fun fetchable(m: MessageRow): Boolean = m.msgType !in FILE_TYPES ||
        m.fileId.isNotEmpty() || storedFile(m.chatId, m.id).isNotEmpty()

    private fun storedFile(chatId: String, msgId: String): String {
        val path = db.fileState(chatId, msgId).first
        return if (path.isNotEmpty() && java.io.File(path).exists()) path else ""
    }

    private fun withLocalFile(m: MessageRow): MessageRow? {
        if (m.msgType !in FILE_TYPES) return m
        storedFile(m.chatId, m.id).let { if (it.isNotEmpty()) return m.copy(filePath = it) }
        val key = m.chatId + "/" + m.id
        val latch = fileWaits.computeIfAbsent(key) { CountDownLatch(1) }
        try {
            if (!downloadFile(m, userInitiated = true)) return null
            if (storedFile(m.chatId, m.id).isEmpty()) {
                latch.await(FORWARD_FILE_WAIT_MS, TimeUnit.MILLISECONDS)
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            return null
        } finally {
            fileWaits.remove(key)
        }
        val path = storedFile(m.chatId, m.id)
        return if (path.isEmpty()) null else m.copy(filePath = path)
    }

    private val presenceSubscribed = ConcurrentHashMap<String, Long>()

    const val PRESENCE_TICK_MS = 30_000L
    private const val PRESENCE_MEMO_MS = PRESENCE_TICK_MS - 5_000L

    fun subscribePresence(userId: String) {
        val now = android.os.SystemClock.elapsedRealtime()
        val last = presenceSubscribed[userId]
        if (last != null && now - last < PRESENCE_MEMO_MS) return
        presenceSubscribed[userId] = now
        proto(userId).subscribePresence(userId)
    }

    @Volatile private var uiVisible = false

    private val onlineTicker = object : Runnable {
        override fun run() {
            sendOnline()
            main.postDelayed(this, PRESENCE_TICK_MS)
        }
    }

    fun setUiVisible(visible: Boolean) {
        uiVisible = visible
        main.removeCallbacks(onlineTicker)
        Tg.setOnline(visible)
        if (visible) main.post(onlineTicker) else sendOnline()
    }

    private fun sendOnline() {
        if (state != "connected") return
        val on = uiVisible
        executor.execute { waCall("set_online", "online" to on) }
    }

    private val userRequestedDownloads = CopyOnWriteArraySet<String>()

    private val autoRetriedFailures: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private const val MAX_RETRY_MEMO = 4096

    fun isDownloading(chatId: String, msgId: String): Boolean =
        downloading.contains("$chatId/$msgId")

    fun downloadFile(msg: MessageRow, userInitiated: Boolean = false): Boolean {
        if (msg.fileId.isEmpty()) {
            if (msg.filePath.isNotEmpty()) executor.execute {
                if (java.io.File(msg.filePath).exists()) return@execute
                if (db.setFileState(msg.chatId, msg.id, "", 0) > 0) notifyChatRow(msg.chatId, msg.id)
            }
            return false
        }
        val key = msg.chatId + "/" + msg.id
        if (userInitiated) {
            userRequestedDownloads.add(key)
        } else if (msg.fileStatus == 3) {
            if (autoRetriedFailures.size > MAX_RETRY_MEMO) autoRetriedFailures.clear()
            if (!autoRetriedFailures.add(key)) return false
        }
        if (!downloading.add(key)) return true
        val started = proto(msg.chatId).startDownload(msg)
        if (!started) downloading.remove(key)
        return started
    }

    private val sizeLookups: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val sizeLookupFailed = ConcurrentHashMap<String, Long>()

    // Every rebind of a sizeless row asks again, and a Telegram lookup is a
    // blocking round trip, so a failure has to back off rather than retry at once.
    private const val SIZE_RETRY_MS = 60_000L

    fun requestFileSize(msg: MessageRow) {
        if (msg.fileId.isEmpty()) return
        val key = msg.chatId + "/" + msg.id
        val failedAt = sizeLookupFailed[key]
        val now = android.os.SystemClock.elapsedRealtime()
        if (failedAt != null && now - failedAt < SIZE_RETRY_MS) return
        if (!sizeLookups.add(key)) return
        lookupExecutor.execute {
            val size = runCatching { proto(msg.chatId).fileSize(msg) }.getOrDefault(0L)
            if (size <= 0) {
                sizeLookupFailed[key] = android.os.SystemClock.elapsedRealtime()
                sizeLookups.remove(key)
                return@execute
            }
            sizeLookupFailed.remove(key)
            db.setFileSize(msg.chatId, msg.id, size)
            notifyChatRow(msg.chatId, msg.id)
        }
    }

    fun cancelDownload(msg: MessageRow) {
        val key = msg.chatId + "/" + msg.id
        userRequestedDownloads.remove(key)
        cancelExecutor.execute {
            proto(msg.chatId).cancelDownload(msg)
            // Each protocol reports the reset itself, but a bridge that is slow
            // to notice would leave the row stuck showing progress forever.
            val (path, status) = db.fileState(msg.chatId, msg.id)
            if (status == 2 && path.isNotEmpty()) return@execute
            flushProgress(msg.chatId, msg.id)
            db.setFileState(msg.chatId, msg.id, "", 0)
            notifyChatRow(msg.chatId, msg.id)
            onFileTransferDone(msg.chatId, msg.id, "", 0)
        }
    }

    fun searchServer(chatId: String, query: String, fromMessageId: Long): Tg.SearchPage? =
        proto(chatId).searchServer(chatId, query, fromMessageId)

    fun searchContext(chatId: String, msgId: String): List<MessageRow> =
        proto(chatId).searchContext(chatId, msgId)

    const val NUMBER_LOOKUP_FAILED = "failed"

    fun resolveNumber(phone: String): String =
        if (connId >= 0 && phone.isNotEmpty()) Rpc.chatForPhone(wa, phone) else NUMBER_LOOKUP_FAILED

    fun rememberContact(chatId: String, name: String) {
        if (chatId.isEmpty() || name.isEmpty()) return
        executor.execute {
            if (chatId == selfId()) return@execute
            if (db.contactName(chatId) != null) return@execute
            db.upsertContact(
                chatId, name,
                if (isPhoneId(chatId)) chatId.substringBefore('@') else "",
                isSelf = false, isGroup = false, isSaved = true,
            )
            notifyChatsChanged()
        }
    }

    fun searchSlice(chatId: String, msgId: String, newer: Boolean): List<MessageRow> =
        proto(chatId).searchSlice(chatId, msgId, newer)

    fun chatPhotos(chatId: String, msgId: String, newer: Boolean?): List<MessageRow> =
        proto(chatId).chatPhotos(chatId, msgId, newer)

    fun searchMedia(chatId: String, msgId: String): String =
        proto(chatId).searchMedia(chatId, msgId)

    fun requestChatHistory(chatId: String) = proto(chatId).requestHistoryPage(chatId)

    fun isHistoryExhausted(chatId: String): Boolean = proto(chatId).isHistoryExhausted(chatId)

    private class SeekState(
        val chatId: String, val targetId: String, var anchor: Db.MsgRef, var pagesLeft: Int,
    ) {
        var busyRetriesLeft: Int = 40
    }
    @Volatile private var seek: SeekState? = null

    fun seekMessage(chatId: String, targetId: String, maxPages: Int) =
        proto(chatId).seekMessage(chatId, targetId, maxPages)

    private fun seekMessageWa(chatId: String, targetId: String, maxPages: Int) = executor.execute {
        if (db.hasMessage(chatId, targetId)) { notifySeek(chatId, targetId, true); return@execute }
        val anchor = oldestAnchor(chatId) ?: return@execute notifySeek(chatId, targetId, false)
        seek = SeekState(chatId, targetId, anchor, maxPages)
        driveSeekPage()
    }

    private fun driveSeekPage() {
        val s = seek ?: return
        if (db.hasMessage(s.chatId, s.targetId)) { seek = null; notifySeek(s.chatId, s.targetId, true); return }
        if (s.pagesLeft <= 0) { seek = null; notifySeek(s.chatId, s.targetId, false); return }
        if (sendHistoryPage(s.chatId, s.anchor, forExport = false, forSeek = true) != null) {
            s.pagesLeft--
        } else if (s.busyRetriesLeft-- > 0) {
            main.postDelayed({ executor.execute { driveSeekPage() } }, 400)
        } else {
            seek = null
            notifySeek(s.chatId, s.targetId, false)
        }
    }

    internal fun notifySeek(chatId: String, msgId: String, found: Boolean) =
        notifyUi { it.onSeekResult(chatId, msgId, found) }

    fun cancelSeek() = executor.execute { seek = null }

    fun requestInitialHistory(chatId: String) = proto(chatId).requestInitialHistory(chatId)

    private class HistoryReq(
        val chatId: String, val anchorId: String, val forExport: Boolean, val gen: Long,
        val forSeek: Boolean = false, val forSyncAll: Boolean = false, val forGap: Boolean = false,
    )
    private fun oldestAnchor(chatId: String) =
        db.oldestMessage(chatId)?.let { Db.MsgRef(baseMessageId(it.id), it.senderId, it.fromMe, it.timeSent) }

    @Volatile private var historyInFlight: HistoryReq? = null
    private var historyGen = 0L
    private val historyAnchor = ConcurrentHashMap<String, Db.MsgRef>()

    private fun sendHistoryPage(
        chatId: String, anchor: Db.MsgRef, forExport: Boolean, forSeek: Boolean = false,
        forGap: Boolean = false,
    ): HistoryReq? {
        if (historyInFlight != null) return null
        val gen = ++historyGen
        if (!waOk(
                "history", "chat_id" to chatId, "before_id" to anchor.id, "before_ts" to anchor.ts,
                "before_outgoing" to anchor.fromMe, "limit" to HISTORY_PAGE, "for_export" to forExport,
            )
        ) return null
        val req = HistoryReq(
            chatId, anchor.id, forExport, gen, forSeek,
            forSyncAll = !forExport && !forSeek && !forGap && syncAllChat == chatId, forGap = forGap,
        )
        historyInFlight = req
        main.postDelayed({ executor.execute { historyTimeout(gen) } }, HISTORY_TIMEOUT_MS)
        return req
    }

    private fun historyTimeout(gen: Long) {
        val req = historyInFlight ?: return
        if (req.gen != gen) return
        historyInFlight = null
        Log.w(TAG, "history request timed out for ${req.chatId}")
        if (req.forGap) {
            main.postDelayed({ executor.execute { driveGap() } }, GAP_RETRY_MS)
            return
        }
        if (req.forSeek) {
            seek?.let { s ->
                if (s.chatId == req.chatId) { seek = null; notifySeek(s.chatId, s.targetId, false) }
            }
            return
        }
        if (req.forExport) chatExport?.let { if (it.chatId == req.chatId) finishExport(it, complete = false) }
        else if (req.forSyncAll) endSyncAll(req.chatId, complete = false)
    }

    private class GapRun(val chatId: String, var anchor: Db.MsgRef, val floor: Long) {
        var batches = 0
        var askedAnchor = false
    }

    private val gapQueue = ArrayDeque<String>()
    private var gapRun: GapRun? = null
    private var lastCatchUp = 0L
    @Volatile private var appStateSynced = false

    private fun catchUpIfBehind() = executor.execute {
        val now = System.currentTimeMillis()
        if (now - lastCatchUp < CATCH_UP_THROTTLE_MS) return@execute
        lastCatchUp = now
        for (gap in db.gaps()) {
            if (gap.resumes >= GAP_MAX_RESUMES) { db.closeGap(gap.chatId); continue }
            db.resumeGap(gap.chatId)
            queueGap(gap.chatId)
        }
        val behind = waBehindChats().filter { caughtUp[it.chatId] != it.lastTime }
        if (behind.isEmpty()) return@execute driveGap()
        for (b in behind) caughtUp[b.chatId] = b.lastTime
        waCall("recent_conversations")
        behind.filter { it.newest > 0 }.minOfOrNull { it.newest }?.let { from ->
            waCall("full_history", "from_ms" to from * 1000, "days" to (now / 1000 - from) / 86_400 + 1)
        }
        if (openBehindGaps(behind) && !appStateSynced) {
            Thread {
                appStateSynced = waOk("full_app_state_sync")
                executor.execute {
                    openBehindGaps(waBehindChats())
                    driveGap()
                }
            }.start()
        }
        driveGap()
    }

    private val caughtUp = HashMap<String, Long>()

    private var gapRetryPending = false

    private var historyWanted: String? = null

    private fun retryGapLater() {
        if (gapRetryPending) return
        gapRetryPending = true
        main.postDelayed({ executor.execute { gapRetryPending = false; driveGap() } }, 2_000)
    }

    private fun waBehindChats() = db.behindChats().filter { isWaId(it.chatId) }

    private fun openBehindGaps(behind: List<Db.Behind>): Boolean {
        var unanchored = false
        for (b in behind) {
            val a = db.anchor(b.chatId)
            if (a != null && a.ts > b.newest) openGap(b.chatId, a, b.newest) else unanchored = true
        }
        return unanchored
    }

    private fun openGap(chatId: String, anchor: Db.MsgRef, floor: Long) {
        db.openGap(chatId, anchor, floor)
        queueGap(chatId)
    }

    private fun queueGap(chatId: String) {
        if (gapRun?.chatId != chatId && chatId !in gapQueue) gapQueue.add(chatId)
    }

    private fun driveGap() {
        if (state != "connected") return
        if (historyWanted != null) return retryGapLater()
        val run = gapRun ?: run {
            val chatId = gapQueue.removeFirstOrNull() ?: return
            val gap = db.gap(chatId) ?: return driveGap()
            GapRun(chatId, gap.anchor, gap.floor).also { gapRun = it }
        }
        val a = run.anchor
        if (sendHistoryPage(run.chatId, a, forExport = false, forGap = true) == null) {
            if (historyInFlight == null) {
                gapRun = null
                return
            }
            return retryGapLater()
        }
        if (!run.askedAnchor) {
            run.askedAnchor = true
            if ((a.fromMe || a.senderId.isNotEmpty()) && !db.hasMessage(run.chatId, a.id)) {
                waCall("request_unavailable", "chat_id" to run.chatId, "sender_id" to a.senderId, "message_id" to a.id)
            }
        }
    }

    private fun onGapPage(chatId: String, exhausted: Boolean, oldest: Db.MsgRef) {
        val run = gapRun ?: return
        if (run.chatId != chatId) return
        if (exhausted || oldest.ts <= run.floor) {
            db.closeGap(chatId)
            gapRun = null
        } else {
            run.anchor = oldest
            db.moveGap(chatId, oldest)
            if (++run.batches >= GAP_MAX_BATCHES) gapRun = null
        }
        notifyChat(chatId)
        driveGap()
    }

    override fun onChatAnchor(
        chatId: String, msgId: String, senderId: String, fromMe: Boolean, timestamp: Long, live: Boolean,
    ) = executor.execute {
        if (wiping) return@execute
        val anchor = Db.MsgRef(msgId, senderId, fromMe, timestamp)
        db.saveAnchor(chatId, anchor)
        if (!live || isNewsletterId(chatId) || db.hasMessage(chatId, msgId)) return@execute
        val newest = db.newestTime(chatId)
        if (timestamp > newest + 60) {
            openGap(chatId, anchor, newest)
            driveGap()
        }
    }

    private fun requestHistoryPageWa(chatId: String, retryIfBusy: Boolean = false) {
        if (historyWanted == chatId) historyWanted = null
        if (chatId in historyExhausted) { endSyncAll(chatId, complete = true); return }
        val anchor = historyAnchor[chatId]
            ?: oldestAnchor(chatId)
        if (anchor == null) { endSyncAll(chatId, complete = true); return }
        historyAnchor[chatId] = anchor
        if (sendHistoryPage(chatId, anchor, forExport = false) != null) return
        val gapBusy = historyInFlight?.forGap == true
        if (gapBusy) historyWanted = chatId
        if (gapBusy || (retryIfBusy && syncAllChat == chatId)) {
            main.postDelayed({ executor.execute { requestHistoryPageWa(chatId, true) } }, 500)
        }
    }

    override fun onChatHistoryDelivered(
        chatId: String, count: Long, forExport: Boolean,
        oldestId: String, oldestTime: Long, oldestFromMe: Boolean,
    ) = executor.execute {
        val req = historyInFlight
        if (req == null || req.chatId != chatId || req.forExport != forExport) return@execute
        historyInFlight = null
        val exhausted = count == 0L || oldestId.isEmpty() || oldestId == req.anchorId
        if (req.forGap) {
            onGapPage(chatId, exhausted, Db.MsgRef(oldestId, "", oldestFromMe, oldestTime))
            return@execute
        }
        if (req.forSeek) {
            val s = seek
            if (s == null || s.chatId != chatId) return@execute
            if (req.anchorId != s.anchor.id) return@execute
            when {
                db.hasMessage(chatId, s.targetId) -> { seek = null; notifySeek(chatId, s.targetId, true) }
                exhausted -> { seek = null; notifySeek(chatId, s.targetId, false) }
                else -> { s.anchor = Db.MsgRef(oldestId, "", oldestFromMe, oldestTime); driveSeekPage() }
            }
            return@execute
        }
        if (forExport) {
            val ex = chatExport ?: return@execute
            if (ex.chatId != chatId) return@execute
            if (exhausted) { finishExport(ex, complete = true); return@execute }
            ex.anchor = Db.MsgRef(oldestId, "", oldestFromMe, oldestTime)
            notifyExportProgress(ex)
            requestExportPage(ex)
            return@execute
        }
        if (syncAllChat == chatId && !req.forSyncAll) return@execute
        if (exhausted) {
            historyExhausted.add(chatId)
            endSyncAll(chatId, complete = true)
        } else {
            historyAnchor[chatId] = Db.MsgRef(oldestId, "", oldestFromMe, oldestTime)
            continueSyncAll(chatId)
        }
    }

    @Volatile private var syncAllChat: String? = null
    @Volatile private var syncAllRounds = 0

    fun syncAllProgress(chatId: String): Int = proto(chatId).syncAllProgress(chatId)

    internal fun asymptoticProgress(rounds: Int): Int = 100 * rounds / (rounds + 1)

    fun syncAllHistory(chatId: String): Boolean = proto(chatId).syncAllHistory(chatId)

    private fun syncAllHistoryWa(chatId: String): Boolean {
        if (chatExport != null) return false
        val cur = syncAllChat
        if (cur != null && cur != chatId) return false
        if (cur == chatId) return true
        executor.execute {
            if (chatExport != null || (syncAllChat != null && syncAllChat != chatId)) return@execute
            historyExhausted.remove(chatId)
            db.newestMessage(chatId)?.let {
                historyAnchor[chatId] = Db.MsgRef(it.id, it.senderId, it.fromMe, it.timeSent)
            }
            syncAllChat = chatId
            syncAllRounds = 0
            notifySyncAll(chatId, 0)
            requestHistoryPageWa(chatId, retryIfBusy = true)
        }
        return true
    }

    private fun continueSyncAll(chatId: String) {
        if (syncAllChat != chatId) return
        syncAllRounds++
        notifySyncAll(chatId, syncAllProgress(chatId))
        requestHistoryPageWa(chatId, retryIfBusy = true)
    }

    private fun endSyncAll(chatId: String, complete: Boolean) {
        if (syncAllChat != chatId) return
        syncAllChat = null
        syncAllRounds = 0
        notifySyncAll(chatId, if (complete) 100 else -1)
    }

    private fun cancelSyncAllQuietly(chatId: String) {
        if (syncAllChat != chatId) return
        syncAllChat = null
        syncAllRounds = 0
    }

    internal fun notifySyncAll(chatId: String, progress: Int) =
        notifyUi { it.onChatSyncProgress(chatId, progress) }

    private class ChatExport(val chatId: String, val uri: android.net.Uri) {
        val collected = ConcurrentHashMap<String, MessageRow>()
        val revoked: MutableSet<String> = ConcurrentHashMap.newKeySet()
        @Volatile var anchor: Db.MsgRef? = null
        var busyRetriesLeft: Int = 40
    }

    @Volatile private var chatExport: ChatExport? = null

    fun exportProgress(chatId: String): Int = proto(chatId).exportProgress(chatId)

    fun exportChat(chatId: String, uri: android.net.Uri): Boolean = proto(chatId).exportChat(chatId, uri)

    private fun exportChatWa(chatId: String, uri: android.net.Uri): Boolean {
        if (chatExport != null) return false
        val cur = syncAllChat
        if (cur != null && cur != chatId) return false
        executor.execute {
            if (chatExport != null || (syncAllChat != null && syncAllChat != chatId)) return@execute
            cancelSyncAllQuietly(chatId)
            val ex = ChatExport(chatId, uri)
            chatExport = ex
            val oldest = oldestAnchor(chatId)
            if (oldest == null || chatId in historyExhausted) {
                finishExport(ex, complete = true)
                return@execute
            }
            ex.anchor = oldest
            notifyExportProgress(ex)
            requestExportPage(ex)
        }
        return true
    }

    private fun requestExportPage(ex: ChatExport) {
        executor.execute {
            if (chatExport !== ex) return@execute
            val anchor = ex.anchor ?: return@execute finishExport(ex, complete = false)
            if (sendHistoryPage(ex.chatId, anchor, forExport = true) == null) {
                if (ex.busyRetriesLeft-- > 0) {
                    main.postDelayed({ requestExportPage(ex) }, 500)
                } else {
                    Log.w(TAG, "history slot busy too long; ending export of ${ex.chatId}")
                    finishExport(ex, complete = false)
                }
            }
        }
    }

    private fun notifyExportProgress(ex: ChatExport) {
        val fetched = ex.collected.size
        notifyUi { it.onChatExportProgress(ex.chatId, fetched) }
    }

    private fun finishExport(ex: ChatExport, complete: Boolean) {
        if (chatExport !== ex) return
        chatExport = null
        executor.execute { writeExport(ex, complete) }
    }

    internal fun releaseExportUri(uri: android.net.Uri) {
        val ctx = appContext ?: return
        try {
            ctx.contentResolver.releasePersistableUriPermission(
                uri, android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        } catch (e: SecurityException) {
        }
    }

    private fun writeExport(ex: ChatExport, complete: Boolean) =
        writeExportRows(ex.chatId, ex.uri, complete) {
            val all = LinkedHashMap<String, MessageRow>()
            for (m in ex.collected.values) all[m.id] = m
            ex.collected.clear()
            for (m in db.messages(ex.chatId, Int.MAX_VALUE)) all[m.id] = m
            all.values.sortedBy { it.timeSent }
        }

    internal fun writeExportRows(
        chatId: String, uri: android.net.Uri, complete: Boolean,
        onWritten: () -> Unit = {}, rows: () -> List<MessageRow>,
    ) {
        val ctx = appContext ?: return
        var messages = 0
        val success = try {
            val sorted = rows()
            messages = sorted.size
            ChatExporter.write(ctx, db, chatId, uri, sorted)
            true
        } catch (e: Throwable) {
            Log.w(TAG, "export write failed: $e")
            false
        }
        onWritten()
        releaseExportUri(uri)
        notifyUi { it.onChatExportDone(chatId, messages, complete, success) }
    }

    override fun onExportMessage(
        chatId: String, msgId: String, senderId: String, text: String, fromMe: Boolean,
        timeSent: Long, msgType: String, fileId: String, senderName: String, isEdited: Boolean,
    ) {
        val ex = chatExport ?: return
        if (ex.chatId != chatId) return
        if (msgId in ex.revoked || albumParentId(msgId) in ex.revoked || db.isRevoked(chatId, msgId)) return
        val row = MessageRow(
            msgId, chatId, senderId, text, fromMe, timeSent, isRead = true,
            msgType = msgType, fileId = fileId, senderName = senderName,
            edited = isEdited, editTime = if (isEdited) timeSent else 0,
        )
        ex.collected.merge(msgId, row, ::mergeEdit)
    }

    private fun mergeEdit(prev: MessageRow, next: MessageRow): MessageRow = when {
        !next.edited ->
            if (prev.edited) next.copy(text = prev.text, edited = true, editTime = prev.editTime) else next
        next.editTime < prev.editTime -> prev
        else -> prev.copy(text = next.text, edited = true, editTime = next.editTime)
    }

    override fun onExportRevoke(chatId: String, msgId: String) {
        val ex = chatExport ?: return
        if (ex.chatId != chatId) return
        ex.revoked.add(msgId)
        ex.collected.keys.removeIf { it == msgId || albumParentId(it) == msgId }
    }

    fun markChatRead(chatId: String) = proto(chatId).markChatRead(chatId)

    fun reportVisible(chatId: String, msgIds: List<String>) =
        proto(chatId).reportVisible(chatId, msgIds)

    private fun markChatReadWa(chatId: String) = executor.execute {
        db.latestUnread(chatId) ?: return@execute
        val latest = db.latestUnread(chatId, remoteOnly = true)
        db.markChatRead(chatId)
        if (latest != null) waCall("mark_read", "chat_id" to chatId, "messages" to listOf(Rpc.ref(latest)))
        notifyChatsChanged()
    }

    fun selfIdOf(chatId: String): String = Accounts.ofChat(chatId).selfId()

    fun resolveChatId(chatId: String): String {
        if (connId < 0 || isTg(chatId) || !chatId.endsWith("@lid")) return chatId
        return waCall("resolve_chat_id", "chat_id" to chatId).str("chat_id").ifEmpty { chatId }
    }

    fun fetchPrivacySettings(onResult: (Map<String, String>?) -> Unit) = executor.execute {
        val levels = waCall("privacy").obj?.optJSONObject("levels")
        val map = levels?.keys()?.asSequence()?.associateWith { levels.optString(it) }
        main.post { onResult(map) }
    }

    fun setPrivacySetting(name: String, value: String, onResult: (Boolean) -> Unit) =
        executor.execute {
            val ok = waOk("set_privacy", "setting" to name, "level" to value)
            main.post { onResult(ok) }
        }

    fun myName(): String = waCall("profile").str("name")

    fun setMyName(name: String, onResult: (Boolean) -> Unit) = executor.execute {
        val ok = waOk("update_profile", "name" to name)
        main.post { onResult(ok) }
    }

    fun fetchMyAbout(onResult: (String) -> Unit) = executor.execute {
        val about = waCall("profile").str("about")
        main.post { onResult(about) }
    }

    fun setAbout(text: String, onResult: (Boolean) -> Unit) = executor.execute {
        val ok = waOk("update_profile", "about" to text)
        main.post { onResult(ok) }
    }

    fun setProfilePicture(jpegPath: String, onResult: (Boolean) -> Unit) = mediaExecutor.execute {
        val ok = waOk("set_avatar", "path" to jpegPath)
        main.post { onResult(ok) }
    }

    fun groupMembers(chatId: String): List<GroupMember> {
        if (!isGroupId(chatId)) return emptyList()
        return proto(chatId).groupMembers(chatId).sortedBy { it.name.lowercase() }
    }

    class PeerInfo(val phone: String, val nickname: String, val about: String)

    fun peerInfo(chatId: String): PeerInfo = proto(chatId).peerInfo(chatId)

    fun canPost(chatId: String): Boolean = !db.hasLeft(chatId) && proto(chatId).canPost(chatId)

    fun getAvatarPath(chatId: String): String =
        proto(chatId).avatarPath(chatId, big = false, cachedOnly = false)

    fun getCachedAvatarPath(chatId: String): String =
        proto(chatId).avatarPath(chatId, big = false, cachedOnly = true)

    fun bestAvatarPath(chatId: String): String =
        proto(chatId).avatarPath(chatId, big = true, cachedOnly = false)
            .ifEmpty { getAvatarPath(chatId) }

    fun openAvatar(activity: android.app.Activity, chatId: String) {
        mediaExecutor.execute {
            val path = bestAvatarPath(chatId)
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                if (path.isEmpty()) {
                    android.widget.Toast.makeText(activity, R.string.no_avatar, android.widget.Toast.LENGTH_SHORT).show()
                } else {
                    activity.startActivity(
                        android.content.Intent(activity, ImageViewActivity::class.java)
                            .putExtra("path", path).putExtra("chatId", chatId)
                    )
                }
            }
        }
    }

    @Volatile private var wiping = false

    fun logout() = executor.execute {
        chatExport?.let { ex ->
            chatExport = null
            writeExport(ex, complete = false)
        }
        syncAllChat?.let { endSyncAll(it, complete = false) }
        wiping = true
        try {
            waCall("logout")
            db.clearWaData()
        } finally {
            wiping = false
        }
        main.post { if (isWaId(AudioPlayer.currentChatId)) AudioPlayer.stop() }
        selfIdMemo = ""
        if (isWaId(activeChatId)) activeChatId = ""
        autoPlayKey?.let {
            if (isWaId(it.substringBeforeLast('/'))) main.post { disarmAutoPlay() }
        }
        historyInFlight = null
        seek = null
        historyAnchor.clear()
        historyExhausted.clear()
        syncAllChat = null
        syncAllRounds = 0
        gapRun = null
        gapQueue.clear()
        caughtUp.clear()
        historyWanted = null
        lastCatchUp = 0
        appStateSynced = false
        pendingMute.clear()
        appContext?.let { Prefs.clearChatPrefsWhere(it) { id -> isWaId(id) } }
        downloading.removeAll { isWaId(it.substringBeforeLast('/')) }
        userRequestedDownloads.removeAll { isWaId(it.substringBeforeLast('/')) }
        autoRetriedFailures.removeAll { isWaId(it.substringBeforeLast('/')) }
        online.keys.removeAll { isWaId(it) }
        lastSeen.keys.removeAll { isWaId(it) }
        presenceSubscribed.keys.removeAll { isWaId(it) }
        lastSeenApprox.keys.removeAll { isWaId(it) }
        chatStates.keys.removeAll { isWaId(it) }
        main.post {
            chatActors.keys.removeAll { isWaId(it) }
            val gone = stateClearers.keys.filter { isWaId(it.substringBefore(KEY_SEP)) }
            for (key in gone) stateClearers.remove(key)?.let { main.removeCallbacks(it) }
        }
        appContext?.let { ctx -> Notifications.cancelMessagesFor(ctx) { id -> isWaId(id) } }
        notifyChatsChanged()
    }

    internal fun isWaId(id: String): Boolean =
        id.isNotEmpty() && Accounts.ofChat(id).proto == ProtoPicker.WA

    internal fun onFileTransferDone(chatId: String, msgId: String, filePath: String, status: Int) =
        settleTransfer(listOf(chatId), chatId, msgId, filePath, status)

    private fun settleTransfer(
        chatIds: List<String>, playChatId: String, msgId: String, filePath: String, status: Int,
    ) {
        val keys = chatIds.map { "$it/$msgId" }
        for (key in keys) {
            downloading.remove(key)
            fileWaits[key]?.countDown()
        }
        for (id in chatIds) {
            progressWritten.remove(msgKey(id, msgId))
            progressLatest.remove(msgKey(id, msgId))
            if (status == 2) {
                db.setFileDone(id, msgId, 0)
                appContext?.let { Thumbs.discard(it, id, msgId) }
            }
        }
        val requested = keys.count { userRequestedDownloads.remove(it) } > 0
        if (status == 3 && requested) toastUi(R.string.download_failed)
        if (autoPlayKey in keys) {
            main.post { disarmAutoPlay() }
            if (status == 2 && filePath.isNotEmpty()) {
                playChained(filePath, playChatId, msgId)
            } else {
                endChain()
            }
        }
    }

    fun addListener(l: UiListener) = listeners.add(l)
    fun removeListener(l: UiListener) = listeners.remove(l)

    private val notifyRunnable = Runnable {
        val chats: List<Pair<String, Set<String>?>>
        val chatsListChanged: Boolean
        val contactsDidChange: Boolean
        synchronized(changedChats) {
            chats = changedChats.map { (id, rows) -> id to rows?.toSet() }
            chatsListChanged = chatsChanged
            contactsDidChange = contactsChanged
            changedChats.clear()
            chatsChanged = false
            contactsChanged = false
            notifyPending = false
        }
        for (l in listeners) {
            if (contactsDidChange) l.onContactsChanged()
            if (chatsListChanged) l.onChatsChanged()
            for ((chatId, rows) in chats) l.onMessagesChanged(chatId, rows)
        }
    }

    private fun scheduleNotify() {
        synchronized(changedChats) {
            if (notifyPending) return
            notifyPending = true
        }
        main.postDelayed(notifyRunnable, 150)
    }

    internal fun notifyChat(chatId: String) {
        synchronized(changedChats) {
            changedChats[chatId] = null
            chatsChanged = true
        }
        scheduleNotify()
    }

    internal fun notifyChatRow(chatId: String, msgId: String) {
        synchronized(changedChats) {
            if (changedChats.containsKey(chatId)) {
                changedChats[chatId]?.add(msgId)
            } else {
                changedChats[chatId] = hashSetOf(msgId)
            }
            chatsChanged = true
        }
        scheduleNotify()
    }

    internal fun notifyChatsChanged() {
        synchronized(changedChats) { chatsChanged = true }
        scheduleNotify()
    }

    private val channelLiveUntil = ConcurrentHashMap<String, Long>()

    private fun subscribeChannel(chatId: String) {
        if (!isNewsletterId(chatId) || connId < 0 || state != "connected") return
        if (System.currentTimeMillis() < (channelLiveUntil[chatId] ?: 0L)) return
        mediaExecutor.execute {
            val seconds = waCall("channel_open", "chat_id" to chatId).obj?.optLong("until") ?: 0L
            if (seconds <= 0) return@execute
            channelLiveUntil[chatId] = System.currentTimeMillis() + seconds * 1000
            retryScheduler.schedule(
                { if (activeChatId == chatId) subscribeChannel(chatId) }, seconds, TimeUnit.SECONDS,
            )
        }
    }

    override fun onStateChanged(state: String) {
        val wasConnected = this.state == "connected"
        this.state = state
        Log.i(TAG, "state: $state")
        if (state == "logged_out") Calls.onLoggedOut()
        if (state == "connected" && !wasConnected) {
            reconcileMutes()
            presenceSubscribed.clear()
            sendOnline()
            channelLiveUntil.clear()
            subscribeChannel(activeChatId)
            refetchUnsupported(activeChatId)
            catchUpIfBehind()
        }
        notifyAccountState(ProtoPicker.WA, state)
    }

    override fun onQrCode(code: String) =
        notifyUi { it.onQrCode(ProtoPicker.WA, code) }

    override fun onPairCode(code: String) = notifyUi { it.onPairCode(code) }

    override fun onPairError(message: String) =
        notifyUi { it.onPairError(ProtoPicker.WA, message) }

    override fun onSyncProgress(progress: Long) {
        syncProgress = progress.toInt()
        notifyUi { it.onSyncProgress(progress.toInt()) }
    }

    override fun onContact(
        id: String, name: String, phone: String, isSelf: Boolean, isGroup: Boolean, isSaved: Boolean,
    ) {
        if (wiping) return
        db.upsertContact(id, name, phone, isSelf, isGroup, isSaved)
        notifyContactsChangedInternal()
    }

    override fun onChat(chatId: String, name: String, unreadCount: Long, isArchived: Boolean, lastMessageTime: Long) {
        if (wiping) return
        db.upsertChat(chatId, name, isArchived, lastMessageTime)
        notifyChatsChanged()
    }

    override fun onContactsSynced() = executor.execute { reconcileLidChats() }

    private fun reconcileLidChats() {
        if (connId < 0) return
        var merged = false
        for (lid in db.lidChats()) {
            val pn = waCall("resolve_chat_id", "chat_id" to lid).str("chat_id")
            if (pn.isEmpty() || pn == lid) continue
            if (db.mergeChat(lid, pn)) {
                merged = true
                if (activeChatId == lid) activeChatId = pn
                rekeyChatState(lid, pn)
                notifyUi { it.onChatMerged(lid, pn) }
            }
        }
        if (merged) notifyChatsChanged()
    }

    private fun rekeyChatState(fromId: String, toId: String) {
        historyAnchor.remove(fromId)?.let { historyAnchor.putIfAbsent(toId, it) }
        if (historyExhausted.remove(fromId)) historyExhausted.add(toId)
        appContext?.let { ctx ->
            if (Prefs.historyComplete(ctx, fromId)) Prefs.setHistoryComplete(ctx, toId)
            Prefs.clearHistoryComplete(ctx, fromId)
            Prefs.draft(ctx, fromId).takeIf { it.isNotEmpty() }
                ?.let { Prefs.setDraft(ctx, toId, it) }
            Prefs.setDraft(ctx, fromId, "")
        }
        if (syncAllChat == fromId) syncAllChat = toId
        if (pendingMute.remove(fromId)) pendingMute.add(toId)
        chatStates.remove(fromId)?.let { chatStates.putIfAbsent(toId, it) }
        appContext?.let { ctx -> notifyExecutor.execute { Notifications.rekey(ctx, fromId, toId) } }
        main.post {
            chatActors.remove(fromId)?.let { actors -> chatActors[toId] = actors }
            recomputeChatState(toId)
        }
    }

    private val resendPending: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private fun requestResend(
        chatId: String, keys: List<Pair<String, String>>, pending: MutableSet<String> = resendPending,
    ): Boolean {
        if (keys.isEmpty()) return false
        val ids = keys.map { it.first }
        pending.addAll(ids)
        val refs = keys.map { (msgId, senderId) -> Rpc.ref(msgId, senderId) }
        if (waOk("refetch", "chat_id" to chatId, "messages" to refs)) return true
        pending.removeAll(ids.toSet())
        return false
    }

    private fun refetchUnsupported(chatId: String) {
        if (chatId.isEmpty() || isNewsletterId(chatId) || proto(chatId) !== WaTransport) return
        executor.execute {
            if (state != "connected") return@execute
            val keys = db.unsupportedToRefetch(chatId, REFETCH_BATCH)
            if (requestResend(chatId, keys)) db.markRefetched(chatId, keys.map { it.first })
        }
    }

    private val missingPlayed = ConcurrentHashMap<String, Boolean>()
    private val missingAsked: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val resendDropped: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val deletedHere: MutableSet<String> = ConcurrentHashMap.newKeySet()

    override fun onMessageRef(chatId: String, msgIds: List<String>, senderId: String, reason: String) = executor.execute {
        if (wiping || senderId.isEmpty() || isNewsletterId(chatId)) return@execute
        val seen = reason == "read" || reason == "played"
        val canAsk = state == "connected" && syncProgress !in 0..99 &&
            historyInFlight?.chatId != chatId && gapRun?.chatId != chatId && chatId !in gapQueue
        val candidates = msgIds.filter {
            it.isNotEmpty() && msgKey(chatId, it) !in deletedHere && (seen || it !in missingAsked)
        }
        if (candidates.isEmpty() || (!seen && !canAsk)) return@execute
        val missing = candidates - db.storedIds(chatId, candidates)
        if (reason == "played") missing.forEach { missingPlayed[it] = true }
        else if (reason == "read") missing.forEach { missingPlayed.putIfAbsent(it, false) }
        if (!canAsk) return@execute
        requestResend(chatId, missing.filter { it !in missingAsked }.map { it to senderId }, missingAsked)
    }

    override fun onMessage(
        chatId: String, msgId: String, senderId: String, text: String,
        fromMe: Boolean, timeSent: Long, isRead: Boolean, msgType: String, fileId: String,
        fileSize: Long, latitude: Double, longitude: Double,
        isHistory: Boolean, isEdited: Boolean, quotedId: String, quotedText: String,
        quotedType: String, senderName: String, isForwarded: Boolean, fileName: String, durationS: Int,
    ) {
        if (wiping) return
        val baseId = baseMessageId(msgId)
        if (!isHistory && baseId != msgId && msgKey(chatId, baseId) in resendDropped) return
        val isResend = resendPending.remove(msgId)
        var newestBefore = 0L
        var oldRecovered = false
        if (!isHistory && msgId in missingAsked && !db.hasMessage(chatId, msgId)) {
            val oldest = db.oldestMessage(chatId)?.timeSent
            if (oldest != null && timeSent < oldest) {
                resendDropped.add(msgKey(chatId, msgId))
                return
            }
            newestBefore = db.newestTime(chatId)
            oldRecovered = timeSent <= newestBefore
        }
        val played = missingPlayed[baseId]
        val gapFloor = if (!isHistory && !isNewsletterId(chatId)) db.behindFloor(chatId) else null
        ingestMessage(
            MessageRow(
                msgId, chatId, senderId, text, fromMe, timeSent, isRead || played != null, msgType, fileId,
                fileSize = fileSize,
                edited = isEdited, editTime = if (isEdited) timeSent else 0,
                quotedId = quotedId, quotedText = quotedText,
                quotedType = quotedType, senderName = senderName,
                forwarded = isForwarded, latitude = latitude, longitude = longitude,
                fileName = fileName, duration = durationS,
            ),
            notify = !isHistory && !isResend && !oldRecovered && msgType != UNDECRYPTABLE_TYPE && albumParentId(msgId) == null &&
                db.storedType(chatId, msgId).let { it == null || it == UNDECRYPTABLE_TYPE },
            fetchMedia = !isHistory,
        )
        if (played == true) onMessagePlayed(chatId, msgId)
        if (gapFloor != null) executor.execute {
            openGap(chatId, Db.MsgRef(msgId, senderId, fromMe, timeSent), gapFloor)
            driveGap()
        }
        if (newestBefore > 0 && timeSent > newestBefore) {
            val anchor = Db.MsgRef(msgId, senderId, fromMe, timeSent)
            main.postDelayed({
                executor.execute {
                    if (wiping) return@execute
                    openGap(chatId, anchor, newestBefore)
                    driveGap()
                }
            }, RESEND_GAP_DELAY_MS)
        }
    }

    private fun memberName(id: String): String = db.displayName(id).takeUnless { it == id }
        ?: appContext?.getString(R.string.ev_a_member) ?: id

    internal fun ingestMessage(
        incoming: MessageRow,
        notify: Boolean,
        fetchMedia: Boolean,
        bump: Boolean = !incoming.edited,
        afterStore: () -> Unit = {},
    ) {
        if (incoming.id.isEmpty()) { Log.w(TAG, "message with empty id for ${incoming.chatId}"); return }
        if (incoming.fromMe && incoming.msgType == "left" && db.isDeleted(incoming.chatId)) return
        val revoked = !incoming.fromMe && db.isRevoked(incoming.chatId, incoming.id)
        val row = incoming.copy(
            text = if (incoming.msgType !in ID_LIST_EVENT_TYPES) incoming.text
            else incoming.text.split(',').filter { it.isNotEmpty() }.joinToString(", ") { memberName(it) },
            isRead = incoming.isRead || revoked,
        )
        db.upsertMessage(row)
        afterStore()
        if (notify && !row.fromMe && !row.edited) clearChatActor(row.chatId, row.senderId)
        if (bump && !revoked) {
            val kept = if (row.fromMe) db.storedTime(row.chatId, row.id) else null
            db.bumpChat(row.chatId, kept ?: row.timeSent)
        }
        val wantsMedia = when (row.msgType) {
            "audio" -> fetchMedia || (!row.fromMe && !row.isRead)
            in FRAMED_TYPES -> fetchMedia
            else -> false
        }
        if (wantsMedia && row.fileId.isNotEmpty() && row.filePath.isEmpty()) {
            val (path, status) = db.fileState(row.chatId, row.id)
            if (status != 2 || path.isEmpty() || !java.io.File(path).exists()) {
                downloadFile(row.copy(fileStatus = status))
            }
        }
        if (notify && !row.edited && !row.fromMe && !row.isRead && row.msgType !in LEAVE_EVENT_TYPES &&
            row.chatId != activeChatId && !db.isSilenced(row.chatId)
        ) {
            postMessageNotification(row.chatId, row.senderId, row.text, row.msgType, row.timeSent)
        }
        notifyChat(row.chatId)
    }

    internal fun postMessageNotification(
        chatId: String, senderId: String, text: String, msgType: String, timeSent: Long,
    ) {
        val ctx = appContext ?: return
        if (!Prefs.flag(ctx, Prefs.NOTIFY_MESSAGES)) return
        notifyExecutor.execute {
            if (chatId == activeChatId) return@execute
            val isGroup = isGroupId(chatId)
            val chatName = db.displayName(chatId)
            val senderName = if (isGroup) db.displayName(senderId) else chatName
            val preview = messagePreview(text, msgType)
            val chatAvatar = getCachedAvatarPath(chatId)
            val senderAvatar = if (isGroup) getCachedAvatarPath(senderId) else chatAvatar
            Notifications.notifyMessage(
                ctx, chatId, chatName, senderName, preview, isGroup, timeSent, chatAvatar, senderAvatar
            )
        }
    }

    @Volatile private var activeChatOwner: Any? = null

    fun openChat(chatId: String, owner: Any? = null) {
        activeChatId = chatId
        activeChatOwner = owner
        proto(chatId).openChat(chatId)
        AudioPlayer.refreshServiceState()
        val ctx = appContext ?: return
        notifyExecutor.execute { Notifications.cancel(ctx, chatId) }
    }

    fun closeChat(chatId: String, owner: Any? = null) {
        proto(chatId).closeChat(chatId)
        if (owner != null && activeChatOwner !== owner) return
        if (activeChatId == chatId) {
            activeChatId = ""
            activeChatOwner = null
        }
        AudioPlayer.refreshServiceState()
    }

    fun watchChatActions(chatId: String, watch: Boolean) {
        if (watch) proto(chatId).openChat(chatId) else proto(chatId).closeChat(chatId)
    }

    private fun messagePreview(text: String, msgType: String): String {
        val ctx = appContext ?: return text
        val named = if (hasMention(text)) resolveMentions(text) { db.contactName(it) } else text
        return previewLabel(ctx, msgType, named, emoji = true)
    }

    override fun onMessageDeleted(chatId: String, msgId: String) {
        if (wiping) return
        if (msgId.isEmpty()) { Log.w(TAG, "revoke with empty message id for $chatId"); return }
        db.revokeMessage(chatId, msgId)
        notifyChat(chatId)
    }

    override fun onReaction(
        chatId: String, msgId: String, senderId: String, emoji: String, reactedAt: Long,
    ) {
        if (wiping) return
        if (emoji.isEmpty()) {
            db.deleteReaction(chatId, msgId, senderId)
        } else {
            db.upsertReaction(chatId, msgId, senderId, emoji, reactedAt)
        }
        notifyChatRow(chatId, msgId)
    }

    override fun onPoll(chatId: String, msgId: String, options: List<String>, multi: Boolean) {
        if (wiping) return
        db.setPollOptions(chatId, msgId, options, multi)
        db.resolvePollHashes(chatId, msgId, options)
        notifyChatRow(chatId, msgId)
    }

    override fun onPollVote(
        chatId: String, pollId: String, voterId: String, choices: List<String>, votedAt: Long,
    ) {
        if (wiping) return
        val raw = choices.joinToString(",")
        val resolved = db.pollOptions(chatId, pollId)?.let { Poll.resolveChoices(it, raw) } ?: raw
        db.upsertPollVote(chatId, pollId, voterId, resolved, votedAt)
        notifyChatRow(chatId, pollId)
    }

    override fun onServerId(chatId: String, msgId: String, serverId: Long) {
        if (wiping) return
        db.setServerId(chatId, msgId, serverId)
    }

    override fun onReactionCounts(chatId: String, msgId: String, serverId: Long, counts: List<Pair<String, Int>>) {
        if (wiping) return
        val id = msgId.ifEmpty { db.messageIdByServerId(chatId, serverId) ?: return }
        if (db.replaceCountReactions(chatId, id, counts)) notifyChatRow(chatId, id)
    }

    private val newsletterBusy = ConcurrentHashMap.newKeySet<String>()

    private fun newsletterPage(chatId: String) {
        if (connId < 0 || chatId in historyExhausted || !newsletterBusy.add(chatId)) return
        try {
            val before = db.oldestServerId(chatId)
            val n = waCall("channel_page", "chat_id" to chatId, "before" to before, "limit" to NEWSLETTER_PAGE)
                .obj?.optLong("count") ?: -1L
            if (n >= 0 && n < NEWSLETTER_PAGE && (before > 0 || n == 0L)) historyExhausted.add(chatId)
            notifyChat(chatId)
        } finally {
            newsletterBusy.remove(chatId)
        }
    }

    private const val NEWSLETTER_PAGE = 50
    private const val NEWSLETTER_REFRESH = 100

    override fun onPollClosed(chatId: String, msgId: String) {
        if (wiping) return
        db.closePoll(chatId, msgId)
        notifyChatRow(chatId, msgId)
    }

    override fun onFileDownloaded(chatId: String, msgId: String, filePath: String, status: Long) {
        if (wiping) return
        var target = chatId
        var updated = db.setFileState(chatId, msgId, filePath, status.toInt())
        if (updated == 0) {
            db.messageChat(msgId)?.let { moved ->
                target = moved
                updated = db.setFileState(moved, msgId, filePath, status.toInt())
            }
        }
        if (updated == 0 && filePath.isNotEmpty()) runCatching { java.io.File(filePath).delete() }
        settleTransfer(listOf(chatId, target).distinct(), target, msgId, filePath, status.toInt())
        notifyChatRow(target, msgId)
    }

    override fun onDownloadProgress(chatId: String, msgId: String, done: Long, total: Long) =
        postDownloadProgress(chatId, msgId, done, total)

    override fun onThumbnail(chatId: String, msgId: String, data: ByteArray) =
        storeThumbnail(chatId, msgId, data)

    override fun onMessageRead(chatId: String, msgId: String) {
        if (wiping) return
        db.markMessageRead(chatId, msgId)
        notifyChatRow(chatId, msgId)
    }

    override fun onMessagePlayed(chatId: String, msgId: String) {
        if (wiping) return
        db.setPlayed(chatId, msgId)
        notifyChatRow(chatId, msgId)
    }

    override fun onMessageSendFailed(chatId: String, msgId: String) =
        markSendFailed(chatId, msgId, retry = true)

    fun onPhotoRejected(chatId: String, msgId: String) {
        if (wiping) return
        val row = db.messagesByIds(chatId, listOf(msgId)).firstOrNull()
        if (row?.msgType != "image") {
            onMessageSendFailed(chatId, msgId)
            return
        }
        disarmSendWatchdog(chatId, msgId)
        forgetRetry(chatId, msgId)
        if (row.text.isNotEmpty()) rejectedPhotoCaptions[row.filePath] = row.text
        db.setFailedAsDocument(
            chatId, msgId, java.io.File(row.filePath).name.replace(STAGING_PREFIX, "")
        )
        settleSendAck(chatId, msgId)
        resend(chatId, msgId)
    }

    private val rejectedPhotoCaptions = ConcurrentHashMap<String, String>()

    private val STAGING_PREFIX = Regex("^(attach_\\d+_\\d+_\\d+_|share_\\d+_\\d+_\\d+_\\d+_)")

    private fun markSendFailed(chatId: String, msgId: String, retry: Boolean) {
        if (wiping) return
        disarmSendWatchdog(chatId, msgId)
        db.setSendFailed(chatId, msgId)
        settleSendAck(chatId, msgId)
        notifyChatRow(chatId, msgId)
        if (!retry) return
        if (sendInFlight.contains(msgKey(chatId, msgId))) return
        val first = retryAttempts[msgKey(chatId, msgId)] == null
        scheduleRetry(chatId, msgId)
        if (first && chatId != activeChatId) toastUi(R.string.send_failed)
    }

    fun onMessageSendOk(chatId: String, msgId: String) {
        if (wiping) return
        if (!db.hasMessage(chatId, msgId)) settledBeforeRekey = msgKey(chatId, msgId)
        disarmSendWatchdog(chatId, msgId)
        forgetRetry(chatId, msgId)
        db.clearSendMarks(chatId, msgId)
        settleSendAck(chatId, msgId)
        notifyChatRow(chatId, msgId)
    }

    @Volatile private var settledBeforeRekey = ""

    override fun onChatReadSelf(chatId: String, msgId: String) {
        if (wiping) return
        val allRead = if (msgId.isEmpty()) {
            db.markChatRead(chatId)
            true
        } else {
            db.markChatReadUpTo(chatId, msgId)
            db.latestUnread(chatId) == null
        }
        if (allRead) {
            appContext?.let { ctx -> notifyExecutor.execute { Notifications.cancel(ctx, chatId) } }
        }
        notifyChat(chatId)
    }

    override fun onMute(chatId: String, muted: Boolean) {
        if (wiping) return
        pendingMute.remove(chatId)
        db.setMuted(chatId, muted)
        notifyChatsChanged()
    }

    override fun onArchive(chatId: String, archived: Boolean) {
        if (wiping) return
        db.setArchived(chatId, archived)
        notifyChatsChanged()
    }

    override fun onStorageFlags(flags: List<Db.ChatFlags>): List<String> {
        if (wiping) return emptyList()
        val (changed, missing) = db.applyChatFlags(flags)
        if (changed) notifyChatsChanged()
        return missing
    }

    override fun onPin(chatId: String, pinned: Boolean) {
        if (wiping) return
        db.setPinned(chatId, pinned)
        notifyChatsChanged()
    }

    override fun onChatDeleted(chatId: String, deleteMedia: Boolean) =
        onChatDeletedRemotely(chatId, deleteMedia)

    override fun onAvatarChanged(chatId: String) {
        if (!wiping) AvatarLoader.refresh(chatId)
    }

    private const val KEY_SEP = "\u0000"

    internal fun msgKey(chatId: String, msgId: String) = chatId + KEY_SEP + msgId

    private val stateClearers = ConcurrentHashMap<String, Runnable>()

    override fun onChatState(chatId: String, userId: String, state: String) {
        val name = if (state != "paused" && isGroupId(chatId)) db.displayName(userId) else ""
        main.post {
            val key = chatId + KEY_SEP + userId
            stateClearers.remove(key)?.let { main.removeCallbacks(it) }
            val actors = chatActors.getOrPut(chatId) { LinkedHashMap() }
            if (state == "paused") {
                actors.remove(userId)
            } else {
                actors[userId] = ActorState(state, name)
                val clearer = Runnable {
                    stateClearers.remove(key)
                    chatActors[chatId]?.remove(userId)
                    recomputeChatState(chatId)
                }
                stateClearers[key] = clearer
                main.postDelayed(clearer, 15000)
            }
            recomputeChatState(chatId)
        }
    }

    private fun clearChatActor(chatId: String, userId: String) {
        if (!chatStates.containsKey(chatId)) return
        val group = isGroupId(chatId)
        main.post {
            val actors = chatActors[chatId] ?: return@post
            val gone = if (group) listOf(userId) else actors.keys.toList()
            var changed = false
            for (id in gone) {
                if (actors.remove(id) == null) continue
                stateClearers.remove(chatId + KEY_SEP + id)?.let { main.removeCallbacks(it) }
                changed = true
            }
            if (changed) recomputeChatState(chatId)
        }
    }

    private fun recomputeChatState(chatId: String) {
        val actors = chatActors[chatId]
        if (actors.isNullOrEmpty()) {
            chatActors.remove(chatId)
            chatStates.remove(chatId)
            for (l in listeners) l.onChatState(chatId, "paused")
        } else {
            val state = if (actors.values.all { it.state == "recording" }) "recording" else "typing"
            val names = actors.values.mapNotNull { it.name.ifEmpty { null } }
            chatStates[chatId] = ChatStateInfo(state, names.joinToString(", "), names.size)
            for (l in listeners) l.onChatState(chatId, state)
        }
    }

    override fun onPresence(userId: String, isOnline: Boolean, lastSeenTime: Long) {
        online[userId] = isOnline
        if (lastSeenTime > 0) {
            lastSeen[userId] = lastSeenTime
        }
        notifyUi { it.onPresence(userId, isOnline, lastSeenOf(userId)) }
    }

    override fun onCall(callId: String, chatId: String, state: String, reason: String) {
        Calls.onEvent(callId, chatId, state, reason)
    }

    fun callStart(chatId: String): String = if (connId < 0) "" else Wmbridge.callStart(connId, chatId)

    fun callAnswer(callId: String): Boolean = connId >= 0 && Wmbridge.callAnswer(connId, callId)

    fun callReject(callId: String) { if (connId >= 0) Wmbridge.callReject(connId, callId) }

    fun callHangup(callId: String) { if (connId >= 0) Wmbridge.callHangup(connId, callId) }

    fun callSetMuted(callId: String, muted: Boolean) {
        if (connId >= 0) Wmbridge.callSetMuted(connId, callId, muted)
    }

    fun callExchangeAudio(callId: String, pcm: ByteArray): ByteArray? =
        if (connId < 0) null else Wmbridge.callExchangeAudio(connId, callId, pcm)

    override fun onLog(level: Long, message: String) {
        when (level) {
            Wmbridge.LogError -> Log.e(TAG, message)
            Wmbridge.LogWarning -> Log.w(TAG, message)
            Wmbridge.LogDebug -> Log.d(TAG, message)
            else -> Log.i(TAG, message)
        }
    }

    internal fun notifyContactsChangedInternal() {
        synchronized(changedChats) { contactsChanged = true }
        notifyChatsChanged()
    }

    internal fun notifyTgAuth(state: String, message: String) =
        notifyUi { it.onTgAuth(state, message) }

    internal fun notifyFullSync(proto: String) = notifyUi { it.onFullSyncProgress(proto) }

    fun canSyncAllHistory(proto: String): Boolean = transport(proto).canSyncAllHistory

    internal fun notifyAccountState(proto: String, state: String) =
        notifyUi { it.onAccountState(proto, state) }

    internal fun notifyQrCode(proto: String, code: String) =
        notifyUi { it.onQrCode(proto, code) }

    internal fun notifyPairError(proto: String, code: String) =
        notifyUi { it.onPairError(proto, code) }

    fun protoEnabled(proto: String): Boolean {
        val ctx = appContext ?: return true
        return Prefs.protoEnabled(ctx, proto)
    }

    fun visibleChats(archived: Boolean? = null): List<ChatRow> = withoutHidden(db.chats(archived)) { it.id }

    fun visibleArchivedChats(): List<Pair<String, Boolean>> = withoutHidden(db.archivedChats()) { it.first }

    private fun <T> withoutHidden(chats: List<T>, id: (T) -> String): List<T> {
        val ctx = appContext ?: return chats
        val hidden = Accounts.ALL.filterNot { Prefs.protoEnabled(ctx, it.proto) }
            .map { it.proto }.toSet()
        if (hidden.isEmpty()) return chats
        return chats.filterNot { Accounts.ofChat(id(it)).proto in hidden }
    }


    internal fun runOnUi(block: () -> Unit) = main.post(block)

    private val progressLatest = ConcurrentHashMap<String, Long>()
    private val progressWritten = ConcurrentHashMap<String, Long>()

    // The bridges report every 512 KB; persisting that often is pointless churn,
    // so only checkpoint often enough that a kill loses little.
    private const val PROGRESS_WRITE_STEP = 4L shl 20

    internal fun postDownloadProgress(chatId: String, msgId: String, done: Long, total: Long) {
        val key = msgKey(chatId, msgId)
        progressLatest[key] = done
        if (done - (progressWritten[key] ?: 0L) >= PROGRESS_WRITE_STEP) {
            progressWritten[key] = done
            db.setFileDone(chatId, msgId, done)
        }
        notifyUi { it.onDownloadProgress(chatId, msgId, done, total) }
    }

    internal fun storeThumbnail(chatId: String, msgId: String, data: ByteArray) {
        val ctx = appContext ?: return
        if (data.isEmpty()) return
        lookupExecutor.execute {
            if (Thumbs.path(ctx, chatId, msgId).isNotEmpty()) return@execute
            Thumbs.store(ctx, chatId, msgId, data)
            notifyChatRow(chatId, msgId)
        }
    }

    private fun flushProgress(chatId: String, msgId: String) {
        val key = msgKey(chatId, msgId)
        progressWritten.remove(key)
        progressLatest.remove(key)?.let { db.setFileDone(chatId, msgId, it) }
    }

    internal fun postChatExportProgress(chatId: String, fetched: Int) =
        notifyUi { it.onChatExportProgress(chatId, fetched) }

    internal fun postChatExportDone(chatId: String, messages: Int, complete: Boolean, success: Boolean) =
        notifyUi { it.onChatExportDone(chatId, messages, complete, success) }
}

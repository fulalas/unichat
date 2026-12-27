package org.unichat.app

import android.content.Context
import android.util.Log
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

import org.unichat.wmbridge.Wmbridge

object Signal : BridgeListener {
    private const val TAG = "UniChatSg"
    const val PREFIX = "sg:"

    const val PNI_PREFIX = "PNI:"

    private val control = Executors.newSingleThreadExecutor()
    private val ops = Executors.newSingleThreadExecutor()

    private fun ops(work: () -> Unit) = ops.execute { if (linked) work() }
    @Volatile private var started = false
    @Volatile private var linked = false
    @Volatile var state: String = "disconnected"
        private set
    @Volatile private var appContext: Context? = null
    @Volatile private var selfIdMemo: String = ""

    fun isSgId(id: String): Boolean = id.startsWith(PREFIX)

    fun isPniId(id: String): Boolean =
        id.startsWith(PREFIX) && id.regionMatches(PREFIX.length, PNI_PREFIX, 0, PNI_PREFIX.length, true)

    fun hasSession(): Boolean = linked

    fun sg(method: String, vararg p: Pair<String, Any?>) = Rpc.call(Rpc.SIGNAL, method, Rpc.params(*p))

    private fun styleCode(style: Markup.Style) = when (style) {
        Markup.Style.BOLD -> "b"
        Markup.Style.ITALIC -> "i"
        Markup.Style.STRIKE -> "s"
        Markup.Style.CODE, Markup.Style.PRE -> "m"
    }

    private fun errOf(reply: Rpc.Reply) = if (reply.ok) "" else reply.message.ifEmpty { reply.code }

    private fun sessionLinked() = sg("has_session").obj?.optBoolean("linked") == true

    fun send(vararg p: Pair<String, Any?>): String = sg("send", *p).str("message_id")

    @Volatile private var captchaNeeded = false

    @Volatile var windowSeconds = 86_400L

    private fun registerStep(reply: Rpc.Reply): String {
        if (reply.ok) captchaNeeded = reply.obj?.optBoolean("captcha") == true
        return errOf(reply)
    }

    fun selfId(): String {
        if (!linked) return ""
        if (selfIdMemo.isEmpty()) selfIdMemo = sg("self_id").str("user_id")
        return selfIdMemo
    }

    fun init(context: Context) {
        if (started) return
        started = true
        appContext = context.applicationContext
        val dir = context.filesDir.absolutePath + "/signal"
        control.execute {
            if (!Wmbridge.signalInit(dir, this)) {
                Log.w(TAG, "signal store init failed")
                started = false
                return@execute
            }
            linked = sessionLinked()
            Log.i(TAG, "store ready, linked=$linked")
            if (linked && Prefs.protoEnabled(context, ProtoPicker.SG)) connect()
        }
    }

    fun connect() {
        if (!linked) return
        control.execute {
            val start = sg("start")
            if (!start.ok) return@execute
            start.obj?.optLong("edit_window_s")?.takeIf { it > 0 }?.let { windowSeconds = it }
            if (sg("sync_contacts").obj?.optBoolean("restored") == true) {
                appContext?.let { Prefs.setSgContactsRestored(it, true) }
            }
            discoverContacts()
        }
    }

    fun startLink() = control.execute { sg("start_link", "name" to "UniChat") }

    fun stopLink() = control.execute { sg("stop_link") }

    fun refreshContacts() {
        val ctx = appContext ?: return
        if (!linked || !Prefs.protoEnabled(ctx, ProtoPicker.SG)) return
        val now = System.currentTimeMillis()
        if (now - lastDiscovery < DISCOVERY_GAP_MS) return
        discoverContacts()
    }

    @Volatile private var lastDiscovery = 0L
    private const val DISCOVERY_GAP_MS = 60_000L

    fun discoverContacts() {
        val ctx = appContext ?: return
        lastDiscovery = System.currentTimeMillis()
        control.execute {
            val entries = PhoneBook.allEntries(ctx)
            if (entries.isEmpty()) return@execute
            val byNumber = entries.associate { PhoneBook.digitsOf(it.number) to it.name }
            namesByNumber = byNumber
            val err = errOf(sg("discover_contacts", "phones" to byNumber.keys.toList()))
            if (err.isNotEmpty()) Log.w(TAG, "contact discovery: $err")
        }
    }

    @Volatile private var namesByNumber: Map<String, String> = emptyMap()

    fun disconnect() = control.execute { sg("disconnect") }


    fun logout() = control.execute {
        linked = false
        runCatching { ops.submit(Runnable {}).get(5, TimeUnit.SECONDS) }
        runCatching { Io.files.submit(Runnable {}).get(5, TimeUnit.SECONDS) }
        sg("logout")
        started = false
        selfIdMemo = ""
        appContext?.let { ctx ->
            runCatching { java.io.File(ctx.filesDir, "signal").deleteRecursively() }
            if (Wmbridge.signalInit(ctx.filesDir.absolutePath + "/signal", this)) started = true
        }
        appContext?.let { Prefs.setSgContactsRestored(it, false) }
        Bridge.db.clearSignalData()
        Bridge.notifyChatsChanged()
    }

    fun errorText(ctx: Context, code: String): String {
        val arg = code.substringAfter(':', "")
        return when (code.substringBefore(':')) {
            "not_initialised" -> ctx.getString(R.string.signal_err_not_initialised)
            "no_session" -> ctx.getString(R.string.signal_err_no_session)
            "code_rejected" -> ctx.getString(R.string.signal_err_code_rejected)
            "not_registered" -> ctx.getString(R.string.signal_err_not_registered)
            "manifest_locked" -> ctx.getString(R.string.signal_err_manifest_locked)
            "store_failed" -> ctx.getString(R.string.signal_err_store_failed)
            "no_backup" -> ctx.getString(R.string.signal_err_no_backup)
            "wrong_pin" -> arg.toIntOrNull()?.let {
                ctx.resources.getQuantityString(R.plurals.signal_err_wrong_pin, it, it)
            } ?: ctx.getString(R.string.signal_err_wrong_pin_unknown)
            "upstream" -> arg
            else -> code
        }
    }

    fun registerStart(number: String, onDone: (String) -> Unit) = control.execute {
        val err = registerStep(sg("register_start", "phone" to number))
        Bridge.runOnUi { onDone(err) }
    }

    fun needsCaptcha(): Boolean = captchaNeeded

    fun registerSubmitCaptcha(token: String, onDone: (String) -> Unit) = control.execute {
        val err = registerStep(sg("register_captcha", "token" to token))
        Bridge.runOnUi { onDone(err) }
    }

    fun registerRequestCode(voice: Boolean = false, onDone: (String) -> Unit) = control.execute {
        val err = registerStep(sg("register_request_code", "voice" to voice))
        Bridge.runOnUi { onDone(err) }
    }

    fun registerSubmitCode(number: String, code: String, onDone: (String) -> Unit) = control.execute {
        val err = errOf(sg("register_code", "phone" to number, "code" to code))
        if (err.isEmpty()) {
            linked = true
            appContext?.let { Prefs.setSgContactsRestored(it, false) }
            state = "connecting"
            Bridge.notifyAccountState(ProtoPicker.SG, state)
        }
        Bridge.runOnUi { onDone(err) }
        if (err.isEmpty()) connect()
    }

    fun myName(): String =
        if (linked) Bridge.db.contactName(selfId()).orEmpty() else ""

    fun myPhone(): String = if (linked) sg("profile").str("phone") else ""

    fun fetchAbout(onResult: (String) -> Unit) = control.execute {
        val about = sg("profile").str("about")
        Bridge.runOnUi { onResult(about) }
    }

    fun setProfile(name: String?, about: String?, onResult: (Boolean) -> Unit) = control.execute {
        val profile = if (name == null || about == null) sg("profile").obj else null
        val currentName = name ?: profile?.optString("name").orEmpty()
        val currentAbout = about ?: profile?.optString("about").orEmpty()
        val discoverable = appContext?.let { Prefs.sgDiscoverable(it) } ?: true
        val ok = sg("update_profile", "name" to currentName, "about" to currentAbout, "discoverable" to discoverable).ok
        Bridge.runOnUi { onResult(ok) }
    }

    fun setDiscoverable(discoverable: Boolean, onResult: (Boolean) -> Unit) = control.execute {
        val ok = sg("set_discoverable", "enabled" to discoverable).ok
        Bridge.runOnUi { onResult(ok) }
    }

    fun privacySettings(): Map<String, String> {
        val ctx = appContext ?: return emptyMap()
        return mapOf(
            "discoverable" to if (Prefs.sgDiscoverable(ctx)) "all" else "none",
            "readreceipts" to if (Prefs.sgReadReceipts(ctx)) "all" else "none",
        )
    }

    fun setPrivacy(name: String, value: String, onResult: (Boolean) -> Unit) {
        val on = value == "all"
        val ctx = appContext
        if (ctx == null) {
            Bridge.runOnUi { onResult(false) }
            return
        }
        when (name) {
            "readreceipts" -> {
                Prefs.setSgReadReceipts(ctx, on)
                Bridge.runOnUi { onResult(true) }
            }
            "discoverable" -> setDiscoverable(on) { ok ->
                if (ok) Prefs.setSgDiscoverable(ctx, on)
                onResult(ok)
            }
            else -> Bridge.runOnUi { onResult(false) }
        }
    }

    fun restoreFromPin(pin: String, onDone: (String) -> Unit) = control.execute {
        val err = errOf(sg("restore_pin", "pin" to pin))
        if (err.isEmpty()) {
            appContext?.let { Prefs.setSgContactsRestored(it, true) }
            Bridge.notifyAccountState(ProtoPicker.SG, state)
        }
        Bridge.runOnUi { onDone(err) }
    }

    fun sendLocation(chatId: String, msgId: String, latitude: Double, longitude: Double): String =
        send(
            "chat_id" to chatId, "message_id" to msgId, "file_kind" to "location",
            "latitude" to latitude, "longitude" to longitude,
        )

    fun sendText(
        chatId: String, msgId: String, text: String, quoted: MessageRow?, mentions: List<Mention>,
    ): String {
        val (body, styles) = styled(text, mentions)
        return send(
            "chat_id" to chatId, "message_id" to msgId, "text" to body, "styles" to styles,
            "quote" to quoted?.let { Rpc.quote(Triple(baseMessageId(it.id), it.text, it.senderId)) },
            "link_preview" to preview(body),
        )
    }

    private fun preview(body: String) =
        LinkPreview.outgoing(body)?.takeIf { it.optString("url").startsWith("https://") }

    private fun styled(text: String, mentions: List<Mention>): Pair<String, String> {
        val (plain, marks) = Markup.parse(text)
        val hits = mentionHits(plain, mentions.filter { isSgId(it.id) && !isPniId(it.id) })
            .filter { h -> marks.none { it.style.literal && it.start < h.end && h.start < it.end } }
        fun at(p: Int): Int {
            var out = p
            for (h in hits) {
                when {
                    p >= h.end -> out -= h.end - h.start - 1
                    p > h.start -> return out - (p - h.start - 1)
                    else -> return out
                }
            }
            return out
        }
        val body = StringBuilder()
        var from = 0
        for (h in hits) {
            body.append(plain, from, h.start).append(MENTION_MARK)
            from = h.end
        }
        body.append(plain, from, plain.length)
        val styles = marks.mapNotNull {
            val start = at(it.start)
            val end = at(it.end)
            if (end > start) "$start,${end - start},${styleCode(it.style)}" else null
        } + hits.map { "${at(it.start)},1,@${it.id}" }
        return body.toString() to styles.joinToString(";")
    }

    private const val MENTION_MARK = '\uFFFC'

    fun setAvatar(jpegPath: String, onResult: (Boolean) -> Unit) = control.execute {
        val discoverable = appContext?.let { Prefs.sgDiscoverable(it) } ?: true
        val ok = sg("set_avatar", "path" to jpegPath, "discoverable" to discoverable).ok
        Bridge.runOnUi { onResult(ok) }
    }

    fun react(msg: MessageRow, emoji: String) =
        ops {
            sg("react", "chat_id" to msg.chatId, "message_id" to baseMessageId(msg.id), "sender_id" to msg.senderId, "emoji" to emoji)
        }

    fun deleteForMe(chatId: String, msgs: List<MessageRow>) {
        if (!sg("delete_for_me", "chat_id" to chatId, "messages" to msgs.map(Rpc::ref)).ok) {
            Log.w(TAG, "delete for me not synced for $chatId")
        }
    }

    fun delete(chatId: String, msgId: String) =
        ops { sg("delete_for_everyone", "chat_id" to chatId, "messages" to listOf(Rpc.ref(msgId))) }

    fun deleteChat(chatId: String, recent: List<MessageRow>) = ops {
        val refs = recent.map { Rpc.ref(it) }
        if (!sg("delete_chat", "chat_id" to chatId, "messages" to refs).ok) {
            Bridge.toastUi(R.string.delete_chat_failed)
        }
    }

    fun leaveGroup(chatId: String, done: (Boolean) -> Unit) =
        ops.execute { done(linked && sg("leave_chat", "chat_id" to chatId).ok) }

    fun edit(chatId: String, msgId: String, newText: String, fileId: String, mentions: List<Mention>): Boolean {
        val (body, styles) = styled(newText, mentions)
        val fileIds = if (fileId.isEmpty()) emptyList() else listOf(fileId) + Bridge.db.albumFileIds(chatId, msgId)
        val preview = if (fileId.isEmpty()) preview(body) else null
        return sg(
            "edit", "chat_id" to chatId, "message_id" to msgId, "text" to body, "styles" to styles,
            "handles" to fileIds, "link_preview" to preview,
        ).ok
    }

    fun markChatRead(chatId: String) = ops {
        Bridge.db.latestUnread(chatId) ?: return@ops
        val latest = Bridge.db.latestUnread(chatId, remoteOnly = true)
        Bridge.db.markChatRead(chatId)
        Bridge.notifyChatsChanged()
        val ctx = appContext
        if (latest != null && (ctx == null || Prefs.sgReadReceipts(ctx))) {
            sg("mark_read", "chat_id" to chatId, "messages" to listOf(Rpc.ref(latest)))
        }
    }

    fun setTyping(chatId: String, typing: Boolean) =
        ops { sg("send_presence", "chat_id" to chatId, "state" to if (typing) "typing" else "paused") }

    fun sendAttachment(
        chatId: String, msgId: String, path: String, caption: String, mime: String,
        voiceNote: Boolean = false, gif: Boolean = false, waveform: ByteArray = ByteArray(0), seconds: Int = 0,
        viewOnce: Boolean = false,
    ): String = send(
        "chat_id" to chatId, "message_id" to msgId, "file_kind" to if (voiceNote) "voice" else "document",
        "file_path" to path, "text" to caption, "mime" to mime, "animated" to gif,
        "waveform" to waveform, "duration_s" to seconds, "view_once" to viewOnce,
    )

    fun sendContact(chatId: String, msgId: String, name: String, numbers: List<String>): String =
        send(
            "chat_id" to chatId, "message_id" to msgId, "file_kind" to "contact",
            "contact_name" to name, "contact_phones" to numbers,
        )

    fun lookupNumber(number: String): String {
        val digits = PhoneBook.digitsOf(number)
        Bridge.db.chatIdByPhone(digits, PREFIX)?.let { return it }
        val found = Rpc.chatForPhone(Rpc.SIGNAL, digits)
        if (found.isEmpty()) return ""
        Log.i(TAG, "number resolved to $found")
        return found
    }

    fun startDownload(msg: MessageRow): Boolean {
        if (msg.fileId.isEmpty()) return false
        if (!linked) control.execute { queueDownload(msg) } else queueDownload(msg)
        return true
    }

    private fun queueDownload(msg: MessageRow) = Io.files.execute {
        if (linked) sg("download", "chat_id" to msg.chatId, "message_id" to msg.id, "media" to Rpc.params("handle" to msg.fileId))
        else Bridge.onFileTransferDone(msg.chatId, msg.id, "", 3)
    }

    override fun onStateChanged(state: String) {
        this.state = state
        if (state == "linked") {
            linked = sessionLinked()
            selfIdMemo = ""
            Bridge.notifyAccountState(ProtoPicker.SG, state)
            connect()
            return
        }
        if (state == "logged_out") {
            linked = false
            selfIdMemo = ""
        }
        Bridge.notifyAccountState(ProtoPicker.SG, state)
    }

    override fun onContact(
        id: String, name: String, phone: String, isSelf: Boolean, isGroup: Boolean, isSaved: Boolean,
    ) {
        val label = name.ifEmpty { namesByNumber[PhoneBook.digitsOf(phone)].orEmpty() }
        val stored = Bridge.db.contactName(id).orEmpty()
        val worthKeeping = if (
            stored.isNotEmpty() && phone.isNotEmpty() &&
            PhoneBook.digitsOf(stored) == PhoneBook.digitsOf(phone)
        ) "" else stored
        val keep = label.ifEmpty { worthKeeping }
        Bridge.db.upsertContact(id, keep, phone, isSelf, isGroup, isSaved)
        Bridge.notifyChatsChanged()
    }

    override fun onChat(
        chatId: String, name: String, unreadCount: Long, isArchived: Boolean, lastMessageTime: Long,
    ) {
        if (name.isEmpty()) {
            Bridge.db.bumpChat(chatId, lastMessageTime)
        } else {
            Bridge.db.upsertChat(chatId, name, null, lastMessageTime)
        }
        Bridge.notifyChatsChanged()
    }

    override fun onMessage(
        chatId: String, msgId: String, senderId: String, text: String,
        fromMe: Boolean, timeSent: Long, isRead: Boolean, msgType: String, fileId: String,
        fileSize: Long, latitude: Double, longitude: Double,
        isHistory: Boolean, isEdited: Boolean, quotedId: String, quotedText: String,
        quotedType: String, senderName: String, isForwarded: Boolean, fileName: String, durationS: Int,
    ) {
        Bridge.ingestMessage(
            MessageRow(
                msgId, chatId, senderId, text, fromMe, timeSent, isRead, msgType, fileId,
                fileSize = fileSize,
                edited = isEdited, editTime = if (isEdited) timeSent else 0,
                quotedId = quotedId, quotedText = quotedText,
                quotedType = quotedType, senderName = senderName,
                forwarded = isForwarded, latitude = latitude, longitude = longitude,
                fileName = fileName, duration = durationS,
            ),
            notify = !isHistory,
            fetchMedia = !fromMe,
        )
    }

    override fun onChatState(chatId: String, userId: String, state: String) =
        Bridge.onChatState(chatId, userId, state)


    override fun onLog(level: Long, message: String) {
        when (level) {
            3L -> Log.e(TAG, message)
            2L -> Log.w(TAG, message)
            else -> Log.d(TAG, message)
        }
    }

    override fun onQrCode(code: String) = Bridge.notifyQrCode(ProtoPicker.SG, code)
    override fun onPairError(code: String) = Bridge.notifyPairError(ProtoPicker.SG, code)

    override fun onContactsSynced() = Bridge.notifyChatsChanged()

    override fun onMessageDeletedForMe(chatId: String, msgId: String) =
        Bridge.onMessageDeletedForMe(chatId, msgId)

    override fun onMessageDeleted(chatId: String, msgId: String) {
        if (msgId.isEmpty()) return
        Bridge.db.revokeMessage(chatId, msgId)
        Bridge.notifyChat(chatId)
        Bridge.notifyChatsChanged()
    }

    override fun onReaction(
        chatId: String, msgId: String, senderId: String, emoji: String, reactedAt: Long,
    ) {
        if (emoji.isEmpty()) {
            Bridge.db.deleteReaction(chatId, msgId, senderId)
        } else {
            Bridge.db.upsertReaction(chatId, msgId, senderId, emoji, reactedAt)
        }
        Bridge.notifyChat(chatId)
        Bridge.notifyChatsChanged()
    }
    override fun onPoll(chatId: String, msgId: String, options: List<String>, multi: Boolean) =
        Bridge.onPoll(chatId, msgId, options, multi)

    override fun onPollVote(
        chatId: String, pollId: String, voterId: String, choices: List<String>, votedAt: Long,
    ) = Bridge.onPollVote(chatId, pollId, voterId, choices, votedAt)

    override fun onPollClosed(chatId: String, msgId: String) = Bridge.onPollClosed(chatId, msgId)

    override fun onFileDownloaded(chatId: String, msgId: String, filePath: String, status: Long) {
        if (Bridge.db.setFileState(chatId, msgId, filePath, status.toInt()) == 0 &&
            filePath.isNotEmpty()
        ) {
            runCatching { java.io.File(filePath).delete() }
        }
        Bridge.onFileTransferDone(chatId, msgId, filePath, status.toInt())
        Bridge.notifyChat(chatId)
    }

    override fun onDownloadProgress(chatId: String, msgId: String, done: Long, total: Long) =
        Bridge.postDownloadProgress(chatId, msgId, done, total)

    override fun onThumbnail(chatId: String, msgId: String, data: ByteArray) =
        Bridge.storeThumbnail(chatId, msgId, data)
    override fun onMessageRead(chatId: String, msgId: String) {
        val target = Bridge.db.messageChat(msgId, PREFIX, fromMe = true) ?: return
        Bridge.onMessageRead(target, msgId)
    }

    override fun onMessagePlayed(chatId: String, msgId: String) {
        val target = Bridge.db.messageChat(msgId, PREFIX, fromMe = true) ?: return
        Bridge.onMessagePlayed(target, msgId)
    }

    override fun onMessageSendFailed(chatId: String, msgId: String) =
        Bridge.onMessageSendFailed(chatId, msgId)

    override fun onChatReadSelf(chatId: String, msgId: String) {
        val target = Bridge.db.messageChat(msgId, PREFIX, fromMe = false) ?: return
        Bridge.onChatReadSelf(target, msgId)
    }
    override fun onChatDeleted(chatId: String, deleteMedia: Boolean) =
        Bridge.onChatDeletedRemotely(chatId, deleteMedia)

    override fun onStorageFlags(flags: List<Db.ChatFlags>): List<String> = Bridge.onStorageFlags(flags)
}

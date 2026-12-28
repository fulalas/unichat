package org.unichat.app

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import org.unichat.wmbridge.EventSink
import org.unichat.wmbridge.Wmbridge
import java.util.concurrent.atomic.AtomicLong

object Rpc {
    const val SIGNAL = "signal"

    fun wa(connId: Long) = "whatsapp:$connId"

    class Reply(val result: Any?, val code: String, val message: String) {
        val ok get() = code.isEmpty()
        val obj get() = result as? JSONObject
        fun str(key: String) = obj?.optString(key).orEmpty()
    }

    private val ids = AtomicLong()

    fun call(service: String, method: String, params: JSONObject = JSONObject()): Reply {
        val id = ids.incrementAndGet()
        val req = JSONObject().put("id", id).put("method", method).put("params", params)
        val raw = Wmbridge.call(service, req.toString())
        return try {
            val reply = JSONObject(raw)
            reply.optJSONObject("error")?.let { e ->
                val code = e.optString("code", "failed")
                if (code != "failed" || e.optString("message").isNotEmpty()) {
                    Log.w("Rpc", "$method: $code ${e.optString("message")}")
                }
                return Reply(null, code, e.optString("message"))
            }
            Reply(reply.opt("result").takeUnless { it == JSONObject.NULL }, "", "")
        } catch (e: org.json.JSONException) {
            Reply(null, "failed", e.message.orEmpty())
        }
    }

    fun chatForPhone(service: String, phone: String): String =
        call(service, "chat_for_phone", params("phone" to phone)).let {
            if (it.ok) it.str("chat_id") else Bridge.NUMBER_LOOKUP_FAILED
        }

    fun params(vararg pairs: Pair<String, Any?>): JSONObject {
        val o = JSONObject()
        for ((k, v) in pairs) {
            when (v) {
                null -> {}
                is Collection<*> -> o.put(k, JSONArray(v))
                is ByteArray -> o.put(k, android.util.Base64.encodeToString(v, android.util.Base64.NO_WRAP))
                else -> o.put(k, v)
            }
        }
        return o
    }

    fun ref(m: MessageRow) = ref(m.id, m.senderId, m.fromMe, m.timeSent)

    fun ref(id: String, senderId: String = "", outgoing: Boolean = false, timestamp: Long = 0): JSONObject =
        params("message_id" to baseMessageId(id), "sender_id" to senderId, "outgoing" to outgoing, "timestamp" to timestamp)

    fun quote(q: Triple<String, String, String>): JSONObject? =
        if (q.first.isEmpty()) null else params("id" to q.first, "text" to q.second, "sender_id" to q.third)

    fun strings(a: JSONArray?): List<String> =
        if (a == null) emptyList() else List(a.length()) { a.optString(it) }
}

interface BridgeListener : EventSink {
    fun onStateChanged(state: String) {}
    fun onQrCode(code: String) {}
    fun onPairCode(code: String) {}
    fun onPairError(code: String) {}
    fun onContact(id: String, name: String, phone: String, isSelf: Boolean, isGroup: Boolean, isSaved: Boolean) {}
    fun onChat(chatId: String, name: String, unreadCount: Long, isArchived: Boolean, lastMessageTime: Long) {}
    fun onContactsSynced() {}
    fun onMessage(
        chatId: String, msgId: String, senderId: String, text: String, fromMe: Boolean, timeSent: Long,
        isRead: Boolean, msgType: String, fileId: String, fileSize: Long, latitude: Double, longitude: Double,
        isHistory: Boolean, isEdited: Boolean, quotedId: String, quotedText: String, quotedType: String,
        senderName: String, isForwarded: Boolean, fileName: String, durationS: Int,
    ) {}
    fun onMessageDeleted(chatId: String, msgId: String) {}
    fun onMessageDeletedForMe(chatId: String, msgId: String) {}
    fun onReaction(chatId: String, msgId: String, senderId: String, emoji: String, reactedAt: Long) {}
    fun onPoll(chatId: String, msgId: String, options: List<String>, multi: Boolean) {}
    fun onPollVote(chatId: String, pollId: String, voterId: String, choices: List<String>, votedAt: Long) {}
    fun onPollClosed(chatId: String, msgId: String) {}
    fun onServerId(chatId: String, msgId: String, serverId: Long) {}
    fun onReactionCounts(chatId: String, msgId: String, serverId: Long, counts: List<Pair<String, Int>>) {}
    fun onFileDownloaded(chatId: String, msgId: String, filePath: String, status: Long) {}
    fun onDownloadProgress(chatId: String, msgId: String, done: Long, total: Long) {}
    fun onThumbnail(chatId: String, msgId: String, data: ByteArray) {}
    fun onMessageRead(chatId: String, msgId: String) {}
    fun onMessagePlayed(chatId: String, msgId: String) {}
    fun onChatReadSelf(chatId: String, msgId: String) {}
    fun onMessageRef(chatId: String, msgIds: List<String>, senderId: String, reason: String) {}
    fun onMessageSendFailed(chatId: String, msgId: String) {}
    fun onMute(chatId: String, muted: Boolean) {}
    fun onArchive(chatId: String, archived: Boolean) {}
    fun onChatAnchor(chatId: String, msgId: String, senderId: String, fromMe: Boolean, timestamp: Long, live: Boolean) {}
    fun onPin(chatId: String, pinned: Boolean) {}
    fun onStorageFlags(flags: List<Db.ChatFlags>): List<String> = emptyList()
    fun onChatDeleted(chatId: String, deleteMedia: Boolean) {}
    fun onAvatarChanged(chatId: String) {}
    fun onChatState(chatId: String, userId: String, state: String) {}
    fun onPresence(userId: String, isOnline: Boolean, lastSeen: Long) {}
    fun onSyncProgress(progress: Long) {}
    fun onChatHistoryDelivered(
        chatId: String, count: Long, forExport: Boolean, oldestId: String, oldestTime: Long, oldestFromMe: Boolean,
    ) {}
    fun onExportMessage(
        chatId: String, msgId: String, senderId: String, text: String, fromMe: Boolean, timeSent: Long,
        msgType: String, fileId: String, senderName: String, isEdited: Boolean,
    ) {}
    fun onExportRevoke(chatId: String, msgId: String) {}
    fun onCall(callId: String, chatId: String, state: String, reason: String) {}
    fun onLog(level: Long, message: String) {}

    override fun onEvent(event: String): String = BridgeEvents.dispatch(this, event)
}

object BridgeEvents {
    private val typeOfKind = mapOf(
        "text" to "", "photo" to "image", "voice" to "audio", "audio" to "music",
        "live_location" to "livelocation", "invite" to "groupinvite",
    )

    private fun msgType(content: JSONObject): String {
        val kind = content.optString("kind")
        if (kind == "video" && content.optJSONObject("media")?.optBoolean("animated") == true) return "gif"
        return typeOfKind[kind] ?: kind
    }

    fun dispatch(l: BridgeListener, event: String): String {
        val e = try { JSONObject(event) } catch (_: org.json.JSONException) { return "" }
        val d = e.optJSONObject("data") ?: JSONObject()
        val chat = d.optString("chat_id")
        val msg = d.optString("message_id")
        val ids = Rpc.strings(d.optJSONArray("message_ids"))
        when (e.optString("event")) {
            "connection" -> l.onStateChanged(d.optString("state"))
            "login" -> if (d.optString("kind") == "show_qr") l.onQrCode(d.optString("qr"))
            "pair_code" -> l.onPairCode(d.optString("code"))
            "pair_error" -> l.onPairError(d.optString("code"))
            "contact" -> l.onContact(
                d.optString("user_id"), d.optString("name"), d.optString("phone"),
                d.optBoolean("self"), d.optBoolean("group"), d.optBoolean("saved"),
            )
            "chat" -> l.onChat(
                chat, d.optString("title"), d.optLong("unread_count"), d.optBoolean("archived"), d.optLong("last_activity"),
            )
            "contacts_synced" -> l.onContactsSynced()
            "message" -> {
                val c = d.optJSONObject("content") ?: JSONObject()
                val media = c.optJSONObject("media")
                val quote = d.optJSONObject("quote")
                l.onMessage(
                    chat, msg, d.optString("sender_id"), c.optString("text"), d.optBoolean("outgoing"),
                    d.optLong("timestamp"), d.optBoolean("read"), msgType(c), media?.optString("handle").orEmpty(),
                    media?.optLong("size") ?: 0, c.optDouble("latitude", 0.0), c.optDouble("longitude", 0.0),
                    d.optBoolean("history"), d.optBoolean("edited"), d.optString("reply_to_id"),
                    quote?.optString("text").orEmpty(), quote?.optString("kind").orEmpty(),
                    d.optString("sender_name"), d.optBoolean("forwarded"),
                    media?.optString("file_name").orEmpty(), media?.optInt("duration_s") ?: 0,
                )
            }
            "messages_deleted" -> for (id in ids) {
                if (d.optBoolean("for_me")) l.onMessageDeletedForMe(chat, id) else l.onMessageDeleted(chat, id)
            }
            "reaction" -> l.onReaction(chat, msg, d.optString("sender_id"), d.optString("emoji"), d.optLong("timestamp"))
            "poll" -> l.onPoll(chat, msg, Rpc.strings(d.optJSONArray("options")), d.optBoolean("multiple"))
            "poll_votes" -> {
                val votes = d.optJSONArray("votes") ?: JSONArray()
                for (i in 0 until votes.length()) {
                    val v = votes.optJSONObject(i) ?: continue
                    l.onPollVote(chat, msg, v.optString("voter_id"), Rpc.strings(v.optJSONArray("choices")), v.optLong("stamp"))
                }
            }
            "poll_closed" -> l.onPollClosed(chat, msg)
            "server_id" -> l.onServerId(chat, msg, d.optLong("server_id"))
            "reactions" -> {
                val list = d.optJSONArray("reactions") ?: JSONArray()
                val counts = (0 until list.length()).mapNotNull { list.optJSONObject(it) }
                    .map { it.optString("emoji") to it.optInt("count") }
                l.onReactionCounts(chat, msg, d.optLong("server_id"), counts)
            }
            "downloaded" -> l.onFileDownloaded(chat, msg, d.optString("path"), d.optLong("status"))
            "download_progress" -> l.onDownloadProgress(chat, msg, d.optLong("received"), d.optLong("total"))
            "thumbnail" -> l.onThumbnail(
                chat, msg, android.util.Base64.decode(d.optString("data"), android.util.Base64.DEFAULT),
            )
            "delivery" -> for (id in ids) l.onMessageRead(chat, id)
            "played" -> for (id in ids) l.onMessagePlayed(chat, id)
            "read_self" -> l.onChatReadSelf(chat, msg)
            "message_ref" -> l.onMessageRef(chat, ids, d.optString("sender_id"), d.optString("reason"))
            "send_failed" -> l.onMessageSendFailed(chat, msg)
            "chat_flag" -> {
                if (d.has("muted")) l.onMute(chat, d.optBoolean("muted"))
                if (d.has("archived")) l.onArchive(chat, d.optBoolean("archived"))
                if (d.has("pinned")) l.onPin(chat, d.optBoolean("pinned"))
            }
            "anchor" -> l.onChatAnchor(
                chat, msg, d.optString("sender_id"), d.optBoolean("outgoing"), d.optLong("timestamp"), d.optBoolean("live"),
            )
            "storage_flags" -> {
                val list = d.optJSONArray("entries") ?: JSONArray()
                val flags = (0 until list.length()).mapNotNull { list.optJSONObject(it) }.map {
                    Db.ChatFlags(it.optString("chat_id"), it.optBoolean("archived"), it.optBoolean("muted"), it.optBoolean("pinned"))
                }
                return JSONArray(l.onStorageFlags(flags)).toString()
            }
            "chat_removed" -> l.onChatDeleted(chat, d.optBoolean("delete_media"))
            "avatar_changed" -> l.onAvatarChanged(chat)
            "presence" -> if (chat.isNotEmpty()) {
                l.onChatState(chat, d.optString("user_id"), d.optString("state"))
            } else {
                l.onPresence(d.optString("user_id"), d.optString("state") == "online", d.optLong("last_seen"))
            }
            "sync" -> l.onSyncProgress(d.optLong("progress"))
            "history_page" -> l.onChatHistoryDelivered(
                chat, d.optLong("count"), d.optBoolean("for_export"), d.optString("oldest_id"),
                d.optLong("oldest_ts"), d.optBoolean("oldest_outgoing"),
            )
            "export_message" -> {
                val c = d.optJSONObject("content") ?: JSONObject()
                l.onExportMessage(
                    chat, msg, d.optString("sender_id"), c.optString("text"), d.optBoolean("outgoing"),
                    d.optLong("timestamp"), msgType(c), c.optJSONObject("media")?.optString("handle").orEmpty(),
                    d.optString("sender_name"), d.optBoolean("edited"),
                )
            }
            "export_revoke" -> l.onExportRevoke(chat, msg)
            "call" -> l.onCall(d.optString("call_id"), chat, d.optString("state"), d.optString("reason"))
            "log" -> l.onLog(d.optLong("level"), d.optString("message"))
        }
        return ""
    }
}

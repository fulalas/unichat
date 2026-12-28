package org.unichat.app

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

data class ChatRow(
    val id: String,
    val name: String,
    val lastText: String,
    val lastTime: Long,
    val unread: Int,
    val isGroup: Boolean,
    val lastFromMe: Boolean = false,
    val lastRead: Boolean = false,
    val lastFailed: Boolean = false,
    val lastPending: Boolean = false,
    val muted: Boolean = false,
    val transientState: String = "",
    val online: Boolean = false,
    val pinned: Boolean = false,
)

data class MessageRow(
    val id: String,
    val chatId: String,
    val senderId: String,
    val text: String,
    val fromMe: Boolean,
    val timeSent: Long,
    val isRead: Boolean,
    val msgType: String = "",
    val fileId: String = "",
    val filePath: String = "",
    val fileStatus: Int = 0,
    val fileSize: Long = 0,
    val fileDone: Long = 0,
    val edited: Boolean = false,
    val editTime: Long = 0,
    val deleted: Boolean = false,
    val quotedId: String = "",
    val quotedText: String = "",
    val quotedType: String = "",
    val senderName: String = "",
    val played: Boolean = false,
    val forwarded: Boolean = false,
    val sendFailed: Boolean = false,
    val sendPending: Boolean = false,
    val reactions: String = "",
    val latitude: Double = 0.0,
    val longitude: Double = 0.0,
    val captionLocked: Boolean = false,
    val rowId: Long = 0,
    val poll: String = "",
    val pollVotes: String = "",
    val fileName: String = "",
    val duration: Int = 0,
) {
    val pollData: Poll? by lazy { if (poll.isEmpty()) null else Poll.parse(poll, pollVotes) }
}

fun isCountReactor(senderId: String): Boolean =
    senderId.startsWith(COUNT_REACTOR) || senderId.startsWith(Tg.ANON_REACTOR_PREFIX)

fun MessageRow.isLabelOnly(): Boolean =
    msgType in LABEL_ONLY_TYPES && text.isBlank() || msgType == "poll" && pollData == null

val MESSAGE_ORDER: Comparator<MessageRow> =
    compareBy({ it.timeSent }, { it.id.toLongOrNull() ?: 0L })

fun MessageRow.coordinates(): String =
    if (msgType == "location") "%.6f,%.6f".format(java.util.Locale.US, latitude, longitude) else ""

const val MAP_LINK_PREFIX = "https://maps.google.com/?q="

data class Retype(
    val chatId: String, val id: String, val text: String? = null,
    val fileName: String? = null, val duration: Int? = null,
)

data class SenderInfo(val senderId: String, val fromMe: Boolean, val senderName: String)

data class QuotedInfo(
    val sender: SenderInfo, val text: String, val msgType: String,
)

fun previewLabel(
    ctx: Context, msgType: String, text: String, emoji: Boolean, detail: String = "",
): String {
    fun labeled(icon: String, labelRes: Int, body: String = text) = when {
        body.isEmpty() -> if (emoji) "$icon ${ctx.getString(labelRes)}" else ctx.getString(labelRes)
        emoji -> "$icon $body"
        else -> body
    }
    return when (msgType) {
        "image" -> labeled("📷", R.string.photo_label)
        "sticker" -> labeled("🩹", R.string.sticker_label)
        in VIDEO_TYPES -> labeled("🎥", R.string.video_label)
        "gif" -> labeled("🎞️", R.string.gif_label)
        "location" -> {
            val base = labeled("📍", R.string.location_label)
            if (detail.isEmpty()) base else "$base: $detail"
        }
        "audio" -> {
            val label = ctx.getString(R.string.voice_message)
            val base = if (emoji) "🎤 $label" else label
            if (detail.isEmpty()) base else "$base ($detail)"
        }
        "music" -> labeled("🎵", R.string.audio_label)
        "document" -> labeled("📎", R.string.document_label)
        "contact" -> labeled("👤", R.string.contact_label,
            text.lineSequence().firstOrNull().orEmpty())
        "poll" -> labeled("📊", R.string.poll_label)
        in EVENT_LABELS -> eventLabel(ctx, msgType, text, null)
        in LABEL_ONLY_TYPES -> LABEL_ONLY_TYPES.getValue(msgType).let { (icon, labelRes) -> labeled(icon, labelRes) }
        else -> text
    }
}

val PICTURE_TYPES = setOf("image", "sticker")

val VIDEO_TYPES = setOf("video", "videonote")

val PLAYABLE_TYPES = setOf("audio", "music")

fun MessageRow.bodyText(): String = if (msgType == "audio") "" else text

val FRAMED_TYPES = PICTURE_TYPES + "gif"

val FILE_TYPES = FRAMED_TYPES + VIDEO_TYPES + PLAYABLE_TYPES + "document"

val CAPTION_TYPES = setOf("image", "video", "gif")

const val UNDECRYPTABLE_TYPE = "undecryptable"

const val UNSUPPORTED_TYPE = "unsupported"

const val ALBUM_SEP = '~'

fun albumParentId(msgId: String): String? =
    msgId.substringBeforeLast(ALBUM_SEP, "")
        .takeIf { it.isNotEmpty() && msgId.substringAfterLast(ALBUM_SEP).toIntOrNull() != null }

fun baseMessageId(msgId: String): String = albumParentId(msgId) ?: msgId

const val CALL_LOG_TYPE = "call_log"

private const val REMOTE_ONLY = "msg_type<>'$CALL_LOG_TYPE'"

val LABEL_ONLY_TYPES: Map<String, Pair<String, Int>> = mapOf(
    "viewonce" to ("🔒" to R.string.view_once_label),
    UNDECRYPTABLE_TYPE to ("⏳" to R.string.undecryptable_label),
    UNSUPPORTED_TYPE to ("❓" to R.string.unsupported_label),
    "contact" to ("👤" to R.string.contact_label),
    "event" to ("📅" to R.string.event_label),
    "groupinvite" to ("👥" to R.string.group_invite_label),
    "livelocation" to ("📍" to R.string.live_location_label),
    "call" to ("📞" to R.string.call_label),
    CALL_LOG_TYPE to ("📞" to R.string.call_label),
)

private class EventLabel(val actor: Int?, val anon: Int)

private val EVENT_LABELS: Map<String, EventLabel> = mapOf(
    "joined" to EventLabel(R.string.ev_joined, R.string.ev_joined_anon),
    "left" to EventLabel(R.string.ev_left, R.string.ev_left_anon),
    "added" to EventLabel(R.string.ev_added, R.string.added_members),
    "removed" to EventLabel(R.string.ev_removed, R.string.removed_members),
    "promoted" to EventLabel(R.string.ev_promoted, R.string.promoted_members),
    "demoted" to EventLabel(R.string.ev_demoted, R.string.demoted_members),
    "renamed" to EventLabel(R.string.ev_renamed, R.string.renamed_group),
    "created" to EventLabel(R.string.ev_created, R.string.ev_created_anon),
    "photo" to EventLabel(R.string.ev_photo, R.string.ev_photo_anon),
    "photo_removed" to EventLabel(R.string.ev_photo_removed, R.string.ev_photo_removed_anon),
    "pinned" to EventLabel(R.string.ev_pinned, R.string.ev_pinned_anon),
    "upgraded" to EventLabel(null, R.string.ev_upgraded),
    "screenshot" to EventLabel(R.string.ev_screenshot, R.string.ev_screenshot_anon),
    "contact_joined" to EventLabel(R.string.ev_contact_joined, R.string.ev_contact_joined_anon),
    "autodelete" to EventLabel(R.string.ev_autodelete, R.string.ev_autodelete_anon),
    "autodelete_off" to EventLabel(R.string.ev_autodelete_off, R.string.ev_autodelete_off_anon),
    "videochat_started" to EventLabel(R.string.ev_videochat_started, R.string.ev_videochat_started_anon),
    "videochat_scheduled" to EventLabel(R.string.ev_videochat_scheduled, R.string.ev_videochat_scheduled_anon),
    "videochat_ended" to EventLabel(null, R.string.ev_videochat_ended),
    "videochat_invite" to EventLabel(R.string.ev_videochat_invite, R.string.ev_videochat_invite_anon),
    "theme" to EventLabel(R.string.ev_theme, R.string.ev_theme_anon),
    "wallpaper" to EventLabel(R.string.ev_wallpaper, R.string.ev_wallpaper_anon),
)

val EVENT_TYPES: Set<String> = EVENT_LABELS.keys + "custom"

fun eventLabel(ctx: Context, msgType: String, text: String, actor: String?): String {
    val label = EVENT_LABELS[msgType] ?: return text
    val detail = when (msgType) {
        "autodelete" -> TimeFormat.ttl(ctx, text.toIntOrNull() ?: 0)
        "videochat_ended" -> TimeFormat.duration(text.toIntOrNull() ?: 0)
        else -> text
    }
    return if (actor.isNullOrEmpty() || label.actor == null) ctx.getString(label.anon, detail)
    else ctx.getString(label.actor, actor, detail)
}

fun eventActor(
    ctx: Context, fromMe: Boolean, isGroup: Boolean, senderId: String, chatId: String, name: String,
): String? = when {
    fromMe -> ctx.getString(R.string.you)
    isGroup && senderId == chatId -> null
    else -> name.takeUnless { it.isEmpty() || it == senderId }
}

const val COUNT_REACTOR = "count:"

val ID_LIST_EVENT_TYPES = setOf("removed", "added", "promoted", "demoted", "videochat_invite")

val SYSTEM_TYPES = EVENT_TYPES + CALL_LOG_TYPE

val LEAVE_EVENT_TYPES = setOf("left", "removed")

private val SYSTEM_LIST = SYSTEM_TYPES.joinToString(",") { "'$it'" }

private val NO_SYSTEM = "msg_type NOT IN ($SYSTEM_LIST)"

fun reactionPreview(
    ctx: Context, emoji: String?, who: String, msgType: String, msgText: String,
): String? {
    if (emoji.isNullOrEmpty()) return null
    val shown = emoji.dropLastWhile { it.isDigit() }.ifEmpty { emoji }
    val quoted = previewLabel(ctx, msgType, msgText, emoji = false)
        .replace('\n', ' ').take(40)
    return if (who.isEmpty()) ctx.getString(R.string.reacted_to_noname, shown, quoted)
    else ctx.getString(R.string.reacted_to, who, shown, quoted)
}

class Db(context: Context) : SQLiteOpenHelper(context, "unichat.db", null, 55) {

    private val ctx: Context = context.applicationContext

    init {
        setWriteAheadLoggingEnabled(true)
    }

    companion object {
        private const val CREATE_REVOKED_MESSAGES =
            "CREATE TABLE IF NOT EXISTS revoked_messages(" +
                "chat_id TEXT NOT NULL, id TEXT NOT NULL, PRIMARY KEY(chat_id, id))"

        private const val CREATE_DELETED_CHATS =
            "CREATE TABLE IF NOT EXISTS deleted_chats(" +
                "id TEXT PRIMARY KEY, deleted_at INTEGER NOT NULL)"

        private const val CREATE_LEFT_CHATS =
            "CREATE TABLE IF NOT EXISTS left_chats(" +
                "id TEXT PRIMARY KEY, left_at INTEGER NOT NULL)"

        private const val CREATE_REACTIONS =
            "CREATE TABLE reactions(" +
                "chat_id TEXT NOT NULL, msg_id TEXT NOT NULL, sender_id TEXT NOT NULL," +
                "emoji TEXT NOT NULL, reacted_at INTEGER NOT NULL DEFAULT 0," +
                "PRIMARY KEY(chat_id, msg_id, sender_id))"

        private const val CREATE_POLLS =
            "CREATE TABLE IF NOT EXISTS polls(" +
                "chat_id TEXT NOT NULL, msg_id TEXT NOT NULL, closed INTEGER NOT NULL DEFAULT 0," +
                "counts TEXT NOT NULL DEFAULT ''," +
                "PRIMARY KEY(chat_id, msg_id))"

        private const val CREATE_POLL_VOTES =
            "CREATE TABLE IF NOT EXISTS poll_votes(" +
                "chat_id TEXT NOT NULL, msg_id TEXT NOT NULL, voter_id TEXT NOT NULL," +
                "choices TEXT NOT NULL, voted_at INTEGER NOT NULL DEFAULT 0," +
                "PRIMARY KEY(chat_id, msg_id, voter_id))"

        private val MESSAGE_SIDE_TABLES = listOf("reactions", "polls", "poll_votes", "refetched", "waveforms")

        private const val CREATE_WAVEFORMS =
            "CREATE TABLE IF NOT EXISTS waveforms(" +
                "chat_id TEXT NOT NULL, msg_id TEXT NOT NULL, bars BLOB NOT NULL, PRIMARY KEY(chat_id, msg_id))"

        private const val CREATE_REFETCHED =
            "CREATE TABLE IF NOT EXISTS refetched(" +
                "chat_id TEXT NOT NULL, msg_id TEXT NOT NULL, at INTEGER NOT NULL DEFAULT 0, " +
                "PRIMARY KEY(chat_id, msg_id))"

        private const val CREATE_WA_ANCHORS =
            "CREATE TABLE IF NOT EXISTS wa_anchors(chat_id TEXT PRIMARY KEY, msg_id TEXT NOT NULL, " +
                "sender_id TEXT NOT NULL, from_me INTEGER NOT NULL, ts INTEGER NOT NULL)"

        private const val CREATE_WA_GAPS =
            "CREATE TABLE IF NOT EXISTS wa_gaps(chat_id TEXT PRIMARY KEY, msg_id TEXT NOT NULL, " +
                "sender_id TEXT NOT NULL, from_me INTEGER NOT NULL, ts INTEGER NOT NULL, " +
                "floor INTEGER NOT NULL, resumes INTEGER NOT NULL DEFAULT 0)"

        private const val NOT_REFETCHED =
            "NOT EXISTS(SELECT 1 FROM refetched r WHERE r.chat_id=m.chat_id AND r.msg_id=m.id " +
                "AND r.at>strftime('%s','now')-86400)"

        private const val CREATE_UNSUPPORTED_INDEX =
            "CREATE INDEX IF NOT EXISTS idx_msg_unsupported ON messages(chat_id, time_sent) " +
                "WHERE msg_type='$UNSUPPORTED_TYPE'"

        private const val CREATE_STICKERS =
            "CREATE TABLE IF NOT EXISTS stickers(" +
                "path TEXT PRIMARY KEY, added_at INTEGER NOT NULL DEFAULT 0," +
                "last_used INTEGER NOT NULL DEFAULT 0, favorite INTEGER NOT NULL DEFAULT 0)"

        private const val CREATE_UNREAD_INDEX =
            "CREATE INDEX idx_msg_unread ON messages(chat_id) WHERE from_me=0 AND is_read=0"

        private const val CREATE_UNREAD_OUT_INDEX =
            "CREATE INDEX IF NOT EXISTS idx_msg_unread_out ON messages(chat_id) " +
                "WHERE from_me=1 AND is_read=0"

        private const val CREATE_SERVER_ID_INDEX =
            "CREATE INDEX IF NOT EXISTS idx_msg_server ON messages(chat_id, server_id) WHERE server_id>0"

        private const val CREATE_TIME_INDEX =
            "CREATE INDEX IF NOT EXISTS idx_msg_time ON messages(chat_id, time_sent)"

        private const val CREATE_SCROLL =
            "CREATE TABLE IF NOT EXISTS scroll (chat_id TEXT PRIMARY KEY, " +
                "msg_id TEXT NOT NULL, offset INTEGER NOT NULL)"
        private const val CREATE_UNPLAYED_AUDIO_INDEX =
            "CREATE INDEX IF NOT EXISTS idx_msg_unplayed_audio ON messages(chat_id, time_sent) " +
                "WHERE msg_type='audio' AND played=0"
        private const val CREATE_PLACEHOLDER_INDEX =
            "CREATE INDEX IF NOT EXISTS idx_msg_placeholder ON messages(chat_id, time_sent) " +
                "WHERE msg_type='' AND file_id=''"
        private const val CREATE_EMPTY_CONTACT_INDEX =
            "CREATE INDEX IF NOT EXISTS idx_msg_empty_contact ON messages(chat_id, time_sent) " +
                "WHERE msg_type='contact' AND (text='' OR file_id='')"

        private const val CREATE_ID_INDEX =
            "CREATE INDEX IF NOT EXISTS idx_msg_id ON messages(id)"

        // Partial, so it only carries the reply rows. repointQuotes repeats the
        // same predicate; without it SQLite cannot use this index at all.
        private const val CREATE_QUOTED_INDEX =
            "CREATE INDEX IF NOT EXISTS idx_msg_quoted ON messages(chat_id, quoted_id) " +
                "WHERE quoted_id!=''"

        private const val NEGATIVE_TTL_SECONDS = 7L * 24 * 60 * 60

        private const val CREATE_LINK_PREVIEWS =
            "CREATE TABLE IF NOT EXISTS link_previews(" +
                "url TEXT PRIMARY KEY, site TEXT NOT NULL DEFAULT ''," +
                "title TEXT NOT NULL DEFAULT '', description TEXT NOT NULL DEFAULT ''," +
                "image_path TEXT NOT NULL DEFAULT ''," +
                "image_url TEXT NOT NULL DEFAULT ''," +
                "status INTEGER NOT NULL DEFAULT 0, fetched_at INTEGER NOT NULL DEFAULT 0)"
    }

    private fun SQLiteDatabase.hasColumn(table: String, column: String): Boolean =
        rawQuery("PRAGMA table_info($table)", null).use { c ->
            while (c.moveToNext()) if (c.getString(1) == column) return true
            false
        }

    private fun SQLiteDatabase.addColumnIfMissing(table: String, column: String, type: String) {
        if (hasColumn(table, column)) return
        execSQL("ALTER TABLE $table ADD COLUMN $column $type")
    }

    private inline fun SQLiteDatabase.transact(body: SQLiteDatabase.() -> Unit) {
        beginTransaction()
        try {
            body()
            setTransactionSuccessful()
        } finally {
            endTransaction()
        }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE contacts(" +
                "id TEXT PRIMARY KEY, name TEXT NOT NULL, phone TEXT NOT NULL DEFAULT ''," +
                "is_self INTEGER NOT NULL DEFAULT 0, is_group INTEGER NOT NULL DEFAULT 0," +
                "is_saved INTEGER NOT NULL DEFAULT 0)"
        )
        db.execSQL(
            "CREATE TABLE chats(" +
                "id TEXT PRIMARY KEY, name TEXT NOT NULL DEFAULT ''," +
                "archived INTEGER NOT NULL DEFAULT 0, last_time INTEGER NOT NULL DEFAULT 0," +
                "muted INTEGER NOT NULL DEFAULT 0, pinned INTEGER NOT NULL DEFAULT 0," +
                "react_text TEXT NOT NULL DEFAULT '', react_time INTEGER NOT NULL DEFAULT 0)"
        )
        db.execSQL(
            "CREATE TABLE messages(" +
                "chat_id TEXT NOT NULL, id TEXT NOT NULL, sender_id TEXT NOT NULL DEFAULT ''," +
                "text TEXT NOT NULL DEFAULT '', from_me INTEGER NOT NULL DEFAULT 0," +
                "time_sent INTEGER NOT NULL DEFAULT 0, is_read INTEGER NOT NULL DEFAULT 0," +
                "msg_type TEXT NOT NULL DEFAULT '', file_id TEXT NOT NULL DEFAULT ''," +
                "file_path TEXT NOT NULL DEFAULT '', file_status INTEGER NOT NULL DEFAULT 0," +
                "file_size INTEGER NOT NULL DEFAULT 0," +
                "file_done INTEGER NOT NULL DEFAULT 0," +
                "edited INTEGER NOT NULL DEFAULT 0," +
                "quoted_id TEXT NOT NULL DEFAULT '', quoted_text TEXT NOT NULL DEFAULT ''," +
                "quoted_type TEXT NOT NULL DEFAULT ''," +
                "sender_name TEXT NOT NULL DEFAULT ''," +
                "played INTEGER NOT NULL DEFAULT 0," +
                "send_failed INTEGER NOT NULL DEFAULT 0," +
                "send_pending INTEGER NOT NULL DEFAULT 0," +
                "time_pinned INTEGER NOT NULL DEFAULT 0," +
                "forwarded INTEGER NOT NULL DEFAULT 0," +
                "latitude REAL NOT NULL DEFAULT 0, longitude REAL NOT NULL DEFAULT 0," +
                "caption_locked INTEGER NOT NULL DEFAULT 0," +
                "file_name TEXT NOT NULL DEFAULT '', duration INTEGER NOT NULL DEFAULT 0," +
                "edit_time INTEGER NOT NULL DEFAULT 0," +
                "server_id INTEGER NOT NULL DEFAULT 0," +
                "poll_options TEXT NOT NULL DEFAULT '', poll_multi INTEGER NOT NULL DEFAULT 0," +
                "PRIMARY KEY(chat_id, id))"
        )
        db.execSQL(CREATE_SCROLL)
        db.execSQL(CREATE_TIME_INDEX)
        db.execSQL(CREATE_UNREAD_INDEX)
        db.execSQL(CREATE_UNREAD_OUT_INDEX)
        db.execSQL(CREATE_ID_INDEX)
        db.execSQL(CREATE_QUOTED_INDEX)
        db.execSQL(CREATE_REACTIONS)
        db.execSQL(CREATE_DELETED_CHATS)
        db.execSQL(CREATE_LEFT_CHATS)
        db.execSQL(CREATE_REVOKED_MESSAGES)
        db.execSQL(CREATE_UNPLAYED_AUDIO_INDEX)
        db.execSQL(CREATE_PLACEHOLDER_INDEX)
        db.execSQL(CREATE_EMPTY_CONTACT_INDEX)
        db.execSQL(CREATE_LINK_PREVIEWS)
        db.execSQL(CREATE_POLLS)
        db.execSQL(CREATE_POLL_VOTES)
        db.execSQL(CREATE_STICKERS)
        db.execSQL(CREATE_SERVER_ID_INDEX)
        db.execSQL(CREATE_REFETCHED)
        db.execSQL(CREATE_UNSUPPORTED_INDEX)
        db.execSQL(CREATE_WA_ANCHORS)
        db.execSQL(CREATE_WA_GAPS)
        db.execSQL(CREATE_WAVEFORMS)
    }

    override fun onDowngrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        db.execSQL("DROP TABLE IF EXISTS link_previews")
        db.execSQL("DROP TABLE IF EXISTS deleted_chats")
        db.execSQL("DROP TABLE IF EXISTS revoked_messages")
        db.execSQL("DROP TABLE IF EXISTS refetched")
        db.execSQL("DROP TABLE IF EXISTS reactions")
        db.execSQL("DROP TABLE IF EXISTS polls")
        db.execSQL("DROP TABLE IF EXISTS poll_votes")
        db.execSQL("DROP TABLE IF EXISTS stickers")
        db.execSQL("DROP TABLE IF EXISTS messages")
        db.execSQL("DROP TABLE IF EXISTS chats")
        db.execSQL("DROP TABLE IF EXISTS contacts")
        onCreate(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE messages ADD COLUMN msg_type TEXT NOT NULL DEFAULT ''")
            db.execSQL("ALTER TABLE messages ADD COLUMN file_id TEXT NOT NULL DEFAULT ''")
            db.execSQL("ALTER TABLE messages ADD COLUMN file_path TEXT NOT NULL DEFAULT ''")
            db.execSQL("ALTER TABLE messages ADD COLUMN file_status INTEGER NOT NULL DEFAULT 0")
        }
        if (oldVersion < 3) {
            db.execSQL("ALTER TABLE messages ADD COLUMN edited INTEGER NOT NULL DEFAULT 0")
        }
        if (oldVersion < 4) {
            db.execSQL("ALTER TABLE messages ADD COLUMN quoted_id TEXT NOT NULL DEFAULT ''")
            db.execSQL("ALTER TABLE messages ADD COLUMN quoted_text TEXT NOT NULL DEFAULT ''")
        }
        if (oldVersion < 5) {
            db.execSQL("ALTER TABLE messages ADD COLUMN sender_name TEXT NOT NULL DEFAULT ''")
        }
        if (oldVersion < 6) {
            db.execSQL("ALTER TABLE messages ADD COLUMN played INTEGER NOT NULL DEFAULT 0")
        }
        if (oldVersion < 7) {
            db.execSQL("UPDATE messages SET played=1 WHERE from_me=1 AND msg_type='audio' AND is_read=1")
        }
        if (oldVersion < 8) {
            db.execSQL("DELETE FROM messages WHERE chat_id='status@broadcast'")
            db.execSQL("DELETE FROM chats WHERE id='status@broadcast'")
        }
        if (oldVersion < 9) {
            db.execSQL("ALTER TABLE contacts ADD COLUMN is_saved INTEGER NOT NULL DEFAULT 0")
        }
        if (oldVersion < 10) {
            db.execSQL("ALTER TABLE messages ADD COLUMN forwarded INTEGER NOT NULL DEFAULT 0")
        }
        if (oldVersion < 11) {
            db.execSQL(CREATE_REACTIONS)
        }
        if (oldVersion < 12) {
            db.execSQL(
                "UPDATE contacts SET is_saved=1 " +
                    "WHERE is_group=0 AND is_self=0 AND name!='' AND NOT EXISTS" +
                    "(SELECT 1 FROM contacts WHERE is_saved=1 AND is_group=0)"
            )
        }
        if (oldVersion < 13) {
            db.execSQL("ALTER TABLE chats ADD COLUMN muted INTEGER NOT NULL DEFAULT 0")
        }
        if (oldVersion < 14) {
            db.execSQL(CREATE_UNREAD_INDEX)
        }
        if (oldVersion < 15) {
            db.execSQL(CREATE_TIME_INDEX)
        }
        if (oldVersion < 16) {
            db.execSQL("ALTER TABLE messages ADD COLUMN quoted_type TEXT NOT NULL DEFAULT ''")
            db.execSQL(CREATE_ID_INDEX)
        }
        if (oldVersion < 17) {
            db.execSQL("ALTER TABLE chats ADD COLUMN react_text TEXT NOT NULL DEFAULT ''")
            db.execSQL("ALTER TABLE chats ADD COLUMN react_time INTEGER NOT NULL DEFAULT 0")
        }
        if (oldVersion < 18) {
            db.execSQL(CREATE_DELETED_CHATS)
        }
        if (oldVersion < 19) {
            db.execSQL(CREATE_UNPLAYED_AUDIO_INDEX)
            db.execSQL(CREATE_PLACEHOLDER_INDEX)
        }
        if (oldVersion < 20) {
            db.execSQL(
                "UPDATE messages SET file_path='', file_status=0 " +
                    "WHERE chat_id LIKE 'tg:%' AND file_path!=''"
            )
        }
        if (oldVersion < 21) {
            db.execSQL("UPDATE messages SET msg_type='sticker' WHERE msg_type='image' AND file_id LIKE 'stk:%'")
        }
        if (oldVersion < 22) {
            db.execSQL("ALTER TABLE messages ADD COLUMN latitude REAL NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE messages ADD COLUMN longitude REAL NOT NULL DEFAULT 0")
            db.execSQL(
                "UPDATE messages SET " +
                    "latitude=CAST(substr(file_id, 1, instr(file_id, ',')-1) AS REAL)," +
                    "longitude=CAST(substr(file_id, instr(file_id, ',')+1) AS REAL)," +
                    "file_id='' " +
                    "WHERE msg_type='location' AND instr(file_id, ',')>0"
            )
        }
        if (oldVersion < 24) {
            db.execSQL("DROP INDEX IF EXISTS idx_msg_empty_contact")
            db.execSQL(CREATE_EMPTY_CONTACT_INDEX)
        }
        if (oldVersion < 25) {
            db.execSQL(CREATE_LINK_PREVIEWS)
        }
        if (oldVersion < 26) {
            db.execSQL("DELETE FROM link_previews WHERE status=2")
        }
        if (oldVersion < 27) {
            db.execSQL("DELETE FROM link_previews")
        }
        if (oldVersion < 28) {
            db.execSQL("DELETE FROM link_previews")
        }
        if (oldVersion < 29) {
            db.execSQL("ALTER TABLE messages ADD COLUMN send_failed INTEGER NOT NULL DEFAULT 0")
        }
        if (oldVersion < 30) {
            db.execSQL(CREATE_SCROLL)
        }
        if (oldVersion < 31) {
            db.execSQL("ALTER TABLE messages ADD COLUMN send_pending INTEGER NOT NULL DEFAULT 0")
        }
        if (oldVersion < 32) {
            db.execSQL("ALTER TABLE messages ADD COLUMN time_pinned INTEGER NOT NULL DEFAULT 0")
        }
        if (oldVersion < 33) {
            db.execSQL("ALTER TABLE messages ADD COLUMN album_incomplete INTEGER NOT NULL DEFAULT 0")
        }
        if (oldVersion < 34) {
            db.execSQL("ALTER TABLE messages RENAME COLUMN album_incomplete TO caption_locked")
            db.execSQL(
                "UPDATE messages SET caption_locked=1 WHERE msg_type='video' AND from_me=1 " +
                    "AND chat_id NOT LIKE 'tg:%' AND chat_id NOT LIKE 'sg:%'"
            )
            db.execSQL(
                "UPDATE messages SET caption_locked=1 WHERE chat_id LIKE 'sg:%' AND (chat_id, id) IN (" +
                    "SELECT chat_id, substr(id, 1, instr(id, '-') - 1) FROM messages " +
                    "WHERE chat_id LIKE 'sg:%' AND id LIKE '%-%' " +
                    "GROUP BY chat_id, substr(id, 1, instr(id, '-') - 1) " +
                    "HAVING count(*) != max(CAST(substr(id, instr(id, '-') + 1) AS INTEGER)))"
            )
        }
        if (oldVersion < 35) {
            db.execSQL(CREATE_UNREAD_OUT_INDEX)
        }
        if (oldVersion < 36) {
            db.execSQL("ALTER TABLE messages ADD COLUMN file_size INTEGER NOT NULL DEFAULT 0")
        }
        if (oldVersion < 37) {
            db.execSQL("ALTER TABLE messages ADD COLUMN file_done INTEGER NOT NULL DEFAULT 0")
        }
        if (oldVersion < 38) {
            db.addColumnIfMissing(
                "link_previews", "image_url", "TEXT NOT NULL DEFAULT ''"
            )
            db.execSQL("DELETE FROM link_previews")
        }
        if (oldVersion < 41) {
            db.execSQL("DROP INDEX IF EXISTS idx_msg_quoted")
            db.execSQL(CREATE_QUOTED_INDEX)
        }
        if (oldVersion < 42) {
            db.addColumnIfMissing("messages", "edit_time", "INTEGER NOT NULL DEFAULT 0")
            db.execSQL(CREATE_REVOKED_MESSAGES)
        }
        if (oldVersion < 43) {
            db.execSQL(CREATE_LEFT_CHATS)
        }
        if (oldVersion < 44) {
            db.addColumnIfMissing("reactions", "reacted_at", "INTEGER NOT NULL DEFAULT 0")
        }
        if (oldVersion < 45) {
            db.execSQL(CREATE_POLLS)
            db.execSQL(CREATE_POLL_VOTES)
            db.execSQL("DELETE FROM messages WHERE msg_type='pollvote'")
        }
        if (oldVersion < 46) {
            db.execSQL(CREATE_STICKERS)
        }
        if (oldVersion < 47) {
            db.addColumnIfMissing("messages", "server_id", "INTEGER NOT NULL DEFAULT 0")
        }
        if (oldVersion < 48) {
            db.execSQL(CREATE_SERVER_ID_INDEX)
        }
        if (oldVersion < 49 && db.hasColumn("polls", "options")) {
            db.execSQL("UPDATE polls SET options=replace(options, char(10), char(30))")
        }
        if (oldVersion < 50) {
            db.addColumnIfMissing("messages", "poll_options", "TEXT NOT NULL DEFAULT ''")
            db.addColumnIfMissing("messages", "poll_multi", "INTEGER NOT NULL DEFAULT 0")
            if (db.hasColumn("polls", "options")) {
                db.execSQL(
                    "UPDATE messages SET poll_options=COALESCE((SELECT p.options FROM polls p " +
                        "WHERE p.chat_id=messages.chat_id AND p.msg_id=messages.id), '')," +
                        "poll_multi=COALESCE((SELECT p.multi FROM polls p " +
                        "WHERE p.chat_id=messages.chat_id AND p.msg_id=messages.id), 0) " +
                        "WHERE msg_type='poll'"
                )
                db.execSQL("ALTER TABLE polls RENAME TO polls_old")
                db.execSQL(CREATE_POLLS)
                db.execSQL(
                    "INSERT INTO polls(chat_id, msg_id, closed, counts) " +
                        "SELECT chat_id, msg_id, closed, counts FROM polls_old"
                )
                db.execSQL("DROP TABLE polls_old")
            }
        }
        if (oldVersion < 51) {
            db.execSQL(CREATE_REFETCHED)
            db.execSQL(CREATE_UNSUPPORTED_INDEX)
        }
        if (oldVersion < 52) {
            db.migrateAlbumSeparator()
            db.addColumnIfMissing("chats", "pinned", "INTEGER NOT NULL DEFAULT 0")
            db.addColumnIfMissing("refetched", "at", "INTEGER NOT NULL DEFAULT 0")
            db.execSQL(CREATE_WA_ANCHORS)
            db.execSQL(CREATE_WA_GAPS)
        }
        if (oldVersion < 53) {
            db.execSQL(CREATE_WAVEFORMS)
        }
        if (oldVersion < 54) {
            db.execSQL("DELETE FROM waveforms")
        }
        if (oldVersion < 55) {
            db.addColumnIfMissing("messages", "file_name", "TEXT NOT NULL DEFAULT ''")
            db.addColumnIfMissing("messages", "duration", "INTEGER NOT NULL DEFAULT 0")
        }
    }

    private fun SQLiteDatabase.migrateAlbumSeparator() {
        val renames = ArrayList<Array<String>>()
        rawQuery("SELECT chat_id, id FROM messages WHERE id LIKE '%-%'", null).use { c ->
            while (c.moveToNext()) {
                val id = c.getString(1)
                val parent = id.substringBeforeLast('-', "")
                val n = id.substringAfterLast('-')
                if (parent.isNotEmpty() && n.toIntOrNull() != null) {
                    renames.add(arrayOf(c.getString(0), id, parent, "$parent$ALBUM_SEP$n"))
                }
            }
        }
        for ((chatId, oldId, parent, newId) in renames) {
            val hasParent = rawQuery(
                "SELECT 1 FROM messages WHERE chat_id=? AND id=?", arrayOf(chatId, parent)
            ).use { it.moveToFirst() }
            if (!hasParent) continue
            moveMessageId(chatId, oldId, newId)
            execSQL("UPDATE OR IGNORE revoked_messages SET id=? WHERE chat_id=? AND id=?", arrayOf(newId, chatId, oldId))
            execSQL("UPDATE scroll SET msg_id=? WHERE chat_id=? AND msg_id=?", arrayOf(newId, chatId, oldId))
            Thumbs.rename(ctx, chatId, oldId, newId)
        }
    }

    private fun <T> queryList(sql: String, args: Array<String>?, map: (Cursor) -> T): List<T> {
        val rows = ArrayList<T>()
        readableDatabase.rawQuery(sql, args).use { c -> while (c.moveToNext()) rows.add(map(c)) }
        return rows
    }

    private fun <T> queryFirst(sql: String, args: Array<String>?, map: (Cursor) -> T): T? {
        readableDatabase.rawQuery(sql, args).use { c ->
            return if (c.moveToFirst()) map(c) else null
        }
    }

    fun upsertContact(
        id: String, name: String, phone: String, isSelf: Boolean, isGroup: Boolean, isSaved: Boolean,
    ) {
        writableDatabase.execSQL(
            "INSERT INTO contacts(id, name, phone, is_self, is_group, is_saved) VALUES(?,?,?,?,?,?) " +
                "ON CONFLICT(id) DO UPDATE SET name=excluded.name, phone=excluded.phone," +
                "is_self=excluded.is_self, is_group=excluded.is_group, is_saved=excluded.is_saved",
            arrayOf<Any?>(id, name, phone, if (isSelf) 1 else 0, if (isGroup) 1 else 0, if (isSaved) 1 else 0)
        )
    }

    private fun loadTimes(sql: String): MutableMap<String, Long> =
        queryList(sql, null) { it.getString(0) to it.getLong(1) }
            .toMap(java.util.concurrent.ConcurrentHashMap())

    private val deletedChats by lazy { loadTimes("SELECT id, deleted_at FROM deleted_chats") }

    private val leftChats by lazy { loadTimes("SELECT id, left_at FROM left_chats") }

    fun markLeft(chatId: String, at: Long = System.currentTimeMillis() / 1000) {
        leftChats[chatId] = at
        writableDatabase.execSQL(
            "INSERT INTO left_chats(id, left_at) VALUES(?,?) " +
                "ON CONFLICT(id) DO UPDATE SET left_at=excluded.left_at",
            arrayOf<Any?>(chatId, at)
        )
    }

    fun hasLeft(chatId: String): Boolean = leftChats.containsKey(chatId)

    fun isDeleted(chatId: String): Boolean = deletedChats.containsKey(chatId)

    private fun isSelfLeaving(m: MessageRow): Boolean = when (m.msgType) {
        "left" -> m.fromMe
        "removed" -> m.text.split(',').any { isSelfContact(it) }
        else -> false
    }

    private fun trackMembership(m: MessageRow) {
        if (!isSelfLeaving(m)) return clearLeftIfRejoined(m)
        val newerIncoming = queryFirst(
            "SELECT 1 FROM messages WHERE chat_id=? AND from_me=0 AND time_sent>? LIMIT 1",
            arrayOf(m.chatId, m.timeSent.toString())
        ) { true } ?: false
        if (!newerIncoming && (leftChats[m.chatId] ?: 0L) < m.timeSent) markLeft(m.chatId, m.timeSent)
    }

    private fun clearLeftIfRejoined(m: MessageRow) {
        val leftAt = leftChats[m.chatId] ?: return
        if (m.timeSent <= leftAt) return
        leftChats.remove(m.chatId)
        writableDatabase.execSQL("DELETE FROM left_chats WHERE id=?", arrayOf(m.chatId))
    }

    private fun suppressed(chatId: String, atTime: Long): Boolean {
        val deletedAt = deletedChats[chatId] ?: return false
        if (atTime > deletedAt) {
            deletedChats.remove(chatId)
            writableDatabase.execSQL("DELETE FROM deleted_chats WHERE id=?", arrayOf(chatId))
            return false
        }
        return true
    }

    fun upsertChat(id: String, name: String, archived: Boolean?, lastTime: Long) {
        if (suppressed(id, lastTime)) return
        writableDatabase.execSQL(
            "INSERT INTO chats(id, name, archived, last_time) VALUES(?,?,?,?) " +
                "ON CONFLICT(id) DO UPDATE SET " +
                "name=CASE WHEN excluded.name!='' THEN excluded.name ELSE name END," +
                (if (archived == null) "" else "archived=excluded.archived, ") +
                "last_time=max(last_time, excluded.last_time)",
            arrayOf<Any?>(id, name, if (archived == true) 1 else 0, lastTime)
        )
    }

    fun mergeChat(fromId: String, toId: String): Boolean {
        if (fromId == toId) return false
        val db = writableDatabase
        if (!chatExists(db, fromId)) return false
        db.beginTransaction()
        try {
            db.execSQL("INSERT OR IGNORE INTO chats(id) VALUES(?)", arrayOf(toId))
            db.execSQL("UPDATE OR IGNORE messages SET chat_id=? WHERE chat_id=?", arrayOf(toId, fromId))
            db.execSQL("DELETE FROM messages WHERE chat_id=?", arrayOf(fromId))
            db.execSQL("UPDATE OR IGNORE revoked_messages SET chat_id=? WHERE chat_id=?", arrayOf(toId, fromId))
            db.execSQL("DELETE FROM revoked_messages WHERE chat_id=?", arrayOf(fromId))
            for (t in MESSAGE_SIDE_TABLES) {
                db.execSQL("UPDATE OR IGNORE $t SET chat_id=? WHERE chat_id=?", arrayOf(toId, fromId))
                db.execSQL("DELETE FROM $t WHERE chat_id=?", arrayOf(fromId))
            }
            db.execSQL(
                "UPDATE chats SET " +
                    "name=CASE WHEN name='' THEN (SELECT name FROM chats WHERE id=?) ELSE name END," +
                    "last_time=max(last_time,(SELECT last_time FROM chats WHERE id=?))," +
                    "muted=max(muted,(SELECT muted FROM chats WHERE id=?))," +
                    "archived=max(archived,(SELECT archived FROM chats WHERE id=?))," +
                    "pinned=max(pinned,(SELECT pinned FROM chats WHERE id=?)) WHERE id=?",
                arrayOf(fromId, fromId, fromId, fromId, fromId, toId)
            )
            db.execSQL("DELETE FROM chats WHERE id=?", arrayOf(fromId))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return true
    }

    fun hasChat(id: String): Boolean = chatExists(readableDatabase, id)

    private fun chatExists(db: SQLiteDatabase, id: String): Boolean {
        db.rawQuery("SELECT 1 FROM chats WHERE id=? LIMIT 1", arrayOf(id)).use { c ->
            return c.moveToFirst()
        }
    }

    fun lidChats(): List<String> =
        queryList("SELECT id FROM chats WHERE id LIKE '%@lid'", null) { it.getString(0) }

    fun bumpChat(id: String, lastTime: Long) {
        if (suppressed(id, lastTime)) return
        writableDatabase.execSQL(
            "INSERT INTO chats(id, last_time) VALUES(?,?) " +
                "ON CONFLICT(id) DO UPDATE SET last_time=max(last_time, excluded.last_time)",
            arrayOf<Any?>(id, lastTime)
        )
    }

    fun upsertMessage(m: MessageRow) {
        if (suppressed(m.chatId, if (m.edited) 0 else m.timeSent)) return
        if (m.fromMe && isRevoked(m.chatId, m.id)) return
        trackMembership(m)
        val fromOriginal = "(edited=1 AND excluded.edited=0)"
        val keepText = "excluded.text='' OR $fromOriginal OR " +
            "(excluded.edited=1 AND excluded.edit_time<edit_time)"
        val fillFromOriginal = "msg_type IN ('$UNDECRYPTABLE_TYPE','$UNSUPPORTED_TYPE') OR $fromOriginal"
        writableDatabase.execSQL(
            "INSERT INTO messages(chat_id, id, sender_id, text, from_me, time_sent, is_read, msg_type, file_id, file_size, edited, edit_time, quoted_id, quoted_text, quoted_type, sender_name, forwarded, latitude, longitude, file_name, duration) " +
                "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?) " +
                "ON CONFLICT(chat_id, id) DO UPDATE SET " +
                "text=CASE WHEN $keepText THEN text ELSE excluded.text END," +
                "edit_time=CASE WHEN excluded.edited=1 AND excluded.edit_time>=edit_time " +
                "THEN excluded.edit_time ELSE edit_time END," +
                "msg_type=CASE WHEN $fillFromOriginal THEN excluded.msg_type ELSE msg_type END," +
                "quoted_id=CASE WHEN $fillFromOriginal THEN excluded.quoted_id ELSE quoted_id END," +
                "quoted_text=CASE WHEN $fillFromOriginal THEN excluded.quoted_text ELSE quoted_text END," +
                "forwarded=CASE WHEN $fillFromOriginal THEN excluded.forwarded ELSE forwarded END," +
                "is_read=max(is_read, excluded.is_read), edited=max(edited, excluded.edited)," +
                "sender_name=CASE WHEN excluded.sender_name!='' THEN excluded.sender_name ELSE sender_name END," +
                "quoted_type=CASE WHEN excluded.quoted_type!='' THEN excluded.quoted_type ELSE quoted_type END," +
                "time_sent=CASE WHEN excluded.time_sent>0 AND time_pinned=0 " +
                "AND (excluded.edited=0 OR time_sent=0) " +
                "THEN excluded.time_sent ELSE time_sent END," +
                "file_id=CASE WHEN excluded.file_id!='' THEN excluded.file_id ELSE file_id END," +
                "file_size=CASE WHEN excluded.file_size>0 THEN excluded.file_size ELSE file_size END," +
                "latitude=CASE WHEN excluded.latitude!=0 THEN excluded.latitude ELSE latitude END," +
                "longitude=CASE WHEN excluded.longitude!=0 THEN excluded.longitude ELSE longitude END," +
                "file_name=CASE WHEN excluded.file_name!='' THEN excluded.file_name ELSE file_name END," +
                "duration=CASE WHEN excluded.duration>0 THEN excluded.duration ELSE duration END",
            arrayOf<Any?>(
                m.chatId, m.id, m.senderId, m.text, if (m.fromMe) 1 else 0, m.timeSent,
                if (m.isRead) 1 else 0, m.msgType, m.fileId, m.fileSize, if (m.edited) 1 else 0,
                m.editTime, m.quotedId, m.quotedText, m.quotedType, m.senderName,
                if (m.forwarded) 1 else 0, m.latitude, m.longitude, m.fileName, m.duration
            )
        )
    }

    fun isRevoked(chatId: String, msgId: String): Boolean = queryFirst(
        "SELECT 1 FROM revoked_messages WHERE chat_id=? AND id IN (?,?)",
        arrayOf(chatId, msgId, albumParentId(msgId) ?: msgId)
    ) { true } ?: false

    fun revokeMessages(chatId: String, ids: Collection<String>) = writableDatabase.transact {
        val msgIds = ids + ids.flatMap { id -> albumParts(chatId, id).map { it.first } }
        for (msgId in msgIds) {
            execSQL("INSERT OR IGNORE INTO revoked_messages(chat_id, id) VALUES(?,?)", arrayOf(chatId, msgId))
        }
        for (batch in msgIds.chunked(500)) {
            val holes = batch.joinToString(",") { "?" }
            val args = (listOf(chatId) + batch).toTypedArray()
            execSQL("UPDATE messages SET is_read=1 WHERE chat_id=? AND from_me=0 AND id IN ($holes)", args)
            val own = queryList(
                "SELECT id FROM messages WHERE chat_id=? AND from_me=1 AND id IN ($holes)", args
            ) { it.getString(0) }
            for (msgId in own) deleteMessage(chatId, msgId)
        }
    }

    fun revokeMessage(chatId: String, msgId: String) = revokeMessages(chatId, listOf(msgId))

    fun quotedMessage(chatId: String, msgId: String): QuotedInfo? = queryFirst(
        "SELECT sender_id, from_me, sender_name, text, msg_type FROM messages " +
            "WHERE chat_id=? AND id=?",
        arrayOf(chatId, msgId)
    ) {
        QuotedInfo(
            SenderInfo(it.getString(0), it.getInt(1) != 0, it.getString(2)),
            it.getString(3), it.getString(4),
        )
    }

    fun deleteMessageWithParts(chatId: String, msgId: String) = writableDatabase.transact {
        for ((id, _) in albumParts(chatId, msgId)) deleteMessage(chatId, id)
        deleteMessage(chatId, msgId)
    }

    fun deleteMessage(chatId: String, msgId: String) = writableDatabase.transact {
        Thumbs.discard(ctx, chatId, msgId)
        execSQL("DELETE FROM messages WHERE chat_id=? AND id=?", arrayOf(chatId, msgId))
        for (t in MESSAGE_SIDE_TABLES) {
            execSQL("DELETE FROM $t WHERE chat_id=? AND msg_id=?", arrayOf(chatId, msgId))
        }
        val newest = queryFirst(
            "SELECT max(time_sent) FROM messages WHERE chat_id=?", arrayOf(chatId)
        ) { it.getLong(0) } ?: 0
        if (newest > 0) execSQL(
            "UPDATE chats SET last_time=? WHERE id=? AND last_time>?",
            arrayOf<Any?>(newest, chatId, newest)
        )
        val parent = albumParentId(msgId)
        if (parent?.toLongOrNull() != null) {
            execSQL(
                "UPDATE messages SET caption_locked=1 WHERE chat_id=? AND id=?",
                arrayOf(chatId, parent)
            )
        }
    }

    fun recentMessages(chatId: String, limit: Int, remoteOnly: Boolean = false): List<MessageRow> = queryList(
        "SELECT id, sender_id, from_me, time_sent FROM messages WHERE chat_id=? " +
            "AND send_pending=0 AND send_failed=0" + (if (remoteOnly) " AND $REMOTE_ONLY" else "") +
            " ORDER BY time_sent DESC, rowid DESC LIMIT $limit",
        arrayOf(chatId)
    ) {
        MessageRow(
            id = it.getString(0), chatId = chatId, senderId = it.getString(1), text = "",
            fromMe = it.getInt(2) != 0, timeSent = it.getLong(3), isRead = false
        )
    }

    fun chatMediaPaths(chatId: String): List<String> = queryList(
        "SELECT file_path FROM messages WHERE chat_id=? AND file_path!=''",
        arrayOf(chatId)
    ) { it.getString(0) }

    fun tgFilePathsUnder(dir: String): Set<String> = queryList(
        "SELECT file_path FROM messages WHERE chat_id>='tg:' AND chat_id<'tg;' " +
            "AND file_path!='' AND substr(file_path, 1, ?)=?",
        arrayOf((dir.length + 1).toString(), "$dir/")
    ) { it.getString(0) }.toSet()

    fun deleteChat(chatId: String) {
        val now = System.currentTimeMillis() / 1000
        val previous = deletedChats.put(chatId, now)
        try {
            Thumbs.discardChat(ctx, chatId)
            writableDatabase.transact {
                execSQL("DELETE FROM messages WHERE chat_id=?", arrayOf(chatId))
                for (t in MESSAGE_SIDE_TABLES) execSQL("DELETE FROM $t WHERE chat_id=?", arrayOf(chatId))
                execSQL("DELETE FROM chats WHERE id=?", arrayOf(chatId))
                execSQL("DELETE FROM wa_anchors WHERE chat_id=?", arrayOf(chatId))
                execSQL("DELETE FROM wa_gaps WHERE chat_id=?", arrayOf(chatId))
                execSQL(
                    "INSERT INTO deleted_chats(id, deleted_at) VALUES(?,?) " +
                        "ON CONFLICT(id) DO UPDATE SET deleted_at=excluded.deleted_at",
                    arrayOf<Any?>(chatId, now)
                )
            }
        } catch (e: Exception) {
            if (previous == null) deletedChats.remove(chatId)
            else deletedChats[chatId] = previous
            throw e
        }
    }

    fun setMuted(chatId: String, muted: Boolean): Boolean {
        writableDatabase.compileStatement("UPDATE chats SET muted=? WHERE id=?").use { stmt ->
            stmt.bindLong(1, if (muted) 1L else 0L)
            stmt.bindString(2, chatId)
            return stmt.executeUpdateDelete() > 0
        }
    }

    fun setArchived(chatId: String, archived: Boolean) {
        writableDatabase.execSQL(
            "UPDATE chats SET archived=? WHERE id=?",
            arrayOf<Any?>(if (archived) 1 else 0, chatId)
        )
    }

    fun isPinned(chatId: String): Boolean = queryFirst(
        "SELECT pinned FROM chats WHERE id=?", arrayOf(chatId)
    ) { it.getInt(0) != 0 } ?: false

    fun isMuted(chatId: String): Boolean = queryFirst(
        "SELECT muted FROM chats WHERE id=?", arrayOf(chatId)
    ) { it.getInt(0) != 0 } ?: false

    fun isArchived(chatId: String): Boolean = queryFirst(
        "SELECT archived FROM chats WHERE id=?", arrayOf(chatId)
    ) { it.getInt(0) != 0 } ?: false

    class ChatFlags(val chatId: String, val archived: Boolean, val muted: Boolean, val pinned: Boolean)

    fun applyChatFlags(flags: List<ChatFlags>): Pair<Boolean, List<String>> {
        var changed = false
        val missing = ArrayList<String>()
        writableDatabase.transact {
            compileStatement(
                "UPDATE chats SET archived=?1, muted=?2, pinned=?3 WHERE id=?4 " +
                    "AND (archived!=?1 OR muted!=?2 OR pinned!=?3)"
            ).use { stmt ->
                for (f in flags) {
                    if (!chatExists(this, f.chatId)) { missing.add(f.chatId); continue }
                    stmt.bindLong(1, if (f.archived) 1 else 0)
                    stmt.bindLong(2, if (f.muted) 1 else 0)
                    stmt.bindLong(3, if (f.pinned) 1 else 0)
                    stmt.bindString(4, f.chatId)
                    if (stmt.executeUpdateDelete() > 0) changed = true
                }
            }
        }
        return changed to missing
    }

    fun setPinned(chatId: String, pinned: Boolean) {
        writableDatabase.execSQL(
            "UPDATE chats SET pinned=?1 WHERE id=?2 AND pinned!=?1",
            arrayOf<Any?>(if (pinned) 1 else 0, chatId)
        )
    }

    fun isSelfContact(id: String): Boolean = queryFirst(
        "SELECT is_self FROM contacts WHERE id=?", arrayOf(id)
    ) { it.getInt(0) != 0 } ?: false

    fun isSilenced(chatId: String): Boolean = queryFirst(
        "SELECT muted OR archived FROM chats WHERE id=?", arrayOf(chatId)
    ) { it.getInt(0) != 0 } ?: false

    fun mutedFlags(): Map<String, Boolean> =
        queryList("SELECT id, muted FROM chats", null) { it.getString(0) to (it.getInt(1) != 0) }.toMap()

    fun upsertReaction(
        chatId: String, msgId: String, senderId: String, emoji: String, reactedAt: Long,
    ) {
        writableDatabase.execSQL(
            "INSERT OR REPLACE INTO reactions(chat_id, msg_id, sender_id, emoji, reacted_at) " +
                "VALUES(?,?,?,?,?)",
            arrayOf<Any>(chatId, msgId, senderId, emoji, reactedAt)
        )
    }

    fun setReactionTime(
        chatId: String, msgId: String, senderId: String, emoji: String, reactedAt: Long,
    ): Boolean = writableDatabase.compileStatement(
        "UPDATE reactions SET reacted_at=? " +
            "WHERE chat_id=? AND msg_id=? AND sender_id=? AND emoji=? AND reacted_at!=?"
    ).use {
        it.bindLong(1, reactedAt)
        it.bindString(2, chatId)
        it.bindString(3, msgId)
        it.bindString(4, senderId)
        it.bindString(5, emoji)
        it.bindLong(6, reactedAt)
        it.executeUpdateDelete() > 0
    }

    fun reactionStamps(chatId: String, msgId: String): Map<String, Pair<String, Long>> = queryList(
        "SELECT sender_id, emoji, reacted_at FROM reactions WHERE chat_id=? AND msg_id=?",
        arrayOf(chatId, msgId)
    ) { it.getString(0) to (it.getString(1) to it.getLong(2)) }.toMap()

    fun reactionsOf(chatId: String, msgId: String): List<Pair<String, String>> = queryList(
        "SELECT sender_id, emoji FROM reactions WHERE chat_id=? AND msg_id=? " +
            "ORDER BY emoji, sender_id",
        arrayOf(chatId, msgId)
    ) { it.getString(0) to it.getString(1) }

    fun deleteReaction(chatId: String, msgId: String, senderId: String) {
        writableDatabase.execSQL(
            "DELETE FROM reactions WHERE chat_id=? AND msg_id=? AND sender_id=?",
            arrayOf(chatId, msgId, senderId)
        )
    }

    fun fileState(chatId: String, msgId: String): Pair<String, Int> = queryFirst(
        "SELECT file_path, file_status FROM messages WHERE chat_id=? AND id=?",
        arrayOf(chatId, msgId)
    ) { Pair(it.getString(0), it.getInt(1)) } ?: Pair("", 0)

    fun unplayedAudioIds(chatId: String, limit: Int, fromMeOnly: Boolean = false): List<String> = queryList(
        "SELECT id FROM messages WHERE chat_id=? AND msg_type='audio' AND played=0 " +
            (if (fromMeOnly) "AND from_me=1 " else "") +
            "ORDER BY time_sent DESC LIMIT ?",
        arrayOf(chatId, limit.toString())
    ) { it.getString(0) }

    fun setScroll(chatId: String, msgId: String, offset: Int) {
        writableDatabase.execSQL(
            "INSERT INTO scroll(chat_id, msg_id, offset) VALUES(?,?,?) " +
                "ON CONFLICT(chat_id) DO UPDATE SET msg_id=excluded.msg_id, offset=excluded.offset",
            arrayOf<Any?>(chatId, msgId, offset)
        )
    }

    fun clearScroll(chatId: String) {
        writableDatabase.execSQL("DELETE FROM scroll WHERE chat_id=?", arrayOf(chatId))
    }

    fun scroll(chatId: String): Pair<String, Int>? = queryFirst(
        "SELECT msg_id, offset FROM scroll WHERE chat_id=?",
        arrayOf(chatId)
    ) { it.getString(0) to it.getInt(1) }

    fun placeholderMessageIds(chatId: String, limit: Int): List<String> = queryList(
        "SELECT id FROM messages WHERE chat_id=? AND msg_type='' AND file_id='' " +
            "AND text LIKE '[%]' ORDER BY time_sent DESC LIMIT ?",
        arrayOf(chatId, limit.toString())
    ) { it.getString(0) }

    fun unsupportedToRefetch(chatId: String, limit: Int): List<Pair<String, String>> = queryList(
        "SELECT id, sender_id, time_sent FROM messages m WHERE chat_id=?1 " +
            "AND msg_type='$UNSUPPORTED_TYPE' AND $NOT_REFETCHED " +
            "UNION ALL SELECT id, sender_id, time_sent FROM messages m WHERE chat_id=?1 " +
            "AND msg_type='contact' AND (text='' OR file_id='') AND text='' AND $NOT_REFETCHED " +
            "ORDER BY time_sent DESC LIMIT ?2",
        arrayOf(chatId, limit.toString())
    ) { Pair(it.getString(0), it.getString(1)) }

    fun markRefetched(chatId: String, msgIds: Collection<String>) = writableDatabase.transact {
        for (id in msgIds) {
            execSQL(
                "INSERT OR REPLACE INTO refetched(chat_id, msg_id, at) VALUES(?,?,strftime('%s','now'))",
                arrayOf(chatId, id)
            )
        }
    }

    fun emptyContactSenders(chatId: String, limit: Int): List<Pair<String, String>> = queryList(
        "SELECT id, sender_id FROM messages " +
            "WHERE chat_id=? AND msg_type='contact' AND text='' " +
            "ORDER BY time_sent DESC LIMIT ?",
        arrayOf(chatId, limit.toString())
    ) { Pair(it.getString(0), it.getString(1)) }

    fun setPlayed(chatId: String, msgId: String): Int =
        writableDatabase.compileStatement(
            "UPDATE messages SET played=1, send_failed=0, send_pending=0 WHERE chat_id=? AND id=?"
        ).use {
            it.bindString(1, chatId)
            it.bindString(2, msgId)
            it.executeUpdateDelete()
        }

    fun audioMessage(chatId: String, msgId: String): MessageRow? = queryFirst(
        "SELECT id, sender_id, from_me, msg_type, played, sender_name FROM messages " +
            "WHERE chat_id=? AND id=?",
        arrayOf(chatId, msgId)
    ) {
        MessageRow(
            id = it.getString(0), chatId = chatId, senderId = it.getString(1),
            text = "", fromMe = it.getInt(2) != 0, timeSent = 0, isRead = false,
            msgType = it.getString(3), played = it.getInt(4) != 0,
            senderName = it.getString(5),
        )
    }

    fun setFileState(chatId: String, msgId: String, filePath: String, status: Int): Int {
        writableDatabase.compileStatement(
            "UPDATE messages SET file_path=?, file_status=? WHERE chat_id=? AND id=?"
        ).use { stmt ->
            stmt.bindString(1, filePath)
            stmt.bindLong(2, status.toLong())
            stmt.bindString(3, chatId)
            stmt.bindString(4, msgId)
            return stmt.executeUpdateDelete()
        }
    }

    fun markReadUpTo(chatId: String, upToId: Long, incoming: Boolean) {
        writableDatabase.execSQL(
            "UPDATE messages SET is_read=1 WHERE chat_id=? AND from_me=" +
                (if (incoming) "0" else "1") +
                " AND is_read=0 AND CAST(id AS INTEGER)<=?",
            arrayOf(chatId, upToId.toString())
        )
    }

    fun clearReactions(chatId: String, msgId: String) {
        writableDatabase.execSQL(
            "DELETE FROM reactions WHERE chat_id=? AND msg_id=?", arrayOf(chatId, msgId)
        )
    }

    fun clearStaleDownloads() {
        writableDatabase.execSQL("UPDATE messages SET file_status=0 WHERE file_status=1")
    }

    private fun clearProtocolData(predicate: (String) -> String) = writableDatabase.transact {
        Thumbs.discardChats(
            ctx, queryList("SELECT id FROM chats WHERE ${predicate("id")}", null) { it.getString(0) }
        )
        execSQL("DELETE FROM messages WHERE ${predicate("chat_id")}")
        for (t in MESSAGE_SIDE_TABLES) execSQL("DELETE FROM $t WHERE ${predicate("chat_id")}")
        execSQL("DELETE FROM chats WHERE ${predicate("id")}")
        execSQL("DELETE FROM contacts WHERE ${predicate("id")}")
        execSQL("DELETE FROM deleted_chats WHERE ${predicate("id")}")
        execSQL("DELETE FROM left_chats WHERE ${predicate("id")}")
        leftChats.keys.retainAll(queryList("SELECT id FROM left_chats", null) { it.getString(0) }.toSet())
        execSQL("DELETE FROM revoked_messages WHERE ${predicate("chat_id")}")
        execSQL("DELETE FROM scroll WHERE ${predicate("chat_id")}")
        execSQL("DELETE FROM wa_anchors WHERE ${predicate("chat_id")}")
        execSQL("DELETE FROM wa_gaps WHERE ${predicate("chat_id")}")
    }

    fun clearSignalData() = clearProtocolData { "$it LIKE 'sg:%'" }

    fun clearWaData() = clearProtocolData { "$it NOT LIKE 'tg:%' AND $it NOT LIKE 'sg:%'" }

    fun renameChat(id: String, name: String) {
        if (name.isEmpty()) return
        writableDatabase.execSQL(
            "INSERT INTO chats(id, name) VALUES(?,?) " +
                "ON CONFLICT(id) DO UPDATE SET name=excluded.name",
            arrayOf(id, name)
        )
    }

    fun clearTgData() = clearProtocolData { "$it LIKE 'tg:%'" }

    fun fileId(chatId: String, msgId: String): String = queryFirst(
        "SELECT file_id FROM messages WHERE chat_id=? AND id=?", arrayOf(chatId, msgId)
    ) { it.getString(0) } ?: ""

    fun setFileDone(chatId: String, msgId: String, done: Long) {
        writableDatabase.execSQL(
            "UPDATE messages SET file_done=? WHERE chat_id=? AND id=?",
            arrayOf<Any?>(done, chatId, msgId)
        )
    }

    fun setFileSize(chatId: String, msgId: String, size: Long) {
        writableDatabase.execSQL(
            "UPDATE messages SET file_size=? WHERE chat_id=? AND id=? AND file_size=0",
            arrayOf<Any?>(size, chatId, msgId)
        )
    }

    fun setFileId(chatId: String, msgId: String, fileId: String) {
        writableDatabase.execSQL(
            "UPDATE messages SET file_id=? WHERE chat_id=? AND id=?",
            arrayOf(fileId, chatId, msgId)
        )
    }

    fun messageChat(msgId: String, prefix: String = "", fromMe: Boolean? = null): String? = queryFirst(
        "SELECT chat_id FROM messages WHERE id=? AND chat_id NOT LIKE 'tg:%' AND chat_id LIKE ?" +
            (fromMe?.let { " AND from_me=${if (it) 1 else 0}" } ?: "") + " LIMIT 1",
        arrayOf(msgId, "$prefix%")
    ) { it.getString(0) }

    fun markMessageRead(chatId: String, msgId: String) {
        writableDatabase.execSQL(
            "UPDATE messages SET is_read=1, send_failed=0, send_pending=0 WHERE chat_id=? AND id=?",
            arrayOf(chatId, msgId)
        )
    }

    fun markChatRead(chatId: String) {
        writableDatabase.execSQL(
            "UPDATE messages SET is_read=1 WHERE chat_id=? AND from_me=0 AND is_read=0",
            arrayOf(chatId)
        )
    }

    fun markChatReadUpTo(chatId: String, msgId: String) {
        writableDatabase.execSQL(
            "UPDATE messages SET is_read=1 WHERE chat_id=? AND from_me=0 AND is_read=0 " +
                "AND (msg_type IN ($SYSTEM_LIST) OR " +
                "time_sent<=(SELECT time_sent FROM messages WHERE chat_id=? AND id=?))",
            arrayOf(chatId, chatId, msgId)
        )
    }

    private fun oneMessage(chatId: String, where: String, order: String): MessageRow? = queryFirst(
        "SELECT id, sender_id, text, from_me, time_sent, is_read FROM messages " +
            "WHERE chat_id=? AND $where ORDER BY $order LIMIT 1",
        arrayOf(chatId)
    ) {
        MessageRow(
            id = it.getString(0), chatId = chatId, senderId = it.getString(1),
            text = it.getString(2), fromMe = it.getInt(3) != 0,
            timeSent = it.getLong(4), isRead = it.getInt(5) != 0
        )
    }

    fun chatIdByPhone(phone: String, prefix: String): String? = queryFirst(
        "SELECT c.id FROM contacts c JOIN chats ch ON ch.id=c.id " +
            "WHERE c.phone=? AND c.id LIKE ? LIMIT 1",
        arrayOf(phone, "$prefix%")
    ) { it.getString(0) }

    fun waVideoFileIds(): List<Triple<String, String, String>> = queryList(
        "SELECT chat_id, id, file_id FROM messages WHERE msg_type='video' AND file_id LIKE 'vid:%'",
        null,
    ) { Triple(it.getString(0), it.getString(1), it.getString(2)) }

    fun storedAudio(): List<Triple<String, String, String>> = queryList(
        "SELECT chat_id, id, file_id FROM messages WHERE msg_type='audio' " +
            "AND (file_id LIKE 'aud:%' OR file_id LIKE 'sg:%')",
        null,
    ) { Triple(it.getString(0), it.getString(1), it.getString(2)) }

    fun tgDocumentIds(): List<Pair<String, String>> = queryList(
        "SELECT chat_id, id FROM messages WHERE msg_type='document' AND chat_id LIKE ?",
        arrayOf(Tg.PREFIX + "%"),
    ) { it.getString(0) to it.getString(1) }

    fun setMsgTypes(rows: List<Retype>, msgType: String) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (r in rows) {
                db.execSQL(
                    "UPDATE messages SET msg_type=?, text=COALESCE(?, text), file_name=COALESCE(?, file_name), " +
                        "duration=COALESCE(?, duration) WHERE chat_id=? AND id=? AND msg_type!=?",
                    arrayOf<Any?>(msgType, r.text, r.fileName, r.duration, r.chatId, r.id, msgType)
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun setMsgType(chatId: String, msgId: String, msgType: String) {
        writableDatabase.execSQL(
            "UPDATE messages SET msg_type=? WHERE chat_id=? AND id=? AND msg_type!=?",
            arrayOf(msgType, chatId, msgId, msgType)
        )
    }

    fun setFailedAsDocument(chatId: String, msgId: String, name: String) {
        writableDatabase.execSQL(
            "UPDATE messages SET msg_type='document', text=?, send_failed=1, send_pending=0, " +
                "time_pinned=1 WHERE chat_id=? AND id=?",
            arrayOf(name, chatId, msgId)
        )
    }

    private fun albumParts(chatId: String, msgId: String): List<Pair<String, String>> = queryList(
        "SELECT id, file_id FROM messages WHERE chat_id=? AND id>? AND id<?",
        arrayOf(chatId, "$msgId$ALBUM_SEP", "$msgId\u007f")
    ) { it.getString(0) to it.getString(1) }
        .filter { (id, _) -> albumParentId(id) == msgId }
        .sortedBy { (id, _) -> id.substringAfterLast(ALBUM_SEP).toInt() }

    fun albumFileIds(chatId: String, msgId: String): List<String> =
        albumParts(chatId, msgId).map { it.second }.filter { it.isNotEmpty() }

    fun latestUnread(chatId: String, remoteOnly: Boolean = false): MessageRow? = oneMessage(
        chatId,
        "from_me=0 AND is_read=0" + if (remoteOnly) " AND $NO_SYSTEM" else "",
        "time_sent DESC, rowid DESC",
    )

    fun firstUnread(chatId: String): MessageRow? =
        oneMessage(chatId, "from_me=0 AND is_read=0 AND time_sent>0", "time_sent ASC, rowid ASC")

    fun setSendFailed(chatId: String, msgId: String) {
        writableDatabase.execSQL(
            "UPDATE messages SET send_failed=1, send_pending=0, time_pinned=1 " +
                "WHERE chat_id=? AND id=?",
            arrayOf(chatId, msgId)
        )
    }

    fun stageOutgoing(m: MessageRow, poll: Poll? = null) {
        deletedChats.remove(m.chatId)
        writableDatabase.transact {
            execSQL("DELETE FROM deleted_chats WHERE id=?", arrayOf(m.chatId))
            execSQL("INSERT OR IGNORE INTO chats(id) VALUES(?)", arrayOf(m.chatId))
            execSQL(
                "REPLACE INTO messages(chat_id, id, sender_id, text, from_me, time_sent, is_read, " +
                    "msg_type, file_id, file_path, file_status, file_size, quoted_id, quoted_text, quoted_type, " +
                    "latitude, longitude, send_pending, time_pinned, poll_options, poll_multi, file_name, duration) " +
                    "VALUES(?,?,?,?,1,?,0,?,'',?,?,?,?,?,?,?,?,1,1,?,?,?,?)",
                arrayOf<Any?>(
                    m.chatId, m.id, m.senderId, m.text, m.timeSent, m.msgType, m.filePath,
                    m.fileStatus, m.fileSize, m.quotedId, m.quotedText, m.quotedType,
                    m.latitude, m.longitude,
                    poll?.options?.joinToString(Poll.SEP).orEmpty(), if (poll?.multi == true) 1 else 0,
                    m.fileName, m.duration,
                )
            )
        }
    }

    fun isSendPending(chatId: String, msgId: String): Boolean = queryFirst(
        "SELECT send_pending FROM messages WHERE chat_id=? AND id=?", arrayOf(chatId, msgId)
    ) { it.getInt(0) != 0 } ?: false

    fun setSendPending(chatId: String, msgId: String) {
        writableDatabase.execSQL(
            "UPDATE messages SET send_pending=1 WHERE chat_id=? AND id=?",
            arrayOf(chatId, msgId)
        )
    }

    fun storedTime(chatId: String, msgId: String): Long? = queryFirst(
        "SELECT time_sent FROM messages WHERE chat_id=? AND id=?", arrayOf(chatId, msgId)
    ) { it.getLong(0) }

    fun clearSendMarks(chatId: String, msgId: String) {
        writableDatabase.execSQL(
            "UPDATE messages SET send_pending=0, send_failed=0 WHERE chat_id=? AND id=?",
            arrayOf(chatId, msgId)
        )
    }

    fun renameMessage(chatId: String, oldId: String, newId: String) = writableDatabase.transact {
        val taken = queryFirst(
            "SELECT 1 FROM messages WHERE chat_id=? AND id=? LIMIT 1", arrayOf(chatId, newId)
        ) { true } ?: false
        if (taken) {
            val slot = queryFirst(
                "SELECT rowid, time_sent, file_path, file_status, file_size, file_done " +
                    "FROM messages WHERE chat_id=? AND id=?",
                arrayOf(chatId, oldId)
            ) {
                arrayOf<Any>(
                    it.getLong(0), it.getLong(1), it.getString(2),
                    it.getInt(3), it.getLong(4), it.getInt(5)
                )
            }
            execSQL("DELETE FROM messages WHERE chat_id=? AND id=?", arrayOf(chatId, oldId))
            execSQL("DELETE FROM reactions WHERE chat_id=? AND msg_id=?", arrayOf(chatId, oldId))
            for (t in MESSAGE_SIDE_TABLES - "reactions" - "refetched") {
                execSQL(
                    "UPDATE OR IGNORE $t SET msg_id=? WHERE chat_id=? AND msg_id=?",
                    arrayOf(newId, chatId, oldId)
                )
                execSQL("DELETE FROM $t WHERE chat_id=? AND msg_id=?", arrayOf(chatId, oldId))
            }
            if (slot != null) {
                execSQL(
                    "UPDATE OR IGNORE messages SET rowid=?, time_sent=?, time_pinned=1," +
                        "file_path=CASE WHEN file_path='' THEN ? ELSE file_path END," +
                        "file_status=CASE WHEN file_path='' THEN ? ELSE file_status END," +
                        "file_done=CASE WHEN file_path='' THEN ? ELSE file_done END," +
                        "file_size=CASE WHEN file_size=0 THEN ? ELSE file_size END " +
                        "WHERE chat_id=? AND id=?",
                    arrayOf(
                        slot[0], slot[1], slot[2], slot[3], slot[5], slot[4], chatId, newId
                    )
                )
            }
            repointQuotes(chatId, oldId, newId)
            return@transact
        }
        moveMessageId(chatId, oldId, newId)
    }

    private fun SQLiteDatabase.moveMessageId(chatId: String, oldId: String, newId: String) {
        execSQL(
            "UPDATE OR IGNORE messages SET id=? WHERE chat_id=? AND id=?", arrayOf(newId, chatId, oldId)
        )
        for (t in MESSAGE_SIDE_TABLES) {
            execSQL(
                "UPDATE OR IGNORE $t SET msg_id=? WHERE chat_id=? AND msg_id=?",
                arrayOf(newId, chatId, oldId)
            )
        }
        repointQuotes(chatId, oldId, newId)
    }

    private fun SQLiteDatabase.repointQuotes(chatId: String, oldId: String, newId: String) =
        execSQL(
            "UPDATE messages SET quoted_id=? " +
                "WHERE chat_id=? AND quoted_id=? AND quoted_id!=''",
            arrayOf(newId, chatId, oldId)
        )

    fun failStalePending() {
        writableDatabase.execSQL(
            "UPDATE messages SET send_pending=0, send_failed=1, time_pinned=1 " +
                "WHERE send_pending=1 " +
                "AND NOT (chat_id LIKE 'tg:%' AND id NOT LIKE 'local:%')"
        )
    }

    fun archivedChats(): List<Pair<String, Boolean>> = queryList(
        "SELECT c.id, c.muted=0 AND EXISTS(SELECT 1 FROM messages " +
            "WHERE chat_id=c.id AND from_me=0 AND is_read=0) FROM chats c " +
            "WHERE c.archived=1 AND c.id!='status@broadcast'",
        emptyArray()
    ) { it.getString(0) to (it.getInt(1) != 0) }

    fun chats(archived: Boolean?): List<ChatRow> {
        val names = lazy { contactNames() }
        return namePreviewMentions(names, queryList(
            "SELECT c.id," +
                "COALESCE(NULLIF(c.name,''), NULLIF(ct.name,''), c.id) AS display_name," +
                "COALESCE(lm.msg_type,'') AS last_type," +
                "COALESCE(CASE WHEN lm.msg_type='music' AND lm.text='' THEN lm.file_name ELSE lm.text END,'') AS last_text," +
                "lr.emoji AS last_reaction," +
                "c.last_time," +
                "(SELECT COUNT(*) FROM messages WHERE chat_id=c.id AND from_me=0 AND is_read=0) AS unread," +
                "CASE WHEN c.id LIKE '%@g.us' OR c.id LIKE 'tg:-%' " +
                    "OR (c.id LIKE 'sg:%' AND LENGTH(" +
                    "REPLACE(REPLACE(REPLACE(c.id,'sg:',''),'PNI:',''),'pni:','')) <> 36) " +
                    "THEN 1 ELSE 0 END AS is_group," +
                "COALESCE(lm.from_me,0) AS last_from_me," +
                "COALESCE(lm.is_read,0) AS last_read," +
                "COALESCE(lm.send_failed,0) AS last_failed," +
                "COALESCE(lm.send_pending,0) AS last_pending," +
                "c.muted," +
                "EXISTS(SELECT 1 FROM revoked_messages v WHERE v.chat_id=lm.chat_id AND v.id=lm.id) AS last_deleted," +
                "lr.sender_id AS last_reactor," +
                "COALESCE(rm.msg_type,'') AS reacted_type," +
                "COALESCE(rm.text,'') AS reacted_text," +
                "COALESCE(lm.sender_id,'') AS last_sender," +
                "COALESCE(sc.name,'') AS last_sender_contact," +
                "COALESCE(lm.sender_name,'') AS last_sender_name," +
                "c.pinned " +
                "FROM chats c LEFT JOIN contacts ct ON ct.id=c.id " +
                "LEFT JOIN messages lm ON lm.rowid=(" +
                "SELECT rowid FROM messages WHERE chat_id=c.id " +
                "ORDER BY time_sent DESC, rowid DESC LIMIT 1) " +
                "LEFT JOIN contacts sc ON sc.id=lm.sender_id " +
                "LEFT JOIN reactions lr ON lr.rowid=(" +
                "SELECT r.rowid FROM reactions r WHERE r.chat_id=c.id AND (r.msg_id=lm.id OR " +
                "(r.reacted_at>lm.time_sent AND EXISTS(" +
                "SELECT 1 FROM messages WHERE chat_id=c.id AND id=r.msg_id))) " +
                "ORDER BY r.reacted_at DESC, r.rowid DESC LIMIT 1) " +
                "LEFT JOIN messages rm ON rm.chat_id=c.id AND rm.id=lr.msg_id " +
                "WHERE ${if (archived == null) "" else "c.archived=${if (archived) 1 else 0} AND "}" +
                "c.id!='status@broadcast' ORDER BY c.pinned DESC, c.last_time DESC",
            emptyArray()
        ) {
            val isGroup = it.getInt(7) != 0
            val lastType = it.getString(2)
            val event = lastType in EVENT_TYPES
            ChatRow(
                id = it.getString(0), name = it.getString(1),
                lastText = reactionPreview(
                    ctx, it.getString(4),
                    reactorName(
                        it.getString(0), chatLabel(it.getString(0), it.getString(1)),
                        isGroup, it.getString(14), names,
                    ),
                    it.getString(15), it.getString(16),
                ) ?: (if (event) eventLabel(
                    ctx, lastType, it.getString(3),
                    eventActor(
                        ctx, it.getInt(8) != 0, isGroup, it.getString(17), it.getString(0),
                        if (isGroup) senderLabel(it.getString(18), it.getString(17), it.getString(19))
                        else chatLabel(it.getString(0), it.getString(1)),
                    ),
                ) else previewLabel(
                    ctx, lastType, it.getString(3), emoji = true,
                    detail = if (lastType == "audio") it.getString(3) else "",
                )).let { text ->
                    if (it.getInt(13) != 0) ctx.getString(R.string.deleted_preview, text) else text
                },
                lastTime = it.getLong(5), unread = it.getInt(6), isGroup = isGroup,
                lastFromMe = it.getInt(8) != 0 && it.getString(4).isNullOrEmpty() && !event,
                lastRead = it.getInt(9) != 0,
                lastFailed = it.getInt(10) != 0,
                lastPending = it.getInt(11) != 0,
                muted = it.getInt(12) != 0,
                pinned = it.getInt(20) != 0,
            )
        })
    }

    private fun reactorName(
        chatId: String, chatName: String, isGroup: Boolean, senderId: String?,
        names: Lazy<Map<String, String>>,
    ): String = when {
        senderId.isNullOrEmpty() || isCountReactor(senderId) -> ""
        !isGroup && !isSelf(chatId, senderId) -> chatName
        else -> reactorLabel(chatId, names.value, senderId)
    }

    private fun isSelf(chatId: String, senderId: String): Boolean =
        senderId == Accounts.ofChat(chatId).selfId() || isSelfContact(senderId)

    fun reactorLabel(chatId: String, names: Map<String, String>, senderId: String): String {
        if (isSelf(chatId, senderId)) return ctx.getString(R.string.you)
        names[senderId]?.takeIf { it.isNotEmpty() }?.let { return it }
        return displayName(senderId).takeIf { it != senderId }.orEmpty()
    }

    private fun namePreviewMentions(
        names: Lazy<Map<String, String>>, rows: List<ChatRow>,
    ): List<ChatRow> {
        if (rows.none { hasMention(it.lastText) }) return rows
        return rows.map {
            if (hasMention(it.lastText)) it.copy(lastText = resolveMentions(it.lastText, names.value))
            else it
        }
    }

    private fun messageColumns(src: String, rowIdExpr: String) =
        "SELECT $rowIdExpr AS row_id, id, sender_id, text, from_me, time_sent, is_read, msg_type, file_id, file_path, " +
            "file_status, file_size, file_done, edited, quoted_id, quoted_text, sender_name, played, forwarded, quoted_type," +
            "latitude, longitude, send_failed, send_pending, caption_locked," +
            "EXISTS(SELECT 1 FROM revoked_messages v WHERE v.chat_id=$src.chat_id AND v.id=$src.id) AS deleted," +
            "(SELECT GROUP_CONCAT(emoji) FROM reactions r " +
            "WHERE r.chat_id=$src.chat_id AND r.msg_id=$src.id) AS reactions," +
            "CASE WHEN $src.msg_type='poll' AND $src.poll_options!='' THEN $src.poll_multi || char(1) || " +
            "COALESCE((SELECT p.closed || char(1) || p.counts FROM polls p " +
            "WHERE p.chat_id=$src.chat_id AND p.msg_id=$src.id), '0' || char(1)) || char(1) || " +
            "$src.poll_options END AS poll," +
            "CASE WHEN $src.msg_type='poll' THEN (SELECT GROUP_CONCAT(" +
            "pv.voter_id || char(2) || pv.choices, char(3)) FROM poll_votes pv " +
            "WHERE pv.chat_id=$src.chat_id AND pv.msg_id=$src.id) END AS poll_votes, file_name, duration "

    private fun fullMessage(chatId: String, it: Cursor) = MessageRow(
        rowId = it.getLong(0),
        id = it.getString(1), chatId = chatId, senderId = it.getString(2),
        text = it.getString(3), fromMe = it.getInt(4) != 0,
        timeSent = it.getLong(5), isRead = it.getInt(6) != 0,
        msgType = it.getString(7), fileId = it.getString(8),
        filePath = it.getString(9), fileStatus = it.getInt(10),
        fileSize = it.getLong(11), fileDone = it.getLong(12),
        edited = it.getInt(13) != 0,
        quotedId = it.getString(14), quotedText = it.getString(15),
        senderName = it.getString(16), played = it.getInt(17) != 0,
        forwarded = it.getInt(18) != 0, quotedType = it.getString(19),
        latitude = it.getDouble(20), longitude = it.getDouble(21),
        sendFailed = it.getInt(22) != 0,
        sendPending = it.getInt(23) != 0,
        captionLocked = it.getInt(24) != 0,
        deleted = it.getInt(25) != 0,
        reactions = it.getString(26) ?: "",
        poll = it.getString(27) ?: "",
        pollVotes = it.getString(28) ?: "",
        fileName = it.getString(29), duration = it.getInt(30),
    )

    fun setServerId(chatId: String, msgId: String, serverId: Long) = writableDatabase.execSQL(
        "UPDATE messages SET server_id=? WHERE chat_id=? AND id=? AND server_id!=?",
        arrayOf<Any>(serverId, chatId, msgId, serverId)
    )

    fun messageIdByServerId(chatId: String, serverId: Long): String? = queryFirst(
        "SELECT id FROM messages WHERE chat_id=? AND server_id=? LIMIT 1",
        arrayOf(chatId, serverId.toString())
    ) { it.getString(0) }

    fun serverIdOf(chatId: String, msgId: String): Long = queryFirst(
        "SELECT server_id FROM messages WHERE chat_id=? AND id=?", arrayOf(chatId, msgId)
    ) { it.getLong(0) } ?: 0L

    fun oldestServerId(chatId: String): Long = queryFirst(
        "SELECT MIN(server_id) FROM messages WHERE chat_id=? AND server_id>0", arrayOf(chatId)
    ) { it.getLong(0) } ?: 0L

    fun replaceCountReactions(chatId: String, msgId: String, counts: List<Pair<String, Int>>): Boolean =
        writableDatabase.let { w ->
            val before = queryList(
                "SELECT sender_id, emoji FROM reactions WHERE chat_id=? AND msg_id=? AND sender_id LIKE '$COUNT_REACTOR%'",
                arrayOf(chatId, msgId)
            ) { it.getString(0) to it.getString(1) }.toSet()
            val after = counts.map { (emoji, n) -> "$COUNT_REACTOR$emoji" to if (n > 1) "$emoji$n" else emoji }.toSet()
            if (before == after) return@let false
            w.transact {
                execSQL(
                    "DELETE FROM reactions WHERE chat_id=? AND msg_id=? AND sender_id LIKE '$COUNT_REACTOR%'",
                    arrayOf(chatId, msgId)
                )
                for ((sender, label) in after) execSQL(
                    "INSERT OR REPLACE INTO reactions(chat_id, msg_id, sender_id, emoji, reacted_at) VALUES(?,?,?,?,0)",
                    arrayOf<Any>(chatId, msgId, sender, label)
                )
            }
            true
        }

    fun addSticker(path: String) {
        val now = System.currentTimeMillis()
        writableDatabase.execSQL(
            "INSERT INTO stickers(path, added_at, last_used) VALUES(?,?,?) " +
                "ON CONFLICT(path) DO UPDATE SET last_used=excluded.last_used",
            arrayOf<Any>(path, now, now)
        )
    }

    fun touchSticker(path: String) = writableDatabase.execSQL(
        "UPDATE stickers SET last_used=? WHERE path=?", arrayOf<Any>(System.currentTimeMillis(), path)
    )

    fun setStickerFavorite(path: String, favorite: Boolean) = writableDatabase.execSQL(
        "UPDATE stickers SET favorite=? WHERE path=?", arrayOf<Any>(if (favorite) 1 else 0, path)
    )

    fun removeSticker(path: String) =
        writableDatabase.execSQL("DELETE FROM stickers WHERE path=?", arrayOf(path))

    fun stickers(): List<StickerRow> = queryList(
        "SELECT path, favorite FROM stickers ORDER BY favorite DESC, last_used DESC", null
    ) { StickerRow(it.getString(0), it.getInt(1) != 0) }

    fun setPollOptions(chatId: String, msgId: String, options: List<String>, multi: Boolean) =
        writableDatabase.execSQL(
            "UPDATE messages SET poll_options=?, poll_multi=? WHERE chat_id=? AND id=?",
            arrayOf<Any>(options.joinToString(Poll.SEP), if (multi) 1 else 0, chatId, msgId)
        )

    fun pollOptions(chatId: String, msgId: String): List<String>? = queryFirst(
        "SELECT poll_options FROM messages WHERE chat_id=? AND id=? AND poll_options!=''",
        arrayOf(chatId, msgId)
    ) { it.getString(0).split(Poll.SEP) }

    fun closePoll(chatId: String, msgId: String) = writableDatabase.execSQL(
        "INSERT INTO polls(chat_id, msg_id, closed) VALUES(?,?,1) " +
            "ON CONFLICT(chat_id, msg_id) DO UPDATE SET closed=1",
        arrayOf(chatId, msgId)
    )

    fun storeServedPoll(
        chatId: String, msgId: String, options: List<String>, multi: Boolean,
        counts: List<Int>, closed: Boolean, voterId: String, chosen: List<Int>,
    ) = writableDatabase.transact {
        execSQL(
            "UPDATE messages SET poll_options=?, poll_multi=? WHERE chat_id=? AND id=?",
            arrayOf<Any>(options.joinToString(Poll.SEP), if (multi) 1 else 0, chatId, msgId)
        )
        execSQL(
            "INSERT INTO polls(chat_id, msg_id, counts, closed) VALUES(?,?,?,?) " +
                "ON CONFLICT(chat_id, msg_id) DO UPDATE SET counts=excluded.counts, closed=excluded.closed",
            arrayOf<Any>(chatId, msgId, counts.joinToString(","), if (closed) 1 else 0)
        )
        if (voterId.isNotEmpty()) execSQL(
            "INSERT OR REPLACE INTO poll_votes(chat_id, msg_id, voter_id, choices, voted_at) VALUES(?,?,?,?,?)",
            arrayOf<Any>(chatId, msgId, voterId, chosen.joinToString(","), System.currentTimeMillis() / 1000)
        )
    }

    fun resolvePollHashes(chatId: String, msgId: String, options: List<String>) {
        val pending = queryList(
            "SELECT voter_id, choices FROM poll_votes WHERE chat_id=? AND msg_id=? AND choices LIKE '%h%'",
            arrayOf(chatId, msgId)
        ) { it.getString(0) to it.getString(1) }
        for ((voter, choices) in pending) writableDatabase.execSQL(
            "UPDATE poll_votes SET choices=? WHERE chat_id=? AND msg_id=? AND voter_id=?",
            arrayOf(Poll.resolveChoices(options, choices), chatId, msgId, voter)
        )
    }

    fun pollVoteStamp(chatId: String, msgId: String, voterId: String): Long = queryFirst(
        "SELECT voted_at FROM poll_votes WHERE chat_id=? AND msg_id=? AND voter_id=?",
        arrayOf(chatId, msgId, voterId)
    ) { it.getLong(0) } ?: 0L

    fun upsertPollVote(chatId: String, msgId: String, voterId: String, choices: String, votedAt: Long) {
        writableDatabase.execSQL(
            "INSERT INTO poll_votes(chat_id, msg_id, voter_id, choices, voted_at) VALUES(?,?,?,?,?) " +
                "ON CONFLICT(chat_id, msg_id, voter_id) DO UPDATE SET " +
                "choices=excluded.choices, voted_at=excluded.voted_at " +
                "WHERE excluded.voted_at>=poll_votes.voted_at",
            arrayOf<Any>(chatId, msgId, voterId, choices, votedAt)
        )
    }

    fun messagesByIds(chatId: String, ids: Collection<String>): List<MessageRow> {
        if (ids.isEmpty()) return emptyList()
        val holes = ids.joinToString(",") { "?" }
        return queryList(
            messageColumns("messages", "messages.rowid") + "FROM messages WHERE chat_id=? AND id IN ($holes)",
            (listOf(chatId) + ids).toTypedArray()
        ) { fullMessage(chatId, it) }
    }

    fun messages(chatId: String, limit: Int = 500): List<MessageRow> = queryList(
        messageColumns("m", "m.rid") + "FROM " +
            "(SELECT rowid AS rid, * FROM messages WHERE chat_id=? ORDER BY time_sent DESC, rowid DESC LIMIT ?) m " +
            "ORDER BY time_sent ASC, rid ASC",
        arrayOf(chatId, limit.toString())
    ) { fullMessage(chatId, it) }

    fun chatImages(chatId: String): List<MessageRow> = queryList(
        "SELECT id, sender_id, from_me, time_sent, file_id, file_path, file_status, msg_type " +
            "FROM messages WHERE chat_id=? AND msg_type IN ('image','sticker') " +
            "ORDER BY time_sent ASC, rowid ASC",
        arrayOf(chatId)
    ) {
        MessageRow(
            id = it.getString(0), chatId = chatId, senderId = it.getString(1),
            text = "", fromMe = it.getInt(2) != 0, timeSent = it.getLong(3),
            isRead = true, msgType = it.getString(7), fileId = it.getString(4),
            filePath = it.getString(5), fileStatus = it.getInt(6),
        )
    }

    fun savedPeople(): List<Pair<String, String>> = queryList(
        "SELECT id, name FROM contacts WHERE is_self=0 AND is_group=0 AND is_saved=1 AND name!='' " +
            "ORDER BY name COLLATE NOCASE",
        null
    ) { it.getString(0) to it.getString(1) }

    fun searchContacts(query: String, limit: Int = 60): List<ChatRow> {
        val folded = Search.fold(query)
        if (folded.isEmpty()) return emptyList()
        val out = ArrayList<ChatRow>(limit)
        val bestAt = HashMap<String, Int>()
        val bestRank = HashMap<String, Int>()
        readableDatabase.rawQuery(
            "SELECT c.id, c.name, c.phone, c.is_group, " +
                "EXISTS(SELECT 1 FROM chats ch WHERE ch.id=c.id) FROM contacts c " +
                "WHERE c.is_self=0 AND (c.is_saved=1 OR c.is_group=1) " +
                "ORDER BY c.name COLLATE NOCASE",
            null
        ).use { c ->
            while (c.moveToNext() && out.size < limit) {
                val id = c.getString(0)
                val name = c.getString(1)
                val phone = c.getString(2)
                val isGroup = c.getInt(3) != 0
                if (!Search.contains(name, folded) && !Search.contains(phone, folded) &&
                    !Search.contains(id, folded)
                ) {
                    continue
                }
                val row = ChatRow(
                    id = id, name = name,
                    lastText = if (phone.isNotEmpty()) "+$phone" else "",
                    lastTime = 0, unread = 0, isGroup = isGroup
                )
                if (isGroup || phone.isEmpty()) {
                    out.add(row)
                    continue
                }
                val key = Accounts.ofChat(id).proto + " " + phone
                val rank = (if (c.getInt(4) != 0) 2 else 0) + (if (Signal.isPniId(id)) 0 else 1)
                val at = bestAt[key]
                if (at == null) {
                    bestAt[key] = out.size
                    bestRank[key] = rank
                    out.add(row)
                } else if (rank > (bestRank[key] ?: 0)) {
                    bestRank[key] = rank
                    out[at] = row
                }
            }
        }
        out.sortWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })
        return out
    }


    fun nextAudioMessage(chatId: String, afterMsgId: String): MessageRow? {
        val after = queryFirst(
            "SELECT time_sent, rowid FROM messages WHERE chat_id=? AND id=? AND msg_type='audio'",
            arrayOf(chatId, afterMsgId)
        ) { Pair(it.getLong(0), it.getLong(1)) } ?: return null
        return queryFirst(
            "SELECT id, sender_id, file_id, file_path, file_status, from_me FROM messages " +
                "WHERE chat_id=? AND msg_type='audio' AND (time_sent, rowid) > (?, ?) " +
                "ORDER BY time_sent ASC, rowid ASC LIMIT 1",
            arrayOf(chatId, after.first.toString(), after.second.toString())
        ) {
            MessageRow(
                id = it.getString(0), chatId = chatId, senderId = it.getString(1),
                text = "", fromMe = it.getInt(5) != 0, timeSent = 0, isRead = false,
                msgType = "audio", fileId = it.getString(2),
                filePath = it.getString(3), fileStatus = it.getInt(4)
            )
        }
    }

    fun oldestMessage(chatId: String): MessageRow? =
        oneMessage(chatId, "time_sent>0 AND $REMOTE_ONLY", "time_sent ASC")

    fun newestSentMessage(chatId: String): MessageRow? = oneMessage(
        chatId,
        "time_sent>0 AND $REMOTE_ONLY AND send_pending=0 AND send_failed=0 AND id NOT LIKE 'local:%' " +
            "AND msg_type NOT IN (${EVENT_TYPES.joinToString(",") { "'$it'" }})",
        "time_sent DESC, rowid DESC",
    )

    fun newestMessage(chatId: String): MessageRow? =
        oneMessage(chatId, "time_sent>0 AND $REMOTE_ONLY", "time_sent DESC, rowid DESC")

    fun messageCount(chatId: String): Int = queryFirst(
        "SELECT COUNT(*) FROM messages WHERE chat_id=?", arrayOf(chatId)
    ) { it.getInt(0) } ?: 0

    class MsgRef(val id: String, val senderId: String, val fromMe: Boolean, val ts: Long)

    class Gap(val chatId: String, val anchor: MsgRef, val floor: Long, val resumes: Int)

    fun saveAnchor(chatId: String, a: MsgRef) = writableDatabase.execSQL(
        "INSERT INTO wa_anchors(chat_id, msg_id, sender_id, from_me, ts) VALUES(?,?,?,?,?) " +
            "ON CONFLICT(chat_id) DO UPDATE SET msg_id=excluded.msg_id, sender_id=excluded.sender_id, " +
            "from_me=excluded.from_me, ts=excluded.ts WHERE excluded.ts>wa_anchors.ts",
        arrayOf<Any?>(chatId, a.id, a.senderId, if (a.fromMe) 1 else 0, a.ts)
    )

    fun anchor(chatId: String): MsgRef? = queryFirst(
        "SELECT msg_id, sender_id, from_me, ts FROM wa_anchors WHERE chat_id=?", arrayOf(chatId)
    ) { MsgRef(it.getString(0), it.getString(1), it.getInt(2) != 0, it.getLong(3)) }

    fun newestTime(chatId: String): Long = queryFirst(
        "SELECT COALESCE(max(time_sent),0) FROM messages WHERE chat_id=?", arrayOf(chatId)
    ) { it.getLong(0) } ?: 0

    class Behind(val chatId: String, val newest: Long, val lastTime: Long)

    private fun behindQuery(where: String) =
        "SELECT id, newest, last_time FROM (SELECT c.id, c.last_time, " +
            "COALESCE((SELECT max(time_sent) FROM messages WHERE chat_id=c.id),0) AS newest " +
            "FROM chats c WHERE $where) WHERE last_time>newest+60"

    fun behindFloor(chatId: String): Long? =
        queryFirst(behindQuery("c.id=?"), arrayOf(chatId)) { it.getLong(1) }

    fun behindChats(): List<Behind> = queryList(
        behindQuery(
            "c.id NOT LIKE 'tg:%' AND c.id NOT LIKE 'sg:%' AND c.id NOT LIKE '%@newsletter' " +
                "AND c.id!='status@broadcast'"
        ),
        null
    ) { Behind(it.getString(0), it.getLong(1), it.getLong(2)) }

    fun openGap(chatId: String, a: MsgRef, floor: Long) = writableDatabase.execSQL(
        "INSERT INTO wa_gaps(chat_id, msg_id, sender_id, from_me, ts, floor) VALUES(?,?,?,?,?,?) " +
            "ON CONFLICT(chat_id) DO UPDATE SET floor=min(floor, excluded.floor), resumes=0, " +
            "msg_id=CASE WHEN excluded.ts>ts THEN excluded.msg_id ELSE msg_id END, " +
            "sender_id=CASE WHEN excluded.ts>ts THEN excluded.sender_id ELSE sender_id END, " +
            "from_me=CASE WHEN excluded.ts>ts THEN excluded.from_me ELSE from_me END, " +
            "ts=max(ts, excluded.ts)",
        arrayOf<Any?>(chatId, a.id, a.senderId, if (a.fromMe) 1 else 0, a.ts, floor)
    )

    fun gap(chatId: String): Gap? = queryFirst(
        "SELECT msg_id, sender_id, from_me, ts, floor, resumes FROM wa_gaps WHERE chat_id=?", arrayOf(chatId)
    ) { Gap(chatId, MsgRef(it.getString(0), it.getString(1), it.getInt(2) != 0, it.getLong(3)), it.getLong(4), it.getInt(5)) }

    fun gaps(): List<Gap> = queryList(
        "SELECT chat_id, msg_id, sender_id, from_me, ts, floor, resumes FROM wa_gaps", null
    ) { Gap(it.getString(0), MsgRef(it.getString(1), it.getString(2), it.getInt(3) != 0, it.getLong(4)), it.getLong(5), it.getInt(6)) }

    fun moveGap(chatId: String, a: MsgRef) = writableDatabase.execSQL(
        "UPDATE wa_gaps SET msg_id=?, sender_id=?, from_me=?, ts=? WHERE chat_id=?",
        arrayOf<Any?>(a.id, a.senderId, if (a.fromMe) 1 else 0, a.ts, chatId)
    )

    fun resumeGap(chatId: String) =
        writableDatabase.execSQL("UPDATE wa_gaps SET resumes=resumes+1 WHERE chat_id=?", arrayOf(chatId))

    fun closeGap(chatId: String) =
        writableDatabase.execSQL("DELETE FROM wa_gaps WHERE chat_id=?", arrayOf(chatId))

    fun setWaveform(chatId: String, msgId: String, bars: ByteArray): Boolean =
        writableDatabase.compileStatement(
            "INSERT INTO waveforms(chat_id, msg_id, bars) VALUES(?,?,?) " +
                "ON CONFLICT(chat_id, msg_id) DO UPDATE SET bars=excluded.bars WHERE bars!=excluded.bars"
        ).use { stmt ->
            stmt.bindString(1, chatId)
            stmt.bindString(2, msgId)
            stmt.bindBlob(3, bars)
            stmt.executeUpdateDelete() > 0
        }

    fun addWaveform(chatId: String, msgId: String, bars: ByteArray) = writableDatabase.execSQL(
        "INSERT OR IGNORE INTO waveforms(chat_id, msg_id, bars) VALUES(?,?,?)", arrayOf<Any?>(chatId, msgId, bars)
    )

    fun waveform(chatId: String, msgId: String): ByteArray? = queryFirst(
        "SELECT bars FROM waveforms WHERE chat_id=? AND msg_id=?", arrayOf(chatId, msgId)
    ) { it.getBlob(0) }

    fun storedType(chatId: String, msgId: String): String? = queryFirst(
        "SELECT msg_type FROM messages WHERE chat_id=? AND id=? LIMIT 1", arrayOf(chatId, msgId)
    ) { it.getString(0) }

    fun storedIds(chatId: String, ids: List<String>): Set<String> = ids.chunked(900).flatMapTo(HashSet()) { part ->
        queryList(
            "SELECT id FROM messages WHERE chat_id=? AND id IN (${part.joinToString(",") { "?" }})",
            arrayOf(chatId) + part
        ) { it.getString(0) }
    }

    fun hasMessage(chatId: String, msgId: String): Boolean = queryFirst(
        "SELECT 1 FROM messages WHERE chat_id=? AND id=? LIMIT 1", arrayOf(chatId, msgId)
    ) { true } ?: false

    fun messageDepth(chatId: String, msgId: String): Int {
        val at = queryFirst(
            "SELECT time_sent, rowid FROM messages WHERE chat_id=? AND id=? LIMIT 1",
            arrayOf(chatId, msgId)
        ) { Pair(it.getLong(0), it.getLong(1)) } ?: return 0
        return queryFirst(
            "SELECT COUNT(*) FROM messages WHERE chat_id=? AND " +
                "(time_sent > ? OR (time_sent = ? AND rowid >= ?))",
            arrayOf(chatId, at.first.toString(), at.first.toString(), at.second.toString())
        ) { it.getInt(0) } ?: 0
    }

    fun displayName(chatId: String): String {
        queryFirst(
            "SELECT COALESCE(NULLIF(c.name,''), NULLIF(ct.name,'')) FROM chats c " +
                "LEFT JOIN contacts ct ON ct.id=c.id WHERE c.id=?",
            arrayOf(chatId)
        ) { if (it.isNull(0)) null else it.getString(0) }?.let { return it }
        contactName(chatId)?.takeIf { it.isNotEmpty() }?.let { return it }
        return if (chatId.contains("@")) phoneLabel(chatId) else chatId
    }

    fun contactNames(): Map<String, String> =
        queryList("SELECT id, name FROM contacts", null) { it.getString(0) to it.getString(1) }.toMap()

    fun contactName(id: String): String? = queryFirst(
        "SELECT name FROM contacts WHERE id=?", arrayOf(id)
    ) { if (it.isNull(0)) null else it.getString(0) }

    fun linkPreview(url: String): LinkPreview.Row? = queryFirst(
        "SELECT site, title, description, image_path, image_url, status, fetched_at " +
            "FROM link_previews WHERE url=?",
        arrayOf(url)
    ) {
        val hasPreview = it.getInt(5) == 1
        val age = System.currentTimeMillis() / 1000 - it.getLong(6)
        if (!hasPreview && age > NEGATIVE_TTL_SECONDS) return@queryFirst null
        LinkPreview.Row(
            url = url, site = it.getString(0), title = it.getString(1),
            description = it.getString(2), imagePath = it.getString(3),
            imageUrl = it.getString(4), hasPreview = hasPreview,
        )
    }

    fun putLinkPreview(row: LinkPreview.Row) {
        writableDatabase.execSQL(
            "INSERT INTO link_previews(url, site, title, description, image_path, image_url, status, fetched_at) " +
                "VALUES(?,?,?,?,?,?,?,?) ON CONFLICT(url) DO UPDATE SET " +
                "site=excluded.site, title=excluded.title, description=excluded.description," +
                "image_path=excluded.image_path, image_url=excluded.image_url," +
                "status=excluded.status, fetched_at=excluded.fetched_at",
            arrayOf<Any?>(
                row.url, row.site, row.title, row.description, row.imagePath, row.imageUrl,
                if (row.hasPreview) 1 else 2, System.currentTimeMillis() / 1000
            )
        )
    }

    fun contactPhone(id: String): String = queryFirst(
        "SELECT phone FROM contacts WHERE id=?", arrayOf(id)
    ) { if (it.isNull(0)) "" else it.getString(0) } ?: ""
}

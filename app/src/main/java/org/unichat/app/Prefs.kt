package org.unichat.app

import android.content.Context
import androidx.appcompat.app.AppCompatDelegate

object Prefs {
    private const val FILE = "unichat_prefs"
    private const val KEY_NIGHT = "night_mode"
    private const val KEY_FONT = "font_scale"
    private const val KEY_TG_LINKED = "tg_linked"
    private const val KEY_TG_SELF = "tg_self_id"
    private const val KEY_COMPLETE = "hist_done_"
    private const val KEY_DRAFT = "draft_"
    private const val KEY_REPLY = "reply_"
    private const val KEY_TG_SEND_PERMS = "tg_send_perms_"
    private const val KEY_PROTO_ENABLED = "proto_enabled_"
    private const val KEY_SG_DISCOVERABLE = "sg_discoverable"
    private const val KEY_SG_READ_RECEIPTS = "sg_read_receipts"
    private const val KEY_SG_CONTACTS_RESTORED = "sg_contacts_restored"
    const val JOB_WA_GIFS = "wa_gifs_typed"
    const val JOB_MUSIC = "music_typed"
    const val JOB_TG_MUSIC = "tg_music_typed"

    const val FONT_MIN = 0.8f
    const val FONT_MAX = 1.6f

    private fun prefs(ctx: Context) =
        ctx.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun nightMode(ctx: Context): Int =
        prefs(ctx).getInt(KEY_NIGHT, AppCompatDelegate.MODE_NIGHT_YES)

    fun setNightMode(ctx: Context, mode: Int) =
        prefs(ctx).edit().putInt(KEY_NIGHT, mode).apply()

    fun fontScale(ctx: Context): Float =
        prefs(ctx).getFloat(KEY_FONT, 1.1f).coerceIn(FONT_MIN, FONT_MAX)

    fun setFontScale(ctx: Context, scale: Float) =
        prefs(ctx).edit().putFloat(KEY_FONT, scale.coerceIn(FONT_MIN, FONT_MAX)).apply()

    fun historyComplete(ctx: Context, chatId: String): Boolean =
        prefs(ctx).getBoolean(KEY_COMPLETE + chatId, false)

    fun setHistoryComplete(ctx: Context, chatId: String) =
        prefs(ctx).edit().putBoolean(KEY_COMPLETE + chatId, true).apply()

    fun clearHistoryComplete(ctx: Context, chatId: String) {
        prefs(ctx).edit().remove(KEY_COMPLETE + chatId).apply()
    }

    fun clearChatPrefsWhere(ctx: Context, matches: (String) -> Boolean) {
        val p = prefs(ctx)
        val e = p.edit()
        for (key in p.all.keys) {
            for (prefix in arrayOf(KEY_COMPLETE, KEY_DRAFT, KEY_REPLY, KEY_TG_SEND_PERMS)) {
                if (key.startsWith(prefix) && matches(key.removePrefix(prefix))) e.remove(key)
            }
        }
        e.apply()
    }

    fun draft(ctx: Context, chatId: String): String =
        prefs(ctx).getString(KEY_DRAFT + chatId, "").orEmpty()

    fun setDraft(ctx: Context, chatId: String, text: String) {
        val e = prefs(ctx).edit()
        if (text.isBlank()) e.remove(KEY_DRAFT + chatId)
        else e.putString(KEY_DRAFT + chatId, text)
        e.apply()
    }

    fun replyTo(ctx: Context, chatId: String): String =
        prefs(ctx).getString(KEY_REPLY + chatId, "").orEmpty()

    fun setReplyTo(ctx: Context, chatId: String, msgId: String) {
        val e = prefs(ctx).edit()
        if (msgId.isEmpty()) e.remove(KEY_REPLY + chatId) else e.putString(KEY_REPLY + chatId, msgId)
        e.apply()
    }

    fun tgSelfId(ctx: Context): Long = prefs(ctx).getLong(KEY_TG_SELF, 0L)

    fun setTgSelfId(ctx: Context, id: Long) =
        prefs(ctx).edit().putLong(KEY_TG_SELF, id).apply()

    fun fullSynced(ctx: Context, proto: String): Set<String> =
        prefs(ctx).getStringSet("full_synced_$proto", null).orEmpty()

    fun setFullSynced(ctx: Context, proto: String, chatIds: Set<String>) =
        prefs(ctx).edit().putStringSet("full_synced_$proto", chatIds.toSet()).apply()

    fun tgSendPerms(ctx: Context, chatId: String): String? =
        prefs(ctx).getString(KEY_TG_SEND_PERMS + chatId, null)

    fun setTgSendPerms(ctx: Context, chatId: String, json: String) =
        prefs(ctx).edit().putString(KEY_TG_SEND_PERMS + chatId, json).apply()

    const val AUTOPLAY_VOICE = "autoplay_voice"
    const val NOTIFY_MESSAGES = "notify_messages"
    const val NOTIFY_SHOW_SENDER = "notify_show_sender"
    const val NOTIFY_SHOW_PREVIEW = "notify_show_preview"

    fun flag(ctx: Context, key: String): Boolean = prefs(ctx).getBoolean(key, true)

    fun setFlag(ctx: Context, key: String, on: Boolean) =
        prefs(ctx).edit().putBoolean(key, on).apply()

    fun showChannels(ctx: Context): Boolean = prefs(ctx).getBoolean("show_channels", true)

    fun setShowChannels(ctx: Context, show: Boolean) =
        prefs(ctx).edit().putBoolean("show_channels", show).apply()

    fun protoEnabled(ctx: Context, proto: String): Boolean =
        prefs(ctx).getBoolean(KEY_PROTO_ENABLED + proto, true)

    fun setProtoEnabled(ctx: Context, proto: String, enabled: Boolean) =
        prefs(ctx).edit().putBoolean(KEY_PROTO_ENABLED + proto, enabled).apply()

    fun clearProtoEnabled(ctx: Context, proto: String) =
        prefs(ctx).edit().remove(KEY_PROTO_ENABLED + proto).apply()

    fun sgDiscoverable(ctx: Context): Boolean =
        prefs(ctx).getBoolean(KEY_SG_DISCOVERABLE, true)

    fun setSgDiscoverable(ctx: Context, on: Boolean) =
        prefs(ctx).edit().putBoolean(KEY_SG_DISCOVERABLE, on).apply()

    fun sgReadReceipts(ctx: Context): Boolean =
        prefs(ctx).getBoolean(KEY_SG_READ_RECEIPTS, true)

    fun setSgReadReceipts(ctx: Context, on: Boolean) =
        prefs(ctx).edit().putBoolean(KEY_SG_READ_RECEIPTS, on).apply()

    fun sgContactsRestored(ctx: Context): Boolean =
        prefs(ctx).getBoolean(KEY_SG_CONTACTS_RESTORED, false)

    fun setSgContactsRestored(ctx: Context, done: Boolean) =
        prefs(ctx).edit().putBoolean(KEY_SG_CONTACTS_RESTORED, done).apply()

    fun jobDone(ctx: Context, key: String): Boolean = prefs(ctx).getBoolean(key, false)

    fun setJobDone(ctx: Context, key: String) = prefs(ctx).edit().putBoolean(key, true).apply()

    fun tgLinked(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_TG_LINKED, false)

    fun setTgLinked(ctx: Context, linked: Boolean) =
        prefs(ctx).edit().putBoolean(KEY_TG_LINKED, linked).apply()
}

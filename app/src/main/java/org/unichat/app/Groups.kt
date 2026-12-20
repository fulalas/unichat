package org.unichat.app

import org.json.JSONObject

data class GroupMember(
    val id: String,
    val chatId: String,
    val name: String,
    val admin: Boolean,
    val owner: Boolean,
)

data class GroupDetails(
    val name: String,
    val description: String,
    val members: List<GroupMember>,
    val selfAdmin: Boolean,
    val announce: Boolean,
    val locked: Boolean,
)

enum class MemberChange(val wire: String) { ADD("add"), REMOVE("remove"), PROMOTE("promote"), DEMOTE("demote") }

enum class GroupFlag(val wire: String) { ANNOUNCE("announce"), LOCKED("locked") }

data class GroupLink(val title: String, val members: Int)

sealed interface JoinResult {
    data class Joined(val chatId: String) : JoinResult
    data object Requested : JoinResult
    data object Failed : JoinResult

    companion object {
        fun of(chatId: String): JoinResult = if (chatId.isEmpty()) Failed else Joined(chatId)
    }
}

object Groups {
    fun failedIds(raw: String): List<String>? =
        if (raw == "error") null else raw.split(',').filter { it.isNotEmpty() }

    fun linkInfo(raw: String): GroupLink? =
        if (raw.isEmpty()) null
        else GroupLink(raw.substringBefore('\n'), raw.substringAfter('\n', "0").toIntOrNull() ?: 0)

    fun parse(json: String, nameOf: (String, String) -> String): GroupDetails? {
        if (json.isEmpty()) return null
        val o = runCatching { JSONObject(json) }.getOrNull() ?: return null
        val arr = o.optJSONArray("members")
        val members = ArrayList<GroupMember>()
        if (arr != null) for (i in 0 until arr.length()) {
            val m = arr.optJSONObject(i) ?: continue
            val id = m.optString("id")
            val chat = m.optString("chat").ifEmpty { id }
            members.add(
                GroupMember(id, chat, nameOf(chat, id), m.optBoolean("admin"), m.optBoolean("owner"))
            )
        }
        return GroupDetails(
            o.optString("name"), o.optString("description"), sorted(members),
            o.optBoolean("selfAdmin"), o.optBoolean("announce"), o.optBoolean("locked"),
        )
    }

    fun sorted(members: List<GroupMember>): List<GroupMember> =
        members.sortedWith(compareBy({ !it.owner }, { !it.admin }, { it.name.lowercase() }))

    private val LINK_PATTERNS = listOf(
        Regex("""https?://chat\.whatsapp\.com/[A-Za-z0-9]+""") to ProtoPicker.WA,
        Regex("""https?://(www\.)?whatsapp\.com/channel/[A-Za-z0-9]+/?""") to ProtoPicker.WA,
        Regex("""https?://t\.me/[A-Za-z][A-Za-z0-9_]{3,}/?""") to ProtoPicker.TG,
        Regex("""https?://t\.me/(\+|joinchat/)[A-Za-z0-9_-]+""") to ProtoPicker.TG,
    )

    fun inviteLinkProto(url: String): String? =
        LINK_PATTERNS.firstOrNull { it.first.matches(url.trim()) }?.second
}

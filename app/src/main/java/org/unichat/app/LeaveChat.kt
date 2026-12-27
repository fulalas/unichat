package org.unichat.app

import android.content.Context
import android.widget.TextView
import androidx.appcompat.app.AlertDialog

fun leaveLabel(chatIds: List<String>): Int =
    if (chatIds.all { Bridge.isChannel(it) }) R.string.unfollow_channel else R.string.leave_chat

private fun leavesTgGroup(id: String) = Tg.isTgId(id) && isGroupId(id) && !Bridge.db.hasLeft(id)

fun deleteChatDialog(ctx: Context, ids: List<String>, onConfirm: () -> Unit): AlertDialog {
    val deleteMedia = booleanArrayOf(true)
    val title =
        if (ids.size == 1) ctx.getString(R.string.delete_chat_with_title, chatLabel(ids[0], Bridge.db.displayName(ids[0])))
        else ctx.getString(R.string.delete_chats_title, ids.size)
    val dialog = AlertDialog.Builder(ctx)
        .setTitle(title)
        .setMultiChoiceItems(
            arrayOf(ctx.getString(R.string.delete_chat_media)), deleteMedia
        ) { _, _, isChecked -> deleteMedia[0] = isChecked }
        .setNegativeButton(android.R.string.cancel, null)
        .setPositiveButton(R.string.delete_chat) { _, _ ->
            for (id in ids) Bridge.deleteChat(id, deleteMedia[0])
            onConfirm()
        }
        .show()
    if (ids.any { leavesTgGroup(it) }) {
        val pad = (24 * ctx.resources.displayMetrics.density).toInt()
        val note = TextView(ctx).apply {
            setText(R.string.delete_chat_tg_note)
            setTextColor(ctx.getColor(R.color.text_secondary))
            textSize = 14f
            setPadding(pad, pad / 3, pad, 0)
        }
        dialog.listView?.addFooterView(note, null, false)
    }
    return dialog
}

fun leaveChatDialog(
    ctx: Context,
    ids: List<String>,
    onConfirm: (deleted: Boolean) -> Unit,
): AlertDialog {
    val title = when {
        ids.size > 1 && ids.all { Bridge.isChannel(it) } ->
            ctx.resources.getQuantityString(R.plurals.unfollow_channels_title, ids.size, ids.size)
        ids.size > 1 -> ctx.getString(R.string.leave_chats_title, ids.size)
        else -> ctx.getString(
            if (Bridge.isChannel(ids[0])) R.string.unfollow_title else R.string.leave_chat_title,
            chatLabel(ids[0], Bridge.db.displayName(ids[0])),
        )
    }
    val checks = booleanArrayOf(true, true)
    return AlertDialog.Builder(ctx)
        .setTitle(title)
        .setMultiChoiceItems(
            arrayOf(ctx.getString(R.string.leave_also_delete), ctx.getString(R.string.delete_chat_media)),
            checks.copyOf(),
        ) { d, which, isChecked ->
            val list = (d as AlertDialog).listView
            if (which == 1 && !checks[0]) {
                list.setItemChecked(1, checks[1])
                return@setMultiChoiceItems
            }
            checks[which] = isChecked
            if (which == 0) list.getChildAt(1 - list.firstVisiblePosition)?.isEnabled = isChecked
        }
        .setNegativeButton(android.R.string.cancel, null)
        .setPositiveButton(leaveLabel(ids)) { _, _ ->
            for (id in ids) Bridge.leaveChat(id, checks[0], checks[0] && checks[1])
            onConfirm(checks[0])
        }
        .show()
}

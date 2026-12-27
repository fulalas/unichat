package org.unichat.app

import android.app.Activity
import android.content.Intent
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AlertDialog

private fun Activity.alive() = !isFinishing && !isDestroyed

internal fun <T> Activity.runGroupOp(work: () -> T, done: (T?) -> Unit) = Io.lookup.execute {
    val result = runCatching(work).getOrNull()
    runOnUiThread { if (alive()) done(result) }
}

internal fun groupCandidates(proto: String, exclude: Set<String>): List<Pair<String, String>> {
    val self = Accounts.of(proto).selfId()
    fun fits(id: String) = id !in exclude && id != self && !isGroupId(id) && !isNewsletterId(id) &&
        Accounts.ofChat(id).proto == proto && Bridge.canAddToGroup(proto, id)
    return (Bridge.visibleChats().map { it.id to it.displayLabel() } + Bridge.db.savedPeople())
        .filter { fits(it.first) }
        .distinctBy { it.first }
}

internal fun Activity.pickGroupMembers(
    proto: String, exclude: Set<String>, titleRes: Int, onPick: (List<String>) -> Unit,
) {
    runGroupOp({ groupCandidates(proto, exclude) }) { people ->
        if (people.isNullOrEmpty()) {
            Toast.makeText(this, R.string.group_no_contacts, Toast.LENGTH_SHORT).show()
            return@runGroupOp
        }
        showTargetPicker(
            titleRes, people.map { it.second }, people.map { it.first }, confirmRes = android.R.string.ok,
        ) { onPick(it) }
    }
}

internal fun Activity.actionsDialog(
    actions: List<Pair<String, () -> Unit>>,
    title: CharSequence? = null,
    customTitle: android.view.View? = null,
    cancellable: Boolean = false,
    onChosen: () -> Unit = {},
): AlertDialog.Builder = AlertDialog.Builder(this).apply {
    if (customTitle != null) setCustomTitle(customTitle) else if (title != null) setTitle(title)
    setItems(actions.map { it.first }.toTypedArray()) { _, which ->
        actions[which].second()
        onChosen()
    }
    if (cancellable) setNegativeButton(android.R.string.cancel, null)
}

internal fun Activity.showActions(
    actions: List<Pair<Int, () -> Unit>>, title: CharSequence? = null, customTitle: android.view.View? = null,
) {
    actionsDialog(actions.map { getString(it.first) to it.second }, title, customTitle).show()
}

internal fun Activity.confirm(title: CharSequence, message: CharSequence?, buttonRes: Int, onOk: () -> Unit): AlertDialog =
    AlertDialog.Builder(this)
        .setTitle(title)
        .apply { if (message != null) setMessage(message) }
        .setPositiveButton(buttonRes) { _, _ -> onOk() }
        .setNegativeButton(android.R.string.cancel, null)
        .show()

internal fun Activity.shareVia(fill: Intent.() -> Unit) =
    startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply(fill), getString(R.string.share)))

internal fun Activity.shareText(text: String) = shareVia {
    type = "text/plain"
    putExtra(Intent.EXTRA_TEXT, text)
}

internal fun Activity.shareFile(file: java.io.File, fallbackMime: String, caption: String = ""): Boolean {
    val (uri, mime) = providedFile(file, fallbackMime) ?: return false
    shareVia {
        type = mime
        putExtra(Intent.EXTRA_STREAM, uri)
        if (caption.isNotEmpty()) putExtra(Intent.EXTRA_TEXT, caption)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    return true
}

internal fun Activity.editDialog(titleRes: Int, input: EditText, onOk: () -> Unit) {
    val pad = (24 * resources.displayMetrics.density).toInt()
    val container = android.widget.FrameLayout(this).apply {
        setPadding(pad, pad / 2, pad, 0)
        addView(input)
    }
    AlertDialog.Builder(this)
        .setTitle(titleRes)
        .setView(container)
        .setPositiveButton(android.R.string.ok) { _, _ -> onOk() }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
}

internal fun Activity.askText(
    titleRes: Int, initial: String, hintRes: Int, multiLine: Boolean = false, onDone: (String) -> Unit,
) {
    val field = EditText(this)
    field.setText(initial)
    field.setHint(hintRes)
    field.inputType = android.text.InputType.TYPE_CLASS_TEXT or
        android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or
        (if (multiLine) android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE else 0)
    field.setSelection(field.text.length)
    editDialog(titleRes, field) { onDone(field.text.toString().trim()) }
    field.requestFocus()
}

internal fun Activity.openChatScreen(chatId: String, name: String, flags: Int = 0) {
    startActivity(
        Intent(this, ChatActivity::class.java)
            .putExtra("chatId", chatId)
            .putExtra("chatName", name)
            .addFlags(flags)
    )
}

private fun Activity.openOrFail(result: JoinResult?, name: String, failRes: Int) = when (result) {
    is JoinResult.Joined -> openChatScreen(result.chatId, name)
    JoinResult.Requested -> Toast.makeText(this, R.string.group_join_requested, Toast.LENGTH_SHORT).show()
    else -> Toast.makeText(this, failRes, Toast.LENGTH_SHORT).show()
}

internal fun Activity.startNewGroup() {
    ProtoPicker.pick(this) { proto ->
        pickGroupMembers(proto, emptySet(), R.string.group_pick_members) { members ->
            askText(R.string.new_group, "", R.string.group_name) { name ->
                if (name.isEmpty()) return@askText
                Toast.makeText(this, R.string.group_creating, Toast.LENGTH_SHORT).show()
                runGroupOp({ JoinResult.of(Bridge.createGroup(proto, name, members)) }) {
                    openOrFail(it, name, R.string.group_create_failed)
                }
            }
        }
    }
}

internal fun Activity.offerJoinGroup(link: String): Boolean {
    val proto = Groups.inviteLinkProto(link) ?: return false
    if (proto !in ProtoPicker.active()) return false
    runGroupOp({ Bridge.linkPreview(proto, link) }) { preview ->
        if (preview == null) {
            runCatching {
                startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(link)))
            }.onFailure {
                Toast.makeText(this, R.string.group_link_invalid, Toast.LENGTH_SHORT).show()
            }
            return@runGroupOp
        }
        AlertDialog.Builder(this)
            .setTitle(preview.title)
            .setMessage(resources.getQuantityString(R.plurals.members_count, preview.members, preview.members))
            .setPositiveButton(R.string.group_join) { _, _ ->
                runGroupOp({ Bridge.joinByLink(proto, link) }) {
                    openOrFail(it, preview.title, R.string.group_join_failed)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
    return true
}

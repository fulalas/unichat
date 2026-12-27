package org.unichat.app

import android.os.Bundle
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast

class ContactInfoActivity : BaseActivity(), Bridge.UiListener {

    companion object {
        private const val MEMBER_ROWS = 200
    }

    private lateinit var chatId: String
    private lateinit var avatar: ImageView
    private lateinit var nameView: TextView
    private lateinit var statusView: TextView

    private val io = Io.executor
    private val isGroup get() = isGroupId(chatId)
    private val isNewsletter get() = isNewsletterId(chatId)

    private val pickGroupPhoto = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.GetContent()
    ) { uri -> uri?.let { onGroupPhotoPicked(it) } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        chatId = intent.getStringExtra("chatId") ?: run { finish(); return }
        applyProtocolTheme(Accounts.ofChat(chatId))
        setContentView(R.layout.activity_contact_info)
        if (!Bridge.init(this)) { finish(); return }
        supportActionBar?.apply {
            setTitle(when {
                Bridge.isChannel(chatId) -> R.string.channel_info
                isGroup -> R.string.group_info
                else -> R.string.contact_info
            })
            setDisplayHomeAsUpEnabled(true)
        }

        avatar = findViewById(R.id.avatar)
        nameView = findViewById(R.id.infoName)
        statusView = findViewById(R.id.infoStatus)
        avatar.clipToOutline = true
        avatar.outlineProvider = ViewOutlineProvider.BACKGROUND
        avatar.setOnClickListener { Bridge.openAvatar(this, chatId) }

        nameView.text = intent.getStringExtra("chatName").orEmpty()
        findViewById<View>(R.id.rowPhone).setOnClickListener { copyRow(R.id.valuePhone) }
        findViewById<View>(R.id.rowNickname).setOnClickListener { copyRow(R.id.valueNickname) }

        loadName()
        loadAvatar()
        loadDetails()
        loadMembers()
    }

    private fun loadMembers() {
        if (!isGroup) return
        runGroupOp({ Bridge.groupDetails(chatId) }) { details ->
            if (details != null) showGroup(details)
            else Toast.makeText(this, R.string.group_load_failed, Toast.LENGTH_SHORT).show()
        }
    }

    private fun addAction(parent: android.view.ViewGroup, res: Int, run: () -> Unit) {
        val row = layoutInflater.inflate(R.layout.item_member, parent, false)
        row.findViewById<ImageView>(R.id.memberAvatar).visibility = View.GONE
        row.findViewById<TextView>(R.id.memberName).apply {
            setText(res)
            setTextColor(themeColor(R.attr.chatAccent))
        }
        row.setOnClickListener { run() }
        parent.addView(row)
    }

    private fun loadChatState() {
        val ids = listOf(chatId)
        if (isGroup || isNewsletter) {
            val leave = if (Bridge.canLeave(chatId)) listOf(leaveLabel(ids) to {
                leaveChatDialog(this, ids) { deleted -> if (deleted) backToChatList() }
                Unit
            }) else emptyList()
            showChatActions(leave)
            return
        }
        val fromSender = intent.getBooleanExtra("fromSender", false)
        io.execute {
            val label = chatLabel(chatId, Bridge.db.displayName(chatId))
            val actions = ArrayList<Pair<Int, () -> Unit>>()
            if (fromSender) actions += R.string.message_contact to {
                openChatScreen(chatId, label, android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            if (Bridge.db.hasChat(chatId)) actions += chatActions(chatId, label) { backToChatList() }
            runOnUiThread { if (!isFinishing && !isDestroyed) showChatActions(actions) }
        }
    }

    private fun backToChatList() {
        startActivity(
            android.content.Intent(this, MainActivity::class.java)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP or android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP)
        )
        finish()
    }

    private fun showChatActions(actions: List<Pair<Int, () -> Unit>>) {
        val box = findViewById<android.view.ViewGroup>(R.id.chatActions)
        box.removeAllViews()
        for ((label, run) in actions) addAction(box, label, run)
    }

    override fun onChatsChanged() {
        if (!isFinishing && !isDestroyed) loadChatState()
    }

    private fun showGroup(details: GroupDetails) {
        if (details.name.isNotEmpty()) nameView.text = details.name
        fillRow(R.id.rowAbout, R.id.valueAbout, details.description)
        val actions = findViewById<android.view.ViewGroup>(R.id.groupActions)
        actions.removeAllViews()
        val canEdit = details.selfAdmin || !details.locked
        fun action(res: Int, run: () -> Unit) = addAction(actions, res, run)
        if (details.selfAdmin) action(R.string.group_add_members) { addMembers(details) }
        if (details.selfAdmin) action(R.string.group_invite_link) { showInviteLink(false) }
        if (canEdit) {
            action(R.string.group_edit_name) {
                askText(R.string.group_edit_name, details.name, R.string.group_name) { name ->
                    if (name.isNotEmpty()) groupOp { Bridge.setGroupName(chatId, name) }
                }
            }
            action(R.string.group_edit_description) {
                askText(R.string.group_edit_description, details.description,
                    R.string.group_description, multiLine = true) { text ->
                    groupOp { Bridge.setGroupDescription(chatId, text) }
                }
            }
            if (Bridge.groupPhotoSupported(chatId)) action(R.string.group_change_photo) {
                pickGroupPhoto.launch("image/*")
            }
        }
        if (details.selfAdmin) action(R.string.group_settings) { showGroupSettings(details) }
        showMembers(details.members, details.selfAdmin)
    }

    private fun showMembers(members: List<GroupMember>, selfAdmin: Boolean) {
        val header = findViewById<TextView>(R.id.membersHeader)
        header.text =
            resources.getQuantityString(R.plurals.members_count, members.size, members.size)
        header.visibility = View.VISIBLE
        val list = findViewById<android.view.ViewGroup>(R.id.membersList)
        list.removeAllViews()
        val self = Bridge.selfIdOf(chatId)
        for (member in members.take(MEMBER_ROWS)) {
            val row = layoutInflater.inflate(R.layout.item_member, list, false)
            val avatar = row.findViewById<ImageView>(R.id.memberAvatar)
            val isSelf = member.chatId == self || member.id == self
            row.findViewById<TextView>(R.id.memberName).text =
                if (isSelf) getString(R.string.you) else member.name
            row.findViewById<TextView>(R.id.memberRole).apply {
                visibility = if (member.admin) View.VISIBLE else View.GONE
                setText(if (member.owner) R.string.group_owner else R.string.group_admin)
            }
            AvatarLoader.load(member.chatId, member.name, avatar, AvatarLoader.dp(avatar, 40))
            row.setOnClickListener {
                if (isSelf) return@setOnClickListener
                if (selfAdmin && !member.owner) showMemberActions(member) else openMemberChat(member)
            }
            list.addView(row)
        }
        val more = members.size - MEMBER_ROWS
        if (more > 0) {
            val row = layoutInflater.inflate(R.layout.item_member, list, false)
            row.findViewById<ImageView>(R.id.memberAvatar).visibility = View.INVISIBLE
            row.findViewById<TextView>(R.id.memberName).apply {
                text = resources.getQuantityString(R.plurals.members_more, more, more)
                setTextColor(getColor(R.color.text_secondary))
            }
            row.background = null
            list.addView(row)
        }
    }

    private fun showMemberActions(member: GroupMember) {
        fun change(how: MemberChange) =
            groupOp { Bridge.changeMembers(chatId, listOf(member.id), how)?.isEmpty() == true }
        val actions = ArrayList<Pair<Int, () -> Unit>>()
        actions.add(R.string.message_contact to { openMemberChat(member) })
        if (member.admin) {
            actions.add(R.string.group_dismiss_admin to { change(MemberChange.DEMOTE) })
        } else {
            actions.add(R.string.group_make_admin to { change(MemberChange.PROMOTE) })
        }
        actions.add(R.string.group_remove_member to {
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setMessage(getString(R.string.group_remove_confirm, member.name))
                .setPositiveButton(R.string.group_remove_member) { _, _ -> change(MemberChange.REMOVE) }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        })
        showActions(actions, title = member.name)
    }

    private fun addMembers(details: GroupDetails) {
        val existing = details.members.flatMap { listOf(it.id, it.chatId) }.toSet()
        pickGroupMembers(Accounts.ofChat(chatId).proto, existing, R.string.group_add_members) { ids ->
            runGroupOp({
                Bridge.changeMembers(chatId, ids, MemberChange.ADD)?.let { failed ->
                    val names = Bridge.db.contactNames()
                    failed.joinToString(", ") { senderLabel(names, it, "") }
                }
            }) { who ->
                when {
                    who == null -> Toast.makeText(this, R.string.group_update_failed, Toast.LENGTH_SHORT).show()
                    who.isEmpty() -> Toast.makeText(this, R.string.group_updated, Toast.LENGTH_SHORT).show()
                    else -> Toast.makeText(this, getString(R.string.group_add_failed, who), Toast.LENGTH_LONG).show()
                }
                loadMembers()
            }
        }
    }

    private fun showInviteLink(reset: Boolean) {
        val optional = Bridge.inviteLinkOptional(chatId)
        runGroupOp({ Bridge.inviteLink(chatId, reset) }) { link ->
            when {
                !link.isNullOrEmpty() -> showLinkActions(link, optional)
                optional && !reset -> androidx.appcompat.app.AlertDialog.Builder(this)
                    .setTitle(R.string.group_invite_link)
                    .setMessage(R.string.group_link_enable_body)
                    .setPositiveButton(R.string.group_link_turn_on) { _, _ -> showInviteLink(true) }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
                else -> Toast.makeText(this, R.string.group_update_failed, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun showLinkActions(link: String, optional: Boolean) {
        val actions = arrayListOf<Pair<Int, () -> Unit>>(
            R.string.copy to { copyToClipboard("link", link, R.string.copied) },
            R.string.share to { shareText(link) },
            R.string.group_reset_link to { confirmResetLink() },
        )
        if (optional) actions.add(R.string.group_link_turn_off to {
            groupOp { Bridge.disableInviteLink(chatId) }
        })
        val pad = (24 * resources.displayMetrics.density).toInt()
        val title = TextView(this).apply {
            text = link
            setTextIsSelectable(true)
            setTextColor(getColor(R.color.text_primary))
            textSize = 15f
            setPadding(pad, pad, pad, pad / 2)
        }
        showActions(actions, customTitle = title)
    }

    private fun confirmResetLink() {
        confirm(
            getString(R.string.group_reset_link_title), getString(R.string.group_reset_link_body), R.string.group_reset,
        ) { showInviteLink(true) }
    }

    private fun showGroupSettings(details: GroupDetails) {
        val labels = arrayOf(getString(R.string.group_only_admins_send), getString(R.string.group_only_admins_edit))
        val checked = booleanArrayOf(details.announce, details.locked)
        var dialog: androidx.appcompat.app.AlertDialog? = null
        dialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.group_settings)
            .setMultiChoiceItems(labels, checked) { _, which, on ->
                val flag = if (which == 0) GroupFlag.ANNOUNCE else GroupFlag.LOCKED
                runGroupOp({ Bridge.setGroupFlag(chatId, flag, on) }) { ok ->
                    if (ok == true) {
                        Toast.makeText(this, R.string.group_updated, Toast.LENGTH_SHORT).show()
                        loadMembers()
                    } else {
                        checked[which] = !on
                        dialog?.listView?.setItemChecked(which, !on)
                        Toast.makeText(this, R.string.group_update_failed, Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun onGroupPhotoPicked(uri: android.net.Uri) {
        runGroupOp({
            val file = prepareAvatar(uri) ?: return@runGroupOp false
            try {
                Bridge.setGroupPhoto(chatId, file.absolutePath)
            } finally {
                file.delete()
            }
        }) { ok ->
            if (ok == true) {
                AvatarLoader.invalidate(chatId)
                loadAvatar()
                Toast.makeText(this, R.string.group_updated, Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, R.string.group_update_failed, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun groupOp(work: () -> Boolean) {
        runGroupOp(work) { ok ->
            Toast.makeText(
                this, if (ok == true) R.string.group_updated else R.string.group_update_failed,
                Toast.LENGTH_SHORT,
            ).show()
            if (ok == true) loadMembers()
        }
    }

    private fun openMemberChat(member: GroupMember) =
        openChatScreen(member.chatId, member.name, android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP)

    override fun onStart() {
        super.onStart()
        Bridge.addListener(this)
        if (!isGroup && !isNewsletter) Bridge.subscribePresence(chatId)
        updateStatus()
        loadChatState()
    }

    override fun onStop() {
        super.onStop()
        Bridge.removeListener(this)
    }

    private fun copyRow(valueId: Int) {
        val text = findViewById<TextView>(valueId).text?.toString().orEmpty()
        if (text.isNotEmpty()) copyToClipboard("contact", text, R.string.copied)
    }

    private fun loadName() {
        io.execute {
            val name = displayNameWithProto(this, chatId)
            runOnUiThread { if (!isFinishing) nameView.text = name }
        }
    }

    private val avatarPx by lazy { (160 * resources.displayMetrics.density).toInt() }

    private fun loadAvatar() = AvatarLoader.loadBig(this, chatId, avatarPx) { bmp ->
        if (bmp != null) avatar.setImageBitmap(bmp)
    }

    private fun loadDetails() {
        if (isGroup || isNewsletterId(chatId)) return
        Io.lookup.execute {
            val info = Bridge.peerInfo(chatId)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                fillRow(R.id.rowPhone, R.id.valuePhone, info.phone)
                fillRow(R.id.rowNickname, R.id.valueNickname, info.nickname)
                fillRow(R.id.rowAbout, R.id.valueAbout, info.about)
            }
        }
    }

    private fun fillRow(rowId: Int, valueId: Int, text: String) {
        findViewById<View>(rowId).visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
        findViewById<TextView>(valueId).text = text
    }

    override fun onPresence(userId: String, isOnline: Boolean, lastSeen: Long) {
        if (userId == chatId) updateStatus()
    }

    private fun updateStatus() {
        val noPresence = isGroup || isNewsletter
        val online = !noPresence && Bridge.isOnline(chatId)
        val status = if (noPresence) null else Bridge.presenceLine(this, chatId)
        statusView.text = status
        statusView.setTextColor(
            if (online) themeColor(R.attr.chatAccent) else getColor(R.color.text_secondary)
        )
        statusView.visibility = if (status.isNullOrEmpty()) View.GONE else View.VISIBLE
    }
}

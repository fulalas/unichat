package org.unichat.app

import android.content.Context
import android.content.res.Configuration
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

open class BaseActivity : AppCompatActivity() {

    protected open val padForSystemBars: Boolean = true

    protected fun resolveThenOpen(progressRes: Int, resolve: () -> Any, open: (String) -> Unit) {
        if (progressRes != 0) {
            android.widget.Toast
                .makeText(this, progressRes, android.widget.Toast.LENGTH_SHORT).show()
        }
        Io.lookup.execute {
            val out = try {
                resolve()
            } catch (e: Exception) {
                android.util.Log.w("BaseActivity", "resolve failed", e)
                R.string.number_check_failed
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                when (out) {
                    is String -> open(out)
                    is Int -> android.widget.Toast
                        .makeText(this, out, android.widget.Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    protected fun resolveNumberThenOpen(
        account: Account, number: String, open: (String) -> Unit,
    ) = resolveThenOpen(R.string.checking_number, {
        val id = account.chatIdForNumber(number)
        when {
            id == Bridge.NUMBER_LOOKUP_FAILED -> R.string.number_check_failed
            id.isEmpty() -> account.notOnNetworkRes
            else -> id
        }
    }, open)

    protected fun canOpenOnOtherAccount(chatId: String): Boolean =
        !isGroupId(chatId) && !Bridge.isChannel(chatId)

    protected fun openOnOtherAccount(chatId: String, label: String) {
        val own = Accounts.ofChat(chatId).proto
        val digits = Bridge.db.contactPhone(chatId).ifEmpty {
            if (isPhoneId(chatId)) chatId.substringBefore('@') else ""
        }
        if (digits.isEmpty()) {
            android.widget.Toast.makeText(this, R.string.no_number_for_chat, android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        val name = if (label == chatId) "" else label
        ProtoPicker.pickFrom(this, ProtoPicker.active().filter { it != own }) { proto ->
            resolveNumberThenOpen(Accounts.of(proto), "+" + digits.removePrefix("+")) { id ->
                Bridge.rememberContact(id, name)
                openChatScreen(id, name.ifEmpty { label })
            }
        }
    }

    protected fun chatActions(
        chatId: String,
        label: String,
        extras: List<Pair<Int, () -> Unit>> = emptyList(),
        onDialog: (androidx.appcompat.app.AlertDialog) -> Unit = {},
        onGone: () -> Unit,
    ): List<Pair<Int, () -> Unit>> {
        val ids = listOf(chatId)
        val pinned = Bridge.db.isPinned(chatId)
        val muted = Bridge.db.isMuted(chatId)
        val archived = Bridge.db.isArchived(chatId)
        val out = ArrayList<Pair<Int, () -> Unit>>()
        if (!archived || pinned) out += (if (pinned) R.string.unpin_chat else R.string.pin_chat) to { Bridge.setPinned(chatId, !pinned) }
        out += (if (muted) R.string.unmute_chat else R.string.mute_chat) to { Bridge.setMuted(chatId, !muted) }
        out += (if (archived) R.string.unarchive_chat else R.string.archive_chat) to { Bridge.setArchived(chatId, !archived) }
        out += extras
        if (canOpenOnOtherAccount(chatId)) out += R.string.open_on_other_account to { openOnOtherAccount(chatId, label) }
        out += R.string.delete_chat to { onDialog(deleteChatDialog(this, ids, onGone)) }
        if (Bridge.canLeave(chatId)) out += leaveLabel(ids) to {
            onDialog(leaveChatDialog(this, ids) { deleted -> if (deleted) onGone() })
        }
        return out
    }

    protected fun applyProtocolTheme(proto: String) = applyProtocolTheme(Accounts.of(proto))

    protected fun applyProtocolTheme(account: Account) {
        account.themeOverlayRes?.let { theme.applyStyle(it, true) }
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    override fun onStart() {
        super.onStart()
        TimeFormat.refreshClockFormat(this)
        if (Prefs.fontScale(this) != resources.configuration.fontScale) recreate()
    }

    override fun onContentChanged() {
        super.onContentChanged()
        if (!padForSystemBars) return
        val content = findViewById<View>(android.R.id.content) ?: return
        ViewCompat.setOnApplyWindowInsetsListener(content) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime()
            )
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
    }

    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        volumeControlStream = AudioPlayer.volumeStream
    }

    override fun onResume() {
        super.onResume()
        volumeControlStream = AudioPlayer.volumeStream
    }

    override fun attachBaseContext(newBase: Context) {
        val override = Configuration()
        override.fontScale = Prefs.fontScale(newBase)
        super.attachBaseContext(newBase.createConfigurationContext(override))
    }
}

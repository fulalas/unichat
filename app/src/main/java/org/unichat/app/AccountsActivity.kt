package org.unichat.app

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.widget.Button
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.SwitchCompat

class AccountsActivity : BaseActivity(), Bridge.UiListener {

    private lateinit var list: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_accounts)
        title = getString(R.string.manage_accounts)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        list = findViewById(R.id.accountList)
        Bridge.addListener(this)
    }

    override fun onResume() {
        super.onResume()
        render()
    }


    private val rows = HashMap<String, View>()

    private fun render() {
        list.removeAllViews()
        rows.clear()
        val inflater = LayoutInflater.from(this)
        for (account in Accounts.ALL) {
            val proto = account.proto
            val row = inflater.inflate(R.layout.item_account, list, false)
            rows[proto] = row

            row.findViewById<View>(R.id.accountDot)
                .setBackgroundColor(protocolAccentOf(proto))
            row.findViewById<TextView>(R.id.accountName).text = account.label(this)

            row.findViewById<Button>(R.id.accountLink)
                .setOnClickListener { startSetup(proto) }
            row.findViewById<ImageButton>(R.id.accountDelete)
                .setOnClickListener { confirmRemove(proto) }
            bindRow(account, row)
            list.addView(row)
        }
    }

    private fun bindRow(account: Account, row: View) {
        val proto = account.proto
        val linked = account.isLinked()
        val enabled = Prefs.protoEnabled(this, proto)
        val state = row.findViewById<TextView>(R.id.accountState)
        state.text = when {
            !linked -> getString(R.string.account_not_linked)
            enabled -> getString(R.string.account_active)
            else -> getString(R.string.account_paused)
        }
        if (proto == ProtoPicker.SG && linked) {
            row.setOnClickListener {
                startActivity(Intent(this, SignalPinActivity::class.java))
            }
            val hint = if (Prefs.sgContactsRestored(this)) {
                getString(R.string.signal_contacts_restored)
            } else {
                getString(R.string.signal_restore_contacts)
            }
            state.text = "${state.text} · $hint"
        } else if (linked && Bridge.canSyncAllHistory(proto)) {
            row.setOnClickListener { showHistoryDialog(proto) }
            if (FullSync.runningProto == proto) state.text = "${state.text} · ${syncProgressText()}"
        } else {
            row.setOnClickListener(null)
            row.isClickable = false
        }
        row.findViewById<Button>(R.id.accountLink).visibility =
            if (linked) View.GONE else View.VISIBLE
        row.findViewById<ImageButton>(R.id.accountDelete).visibility =
            if (linked) View.VISIBLE else View.GONE
        val toggle = row.findViewById<SwitchCompat>(R.id.accountSwitch)
        toggle.visibility = if (linked) View.VISIBLE else View.GONE
        toggle.setOnCheckedChangeListener(null)
        toggle.isChecked = enabled
        toggle.setOnCheckedChangeListener { _, checked -> setEnabled(proto, checked) }
    }

    private fun showHistoryDialog(proto: String) {
        val running = FullSync.runningProto
        val builder = AlertDialog.Builder(this).setTitle(R.string.full_sync_title)
        when {
            running == proto -> builder
                .setMessage(syncProgressText())
                .setPositiveButton(R.string.full_sync_stop) { _, _ -> FullSync.stop(); refreshRow(proto) }
            running != null -> builder.setMessage(R.string.full_sync_busy)
            else -> builder
                .setMessage(R.string.full_sync_body)
                .setPositiveButton(R.string.full_sync_start) { _, _ ->
                    FullSync.start(this, proto)
                    refreshRow(proto)
                }
        }
        builder.setNegativeButton(android.R.string.cancel, null).show()
    }

    private fun refreshRow(proto: String) {
        val row = rows[proto] ?: return
        bindRow(Accounts.of(proto), row)
    }

    private fun startSetup(proto: String) {
        startActivity(Accounts.of(proto).setupIntent(this))
    }

    private fun setEnabled(proto: String, enabled: Boolean) {
        Prefs.setProtoEnabled(this, proto, enabled)
        Accounts.of(proto).setNetworkEnabled(enabled)
        refreshRow(proto)
    }

    private fun confirmRemove(proto: String) {
        val name = Accounts.of(proto).label(this)
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.account_remove_title, name))
            .setMessage(R.string.account_remove_body)
            .setPositiveButton(R.string.account_remove_confirm) { _, _ -> remove(proto, name) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun remove(proto: String, name: String) {
        Accounts.of(proto).logout()
        Prefs.clearProtoEnabled(this, proto)
        Toast.makeText(this, getString(R.string.account_removed, name), Toast.LENGTH_SHORT).show()
        render()
    }


    override fun onAccountState(proto: String, state: String) = refreshRow(proto)

    override fun onFullSyncProgress(proto: String) = refreshRow(proto)

    private fun syncProgressText() = getString(R.string.full_sync_progress, FullSync.done, FullSync.total)


    override fun onDestroy() {
        Bridge.removeListener(this)
        super.onDestroy()
    }
}

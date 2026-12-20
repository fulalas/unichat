package org.unichat.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.View
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast

class CallActivity : BaseActivity(), Calls.Listener {

    companion object {
        const val EXTRA_CHAT_ID = "chatId"
        const val ACTION_ANSWER = "org.unichat.app.CALL_ANSWER"
        const val ACTION_SHOW = "org.unichat.app.CALL_SHOW"
        private const val REQ_MIC_CALL = 1
        private const val REQ_MIC_ANSWER = 2
        private const val CLOSE_DELAY_MS = 1200L

        fun statusRes(call: Calls.Call): Int = when (call.phase) {
            Calls.Phase.INCOMING -> R.string.call_incoming_voice
            Calls.Phase.CALLING -> R.string.call_calling
            Calls.Phase.CONNECTING -> R.string.call_connecting
            Calls.Phase.ACTIVE -> R.string.call_ongoing
            Calls.Phase.ENDED -> R.string.call_ended
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var status: TextView
    private lateinit var name: TextView
    private lateinit var avatar: ImageView
    private lateinit var incomingRow: View
    private lateinit var activeRow: View
    private lateinit var muteBtn: ImageButton
    private lateinit var speakerBtn: ImageButton
    private var shown: Calls.Call? = null
    private var shownChatId = ""
    private var proximity: PowerManager.WakeLock? = null

    private val ticker = object : Runnable {
        override fun run() {
            val call = shown ?: return
            if (call.phase == Calls.Phase.ACTIVE && call.activeSince > 0) {
                status.text = TimeFormat.duration(((System.currentTimeMillis() - call.activeSince) / 1000).toInt())
                main.postDelayed(this, 1000)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_call)
        status = findViewById(R.id.callStatus)
        name = findViewById(R.id.callName)
        avatar = findViewById(R.id.callAvatar)
        incomingRow = findViewById(R.id.callIncomingRow)
        activeRow = findViewById(R.id.callActiveRow)
        muteBtn = findViewById(R.id.callMute)
        speakerBtn = findViewById(R.id.callSpeaker)
        findViewById<View>(R.id.callAnswer).setOnClickListener { answer() }
        findViewById<View>(R.id.callDecline).setOnClickListener { Calls.decline() }
        findViewById<View>(R.id.callHangup).setOnClickListener {
            Calls.hangup()
            if (shown == null) finish()
        }
        muteBtn.setOnClickListener { shown?.let { Calls.setMuted(!it.muted) } }
        speakerBtn.setOnClickListener { pickOutput() }
        Calls.addListener(this)
        if (savedInstanceState == null) handle(intent)
        else Calls.current?.let { render(it) } ?: finish()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handle(intent)
    }

    override fun onResume() {
        super.onResume()
        volumeControlStream = AudioManager.STREAM_VOICE_CALL
    }

    override fun onDestroy() {
        Calls.removeListener(this)
        main.removeCallbacksAndMessages(null)
        setProximity(false)
        super.onDestroy()
    }

    private fun handle(intent: Intent) {
        val current = Calls.current
        val chatId = intent.getStringExtra(EXTRA_CHAT_ID).orEmpty()
        when {
            current != null -> {
                render(current)
                if (intent.action == ACTION_ANSWER) answer()
            }
            chatId.isNotEmpty() -> {
                intent.removeExtra(EXTRA_CHAT_ID)
                bindPeer(chatId)
                status.setText(R.string.call_calling)
                activeRow.visibility = View.VISIBLE
                if (hasMic()) place(chatId) else requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC_CALL)
            }
            shown == null -> finish()
        }
    }

    private fun hasMic() =
        checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun place(chatId: String) {
        if (Calls.placeCall(chatId)) return
        Calls.current?.let { render(it) } ?: finish()
    }

    private fun answer() {
        if (hasMic()) Calls.answer()
        else requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC_ANSWER)
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        val granted = results.isNotEmpty() && results[0] == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            Toast.makeText(this, R.string.call_mic_needed, Toast.LENGTH_LONG).show()
            if (code == REQ_MIC_CALL) finish()
            return
        }
        when (code) {
            REQ_MIC_CALL -> place(shownChatId)
            REQ_MIC_ANSWER -> Calls.answer()
        }
    }

    override fun onCallChanged(call: Calls.Call) = runOnUiThread { render(call) }

    private fun bindPeer(chatId: String) {
        if (chatId == shownChatId) return
        shownChatId = chatId
        val label = Bridge.db.displayName(chatId)
        name.text = label
        val px = (128 * resources.displayMetrics.density).toInt()
        AvatarLoader.showInitials(label, avatar, px)
        AvatarLoader.loadBig(this, chatId, px) { bmp ->
            if (bmp != null) avatar.setImageBitmap(bmp)
        }
    }

    private val closer = Runnable { finish() }

    private fun render(call: Calls.Call) {
        shown = call
        bindPeer(call.chatId)
        main.removeCallbacks(ticker)
        main.removeCallbacks(closer)
        status.setText(statusRes(call))
        val incoming = call.phase == Calls.Phase.INCOMING
        incomingRow.visibility = if (incoming) View.VISIBLE else View.GONE
        activeRow.visibility = if (incoming || call.phase == Calls.Phase.ENDED) View.GONE else View.VISIBLE
        muteBtn.setToggled(call.muted)
        speakerBtn.setToggled(call.route == Calls.Route.SPEAKER || call.route == Calls.Route.BLUETOOTH)
        speakerBtn.setImageResource(
            if (call.route == Calls.Route.BLUETOOTH) R.drawable.ic_bluetooth else R.drawable.ic_volume_up
        )
        if (call.phase == Calls.Phase.ACTIVE) ticker.run()
        setProximity(!incoming && call.phase != Calls.Phase.ENDED && call.route == Calls.Route.EARPIECE)
        if (call.phase == Calls.Phase.ENDED) {
            when (call.endReason) {
                Calls.FAILED -> Toast.makeText(this, R.string.call_failed, Toast.LENGTH_SHORT).show()
                Calls.AUDIO_FAILED -> Toast.makeText(this, R.string.call_audio_failed, Toast.LENGTH_LONG).show()
            }
            main.postDelayed(closer, CLOSE_DELAY_MS)
        }
    }

    private fun pickOutput() {
        val call = shown ?: return
        val outputs = Calls.outputs()
        if (outputs.size <= 2) {
            Calls.setRoute(if (call.route == Calls.Route.SPEAKER) outputs[0].route else Calls.Route.SPEAKER)
            return
        }
        val popup = PopupMenu(this, speakerBtn)
        outputs.forEachIndexed { i, out ->
            popup.menu.add(0, i, i, out.label).isChecked = out.route == call.route
        }
        popup.menu.setGroupCheckable(0, true, true)
        popup.setOnMenuItemClickListener { item ->
            Calls.setRoute(outputs[item.itemId].route)
            true
        }
        popup.show()
    }

    private fun ImageButton.setToggled(on: Boolean) {
        setBackgroundResource(if (on) R.drawable.call_btn_on else R.drawable.call_btn_neutral)
        setColorFilter(if (on) getColor(R.color.call_bg) else android.graphics.Color.WHITE)
    }

    private fun setProximity(on: Boolean) {
        val held = proximity?.isHeld == true
        if (on == held) return
        if (on) {
            val pm = getSystemService(PowerManager::class.java)
            if (!pm.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK)) return
            proximity = pm.newWakeLock(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK, "unichat:call")
                .apply { acquire(4 * 60 * 60 * 1000L) }
        } else {
            proximity?.release()
            proximity = null
        }
    }
}

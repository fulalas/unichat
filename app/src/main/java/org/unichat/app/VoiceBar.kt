package org.unichat.app

import android.content.Context
import android.content.Intent
import android.util.AttributeSet
import android.view.View
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView

class VoiceBar(context: Context, attrs: AttributeSet?) : LinearLayout(context, attrs) {
    private lateinit var playButton: ImageButton
    private lateinit var title: TextView
    private lateinit var time: TextView
    private lateinit var speed: TextView
    private lateinit var progress: ProgressBar
    private var playIcon = 0
    private var shownSecs = -1 to -1
    private var chatId = ""
    private var msgId = ""
    private var chatName = ""
    private val listener: () -> Unit = { refresh() }

    override fun onFinishInflate() {
        super.onFinishInflate()
        playButton = findViewById(R.id.voiceBarPlay)
        title = findViewById(R.id.voiceBarTitle)
        time = findViewById(R.id.voiceBarTime)
        speed = findViewById(R.id.voiceBarSpeed)
        progress = findViewById(R.id.voiceBarProgress)
        playButton.setOnClickListener {
            if (AudioPlayer.isPlaying) AudioPlayer.pause() else AudioPlayer.resume()
        }
        speed.setOnClickListener { AudioPlayer.cycleSpeed() }
        findViewById<View>(R.id.voiceBarClose).setOnClickListener { AudioPlayer.stop() }
        title.setOnClickListener { openChat() }
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == View.VISIBLE) {
            AudioPlayer.addListener(listener)
            refresh()
        } else {
            AudioPlayer.removeListener(listener)
        }
    }

    private fun refresh() {
        if (!AudioPlayer.hasCurrent && !AudioPlayer.sessionActive) {
            visibility = View.GONE
            return
        }
        visibility = View.VISIBLE
        val loaded = AudioPlayer.hasCurrent
        playButton.isEnabled = loaded
        playButton.alpha = if (loaded) 1f else 0.4f
        if (!loaded) {
            shownSecs = -1 to -1
            time.text = ""
            progress.progress = 0
        } else {
            val c = AudioPlayer.currentChatId
            val m = AudioPlayer.currentMsgId
            if (c != chatId || m != msgId) {
                chatId = c
                msgId = m
                loadNames(c, m)
            }
            val pos = AudioPlayer.positionMs
            val dur = AudioPlayer.durationMs
            val secs = pos / 1000 to dur / 1000
            if (secs != shownSecs) {
                shownSecs = secs
                time.text = TimeFormat.mmss(secs.first) + " / " + TimeFormat.mmss(secs.second)
            }
            progress.max = maxOf(dur, 1)
            progress.progress = pos
        }
        val playing = AudioPlayer.isPlaying
        val icon = if (playing) R.drawable.ic_pause else R.drawable.ic_play
        if (icon != playIcon) {
            playIcon = icon
            playButton.setImageResource(icon)
            playButton.contentDescription =
                context.getString(if (playing) R.string.pause else R.string.play)
        }
        val label = AudioPlayer.speedLabel
        if (speed.text != label) speed.text = label
    }

    private fun loadNames(c: String, m: String) {
        Io.lookup.execute {
            val db = Bridge.db
            val msg = db.audioMessage(c, m)
            val sender = when {
                msg?.fromMe == true -> context.getString(R.string.you)
                msg == null || !isGroupId(c) -> chatLabel(c, db.displayName(c))
                else -> senderLabel(db.contactName(msg.senderId), msg.senderId, msg.senderName)
            }
            val chat = displayNameWithProto(context, c)
            post {
                if (chatId != c || msgId != m) return@post
                chatName = chat
                title.text = sender
            }
        }
    }

    private fun openChat() {
        if (chatId.isEmpty()) return
        val intent = Intent(context, ChatActivity::class.java)
            .putExtra("chatId", chatId)
            .putExtra("jumpTo", msgId)
        if (chatName.isNotEmpty()) intent.putExtra("chatName", chatName)
        context.startActivity(intent)
    }
}

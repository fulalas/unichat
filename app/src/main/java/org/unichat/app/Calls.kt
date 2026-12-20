package org.unichat.app

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.Ringtone
import android.media.RingtoneManager
import android.media.ToneGenerator
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors

object Calls {

    enum class Phase { INCOMING, CALLING, CONNECTING, ACTIVE, ENDED }

    class Call(id: String, val chatId: String, val incoming: Boolean) {
        @Volatile var id: String = id
        @Volatile var phase: Phase = if (incoming) Phase.INCOMING else Phase.CALLING
        @Volatile var activeSince: Long = 0
        @Volatile var muted = false
        @Volatile var speaker = false
        @Volatile var endReason: String = ""
        val person: android.app.Person by lazy {
            android.app.Person.Builder()
                .setName(Bridge.db.displayName(chatId))
                .setImportant(true)
                .apply {
                    val avatar = Bridge.getCachedAvatarPath(chatId)
                    if (avatar.isNotEmpty()) setIcon(android.graphics.drawable.Icon.createWithFilePath(avatar))
                }
                .build()
        }
    }

    interface Listener {
        fun onCallChanged(call: Call)
    }

    private class Event(val callId: String, val chatId: String, val state: String, val reason: String)

    const val FAILED = "failed"
    private const val TAG = "UniChat"
    private const val SAMPLE_RATE = 16000
    private const val FRAME_BYTES = 1920
    private const val DECLINED = "declined"
    private const val RING_TIMEOUT_MS = 60_000L

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val listeners = CopyOnWriteArraySet<Listener>()
    private lateinit var ctx: Context

    @Volatile var current: Call? = null
        private set
    private val earlyEvents = ArrayList<Event>()

    @Volatile private var audioSession: Any? = null
    private var focusRequest: AudioFocusRequest? = null
    private var ringtone: Ringtone? = null
    private var ringback: ToneGenerator? = null
    private var vibrating = false

    fun init(context: Context) {
        ctx = context.applicationContext
    }

    fun addListener(l: Listener) = listeners.add(l)
    fun removeListener(l: Listener) = listeners.remove(l)

    fun isBusy(): Boolean = current != null

    fun canCall(chatId: String): Boolean =
        Bridge.isWaId(chatId) && isPhoneOrLid(chatId) &&
            !isSelfChat(ctx, chatId)

    private fun isPhoneOrLid(id: String) = isPhoneId(id) || id.endsWith("@lid")

    fun placeCall(chatId: String): Boolean {
        if (current != null) return false
        val call = Call("", chatId, incoming = false)
        current = call
        earlyEvents.clear()
        startService()
        startRingback()
        startAudio(call)
        publish(call)
        worker.execute {
            val id = Bridge.callStart(chatId)
            main.post { onPlaced(call, id) }
        }
        return true
    }

    private fun onPlaced(call: Call, id: String) {
        val early = earlyEvents.filter { it.callId == id }
        earlyEvents.clear()
        if (call.phase == Phase.ENDED) {
            if (id.isNotEmpty()) worker.execute { Bridge.callHangup(id) }
            return
        }
        if (id.isEmpty()) { finish(call, FAILED); return }
        call.id = id
        for (e in early) handleEvent(e)
    }

    fun answer() {
        val call = current ?: return
        if (!call.incoming || call.phase != Phase.INCOMING) return
        stopRinging()
        CallNotifications.cancelIncoming(ctx)
        call.phase = Phase.CONNECTING
        startService()
        startAudio(call)
        publish(call)
        worker.execute {
            if (!Bridge.callAnswer(call.id)) main.post { finish(call, "answer_failed") }
        }
    }

    fun decline() {
        val call = current ?: return
        worker.execute { Bridge.callReject(call.id) }
        finish(call, DECLINED)
    }

    fun hangup() {
        val call = current ?: return
        if (call.id.isNotEmpty()) worker.execute { Bridge.callHangup(call.id) }
        finish(call, "hangup")
    }

    fun setMuted(muted: Boolean) {
        val call = current ?: return
        call.muted = muted
        if (call.id.isNotEmpty()) worker.execute { Bridge.callSetMuted(call.id, muted) }
        publish(call)
    }

    fun setSpeaker(on: Boolean) {
        val call = current ?: return
        call.speaker = on
        routeAudio(on)
        publish(call)
    }

    fun onLoggedOut() = main.post { current?.let { finish(it, "logged_out") } }

    fun onEvent(callId: String, chatId: String, state: String, reason: String) = main.post {
        handleEvent(Event(callId, chatId, state, reason))
    }

    private fun handleEvent(e: Event) {
        val call = current
        if (call != null && call.id.isEmpty() && e.state != "incoming") {
            earlyEvents.add(e)
            return
        }
        when (e.state) {
            "incoming" -> {
                if (call != null) {
                    worker.execute { Bridge.callReject(e.callId) }
                    logCall(Call(e.callId, e.chatId, incoming = true), missed = true)
                    return
                }
                val fresh = Call(e.callId, e.chatId, incoming = true)
                current = fresh
                startRinging()
                CallNotifications.showIncoming(ctx, fresh)
                publish(fresh)
                main.postDelayed({
                    if (current === fresh && fresh.phase == Phase.INCOMING) finish(fresh, "timeout")
                }, RING_TIMEOUT_MS)
            }
            "connecting" -> {
                if (call?.id != e.callId || call.phase == Phase.ACTIVE || call.phase == Phase.INCOMING) return
                stopRingback()
                call.phase = Phase.CONNECTING
                publish(call)
            }
            "active" -> {
                if (call?.id != e.callId || call.phase == Phase.ACTIVE) return
                stopRingback()
                stopRinging()
                call.phase = Phase.ACTIVE
                call.activeSince = System.currentTimeMillis()
                startMic(call)
                publish(call)
            }
            "ended" -> if (call?.id == e.callId) finish(call, e.reason)
        }
    }

    private fun startService() {
        try {
            CallService.start(ctx)
        } catch (e: IllegalStateException) {
            Log.w(TAG, "call service not started", e)
        } catch (e: SecurityException) {
            Log.w(TAG, "call service not started", e)
        }
    }

    private fun finish(call: Call, reason: String) {
        if (call.phase == Phase.ENDED) return
        val wasActive = call.activeSince > 0
        call.phase = Phase.ENDED
        call.endReason = reason
        stopRinging()
        stopRingback()
        stopAudio()
        CallNotifications.cancelIncoming(ctx)
        CallService.stop(ctx)
        if (current === call) current = null
        if (call.id.isNotEmpty() && reason != FAILED) {
            logCall(call, missed = call.incoming && !wasActive && reason != DECLINED && reason != "accepted_elsewhere")
        }
        publish(call)
    }

    private fun logCall(call: Call, missed: Boolean) {
        val now = System.currentTimeMillis()
        val text = when {
            call.activeSince > 0 -> ctx.getString(
                R.string.call_log_duration,
                ctx.getString(if (call.incoming) R.string.call_incoming else R.string.call_outgoing),
                TimeFormat.duration(((now - call.activeSince) / 1000).toInt()),
            )
            missed -> ctx.getString(R.string.call_missed)
            call.incoming -> ctx.getString(
                if (call.endReason == "accepted_elsewhere") R.string.call_answered_elsewhere
                else R.string.call_declined
            )
            else -> ctx.getString(R.string.call_not_answered)
        }
        worker.execute {
            val row = MessageRow(
                id = "call-${call.id}",
                chatId = call.chatId,
                senderId = if (call.incoming) call.chatId else Bridge.selfId(),
                text = text,
                fromMe = !call.incoming,
                timeSent = now / 1000,
                isRead = !missed,
                msgType = CALL_LOG_TYPE,
            )
            Bridge.ingestMessage(row, notify = missed, fetchMedia = false)
        }
    }

    private fun publish(call: Call) {
        CallService.update(ctx, call)
        for (l in listeners) l.onCallChanged(call)
    }

    private fun audioManager() = ctx.getSystemService(AudioManager::class.java)

    private fun startRinging() {
        val am = audioManager()
        if (am.ringerMode == AudioManager.RINGER_MODE_SILENT) return
        if (am.ringerMode == AudioManager.RINGER_MODE_NORMAL) {
            try {
                val uri = RingtoneManager.getActualDefaultRingtoneUri(ctx, RingtoneManager.TYPE_RINGTONE)
                    ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
                ringtone = RingtoneManager.getRingtone(ctx, uri)?.apply {
                    audioAttributes = AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                    isLooping = true
                    play()
                }
            } catch (e: Exception) {
                Log.w(TAG, "ringtone failed", e)
            }
        }
        vibrator().vibrate(
            VibrationEffect.createWaveform(longArrayOf(0, 800, 800), 0),
            AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE).build(),
        )
        vibrating = true
    }

    private fun stopRinging() {
        ringtone?.stop()
        ringtone = null
        if (vibrating) vibrator().cancel()
        vibrating = false
    }

    @Suppress("DEPRECATION")
    private fun vibrator(): Vibrator = ctx.getSystemService(Vibrator::class.java)

    private fun startRingback() {
        if (ringback != null) return
        ringback = try {
            ToneGenerator(AudioManager.STREAM_VOICE_CALL, 70).apply {
                startTone(ToneGenerator.TONE_SUP_RINGTONE)
            }
        } catch (e: RuntimeException) {
            null
        }
    }

    private fun stopRingback() {
        ringback?.run { stopTone(); release() }
        ringback = null
    }

    @SuppressLint("MissingPermission")
    private fun startAudio(call: Call) {
        if (audioSession != null) return
        val session = Any()
        audioSession = session
        val am = audioManager()
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(attrs)
            .build()
            .also { am.requestAudioFocus(it) }
        am.mode = AudioManager.MODE_IN_COMMUNICATION
        routeAudio(call.speaker)

        val speaker = Thread({
            val minBuf = AudioTrack.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            val track = try {
                AudioTrack.Builder()
                    .setAudioAttributes(attrs)
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .build()
                    )
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(maxOf(minBuf, FRAME_BYTES * 2))
                    .build()
            } catch (e: Exception) {
                Log.w(TAG, "speaker open failed", e)
                return@Thread
            }
            try {
                track.play()
                while (audioSession === session) {
                    val pcm = Bridge.callReadAudio(call.id, 200)
                    if (pcm == null || pcm.isEmpty()) { Thread.sleep(20); continue }
                    track.write(pcm, 0, pcm.size)
                }
            } catch (e: Exception) {
                Log.w(TAG, "speaker loop failed", e)
            } finally {
                try { track.stop() } catch (_: Exception) {}
                track.release()
            }
        }, "call-speaker")

        speaker.priority = Thread.MAX_PRIORITY
        speaker.start()
    }

    @SuppressLint("MissingPermission")
    private fun startMic(call: Call) {
        val session = audioSession ?: return
        val mic = Thread({
            val minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            val rec = try {
                AudioRecord(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION, SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minBuf, FRAME_BYTES * 2),
                )
            } catch (e: Exception) {
                Log.w(TAG, "mic open failed", e)
                return@Thread
            }
            if (rec.state != AudioRecord.STATE_INITIALIZED) { rec.release(); return@Thread }
            val aec = if (AcousticEchoCanceler.isAvailable())
                AcousticEchoCanceler.create(rec.audioSessionId)?.apply { enabled = true } else null
            val ns = if (NoiseSuppressor.isAvailable())
                NoiseSuppressor.create(rec.audioSessionId)?.apply { enabled = true } else null
            val buf = ByteArray(FRAME_BYTES)
            try {
                rec.startRecording()
                while (audioSession === session) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n < 0) break
                    if (n == 0 || call.muted) continue
                    Bridge.callWriteAudio(call.id, if (n == buf.size) buf else buf.copyOf(n))
                }
            } catch (e: Exception) {
                Log.w(TAG, "mic loop failed", e)
            } finally {
                aec?.release()
                ns?.release()
                try { rec.stop() } catch (_: Exception) {}
                rec.release()
            }
        }, "call-mic")

        mic.priority = Thread.MAX_PRIORITY
        mic.start()
    }

    private fun stopAudio() {
        if (audioSession == null) return
        audioSession = null
        val am = audioManager()
        AudioPlayer.speakerOff(am)
        am.mode = AudioManager.MODE_NORMAL
        focusRequest?.let { am.abandonAudioFocusRequest(it) }
        focusRequest = null
    }

    private fun routeAudio(speaker: Boolean) {
        val am = audioManager()
        if (Build.VERSION.SDK_INT >= 31) {
            val devices = am.availableCommunicationDevices
            val wanted = if (speaker) {
                devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
            } else {
                devices.firstOrNull { it.type in HEADSET_TYPES }
                    ?: devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }
            }
            if (wanted != null) am.setCommunicationDevice(wanted) else am.clearCommunicationDevice()
        } else {
            @Suppress("DEPRECATION")
            am.isSpeakerphoneOn = speaker
        }
    }

    private val HEADSET_TYPES = setOf(
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        AudioDeviceInfo.TYPE_BLE_HEADSET,
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_USB_HEADSET,
    )

    fun openScreen(context: Context, chatId: String = "") {
        context.startActivity(
            Intent(context, CallActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(CallActivity.EXTRA_CHAT_ID, chatId)
        )
    }
}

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
import android.media.AudioDeviceCallback
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import org.unichat.wmbridge.Wmbridge

object Calls {

    enum class Phase { INCOMING, CALLING, CONNECTING, ACTIVE, ENDED }

    enum class Route { EARPIECE, SPEAKER, HEADSET, BLUETOOTH }

    class Output(val route: Route, val label: String)

    class Call(id: String, val chatId: String, val incoming: Boolean, val kind: String = "") {
        @Volatile var id: String = id
        @Volatile var phase: Phase = if (incoming) Phase.INCOMING else Phase.CALLING
        @Volatile var activeSince: Long = 0
        @Volatile var muted = false
        @Volatile var route = Route.EARPIECE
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
    const val AUDIO_FAILED = "audio_failed"
    private val NOT_MISSED = setOf("declined", "accepted_elsewhere", "rejected_elsewhere")
    private const val TAG = "UniChat"
    private const val SAMPLE_RATE = 16000
    private val FRAME_BYTES = Wmbridge.CallFrameBytes.toInt()
    private const val RING_TIMEOUT_MS = 60_000L

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val listeners = CopyOnWriteArraySet<Listener>()
    private lateinit var ctx: Context

    @Volatile var current: Call? = null
        private set
    private val earlyEvents = ArrayList<Event>()
    private val unsupported = HashMap<String, Call>()

    @Volatile private var audioSession: Any? = null
    private var streaming = false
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
        if (call.muted) worker.execute { Bridge.callSetMuted(id, true) }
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
        startStreams(call)
        publish(call)
        worker.execute {
            if (!Bridge.callAnswer(call.id)) main.post { finish(call, "answer_failed") }
        }
    }

    fun decline() {
        val call = current ?: return
        worker.execute { Bridge.callReject(call.id) }
        finish(call, "declined")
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

    fun setRoute(route: Route) {
        current?.let { rerouteTo(it, route) }
    }

    fun onLoggedOut() = main.post { current?.let { finish(it, "logged_out") } }

    fun onEvent(callId: String, chatId: String, state: String, reason: String) = main.post {
        handleEvent(Event(callId, chatId, state, reason))
    }

    private fun handleEvent(e: Event) {
        if (e.state == "ended") {
            unsupported.remove(e.callId)?.let { logCall(it, missed = e.reason !in NOT_MISSED); return }
        }
        val call = current
        if (call != null && call.id.isEmpty() && e.state != "incoming") {
            earlyEvents.add(e)
            return
        }
        when (e.state) {
            "incoming" -> {
                if (call?.id == e.callId || e.callId in unsupported) return
                if (e.reason == "video" || e.reason == "group") {
                    unsupported[e.callId] = Call(e.callId, e.chatId, incoming = true, kind = e.reason)
                    return
                }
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
                    if (current === fresh && fresh.phase == Phase.INCOMING) {
                        worker.execute { Bridge.callReject(fresh.id) }
                        finish(fresh, "timeout")
                    }
                }, RING_TIMEOUT_MS)
            }
            "connecting" -> {
                if (call?.id != e.callId || call.phase == Phase.ACTIVE || call.phase == Phase.INCOMING) return
                stopRingback()
                call.phase = Phase.CONNECTING
                startStreams(call)
                publish(call)
            }
            "active" -> {
                if (call?.id != e.callId || call.phase == Phase.ACTIVE) return
                stopRingback()
                stopRinging()
                call.phase = Phase.ACTIVE
                call.activeSince = System.currentTimeMillis()
                startStreams(call)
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
            logCall(call, missed = call.incoming && !wasActive && reason !in NOT_MISSED)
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
            missed -> ctx.getString(
                when (call.kind) {
                    "video" -> R.string.call_missed_video
                    "group" -> R.string.call_missed_group
                    else -> R.string.call_missed
                }
            )
            call.incoming && call.endReason == "accepted_elsewhere" -> ctx.getString(R.string.call_answered_elsewhere)
            call.incoming -> ctx.getString(R.string.call_declined)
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

    private fun startAudio(call: Call) {
        if (audioSession != null) return
        audioSession = Any()
        val am = audioManager()
        focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(voiceAttributes)
            .build()
            .also { am.requestAudioFocus(it) }
        am.mode = AudioManager.MODE_IN_COMMUNICATION
        val devices = routeDevices()
        call.route = preferredRoute(call.route, devices)
        applyRoute(call.route, devices)
        am.registerAudioDeviceCallback(deviceWatcher, main)
    }

    private val voiceAttributes: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    @SuppressLint("MissingPermission")
    private fun startStreams(call: Call) {
        val session = audioSession ?: return
        if (streaming) return
        streaming = true
        val thread = Thread({
            val rec = try {
                AudioRecord(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION, SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(
                        AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT),
                        FRAME_BYTES * 4,
                    ),
                )
            } catch (e: Exception) {
                Log.w(TAG, "mic open failed", e)
                failAudio(call)
                return@Thread
            }
            if (rec.state != AudioRecord.STATE_INITIALIZED) { rec.release(); failAudio(call); return@Thread }
            val track = try {
                AudioTrack.Builder()
                    .setAudioAttributes(voiceAttributes)
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .build()
                    )
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(
                        maxOf(
                            AudioTrack.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT),
                            FRAME_BYTES * 6,
                        )
                    )
                    .build()
            } catch (e: Exception) {
                Log.w(TAG, "speaker open failed", e)
                rec.release()
                failAudio(call)
                return@Thread
            }
            val aec = if (AcousticEchoCanceler.isAvailable())
                AcousticEchoCanceler.create(rec.audioSessionId)?.apply { enabled = true } else null
            val mic = ByteArray(FRAME_BYTES)
            val silence = ByteArray(FRAME_BYTES)
            try {
                rec.startRecording()
                track.play()
                track.write(silence, 0, silence.size)
                track.write(silence, 0, silence.size)
                while (audioSession === session) {
                    val n = rec.read(mic, 0, mic.size)
                    if (n < 0) break
                    if (n < mic.size) continue
                    val far = Bridge.callExchangeAudio(call.id, mic)
                    if (far == null || far.isEmpty()) track.write(silence, 0, silence.size)
                    else track.write(far, 0, far.size)
                }
            } catch (e: Exception) {
                Log.w(TAG, "call audio loop failed", e)
            } finally {
                aec?.release()
                try { rec.stop() } catch (_: Exception) {}
                try { track.stop() } catch (_: Exception) {}
                rec.release()
                track.release()
            }
        }, "call-audio")
        thread.priority = Thread.MAX_PRIORITY
        thread.start()
    }

    private fun failAudio(call: Call) = main.post {
        if (current !== call) return@post
        if (call.id.isNotEmpty()) worker.execute { Bridge.callHangup(call.id) }
        finish(call, AUDIO_FAILED)
    }

    private fun stopAudio() {
        if (audioSession == null) return
        audioSession = null
        streaming = false
        val am = audioManager()
        am.unregisterAudioDeviceCallback(deviceWatcher)
        AudioPlayer.speakerOff(am)
        am.mode = AudioManager.MODE_NORMAL
        focusRequest?.let { am.abandonAudioFocusRequest(it) }
        focusRequest = null
    }

    private val deviceWatcher = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) {
            val call = current ?: return
            val headsetAdded = added.any { routeOf(it.type).let { r -> r == Route.BLUETOOTH || r == Route.HEADSET } }
            if (headsetAdded) rerouteTo(call, preferredRoute(Route.EARPIECE, routeDevices()))
        }

        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) {
            val call = current ?: return
            if (removed.any { routeOf(it.type) == call.route }) {
                rerouteTo(call, preferredRoute(Route.EARPIECE, routeDevices()))
            }
        }
    }

    private fun rerouteTo(call: Call, route: Route) {
        if (route == call.route) return
        call.route = route
        applyRoute(route, routeDevices())
        publish(call)
    }

    private fun routeOf(type: Int): Route? = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> Route.EARPIECE
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> Route.SPEAKER
        AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_USB_HEADSET -> Route.HEADSET
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET -> Route.BLUETOOTH
        else -> null
    }

    private fun routeDevices(): List<AudioDeviceInfo> {
        val am = audioManager()
        return if (Build.VERSION.SDK_INT >= 31) am.availableCommunicationDevices
        else am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList()
    }

    private fun preferredRoute(fallback: Route, devices: List<AudioDeviceInfo>): Route {
        val routes = devices.mapNotNull { routeOf(it.type) }.toSet()
        return when {
            Route.BLUETOOTH in routes -> Route.BLUETOOTH
            Route.HEADSET in routes -> Route.HEADSET
            fallback == Route.SPEAKER -> Route.SPEAKER
            else -> Route.EARPIECE
        }
    }

    fun outputs(): List<Output> {
        val devices = routeDevices()
        val headset = devices.firstOrNull { routeOf(it.type) == Route.HEADSET }
        val bluetooth = devices.firstOrNull { routeOf(it.type) == Route.BLUETOOTH }
        return listOfNotNull(
            if (headset != null) Output(Route.HEADSET, headset.productName.toString())
            else Output(Route.EARPIECE, ctx.getString(R.string.call_route_phone)),
            Output(Route.SPEAKER, ctx.getString(R.string.call_speaker)),
            bluetooth?.let { Output(Route.BLUETOOTH, it.productName.toString()) },
        )
    }

    @Suppress("DEPRECATION")
    private fun applyRoute(route: Route, devices: List<AudioDeviceInfo>) {
        val am = audioManager()
        if (Build.VERSION.SDK_INT >= 31) {
            val device = devices.firstOrNull { routeOf(it.type) == route }
            if (device != null) am.setCommunicationDevice(device) else am.clearCommunicationDevice()
            return
        }
        if (route == Route.BLUETOOTH) {
            am.isSpeakerphoneOn = false
            am.startBluetoothSco()
            am.isBluetoothScoOn = true
        } else {
            AudioPlayer.speakerOff(am)
            am.isSpeakerphoneOn = route == Route.SPEAKER
        }
    }

    fun openScreen(context: Context, chatId: String = "") {
        context.startActivity(
            Intent(context, CallActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(CallActivity.EXTRA_CHAT_ID, chatId)
        )
    }
}

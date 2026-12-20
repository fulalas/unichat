package org.unichat.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder

class CallService : Service() {

    companion object {
        private const val NOTIFICATION_ID = 40
        @Volatile private var running = false

        fun start(context: Context) {
            context.startForegroundService(Intent(context, CallService::class.java))
        }

        fun stop(context: Context) {
            if (running) context.stopService(Intent(context, CallService::class.java))
        }

        fun update(context: Context, call: Calls.Call) {
            if (!running || call.phase == Calls.Phase.ENDED || call.phase == Calls.Phase.INCOMING) return
            context.getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, CallNotifications.ongoing(context, call))
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val call = Calls.current
        val notification = if (call != null) CallNotifications.ongoing(this, call)
        else CallNotifications.placeholder(this)
        startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        running = true
        if (call == null) stopSelf()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        running = false
        super.onDestroy()
    }
}

class CallActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            CallNotifications.ACTION_DECLINE -> Calls.decline()
            CallNotifications.ACTION_HANGUP -> Calls.hangup()
        }
    }
}

object CallNotifications {

    const val ACTION_DECLINE = "org.unichat.app.CALL_DECLINE"
    const val ACTION_HANGUP = "org.unichat.app.CALL_HANGUP"

    private const val CHANNEL_INCOMING = "calls_incoming"
    private const val CHANNEL_ONGOING = "calls_ongoing"
    private const val INCOMING_ID = 41

    @Volatile private var channelsReady = false

    private fun ensureChannels(context: Context) {
        if (channelsReady) return
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_INCOMING, context.getString(R.string.channel_calls),
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                setSound(null, null)
                enableVibration(false)
            }
        )
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ONGOING, context.getString(R.string.channel_call_ongoing),
                NotificationManager.IMPORTANCE_LOW,
            )
        )
        channelsReady = true
    }

    private fun screenIntent(context: Context, answer: Boolean): PendingIntent =
        PendingIntent.getActivity(
            context, if (answer) 1 else 0,
            Intent(context, CallActivity::class.java)
                .setAction(if (answer) CallActivity.ACTION_ANSWER else CallActivity.ACTION_SHOW)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    private fun actionIntent(context: Context, action: String): PendingIntent =
        PendingIntent.getBroadcast(
            context, action.hashCode(),
            Intent(context, CallActionReceiver::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    private fun base(context: Context, channel: String, call: Calls.Call): Notification.Builder {
        ensureChannels(context)
        return Notification.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_phone)
            .setContentTitle(call.person.name)
            .setContentText(context.getString(CallActivity.statusRes(call)))
            .setCategory(Notification.CATEGORY_CALL)
            .setOngoing(true)
            .setContentIntent(screenIntent(context, answer = false))
    }

    private fun Notification.Builder.fallbackAction(context: Context, labelRes: Int, intent: PendingIntent) =
        addAction(Notification.Action.Builder(null, context.getString(labelRes), intent).build())

    fun showIncoming(context: Context, call: Calls.Call) {
        val decline = actionIntent(context, ACTION_DECLINE)
        val answer = screenIntent(context, answer = true)
        val builder = base(context, CHANNEL_INCOMING, call)
            .setFullScreenIntent(screenIntent(context, answer = false), true)
        if (Build.VERSION.SDK_INT >= 31) {
            builder.setStyle(Notification.CallStyle.forIncomingCall(call.person, decline, answer))
        } else {
            builder.fallbackAction(context, R.string.call_decline, decline)
                .fallbackAction(context, R.string.call_answer, answer)
        }
        context.getSystemService(NotificationManager::class.java).notify(INCOMING_ID, builder.build())
    }

    fun cancelIncoming(context: Context) {
        context.getSystemService(NotificationManager::class.java).cancel(INCOMING_ID)
    }

    fun ongoing(context: Context, call: Calls.Call): Notification {
        val hangup = actionIntent(context, ACTION_HANGUP)
        val builder = base(context, CHANNEL_ONGOING, call).setOnlyAlertOnce(true)
        if (call.activeSince > 0) {
            builder.setWhen(call.activeSince).setUsesChronometer(true).setShowWhen(true)
        }
        if (Build.VERSION.SDK_INT >= 31) {
            builder.setStyle(Notification.CallStyle.forOngoingCall(call.person, hangup))
        } else {
            builder.fallbackAction(context, R.string.call_hangup, hangup)
        }
        return builder.build()
    }

    fun placeholder(context: Context): Notification {
        ensureChannels(context)
        return Notification.Builder(context, CHANNEL_ONGOING)
            .setSmallIcon(R.drawable.ic_phone)
            .setContentTitle(context.getString(R.string.channel_call_ongoing))
            .build()
    }
}

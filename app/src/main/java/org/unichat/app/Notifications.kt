package org.unichat.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.app.TaskStackBuilder
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap

object Notifications {

    private const val CHANNEL_MESSAGES = "messages"
    private const val GROUP = "org.unichat.app.MESSAGES"
    private const val SUMMARY_ID = 100
    private const val MSG_ID = 1
    private const val SHARED_ID = 2
    private const val MAX_LINES = 6
    const val ACTION_OPEN_SHARED = "org.unichat.app.OPEN_SHARED"

    private data class Line(val sender: String, val text: String, val time: Long)

    private class ChatNotif {
        val lines = ArrayDeque<Line>()
        var count = 0
    }

    private val history = ConcurrentHashMap<String, ChatNotif>()

    fun ensureChannel(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        val name = context.getString(R.string.channel_messages)
        val existing = manager.getNotificationChannel(CHANNEL_MESSAGES)
        if (existing != null) {
            if (existing.name != name) {
                existing.name = name
                manager.createNotificationChannel(existing)
            }
            return
        }
        val channel = NotificationChannel(
            CHANNEL_MESSAGES, name, NotificationManager.IMPORTANCE_HIGH
        )
        channel.enableVibration(true)
        manager.createNotificationChannel(channel)
    }

    fun notifyMessage(
        context: Context,
        chatId: String,
        chatName: String,
        senderName: String,
        preview: String,
        isGroup: Boolean,
        timeSent: Long,
        chatAvatarPath: String,
        senderAvatarPath: String,
    ) {
        ensureChannel(context)
        val whenMs = if (timeSent > 0) timeSent * 1000 else System.currentTimeMillis()
        val chat = history.computeIfAbsent(chatId) { ChatNotif() }
        val count = synchronized(chat) {
            chat.lines.addLast(Line(if (isGroup) senderName else chatName, preview, whenMs))
            while (chat.lines.size > MAX_LINES) chat.lines.removeFirst()
            ++chat.count
        }

        val manager = context.getSystemService(NotificationManager::class.java)
        if (!Prefs.flag(context, Prefs.NOTIFY_SHOW_SENDER)) {
            postShared(context, manager, alert = true)
            return
        }

        val builder = Notification.Builder(context, CHANNEL_MESSAGES)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(chatContentIntent(context, chatId, chatName))
            .setDeleteIntent(dismissIntent(context, chatId))
            .setAutoCancel(true)
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setGroup(GROUP)
            .setWhen(whenMs)
        if (Prefs.flag(context, Prefs.NOTIFY_SHOW_PREVIEW)) {
            builder.setStyle(messagingStyle(context, chat, chatName, senderName, isGroup, senderAvatarPath))
        } else {
            builder.setContentTitle(chatName).setContentText(newMessages(context, count))
        }
        if (chatAvatarPath.isNotEmpty()) {
            builder.setLargeIcon(Icon.createWithFilePath(chatAvatarPath))
        }

        manager.notify(chatId, MSG_ID, builder.build())
        syncSummary(context, manager)
    }

    private fun messagingStyle(
        context: Context, chat: ChatNotif, chatName: String, senderName: String,
        isGroup: Boolean, senderAvatarPath: String,
    ): Notification.MessagingStyle {
        val self = Person.Builder().setName(context.getString(R.string.you)).build()
        val style = Notification.MessagingStyle(self)
        if (isGroup) {
            style.conversationTitle = chatName
            style.isGroupConversation = true
        }
        val senderIcon = if (senderAvatarPath.isNotEmpty())
            Icon.createWithFilePath(senderAvatarPath) else null
        val iconOwner = if (isGroup) senderName else chatName
        synchronized(chat) {
            for (line in chat.lines) {
                val person = Person.Builder().setName(line.sender)
                if (senderIcon != null && line.sender == iconOwner) person.setIcon(senderIcon)
                style.addMessage(line.text, line.time, person.build())
            }
        }
        return style
    }

    private fun newMessages(context: Context, count: Int): String =
        context.resources.getQuantityString(R.plurals.new_messages, count, count)

    private fun mainIntent(context: Context, action: String? = null): PendingIntent =
        PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE
        )

    private fun dismissIntent(context: Context, chatId: String): PendingIntent =
        PendingIntent.getService(
            context, 0,
            Intent(context, WmService::class.java)
                .setAction(WmService.ACTION_NOTIF_DISMISSED)
                .setData(android.net.Uri.parse("unichat:dismiss:$chatId"))
                .putExtra("chatId", chatId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

    private fun postShared(context: Context, manager: NotificationManager, alert: Boolean) {
        val total = history.values.sumOf { synchronized(it) { it.count } }
        if (total == 0) {
            manager.cancel(SHARED_ID)
            return
        }
        val builder = Notification.Builder(context, CHANNEL_MESSAGES)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.app_name))
            .setContentText(newMessages(context, total))
            .setContentIntent(mainIntent(context, ACTION_OPEN_SHARED))
            .setDeleteIntent(dismissIntent(context, ""))
            .setAutoCancel(true)
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setOnlyAlertOnce(!alert)
        if (Prefs.flag(context, Prefs.NOTIFY_SHOW_PREVIEW)) {
            val style = Notification.InboxStyle()
            history.values.flatMap { synchronized(it) { it.lines.toList() } }
                .sortedBy { it.time }.takeLast(MAX_LINES)
                .forEach { style.addLine(it.text) }
            builder.setStyle(style)
        }
        manager.notify(SHARED_ID, builder.build())
    }

    fun reset(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        for (tag in liveChatNotifications(manager)) manager.cancel(tag, MSG_ID)
        manager.cancel(SHARED_ID)
        manager.cancel(SUMMARY_ID)
        history.clear()
    }

    private fun syncSummary(
        context: Context,
        manager: NotificationManager,
        liveCount: Int = liveChatNotifications(manager).size,
        refreshShared: Boolean = true,
    ) {
        if (refreshShared && !Prefs.flag(context, Prefs.NOTIFY_SHOW_SENDER)) {
            postShared(context, manager, alert = false)
        }
        if (liveCount >= 2) {
            val summary = Notification.Builder(context, CHANNEL_MESSAGES)
                .setSmallIcon(R.drawable.ic_notification)
                .setGroup(GROUP)
                .setGroupSummary(true)
                .setAutoCancel(true)
                .setContentIntent(mainIntent(context))
                .build()
            manager.notify(SUMMARY_ID, summary)
        } else {
            manager.cancel(SUMMARY_ID)
        }
    }

    private fun liveChatNotifications(manager: NotificationManager): List<String> =
        try {
            manager.activeNotifications
                .filter { it.id == MSG_ID }
                .mapNotNull { it.tag }
        } catch (e: Exception) {
            history.keys.toList()
        }

    fun chatContentIntent(context: Context, chatId: String, chatName: String? = null): PendingIntent {
        val openIntent = Intent(context, ChatActivity::class.java)
            .putExtra("chatId", chatId)
            .setAction("open_" + chatId)
        if (chatName != null) openIntent.putExtra("chatName", chatName)
        return TaskStackBuilder.create(context)
            .addNextIntentWithParentStack(openIntent)
            .getPendingIntent(
                chatId.hashCode(),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
    }

    fun rekey(context: Context, fromId: String, toId: String) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.cancel(fromId, MSG_ID)
        val moved = history.remove(fromId)
        if (moved != null) {
            val (lines, count) = synchronized(moved) { moved.lines.toList() to moved.count }
            val target = history.computeIfAbsent(toId) { ChatNotif() }
            synchronized(target) {
                val merged = (target.lines + lines).sortedBy { it.time }.takeLast(MAX_LINES)
                target.lines.clear()
                target.lines.addAll(merged)
                target.count += count
            }
        }
        syncSummary(context, manager, refreshShared = moved != null)
    }

    fun cancel(context: Context, chatId: String) {
        val removed = history.remove(chatId) != null
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.cancel(chatId, MSG_ID)
        syncSummary(context, manager, refreshShared = removed)
    }

    fun onDismissed(context: Context, chatId: String) {
        if (chatId.isEmpty()) history.clear() else history.remove(chatId)
        syncSummary(context, context.getSystemService(NotificationManager::class.java))
    }

    fun cancelMessagesFor(context: Context, owns: (String) -> Boolean) {
        val manager = context.getSystemService(NotificationManager::class.java)
        val (mine, others) = liveChatNotifications(manager).partition(owns)
        for (tag in mine) manager.cancel(tag, MSG_ID)
        val removed = history.keys.removeAll { owns(it) }
        syncSummary(context, manager, others.size, removed)
    }
}

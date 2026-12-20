package org.unichat.app

import android.content.Context
import android.net.ConnectivityManager
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

object FullSync : Bridge.UiListener {
    private const val CHAT_TIMEOUT_MS = 15 * 60_000L
    private const val BUSY_WAIT_MS = 5_000L
    private const val NETWORK_WAIT_MS = 30_000L

    private val worker = Executors.newSingleThreadExecutor()

    private class Job(val proto: String) {
        @Volatile var done = 0
        @Volatile var total = 0
    }

    private class Wait(val chatId: String) {
        val latch = CountDownLatch(1)
        @Volatile var progress = -1
    }

    @Volatile private var job: Job? = null
    @Volatile private var waiting: Wait? = null

    val runningProto: String? get() = job?.proto
    val done: Int get() = job?.done ?: 0
    val total: Int get() = job?.total ?: 0

    @Synchronized
    fun start(ctx: Context, proto: String): Boolean {
        if (job != null || !Bridge.canSyncAllHistory(proto)) return false
        val mine = Job(proto)
        job = mine
        val app = ctx.applicationContext
        Bridge.addListener(this)
        worker.execute { run(app, mine) }
        return true
    }

    @Synchronized
    fun stop() {
        job = null
        waiting?.latch?.countDown()
    }

    override fun onChatSyncProgress(chatId: String, progress: Int) {
        val w = waiting ?: return
        if (w.chatId != chatId || progress in 0..99) return
        w.progress = progress
        w.latch.countDown()
    }

    private fun unmetered(ctx: Context): Boolean {
        val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return true
        return cm.activeNetwork != null && !cm.isActiveNetworkMetered
    }

    private fun syncChat(chatId: String, alive: () -> Boolean): Boolean {
        val w = Wait(chatId)
        waiting = w
        try {
            for (attempt in 1..12) {
                if (!alive()) return false
                if (Bridge.syncAllHistory(chatId)) {
                    w.latch.await(CHAT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                    return w.progress >= 100
                }
                Thread.sleep(BUSY_WAIT_MS)
            }
            return false
        } finally {
            waiting = null
        }
    }

    private fun run(ctx: Context, mine: Job) {
        val proto = mine.proto
        val account = Accounts.of(proto)
        val alive = { job === mine && account.isLinked() && Prefs.protoEnabled(ctx, proto) }
        try {
            if (!alive()) return
            val chats = Bridge.visibleChats()
                .filter { Accounts.ofChat(it.id).proto == proto && !isNewsletterId(it.id) }
                .map { it.id }
            val synced = Prefs.fullSynced(ctx, proto).filterTo(HashSet()) { it in chats }
            mine.total = chats.size
            mine.done = synced.size
            Bridge.notifyFullSync(proto)
            var failed = 0
            for (chatId in chats.filter { it !in synced }) {
                while (alive() && !unmetered(ctx)) Thread.sleep(NETWORK_WAIT_MS)
                if (!alive()) return
                val ok = syncChat(chatId, alive)
                if (!alive()) return
                if (ok) {
                    synced.add(chatId)
                    Prefs.setFullSynced(ctx, proto, synced)
                } else {
                    failed++
                }
                mine.done++
                Bridge.notifyFullSync(proto)
            }
            if (failed == 0) {
                Prefs.setFullSynced(ctx, proto, emptySet())
                Bridge.toastUi(R.string.full_sync_done)
            } else {
                Bridge.toastUi(R.string.full_sync_partial)
            }
        } catch (_: InterruptedException) {
        } finally {
            synchronized(this) { if (job === mine) job = null }
            Bridge.notifyFullSync(proto)
        }
    }
}

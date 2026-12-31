package io.nekohasekai.sagernet.bg

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import io.nekohasekai.sagernet.Action
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.ktx.Logs

/**
 * One shared "restart everything" path for the main FAB and the Quick Settings tile.
 *
 * Flow: sender -> explicit broadcast to this receiver in the main process -> background
 * process receives Action.RESTART, stops VPN/core and exits -> receiver starts a fresh
 * VpnService process -> new Application/Libcore/core/tun is created.
 */
object RestartCoordinator {
    const val ACTION_REQUEST_RESTART = "io.nekohasekai.sagernet.action.REQUEST_FULL_RESTART"
    private const val EXTRA_REASON = "reason"
    private const val GUARD_MS = 8000L

    @Volatile
    private var pendingUntil = 0L

    fun isPending(): Boolean = SystemClock.elapsedRealtime() < pendingUntil

    fun markPending() {
        pendingUntil = SystemClock.elapsedRealtime() + GUARD_MS
    }

    fun clearPending() {
        pendingUntil = 0L
    }

    fun requestRestart(context: Context, reason: String) {
        if (isPending()) return
        markPending()
        val app = context.applicationContext
        app.sendBroadcast(
            Intent(app, RestartCoordinatorReceiver::class.java)
                .setAction(ACTION_REQUEST_RESTART)
                .putExtra(EXTRA_REASON, reason)
        )
    }
}

class RestartCoordinatorReceiver : BroadcastReceiver() {

    companion object {
        private const val BG_STOP_DELAY_MS = 1100L
        @Volatile
        private var lastHandledAt = 0L
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != RestartCoordinator.ACTION_REQUEST_RESTART) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastHandledAt < 3000L) return
        lastHandledAt = now
        RestartCoordinator.markPending()

        val app = context.applicationContext
        val reason = intent.getStringExtra("reason") ?: "manual"
        Logs.i("Full restart requested: $reason")

        // goAsync keeps the main process alive while the old :bg process is being replaced.
        val pending = goAsync()
        val handler = Handler(Looper.getMainLooper())

        // Stop VpnService and terminate the old :bg process so Application/Libcore get recreated.
        app.sendBroadcast(Intent(Action.RESTART).setPackage(app.packageName))

        handler.postDelayed({
            try {
                SagerNet.startService()
            } catch (e: Throwable) {
                Logs.w(e)
            } finally {
                pending.finish()
            }
        }, BG_STOP_DELAY_MS)
    }
}

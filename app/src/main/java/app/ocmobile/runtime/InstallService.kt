package app.ocmobile.runtime

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.os.PowerManager
import androidx.core.content.ContextCompat
import app.ocmobile.Graph
import app.ocmobile.MainActivity
import app.ocmobile.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/**
 * Keeps the long Ubuntu/proot download and extraction alive with a foreground notification
 * and a PARTIAL_WAKE_LOCK: turning the screen off must never interrupt the install.
 */
class InstallService : Service() {
    companion object {
        const val ACTION_START = "app.ocmobile.INSTALL"
        private const val CHANNEL = "install"
        private const val ID = 2
        private const val TIMEOUT_MS = 30 * 60 * 1000L

        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, InstallService::class.java).setAction(ACTION_START))
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var wake: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createChannel()
        startForeground(ID, notification("Preparing Ubuntu and OpenRemote…"))
        if (wake == null) {
            val pm = getSystemService(PowerManager::class.java)
            wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ocmobile:install").apply {
                setReferenceCounted(false)
                acquire(TIMEOUT_MS)
            }
        }
        scope.launch {
            launch {
                Graph.runtime.state.collect { s ->
                    val text = when (s) {
                        is RuntimeState.Installing -> s.step + (s.detail.takeIf { it.isNotBlank() }?.let { " · $it" } ?: "")
                        is RuntimeState.InstallFailed -> "Install failed: ${s.message}"
                        is RuntimeState.Stopped -> "Ready"
                        else -> "Installing…"
                    }
                    getSystemService(NotificationManager::class.java).notify(ID, notification(text))
                }
            }
            runCatching { Graph.runtime.install() }
            finish()
        }
        return START_NOT_STICKY
    }

    private fun finish() {
        wake?.let { if (it.isHeld) it.release() }
        wake = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        wake?.let { if (it.isHeld) it.release() }
        wake = null
        scope.cancel()
        super.onDestroy()
    }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "OpenRemote installation", NotificationManager.IMPORTANCE_LOW))
        }
    }

    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("OpenRemote")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }
}

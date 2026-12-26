package solutions.semweb.nook.relaying

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import solutions.semweb.nook.LogUtils
import solutions.semweb.nook.R

/**
 * Keeps NooK alive for the few minutes in which a second line is needed and nothing is on the screen.
 * The notification says why. It ends by itself with the last reason.
 */
class LineService : Service() {

    companion object {
        private const val TAG = "LineService"
        private const val NOTIFICATION_ID = 2101
        private const val MAX_AWAKE_MS = 20 * 60_000L

        private class Reason(val title: String, val isUrgent: Boolean)

        private val reasons = LinkedHashMap<String, Reason>()
        private var running: LineService? = null

        /** @param isUrgent the processor must not sleep, a file is arriving */
        fun hold(context: Context, key: String, title: String, isUrgent: Boolean) {
            synchronized(reasons) {
                reasons[key] = Reason(title, isUrgent)
                running?.let {
                    it.update()
                    return
                }
            }
            try {
                context.startForegroundService(Intent(context, LineService::class.java))
            } catch (e: IllegalStateException) {
                // Android does not allow it now: it works as long as NooK is alive for another reason
                LogUtils.d(context, TAG, "In the background, no service")
            }
        }

        fun release(context: Context, key: String) {
            synchronized(reasons) {
                if (reasons.remove(key) == null) return
                LogUtils.d(context, TAG, "Released, ${reasons.size} left")
                running?.update()       // if it is just starting, it will see that there is nothing to do
            }
        }
    }

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        synchronized(reasons) {
            running = this
            // In any case, also if there is nothing to do any more: Android wants it
            goForeground(reasons.values.lastOrNull()?.title ?: getString(R.string.app_name))
            update()
        }
        return START_NOT_STICKY
    }

    /** Only with the lock of the reasons */
    private fun update() {
        val title = reasons.values.lastOrNull()?.title
        if (title == null) {
            running = null
            stopSelf()
            return
        }
        goForeground(title)
        val isUrgent = reasons.values.any { it.isUrgent }
        if (isUrgent && wakeLock == null) {
            wakeLock = (getSystemService(POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "nook:line").apply { acquire(MAX_AWAKE_MS) }
        } else if (!isUrgent) {
            sleepAgain()
        }
    }

    private fun sleepAgain() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    private fun goForeground(title: String) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification(title), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(NOTIFICATION_ID, notification(title))
            }
        } catch (e: RuntimeException) {
            LogUtils.e(this, TAG, "Foreground not allowed: ${e.message}")
        }
    }

    private fun notification(title: String): Notification {
        WebRTCFileTransferNotifier.createNotificationChannel(this)
        return NotificationCompat.Builder(this, WebRTCFileTransferNotifier.CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setOngoing(true)
            .setContentIntent(PendingIntent.getActivity(
                this, NOTIFICATION_ID, packageManager.getLaunchIntentForPackage(packageName) ?: Intent(),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
            .build()
    }

    /** From Android 15 a service of this kind has a daily limit: then it must end at once */
    override fun onTimeout(startId: Int, fgsType: Int) {
        synchronized(reasons) {
            reasons.clear()
            update()
        }
    }

    override fun onDestroy() {
        synchronized(reasons) { if (running === this) running = null }
        sleepAgain()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

package solutions.semweb.nook.call

import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import solutions.semweb.nook.LogUtils

/** Keeps microphone, processor and wifi awake during a call, also with the screen off */
class CallService : Service() {

    companion object {
        private const val TAG = "CallService"
        private const val MAX_CALL = 6 * 60 * 60 * 1000L
        private const val EXTRA_RINGING = "ringing"

        // While NooK waits to call again the service goes on: from the background Android would not give
        // the microphone to a new one
        private var running: CallService? = null

        /** The app must be visible, or the service already running for a call */
        fun start(context: Context) {
            if (running?.hasMicrophone == true) {
                running?.refresh()
                return
            }
            try {
                context.startService(Intent(context, CallService::class.java))
            } catch (e: IllegalStateException) {
                LogUtils.e(context, TAG, "App not visible, service not started")
            }
        }

        /** While ringing: also from the background, where Android allows it for a moment after an SMS */
        fun startRinging(context: Context) {
            if (running?.hasMicrophone == true) {
                running?.refresh()
                return
            }
            try {
                context.startForegroundService(Intent(context, CallService::class.java).putExtra(EXTRA_RINGING, true))
            } catch (e: IllegalStateException) {
                LogUtils.d(context, TAG, "Ringing without service")
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, CallService::class.java))
        }
    }

    private var hasMicrophone = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onCreate() {
        super.onCreate()
        running = this
        goForeground(ringing = true)        // immediately: Android wants it
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.getBooleanExtra(EXTRA_RINGING, false) != true) goForeground(ringing = false)
        holdAwake()
        return START_NOT_STICKY
    }

    /** Something else to show */
    private fun refresh() = (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
        .notify(CallManager.ONGOING_NOTIFICATION, CallManager.getInstance(this).ongoingNotification())

    /** The microphone is asked only for the call itself */
    private fun goForeground(ringing: Boolean) {
        val type = when {
            Build.VERSION.SDK_INT < Build.VERSION_CODES.R -> null
            !ringing -> ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            else -> ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        }
        val calls = CallManager.getInstance(this)
        try {
            val notification = calls.ongoingNotification()
            if (type != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                startForeground(CallManager.ONGOING_NOTIFICATION, notification, type)
            } else {
                startForeground(CallManager.ONGOING_NOTIFICATION, notification)
            }
            if (!ringing) hasMicrophone = true
        } catch (e: RuntimeException) {
            // The call works as long as the app is visible
            LogUtils.e(this, TAG, "Foreground not allowed: ${e.message}")
        }
    }

    @Suppress("DEPRECATION")
    private fun holdAwake() {
        if (wakeLock != null) return
        wakeLock = (getSystemService(POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "nook:call")
            .apply { acquire(MAX_CALL) }
        wifiLock = (applicationContext.getSystemService(WIFI_SERVICE) as WifiManager)
            .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "nook:call")
            .apply { acquire() }
    }

    override fun onDestroy() {
        if (running === this) running = null
        wakeLock?.let { if (it.isHeld) it.release() }
        wifiLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

/** "Reject" and "Hang up" in the notifications */
class CallHangUpReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) = CallManager.getInstance(context).hangUp()
}

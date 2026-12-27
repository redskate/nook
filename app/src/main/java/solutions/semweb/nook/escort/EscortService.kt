package solutions.semweb.nook.escort

import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import solutions.semweb.nook.LogUtils
import solutions.semweb.nook.safeRun

/**
 * As long as somebody may ask where this phone is: a notification that cannot be overlooked, and the permission
 * of Android to look for the position also with the screen off. The GPS itself is off until somebody asks.
 */
class EscortService : Service() {

    companion object {
        private const val TAG = "EscortService"
        private const val LOW_PERCENT = 10
        private var running: EscortService? = null

        /** Beginning is possible only while NooK is on the screen */
        fun update(context: Context, isNeeded: Boolean, mayStart: Boolean) {
            val service = running
            if (service != null) {
                if (isNeeded) service.goForeground() else service.stopSelf()
                return
            }
            if (!isNeeded || !mayStart || !PositionFinder.isAllowed(context)) return
            try {
                context.startForegroundService(Intent(context, EscortService::class.java))
            } catch (e: IllegalStateException) {
                LogUtils.w(context, TAG, "Not now: ${e.message}")
            }
        }
    }

    private val battery = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            val isCharging = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
            if (level >= 0 && scale > 0 && !isCharging && level * 100 / scale <= LOW_PERCENT) {
                EscortManager.getInstance(context).escort.onBatteryLow()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        running = this
        goForeground()          // Android insists on it, also if the journey ends in this very moment
        registerReceiver(battery, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        goForeground()
        // It may have ended while the service was starting
        if (EscortManager.getInstance(this).escort.trips.value.none { it.isMine }) stopSelf()
        return START_NOT_STICKY
    }

    private fun goForeground() {
        val notification = EscortNotifier.ongoing(this, EscortManager.getInstance(this).escort.trips.value.filter { it.isMine })
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(EscortNotifier.ONGOING_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
            } else {
                startForeground(EscortNotifier.ONGOING_ID, notification)
            }
        } catch (e: RuntimeException) {
            LogUtils.e(this, TAG, "Foreground not allowed: ${e.message}")
        }
    }

    override fun onDestroy() {
        if (running === this) running = null
        safeRun(TAG, this) { unregisterReceiver(battery) }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

package solutions.semweb.nook

import android.content.Context
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationManagerCompat

object NotificationHelper {
    private const val TAG = "NotificationHelper"

    /** Returns false if the start must be tried again when the app is visible */
    fun startForegroundNotification(context: Context): Boolean =
        safeRun(
            tag = TAG,
            context = context,
            defaultValue = false,
            onError = { e ->
                LogUtils.e(TAG, "Error starting service", e)
            }
        ) {
            Log.d(TAG, "Starting foreground service...")

            // Check notification permission for Android 13+
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) {
                    Log.d(TAG, "Notification permission not granted")
                    return@safeRun true // nothing to retry
                }
            }

            // Simply start the service - let the service handle the rest
            ForegroundService.startService(context)
        }
}
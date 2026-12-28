package solutions.semweb.nook.escort

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import android.os.PowerManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import solutions.semweb.nook.LogUtils

/** Finds out where the phone is, only with what Android itself has: no service of Google. */
object PositionFinder {

    private const val TAG = "PositionFinder"
    private const val TIME_MS = 45_000L
    private const val GOOD_METRES = 50f

    fun isAllowed(context: Context): Boolean =
        listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
            .any { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    /** The satellites get up to 45 seconds. Without them the last position that Android knows. */
    suspend fun find(context: Context): Fix? {
        if (!isAllowed(context)) return null
        val manager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val awake = (context.getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "nook:position")
        awake.acquire(TIME_MS + 5_000)
        val good = CompletableDeferred<Location>()
        var best: Location? = null
        // The older Androids call all four methods
        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                if (best.let { it == null || location.accuracy <= it.accuracy }) best = location
                if (location.accuracy <= GOOD_METRES) good.complete(location)
            }
            override fun onProviderEnabled(provider: String) {}
            override fun onProviderDisabled(provider: String) {}
            @Deprecated("Only for older versions of Android")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        }
        try {
            for (provider in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
                attempt { if (manager.isProviderEnabled(provider)) manager.requestLocationUpdates(provider, 1_000L, 0f, listener, Looper.getMainLooper()) }
            }
            val found = withTimeoutOrNull(TIME_MS) { good.await() } ?: best ?: lastKnown(manager)
            return found?.let { Fix(it.latitude, it.longitude, it.time) }
        } finally {
            attempt { manager.removeUpdates(listener) }
            if (awake.isHeld) awake.release()
        }
    }

    private fun lastKnown(manager: LocationManager): Location? {
        var last: Location? = null
        attempt {
            for (provider in manager.getProviders(false)) attempt {
                val location = manager.getLastKnownLocation(provider)
                if (location != null && location.time > (last?.time ?: 0L)) last = location
            }
        }
        return last
    }

    /** Android may refuse in the background, or not have this source at all */
    private fun attempt(action: () -> Unit) {
        try {
            action()
        } catch (e: SecurityException) {
            LogUtils.w(null, TAG, "Not allowed now: ${e.message}")
        } catch (e: IllegalArgumentException) {
            LogUtils.w(null, TAG, "Not available: ${e.message}")
        }
    }
}

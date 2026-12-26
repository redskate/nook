// MemoryMonitor.kt
package solutions.semweb.nook

import android.app.ActivityManager
import android.content.Context
import android.os.Debug
import android.os.Handler
import android.os.Looper

class MemoryMonitor(private val context: Context) {
    companion object {
        private const val TAG = "MemoryMonitor"
        private const val UPDATE_INTERVAL_MS = 15000L // 15 seconds
    }

    private val runtime = Runtime.getRuntime()
    private val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
    private val handler = Handler(Looper.getMainLooper())
    private var updateRunnable: Runnable? = null
    private var listener: MemoryUpdateListener? = null

    interface MemoryUpdateListener {
        fun onMemoryUpdate(stats: MemoryStats)
    }

    data class MemoryStats(
        val heapUsedMB: Int,
        val heapMaxMB: Int,
        val heapPercent: Int,
        val pssTotalMB: Int,
        val nativeHeapMB: Int,
        val dalvikHeapMB: Int,
        val systemAvailMB: Int,
        val systemTotalMB: Int,
        val timestamp: Long = System.currentTimeMillis()
    )

    fun setListener(listener: MemoryUpdateListener) {
        this.listener = listener
    }

    fun startMonitoring() {
        stopMonitoring()
        updateRunnable = object : Runnable {
            override fun run() {
                val stats = getMemoryStats()
                listener?.onMemoryUpdate(stats)
                handler.postDelayed(this, UPDATE_INTERVAL_MS)
            }
        }
        handler.post(updateRunnable!!)
    }

    fun stopMonitoring() {
        updateRunnable?.let { handler.removeCallbacks(it) }
        updateRunnable = null
    }

    fun getMemoryStats(): MemoryStats {
        val memInfo = Debug.MemoryInfo()
        Debug.getMemoryInfo(memInfo)

        val memoryInfo = ActivityManager.MemoryInfo()
        activityManager.getMemoryInfo(memoryInfo)

        val heapUsed = (runtime.totalMemory() - runtime.freeMemory()) / (1024 * 1024)
        val heapMax = runtime.maxMemory() / (1024 * 1024)
        val percent = ((heapUsed.toFloat() / heapMax) * 100).toInt()

        return MemoryStats(
            heapUsedMB = heapUsed.toInt(),
            heapMaxMB = heapMax.toInt(),
            heapPercent = percent,
            pssTotalMB = memInfo.totalPss / 1024,
            nativeHeapMB = memInfo.nativePss / 1024,
            dalvikHeapMB = memInfo.dalvikPss / 1024,
            systemAvailMB = (memoryInfo.availMem / (1024 * 1024)).toInt(),
            systemTotalMB = (memoryInfo.totalMem / (1024 * 1024)).toInt()
        )
    }

    fun getFormattedStats(stats: MemoryStats): String {
        val ts = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault())
            .format(java.util.Date(stats.timestamp))
        val pressure = when {
            stats.heapPercent > 85 -> "🔴"
            stats.heapPercent > 70 -> "🟡"
            else -> "🟢"
        }
        /*
        Heap = Heap (Dalvik)
        Real = PSS (memoria reale)
        Disp = System RAM disponibile/totale
         */
        return """
        $ts ${pressure} Heap:${stats.heapUsedMB}/${stats.heapMaxMB}(${stats.heapPercent}%) Real:${stats.pssTotalMB} RAM:${stats.systemAvailMB}/${stats.systemTotalMB} (MB)
    """.trimIndent()
    }
}
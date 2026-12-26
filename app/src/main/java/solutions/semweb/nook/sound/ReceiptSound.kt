package solutions.semweb.nook.sound

import android.content.Context
import android.media.AudioAttributes
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.SystemClock
import androidx.core.net.toUri
import solutions.semweb.nook.SharedPreferencesManager
import solutions.semweb.nook.call.CallManager
import solutions.semweb.nook.safeRun

/**
 * The sound for a decryption receipt (blue tick or red cross). Silent until the user chooses one.
 * It follows the notification volume and the silent mode of the phone.
 */
object ReceiptSound {
    private const val TAG = "ReceiptSound"
    private const val PAUSE_MS = 1_500L     // many receipts at once: one sound is enough

    private var current: Ringtone? = null   // without a reference it could stop in the middle
    private var lastPlayed = 0L

    fun play(context: Context) {
        safeRun(TAG, context) {
            val sound = SharedPreferencesManager.getInstance(context).receiptSoundUri
            if (sound.isEmpty() || CallManager.getInstance(context).isInCall || !isTime()) return@safeRun
            start(context, sound)
        }
    }

    /** Also to let the user hear what has been chosen */
    @Synchronized
    fun start(context: Context, sound: String) {
        current?.stop()
        current = RingtoneManager.getRingtone(context.applicationContext, sound.toUri())?.apply {
            audioAttributes = AudioAttributes.Builder()
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                .build()
            play()
        }
    }

    @Synchronized
    private fun isTime(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (lastPlayed != 0L && now - lastPlayed < PAUSE_MS) return false
        lastPlayed = now
        return true
    }
}

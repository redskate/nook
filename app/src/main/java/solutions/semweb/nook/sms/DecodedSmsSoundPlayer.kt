// File: DecodedSmsSoundPlayer.kt (versione semplificata)
package solutions.semweb.nook.sms

import android.content.Context
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import solutions.semweb.nook.Constants
import solutions.semweb.nook.LogUtils
import solutions.semweb.nook.SharedPreferencesManager
import solutions.semweb.nook.safeRun

/**
 * Utility class to play sound and vibration for successfully decoded SMS messages
 */
object DecodedSmsSoundPlayer {
    private const val TAG = "DecodedSmsSoundPlayer"

    fun playDecodedSmsSound(context: Context) {
        safeRun(TAG, context) {
            val prefs = SharedPreferencesManager.getInstance(context)

            // 1. Handle VIBRATION if enabled
            if (prefs.vibrationEnabled) {
                triggerVibration(context)
            }

            // 2. Handle SOUND (only if custom sound is set)
            val soundUriString = prefs.notificationSoundUri
            if (soundUriString.isNotEmpty() && soundUriString != Constants.DEFAULT_NOTIFICATION_SOUND_URI) {
                playCustomSound(context, soundUriString)
            }
        }
    }

    private fun triggerVibration(context: Context) {
        safeRun(TAG, context) {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vibratorManager = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                vibratorManager.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }

            if (!vibrator.hasVibrator()) return@safeRun

            val pattern = longArrayOf(0, 500, 250, 500) // vibra, pausa, vibra

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(VibrationEffect.createWaveform(pattern, -1))
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(pattern, -1)
            }

            LogUtils.d(context, TAG, "📳 Vibration triggered")
        }
    }

    private fun playCustomSound(context: Context, soundUriString: String) {
        safeRun(TAG, context) {
            val soundUri = Uri.parse(soundUriString)
            val ringtone = RingtoneManager.getRingtone(context, soundUri)

            if (ringtone != null) {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) {
                    @Suppress("DEPRECATION")
                    ringtone.streamType = android.media.AudioManager.STREAM_NOTIFICATION
                }
                ringtone.play()
                LogUtils.d(context, TAG, "🔔 Playing sound")
            }
        }
    }
}
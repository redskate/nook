package solutions.semweb.nook.call

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.ToneGenerator
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.Settings
import solutions.semweb.nook.LogUtils
import java.io.IOException

/** Ringtone, tones, and where the voice comes out. Only from the main thread. */
class CallSounds(private val context: Context) {

    companion object {
        private const val TAG = "CallSounds"

        // Without loudspeaker: the first one that is connected
        private val PRIVATE_DEVICES = listOf(
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
        )
    }

    private val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    @Suppress("DEPRECATION")
    private val vibrator = context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator

    private var ringtone: MediaPlayer? = null
    private var tone: ToneGenerator? = null
    private var inCall = false

    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        .setAudioAttributes(AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build())
        .setOnAudioFocusChangeListener { }
        .build()

    /** The partner is calling. Respects silent and vibration mode. */
    fun ring() {
        stopTones()
        if (audio.ringerMode != AudioManager.RINGER_MODE_SILENT) {
            vibrator.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 800, 1200), 0))
        }
        if (audio.ringerMode != AudioManager.RINGER_MODE_NORMAL) return

        val player = MediaPlayer()
        try {
            player.setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build())
            player.setDataSource(context, Settings.System.DEFAULT_RINGTONE_URI)
            player.isLooping = true
            player.prepare()
            player.start()
            ringtone = player
        } catch (e: IOException) {
            noRingtone(player, e)
        } catch (e: RuntimeException) {
            noRingtone(player, e)
        }
    }

    // No ringtone chosen in Android: vibration and screen are enough
    private fun noRingtone(player: MediaPlayer, e: Exception) {
        player.release()
        LogUtils.e(context, TAG, "Ringtone not available: ${e.message}")
    }

    /** We are calling: the phone of the partner is ringing */
    fun ringback() = playTone(ToneGenerator.TONE_SUP_RINGTONE, -1)

    fun ended() = playTone(ToneGenerator.TONE_PROP_PROMPT, 300)

    private fun playTone(type: Int, duration: Int) {
        stopTones()
        try {
            tone = ToneGenerator(AudioManager.STREAM_VOICE_CALL, 50).apply { startTone(type, duration) }
        } catch (e: RuntimeException) {
            LogUtils.e(context, TAG, "Tone not available: ${e.message}")
        }
    }

    fun stopTones() {
        vibrator.cancel()
        ringtone?.release()
        ringtone = null
        tone?.release()
        tone = null
    }

    fun enterCall(speaker: Boolean) {
        if (!inCall) {
            inCall = true
            audio.requestAudioFocus(focus)
            audio.mode = AudioManager.MODE_IN_COMMUNICATION
        }
        setSpeaker(speaker)
    }

    @Suppress("DEPRECATION")
    fun setSpeaker(on: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val devices = audio.availableCommunicationDevices
            val device = if (on) {
                devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
            } else {
                PRIVATE_DEVICES.firstNotNullOfOrNull { type -> devices.firstOrNull { it.type == type } }
            }
            if (device != null) audio.setCommunicationDevice(device) else audio.clearCommunicationDevice()
        } else {
            audio.isSpeakerphoneOn = on
        }
    }

    @Suppress("DEPRECATION")
    fun leaveCall() {
        if (!inCall) return
        inCall = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            audio.clearCommunicationDevice()
        } else {
            audio.isSpeakerphoneOn = false
        }
        audio.mode = AudioManager.MODE_NORMAL
        audio.abandonAudioFocusRequest(focus)
    }
}

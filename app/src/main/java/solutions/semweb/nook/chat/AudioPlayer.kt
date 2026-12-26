package solutions.semweb.nook.chat

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaDataSource
import android.media.MediaPlayer
import java.io.IOException

/** Plays the voice messages inside NooK, one at a time. Only on the main thread. */
class AudioPlayer(context: Context) {

    /** Called with the id of the message that must be drawn again */
    var onChange: (Long) -> Unit = {}
    var onError: () -> Unit = {}

    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()
    private val audioManager = context.getSystemService(AudioManager::class.java)
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        .setAudioAttributes(attributes)
        .setOnAudioFocusChangeListener {
            // A short sound of the phone does not stop us
            if (it == AudioManager.AUDIOFOCUS_LOSS || it == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) stop()
        }
        .build()

    private var player: MediaPlayer? = null
    private var source: MediaDataSource? = null
    private var isReady = false

    var messageId = 0L
        private set

    fun isPlaying(id: Long): Boolean = player != null && id == messageId

    /** Milliseconds: where we are, and how long it is */
    fun progress(): Pair<Int, Int>? = player?.takeIf { isReady }?.let { it.currentPosition to it.duration }

    fun play(id: Long, file: ChatFile) {
        stop()
        messageId = id
        try {
            val content = file.mediaSource()
            source = content
            val new = MediaPlayer()     // no apply { }: there stop() would be that of MediaPlayer
            player = new
            new.setAudioAttributes(attributes)
            new.setDataSource(content)
            new.setOnPreparedListener {
                if (new === player) {
                    isReady = true
                    audioManager.requestAudioFocus(focus)
                    new.start()
                    onChange(id)
                }
            }
            new.setOnCompletionListener { stop() }
            new.setOnErrorListener { _, _, _ -> fail(); true }
            new.prepareAsync()
            onChange(id)
        } catch (e: IOException) {
            fail()
        } catch (e: IllegalStateException) {
            fail()
        }
    }

    private fun fail() {
        stop()
        onError()
    }

    fun stop() {
        val old = messageId
        player?.release()
        player = null
        try {
            source?.close()
        } catch (e: IOException) {
            // nothing more to read
        }
        source = null
        isReady = false
        messageId = 0L
        audioManager.abandonAudioFocusRequest(focus)
        if (old != 0L) onChange(old)
    }
}

package solutions.semweb.nook.video

import android.annotation.SuppressLint
import android.content.Context
import android.media.MediaPlayer
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.widget.MediaController
import solutions.semweb.nook.chat.ChatFile
import java.io.IOException

/** Like the VideoView of Android, but the video comes from a ChatFile: it is never written to disk in clear */
class ChatVideoView @JvmOverloads constructor(
    context: Context, attributes: AttributeSet? = null
) : SurfaceView(context, attributes), SurfaceHolder.Callback, MediaController.MediaPlayerControl {

    var onError: () -> Unit = {}

    private var file: ChatFile? = null
    private var player: MediaPlayer? = null
    private var isReady = false
    private var startPosition = 0
    private var pictureWidth = 0
    private var pictureHeight = 0
    private val controls = MediaController(context)

    init {
        holder.addCallback(this)
    }

    fun play(file: ChatFile, position: Int) {
        this.file = file
        startPosition = position
        if (holder.surface.isValid) open()
    }

    private fun open() {
        val content = file ?: return
        close()
        try {
            val new = MediaPlayer()
            player = new
            new.setDataSource(content.mediaSource())    // closed by the player itself
            new.setDisplay(holder)
            new.setScreenOnWhilePlaying(true)
            new.setOnVideoSizeChangedListener { _, width, height ->
                pictureWidth = width
                pictureHeight = height
                requestLayout()
            }
            new.setOnPreparedListener {
                isReady = true
                if (startPosition > 0) new.seekTo(startPosition)
                new.start()
                controls.setMediaPlayer(this)
                controls.setAnchorView(this)
                controls.isEnabled = true
                controls.show()
            }
            new.setOnCompletionListener { controls.show(0) }
            new.setOnErrorListener { _, _, _ -> close(); onError(); true }
            new.prepareAsync()
        } catch (e: IOException) {
            close()
            onError()
        } catch (e: IllegalStateException) {
            close()
            onError()
        }
    }

    fun close() {
        controls.hide()
        isReady = false
        player?.release()
        player = null
    }

    // ---------- surface ----------

    override fun surfaceCreated(holder: SurfaceHolder) = open()
    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        startPosition = currentPosition
        close()
    }

    /** As big as possible, with the proportions of the video */
    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val width = MeasureSpec.getSize(widthSpec)
        val height = MeasureSpec.getSize(heightSpec)
        if (pictureWidth <= 0 || pictureHeight <= 0) return setMeasuredDimension(width, height)
        val scale = minOf(width.toFloat() / pictureWidth, height.toFloat() / pictureHeight)
        setMeasuredDimension((pictureWidth * scale).toInt(), (pictureHeight * scale).toInt())
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN && isReady) {
            if (controls.isShowing) controls.hide() else controls.show()
        }
        return true
    }

    // ---------- MediaPlayerControl ----------

    override fun start() { if (isReady) player?.start() }
    override fun pause() { if (isReady) player?.pause() }
    override fun getDuration(): Int = if (isReady) player?.duration ?: 0 else 0
    override fun getCurrentPosition(): Int = if (isReady) player?.currentPosition ?: 0 else startPosition
    override fun seekTo(position: Int) { if (isReady) player?.seekTo(position) else startPosition = position }
    override fun isPlaying(): Boolean = isReady && player?.isPlaying == true
    override fun getBufferPercentage(): Int = 100
    override fun canPause(): Boolean = true
    override fun canSeekBackward(): Boolean = true
    override fun canSeekForward(): Boolean = true
    override fun getAudioSessionId(): Int = player?.audioSessionId ?: 0
}

package solutions.semweb.nook.video

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.os.Bundle
import android.util.Size
import android.view.OrientationEventListener
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import solutions.semweb.nook.BaseActivity
import solutions.semweb.nook.R
import solutions.semweb.nook.chat.OwnRecordings
import java.io.File
import java.util.Locale

/** Records a short video, shows it, and gives it back to the chat. It sends nothing itself. */
class VideoMessageActivity : BaseActivity(), VideoRecorder.Listener {

    companion object {
        const val RESULT_PATH = "video_path"
        private const val MIN_MILLIS = 1_000L

        fun intent(context: Context) = Intent(context, VideoMessageActivity::class.java)
    }

    private enum class Phase { CAMERA, RECORDING, REVIEW }

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private lateinit var recorder: VideoRecorder
    private lateinit var frame: FrameLayout
    private lateinit var picture: TextureView
    private lateinit var player: VideoView
    private lateinit var timer: TextView
    private lateinit var orientation: OrientationEventListener

    private var phase = Phase.CAMERA
    private var phoneTurn = 0
    private var wantsFront = true
    private var startedAt = 0L
    private var timerJob: Job? = null
    private var recorded: File? = null
    private var isVisible = false

    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (hasPermissions()) openCamera() else giveUp(getString(R.string.video_permissions_needed))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_video_message)

        recorder = VideoRecorder(this, this)
        frame = findViewById(R.id.video_frame)
        picture = findViewById(R.id.video_picture)
        player = findViewById(R.id.video_player)
        timer = findViewById(R.id.video_timer)

        findViewById<ImageButton>(R.id.video_close).setOnClickListener { finish() }
        findViewById<ImageButton>(R.id.video_record).setOnClickListener { recordOrStop() }
        findViewById<ImageButton>(R.id.video_flip).setOnClickListener {
            wantsFront = !recorder.isFront
            openCamera()
        }
        findViewById<ImageButton>(R.id.video_again).setOnClickListener { again() }
        findViewById<ImageButton>(R.id.video_send).setOnClickListener { giveBack() }

        orientation = object : OrientationEventListener(this) {
            override fun onOrientationChanged(degrees: Int) {
                if (degrees != ORIENTATION_UNKNOWN) phoneTurn = (degrees + 45) / 90 * 90 % 360
            }
        }
        picture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) = openCamera()
            override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) = Unit
            override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit
            override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
                recorder.close()
                return true
            }
        }
        show(Phase.CAMERA)
        if (!hasPermissions()) {
            permissions.launch(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO))
        }
    }

    override fun onStart() {
        super.onStart()
        isVisible = true
        orientation.enable()
        if (phase == Phase.REVIEW) play() else openCamera()
    }

    override fun onStop() {
        isVisible = false
        orientation.disable()
        // Android takes the camera away from hidden apps: what was recorded until now is kept
        if (recorder.isRecording) recorder.stop() else recorder.close()
        player.stopPlayback()
        super.onStop()
    }

    override fun onDestroy() {
        scope.cancel()
        recorder.close()
        if (isFinishing) recorded?.delete()         // not sent
        super.onDestroy()
    }

    private fun hasPermissions() = listOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO).all {
        ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
    }

    private fun giveUp(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        finish()
    }

    // ---------- phases ----------

    private fun show(new: Phase) {
        phase = new
        val isReview = new == Phase.REVIEW
        picture.visibility = if (isReview) View.GONE else View.VISIBLE
        player.visibility = if (isReview) View.VISIBLE else View.GONE
        findViewById<View>(R.id.video_camera_buttons).visibility = if (isReview) View.GONE else View.VISIBLE
        findViewById<View>(R.id.video_review).visibility = if (isReview) View.VISIBLE else View.GONE
        findViewById<View>(R.id.video_flip).visibility =
            if (new == Phase.CAMERA && recorder.hasTwoCameras) View.VISIBLE else View.INVISIBLE
        val record = findViewById<ImageButton>(R.id.video_record)
        record.setImageResource(if (new == Phase.RECORDING) R.drawable.ic_stop else R.drawable.ic_video_record)
        record.contentDescription = getString(if (new == Phase.RECORDING) R.string.video_stop else R.string.video_record)
        timer.text = if (new == Phase.CAMERA) getString(R.string.video_max, VideoRecorder.MAX_SECONDS) else timer.text
    }

    private fun openCamera() {
        val texture = picture.surfaceTexture ?: return      // comes later with onSurfaceTextureAvailable
        if (!isVisible || phase != Phase.CAMERA || !hasPermissions()) return
        recorder.open(texture, wantsFront)
    }

    private fun recordOrStop() {
        if (recorder.isRecording) {
            // Less than one second gives no usable file
            if (System.currentTimeMillis() - startedAt >= MIN_MILLIS) recorder.stop()
        } else {
            recorder.start(OwnRecordings.newFile(this, "video", "mp4"), phoneTurn)
        }
    }

    private fun again() {
        player.stopPlayback()
        recorded?.delete()
        recorded = null
        show(Phase.CAMERA)
        openCamera()
    }

    private fun play() {
        val file = recorded ?: return
        player.setVideoPath(file.absolutePath)
        player.setOnPreparedListener { it.isLooping = true }
        player.setOnErrorListener { _, _, _ -> true }
        player.start()
    }

    private fun giveBack() {
        val file = recorded ?: return
        recorded = null                             // now it belongs to the chat
        setResult(Activity.RESULT_OK, Intent().putExtra(RESULT_PATH, file.absolutePath))
        finish()
    }

    // ---------- recorder ----------

    /** The biggest rectangle with the right proportions */
    override fun onPreview(size: Size) {
        frame.post {
            if (frame.width == 0 || frame.height == 0) return@post
            // The phone is upright: width and height of the camera are exchanged
            val scale = minOf(frame.width.toFloat() / size.height, frame.height.toFloat() / size.width)
            val params = picture.layoutParams
            params.width = (size.height * scale).toInt()
            params.height = (size.width * scale).toInt()
            picture.layoutParams = params
        }
    }

    override fun onRecording() {
        startedAt = System.currentTimeMillis()
        show(Phase.RECORDING)
        timerJob?.cancel()
        timerJob = scope.launch {
            while (phase == Phase.RECORDING) {
                val seconds = ((System.currentTimeMillis() - startedAt) / 1000).toInt()
                timer.text = String.format(Locale.ROOT, "%d:%02d / %d:%02d",
                    seconds / 60, seconds % 60, VideoRecorder.MAX_SECONDS / 60, VideoRecorder.MAX_SECONDS % 60)
                delay(250)
            }
        }
    }

    override fun onRecorded(file: File?) {
        timerJob?.cancel()
        if (file == null) {
            Toast.makeText(this, R.string.video_empty, Toast.LENGTH_SHORT).show()
            show(Phase.CAMERA)
            openCamera()
            return
        }
        recorded = file
        show(Phase.REVIEW)
        if (isVisible) play()
    }

    override fun onError(message: String) {
        timerJob?.cancel()
        giveUp(getString(R.string.video_error, message))
    }
}

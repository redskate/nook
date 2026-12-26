package solutions.semweb.nook.photo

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
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import solutions.semweb.nook.BaseActivity
import solutions.semweb.nook.R
import solutions.semweb.nook.chat.ImageSource
import solutions.semweb.nook.chat.OwnRecordings
import solutions.semweb.nook.chat.ZoomImageView
import java.io.File

/** Takes a photo, shows it, and gives it back to the chat. It sends nothing itself. */
class PhotoMessageActivity : BaseActivity(), PhotoCamera.Listener {

    companion object {
        const val RESULT_PATH = "photo_path"

        fun intent(context: Context) = Intent(context, PhotoMessageActivity::class.java)
    }

    private lateinit var camera: PhotoCamera
    private lateinit var frame: FrameLayout
    private lateinit var picture: TextureView
    private lateinit var review: ZoomImageView
    private lateinit var orientation: OrientationEventListener

    private var phoneTurn = 0
    private var wantsFront = false
    private var taken: File? = null
    private var isVisible = false

    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { isGranted ->
        if (isGranted) openCamera() else giveUp(getString(R.string.photo_permission_needed))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_photo_message)

        camera = PhotoCamera(this, this)
        frame = findViewById(R.id.photo_frame)
        picture = findViewById(R.id.photo_picture)
        review = findViewById(R.id.photo_review)

        findViewById<ImageButton>(R.id.photo_close).setOnClickListener { finish() }
        findViewById<ImageButton>(R.id.photo_take).setOnClickListener { take() }
        findViewById<ImageButton>(R.id.photo_light).setOnClickListener {
            camera.switchLight()
            showButtons()
        }
        findViewById<ImageButton>(R.id.photo_flip).setOnClickListener {
            wantsFront = !camera.isFront
            openCamera()
        }
        findViewById<ImageButton>(R.id.photo_again).setOnClickListener { again() }
        findViewById<ImageButton>(R.id.photo_send).setOnClickListener { giveBack() }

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
                camera.close()
                return true
            }
        }
        showButtons()
        if (!hasPermission()) permission.launch(Manifest.permission.CAMERA)
    }

    override fun onStart() {
        super.onStart()
        isVisible = true
        orientation.enable()
        openCamera()
    }

    override fun onStop() {
        isVisible = false
        orientation.disable()
        camera.close()
        super.onStop()
    }

    override fun onDestroy() {
        camera.close()
        if (isFinishing) taken?.delete()            // not sent
        super.onDestroy()
    }

    private fun hasPermission() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun giveUp(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        finish()
    }

    // ---------- screen ----------

    private fun showButtons() {
        val isReview = taken != null
        picture.visibility = if (isReview) View.GONE else View.VISIBLE
        review.visibility = if (isReview) View.VISIBLE else View.GONE
        findViewById<View>(R.id.photo_camera_buttons).visibility = if (isReview) View.GONE else View.VISIBLE
        findViewById<View>(R.id.photo_review_buttons).visibility = if (isReview) View.VISIBLE else View.GONE
        findViewById<View>(R.id.photo_flip).visibility = if (camera.hasTwoCameras) View.VISIBLE else View.INVISIBLE
        findViewById<View>(R.id.photo_light).apply {
            visibility = if (camera.hasLight) View.VISIBLE else View.INVISIBLE
            alpha = if (camera.isLightOn) 1f else 0.5f
        }
    }

    private fun openCamera() {
        val texture = picture.surfaceTexture ?: return      // comes later with onSurfaceTextureAvailable
        if (!isVisible || taken != null || !hasPermission()) return
        camera.open(texture, wantsFront)
        showButtons()
    }

    private fun take() = camera.take(OwnRecordings.newFile(this, "photo", "jpg"), phoneTurn)

    private fun again() {
        taken?.delete()
        taken = null
        showButtons()
        openCamera()
    }

    private fun giveBack() {
        val file = taken ?: return
        taken = null                                // now it belongs to the chat
        setResult(Activity.RESULT_OK, Intent().putExtra(RESULT_PATH, file.absolutePath))
        finish()
    }

    // ---------- camera ----------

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

    override fun onPhoto(file: File) {
        val source = ImageSource.of(file)
        val photo = source?.size()?.let { (width, height) -> source.decode(width / 2, height / 2) }
        if (photo == null) {
            file.delete()
            giveUp(getString(R.string.photo_error, "JPEG"))
            return
        }
        taken = file
        review.setPhoto(photo)
        showButtons()
    }

    override fun onError(message: String) = giveUp(getString(R.string.photo_error, message))
}

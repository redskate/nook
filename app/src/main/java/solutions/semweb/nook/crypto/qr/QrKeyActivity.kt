package solutions.semweb.nook.crypto.qr

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.graphics.drawable.BitmapDrawable
import android.os.Bundle
import android.util.Size
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import solutions.semweb.nook.BaseActivity
import solutions.semweb.nook.R

/**
 * One phone shows the key as a QR code, the other one reads it with the camera.
 * It stores nothing: the key goes back to the panel of the chat only if the user confirms the check number.
 */
class QrKeyActivity : BaseActivity(), QrCamera.Listener {

    companion object {
        private const val EXTRA_SHOW = "show"
        private const val EXTRA_EXISTING = "existing"
        private const val EXTRA_OWN_PHONE = "own_phone"
        private const val EXTRA_ENCODING = "encoding"
        private const val EXTRA_PARTNER = "partner"
        private const val KEY = "nook_qr_key"

        /** Only in memory: a secret has no place in an Intent. It survives a restart of this screen. */
        private var current: QrKey? = null

        /** Shows the key that the chat already uses, for a phone of the partner or another own one. It changes nothing. */
        fun showExisting(activity: AppCompatActivity, partner: String, key: QrKey, forOwnPhone: Boolean) =
            start(activity, partner, show = true, encoding = key.encoding, existing = key, forOwnPhone = forOwnPhone) { }

        /** @param onKey called if the user has confirmed the key */
        fun start(
            activity: AppCompatActivity,
            partner: String,
            show: Boolean,
            encoding: String,
            existing: QrKey? = null,
            forOwnPhone: Boolean = false,
            onKey: (QrKey) -> Unit
        ) {
            current = existing
            var launcher: ActivityResultLauncher<Intent>? = null
            launcher = activity.activityResultRegistry.register(KEY, ActivityResultContracts.StartActivityForResult()) { result ->
                launcher?.unregister()
                val key = current
                current = null
                if (result.resultCode == Activity.RESULT_OK && key != null) onKey(key)
            }
            launcher.launch(
                Intent(activity, QrKeyActivity::class.java)
                    .putExtra(EXTRA_SHOW, show)
                    .putExtra(EXTRA_EXISTING, existing != null)
                    .putExtra(EXTRA_OWN_PHONE, forOwnPhone)
                    .putExtra(EXTRA_ENCODING, encoding)
                    .putExtra(EXTRA_PARTNER, partner)
            )
        }
    }

    private lateinit var camera: QrCamera
    private lateinit var frame: FrameLayout
    private lateinit var picture: TextureView
    private lateinit var code: ImageView
    private var isVisible = false
    private var shows = false
    private var isExisting = false
    private var hasToldWrongCode = false

    /** The code on the screen must not end up in a screenshot, whatever the settings say */
    override val isAlwaysSecure = true

    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { isGranted ->
        if (isGranted) openCamera() else giveUp(getString(R.string.photo_permission_needed))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_qr_key)

        shows = intent.getBooleanExtra(EXTRA_SHOW, false)
        isExisting = intent.getBooleanExtra(EXTRA_EXISTING, false)
        if (isExisting && current == null) {        // NooK was restarted: never show another key in its place
            finish()
            return
        }
        camera = QrCamera(this, this)
        frame = findViewById(R.id.qr_frame)
        picture = findViewById(R.id.qr_picture)
        code = findViewById(R.id.qr_code)

        findViewById<TextView>(R.id.qr_title).text = 
            intent.getStringExtra(EXTRA_PARTNER).orEmpty().let {
                if (it.isEmpty()) getString(R.string.spare_title) else getString(R.string.qr_key_title, it)
            }
        findViewById<ImageButton>(R.id.qr_close).setOnClickListener { finish() }
        findViewById<Button>(R.id.qr_confirm).setOnClickListener {
            if (!isExisting) setResult(Activity.RESULT_OK)      // the key in use is already saved
            finish()
        }
        if (shows) {
            if (current == null) current = QrKey.create(intent.getStringExtra(EXTRA_ENCODING).orEmpty())
            window.attributes = window.attributes.apply {       // the other camera needs a bright screen
                screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_FULL
            }
        } else {
            picture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) = openCamera()
                override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) = Unit
                override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit
                override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
                    camera.close()
                    return true
                }
            }
            if (!hasPermission()) permission.launch(Manifest.permission.CAMERA)
        }
        showState()
    }

    override fun onStart() {
        super.onStart()
        isVisible = true
        openCamera()
    }

    override fun onStop() {
        isVisible = false
        camera.close()
        super.onStop()
    }

    private fun hasPermission() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun giveUp(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        finish()
    }

    private fun showState() {
        val key = current
        findViewById<TextView>(R.id.qr_explanation).text = when {
            isExisting -> getString(
                if (intent.getBooleanExtra(EXTRA_OWN_PHONE, false)) R.string.qr_key_spare_explanation else R.string.qr_key_current_explanation,
                intent.getStringExtra(EXTRA_PARTNER).orEmpty())
            shows -> getString(R.string.qr_key_show_explanation)
            key == null -> getString(R.string.qr_key_scan_explanation)
            else -> getString(R.string.qr_key_scan_done)
        }
        if (isExisting) {
            findViewById<TextView>(R.id.qr_number_title).setText(R.string.qr_key_current_number_title)
            findViewById<Button>(R.id.qr_confirm).setText(R.string.qr_key_current_done)
        }
        picture.visibility = if (key == null) View.VISIBLE else View.GONE
        code.visibility = if (key != null && shows) View.VISIBLE else View.GONE
        if (key != null && shows) code.setImageDrawable(drawing(key.toText()))

        val confirmation = if (key == null) View.INVISIBLE else View.VISIBLE
        findViewById<TextView>(R.id.qr_number).apply {
            visibility = confirmation
            text = key?.checkNumber().orEmpty()
        }
        findViewById<View>(R.id.qr_number_title).visibility = confirmation
        findViewById<View>(R.id.qr_confirm).visibility = confirmation
    }

    /** One pixel for every point: the screen makes it bigger, without softening the edges */
    private fun drawing(text: String): BitmapDrawable {
        val points = QrCodes.write(text)
        val bitmap = Bitmap.createBitmap(points.size, points.size, Bitmap.Config.ARGB_8888)
        points.forEachIndexed { y, row ->
            row.forEachIndexed { x, isBlack -> bitmap.setPixel(x, y, if (isBlack) Color.BLACK else Color.WHITE) }
        }
        return BitmapDrawable(resources, bitmap).apply {
            isFilterBitmap = false
            setAntiAlias(false)
        }
    }

    // ---------- camera ----------

    private fun openCamera() {
        val texture = picture.surfaceTexture ?: return      // comes later with onSurfaceTextureAvailable
        if (shows || current != null || !isVisible || !hasPermission()) return
        camera.open(texture)
    }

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

    override fun onCode(text: String) {
        if (current != null) return
        val key = QrKey.fromText(text)
        if (key == null) {
            if (!hasToldWrongCode) Toast.makeText(this, R.string.qr_key_wrong_code, Toast.LENGTH_LONG).show()
            hasToldWrongCode = true
            return
        }
        current = key
        camera.close()
        showState()
    }

    override fun onError(message: String) = giveUp(getString(R.string.photo_error, message))
}

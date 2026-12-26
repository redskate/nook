package solutions.semweb.nook.photo

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Handler
import android.os.Looper
import android.util.Size
import android.view.Surface
import solutions.semweb.nook.LogUtils
import solutions.semweb.nook.video.VideoRecorder
import java.io.File
import java.io.IOException
import kotlin.math.abs

/**
 * Takes one photo, without any library and without the gallery: it exists only in the private area of NooK.
 * Used only from the main thread, where also all the callbacks arrive.
 */
class PhotoCamera(private val context: Context, private val listener: Listener) {

    interface Listener {
        /** The size as the camera sees it: on an upright phone width and height are exchanged */
        fun onPreview(size: Size)
        fun onPhoto(file: File)
        fun onError(message: String)
    }

    companion object {
        private const val TAG = "PhotoCamera"
        private const val PHOTO_PIXELS = 2048 * 1536        // about 1 MB: good to see, quick to send
        private const val PREVIEW_PIXELS = 1280 * 960

        /** The nearest to the wanted number of pixels, first of all with the proportions 4:3 of the sensors */
        fun choose(sizes: List<Pair<Int, Int>>, pixels: Int): Pair<Int, Int>? = sizes.minWithOrNull(
            compareBy<Pair<Int, Int>> { (w, h) -> if (abs(w * 3 - h * 4) <= 16) 0 else 1 }
                .thenBy { (w, h) -> abs(w * h - pixels) }
        )
    }

    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val main = Handler(Looper.getMainLooper())

    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var previewSurface: Surface? = null
    private var sensorTurn = 90
    private var opening = 0             // only the last opening counts
    private var target: File? = null    // a photo is being taken

    var isFront = false
        private set
    var hasLight = false
        private set
    var isLightOn = false
        private set

    val hasTwoCameras: Boolean
        get() = findCamera(front = true) != null && findCamera(front = false) != null

    @SuppressLint("MissingPermission")      // asked by the screen before
    fun open(texture: SurfaceTexture, front: Boolean) {
        close()
        val mine = ++opening
        try {
            val id = findCamera(front) ?: findCamera(!front)
            if (id == null) {
                listener.onError("no camera")
                return
            }
            val info = manager.getCameraCharacteristics(id)
            isFront = info.get(CameraCharacteristics.LENS_FACING) == CameraMetadata.LENS_FACING_FRONT
            hasLight = info.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            sensorTurn = info.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val sizes = info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val photo = choose(sizes?.getOutputSizes(ImageFormat.JPEG).orEmpty().map { it.width to it.height }, PHOTO_PIXELS)
                ?: (640 to 480)
            val preview = choose(sizes?.getOutputSizes(SurfaceTexture::class.java).orEmpty().map { it.width to it.height }, PREVIEW_PIXELS)
                ?: (640 to 480)

            reader = ImageReader.newInstance(photo.first, photo.second, ImageFormat.JPEG, 2).apply {
                setOnImageAvailableListener({ keep(it) }, main)
            }
            texture.setDefaultBufferSize(preview.first, preview.second)
            previewSurface = Surface(texture)
            listener.onPreview(Size(preview.first, preview.second))

            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    if (mine != opening) {          // closed or changed in the meantime
                        device.close()
                        return
                    }
                    camera = device
                    // The screen has been resized by onPreview(), and Android has changed this too
                    texture.setDefaultBufferSize(preview.first, preview.second)
                    startSession(device)
                }

                override fun onDisconnected(device: CameraDevice) = lost(device, "camera taken by another app")
                override fun onError(device: CameraDevice, error: Int) = lost(device, "camera error $error")

                private fun lost(device: CameraDevice, message: String) {
                    device.close()
                    if (mine != opening) return
                    close()
                    listener.onError(message)
                }
            }, main)
        } catch (e: CameraAccessException) {
            failed(e)
        } catch (e: SecurityException) {
            failed(e)
        } catch (e: IllegalArgumentException) {
            failed(e)
        }
    }

    private fun findCamera(front: Boolean): String? = try {
        val wanted = if (front) CameraMetadata.LENS_FACING_FRONT else CameraMetadata.LENS_FACING_BACK
        manager.cameraIdList.firstOrNull {
            manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == wanted
        }
    } catch (e: CameraAccessException) {
        null
    }

    @Suppress("DEPRECATION")        // the new form exists only from Android 9
    private fun startSession(device: CameraDevice) {
        val surfaces = listOf(previewSurface ?: return, reader?.surface ?: return)
        try {
            device.createCaptureSession(surfaces, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(configured: CameraCaptureSession) {
                    if (camera !== device) return
                    session = configured
                    showPreview()
                }

                override fun onConfigureFailed(configured: CameraCaptureSession) {
                    if (camera === device) failed(IOException("camera not configured"))
                }
            }, main)
        } catch (e: CameraAccessException) {
            failed(e)
        } catch (e: IllegalStateException) {
            failed(e)
        } catch (e: IllegalArgumentException) {
            failed(e)
        }
    }

    private fun request(template: Int, surface: Surface): CaptureRequest.Builder? =
        camera?.createCaptureRequest(template)?.apply {
            addTarget(surface)
            set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
            set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            // A constant light: so the exposure seen in the preview is that of the photo
            set(CaptureRequest.FLASH_MODE, if (isLightOn) CameraMetadata.FLASH_MODE_TORCH else CameraMetadata.FLASH_MODE_OFF)
        }

    private fun showPreview() {
        try {
            val request = request(CameraDevice.TEMPLATE_PREVIEW, previewSurface ?: return) ?: return
            session?.setRepeatingRequest(request.build(), null, main)
        } catch (e: CameraAccessException) {
            failed(e)
        } catch (e: IllegalStateException) {
            failed(e)
        }
    }

    fun switchLight() {
        if (!hasLight) return
        isLightOn = !isLightOn
        showPreview()
    }

    /** The answer is onPhoto(). A second touch in the meantime does nothing. */
    fun take(file: File, phoneTurn: Int) {
        val current = session ?: return
        if (target != null) return
        try {
            val request = request(CameraDevice.TEMPLATE_STILL_CAPTURE, reader?.surface ?: return) ?: return
            request.set(CaptureRequest.JPEG_ORIENTATION, VideoRecorder.turn(sensorTurn, isFront, phoneTurn))
            request.set(CaptureRequest.JPEG_QUALITY, 88.toByte())
            // JPEG_GPS_LOCATION is never set: the photo does not say where it was taken
            target = file
            current.capture(request.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureFailed(session: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) {
                    if (session === current && target != null) failed(IOException("no photo, reason ${failure.reason}"))
                }
            }, main)
        } catch (e: CameraAccessException) {
            failed(e)
        } catch (e: IllegalStateException) {
            failed(e)
        }
    }

    private fun keep(from: ImageReader) {
        try {
            val image = from.acquireNextImage() ?: return
            val bytes = image.use {
                val buffer = it.planes[0].buffer
                ByteArray(buffer.remaining()).also { bytes -> buffer.get(bytes) }
            }
            val file = target ?: return
            file.writeBytes(bytes)
            close()
            listener.onPhoto(file)
        } catch (e: IOException) {
            target?.delete()
            failed(e)
        } catch (e: IllegalStateException) {
            failed(e)
        }
    }

    private fun failed(e: Exception) {
        LogUtils.e(context, TAG, "Photo: ${e.javaClass.simpleName} ${e.message}")
        close()
        listener.onError(e.message ?: e.javaClass.simpleName)
    }

    fun close() {
        opening++
        target = null
        isLightOn = false
        session = null                          // closed together with the camera
        camera?.close()
        camera = null
        reader?.close()
        reader = null
        previewSurface?.release()
        previewSurface = null
    }
}

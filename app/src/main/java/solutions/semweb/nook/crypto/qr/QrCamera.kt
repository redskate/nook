package solutions.semweb.nook.crypto.qr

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
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Size
import android.view.Surface
import solutions.semweb.nook.LogUtils
import solutions.semweb.nook.photo.PhotoCamera

/**
 * Looks for a QR code in what the camera sees. No picture is stored.
 * Used only from the main thread, where also the answers arrive; only the reading happens in the background.
 */
class QrCamera(private val context: Context, private val listener: Listener) {

    interface Listener {
        /** The size as the camera sees it: on an upright phone width and height are exchanged */
        fun onPreview(size: Size)
        /** Comes again for every picture with a code, until close() */
        fun onCode(text: String)
        fun onError(message: String)
    }

    companion object {
        private const val TAG = "QrCamera"
        private const val PIXELS = 1280 * 960
    }

    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val main = Handler(Looper.getMainLooper())

    private var worker: HandlerThread? = null
    private var camera: CameraDevice? = null
    private var reader: ImageReader? = null
    private var previewSurface: Surface? = null
    private var opening = 0             // only the last opening counts

    @SuppressLint("MissingPermission")      // asked by the screen before
    fun open(texture: SurfaceTexture) {
        close()
        val mine = opening
        try {
            val id = manager.cameraIdList.firstOrNull {
                manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraMetadata.LENS_FACING_BACK
            } ?: manager.cameraIdList.firstOrNull()
            if (id == null) {
                listener.onError("no camera")
                return
            }
            val sizes = manager.getCameraCharacteristics(id).get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val seen = PhotoCamera.choose(sizes?.getOutputSizes(ImageFormat.YUV_420_888).orEmpty().map { it.width to it.height }, PIXELS)
                ?: (640 to 480)
            val preview = PhotoCamera.choose(sizes?.getOutputSizes(SurfaceTexture::class.java).orEmpty().map { it.width to it.height }, PIXELS)
                ?: (640 to 480)

            val thread = HandlerThread("QrReader").apply { start() }
            worker = thread
            reader = ImageReader.newInstance(seen.first, seen.second, ImageFormat.YUV_420_888, 2).apply {
                setOnImageAvailableListener({ look(it, mine) }, Handler(thread.looper))
            }
            texture.setDefaultBufferSize(preview.first, preview.second)
            previewSurface = Surface(texture)
            listener.onPreview(Size(preview.first, preview.second))

            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    if (mine != opening) {          // closed in the meantime
                        device.close()
                        return
                    }
                    camera = device
                    // The screen has been resized by onPreview(), and Android has changed this too
                    texture.setDefaultBufferSize(preview.first, preview.second)
                    startSession(device, mine)
                }

                override fun onDisconnected(device: CameraDevice) = lost(device, "camera taken by another app")
                override fun onError(device: CameraDevice, error: Int) = lost(device, "camera error $error")

                private fun lost(device: CameraDevice, message: String) {
                    device.close()
                    if (mine == opening) failed(message)
                }
            }, main)
        } catch (e: CameraAccessException) {
            failed(e.message)
        } catch (e: SecurityException) {
            failed(e.message)
        } catch (e: IllegalArgumentException) {
            failed(e.message)
        }
    }

    @Suppress("DEPRECATION")        // the new form exists only from Android 9
    private fun startSession(device: CameraDevice, mine: Int) {
        val surfaces = listOf(previewSurface ?: return, reader?.surface ?: return)
        try {
            device.createCaptureSession(surfaces, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    if (mine != opening) return
                    try {
                        val request = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                        surfaces.forEach { request.addTarget(it) }
                        request.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
                        request.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                        session.setRepeatingRequest(request.build(), null, main)
                    } catch (e: CameraAccessException) {
                        failed(e.message)
                    } catch (e: IllegalStateException) {
                        failed(e.message)
                    }
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    if (mine == opening) failed("camera not configured")
                }
            }, main)
        } catch (e: CameraAccessException) {
            failed(e.message)
        } catch (e: IllegalStateException) {
            failed(e.message)
        } catch (e: IllegalArgumentException) {
            failed(e.message)
        }
    }

    /** In the background. The pictures that arrive in the meantime are skipped. */
    private fun look(from: ImageReader, mine: Int) {
        val text = try {
            val image = from.acquireLatestImage() ?: return
            image.use {
                val plane = it.planes[0]            // only the brightness, no colors
                val light = ByteArray(plane.rowStride * it.height)
                plane.buffer.get(light, 0, minOf(plane.buffer.remaining(), light.size))
                QrCodes.read(light, plane.rowStride, it.width, it.height)
            }
        } catch (e: IllegalStateException) {
            null                                    // closed while we were reading
        } ?: return
        main.post { if (mine == opening) listener.onCode(text) }
    }

    private fun failed(message: String?) {
        LogUtils.e(context, TAG, "QR camera: $message")
        close()
        listener.onError(message ?: "camera")
    }

    fun close() {
        opening++
        camera?.close()
        camera = null
        // The reader belongs to the thread that reads: closing it here could pull the picture away from under it
        val oldReader = reader
        val oldWorker = worker
        reader = null
        worker = null
        if (oldReader != null && oldWorker != null) {
            Handler(oldWorker.looper).post { oldReader.close() }
        }
        oldWorker?.quitSafely()
        previewSurface?.release()
        previewSurface = null
    }
}

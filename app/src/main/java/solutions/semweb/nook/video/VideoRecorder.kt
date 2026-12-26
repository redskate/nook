package solutions.semweb.nook.video

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Size
import android.view.Surface
import solutions.semweb.nook.LogUtils
import java.io.File
import java.io.IOException
import kotlin.math.abs

/**
 * Camera and microphone into a small MP4 file. No library needed.
 * Used only from the main thread, where also all the callbacks arrive.
 */
class VideoRecorder(private val context: Context, private val listener: Listener) {

    interface Listener {
        /** The size as the camera sees it: on an upright phone width and height are exchanged */
        fun onPreview(size: Size)
        fun onRecording()
        /** Null: nothing usable has been recorded */
        fun onRecorded(file: File?)
        fun onError(message: String)
    }

    companion object {
        private const val TAG = "VideoRecorder"
        const val MAX_SECONDS = 60
        private const val WANTED_WIDTH = 640
        private const val WANTED_HEIGHT = 480
        private const val VIDEO_BITS = 500_000          // about 2 MB for 30 seconds, with the audio
        private const val AUDIO_BITS = 64_000

        /** The nearest to 640x480, first of all with the same proportions */
        fun choose(sizes: List<Pair<Int, Int>>): Pair<Int, Int>? = sizes.minWithOrNull(
            compareBy<Pair<Int, Int>> { (w, h) -> if (w * WANTED_HEIGHT == h * WANTED_WIDTH) 0 else 1 }
                .thenBy { (w, h) -> abs(w * h - WANTED_WIDTH * WANTED_HEIGHT) }
        )

        /** How the video must be turned to be seen upright. phoneTurn: 0, 90, 180, 270 clockwise. */
        fun turn(sensorTurn: Int, isFront: Boolean, phoneTurn: Int): Int =
            if (isFront) (sensorTurn - phoneTurn + 360) % 360 else (sensorTurn + phoneTurn) % 360
    }

    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val main = Handler(Looper.getMainLooper())

    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var recorder: MediaRecorder? = null
    private var file: File? = null
    private var texture: SurfaceTexture? = null
    private var previewSurface: Surface? = null
    private var size = Size(WANTED_WIDTH, WANTED_HEIGHT)
    private var sensorTurn = 90
    private var opening = 0             // only the last opening counts

    var isFront = true
        private set
    var isRecording = false
        private set

    val hasTwoCameras: Boolean
        get() = findCamera(front = true) != null && findCamera(front = false) != null

    // ---------- camera ----------

    @SuppressLint("MissingPermission")      // asked by the screen before
    fun open(texture: SurfaceTexture, front: Boolean) {
        close()
        this.texture = texture
        val mine = ++opening
        try {
            val id = findCamera(front) ?: findCamera(!front)
            if (id == null) {
                listener.onError("no camera")
                return
            }
            val info = manager.getCameraCharacteristics(id)
            isFront = info.get(CameraCharacteristics.LENS_FACING) == CameraMetadata.LENS_FACING_FRONT
            sensorTurn = info.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val sizes = info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?.getOutputSizes(MediaRecorder::class.java).orEmpty()
            choose(sizes.map { it.width to it.height })?.let { (w, h) -> size = Size(w, h) }

            texture.setDefaultBufferSize(size.width, size.height)
            previewSurface = Surface(texture)
            listener.onPreview(size)

            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    if (mine != opening) {          // closed or changed in the meantime
                        device.close()
                        return
                    }
                    camera = device
                    startSession(forRecording = false)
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
    private fun startSession(forRecording: Boolean) {
        val device = camera ?: return
        val preview = previewSurface ?: return
        val surfaces = if (forRecording) listOf(preview, recorder!!.surface) else listOf(preview)
        try {
            device.createCaptureSession(surfaces, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(configured: CameraCaptureSession) {
                    if (camera !== device) return
                    session = configured
                    try {
                        val request = device.createCaptureRequest(
                            if (forRecording) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW)
                        surfaces.forEach { request.addTarget(it) }
                        request.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
                        request.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                        configured.setRepeatingRequest(request.build(), null, main)
                        if (forRecording) startWriting()
                    } catch (e: CameraAccessException) {
                        failed(e)
                    } catch (e: IllegalStateException) {
                        failed(e)
                    }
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

    // ---------- recording ----------

    fun start(target: File, phoneTurn: Int) {
        if (camera == null || recorder != null) return
        file = target
        try {
            @Suppress("DEPRECATION")
            val new = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(context) else MediaRecorder()
            recorder = new
            new.setAudioSource(MediaRecorder.AudioSource.CAMCORDER)
            new.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            new.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            new.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            new.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            new.setVideoSize(size.width, size.height)
            new.setVideoFrameRate(30)
            new.setVideoEncodingBitRate(VIDEO_BITS)
            new.setAudioEncodingBitRate(AUDIO_BITS)
            new.setAudioSamplingRate(44_100)
            new.setAudioChannels(1)
            new.setOrientationHint(turn(sensorTurn, isFront, phoneTurn))
            new.setMaxDuration(MAX_SECONDS * 1000)
            new.setOutputFile(target.absolutePath)
            new.setOnInfoListener { _, what, _ ->
                if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED) stop()
            }
            new.setOnErrorListener { _, what, _ -> failed(IOException("recorder error $what")) }
            new.prepare()
            startSession(forRecording = true)
        } catch (e: IOException) {
            failed(e)
        } catch (e: RuntimeException) {         // microphone or encoder in use
            failed(e)
        }
    }

    private fun startWriting() {
        try {
            recorder?.start() ?: return
            isRecording = true
            listener.onRecording()
        } catch (e: RuntimeException) {
            failed(e)
        }
    }

    fun stop() {
        if (!isRecording) return
        isRecording = false
        val done = file
        file = null
        val usable = try {
            recorder?.stop()
            true
        } catch (e: RuntimeException) {         // Android's way to say: no picture recorded
            false
        }
        close()
        if (usable && done != null && done.length() > 0) {
            listener.onRecorded(done)
        } else {
            done?.delete()
            listener.onRecorded(null)
        }
    }

    // ---------- end ----------

    private fun failed(e: Exception) {
        LogUtils.e(context, TAG, "Video: ${e.javaClass.simpleName} ${e.message}")
        close()
        listener.onError(e.message ?: e.javaClass.simpleName)
    }

    /** Frees camera and microphone. What was being recorded is deleted. */
    fun close() {
        opening++
        isRecording = false
        session = null                          // closed together with the camera
        camera?.close()
        camera = null
        recorder?.release()
        recorder = null
        previewSurface?.release()
        previewSurface = null
        file?.delete()
        file = null
    }
}

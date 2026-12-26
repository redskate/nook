package solutions.semweb.nook.chat

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.media.MediaMetadataRetriever
import android.util.Base64
import android.util.LruCache
import android.view.View
import androidx.exifinterface.media.ExifInterface
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream

/**
 * Photos in the chat, and the first picture of the videos. Decoded in the background and in the size in which they are shown.
 * The space is reserved before, so the list does not jump when the photo appears.
 */
class ImagePreviews(private val context: Context, private val scope: CoroutineScope) {

    companion object {
        private const val CACHE_BYTES = 24 * 1024 * 1024
        private const val MAX_WIDTH_DP = 240
        private const val MAX_HEIGHT_DP = 320
        private const val PLACEHOLDER = 0x22000000
    }

    private val density = context.resources.displayMetrics.density

    private val cache = object : LruCache<String, Bitmap>(CACHE_BYTES) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    /** A source that can be decoded, and how big it is on the screen */
    private class Photo(val key: String, val source: PreviewSource, val width: Int, val height: Int)

    private val photos = HashMap<String, Photo>()
    private val notShowable = HashSet<String>()

    /**
     * Shows the photo of the message.
     * @param onFailed called if it turns out later that the photo cannot be decoded
     * @return false if there is no photo to show
     */
    fun show(message: ChatMessageView, bubble: MessageBubble, onFailed: () -> Unit): Boolean {
        val id = "${message.message.id}|${message.fileId}"
        if (id in notShowable) return false
        val photo = photos[id] ?: findPhoto(id, message)?.also { photos[id] = it }
        if (photo == null) {
            notShowable.add(id)
            return false
        }

        val view = bubble.image
        view.tag = photo.key
        view.visibility = View.VISIBLE
        bubble.setImageSize(photo.width, photo.height)

        val cached = cache.get(photo.key)
        if (cached != null) {
            view.setImageBitmap(cached)
            return true
        }

        view.setBackgroundColor(PLACEHOLDER)
        scope.launch {
            val bitmap = withContext(Dispatchers.IO) {
                photo.source.decode(photo.width, photo.height)?.let { if (message.isVideo) withPlaySign(it) else it }
            }
            if (bitmap != null) cache.put(photo.key, bitmap) else notShowable.add(id)
            // In the meantime the row may show another message
            if (view.tag != photo.key) return@launch
            view.setBackgroundColor(Color.TRANSPARENT)
            if (bitmap != null) {
                view.setImageBitmap(bitmap)
            } else {
                view.visibility = View.GONE
                onFailed()
            }
        }
        return true
    }

    /** The triangle that says: this is a video */
    private fun withPlaySign(picture: Bitmap): Bitmap {
        val result = picture.copy(Bitmap.Config.ARGB_8888, true) ?: return picture
        val canvas = Canvas(result)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val x = result.width / 2f
        val y = result.height / 2f
        val radius = minOf(result.width, result.height) / 7f
        paint.color = 0x99000000.toInt()
        canvas.drawCircle(x, y, radius, paint)
        paint.color = Color.WHITE
        canvas.drawPath(Path().apply {
            moveTo(x - radius * 0.35f, y - radius * 0.55f)
            lineTo(x - radius * 0.35f, y + radius * 0.55f)
            lineTo(x + radius * 0.6f, y)
            close()
        }, paint)
        return result
    }

    private fun findPhoto(id: String, message: ChatMessageView): Photo? {
        val sources = sequence {
            message.previewPath?.let { yield(ImageSource.of(File(it))) }
            message.previewBase64?.let { yield(ImageSource.ofBase64(it)) }
            ReceivedFiles.find(context, message)?.let { file ->
                yield(if (message.isVideo) VideoSource(file) else ImageSource.of { file.input() })
            }
        }
        for (source in sources) {
            val (width, height) = source?.size() ?: continue
            // Not bigger than the photo itself, not bigger than the bubble
            val scale = minOf(density, MAX_WIDTH_DP * density / width, MAX_HEIGHT_DP * density / height)
            return Photo(id, source, (width * scale).toInt().coerceAtLeast(1), (height * scale).toInt().coerceAtLeast(1))
        }
        return null
    }
}

/** Null, never an exception, if there is nothing to show */
interface PreviewSource {
    /** Width and height as the picture is seen */
    fun size(): Pair<Int, Int>?
    /** At least as big as requested, where the picture is */
    fun decode(wantedWidth: Int, wantedHeight: Int): Bitmap?
}

/** A picture after about one second: the very first one is often dark */
class VideoSource(private val file: ChatFile) : PreviewSource {

    private fun <T> read(action: (MediaMetadataRetriever) -> T?): T? {
        val reader = MediaMetadataRetriever()
        return try {
            file.mediaSource().use {
                reader.setDataSource(it)
                action(reader)
            }
        } catch (e: RuntimeException) {         // Android's way to say: not a video
            null
        } catch (e: IOException) {
            null
        } finally {
            reader.release()
        }
    }

    override fun size(): Pair<Int, Int>? = read { reader ->
        val width = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
        val height = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
        val turn = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
        when {
            width <= 0 || height <= 0 -> null
            turn % 180 != 0 -> height to width
            else -> width to height
        }
    }

    override fun decode(wantedWidth: Int, wantedHeight: Int): Bitmap? = read { reader ->
        val picture = reader.getFrameAtTime(1_000_000) ?: reader.getFrameAtTime(0) ?: return@read null
        if (picture.width <= wantedWidth) picture
        else Bitmap.createScaledBitmap(picture, wantedWidth, wantedHeight, true)
    }
}

/** Decodes an image from any origin, turned the right way (EXIF) */
class ImageSource private constructor(private val open: () -> InputStream) : PreviewSource {

    companion object {
        fun of(file: File): ImageSource? = if (file.isFile && file.canRead()) ImageSource { file.inputStream() } else null

        fun of(bytes: ByteArray): ImageSource = ImageSource { ByteArrayInputStream(bytes) }

        /** open is called several times, and may throw an IOException */
        fun of(open: () -> InputStream): ImageSource = ImageSource(open)

        fun ofBase64(text: String): ImageSource? = bytesOf(text)?.let { of(it) }

        fun bytesOf(text: String): ByteArray? = try {
            Base64.decode(text, Base64.DEFAULT)
        } catch (e: IllegalArgumentException) {
            null
        }

        /** The biggest power of 2 that leaves at least the requested size */
        fun sampleSize(width: Int, height: Int, wantedWidth: Int, wantedHeight: Int): Int {
            var sample = 1
            while (width / (sample * 2) >= wantedWidth && height / (sample * 2) >= wantedHeight) sample *= 2
            return sample
        }
    }

    private val orientation: Int by lazy {
        try {
            open().use { ExifInterface(it).getAttributeInt(
                ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL) }
        } catch (e: IOException) {
            ExifInterface.ORIENTATION_NORMAL
        }
    }

    private val isTurned: Boolean
        get() = orientation in ExifInterface.ORIENTATION_TRANSPOSE..ExifInterface.ORIENTATION_ROTATE_270

    private fun rawSize(): Pair<Int, Int>? = try {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        open().use { BitmapFactory.decodeStream(it, null, options) }
        if (options.outWidth > 0 && options.outHeight > 0) options.outWidth to options.outHeight else null
    } catch (e: IOException) {
        null
    }

    override fun size(): Pair<Int, Int>? = rawSize()?.let { (width, height) ->
        if (isTurned) height to width else width to height
    }

    override fun decode(wantedWidth: Int, wantedHeight: Int): Bitmap? {
        val (width, height) = rawSize() ?: return null
        return try {
            val options = BitmapFactory.Options().apply {
                inSampleSize = if (isTurned) sampleSize(width, height, wantedHeight, wantedWidth)
                else sampleSize(width, height, wantedWidth, wantedHeight)
            }
            open().use { BitmapFactory.decodeStream(it, null, options) }?.let { turn(it) }
        } catch (e: IOException) {
            null
        } catch (e: OutOfMemoryError) {
            null
        }
    }

    private fun turn(bitmap: Bitmap): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> { matrix.postRotate(90f); matrix.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_TRANSVERSE -> { matrix.postRotate(-90f); matrix.postScale(-1f, 1f) }
            else -> return bitmap
        }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }
}

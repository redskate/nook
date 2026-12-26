package solutions.semweb.nook.chat

import android.content.Context
import android.net.Uri
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The photos, videos and voice messages made in NooK. Camera and microphone can write only files in clear:
 * they stay in this private directory only until they are sent. The chat keeps an encrypted copy.
 */
object OwnRecordings {

    private const val DIRECTORY = "recordings"
    private const val FORGOTTEN_MS = 60 * 60 * 1000L

    /** For example photo_20261224_121500.jpg */
    fun newFile(context: Context, kind: String, extension: String): File {
        val time = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(Date())
        return File(directory(context).apply { mkdirs() }, "${kind}_$time.$extension")
    }

    /** Null if the file to send comes from somewhere else: that one is never deleted */
    fun find(context: Context, uri: Uri, name: String): File? =
        if (uri.authority == "${context.packageName}.fileprovider") {
            File(directory(context), File(name).name).takeIf { it.isFile }
        } else null

    /** What remains if NooK is closed during a recording or a transfer */
    fun deleteForgotten(context: Context) {
        val old = System.currentTimeMillis() - FORGOTTEN_MS
        directory(context).listFiles()?.filter { it.lastModified() < old }?.forEach { it.delete() }
    }

    private fun directory(context: Context) = File(context.cacheDir, DIRECTORY)
}

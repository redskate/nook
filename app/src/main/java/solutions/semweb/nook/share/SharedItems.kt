package solutions.semweb.nook.share

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Parcelable
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import solutions.semweb.nook.LogUtils
import java.io.IOException

/** @param size 0 if the other app does not tell it */
class SharedFile(val uri: Uri, val name: String, val size: Long)

/** What another app gives to NooK with "Share" */
class SharedItems(val uris: List<Uri>, val text: String?) {

    val isEmpty: Boolean get() = uris.isEmpty() && text == null

    companion object {
        private const val MOST_FILES = 50
        private const val LONGEST_NAME = 100

        fun of(context: Context, intent: Intent): SharedItems {
            val uris = when (intent.action) {
                Intent.ACTION_SEND -> listOfNotNull(intent.oneUri())
                Intent.ACTION_SEND_MULTIPLE -> intent.manyUris()
                else -> emptyList()
            }
            val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            return SharedItems(uris.filter { isForeign(context, it) }.distinct().take(MOST_FILES), text)
        }

        /** Another app must not make us send a file that belongs to NooK: only what it gives us itself */
        private fun isForeign(context: Context, uri: Uri): Boolean =
            uri.scheme == ContentResolver.SCHEME_CONTENT && uri.authority?.contains(context.packageName) == false

        @Suppress("DEPRECATION")
        private fun Intent.oneUri(): Uri? =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            else getParcelableExtra<Parcelable>(Intent.EXTRA_STREAM) as? Uri

        @Suppress("DEPRECATION")
        private fun Intent.manyUris(): List<Uri> =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
            } else getParcelableArrayListExtra<Parcelable>(Intent.EXTRA_STREAM).orEmpty().filterIsInstance<Uri>()

        /** Asks the other app: not on the main thread. Null if it does not let us read. */
        fun describe(context: Context, uri: Uri, number: Int): SharedFile? = try {
            var name: String? = null
            var size = 0L
            context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIndex >= 0) name = cursor.getString(nameIndex)
                    if (sizeIndex >= 0) size = cursor.getLong(sizeIndex)
                }
            }
            // Can it really be read?
            context.contentResolver.openInputStream(uri)?.use { it.read() } ?: throw IOException("Nothing to read")
            SharedFile(uri, nameOf(name, number, extensionOf(context.contentResolver.getType(uri))), size)
        } catch (e: IOException) {
            unreadable(context, e)
        } catch (e: RuntimeException) {         // whatever the other app throws, for example SecurityException
            unreadable(context, e)
        }

        private fun unreadable(context: Context, e: Exception): SharedFile? {
            LogUtils.w(context, "SharedItems", "Not readable: ${e.message}")
            return null
        }

        private fun extensionOf(type: String?): String? =
            type?.let { MimeTypeMap.getSingleton().getExtensionFromMimeType(it) }

        /** The name comes from another app: no folders in it, and an ending, or the partner could not open the file */
        fun nameOf(given: String?, number: Int, extension: String?): String {
            val clean = given.orEmpty().substringAfterLast('/').substringAfterLast('\\')
                .filter { !it.isISOControl() && it != '|' }.trim().trimStart('.')
            val ending = clean.substringAfterLast('.', "").takeIf { it.length in 1..8 && it.all { c -> c.isLetterOrDigit() } }
            val stem = (if (ending != null) clean.substringBeforeLast('.') else clean).take(LONGEST_NAME).ifBlank { "file_$number" }
            val last = ending ?: extension
            return if (last.isNullOrEmpty()) stem else "$stem.$last"
        }
    }
}

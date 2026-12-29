package solutions.semweb.nook.documents

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.core.content.FileProvider
import solutions.semweb.nook.chat.ChatFile
import solutions.semweb.nook.chat.MimeTypes
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.UUID

/** Everything that leaves the protected area of NooK, always because the user wants it */
object OutsideCopies {

    private const val DIRECTORY = "for_other_apps"
    private const val LIFETIME = 10 * 60 * 1000L

    // ---------- save as ----------

    /** Android asks where: the phone, a USB stick, a cloud... No permission is needed */
    fun askWhere(name: String): Intent = Intent(Intent.ACTION_CREATE_DOCUMENT)
        .addCategory(Intent.CATEGORY_OPENABLE)
        .setType(MimeTypes.mimeTypeOf(name))
        .putExtra(Intent.EXTRA_TITLE, safeName(name))

    fun askFolder(): Intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)

    /** Not on the main thread. False if it did not work: then nothing remains there. */
    fun write(context: Context, file: ChatFile, target: Uri): Boolean {
        val isWritten = try {
            context.contentResolver.openOutputStream(target)?.use { output ->
                file.input().use { it.copyTo(output) }
                true
            } ?: false
        } catch (e: IOException) {
            false
        } catch (e: SecurityException) {
            false
        }
        if (!isWritten) deleteDocument(context, target)     // better no file than half a file
        return isWritten
    }

    fun writeInto(context: Context, folder: Uri, name: String, file: ChatFile): Boolean {
        val directory = DocumentsContract.buildDocumentUriUsingTree(folder, DocumentsContract.getTreeDocumentId(folder))
        val target = try {
            DocumentsContract.createDocument(context.contentResolver, directory, MimeTypes.mimeTypeOf(name), safeName(name))
        } catch (e: IOException) {
            null
        } catch (e: SecurityException) {
            null
        } catch (e: IllegalArgumentException) {
            null
        }
        return target != null && write(context, file, target)
    }

    fun deleteDocument(context: Context, target: Uri) {
        try {
            DocumentsContract.deleteDocument(context.contentResolver, target)
        } catch (e: IOException) {
            // it was not there
        } catch (e: SecurityException) {
            // not allowed
        } catch (e: UnsupportedOperationException) {
            // not every place can delete
        }
    }

    // ---------- other apps ----------

    /** A copy in clear for another app. It lives only for a short time. Not on the main thread. */
    fun forOtherApp(context: Context, name: String, file: ChatFile): Uri =
        forOtherApp(context, name) { output -> file.input().use { it.copyTo(output) } }

    /** If writing fails, nothing remains */
    fun forOtherApp(context: Context, name: String, write: (OutputStream) -> Unit): Uri {
        deleteOld(context)
        val directory = File(File(context.cacheDir, DIRECTORY), UUID.randomUUID().toString())
        directory.mkdirs()
        val copy = File(directory, safeName(name))
        try {
            copy.outputStream().use(write)
        } catch (e: Exception) {
            directory.deleteRecursively()
            throw e
        }
        return FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", copy)
    }

    fun open(uri: Uri, type: String): Intent = Intent(Intent.ACTION_VIEW)
        .setDataAndType(uri, type)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)

    fun share(copies: List<Uri>, type: String): Intent {
        val intent = if (copies.size == 1) {
            Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, copies.first())
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(copies))
        }
        // The permission to read goes with the ClipData
        intent.clipData = ClipData.newRawUri("", copies.first()).apply {
            copies.drop(1).forEach { addItem(ClipData.Item(it)) }
        }
        return intent.setType(type).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    /** May be called again and again */
    fun deleteOld(context: Context, maxAge: Long = LIFETIME) {
        File(context.cacheDir, DIRECTORY).listFiles()?.forEach {
            if (System.currentTimeMillis() - it.lastModified() > maxAge) it.deleteRecursively()
        }
    }

    /** A name from outside, usable as name of a file */
    fun safeName(name: String): String =
        name.map { if (it in "/\\:*?\"<>|" || it < ' ') '_' else it }.joinToString("").trim().trimStart('.').takeLast(120).ifEmpty { "file" }
}

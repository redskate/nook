package solutions.semweb.nook.chat

import android.content.Context
import android.content.Intent
import androidx.appcompat.app.AlertDialog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import solutions.semweb.nook.ChatConversation
import solutions.semweb.nook.MainActivity.Companion.showToast
import solutions.semweb.nook.R
import solutions.semweb.nook.documents.OutsideCopies
import solutions.semweb.nook.relaying.FileTransferManagerWRAPPER
import solutions.semweb.nook.relaying.SeenReceipts
import solutions.semweb.nook.safeRun
import solutions.semweb.nook.safeRunSuspend
import solutions.semweb.nook.video.VideoPlayerActivity
import java.io.File

/**
 * Opens the files of the chat. Photos, videos and voice messages inside NooK.
 * All the rest needs another app: then the file leaves NooK, and only the user can decide it.
 */
class ReceivedFileOpener(
    private val context: Context,
    private val scope: CoroutineScope,
    private val audio: AudioPlayer,
    private val conversation: () -> ChatConversation?
) {
    /** "Save as": the activity asks where, and writes the copy */
    var onSaveAs: (name: String, file: ChatFile) -> Unit = { _, _ -> }

    companion object {
        private const val TAG = "ReceivedFileOpener"
    }

    private class Found(val name: String, val file: ChatFile)

    fun open(message: ChatMessageView) = withFile(message) { found ->
        val type = MimeTypes.mimeTypeOf(found.name)
        when {
            message.isVideo || ChatMessageView.isVideoName(found.name) ->
                context.startActivity(VideoPlayerActivity.intent(context, found.file))
            ChatMessageView.isImageName(found.name) ->
                ImageViewerActivity.open(context, ImageSource.of { found.file.input() })
            message.isAudio || type.startsWith("audio/") -> audio.play(message.message.id, found.file)
            type == "application/pdf" ->
                PdfViewerActivity.open(context, found.name, found.file)
            MimeTypes.isTextLike(found.name) ->
                TextViewerActivity.open(context, found.name, found.file)
            else -> {
                askForOtherApp(message, found, type)
                return@withFile         // not opened yet
            }
        }
        SeenReceipts.tell(context, message, isOpened = true)
    }

    /** Plays, or stops if it is playing */
    fun playAudio(message: ChatMessageView) {
        if (audio.isPlaying(message.message.id)) audio.stop()
        else withFile(message) {
            audio.play(message.message.id, it.file)
            SeenReceipts.tell(context, message, isOpened = true)
        }
    }

    fun saveAs(message: ChatMessageView) = withFile(message) {
        onSaveAs(it.name, it.file)
        SeenReceipts.tell(context, message, isOpened = true)
    }

    private fun withFile(message: ChatMessageView, action: (Found) -> Unit) {
        if (!message.isFile && !message.message.text.contains("🔗[")) return
        scope.launch {
            safeRunSuspend(TAG, context) {
                val found = withContext(Dispatchers.IO) { find(message) }
                if (found != null) action(found)
                else showToast(context.getString(R.string.file_not_available), true)
            }
        }
    }

    private fun find(message: ChatMessageView): Found? {
        ReceivedFiles.find(context, message)?.let {
            return Found(if (message.photoKey != null) ReceivedFiles.sentPhotoName(message) else message.fileName, it)
        }
        if (message.isOutgoing) {
            if (!message.isImage) return null
            // Of the older photos only the small preview is left
            val preview = message.previewPath?.let { ChatFile.of(File(it)) }
                ?: message.previewBase64?.let { ImageSource.bytesOf(it) }?.let { ChatFile.of(it) }
            return preview?.let { Found(ReceivedFiles.sentPhotoName(message), it) }
        }
        // Received by an older version: only the name is known
        val link = ReceivedFiles.linkIn(message.message.text)
        val fileId = message.fileId.ifEmpty { link?.first ?: return null }
        val fileName = message.fileName.ifEmpty { link?.second ?: return null }
        val chat = conversation() ?: return null
        var old: File? = null
        FileTransferManagerWRAPPER.getInstance(context).decryptAndOpenFile(fileId, fileName, chat) { uri ->
            old = uri.path?.let { File(it) }
        }
        return old?.let { ChatFile.of(it) }?.let { Found(fileName, it) }
    }

    private fun askForOtherApp(message: ChatMessageView, found: Found, type: String) {
        AlertDialog.Builder(context)
            .setTitle(found.name)
            .setMessage(R.string.file_leaves_nook)
            .setPositiveButton(R.string.save_as) { _, _ -> saveAs(message) }
            .setNeutralButton(R.string.open_with_other_app) { _, _ ->
                openWithOtherApp(found, type)
                SeenReceipts.tell(context, message, isOpened = true)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun openWithOtherApp(found: Found, type: String) {
        scope.launch {
            safeRunSuspend(TAG, context) {
                val uri = withContext(Dispatchers.IO) { OutsideCopies.forOtherApp(context, found.name, found.file) }
                val intent = OutsideCopies.open(uri, type)
                safeRun(TAG, context) {
                    context.startActivity(Intent.createChooser(intent, context.getString(R.string.openfile)))
                }
            }
        }
    }
}

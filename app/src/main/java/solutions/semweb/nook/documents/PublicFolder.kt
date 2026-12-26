package solutions.semweb.nook.documents

import android.content.Context
import android.os.Environment
import solutions.semweb.nook.ChatMessage
import solutions.semweb.nook.chat.ChatFile
import solutions.semweb.nook.chat.ChatMessageView
import solutions.semweb.nook.chat.ReceivedFiles
import solutions.semweb.nook.chat.SecureFiles
import java.io.File
import java.io.IOException

/**
 * Documents/nook: here the older versions saved the received files, in clear and visible to other apps.
 * This class moves them into the protected area.
 */
class PublicFolder(
    private val context: Context,
    private val directory: File = File(
        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), "nook")
) {
    class Result(val moved: Int, val failed: Int)

    /** Only what NooK has written itself: <time>_<name>. Other files in the folder are not ours. */
    fun files(): List<File> =
        directory.listFiles().orEmpty().filter { it.isFile && it.length() > 0 && OURS.matches(it.name) }

    /**
     * @param messages all the messages, to find the one of each file
     * @param setMetadata writes into the message, false if it did not work
     */
    suspend fun move(
        messages: List<ChatMessage>,
        setMetadata: suspend (messageId: Long, metadata: Map<String, String>) -> Boolean,
        onProgress: suspend (done: Int, total: Int) -> Unit
    ): Result {
        val files = files()
        val owners = ownersOf(files, messages)
        var moved = 0
        files.forEachIndexed { index, file ->
            onProgress(index, files.size)
            val isMoved = try {
                val owner = owners[file.name]
                if (owner != null) moveToMessage(file, owner, setMetadata) else moveLoose(file)
            } catch (e: IOException) {      // for example no more space: the original is still there
                false
            }
            if (isMoved) moved++
        }
        onProgress(files.size, files.size)
        directory.delete()      // works only if it is empty
        return Result(moved, files.size - moved)
    }

    private class Owner(val message: ChatMessage, val fileId: String, val fileName: String, val isOnlyLink: Boolean)

    private fun ownersOf(files: List<File>, messages: List<ChatMessage>): Map<String, Owner> {
        val free = files.map { it.name }.toMutableSet()
        val owners = HashMap<String, Owner>()
        for (message in messages) {
            if (message.isOutgoing) continue
            val view = ChatMessageView(message)
            if (view.fileKey != null) continue
            // The oldest messages have the file only in the text
            val link = if (view.isFile) null else ReceivedFiles.linkIn(message.text) ?: continue
            val id = link?.first ?: view.fileId
            val fileName = link?.second ?: view.fileName
            if (!SecureFiles.isValidId(id)) continue

            val saved = view.filePath?.let { File(it) }
                ?.takeIf { it.parentFile?.name == directory.name && it.name in free }?.name
                ?: ReceivedFiles.choose(free.toList(), fileName, message.timestamp)
                ?: continue
            free.remove(saved)
            owners[saved] = Owner(message, id, fileName, link != null)
        }
        return owners
    }

    /** The original is deleted only when its copy has been read again, and the key is safe in the message */
    private suspend fun moveToMessage(
        file: File, owner: Owner, setMetadata: suspend (Long, Map<String, String>) -> Boolean
    ): Boolean {
        val key = SecureFiles.store(context, owner.fileId, file)
        val metadata = HashMap<String, String>()
        metadata["file_key"] = key
        if (owner.isOnlyLink) {
            metadata["type"] = "file_transfer"
            metadata["file_id"] = owner.fileId
            metadata["file_name"] = owner.fileName
            metadata["file_size"] = file.length().toString()
            metadata["is_audio"] = ChatMessageView.isVoiceName(owner.fileName).toString()
        }
        val isSafe = isSame(file, SecureFiles.open(context, owner.fileId, key)) && setMetadata(owner.message.id, metadata)
        if (isSafe && file.delete()) return true

        // As before: the message goes on using the original
        setMetadata(owner.message.id, mapOf("file_key" to ""))
        SecureFiles.delete(context, owner.fileId)
        return false
    }

    private fun moveLoose(file: File): Boolean {
        val time = file.name.substringBefore('_').toLong()
        val id = LooseFiles.add(context, file, file.name.substringAfter('_'), time)
        val copy = LooseFiles.all(context).map { ChatMessageView(it) }.find { it.fileId == id }
        val isSafe = isSame(file, copy?.fileKey?.let { SecureFiles.open(context, id, it) })
        if (isSafe && file.delete()) return true
        LooseFiles.remove(context, id)
        return false
    }

    private fun isSame(original: File, copy: ChatFile?): Boolean {
        if (copy == null || copy.length != original.length()) return false
        return original.inputStream().buffered().use { a ->
            copy.input().buffered().use { b ->
                var x = a.read()
                while (x >= 0 && x == b.read()) x = a.read()
                x < 0 && b.read() < 0
            }
        }
    }

    companion object {
        private val OURS = Regex("""\d{12,14}_.+""")
    }
}

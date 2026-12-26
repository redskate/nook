package solutions.semweb.nook.chat

import android.content.Context
import android.os.Environment
import java.io.File
import kotlin.math.abs

/**
 * Finds the file of a message: in the private area of NooK (see SecureFiles and SentPhotos), or, if it was
 * received by an older version, in Documents/nook, where files were saved as <time>_<name>.
 *
 * There the name alone is not enough: two photos can have the same name. So first the saved path is used,
 * then, among the files with this name, the one saved together with the message.
 */
object ReceivedFiles {

    // Old messages have the file only in the text: 🔗[id] name (size)
    private val LINK_WITH_SIZE = Regex("""🔗\[([^\]]+)\]\s+(.+)\s+\([^()]*\)""")
    private val LINK = Regex("""🔗\[([^\]]+)\]\s+(.+)""")

    /** Id and name of the file */
    fun linkIn(text: String): Pair<String, String>? =
        (LINK_WITH_SIZE.find(text) ?: LINK.find(text))?.let { it.groupValues[1] to it.groupValues[2].trim() }

    private const val SAME_TIME = 10 * 60 * 1000L

    fun find(context: Context, message: ChatMessageView): ChatFile? {
        message.fileKey?.let { key -> SecureFiles.open(context, message.fileId, key)?.let { return it } }
        message.photoKey?.let { key -> SentPhotos.load(context, message.fileId, key)?.let { return ChatFile.of(it) } }
        return findOld(message)?.let { ChatFile.of(it) }
    }

    /** Our copies of the sent photos are always JPEG */
    fun sentPhotoName(message: ChatMessageView): String = message.fileName.substringBeforeLast('.') + ".jpg"

    private fun findOld(message: ChatMessageView): File? {
        message.filePath?.let { File(it) }?.takeIf { it.isUsable() }?.let { return it }
        if (message.isOutgoing || message.fileName.isEmpty()) return null

        val directory = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), "nook")
        val files = directory.listFiles()?.asList() ?: return null
        return choose(files.map { it.name }, message.fileName, message.message.timestamp)
            ?.let { File(directory, it) }
            ?.takeIf { it.isUsable() }
    }

    /** Null rather than a wrong file */
    fun choose(names: List<String>, fileName: String, messageTime: Long): String? =
        names.filter { it.endsWith("_$fileName") }
            .mapNotNull { name ->
                name.removeSuffix("_$fileName").toLongOrNull()?.let { savedAt -> name to abs(savedAt - messageTime) }
            }
            .filter { (_, distance) -> distance <= SAME_TIME }
            .minByOrNull { (_, distance) -> distance }
            ?.first

    private fun File.isUsable() = isFile && length() > 0 && canRead()
}

package solutions.semweb.nook.documents

import android.content.Context
import org.json.JSONException
import org.json.JSONObject
import solutions.semweb.nook.ChatMessage
import solutions.semweb.nook.chat.ChatMessageView
import solutions.semweb.nook.chat.SecureFiles
import solutions.semweb.nook.crypto.AppCryptoManager
import java.io.File
import java.io.IOException
import java.util.UUID

/**
 * Protected files that belong to no message, for example because the message has been deleted.
 * Name, time and key are in a small encrypted note beside the file, instead of in the message.
 */
object LooseFiles {

    fun add(context: Context, content: File, name: String, time: Long): String {
        val id = UUID.randomUUID().toString().replace("-", "")
        val key = SecureFiles.store(context, id, content)
        val note = JSONObject().put("name", name).put("time", time).put("key", key).toString()
        val encrypted = AppCryptoManager.encrypt64Value(note)
        if (encrypted == note) {        // without its key AppCryptoManager gives back the clear text
            SecureFiles.delete(context, id)
            throw IOException("No key for the note")
        }
        noteOf(context, id).apply { parentFile?.mkdirs() }.writeText(encrypted)
        return id
    }

    fun remove(context: Context, id: String) {
        SecureFiles.delete(context, id)
        noteOf(context, id).delete()
    }

    /** As messages: so they are opened and saved like all the others */
    fun all(context: Context): List<ChatMessage> =
        directory(context).listFiles().orEmpty().mapNotNull { file ->
            try {
                val note = JSONObject(AppCryptoManager.decrypt64Value(file.readText()))
                val name = note.getString("name")
                ChatMessage(
                    // Negative: never the id of a real message
                    id = -(file.name.hashCode().toLong() and 0x7FFFFFFF) - 1,
                    text = "",
                    sender = "",
                    timestamp = note.getLong("time"),
                    isDecoded = true,
                    metadata = mapOf(
                        "type" to "file_transfer",
                        "file_id" to file.name,
                        "file_name" to name,
                        "file_key" to note.getString("key"),
                        "is_audio" to ChatMessageView.isVoiceName(name).toString()
                    )
                )
            } catch (e: JSONException) {
                null
            } catch (e: IOException) {
                null
            }
        }

    private fun directory(context: Context) = File(context.noBackupFilesDir, "files_notes")
    private fun noteOf(context: Context, id: String) = File(directory(context), id)
}

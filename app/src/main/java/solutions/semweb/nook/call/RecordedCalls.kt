package solutions.semweb.nook.call

import android.content.Context
import android.content.Intent
import solutions.semweb.nook.ChatMessage
import solutions.semweb.nook.Constants
import solutions.semweb.nook.LogUtils
import solutions.semweb.nook.R
import solutions.semweb.nook.chat.ChatManager
import solutions.semweb.nook.chat.SecureFiles
import solutions.semweb.nook.data.database.DatabaseActor
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/** A recorded call becomes a voice message in the chat, only on this phone and encrypted like every document */
object RecordedCalls {

    /** @return false if it could not be kept */
    suspend fun keep(context: Context, phone: String, recorder: CallRecorder): Boolean {
        recorder.finish()
        try {
            if (recorder.seconds < 1) return false
            val chats = ChatManager.getInstance(context)
            val chat = chats.getConversation(phone) ?: return false
            val fileId = UUID.randomUUID().toString().replace("-", "").take(12)
            val key = SecureFiles.store(context, fileId, recorder.length) { recorder.read() }
            val now = System.currentTimeMillis()
            val text = context.getString(R.string.call_recorded, CallLog.duration(recorder.seconds))
            val id = DatabaseActor.getInstance(context).addMessageToConversation(chat.phoneNumber, ChatMessage(
                conversationId = chat.id,
                text = text,
                sender = chat.phoneNumber,
                timestamp = now,
                isDecoded = true,
                isOutgoing = true,
                isSent = true,
                metadata = chats.outgoingMetadata(chat) + mapOf(
                    "type" to "file_transfer",
                    "file_id" to fileId,
                    "file_name" to SimpleDateFormat("'call_'yyyy-MM-dd_HH-mm'.amr'", Locale.ROOT).format(Date(now)),
                    "file_size" to recorder.length.toString(),
                    "file_key" to key,
                    "status" to "complete",
                    "is_audio" to "true",
                    "comment" to text
                )
            ))
            if (id <= 0) {
                SecureFiles.delete(context, fileId)
                return false
            }
            context.sendBroadcast(Intent("${Constants.mainpackage}.CHAT_UPDATED").setPackage(context.packageName))
            return true
        } catch (e: IOException) {
            LogUtils.e(context, "RecordedCalls", "Not kept: ${e.message}")
            return false
        } finally {
            recorder.delete()
        }
    }
}

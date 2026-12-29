package solutions.semweb.nook.chat

import android.content.Context
import com.google.gson.Gson
import com.google.gson.JsonParseException
import kotlinx.coroutines.runBlocking
import solutions.semweb.nook.ChatConversation
import solutions.semweb.nook.ChatMessage
import solutions.semweb.nook.PhoneUtils
import solutions.semweb.nook.SharedPreferencesManager
import solutions.semweb.nook.data.database.DatabaseActor
import solutions.semweb.nook.relaying.SeenReceipts
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import java.util.zip.ZipInputStream
import kotlin.math.abs

/**
 * Puts the messages and the documents of a backup back into their chat. If the chat does not exist any more, it is
 * made again. It can be repeated: what is already there is not doubled, and what is missing is completed.
 */
class ChatImportTask(private val context: Context) {

    sealed class Result {
        class Done(
            val phoneNumber: String, val name: String,
            val imported: Int, val alreadyThere: Int, val failed: Int,
            val files: Int, val failedFiles: Int,
            val isNewChat: Boolean, val key: Key
        ) : Result()
        object WrongPassword : Result()
        object NotReadable : Result()
        class NoSpace(val missingBytes: Long) : Result()
    }

    enum class Key {
        /** The chat had none, and it came with the backup */
        RESTORED,
        /** The chat has the same one already */
        SAME,
        /** The chat has another one: it is not touched, the partner may have it too */
        OTHER,
        /** The backup has none */
        NOT_IN_BACKUP
    }

    /**
     * Not on the main thread. Closes the source.
     * @param onProgress bytes of the documents: done, total
     */
    fun run(source: InputStream, password: String?, freeBytes: Long = Long.MAX_VALUE, onProgress: (Long, Long) -> Unit = { _, _ -> }): Result =
        source.use {
            try {
                ChatBackup.open(source, password).use { zip -> restore(zip, freeBytes, onProgress) }
            } catch (e: ChatBackup.WrongPassword) {
                Result.WrongPassword
            } catch (e: IOException) {
                Result.NotReadable
            } catch (e: IllegalArgumentException) {     // names in the ZIP that are not text
                Result.NotReadable
            }
        }

    private fun restore(zip: ZipInputStream, freeBytes: Long, onProgress: (Long, Long) -> Unit): Result {
        while (true) {
            val entry = zip.nextEntry ?: return Result.NotReadable
            if (entry.name.equals(ChatBackup.JSON, ignoreCase = true)) break
        }
        val data = parse(ChatBackup.readText(zip)) ?: return Result.NotReadable
        val phoneNumber = PhoneUtils.normalizePhoneNumber(data.phoneNumber)
        val name = data.contactName ?: phoneNumber
        val messages = data.messages.orEmpty().filterNotNull().mapNotNull { restorable(it) }.sortedBy { it.timestamp }

        val chats = ChatManager(context)
        val database = DatabaseActor.getInstance(context)
        val before = chats.getConversation(phoneNumber)
        val existing = if (before == null) emptyList() else chats.getAllMessagesForConversation(phoneNumber)
        val known = existing.groupBy { it.isOutgoing to it.text }
        fun findExisting(message: ChatMessage) =
            known[message.isOutgoing to message.text].orEmpty().filter { abs(it.timestamp - message.timestamp) < 1000 }
                .minByOrNull { abs(it.timestamp - message.timestamp) }

        // Which documents are missing here
        val byMessage = data.files.orEmpty().filterNotNull().filter { it.entry != null && it.name != null && it.size >= 0 }.associateBy { it.messageId }
        val wanted = HashMap<String, Pair<ChatExportFile, Long?>>()      // entry -> document, and the message if it is already here
        for (message in messages) {
            val file = byMessage[message.id] ?: continue
            val old = findExisting(message)
            if (old == null || ReceivedFiles.find(context, ChatMessageView(old)) == null) wanted[file.entry] = file to old?.id
        }
        val total = wanted.values.sumOf { it.first.size }
        if (total + SPARE_BYTES > freeBytes) return Result.NoSpace(total + SPARE_BYTES - freeBytes)

        if (before == null) {
            chats.createNormalChat(phoneNumber, name)
            // Otherwise the new messages of the partner would be thrown away, as from a stranger
            SharedPreferencesManager.getInstance(context).trust(phoneNumber, name)
        }
        val conversation = chats.getConversation(phoneNumber)
            ?: return Result.Done(phoneNumber, name, 0, 0, messages.size, 0, wanted.size, false, Key.NOT_IN_BACKUP)

        val newIds = HashMap<Long, Long>()              // id in the backup -> id here
        var imported = 0
        var alreadyThere = 0
        for (message in messages) {
            if (findExisting(message) != null) {
                alreadyThere++
                continue
            }
            val id = runBlocking { database.addMessageToConversation(phoneNumber, message.copy(id = 0, conversationId = conversation.id)) }
            if (id > 0) {
                imported++
                newIds[message.id] = id
            }
        }

        // Every message has counted as new and as the last one: they are neither
        val last = (existing + messages).maxByOrNull { it.timestamp }
        if (last != null) runBlocking {
            chats.getConversation(phoneNumber)?.let {
                database.saveChatConversation(it.copy(
                    lastMessage = last.text, lastTimestamp = last.timestamp, unreadCount = before?.unreadCount ?: 0
                ))
            }
        }

        val key = restoreKey(data.key, conversation)
        val files = restoreFiles(zip, database, wanted, newIds, total, onProgress)
        return Result.Done(
            phoneNumber, name, imported, alreadyThere, messages.size - imported - alreadyThere,
            files, wanted.size - files, before == null, key
        )
    }

    private fun restoreKey(key: ChatExportKey?, conversation: ChatConversation): Key {
        if (key == null || !ChatKeys.isValid(key)) return Key.NOT_IN_BACKUP
        val present = ChatKeys.of(context, conversation)
        return when {
            present == key -> Key.SAME
            // Also if only a part of it is left: after deleting a chat its SiSa password is still on the phone
            present == null -> { ChatKeys.save(context, conversation, key); Key.RESTORED }
            else -> Key.OTHER
        }
    }

    /** One after the other, each one encrypted again with a new key. If the backup is damaged, the first ones are saved. */
    private fun restoreFiles(
        zip: ZipInputStream, database: DatabaseActor, wanted: Map<String, Pair<ChatExportFile, Long?>>,
        newIds: Map<Long, Long>, total: Long, onProgress: (Long, Long) -> Unit
    ): Int {
        var restored = 0
        var done = 0L
        try {
            while (restored < wanted.size) {
                val entry = zip.nextEntry ?: break
                // Only names that the list knows: they are never used as names of files here
                val (file, oldId) = wanted[entry.name] ?: continue
                val messageId = oldId ?: newIds[file.messageId] ?: continue
                val fileId = UUID.randomUUID().toString().replace("-", "")
                val content = Counting(zip) { onProgress(done + it, total) }
                val key = try {
                    SecureFiles.store(context, fileId, file.size) { content }
                } catch (e: IOException) {
                    zip.closeEntry()                    // throws too if the whole backup is damaged
                    continue
                }
                val isSaved = runBlocking {
                    database.updateMessageMetadata(messageId, mapOf("file_id" to fileId, "file_key" to key, "file_name" to file.name))
                }
                if (isSaved) restored++ else SecureFiles.delete(context, fileId)
                done += file.size
            }
        } catch (e: IOException) {
            // damaged from here on
        }
        return restored
    }

    /** The end of a document is not the end of the backup: close() must not close it */
    private class Counting(input: InputStream, private val onRead: (Long) -> Unit) : FilterInputStream(input) {
        private var count = 0L
        override fun read(buffer: ByteArray, offset: Int, size: Int): Int =
            super.read(buffer, offset, size).also { if (it > 0) { count += it; onRead(count) } }
        override fun close() = Unit
    }

    /** Gson fills also fields that cannot be null, so here everything can be null */
    private class Data(val phoneNumber: String, val contactName: String?, val messages: List<ChatMessage?>?, val files: List<ChatExportFile?>?, val key: ChatExportKey?)
    private class RawData(val phoneNumber: String?, val contactName: String?, val messages: List<ChatMessage?>?, val files: List<ChatExportFile?>?, val key: ChatExportKey?)

    private fun parse(json: String): Data? = try {
        Gson().fromJson(json, RawData::class.java)?.let { raw ->
            raw.phoneNumber?.takeIf { it.any(Char::isDigit) && PhoneUtils.isPhoneNumber(it) }
                ?.let { Data(it, raw.contactName?.takeIf(String::isNotBlank), raw.messages, raw.files, raw.key) }
        }
    } catch (e: JsonParseException) {
        null
    }

    /** The message as it can live on: what was going on at the time of the backup is over */
    @Suppress("SENSELESS_COMPARISON")
    private fun restorable(message: ChatMessage): ChatMessage? {
        if (message.text == null || message.sender == null) return null
        val metadata = message.metadata
        // A file that was arriving at that moment
        if (metadata?.get("type") == "webrtc_pseudo" && metadata["status"] == "waiting") return null
        return message.copy(metadata = metadata?.minus(NOT_RESTORED))
    }

    private companion object {
        const val SPARE_BYTES = 50L * 1024 * 1024

        /** No file waits for the partner any more, nobody is told again that a message has been seen, and paths are of the old phone */
        val NOT_RESTORED = setOf(
            ChatMessageView.KEY_WAITING, "progress", SeenReceipts.KEY_SENDER_ID,
            "file_key", "photo_key", "file_path", "audio_path", "preview_path"
        )
    }
}

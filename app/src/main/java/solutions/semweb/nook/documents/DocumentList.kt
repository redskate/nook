package solutions.semweb.nook.documents

import android.content.Context
import com.google.gson.Gson
import com.google.gson.JsonParseException
import com.google.gson.reflect.TypeToken
import solutions.semweb.nook.ChatMessage
import solutions.semweb.nook.chat.ChatFile
import solutions.semweb.nook.chat.ChatMessageView
import solutions.semweb.nook.chat.ReceivedFiles
import solutions.semweb.nook.chat.SecureFiles
import solutions.semweb.nook.chat.SentPhotos
import solutions.semweb.nook.crypto.AppCryptoManager
import solutions.semweb.nook.data.database.ChatMessageEntity
import solutions.semweb.nook.data.database.DatabaseActor
import solutions.semweb.nook.data.database.DatabaseManager
import java.util.concurrent.ConcurrentHashMap

/** A file in the protected area, with the message it belongs to */
class Document(val message: ChatMessageView, val name: String, val size: Long, val person: String) {
    val id: Long get() = message.message.id
    val time: Long get() = message.message.timestamp
    /** The message has been deleted, or never known */
    val isLoose: Boolean get() = id < 0
}

/** Everything that is in the protected area. All the functions work on the database: not on the main thread. */
class DocumentList(private val context: Context) {

    private val database get() = DatabaseManager.getInstance(context).database

    /** onFound is called more than once with all that has been found until now */
    suspend fun load(onFound: suspend (found: List<Document>, done: Int, total: Int) -> Unit): List<Document> {
        val found = ArrayList<Document>()
        for (message in LooseFiles.all(context)) {
            val view = ChatMessageView(message)
            sizeOf(view)?.let { found.add(Document(view, view.fileName, it, "")) }
        }

        val people = HashMap<Long, String>()
        val ids = database.chatMessageDao().getIdsWithMetadata()
        var shownAt = 0L
        ids.forEachIndexed { index, id ->
            val now = System.currentTimeMillis()
            if (now - shownAt > 400) {
                shownAt = now
                onFound(found.toList(), index, ids.size)
            }
            val entity = database.chatMessageDao().findById(id) ?: return@forEachIndexed
            val view = viewOf(entity) ?: return@forEachIndexed
            val size = sizeOf(view) ?: return@forEachIndexed
            val person = people.getOrPut(entity.conversationId) { personOf(entity.conversationId) }
            found.add(Document(view, if (view.fileKey == null) ReceivedFiles.sentPhotoName(view) else view.fileName, size, person))
        }
        return found
    }

    /** Only the metadata are decrypted, and only once as long as NooK is running. Null if it is not a file. */
    private fun viewOf(entity: ChatMessageEntity): ChatMessageView? {
        val json = entity.metadataJson ?: return null
        known[entity.id]?.let { (oldJson, view) -> if (oldJson == json.hashCode()) return view }
        val metadata = metadataOf(json) ?: return null      // not readable now: perhaps the next time
        val view = ChatMessageView(messageOf(entity, "", metadata - "image_base64")).takeIf { it.isFile }
        known[entity.id] = json.hashCode() to view
        return view
    }

    private fun messageOf(entity: ChatMessageEntity, text: String, metadata: Map<String, String>?) = ChatMessage(
        id = entity.id,
        conversationId = entity.conversationId,
        text = text,
        sender = "",
        timestamp = entity.timestamp,
        isDecoded = entity.isDecoded,
        isOutgoing = entity.isOutgoing,
        metadata = metadata
    )

    private fun metadataOf(json: String): Map<String, String>? = try {
        Gson().fromJson<Map<String, String>>(
            AppCryptoManager.decrypt64Value(json), object : TypeToken<Map<String, String>>() {}.type)
    } catch (e: JsonParseException) {
        null
    }

    companion object {
        private val known = ConcurrentHashMap<Long, Pair<Int, ChatMessageView?>>()
    }

    private fun sizeOf(message: ChatMessageView): Long? = when {
        !message.isFile -> null
        message.fileKey != null -> SecureFiles.open(context, message.fileId, message.fileKey)?.length
        message.photoKey != null -> SentPhotos.sizeOf(context, message.fileId)
        else -> null
    }

    private fun personOf(conversationId: Long): String {
        val conversation = database.chatConversationDao().findById(conversationId) ?: return ""
        return conversation.contactName?.let { AppCryptoManager.decrypt64Value(it) }?.takeIf { it.isNotBlank() }
            ?: AppCryptoManager.decrypt64Value(conversation.phoneNumber)
    }

    fun contentOf(document: Document): ChatFile? = ReceivedFiles.find(context, document.message)

    /** Only the file: the message remains in the chat */
    fun delete(document: Document) {
        val fileId = document.message.fileId
        if (document.isLoose) {
            LooseFiles.remove(context, fileId)
        } else {
            SecureFiles.delete(context, fileId)
            SentPhotos.delete(context, fileId)
        }
    }

    suspend fun takeFromPublicFolder(
        onSearch: suspend (done: Int, total: Int) -> Unit,
        onProgress: suspend (done: Int, total: Int) -> Unit
    ): PublicFolder.Result {
        val ids = database.chatMessageDao().getIdsOfReceived()
        val messages = ArrayList<ChatMessage>()
        ids.forEachIndexed { index, id ->
            if (index % 25 == 0) onSearch(index, ids.size)
            val entity = database.chatMessageDao().findById(id) ?: return@forEachIndexed
            val metadata = entity.metadataJson?.takeIf { it.isNotEmpty() }?.let { metadataOf(it) }
            // The oldest messages have the file only in the text
            val text = if (metadata?.get("type") == "file_transfer") "" else AppCryptoManager.decrypt64Value(entity.text)
            messages.add(messageOf(entity, text, metadata))
        }
        val actor = DatabaseActor.getInstance(context)
        return PublicFolder(context).move(messages, { id, metadata -> actor.updateMessageMetadata(id, metadata) }, onProgress)
    }
}

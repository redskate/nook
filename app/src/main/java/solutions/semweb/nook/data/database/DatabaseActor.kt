package solutions.semweb.nook.data.database

import android.content.Context
import android.util.Log
import com.google.gson.Gson
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import solutions.semweb.nook.ChatConversation
import solutions.semweb.nook.ChatMessage
import solutions.semweb.nook.LogUtils
import solutions.semweb.nook.PhoneUtils
import solutions.semweb.nook.TrustedContact
import solutions.semweb.nook.chat.ChatManager
import solutions.semweb.nook.chat.ChatMessageView
import solutions.semweb.nook.chat.SecureFiles
import solutions.semweb.nook.chat.SentPhotos
import solutions.semweb.nook.crypto.AppCryptoManager
import solutions.semweb.nook.relaying.FileTransferManager
import solutions.semweb.nook.relaying.WaitingFiles
import solutions.semweb.nook.safeRun
import solutions.semweb.nook.safeRunSuspend
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Actor pattern for database ops on dedicated thread
 * Keeps compatibility with existing API
 */
class DatabaseActor private constructor(context: Context) {
    private val appContext: Context = context.applicationContext
    private val databaseManager by lazy {
        DatabaseManager.getInstance(appContext)
    }

    companion object {
        private const val TAG = "DatabaseActor"

        /** Read, change, write: two receipts arriving together must not delete each other */
        val metadataLock = Mutex()

        @Volatile
        private var INSTANCE: DatabaseActor? = null

        var onDatabaseTestFailed: ((String) -> Unit)? = null

        fun getInstance(context: Context): DatabaseActor {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: DatabaseActor(context.applicationContext).also {
                    INSTANCE = it
                    LogUtils.d(null, TAG, "✅ Singleton created")
                }
            }
        }

        fun reset() {
            INSTANCE = null
            onDatabaseTestFailed = null
        }
    }

    // Thread dedicated to database
    private val actorScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val requestChannel = Channel<DatabaseRequest>(Channel.UNLIMITED)
    private val isRunning = AtomicBoolean(false)
    private var isTested = AtomicBoolean(false)
    private var testResult = AtomicBoolean(false)
    private val gson = Gson()
    private val readyListeners = mutableListOf<() -> Unit>()

    // ========== SIMPLE READY FLAG ==========
    @Volatile
    var isReady = false
        private set

    // Callback for when database is ready
    var onDatabaseReady: (() -> Unit)? = null

    // ==================== REQUEST TYPES ====================
    sealed class DatabaseRequest {

        data class FindMessageByMetadata(
            val metadataKey: String,
            val metadataValue: String,
            val reply: CompletableDeferred<ChatMessage?>
        ) : DatabaseRequest()

        data class MarkMessageAsReplaced(
            val messageId: Long,
            val reply: CompletableDeferred<Boolean>
        ) : DatabaseRequest()

        data class GetSystemMessagesByType(
            val conversationId: Long,
            val metadataType: String,
            val reply: CompletableDeferred<List<ChatMessage>>
        ) : DatabaseRequest()

        data class DeleteChatConversationByContactName(
            val contactName: String,
            val reply: CompletableDeferred<Boolean>
        ) : DatabaseRequest()
        data class UpdateChatName(
            val phoneNumber: String,
            val newName: String,
            val reply: CompletableDeferred<Boolean>
        ) : DatabaseRequest()
        // Trusted Contacts
        data class GetTrustedContacts(val reply: CompletableDeferred<List<TrustedContact>>) : DatabaseRequest()
        data class SaveTrustedContact(val contact: TrustedContact, val reply: CompletableDeferred<Unit>) : DatabaseRequest()
        data class RemoveTrustedContact(val contactId: String, val reply: CompletableDeferred<Unit>) : DatabaseRequest()

        // Chat Conversations
        data class GetChatConversations(val reply: CompletableDeferred<List<ChatConversation>>) : DatabaseRequest()
        data class GetChatConversation(val phoneNumber: String, val reply: CompletableDeferred<ChatConversation?>) : DatabaseRequest()
        data class SaveChatConversation(val conversation: ChatConversation, val reply: CompletableDeferred<Unit>) : DatabaseRequest()
        data class UpdateChatConversation(val conversation: ChatConversation, val reply: CompletableDeferred<Unit>) : DatabaseRequest()
        data class DeleteChatConversation(val phoneNumber: String, val reply: CompletableDeferred<Boolean>) : DatabaseRequest()

        // App Settings
        data class GetSetting(val key: String, val defaultValue: String, val reply: CompletableDeferred<String>) : DatabaseRequest()
        data class GetBooleanSetting(val key: String, val defaultValue: Boolean, val reply: CompletableDeferred<Boolean>) : DatabaseRequest()
        data class SaveSetting(val key: String, val value: String, val valueType: String, val reply: CompletableDeferred<Unit>) : DatabaseRequest()
        data class SaveBooleanSetting(val key: String, val value: Boolean, val reply: CompletableDeferred<Unit>) : DatabaseRequest()

        data class UpdateChatEncryptionScheme(
            val phoneNumber: String,
            val encryptionScheme: String,
            val reply: CompletableDeferred<Boolean>
        ) : DatabaseRequest()

        data class UpdateChatEncryptionSchemeWidthPassword(
            val phoneNumber: String,
            val encryptionScheme: String,
            val encryptionPassword: String,
            val reply: CompletableDeferred<Boolean>
        ) : DatabaseRequest()

        data class UpdateChatEncodingScheme(
            val phoneNumber: String,
            val encodingScheme: String,
            val encodingPassword: String,
            val reply: CompletableDeferred<Boolean>
        ) : DatabaseRequest()

        data class AddMessageForConversation(
            val phoneNumber: String,
            val message: ChatMessage,
            val reply: CompletableDeferred<Long>
        ) : DatabaseRequest()

        // Delete Message
        data class DeleteMessageById(
            val messageId: Long,  // ERA String, ORA Long
            val reply: CompletableDeferred<Boolean>
        ) : DatabaseRequest()

        // Delete Message By Metadata
        data class DeleteMessageByMetadata(
            val metadataKey: String,
            val metadataValue: String,
            val reply: CompletableDeferred<Boolean>
        ) : DatabaseRequest()

        // Decoded Messages
        data class SaveDecodedMessage(
            val originalMessage: String,
            val decodedMessage: String,
            val sender: String,
            val senderName: String?,
            val timestamp: Long,
            val success: Boolean,
            val decodingScheme: String,
            val messageType: String,
            val additionalInfo: Map<String, Any>?,
            val reply: CompletableDeferred<Unit>
        ) : DatabaseRequest()

        data class GetDecodedMessages(val limit: Int, val reply: CompletableDeferred<List<DecodedMessageEntity.DecodedMessageDomain>>) : DatabaseRequest()

        // Test Database
        data class TestDatabase(val reply: CompletableDeferred<Boolean>) : DatabaseRequest()

        // Clear
        data class ClearDatabase(val reply: CompletableDeferred<Unit>) : DatabaseRequest()
    }

    private fun runInitialTest(): Boolean {
        if (isTested.get()) {
            return testResult.get()
        }

        LogUtils.d(null, TAG, "🧪 Test RUN ONCE...")

        return safeRun(TAG, appContext, defaultValue = false) {
            val testPassed = databaseManager.testDatabaseOperations(appContext)

            testResult.set(testPassed)
            isTested.set(true)

            if (testPassed) {
                LogUtils.d(null, TAG, "✅✅✅ DATABASE TEST PASSED!")
            } else {
                LogUtils.e(TAG, "❌❌❌ DATABASE TEST FAILED!")
            }

            testPassed
        }
    }

    // ==================== ACTOR LOOP ====================
    private fun startActor() {
        if (isRunning.getAndSet(true)) {
            LogUtils.d(null, TAG, "⚠️ Actor already in execution")
            return
        }

        actorScope.launch {
            LogUtils.d(null, TAG, "🚀 Actor started on thread: ${Thread.currentThread().name}")

            for (request in requestChannel) {
                safeRun(TAG, appContext, onError = { e ->
                    LogUtils.e(TAG, "❌ Error processing request", e)
                    completeRequestWithError(request, e)
                }) {
                    processRequest(request)
                }
            }

            LogUtils.d(null, TAG, "🛑 Actor stopped")
            isRunning.set(false)
        }
    }

    private suspend fun processRequest(request: DatabaseRequest) {
        when (request) {
            // FindMessageByMetadata
            is DatabaseRequest.FindMessageByMetadata -> {
                val result = findMessageByMetadataInternal(request.metadataKey, request.metadataValue)
                request.reply.complete(result)
            }

            // MarkMessageAsReplaced
            is DatabaseRequest.MarkMessageAsReplaced -> {
                val result = markMessageAsReplacedInternal(request.messageId)
                request.reply.complete(result)
            }

            // GetSystemMessagesByType
            is DatabaseRequest.GetSystemMessagesByType -> {
                val result = getSystemMessagesByTypeInternal(request.conversationId, request.metadataType)
                request.reply.complete(result)
            }

            // DeleteMessageByMetadata
            is DatabaseRequest.DeleteMessageByMetadata -> {
                val result = deleteMessageByMetadataInternal(request.metadataKey, request.metadataValue)
                request.reply.complete(result)
            }

            // UpdateChatName
            is DatabaseRequest.UpdateChatName -> {
                val result = updateChatNameInternal(request.phoneNumber, request.newName)
                request.reply.complete(result)
            }

            // Trusted Contacts
            is DatabaseRequest.GetTrustedContacts -> {
                val result = databaseManager.getTrustedContacts(appContext)
                request.reply.complete(result)
            }
            is DatabaseRequest.SaveTrustedContact -> {
                databaseManager.saveTrustedContact(request.contact, appContext)
                request.reply.complete(Unit)
            }
            is DatabaseRequest.RemoveTrustedContact -> {
                databaseManager.removeTrustedContact(request.contactId)
                request.reply.complete(Unit)
            }

            // Chat Conversations
            is DatabaseRequest.GetChatConversations -> {
                val result = databaseManager.getChatConversations(appContext)
                request.reply.complete(result)
            }
            is DatabaseRequest.GetChatConversation -> {
                val result = databaseManager.getChatConversation(request.phoneNumber, appContext)
                request.reply.complete(result)
            }
            is DatabaseRequest.SaveChatConversation -> {
                databaseManager.saveChatConversation(request.conversation, appContext)
                request.reply.complete(Unit)
            }
            is DatabaseRequest.UpdateChatConversation -> {
                databaseManager.updateChatConversation(request.conversation, appContext)
                request.reply.complete(Unit)
            }
            is DatabaseRequest.DeleteChatConversation -> {
                val result = deleteChatConversationInternal(request.phoneNumber)
                request.reply.complete(result)
            }
            is DatabaseRequest.DeleteChatConversationByContactName -> {
                val result = deleteChatConversationByContactNameInternal(request.contactName)
                request.reply.complete(result)
            }

            // App Settings
            is DatabaseRequest.GetSetting -> {
                val result = databaseManager.getSetting(request.key, request.defaultValue, appContext)
                request.reply.complete(result)
            }
            is DatabaseRequest.GetBooleanSetting -> {
                val result = databaseManager.getBooleanSetting(request.key, request.defaultValue, appContext)
                request.reply.complete(result)
            }
            is DatabaseRequest.SaveSetting -> {
                databaseManager.saveSetting(request.key, request.value, request.valueType, appContext)
                request.reply.complete(Unit)
            }
            is DatabaseRequest.SaveBooleanSetting -> {
                databaseManager.saveBooleanSetting(request.key, request.value, appContext)
                request.reply.complete(Unit)
            }

            // MESSAGES - UPDATED CASE
            is DatabaseRequest.AddMessageForConversation -> {
                val result = addMessageToConversationInternal(request.phoneNumber, request.message)
                request.reply.complete(result)  // Now completes with Long
            }

            is DatabaseRequest.DeleteMessageById -> {
                val result = deleteMessageByIdUsingDatabaseManager(request.messageId)
                request.reply.complete(result)
            }

            is DatabaseRequest.UpdateChatEncodingScheme -> {
                val result = databaseManager.updateEncodingAndPassword(
                    request.phoneNumber,
                    request.encodingScheme,
                    request.encodingPassword,
                    appContext
                )
                request.reply.complete(result)
            }

            is DatabaseRequest.UpdateChatEncryptionScheme -> {
                val result = databaseManager.updateChatEncryptionScheme(
                    request.phoneNumber,
                    request.encryptionScheme,
                    appContext
                )
                request.reply.complete(result)
            }

            // Decoded Messages
            is DatabaseRequest.SaveDecodedMessage -> {
                databaseManager.saveDecodedMessage(
                    request.originalMessage,
                    request.decodedMessage,
                    request.sender,
                    request.senderName,
                    request.timestamp,
                    request.success,
                    request.decodingScheme,
                    request.messageType,
                    request.additionalInfo,
                    appContext
                )
                request.reply.complete(Unit)
            }

            is DatabaseRequest.GetDecodedMessages -> {
                val result = databaseManager.getDecodedMessages(appContext, request.limit)
                request.reply.complete(result)
            }

            // Test Database
            is DatabaseRequest.TestDatabase -> {
                val result = databaseManager.testDatabaseOperations(appContext)
                request.reply.complete(result)
            }

            // Clear
            is DatabaseRequest.ClearDatabase -> {
                databaseManager.clearDatabase()
                request.reply.complete(Unit)
            }

            else -> {}
        }
    }

    /** Together with the messages also their files disappear, except those in the public Documents/nook */
    private fun deleteFilesOf(messages: List<ChatMessageEntity>) {
        for (entity in messages) {
            safeRun(TAG, appContext) {
                val message = ChatMessageView(entity.toDomain(appContext))
                if (message.isFile) {
                    if (message.isWaiting) {
                        WaitingFiles.getInstance(appContext).remove(entity.id)
                        FileTransferManager.getInstance(appContext).cancelWaiting(entity.id)
                    }
                    SecureFiles.delete(appContext, message.fileId)
                    SentPhotos.delete(appContext, message.fileId)
                    val cache = appContext.cacheDir.canonicalPath + File.separator
                    listOfNotNull(message.filePath, message.previewPath).map { File(it) }
                        .filter { it.canonicalPath.startsWith(cache) }
                        .forEach { it.delete() }
                }
            }
        }
    }

    /**
     * Deletes a message in database using long ID
     */
    suspend fun deleteMessageByIdUsingDatabaseManager(messageId: Long): Boolean {
        return withContext(Dispatchers.IO) {
            safeRun(TAG, appContext, defaultValue = false) {
                LogUtils.d(null, TAG, "🗑️ Deleting message ID Long: $messageId")

                val messageDao = databaseManager.database.chatMessageDao()
                deleteFilesOf(listOfNotNull(messageDao.findById(messageId)))
                val rowsDeleted = messageDao.deleteById(messageId)

                if (rowsDeleted > 0) {
                    LogUtils.d(null, TAG, "✅ Message $messageId deleted")
                    true
                } else {
                    // Fallback: search for ID
                    val messageEntity = messageDao.findById(messageId)
                    if (messageEntity != null) {
                        messageDao.delete(messageEntity)
                        LogUtils.d(null, TAG, "✅ Message $messageId deleted (via find)")
                        true
                    } else {
                        LogUtils.e(TAG, "❌ Message $messageId not found")
                        false
                    }
                }
            }
        }
    }

    /**
     * Update message metadata by message ID
     * @param messageId The database ID of the message
     * @param metadata The new metadata to merge with existing
     * @return true if successful, false otherwise
     */
    suspend fun updateMessageMetadata(messageId: Long, metadata: Map<String, String>): Boolean {
        return withContext(Dispatchers.IO) {
            metadataLock.withLock { writeMetadata(messageId, metadata) }
        }
    }

    private suspend fun writeMetadata(messageId: Long, metadata: Map<String, String>): Boolean {
        return withContext(Dispatchers.IO) {
            safeRun(TAG, appContext, defaultValue = false) {
                LogUtils.d(null, TAG, "📝 Updating metadata for message ID: $messageId")

                // Find the existing message
                val existingEntity = databaseManager.database.chatMessageDao().findById(messageId)

                if (existingEntity == null) {
                    LogUtils.e(TAG, "❌ Message not found for metadata update: $messageId")
                    return@safeRun false
                }

                // Get existing metadata
                // If they cannot be read, an exception: with an empty map the old ones would be overwritten,
                // and with them the key of the file
                val existingMetadata: Map<String, String> = if (existingEntity.metadataJson.isNullOrEmpty()) {
                    emptyMap()
                } else {
                    val decryptedJson = AppCryptoManager.decrypt64Value(existingEntity.metadataJson)
                    @Suppress("UNCHECKED_CAST")
                    gson.fromJson(decryptedJson, Map::class.java) as Map<String, String>
                }

                // Merge existing metadata with new metadata
                val mergedMetadata = existingMetadata.toMutableMap()
                mergedMetadata.putAll(metadata)

                // Convert to JSON and encrypt
                val metadataJson = gson.toJson(mergedMetadata)
                val encryptedMetadata = AppCryptoManager.encrypt64Value(metadataJson)

                // Update the entity
                val updatedEntity = existingEntity.copy(metadataJson = encryptedMetadata)

                // Save to database
                databaseManager.database.chatMessageDao().update(updatedEntity)

                LogUtils.d(null, TAG, "✅ Metadata updated for message $messageId: $metadata")
                true
            }
        }
    }

    /**
     * Delete a message by finding it through metadata
     */
    private suspend fun deleteMessageByMetadataInternal(metadataKey: String, metadataValue: String): Boolean {
        return withContext(Dispatchers.IO) {
            safeRun(TAG, appContext, defaultValue = false) {
                LogUtils.d(appContext, TAG,
                    "🗑️ Looking for message to delete with $metadataKey = $metadataValue")

                // Get all messages with metadata
                val allMessages = databaseManager.database.chatMessageDao().getAllMessagesWithMetadata()

                var messageFound: ChatMessageEntity? = null

                // Find the message with matching metadata
                for (entity in allMessages) {
                    safeRun(TAG, appContext) {
                        if (entity.metadataJson != null) {
                            val decryptedJson = AppCryptoManager.decrypt64Value(entity.metadataJson)
                            val metadata = gson.fromJson(decryptedJson, Map::class.java) as Map<String, String>

                            if (metadata[metadataKey] == metadataValue) {
                                messageFound = entity
                                LogUtils.d(appContext, TAG,
                                    "✅ Found message with metadata: ${entity.id}")
                            }
                        }
                    }
                }

                if (messageFound != null) {
                    // Delete the message
                    val rowsDeleted = databaseManager.database.chatMessageDao()
                        .deleteById(messageFound.id)

                    if (rowsDeleted > 0) {
                        LogUtils.d(appContext, TAG,
                            "✅ Deleted message: ${messageFound.id}")
                        true
                    } else {
                        false
                    }
                } else {
                    LogUtils.d(appContext, TAG,
                        "❌ No message found with $metadataKey = $metadataValue")
                    false
                }
            }
        }
    }

    /**
     * Find a message by ID (added for debugging)
     */
    suspend fun findMessageById(messageId: Long): ChatMessage? {
        return withContext(Dispatchers.IO) {
            safeRun(TAG, appContext, defaultValue = null) {
                val entity = databaseManager.database.chatMessageDao().findById(messageId)
                entity?.toDomain(appContext)
            }
        }
    }

    /**
     * Update an existing message
     */
    suspend fun updateMessage(message: ChatMessage): Boolean {
        waitForInitialization()
        return withContext(Dispatchers.IO) {
            safeRun(TAG, appContext, defaultValue = false) {
                LogUtils.d(null, TAG, "📝 Updating message ID: ${message.id}")

                // Find the conversation to get conversationId
                val conversation = getChatConversation(message.sender)
                if (conversation == null) {
                    LogUtils.e(TAG, "❌ Conversation not found for message")
                    return@safeRun false
                }

                // Get existing entity to preserve conversationId
                val existingEntity = databaseManager.database.chatMessageDao()
                    .findById(message.id)

                if (existingEntity == null) {
                    LogUtils.e(TAG, "❌ Message not found for update: ${message.id}")
                    return@safeRun false
                }

                // Create updated entity with same conversationId
                val updatedEntity = ChatMessageEntity.fromDomain(
                    message,
                    existingEntity.conversationId,
                    appContext
                )

                // Update in database
                databaseManager.database.chatMessageDao().update(updatedEntity)

                LogUtils.d(null, TAG, "✅ Message ${message.id} updated")
                true
            }
        }
    }

    /**
     * Internal implementation that actually does the database work
     * @return The generated database ID, or -1 if failed
     */
    private suspend fun addMessageToConversationInternal(phoneNumber: String, message: ChatMessage): Long {
        return withContext(Dispatchers.IO) {
            safeRun(TAG, appContext, defaultValue = -1L) {
                LogUtils.d(null, TAG, "🔍 Adding message to conversation for: $phoneNumber")
                LogUtils.d(null, TAG, "📝 Message temp ID: ${message.id}, text: ${message.text.take(30)}...")

                // Find or create conversation
                val conversation = findOrCreateConversation(phoneNumber, message)

                LogUtils.d(null, TAG, "✅ Using conversation ID: ${conversation.id}")

                // Create message entity
                val messageEntity = ChatMessageEntity.fromDomain(message, conversation.id, appContext)

                // Insert and get the generated ID
                val generatedId = databaseManager.database.chatMessageDao().insert(messageEntity)

                LogUtils.d(null, TAG,
                    "✅✅✅ Message saved with generated ID: $generatedId (original temp ID: ${message.id})")

                // Update conversation last message info
                updateConversationLastMessage(conversation, message)

                generatedId  // Return the generated ID
            }
        }
    }

    /**
     * Find an existing conversation or create a new one
     */
    private suspend fun findOrCreateConversation(phoneNumber: String, message: ChatMessage): ChatConversationEntity {
        val normalizedNumber = PhoneUtils.normalizePhoneNumber(phoneNumber)
        val phoneHash = AppCryptoManager.encrypt64Key(normalizedNumber)

        LogUtils.d(null, TAG, "🔑 Looking for conversation with hash: ${phoneHash.take(30)}...")

        // Try to find existing conversation
        var conversation = databaseManager.database.chatConversationDao()
            .findByPhoneHash(phoneHash)

        if (conversation == null) {
            // Try with encrypted phone number as fallback
            val encryptedPhone = AppCryptoManager.encrypt64Value(normalizedNumber)
            conversation = databaseManager.database.chatConversationDao()
                .findByPhoneNumber(encryptedPhone)
        }

        if (conversation == null) {
            // Create new conversation if not found
            LogUtils.d(null, TAG, "➕ Creating new conversation for: $normalizedNumber")

            val chatManager = ChatManager(appContext)
            val contactName = chatManager.getContactNameFromPhone(normalizedNumber)
                ?: formatPhoneNumberForDisplay(normalizedNumber)

            val newConversation = ChatConversation(
                phoneNumber = normalizedNumber,
                contactName = contactName,
                lastMessage = message.text,
                lastTimestamp = message.timestamp,
                unreadCount = if (!message.isOutgoing) 1 else 0,
                isYChat = false,
                encryptionScheme = ""
            )

            // Save conversation - this is a suspend function call
            this@DatabaseActor.saveChatConversation(newConversation)

            // Fetch the newly created entity
            conversation = databaseManager.database.chatConversationDao()
                .findByPhoneHash(phoneHash)
                ?: databaseManager.database.chatConversationDao()
                    .findByPhoneNumber(AppCryptoManager.encrypt64Value(normalizedNumber))
                        ?: throw IllegalStateException("Failed to create conversation")

            LogUtils.d(null, TAG, "✅ New conversation created with ID: ${conversation.id}")
        } else {
            LogUtils.d(null, TAG, "✅ Found existing conversation with ID: ${conversation.id}")
        }

        return conversation
    }

    /**
     * Mark a message as sent by its database ID
     * @param messageId The database ID of the message to mark as sent
     * @return true if successful, false otherwise
     */
    suspend fun markMessageAsSent(messageId: Long): Boolean {
        return withContext(Dispatchers.IO) {
            safeRun(TAG, appContext, defaultValue = false) {
                LogUtils.d(null, TAG, "✉️ Marking message as sent by ID: $messageId")

                // Find the message by its database ID
                val messageEntity = databaseManager.database.chatMessageDao().findById(messageId)

                if (messageEntity != null) {
                    // Update the message to mark as sent
                    val updatedEntity = messageEntity.copy(isSent = true)
                    databaseManager.database.chatMessageDao().update(updatedEntity)

                    LogUtils.d(null, TAG, "✅ Message $messageId marked as sent successfully")
                    true
                } else {
                    LogUtils.w(null, TAG, "⚠️ Message $messageId not found")
                    false
                }
            }
        }
    }

    /**
     * Update conversation with last message info
     */
    /** Deletes a received message, and in the list of the chats shows again the one before */
    suspend fun withdrawMessage(messageId: Long) {
        withContext(Dispatchers.IO) {
            safeRun(TAG, appContext) {
                val messages = databaseManager.database.chatMessageDao()
                val message = messages.findById(messageId) ?: return@safeRun
                messages.deleteById(messageId)

                val conversations = databaseManager.database.chatConversationDao()
                val conversation = conversations.findById(message.conversationId) ?: return@safeRun
                val last = messages.getLatestMessages(message.conversationId, 1).firstOrNull()
                conversations.update(conversation.copy(
                    lastMessage = last?.text ?: "",         // both are encrypted in the same way
                    lastTimestamp = last?.timestamp ?: conversation.lastTimestamp,
                    unreadCount = maxOf(0, conversation.unreadCount - 1)
                ))
            }
        }
    }

    private suspend fun updateConversationLastMessage(conversation: ChatConversationEntity, message: ChatMessage) {
        safeRun(TAG, appContext) {
            val updatedEntity = conversation.copy(
                lastMessage = AppCryptoManager.encrypt64Value(message.text),
                lastTimestamp = message.timestamp,
                unreadCount = if (!message.isOutgoing) conversation.unreadCount + 1 else conversation.unreadCount,
                updatedAt = System.currentTimeMillis()
            )
            databaseManager.database.chatConversationDao().update(updatedEntity)
            LogUtils.d(null, TAG, "✅ Updated conversation last message")
        }
    }

    private fun saveMessageToEntity(entity: ChatConversationEntity, message: ChatMessage): Boolean {
        return safeRun(TAG, appContext, defaultValue = false) {
            val messageEntity = ChatMessageEntity.fromDomain(message, entity.id, appContext)

            val existingMessage = databaseManager.database.chatMessageDao()
                .findById(messageEntity.id)

            if (existingMessage == null) {
                val newId = databaseManager.database.chatMessageDao().insert(messageEntity)
                LogUtils.d(null, TAG, "💾 Message saved in db with ID: $newId")

                entity.lastMessage = AppCryptoManager.encrypt64Value(message.text)
                entity.lastTimestamp = message.timestamp
                if (!message.isOutgoing) {
                    entity.unreadCount += 1
                }
                databaseManager.database.chatConversationDao().update(entity)

                LogUtils.d(null, TAG, "✅✅✅ MESSAGE SAVED WITH SUCCESS!")
                true
            } else {
                Log.w(TAG, "⚠️ Message already existing (ID: ${messageEntity.id})")
                true
            }
        }
    }

    private suspend fun createNewConversationForMessage(phoneNumber: String, message: ChatMessage): Long {
        return withContext(Dispatchers.IO) {
            safeRun(TAG, appContext, defaultValue = -1L) {
                LogUtils.d(null, TAG, "🔨 Create new conversation for: $phoneNumber")

                val normalizedNumber = PhoneUtils.normalizePhoneNumber(phoneNumber)
                val formattedNumber = formatPhoneNumberForDisplay(normalizedNumber)

                val chatManager = ChatManager(appContext)
                val contactName = chatManager.getContactNameFromPhone(normalizedNumber) ?: formattedNumber

                val newConversation = ChatConversation(
                    phoneNumber = normalizedNumber,
                    contactName = contactName,
                    lastMessage = message.text,
                    lastTimestamp = System.currentTimeMillis(),
                    messages = mutableListOf(message),
                    unreadCount = if (!message.isOutgoing) 1 else 0,
                    isYChat = false,
                    encryptionScheme = ""
                )

                // Save conversation - this is a suspend function call
                // We need to call it properly within the coroutine context
                this@DatabaseActor.saveChatConversation(newConversation)

                LogUtils.d(null, TAG, "✅ New conversation created with number: $normalizedNumber")

                // Now try to add the message to the new conversation
                // Call the internal method recursively - it's also suspend
                addMessageToConversationInternal(normalizedNumber, message)
            }
        }
    }

    private fun deleteChatConversationByContactNameInternal(contactName: String): Boolean {
        return safeRun(TAG, appContext, defaultValue = false) {
            LogUtils.d(null, TAG, "🗑️ Deleting chat for contactName (decrypted): $contactName")
            // Get all conversation to be sure to find the right one
            val allConversations = databaseManager.database.chatConversationDao().getAll()
            LogUtils.d(null, TAG, "📊 Total chats in DB: ${allConversations.size}")

            var foundEntity: ChatConversationEntity? = null

            // Scan and compare every contact_name for comparison
            for (conv in allConversations) {
                safeRun(TAG, appContext) {
                    val decryptedContactName = conv.contactName?.let {
                        AppCryptoManager.decrypt64Value(it)
                    }
                    if (decryptedContactName == contactName) {
                        foundEntity = conv
                        LogUtils.d(null, TAG, "  ✅✅✅ FOUND! ID: ${conv.id}")
                    }
                }
            }

            // if found, delete
            foundEntity?.let { entity ->
                // First delete the messages
                deleteFilesOf(databaseManager.database.chatMessageDao().getByConversation(entity.id))
                databaseManager.database.chatMessageDao().deleteByConversation(entity.id)

                // Then the conversation itsself
                if (!entity.phoneHash.isNullOrEmpty()) {
                    databaseManager.database.chatConversationDao().deleteByPhoneHash(entity.phoneHash)
                    LogUtils.d(null, TAG, "✅ Chat deleted via phone_hash: ${entity.phoneHash}")
                } else {
                    // Fallback: delete per ID
                    databaseManager.database.chatConversationDao().delete(entity)
                    LogUtils.d(null, TAG, "✅ Chat deleted via entity delete")
                }

                return@safeRun true
            }

            LogUtils.d(null, TAG, "❌ No conversation found with contactName: $contactName")
            false
        }
    }

    private fun deleteChatConversationInternal(phoneNumber: String): Boolean {
        return safeRun(TAG, appContext, defaultValue = false) {
            val phoneHash = AppCryptoManager.encrypt64Key(phoneNumber)

            // Search for conversation
            val conversationEntity = databaseManager.database.chatConversationDao()
                .findByPhoneHash(phoneHash)

            conversationEntity?.let { entity ->
                // First delete its messages
                deleteFilesOf(databaseManager.database.chatMessageDao().getByConversation(entity.id))
                databaseManager.database.chatMessageDao().deleteByConversation(entity.id)

                // Then the conversation itself
                databaseManager.database.chatConversationDao().deleteByPhoneHash(phoneHash)

                LogUtils.d(null, TAG, "✅ Chat deleted: $phoneNumber")
                true
            } ?: run {
                // Fallback: try with old method
                val encryptedPhone = AppCryptoManager.encrypt64Value(phoneNumber)
                val entityByPhone = databaseManager.database.chatConversationDao()
                    .findByPhoneNumber(encryptedPhone)

                entityByPhone?.let { entity ->
                    deleteFilesOf(databaseManager.database.chatMessageDao().getByConversation(entity.id))
                    databaseManager.database.chatMessageDao().deleteByConversation(entity.id)
                    databaseManager.database.chatConversationDao().deleteByPhoneNumber(encryptedPhone)

                    LogUtils.d(null, TAG, "✅ Chat deleted with fallback: $phoneNumber")
                    true
                } ?: run {
                    LogUtils.e(TAG, "❌ Conversation not found for: $phoneNumber")
                    false
                }
            }
        }
    }

    private fun completeRequestWithError(request: DatabaseRequest, error: Exception) {
        when (request) {
            is DatabaseRequest.GetTrustedContacts -> request.reply.completeExceptionally(error)
            is DatabaseRequest.SaveTrustedContact -> request.reply.completeExceptionally(error)
            is DatabaseRequest.RemoveTrustedContact -> request.reply.completeExceptionally(error)
            is DatabaseRequest.GetChatConversations -> request.reply.completeExceptionally(error)
            is DatabaseRequest.GetChatConversation -> request.reply.completeExceptionally(error)
            is DatabaseRequest.SaveChatConversation -> request.reply.completeExceptionally(error)
            is DatabaseRequest.UpdateChatConversation -> request.reply.completeExceptionally(error)
            is DatabaseRequest.DeleteChatConversation -> request.reply.completeExceptionally(error)
            is DatabaseRequest.GetSetting -> request.reply.completeExceptionally(error)
            is DatabaseRequest.GetBooleanSetting -> request.reply.completeExceptionally(error)
            is DatabaseRequest.SaveSetting -> request.reply.completeExceptionally(error)
            is DatabaseRequest.SaveBooleanSetting -> request.reply.completeExceptionally(error)
            is DatabaseRequest.SaveDecodedMessage -> request.reply.completeExceptionally(error)
            is DatabaseRequest.GetDecodedMessages -> request.reply.completeExceptionally(error)
            is DatabaseRequest.TestDatabase -> request.reply.completeExceptionally(error)
            is DatabaseRequest.ClearDatabase -> request.reply.completeExceptionally(error)
            is DatabaseRequest.AddMessageForConversation -> request.reply.completeExceptionally(error)
            is DatabaseRequest.DeleteMessageById -> request.reply.completeExceptionally(error)
            is DatabaseRequest.DeleteMessageByMetadata -> request.reply.completeExceptionally(error)
            else -> {}
        }
    }

    // ==================== PUBLIC API (SUSPEND) ====================

    /**
     * Find a message by its metadata
     */
    suspend fun findMessageByMetadata(metadataKey: String, metadataValue: String): ChatMessage? {
        waitForInitialization()
        val reply = CompletableDeferred<ChatMessage?>()
        requestChannel.send(DatabaseRequest.FindMessageByMetadata(metadataKey, metadataValue, reply))
        return reply.await()
    }

    /**
     * Mark a message as replaced (soft delete)
     */
    suspend fun markMessageAsReplaced(messageId: Long): Boolean {
        waitForInitialization()
        val reply = CompletableDeferred<Boolean>()
        requestChannel.send(DatabaseRequest.MarkMessageAsReplaced(messageId, reply))
        return reply.await()
    }

    /**
     * Get system messages of a specific type for a conversation
     */
    suspend fun getSystemMessagesByType(conversationId: Long, metadataType: String): List<ChatMessage> {
        waitForInitialization()
        val reply = CompletableDeferred<List<ChatMessage>>()
        requestChannel.send(DatabaseRequest.GetSystemMessagesByType(conversationId, metadataType, reply))
        return reply.await()
    }

    /**
     * Delete a dummy/progress message by finding it through metadata
     */
    suspend fun deleteDummyMessageByMetadata(metadataKey: String, metadataValue: String): Boolean {
        waitForInitialization()
        val reply = CompletableDeferred<Boolean>()
        requestChannel.send(DatabaseRequest.DeleteMessageByMetadata(metadataKey, metadataValue, reply))
        return reply.await()
    }

    /**
     * Delete a dummy/progress message
     */
    suspend fun deleteDummyMessage(messageId: Long): Boolean {
        waitForInitialization()
        return withContext(Dispatchers.IO) {
            safeRun(TAG, appContext, defaultValue = false) {
                LogUtils.d(appContext, TAG, "🗑️ Deleting dummy message: $messageId")

                val rowsDeleted = databaseManager.database.chatMessageDao().deleteById(messageId)

                if (rowsDeleted > 0) {
                    LogUtils.d(appContext, TAG, "✅ Dummy message deleted")
                    true
                } else {
                    LogUtils.w(appContext, TAG, "⚠️ Dummy message not found")
                    false
                }
            }
        }
    }

    suspend fun updateChatName(phoneNumber: String, newName: String): Boolean {
        waitForInitialization()
        val reply = CompletableDeferred<Boolean>()
        requestChannel.send(DatabaseRequest.UpdateChatName(phoneNumber, newName, reply))
        return reply.await()
    }

    suspend fun updateChatEncryptionScheme(phoneNumber: String, encryptionScheme: String): Boolean {
        waitForInitialization()
        val reply = CompletableDeferred<Boolean>()
        requestChannel.send(DatabaseRequest.UpdateChatEncryptionScheme(phoneNumber, encryptionScheme, reply))
        return reply.await()
    }

    suspend fun updateChatEncodingScheme(phoneNumber: String, encodingScheme: String, encodingPassword: String): Boolean {
        waitForInitialization()
        val reply = CompletableDeferred<Boolean>()
        requestChannel.send(DatabaseRequest.UpdateChatEncodingScheme(phoneNumber, encodingScheme, encodingPassword, reply))
        return reply.await()
    }

    suspend fun getTrustedContacts(): List<TrustedContact> {
        waitForInitialization()
        val reply = CompletableDeferred<List<TrustedContact>>()
        requestChannel.send(DatabaseRequest.GetTrustedContacts(reply))
        return reply.await()
    }

    suspend fun saveTrustedContact(contact: TrustedContact) {
        waitForInitialization()
        val reply = CompletableDeferred<Unit>()
        requestChannel.send(DatabaseRequest.SaveTrustedContact(contact, reply))
        reply.await()
    }

    suspend fun removeTrustedContact(contactId: String) {
        waitForInitialization()
        val reply = CompletableDeferred<Unit>()
        requestChannel.send(DatabaseRequest.RemoveTrustedContact(contactId, reply))
        reply.await()
    }

    suspend fun getChatConversations(): List<ChatConversation> {
        waitForInitialization()
        val reply = CompletableDeferred<List<ChatConversation>>()
        requestChannel.send(DatabaseRequest.GetChatConversations(reply))
        return reply.await()
    }

    suspend fun getChatConversation(phoneNumber: String): ChatConversation? {
        waitForInitialization()
        val reply = CompletableDeferred<ChatConversation?>()
        requestChannel.send(DatabaseRequest.GetChatConversation(phoneNumber, reply))
        return reply.await()
    }

    suspend fun saveChatConversation(conversation: ChatConversation) {
        waitForInitialization()
        val reply = CompletableDeferred<Unit>()
        requestChannel.send(DatabaseRequest.SaveChatConversation(conversation, reply))
        reply.await()
    }

    suspend fun updateChatConversation(conversation: ChatConversation) {
        waitForInitialization()
        val reply = CompletableDeferred<Unit>()
        requestChannel.send(DatabaseRequest.UpdateChatConversation(conversation, reply))
        reply.await()
    }

    suspend fun deleteChatConversation(phoneNumber: String): Boolean {
        waitForInitialization()
        val reply = CompletableDeferred<Boolean>()
        requestChannel.send(DatabaseRequest.DeleteChatConversation(phoneNumber, reply))
        return reply.await()
    }

    suspend fun deleteChatConversationByContactName(contactName: String): Boolean {
        waitForInitialization()
        val reply = CompletableDeferred<Boolean>()
        requestChannel.send(DatabaseRequest.DeleteChatConversationByContactName(contactName, reply))
        return reply.await()
    }

    suspend fun getSetting(key: String, defaultValue: String = ""): String {
        waitForInitialization()
        val reply = CompletableDeferred<String>()
        requestChannel.send(DatabaseRequest.GetSetting(key, defaultValue, reply))
        return reply.await()
    }

    suspend fun getBooleanSetting(key: String, defaultValue: Boolean = false): Boolean {
        waitForInitialization()
        val reply = CompletableDeferred<Boolean>()
        requestChannel.send(DatabaseRequest.GetBooleanSetting(key, defaultValue, reply))
        return reply.await()
    }

    suspend fun saveSetting(key: String, value: String, valueType: String = "string") {
        waitForInitialization()
        val reply = CompletableDeferred<Unit>()
        requestChannel.send(DatabaseRequest.SaveSetting(key, value, valueType, reply))
        reply.await()
    }

    suspend fun saveBooleanSetting(key: String, value: Boolean) {
        waitForInitialization()
        val reply = CompletableDeferred<Unit>()
        requestChannel.send(DatabaseRequest.SaveBooleanSetting(key, value, reply))
        reply.await()
    }

    suspend fun deleteMessageById(messageId: Long): Boolean {
        waitForInitialization()
        val reply = CompletableDeferred<Boolean>()
        requestChannel.send(DatabaseRequest.DeleteMessageById(messageId, reply))
        return reply.await()
    }

    private fun findConversationForMessages(phoneNumber: String): ChatConversationEntity? {
        return safeRun(TAG, appContext, defaultValue = null) {
            val normalizedNumber = PhoneUtils.normalizePhoneNumber(phoneNumber)
            val phoneHash = AppCryptoManager.encrypt64Key(normalizedNumber)

            // Prima prova con phone_hash
            var entity = databaseManager.database.chatConversationDao()
                .findByPhoneHash(phoneHash)

            if (entity == null) {
                // Fallback con numero cifrato
                val encryptedPhone = AppCryptoManager.encrypt64Value(normalizedNumber)
                entity = databaseManager.database.chatConversationDao()
                    .findByPhoneNumber(encryptedPhone)
            }

            entity
        }
    }

    /**
     * Counts total messages for a conversation using ID
     */
    suspend fun countMessagesForConversationId(conversationId: Long): Int {
        waitForInitialization()
        return withContext(Dispatchers.IO) {
            safeRun(TAG, appContext, defaultValue = 0) {
                val count = databaseManager.database.chatMessageDao()
                    .countByConversation(conversationId)
                LogUtils.d(appContext, TAG,
                    "📊 countMessagesForConversationId: ID=$conversationId, count=$count")
                count
            }
        }
    }

    /**
     * More efficient - get last n messages (opening a chat)
     */
    suspend fun getLatestMessagesByConversationId(conversationId: Long, limit: Int): List<ChatMessage> {
        waitForInitialization()
        return withContext(Dispatchers.IO) {
            safeRun(TAG, appContext, defaultValue = emptyList()) {
                val messageEntities = databaseManager.database.chatMessageDao()
                    .getLatestMessages(conversationId, limit)

                // Decrypt
                val messages = messageEntities.mapNotNull { entity ->
                    safeRun(TAG, appContext, defaultValue = null) {
                        entity.toDomain(appContext)
                    }
                }.reversed()

                messages
            }
        }
    }

    /**
     * Gets older messages using limit and offset
     */
    suspend fun getOlderMessagesByConversationId(conversationId: Long, limit: Int, offset: Int): List<ChatMessage> {
        waitForInitialization()
        return withContext(Dispatchers.IO) {
            safeRun(TAG, appContext, defaultValue = emptyList()) {
                val messageEntities = databaseManager.database.chatMessageDao()
                    .getOlderMessages(conversationId, limit, offset)

                // Decrypt
                val messages = messageEntities.mapNotNull { entity ->
                    safeRun(TAG, appContext, defaultValue = null) {
                        entity.toDomain(appContext)
                    }
                }

                messages
            }
        }
    }

    /**
     * Gets all messages for a certain conv. Mainly for chat import/export
     */
    suspend fun getAllMessagesForConversation(phoneNumber: String): List<ChatMessage> {
        waitForInitialization()
        return withContext(Dispatchers.IO) {
            safeRun(TAG, appContext, defaultValue = emptyList()) {
                LogUtils.d(appContext, TAG, "🔍 getAllMessagesForConversation for: $phoneNumber")

                // Find the conversation
                val conversation = findConversationForMessages(phoneNumber)

                if (conversation != null) {
                    LogUtils.d(appContext, TAG, "✅ Conversation found, ID: ${conversation.id}")

                    // Get all messages
                    val messageEntities = databaseManager.database.chatMessageDao()
                        .getByConversation(conversation.id)

                    LogUtils.d(appContext, TAG, "📊 Total messages in DB: ${messageEntities.size}")

                    // Decrypt and convert
                    val messages = mutableListOf<ChatMessage>()

                    for (messageEntity in messageEntities) {
                        val message = safeRun(TAG, appContext, defaultValue = null) {
                            messageEntity.toDomain(appContext)
                        }

                        if (message != null) {
                            messages.add(message)
                        } else {
                            // Add an error message for traceability
                            messages.add(
                                ChatMessage(
                                    id = -1, // ID di errore
                                    text = "[CORRUPTED MESSAGE - DECRYPTION ERROR]",
                                    sender = "system",
                                    timestamp = messageEntity.timestamp,
                                    isDecoded = false,
                                    isSent = true,
                                )
                            )
                        }
                    }

                    LogUtils.d(appContext, TAG, "✅ Decrypted messages: ${messages.size}")
                    messages

                } else {
                    LogUtils.w(appContext, TAG, "⚠️ Conversation not found for: $phoneNumber")
                    emptyList()
                }
            }
        }
    }

    /**
     * Get messages inside a specific time range
     */
    suspend fun getMessagesInTimeRange(phoneNumber: String, startTime: Long, endTime: Long): List<ChatMessage> {
        waitForInitialization()
        return withContext(Dispatchers.IO) {
            safeRun(TAG, appContext, defaultValue = emptyList()) {
                LogUtils.d(appContext, TAG, "📅 Getting messages in range for: $phoneNumber")

                val conversation = findConversationForMessages(phoneNumber)

                if (conversation != null) {
                    LogUtils.d(appContext, TAG, "✅ Conversation found, ID: ${conversation.id}")
                    getMessagesForConversationById(conversation.id, startTime, endTime)
                } else {
                    LogUtils.w(appContext, TAG, "⚠️ Conversation not found for: $phoneNumber")
                    emptyList()
                }
            }
        }
    }

    /**
     * Helper to get messages of a chat inside a time range
     */
    private suspend fun getMessagesForConversationById(
        conversationId: Long,
        startTime: Long,
        endTime: Long
    ): List<ChatMessage> {
        return withContext(Dispatchers.IO) {
            safeRun(TAG, appContext, defaultValue = emptyList()) {
                LogUtils.d(appContext, TAG, "📊 Query messages for conv ID: $conversationId, range: $startTime-$endTime")

                val messageEntities = databaseManager.database.chatMessageDao()
                    .getMessagesInTimeRange(conversationId, startTime, endTime)

                LogUtils.d(appContext, TAG, "✅ Messages found in range: ${messageEntities.size}")

                // Decrypt and convert
                val messages = mutableListOf<ChatMessage>()

                for (messageEntity in messageEntities) {
                    val message = safeRun(TAG, appContext, defaultValue = null) {
                        messageEntity.toDomain(appContext)
                    }

                    if (message != null) {
                        messages.add(message)
                    } else {
                        // Add error message for traceability
                        messages.add(
                            ChatMessage(
                                id = -1,
                                text = "[CORRUPTED MESSAGE]",
                                sender = "system",
                                timestamp = messageEntity.timestamp,
                                isDecoded = false,
                                isSent = true,
                            )
                        )
                    }
                }

                LogUtils.d(appContext, TAG, "✅ Decrypted messages: ${messages.size}")
                messages
            }
        }
    }

    suspend fun saveDecodedMessage(
        originalMessage: String,
        decodedMessage: String,
        sender: String,
        senderName: String? = null,
        timestamp: Long = System.currentTimeMillis(),
        success: Boolean = true,
        decodingScheme: String = "unknown",
        messageType: String = "sms",
        additionalInfo: Map<String, Any>? = null
    ) {
        waitForInitialization()
        val reply = CompletableDeferred<Unit>()
        requestChannel.send(DatabaseRequest.SaveDecodedMessage(
            originalMessage, decodedMessage, sender, senderName,
            timestamp, success, decodingScheme, messageType,
            additionalInfo, reply
        ))
        reply.await()
    }

    suspend fun getDecodedMessages(limit: Int = 100): List<DecodedMessageEntity.DecodedMessageDomain> {
        waitForInitialization()
        val reply = CompletableDeferred<List<DecodedMessageEntity.DecodedMessageDomain>>()
        requestChannel.send(DatabaseRequest.GetDecodedMessages(limit, reply))
        return reply.await()
    }

    suspend fun testDatabase(): Boolean {
        waitForInitialization()
        val reply = CompletableDeferred<Boolean>()
        requestChannel.send(DatabaseRequest.TestDatabase(reply))
        return reply.await()
    }

    suspend fun clearDatabase() {
        waitForInitialization()
        val reply = CompletableDeferred<Unit>()
        requestChannel.send(DatabaseRequest.ClearDatabase(reply))
        reply.await()
    }

    /**
     * Add a message to a conversation and return the generated database ID
     * @param phoneNumber The phone number of the conversation
     * @param message The message to add
     * @return The generated database ID, or -1 if failed
     */
    suspend fun addMessageToConversation(phoneNumber: String, message: ChatMessage): Long {
        waitForInitialization()
        val reply = CompletableDeferred<Long>()
        requestChannel.send(DatabaseRequest.AddMessageForConversation(phoneNumber, message, reply))
        return reply.await()
    }

    // Add this helper function to wait for initialization
    private suspend fun waitForInitialization() {
        if (!isReady) {
            LogUtils.d(null, TAG, "⏳ Waiting for database initialization...")
            // Simple loop - check every 100ms for up to 30 seconds
            var attempts = 0
            while (!isReady && attempts < 300) { // 300 * 100ms = 30 seconds
                delay(100)
                attempts++
            }
            if (!isReady) {
                LogUtils.e(TAG, "⚠️ Database still not ready after waiting, proceeding anyway")
            } else {
                LogUtils.d(null, TAG, "✅ Database ready, continuing")
            }
        }
    }

    // Add delay function
    private suspend fun delay(time: Long) {
        kotlinx.coroutines.delay(time)
    }

    // ==================== CALLBACK METHODS ====================
    fun deleteChatConversationWithCallback(
        phoneNumber: String,
        contactName: String?,
        onSuccess: () -> Unit = {},
        onError: (String) -> Unit = {}
    ) {
        actorScope.launch {
            safeRunSuspend(TAG, appContext, onError = { e ->
                withContext(Dispatchers.Main) {
                    onError(e.message ?: "Unknown error")
                }
            }) {
                if (!isReady) {
                    withContext(Dispatchers.Main) {
                        onError("Database not ready yet")
                    }
                    return@safeRunSuspend
                }

                val normalizedNumber = PhoneUtils.normalizePhoneNumber(phoneNumber)
                var result = deleteChatConversation(normalizedNumber)

                if (result) {
                    withContext(Dispatchers.Main) { onSuccess() }
                } else if (!contactName.isNullOrBlank()) {
                    // 🔥 Try with contactName
                    LogUtils.d(null, TAG, "🔄 Deletion Try via contactName: $contactName")
                    result = deleteChatConversationByContactName(contactName)

                    if (result) {
                        withContext(Dispatchers.Main) { onSuccess() }
                    } else {
                        withContext(Dispatchers.Main) {
                            onError("Conversation not found")
                        }
                    }
                } else {
                    withContext(Dispatchers.Main) {
                        onError("Conversation not found")
                    }
                }
            }
        }
    }

    init {
        startActor()

        // RUN THE TEST JUST ONCE IN BACKGROUND
        CoroutineScope(Dispatchers.IO).launch {
            val testPassed = runInitialTest()

            if (!testPassed) {
                val reason = "Database test failed at start"
                onDatabaseTestFailed?.invoke(reason)
                LogUtils.e(TAG, "💥💥💥 $reason - APP IN DANGER")
            } else {
                // ========== SET READY FLAG ==========
                isReady = true
                onDatabaseReady?.invoke()

                // Notify all listeners
                withContext(Dispatchers.Main) {
                    readyListeners.forEach { it.invoke() }
                    readyListeners.clear()
                }

                LogUtils.d(null, TAG, "🚦 Database READY - testDatabaseOperations completed")
            }
        }
    }

    /**
     * Clear counter unread of a chat
     */
    suspend fun resetUnreadCount(phoneNumber: String): Boolean {
        waitForInitialization()
        return withContext(Dispatchers.IO) {
            safeRun(TAG, appContext, defaultValue = false) {
                LogUtils.d(null, TAG, "🔄 resetUnreadCount for: $phoneNumber")

                val normalizedNumber = PhoneUtils.normalizePhoneNumber(phoneNumber)
                LogUtils.d(null, TAG, "📱 Normalized number: $normalizedNumber")

                val phoneHash = AppCryptoManager.encrypt64Key(normalizedNumber)
                LogUtils.d(null, TAG, "🔑 Generated phone hash: ${phoneHash.take(30)}...")

                // Use DAO to update
                val dao = databaseManager.database.chatConversationDao()

                // First try: per phone_hash
                var rowsUpdated = dao.resetUnreadCountByHash(phoneHash)
                LogUtils.d(null, TAG, "📍 Update via phone_hash: $rowsUpdated righe")

                if (rowsUpdated == 0) {
                    // Fallback: try via encrypted phone_number
                    val encryptedPhone = AppCryptoManager.encrypt64Value(normalizedNumber)
                    rowsUpdated = dao.resetUnreadCountByPhone(encryptedPhone)
                    LogUtils.d(null, TAG, "📍 Update via phone_number: $rowsUpdated row(s)")

                    if (rowsUpdated > 0) {
                        // when found via phone_number, update also phone_hash
                        val entity = dao.findByPhoneNumber(encryptedPhone)
                        entity?.let {
                            if (it.phoneHash.isNullOrEmpty()) {
                                it.phoneHash = phoneHash
                                dao.update(it)
                                LogUtils.d(null, TAG, "✅ Phone_hash added")
                            }
                        }
                    }
                }

                if (rowsUpdated > 0) {
                    LogUtils.d(null, TAG, "✅ UnreadCount cleared for: $phoneNumber")
                    true
                } else {
                    Log.w(TAG, "⚠️ No conversation found for: $phoneNumber")
                    false
                }
            }
        }
    }

    private fun updateChatNameInternal(phoneNumber: String, newName: String): Boolean {
        return safeRun(TAG, appContext, defaultValue = false) {
            LogUtils.d(null, TAG, "📝 Updating chat name for: $phoneNumber -> $newName")

            val normalizedNumber = PhoneUtils.normalizePhoneNumber(phoneNumber)
            val phoneHash = AppCryptoManager.encrypt64Key(normalizedNumber)

            val dao = databaseManager.database.chatConversationDao()
            val entity = dao.findByPhoneHash(phoneHash)

            if (entity != null) {
                // Create new name
                val encryptedNewName = AppCryptoManager.encrypt64Value(newName)

                // Create an updated pair of entity
                val updatedEntity = entity.copy(
                    contactName = encryptedNewName,
                    updatedAt = System.currentTimeMillis()
                )

                // Uupdate in database
                dao.update(updatedEntity)

                LogUtils.d(null, TAG, "✅ Chat name updated for: $phoneNumber")
                true
            } else {
                Log.w(TAG, "⚠️ Conversation not found for: $phoneNumber")
                false
            }
        }
    }

    /**
     * Find a message by metadata key-value pair
     */
    private suspend fun findMessageByMetadataInternal(metadataKey: String, metadataValue: String): ChatMessage? {
        return withContext(Dispatchers.IO) {
            safeRun(TAG, appContext, defaultValue = null) {
                LogUtils.d(appContext, TAG, "🔍 Finding message by metadata: $metadataKey = $metadataValue")

                // Get all messages with metadata (this is a simplification - in production you'd want a better query)
                val allMessages = databaseManager.database.chatMessageDao().getAllMessagesWithMetadata()

                for (entity in allMessages) {
                    val result = safeRun(TAG, appContext, defaultValue = null) {
                        if (entity.metadataJson != null) {
                            val decryptedJson = AppCryptoManager.decrypt64Value(entity.metadataJson)
                            val metadata = gson.fromJson(decryptedJson, Map::class.java) as Map<String, String>

                            if (metadata[metadataKey] == metadataValue) {
                                LogUtils.d(appContext, TAG, "✅ Found message with metadata: ${entity.id}")
                                return@safeRun entity.toDomain(appContext)
                            }
                        }
                        null
                    }

                    if (result != null) {
                        return@safeRun result
                    }
                }

                LogUtils.d(appContext, TAG, "❌ No message found with metadata: $metadataKey = $metadataValue")
                null
            }
        }
    }

    /**
     * Mark a message as replaced (soft delete)
     */
    private suspend fun markMessageAsReplacedInternal(messageId: Long): Boolean {
        return withContext(Dispatchers.IO) {
            safeRun(TAG, appContext, defaultValue = false) {
                LogUtils.d(appContext, TAG, "🗑️ Marking message as replaced: $messageId")

                val rowsUpdated = databaseManager.database.chatMessageDao()
                    .markAsReplaced(messageId)

                if (rowsUpdated > 0) {
                    LogUtils.d(appContext, TAG, "✅ Message $messageId marked as replaced")
                    true
                } else {
                    LogUtils.w(appContext, TAG, "⚠️ Message $messageId not found for replacement")
                    false
                }
            }
        }
    }

    /**
     * Get all system messages of a specific type for a conversation
     */
    private suspend fun getSystemMessagesByTypeInternal(conversationId: Long, metadataType: String): List<ChatMessage> {
        return withContext(Dispatchers.IO) {
            safeRun(TAG, appContext, defaultValue = emptyList()) {
                LogUtils.d(appContext, TAG,
                    "🔍 Getting system messages of type '$metadataType' for conversation $conversationId")

                val entities = databaseManager.database.chatMessageDao()
                    .getSystemMessagesByType(conversationId, metadataType)

                val messages = entities.mapNotNull { entity ->
                    safeRun(TAG, appContext, defaultValue = null) {
                        entity.toDomain(appContext)
                    }
                }

                LogUtils.d(appContext, TAG, "✅ Found ${messages.size} system messages")
                messages
            }
        }
    }

    // ==================== CLEANUP ====================
    fun cleanup() {
        actorScope.cancel("DatabaseActor cleanup")
        requestChannel.close()
        isRunning.set(false)
        LogUtils.d(null, TAG, "🧹 DatabaseActor cleanup completed")
    }


    // ==================== HELPER FUNCTIONS ====================
    private fun formatPhoneNumberForDisplay(phoneNumber: String): String {
        return when {
            phoneNumber.startsWith("+39") && phoneNumber.length == 13 ->
                "+39 ${phoneNumber.substring(3, 6)} ${phoneNumber.substring(6, 9)} ${phoneNumber.substring(9)}"
            phoneNumber.length == 10 ->
                "${phoneNumber.substring(0, 3)} ${phoneNumber.substring(3, 6)} ${phoneNumber.substring(6)}"
            else -> phoneNumber
        }
    }
}
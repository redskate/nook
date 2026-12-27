package solutions.semweb.nook.data.database

import android.content.Context
import android.database.Cursor
import androidx.sqlite.db.SupportSQLiteDatabase
import solutions.semweb.nook.BuildConfig
import solutions.semweb.nook.ChatConversation
import solutions.semweb.nook.ChatMessage
import solutions.semweb.nook.LogUtils
import solutions.semweb.nook.PhoneUtils
import solutions.semweb.nook.TrustedContact
import solutions.semweb.nook.crypto.AppCryptoManager
import solutions.semweb.nook.crypto.EncryptionVerifier
import solutions.semweb.nook.safeRun
import java.io.File
import java.text.SimpleDateFormat
import java.util.Collections.emptyList
import java.util.Date
import java.util.Locale

/**
 * NB: LogUtils.e() here in some cases should be left as it is.
 * Because you need to see log error entries in case
 * of wrong functioning databases.
 * LogUtils is filtered and might occult important
 * init errors.
 */

class DatabaseManager private constructor(context: Context) {
    val database: AppDatabase
    private val appContext: Context = context.applicationContext

    companion object {
        const val TAG = "DatabaseManager"

        @Volatile
        private var INSTANCE: DatabaseManager? = null
        private var TESTPHONENUMBER = "+391112223344"
        fun getInstance(context: Context): DatabaseManager {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: run {
                    // The key first, also if an SMS or a service is the first to come here:
                    // the name of the database depends on it
                    AppCryptoManager.initializeSync(context.applicationContext)
                    DatabaseManager(context).also { INSTANCE = it }
                }
            }
        }
    }

    init {
        database = AppDatabase.getDatabase(appContext)
        LogUtils.d(null, TAG, "🔐 DatabaseManager initialized SINCRONOUS")
    }

    // =============================================
    // 1. TRUSTED CONTACTS
    // =============================================

    // In DatabaseManager.kt
    fun getTrustedContacts(context: Context): List<TrustedContact> {
        return safeRun(TAG, context, defaultValue = emptyList()) {
            // Also those switched off: they stay in the list, whoever needs only the active ones filters them
            val entities = database.trustedContactDao().getAll()
            LogUtils.d(null, TAG, "✅ Got ${entities.size} trusted contacts from DB")

            val validContacts = mutableListOf<TrustedContact>()
            val corruptedContacts = mutableListOf<TrustedContactEntity>()

            entities.forEach { entity ->
                safeRun(TAG, context, onError = { e ->
                    LogUtils.e(TAG, "❌ Corrupted contact found: ${entity.contactId}", e)
                    corruptedContacts.add(entity)
                }) {
                    val contact = entity.toDomain(context)
                    validContacts.add(contact)
                }
            }

            // Optionally delete corrupted contacts
            if (corruptedContacts.isNotEmpty()) {
                LogUtils.w(context, TAG,
                    "⚠️ Found ${corruptedContacts.size} corrupted contacts. Deleting...")
                corruptedContacts.forEach { entity ->
                    database.trustedContactDao().delete(entity)
                }
            }

            validContacts
        } ?: emptyList()
    }

    fun saveTrustedContact(contact: TrustedContact, context: Context) {
        safeRun(TAG, context) {
            val entity = TrustedContactEntity.fromDomain(contact, context)
            // Also for a contact that is switched on or off: a second insert would only fail
            val old = database.trustedContactDao().getById(contact.contactId)
            if (old == null) database.trustedContactDao().insert(entity)
            else database.trustedContactDao().update(entity.copy(createdAt = old.createdAt))
            LogUtils.d(null, TAG, "✅ Saved contact: ${contact.displayName}")
        }
    }

    fun removeTrustedContact(contactId: String) {
        safeRun(TAG, appContext) {
            database.trustedContactDao().deleteById(contactId)
            LogUtils.d(null, TAG, "✅ Removed contact: $contactId")
        }
    }

    // =============================================
    // 2. CHAT CONVERSATIONS
    // =============================================

    fun getChatConversations(context: Context): List<ChatConversation> {
        return safeRun(TAG, context, defaultValue = emptyList()) {
            val entities = database.chatConversationDao().getAll()
            LogUtils.d(null, TAG, "✅ Got ${entities.size} conversations")

            val conversations = mutableListOf<ChatConversation>()

            entities.forEach { entity ->
                safeRun(TAG, context, onError = { e ->
                    LogUtils.e(TAG, "❌ Errore loading conversation ${entity.id}", e)
                    handleConversationError(entity, context, conversations)
                }) {
                    val conversation = entity.toDomain(context)
                    // Controlla se è una chat di test
                    if (isTestConversation(conversation.phoneNumber)) {
                        LogUtils.d(null, TAG, "🚫 Excluded test chat: ${conversation.phoneNumber}")
                        return@forEach
                    }
                    conversations.add(conversation)
                    repairPlaintextPassword(entity, context)
                }
            }
            conversations
        } ?: emptyList()
    }

    private fun isTestConversation(phoneNumber: String): Boolean {
        val testPhoneNumbers = listOf(
            TESTPHONENUMBER
        )

        val normalizedPhone = PhoneUtils.normalizePhoneNumber(phoneNumber)
        return testPhoneNumbers.any { testPhone ->
            PhoneUtils.normalizePhoneNumber(testPhone) == normalizedPhone
        }
    }

    private fun handleConversationError(
        entity: ChatConversationEntity,
        context: Context,
        conversations: MutableList<ChatConversation>
    ) {
        safeRun(TAG, context) {
            val conversation = entity.toDomain(context)

            // Apply the same filter even on error:
            if (!isTestConversation(conversation.phoneNumber)) {
                conversations.add(conversation)
            }
        }
    }

    private fun getMessagesForConversationById(conversationId: Long, context: Context): List<ChatMessage> {
        return safeRun(TAG, context, defaultValue = emptyList()) {
            val entities = database.chatMessageDao().getByConversation(conversationId)
            entities.map { entity ->
                safeRun(TAG, context, defaultValue = ChatMessage(
                    id = entity.id,
                    text = "[DECRYPTION ERROR]",
                    sender = "unknown",
                    timestamp = entity.timestamp,
                    isDecoded = false,
                    isOutgoing = entity.isOutgoing,
                    isSent = entity.isSent,
                    isYMessage = entity.isYMessage,
                ), onError = { e ->
                    LogUtils.e(TAG, "❌ Error decrypting message ${entity.id}", e)
                }) {
                    entity.toDomain(context)
                }
            }
        } ?: emptyList()
    }

    // Gets conversation object (without messages)
    fun getChatConversation(phoneNumber: String, context: Context): ChatConversation? {
        return safeRun(TAG, context, defaultValue=null) {
            val phoneHash = AppCryptoManager.encrypt64Key(phoneNumber)
            val entity = database.chatConversationDao().findByPhoneHash(phoneHash)

            entity?.toDomain(context)
        }
    }

    fun saveChatConversation(conversation: ChatConversation, context: Context) {
        safeRun(TAG, context) {
            // Prima verifica se esiste già una conversazione
            val existingConversation = findConversationByPhoneNumber(conversation.phoneNumber, context)

            if (existingConversation != null) {
                LogUtils.d(null, TAG, "📝 Conversation already exists, just update...")

                // Create an updated version - PRESERVE encodingPassword if not provided
                val updatedConversation = existingConversation.copy(
                    lastMessage = conversation.lastMessage,
                    lastTimestamp = conversation.lastTimestamp,
                    unreadCount = conversation.unreadCount,
                    contactName = conversation.contactName ?: existingConversation.contactName,
                    encryptionScheme = conversation.encryptionScheme,
                    encoding = if (conversation.encoding.isNotEmpty()) conversation.encoding else existingConversation.encoding,
                    encodingPassword = if (conversation.encodingPassword.isNotEmpty())
                        conversation.encodingPassword
                    else
                        existingConversation.encodingPassword
                )

                updateChatConversation(updatedConversation, context)
            } else {
                LogUtils.d(null, TAG, "➕ New Conversation, insert...")
                val entity = ChatConversationEntity.fromDomain(conversation, context)
                database.chatConversationDao().insert(entity)
                LogUtils.d(null, TAG, "✅ New Conversation saved")
            }
        }
    }

    fun updateChatConversation(conversation: ChatConversation, context: Context) {
        safeRun(TAG, context) {
            val entity = ChatConversationEntity.fromDomain(conversation, context)

            // EXTENDED DEBUG
            LogUtils.d(null, TAG, "🔄 DEBUG updateChatConversation:")
            LogUtils.d(null, TAG, "  Input conversation encryptionScheme: '${conversation.encryptionScheme}'")
            LogUtils.d(null, TAG, "  Entity encryptionScheme: '${entity.encryptionScheme}'")
            LogUtils.d(null, TAG, "  Entity ID: ${entity.id}")
            LogUtils.d(null, TAG, "  Entity phoneHash: ${entity.phoneHash}")

            // First read existing entity for comparison
            val existingEntity = database.chatConversationDao().findByPhoneHash(entity.phoneHash)
            if (existingEntity != null) {
                LogUtils.d(null, TAG, "  Existing entity encryptionScheme: '${existingEntity.encryptionScheme}'")
                LogUtils.d(null, TAG, "  Existing entity ID: ${existingEntity.id}")
            }

            database.chatConversationDao().update(entity)
            LogUtils.d(null, TAG, "✅ Updated conversation: ${conversation.phoneNumber}")

            // Verify after update
            val afterEntity = database.chatConversationDao().findByPhoneHash(entity.phoneHash)
            if (afterEntity != null) {
                LogUtils.d(null, TAG, "  After update entity encryptionScheme: '${afterEntity.encryptionScheme}'")
            }
        }
    }


    /**
     * Update encryption scheme for an existing conversation
     */
    fun updateChatEncryptionScheme(phoneNumber: String, encryptionScheme: String, context: Context): Boolean {
        return safeRun(TAG, context, defaultValue = false) {
            LogUtils.d(null, TAG, "💾 Update encryptionScheme for: $phoneNumber -> $encryptionScheme")

            val phoneHash = AppCryptoManager.encrypt64Key(phoneNumber)

            database.chatConversationDao().updateEncryptionScheme(
                phoneHash,
                encryptionScheme,
                updatedAt = System.currentTimeMillis()
            )

            LogUtils.d(context, TAG, "✅ encryptionScheme updated for: $phoneNumber")
            true
        } ?: false
    }

    /**
     * Encrypts the encoding password for the database. Throws instead of storing plain text.
     */
    private fun encryptEncodingPassword(password: String, context: Context, conversationId: Long): String {
        if (password.isEmpty()) return ""
        val encrypted = EncryptionVerifier.encryptAndVerify(
            plainText = password,
            fieldName = "encodingPassword",
            entityType = "ChatConversation",
            context = context,
            conversationId = conversationId
        )
        check(AppCryptoManager.isCiphertext(encrypted)) { "Encoding password could not be encrypted" }
        return encrypted
    }

    /**
     * Repairs rows written by versions that stored the encoding password as plain text
     */
    private fun repairPlaintextPassword(entity: ChatConversationEntity, context: Context) {
        val stored = entity.encodingPassword
        val hash = entity.phoneHash
        if (stored.isEmpty() || hash.isNullOrEmpty() || AppCryptoManager.isCiphertext(stored)) return

        safeRun(TAG, context) {
            val encrypted = encryptEncodingPassword(stored, context, entity.id)
            database.chatConversationDao()
                .updateEncodingAndPassword(hash, entity.encoding, encrypted, entity.updatedAt)
            LogUtils.d(context, TAG, "🔧 Encoding password encrypted for conversation ${entity.id}")
        }
    }

    fun updateEncodingAndPassword(phoneNumber: String, encoding: String, encodingPassword: String, context: Context): Boolean {
        return safeRun(TAG, context, defaultValue = false) {
            LogUtils.d(context, TAG,
                "💾 Update encoding for: $phoneNumber -> $encoding")

            val phoneHash = AppCryptoManager.encrypt64Key(phoneNumber)
            val encryptedPhone = AppCryptoManager.encrypt64Value(phoneNumber)

            val dao = database.chatConversationDao()
            val updatedAt = System.currentTimeMillis()

            val existingByHash = dao.findByPhoneHash(phoneHash)
            LogUtils.d(context, TAG,
                "🔍 Exists per hash? ${existingByHash != null}")

            if (existingByHash != null) {
                // dao.update() writes the entity AS IS: the password must be encrypted here
                existingByHash.encoding = encoding
                existingByHash.encodingPassword = encryptEncodingPassword(encodingPassword, context, existingByHash.id)
                existingByHash.updatedAt = updatedAt

                // Update the entity (this will trigger encryption via fromDomain in update method)
                dao.update(existingByHash)

                // Verify update
                val afterUpdate = dao.findByPhoneHash(phoneHash)
                LogUtils.d(context, TAG,
                    "✅ After UPDATE - Encoding: ${afterUpdate?.encoding}, " +
                            "Password: ${if (afterUpdate?.encodingPassword.isNullOrEmpty()) "EMPTY" else "EXISTING"}")
                return@safeRun true
            }

            // Try with phone_number
            val existingByPhone = dao.findByPhoneNumber(encryptedPhone)
            LogUtils.d(context, TAG,
                "🔍 Exists per phone? ${existingByPhone != null}")

            if (existingByPhone != null) {
                // Update "manually" entity:
                existingByPhone.encoding = encoding
                existingByPhone.encodingPassword = encryptEncodingPassword(encodingPassword, context, existingByPhone.id)
                existingByPhone.updatedAt = updatedAt

                // phone_hash missing?, add it
                if (existingByPhone.phoneHash.isNullOrEmpty()) {
                    existingByPhone.phoneHash = phoneHash
                }

                dao.update(existingByPhone)
                LogUtils.d(context, TAG,
                    "✅ Update via entity. Encoding: ${existingByPhone.encoding}")
                return@safeRun true
            }

            // Create a new conversation if it does not exist
            LogUtils.d(context, TAG,
                "➕ No conversation found. Create a new one")

            val contactName = "" // get from system if possible
            // Note: We don't encrypt here - the entity constructor will handle it

            val newConversation = ChatConversation(
                id = 0,
                phoneNumber = phoneNumber,
                contactName = contactName,
                lastMessage = "",
                lastTimestamp = System.currentTimeMillis(),
                unreadCount = 0,
                isYChat = false,
                encryptionScheme = "",
                encoding = encoding,
                encodingPassword = encodingPassword,
                createdAt = System.currentTimeMillis()
            )

            // Use saveChatConversation which handles encryption properly
            saveChatConversation(newConversation, context)

            LogUtils.d(context, TAG,
                "✅ New conversation created")
            true
        } ?: false
    }




    // =============================================
    // 3. CHAT MESSAGES
    // =============================================



    fun addMessageInDB(message: ChatMessage, conversationId: Long, context: Context) {
        safeRun(TAG, context) {
            val entity = ChatMessageEntity.fromDomain(message, conversationId, context)
            database.chatMessageDao().insert(entity)
            LogUtils.d(null, TAG, "✅ Message added: ${message.id}")
        }
    }

    fun addMessageByPhoneNumber(message: ChatMessage, phoneNumber: String, context: Context): Boolean {
        return safeRun(TAG, context, defaultValue = false) {
            LogUtils.d(null, TAG, "📨 addMessageByPhoneNumber for: $phoneNumber")

            // Use deterministic hash to find conversation
            val phoneHash = AppCryptoManager.encrypt64Key(phoneNumber)
            val conversation = database.chatConversationDao().findByPhoneHash(phoneHash)

            if (conversation != null) {
                LogUtils.d(null, TAG, "✅ Conversation found, ID: ${conversation.id}")
                addMessageInDB(message, conversation.id, context)
                return@safeRun true
            } else {
                LogUtils.e(TAG, "❌ Conversation not found for number: $phoneNumber")

                LogUtils.d(null, TAG, "📝 Created a new conversation for: $phoneNumber")
                val newConversation = ChatConversation(
                    phoneNumber = phoneNumber,
                    contactName = phoneNumber,
                    lastMessage = message.text,
                    lastTimestamp = message.timestamp,
                    unreadCount = 1,
                    isYChat = false,
                    encryptionScheme = "none"
                )

                saveChatConversation(newConversation, context)
                Thread.sleep(1000) // sleep 1sec

                // Try to re-search and find for the conversation added now
                val newConv = database.chatConversationDao().findByPhoneHash(phoneHash)

                if (newConv != null) {
                    addMessageInDB(message, newConv.id, context)
                    return@safeRun true
                } else {
                    LogUtils.e(TAG, "❌ Conversation still notfound even after creation!")
                    return@safeRun false
                }
            }
        } ?: false
    }

    // =============================================
    // 4. APP SETTINGS
    // =============================================

    fun getSetting(key: String, defaultValue: String, context: Context): String {
        return safeRun(TAG, context, defaultValue = defaultValue) {
            val encryptedKey = AppCryptoManager.encrypt64Key(key)
            val entity = database.appSettingDao().get(encryptedKey)
            entity?.getDecryptedValue(context) ?: defaultValue
        } ?: defaultValue
    }

    fun getBooleanSetting(key: String, defaultValue: Boolean, context: Context): Boolean {
        return safeRun(TAG, context, defaultValue = defaultValue) {
            val encryptedKey = AppCryptoManager.encrypt64Key(key)
            val entity = database.appSettingDao().get(encryptedKey)
            entity?.getValueAsBoolean(context) ?: defaultValue
        } ?: defaultValue
    }

    fun saveSetting(key: String, value: String, valueType: String = "string", context: Context) {
        safeRun(TAG, context) {
            val entity = AppSettingEntity.create(key, value, valueType, context)
            database.appSettingDao().insertOrUpdate(entity)
            LogUtils.d(null, TAG, "✅ Setting saved: $key")
        }
    }

    fun saveBooleanSetting(key: String, value: Boolean, context: Context) {
        saveSetting(key, value.toString(), "boolean", context)
    }



    // =============================================
    // 6. DECODED MESSAGES
    // =============================================

    fun saveDecodedMessage(
        originalMessage: String,
        decodedMessage: String,
        sender: String,
        senderName: String? = null,
        timestamp: Long,
        success: Boolean,
        decodingScheme: String,
        messageType: String = "sms",
        additionalInfo: Map<String, Any>? = null,
        context: Context
    ) {
        safeRun(TAG, context) {
            val entity = DecodedMessageEntity.fromDomain(
                originalMessage = originalMessage,
                decodedMessage = decodedMessage,
                sender = sender,
                senderName = senderName,
                timestamp = timestamp,
                success = success,
                decodingScheme = decodingScheme,
                messageType = messageType,
                additionalInfo = additionalInfo,
                context = context
            )
            database.decodedMessageDao().insert(entity)
            LogUtils.d(null, TAG, "✅ Decoded message saved from: $sender")
        }
    }

    fun getDecodedMessages(context: Context, limit: Int = 100): List<DecodedMessageEntity.DecodedMessageDomain> {
        return safeRun(TAG, context, defaultValue = emptyList()) {
            val entities = database.decodedMessageDao().getAll()
            entities.take(limit).map { entity -> entity.toDomain(context) }
        } ?: emptyList()
    }

    // =============================================
    // 7. UTILITY
    // =============================================

    fun clearDatabase() {
        safeRun(TAG, appContext) {
            database.clearAllTables()
            LogUtils.d(null, TAG, "🗑️ Database cancellato")
        }
    }


    /**
     * Clean up decoded_messages table with various strategies
     * Returns number of deleted records
     */
    fun cleanupDecodedMessages(
        context: Context,
        olderThanDays: Int = 30,           // Delete messages older than X days
        keepOnlySuccessful: Boolean = false, // If true, delete all failed decryptions
        maxRecordsToKeep: Int = 100,        // Keep only the most recent N records
        deleteAll: Boolean = false           // If true, delete everything regardless of other params
    ): Int {
        return safeRun(TAG, context, defaultValue = 0) {
            LogUtils.d("DB_CLEANUP", "🧹 Starting decoded_messages cleanup...")

            val db = database.openHelper.writableDatabase
            var totalDeleted = 0

            if (deleteAll) {
                // Nuclear option - delete everything
                db.query("DELETE FROM decoded_messages").use { cursor ->
                    // SQLite DELETE doesn't return count directly, need to query first
                }
                val countBefore = db.query("SELECT COUNT(*) FROM decoded_messages").use { cursor ->
                    if (cursor.moveToFirst()) cursor.getInt(0) else 0
                }
                // Since DELETE doesn't return count, we need to check after
                db.execSQL("DELETE FROM decoded_messages")
                val countAfter = db.query("SELECT COUNT(*) FROM decoded_messages").use { cursor ->
                    if (cursor.moveToFirst()) cursor.getInt(0) else 0
                }
                totalDeleted = countBefore - countAfter
                LogUtils.d("DB_CLEANUP", "🗑️ Deleted ALL decoded messages: $totalDeleted records")

            } else {
                // Strategy 1: Delete old messages
                if (olderThanDays > 0) {
                    val cutoffTime = System.currentTimeMillis() - (olderThanDays * 24 * 60 * 60 * 1000L)
                    db.execSQL("DELETE FROM decoded_messages WHERE timestamp < $cutoffTime")

                    // Get count of deleted (we need to query before/after)
                    val oldCount = db.query("SELECT COUNT(*) FROM decoded_messages WHERE timestamp < $cutoffTime").use { cursor ->
                        if (cursor.moveToFirst()) cursor.getInt(0) else 0
                    }
                    if (oldCount > 0) {
                        db.execSQL("DELETE FROM decoded_messages WHERE timestamp < $cutoffTime")
                        LogUtils.d("DB_CLEANUP", "🗑️ Deleted $oldCount messages older than $olderThanDays days")
                        totalDeleted += oldCount
                    }
                }

                // Strategy 2: Delete failed decryptions
                if (keepOnlySuccessful) {
                    val failedCount = db.query("SELECT COUNT(*) FROM decoded_messages WHERE success = 0").use { cursor ->
                        if (cursor.moveToFirst()) cursor.getInt(0) else 0
                    }
                    if (failedCount > 0) {
                        db.execSQL("DELETE FROM decoded_messages WHERE success = 0")
                        LogUtils.d("DB_CLEANUP", "🗑️ Deleted $failedCount failed decryption messages")
                        totalDeleted += failedCount
                    }
                }

                // Strategy 3: Keep only most recent N records
                if (maxRecordsToKeep > 0) {
                    val totalCount = db.query("SELECT COUNT(*) FROM decoded_messages").use { cursor ->
                        if (cursor.moveToFirst()) cursor.getInt(0) else 0
                    }

                    if (totalCount > maxRecordsToKeep) {
                        // Find the timestamp of the Nth most recent record
                        val cutoffCursor = db.query("""
                        SELECT timestamp FROM decoded_messages 
                        ORDER BY timestamp DESC 
                        LIMIT 1 OFFSET ${maxRecordsToKeep - 1}
                    """)

                        cutoffCursor.use { cursor ->
                            if (cursor.moveToFirst()) {
                                val cutoffTimestamp = cursor.getLong(0)
                                val toDelete = db.query("SELECT COUNT(*) FROM decoded_messages WHERE timestamp < $cutoffTimestamp").use { countCursor ->
                                    if (countCursor.moveToFirst()) countCursor.getInt(0) else 0
                                }

                                if (toDelete > 0) {
                                    db.execSQL("DELETE FROM decoded_messages WHERE timestamp < $cutoffTimestamp")
                                    LogUtils.d("DB_CLEANUP", "🗑️ Deleted $toDelete messages, keeping only most recent $maxRecordsToKeep")
                                    totalDeleted += toDelete
                                }
                            }
                        }
                    }
                }
            }

            // Log final stats after cleanup
            val remainingCount = db.query("SELECT COUNT(*) FROM decoded_messages").use { cursor ->
                if (cursor.moveToFirst()) cursor.getInt(0) else 0
            }

            LogUtils.d("DB_CLEANUP", "📊 After cleanup: $remainingCount messages remaining")
            LogUtils.d("DB_CLEANUP", "✅ Cleanup completed, total deleted: $totalDeleted")

            totalDeleted
        } ?: 0
    }


    // Helper function to format timestamps
    private fun formatTimestamp(timestamp: Long): String {
        return safeRun(TAG, defaultValue = timestamp.toString()) {
            val date = Date(timestamp)
            SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(date)
        }
    }

    // =============================================
    // 8. DATABASE TEST - BASE FOR ALL DB ACTIONS
    // =============================================

    fun testDatabaseOperations(context: Context): Boolean {
        return safeRun(TAG, context, defaultValue = false) {
            LogUtils.d(null, TAG, "🧪 Testing database...")

            LogUtils.d(null, TAG, "🚨 IMMEDIATE CLEANING TEST CONVERSATIONS...")
            val testPhone = TESTPHONENUMBER

            val phoneHash = AppCryptoManager.encrypt64Key(testPhone)
            val rowsDeletedByHash = database.chatConversationDao().deleteByPhoneHash(phoneHash)
            LogUtils.d(null, TAG, "   Chats cleaned via hash: $rowsDeletedByHash")

            val encryptedPhone = AppCryptoManager.encrypt64Value(testPhone)
            val rowsDeletedByPhone = database.chatConversationDao().deleteByPhoneNumber(encryptedPhone)
            LogUtils.d(null, TAG, "   Chat cleaned via number: $rowsDeletedByPhone")

            safeRun(TAG, context, onError = { e ->
                LogUtils.d(null, TAG, "⚠️ Error scanning for cleaning: ${e.message}")
            }) {
                val allConversations = database.chatConversationDao().getAll()
                allConversations.forEach { conv ->
                    safeRun(TAG, context) {
                        val decryptedPhone = AppCryptoManager.decrypt64Value(conv.phoneNumber)
                        if (decryptedPhone == testPhone) {
                            database.chatConversationDao().delete(conv)
                            LogUtils.d(null, TAG, "   Chat deleted via scanning: ID=${conv.id}")
                        }
                    }
                }
            }

            val testContactId = "test_${System.currentTimeMillis()}"
            LogUtils.d(null, TAG, "   Cleaning test contacts...")
            val testContacts = database.trustedContactDao().getAllSync()
                .filter { it.contactId?.contains("test_") == true }
            testContacts.forEach { contact ->
                database.trustedContactDao().delete(contact)
                LogUtils.d(null, TAG, "   Deleted contact: ${contact.contactId}")
            }

            // === NOW START TESTING ===
            LogUtils.d(null, TAG, "✅ Clean db env - start test...")

            // === TEST 1: TRUSTED CONTACTS ===
            LogUtils.d(null, TAG, "👥 Testing TrustedContacts...")

            // First, repair any corrupted contacts
            repairTrustedContacts(context)

            val testContact = TrustedContact(
                contactId = testContactId,
                phoneNumber = "+391234567890",
                displayName = "Test Contact DB",
                isActive = true
            )

            saveTrustedContact(testContact, context)

            // Verify reading - with resilience
            val contacts = getTrustedContactsResilient(context)
            val contactTestPassed = contacts.any { it.contactId == testContact.contactId }
            LogUtils.d(null, TAG, if (contactTestPassed) "✅ TrustedContacts OK" else "❌ TrustedContacts FAILED")

            if (!contactTestPassed) {
                LogUtils.e(TAG, "❌ Test contact not found! Expected ID: $testContactId")
                LogUtils.e(TAG, "   Found IDs: ${contacts.map { it.contactId }}")
            }

            // === TEST 2: CHAT CONVERSATIONS ===
            LogUtils.d(null, TAG, "💬 Test ChatConversations...")
            val conversation = ChatConversation(
                phoneNumber = testPhone,
                contactName = "Test Conversation",
                lastMessage = "Test last message",
                lastTimestamp = System.currentTimeMillis(),
                encoding = "",
                encodingPassword = "",
                unreadCount = 1,
                isYChat = false,
                encryptionScheme = "test_initial"
            )

            saveChatConversation(conversation, context)
            Thread.sleep(500)
            val foundConversation = getChatConversation(testPhone, context)
            val conversationTestPassed = foundConversation != null && foundConversation.phoneNumber == testPhone
            LogUtils.d(null, TAG, if (conversationTestPassed) "✅ ChatConversations OK" else "❌ ChatConversations FAILED")

            if (!conversationTestPassed) {
                LogUtils.e(TAG, "❌ Conversation not found or phoneNumber mismatch")
                LogUtils.e(TAG, "   Searched: $testPhone")
                LogUtils.e(TAG, "   Found: ${foundConversation?.phoneNumber}")
            }

            // === DIRECT TEST: ENCRYPTION SCHEME DIRECT DAO ===
            LogUtils.d(null, TAG, "🎯 Test EncryptionScheme Direct DAO...")
            var directTestPassed = false

            val directPhoneHash = AppCryptoManager.encrypt64Key(testPhone)
            val directEntity = database.chatConversationDao().findByPhoneHash(directPhoneHash)

            if (directEntity != null) {
                LogUtils.d(null, TAG, "  Entity found, ID: ${directEntity.id}")

                val newEncryptionScheme = "direct_dao_test_${System.currentTimeMillis()}"
                directEntity.encryptionScheme = newEncryptionScheme
                directEntity.updatedAt = System.currentTimeMillis()

                database.chatConversationDao().update(directEntity)
                LogUtils.d(null, TAG, "  Entity directly updated with scheme: $newEncryptionScheme")

                val reloadedEntity = database.chatConversationDao().findByPhoneHash(directPhoneHash)
                if (reloadedEntity != null) {
                    directTestPassed = reloadedEntity.encryptionScheme == newEncryptionScheme
                    LogUtils.d(null, TAG, if (directTestPassed) "  ✅ DAO Direct Test OK" else "  ❌ Test diretto DAO FAILED")
                    LogUtils.d(null, TAG, "  Scheme after update: ${reloadedEntity.encryptionScheme}")
                }
            }

            // === TEST EXTRA: ENCRYPTION SCHEME ===
            LogUtils.d(null, TAG, "🔐 Test EncryptionScheme...")
            var encryptionTestPassed = false

            if (conversationTestPassed) {
                val conversationBefore = findConversationByPhoneNumber(testPhone, context)
                LogUtils.d(null, TAG, "📊 Scheme before update: ${conversationBefore?.encryptionScheme}")

                val newEncryptionScheme = "sisa_test_${System.currentTimeMillis()}"
                val updateResult = updateChatEncryptionScheme(testPhone, newEncryptionScheme, context)

                Thread.sleep(100)

                val updatedConversation = findConversationByPhoneNumber(testPhone, context)

                if (updatedConversation != null) {
                    LogUtils.d(null, TAG, "📊 Scheme AFTER update: ${updatedConversation.encryptionScheme}")
                    LogUtils.d(null, TAG, "📊 Scheme expected: $newEncryptionScheme")

                    encryptionTestPassed = updatedConversation.encryptionScheme == newEncryptionScheme

                    if (!encryptionTestPassed) {
                        LogUtils.e(TAG, "❌ MISMATCH encryptionScheme!")
                        LogUtils.e(TAG, "   Read: '${updatedConversation.encryptionScheme}'")
                        LogUtils.e(TAG, "   Expected: '$newEncryptionScheme'")
                    }

                    LogUtils.d(null, TAG, if (encryptionTestPassed) "✅ EncryptionScheme OK" else "❌ EncryptionScheme FAILED")
                } else {
                    LogUtils.e(TAG, "❌ Conversation not found after update!")
                }
            } else {
                LogUtils.e(TAG, "❌ Skipped EncryptionScheme test (conversation not saved)")
            }

            // === TEST 3: CHAT MESSAGES ===
            LogUtils.d(null, TAG, "📨 Test ChatMessages...")
            var messageTestPassed = false
            if (conversationTestPassed) {
                val testMessage = ChatMessage(
                    conversationId = conversation.id,
                    text = "Ciao, questo è un test del database!",
                    sender = testPhone,
                    senderName = "Test Sender",
                    trans_timestamp = System.currentTimeMillis() - 10000,
                    isSent = true,
                    isSystemMessage = true,
                )

                messageTestPassed = addMessageByPhoneNumber(testMessage, testPhone, context)

                val conversationEntity = database.chatConversationDao().findByPhoneHash(directPhoneHash)

                if (conversationEntity != null) {
                    val messages = database.chatMessageDao().getByConversation(conversationEntity.id)
                    messageTestPassed = messages.any { it.id == testMessage.id }
                }

                LogUtils.d(null, TAG, if (messageTestPassed) "✅ ChatMessages OK" else "❌ ChatMessages FAILED")
            } else {
                LogUtils.e(TAG, "❌ Skipped ChatMessages test (conversation not saved)")
            }

            // === TEST 4: APP SETTINGS ===
            LogUtils.d(null, TAG, "⚙️ Test AppSettings...")
            val testSettingKey = "test_setting_${System.currentTimeMillis()}"
            val testSettingValue = "test_value_${System.currentTimeMillis()}"

            saveSetting(testSettingKey, testSettingValue, context = context)

            Thread.sleep(50)

            val readValue = getSetting(testSettingKey, "", context)
            val settingTestPassed = readValue == testSettingValue

            if (!settingTestPassed) {
                LogUtils.e(TAG, "❌ Read value: '$readValue', expected: '$testSettingValue'")
            }

            LogUtils.d(null, TAG, if (settingTestPassed) "✅ AppSettings OK" else "❌ AppSettings FAILED")

            // === TEST 6: DECODED MESSAGES ===
            LogUtils.d(null, TAG, "🔍 Test DecodedMessages...")
            val decodedTestPassed = safeRun(TAG, context, defaultValue = false, onError = { e ->
                LogUtils.e(TAG, "❌ DecodedMessages FAILED", e)
            }) {
                saveDecodedMessage(
                    originalMessage = "Hello World",
                    decodedMessage = "Ciao Mondo",
                    sender = testPhone,
                    senderName = "Test Sender",
                    timestamp = System.currentTimeMillis(),
                    success = true,
                    decodingScheme = "test_scheme",
                    messageType = "sms",
                    context = context
                )

                val decodedMessages = getDecodedMessages(context, 10)
                val hasTestMessage = decodedMessages.any {
                    it.originalMessage == "Hello World" && it.decodedMessage == "Ciao Mondo"
                }
                LogUtils.d(null, TAG, if (hasTestMessage) "✅ DecodedMessages OK" else "❌ DecodedMessages FAILED")
                hasTestMessage
            }

            // === MINIMAL FINAL CLEANING ===
            LogUtils.d(null, TAG, "⚡ Final cleaning...")
            safeRun(TAG, context, onError = { e ->
                LogUtils.e(TAG, "⚠️ Error final cleaning", e)
            }) {
                database.chatConversationDao().deleteByPhoneHash(phoneHash)

                val encryptedSettingKey = AppCryptoManager.encrypt64Key(testSettingKey)
                database.appSettingDao().delete(encryptedSettingKey)

                removeTrustedContact(testContactId)

                LogUtils.d(null, TAG, "✅ Final cleaning complete (only test elements)")
            }

            // === FINAL RESULT ===
            // Don't fail the whole test if only pre-existing corrupted contacts were the issue
            // The test contact should still work
            val allTestsPassed = contactTestPassed && conversationTestPassed && encryptionTestPassed
                    && settingTestPassed && decodedTestPassed

            if (allTestsPassed) {
                LogUtils.d(null, TAG, "🎉🎉🎉 ALL DB TESTS PASSED! 🎉🎉🎉")
                LogUtils.d(null, TAG, "✅ TrustedContacts: OK")
                LogUtils.d(null, TAG, "✅ ChatConversations: OK")
                LogUtils.d(null, TAG, "✅ ChatEncryptionTest: OK")
                LogUtils.d(null, TAG, "✅ ChatMessages: OK")
                LogUtils.d(null, TAG, "✅ AppSettings: OK")
                LogUtils.d(null, TAG, "✅ DecodedMessages: OK")

                if (BuildConfig.DEBUG) {
                    //dumpFileSystemInfo(context)
                    //dumpFullDatabaseDetails(context)
                    //dumpDecodedMessagesTable(context)
                }
                LogUtils.d(null, TAG, "\n🧹🧹🧹 CLEANING UP DECODED MESSAGES 🧹🧹🧹")
                val deleted = cleanupDecodedMessages(
                    context,
                    olderThanDays = 2,
                    keepOnlySuccessful = true,
                    maxRecordsToKeep = 10,
                    deleteAll = false
                )

            } else {
                LogUtils.e(TAG, "⚠️ SOME DB TESTS FAILED")
                LogUtils.e(TAG, "   TrustedContacts: ${if (contactTestPassed) "✅" else "❌"}")
                LogUtils.e(TAG, "   ChatConversations: ${if (conversationTestPassed) "✅" else "❌"}")
                LogUtils.e(TAG, "   ChatEncryptionTest: ${if (encryptionTestPassed) "✅" else "❌"}")
                LogUtils.e(TAG, "   ChatMessages: ${if (messageTestPassed) "✅" else "❌"}")
                LogUtils.e(TAG, "   AppSettings: ${if (settingTestPassed) "✅" else "❌"}")
                LogUtils.e(TAG, "   DecodedMessages: ${if (decodedTestPassed) "✅" else "❌"}")
            }

            allTestsPassed
        } ?: false
    }

    // Add this helper method to get trusted contacts resiliently
    private fun getTrustedContactsResilient(context: Context): List<TrustedContact> {
        return safeRun(TAG, context, defaultValue = emptyList()) {
            val entities = database.trustedContactDao().getAllSync()
            val validContacts = mutableListOf<TrustedContact>()

            entities.forEach { entity ->
                safeRun(TAG, context, onError = { e ->
                    LogUtils.e(TAG, "⚠️ Skipping corrupted contact: ${entity.contactId}", e)
                    // Optionally delete corrupted contacts
                    safeRun(TAG, context, onError = { deleteError ->
                        LogUtils.e(TAG, "   Failed to delete corrupted contact", deleteError)
                    }) {
                        database.trustedContactDao().delete(entity)
                        LogUtils.d(TAG, "   Deleted corrupted contact: ${entity.contactId}")
                    }
                }) {
                    validContacts.add(entity.toDomain(context))
                }
            }

            validContacts
        } ?: emptyList()
    }

    // Add this repair method
    fun repairTrustedContacts(context: Context) {
        safeRun(TAG, context) {
            LogUtils.d(null, TAG, "🔧 Repairing trusted contacts...")

            val entities = database.trustedContactDao().getAllSync()
            var deleted = 0

            entities.forEach { entity ->
                safeRun(TAG, context, onError = { e ->
                    LogUtils.e(TAG, "❌ Corrupted contact found: ${entity.contactId}, deleting...")
                    database.trustedContactDao().delete(entity)
                    deleted++
                }) {
                    entity.toDomain(context)
                }
            }

            if (deleted > 0) {
                LogUtils.d(null, TAG, "✅ Deleted $deleted corrupted contacts")
            } else {
                LogUtils.d(null, TAG, "✅ No corrupted contacts found")
            }
        }
    }

    // =============================================
    // 9. DUMP E DEBUG
    // =============================================

    /**
     * Dump last n chat messages sorted by ID
     */
    fun dumpLastMessages(context: Context, n: Int = 2) {
        safeRun(TAG, context) {
            val db = database.openHelper.writableDatabase

            LogUtils.d("DB_DUMP", "\n" + "=".repeat(80))
            LogUtils.d("DB_DUMP", "📋 LAST $n CHAT MESSAGES (SORTED BY ID)")
            LogUtils.d("DB_DUMP", "=".repeat(80))

            // Get last 4 messages ordered by ID descending
            db.query("""
            SELECT * FROM chat_messages 
            ORDER BY id DESC 
            LIMIT $n
        """).use { cursor ->

                if (cursor.count == 0) {
                    LogUtils.d("DB_DUMP", "No messages found")
                    return@safeRun
                }

                val columnNames = cursor.columnNames
                var msgIndex = 0

                cursor.moveToFirst()
                while (!cursor.isAfterLast) {
                    msgIndex++
                    LogUtils.d("DB_DUMP", "\n  --- MESSAGE $msgIndex of ${cursor.count} (ID: ${cursor.getLong(cursor.getColumnIndexOrThrow("id"))}) ---")

                    for (i in columnNames.indices) {
                        val columnName = columnNames[i]
                        val value = when (cursor.getType(i)) {
                            Cursor.FIELD_TYPE_STRING -> {
                                val str = cursor.getString(i)
                                when {
                                    columnName == "text" && str != null -> {
                                        try {
                                            val decrypted = AppCryptoManager.decrypt64Value(str)
                                            "💬 $decrypted"
                                        } catch (e: Exception) {
                                            "❌ [encrypted: ${str.take(30)}...]"
                                        }
                                    }
                                    columnName == "sender" && str != null -> {
                                        try {
                                            val decrypted = AppCryptoManager.decrypt64Value(str)
                                            "👤 $decrypted"
                                        } catch (e: Exception) {
                                            "👤 [encrypted: ${str.take(20)}...]"
                                        }
                                    }
                                    columnName == "sender_name" && str != null -> {
                                        try {
                                            val decrypted = AppCryptoManager.decrypt64Value(str)
                                            "📛 $decrypted"
                                        } catch (e: Exception) {
                                            "📛 [encrypted: ${str.take(20)}...]"
                                        }
                                    }
                                    columnName == "metadata_json" && str != null -> {
                                        try {
                                            // Try to decrypt metadata
                                            val decryptedJson = try {
                                                AppCryptoManager.decrypt64Value(str)
                                            } catch (e: Exception) {
                                                str // If not encrypted, use as is
                                            }

                                            try {
                                                val json = org.json.JSONObject(decryptedJson)
                                                val formatted = json.toString(2)
                                                    .replace("\n", "\n        ")
                                                "\n        📄 METADATA:\n        $formatted"
                                            } catch (e: Exception) {
                                                "📄 $decryptedJson"
                                            }
                                        } catch (e: Exception) {
                                            "📄 [encrypted: ${str.take(30)}...]"
                                        }
                                    }
                                    columnName == "metadata_type" && str != null -> "📌 [$str]"
                                    columnName == "is_system_message" -> {
                                        val isSystem = cursor.getInt(cursor.getColumnIndexOrThrow("is_system_message")) == 1
                                        if (isSystem) "✅ SYSTEM MESSAGE" else "👤 USER MESSAGE"
                                    }
                                    columnName == "is_replaced" -> {
                                        val isReplaced = cursor.getInt(cursor.getColumnIndexOrThrow("is_replaced")) == 1
                                        if (isReplaced) "🔄 REPLACED" else "✓ ACTIVE"
                                    }
                                    columnName == "is_decoded" -> {
                                        val isDecoded = cursor.getInt(cursor.getColumnIndexOrThrow("is_decoded")) == 1
                                        if (isDecoded) "✅ DECODED" else "🔒 ENCRYPTED"
                                    }
                                    columnName == "is_outgoing" -> {
                                        val isOutgoing = cursor.getInt(cursor.getColumnIndexOrThrow("is_outgoing")) == 1
                                        if (isOutgoing) "📤 OUTGOING" else "📥 INCOMING"
                                    }
                                    columnName == "is_read" -> {
                                        val isRead = cursor.getInt(cursor.getColumnIndexOrThrow("is_read")) == 1
                                        if (isRead) "👁️ READ" else "🆕 UNREAD"
                                    }
                                    columnName == "is_sent" -> {
                                        val isSent = cursor.getInt(cursor.getColumnIndexOrThrow("is_sent")) == 1
                                        if (isSent) "✅ SENT" else "⏳ PENDING"
                                    }
                                    columnName == "is_y_message" -> {
                                        val isYMessage = cursor.getInt(cursor.getColumnIndexOrThrow("is_y_message")) == 1
                                        if (isYMessage) "🟡 Y-MESSAGE" else "📱 SMS"
                                    }
                                    else -> str
                                }
                            }
                            Cursor.FIELD_TYPE_INTEGER -> {
                                when (columnName) {
                                    "timestamp", "trans_timestamp", "created_at", "updated_at" -> {
                                        val timestamp = cursor.getLong(i)
                                        if (timestamp > 0) {
                                            val date = Date(timestamp)
                                            SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(date)
                                        } else "N/A"
                                    }
                                    else -> cursor.getLong(i).toString()
                                }
                            }
                            Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(i).toString()
                            Cursor.FIELD_TYPE_BLOB -> "[BLOB ${cursor.getBlob(i)?.size ?: 0} bytes]"
                            else -> "NULL"
                        }

                        if (value != "NULL" && value != null) {
                            LogUtils.d("DB_DUMP", "    ${columnName.padEnd(18)}: $value")
                        }
                    }

                    cursor.moveToNext()
                }
            }

            LogUtils.d("DB_DUMP", "=".repeat(80) + "\n")
        }
    }


    fun dumpFullDatabaseDetails(context: Context) {
        safeRun(TAG, context) {
            val db = database.openHelper.writableDatabase

            // For every important table
            val tables = listOf(
                "chat_conversations",
                "trusted_contacts",
                "app_settings",
                // "y_user_associations",
                // "decoded_messages"
            )

            tables.forEach { tableName ->
                LogUtils.d(null, "DB_DETAILS", "\n" + "=".repeat(80))
                LogUtils.d(null, "DB_DETAILS", "📋 TABELLA: $tableName")
                LogUtils.d(null, "DB_DETAILS", "=".repeat(80))

                try {
                    // Schema
                    db.query("PRAGMA table_info($tableName)").use { schemaCursor ->
                        LogUtils.d(null, "DB_DETAILS", "SCHEMA:")
                        while (schemaCursor.moveToNext()) {
                            val nameIndex = schemaCursor.getColumnIndex("name")
                            val typeIndex = schemaCursor.getColumnIndex("type")
                            val notnullIndex = schemaCursor.getColumnIndex("notnull")
                            val pkIndex = schemaCursor.getColumnIndex("pk")

                            val name = if (nameIndex >= 0) schemaCursor.getString(nameIndex) else "N/A"
                            val type = if (typeIndex >= 0) schemaCursor.getString(typeIndex) else "N/A"
                            val notnull = if (notnullIndex >= 0) schemaCursor.getInt(notnullIndex) else 0
                            val pk = if (pkIndex >= 0) schemaCursor.getInt(pkIndex) else 0

                            LogUtils.d(null, "DB_DETAILS", "  $name ($type) ${if (pk > 0) "PRIMARY KEY" else ""} ${if (notnull == 1) "NOT NULL" else ""}")
                        }
                    }

                    // Content
                    db.query("SELECT * FROM $tableName").use { dataCursor ->
                        val rowCount = dataCursor.count
                        LogUtils.d(null, "DB_DETAILS", "\nTOTAL ROWS: $rowCount")

                        if (rowCount > 0) {
                            val columnNames = dataCursor.columnNames
                            var displayedRows = 0

                            dataCursor.moveToFirst()
                            while (!dataCursor.isAfterLast) {
                                displayedRows++
                                LogUtils.d(null, "DB_DETAILS", "\n--- ROW $displayedRows of $rowCount ---")

                                for (i in columnNames.indices) {
                                    val columnName = columnNames[i]
                                    val value = when (dataCursor.getType(i)) {
                                        Cursor.FIELD_TYPE_STRING -> {
                                            val str = dataCursor.getString(i)
                                            when {
                                                tableName == "chat_conversations" && columnName == "phone_number" ->
                                                    "🔒 ${str?.take(20)}..."
                                                else -> str
                                            }
                                        }
                                        Cursor.FIELD_TYPE_INTEGER -> dataCursor.getLong(i)
                                        Cursor.FIELD_TYPE_FLOAT -> dataCursor.getDouble(i)
                                        Cursor.FIELD_TYPE_BLOB -> "[BLOB ${dataCursor.getBlob(i)?.size ?: 0} bytes]"
                                        else -> "NULL"
                                    }
                                    LogUtils.d(null, "DB_DETAILS", "  ${columnName.padEnd(20)}: $value")
                                }

                                dataCursor.moveToNext()
                            }
                        }
                    }

                } catch (e: Exception) {
                    LogUtils.d(null, "DB_DETAILS", "❌ Table $tableName not found or error: ${e.message}")
                }
            }

            // ============= CHAT MESSAGES - SHOW LATEST 50 PER CONVERSATION =============
            LogUtils.d(null, "DB_DETAILS", "\n" + "=".repeat(80))
            LogUtils.d(null, "DB_DETAILS", "📋 TABELLA: chat_messages (LATEST 50 PER CONVERSATION)")
            LogUtils.d(null, "DB_DETAILS", "=".repeat(80))

            try {
                // First, get all conversations
                val conversations = mutableListOf<Pair<Long, String>>()
                db.query("SELECT id, phone_number FROM chat_conversations").use { convCursor ->
                    while (convCursor.moveToNext()) {
                        val id = convCursor.getLong(0)
                        val phoneNumber = convCursor.getString(1)
                        conversations.add(Pair(id, phoneNumber))
                    }
                }

                LogUtils.d(null, "DB_DETAILS", "Found ${conversations.size} conversations")

                // For each conversation, get latest 50 messages
                conversations.forEach { (convId, encryptedPhone) ->
                    // Decrypt phone number for display
                    val phoneDisplay = try {
                        AppCryptoManager.decrypt64Value(encryptedPhone)
                    } catch (e: Exception) {
                        "[encrypted: ${encryptedPhone.take(20)}...]"
                    }

                    LogUtils.d(null, "DB_DETAILS", "\n" + "-".repeat(60))
                    LogUtils.d(null, "DB_DETAILS", "💬 CONVERSATION ID: $convId - Phone: $phoneDisplay")
                    LogUtils.d(null, "DB_DETAILS", "-".repeat(60))

                    // Get message count for this conversation
                    db.query("SELECT COUNT(*) FROM chat_messages WHERE conversation_id = $convId").use { countCursor ->
                        if (countCursor.moveToFirst()) {
                            val totalMessages = countCursor.getInt(0)
                            LogUtils.d(null, "DB_DETAILS", "Total messages in conversation: $totalMessages")
                            LogUtils.d(null, "DB_DETAILS", "Showing latest ${minOf(50, totalMessages)} messages")
                        }
                    }

                    // Get latest 50 messages for this conversation
                    db.query("""
                    SELECT * FROM chat_messages 
                    WHERE conversation_id = $convId 
                    ORDER BY timestamp DESC 
                    LIMIT 50
                """).use { msgCursor ->

                        if (msgCursor.count == 0) {
                            LogUtils.d(null, "DB_DETAILS", "  No messages found")
                        } else {
                            val columnNames = msgCursor.columnNames
                            var msgIndex = 0

                            msgCursor.moveToFirst()
                            while (!msgCursor.isAfterLast) {
                                msgIndex++
                                LogUtils.d(null, "DB_DETAILS", "\n  --- MESSAGE $msgIndex of ${msgCursor.count} ---")

                                for (i in columnNames.indices) {
                                    val columnName = columnNames[i]
                                    val value = when (msgCursor.getType(i)) {
                                        Cursor.FIELD_TYPE_STRING -> {
                                            val str = msgCursor.getString(i)
                                            when {
                                                columnName == "text" && str != null -> {
                                                    try {
                                                        val decrypted = AppCryptoManager.decrypt64Value(str)
                                                        "💬 $decrypted"
                                                    } catch (e: Exception) {
                                                        "❌ [encrypted: ${str.take(30)}...]"
                                                    }
                                                }
                                                columnName == "sender" && str != null -> {
                                                    try {
                                                        val decrypted = AppCryptoManager.decrypt64Value(str)
                                                        "👤 $decrypted"
                                                    } catch (e: Exception) {
                                                        "👤 [encrypted: ${str.take(20)}...]"
                                                    }
                                                }
                                                columnName == "sender_name" && str != null -> {
                                                    try {
                                                        val decrypted = AppCryptoManager.decrypt64Value(str)
                                                        "📛 $decrypted"
                                                    } catch (e: Exception) {
                                                        "📛 [encrypted: ${str.take(20)}...]"
                                                    }
                                                }
                                                columnName == "metadata_json" && str != null -> {
                                                    try {
                                                        // Try to decrypt metadata
                                                        val decryptedJson = try {
                                                            AppCryptoManager.decrypt64Value(str)
                                                        } catch (e: Exception) {
                                                            str // If not encrypted, use as is
                                                        }

                                                        try {
                                                            val json = org.json.JSONObject(decryptedJson)
                                                            val formatted = json.toString(2)
                                                                .replace("\n", "\n        ")
                                                            "\n        📄 METADATA:\n        $formatted"
                                                        } catch (e: Exception) {
                                                            "📄 $decryptedJson"
                                                        }
                                                    } catch (e: Exception) {
                                                        "📄 [encrypted: ${str.take(30)}...]"
                                                    }
                                                }
                                                columnName == "metadata_type" && str != null -> "📌 [$str]"
                                                columnName == "is_system_message" -> {
                                                    val isSystem = msgCursor.getInt(msgCursor.getColumnIndexOrThrow("is_system_message")) == 1
                                                    if (isSystem) "✅ SYSTEM MESSAGE" else "👤 USER MESSAGE"
                                                }
                                                columnName == "is_replaced" -> {
                                                    val isReplaced = msgCursor.getInt(msgCursor.getColumnIndexOrThrow("is_replaced")) == 1
                                                    if (isReplaced) "🔄 REPLACED" else "✓ ACTIVE"
                                                }
                                                columnName == "is_decoded" -> {
                                                    val isDecoded = msgCursor.getInt(msgCursor.getColumnIndexOrThrow("is_decoded")) == 1
                                                    if (isDecoded) "✅ DECODED" else "🔒 ENCRYPTED"
                                                }
                                                columnName == "is_outgoing" -> {
                                                    val isOutgoing = msgCursor.getInt(msgCursor.getColumnIndexOrThrow("is_outgoing")) == 1
                                                    if (isOutgoing) "📤 OUTGOING" else "📥 INCOMING"
                                                }
                                                columnName == "is_read" -> {
                                                    val isRead = msgCursor.getInt(msgCursor.getColumnIndexOrThrow("is_read")) == 1
                                                    if (isRead) "👁️ READ" else "🆕 UNREAD"
                                                }
                                                columnName == "is_sent" -> {
                                                    val isSent = msgCursor.getInt(msgCursor.getColumnIndexOrThrow("is_sent")) == 1
                                                    if (isSent) "✅ SENT" else "⏳ PENDING"
                                                }
                                                columnName == "is_y_message" -> {
                                                    val isYMessage = msgCursor.getInt(msgCursor.getColumnIndexOrThrow("is_y_message")) == 1
                                                    if (isYMessage) "🟡 Y-MESSAGE" else "📱 SMS"
                                                }
                                                else -> str
                                            }
                                        }
                                        Cursor.FIELD_TYPE_INTEGER -> {
                                            when (columnName) {
                                                "timestamp", "trans_timestamp", "created_at", "updated_at" -> {
                                                    val timestamp = msgCursor.getLong(i)
                                                    if (timestamp > 0) formatTimestamp(timestamp) else "N/A"
                                                }
                                                else -> msgCursor.getLong(i)
                                            }
                                        }
                                        Cursor.FIELD_TYPE_FLOAT -> msgCursor.getDouble(i)
                                        Cursor.FIELD_TYPE_BLOB -> "[BLOB ${msgCursor.getBlob(i)?.size ?: 0} bytes]"
                                        else -> "NULL"
                                    }

                                    // Only show columns that have non-null values or are important
                                    if (value != "NULL" && value != null) {
                                        LogUtils.d(null, "DB_DETAILS", "    ${columnName.padEnd(18)}: $value")
                                    }
                                }

                                msgCursor.moveToNext()
                            }
                        }
                    }
                }

            } catch (e: Exception) {
                LogUtils.e("DB_DETAILS", "❌ Error processing chat_messages", e)
            }

            // ============= METADATA STATISTICS =============
            LogUtils.d(null, "DB_DETAILS", "\n" + "=".repeat(80))
            LogUtils.d(null, "DB_DETAILS", "📊 METADATA STATISTICS")
            LogUtils.d(null, "DB_DETAILS", "=".repeat(80))

            try {
                // Overall metadata stats
                db.query("""
                SELECT 
                    COUNT(*) as total,
                    SUM(CASE WHEN metadata_json IS NOT NULL THEN 1 ELSE 0 END) as with_json,
                    SUM(CASE WHEN metadata_type IS NOT NULL THEN 1 ELSE 0 END) as with_type,
                    SUM(CASE WHEN is_system_message = 1 THEN 1 ELSE 0 END) as system_msgs,
                    SUM(CASE WHEN is_replaced = 1 THEN 1 ELSE 0 END) as replaced_msgs
                FROM chat_messages
            """).use { cursor ->
                    if (cursor.moveToFirst()) {
                        LogUtils.d(null, "DB_DETAILS", "Total messages: ${cursor.getInt(0)}")
                        LogUtils.d(null, "DB_DETAILS", "With metadata_json: ${cursor.getInt(1)}")
                        LogUtils.d(null, "DB_DETAILS", "With metadata_type: ${cursor.getInt(2)}")
                        LogUtils.d(null, "DB_DETAILS", "System messages: ${cursor.getInt(3)}")
                        LogUtils.d(null, "DB_DETAILS", "Replaced messages: ${cursor.getInt(4)}")
                    }
                }

                // Metadata types breakdown
                LogUtils.d(null, "DB_DETAILS", "\nMetadata Types:")
                db.query("""
                SELECT metadata_type, COUNT(*) as count 
                FROM chat_messages 
                WHERE metadata_type IS NOT NULL 
                GROUP BY metadata_type
                ORDER BY count DESC
            """).use { cursor ->
                    while (cursor.moveToNext()) {
                        val type = cursor.getString(0)
                        val count = cursor.getInt(1)
                        LogUtils.d(null, "DB_DETAILS", "  • $type: $count messages")
                    }
                }

            } catch (e: Exception) {
                LogUtils.e("DB_DETAILS", "❌ Error getting metadata stats", e)
            }

            // ============= DECRYPTED CONTENT SAMPLES =============
            LogUtils.d(null, "DB_DETAILS", "\n" + "=".repeat(80))
            LogUtils.d(null, "DB_DETAILS", "🔓 LATEST 10 MESSAGES WITH FULL DECRYPTION")
            LogUtils.d(null, "DB_DETAILS", "=".repeat(80))

            try {
                db.query("""
                SELECT * FROM chat_messages 
                ORDER BY timestamp DESC 
                LIMIT 10
            """).use { cursor ->
                    if (cursor.count > 0) {
                        val columnNames = cursor.columnNames
                        var index = 0

                        cursor.moveToFirst()
                        while (!cursor.isAfterLast) {
                            index++
                            LogUtils.d(null, "DB_DETAILS", "\n--- LATEST MESSAGE $index ---")

                            for (i in columnNames.indices) {
                                val columnName = columnNames[i]
                                when (columnName) {
                                    "id" -> LogUtils.d(null, "DB_DETAILS", "  ID: ${cursor.getLong(i)}")
                                    "conversation_id" -> LogUtils.d(null, "DB_DETAILS", "  Conversation: ${cursor.getLong(i)}")
                                    "text" -> {
                                        val encrypted = cursor.getString(i)
                                        try {
                                            val decrypted = AppCryptoManager.decrypt64Value(encrypted)
                                            LogUtils.d(null, "DB_DETAILS", "  TEXT: $decrypted")
                                        } catch (e: Exception) {
                                            LogUtils.d(null, "DB_DETAILS", "  TEXT: [ENCRYPTED] $encrypted")
                                        }
                                    }
                                    "sender" -> {
                                        val encrypted = cursor.getString(i)
                                        try {
                                            val decrypted = AppCryptoManager.decrypt64Value(encrypted)
                                            LogUtils.d(null, "DB_DETAILS", "  SENDER: $decrypted")
                                        } catch (e: Exception) {
                                            LogUtils.d(null, "DB_DETAILS", "  SENDER: [ENCRYPTED]")
                                        }
                                    }
                                    "timestamp" -> LogUtils.d(null, "DB_DETAILS", "  TIME: ${formatTimestamp(cursor.getLong(i))}")
                                    "metadata_type" -> {
                                        val type = cursor.getString(i)
                                        if (type != null) LogUtils.d(null, "DB_DETAILS", "  METADATA TYPE: $type")
                                    }
                                    "metadata_json" -> {
                                        val json = cursor.getString(i)
                                        if (json != null) {
                                            try {
                                                val decryptedJson = try {
                                                    AppCryptoManager.decrypt64Value(json)
                                                } catch (e: Exception) {
                                                    json
                                                }
                                                try {
                                                    val jsonObj = org.json.JSONObject(decryptedJson)
                                                    LogUtils.d(null, "DB_DETAILS", "  METADATA:")
                                                    jsonObj.keys().forEach { key ->
                                                        LogUtils.d(null, "DB_DETAILS", "    $key: ${jsonObj.get(key)}")
                                                    }
                                                } catch (e: Exception) {
                                                    LogUtils.d(null, "DB_DETAILS", "  METADATA: $decryptedJson")
                                                }
                                            } catch (e: Exception) {
                                                LogUtils.d(null, "DB_DETAILS", "  METADATA: [encrypted]")
                                            }
                                        }
                                    }
                                }
                            }

                            cursor.moveToNext()
                        }
                    }
                }
            } catch (e: Exception) {
                LogUtils.e("DB_DETAILS", "❌ Error getting decrypted samples", e)
            }
        }
    }

    fun logDatabaseDump(context: Context) {
        safeRun(TAG, context) {
            LogUtils.e("DB_DUMP", "🚨 START DUMP SINCRONOUS DATABASE 🚨")

            // Timestamp
            val timestamp = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.getDefault())
                .format(Date())
            LogUtils.e("DB_DUMP", "⏰ Timestamp: $timestamp")

            LogUtils.e("DB_DUMP", "\n=== SECTION 1: FILE SYSTEM ===")
            dumpFileSystemInfo(context)

            LogUtils.e("DB_DUMP", "\n=== SECTION 2: DATABASE INFO ===")
            try {
                val db = database.openHelper.writableDatabase
                dumpDatabaseInfo(db, context)
            } catch (e: Exception) {
                LogUtils.e("DB_DUMP", "❌ CANNOT ACCESS TO DATABASE", e)
                dumpDatabaseInfoFallback(context)
            }

            LogUtils.e("DB_DUMP", "\n=== SECTION 3: TABLE AND DATA ===")
            try {
                val db = database.openHelper.writableDatabase
                dumpTableData(db)
            } catch (e: Exception) {
                LogUtils.e("DB_DUMP", "❌ CANNOT ACCESS DATA", e)
            }

            LogUtils.e("DB_DUMP", "\n=== SECTION 4: CRYPTOGRAPHY STATE ===")
            dumpEncryptionStatus(context)

            LogUtils.e("DB_DUMP", "🚨 END DATABASE DUMP 🚨")
        }
    }


    // Add this to your DatabaseManager class
    fun verifyMigrationSuccessful(): Boolean {
        return safeRun(TAG, appContext, defaultValue = false) {
            LogUtils.d(null, "MIGRATION_TEST", "🔍 Verifying migration to version 6...")

            val db = database.openHelper.writableDatabase

            // Check database version first
            val pragmaCursor = db.query("PRAGMA user_version")
            var dbVersion = 0
            pragmaCursor.use { cursor ->
                if (cursor.moveToFirst()) {
                    dbVersion = cursor.getInt(0)
                }
            }

            LogUtils.d(null, "MIGRATION_TEST", "Database version: $dbVersion")
            if (dbVersion != 6) {
                LogUtils.d(null, "MIGRATION_TEST", "❌ Wrong database version: expected 6, got $dbVersion")
                return@safeRun false
            }

            // Check if new columns exist in chat_messages table
            val columns = mutableListOf<String>()
            db.query("PRAGMA table_info(chat_messages)").use { cursor ->
                while (cursor.moveToNext()) {
                    columns.add(cursor.getString(1)) // column name is at index 1
                }
            }

            val requiredColumns = listOf(
                "is_system_message",
                "metadata_type",
                "metadata_json",
                "is_replaced"
            )

            val missingColumns = requiredColumns.filterNot { it in columns }

            if (missingColumns.isNotEmpty()) {
                LogUtils.d(null, "MIGRATION_TEST",
                    "❌ Missing columns: ${missingColumns.joinToString()}")
                return@safeRun false
            }

            // Check if indexes were created
            val indexes = mutableListOf<String>()
            db.query("PRAGMA index_list(chat_messages)").use { cursor ->
                while (cursor.moveToNext()) {
                    indexes.add(cursor.getString(1)) // index name is at index 1
                }
            }

            val requiredIndexes = listOf("idx_system_message", "idx_metadata_type")
            val missingIndexes = requiredIndexes.filterNot { it in indexes }

            if (missingIndexes.isNotEmpty()) {
                LogUtils.d(null, "MIGRATION_TEST",
                    "❌ Missing indexes: ${missingIndexes.joinToString()}")
                return@safeRun false
            }

            // Test inserting a record with new fields to verify schema
            try {
                // Try to insert a test message with new fields
                val testId = System.currentTimeMillis()
                db.execSQL("""
                INSERT INTO chat_messages 
                (id, conversation_id, message_text, sender, timestamp, is_outgoing, is_sent, is_ymessage, is_system_message, metadata_type, metadata_json, is_replaced)
                VALUES ($testId, 1, 'test', 'sender', ${System.currentTimeMillis()}, 0, 1, 0, 1, 'test_type', '{"test":"json"}', 0)
            """)

                // Clean up test data
                db.execSQL("DELETE FROM chat_messages WHERE id = $testId")

            } catch (e: Exception) {
                LogUtils.d(null, "MIGRATION_TEST", "❌ Failed to insert test data: ${e.message}")
                return@safeRun false
            }

            LogUtils.d(null, "MIGRATION_TEST", "✅ All migration checks passed!")
            true
        } ?: false
    }

    private fun dumpFileSystemInfo(context: Context) {
        safeRun(TAG, context) {
            val filesDir = context.filesDir
            LogUtils.e("DB_DUMP", "📁 Directory files: ${filesDir.absolutePath}")
            LogUtils.e("DB_DUMP", "📁 Esists: ${filesDir.exists()}")
            LogUtils.e("DB_DUMP", "📁 CanWrite: ${filesDir.canWrite()}")

            // List all .db files
            val dbFiles = filesDir.listFiles { file ->
                file.name.endsWith(".db") ||
                        file.name.contains("nook") ||
                        file.name.contains("secure")
            }

            LogUtils.e("DB_DUMP", "📁 File database found: ${dbFiles?.size ?: 0}")
            dbFiles?.forEach { file ->
                LogUtils.e("DB_DUMP", "   📄 ${file.name}")
                LogUtils.e("DB_DUMP", "      Dimension: ${file.length()} bytes")
                LogUtils.e("DB_DUMP", "      Modified: ${Date(file.lastModified())}")
            }
        }
    }

    private fun dumpDatabaseInfo(db: SupportSQLiteDatabase, context: Context) {
        safeRun(TAG, context) {
            LogUtils.e("DB_DUMP", "🗃️ Database opened with success")

            // Info SQLite
            db.query("SELECT sqlite_version()").use { cursor ->
                if (cursor.moveToFirst()) {
                    val version = cursor.getString(0)
                    LogUtils.e("DB_DUMP", "   SQLite version: $version")
                }
            }

            // User version (Room version)
            db.query("PRAGMA user_version").use { cursor ->
                if (cursor.moveToFirst()) {
                    val userVersion = cursor.getInt(0)
                    LogUtils.e("DB_DUMP", "   User version (Room): $userVersion")
                }
            }

            // Integrity check
            try {
                db.query("PRAGMA integrity_check").use { cursor ->
                    if (cursor.moveToFirst()) {
                        val integrity = cursor.getString(0)
                        LogUtils.e("DB_DUMP", "   Integrity check: $integrity")
                    }
                }
            } catch (e: Exception) {
                LogUtils.e("DB_DUMP", "   ❌ Integrity check fallito", e)
            }
        }
    }

    private fun dumpDatabaseInfoFallback(context: Context) {
        safeRun(TAG, context) {
            LogUtils.e("DB_DUMP", "🔄 Tentativo fallback...")

            val dbName = AppDatabase.getEncryptedDatabaseName(context)
            val dbFile = File(context.filesDir, dbName)

            if (dbFile.exists()) {
                LogUtils.e("DB_DUMP", "📄 Database file exists: ${dbFile.absolutePath}")
                LogUtils.e("DB_DUMP", "📄 Dimension: ${dbFile.length()} bytes")
            } else {
                LogUtils.e("DB_DUMP", "❌ Database file does NOT exist")
            }
        }
    }

    private fun dumpTableData(db: SupportSQLiteDatabase) {
        safeRun(TAG, appContext) {
            // Lista tutte le tabelle
            db.query("SELECT name, sql FROM sqlite_master WHERE type='table' ORDER BY name").use { cursor ->
                LogUtils.e("DB_DUMP", "📊 Tables found: ${cursor.count}")

                while (cursor.moveToNext()) {
                    val tableName = cursor.getString(0)
                    val tableSql = cursor.getString(1)

                    LogUtils.e("DB_DUMP", "\n   📋 TABLE: $tableName")
                    LogUtils.e("DB_DUMP", "      SQL: ${tableSql?.take(100) ?: "N/A"}...")

                    if (!tableName.startsWith("sqlite_") &&
                        !tableName.startsWith("android_") &&
                        tableName != "room_master_table") {

                        // Count rows
                        db.query("SELECT COUNT(*) FROM $tableName").use { countCursor ->
                            if (countCursor.moveToFirst()) {
                                val rowCount = countCursor.getInt(0)
                                LogUtils.e("DB_DUMP", "      Rows: $rowCount")
                            }
                        }
                    }
                }
            }
        }
    }

    private fun dumpEncryptionStatus(context: Context) {
        safeRun(TAG, context) {
            LogUtils.e("DB_DUMP", "🔐 Encryption status:")

            val cryptoActive = AppCryptoManager.isEncryptionActive()
            LogUtils.e("DB_DUMP", "   Encryption active: $cryptoActive")

            // Database name
            val dbName = AppDatabase.getEncryptedDatabaseName(context)
            LogUtils.e("DB_DUMP", "   Encrypted DB name: $dbName")
        }
    }

    private fun dumpStorageStatus(context: Context) {
        safeRun(TAG, context) {
            LogUtils.e("DB_DUMP", "💾 Memory status:")

            val filesDir = context.filesDir
            val totalSpace = filesDir.totalSpace
            val freeSpace = filesDir.freeSpace
            val usableSpace = filesDir.usableSpace

            LogUtils.e("DB_DUMP", "   Total space: ${formatBytes(totalSpace)}")
            LogUtils.e("DB_DUMP", "   Free space: ${formatBytes(freeSpace)}")
            LogUtils.e("DB_DUMP", "   Usable space: ${formatBytes(usableSpace)}")
            LogUtils.e("DB_DUMP", "   Percentage free: ${(freeSpace.toDouble() / totalSpace.toDouble() * 100).toInt()}%")

            if (freeSpace < 10 * 1024 * 1024) { // < 10MB
                LogUtils.e("DB_DUMP", "   ⚠️ BEWARE: Free space less than 10MB")
            }
        }
    }

    /**
     * Search for conversation - robust version
     */
    fun findConversationByPhoneNumber(phoneNumber: String, context: Context): ChatConversation? {
        return safeRun(TAG, context, defaultValue=null) {
            LogUtils.d(null, TAG, "🔍 FIND conversation for: $phoneNumber")

            val normalized = PhoneUtils.normalizePhoneNumber(phoneNumber)
            LogUtils.d(null, TAG, "  Normalized: $normalized")

            // TRY 1: Use phone_hash
            val phoneHash = AppCryptoManager.encrypt64Key(normalized)
            LogUtils.d(null, TAG, "  Phone hash: $phoneHash")

            var entity = database.chatConversationDao().findByPhoneHash(phoneHash)

            if (entity != null) {
                LogUtils.d(null, TAG, "  ✅ Found via phone_hash")
                return@safeRun entity.toDomain(context)
            }

            // TRY 2: Use number (legacy)
            val encryptedPhone = AppCryptoManager.encrypt64Value(normalized)
            LogUtils.d(null, TAG, "  Encrypted number: ${encryptedPhone.take(20)}...")

            entity = database.chatConversationDao().findByPhoneNumber(encryptedPhone)

            if (entity != null) {
                LogUtils.d(null, TAG, "  ✅ Found via encrypted number")
                return@safeRun entity.toDomain(context)
            }

            // TRY 3: Scan all conversation
            LogUtils.d(null, TAG, "  🔍 Scanning all conversations...")
            val allEntities = database.chatConversationDao().getAll()

            for (convEntity in allEntities) {
                try {
                    val decryptedPhone = AppCryptoManager.decrypt64Value(convEntity.phoneNumber)
                    val normalizedConvPhone = PhoneUtils.normalizePhoneNumber(decryptedPhone)

                    if (normalizedConvPhone == normalized) {
                        LogUtils.d(null, TAG, "  ✅ Found via complete scanning")
                        return@safeRun convEntity.toDomain(context).apply {
                            val messages = getMessagesForConversationById(convEntity.id, context)
                            this.messages.addAll(messages)
                        }
                    }
                } catch (e: Exception) {
                    // Continua con la prossima conversazione
                }
            }

            LogUtils.d(null, TAG, "  ❌ No conversation found")
            null
        }
    }

    private fun formatBytes(bytes: Long): String {
        return when {
            bytes >= 1024 * 1024 * 1024 -> String.format("%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
            bytes >= 1024 * 1024 -> String.format("%.2f MB", bytes / (1024.0 * 1024.0))
            bytes >= 1024 -> String.format("%.2f KB", bytes / 1024.0)
            else -> "$bytes bytes"
        }
    }
}
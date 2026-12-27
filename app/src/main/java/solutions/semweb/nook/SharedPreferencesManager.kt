package solutions.semweb.nook

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import solutions.semweb.nook.crypto.AppCryptoManager
import solutions.semweb.nook.crypto.EncryptionMapper
import solutions.semweb.nook.data.database.DatabaseActor
import java.util.concurrent.atomic.AtomicBoolean

class SharedPreferencesManager private constructor(private var context: Context) {
    private val appContext: Context = context.applicationContext
    private val gson = Gson()

    private val databaseActor by lazy {
        LogUtils.d(appContext, "SharedPreferencesManager", "🔍 LAZY creation of DatabaseActor")
        DatabaseActor.getInstance(appContext)
    }

    // Scope per coroutine (minimale)
    private val ioScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    // Prefs (normali o criptate)
    val prefs: SharedPreferences by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        // Controlla se la crittografia è pronta
        val isCryptoReady = AppCryptoManager.isEncryptionActive()

        if (isCryptoReady) {
            LogUtils.d(appContext, "SharedPreferencesManager", "📁 Creation of crypted SecurePreferences")
            AppCryptoManager.createSecurePreferences(appContext)
        } else {
            LogUtils.w(appContext, "SharedPreferencesManager", "⚠️ Cryptography not ready - using fallback")
            createFallbackPreferences()
        }
    }

    var pureSmsMode: Boolean
        get() = prefs.getBoolean(Constants.KEY_PURE_SMS_MODE, true)  // Default ON
        set(value) = prefs.edit().putBoolean(Constants.KEY_PURE_SMS_MODE, value).apply()


    // ==================== SINGLETON ====================
    companion object {
        @Volatile
        private var INSTANCE: SharedPreferencesManager? = null
        private val encryptionInitialized = AtomicBoolean(false)

        fun getInstance(context: Context): SharedPreferencesManager {

            return INSTANCE ?: synchronized(this) {
                LogUtils.e("SHARED_PREFS", "🔒 Entered in synchronized block")

                INSTANCE ?: SharedPreferencesManager(context.applicationContext).also {
                    INSTANCE = it
                    LogUtils.e("SHARED_PREFS", "✅ Singleton instance created")

                    if (!encryptionInitialized.get()) {
                        Log.d("SHARED_PREFS", "🔐 Start init syncronous encryption...")
                        val cryptoOk = AppCryptoManager.initializeSync(context.applicationContext)
                        LogUtils.e("SHARED_PREFS", "🔐 SYNCRONOUS ENCRYPTION: ${if (cryptoOk) "✅ OK" else "❌ failed"}")
                        encryptionInitialized.set(true)
                    } else {
                        LogUtils.e("SHARED_PREFS", "🔐 SYNCRONOUS ENCRYPTION already initialized")
                    }
                }
            }
        }
    }
    // ===================================================

    init {
        LogUtils.d(context, "SharedPreferencesManager", "🔐 Singleton created with synchronous init")
    }

    private fun createFallbackPreferences(): SharedPreferences {
        return appContext.getSharedPreferences(
            "nook_prefs_fallback",
            Context.MODE_PRIVATE
        )
    }

    // App Protection
    var appProtectionEnabled: Boolean
        get() = prefs.getBoolean(Constants.KEY_APP_PROTECTION_ENABLED, false)
        set(value) = prefs.edit().putBoolean(Constants.KEY_APP_PROTECTION_ENABLED, value).apply()

    var appProtectionPassword: String
        get() = prefs.getString(Constants.KEY_APP_PROTECTION_PASSWORD, "") ?: ""
        set(value) = prefs.edit().putString(Constants.KEY_APP_PROTECTION_PASSWORD, value).apply()

    // App Protection Timeout
    var appProtectionTimeout: Int
        get() = prefs.getInt(Constants.KEY_APP_PROTECTION_TIMEOUT, Constants.DEFAULT_PROTECTION_TIMEOUT)
        set(value) {
            LogUtils.e("SHARED_PREFS", "📱 SET appProtectionTimeout: $value seconds")
            prefs.edit().putInt(Constants.KEY_APP_PROTECTION_TIMEOUT, value).apply()
        }

    var lastActiveTime: Long
        get() = prefs.getLong(Constants.KEY_LAST_ACTIVE_TIME, System.currentTimeMillis())
        set(value) {
            prefs.edit().putLong(Constants.KEY_LAST_ACTIVE_TIME, value).apply()
        }

    /** Android-SMS date (ms) up to which NooK has caught up all trusted chats; 0 = never */
    var lastSmsImportMillis: Long
        get() = prefs.getLong("last_sms_import_millis", 0L)
        set(value) { prefs.edit().putLong("last_sms_import_millis", value).apply() }

    // App Protection Lock State
    var isAppLocked: Boolean
        get() = prefs.getBoolean("is_app_locked", false)
        set(value) = prefs.edit().putBoolean("is_app_locked", value).apply()

    // =============================================
    // 1. TRUSTED CONTACTS
    // =============================================

    private var _trustedContacts: List<TrustedContact>? = null
    var trustedContacts: List<TrustedContact>
        get() {
            return _trustedContacts ?: safeRun(
                tag = "SharedPreferencesManager",
                context = context,
                defaultValue = emptyList(),
                onError = { e ->
                    LogUtils.e(context, "SharedPreferencesManager", "❌ Error reading trusted contacts", e)
                }
            ) {
                runBlocking {
                    databaseActor.getTrustedContacts().map { contact ->
                        TrustedContact(
                            contactId = contact.contactId,
                            phoneNumber = contact.phoneNumber,
                            displayName = contact.displayName,
                            isActive = contact.isActive
                        )
                    }
                }
            }.also { _trustedContacts = it }
        }
        set(value) {
            _trustedContacts = value
            ioScope.launch {
                value.forEach { contact ->
                    databaseActor.saveTrustedContact(contact)
                }
            }
            LogUtils.w(context, "SharedPreferencesManager", "⚠️ trustedContacts SET in background")
        }


    /** Read again from the database at the next use: somebody else has written there */
    fun reloadTrustedContacts() {
        _trustedContacts = null
    }

    fun getActiveTrustedContacts() = trustedContacts.filter { it.isActive }

    fun getActiveTrustedNumbers(): Set<String> = getActiveTrustedContacts()
        .map { PhoneUtils.normalizePhoneNumber(it.phoneNumber) }
        .toSet()

    fun addTrustedContact(contact: TrustedContact) {
        LogUtils.d(context, "SharedPreferencesManager", "📱 addTrustedContact: ${contact}")
        // At once: messages of somebody who is not in this list are thrown away
        _trustedContacts = trustedContacts.filter { it.contactId != contact.contactId } + contact
        ioScope.launch {
            databaseActor.saveTrustedContact(contact)
        }
    }

    /** For a chat that NooK makes by itself. Without this the messages of the partner would be thrown away, as from a stranger. */
    fun trust(phoneNumber: String, name: String) {
        val number = PhoneUtils.normalizePhoneNumber(phoneNumber)
        val known = trustedContacts.find { PhoneUtils.normalizePhoneNumber(it.phoneNumber) == number }
        when {
            known == null -> addTrustedContact(TrustedContact(
                contactId = "nook-" + number.filter { it.isDigit() },
                phoneNumber = number,
                displayName = name.ifEmpty { number }
            ))
            !known.isActive -> setTrustedContactActive(known.contactId, true)
        }
    }

    fun removeTrustedContact(contactId: String) {
        LogUtils.d(context, "SharedPreferencesManager", "📱 removeTrustedContact: $contactId")
        _trustedContacts = trustedContacts.filter { it.contactId != contactId }
        ioScope.launch {
            databaseActor.removeTrustedContact(contactId)
        }
    }

    fun setTrustedContactActive(contactId: String, isActive: Boolean) {
        LogUtils.d(null, "SharedPreferencesManager", "📱 setTrustedContactActive: $contactId = $isActive")
        trustedContacts = trustedContacts.map {
            if (it.contactId == contactId) it.copy(isActive = isActive) else it
        }
    }

    fun clearTrustedContacts() {
        LogUtils.d(null, "SharedPreferencesManager", "📱 clearTrustedContacts")
        trustedContacts.forEach { removeTrustedContact(it.contactId) }
    }

    // =============================================
    // 2. APP SETTINGS
    // =============================================

    var appOwnerName: String
        get() {
            val prefsName = prefs.getString(Constants.KEY_APP_OWNER_NAME, "")
            if (!prefsName.isNullOrEmpty()) {
                LogUtils.d(null, "SharedPreferencesManager", "📱 GET appOwnerName from prefs: $prefsName")
                return prefsName
            }

            return safeRun(
                tag = "SharedPreferencesManager",
                context = context,
                defaultValue = context.getString(R.string.appowner),
                onError = { e ->
                    LogUtils.e(context, "SharedPreferencesManager", "❌ Error reading appOwnerName", e)
                }
            ) {
                runBlocking {
                    val dbName = databaseActor.getSetting(Constants.KEY_APP_OWNER_NAME)
                    if (dbName.isNullOrEmpty()) {
                        context.getString(R.string.appowner)
                    } else {
                        dbName
                    }
                }
            }
        }
        set(value) {
            LogUtils.d(null, "SharedPreferencesManager", "📱 SET appOwnerName: $value")

            prefs.edit().putString(Constants.KEY_APP_OWNER_NAME, value).apply()

            ioScope.launch {
                databaseActor.saveSetting(Constants.KEY_APP_OWNER_NAME, value)
            }
        }
    var decodingScheme: String
        get() {
            val scheme = prefs.getString(Constants.KEY_DECODING_SCHEME, EncryptionMapper.DEFAULT_ENCODING)
                ?: EncryptionMapper.DEFAULT_ENCODING
            LogUtils.d(null, "SharedPreferencesManager", "📱 GET decodingScheme: $scheme")
            return scheme
        }
        set(value) {
            LogUtils.d(null, "SharedPreferencesManager", "📱 SET decodingScheme: $value")
            prefs.edit().putString(Constants.KEY_DECODING_SCHEME, value).apply()
        }

    var silentMode: Boolean
        get() {
            val mode = prefs.getBoolean(Constants.KEY_SILENT_MODE, false)
            LogUtils.d(null, "SharedPreferencesManager", "📱 GET silentMode: $mode")
            return mode
        }
        set(value) {
            LogUtils.d(null, "SharedPreferencesManager", "📱 SET silentMode: $value")
            prefs.edit().putBoolean(Constants.KEY_SILENT_MODE, value).apply()
        }

    var logEnabled: Boolean
        get() {
            // Changed from false to true for fresh installations
            val enabled = prefs.getBoolean(Constants.KEY_LOG_ENABLED, true)
            LogUtils.d(null, "SharedPreferencesManager", "📱 GET logEnabled: $enabled")
            return enabled
        }
        set(value) {
            LogUtils.d(null, "SharedPreferencesManager", "📱 SET logEnabled: $value")
            prefs.edit().putBoolean(Constants.KEY_LOG_ENABLED, value).apply()
        }

    var useAllContacts: Boolean
        get() {
            val useAll = prefs.getBoolean(Constants.KEY_USE_ALL_CONTACTS, false)
            LogUtils.d(null, "SharedPreferencesManager", "📱 GET useAllContacts: $useAll")
            return useAll
        }
        set(value) {
            LogUtils.d(null, "SharedPreferencesManager", "📱 SET useAllContacts: $value")
            prefs.edit().putBoolean(Constants.KEY_USE_ALL_CONTACTS, value).apply()
        }

    var useClipboard: Boolean
        get() = prefs.getBoolean(Constants.KEY_USE_CLIPBOARD, false)
        set(value) = prefs.edit().putBoolean(Constants.KEY_USE_CLIPBOARD, value).apply()

    var allowScreenshots: Boolean
        get() = prefs.getBoolean(Constants.KEY_ALLOW_SCREENSHOTS, false)
        set(value) = prefs.edit().putBoolean(Constants.KEY_ALLOW_SCREENSHOTS, value).apply()

    var myPhoneNumber: String
        get() {
            val prefsNumber = prefs.getString(Constants.KEY_MY_PHONE_NUMBER, "")
            if (!prefsNumber.isNullOrEmpty()) {
                LogUtils.d(null, "SharedPreferencesManager", "📱 GET myPhoneNumber from prefs: $prefsNumber")
                return prefsNumber
            }

            // Try to get from database
            return safeRun(
                tag = "SharedPreferencesManager",
                context = context,
                defaultValue = "",
                onError = { e ->
                    LogUtils.e(context, "SharedPreferencesManager", "❌ Error reading myPhoneNumber", e)
                }
            ) {
                runBlocking {
                    val dbNumber = databaseActor.getSetting(Constants.KEY_MY_PHONE_NUMBER)
                    dbNumber ?: ""
                }
            }
        }
        set(value) {
            LogUtils.d(null, "SharedPreferencesManager", "📱 SET myPhoneNumber: $value")

            // Save to SharedPreferences
            prefs.edit().putString(Constants.KEY_MY_PHONE_NUMBER, value).apply()

            // Save to database as well
            ioScope.launch {
                databaseActor.saveSetting(Constants.KEY_MY_PHONE_NUMBER, value)
            }
        }


    // =============================================
    // 13.Management Message order (MSG_SEQ)
    // =============================================

    var msgSeq: Int
        get() {
            val seq = prefs.getInt(Constants.KEY_MSG_SEQ, Constants.MSG_SEQ)
            // LogUtils.d(null, "SharedPreferencesManager", "📱 GET msgSeq: $seq")
            return seq
        }
        set(value) {
            // LogUtils.d(null, "SharedPreferencesManager", "📱 SET msgSeq: $value")
            prefs.edit().putInt(Constants.KEY_MSG_SEQ, value).apply()

            // Salva anche nel database per persistenza
            ioScope.launch {
                databaseActor.saveSetting("msg_seq", value.toString())
            }
        }

    // =============================================
    // 4. DECODED HISTORY
    // =============================================

    data class DecodedMessage(
        val decodedMessage: String,
        val sender: String,
        val trans_timestamp: Long,
        val timestamp: Long,
        val success: Boolean,
        val senderName: String? = null
    )

    fun saveDecodedMessage(message: DecodedMessage) {
        val current = getDecodedHistory().toMutableList()
        current.add(message)
        if (current.size > 100) current.removeAt(0)

        prefs.edit().putString("decoded_history", gson.toJson(current)).apply()
    }

    fun getDecodedHistory(): List<DecodedMessage> = prefs.getString("decoded_history", null)
        ?.let { json -> gson.fromJson(json, decodedHistoryType) }
        ?: emptyList()




    // =============================================
    // 6. CHAT CONVERSATIONS
    // =============================================

    fun getChatConversations(): String {
        return safeRun(
            tag = "SharedPreferencesManager",
            context = context,
            defaultValue = "[]",
            onError = { e ->
                LogUtils.e(context, "SharedPreferencesManager", "❌ Error reading chat", e)

            }
        ) {
            runBlocking {
                val conversations = databaseActor.getChatConversations()
                gson.toJson(conversations)
            }
        }
    }

    fun saveChatConversations(json: String) {
        LogUtils.w(context, "SharedPreferencesManager", "⚠️ saveChatConversations not supported - use DatabaseManager")
    }

    fun updateChatName(phoneNumber: String, newName: String?) {
        safeRun(
            tag = "SharedPreferencesManager",
            context = context,
            defaultValue = null,
            onError = { e ->
                LogUtils.e(null, "SharedPreferencesManager", "❌ Error updating chat name", e)
            }
        ) {
            val conversations = gson.fromJson<List<ChatConversation>>(
                getChatConversations(),
                chatConversationsType
            ) ?: return

            val updated = conversations.map {
                if (it.phoneNumber == phoneNumber) it.copy(contactName = newName) else it
            }

            val json = gson.toJson(updated)
            saveChatConversations(json)

            LogUtils.d(null, "SharedPreferencesManager", "✅ Chat name updated: $phoneNumber -> $newName")
        }
    }


    // =============================================
    // 7. SAFE COPY
    // =============================================

    fun saveSafeCopyText(encodedText: String) {
        val editor = prefs.edit()
        editor.putString(Constants.SAFE_COPY_KEY, encodedText)
        editor.putLong(Constants.SAFE_COPY_TIMESTAMP, System.currentTimeMillis())
        editor.apply()
    }

    fun getSafeCopyText(): String? {
        val timestamp = prefs.getLong(Constants.SAFE_COPY_TIMESTAMP, 0)
        val fiveMinutesAgo = System.currentTimeMillis() - (5 * 60 * 1000)

        if (timestamp < fiveMinutesAgo) {
            clearSafeCopyText()
            return null
        }

        return prefs.getString(Constants.SAFE_COPY_KEY, null)
    }

    fun clearSafeCopyText() {
        val editor = prefs.edit()
        editor.remove(Constants.SAFE_COPY_KEY)
        editor.remove(Constants.SAFE_COPY_TIMESTAMP)
        editor.apply()
    }


    // =============================================
    // 9. SOUND NOTIFICATION
    //    TOASTS & LOG
    // =============================================

    fun shouldShowToast(): Boolean {
        return !silentMode  // o qualcosa di simile
    }
    // =============================================
    // 10. UTILITY FUNCTIONS BOOLEAN
    // =============================================

    fun setChatFontSize(size: Float) {
        prefs.edit().putFloat(Constants.PREF_CHAT_FONT_SIZE, size).apply()
    }

    fun getChatFontSize(): Float? {
        return if (prefs.contains(Constants.PREF_CHAT_FONT_SIZE)) {
            prefs.getFloat(Constants.PREF_CHAT_FONT_SIZE, 14f)
        } else {
            null
        }
    }

    // =============================================
    // 12. Notification sound (automatically encrypted)
    // =============================================

    var notificationSoundUri: String
        get() = getString("notification_sound_uri", "") // Default: None - no sound
        set(value) = putString("notification_sound_uri", value)

    /** Empty: no sound when a decryption receipt arrives */
    var receiptSoundUri: String
        get() = getString("receipt_sound_uri", "")
        set(value) = putString("receipt_sound_uri", value)

    var vibrationEnabled: Boolean
        get() = prefs.getBoolean(Constants.KEY_VIBRATION_ENABLED, true)
        set(value) = prefs.edit().putBoolean(Constants.KEY_VIBRATION_ENABLED, value).apply()

    // =============================================
    // 13. UTILITY FUNCTIONS
    // =============================================

    fun getBoolean(key: String, defaultValue: Boolean = false): Boolean {
        return prefs.getBoolean(key, defaultValue)
    }

    fun putBoolean(key: String, value: Boolean) {
        prefs.edit().putBoolean(key, value).apply()
    }

    fun putString(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }

    fun getString(key: String, defaultValue: String = ""): String {
        return prefs.getString(key, defaultValue) ?: defaultValue
    }

    fun putInt(key: String, value: Int) {
        prefs.edit().putInt(key, value).apply()
    }

    fun getInt(key: String, defaultValue: Int = 0): Int {
        return prefs.getInt(key, defaultValue)
    }

    fun putLong(key: String, value: Long) {
        prefs.edit().putLong(key, value).apply()
    }

    fun getLong(key: String, defaultValue: Long = 0L): Long {
        return prefs.getLong(key, defaultValue)
    }

    fun putFloat(key: String, value: Float) {
        prefs.edit().putFloat(key, value).apply()
    }

    fun getFloat(key: String, defaultValue: Float = 0f): Float {
        return prefs.getFloat(key, defaultValue)
    }

    fun remove(key: String) {
        prefs.edit().remove(key).apply()
    }

    fun contains(key: String): Boolean {
        return prefs.contains(key)
    }

    // =============================================
    // 14. TYPE TOKENS PER GSON
    // =============================================

    private val trustedContactsType = object : TypeToken<List<TrustedContact>>() {}.type
    private val decodedHistoryType = object : TypeToken<List<DecodedMessage>>() {}.type
    private val chatConversationsType = object : TypeToken<List<ChatConversation>>() {}.type

    // =============================================
    // 15. DEBUG FUNCTIONS
    // =============================================

    fun isEncryptionWorking(): Boolean {
        return AppCryptoManager.isEncryptionActive()
    }

    fun clearAllPreferences() {
        prefs.edit().clear().apply()
        LogUtils.d(null, "SharedPreferencesManager", "🗑️ Tutte le preferenze cancellate")
    }

    fun getAllMultipartInfo(): List<MultipartInfo> {
        return safeRun(
            tag = "SharedPreferencesManager",
            context = context,
            defaultValue = emptyList(),
            onError = { e ->
                LogUtils.e(context, "SharedPreferencesManager", "❌ Error reading multipart info", e)
            }
        ) {
            val json = prefs.getString(Constants.KEY_MULTIPART_INFO, null)
            if (json.isNullOrEmpty()) {
                emptyList()
            } else {
                val type = object : TypeToken<List<MultipartInfo>>() {}.type
                gson.fromJson(json, type) ?: emptyList()
            }
        }
    }


    fun setRequestReceipts(enabled: Boolean) {
        putBoolean(Constants.KEY_REQUEST_RECEIPTS, enabled)
    }

    fun getRequestReceipts(): Boolean {
        return getBoolean(Constants.KEY_REQUEST_RECEIPTS, true)
    }

    /** Tells the partner which messages have been seen. Mutual: see SeenReceipts. */
    var tellSeen: Boolean
        get() = getBoolean("tell_seen", false)
        set(value) = putBoolean("tell_seen", value)

    /** A partner may wake NooK with an SMS to deliver a file, see ComingFiles */
    var receiveOutsideChat: Boolean
        get() = getBoolean("receive_outside_chat", true)
        set(value) = putBoolean("receive_outside_chat", value)

    /** While a file arrives: true = message with bar, amount and speed; false = nothing until it is complete */
    var showFileReception: Boolean
        get() = getBoolean("show_file_reception", false)
        set(value) = putBoolean("show_file_reception", value)

    /** "Not now" to the question about the files in the public folder: when it may be asked again */
    var askAboutPublicFolderAfter: Long
        get() = prefs.getLong("ask_public_folder_after", 0L)
        set(value) = prefs.edit().putLong("ask_public_folder_after", value).apply()

    fun setAllowSendingReceipts(enabled: Boolean) {
        putBoolean(Constants.KEY_ALLOW_SENDING_RECEIPTS, enabled)
    }

    fun getAllowSendingReceipts(): Boolean {
        return getBoolean(Constants.KEY_ALLOW_SENDING_RECEIPTS, true)
    }

    fun setSmsLoopbackMode(enabled: Boolean) {
        putBoolean(Constants.KEY_SMS_LOOPBACK_MODE, enabled)
    }

    fun isSmsLoopbackMode(): Boolean {
        return getBoolean(Constants.KEY_SMS_LOOPBACK_MODE, false)
    }


    /**
     * Check if a decoded SMS sound should be played
     * Returns true if a custom notification sound is configured
     */
    fun shouldPlayDecodedSound(): Boolean {
        return notificationSoundUri.isNotEmpty()
    }

    // Add to SharedPreferencesManager.kt

    // File Transfer Settings
    fun isFileTransferEnabled(): Boolean {
        return getBoolean("file_transfer_enabled", true)
    }

    fun setFileTransferEnabled(enabled: Boolean) {
        putBoolean("file_transfer_enabled", enabled)
    }

    fun getMaxFileSizeMB(): Int {
        return getInt("max_file_size_mb", 10)
    }

    fun setMaxFileSizeMB(mb: Int) {
        putInt("max_file_size_mb", mb)
    }

    fun getNostrPublicKey(): String? {
        return getString("nostr_public_key", "")
    }

    fun setNostrPublicKey(key: String) {
        putString("nostr_public_key", key)
    }

    fun getNostrPrivateKey(): String? {
        return getString("nostr_private_key", "")
    }

    fun setNostrPrivateKey(key: String) {
        putString("nostr_private_key", key)
    }

    fun getRecipientNostrKey(phoneNumber: String): String? {
        val normalized = PhoneUtils.normalizePhoneNumber(phoneNumber)
        return getString("nostr_key_$normalized", "")
    }

    fun setRecipientNostrKey(phoneNumber: String, nostrKey: String) {
        val normalized = PhoneUtils.normalizePhoneNumber(phoneNumber)
        putString("nostr_key_$normalized", nostrKey)
    }

    fun removeRecipientNostrKey(phoneNumber: String) {
        val normalized = PhoneUtils.normalizePhoneNumber(phoneNumber)
        remove("nostr_key_$normalized")
    }

}
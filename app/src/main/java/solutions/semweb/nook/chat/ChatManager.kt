package solutions.semweb.nook.chat

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.ContactsContract
import com.google.gson.Gson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import solutions.semweb.nook.BuildConfig
import solutions.semweb.nook.ChatConversation
import solutions.semweb.nook.ChatMessage
import solutions.semweb.nook.Constants
import solutions.semweb.nook.LogUtils
import solutions.semweb.nook.PhoneUtils
import solutions.semweb.nook.R
import solutions.semweb.nook.SharedPreferencesManager
import solutions.semweb.nook.call.CallManager
import solutions.semweb.nook.crypto.AppCryptoManager
import solutions.semweb.nook.crypto.BaseXXXUtils
import solutions.semweb.nook.crypto.CryptoManager
import solutions.semweb.nook.crypto.EncryptionChecker
import solutions.semweb.nook.crypto.EncryptionMapper
import solutions.semweb.nook.crypto.EncryptionVerifier
import solutions.semweb.nook.data.database.ChatMessageEntity
import solutions.semweb.nook.data.database.DatabaseActor
import solutions.semweb.nook.data.database.DatabaseManager
import solutions.semweb.nook.relaying.ComingFiles
import solutions.semweb.nook.relaying.FileTransferManager
import solutions.semweb.nook.relaying.FileTransferManagerWRAPPER
import solutions.semweb.nook.relaying.RelayMessage
import solutions.semweb.nook.relaying.SeenReceipts
import solutions.semweb.nook.relaying.SignalingManager
import solutions.semweb.nook.relaying.WakeSms
import solutions.semweb.nook.safeRun
import solutions.semweb.nook.safeRunSuspend
import solutions.semweb.nook.sms.DecodedSmsSoundPlayer
import solutions.semweb.nook.sms.SMSSender
import java.util.Date
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class ChatManager(val context: Context) {

    companion object {
        private const val TAG = "ChatManager"

        @Volatile
        private var INSTANCE: ChatManager? = null

        fun getInstance(context: Context): ChatManager {
            return INSTANCE ?: synchronized(this) {
                LogUtils.d(context, TAG, "🔒 Entered in synchronized block")
                INSTANCE ?: ChatManager(context.applicationContext).also {
                    INSTANCE = it
                    LogUtils.d(context, TAG, "✅ ChatManager singleton instance created")
                }
            }
        }
    }

    init {
        LogUtils.d(TAG, "🏗️ ChatManager instance created with application context")
    }

    private val transferIdToPseudoMessageMap = mutableMapOf<String, Long>()

    private val databaseActor by lazy {
        LogUtils.d(context, TAG, "🔍 LAZY creation DatabaseActor")
        DatabaseActor.getInstance(context)
    }

    private val messageLock = Any()
    private val isHandlingIncoming = AtomicBoolean(false)

    private val gson = Gson()
    private val executor = Executors.newSingleThreadExecutor()
    private val prefs = SharedPreferencesManager.getInstance(context)

    private var lastBroadcastTime = 0L
    private val BROADCAST_COOLDOWN = 500L // 0.5 secondi

    private val tempIdToRealIdMap = mutableMapOf<Long, Long>()
    private val mapLock = Any()

    /**
     * Elimina un messaggio dal database
     */
    fun deleteMessage(messageId: Long): Boolean {
        LogUtils.d(context, TAG, "🗑️ Deleting message ID: $messageId")

        return safeRun(context = context, tag = TAG, defaultValue = false) {
            val success = runBlocking {
                databaseActor.deleteMessageById(messageId)
            }

            if (success) {
                val intent = Intent("${Constants.mainpackage}.MESSAGE_DELETED")
                intent.putExtra("message_id", messageId)
                context.sendBroadcast(intent)
                LogUtils.d(context, TAG, "✅ Message $messageId deleted")
                true
            } else {
                false
            }
        }
    }

    /**
     * Add a message to a conversation and return the real database ID
     * AND PLAYS THE SOUND !!!!
     * @return The real database ID, or -1 if failed
     */
    fun addMessageInChat(message: ChatMessage, conversation: ChatConversation, saveConversation: Boolean = true): Long {
        synchronized(messageLock) {
            return safeRun(context = context, tag = TAG, defaultValue = -1L) {
                LogUtils.d(context, TAG, "📝 Adding message to chat: ${conversation.phoneNumber}")
                LogUtils.d(context, TAG, "   Message temp ID: ${message.id}")
                LogUtils.d(context, TAG, "   Message text: ${message.text.take(30)}...")

                val shouldIncrementUnread = when {
                    message.isOutgoing -> false
                    else -> true
                }

                val newUnreadCount = if (shouldIncrementUnread) {
                    conversation.unreadCount + 1
                } else {
                    conversation.unreadCount
                }

                val updatedConversation = conversation.copy(
                    lastMessage = message.text,
                    lastTimestamp = maxOf(conversation.lastTimestamp, message.timestamp),
                    unreadCount = newUnreadCount
                )

                if (saveConversation) {
                    runBlocking {
                        databaseActor.saveChatConversation(updatedConversation)
                    }
                }

                val generatedId = runBlocking {
                    databaseActor.addMessageToConversation(conversation.phoneNumber, message)
                }

                if (generatedId > 0) {
                    LogUtils.d(context, TAG,
                        "✅ [SYNC] Message saved in database with ID: $generatedId (temp ID: ${message.id})")
                    storeIdMapping(message.id, generatedId)
                    LogUtils.d(context, TAG,
                        "  Chat: ${conversation.phoneNumber}")
                    LogUtils.d(context, TAG,
                        "  New unreadCount: ${updatedConversation.unreadCount}")
                    sendChatUpdateBroadcast()
                    DecodedSmsSoundPlayer.playDecodedSmsSound(context)
                    return@safeRun generatedId
                } else {
                    LogUtils.e(context, TAG, "❌ [SYNC] Database message save failed")
                    return@safeRun -1L
                }
            }
        }
    }

    private fun sendChatUpdateBroadcast() {
        val now = System.currentTimeMillis()
        val timeSinceLast = now - lastBroadcastTime

        if (timeSinceLast < BROADCAST_COOLDOWN) {
            LogUtils.d(context, TAG, "⏱️ Broadcast SKIPPED - cooldown")
            return
        }

        lastBroadcastTime = now

        safeRun(context = context, tag = TAG) {
            val intent = Intent(Constants.mainpackage + ".CHAT_UPDATED")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                intent.setPackage(context.packageName)
            }
            context.sendBroadcast(intent)
            LogUtils.d(context, TAG, "📡 Broadcast SENT successfully")
        }
    }

    fun getOlderMessagesByConversationId(conversationId: Long, limit: Int, offset: Int): List<ChatMessage> {
        return safeRun(context = context, tag = TAG, defaultValue = emptyList()) {
            LogUtils.d(context, TAG,
                "📜 getOlderMessagesByConversationId: ID=$conversationId, limit=$limit, offset=$offset")
            val messages = runBlocking {
                databaseActor.getOlderMessagesByConversationId(conversationId, limit, offset)
            }
            LogUtils.d(context, TAG,
                "✅ Older messages: ${messages.size} for conversation ID: $conversationId")
            messages
        }
    }

    fun getLatestMessagesByConversationId(conversationId: Long, limit: Int): List<ChatMessage> {
        return safeRun(context = context, tag = TAG, defaultValue = emptyList()) {
            LogUtils.d(context, TAG,
                "📥 getLatestMessagesByConversationId: ID=$conversationId, limit=$limit")
            val messages = runBlocking {
                databaseActor.getLatestMessagesByConversationId(conversationId, limit)
            }
            LogUtils.d(context, TAG,
                "✅ Lastmessages: ${messages.size} for conversation ID: $conversationId")
            messages
        }
    }

    fun getTotalMessageCountByConversationId(conversationId: Long): Int {
        return safeRun(context = context, tag = TAG, defaultValue = 0) {
            runBlocking {
                databaseActor.countMessagesForConversationId(conversationId)
            }
        }
    }

    fun resetUnreadCount(phoneNumber: String) {
        executor.execute {
            safeRun(context = context, tag = TAG) {
                LogUtils.d(context, TAG, "🔄 resetUnreadCount for: $phoneNumber")
                val success = runBlocking {
                    databaseActor.resetUnreadCount(phoneNumber)
                }
                if (success) {
                    LogUtils.d(context, TAG, "✅ UnreadCount reset")
                    val now = System.currentTimeMillis()
                    if (now - lastBroadcastTime > BROADCAST_COOLDOWN) {
                        sendChatUpdateBroadcast()
                    }
                } else {
                    LogUtils.d(context, TAG, "⚠️ Reset unread failed, no conversation found")
                }
            }
        }
    }

    fun getDBMessagesInTimeRange(phoneNumber: String, startTime: Long, endTime: Long): List<ChatMessage> {
        LogUtils.d(context, TAG, "📅 Getting messages in range: ${Date(startTime)} - ${Date(endTime)}")
        return safeRun(context = context, tag = TAG, defaultValue = emptyList()) {
            runBlocking {
                databaseActor.getMessagesInTimeRange(phoneNumber, startTime, endTime)
            }
        }
    }

    fun encEncodeMessage(context: Context, text: String, scheme: String, encoding: String, encodingPassword: String, phoneNumber: String): String {
        LogUtils.d(context, TAG,
            "🔐 Encrypting/coding message with schema: $scheme per: $phoneNumber")
        LogUtils.d(context, TAG,
            "📊 Encoding used for chat: $encoding (default: ${Constants.DEFAULT_encoding})")

        val encryptedMessage = CryptoManager.encryptEncodeMessage(
            context,
            text,
            scheme,
            encoding,
            encodingPassword,
            phoneNumber
        )

        if (ChatActivity.isWebRtcSignal(text)) {
            LogUtils.d(context, TAG, "📡 WebRTC signal - skipping timestamp")
            return encryptedMessage
        }

        return if (encryptedMessage.startsWith(Constants.SMS_OBF_PREFIX)) {
            val withTimestamp = encodeTimestampInPrefix(scheme, encryptedMessage, EncryptionMapper.extractEncodingBase(encoding))
            withTimestamp
        } else {
            encryptedMessage
        }

        LogUtils.d(context, TAG,
            "📤 Encrypted message: '${encryptedMessage.take(30)}...' (${encryptedMessage.length} chars)")

        return if (encryptedMessage.startsWith(Constants.SMS_OBF_PREFIX)) {
            val withTimestamp = encodeTimestampInPrefix(scheme, encryptedMessage, EncryptionMapper.extractEncodingBase(encoding))
            LogUtils.d(context, TAG,
                "⏱️ With timestamp: '${withTimestamp.take(30)}...'")
            withTimestamp
        } else {
            LogUtils.d(context, TAG,
                "⚠️ No timestamp added (do not begin with ${Constants.SMS_OBF_PREFIX})")
            encryptedMessage
        }
    }

    fun encodeOlnyMessage(context: Context, text: String, encoding: String, encodingPassword: String, phoneNumber: String): String {
        LogUtils.d(context, TAG,
            "🔐 Coding message with: $encoding per: $phoneNumber")

        val base = EncryptionMapper.extractEncodingBase(encoding)
        val encodedMessage = BaseXXXUtils.encode(text.toByteArray(), base, encodingPassword)
        if (ChatActivity.isWebRtcSignal(text)) {
            LogUtils.d(context, TAG, "📡 WebRTC signal - skipping timestamp")
            return encodedMessage
        }

        val withTimestamp = encodeTimestampInPrefix(EncryptionMapper.ENCRYPTION_SCHEME_TEXT, encodedMessage, base)
        return withTimestamp
    }

    private fun encodeTimestampInPrefix(scheme: String, encryptedMessage: String, encodingBase: Int = 32): String {

        val timestampditransmissione = System.currentTimeMillis()
        val timestampWidth = BaseXXXUtils.SecondTimestamp.getTimestampWidthForSeconds(encodingBase)
        val decisecondTimestamp = BaseXXXUtils.SecondTimestamp.encodeLong(timestampditransmissione, timestampWidth, encodingBase)

        if ( scheme==EncryptionMapper.ENCRYPTION_SISA) {
            val scheme4msg = Constants.SMS_OBF_PREFIX + EncryptionMapper.SISA_ENCR_PREFIX
            val encodedMessageWithoutCode = encryptedMessage.substring(4)
            return "$scheme4msg$decisecondTimestamp${EncryptionMapper.techSign}$encodedMessageWithoutCode"
        }
        else {
            val encodedMessageWithoutCode = encryptedMessage
            val scheme4msg = Constants.SMS_OBF_PREFIX
            return "$scheme4msg$decisecondTimestamp${EncryptionMapper.techSign}$encodedMessageWithoutCode"
        }
    }

    fun buildEncryptionIndicator(
        schemeAbbr: String?,
        schemeToUse: String?,
        shortEncoding: String,
        hasEncodingPassword: Boolean,
        encoding: String,
        multiPartSize: Int = 1
    ): String {
        val multipartindicator = if (multiPartSize > 1) ":$multiPartSize" else ""
        val sEncoding = if (hasEncodingPassword) shortEncoding + 'p' else shortEncoding

        return when {
            schemeAbbr?.isNotEmpty() == true && schemeToUse != EncryptionMapper.ENCRYPTION_TEXT -> {
                "$schemeAbbr@$sEncoding$multipartindicator"
            }
            encoding.isNotEmpty() && encoding != EncryptionMapper.ENCRYPTION_SCHEME_TEXT -> {
                "@$sEncoding$multipartindicator"
            }
            multiPartSize > 1 -> {
                "$multipartindicator"
            }
            else -> {
                ""
            }
        }
    }

    /** How a text sent in this chat is shown: also before it is saved, or it would look like plain text */
    fun outgoingMetadata(conversation: ChatConversation): Map<String, String> {
        val scheme = conversation.encryptionScheme.ifEmpty { getGlobalDecodingScheme() }
        val encoding = conversation.encoding
        val indicator = buildEncryptionIndicator(
            EncryptionMapper.extractShortForEncrScheme(scheme), scheme,
            if (encoding == EncryptionMapper.ENCRYPTION_SCHEME_TEXT) "" else EncryptionMapper.extractShortForEncoding(encoding),
            conversation.encodingPassword.isNotEmpty(), encoding
        )
        return if (indicator.isEmpty()) mapOf("crr" to "S") else mapOf("e_ind" to indicator, "crr" to "S")
    }

    fun createNormalChat(phoneNumber: String, contactName: String?, encoding: String = Constants.DEFAULT_encoding) {
        safeRun(context = context, tag = TAG) {
            val conversation = ChatConversation(
                phoneNumber = phoneNumber,
                contactName = contactName,
                lastMessage = "",
                lastTimestamp = System.currentTimeMillis(),
                unreadCount = 0,
                isYChat = false,
                encryptionScheme = "",
                encoding = encoding
            )

            runBlocking {
                databaseActor.saveChatConversation(conversation)
            }

            prefs.updateChatName(phoneNumber, contactName)
            LogUtils.d(null, TAG, "✅ Chat created: $phoneNumber")
        }
    }

    fun handleIncomingMessage(
        messageText0: String,
        isDecoded: Boolean = true,
        conversation: ChatConversation,
        transTimestamp: Long,
        timestamp: Long,
        usedScheme: String = "",
        usedEncoding: String = "",
        usedEncodingPassword: String,
        multiPartSize: Int = 1,
        decryptionNotes: String = "",
        logistics: String
    ): Boolean {
        // An SMS that asks to ring: not a message
        val verifiedBySisa = usedScheme == EncryptionMapper.ENCRYPTION_SISA &&
                !decryptionNotes.startsWith(EncryptionChecker.NOTE_UNREADABLE)
        if (CallManager.getInstance(context).handleIncoming(messageText0, verifiedBySisa, conversation.phoneNumber)) {
            return true
        }

        // An SMS that announces a file: not a message either
        val wakeSentAt = WakeSms.parse(messageText0)
        if (wakeSentAt != null) {
            // The search for lost SMS finds the old ones again
            if (verifiedBySisa && isNewWake(conversation.phoneNumber, wakeSentAt)) {
                ComingFiles.getInstance(context).onWake(conversation.phoneNumber, wakeSentAt)
            }
            return true
        }

        if (messageText0.startsWith("#FT|") || messageText0.startsWith("#FT-CTRL|")) {
            LogUtils.d(context, TAG, "📁 File transfer message intercepted")

            if (messageText0.startsWith("#FT-CTRL|") && messageText0.contains("|OFFER|")) {
                LogUtils.d(context, TAG, "📁 FT OFFER detected - adding pseudo waiting message")

                val parts = messageText0.split("|")
                if (parts.size >= 5) {
                    val transferId = parts[1]
                    val fileName = parts[3]

                    val pseudoMessageId = addPseudoWaitingMessage(conversation, fileName, messageText0)

                    if (pseudoMessageId > 0) {
                        val fileTransferManager = FileTransferManager.getInstance(context)
                        fileTransferManager.setChatManager(this)
                        fileTransferManager.registerPseudoMessageForTransfer(transferId, pseudoMessageId)
                        LogUtils.d(context, TAG, "✅ Created pseudo message: $pseudoMessageId for $fileName")
                    }
                }
            }

            val fileTransferManager = FileTransferManager.getInstance(context)
            fileTransferManager.setChatManager(this)
            fileTransferManager.ensureListeningForFileTransfers()

            val relayMessage = RelayMessage(
                text = messageText0,
                senderPhone = conversation.phoneNumber,
                timestamp = timestamp,
                roomId = ""
            )

            GlobalScope.launch(Dispatchers.IO) {
                fileTransferManager.processIncomingFTMessage(relayMessage)
            }

            return true
        }

        if (ChatActivity.isWebRtcSignal(messageText0)) {
            LogUtils.d(context, TAG, "📡 WebRTC signal intercepted from: ${conversation.phoneNumber}")

            val isOffer = messageText0.startsWith("#o|") ||
                    messageText0.contains("\"type\":\"offer\"") ||
                    (messageText0.startsWith("#FT|") && messageText0.contains("offer"))

            var pseudoMessageId: Long = -1L
            if (isOffer) {
                val fileName = extractFileNameFromSignal(messageText0) ?: "file"
                val transferId = extractTransferIdFromOffer(messageText0)
                pseudoMessageId = addPseudoWaitingMessage(conversation, fileName, messageText0)

                if (transferId != null && pseudoMessageId > 0) {
                    val fileTransferManager = FileTransferManager.getInstance(context)
                    fileTransferManager.setChatManager(this)
                    fileTransferManager.registerPseudoMessageForTransfer(transferId, pseudoMessageId)
                    LogUtils.d(context, TAG, "🔗 Registered transfer $transferId -> message $pseudoMessageId")
                }
            }

            val webrtcManager = FileTransferManagerWRAPPER.getInstance(context)
            runBlocking(Dispatchers.IO) {
                safeRunSuspend(context = context, tag = TAG) {
                    val initialized = webrtcManager.initializeIfNeeded()
                    if (!initialized) {
                        LogUtils.e(context, TAG, "❌ Failed to initialize WebRTC for signal")
                        if (pseudoMessageId > 0) {
                            updatePseudoMessageFailed(pseudoMessageId)
                        }
                        return@safeRunSuspend
                    }
                }
            }

            webrtcManager.handleSignalingMessage(
                conversation.phoneNumber,
                messageText0,
                pseudoMessageId
            )
            return true
        }

        if (ChatActivity.isWebRtcSignal(messageText0)) {
            LogUtils.d(context, TAG, "📡 WebRTC signal intercepted from: ${conversation.phoneNumber}")

            val isOffer = messageText0.startsWith("#o|") ||
                    messageText0.contains("\"type\":\"offer\"") ||
                    (messageText0.startsWith("#FT|") && messageText0.contains("offer"))

            var pseudoMessageId: Long = -1L
            if (isOffer) {
                val fileName = extractFileNameFromSignal(messageText0) ?: "file"
                val transferId = extractTransferIdFromOffer(messageText0)
                pseudoMessageId = addPseudoWaitingMessage(conversation, fileName, messageText0)

                if (transferId != null && pseudoMessageId > 0) {
                    registerPendingFileTransfer(transferId, pseudoMessageId)
                    LogUtils.d(context, TAG, "🔗 Registered transfer $transferId -> message $pseudoMessageId")
                }
            }

            val webrtcManager = FileTransferManagerWRAPPER.getInstance(context)
            runBlocking(Dispatchers.IO) {
                safeRunSuspend(context = context, tag = TAG) {
                    val initialized = webrtcManager.initializeIfNeeded()
                    if (!initialized) {
                        LogUtils.e(context, TAG, "❌ Failed to initialize WebRTC for signal")
                        if (pseudoMessageId > 0) {
                            updatePseudoMessageFailed(pseudoMessageId)
                        }
                        return@safeRunSuspend
                    }
                }
            }

            webrtcManager.handleSignalingMessage(
                conversation.phoneNumber,
                messageText0,
                pseudoMessageId
            )
            return true
        }

        if (isHandlingIncoming.get()) {
            LogUtils.w(context, TAG, "⚠️ Already handling incoming message, queueing...")
            Thread.sleep(100)
        }

        var messageText = messageText0

        synchronized(isHandlingIncoming) {
            safeRun(context = context, tag = TAG, defaultValue = false) {
                isHandlingIncoming.set(true)

                val senderName = conversation.contactName ?: conversation.phoneNumber
                LogUtils.d(context, TAG, "📱 SMS coming from: $senderName")
                LogUtils.d(context, TAG, "  Text: '${messageText0.take(50)}...'")
                LogUtils.d(context, TAG, "  isDecoded: $isDecoded")

                // An unreadable text can contain any character: it must not be taken for a receipt
                if (!decryptionNotes.startsWith(EncryptionChecker.NOTE_UNREADABLE) &&
                    SignalingManager.getInstance(context).isReceiptResponse(messageText0)) {
                    LogUtils.d(context, TAG, "📋 Received receipt response - processing and STOPPING")

                    if (messageText0.startsWith(SeenReceipts.SMS_PREFIX)) {
                        runBlocking { SeenReceipts.getInstance(context).onSeenBySms(conversation.id, messageText0) }
                        return@safeRun true
                    }

                    val receiptInfo = SignalingManager.getInstance(context).parseReceiptResponse(messageText0)
                    if (receiptInfo != null) {
                        val (messageId, timestamp, response) = receiptInfo
                        updateMessageWithReceiptStatus(messageId, response, timestamp)
                        LogUtils.d(context, TAG, "✅ Receipt processed for message $messageId")
                    }
                    return@safeRun true
                }

                val isUnreadable = decryptionNotes.startsWith(EncryptionChecker.NOTE_UNREADABLE)

                // SiSa chat, but this message was not verified by SiSa
                val isUnprotected = conversation.encryptionScheme == EncryptionMapper.ENCRYPTION_SISA &&
                        usedScheme != EncryptionMapper.ENCRYPTION_SISA

                if (usedEncoding != "" && usedScheme != EncryptionMapper.ENCRYPTION_SISA && !isUnprotected && !isUnreadable) {
                    messageText = addToMessageText(messageText,context.getString(R.string.MessageDefaultEncryptedTXT))
                }

                val prefs = SharedPreferencesManager.getInstance(context)
                val shouldHaveChat = prefs.useAllContacts ||
                        isTrustedNumber(context, conversation.phoneNumber, prefs.getActiveTrustedNumbers())

                if (!shouldHaveChat) {
                    LogUtils.w(context, TAG,
                        "⚠️ Attempted to create chat for untrusted sender: ${conversation.phoneNumber} - BLOCKED")
                    return@safeRun false
                }

                val isDefaultChatEncConfig = detectDefaultChatEncConfiguration(conversation)
                val messageIsDecoded = isDecoded && (isDefaultChatEncConfig || conversation.encryptionScheme == EncryptionMapper.ENCRYPTION_SCHEME_SISA)

                val encryptionIndicator = buildEncryptionIndicator(
                    EncryptionMapper.extractShortForEncrScheme(usedScheme),
                    usedScheme,
                    EncryptionMapper.extractShortForEncoding(usedEncoding),
                    usedEncodingPassword.isNotEmpty(),
                    usedEncoding,
                    multiPartSize
                )

                val metadata = mutableMapOf<String, String>()
                if (encryptionIndicator.isNotEmpty()) {
                    metadata["e_ind"] = encryptionIndicator
                }
                metadata["crr"] = logistics
                if (isUnprotected) {
                    metadata[ChatMessagesAdapter.UNPROTECTED_KEY] = "true"
                }
                if (isUnreadable) {
                    metadata[ChatMessagesAdapter.UNREADABLE_KEY] =
                        if (decryptionNotes == EncryptionChecker.NOTE_UNREADABLE_SISA) "sisa" else "true"
                }

                val message = ChatMessage(
                    conversationId = conversation.id,
                    text = messageText,
                    sender = conversation.phoneNumber,
                    senderName = senderName,
                    trans_timestamp = transTimestamp,
                    timestamp = timestamp,
                    isDecoded = messageIsDecoded,
                    metadata = metadata,
                )

                if (messageIsDecoded && isReceiptRequested(messageText)) {
                    LogUtils.d(context, TAG, "📋 Message requests decryption receipt")

                    val receiptRequestInfo = parseReceiptRequest(messageText0)
                    val transmittingMessageId = receiptRequestInfo?.first ?: conversation.id

                    message.text = if (receiptRequestInfo != null) {
                        messageText.take(messageText.length - receiptRequestInfo.second.length - 1)
                    } else {
                        messageText.dropLast(1)
                    }

                    val updatedMetadata = message.metadata?.toMutableMap() ?: mutableMapOf()
                    updatedMetadata["rr"] = "true"
                    if (receiptRequestInfo != null) updatedMetadata[SeenReceipts.KEY_SENDER_ID] = receiptRequestInfo.second
                    val updatedMessage = message.copy(metadata = updatedMetadata)

                    addMessageInChat(updatedMessage, conversation)

                    if (transmittingMessageId > 0) {
                        runBlocking {
                            sendDecryptionReceipt(
                                targetMessageId = transmittingMessageId,
                                receivedMessage = updatedMessage,
                                decryptionNotes = decryptionNotes,
                                localConversation = conversation
                            )
                        }
                    }

                    return@safeRun true
                }

                addMessageInChat(message, conversation)

                LogUtils.d(context, TAG,
                    "✅ Message saved: isDecoded=${message.isDecoded}, " +
                            "encoding=$usedEncoding, " +
                            "text='${message.text.take(30)}...'")

                return@safeRun true
            }
        }
        return false
    }

    private fun extractFileNameFromSignal(signal: String): String? {
        val ftPattern = Regex("""#FT\|[^|]*\|[^|]*\|([^|]+)""")
        ftPattern.find(signal)?.let {
            return it.groupValues[1]
        }

        val jsonPattern = Regex(""""name":"([^"]+)"""")
        jsonPattern.find(signal)?.let {
            return it.groupValues[1]
        }

        return null
    }

    private fun parseReceiptRequest(messageText: String): Pair<Long, String>? {
        val id = SignalingManager.getInstance(context).parseReceiptRequest(messageText)
        return id?.let { Pair(it, it.toString()) }
    }

    private fun updateMessageWithReceiptStatus(
        originalMessageId: Long,
        response: String,
        receiptTimestamp: Long
    ) {
        runBlocking {
            SignalingManager.getInstance(context).updateMessageReceiptStatus(
                originalMessageId, response, receiptTimestamp
            )
        }

        safeRun(context = context, tag = TAG) {
            val intent = Intent("${Constants.mainpackage}.MESSAGE_RECEIPT_UPDATED")
            intent.putExtra("message_id", originalMessageId)
            intent.putExtra("receipt_response", response)
            intent.putExtra("receipt_timestamp", receiptTimestamp)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                intent.setPackage(context.packageName)
            }
            context.sendBroadcast(intent)
            LogUtils.d(context, TAG, "📡 Receipt update broadcast sent for message $originalMessageId")
        }
    }

    private fun isTrustedNumber(context: Context, number: String,
                                trustedNumbers: Set<String>): Boolean {
        if (number.isBlank()) return false
        val normalizedNumber = PhoneUtils.normalizePhoneNumber(number)

        return trustedNumbers.any { trusted ->
            val normalizedTrusted = PhoneUtils.normalizePhoneNumber(trusted)
            normalizedNumber == normalizedTrusted ||
                    normalizedNumber.endsWith(normalizedTrusted) ||
                    normalizedTrusted.endsWith(normalizedNumber)
        }
    }

    fun updateChatEncryptionScheme(phoneNumber: String, encryptionScheme: String, encoding: String): Boolean {
        val normalizedNumber = PhoneUtils.normalizePhoneNumber(phoneNumber)

        LogUtils.d(context, TAG,
            "🔄 updateChatEncryptionScheme: '$phoneNumber' -> '$encryptionScheme'")

        return safeRun(context = context, tag = TAG, defaultValue = false) {
            val success = runBlocking {
                databaseActor.updateChatEncryptionScheme(normalizedNumber, encryptionScheme)
            }

            if (success) {
                sendChatUpdateBroadcast()
                LogUtils.d(context, TAG, "✅ Encryption scheme updated and broadcast sent")
            }

            success
        }
    }

    fun generateMessageId(): Long {
        return System.currentTimeMillis()
    }

    fun getAllMessagesForConversation(phoneNumber: String): List<ChatMessage> {
        LogUtils.w(context, TAG, "⚠️ getAllMessagesForConversation - USE WITH CARE!")

        return safeRun(context = context, tag = TAG, defaultValue = emptyList()) {
            val allMessages = runBlocking {
                databaseActor.getAllMessagesForConversation(phoneNumber)
            }

            LogUtils.d(context, TAG,
                "📊 getAllMessagesForConversation: ${allMessages.size} messages for: $phoneNumber")

            if (BuildConfig.DEBUG && allMessages.isNotEmpty()) {
                allMessages.take(3).forEachIndexed { index, message ->
                    LogUtils.d(context, TAG,
                        "  [$index] ID: ${message.id} " +
                                "Text: '${message.text.take(20)}...', " +
                                "Timestamp: ${Date(message.timestamp)}")
                }
            }

            allMessages.sortedBy { it.timestamp }
        }
    }

    fun getConversation(phoneNumber: String): ChatConversation? {
        return safeRun(context = context, tag = TAG, defaultValue = null) {
            LogUtils.d(context, TAG, "🔍🔍🔐 DEBUG getConversation START")
            LogUtils.d(context, TAG, "📱 Input phoneNumber: '$phoneNumber'")

            val normalizedNumber = PhoneUtils.normalizePhoneNumber(phoneNumber)
            val encryptedPhoneValue = AppCryptoManager.encrypt64Value(normalizedNumber)
            val encryptedPhoneKey = AppCryptoManager.encrypt64Key(normalizedNumber)

            LogUtils.d(context, TAG, "🔄 Search using hash...")

            val entityByHash = runBlocking(Dispatchers.IO) {
                DatabaseManager.getInstance(context).database.chatConversationDao()
                    .findByPhoneHash(encryptedPhoneKey)
            }

            if (entityByHash != null) {
                LogUtils.d(context, TAG, "✅ Conversation found via phone_hash")
                return@safeRun entityByHash.toDomain(context)
            }

            LogUtils.d(context, TAG, "🔄 Hash not found, search using trusted phone_number...")
            val entityByPhone = runBlocking(Dispatchers.IO) {
                DatabaseManager.getInstance(context).database.chatConversationDao()
                    .findByPhoneNumber(encryptedPhoneValue)
            }

            if (entityByPhone != null) {
                LogUtils.d(context, TAG, "✅ Conversation found via trusted phone_number")
                return@safeRun entityByPhone.toDomain(context)
            }

            LogUtils.e(context, TAG, "❌ Conversation not found")
            null
        }
    }

    fun getAllConversations(): List<ChatConversation> {
        return safeRun(context = context, tag = TAG, defaultValue = emptyList()) {
            runBlocking {
                databaseActor.getChatConversations()
            }
        }
    }

    fun markAsRead(phoneNumber: String) {
        Thread {
            safeRun(context = context, tag = TAG) {
                LogUtils.d(context, TAG, "📱 markAsRead for: $phoneNumber")

                val conversation = getConversation(phoneNumber)

                if (conversation != null) {
                    LogUtils.d(context, TAG, "  Conversation found, current unreadCount: ${conversation.unreadCount}")

                    if (conversation.unreadCount > 0) {
                        val updatedConversation = conversation.copy(unreadCount = 0)

                        runBlocking {
                            databaseActor.saveChatConversation(updatedConversation)
                        }

                        LogUtils.d(context, TAG, "✅ UnreadCount reset for: $phoneNumber")

                        sendChatUpdateBroadcast()
                    } else {
                        LogUtils.d(context, TAG, "ℹ️ No unread message to mark")
                    }
                } else {
                    LogUtils.w(context, TAG, "⚠️ Conversation not found for: $phoneNumber")
                }
            }
        }.start()
    }

    fun simulateSmsReception(
        encodedText: String,
        conversation: ChatConversation,
        timestamp: Long
    ): Boolean {
        LogUtils.d(context, TAG, "🔄 LOOPBACK: Simulating SMS reception for ${conversation.phoneNumber}")

        Thread.sleep(2000)

        return safeRun(context = context, tag = TAG, defaultValue = false) {
            val (messageWithoutTimestamp, transTimestamp) = extractTimestampFromPrefix(encodedText, conversation.encoding)

            val result = runBlocking(Dispatchers.IO) {
                CryptoManager.decodeMessage(
                    context,
                    messageWithoutTimestamp,
                    conversation.encryptionScheme,
                    conversation.encoding,
                    conversation.encodingPassword,
                    conversation.phoneNumber,
                    transTimestamp ?: timestamp
                )
            }

            if (result.success) {
                LogUtils.d(context, TAG,
                    "  Step 2 - Decryption successful: '${result.decoded.take(50)}...'")

                val handled = handleIncomingMessage(
                    messageText0 = result.decoded,
                    conversation = conversation,
                    transTimestamp = transTimestamp ?: -1,
                    timestamp = timestamp,
                    usedScheme = conversation.encryptionScheme,
                    usedEncoding = conversation.encoding,
                    usedEncodingPassword = conversation.encodingPassword,
                    isDecoded = result.scheme == EncryptionMapper.ENCRYPTION_SISA || result.encoding!=EncryptionMapper.ENCRYPTION_TEXT,
                    multiPartSize = 1,
                    decryptionNotes = "",
                    logistics = "X"
                )

                if (handled) {
                    LogUtils.d(context, TAG,
                        "✅ LOOPBACK: Message processed through all levels successfully")
                }

                handled
            } else {
                LogUtils.e(context, TAG,
                    "❌ LOOPBACK: Decryption failed for message")
                false
            }
        }
    }

    private fun extractTimestampFromPrefix(encodedMessage: String, usedEncoding: String): Pair<String, Long?> {
        if (!encodedMessage.startsWith(Constants.SMS_OBF_PREFIX)) {
            return Pair(encodedMessage, null)
        }

        val encodingBase = EncryptionMapper.extractEncodingBase(usedEncoding)
        val timestampWidth = BaseXXXUtils.SecondTimestamp.getTimestampWidthForSeconds(encodingBase)

        val isEncrypted = encodedMessage.length > 2 &&
                encodedMessage.substring(2).startsWith(EncryptionMapper.SISA_ENCR_PREFIX)
        val prefixLength = if (isEncrypted) {
            Constants.SMS_OBF_PREFIX.length + EncryptionMapper.SISA_ENCR_PREFIX.length
        } else {
            Constants.SMS_OBF_PREFIX.length
        }

        if (encodedMessage.length < prefixLength + timestampWidth + 1) {
            return Pair(encodedMessage, null)
        }

        val afterPrefix = encodedMessage.substring(prefixLength)
        val timestampPart = afterPrefix.take(timestampWidth)

        return safeRun(context = context, tag = TAG, defaultValue = Pair(encodedMessage, null)) {
            val timestamp = BaseXXXUtils.SecondTimestamp.decodeToLong(timestampPart, timestampWidth, encodingBase)
            val remainingMessage = encodedMessage.substring(0, prefixLength) +
                    afterPrefix.substring(timestampWidth + 1)
            Pair(remainingMessage, timestamp)
        }
    }

    fun sendMessage(context: Context, conversation: ChatConversation, text: String, messageid: Long): ChatMessage {
        var messageToReturn: ChatMessage? = null
        var finalLogistics = "S"

        val isWebRtcSignal = ChatActivity.isWebRtcSignal(text)

        if (isWebRtcSignal) {
            LogUtils.d(context, TAG, "📡 WebRTC signal detected - NOT saving to database, just sending SMS")
            LogUtils.d(context, TAG, "   Signal: ${text.take(50)}...")

            Thread {
                safeRun(context = context, tag = TAG) {
                    val scheme = conversation.encryptionScheme
                    val schemeToUse = scheme.ifEmpty { getGlobalDecodingScheme() }
                    val encoding = conversation.encoding
                    val encodingPassword = conversation.encodingPassword

                    val encodedText = if (schemeToUse == EncryptionMapper.ENCRYPTION_TEXT
                        && encoding == EncryptionMapper.ENCRYPTION_TEXT) {
                        text
                    } else {
                        if (schemeToUse.isNotEmpty() && schemeToUse != EncryptionMapper.ENCRYPTION_TEXT) {
                            encEncodeMessage(context, text, schemeToUse, encoding, encodingPassword, conversation.phoneNumber)
                        } else {
                            encodeOlnyMessage(context, text, encoding, encodingPassword, conversation.phoneNumber)
                        }
                    }

                    val isLoopbackMode = prefs.isSmsLoopbackMode() && BuildConfig.DEBUG

                    if (!prefs.pureSmsMode) {
                        val signalingManager = SignalingManager.getInstance(context)
                        val rawPhone = conversation.phoneNumber
                        val normalizedPhone = rawPhone.filter { it.isDigit() }
                        val isPeerInRoom = signalingManager.isPeerInRoom(rawPhone) ||
                                signalingManager.isPeerInRoom(normalizedPhone)

                        if (isPeerInRoom) {
                            val relaySuccess = runBlocking {
                                signalingManager.sendRelayMessage(normalizedPhone, encodedText)
                            }
                            if (relaySuccess) {
                                LogUtils.d(context, TAG, "✅ Relay message sent successfully")
                                return@safeRun
                            }
                        }
                    }

                    if (isLoopbackMode) {
                        Thread {
                            safeRun(context = context, tag = TAG) {
                                Thread.sleep(Constants.SMS_LOOPBACK_DELAY)
                                val updatedConversation = getConversation(conversation.phoneNumber) ?: conversation
                                simulateSmsReception(
                                    encodedText = encodedText,
                                    conversation = updatedConversation,
                                    timestamp = System.currentTimeMillis()
                                )
                            }
                        }.start()
                    } else {
                        SMSSender.sendSms(context, conversation.phoneNumber, encodedText)
                    }
                }
            }.start()

            return ChatMessage(
                id = -1,
                conversationId = conversation.id,
                text = "",
                sender = conversation.phoneNumber,
                isOutgoing = true,
                metadata = mapOf("crr" to "S"),
            )
        }

        return safeRun(context = context, tag = TAG, defaultValue = ChatMessage(
            id = generateMessageId(),
            text = text,
            sender = conversation.phoneNumber,
            isOutgoing = true,
            metadata = mapOf("crr" to "S"),
        )) {
            LogUtils.d(context, TAG, "✈️ sendMessage to: ${conversation.phoneNumber}")
            LogUtils.d(context, TAG, "   Text: '${text.take(30)}...'")
            LogUtils.d(context, TAG, "   Temp ID: $messageid")

            val scheme = conversation.encryptionScheme
            val schemeToUse = scheme.ifEmpty { getGlobalDecodingScheme() }
            val encoding = conversation.encoding
            val encodingPassword = conversation.encodingPassword

            val isDefaultChatEncConfig = detectDefaultChatEncConfiguration(conversation)
            val isDecoded = isDefaultChatEncConfig || conversation.encryptionScheme == EncryptionMapper.ENCRYPTION_SCHEME_SISA

            val metadata = outgoingMetadata(conversation)

            val newMessage = ChatMessage(
                id = messageid,
                conversationId = conversation.id,
                text = text,
                sender = conversation.phoneNumber,
                isDecoded = isDecoded,
                isOutgoing = true,
                metadata = metadata
            )

            val realMessageId = runBlocking {
                databaseActor.addMessageToConversation(conversation.phoneNumber, newMessage)
            }

            sendChatUpdateBroadcast()

            if (realMessageId <= 0) {
                LogUtils.e(context, TAG, "❌ Failed to save message to database")
                return@safeRun newMessage
            }

            messageToReturn = newMessage.copy(id = realMessageId, metadata = metadata)
            storeIdMapping(messageid, realMessageId)

            Thread {
                safeRun(context = context, tag = TAG) {
                    val shouldRequestReceipt = prefs.getRequestReceipts()
                    val textToSend = if (shouldRequestReceipt) {
                        "$text${EncryptionMapper.RECEIPT_REQUEST_MARKER}$realMessageId"
                    } else {
                        text
                    }

                    val encodedText = if (schemeToUse == EncryptionMapper.ENCRYPTION_TEXT
                        && encoding == EncryptionMapper.ENCRYPTION_TEXT) {
                        textToSend
                    } else {
                        if (schemeToUse.isNotEmpty() && schemeToUse != EncryptionMapper.ENCRYPTION_TEXT) {
                            encEncodeMessage(context, textToSend, schemeToUse, encoding, encodingPassword, conversation.phoneNumber)
                        } else {
                            encodeOlnyMessage(context, textToSend, encoding, encodingPassword, conversation.phoneNumber)
                        }
                    }

                    val isLoopbackMode = prefs.isSmsLoopbackMode() && BuildConfig.DEBUG
                    var sentViaRelay = false

                    if (!prefs.pureSmsMode) {
                        val signalingManager = SignalingManager.getInstance(context)
                        val rawPhone = conversation.phoneNumber
                        val normalizedPhone = rawPhone.filter { it.isDigit() }
                        val isPeerInRoom = signalingManager.isPeerInRoom(rawPhone) ||
                                signalingManager.isPeerInRoom(normalizedPhone)

                        if (isPeerInRoom) {
                            val relaySuccess = runBlocking {
                                signalingManager.sendRelayMessage(normalizedPhone, encodedText)
                            }
                            if (relaySuccess) {
                                sentViaRelay = true
                                finalLogistics = "R"
                                updateMessageLogistics(realMessageId, "R")
                                LogUtils.d(context, TAG, "✅ Relay message sent successfully")
                            }
                        }
                    }

                    if (!sentViaRelay) {
                        if (isLoopbackMode) {
                            Thread {
                                safeRun(context = context, tag = TAG) {
                                    Thread.sleep(Constants.SMS_LOOPBACK_DELAY)
                                    val updatedConversation = getConversation(conversation.phoneNumber) ?: conversation
                                    simulateSmsReception(
                                        encodedText = encodedText,
                                        conversation = updatedConversation,
                                        timestamp = System.currentTimeMillis()
                                    )
                                    runBlocking { databaseActor.markMessageAsSent(realMessageId) }
                                }
                            }.start()
                        } else {
                            SMSSender.sendSms(context, conversation.phoneNumber, encodedText)
                            runBlocking { databaseActor.markMessageAsSent(realMessageId) }
                        }
                    }
                }
            }.start()

            messageToReturn ?: newMessage
        }
    }

    private fun detectDefaultChatEncConfiguration(conversation: ChatConversation): Boolean =
        (conversation.encryptionScheme == EncryptionMapper.ENCRYPTION_TEXT
                || conversation.encryptionScheme.isEmpty()) &&
                conversation.encoding == EncryptionMapper.ENCODING_BASE256 &&
                conversation.encodingPassword.isNullOrEmpty()

    private fun updateSmsMessageStatus(phoneNumber: String, message: ChatMessage, isSent: Boolean) {
        Thread {
            safeRun(context = context, tag = TAG) {
                LogUtils.d(context, TAG,
                    "📝 Updating message status: ID=${message.id}, isSent=$isSent")

                val conversation = getConversation(phoneNumber)
                conversation?.let { conv ->

                    val messageToUpdate = if (message.id > 0 && message.id < 1000000000000) {
                        runBlocking {
                            databaseActor.findMessageById(message.id)
                        }
                    } else {
                        conv.messages.lastOrNull {
                            it.isOutgoing &&
                                    it.text == message.text &&
                                    Math.abs(it.timestamp - message.timestamp) < 5000 &&
                                    !it.isYMessage
                        }
                    }

                    if (messageToUpdate != null) {
                        val updatedMessage = messageToUpdate.copy(
                            isSent = isSent,
                            timestamp = System.currentTimeMillis()
                        )

                        val success = runBlocking {
                            databaseActor.addMessageToConversation(phoneNumber, updatedMessage) > 0
                        }

                        if (success) {
                            LogUtils.d(context, TAG,
                                "✅ SMS state updated for message ${messageToUpdate.id}: isSent=$isSent")

                            if (message.id != messageToUpdate.id) {
                                storeIdMapping(message.id, messageToUpdate.id)
                            }

                            sendChatUpdateBroadcast()
                        } else {
                            LogUtils.e(context, TAG, "❌ Failed to update message status")
                        }
                    } else {
                        LogUtils.w(context, TAG,
                            "⚠️ Message not found for status update. ID: ${message.id}, Text: ${message.text.take(20)}...")
                    }
                }
            }
        }.start()
    }

    fun getEncryptionSchemeForChat(phoneNumber: String): String {
        val normalizedNumber = PhoneUtils.normalizePhoneNumber(phoneNumber)
        return getAllConversations()
            .find { it.phoneNumber == normalizedNumber }
            ?.encryptionScheme ?: ""
    }

    fun setEncryptionSchemeForChat(phoneNumber: String, encryptionScheme: String) {
        runBlocking {
            safeRun(context = context, tag = TAG) {
                val databaseActor = DatabaseActor.getInstance(context)
                databaseActor.updateChatEncryptionScheme(phoneNumber, encryptionScheme)
                LogUtils.d(context, TAG, "✅ Encryption scheme saved in DB: $encryptionScheme")
            }
        }
    }

    fun setEncodingSchemeAndPasswordForChat(conversation: ChatConversation, encodingScheme: String, encodingPassword: String) {
        runBlocking {
            safeRun(context = context, tag = TAG) {
                val databaseActor = DatabaseActor.getInstance(context)
                val success = databaseActor.updateChatEncodingScheme(conversation.phoneNumber, encodingScheme, encodingPassword)

                if (success) {
                    LogUtils.d(context, TAG,
                        "✅ Encoding scheme/pw saved in DB: $encodingScheme")
                    conversation.let { conv ->
                        val updatedConv = conv.copy(
                            encoding = encodingScheme,
                            encodingPassword = encodingPassword
                        )
                    }
                }
            }
        }
    }

    fun getContactNameFromPhone(phoneNumber: String): String? {
        return safeRun(context = context, tag = TAG, defaultValue = null) {
            val conversation = getConversation(phoneNumber)
            if (conversation?.contactName != null && conversation.contactName != phoneNumber) {
                return@safeRun conversation.contactName
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                if (context.checkSelfPermission(Manifest.permission.READ_CONTACTS)
                    == PackageManager.PERMISSION_GRANTED) {

                    val cursor = context.contentResolver.query(
                        ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                        arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME),
                        "${ContactsContract.CommonDataKinds.Phone.NUMBER} = ?",
                        arrayOf(phoneNumber),
                        null
                    )

                    cursor?.use {
                        if (it.moveToFirst()) {
                            val name = it.getString(0)
                            if (!name.isNullOrEmpty()) {
                                return@safeRun name
                            }
                        }
                    }
                }
            }

            null
        }
    }

    fun saveConversations(conversations: List<ChatConversation>) {
        Thread {
            conversations.forEach { conversation ->
                safeRun(context = context, tag = TAG) {
                    runBlocking {
                        databaseActor.saveChatConversation(conversation)
                    }
                }
            }
            LogUtils.d(context, TAG, "✅ ${conversations.size} saved conversations")
        }.start()
    }

    private fun getGlobalDecodingScheme(): String {
        return safeRun(context = context, tag = TAG, defaultValue = EncryptionMapper.ENCODING_BASE256) {
            val scheme = runBlocking {
                databaseActor.getSetting("decoding_scheme", EncryptionMapper.ENCODING_BASE256)
            }
            LogUtils.d(context, TAG,
                "🌍 Global scheme from DB: $scheme")
            scheme
        }
    }

    fun updateChatName(phoneNumber: String, newName: String) {
        Thread {
            safeRun(context = context, tag = TAG) {
                val conversation = getConversation(phoneNumber)
                conversation?.let {
                    val updated = it.copy(contactName = newName)
                    runBlocking {
                        databaseActor.saveChatConversation(updated)
                    }
                }
            }
        }.start()
    }

    private fun updateConversationLastMessage(phoneNumber: String, message: ChatMessage) {
        safeRun(context = context, tag = TAG) {
            val conversation = getConversation(phoneNumber)

            if (conversation != null) {
                val updatedConversation = conversation.copy(
                    lastMessage = message.text,
                    lastTimestamp = message.timestamp
                )

                runBlocking {
                    databaseActor.saveChatConversation(updatedConversation)
                }
            }
        }
    }

    private fun isReceiptRequested(messageText: String): Boolean {
        return SignalingManager.getInstance(context).isReceiptRequested(messageText) &&
                !isReceiptResponse(messageText)
    }

    private suspend fun hasReceiptAlreadySent(messageId: Long): Boolean {
        // Room must never be used on the main thread
        return withContext<Boolean>(Dispatchers.IO) {
            safeRun(context = context, tag = TAG, defaultValue = false) {
                val databaseManager = DatabaseManager.getInstance(context)
                val entity = databaseManager.database.chatMessageDao().findById(messageId)

                if (entity != null) {
                    val message = entity.toDomain(context)
                    message.metadata?.get("receipt_sent") == "true"
                } else {
                    false
                }
            }
        }
    }

    private fun isReceiptResponse(messageText: String): Boolean {
        return SignalingManager.getInstance(context).isReceiptResponse(messageText)
    }

    suspend fun getConversationById(conversationId: Long): ChatConversation? {
        // Room must never be used on the main thread
        return withContext<ChatConversation?>(Dispatchers.IO) {
            safeRun(context = context, tag = TAG, defaultValue = null) {
                LogUtils.d(context, TAG, "🔍 Getting conversation by ID: $conversationId")

                val databaseManager = DatabaseManager.getInstance(context)
                val entity = databaseManager.database.chatConversationDao()
                    .findById(conversationId)

                entity?.toDomain(context)
            }
        }
    }

    @Synchronized
    private fun isNewWake(phoneNumber: String, sentAt: Long): Boolean {
        // Not more than one day old: it would only confuse
        if (System.currentTimeMillis() - sentAt > 24 * 60 * 60_000L) return false
        val store = context.getSharedPreferences("wake_requests", Context.MODE_PRIVATE)
        if (sentAt <= store.getLong(phoneNumber, 0L)) return false
        store.edit().putLong(phoneNumber, sentAt).apply()
        return true
    }

    /** Encoded like the other receipts. See SeenReceipts. */
    fun sendSeenSms(phoneNumber: String, text: String): Boolean = safeRun(context = context, tag = TAG, defaultValue = false) {
        val conversation = getConversation(phoneNumber) ?: return@safeRun false
        val encoded = encodeOlnyMessage(context, text, EncryptionMapper.ENCODING_BASE256, "", conversation.phoneNumber)
        if (SharedPreferencesManager.getInstance(context).isSmsLoopbackMode() && BuildConfig.DEBUG) {
            simulateSmsReception(encoded, conversation, System.currentTimeMillis())
        } else {
            SMSSender.sendSms(context, conversation.phoneNumber, encoded)
        }
        true
    }

    private suspend fun sendDecryptionReceipt(
        targetMessageId: Long,
        receivedMessage: ChatMessage?,
        localConversation: ChatConversation,
        decryptionNotes: String = ""
    ) {
        safeRun(context = context, tag = TAG) {
            val prefs = SharedPreferencesManager.getInstance(context)

            if (!prefs.getAllowSendingReceipts()) {
                LogUtils.d(context, TAG, "⏭️ Sending receipts disabled, skipping")
                return@safeRun
            }

            if (hasReceiptAlreadySent(targetMessageId)) {
                LogUtils.d(context, TAG, "⏭️ Receipt already sent for message $targetMessageId, skipping")
                return@safeRun
            }

            LogUtils.d(context, TAG,
                "📨 Sending decryption receipt for message ${targetMessageId} in chat ${localConversation.id}")

            val response = when {
                localConversation.encryptionScheme == EncryptionMapper.ENCRYPTION_SISA -> "OK"
                localConversation.encoding == EncryptionMapper.DEFAULT_ENCODING -> "OK"
                else -> "NOK"
            }
            val timestamp = System.currentTimeMillis()
            val receiptText = "${EncryptionMapper.RECEIPT_RESPONSE_PREFIX}${targetMessageId},$timestamp,$response"

            val encodedDecryptionReceiptText = encodeOlnyMessage(
                context, receiptText, EncryptionMapper.ENCODING_BASE256,
                "", localConversation.phoneNumber
            )

            var sentViaRelay = false
            if (!prefs.pureSmsMode) {
                val signalingManager = SignalingManager.getInstance(context)
                val rawPhone = localConversation.phoneNumber
                val normalizedPhone = rawPhone.filter { it.isDigit() }

                LogUtils.d(context, TAG,
                    "📡 Checking relay for receipt - rawPhone: $rawPhone, normalizedPhone: $normalizedPhone")
                LogUtils.d(context, TAG,
                    "📡 Peer in room: ${signalingManager.isPeerInRoom(normalizedPhone)}")
                LogUtils.d(context, TAG,
                    "📡 All peers in rooms: ${signalingManager.getPeerList()}")

                if (signalingManager.isPeerInRoom(normalizedPhone)) {
                    LogUtils.d(context, TAG, "📡 Sending receipt via relay")

                    val relaySuccess = signalingManager.sendRelayMessage(normalizedPhone, encodedDecryptionReceiptText)

                    if (relaySuccess) {
                        sentViaRelay = true
                        LogUtils.d(context, TAG, "✅ Receipt sent via relay successfully")
                    } else {
                        LogUtils.w(context, TAG, "⚠️ Relay send failed for receipt, falling back to SMS")
                    }
                } else {
                    LogUtils.d(context, TAG, "📡 Peer not in relay room, sending receipt via SMS")
                }
            }

            if (!sentViaRelay) {
                val isLoopbackMode = prefs.isSmsLoopbackMode() && BuildConfig.DEBUG

                if (isLoopbackMode) {
                    Thread {
                        safeRun(context = context, tag = TAG) {
                            Thread.sleep(Constants.SMS_LOOPBACK_DELAY)
                            simulateSmsReception(
                                encodedText = encodedDecryptionReceiptText,
                                conversation = localConversation,
                                timestamp = System.currentTimeMillis()
                            )
                        }
                    }.start()
                } else {
                    SMSSender.sendSms(context, localConversation.phoneNumber, encodedDecryptionReceiptText)
                    LogUtils.d(context, TAG, "📱 Receipt sent via SMS")
                }
            }

            if (receivedMessage != null) {
                markReceiptSent(receivedMessage, localConversation)
            }

            LogUtils.d(context, TAG,
                "✅ Decryption receipt sent for transmitting message ${targetMessageId} via ${if (sentViaRelay) "RELAY" else "SMS"}")
        }
    }

    private suspend fun markReceiptSent(message: ChatMessage, conversation: ChatConversation) {
        // Room must never be used on the main thread
        withContext<Unit>(Dispatchers.IO) {
            safeRun(context = context, tag = TAG) {
                LogUtils.d(context, TAG, "📝 Marking receipt as sent for message ${message.id}")

                val databaseManager = DatabaseManager.getInstance(context)

                val existingEntity = databaseManager.database.chatMessageDao().findById(message.id)

                // Metadata not readable now must not be overwritten: the key of a file may be there
                val isReadable = message.metadata != null || existingEntity?.metadataJson.isNullOrEmpty()
                if (existingEntity != null && isReadable) {
                    val existingMetadata = message.metadata?.toMutableMap() ?: mutableMapOf()
                    existingMetadata["rs"] = "true"
                    existingMetadata["rst"] = System.currentTimeMillis().toString()

                    val updatedMessage = message.copy(metadata = existingMetadata)

                    val updatedEntity = ChatMessageEntity.fromDomain(updatedMessage, existingEntity.conversationId, context)

                    databaseManager.database.chatMessageDao().update(updatedEntity)

                    LogUtils.d(context, TAG, "✅ Message ${message.id} updated with receipt sent status")
                }
            }
        }
    }

    private fun storeIdMapping(tempId: Long, realId: Long) {
        synchronized(mapLock) {
            tempIdToRealIdMap[tempId] = realId

            val cutoffTime = System.currentTimeMillis() - 5 * 60 * 1000
            tempIdToRealIdMap.entries.removeAll {
                it.key < cutoffTime
            }
            if (tempIdToRealIdMap.size > 100) {
                val entriesToKeep = tempIdToRealIdMap.entries
                    .sortedByDescending { it.key }
                    .take(100)
                tempIdToRealIdMap.clear()
                entriesToKeep.forEach { (tempId, realId) ->
                    tempIdToRealIdMap[tempId] = realId
                }
            }
        }
    }

    fun getMessageReceiptStatus(messageId: Long): Triple<String?, Long?, String?>? {
        return safeRun(context = context, tag = TAG, defaultValue = null) {
            val databaseManager = DatabaseManager.getInstance(context)
            val messageEntity = databaseManager.database.chatMessageDao().findById(messageId)

            if (messageEntity != null) {
                val message = messageEntity.toDomain(context)
                val metadata = message.metadata

                if (metadata != null && metadata["rr"] == "true") {
                    val status = metadata["rres"]
                    val timestamp = metadata["rrt"]?.toLongOrNull()
                    Triple(status, timestamp, message.text)
                } else {
                    null
                }
            } else {
                null
            }
        }
    }

    private fun updateMessageLogistics(messageId: Long, logistics: String) {
        safeRun(context = context, tag = TAG) {
            runBlocking { DatabaseActor.metadataLock.withLock { writeLogistics(messageId, logistics) } }
        }
    }

    private fun writeLogistics(messageId: Long, logistics: String) {
        safeRun(context = context, tag = TAG) {
            val databaseManager = DatabaseManager.getInstance(context)
            val messageEntity = databaseManager.database.chatMessageDao().findById(messageId)

            if (messageEntity != null) {
                val message = messageEntity.toDomain(context)
                val existingMetadata = message.metadata?.toMutableMap() ?: mutableMapOf()
                existingMetadata["crr"] = logistics

                val metadataJson = Gson().toJson(existingMetadata)
                val encryptedMetadataJson = EncryptionVerifier.encryptAndVerify(
                    metadataJson, "metadataJson", "ChatMessage", context,
                    conversationId = messageEntity.conversationId
                )

                val db = databaseManager.database.openHelper.writableDatabase
                db.execSQL(
                    "UPDATE chat_messages SET metadata_json = ?, updated_at = ? WHERE id = ?",
                    arrayOf(encryptedMetadataJson, System.currentTimeMillis(), messageId)
                )

                LogUtils.d(context, TAG, "✅ Updated message $messageId logistics to: $logistics")

                sendChatUpdateBroadcast()
            }
        }
    }

    private fun addToMessageText(messageText: String, extratxt: String): String {
        var text = ""
        val separatorIndex = messageText.indexOf(EncryptionMapper.RECEIPT_REQUEST_MARKER)

        if (separatorIndex != -1) {
            val beforeSeparator = messageText.substring(0, separatorIndex)
            val afterSeparator = messageText.substring(separatorIndex)
            text = beforeSeparator + "\n\n" + extratxt + afterSeparator
        } else {
            text += "\n\n" + extratxt
        }

        return text
    }

    // In ChatManager.kt - replace the replacePseudoWithFileMessage function

    fun replacePseudoWithFileMessage(
        pseudoMessageId: Long,
        conversation: ChatConversation,
        fileName: String,
        fileSize: Long,
        fileId: String,
        userMessage0: String?,
        filePath: String? = null,
        isAudio: Boolean = false,
        privacyLevel: Int = 0,
        fileKey: String? = null
    ): Boolean {
        synchronized(messageLock) {
            return safeRun(context = context, tag = TAG, defaultValue = false) {
                LogUtils.d(context, TAG, "📁 Replacing pseudo message $pseudoMessageId with file message")
                LogUtils.d(context, TAG, "   userMessage0: '$userMessage0'")
                LogUtils.d(context, TAG, "   isAudio: $isAudio")

                val sizeFormatted = formatFileSize(fileSize)
                var userMessage = userMessage0 ?: ""

                val isAudioFile = isAudio || isAudioFile(fileName)
                val isImage = isImageFile(fileName)

                // ✅ Define finalText based on file type
                val finalText = if (isImage) {
                    val baseText = context.getString(R.string.file_received) + ":\n\n 🔗[$fileId] $fileName ($sizeFormatted)\n\n" + context.getString(R.string.tap_to_open_file)
                    if (userMessage.isNotEmpty()) {
                        "$userMessage\n\n$baseText"
                    } else {
                        baseText
                    }
                } else {
                    val baseText = context.getString(R.string.file_received) + ":\n\n 🔗[$fileId] $fileName ($sizeFormatted)\n\n" + context.getString(R.string.tap_to_open_file)
                    if (userMessage.isNotEmpty()) {
                        "$userMessage\n\n$baseText"
                    } else {
                        baseText
                    }
                }

                val metadata = mutableMapOf<String, String>()
                metadata["type"] = "file_transfer"
                metadata["file_id"] = fileId
                metadata["file_name"] = fileName
                metadata["file_size"] = fileSize.toString()
                metadata["status"] = "complete"
                metadata["is_audio"] = isAudioFile.toString()
                metadata["is_image"] = isImage.toString()
                metadata["privacy_level"] = privacyLevel.toString()

                // ✅ CRITICAL: Store comment in metadata for audio messages
                if (userMessage.isNotEmpty()) {
                    metadata["comment"] = userMessage
                    metadata["has_comment"] = "true"
                    LogUtils.d(context, TAG, "📨 Stored comment in metadata: '$userMessage'")
                }

                metadata["e_ind"] = buildEncryptionIndicator(
                    EncryptionMapper.extractShortForEncrScheme(conversation.encryptionScheme),
                    conversation.encryptionScheme,
                    EncryptionMapper.extractShortForEncoding(conversation.encoding),
                    conversation.encodingPassword.isNotEmpty(),
                    conversation.encoding
                )
                if (fileKey != null) metadata["file_key"] = fileKey
                if (filePath != null) {
                    if (isImage) {
                        metadata["file_path"] = filePath
                    } else if (isAudioFile) {
                        metadata["audio_path"] = filePath
                    } else {
                        metadata["file_path"] = filePath
                    }
                }

                val fileMessage = ChatMessage(
                    id = 0,
                    conversationId = conversation.id,
                    text = finalText,
                    sender = conversation.phoneNumber,
                    senderName = conversation.contactName ?: conversation.phoneNumber,
                    trans_timestamp = System.currentTimeMillis(),
                    timestamp = System.currentTimeMillis(),
                    isDecoded = true,
                    isOutgoing = false,
                    metadata = metadata
                )

                val success = runBlocking {
                    if (pseudoMessageId > 0) databaseActor.deleteMessageById(pseudoMessageId)
                    val newId = databaseActor.addMessageToConversation(conversation.phoneNumber, fileMessage)

                    if (newId > 0) {
                        sendChatUpdateBroadcast()
                        LogUtils.d(context, TAG, "✅ Replaced with file message (ID: $newId) text: $finalText, comment: '$userMessage'")
                        return@runBlocking true
                    }
                    return@runBlocking false
                }
                success
            }
        }
    }

    private fun isImageFile(fileName: String): Boolean {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return ext in listOf("jpg", "jpeg", "png", "gif", "webp", "bmp")
    }

    fun isAudioFile(fileName: String): Boolean {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return ext in listOf("wav", "mp3", "m4a", "aac", "flac", "ogg", "opus", "amr", "3gp", "wma") ||
                ext == "mp4" && !ChatMessageView.isVideoName(fileName)
    }

    fun updateMessageMetadata(messageId: Long, metadata: Map<String, String>) {
        GlobalScope.launch(Dispatchers.IO) {
            safeRun(context = context, tag = TAG) {
                databaseActor.updateMessageMetadata(messageId,metadata)
            }
        }
    }

    private fun getMimeType(fileName: String): String {
        val extension = fileName.substringAfterLast('.', "").lowercase()
        return when (extension) {
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "pdf" -> "application/pdf"
            "mp4" -> "video/mp4"
            "mp3" -> "audio/mpeg"
            "doc" -> "application/msword"
            "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
            "txt" -> "text/plain"
            "zip" -> "application/zip"
            else -> "application/octet-stream"
        }
    }

    private val fileReferences = mutableMapOf<Long, FileReference>()

    data class FileReference(
        val fileId: String,
        val fileName: String,
        val filePath: String
    )

    private fun storeFileReference(messageId: Long, filePath: String, fileName: String) {
        fileReferences[messageId] = FileReference(
            fileId = filePath,
            fileName = fileName,
            filePath = filePath
        )
    }

    fun addPseudoWaitingMessage(
        conversation: ChatConversation,
        fileName: String,
        signalMessage: String
    ): Long {
        synchronized(messageLock) {
            return safeRun(context = context, tag = TAG, defaultValue = -1L) {
                LogUtils.d(context, TAG, "⏳ Adding pseudo waiting message for: $fileName")

                val metadata = mutableMapOf<String, String>()
                metadata["type"] = "webrtc_pseudo"
                metadata["status"] = "waiting"
                metadata["file_name"] = fileName

                val isSisaEncrypted = conversation.encryptionScheme == EncryptionMapper.ENCRYPTION_SISA

                val waitingText = if (isSisaEncrypted) {
                    context.getString(R.string.receiving_encrypted_file) +": $fileName\n"+context.getString(R.string.waiting_for_secure_transfer)
                } else {
                    context.getString(R.string.receiving_file) +": $fileName\n"+context.getString(R.string.waiting_for_transfer)
                }

                val pseudoMessage = ChatMessage(
                    id = 0,
                    conversationId = conversation.id,
                    text = waitingText,
                    sender = conversation.phoneNumber,
                    senderName = conversation.contactName ?: conversation.phoneNumber,
                    trans_timestamp = System.currentTimeMillis(),
                    timestamp = System.currentTimeMillis(),
                    isDecoded = true,
                    isOutgoing = false,
                    metadata = metadata
                )

                val realId = runBlocking {
                    databaseActor.addMessageToConversation(conversation.phoneNumber, pseudoMessage)
                }

                if (realId > 0) {
                    storeIdMapping(0, realId)
                    sendChatUpdateBroadcast()
                    LogUtils.d(context, TAG, "✅ Pseudo message added with ID: $realId")
                    return@safeRun realId
                }
                -1L
            }
        }
    }

    /** The sender has cancelled: the message "file arriving" disappears, without a trace in the list of the chats */
    suspend fun withdrawMessage(messageId: Long) {
        databaseActor.withdrawMessage(messageId)
        sendChatUpdateBroadcast()
    }

    /** The message "file arriving" becomes "file incomplete": there is nothing to open */
    suspend fun markFileIncomplete(pseudoMessageId: Long, missing: Int, total: Int) {
        databaseActor.updateMessageMetadata(pseudoMessageId, mapOf(
            "status" to "incomplete",
            "missing_chunks" to missing.toString(),
            "total_chunks" to total.toString()
        ))
        sendChatUpdateBroadcast()
    }

    fun updatePseudoMessageFailed(pseudoMessageId: Long) {
        runBlocking(Dispatchers.IO) {
            safeRun(context = context, tag = TAG) {
                val messageEntity = DatabaseManager.getInstance(context).database.chatMessageDao().findById(pseudoMessageId)
                if (messageEntity != null) {
                    val message = messageEntity.toDomain(context)
                    val existingMetadata = message.metadata?.toMutableMap() ?: mutableMapOf()
                    existingMetadata["status"] = "failed"

                    val updatedMessage = message.copy(
                        text = "📁 File transfer failed\n❌ Unable to receive file",
                        metadata = existingMetadata
                    )

                    databaseActor.addMessageToConversation(message.sender, updatedMessage)
                    sendChatUpdateBroadcast()
                    LogUtils.d(context, TAG, "✅ Pseudo message marked as failed")
                }
            }
        }
    }

    private fun formatFileSize(size: Long): String {
        return when {
            size >= 1024 * 1024 -> String.format("%.1f MB", size / (1024.0 * 1024.0))
            size >= 1024 -> "${size / 1024} KB"
            else -> "$size B"
        }
    }

    fun registerPendingFileTransfer(transferId: String, pseudoMessageId: Long) {
        synchronized(transferIdToPseudoMessageMap) {
            transferIdToPseudoMessageMap[transferId] = pseudoMessageId
            LogUtils.d(context, TAG, "📝 Registered transfer $transferId -> message $pseudoMessageId")
        }
    }

    fun extractTransferIdFromOffer(signal: String): String? {
        val ftPattern = Regex("""#FT\|([^|]+)\|""")
        ftPattern.find(signal)?.let {
            return it.groupValues[1]
        }

        val jsonPattern = Regex(""""transferId":"([^"]+)"""")
        jsonPattern.find(signal)?.let {
            return it.groupValues[1]
        }

        return null
    }





} // class

/////////////////////////////////////////////////////////////

fun cleanupIndicator(message: String): String {
    val prologEndIndex = message.indexOf("] ")
    return if (prologEndIndex != -1) {
        message.substring(prologEndIndex + 2)
    } else {
        message
    }
}

fun encIndicatorWithText(
    schemeAbbr: String?,
    schemeToUse: String?,
    shortEncoding: String,
    hasEncodingPassword: Boolean,
    text: String,
    encoding: String,
    multiPartSize: Int = 1
): String {

    var sEncoding = if (hasEncodingPassword) shortEncoding+'p' else shortEncoding
    val msgDisplayText =
        if (schemeAbbr?.isNotEmpty() == true && schemeToUse != EncryptionMapper.ENCRYPTION_TEXT)
            "[${schemeAbbr.take(1)}@$sEncoding] $text"
        else {
            "[@$sEncoding] $text"
        }
    return msgDisplayText
}
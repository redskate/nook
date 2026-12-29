package solutions.semweb.nook.sms

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.os.Build
import android.provider.Telephony
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import solutions.semweb.nook.ChatMessage
import solutions.semweb.nook.Constants
import solutions.semweb.nook.LogUtils
import solutions.semweb.nook.PhoneUtils
import solutions.semweb.nook.R
import solutions.semweb.nook.SharedPreferencesManager
import solutions.semweb.nook.chat.ChatManager
import solutions.semweb.nook.chat.PositionText
import solutions.semweb.nook.crypto.EncryptionChecker
import solutions.semweb.nook.crypto.EncryptionMapper
import solutions.semweb.nook.data.database.DatabaseActor
import solutions.semweb.nook.safeRun
import solutions.semweb.nook.safeRunSuspend
import java.util.Collections
import java.util.Date
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * Scanner to recover SMS not received and possibly to decrypt
 * Same methods as in SMSReceiver.kt
 * NB: To scan and import an SMS and decrypt it properly
 * the user understands that the Encoding/Encrypting
 * parameters in the same chat should not have changed,
 * otherwise no successful decryption/decoding might happen.
 *
 * NB: Multipart SMS are scrambled by carrier-specific quirks and Android quirks;
 * they need to be read only after they are reassembled in Android database
 * so, on multipart SMS messages, we wait 1 minute and then delegate rescanning in order
 * to let Android do the work which will fit 100% for all androids OS and carriers.
 */

class SmsScanner(private val context: Context) {

    private val prefs = SharedPreferencesManager.getInstance(context)
    private val chatManager = ChatManager(context)

    companion object {
        private val scanningLock = Any()
        private val isScanning = AtomicBoolean(false)
        private val isCatchingUp = AtomicBoolean(false)
        private const val FIRST_RUN_HOURS = 7 * 24
        private const val MIN_CATCHUP_HOURS = 6
        private const val MAX_CATCHUP_HOURS = 30 * 24
        /** Fixed look-back for AUTOMATIC catch-up, and the tombstone horizon (2 days). */
        const val CATCHUP_DAYS = 2
        const val CATCHUP_HOURS = CATCHUP_DAYS * 24
        const val TAG = "SmsScanner"
    }

    data class ScanResult(
        var processed: Int = 0,
        var decrypted: Int = 0,
        var plaintext: Int = 0,
        var errors: Int = 0,
        var alreadyExist: Int = 0,
        var skippedUntrusted: Int = 0,
        var multipartRecovered: Int = 0,
        var totalScanned: Int = 0,
        var error: String? = null,
        var existingMessages: List<ChatMessage> = emptyList()
    )

    private fun querySmsSince(sinceTime: Long): Cursor? {
        return safeRun(TAG, context, defaultValue=null) {
            val contentResolver: ContentResolver = context.contentResolver
            val uri = Telephony.Sms.CONTENT_URI

            val projection = arrayOf(
                Telephony.Sms._ID,
                Telephony.Sms.ADDRESS,
                Telephony.Sms.BODY,
                Telephony.Sms.DATE,
                Telephony.Sms.TYPE,
                Telephony.Sms.SEEN,
                Telephony.Sms.READ
            )

            // Just SMS received after the specified dates for the trusted contacts.
            val selection = "${Telephony.Sms.DATE} >= ? AND ${Telephony.Sms.TYPE} = 1"
            val selectionArgs = arrayOf(sinceTime.toString())
            val sortOrder = "${Telephony.Sms.DATE} DESC"

            contentResolver.query(uri, projection, selection, selectionArgs, sortOrder)
        }
    }

    private fun extractSmsFromCursor(cursor: Cursor): SmsData {
        val id = cursor.getLong(cursor.getColumnIndexOrThrow(Telephony.Sms._ID))
        val address = cursor.getString(cursor.getColumnIndexOrThrow(Telephony.Sms.ADDRESS)) ?: ""
        val body = cursor.getString(cursor.getColumnIndexOrThrow(Telephony.Sms.BODY)) ?: ""
        val date = cursor.getLong(cursor.getColumnIndexOrThrow(Telephony.Sms.DATE))
        val type = cursor.getInt(cursor.getColumnIndexOrThrow(Telephony.Sms.TYPE))
        val seen = cursor.getInt(cursor.getColumnIndexOrThrow(Telephony.Sms.SEEN)) == 1
        val read = cursor.getInt(cursor.getColumnIndexOrThrow(Telephony.Sms.READ)) == 1

        return SmsData(id, address, body, date, type, seen, read)
    }


    private fun markSmsAsProcessed(smsId: Long) {
        val processedIds = prefs.getStringSet("processed_sms_ids", emptySet()).toMutableSet()
        processedIds.add(smsId.toString())
        prefs.putStringSet("processed_sms_ids", processedIds)
    }

    private fun isTrustedNumber(number: String, trustedNumbers: Set<String>): Boolean {
        val normalizedNumber = PhoneUtils.normalizePhoneNumber(number)
        return trustedNumbers.any { trusted ->
            val normalizedTrusted = PhoneUtils.normalizePhoneNumber(trusted)
            normalizedNumber == normalizedTrusted ||
                    normalizedNumber.endsWith(normalizedTrusted) ||
                    normalizedTrusted.endsWith(normalizedNumber)
        }
    }

    /**
     * Check if sender should be processed (same logic as SMSReceiver)
     */
    private fun shouldProcessSender(sender: String): Boolean {
        return prefs.useAllContacts ||
                isTrustedNumber(sender, prefs.getActiveTrustedNumbers())
    }

    fun scanMissingSmsForContact(
        phoneNumber: String,
        hoursBack: Int = 24
    ): ScanResult {
        LogUtils.d(context, Constants.SCANNER_TAG,
            "🔍 Scanning SMS for: $phoneNumber (last $hoursBack hours)")

        synchronized(scanningLock) {
            if (isScanning.get()) {
                return ScanResult(error = "Scan already in progress")
            }

            isScanning.set(true)
            val result = ScanResult()

            safeRun(TAG, context, onError = { e ->
                result.error = e.message ?: "Unknown error"
                LogUtils.e(context, Constants.SCANNER_TAG, "❌ Error scanning SMS", e)
            }) {
                val cutoffTime = System.currentTimeMillis() - (hoursBack * 60 * 60 * 1000L)
                val cursor = querySmsSince(cutoffTime)
                val existingMessages = getMessagesInTimeRange(phoneNumber, cutoffTime, System.currentTimeMillis())
                result.existingMessages = existingMessages

                LogUtils.d(context, Constants.SCANNER_TAG,
                    "📊 Messages already in DB in range: ${existingMessages.size}")

                val smsList = Collections.synchronizedList(mutableListOf<SmsData>())

                cursor?.use { c ->
                    while (c.moveToNext()) {
                        safeRun(TAG, context, onError = { result.errors++ }) {
                            smsList.add(extractSmsFromCursor(c))
                        }
                    }
                }

                val sortedSmsList = smsList.sortedBy { it.date }

                for (sms in sortedSmsList) {
                    safeRun(TAG, context, onError = { result.errors++ }) {
                        if (isSmsFromTargetContact(sms, phoneNumber)) {
                            result.totalScanned++ // track # of results from target
                            processSmsLikeReceiver(
                                sms,
                                scanTimeWindow = hoursBack,
                                result,
                                existingMessages
                            )
                        }
                    }
                }
            }

            // Reset scanning flag even if error occurred
            isScanning.set(false)
            return result
        }
    }

    /**
     * Silent "catch-up": re-imports from the Android SMS database every trusted chat that the
     * live receiver may have missed (process killed, Doze, multipart reassembly), from the
     * watermark (prefs.lastSmsImportMillis) to now. Idempotent - the per-contact scan deduplicates
     * against what is already in the chat - and advances the watermark on success, so each run is
     * cheap. Safe to call from any trigger (a freshly received SMS, app resume). Only existing
     * conversations are scanned, like the manual scan.
     *
     * The watermark is the backbone of "completeness": Android always stores every received SMS in
     * its own database, so nothing is ever truly lost; this just re-imports, with no time limit,
     * whatever did not make it into a chat yet.
     */
    fun catchUpAll(): Int {
        if (!isCatchingUp.compareAndSet(false, true)) return 0
        var newMessages = 0
        try {
            val now = System.currentTimeMillis()
            // Automatic catch-up always looks back a fixed window (2 days).
            val hoursBack = CATCHUP_HOURS
            // Prune tombstones older than that window: a deleted SMS beyond it can never be
            // re-imported automatically, so its tombstone is no longer needed (timestamp-only, no SMS read).
            DeletedSmsTombstones.pruneOlderThan(context, now - CATCHUP_HOURS * 3_600_000L)
            val phones = safeRun(TAG, context, defaultValue = emptyList<String>()) {
                chatManager.getAllConversations().map { it.phoneNumber }.filter { shouldProcessSender(it) }
            } ?: emptyList()
            var ok = false
            for (phone in phones) {
                val r = scanMissingSmsForContact(phone, hoursBack)
                when {
                    r.error == null -> { ok = true; newMessages += r.processed }
                    r.error?.contains("in progress") == true -> return newMessages  // a scan is running: next time
                }
            }
            if (ok) prefs.lastSmsImportMillis = now
        } finally {
            isCatchingUp.set(false)
        }
        return newMessages
    }

    /**
     * Check whether SMS is from target contact
     */
    private fun isSmsFromTargetContact(sms: SmsData, targetPhoneNumber: String): Boolean {
        val normalizedSmsNumber = PhoneUtils.normalizePhoneNumber(sms.address)
        val normalizedTargetNumber = PhoneUtils.normalizePhoneNumber(targetPhoneNumber)

        return normalizedSmsNumber == normalizedTargetNumber ||
                normalizedSmsNumber.endsWith(normalizedTargetNumber) ||
                normalizedTargetNumber.endsWith(normalizedSmsNumber)
    }

    // In SmsScanner.kt, replace the processSmsLikeReceiver method:

    private fun processSmsLikeReceiver(
        sms: SmsData,
        scanTimeWindow: Int,
        result: ScanResult,
        existingMessages: List<ChatMessage>
    ): Boolean {
        var dummyDeleted = false

        safeRun(TAG, context, onError = { e ->
            LogUtils.e(context, TAG, "❌ Error processing SMS ${sms.id}", e)
            result.errors++
        }) {
            // Check if we should process this sender AT ALL
            if (!shouldProcessSender(sms.address)) {
                LogUtils.d(context, "SmsScanner", "⛔ IGNORING SMS from untrusted sender: ${sms.address}")
                result.skippedUntrusted++
                markSmsAsProcessed(sms.id)
                return false
            }

            val conversation = chatManager.getConversation(sms.address)

            if (conversation != null) {
                // Check if this SMS is already in database (but skip dummy/progress messages)
                // Also skip SMS the user has deleted on purpose, so the catch-up never resurrects them.
                val smsIsProcessed = isSmsAlreadyProcessed(sms, existingMessages) ||
                        DeletedSmsTombstones.contains(context, conversation.phoneNumber, sms.date)

                if (!smsIsProcessed) {
                    LogUtils.d(context, "SmsScanner", "📨 Processing SMS from: ${sms.address}")
                    LogUtils.d(context, "SmsScanner", "  Text: '${sms.body.take(50)}...'")
                    LogUtils.d(context, "SmsScanner", "  Date SMS: ${sms.date} (${Date(sms.date)})")

                    // ✅ REFACTORED: Use EncryptionChecker instead of manual checks
                    if (!EncryptionChecker.isEncryptedMessage(sms.body)) {
                        // Plaintext SMS
                        LogUtils.d(context, "SmsScanner", "  📝 SMS PLAINTEXT")

                        chatManager.handleIncomingMessage(
                            messageText0 = sms.body,
                            isDecoded = false,
                            conversation = conversation,
                            transTimestamp = -1,
                            timestamp = sms.date,
                            usedScheme = EncryptionMapper.ENCRYPTION_TEXT,
                            usedEncodingPassword = conversation.encodingPassword,
                            usedEncoding = conversation.encoding,
                            multiPartSize = 1,
                            decryptionNotes = "",
                            logistics = "S",
                        )

                        result.plaintext++
                        LogUtils.d(context, "SmsScanner", "  ✅ Saved SMS plaintext (timestamp: ${sms.date})")

                    } else {
                        // Encrypted SMS - use EncryptionChecker
                        LogUtils.d(context, "SmsScanner", "  🔐 Encrypted/Encoded SMS")

                        // ✅ REFACTORED: Use EncryptionChecker for decryption
                        val decryptionResult = runBlocking {
                            EncryptionChecker.decryptIfNeeded(
                                context = context,
                                body = sms.body,
                                encryptionScheme = conversation.encryptionScheme,
                                encoding = conversation.encoding,
                                encodingPassword = conversation.encodingPassword,
                                phoneNumber = sms.address,
                                timestamp = sms.date
                            )
                        }

                        if (decryptionResult.isEncrypted) {
                            LogUtils.d(context, "SmsScanner",
                                "  ✅ DECRYPTION SUCCESS (${decryptionResult.usedScheme})")

                            // Save in SharedPreferences
                            prefs.saveDecodedMessage(
                                SharedPreferencesManager.DecodedMessage(
                                    decodedMessage = decryptionResult.decryptedText,
                                    sender = sms.address,
                                    timestamp = sms.date,
                                    trans_timestamp = decryptionResult.extractedTimestamp ?: -1,
                                    success = true,
                                    senderName = conversation.contactName ?: conversation.phoneNumber
                                )
                            )

                            // Add the decrypted message
                            chatManager.handleIncomingMessage(
                                messageText0 = decryptionResult.decryptedText,
                                conversation = conversation,
                                transTimestamp = decryptionResult.extractedTimestamp ?: -1,
                                timestamp = sms.date,
                                usedScheme = decryptionResult.usedScheme,
                                usedEncoding = decryptionResult.usedEncoding,
                                usedEncodingPassword = decryptionResult.usedEncodingPassword,
                                decryptionNotes = decryptionResult.decryptionNotes,
                                isDecoded = true,
                                multiPartSize = 1,
                                logistics = "S",
                            )

                            result.decrypted++
                            LogUtils.d(context, "SmsScanner", "  ✅ Decrypted SMS saved")

                            // Force UI update
                            runBlocking {
                                delay(200)
                                sendChatUpdateBroadcast(sms.address, true)
                            }

                        } else {
                            LogUtils.w(context, "SmsScanner", "  ❌ Decryption failed for SMS ${sms.id}")
                            LogUtils.w(context, "SmsScanner", "     Notes: ${decryptionResult.decryptionNotes}")
                            result.errors++
                        }
                    }

                    // Mark Sms as processed
                    markSmsAsProcessed(sms.id)
                    result.processed++

                    LogUtils.d(context, "SmsScanner",
                        "✅ SMS processed ${sms.id} from ${sms.address} with timestamp: ${sms.date}")
                }
            }
        }

        return dummyDeleted
    }

    private suspend fun dumpLastNMessages(sender: String, n: Int = 5) {
        return withContext(Dispatchers.IO) {
            safeRunSuspend(TAG, context) {
                LogUtils.d(context, "🔍 SmsScanner", "=".repeat(100))
                LogUtils.d(context, "🔍 SmsScanner", "DUMPING LAST $n MESSAGES FOR: $sender")
                LogUtils.d(context, "🔍 SmsScanner", "=".repeat(100))

                // Get database actor
                val databaseActor = DatabaseActor.getInstance(context)

                // First, find the conversation to get its ID
                val conversation = databaseActor.getChatConversation(sender)

                if (conversation == null) {
                    LogUtils.d(context, "🔍 SmsScanner", "❌ No conversation found for: $sender")
                    return@safeRunSuspend
                }

                LogUtils.d(context, "🔍 SmsScanner", "📱 Conversation ID: ${conversation.id} (Type: ${conversation.id?.javaClass?.simpleName})")
                LogUtils.d(context, "🔍 SmsScanner", "📱 Phone: ${conversation.phoneNumber}")
                LogUtils.d(context, "🔍 SmsScanner", "📱 Contact: ${conversation.contactName}")
                LogUtils.d(context, "🔍 SmsScanner", "📱 Encryption: ${conversation.encryptionScheme}")
                LogUtils.d(context, "🔍 SmsScanner", "📱 Encoding: ${conversation.encoding}")
                LogUtils.d(context, "🔍 SmsScanner", "📱 Unread: ${conversation.unreadCount}")

                // Get all messages for this conversation
                val allMessages = databaseActor.getAllMessagesForConversation(sender)

                LogUtils.d(context, "🔍 DEBUG", "📊 Total messages in conversation: ${allMessages.size}")

                // Get the last N messages (by timestamp)
                val lastMessages = allMessages.sortedByDescending { it.timestamp }.take(n)

                if (lastMessages.isEmpty()) {
                    LogUtils.d(context, "🔍 SmsScanner", "❌ No messages found")
                    return@safeRunSuspend
                }

                LogUtils.d(context, "🔍 SmsScanner", "\n📋 LAST ${lastMessages.size} MESSAGES:")

                lastMessages.forEachIndexed { index, msg ->
                    LogUtils.d(context, "🔍 SmsScanner", "\n" + "-".repeat(80))
                    LogUtils.d(context, "🔍 SmsScanner", "MESSAGE #${index + 1} - Position: ${if (index == 0) "MOST RECENT" else "${index} messages old"}")
                    LogUtils.d(context, "🔍 SmsScanner", "-".repeat(80))

                    // Basic message info
                    LogUtils.d(context, "🔍 SmsScanner", "ID: ${msg.id} (Type: ${msg.id?.javaClass?.simpleName})")
                    LogUtils.d(context, "🔍 SmsScanner", "Timestamp: ${msg.timestamp} (${Date(msg.timestamp)})")
                    LogUtils.d(context, "🔍 SmsScanner", "Sender: '${msg.sender}'")
                    LogUtils.d(context, "🔍 SmsScanner", "SenderName: '${msg.senderName}'")
                    LogUtils.d(context, "🔍 SmsScanner", "Text: '${msg.text}'")

                    // Boolean flags
                    LogUtils.d(context, "🔍 SmsScanner", "isSystemMessage: ${msg.isSystemMessage}")
                    LogUtils.d(context, "🔍 SmsScanner", "isReplaced: ${msg.isReplaced}")
                    LogUtils.d(context, "🔍 SmsScanner", "isDecoded: ${msg.isDecoded}")
                    LogUtils.d(context, "🔍 SmsScanner", "isOutgoing: ${msg.isOutgoing}")
                    LogUtils.d(context, "🔍 SmsScanner", "isSent: ${msg.isSent}")
                    LogUtils.d(context, "🔍 SmsScanner", "isYMessage: ${msg.isYMessage}")

                    // Metadata (most important for dummy messages)
                    LogUtils.d(context, "🔍 SmsScanner", "\n📦 METADATA:")
                    if (msg.metadata != null) {
                        msg.metadata.forEach { (key, value) ->
                            LogUtils.d(context, "🔍 SmsScanner", "  $key: '$value'")
                        }
                    } else {
                        LogUtils.d(context, "🔍 SmsScanner", "  No metadata")
                    }

                    // Check if this looks like a dummy message
                    val isDummy = msg.isSystemMessage &&
                            (msg.metadata?.get("type") == "multipart_progress" ||
                                    msg.text.contains("multipart", ignoreCase = true) ||
                                    msg.text.contains("Receiving", ignoreCase = true) ||
                                    msg.text.contains("part", ignoreCase = true))

                    if (isDummy) {
                        LogUtils.d(context, "🔍 SmsScanner", "\n⚠️ THIS APPEARS TO BE A DUMMY MESSAGE!")

                        // Extract dummy ID if present
                        val dummyId = msg.metadata?.get("dummy_id")
                        if (dummyId != null) {
                            LogUtils.d(context, "🔍 SmsScanner", "   dummy_id: '$dummyId'")
                        }

                        // Check part count
                        val partCount = msg.metadata?.get("part_count") ?: msg.metadata?.get("expected_parts")
                        if (partCount != null) {
                            LogUtils.d(context, "🔍 SmsScanner", "   part_count: $partCount")
                        }
                    }

                    // For comparison, also dump the raw message if available
                    LogUtils.d(context, "🔍 SmsScanner", "\n📄 RAW MESSAGE DATA:")
                    LogUtils.d(context, "🔍 SmsScanner", "  toString(): ${msg}")
                }

                // Summary statistics
                LogUtils.d(context, "🔍 SmsScanner", "\n" + "=".repeat(80))
                LogUtils.d(context, "🔍 SmsScanner", "📊 SUMMARY STATISTICS:")

                val systemMessages = lastMessages.count { it.isSystemMessage }
                val dummyMessages = lastMessages.count {
                    it.isSystemMessage && it.metadata?.get("type") == "multipart_progress"
                }
                val replacedMessages = lastMessages.count { it.isReplaced }

                LogUtils.d(context, "🔍 SmsScanner", "  System messages: $systemMessages")
                LogUtils.d(context, "🔍 SmsScanner", "  Dummy/progress messages: $dummyMessages")
                LogUtils.d(context, "🔍 SmsScanner", "  Replaced messages: $replacedMessages")
                LogUtils.d(context, "🔍 SmsScanner", "=".repeat(80))
            }
        }
    }

    /**
     * Enhanced sendChatUpdateBroadcast with force refresh
     */
    private fun sendChatUpdateBroadcast(sender: String, forceRefresh: Boolean = true) {
        safeRun(TAG, context) {
            val updateIntent = Intent("${Constants.mainpackage}.CHAT_UPDATED").apply {
                putExtra("sender", sender)
                putExtra("force_refresh", forceRefresh)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    setPackage(context.packageName)
                }
            }
            context.sendBroadcast(updateIntent)
            LogUtils.d(context, "SmsScanner", "📡 Broadcast sent for: $sender (forceRefresh=$forceRefresh)")
        }
    }

    /**
     * Check whether SMS message text already occurs in existingMessages
     */
    private fun isSmsAlreadyProcessed(sms: SmsData, existingMessages: List<ChatMessage>): Boolean {
        return safeRun(TAG, context, defaultValue = false) {
            val timeWindowMillis = 10 * 1000L // ±10 seconds
            val startTime = sms.date - timeWindowMillis
            val endTime = sms.date

            LogUtils.d(context, "SmsScanner",
                "🔍 Checking for duplicates SMS: ${sms.id}, timestamp: ${sms.date}")

            val normalizedSmsBody = PositionText.expand(sms.body, context.getString(R.string.i_am_here)).trim()

            val existing = existingMessages.find { message ->
                // Skip dummy/progress messages when checking for duplicates
                // Check using metadata instead of ID prefix
                if (message.isSystemMessage &&
                    message.metadata?.get("type") == "multipart_progress") {
                    LogUtils.d(context, "SmsScanner",
                        "  Skipping dummy/progress message: ${message.id}")
                    return@find false
                }

                // 1. Check timestamp (within ±10 seconds)
                val timeDiff = abs(message.timestamp - sms.date)
                val isSimilarTime = timeDiff < 10000

                if (isSimilarTime) {
                    LogUtils.d(context, "SmsScanner",
                        "  Found message with similar timestamp: ${message.id}, diff=${timeDiff}ms")
                    return@find true
                }

                // 2. Check content
                val messageText = message.text
                val normalizedMessageText = messageText.trim()

                // For progress messages, also check if they contain the multipart prefix
                val isMultipartProgressMessage = messageText.contains("multipart") ||
                        messageText.contains("Receiving") ||
                        messageText.contains("part")

                if (isMultipartProgressMessage) {
                    return@find false
                }

                // Exact match
                val isExactMatch = normalizedMessageText == normalizedSmsBody

                // Contains match
                val isContainedMatch = normalizedSmsBody.contains(normalizedMessageText) ||
                        normalizedMessageText.contains(normalizedSmsBody)

                // For long messages, check first 50 chars
                val isPartialMatch = if (normalizedSmsBody.length > 50 && normalizedMessageText.length > 50) {
                    val smsStart = normalizedSmsBody.substring(0, 50)
                    val msgStart = normalizedMessageText.substring(0, 50)
                    smsStart == msgStart
                } else {
                    false
                }

                val isMatch = isExactMatch || isContainedMatch || isPartialMatch

                if (isMatch) {
                    LogUtils.d(context, "SmsScanner",
                        "  Found matching content: ${message.id}")
                }

                isMatch
            }

            val exists = existing != null
            if (exists) {
                LogUtils.d(context, "SmsScanner",
                    "📋 Duplicate found: ID ${existing?.id}, " +
                            "timestamp ${existing?.timestamp}, " +
                            "text: '${existing?.text?.take(30)}...'")
            } else {
                LogUtils.d(context, "SmsScanner", "  ✅ No duplicate found")
            }

            exists
        } ?: false
    }

    /**
     * Get messages in range
     */
    private fun getMessagesInTimeRange(phoneNumber: String, startTime: Long, endTime: Long): List<ChatMessage> {
        return safeRun(TAG, context, defaultValue = emptyList()) {
            val chatManager = ChatManager(context)

            val messagesInRange = chatManager.getDBMessagesInTimeRange(phoneNumber, startTime, endTime)

            LogUtils.d(context, "SmsScanner",
                "📅 Query range ${Date(startTime)}-${Date(endTime)}: ${messagesInRange.size} messages")

            messagesInRange
        } ?: emptyList()
    }

    /**
     * Send broadcast to update UI
     */
    private fun sendChatUpdateBroadcast(sender: String) {
        safeRun(TAG, context) {
            val updateIntent = Intent("${Constants.mainpackage}.CHAT_UPDATED").apply {
                putExtra("sender", sender)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    setPackage(context.packageName)
                }
            }
            context.sendBroadcast(updateIntent)
            LogUtils.d(context, "SmsScanner", "📡 Broadcast sent for: $sender")
        }
    }

    /**
     * Extension per SharedPreferences
     */
    private fun SharedPreferencesManager.getStringSet(key: String, default: Set<String>): Set<String> {
        return prefs.getStringSet(key, default) ?: default
    }

    private fun SharedPreferencesManager.putStringSet(key: String, value: Set<String>) {
        prefs.edit().putStringSet(key, value).apply()
    }

    /**
     * SMS data
     */
    data class SmsData(
        val id: Long,
        val address: String,
        val body: String,
        val date: Long,
        val type: Int,
        val seen: Boolean,
        val read: Boolean
    )
}
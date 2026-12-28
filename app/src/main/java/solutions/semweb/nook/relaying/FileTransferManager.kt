package solutions.semweb.nook.relaying

import kotlinx.coroutines.withTimeoutOrNull
import solutions.semweb.nook.data.database.DatabaseActor
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Environment
import android.provider.OpenableColumns
import android.util.Base64
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import solutions.semweb.nook.ChatConversation
import solutions.semweb.nook.ChatMessage
import solutions.semweb.nook.Constants
import solutions.semweb.nook.LogUtils
import solutions.semweb.nook.R
import solutions.semweb.nook.SharedPreferencesManager
import solutions.semweb.nook.chat.ChatFile
import solutions.semweb.nook.chat.ChatMessageView
import solutions.semweb.nook.chat.ChatManager
import solutions.semweb.nook.chat.ImageSource
import solutions.semweb.nook.chat.OwnRecordings
import solutions.semweb.nook.chat.SecureFiles
import solutions.semweb.nook.chat.SentPhotos
import solutions.semweb.nook.crypto.BaseXXXUtils
import solutions.semweb.nook.crypto.EncryptionMapper
import solutions.semweb.nook.crypto.SisaCrypto
import solutions.semweb.nook.safeRun
import solutions.semweb.nook.safeRunSuspend
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference


/**
 * File transfer manager that uses the existing RELAY infrastructure.
 * All chunks travel through the same encrypted/encoded pipeline as regular messages.
 * No extra encoding needed - the relay's existing encryption handles security.
 */
class FileTransferManager private constructor(private val context: Context) {

    companion object {
        private const val CHUNK_SIZE = 8192  // 8KB chunks - fits well in relay messages
        private const val MAX_FILE_SIZE = 50 * 1024 * 1024  // 50MB max
        private const val CHUNK_TIMEOUT_MS = 45000L  // 45s timeout per chunk
        private const val MAX_RETRIES_PER_CHUNK = 5   // about half a minute without network
        private const val TAG = "FileTransferManager"

        private const val ASK_AGAIN_MS = 15_000L        // silence before asking for the missing blocks
        private const val GIVE_UP_MS = 180_000L         // silence before the file is declared incomplete
        private const val PREVIEW_SIDE = 560f
        private const val RECEIPT_WAIT_MS = 45_000L     // the partner asks for lost blocks after ASK_AGAIN_MS
        private const val KEEP_SENT_MS = 15 * 60_000L   // silence of the partner before a sent file is forgotten

        @Volatile
        private var instance: FileTransferManager? = null

        fun getInstance(context: Context): FileTransferManager {
            return instance ?: synchronized(this) {
                instance ?: FileTransferManager(context.applicationContext).also { instance = it }
            }
        }
    }

    // ========== FILE TRANSFER PROTOCOL OVER RELAY ==========
    /*
     * Chunks are sent as regular relay messages with a special prefix.
     * The relay already encrypts/encodes everything, so we just need
     * a minimal protocol for chunk tracking.
     *
     * Message format (before encryption):
     *   #FT|transferId|chunkIndex|totalChunks|isLast|base64data
     *
     * Example:
     *   #FT|abc123|0|42|0|SGVsbG8gV29ybGQ=
     *   #FT|abc123|41|42|1|Qnl0IGZpbGU=
     *
     * Control messages (also go through relay, encrypted):
     *   #FT-CTRL|transferId|command|payload
     *
     * Commands:
     *   OFFER|fileName|fileSize|totalChunks
     *   ACCEPT
     *   REJECT|reason
     *   CANCEL|reason
     *   COMPLETE|sha256hex
     *   COMPLETE-ACK
     */

    private val FT_PREFIX = "#FT|"
    private val FT_CTRL_PREFIX = "#FT-CTRL|"

    private val pendingPseudoMessages = ConcurrentHashMap<String, Long>()

    private val transferScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val activeTransfers = ConcurrentHashMap<String, TransferSession>()
    private val transferListeners = mutableMapOf<String, MutableList<WebRTCTransferListener>>()
    private val incomingListeners = mutableListOf<WebRTCIncomingFileListener>()

    private var chatManager: ChatManager? = null
    private val signalingManager = SignalingManager.getInstance(context)
    private val notifier: WebRTCFileTransferNotifier by lazy { WebRTCFileTransferNotifier(context) }

    // Chunk acknowledgment tracking: transferId_chunkIndex -> Deferred
    private val chunkAcks = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()

    /** A file that we have sent: the partner may ask again for some blocks */
    private class SentFile(
        val name: String,
        val phoneNumber: String,
        val totalChunks: Int,
        val conversation: ChatConversation,
        val privacyLevel: FilePrivacyLevel,
        val open: () -> InputStream?,
        val release: () -> Unit
    ) {
        val isSending = AtomicBoolean(true)

        /** Last block confirmed by the partner, who may still be receiving long after our last one */
        @Volatile var lastNews: Long = System.currentTimeMillis()

        // The receipt may come before the message is in the chat: the second of the two writes it
        private var messageId = 0L
        private var receipt: String? = null

        @Synchronized fun setMessage(id: Long): String? { messageId = id; return receipt }
        @Synchronized fun setReceipt(value: String): Long { receipt = value; return messageId }
    }

    private val sentFiles = ConcurrentHashMap<String, SentFile>()

    /**
     * Whether a file on its way can still be cancelled. Only one of the two changes is possible: so the file is
     * either cancelled or sent, for both partners, also if the button is pressed at the very last moment.
     */
    private enum class SendState { SENDING, LAST_BLOCK, CANCELLED }
    private class Sending(val phoneNumber: String) {
        val state = AtomicReference(SendState.SENDING)
        val isCancelled: Boolean get() = state.get() == SendState.CANCELLED
    }
    private val sendings = ConcurrentHashMap<String, Sending>()

    // The blocks and the timer that asks for the missing ones must not work at the same time
    private val receiveMutex = Mutex()

    /** Phone number -> how many files have arrived */
    private val arrivedFiles = ConcurrentHashMap<String, Int>()

    fun receivedFrom(phoneNumber: String): Int = arrivedFiles[phoneNumber.filter { it.isDigit() }] ?: 0

    fun isReceivingFrom(phoneNumber: String): Boolean {
        val phone = phoneNumber.filter { it.isDigit() }
        return activeTransfers.values.any { it.tempFile != null && it.phoneNumber.filter { c -> c.isDigit() } == phone }
    }

    // Track pending offers for auto-accept
    private var isListeningForFT = AtomicBoolean(false)
    private var fileTransferListenerJob: Job? = null

    data class TransferSession(
        val transferId: String,
        val fileName: String,
        val fileSize: Long,
        val phoneNumber: String,
        var status: WebRTCTransferStatus,
        var bytesTransferred: AtomicLong = AtomicLong(0),
        val totalChunks: Int = 0,
        val blocks: FileBlocks = FileBlocks(totalChunks),   // while receiving
        val uri: Uri? = null,
        var outputStream: FileOutputStream? = null,
        var tempFile: File? = null,
        var allChunksReceived: Boolean = false,
        val timestamp: Long = System.currentTimeMillis(),
        val metadata: MutableMap<String, String> = mutableMapOf(),
        // conversation-specific fields for enc
        val encryptionScheme: String = EncryptionMapper.ENCRYPTION_SISA,
        val encoding: String = "",
        val encodingPassword: String? = null,
        var userMessage: String? = null
    )

    data class FileInfo(val name: String, val size: Long)
    fun setChatManager(manager: ChatManager) {
        chatManager = manager
    }

    fun addListener(transferId: String, listener: WebRTCTransferListener) {
        transferListeners.computeIfAbsent(transferId) { mutableListOf() }.add(listener)
    }

    fun addIncomingListener(listener: WebRTCIncomingFileListener) {
        incomingListeners.add(listener)
    }

    fun removeIncomingListener(listener: WebRTCIncomingFileListener) {
        incomingListeners.remove(listener)
    }

    /**
     * Start listening for file transfer messages coming through the relay.
     * Must be called when ChatActivity opens.
     */
    /** What remains in the cache if NooK is closed during a transfer, and the copies opened by older versions */
    private fun deleteForgottenCopies() {
        val old = System.currentTimeMillis() - 24 * 60 * 60 * 1000L
        val openedByOldVersions = Regex("[0-9a-f]{12}_\\d{9,}(\\.\\w+)?")
        context.cacheDir.listFiles()
            ?.filter { it.isFile && it.lastModified() < old }
            ?.filter { it.name.startsWith("incoming_") || it.name.startsWith("photo_") || openedByOldVersions.matches(it.name) }
            ?.forEach { it.delete() }
        OwnRecordings.deleteForgotten(context)
    }

    fun ensureListeningForFileTransfers() {
        if (isListeningForFT.get()) {
            LogUtils.d(context, TAG, "👂 Already listening for FT messages")
            return
        }

        isListeningForFT.set(true)
        transferScope.launch { safeRun(TAG, context) { deleteForgottenCopies() } }
        fileTransferListenerJob = transferScope.launch {
            LogUtils.d(context, TAG, "👂 Started collecting relay messages for FT")
            signalingManager.relayMessages.collect { relayMessage ->
                LogUtils.d(context, TAG,
                    "📨 FT listener received: ${relayMessage.text.take(150)}...")
                handleIncomingFTMessage(relayMessage)
            }
        }
        LogUtils.d(context, TAG, "👂 Listening for file transfers via relay")
    }

    /**
     * Process incoming relay messages that might be file transfer chunks.
     * The message is already decrypted at this point.
     */
    private suspend fun handleIncomingFTMessage(relayMessage: RelayMessage) {
        val text = relayMessage.text

        LogUtils.d(context, TAG, "📨 Processing potential FT message: ${text.take(150)}...")

        if (text.startsWith(FT_CTRL_PREFIX)) {
            LogUtils.d(context, TAG, "📨 FT Control message detected")
            handleFTControlMessage(text, relayMessage.senderPhone)
        } else if (text.startsWith(FT_PREFIX)) {
            LogUtils.d(context, TAG, "📨 FT Chunk message detected")
            handleFTChunkMessage(text, relayMessage.senderPhone)
        }
    }

    /**
     * Handle file transfer control messages (offer, accept, etc.)
     */
    private suspend fun handleFTControlMessage(text: String, fromPhone: String) {
        safeRunSuspend(TAG, context) {
            // Format: #FT-CTRL|transferId|command|payload...
            val parts = text.removePrefix(FT_CTRL_PREFIX).split("|", limit = 10)

            if (parts.size < 3) {
                LogUtils.w(context, TAG, "⚠️ Invalid FT-CTRL message (too few parts): ${parts.size}")
                return@safeRunSuspend
            }

            val transferId = parts[0]
            val command = parts[1]
            val payload = parts.getOrElse(2) { "" }

            // It becomes the name of files on this phone
            if (!SecureFiles.isValidId(transferId)) return@safeRunSuspend

            LogUtils.d(context, TAG, "📨 FT-CTRL: $command for $transferId (${parts.size} parts)")

            when (command) {
                // Not here: the reception of the other messages does not wait for the database
                SeenReceipts.SEEN, SeenReceipts.CONFIRMED -> transferScope.launch {
                    safeRunSuspend(TAG, context) {
                        val conversation = chatManager?.getConversation(fromPhone) ?: return@safeRunSuspend
                        val seen = SeenReceipts.getInstance(context)
                        if (command == SeenReceipts.SEEN) seen.onSeen(fromPhone, conversation.id, payload)
                        else seen.onConfirmed(conversation.id, payload)
                    }
                }

                "OFFERX" -> {
                    // Encrypted offer: name, size and comment are not readable by the relay.
                    // payload == parts[2] is the privacy level (needed to undo the protection).
                    val privacyLevel = payload.toIntOrNull() ?: 0
                    val encMeta = parts.drop(3).joinToString("|")
                    val conversation = chatManager?.getConversation(fromPhone)
                    if (conversation == null) {
                        LogUtils.w(context, TAG, "⚠️ OFFERX but no conversation for $fromPhone")
                        return@safeRunSuspend
                    }
                    val metaPlain = try {
                        String(decodeMetaWithPrivacy(encMeta, conversation, privacyLevel), Charsets.UTF_8)
                    } catch (e: Exception) {
                        LogUtils.e(context, TAG, "❌ Cannot read OFFERX meta: ${e.message}")
                        return@safeRunSuspend
                    }
                    val m = metaPlain.split("|", limit = 4)
                    if (m.size < 3) {
                        LogUtils.w(context, TAG, "⚠️ Bad OFFERX meta: '$metaPlain'")
                        return@safeRunSuspend
                    }
                    // Rebuild the plain offer locally (never sent anywhere) and reuse the
                    // existing OFFER path, so there is a single place that opens a transfer.
                    val legacy = buildString {
                        append(FT_CTRL_PREFIX).append(transferId).append("|OFFER|")
                        append(m[0]).append('|').append(m[1]).append('|').append(m[2])
                        append('|').append(privacyLevel)
                        val c = m.getOrElse(3) { "" }
                        if (c.isNotEmpty()) append('|').append(c)
                    }
                    handleFTControlMessage(legacy, fromPhone)
                }

                "OFFER" -> {
                    LogUtils.d(context, TAG, "📨 OFFER - raw parts count: ${parts.size}")
                    for (i in parts.indices) {
                        LogUtils.d(context, TAG, "   parts[$i] = '${parts[i]}'")
                    }

                    val fileName = parts[2]  // ✅ This is defined
                    val fileSize = parts[3].toLongOrNull() ?: run {
                        LogUtils.w(context, TAG, "⚠️ Invalid fileSize: ${parts[3]}")
                        return@safeRunSuspend
                    }
                    val totalChunks = parts[4].toIntOrNull() ?: run {
                        LogUtils.w(context, TAG, "⚠️ Invalid totalChunks: ${parts[4]}")
                        return@safeRunSuspend
                    }

                    var privacyLevel = 0
                    var comment: String? = null

                    when (parts.size) {
                        6 -> {
                            privacyLevel = parts[5].toIntOrNull() ?: 0
                            LogUtils.d(context, TAG, "📨 6 parts - privacyLevel: '$privacyLevel'")
                        }
                        in 7..Int.MAX_VALUE -> {
                            privacyLevel = parts[5].toIntOrNull() ?: 0
                            comment = parts.drop(6).joinToString("|")    // the comment may contain a |
                            LogUtils.d(context, TAG, "📨 7 parts - privacyLevel: '$privacyLevel', comment: '$comment'")
                        }
                        else -> {
                            LogUtils.d(context, TAG, "📨 ${parts.size} parts - using default privacyLevel=0")
                        }
                    }

                    LogUtils.d(context, TAG, "📨 File offer: $fileName (${formatFileSize(fileSize)}, $totalChunks chunks) from: $fromPhone")
                    LogUtils.d(context, TAG, "   Privacy Level: ${getPrivacyLevelName(privacyLevel)}${comment?.let { ", Comment: $it" } ?: ""}")

                    // Create pseudo message via ChatManager
                    val conversation = chatManager?.getConversation(fromPhone)
                    val showsProgress = SharedPreferencesManager.getInstance(context).showFileReception
                    if (conversation != null && showsProgress) {
                        val dummySignal = "#FT-CTRL|$transferId|OFFER|$fileName|$fileSize|$totalChunks"
                        val pseudoMessageId = chatManager?.addPseudoWaitingMessage(conversation, fileName, dummySignal) ?: -1L

                        if (pseudoMessageId > 0) {
                            registerPseudoMessageForTransfer(transferId, pseudoMessageId)
                            IncomingProgress.update(pseudoMessageId, 0, fileSize)
                            LogUtils.d(context, TAG, "✅ Created pseudo message: $pseudoMessageId for $fileName")
                        }
                    }

                    // Auto-accept
                    val normalizedPhone = fromPhone.filter { it.isDigit() }
                    val acceptMsg = "$FT_CTRL_PREFIX$transferId|ACCEPT|"
                    val sent = signalingManager.sendRelayMessage(normalizedPhone, acceptMsg)
                    LogUtils.d(context, TAG, "📨 ACCEPT sent: $sent")

                    if (!sent) {
                        LogUtils.e(context, TAG, "❌ Failed to send ACCEPT for transfer $transferId")
                        return@safeRunSuspend
                    }

                    // ✅ FIXED: Create output file properly
                    val outputFile = File(context.cacheDir, "incoming_${transferId}")

                    val isAudio = chatManager?.isAudioFile(fileName) ?: false
                    LogUtils.d(context, TAG, "📨 Audio detection: fileName=$fileName, isAudio=$isAudio")

                    // Create session for receiving
                    FileOutputStream(outputFile).close()    // empty: every block is written in its own place
                    val session = TransferSession(
                        transferId = transferId,
                        fileName = fileName,  // ✅ Now defined
                        fileSize = fileSize,  // ✅ Now defined
                        phoneNumber = fromPhone,
                        status = WebRTCTransferStatus.TRANSFERRING,
                        totalChunks = totalChunks,
                        tempFile = outputFile,  // ✅ Now defined
                        encoding = conversation?.encoding ?: "",
                        encodingPassword = conversation?.encodingPassword,
                        timestamp = System.currentTimeMillis(),
                        encryptionScheme = EncryptionMapper.ENCRYPTION_SISA,
                        userMessage = comment
                    ).apply {
                        metadata["privacy_level"] = privacyLevel.toString()
                        metadata["shows_progress"] = showsProgress.toString()
                        if (comment != null) {
                            metadata["comment"] = comment
                            metadata["has_comment"] = "true"
                        }
                        // ✅ ADD THIS: Set is_audio based on file extension
                        metadata["is_audio"] = isAudio.toString()
                    }
                    session?.let {
                        // Store the user message in metadata directly
                        if (comment != null) {
                            it.metadata["comment"] = comment
                            it.metadata["has_comment"] = "true"
                        }
                        // Also store userMessage field for compatibility
                        it.userMessage = comment
                        LogUtils.d(context, TAG, "📨 Stored comment in session: '$comment'")
                    }
                    activeTransfers[transferId] = session
                    watchMissingBlocks(transferId)

                    if (showsProgress) {
                        notifier.showReceivingProgress(transferId, 0, totalChunks, 0)
                        notifyIncomingProgress(transferId, 0, totalChunks, fileName, formatFileSize(fileSize))
                    }

                    LogUtils.d(context, TAG, "📨 Receiver ready for chunks (privacy: ${getPrivacyLevelName(privacyLevel)}, isAudio: ${session.metadata["is_audio"]})")
                }

                "ACCEPT" -> {
                    LogUtils.d(context, TAG, "📨 ACCEPT received for $transferId")
                    LogUtils.d(context, TAG, "   chunkAcks keys: ${chunkAcks.keys}")
                    val deferred = chunkAcks[transferId]
                    if (deferred != null) {
                        LogUtils.d(context, TAG, "✅ Completing acceptDeferred for $transferId")
                        deferred.complete(true)
                    } else {
                        LogUtils.e(context, TAG, "❌ No pending acceptDeferred found for $transferId")
                    }
                }

                "REJECT" -> {
                    val reason = payload.ifEmpty { "Unknown reason" }
                    LogUtils.d(context, TAG, "📨 REJECT received for $transferId: $reason")
                    chunkAcks[transferId]?.complete(false)
                    notifyComplete(transferId, false, "Rejected: $reason")
                    cleanupTransfer(transferId)
                }

                "CANCEL" -> receiveMutex.withLock {
                    val session = activeTransfers[transferId]
                    val isFromSender = session?.phoneNumber?.filter { it.isDigit() } == fromPhone.filter { it.isDigit() }
                    if (session != null && isFromSender && !sendings.containsKey(transferId)) withdrawIncoming(session)
                }

                "COMPLETE-ACK" -> {
                    val status = payload
                    LogUtils.d(context, TAG, "📨 COMPLETE-ACK received for $transferId: $status")
                    chunkAcks["${transferId}_complete"]?.complete(status == "OK")
                    forgetSentFile(transferId)?.let { file ->
                        showFileReceipt(file.setReceipt(status), status)
                        if (status == "FAIL") {
                            notifier.showError(transferId, context.getString(R.string.file_sent_incomplete))
                        }
                    }
                }

                "MISSING" -> {
                    // Not here: the resending would block the reception of all other messages
                    transferScope.launch { resendBlocks(transferId, payload, fromPhone) }
                }

                "RESENT" -> receiveMutex.withLock {
                    activeTransfers[transferId]?.let {
                        it.blocks.lastNews = System.currentTimeMillis()
                        if (!it.blocks.isComplete) askMissingBlocks(it)
                    }
                }

                "GONE" -> receiveMutex.withLock {
                    // The sender does not have the file any more
                    activeTransfers[transferId]?.takeIf { !it.blocks.isComplete }?.let { rejectIncompleteFile(it) }
                }

                "ACK" -> {
                    // Chunk acknowledgment from receiver
                    val chunkIndex = payload
                    LogUtils.d(context, TAG, "📨 Chunk ACK: $transferId chunk $chunkIndex")
                    sentFiles[transferId]?.lastNews = System.currentTimeMillis()
                }

                else -> {
                    LogUtils.w(context, TAG, "⚠️ Unknown FT-CTRL command: $command")
                }
            }
        }
    }

    private suspend fun handleFTChunkMessage(text: String, fromPhone: String) = receiveMutex.withLock {
        safeRunSuspend(TAG, context) {
            // Format: #FT|transferId|chunkIndex|totalChunks|isLast|data
            val prefixRemoved = text.removePrefix(FT_PREFIX)

            var pos = 0
            val fields = mutableListOf<String>()

            for (i in 0 until 4) {
                val nextPipe = prefixRemoved.indexOf('|', pos)
                if (nextPipe == -1) {
                    LogUtils.w(context, TAG, "⚠️ Invalid FT chunk format: missing field ${i + 1}")
                    return@safeRunSuspend
                }
                fields.add(prefixRemoved.substring(pos, nextPipe))
                pos = nextPipe + 1
            }

            if (pos >= prefixRemoved.length) {
                LogUtils.w(context, TAG, "⚠️ Invalid FT chunk: no data")
                return@safeRunSuspend
            }

            val transferId = fields[0]
            val chunkIndex = fields[1].toIntOrNull() ?: run {
                LogUtils.w(context, TAG, "⚠️ Invalid chunk index: ${fields[1]}")
                return@safeRunSuspend
            }
            val totalChunks = fields[2].toIntOrNull() ?: run {
                LogUtils.w(context, TAG, "⚠️ Invalid total chunks: ${fields[2]}")
                return@safeRunSuspend
            }
            if (chunkIndex !in 0 until totalChunks) {
                LogUtils.w(context, TAG, "⚠️ Chunk $chunkIndex outside of $totalChunks")
                return@safeRunSuspend
            }
            val isLast = fields[3] == "1"
            val encodedData = prefixRemoved.substring(pos)

            LogUtils.d(context, TAG,
                "📥 Chunk $chunkIndex/$totalChunks: encoded data length = ${encodedData.length}, isLast=$isLast")

            val session = activeTransfers[transferId]
            if (session == null) {
                LogUtils.w(context, TAG,
                    "⚠️ No active session for chunk $chunkIndex of transfer $transferId")
                return@safeRunSuspend
            }
            if (totalChunks != session.totalChunks) {
                LogUtils.w(context, TAG, "⚠️ Chunk of another file: $totalChunks blocks, not ${session.totalChunks}")
                return@safeRunSuspend
            }
            session.blocks.lastNews = System.currentTimeMillis()
            if (session.blocks.has(chunkIndex)) return@safeRunSuspend   // sent twice

            val privacyLevel = session.metadata["privacy_level"]?.toIntOrNull() ?: 0
            val chunkData = decodeChunkWithPrivacy(encodedData, session, privacyLevel)

            LogUtils.d(context, TAG,
                "📥 Writing chunk $chunkIndex: ${chunkData.size} bytes (privacy level: $privacyLevel)")

            val tempFile = session.tempFile ?: return@safeRunSuspend
            RandomAccessFile(tempFile, "rw").use {
                it.seek(chunkIndex.toLong() * CHUNK_SIZE)
                it.write(chunkData)
            }
            session.blocks.add(chunkIndex)

            val newBytes = session.bytesTransferred.addAndGet(chunkData.size.toLong())
            val percent = if (session.fileSize > 0) ((newBytes * 100) / session.fileSize).toInt() else 0

            // The bar in the chat
            pendingPseudoMessages[transferId]?.let {
                IncomingProgress.update(it, newBytes, session.fileSize)
            }

            // Send acknowledgment back
            val ackMessage = "$FT_CTRL_PREFIX$transferId|ACK|$chunkIndex"
            signalingManager.sendRelayMessage(fromPhone.filter { it.isDigit() }, ackMessage)

            // Update notification with progress
            val showsProgress = session.metadata["shows_progress"] != "false"
            if (showsProgress) {
                notifier.showReceivingProgress(transferId, session.blocks.count, totalChunks, percent)
            }

            if (isLast || chunkIndex % 10 == 0) {
                LogUtils.d(context, TAG,
                    "📥 Chunk ${chunkIndex + 1}/$totalChunks (${percent}%) - ${formatFileSize(newBytes)}/${formatFileSize(session.fileSize)}")
            }

            if (showsProgress) {
                notifyIncomingProgress(transferId, session.blocks.count, totalChunks,
                    session.fileName, formatFileSize(session.fileSize))
            }

            if (session.blocks.isComplete) {
                saveCompleteFile(session)
            } else if (isLast) {
                askMissingBlocks(session)       // some blocks were lost on the way
            }
        }
    }

    // ========== MISSING BLOCKS: RECEIVER ==========

    /** Asks the sender for the blocks that are not here. Only with receiveMutex. */
    private suspend fun askMissingBlocks(session: TransferSession) {
        if (!session.blocks.isWorthAsking()) {
            rejectIncompleteFile(session)
            return
        }
        LogUtils.d(context, TAG, "🧩 ${session.blocks.missing} of ${session.totalChunks} blocks are missing: asking again")
        sendControl(session.phoneNumber, session.transferId, "MISSING", session.blocks.missingRanges())
    }

    /** If the sender is silent: also the last block, or our request, may have been lost */
    private fun watchMissingBlocks(transferId: String) {
        transferScope.launch {
            var lastRequest = 0L
            while (true) {
                delay(1000)
                val session = activeTransfers[transferId] ?: return@launch
                if (session.blocks.isComplete) return@launch
                val now = System.currentTimeMillis()
                val silence = now - session.blocks.lastNews
                if (silence < ASK_AGAIN_MS || now - lastRequest < ASK_AGAIN_MS) continue

                safeRunSuspend(TAG, context) {
                    receiveMutex.withLock {
                        // A block may have arrived in the meantime
                        val isStillActive = activeTransfers[transferId] === session && !session.blocks.isComplete
                        if (isStillActive && silence >= GIVE_UP_MS) {
                            rejectIncompleteFile(session)
                        } else if (isStillActive) {
                            sendControl(session.phoneNumber, transferId, "MISSING", session.blocks.missingRanges())
                        }
                    }
                }
                lastRequest = System.currentTimeMillis()
            }
        }
    }

    private suspend fun sendControl(phoneNumber: String, transferId: String, command: String, payload: String = ""): Boolean =
        signalingManager.sendRelayMessage(
            phoneNumber.filter { it.isDigit() }, "$FT_CTRL_PREFIX$transferId|$command|$payload")

    // ========== MISSING BLOCKS: SENDER ==========

    private suspend fun resendBlocks(transferId: String, ranges: String, fromPhone: String) {
        val phone = fromPhone.filter { it.isDigit() }
        val file = sentFiles[transferId]
        val sending = sendings[transferId]
        if (sending != null && sending.isCancelled && sending.phoneNumber == phone) {
            sendControl(phone, transferId, "CANCEL")        // the first message has been lost
            return
        }
        if (file == null || file.phoneNumber != phone) {
            sendControl(phone, transferId, "GONE")
            return
        }
        // Still sending: a moment later we are ready, or the partner will ask again
        var isFree = file.isSending.compareAndSet(false, true)
        for (attempt in 1..20) {
            if (isFree) break
            delay(100)
            isFree = file.isSending.compareAndSet(false, true)
        }
        if (!isFree) return

        try {
            val wanted = FileBlocks.parseRanges(ranges, file.totalChunks)
            LogUtils.d(context, TAG, "🧩 Sending again ${wanted.cardinality()} blocks of $transferId")
            val input = file.open() ?: throw java.io.IOException("File not readable")
            input.use { stream ->
                val buffer = ByteArray(CHUNK_SIZE)
                var index = 0
                while (index < wanted.length()) {
                    val size = FileBlocks.readBlock(stream, buffer)
                    if (size == 0) break
                    if (wanted.get(index) && !sendBlock(transferId, file, index, buffer.copyOf(size))) return
                    index++
                }
            }
            sendControl(phone, transferId, "RESENT")
        } catch (e: Exception) {
            // For example the permission to read the file has expired: the partner must know
            LogUtils.w(context, TAG, "🧩 Blocks not sent again: ${e.message}")
            if (e is kotlinx.coroutines.CancellationException) throw e
            sendControl(phone, transferId, "GONE")
        } finally {
            file.isSending.set(false)
        }
    }

    // ========== CANCELLED BY THE SENDER ==========

    /** @return false if it is too late: everything has already been sent */
    fun cancelTransfer(transferId: String): Boolean {
        val sending = sendings[transferId] ?: return false
        if (!sending.state.compareAndSet(SendState.SENDING, SendState.CANCELLED)) return false

        LogUtils.d(context, TAG, "🛑 Transfer $transferId cancelled")
        transferListeners.remove(transferId)
        chunkAcks[transferId]?.complete(false)      // if we are still waiting for the partner
        tellCancelled(transferId, sending)
        return true
    }

    private fun tellCancelled(transferId: String, sending: Sending) {
        transferScope.launch {
            // Perhaps it is cancelled just because the network is missing: the partner must know anyway
            for (attempt in 1..24) {
                if (sendControl(sending.phoneNumber, transferId, "CANCEL")) break
                delay(5000)
            }
            delay(KEEP_SENT_MS)
            sendings.remove(transferId)
        }
    }

    private fun forgetCancelled(transferId: String) {
        forgetSentFile(transferId)
        cleanupTransfer(transferId)
    }

    /** As if the file had never been announced. Only with receiveMutex. */
    private suspend fun withdrawIncoming(session: TransferSession) {
        LogUtils.d(context, TAG, "🛑 The partner has cancelled ${session.transferId}")
        cleanupTransfer(session.transferId)
        session.tempFile?.delete()
        pendingPseudoMessages.remove(session.transferId)?.let { chatManager?.withdrawMessage(it) }
        notifier.clearNotification(session.transferId)
    }

    private suspend fun sendBlock(
        transferId: String, file: SentFile, index: Int, data: ByteArray, isCancelled: () -> Boolean = { false }
    ): Boolean {
        val encoded = encodeChunkWithPrivacy(data, file.conversation, file.privacyLevel)
        val isLast = if (index == file.totalChunks - 1) "1" else "0"
        val message = "$FT_PREFIX$transferId|$index|${file.totalChunks}|$isLast|$encoded"

        for (attempt in 0..MAX_RETRIES_PER_CHUNK) {
            if (isCancelled()) return false
            if (attempt > 0) {
                LogUtils.w(context, TAG, "⚠️ Retry $attempt for chunk $index")
                delay(2000L * attempt)
            }
            if (signalingManager.sendRelayMessage(file.phoneNumber, message)) return true
        }
        return false
    }

    /** The same signs as for the text messages. A failure is always shown. */
    private suspend fun showFileReceipt(messageId: Long, status: String) {
        if (messageId <= 0) return
        val isReceived = status == "OK"
        if (isReceived && !SharedPreferencesManager.getInstance(context).getRequestReceipts()) return
        signalingManager.updateMessageReceiptStatus(
            messageId, if (isReceived) "OK" else "NOK", System.currentTimeMillis())
    }

    private fun forgetSentFile(transferId: String): SentFile? =
        sentFiles.remove(transferId)?.also { file -> safeRun(TAG, context) { file.release() } }

    // ========== END OF THE RECEPTION ==========

    /** Into the private area of NooK, encrypted. The key goes only into the message. */
    private suspend fun saveCompleteFile(session: TransferSession) {
        val transferId = session.transferId
        val tempFile = session.tempFile ?: return
        // Without the message "file arriving" (see showFileReception) only the file is added
        val pseudoMessageId = pendingPseudoMessages.remove(transferId) ?: 0L

        try {
            val conversation = chatManager?.getConversation(session.phoneNumber)
                ?: throw IOException("Conversation not found")
            val key = SecureFiles.store(context, transferId, tempFile)
            val isShown = chatManager?.replacePseudoWithFileMessage(
                maxOf(pseudoMessageId, 0L), conversation, session.fileName, session.fileSize, transferId,
                session.userMessage,
                privacyLevel = session.metadata["privacy_level"]?.toIntOrNull() ?: 0,
                fileKey = key
            )
            if (isShown != true) {
                SecureFiles.delete(context, transferId)     // without the message nobody could read it
                throw IOException("Message not saved")
            }
        } catch (e: IOException) {      // for example the memory of the phone is full
            LogUtils.e(context, TAG, "❌ Error saving file: ${e.message}", e)
            if (pseudoMessageId > 0) chatManager?.updatePseudoMessageFailed(pseudoMessageId)
            val error = context.getString(R.string.file_not_saved)
            notifier.clearNotification(transferId)
            notifier.showError(transferId, error)
            notifyIncomingError(transferId, error)
            sendControl(session.phoneNumber, transferId, "COMPLETE-ACK", "FAIL")
            return
        } finally {
            tempFile.delete()
            cleanupTransfer(transferId)
        }

        arrivedFiles.merge(session.phoneNumber.filter { it.isDigit() }, 1, Int::plus)
        notifier.clearNotification(transferId)
        notifier.showFileReceived()
        notifyIncomingComplete(transferId, session.fileName)
        if (SharedPreferencesManager.getInstance(context).getAllowSendingReceipts()) {
            sendControl(session.phoneNumber, transferId, "COMPLETE-ACK", "OK")
        }
    }

    /** Nothing more to do: a damaged file is not saved. Only with receiveMutex. */
    private suspend fun rejectIncompleteFile(session: TransferSession) {
        val missing = session.blocks.missing
        val total = session.totalChunks
        LogUtils.w(context, TAG, "⚠️ File incomplete: $missing of $total blocks are missing")
        val transferId = session.transferId
        session.tempFile?.delete()
        // If nothing was shown until now, the failure must be visible anyway
        val pseudoMessageId = pendingPseudoMessages.remove(transferId)
            ?: chatManager?.getConversation(session.phoneNumber)?.let { chatManager?.addPseudoWaitingMessage(it, session.fileName, "") }
        if (pseudoMessageId != null && pseudoMessageId > 0) {
            chatManager?.markFileIncomplete(pseudoMessageId, missing, total)
        }
        cleanupTransfer(transferId)

        notifier.clearNotification(transferId)
        val error = context.getString(R.string.file_incomplete_details, missing, total)
        notifier.showError(transferId, error)
        notifyIncomingError(transferId, error)

        // The sender believes that everything is fine
        sendControl(session.phoneNumber, transferId, "COMPLETE-ACK", "FAIL")
    }

    private fun getPrivacyLevelName(level: Int): String = when(level) {
        0 -> "LOW (Standard)"
        1 -> "MIDDLE (Encoding)"
        2 -> "HIGH (Encryption)"
        else -> "Unknown ($level)"
    }

    /**
     * Process incoming FT message (called from ChatManager)
     */
    suspend fun processIncomingFTMessage(relayMessage: RelayMessage) {
        handleIncomingFTMessage(relayMessage)
    }

    /** A picture of the video for our own chat, as base64. Null if it is not possible. */
    private fun readVideoPicture(uri: Uri): String? {
        val reader = android.media.MediaMetadataRetriever()
        return try {
            reader.setDataSource(context, uri)
            val picture = reader.getFrameAtTime(1_000_000) ?: reader.getFrameAtTime(0) ?: return null
            val scale = minOf(1f, 560f / maxOf(picture.width, picture.height))
            val small = Bitmap.createScaledBitmap(
                picture, (picture.width * scale).toInt(), (picture.height * scale).toInt(), true)
            val output = java.io.ByteArrayOutputStream()
            small.compress(Bitmap.CompressFormat.JPEG, 75, output)
            Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP)
        } catch (e: RuntimeException) {         // not a video that Android can read
            LogUtils.d(context, TAG, "No picture for this video: ${e.message}")
            null
        } finally {
            reader.release()
        }
    }

    /**
     * Read image bytes from URI immediately while permission is valid
     * Returns base64 encoded string of a preview that respects aspect ratio (max 280px)
     */
    /** A small preview, turned the right way */
    private fun readImageBytesFromUri(uri: Uri): String? = safeRun(TAG, context, defaultValue = null) {
        val source = ImageSource.of { context.contentResolver.openInputStream(uri) ?: throw IOException("Not readable") }
        val (width, height) = source.size() ?: return@safeRun null
        val scale = minOf(1f, PREVIEW_SIDE / maxOf(width, height))
        val wantedWidth = (width * scale).toInt().coerceAtLeast(1)
        val wantedHeight = (height * scale).toInt().coerceAtLeast(1)
        val picture = source.decode(wantedWidth, wantedHeight) ?: return@safeRun null
        val small = if (picture.width > wantedWidth) Bitmap.createScaledBitmap(picture, wantedWidth, wantedHeight, true) else picture
        val bytes = java.io.ByteArrayOutputStream().also { small.compress(Bitmap.CompressFormat.JPEG, 75, it) }.toByteArray()
        Base64.encodeToString(bytes, Base64.NO_WRAP)
    }

    /** SENDER **/
    /**
     * Add a system message to the sender's chat indicating a file was sent
     * NOW CREATES A PROPER ENCODED MESSAGE WITH IMAGE PREVIEW CAPABILITY
     */
    private fun addSystemMessageToSenderChat(
        fileName: String,
        fileSize: Long,
        conversation: ChatConversation,
        comment: String? = null,
        transferId: String? = null,
        previewImageBase64: String? = null,
        isAudio: Boolean = false,
        photoKey: String? = null,
        fileKey: String? = null,
        more: Map<String, String> = emptyMap(),
        onSaved: (Long) -> Unit = {}
    ) {
        safeRun(TAG, context) {
            val chatManager = this.chatManager ?: run {
                LogUtils.e(context, TAG,
                    "❌ ChatManager not set - cannot add system message to sender chat")
                return@safeRun
            }
            // Build encryption indicator for the message
            val schemeAbbr = EncryptionMapper.extractShortForEncrScheme(conversation.encryptionScheme)
            val schemeToUse = conversation.encryptionScheme.ifEmpty { EncryptionMapper.ENCRYPTION_TEXT }
            val shortEncoding = if (conversation.encoding == EncryptionMapper.ENCRYPTION_SCHEME_TEXT) ""
            else EncryptionMapper.extractShortForEncoding(conversation.encoding)
            val hasEncodingPassword = conversation.encodingPassword.isNotEmpty()

            val encryptionIndicator = chatManager.buildEncryptionIndicator(
                schemeAbbr, schemeToUse, shortEncoding, hasEncodingPassword, conversation.encoding
            )

            // Build the message text with file link format that the adapter recognizes
            val fileId = transferId ?: UUID.randomUUID().toString().replace("-", "").take(12)

            // ✅ For audio, the message text is just the comment (or empty)
            val messageText = comment ?: ""

            // Build metadata with encryption indicator AND preview data
            val metadata = mutableMapOf<String, String>()
            metadata["type"] = "file_transfer"
            metadata["file_id"] = fileId
            metadata["file_name"] = fileName
            metadata["file_size"] = fileSize.toString()
            metadata["status"] = "complete"
            metadata["is_audio"] = isAudio.toString()

            // ✅ Store comment separately
            if (!comment.isNullOrEmpty()) {
                metadata["comment"] = comment
            }

            // ✅ IMPORTANT: Add flag to indicate if there's a comment
            metadata["has_comment"] = (!comment.isNullOrEmpty()).toString()
            metadata["is_FT"] = true.toString()
            if (photoKey != null) metadata["photo_key"] = photoKey
            if (fileKey != null) metadata["file_key"] = fileKey
            metadata.putAll(more)

            // ✅ Store base64 image data for preview
            if (previewImageBase64 != null) {
                metadata["image_base64"] = previewImageBase64
                LogUtils.d(context, TAG, "📁 Added image_base64 to metadata (${previewImageBase64.length} chars)")
            }

            // The preview as a file, in clear: not for what has an encrypted copy
            if (previewImageBase64 != null && photoKey == null && fileKey == null) {
                val previewFileName = "preview_${fileId}.jpg"
                val previewFile = File(context.cacheDir, previewFileName)
                metadata["preview_path"] = previewFile.absolutePath

                if (!previewFile.exists()) {
                    safeRun(TAG, context) {
                        val imageBytes = Base64.decode(previewImageBase64, Base64.DEFAULT)
                        FileOutputStream(previewFile).use { it.write(imageBytes) }
                        LogUtils.d(context, TAG, "📁 Saved preview to: ${previewFile.absolutePath}")
                    }
                }
            }

            if (encryptionIndicator.isNotEmpty()) {
                metadata["e_ind"] = encryptionIndicator
            }
            metadata["crr"] = "S"  // Default to SMS, will be updated if sent via relay

            val systemMessage = ChatMessage(
                id = System.currentTimeMillis(),
                conversationId = conversation.id,
                text = messageText,  // For audio, this is the comment
                sender = conversation.phoneNumber,
                senderName = conversation.contactName ?: conversation.phoneNumber,
                isSent = true,
                isDecoded = true,
                isOutgoing = true,
                isSystemMessage = false,
                metadata = metadata
            )

            Thread {
                onSaved(chatManager.addMessageInChat(systemMessage, conversation))
                LogUtils.d(context, TAG,
                    "✅ Added sender file message with preview: $messageText")
                LogUtils.d(context, TAG,
                    "   metadata keys: ${metadata.keys}")
            }.start()
        }
    }

    // Helper to check if file is an image
    private fun isImageFile(fileName: String): Boolean {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return ext in listOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "svg", "tiff", "tif", "heic", "heif", "avif")
    }

    private fun getFileInfo(uri: Uri): FileInfo {
        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                val name = if (nameIndex >= 0) cursor.getString(nameIndex) ?: "unknown" else "unknown"
                val size = if (sizeIndex >= 0) cursor.getLong(sizeIndex) else 0L
                return FileInfo(name, size)
            }
        }
        return FileInfo("unknown", 0L)
    }

    private fun formatFileSize(size: Long): String = when {
        size < 1024 -> "$size B"
        size < 1024 * 1024 -> "${size / 1024} KB"
        else -> String.format("%.2f MB", size / (1024.0 * 1024.0))
    }

    private fun updateProgress(transferId: String, progress: WebRTCTransferProgress) {
        activeTransfers[transferId]?.let { transfer ->
            transfer.bytesTransferred.set(progress.bytesTransferred)
            transfer.status = progress.status
        }
        transferListeners[transferId]?.forEach { it.onProgress(progress) }
    }

    private fun notifyComplete(transferId: String, success: Boolean, error: String?) {
        transferListeners[transferId]?.forEach { it.onComplete(transferId, success, error) }
        transferScope.launch {
            delay(5000)
            transferListeners.remove(transferId)
        }
    }

    private fun notifyIncomingProgress(transferId: String, chunkIndex: Int, totalChunks: Int,
                                       fileName: String, sizeFormatted: String) {
        incomingListeners.forEach { it.onProgress(transferId, chunkIndex, totalChunks, fileName, sizeFormatted) }
    }

    private fun notifyIncomingComplete(transferId: String, fileName: String) {
        incomingListeners.forEach { it.onComplete(transferId, fileName) }
    }

    private fun notifyIncomingError(transferId: String, error: String?) {
        incomingListeners.forEach { it.onError(transferId, error) }
    }

    private fun cleanupTransfer(transferId: String) {
        activeTransfers.remove(transferId)
        chunkAcks.entries.removeAll { it.key.startsWith(transferId) }
    }

    fun shutdown() {
        fileTransferListenerJob?.cancel()
        transferScope.cancel()
        activeTransfers.clear()
        chunkAcks.clear()
        transferListeners.clear()
        incomingListeners.clear()
    }

    fun getMaxFileSize(): Long = MAX_FILE_SIZE.toLong()






    /**
     * Start file transfer with privacy level options
     */
    // In FileTransferManager.kt - completely rewrite startFileTransferWithPrivacy

    fun startFileTransferWithPrivacy(
        uri: Uri,
        conversation: ChatConversation,
        privacyLevel: FilePrivacyLevel,
        comment: String? = null,
        isAudio: Boolean = false,
        listener: WebRTCTransferListener? = null
    ): String {
        ensureListeningForFileTransfers()

        // Take URI permission
        takeUriPermission(uri)

        // For audio files, verify they exist and are readable before starting transfer
        if (isAudio) {
            val audioVerified = verifyAudioFile(uri)
            if (!audioVerified) {
                LogUtils.e(context, TAG, "❌ Audio file verification failed")
                listener?.onComplete("", false, "Audio file is not accessible")
                return ""
            }
        }

        // Get file info first
        val fileInfo = getFileInfo(uri)
        LogUtils.d(context, TAG, "📁 File info: name=${fileInfo.name}, size=${fileInfo.size}, isAudio=$isAudio")

        val imageBase64 = previewOf(uri, fileInfo.name)
        val transferId = newTransferId()

        // A photo, video or voice message made in NooK: in clear it lives only as long as the partner can ask
        // for lost blocks. The chat has an encrypted copy, made at the end of the sending.
        val ownRecording = OwnRecordings.find(context, uri, fileInfo.name)
        val isSendingOver = AtomicBoolean(false)

        val sendingJob = startSending(
            transferId, fileInfo, conversation, privacyLevel, comment, isAudio, listener,
            open = { context.contentResolver.openInputStream(uri) },
            release = { if (isSendingOver.get()) ownRecording?.delete() }
        ) { sentFile ->
            addSystemMessageToSenderChat(
                fileName = fileInfo.name,
                fileSize = fileInfo.size,
                conversation = conversation,
                comment = comment,
                transferId = transferId,
                previewImageBase64 = imageBase64,
                isAudio = isAudio,
                photoKey = if (isImageFile(fileInfo.name)) {
                    safeRun(TAG, context, defaultValue = null) { SentPhotos.save(context, transferId, uri) }
                } else null,
                // The sender keeps an encrypted copy of every non-image file it sends
                // (documents included, not only recordings), so it can be reopened in NooK.
                fileKey = if (!isImageFile(fileInfo.name)) {
                    safeRun(TAG, context, defaultValue = null) {
                        if (ownRecording != null) SecureFiles.store(context, transferId, ownRecording)
                        else SecureFiles.store(context, transferId, fileInfo.size) {
                            context.contentResolver.openInputStream(uri) ?: throw java.io.IOException("not readable")
                        }
                    }
                } else null
            ) { messageId ->
                SeenReceipts.getInstance(context).fileSent(transferId, messageId)
                val receipt = sentFile.setMessage(messageId)
                if (receipt != null) transferScope.launch { showFileReceipt(messageId, receipt) }
            }
        }

        // Sent, refused, cancelled or failed
        sendingJob.invokeOnCompletion {
            isSendingOver.set(true)
            if (!sentFiles.containsKey(transferId)) ownRecording?.delete()
        }

        return transferId
    }

    private fun newTransferId() = UUID.randomUUID().toString().replace("-", "").take(12)

    /** The first picture, small: it goes into the message */
    private fun previewOf(uri: Uri, fileName: String): String? = when {
        isImageFile(fileName) -> readImageBytesFromUri(uri)
        ChatMessageView.isVideoName(fileName) -> readVideoPicture(uri)
        else -> null
    }

    /**
     * Offers the file and sends its blocks.
     * @param open gives the content from the beginning, also later if the partner asks for lost blocks
     * @param release the content is not needed any more. Not called if it has never been sent.
     * @param onSent all the blocks have left
     */
    private fun startSending(
        transferId: String,
        fileInfo: FileInfo,
        conversation: ChatConversation,
        privacyLevel: FilePrivacyLevel,
        comment: String?,
        isAudio: Boolean,
        listener: WebRTCTransferListener?,
        open: () -> InputStream?,
        release: () -> Unit,
        onSent: (SentFile) -> Unit
    ): Job {
        val phoneNumber = conversation.phoneNumber.filter { it.isDigit() }
        listener?.let { addListener(transferId, it) }
        val sending = Sending(phoneNumber)
        sendings[transferId] = sending

        return transferScope.launch {
            safeRunSuspend(TAG, context, onError = { e ->
                LogUtils.e(context, TAG, "Send failed", e)
                if (!sending.isCancelled) sendings.remove(transferId)
                forgetSentFile(transferId)
                notifyComplete(transferId, false, e.message)
                cleanupTransfer(transferId)
            }) {
                if (fileInfo.size > MAX_FILE_SIZE) {
                    notifyComplete(transferId, false,
                        "File too large (max ${MAX_FILE_SIZE / 1024 / 1024}MB)")
                    return@safeRunSuspend
                }

                val totalChunks = ((fileInfo.size + CHUNK_SIZE - 1) / CHUNK_SIZE).toInt()

                // ✅ Create session with CORRECT constructor parameters
                val session = TransferSession(
                    transferId = transferId,
                    fileName = fileInfo.name,
                    fileSize = fileInfo.size,
                    phoneNumber = phoneNumber,
                    status = WebRTCTransferStatus.CONNECTING,
                    totalChunks = totalChunks,
                    outputStream = null,  // Sender doesn't need output stream
                    tempFile = null       // Sender doesn't need temp file
                ).apply {
                    // ✅ Store additional info in metadata
                    metadata["privacy_level"] = privacyLevel.priority.toString()
                    metadata["is_audio"] = isAudio.toString()
                    if (comment != null) {
                        metadata["comment"] = comment
                        metadata["has_comment"] = "true"
                    }
                    // Store encryption info in metadata
                    metadata["encryption_scheme"] = conversation.encryptionScheme ?: ""
                    metadata["encoding"] = conversation.encoding ?: ""
                    metadata["encoding_password"] = conversation.encodingPassword ?: ""
                }
                activeTransfers[transferId] = session

                updateProgress(transferId, WebRTCTransferProgress(
                    transferId = transferId,
                    fileName = fileInfo.name,
                    fileSize = fileInfo.size,
                    bytesTransferred = 0,
                    status = WebRTCTransferStatus.CONNECTING,
                    progressPercent = 0
                ))

                // Step 1: Send offer with privacy level info
                val acceptDeferred = CompletableDeferred<Boolean>()
                chunkAcks[transferId] = acceptDeferred
                LogUtils.d(context, TAG, "📝 Stored acceptDeferred for $transferId")

                // The relay must not see the file's name, size or comment.
                // Pack them and protect them with the SAME scheme as the file itself,
                // then send them as OFFERX. Only the privacy level stays in clear,
                // because the receiver needs it to undo the protection.
                val offerMeta = buildString {
                    append(fileInfo.name).append('|')
                    append(fileInfo.size).append('|')
                    append(totalChunks).append('|')
                    append(comment ?: "")
                }
                val encMeta = encodeChunkWithPrivacy(
                    offerMeta.toByteArray(Charsets.UTF_8), conversation, privacyLevel)
                val offerMsg =
                    "$FT_CTRL_PREFIX$transferId|OFFERX|${privacyLevel.priority}|$encMeta"

                if (sending.isCancelled) {
                    forgetCancelled(transferId)
                    return@safeRunSuspend
                }
                LogUtils.d(context, TAG, "📤 SENDING OFFER: $offerMsg")
                val sent = signalingManager.sendRelayMessage(phoneNumber, offerMsg)

                if (!sent) {
                    notifyComplete(transferId, false, "Failed to send offer")
                    cleanupTransfer(transferId)
                    return@safeRunSuspend
                }

                LogUtils.d(context, TAG, "📤 Waiting for ACCEPT for transfer $transferId...")

                // Wait for acceptance
                var accepted = false
                var acceptanceError = false

                safeRunSuspend(TAG, context, onError = { e ->
                    acceptanceError = true
                    if (e is TimeoutCancellationException) {
                        LogUtils.e(context, TAG, "❌ ACCEPT timeout for $transferId")
                        notifyComplete(transferId, false, "Receiver did not accept")
                    } else {
                        LogUtils.e(context, TAG, "❌ ACCEPT error for $transferId", e)
                        notifyComplete(transferId, false, e.message)
                    }
                    cleanupTransfer(transferId)
                }) {
                    accepted = withTimeout(60000L) {
                        LogUtils.d(context, TAG, "⏳ Awaiting acceptance...")
                        acceptDeferred.await()
                    }
                }

                if (sending.isCancelled) {
                    forgetCancelled(transferId)
                    return@safeRunSuspend
                }
                if (acceptanceError || !accepted) {
                    if (!acceptanceError) {
                        notifyComplete(transferId, false, "Transfer rejected")
                        cleanupTransfer(transferId)
                    }
                    return@safeRunSuspend
                }

                if (!accepted) {
                    notifyComplete(transferId, false, "Transfer rejected")
                    cleanupTransfer(transferId)
                    return@safeRunSuspend
                }

                // Step 2: Send chunks with privacy level
                session.status = WebRTCTransferStatus.TRANSFERRING

                val sentFile = SentFile(
                    name = fileInfo.name,
                    phoneNumber = phoneNumber,
                    totalChunks = totalChunks,
                    conversation = conversation,
                    privacyLevel = privacyLevel,
                    open = open,
                    release = release
                )
                sentFiles[transferId] = sentFile

                sentFile.open()?.use { stream ->
                    val buffer = ByteArray(CHUNK_SIZE)
                    var chunkIndex = 0
                    var totalBytes = 0L

                    while (true) {
                        val bytesRead = FileBlocks.readBlock(stream, buffer)
                        if (bytesRead == 0) break

                        // From the last block on it cannot be cancelled any more
                        if (chunkIndex == totalChunks - 1) {
                            sending.state.compareAndSet(SendState.SENDING, SendState.LAST_BLOCK)
                        }
                        val isSent = !sending.isCancelled &&
                            sendBlock(transferId, sentFile, chunkIndex, buffer.copyOf(bytesRead)) { sending.isCancelled }
                        if (sending.isCancelled) {
                            forgetCancelled(transferId)
                            return@safeRunSuspend
                        }
                        if (!isSent) {
                            throw Exception("Failed to send chunk $chunkIndex after $MAX_RETRIES_PER_CHUNK retries")
                        }

                        totalBytes += bytesRead
                        chunkIndex++
                        session.bytesTransferred.set(totalBytes)

                        val percent = ((totalBytes * 100) / fileInfo.size).toInt()

                        if (chunkIndex % 10 == 0 || chunkIndex == totalChunks) {
                            LogUtils.d(context, TAG,
                                "📤 Chunk $chunkIndex/$totalChunks (${percent}%) - Audio: $isAudio")
                        }

                        updateProgress(transferId, WebRTCTransferProgress(
                            transferId = transferId,
                            fileName = fileInfo.name,
                            fileSize = fileInfo.size,
                            bytesTransferred = totalBytes,
                            status = WebRTCTransferStatus.TRANSFERRING,
                            progressPercent = percent
                        ))

                        if (chunkIndex % 5 == 0) {
                            delay(100)
                        }
                    }

                    LogUtils.d(context, TAG, "✅ All chunks sent successfully for file: ${fileInfo.name}")
                    sentFile.isSending.set(false)       // now the missing blocks can be asked
                    sendings.remove(transferId)
                } ?: run {
                    LogUtils.e(context, TAG, "❌ Failed to open input stream for file: ${fileInfo.name}")
                    notifyComplete(transferId, false, "Failed to read file")
                    forgetSentFile(transferId)
                    cleanupTransfer(transferId)
                    return@safeRunSuspend
                }

                session.status = WebRTCTransferStatus.COMPLETED
                updateProgress(transferId, WebRTCTransferProgress(
                    transferId = transferId,
                    fileName = fileInfo.name,
                    fileSize = fileInfo.size,
                    bytesTransferred = session.fileSize,
                    status = WebRTCTransferStatus.COMPLETED,
                    progressPercent = 100
                ))

                onSent(sentFile)

                // Forgotten when the partner has everything, or is silent for this time
                transferScope.launch {
                    while (System.currentTimeMillis() - sentFile.lastNews < KEEP_SENT_MS) delay(30_000)
                    forgetSentFile(transferId)
                }

                notifyComplete(transferId, true, null)
                cleanupTransfer(transferId)
            }
        }
    }

    // ========== FILES THAT WAIT FOR THE PARTNER (see WaitingFiles) ==========

    /** Message -> its last transfer */
    private val waitingTransfers = ConcurrentHashMap<Long, String>()

    /**
     * Puts the file into the chat, encrypted, without sending it.
     * @throws IOException if it cannot be read, or if there is no space
     */
    suspend fun keepForLater(
        uri: Uri, conversation: ChatConversation, privacyLevel: FilePrivacyLevel, comment: String?, isAudio: Boolean,
        betterName: String? = null
    ): Long {
        val info = getFileInfo(uri).let { if (betterName == null) it else it.copy(name = betterName) }
        val open = { context.contentResolver.openInputStream(uri) ?: throw IOException("File not readable") }
        // Some apps do not tell the size
        val size = if (info.size > 0) info.size else open().use { stream ->
            val buffer = ByteArray(CHUNK_SIZE)
            var total = 0L
            while (true) {
                val read = stream.read(buffer)
                if (read < 0 || total > MAX_FILE_SIZE) break
                total += read
            }
            total
        }
        if (size <= 0L || size > MAX_FILE_SIZE) throw IOException("Size not allowed: $size")

        val messageId = keep(info.name, size, open, previewOf(uri, info.name), conversation, privacyLevel, comment, isAudio)
        OwnRecordings.find(context, uri, info.name)?.delete()
        return messageId
    }

    /**
     * The file of a message that is already in the chat, once more as a new message.
     * @throws IOException if it cannot be read, or if there is no space
     */
    suspend fun keepCopyForLater(
        file: ChatFile, name: String, conversation: ChatConversation, privacyLevel: FilePrivacyLevel, message: ChatMessageView
    ): Long {
        if (file.length <= 0L || file.length > MAX_FILE_SIZE) throw IOException("Size not allowed: ${file.length}")
        return keep(name, file.length, { file.input() }, message.previewBase64, conversation, privacyLevel,
            message.comment.takeIf { it.isNotEmpty() }, message.isAudio)
    }

    private suspend fun keep(
        name: String, size: Long, open: () -> InputStream, preview: String?,
        conversation: ChatConversation, privacyLevel: FilePrivacyLevel, comment: String?, isAudio: Boolean
    ): Long {
        val fileId = newTransferId()
        val key = SecureFiles.store(context, fileId, size, open)
        val saved = CompletableDeferred<Long>()
        addSystemMessageToSenderChat(
            fileName = name,
            fileSize = size,
            conversation = conversation,
            comment = comment,
            transferId = fileId,
            previewImageBase64 = preview,
            isAudio = isAudio,
            fileKey = key,
            more = mapOf(
                ChatMessageView.KEY_WAITING to "true",
                "privacy_level" to privacyLevel.priority.toString()
            )
        ) { messageId -> saved.complete(messageId) }

        val messageId = withTimeoutOrNull(30_000L) { saved.await() } ?: -1L
        if (messageId <= 0) {
            SecureFiles.delete(context, fileId)
            throw IOException("Message not saved")
        }
        return messageId
    }

    /** Returns when all the blocks have left, or when it has not been possible */
    suspend fun sendWaiting(message: ChatMessageView, conversation: ChatConversation): WaitingFiles.Result {
        val file = message.fileKey?.let { SecureFiles.open(context, message.fileId, it) } ?: return WaitingFiles.Result.GONE
        ensureListeningForFileTransfers()
        val messageId = message.message.id
        val level = FilePrivacyLevel.values().firstOrNull { it.priority == message.privacyLevel } ?: FilePrivacyLevel.HIGH
        // A new id for every attempt: the partner may still have the beginning of the last one
        val transferId = newTransferId()
        waitingTransfers[messageId] = transferId
        val isSent = AtomicBoolean(false)
        // The sender now keeps a copy of every sent file (documents included), like photos;
        // it is deleted together with the message, so nothing is removed here.
        val release = {
            val isKept = message.isFile
            if (isSent.get() && !isKept) SecureFiles.delete(context, message.fileId)
        }

        startSending(
            transferId, FileInfo(message.fileName, file.length), conversation, level,
            message.comment.takeIf { it.isNotEmpty() }, message.isAudio, listener = null,
            open = { file.input() },
            release = release
        ) { sentFile ->
            isSent.set(true)
            SeenReceipts.getInstance(context).fileSent(transferId, messageId)
            val receipt = sentFile.setMessage(messageId)
            if (receipt != null) transferScope.launch { showFileReceipt(messageId, receipt) }
        }.join()

        if (isSent.get()) {
            DatabaseActor.getInstance(context).updateMessageMetadata(messageId, mapOf(ChatMessageView.KEY_WAITING to "false"))
            if (!sentFiles.containsKey(transferId)) release()       // the receipt was quicker
            return WaitingFiles.Result.SENT
        }
        // Deleted by the user in the meantime
        if (waitingTransfers.remove(messageId) == null) return WaitingFiles.Result.GONE
        // Interrupted: what the partner has received until now is thrown away
        val sending = Sending(conversation.phoneNumber.filter { it.isDigit() }).apply { state.set(SendState.CANCELLED) }
        sendings[transferId] = sending
        tellCancelled(transferId, sending)
        return WaitingFiles.Result.FAILED
    }

    /** How much of a waiting file has left. Null if it is still waiting for the partner. */
    fun waitingPercent(messageId: Long): Int? {
        val transferId = waitingTransfers[messageId] ?: return null
        if (!sentFiles.containsKey(transferId)) return null
        val session = activeTransfers[transferId] ?: return 100
        return if (session.fileSize <= 0) 0 else (session.bytesTransferred.get() * 100 / session.fileSize).toInt()
    }

    /** Until the partner has everything, or is silent */
    suspend fun awaitReceipt(messageId: Long) {
        val transferId = waitingTransfers.remove(messageId) ?: return
        while (true) {
            val file = sentFiles[transferId] ?: return
            if (System.currentTimeMillis() - file.lastNews > RECEIPT_WAIT_MS) return
            delay(500)
        }
    }

    /** The user has deleted the message */
    fun cancelWaiting(messageId: Long) {
        waitingTransfers.remove(messageId)?.let { cancelTransfer(it) }
    }

    /**
     * Verify that an audio file exists and is readable
     */
    private fun verifyAudioFile(uri: Uri): Boolean {
        return safeRun(TAG, context, defaultValue = false) {
            var verified = false

            try {
                // Check if file exists through content resolver
                context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                        if (sizeIndex >= 0) {
                            val size = cursor.getLong(sizeIndex)
                            LogUtils.d(context, TAG, "✅ Audio file exists, size: $size bytes")
                            verified = size > 0
                        }
                    }
                }

                // Also try to open input stream
                if (!verified) {
                    context.contentResolver.openInputStream(uri)?.use { stream ->
                        val testBuffer = ByteArray(1024)
                        val bytesRead = stream.read(testBuffer)
                        verified = bytesRead > 0
                        LogUtils.d(context, TAG, "✅ Audio file readable, first bytes: $bytesRead")
                    }
                }
            } catch (e: Exception) {
                LogUtils.e(context, TAG, "❌ Audio file verification failed: ${e.message}")
                verified = false
            }

            verified
        }
    }

    /**
     * Keep the read permission for a file chosen by the user, where the other app offers it.
     * Our own files (voice messages) need none, and many apps give only a temporary one:
     * it is enough, because the file is sent now. So a refusal is normal, not an error.
     */
    private fun takeUriPermission(uri: Uri) {
        if (uri.scheme != "content" || uri.authority?.startsWith(context.packageName) == true) return
        try {
            context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (e: SecurityException) {
            LogUtils.d(context, TAG, "Only a temporary permission for this file")
        }
    }

    // In FileTransferManager.kt - For SENDING

    private fun encodeChunkWithPrivacy(
        chunkData: ByteArray,
        conversation: ChatConversation,
        privacyLevel: FilePrivacyLevel
    ): String {
        val chatManager = this.chatManager ?: return Base64.encodeToString(chunkData, Base64.NO_WRAP)

        return when (privacyLevel) {
            FilePrivacyLevel.LOW -> {
                // LOW: Just Base64
                Base64.encodeToString(chunkData, Base64.NO_WRAP)
            }
            FilePrivacyLevel.MIDDLE -> {
                // MIDDLE: Encode bytes directly (NO Base64, NO encryption)
                val encoding = conversation.encoding
                val encodingPassword = conversation.encodingPassword ?: ""
                val base = EncryptionMapper.extractEncodingBase(encoding)

                LogUtils.d(context, TAG,
                    "📤 MIDDLE privacy: encoding=$encoding, base=$base, chunkSize=${chunkData.size}")

                // Encode i byte direttamente usando BaseXXXUtils
                BaseXXXUtils.encodeBytes(chunkData, base, encodingPassword)
            }
            FilePrivacyLevel.HIGH -> {
                // Use full SiSa encryption + encoding
                val encoding = conversation.encoding
                val encodingPassword = conversation.encodingPassword ?: ""
                val base = EncryptionMapper.extractEncodingBase(encoding)

                LogUtils.d(context, TAG,
                    "🔒 HIGH privacy: encoding=$encoding, base=$base")

                // Encrypt AND encode in one call
                SisaCrypto.encryptBytes(
                    context = context,
                    data = chunkData,
                    encodingBase = base,
                    encodingPassword = encodingPassword,
                    encryptionScheme = conversation.encryptionScheme,
                    phoneNumber = conversation.phoneNumber
                )
            }
        }
    }

    // For RECEIVING

    // Undo the protection applied to an OFFERX meta blob, using the chat's settings.
    private fun decodeMetaWithPrivacy(
        encMeta: String,
        conversation: ChatConversation,
        privacyLevel: Int
    ): ByteArray {
        val encoding = conversation.encoding
        val encodingPassword = conversation.encodingPassword ?: ""
        val base = EncryptionMapper.extractEncodingBase(encoding)
        return when (privacyLevel) {
            0 -> android.util.Base64.decode(encMeta, android.util.Base64.NO_WRAP)
            1 -> BaseXXXUtils.decodeToBytes(encMeta, base, encodingPassword)
            else -> SisaCrypto.decryptBytes(
                context = context,
                encodedData = encMeta,
                encodingBase = base,
                encodingPassword = encodingPassword,
                encryptionScheme = conversation.encryptionScheme,
                phoneNumber = conversation.phoneNumber,
                timestamp = 0
            )
        }
    }

    private fun decodeChunkWithPrivacy(
        encodedChunk: String,
        session: TransferSession,
        privacyLevel: Int,
        timestamp: Long = 0
    ): ByteArray {
        val encoding = session.encoding
        val encodingPassword = session.encodingPassword ?: ""
        val base = EncryptionMapper.extractEncodingBase(encoding)

        LogUtils.d(context, TAG,
            "🔓 Decoding chunk: privacyLevel=$privacyLevel, encoding=$encoding, base=$base, encodedLen=${encodedChunk.length}")

        return when (privacyLevel) {
            0 -> { // LOW
                // Solo Base64
                android.util.Base64.decode(encodedChunk, android.util.Base64.DEFAULT)
            }
            1 -> { // MIDDLE
                // Decodifica diretta dei byte (NO Base64, NO decryption)
                LogUtils.d(context, TAG,
                    "🔓 MIDDLE decoding: using BaseXXXUtils.decodeToBytes with base=$base")
                BaseXXXUtils.decodeToBytes(encodedChunk, base, encodingPassword)
            }
            2 -> { // HIGH
                // Decrypt + Decode
                SisaCrypto.decryptBytes(
                    context = context,
                    encodedData = encodedChunk,
                    encodingBase = base,
                    encodingPassword = encodingPassword,
                    encryptionScheme = session.encryptionScheme,
                    phoneNumber = session.phoneNumber,
                    timestamp = timestamp
                )
            }
            else -> {
                throw IllegalArgumentException("Unknown privacy level: $privacyLevel")
            }
        }
    }


    fun registerPseudoMessageForTransfer(transferId: String, pseudoMessageId: Long) {
        pendingPseudoMessages[transferId] = pseudoMessageId
        LogUtils.d(context, TAG, "📝 Registered pseudo message $pseudoMessageId for transfer $transferId")
    }

}

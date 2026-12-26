package solutions.semweb.nook.relaying

import solutions.semweb.nook.sms.SMSSender
import solutions.semweb.nook.crypto.EncryptionMapper
import solutions.semweb.nook.ChatConversation
import solutions.semweb.nook.R
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import solutions.semweb.nook.Constants
import solutions.semweb.nook.SharedPreferencesManager
import solutions.semweb.nook.chat.ChatManager
import solutions.semweb.nook.chat.ChatMessageView
import solutions.semweb.nook.crypto.CryptoManager
import solutions.semweb.nook.data.database.DatabaseManager
import solutions.semweb.nook.safeRun
import solutions.semweb.nook.safeRunSuspend

/**
 * Photos and other files for a partner who is not in the relay now. They are messages of the chat, encrypted on
 * this phone, and leave by themselves as soon as both are connected.
 *
 * To meet the partner a second line to his room stays open, also if another chat is on the screen or none. It is
 * closed after the sending, or if nobody comes for some time: it costs battery. It is opened again when NooK is used.
 */
class WaitingFiles(
    private val store: SharedPreferences,
    private val link: Link,
    private val scope: CoroutineScope,
    private val now: () -> Long = System::currentTimeMillis
) {
    enum class Result { SENT, FAILED, GONE }

    /** The rest of NooK, as seen from here */
    interface Link {
        /** False with "only SMS" */
        val isAllowed: Boolean
        suspend fun phoneOf(conversationId: Long): String?
        fun isPartnerHere(phoneNumber: String): Boolean
        fun holdLine(phoneNumber: String, hold: Boolean)
        /** GONE: the message or its file do not exist any more */
        suspend fun send(messageId: Long, conversationId: Long): Result
        /** Nothing more is waiting, or nobody comes */
        fun allLinesClosed()
        /** The partner may still ask for lost blocks */
        suspend fun awaitReceipt(messageId: Long)
    }

    companion object {
        private const val KEY = "files"
        private const val SERVICE_KEY = "waiting"
        private const val SMS_PAUSE_MS = 60_000L
        private const val MAX_LINES = 3
        private const val HOLD_MS = 15 * 60_000L
        private const val TICK_MS = 1_000L
        private const val PAUSE_MS = 10_000L            // after a failure
        private const val LONG_PAUSE_MS = 5 * 60_000L   // after several ones

        @Volatile private var instance: WaitingFiles? = null

        fun getInstance(context: Context): WaitingFiles = instance ?: synchronized(this) {
            instance ?: context.applicationContext.let {
                WaitingFiles(it.getSharedPreferences("waiting_files", Context.MODE_PRIVATE), AppLink(it),
                    CoroutineScope(Dispatchers.IO + SupervisorJob()))
            }.also { instance = it }
        }
    }

    // ---------- the SMS ----------

    private val lastSms = HashMap<Long, Long>()     // conversation -> when

    /** One SMS is enough for several files sent together */
    fun hasJustBeenTold(conversationId: Long): Boolean = synchronized(this) {
        now() - (lastSms[conversationId] ?: return false) < SMS_PAUSE_MS
    }

    /** Tells the partner to come. We stay connected, also if NooK is not on the screen any more. */
    fun tellPartner(context: Context, conversation: ChatConversation) {
        synchronized(this) {
            if (waitingFor(conversation.id).isEmpty()) return       // it has left in the meantime
            lastSms[conversation.id] = now()
            lines[conversation.id]?.nextAttempt = 0L        // he comes now: no pause for the failures of before
        }
        LineService.hold(context, SERVICE_KEY,
            context.getString(R.string.file_waits_for, conversation.contactName ?: conversation.phoneNumber), isUrgent = false)
        // The service ends together with the lines
        synchronized(this) { wantedUntil[conversation.id] = now() + HOLD_MS }
        keepLines(openChat = conversation.id)
        scope.launch {
            safeRunSuspend("WaitingFiles", context) {
                val sms = ChatManager.getInstance(context).encEncodeMessage(
                    context, WakeSms.create(now()), EncryptionMapper.ENCRYPTION_SISA,
                    conversation.encoding, conversation.encodingPassword, conversation.phoneNumber)
                SMSSender.sendSms(context, conversation.phoneNumber, sms)
            }
        }
    }

    private class Item(val conversationId: Long, val messageId: Long)

    private class Line(val phoneNumber: String) {
        var isSending = false
        var failures = 0
        var nextAttempt = 0L
    }

    private val wantedUntil = HashMap<Long, Long>()     // conversation -> how long its line is useful
    private val lines = HashMap<Long, Line>()           // conversation -> its open line
    private var watcher: Job? = null

    // Read once: it is asked very often
    private var items: List<Item> = store.getString(KEY, "").orEmpty().split(",").mapNotNull { text ->
        val (conversation, message) = text.split("/").takeIf { it.size == 2 } ?: return@mapNotNull null
        Item(conversation.toLongOrNull() ?: return@mapNotNull null, message.toLongOrNull() ?: return@mapNotNull null)
    }

    @Synchronized
    private fun save(changed: List<Item>) {
        items = changed
        store.edit().putString(KEY, changed.joinToString(",") { "${it.conversationId}/${it.messageId}" }).apply()
    }

    @Synchronized
    private fun waitingFor(conversationId: Long): List<Item> = items.filter { it.conversationId == conversationId }

    fun add(conversationId: Long, messageId: Long) {
        if (messageId <= 0) return
        synchronized(this) { save(items + Item(conversationId, messageId)) }
        keepLines()
    }

    /** The message has been deleted, or the file sent */
    @Synchronized
    fun remove(messageId: Long) {
        if (items.any { it.messageId == messageId }) save(items.filter { it.messageId != messageId })
    }

    /**
     * NooK is being used: the lines stay open for some time from now. May be called often.
     * @param openChat the chat on the screen comes before the others
     */
    fun keepLines(openChat: Long? = null) {
        if (synchronized(this) { items.isEmpty() } || !link.isAllowed) return
        synchronized(this) {
            // Then the most recent ones
            val wanted = items.asReversed().map { it.conversationId }.distinct()
                .sortedByDescending { it == openChat }.take(MAX_LINES)
            wantedUntil.keys.retainAll(wanted.toSet())
            for (id in wanted) wantedUntil[id] = now() + HOLD_MS
            if (watcher?.isActive != true) watcher = scope.launch { watch() }
        }
    }

    private suspend fun open(conversationId: Long) {
        val phone = link.phoneOf(conversationId)
        if (phone == null) {        // the chat has been deleted
            synchronized(this) {
                save(items.filter { it.conversationId != conversationId })
                wantedUntil.remove(conversationId)
            }
            return
        }
        synchronized(this) {
            lines[conversationId] = Line(phone)
            link.holdLine(phone, true)
        }
    }

    private suspend fun watch() {
        while (true) {
            synchronized(this) { wantedUntil.keys.filter { it !in lines } }.forEach { open(it) }
            val isOver = synchronized(this) {
                for ((id, line) in lines.toList()) {
                    if (line.isSending) continue
                    val isNeeded = link.isAllowed && now() < (wantedUntil[id] ?: 0L) && waitingFor(id).isNotEmpty()
                    if (!isNeeded) {
                        lines.remove(id)
                        wantedUntil.remove(id)
                        link.holdLine(line.phoneNumber, false)
                    } else if (now() >= line.nextAttempt && link.isPartnerHere(line.phoneNumber)) {
                        line.isSending = true
                        scope.launch {
                            try {
                                sendAll(id, line)
                            } finally {
                                line.isSending = false
                            }
                        }
                    }
                }
                val isIdle = lines.isEmpty() && wantedUntil.isEmpty()
                if (isIdle) {
                    watcher = null
                    link.allLinesClosed()
                }
                isIdle
            }
            if (isOver) return
            delay(TICK_MS)
        }
    }

    /** One after the other, in the order in which they have been written */
    private suspend fun sendAll(conversationId: Long, line: Line) {
        var last = 0L
        while (link.isAllowed) {
            val item = waitingFor(conversationId).firstOrNull() ?: break
            val result = link.send(item.messageId, conversationId)
            if (result == Result.FAILED) {
                line.failures++
                line.nextAttempt = now() + if (line.failures % 3 == 0) LONG_PAUSE_MS else PAUSE_MS
                break
            }
            line.failures = 0
            remove(item.messageId)
            if (result == Result.SENT) {
                last = item.messageId
                synchronized(this) { lastSms.remove(conversationId) }       // for the next file he can be told again
            }
        }
        if (last > 0) link.awaitReceipt(last)
    }

    private class AppLink(private val context: Context) : Link {
        private val prefs = SharedPreferencesManager.getInstance(context)
        private val relay = SignalingManager.getInstance(context)
        private val transfers = FileTransferManager.getInstance(context)
        private val chats: ChatManager by lazy {
            ChatManager.getInstance(context).also {
                // After a restart perhaps no chat has been opened yet
                relay.setChatManager(it)
                transfers.setChatManager(it)
            }
        }

        override val isAllowed: Boolean get() = !prefs.pureSmsMode && relay.isConfigured

        override suspend fun phoneOf(conversationId: Long): String? = chats.getConversationById(conversationId)?.phoneNumber

        override fun isPartnerHere(phoneNumber: String): Boolean = relay.isPeerInRoom(phoneNumber)

        override fun holdLine(phoneNumber: String, hold: Boolean) {
            val myPhone = safeRun("WaitingFiles", context, defaultValue = "") { CryptoManager.getOwnPhoneNumber(context) }
            if (myPhone.isNotEmpty()) relay.holdSecondLine(myPhone, phoneNumber, hold)
        }

        override suspend fun send(messageId: Long, conversationId: Long): Result {
            var result = Result.FAILED
            safeRunSuspend("WaitingFiles", context) {
                val entity = DatabaseManager.getInstance(context).database.chatMessageDao().findById(messageId)
                val conversation = chats.getConversationById(conversationId)
                val message = entity?.toDomain(context)
                result = when {
                    message == null || conversation == null -> Result.GONE
                    message.metadata == null -> Result.FAILED       // not readable now
                    else -> ChatMessageView(message).let {
                        if (it.isWaiting) transfers.sendWaiting(it, conversation) else Result.GONE
                    }
                }
            }
            if (result == Result.SENT) {
                context.sendBroadcast(Intent("${Constants.mainpackage}.FILE_SENT")
                    .putExtra("message_id", messageId)
                    .setPackage(context.packageName))       // only for NooK
            }
            return result
        }

        override suspend fun awaitReceipt(messageId: Long) = transfers.awaitReceipt(messageId)

        override fun allLinesClosed() = LineService.release(context, SERVICE_KEY)
    }
}

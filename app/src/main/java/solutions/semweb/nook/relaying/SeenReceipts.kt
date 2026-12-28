package solutions.semweb.nook.relaying

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import solutions.semweb.nook.Constants
import solutions.semweb.nook.SharedPreferencesManager
import solutions.semweb.nook.chat.ChatManager
import solutions.semweb.nook.chat.ChatMessageView
import solutions.semweb.nook.chat.SecureFiles
import solutions.semweb.nook.crypto.EncryptionMapper
import solutions.semweb.nook.data.database.DatabaseActor
import solutions.semweb.nook.data.database.DatabaseManager
import solutions.semweb.nook.safeRunSuspend

/**
 * "Seen": the message has been on the screen of the partner, or the file has been opened.
 *
 * - Off until the user wants it, and mutual: who does not tell it, does not see it either.
 * - Together and without the time. Through the relay: #FT-CTRL|seen|SEEN|m12,m13,f0a1b2c3
 *   m = id of the message on the phone of its sender, f = id of the file.
 *   The answer SEEN-OK contains what must not be told again.
 * - Without the relay with ONE short SMS for all the messages just read. It costs money, so there is no answer.
 *   The first id, then only the differences: ⇲S:1201;1;1;4
 * Older versions ignore both.
 */
class SeenReceipts(
    private val store: SharedPreferences,
    private val link: Link,
    private val now: () -> Long = System::currentTimeMillis
) {
    /** The rest of NooK, as seen from here */
    interface Link {
        val isEnabled: Boolean
        fun canSend(phoneNumber: String): Boolean
        suspend fun send(phoneNumber: String, command: String, payload: String): Boolean
        /** "Only SMS" is on: it makes no sense to wait for the relay */
        val isOnlySms: Boolean
        fun sendSms(phoneNumber: String, text: String): Boolean
        /** Puts the sign, only if it is a message that we have sent in this chat */
        suspend fun markSeen(messageId: Long, conversationId: Long)
    }

    companion object {
        const val ID = "seen"
        const val SEEN = "SEEN"
        const val CONFIRMED = "SEEN-OK"
        const val SMS_PREFIX = EncryptionMapper.RECEIPT_RESPONSE_PREFIX + "S:"
        const val KEY_SENDER_ID = "tx_id"       // of a received message: its id on the phone of the sender
        const val KEY_TOLD = "seen_told"        // of a received message: already in the list of the seen ones
        const val KEY_SEEN = "seen"             // of a sent message: the partner has seen it
        const val KEY_SEEN_TIME = "seen_time"    // of a sent message: local moment we learned it was read

        private const val MAX_WAITING = 300
        private const val MAX_AT_ONCE = 50
        private const val MAX_FILES = 500
        private const val REPEAT_MS = 30_000L
        private const val MAX_REPEAT_MS = 60 * 60_000L
        private const val SMS_CHARS = 45                // with prefix and encoding still one SMS
        private const val SMS_QUIET_MS = 3_000L         // the next message is perhaps being read
        private const val RELAY_WAIT_MS = 12_000L       // the relay is perhaps connecting

        /** The newest ones that fit into one SMS */
        fun packForSms(ids: List<Long>): Pair<String, List<Long>> {
            var text = ""
            var packed = emptyList<Long>()
            for (count in 1..ids.size) {
                val sorted = ids.takeLast(count).distinct().sorted()
                val attempt = sorted.mapIndexed { i, id -> if (i == 0) id else id - sorted[i - 1] }.joinToString(";")
                if (attempt.length > SMS_CHARS) break
                text = attempt
                packed = sorted
            }
            return text to packed
        }

        fun unpackFromSms(text: String): List<Long> {
            var id = 0L
            return text.split(";").take(MAX_AT_ONCE).map { part ->
                id += part.trim().toLongOrNull()?.takeIf { it > 0 } ?: return emptyList()
                id
            }
        }

        @Volatile private var instance: SeenReceipts? = null

        fun getInstance(context: Context): SeenReceipts = instance ?: synchronized(this) {
            instance ?: context.applicationContext.let {
                SeenReceipts(it.getSharedPreferences("seen_receipts", Context.MODE_PRIVATE), AppLink(it))
            }.also { instance = it }
        }

        private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

        /** For a file only when it has been opened, for all the rest when it has been on the screen */
        fun tell(context: Context, message: ChatMessageView, isOpened: Boolean = false) {
            val id = idOf(message, isOpened) ?: return
            if (!getInstance(context).add(message.message.conversationId, id)) return
            scope.launch {
                safeRunSuspend("SeenReceipts", context) {
                    DatabaseActor.getInstance(context).updateMessageMetadata(message.message.id, mapOf(KEY_TOLD to "true"))
                }
            }
        }

        fun idOf(message: ChatMessageView, isOpened: Boolean): String? = when {
            message.isOutgoing || message.isSeenTold || message.message.conversationId <= 0 -> null
            message.isFile ->
                if ((isOpened || message.isImage) && SecureFiles.isValidId(message.fileId)) "f" + message.fileId else null
            else -> message.senderId?.let { "m$it" }
        }
    }

    private class Attempt(val ids: List<String>, val count: Int, val at: Long)

    private val attempts = HashMap<Long, Attempt>()
    private val added = HashSet<String>()           // the lists on the screen do not know it yet
    private val sending = Mutex()
    private val lastAdded = HashMap<Long, Long>()   // chats with something for an SMS

    // ---------- the one who has seen ----------

    /** False if there is nothing to do */
    fun add(conversationId: Long, id: String): Boolean = synchronized(this) {
        if (!link.isEnabled || !added.add("$conversationId/$id")) return false
        save(waitingKey(conversationId), (read(waitingKey(conversationId)) - id + id).takeLast(MAX_WAITING))
        lastAdded[conversationId] = now()
        true
    }

    /** May be called often: it sends only if there is something new, or if no answer has come */
    suspend fun sendWaiting(conversationId: Long, phoneNumber: String, isLeaving: Boolean = false) {
        if (!link.isEnabled || !sending.tryLock()) return
        try {
            if (!link.canSend(phoneNumber)) {
                sendWaitingAsSms(conversationId, phoneNumber, isLeaving)
                return
            }
            val ids = synchronized(this) {
                val ids = read(waitingKey(conversationId)).takeLast(MAX_AT_ONCE)
                if (ids.isEmpty()) return
                val last = attempts[conversationId]?.takeIf { it.ids == ids }
                if (last != null && now() - last.at < minOf(REPEAT_MS shl minOf(last.count, 10), MAX_REPEAT_MS)) return
                attempts[conversationId] = Attempt(ids, (last?.count ?: -1) + 1, now())
                ids
            }
            link.send(phoneNumber, SEEN, ids.joinToString(","))
        } finally {
            sending.unlock()
        }
    }

    /** Files travel only through the relay: they wait for it. The same for what does not fit into one SMS. */
    private fun sendWaitingAsSms(conversationId: Long, phoneNumber: String, isLeaving: Boolean) {
        val (text, ids) = synchronized(this) {
            val since = lastAdded[conversationId] ?: return
            val quiet = if (link.isOnlySms) SMS_QUIET_MS else RELAY_WAIT_MS
            if (!isLeaving && now() - since < quiet) return
            lastAdded.remove(conversationId)
            // He has not answered twice through the relay: an older version, the SMS would be wasted
            if ((attempts[conversationId]?.count ?: 0) >= 1) return
            packForSms(read(waitingKey(conversationId)).filter { it[0] == 'm' }.mapNotNull { it.drop(1).toLongOrNull() })
        }
        if (ids.isEmpty() || !link.sendSms(phoneNumber, SMS_PREFIX + text)) return
        synchronized(this) {
            save(waitingKey(conversationId), read(waitingKey(conversationId)) - ids.map { "m$it" }.toSet())
        }
    }

    fun onConfirmed(conversationId: Long, payload: String) = synchronized(this) {
        attempts.remove(conversationId)
        save(waitingKey(conversationId), read(waitingKey(conversationId)) - idsIn(payload).toSet())
    }

    /** The user does not want to tell it any more: also what was waiting is not told */
    fun forgetWaiting() = synchronized(this) {
        store.edit().apply { store.all.keys.filter { it.startsWith("waiting_") }.forEach { remove(it) } }.apply()
        attempts.clear()
        lastAdded.clear()
        added.clear()
    }

    // ---------- the one who has sent ----------

    /** The partner knows only the id of the file */
    fun fileSent(fileId: String, messageId: Long) {
        if (messageId <= 0) return
        synchronized(this) { save("files", (read("files") + "$fileId=$messageId").takeLast(MAX_FILES)) }
    }

    suspend fun onSeen(phoneNumber: String, conversationId: Long, payload: String) {
        val done = ArrayList<String>()
        for (id in idsIn(payload)) {
            val messageId = if (id[0] == 'm') id.drop(1).toLongOrNull() else messageOf(id.drop(1))
            // The message with this file is not saved yet: the partner will tell it again
            if (messageId == null) continue
            if (link.isEnabled) link.markSeen(messageId, conversationId)
            done.add(id)
        }
        if (done.isNotEmpty()) link.send(phoneNumber, CONFIRMED, done.joinToString(","))
    }

    suspend fun onSeenBySms(conversationId: Long, text: String) {
        if (!link.isEnabled) return
        unpackFromSms(text.substringAfter(SMS_PREFIX)).forEach { link.markSeen(it, conversationId) }
    }

    private fun messageOf(fileId: String): Long? = synchronized(this) { read("files") }
        .lastOrNull { it.startsWith("$fileId=") }?.substringAfter('=')?.toLongOrNull()

    // ---------- store ----------

    private fun idsIn(payload: String): List<String> =
        payload.split(",").filter { SecureFiles.isValidId(it) && it.length > 1 && (it[0] == 'm' || it[0] == 'f') }
            .distinct().take(MAX_AT_ONCE)

    private fun waitingKey(conversationId: Long) = "waiting_$conversationId"

    private fun read(key: String): List<String> = store.getString(key, "").orEmpty().split(",").filter { it.isNotEmpty() }

    private fun save(key: String, values: List<String>) {
        store.edit().apply { if (values.isEmpty()) remove(key) else putString(key, values.joinToString(",")) }.apply()
    }

    private class AppLink(private val context: Context) : Link {
        private val prefs = SharedPreferencesManager.getInstance(context)
        private val signaling get() = SignalingManager.getInstance(context)

        override val isEnabled: Boolean get() = prefs.tellSeen

        override fun canSend(phoneNumber: String): Boolean =
            !prefs.pureSmsMode && signaling.isPeerInRoom(phoneNumber)

        override val isOnlySms: Boolean get() = prefs.pureSmsMode

        override fun sendSms(phoneNumber: String, text: String): Boolean =
            ChatManager.getInstance(context).sendSeenSms(phoneNumber, text)

        override suspend fun send(phoneNumber: String, command: String, payload: String): Boolean =
            canSend(phoneNumber) &&
                signaling.sendRelayMessage(phoneNumber.filter { it.isDigit() }, "#FT-CTRL|$ID|$command|$payload")

        override suspend fun markSeen(messageId: Long, conversationId: Long) {
            val entity = DatabaseManager.getInstance(context).database.chatMessageDao().findById(messageId) ?: return
            if (!entity.isOutgoing || entity.conversationId != conversationId) return
            if (!DatabaseActor.getInstance(context).updateMessageMetadata(messageId,
                    mapOf(KEY_SEEN to "true", KEY_SEEN_TIME to System.currentTimeMillis().toString()))) return
            context.sendBroadcast(Intent("${Constants.mainpackage}.MESSAGE_SEEN")
                .putExtra("message_id", messageId)
                .setPackage(context.packageName))       // only for NooK
        }
    }
}

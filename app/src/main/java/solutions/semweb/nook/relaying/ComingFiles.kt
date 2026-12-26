package solutions.semweb.nook.relaying

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import solutions.semweb.nook.R
import solutions.semweb.nook.SharedPreferencesManager
import solutions.semweb.nook.chat.ChatActivity
import solutions.semweb.nook.chat.ChatManager
import solutions.semweb.nook.crypto.CryptoManager
import solutions.semweb.nook.safeRun

/**
 * A partner has a file for us, and has told it with an SMS (see WakeSms). Nobody is asked: a second line to his room
 * is opened beside the chat on the screen, or in the background, the file arrives, and the line is closed again.
 * If that is not possible, a notification remains: at least the user knows that something is waiting.
 */
class ComingFiles(
    private val link: Link,
    private val scope: CoroutineScope,
    private val now: () -> Long = System::currentTimeMillis
) {
    /** The rest of NooK, as seen from here */
    interface Link {
        /** Allowed by the user, and not "only SMS" */
        val isAllowed: Boolean
        fun isPartnerHere(phoneNumber: String): Boolean
        fun holdLine(phoneNumber: String, hold: Boolean)
        /** Does nothing if there is no line */
        fun renewLine(phoneNumber: String)
        fun isReceiving(phoneNumber: String): Boolean
        /** How many files have arrived from him since NooK is running */
        fun receivedFrom(phoneNumber: String): Int
        /** "He is sending you a file", as long as the line is open */
        fun showArriving(phoneNumber: String)
        /** The line is closed. If nothing has arrived the user must know that a file is waiting. */
        fun showEnd(phoneNumber: String, hasArrived: Boolean)
    }

    companion object {
        private const val TICK_MS = 1_000L
        private const val NOBODY_MS = 3 * 60_000L       // he does not come
        private const val GONE_MS = 15_000L             // he has been here, and is not any more
        private const val DONE_MS = 20_000L             // he is here, but there are no more files
        private const val NOTHING_MS = 90_000L          // he is here, and nothing arrives

        @Volatile private var instance: ComingFiles? = null

        fun getInstance(context: Context): ComingFiles = instance ?: synchronized(this) {
            instance ?: ComingFiles(AppLink(context.applicationContext), CoroutineScope(Dispatchers.IO + SupervisorJob()))
                .also { instance = it }
        }
    }

    private val open = HashSet<String>()

    fun onWake(phoneNumber: String, sentAt: Long) {
        if (!link.isAllowed || now() - sentAt > WakeSms.VALID_MS) {
            link.showEnd(phoneNumber, hasArrived = false)
            return
        }
        if (link.isReceiving(phoneNumber)) return
        // He does not see us, or he would not have sent an SMS. If a line seems to be open it is dead: with the
        // screen off Android may cut the network without a word.
        link.renewLine(phoneNumber)
        synchronized(this) { if (!open.add(phoneNumber)) return }
        scope.launch {
            val before = link.receivedFrom(phoneNumber)
            try {
                link.showArriving(phoneNumber)
                link.holdLine(phoneNumber, true)
                waitForFiles(phoneNumber, before)
            } finally {
                link.holdLine(phoneNumber, false)
                synchronized(this@ComingFiles) { open.remove(phoneNumber) }
                link.showEnd(phoneNumber, link.receivedFrom(phoneNumber) > before)
            }
        }
    }

    private suspend fun waitForFiles(phoneNumber: String, before: Int) {
        val start = now()
        var lastSeen = 0L           // the partner
        var lastNews = 0L           // a file
        var arrived = before
        while (link.isAllowed) {
            val time = now()
            val isHere = link.isPartnerHere(phoneNumber)
            if (isHere) {
                if (lastSeen == 0L) lastNews = time
                lastSeen = time
            }
            val count = link.receivedFrom(phoneNumber)
            if (link.isReceiving(phoneNumber) || count != arrived) lastNews = time
            arrived = count

            val isOver = when {
                link.isReceiving(phoneNumber) -> false      // FileTransferManager knows when it is hopeless
                lastSeen == 0L -> time - start > NOBODY_MS
                !isHere -> time - lastSeen > GONE_MS
                else -> time - lastNews > if (arrived > before) DONE_MS else NOTHING_MS
            }
            if (isOver) return
            delay(TICK_MS)
        }
    }

    private class AppLink(private val context: Context) : Link {
        private val prefs = SharedPreferencesManager.getInstance(context)
        private val relay = SignalingManager.getInstance(context)
        private val transfers = FileTransferManager.getInstance(context)
        private val chats: ChatManager by lazy {
            ChatManager.getInstance(context).also {
                // Perhaps Android has started NooK only for this SMS
                relay.setChatManager(it)
                transfers.setChatManager(it)
            }
        }
        private val notifications get() = context.getSystemService(NotificationManager::class.java)

        override val isAllowed: Boolean get() = prefs.receiveOutsideChat && !prefs.pureSmsMode && relay.isConfigured

        override fun isPartnerHere(phoneNumber: String): Boolean = relay.isPeerInRoom(phoneNumber)

        override fun holdLine(phoneNumber: String, hold: Boolean) {
            if (hold) {
                chats
                transfers.ensureListeningForFileTransfers()
            }
            val myPhone = safeRun("ComingFiles", context, defaultValue = "") { CryptoManager.getOwnPhoneNumber(context) }
            if (myPhone.isNotEmpty()) relay.holdSecondLine(myPhone, phoneNumber, hold, owner = "coming")
        }

        override fun renewLine(phoneNumber: String) = relay.renewLine(phoneNumber)

        override fun isReceiving(phoneNumber: String): Boolean = transfers.isReceivingFrom(phoneNumber)
        override fun receivedFrom(phoneNumber: String): Int = transfers.receivedFrom(phoneNumber)

        override fun showArriving(phoneNumber: String) {
            notifications.cancel(notificationId(phoneNumber))
            LineService.hold(context, "coming $phoneNumber", context.getString(R.string.file_coming, nameOf(phoneNumber)), isUrgent = true)
        }

        override fun showEnd(phoneNumber: String, hasArrived: Boolean) {
            LineService.release(context, "coming $phoneNumber")
            if (hasArrived || prefs.pureSmsMode) return     // the arrived file has its own notification
            WebRTCFileTransferNotifier.createNotificationChannel(context)
            val openChat = PendingIntent.getActivity(
                context, notificationId(phoneNumber),
                Intent(context, ChatActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    .putExtra("phone_number", phoneNumber),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            notifications.notify(notificationId(phoneNumber),
                NotificationCompat.Builder(context, WebRTCFileTransferNotifier.INCOMING_OFFER_CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setContentTitle(context.getString(R.string.file_waits_for_you, nameOf(phoneNumber)))
                    .setContentText(context.getString(R.string.file_waits_open_chat))
                    .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                    .setAutoCancel(true)
                    .setContentIntent(openChat)
                    .build())
        }

        private fun nameOf(phoneNumber: String): String =
            chats.getConversation(phoneNumber)?.contactName?.takeIf { it.isNotBlank() } ?: phoneNumber

        private fun notificationId(phoneNumber: String) = ("coming" + phoneNumber.filter { it.isDigit() }).hashCode()
    }
}

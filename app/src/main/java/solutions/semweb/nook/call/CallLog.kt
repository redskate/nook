package solutions.semweb.nook.call

import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import solutions.semweb.nook.ChatMessage
import solutions.semweb.nook.Constants
import solutions.semweb.nook.R
import solutions.semweb.nook.chat.ChatManager
import solutions.semweb.nook.data.database.DatabaseActor
import solutions.semweb.nook.safeRunSuspend
import java.util.Locale

/** Every call leaves a line in the chat. It stays on this phone: nothing is sent. */
object CallLog {

    /** In the metadata of the message, encrypted like the text */
    const val KEY = "call"

    enum class Kind(val text: Int, val isMissed: Boolean = false) {
        TALKED_OUT(R.string.call_log_talked_out),
        TALKED_IN(R.string.call_log_talked_in),
        MISSED(R.string.call_log_missed, isMissed = true),
        REJECTED_BY_ME(R.string.call_log_rejected_by_me),
        I_SAID_LATER(R.string.call_log_i_said_later),
        TOO_LATE(R.string.call_log_too_late),
        CALLER_AWAY(R.string.call_log_caller_away),
        UNANSWERED(R.string.call_log_unanswered, isMissed = true),
        REJECTED(R.string.call_log_rejected, isMissed = true),
        LATER(R.string.call_log_later, isMissed = true),
        BUSY(R.string.call_log_busy, isMissed = true),
        CANCELLED(R.string.call_log_cancelled),
        I_WAS_AWAY(R.string.call_log_i_was_away, isMissed = true),
        FAILED(R.string.call_log_failed, isMissed = true);

        companion object {
            fun of(name: String?): Kind? = values().firstOrNull { it.name == name }
        }
    }

    /** What a call that has ended was. Null: nothing to write. */
    fun kindOf(before: CallPhase, end: CallState): Kind? = when {
        end.phase == CallPhase.IDLE -> if (before == CallPhase.RINGING) rejectedByMe(end) else null
        end.activeSince > 0 -> when {
            end.away -> Kind.I_WAS_AWAY
            end.partnerAway -> Kind.CALLER_AWAY
            end.incoming -> Kind.TALKED_IN
            else -> Kind.TALKED_OUT
        }
        end.incoming -> when (end.end) {
            CallEnd.NO_ANSWER -> Kind.MISSED
            CallEnd.CALLER_GONE -> Kind.TOO_LATE
            CallEnd.HUNG_UP -> if (before == CallPhase.RINGING) rejectedByMe(end) else null
            else -> null
        }
        else -> when (end.end) {
            CallEnd.NO_ANSWER -> Kind.UNANSWERED
            CallEnd.REJECTED -> if (end.later > 0) Kind.LATER else Kind.REJECTED
            CallEnd.BUSY -> Kind.BUSY
            CallEnd.HUNG_UP -> Kind.CANCELLED
            CallEnd.NO_PASSWORD, null -> null           // the call has not begun
            else -> Kind.FAILED
        }
    }

    private fun rejectedByMe(end: CallState) = if (end.later > 0) Kind.I_SAID_LATER else Kind.REJECTED_BY_ME

    fun duration(seconds: Long): String =
        if (seconds < 3600) String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60)
        else String.format(Locale.ROOT, "%d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60)

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    /** @param detail the duration, or the time when to call again */
    fun write(context: Context, phone: String, kind: Kind, detail: String = "", at: Long = System.currentTimeMillis()) {
        scope.launch {
            safeRunSuspend("CallLog", context) {
                val chat = ChatManager(context).getConversation(phone) ?: return@safeRunSuspend
                val name = chat.contactName?.takeIf { it.isNotBlank() } ?: chat.phoneNumber
                DatabaseActor.getInstance(context).addMessageToConversation(chat.phoneNumber, ChatMessage(
                    conversationId = chat.id,
                    text = context.getString(kind.text, name, detail),
                    sender = chat.phoneNumber,
                    timestamp = at,
                    // Only a missed call counts as a new message
                    isOutgoing = kind != Kind.MISSED,
                    isSent = true,
                    metadata = mapOf(KEY to kind.name)
                ))
                context.sendBroadcast(Intent("${Constants.mainpackage}.CHAT_UPDATED").setPackage(context.packageName))
            }
        }
    }
}

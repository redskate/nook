package solutions.semweb.nook.call

import java.security.SecureRandom

/**
 * The SMS that rings the phone of a partner who is not in the chat.
 * Always encrypted with SiSa. Short, to fit into one SMS: ☎<seconds>,<random>
 */
object CallSms {

    /** How long the caller waits, and the phone of the partner rings */
    const val VALID_MS = 90_000L

    private const val SIGN = "☎"
    private const val RANDOM_LENGTH = 5
    private val FORMAT = Regex("$SIGN([0-9a-z]{6,8}),([0-9a-z]{$RANDOM_LENGTH})")

    data class Request(val sentAt: Long, val id: String) {
        /** Time left to answer. Zero or less: too late. */
        fun remaining(now: Long): Long =
            if (sentAt - now > VALID_MS) 0 else minOf(VALID_MS, sentAt + VALID_MS - now)
    }

    fun create(now: Long): String {
        val random = SecureRandom()
        val id = (1..RANDOM_LENGTH).map { Character.forDigit(random.nextInt(36), 36) }.joinToString("")
        return "$SIGN${(now / 1000).toString(36)},$id"
    }

    fun parse(text: String): Request? {
        val match = FORMAT.matchEntire(text.trim()) ?: return null
        val seconds = match.groupValues[1].toLongOrNull(36) ?: return null
        return Request(seconds * 1000, match.groupValues[1] + match.groupValues[2])
    }
}

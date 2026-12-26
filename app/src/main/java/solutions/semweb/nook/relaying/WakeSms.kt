package solutions.semweb.nook.relaying

/**
 * The SMS that says: there is a file for you, come to the relay. Always encrypted with SiSa, or anybody could
 * make the phone connect. Short, to fit into one SMS: #FT-CTRL|w|W|<seconds>
 * Older versions take it for an unknown command of a file transfer, and ignore it.
 */
object WakeSms {

    const val PREFIX = "#FT-CTRL|w|W|"

    /** As long as the sender waits, see WaitingFiles */
    const val VALID_MS = 15 * 60_000L

    fun create(now: Long): String = PREFIX + (now / 1000).toString(36)

    /** When it has been sent */
    fun parse(text: String): Long? =
        text.trim().takeIf { it.startsWith(PREFIX) }?.removePrefix(PREFIX)
            ?.takeIf { it.length in 6..8 }?.toLongOrNull(36)?.takeIf { it > 0 }?.let { it * 1000 }
}

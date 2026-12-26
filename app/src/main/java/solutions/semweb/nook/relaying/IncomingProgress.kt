package solutions.semweb.nook.relaying

import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap

/**
 * How much of each arriving file is here, by id of the message shown in the chat.
 * Only in memory: a write in the database for every block would slow down the transfer.
 */
object IncomingProgress {

    data class State(val received: Long, val total: Long, val updatedAt: Long) {
        val percent: Int
            get() = if (total > 0) (received * 100 / total).toInt().coerceIn(0, 100) else 0
        val missing: Long get() = (total - received).coerceAtLeast(0)
    }

    /** Without news for so long, the transfer is considered interrupted */
    const val SILENCE_LIMIT_MS = 60_000L

    /** The speed is the average of this time */
    private const val SPEED_WINDOW_MS = 5_000L

    private val states = ConcurrentHashMap<Long, State>()

    /** Time and bytes received, only for the last seconds */
    private val history = ConcurrentHashMap<Long, ArrayDeque<Pair<Long, Long>>>()

    fun update(messageId: Long, received: Long, total: Long) {
        val now = System.currentTimeMillis()
        states[messageId] = State(received, total, now)
        val samples = history.getOrPut(messageId) { ArrayDeque() }
        synchronized(samples) {
            samples.addLast(now to received)
            forgetOld(samples, now)
        }
        if (total in 1..received) history.remove(messageId)     // everything is here
    }

    fun of(messageId: Long): State? = states[messageId]

    /** Bytes per second; 0 if nothing arrives, null if it is too early to say or the file is complete */
    fun speedOf(messageId: Long): Long? {
        val samples = history[messageId] ?: return null
        val state = states[messageId] ?: return null
        val now = System.currentTimeMillis()
        synchronized(samples) {
            forgetOld(samples, now)
            val (time, received) = samples.first
            val elapsed = now - time
            return if (elapsed < 1000) null else (state.received - received) * 1000 / elapsed
        }
    }

    /** At least one sample stays: with only an old one the speed is 0 */
    private fun forgetOld(samples: ArrayDeque<Pair<Long, Long>>, now: Long) {
        while (samples.size > 1 && now - samples.first.first > SPEED_WINDOW_MS) samples.removeFirst()
    }
}

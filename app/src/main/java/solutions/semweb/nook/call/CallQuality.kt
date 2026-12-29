package solutions.semweb.nook.call

import java.util.ArrayDeque

enum class Quality { INTERRUPTED, WEAK, GOOD }

/**
 * How well the voice of the partner arrives, seen from this phone.
 *
 * A packet every 60 or 120 ms is expected. Small delays are covered by the JitterBuffer, longer ones are heard
 * as holes: their length in the last seconds decides. Times in milliseconds.
 *
 * If the network is too narrow nothing gets lost at first: everything only comes later and later. Therefore the
 * time that has passed is also compared with the sound that has arrived.
 */
class CallQuality(private var lastAudioAt: Long) {

    companion object {
        private const val COVERED_MS = 400L             // about what the JitterBuffer can hide
        private const val WINDOW_MS = 8_000L
        private const val WEAK_HOLES_MS = 400L          // in the window: this is heard
        private const val GOOD_HOLES_MS = 120L          // ...and this is not: in between nothing changes
        private const val INTERRUPTED_AFTER = 2_000L
        private const val WEAK_UNSENT_MS = 600L         // of the window: could not leave
        private const val WEAK_LAG_MS = 700L
        private const val GOOD_LAG_MS = 300L
        private const val FORGIVE = 50L                 // 2%: after a change of network another delay is normal
    }

    private class Event(val at: Long, val size: Long)

    private val holes = ArrayDeque<Event>()
    private val unsent = ArrayDeque<Event>()
    private var lastNumber = 0L
    private var level = Quality.GOOD

    private var sound = 0L                      // all that the partner has sent until now, also what is missing
    private var leastDelay: Long? = null        // the clocks are different: only the changes count
    private var lag = 0L

    /** Since when nothing has arrived */
    val silentSince: Long @Synchronized get() = lastAudioAt

    /** @param number every packet has the next one: a jump means that some are missing */
    @Synchronized
    fun received(number: Long, now: Long, packetMs: Long) {
        val late = now - lastAudioAt - COVERED_MS
        val missing = if (lastNumber == 0L) 0L else (number - lastNumber - 1) * packetMs
        val hole = maxOf(late, missing)
        if (hole > 0) holes.add(Event(now, hole))
        sound += missing + packetMs
        val delay = now - sound
        val least = leastDelay?.let { minOf(delay, it + (now - lastAudioAt) / FORGIVE) } ?: delay
        leastDelay = least
        lag = delay - least
        lastNumber = number
        lastAudioAt = now
    }

    @Synchronized
    fun notSent(now: Long, packetMs: Long) {
        unsent.add(Event(now, packetMs))
    }

    /** Our own packets do not leave: the weak network is certainly the one of this phone */
    @Synchronized
    fun isOwnNetworkWeak(now: Long): Boolean {
        unsent.forget(now)
        return unsent.sumOf { it.size } >= WEAK_UNSENT_MS
    }

    @Synchronized
    fun check(now: Long): Quality {
        holes.forget(now)
        val silence = now - lastAudioAt
        val heard = holes.sumOf { it.size } + maxOf(0L, silence - COVERED_MS)
        level = when {
            silence > INTERRUPTED_AFTER -> Quality.INTERRUPTED
            heard >= WEAK_HOLES_MS || lag >= WEAK_LAG_MS || isOwnNetworkWeak(now) -> Quality.WEAK
            (heard > GOOD_HOLES_MS || lag > GOOD_LAG_MS) && level != Quality.GOOD -> Quality.WEAK
            else -> Quality.GOOD
        }
        return level
    }

    private fun ArrayDeque<Event>.forget(now: Long) {
        while (isNotEmpty() && now - peek()!!.at > WINDOW_MS) poll()
    }
}

/** When to beep: for every change, but not more often than every 10 seconds. While interrupted, again and again. */
class BeepClock {

    companion object {
        private const val PAUSE_MS = 10_000L
    }

    private var told = Quality.GOOD
    private var toldAt: Long? = null

    /** True: better, false: worse, null: no beep now */
    fun check(level: Quality, now: Long): Boolean? {
        toldAt?.let { if (now - it < PAUSE_MS) return null }
        if (level == told && level != Quality.INTERRUPTED) return null
        val better = level > told
        told = level
        toldAt = now
        return better
    }
}

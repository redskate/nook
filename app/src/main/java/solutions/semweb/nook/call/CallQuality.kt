package solutions.semweb.nook.call

import java.util.ArrayDeque

enum class Quality { INTERRUPTED, WEAK, GOOD }

/**
 * How well the voice of the partner arrives, seen from this phone.
 *
 * A packet every 60 ms is expected. Small delays are covered by the JitterBuffer, longer ones are heard
 * as holes: their length in the last seconds decides. Times in milliseconds.
 */
class CallQuality(private var lastAudioAt: Long) {

    companion object {
        private const val PACKET_MS = 60L
        private const val COVERED_MS = 400L             // about what the JitterBuffer can hide
        private const val WINDOW_MS = 8_000L
        private const val WEAK_HOLES_MS = 400L          // in the window: this is heard
        private const val GOOD_HOLES_MS = 120L          // ...and this is not: in between nothing changes
        private const val INTERRUPTED_AFTER = 2_000L
        private const val WEAK_UNSENT = 10              // packets of the window that could not leave: 0.6 s
    }

    private class Event(val at: Long, val size: Long)

    private val holes = ArrayDeque<Event>()
    private val unsent = ArrayDeque<Event>()
    private var lastNumber = 0L
    private var level = Quality.GOOD

    /** Since when nothing has arrived */
    val silentSince: Long @Synchronized get() = lastAudioAt

    /** @param number every packet has the next one: a jump means that some are missing */
    @Synchronized
    fun received(number: Long, now: Long) {
        val late = now - lastAudioAt - COVERED_MS
        val missing = if (lastNumber == 0L) 0L else (number - lastNumber - 1) * PACKET_MS
        val hole = maxOf(late, missing)
        if (hole > 0) holes.add(Event(now, hole))
        lastNumber = number
        lastAudioAt = now
    }

    @Synchronized
    fun notSent(now: Long) {
        unsent.add(Event(now, 1))
    }

    /** Our own packets do not leave: the weak network is certainly the one of this phone */
    @Synchronized
    fun isOwnNetworkWeak(now: Long): Boolean {
        unsent.forget(now)
        return unsent.size >= WEAK_UNSENT
    }

    @Synchronized
    fun check(now: Long): Quality {
        holes.forget(now)
        val silence = now - lastAudioAt
        val heard = holes.sumOf { it.size } + maxOf(0L, silence - COVERED_MS)
        level = when {
            silence > INTERRUPTED_AFTER -> Quality.INTERRUPTED
            heard >= WEAK_HOLES_MS || isOwnNetworkWeak(now) -> Quality.WEAK
            heard > GOOD_HOLES_MS && level != Quality.GOOD -> Quality.WEAK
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

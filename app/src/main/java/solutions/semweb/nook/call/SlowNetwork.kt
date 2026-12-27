package solutions.semweb.nook.call

/**
 * Only for tests (DEBUG): pretends that the network of this phone is narrow, to hear how the voice adapts.
 * What does not fit is lost, as in a really weak network. Counts also the packaging, see VoiceMode.
 */
class SlowNetwork(private val now: () -> Long = { CallEngine.now() }) {

    companion object {
        private const val PACKAGING = 82                // bytes: Internet, TLS, WebSocket
        private const val RESERVE_MS = 500L
        private const val MEASURE_MS = 3_000L
        private val STEPS = listOf(0, 25, 16, 10, 4)    // kbit/s, 0: as it is
    }

    /** Switched on by the tester for this call only: otherwise a DEBUG version behaves like the published one */
    @Volatile var isTesting = false
        private set
    @Volatile var kilobits = 0
        private set
    private var free = 0.0
    private var countedAt = 0L

    // What this phone has wanted to send in the last seconds: it shows whether the codec really obeys
    private val sent = ArrayDeque<Triple<Long, Int, Boolean>>()

    /** kbit/s, and how many of a hundred packets have been lost */
    @Synchronized
    fun measured(): Pair<Int, Int> {
        while (sent.isNotEmpty() && now() - sent.first().first > MEASURE_MS) sent.removeFirst()
        if (sent.isEmpty()) return 0 to 0
        return (sent.sumOf { it.second } * 8 / MEASURE_MS).toInt() to sent.count { !it.third } * 100 / sent.size
    }

    @Synchronized
    fun next() {
        kilobits = STEPS[(STEPS.indexOf(kilobits) + 1) % STEPS.size]
        free = 0.0
        countedAt = now()
    }

    @Synchronized
    fun toggle() {
        isTesting = !isTesting
        kilobits = 0
    }

    @Synchronized
    fun reset() {
        isTesting = false
        kilobits = 0
    }

    /** May this packet leave? */
    @Synchronized
    fun lets(size: Int): Boolean = fits(size).also {
        sent.addLast(Triple(now(), size + PACKAGING, it))
        while (sent.size > 100) sent.removeFirst()
    }

    private fun fits(size: Int): Boolean {
        if (kilobits == 0) return true
        val perMilli = kilobits / 8.0                   // bytes
        val time = now()
        free = (free + (time - countedAt) * perMilli).coerceAtMost(maxOf(RESERVE_MS * perMilli, 400.0))
        countedAt = time
        if (free < size + PACKAGING) return false
        free -= size + PACKAGING
        return true
    }
}

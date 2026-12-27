package solutions.semweb.nook.call

/**
 * How much the voice needs. The encryption is always the same: it is only 24 bytes of a packet.
 * With fewer packets there is also less packaging: that weighs almost as much as the voice.
 */
enum class VoiceMode(val bitRate: Int, val framesPerPacket: Int, val kind: AmrKind = AmrKind.WIDE) {
    NORMAL(23_850, 3),          // about 38 kbit/s on the network
    SAVING(12_650, 6),          // about 20: still the HD voice of the telephone networks
    MINIMUM(6_600, 6),          // about 14: muffled, but understandable
    NARROW(4_750, 12, AmrKind.NARROW);      // about 9: like an old telephone, and a quarter of a second later

    companion object {
        fun of(number: Int?): VoiceMode? = values().getOrNull(number ?: -1)
    }
}

/**
 * With a weak network the voice needs less, by itself: first a little, then as little as possible.
 * When the network is good again for a while, it goes back step by step. If that was too early, the next time
 * it waits longer: a voice that changes all the time is worse than a simple one.
 *
 * Both phones tell each other what they wish, and both send what the weaker one needs.
 */
class VoiceSaver {

    companion object {
        private const val NEXT_STEP = 10_000L           // CallQuality looks at the last 8 seconds
        private const val PATIENCE = 60_000L
        private const val MAX_PATIENCE = 4 * 60_000L
        private const val PARTNER_VALID = 40_000L       // he repeats his wish
        private const val HOPELESS = 15_000L
    }

    /** An older NooK would make noise of it */
    @Volatile var partnerKnowsNarrow = false

    /** What this phone needs */
    @Volatile var wish = VoiceMode.NORMAL
        private set
    private var changedAt = 0L
    private var goodSince: Long? = null
    private var badSince: Long? = null
    private var raisedAt: Long? = null
    private var patience = PATIENCE

    private var partnerWish = VoiceMode.NORMAL
    private var partnerAt = 0L

    @Synchronized
    fun partner(mode: VoiceMode, now: Long) {
        partnerWish = mode
        partnerAt = now
    }

    /** @return what must be sent now */
    @Synchronized
    fun check(level: Quality, now: Long): VoiceMode {
        if (level == Quality.GOOD) onGood(now) else onBad(level, now)
        return mode(now)
    }

    private fun mode(now: Long): VoiceMode {
        val his = if (now - partnerAt < PARTNER_VALID) partnerWish else VoiceMode.NORMAL
        return minOf(maxOf(wish, his), last)
    }

    private val last: VoiceMode get() = if (partnerKnowsNarrow) VoiceMode.NARROW else VoiceMode.MINIMUM

    /** Only what the partner understands */
    val wishToTell: VoiceMode @Synchronized get() = minOf(wish, last)

    /** Not even the smallest voice is enough */
    @Synchronized
    fun isHopeless(now: Long): Boolean {
        val since = badSince ?: return false
        return mode(now) == last && now - since >= HOPELESS && now - changedAt >= HOPELESS
    }

    private fun onGood(now: Long) {
        badSince = null
        val since = goodSince ?: now.also { goodSince = it }
        if (wish == VoiceMode.NORMAL) {
            if (now - since >= MAX_PATIENCE) patience = PATIENCE
        } else if (now - since >= patience) {
            change(VoiceMode.values()[wish.ordinal - 1], now)
            raisedAt = now
            goodSince = now
        }
    }

    private fun onBad(level: Quality, now: Long) {
        goodSince = null
        if (badSince == null) badSince = now
        raisedAt?.let { if (now - it < patience) patience = (patience * 2).coerceAtMost(MAX_PATIENCE) }
        raisedAt = null
        when {
            level == Quality.INTERRUPTED && wish < VoiceMode.MINIMUM -> change(VoiceMode.MINIMUM, now)
            wish == VoiceMode.NORMAL -> change(VoiceMode.SAVING, now)
            wish < last && now - changedAt >= NEXT_STEP -> change(VoiceMode.values()[wish.ordinal + 1], now)
        }
    }

    private fun change(mode: VoiceMode, now: Long) {
        if (mode == wish) return
        wish = mode
        changedAt = now
    }
}

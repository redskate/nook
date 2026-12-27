package solutions.semweb.nook.call

import java.util.ArrayDeque

/**
 * The audio arrives irregularly and must be played regularly.
 *
 * Keeps a small reserve of 20 ms frames: more when the network is irregular, less when it is good.
 * After a jam the audio arrives all together: the excess is dropped, so the delay does not stay.
 */
class JitterBuffer {

    companion object {
        private const val MARGIN = 3                    // 60 ms more than one packet
        private const val MAX_RESERVE = 25              // 500 ms
        private const val TOLERANCE = 6                 // above the reserve: drop the silent frames
        private const val HURRY = 15                    // above the reserve: drop also one frame every 4
        private const val JAM = 40                      // above the reserve: jump
        private const val CALM_FRAMES = 500             // 10 s without holes
        private const val SILENCE_LEVEL = 200           // average amplitude, of 32767

        fun isSilent(frame: ShortArray): Boolean {
            var sum = 0L
            for (sample in frame) sum += if (sample < 0) -sample.toInt() else sample.toInt()
            return sum < SILENCE_LEVEL.toLong() * frame.size
        }
    }

    private val frames = ArrayDeque<ShortArray>()
    private var smallest = VoiceMode.NORMAL.framesPerPacket + MARGIN
    private var reserve = smallest
    private var filling = true
    private var calm = 0
    private var count = 0

    val size: Int @Synchronized get() = frames.size

    /** With longer packets the reserve must last until the next one */
    @Synchronized
    fun expect(framesPerPacket: Int) {
        smallest = framesPerPacket + MARGIN
        reserve = maxOf(reserve, smallest)
    }

    @Synchronized
    fun put(frame: ShortArray) {
        frames.add(frame)
        if (frames.size > reserve + JAM) {
            while (frames.size > reserve) frames.poll()
        }
    }

    /** The next 20 ms, or null: play silence */
    @Synchronized
    fun next(): ShortArray? {
        if (filling) {
            if (frames.size < reserve) return null
            filling = false
        }
        var frame = frames.poll()
        if (frame == null) {
            filling = true
            calm = 0
            reserve = (reserve + 3).coerceAtMost(MAX_RESERVE)
            return null
        }

        count++
        val excess = frames.size - reserve
        if (excess > TOLERANCE && isSilent(frame) || excess > HURRY && count % 4 == 0) {
            frame = frames.poll()
        }

        if (++calm >= CALM_FRAMES) {
            calm = 0
            reserve = (reserve - 1).coerceAtLeast(smallest)
        }
        return frame
    }
}

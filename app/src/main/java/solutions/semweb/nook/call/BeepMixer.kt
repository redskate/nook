package solutions.semweb.nook.call

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Two soft tones in the earpiece: high-low if the connection gets worse, low-high if it gets better.
 *
 * They must not cover the voice: they wait for a pause of the partner. If he does not make one, or starts
 * to talk again, they stay well below his voice.
 */
class BeepMixer {

    companion object {
        private const val HIGH_HZ = 784.0               // G5 and C5: a fifth
        private const val LOW_HZ = 523.25
        private const val TONE = VoicePacket.SAMPLE_RATE * 140 / 1000
        private const val GAP = VoicePacket.SAMPLE_RATE * 40 / 1000
        private const val FADE = VoicePacket.SAMPLE_RATE * 20 / 1000
        private const val LOUDNESS = 2_200.0            // of 32767: about like a normal voice
        private const val UNDER_VOICE = 0.3
        private const val PAUSE_FRAMES = 8              // 160 ms
        private const val MAX_WAIT_FRAMES = 200         // 4 s

        private fun beep(first: Double, second: Double) = DoubleArray(TONE + GAP + TONE).also {
            tone(it, 0, first)
            tone(it, TONE + GAP, second)
        }

        private fun tone(into: DoubleArray, start: Int, hz: Double) {
            for (i in 0 until TONE) {
                val edge = minOf(i, TONE - 1 - i, FADE).toDouble() / FADE
                val fade = 0.5 - 0.5 * cos(PI * edge)       // without it, it clicks
                into[start + i] = LOUDNESS * fade * sin(2 * PI * hz * i / VoicePacket.SAMPLE_RATE)
            }
        }

        private val WORSE = beep(HIGH_HZ, LOW_HZ)
        private val BETTER = beep(LOW_HZ, HIGH_HZ)
    }

    @Volatile private var requested: DoubleArray? = null
    private var waited = 0
    private var pause = 0
    private var playing: DoubleArray? = null
    private var position = 0
    private var volume = 1.0

    fun request(better: Boolean) {
        requested = if (better) BETTER else WORSE
    }

    /** @param voice the next 20 ms, null if there are none. Returns what to play, null for silence. */
    fun mix(voice: ShortArray?): ShortArray? {
        val isPause = voice == null || JitterBuffer.isSilent(voice)
        pause = if (isPause) pause + 1 else 0

        if (playing == null) {
            val next = requested ?: return voice
            if (pause < PAUSE_FRAMES && ++waited < MAX_WAIT_FRAMES) return voice
            requested = null
            waited = 0
            playing = next
            position = 0
            volume = if (isPause) 1.0 else UNDER_VOICE
        }

        val beep = playing!!
        val result = voice?.copyOf() ?: ShortArray(VoicePacket.FRAME_SAMPLES)
        val wanted = if (isPause) 1.0 else UNDER_VOICE
        val step = (wanted - volume) / result.size
        for (i in result.indices) {
            volume += step
            if (position == beep.size) break
            result[i] = (result[i] + beep[position++] * volume).toInt().coerceIn(-32768, 32767).toShort()
        }
        volume = wanted
        if (position == beep.size) playing = null
        return result
    }
}

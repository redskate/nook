package solutions.semweb.nook.call

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Between the 16 kHz of the microphone and the 8 kHz of the classic telephone. Everything above 3600 Hz is taken
 * away before: otherwise it would come back as a false tone.
 */
class HalfRate {

    companion object {
        private const val TAPS = 63
        private const val CUT = 3_600.0 / 16_000
        private val FILTER = FloatArray(TAPS).also { taps ->
            val middle = TAPS / 2
            var sum = 0.0
            for (i in taps.indices) {
                val x = i - middle
                val ideal = if (x == 0) 2 * CUT else sin(2 * PI * CUT * x) / (PI * x)
                val value = ideal * (0.54 - 0.46 * cos(2 * PI * i / (TAPS - 1)))
                taps[i] = value.toFloat()
                sum += value
            }
            for (i in taps.indices) taps[i] = (taps[i] / sum).toFloat()
        }
    }

    // The end of the last piece: there must be no click between two of them
    private val past = FloatArray(TAPS - 1)

    private fun filter(input: FloatArray): FloatArray {
        val all = past + input
        input.indices.let { range ->
            val output = FloatArray(input.size)
            for (i in range) {
                var sum = 0f
                for (k in 0 until TAPS) sum += FILTER[k] * all[i + k]
                output[i] = sum
            }
            all.copyInto(past, 0, all.size - past.size, all.size)
            return output
        }
    }

    private fun Float.toSample(): Short = roundToInt().coerceIn(-32768, 32767).toShort()

    /** 16 kHz -> 8 kHz */
    fun down(input: ShortArray): ShortArray {
        val clean = filter(FloatArray(input.size) { input[it].toFloat() })
        return ShortArray(input.size / 2) { clean[it * 2].toSample() }
    }

    /** 8 kHz -> 16 kHz */
    fun up(input: ShortArray): ShortArray {
        val spread = FloatArray(input.size * 2) { if (it % 2 == 0) input[it / 2] * 2f else 0f }
        val clean = filter(spread)
        return ShortArray(clean.size) { clean[it].toSample() }
    }
}

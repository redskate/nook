package solutions.semweb.nook.relaying

import java.io.InputStream
import java.util.BitSet

/** Which blocks of an arriving file are here, and which ones have to be asked again */
class FileBlocks(val total: Int) {

    private val arrived = BitSet(total)

    /** Last sign of life of the sender */
    @Volatile var lastNews: Long = System.currentTimeMillis()

    /** Requests answered without a single new block: something is wrong, better to stop */
    private var arrivedAtLastRequest = -1
    private var uselessRequests = 0

    val count: Int get() = synchronized(arrived) { arrived.cardinality() }
    val missing: Int get() = total - count
    val isComplete: Boolean get() = missing == 0

    fun has(index: Int): Boolean = synchronized(arrived) { arrived.get(index) }

    fun add(index: Int) = synchronized(arrived) { arrived.set(index) }

    /** False if the last requests have brought nothing */
    fun isWorthAsking(): Boolean {
        val now = count
        uselessRequests = if (now == arrivedAtLastRequest) uselessRequests + 1 else 0
        arrivedAtLastRequest = now
        return uselessRequests < MAX_USELESS_REQUESTS
    }

    /** For example "3-7,12": at most MAX_RANGES pieces, the rest is asked in the next round */
    fun missingRanges(): String = synchronized(arrived) {
        val ranges = mutableListOf<String>()
        var first = arrived.nextClearBit(0)
        while (first < total && ranges.size < MAX_RANGES) {
            val next = arrived.nextSetBit(first)
            val last = if (next < 0) total - 1 else next - 1
            ranges.add(if (first == last) "$first" else "$first-$last")
            first = arrived.nextClearBit(last + 1)
        }
        ranges.joinToString(",")
    }

    companion object {
        const val MAX_RANGES = 300
        const val MAX_USELESS_REQUESTS = 3

        /** The contrary of missingRanges(). What does not belong to the file is ignored. */
        fun parseRanges(text: String, total: Int): BitSet {
            val wanted = BitSet(total)
            text.split(",").take(MAX_RANGES).forEach { range ->
                val first = range.substringBefore('-').toIntOrNull() ?: return@forEach
                val last = range.substringAfter('-').toIntOrNull() ?: return@forEach
                if (first in 0 until total && last in first until total) wanted.set(first, last + 1)
            }
            return wanted
        }

        /** Fills the buffer: a single read() may bring less, and all the blocks would be shifted */
        fun readBlock(input: InputStream, buffer: ByteArray): Int {
            var size = 0
            while (size < buffer.size) {
                val read = input.read(buffer, size, buffer.size - size)
                if (read < 0) break
                size += read
            }
            return size
        }
    }
}

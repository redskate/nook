package solutions.semweb.nook.call

/** AMR-WB, the "HD voice" of the telephone networks: 16 kHz, one frame every 20 ms */
object AmrWb {
    const val MIME = "audio/amr-wb"
    const val SAMPLE_RATE = 16_000
    const val BIT_RATE = 23_850                     // constant: the size of the packets says nothing about the words
    const val FRAME_SAMPLES = 320                   // 20 ms
    const val FRAMES_PER_PACKET = 3                 // 60 ms

    // Bytes after the header byte, for every type of frame. -1: not valid
    private val SIZES = intArrayOf(17, 23, 32, 36, 40, 46, 50, 58, 60, 5, -1, -1, -1, -1, 0, 0)

    /** Divides the bytes into frames, header included. Stops at the first byte that is not valid. */
    fun split(data: ByteArray): List<ByteArray> {
        val frames = ArrayList<ByteArray>()
        var position = 0
        while (position < data.size) {
            val size = SIZES[(data[position].toInt() shr 3) and 0x0F]
            val end = position + 1 + size
            if (size < 0 || end > data.size) break
            frames.add(data.copyOfRange(position, end))
            position = end
        }
        return frames
    }
}

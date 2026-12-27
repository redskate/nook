package solutions.semweb.nook.call

/**
 * The two voices of the telephone networks, one frame every 20 ms, constant bit rate (see VoiceMode):
 * the size of the packets says nothing about the words.
 */
enum class AmrKind(val mime: String, val sampleRate: Int, private val sizes: IntArray) {
    /** "HD voice": 50 to 7000 Hz */
    WIDE("audio/amr-wb", 16_000, intArrayOf(17, 23, 32, 36, 40, 46, 50, 58, 60, 5, -1, -1, -1, -1, 0, 0)),
    /** The classic telephone: 300 to 3400 Hz */
    NARROW("audio/3gpp", 8_000, intArrayOf(12, 13, 15, 17, 19, 20, 26, 31, 5, -1, -1, -1, -1, -1, -1, 0));

    /** Divides the bytes into frames, header included. Stops at the first byte that is not valid. */
    fun split(data: ByteArray, from: Int = 0): List<ByteArray> {
        val frames = ArrayList<ByteArray>()
        var position = from
        while (position < data.size) {
            val size = sizes[(data[position].toInt() shr 3) and 0x0F]       // without the header byte
            val end = position + 1 + size
            if (size < 0 || end > data.size) break
            frames.add(data.copyOfRange(position, end))
            position = end
        }
        return frames
    }
}

/** What travels: some frames of the wide voice, or a mark and some frames of the narrow one */
object VoicePacket {
    const val FRAME_MS = 20L
    const val SAMPLE_RATE = 16_000                  // of microphone and earpiece, always
    const val FRAME_SAMPLES = 320                   // 20 ms
    private const val NARROW_MARK = 0xFF.toByte()   // never the beginning of a frame

    fun begin(kind: AmrKind): ByteArray = if (kind == AmrKind.NARROW) byteArrayOf(NARROW_MARK) else ByteArray(0)

    fun kindOf(packet: ByteArray): AmrKind =
        if (packet.isNotEmpty() && packet[0] == NARROW_MARK) AmrKind.NARROW else AmrKind.WIDE

    fun frames(packet: ByteArray): List<ByteArray> = kindOf(packet).let { it.split(packet, begin(it).size) }

    /** How long the sound of a packet is */
    fun millis(packet: ByteArray): Long = frames(packet).size * FRAME_MS
}

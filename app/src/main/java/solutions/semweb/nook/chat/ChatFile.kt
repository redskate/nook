package solutions.semweb.nook.chat

import android.media.MediaDataSource
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** The content of a file of the chat, wherever and however it is kept. The readers get it in clear, in memory. */
class ChatFile(val length: Long, private val open: () -> Reader) {

    /** Reads from any position, and throws an IOException if the content has been changed */
    interface Reader : Closeable {
        /** @return the bytes read, -1 at the end */
        fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int
    }

    fun input(): InputStream = ReaderStream(open())

    /** For the players of Android: they need no file */
    fun mediaSource(): MediaDataSource = ReaderSource(length, open())

    private class ReaderStream(private val reader: Reader) : InputStream() {
        private var position = 0L

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(buffer: ByteArray, offset: Int, size: Int): Int {
            if (size == 0) return 0
            val read = reader.readAt(position, buffer, offset, size)
            if (read > 0) position += read
            return read
        }

        override fun close() = reader.close()
    }

    private class ReaderSource(private val length: Long, private val reader: Reader) : MediaDataSource() {
        override fun getSize(): Long = length
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int =
            if (size == 0) 0 else reader.readAt(position, buffer, offset, size)
        override fun close() = reader.close()
    }

    private class PlainReader(file: File) : Reader {
        private val input = RandomAccessFile(file, "r")

        @Synchronized
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            input.seek(position)
            return input.read(buffer, offset, size)
        }

        override fun close() = input.close()
    }

    private class MemoryReader(private val bytes: ByteArray) : Reader {
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (position >= bytes.size) return -1
            val count = minOf(size, bytes.size - position.toInt())
            System.arraycopy(bytes, position.toInt(), buffer, offset, count)
            return count
        }

        override fun close() = Unit
    }

    companion object {
        /** A file not encrypted, for example received by an older version */
        fun of(file: File): ChatFile? =
            if (file.isFile && file.length() > 0 && file.canRead()) ChatFile(file.length()) { PlainReader(file) } else null

        fun of(bytes: ByteArray) = ChatFile(bytes.size.toLong()) { MemoryReader(bytes) }

        // An activity gets only a number: neither the content nor the key leave the memory of NooK
        private val handedOver = ConcurrentHashMap<String, ChatFile>()

        fun handOver(file: ChatFile): String = UUID.randomUUID().toString().also { handedOver[it] = file }
        fun taken(ticket: String?): ChatFile? = ticket?.let { handedOver[it] }
        fun forget(ticket: String?) {
            if (ticket != null) handedOver.remove(ticket)
        }
    }
}

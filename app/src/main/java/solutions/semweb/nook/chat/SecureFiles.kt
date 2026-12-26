package solutions.semweb.nook.chat

import android.content.Context
import android.util.Base64
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The received files, in the private area of NooK: no other app can reach it.
 *
 * Every file is encrypted with its own random key (AES-256-GCM), and the key is only in the message, in the
 * encrypted database. Without the message nobody can read the file any more.
 *
 * The file is divided in blocks, each one encrypted alone, so that a video can be played from any point without
 * ever writing it in clear. Number of the block, length and id of the file are authenticated with every block:
 * exchanged, missing or changed blocks are recognized.
 */
object SecureFiles {

    private const val BLOCK = 64 * 1024
    private const val TAG_BYTES = 16
    private val MAGIC = "NKF1".toByteArray()
    private val HEADER = MAGIC.size + 8

    /** Encrypts the content and returns the key to keep in the message */
    fun store(context: Context, fileId: String, content: File): String =
        store(context, fileId, content.length()) { content.inputStream() }

    /** @throws IOException also if the length is not the right one */
    fun store(context: Context, fileId: String, length: Long, content: () -> InputStream): String {
        val target = fileOf(context, fileId) ?: throw IOException("Bad id of the file")
        target.parentFile?.mkdirs()
        val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val temporary = File(target.path + ".part")
        try {
            content().use { encrypt(it, length, temporary, key, fileId) }
            if (!temporary.renameTo(target)) throw IOException("Cannot rename")
        } finally {
            temporary.delete()
        }
        return Base64.encodeToString(key, Base64.NO_WRAP)
    }

    fun open(context: Context, fileId: String, key: String): ChatFile? {
        val file = fileOf(context, fileId)?.takeIf { it.isFile } ?: return null
        return try {
            open(file, Base64.decode(key, Base64.NO_WRAP), fileId)
        } catch (e: IOException) {
            null
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    /** How many files are there, also if their messages are not known yet */
    fun count(context: Context): Int =
        File(context.noBackupFilesDir, "files_in_chat").list().orEmpty().count { isValidId(it) }

    fun delete(context: Context, fileId: String) {
        fileOf(context, fileId)?.delete()
    }

    /** The id comes from the partner and becomes the name of a file: nothing else than letters and digits */
    fun isValidId(fileId: String): Boolean =
        fileId.length in 1..64 && fileId.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' }

    private fun fileOf(context: Context, fileId: String): File? =
        if (isValidId(fileId)) File(File(context.noBackupFilesDir, "files_in_chat"), fileId) else null

    // ---------- format ----------

    fun encrypt(input: InputStream, length: Long, target: File, key: ByteArray, fileId: String) {
        DataOutputStream(target.outputStream().buffered()).use { output ->
            output.write(MAGIC)
            output.writeLong(length)
            val buffer = ByteArray(BLOCK)
            var index = 0
            var done = 0L
            while (done < length) {
                val size = minOf(BLOCK.toLong(), length - done).toInt()
                var read = 0
                while (read < size) {
                    val count = input.read(buffer, read, size - read)
                    if (count < 0) throw IOException("The file is shorter than expected")
                    read += count
                }
                output.write(cipher(Cipher.ENCRYPT_MODE, key, index, length, fileId).doFinal(buffer, 0, size))
                done += size
                index++
            }
        }
    }

    fun open(file: File, key: ByteArray, fileId: String): ChatFile {
        val length = RandomAccessFile(file, "r").use {
            val magic = ByteArray(MAGIC.size)
            it.readFully(magic)
            if (!magic.contentEquals(MAGIC)) throw IOException("Unknown format")
            it.readLong()
        }
        val blocks = (length + BLOCK - 1) / BLOCK
        if (length < 0 || file.length() != HEADER + length + blocks * TAG_BYTES) throw IOException("Wrong length")
        return ChatFile(length) { BlockReader(file, length, key, fileId) }
    }

    private class BlockReader(
        file: File, private val length: Long, private val key: ByteArray, private val fileId: String
    ) : ChatFile.Reader {
        private val input = RandomAccessFile(file, "r")
        private var current = ByteArray(0)
        private var currentIndex = -1

        @Synchronized
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (position < 0 || position >= length) return -1
            val index = (position / BLOCK).toInt()
            if (index != currentIndex) load(index)
            val from = (position % BLOCK).toInt()
            val count = minOf(size, current.size - from)
            System.arraycopy(current, from, buffer, offset, count)
            return count
        }

        private fun load(index: Int) {
            val size = minOf(BLOCK.toLong(), length - index.toLong() * BLOCK).toInt()
            val encrypted = ByteArray(size + TAG_BYTES)
            input.seek(HEADER + index.toLong() * (BLOCK + TAG_BYTES))
            input.readFully(encrypted)
            try {
                current = cipher(Cipher.DECRYPT_MODE, key, index, length, fileId).doFinal(encrypted)
                currentIndex = index
            } catch (e: GeneralSecurityException) {
                currentIndex = -1
                throw IOException("The file has been changed", e)
            }
        }

        @Synchronized
        override fun close() = input.close()
    }

    /** The key is used for one file only, written once: so the number of the block is enough as IV */
    private fun cipher(mode: Int, key: ByteArray, index: Int, length: Long, fileId: String): Cipher {
        val iv = ByteBuffer.allocate(12).putInt(8, index).array()
        return Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BYTES * 8, iv))
            updateAAD(ByteBuffer.allocate(12).putInt(index).putLong(length).array())
            updateAAD(fileId.toByteArray())
        }
    }
}

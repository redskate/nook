package solutions.semweb.nook.chat

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.zip.ZipInputStream
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * The file of a chat backup: a ZIP with chat.json (for NooK), chat.html (for reading) and the documents in files/.
 *
 * With password (.nook):     "NOOKBAK3" | salt (16) | nonce (7) | blocks of 64 KB, AES-256-GCM
 *                            Number of the block and "this is the last one" are part of the nonce: exchanged,
 *                            missing or changed blocks and a file that has been cut off are recognized.
 * Without password (.zip):   the ZIP itself
 *
 * It is written and read piece by piece: there can be many big videos in it.
 * Two older formats can still be read, they have only the messages.
 */
object ChatBackup {

    const val JSON = "chat.json"
    const val HTML = "chat.html"
    const val FILES = "files/"
    const val MIN_PASSWORD = 16
    const val HEAD = 8                                  // bytes needed by needsPassword()
    private const val MAX_TEXT = 60 * 1024 * 1024
    private const val MAX_OLD = 30 * 1024 * 1024

    private val MAGIC = "NOOKBAK3".toByteArray(Charsets.US_ASCII)
    private val MAGIC_2 = "NOOKBAK2".toByteArray(Charsets.US_ASCII)
    private const val SALT = 16
    private const val NONCE = 7
    private const val BLOCK = 64 * 1024
    private const val TAG = 16
    private const val ITERATIONS = 310_000

    class WrongPassword : IOException("Wrong password, or damaged at the beginning")

    fun needsPassword(head: ByteArray): Boolean =
        !(head.size >= 4 && head[0] == 'P'.code.toByte() && head[1] == 'K'.code.toByte() && head[2] == 3.toByte() && head[3] == 4.toByte())

    // ---------- writing ----------

    /** close() writes the last block: without it the backup is not valid */
    fun encrypt(target: OutputStream, password: String): OutputStream {
        val random = SecureRandom()
        val salt = ByteArray(SALT).also { random.nextBytes(it) }
        val nonce = ByteArray(NONCE).also { random.nextBytes(it) }
        target.write(MAGIC + salt + nonce)
        return BlockOutput(target, keyOf(password, salt), nonce)
    }

    private class BlockOutput(private val target: OutputStream, private val key: SecretKey, private val nonce: ByteArray) : OutputStream() {
        private val block = ByteArray(BLOCK)
        private var filled = 0
        private var index = 0
        private var isClosed = false

        override fun write(byte: Int) = write(byteArrayOf(byte.toByte()), 0, 1)

        override fun write(data: ByteArray, offset: Int, size: Int) {
            var from = offset
            while (from < offset + size) {
                if (filled == BLOCK) writeBlock(isLast = false)
                val count = minOf(BLOCK - filled, offset + size - from)
                System.arraycopy(data, from, block, filled, count)
                filled += count
                from += count
            }
        }

        private fun writeBlock(isLast: Boolean) {
            target.write(cipher(Cipher.ENCRYPT_MODE, key, nonce, index++, isLast).doFinal(block, 0, filled))
            filled = 0
        }

        override fun flush() = target.flush()

        override fun close() {
            if (isClosed) return
            isClosed = true
            writeBlock(isLast = true)
            target.close()
        }
    }

    // ---------- reading ----------

    /**
     * @param password null or not needed: the backup is not encrypted
     * @throws WrongPassword nothing has been read yet
     * @throws IOException also later, while reading: the file is damaged or has been cut off
     */
    fun open(source: InputStream, password: String?): ZipInputStream {
        val head = readBlock(source, HEAD)
        if (!needsPassword(head)) return ZipInputStream(java.io.SequenceInputStream(ByteArrayInputStream(head), source))
        if (password == null) throw WrongPassword()
        if (!head.contentEquals(MAGIC)) return ZipInputStream(ByteArrayInputStream(decryptOld(head, source, password)))

        val salt = readBlock(source, SALT)
        val nonce = readBlock(source, NONCE)
        if (nonce.size < NONCE) throw WrongPassword()
        val input = BlockInput(source, keyOf(password, salt), nonce)
        try {
            input.loadNext()
        } catch (e: IOException) {
            throw WrongPassword()
        }
        return ZipInputStream(input)
    }

    private class BlockInput(private val source: InputStream, private val key: SecretKey, private val nonce: ByteArray) : InputStream() {
        private var block = ByteArray(0)
        private var position = 0
        private var index = 0
        private var isLast = false
        private var next = readBlock(source, BLOCK + TAG)

        fun loadNext() {
            val encrypted = next
            next = if (encrypted.size == BLOCK + TAG) readBlock(source, BLOCK + TAG) else ByteArray(0)
            isLast = next.isEmpty()
            block = try {
                cipher(Cipher.DECRYPT_MODE, key, nonce, index++, isLast).doFinal(encrypted)
            } catch (e: GeneralSecurityException) {
                throw IOException("The backup is damaged", e)
            }
            position = 0
        }

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(buffer: ByteArray, offset: Int, size: Int): Int {
            if (size == 0) return 0
            while (position == block.size) {
                if (isLast) return -1
                loadNext()
            }
            val count = minOf(size, block.size - position)
            System.arraycopy(block, position, buffer, offset, count)
            position += count
            return count
        }

        override fun close() = source.close()
    }

    /** Less than the wanted size only at the end of the file */
    private fun readBlock(source: InputStream, size: Int): ByteArray {
        val result = ByteArray(size)
        var done = 0
        while (done < size) {
            val count = source.read(result, done, size - done)
            if (count < 0) return result.copyOf(done)
            done += count
        }
        return result
    }

    private fun cipher(mode: Int, key: SecretKey, nonce: ByteArray, index: Int, isLast: Boolean): Cipher {
        val iv = ByteBuffer.allocate(12).put(nonce).putInt(index).put(if (isLast) 1 else 0).array()
        return Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, key, GCMParameterSpec(TAG * 8, iv))
            updateAAD(MAGIC)
        }
    }

    private fun keyOf(password: String, salt: ByteArray): SecretKey {
        val spec = PBEKeySpec(password.toCharArray(), salt, ITERATIONS, 256)
        return try {
            SecretKeySpec(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded, "AES")
        } catch (e: IllegalArgumentException) {         // the file ends before the salt
            throw WrongPassword()
        } finally {
            spec.clearPassword()
        }
    }

    // ---------- older formats, only read ----------

    private fun decryptOld(head: ByteArray, source: InputStream, password: String): ByteArray {
        // They have only messages: if it is bigger, it is something else
        val rest = readAll(source, MAX_OLD) ?: throw WrongPassword()
        val zip = try {
            if (head.contentEquals(MAGIC_2)) {          // salt (16) | nonce (12) | everything in one block
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, keyOf(password, rest.copyOf(16)), GCMParameterSpec(128, rest.copyOfRange(16, 28)))
                cipher.updateAAD(MAGIC_2)
                cipher.doFinal(rest, 28, rest.size - 28)
            } else {                                    // until 1.9.126.426: iv (16) | AES-CBC
                val file = head + rest
                val key = MessageDigest.getInstance("SHA-256").digest(password.toByteArray(Charsets.UTF_8))
                val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
                cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(file.copyOf(16)))
                cipher.doFinal(file, 16, file.size - 16)
            }
        } catch (e: GeneralSecurityException) {
            throw WrongPassword()
        } catch (e: IllegalArgumentException) {         // much too short
            throw WrongPassword()
        } catch (e: IndexOutOfBoundsException) {
            throw WrongPassword()
        }
        if (needsPassword(zip)) throw WrongPassword()   // the old format cannot notice it by itself
        return zip
    }

    /** A text of the backup, for example chat.json */
    fun readText(input: InputStream): String =
        String(readAll(input, MAX_TEXT) ?: throw IOException("Too long"), Charsets.UTF_8)

    /** null if it is longer than the limit */
    private fun readAll(input: InputStream, limit: Int): ByteArray? {
        val result = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val size = input.read(buffer)
            if (size < 0) return result.toByteArray()
            result.write(buffer, 0, size)
            if (result.size() > limit) return null
        }
    }
}

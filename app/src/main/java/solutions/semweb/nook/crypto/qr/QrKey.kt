package solutions.semweb.nook.crypto.qr

import solutions.semweb.nook.crypto.EncryptionMapper
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * The passwords of a chat made by the phone and handed over with a QR code: nobody has to invent,
 * dictate or type them. They are normal passwords for the rest of NooK, only much longer.
 */
data class QrKey(val encoding: String, val encodingPassword: String, val password: String) {

    /** What the QR code contains. Only capitals, digits and ":" - so the code stays small and easy to read. */
    fun toText(): String = listOf(MARK, encoding.uppercase(java.util.Locale.ROOT), encodingPassword, password).joinToString(":")

    /** Shown by both phones: if it is equal, both have the same key. It does not reveal anything of it. */
    fun checkNumber(): String {
        val hash = MessageDigest.getInstance("SHA-256").digest("check|${toText()}".toByteArray(Charsets.UTF_8))
        val number = hash.take(4).fold(0L) { sum, byte -> sum * 256 + (byte.toInt() and 0xFF) } % 1_000_000
        return "%03d %03d".format(java.util.Locale.ROOT, number / 1000, number % 1000)
    }

    /** Never the passwords, not even in a log */
    override fun toString() = "QrKey($encoding)"

    companion object {
        private const val MARK = "NOOK1"
        private const val LETTERS = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"    // 32: every one adds 5 bits
        private const val PASSWORD_LENGTH = 52          // 260 bits: more than the AES-256 key made of it
        private const val ENCODING_LENGTH = 12          // the alphabet scrambling cannot use more

        fun create(encoding: String): QrKey {
            val known = if (encoding in EncryptionMapper.encodingValues) encoding else EncryptionMapper.ENCODING_BASE256
            val random = SecureRandom()
            fun letters(count: Int) = String(CharArray(count) { LETTERS[random.nextInt(LETTERS.length)] })
            return QrKey(known, letters(ENCODING_LENGTH), letters(PASSWORD_LENGTH))
        }

        /** null if this is not a key of NooK: any other QR code can come in front of the camera */
        fun fromText(text: String): QrKey? {
            val parts = text.split(":")
            if (parts.size != 4 || parts[0] != MARK) return null
            val encoding = parts[1].lowercase(java.util.Locale.ROOT)
            if (encoding !in EncryptionMapper.encodingValues) return null
            if (parts[2].length != ENCODING_LENGTH || parts[3].length != PASSWORD_LENGTH) return null
            if (!(parts[2] + parts[3]).all { it in LETTERS }) return null
            return QrKey(encoding, parts[2], parts[3])
        }
    }
}

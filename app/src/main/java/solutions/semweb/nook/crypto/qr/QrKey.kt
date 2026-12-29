package solutions.semweb.nook.crypto.qr

import solutions.semweb.nook.crypto.EncryptionMapper
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * The passwords of a chat, handed over with a QR code. Usually made by the phone: nobody has to invent,
 * dictate or type them. They are normal passwords for the rest of NooK, only much longer.
 * The passwords already used by a chat can be shown too, also if somebody has typed them.
 */
data class QrKey(
    val encoding: String,
    val encodingPassword: String,
    val password: String,
    /** Only for a spare phone: the number that it takes over, and the partner of the chat. Digits with the "+". */
    val owner: String = "",
    val partner: String = "",
    val partnerName: String = ""
) {

    val isForSpare: Boolean get() = owner.isNotEmpty()

    fun forSpare(owner: String, partner: String, partnerName: String) =
        copy(owner = owner, partner = partner, partnerName = partnerName.trim().take(MAX_NAME))

    /** What the QR code contains. Only capitals, digits and ":" - so the code stays small and easy to read. */
    fun toText(): String {
        val isPlain = isRandom(encodingPassword, password) && !isForSpare
        val parts = listOf(
            if (isForSpare) MARK_SPARE else if (isPlain) MARK else MARK_TYPED,
            encoding.uppercase(java.util.Locale.ROOT),
            if (isPlain) encodingPassword else toHex(encodingPassword),
            if (isPlain) password else toHex(password)
        )
        val numbers = if (isForSpare) listOf(digits(owner), digits(partner), toHex(partnerName)) else emptyList()
        return (parts + numbers).joinToString(":")
    }

    /** Shown by both phones: if it is equal, both have the same key. It does not reveal anything of it. */
    fun checkNumber(): String {
        val hash = MessageDigest.getInstance("SHA-256").digest("check|${toText()}".toByteArray(Charsets.UTF_8))
        val number = hash.take(4).fold(0L) { sum, byte -> sum * 256 + (byte.toInt() and 0xFF) } % 1_000_000
        return "%03d %03d".format(java.util.Locale.ROOT, number / 1000, number % 1000)
    }

    /** Never the passwords, not even in a log */
    override fun toString() = "QrKey($encoding)"

    companion object {
        private const val MARK = "NOOK1"                // made by create()
        private const val MARK_TYPED = "NOOK2"          // any other password: words, spaces, accents...
        private const val MARK_SPARE = "NOOK3"          // for a spare phone, with both phone numbers
        private const val MAX_NAME = 40
        private const val MAX_TEXT = 700                // a bigger code is hard to read for a camera
        private const val LETTERS = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"    // 32: every one adds 5 bits
        private const val PASSWORD_LENGTH = 52          // 260 bits: more than the AES-256 key made of it
        private const val ENCODING_LENGTH = 12          // the alphabet scrambling cannot use more

        fun create(encoding: String): QrKey {
            val known = if (encoding in EncryptionMapper.encodingValues) encoding else EncryptionMapper.ENCODING_BASE256
            val random = SecureRandom()
            fun letters(count: Int) = String(CharArray(count) { LETTERS[random.nextInt(LETTERS.length)] })
            return QrKey(known, letters(ENCODING_LENGTH), letters(PASSWORD_LENGTH))
        }

        /** The key that a chat already uses. null if it is not complete, or too long for a QR code. */
        fun of(encoding: String, encodingPassword: String, password: String): QrKey? {
            if (encoding !in EncryptionMapper.encodingValues) return null
            if (password.isBlank() || encodingPassword.trim().length < EncryptionMapper.MINENCODINGPWLEN) return null
            return QrKey(encoding, encodingPassword, password).takeIf { it.toText().length <= MAX_TEXT }
        }

        private fun digits(number: String) = number.filter { it.isDigit() }

        private fun isRandom(encodingPassword: String, password: String) =
            encodingPassword.length == ENCODING_LENGTH && password.length == PASSWORD_LENGTH &&
                    (encodingPassword + password).all { it in LETTERS }

        private fun toHex(text: String) = text.toByteArray(Charsets.UTF_8).joinToString("") { "%02X".format(java.util.Locale.ROOT, it) }

        private fun fromHex(hex: String): String? {
            if (hex.length % 2 != 0 || !hex.all { it in "0123456789ABCDEF" }) return null
            return String(ByteArray(hex.length / 2) { hex.substring(2 * it, 2 * it + 2).toInt(16).toByte() }, Charsets.UTF_8)
        }

        /** null if this is not a key of NooK: any other QR code can come in front of the camera */
        fun fromText(text: String): QrKey? {
            val parts = text.split(":")
            val size = when (parts[0]) { MARK, MARK_TYPED -> 4; MARK_SPARE -> 7; else -> return null }
            if (parts.size != size || text.length > MAX_TEXT) return null
            val encoding = parts[1].lowercase(java.util.Locale.ROOT)
            if (encoding !in EncryptionMapper.encodingValues) return null
            if (parts[0] != MARK) {
                val key = of(encoding, fromHex(parts[2]) ?: return null, fromHex(parts[3]) ?: return null) ?: return null
                if (parts[0] == MARK_TYPED) return key
                val numbers = parts.subList(4, 6)
                if (!numbers.all { it.matches(Regex("[0-9]{6,15}")) }) return null
                return key.forSpare(owner = "+" + numbers[0], partner = "+" + numbers[1], partnerName = fromHex(parts[6]) ?: return null)
            }
            if (!isRandom(parts[2], parts[3])) return null
            return QrKey(encoding, parts[2], parts[3])
        }
    }
}

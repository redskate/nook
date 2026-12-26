package solutions.semweb.nook.crypto

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import solutions.semweb.nook.Constants
import solutions.semweb.nook.safeRun

/**
 * Singleton checker for message encryption detection and decryption.
 * Extracted from SMSReceiver and SignalingManager to avoid code duplication.
 * No memory leaks - uses application context only when needed.
 */
object EncryptionChecker {

    private const val TAG = "EncryptionChecker"

    /** decryptionNotes start with this when the text could not be read at all */
    const val NOTE_UNREADABLE = "UNREADABLE"

    /** Same, for a message that is marked as SiSa encrypted (starts with NOTE_UNREADABLE on purpose) */
    const val NOTE_UNREADABLE_SISA = "UNREADABLE_SISA"

    /**
     * Result of checking a message for encryption
     */
    data class DecryptionResult(
        val decryptedText: String,
        val isEncrypted: Boolean,
        val extractedTimestamp: Long?,
        val decryptionNotes: String,
        val usedScheme: String,
        val usedEncoding: String,
        val usedEncodingPassword: String
    )

    /**
     * Check if a message body is encrypted (starts with SMS_OBF_PREFIX)
     */
    fun isEncryptedMessage(body: String): Boolean {
        return body.startsWith(Constants.SMS_OBF_PREFIX)
    }

    /**
     * Decrypt a message if it's encrypted, otherwise return it as-is.
     * This is the main method that replaces the inline decryption logic.
     *
     * @param context Application context (used for CryptoManager)
     * @param body The raw message body
     * @param encryptionScheme The encryption scheme to try first
     * @param encoding The encoding to try first
     * @param encodingPassword The encoding password to try first
     * @param phoneNumber The sender's phone number
     * @param timestamp The message timestamp
     * @return DecryptionResult with the decrypted text and metadata
     */
    suspend fun decryptIfNeeded(
        context: Context,
        body: String,
        encryptionScheme: String,
        encoding: String,
        encodingPassword: String,
        phoneNumber: String,
        timestamp: Long
    ): DecryptionResult {
        // If not encrypted, return as-is
        if (!isEncryptedMessage(body)) {
            return DecryptionResult(
                decryptedText = body,
                isEncrypted = false,
                extractedTimestamp = null,
                decryptionNotes = "",
                usedScheme = EncryptionMapper.ENCRYPTION_TEXT,
                usedEncoding = encryptionScheme, // Keep original encoding info
                usedEncodingPassword = encodingPassword
            )
        }

        val isMarkedAsSisa = body.startsWith(Constants.SMS_OBF_PREFIX + EncryptionMapper.SISA_ENCR_PREFIX)

        // Receipts always travel with the DEFAULT encoding (base256, no password), whatever this chat uses:
        // they must be recognized before trying the settings of the chat
        val defaultDecoded = if (isMarkedAsSisa) null else decodeWithDefaultEncoding(body)
        if (defaultDecoded != null && RECEIPT_RESPONSE.matches(defaultDecoded.first)) {
            return defaultResult(defaultDecoded, "Receipt")
        }

        // Try to extract timestamp from the message
        var messageWithoutTimestamp = body
        var transTimestamp: Long? = null

        // Try with the specified encoding first
        val (extractedMsg, extractedTs) = extractTimestampFromPrefix(body, encoding)
        if (extractedMsg != body) {
            messageWithoutTimestamp = extractedMsg
            transTimestamp = extractedTs
        } else {
            // Try ultima ratio base 256
            val (newMsg, newTs) = extractTimestampFromPrefix(body, EncryptionMapper.ENCODING_BASE256)
            messageWithoutTimestamp = newMsg
            transTimestamp = newTs
        }

        // Encrypted message, but this chat has no encryption: decoding it could only give wrong text
        if (isMarkedAsSisa && encryptionScheme != EncryptionMapper.ENCRYPTION_SISA) {
            return DecryptionResult(
                decryptedText = body,
                isEncrypted = true,
                extractedTimestamp = transTimestamp,
                decryptionNotes = NOTE_UNREADABLE_SISA,
                usedScheme = EncryptionMapper.ENCRYPTION_TEXT,
                usedEncoding = encoding,
                usedEncodingPassword = encodingPassword
            )
        }

        // Perform decryption (CPU-intensive, run on IO dispatcher)
        val result = withContext(Dispatchers.IO) {
            CryptoManager.decodeMessage(
                context,
                messageWithoutTimestamp,
                encryptionScheme,
                encoding,
                encodingPassword,
                phoneNumber,
                transTimestamp ?: timestamp
            )
        }

        if (result.success) {
            val isDefaultUltimaRatio = result.notes.contains("DEFAULT")
            val isEncodedOnly = isDefaultUltimaRatio || result.notes == SisaCrypto.NOTE_ENCODED_ONLY
            return DecryptionResult(
                decryptedText = result.decoded,
                isEncrypted = true,
                extractedTimestamp = transTimestamp,
                decryptionNotes = result.notes,
                usedScheme = if (isEncodedOnly) EncryptionMapper.ENCRYPTION_SCHEME_TEXT else encryptionScheme,
                usedEncoding = if (isDefaultUltimaRatio) EncryptionMapper.ENCODING_BASE256 else encoding,
                usedEncodingPassword = if (isDefaultUltimaRatio) "" else encodingPassword
            )
        } else if (defaultDecoded != null) {
            // The partner uses the DEFAULT encoding, this chat does not
            return defaultResult(defaultDecoded, "Decoded with DEFAULT encoding")
        } else {
            // Decryption failed - return original text marked as encrypted
            return DecryptionResult(
                decryptedText = body,
                isEncrypted = true,
                extractedTimestamp = transTimestamp,
                decryptionNotes = if (isMarkedAsSisa) NOTE_UNREADABLE_SISA else "$NOTE_UNREADABLE: ${result.notes}",
                // Not verified by SiSa: it must never be labelled as SiSa
                usedScheme = if (encryptionScheme == EncryptionMapper.ENCRYPTION_SISA)
                    EncryptionMapper.ENCRYPTION_TEXT else encryptionScheme,
                usedEncoding = encoding,
                usedEncodingPassword = encodingPassword
            )
        }
    }

    // id (-1 = none), timestamp, answer
    private val RECEIPT_RESPONSE =
        Regex(Regex.escape(EncryptionMapper.RECEIPT_RESPONSE_PREFIX) + "-?\\d+,\\d+,[A-Z]+")

    /**
     * Text and timestamp of a message sent with the DEFAULT encoding, or null if it is not one.
     * Never throws and never reports: not being one is normal.
     */
    private fun decodeWithDefaultEncoding(body: String): Pair<String, Long?>? = try {
        val base = EncryptionMapper.extractEncodingBase(EncryptionMapper.ENCODING_BASE256)
        val width = BaseXXXUtils.SecondTimestamp.getTimestampWidthForSeconds(base)
        val content = body.removePrefix(Constants.SMS_OBF_PREFIX)
        if (content.startsWith(EncryptionMapper.techSign, width)) {
            val timestamp = BaseXXXUtils.SecondTimestamp.decodeToLong(content.take(width), width, base)
            val payload = content.substring(width + EncryptionMapper.techSign.length)
            SisaCrypto.decodeWithoutEncryption(payload, base, "")?.let { Pair(it, timestamp) }
        } else null
    } catch (e: Exception) {
        null
    }

    private fun defaultResult(decoded: Pair<String, Long?>, notes: String) = DecryptionResult(
        decryptedText = decoded.first,
        isEncrypted = true,
        extractedTimestamp = decoded.second,
        decryptionNotes = notes,
        usedScheme = EncryptionMapper.ENCRYPTION_TEXT,
        usedEncoding = EncryptionMapper.ENCODING_BASE256,
        usedEncodingPassword = ""
    )

    /**
     * Extract timestamp from message prefix (copied from SMSReceiver)
     */
    private fun extractTimestampFromPrefix(encodedMessage: String, usedEncoding: String): Pair<String, Long?> {
        if (!encodedMessage.startsWith(Constants.SMS_OBF_PREFIX)) {
            return Pair(encodedMessage, null)
        }

        val encodingBase = EncryptionMapper.extractEncodingBase(usedEncoding)
        val timestampWidth = BaseXXXUtils.SecondTimestamp.getTimestampWidthForSeconds(encodingBase)

        val isEncrypted = encodedMessage.length > 2 &&
                encodedMessage.substring(2).startsWith(EncryptionMapper.SISA_ENCR_PREFIX)
        val prefixLength = if (isEncrypted) {
            Constants.SMS_OBF_PREFIX.length + EncryptionMapper.SISA_ENCR_PREFIX.length
        } else {
            Constants.SMS_OBF_PREFIX.length
        }

        if (encodedMessage.length < prefixLength + timestampWidth + 1) {
            return Pair(encodedMessage, null)
        }

        val afterPrefix = encodedMessage.substring(prefixLength)
        val timestampPart = afterPrefix.take(timestampWidth)

        return safeRun(
            tag = TAG,
            context = null,
            defaultValue = Pair(encodedMessage, null)
        ) {
            val timestamp = BaseXXXUtils.SecondTimestamp.decodeToLong(timestampPart, timestampWidth, encodingBase)
            val remainingMessage = encodedMessage.substring(0, prefixLength) +
                    afterPrefix.substring(timestampWidth + 1)
            Pair(remainingMessage, timestamp)
        } ?: Pair(encodedMessage, null)
    }
}
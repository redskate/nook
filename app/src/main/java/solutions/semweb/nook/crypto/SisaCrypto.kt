package solutions.semweb.nook.crypto

import android.content.Context
import solutions.semweb.nook.BuildConfig
import solutions.semweb.nook.LogUtils
import solutions.semweb.nook.MainActivity
import solutions.semweb.nook.R
import solutions.semweb.nook.crypto.EncryptionMapper.extractEncodingBase
import solutions.semweb.nook.safeRun
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * SiSa cryptography management with key caching in KeyStore
 */
object SisaCrypto {

    private const val TAG = "SisaCrypto"

    // Notes read by EncryptionChecker
    const val NOTE_ENCODED_ONLY = "ENCODED_ONLY"
    const val WORKAROUND_SINGLE_CHAR_ADDITION = "ῲῳῴῶ" // special rare symbol constant for single char messages

    // =============================================
    // 1. CONSTANTS
    // =============================================
    private const val PBKDF2_ITERATIONS = 100000
    private const val AES_KEY_SIZE_BITS = 256
    private const val GCM_TAG_LENGTH = 128
    private const val IV_SIZE = 12
    private const val DATE_FORMAT = "yyyyMMdd"

    // =============================================
    // 2. KEY DERIVATION AND CACHING
    // =============================================

    /**
     * Get or create an AES key for a specific phone number and date
     * Uses KeyStore cache if available, otherwise derives new key
     */
    private fun getOrCreateKeyForDate(
        context: Context,
        phoneNumber: String,
        password: String,
        dateStr: String
    ): SecretKey? {
        // Try to get from cache using password
        val cachedKey = SisaKeyCache.getCachedKey(
            context,
            phoneNumber,
            dateStr = dateStr,
            password = password  // ← CRITICAL: Pass the password!
        )

        if (cachedKey != null) {
            LogUtils.d(context, TAG, "✅ Using cached KeyStore key for $phoneNumber on $dateStr")
            return cachedKey
        }

        // If not in cache, derive new key
        LogUtils.d(context, TAG, "  Deriving new key for date $dateStr")
        LogUtils.d(context, TAG, "  Password hash: ${hashString(password).take(8)}")
        val key = deriveAesKeyFromPassword(password, dateStr)

        if (key != null) {
            // Store in cache with the password
            val stored = SisaKeyCache.cacheKey(
                context,
                phoneNumber,
                dateStr,
                password = password,  // ← CRITICAL: Pass the password!
                key = key
            )

            if (stored) {
                LogUtils.d(context, TAG, "✅ New key derived and cached for $phoneNumber on $dateStr")
            } else {
                LogUtils.e(context, TAG, "❌ Failed to cache key for $phoneNumber on $dateStr")
            }
        }

        return key
    }


    /**
     * Generate a stable hash string
     */
    fun hashString(input: String): String {
        return safeRun(TAG, null, defaultValue = String.format("%016x", input.hashCode().toLong() and 0xFFFFFFFFFFFFFFF)) {
            val digest = MessageDigest.getInstance("SHA-256")
            val hash = digest.digest(input.toByteArray())
            hash.joinToString("") { "%02x".format(it) }.take(16)
        } ?: String.format("%016x", input.hashCode().toLong() and 0xFFFFFFFFFFFFFFF)
    }

    // =============================================
    // 3. KEY DERIVATION - DETERMINISTIC
    // =============================================

    /**
     * Derive AES key deterministically from password and date string
     * Uses PBKDF2 with date as salt
     */
    private fun deriveAesKeyFromPassword(
        password: String,
        dateStr: String
    ): SecretKey? {
        return safeRun(TAG, null, defaultValue=null) {
            LogUtils.d(null, TAG, "  deriveAesKey: dateStr='$dateStr'")

            val salt = dateStr.toByteArray(Charsets.UTF_8)
            LogUtils.d(null, TAG, "  salt (hex): ${salt.joinToString("") { "%02x".format(it) }}")

            val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            val spec = PBEKeySpec(password.toCharArray(), salt, PBKDF2_ITERATIONS, AES_KEY_SIZE_BITS)
            val key = factory.generateSecret(spec)

            // Take exactly 32 bytes for AES-256
            val aesKeyBytes = key.encoded.copyOfRange(0, 32)
            LogUtils.d(null, TAG, "  key bytes (first 8): ${aesKeyBytes.take(8).joinToString("") { "%02x".format(it) }}")

            SecretKeySpec(aesKeyBytes, "AES")
        }
    }




    /**
     * New random IV for EVERY encryption.
     * AES-GCM is broken if the same key + IV pair is ever used twice.
     * The IV is not secret: it travels in front of the ciphertext.
     */
    private fun newRandomIv(): ByteArray =
        ByteArray(IV_SIZE).also { SecureRandom().nextBytes(it) }

    // =============================================
    // 4. SISA ENCRYPTION
    // =============================================

    /**
     * Encrypts a message. If encryption is not possible it THROWS:
     * it must never return the plain text, or it would be sent unencrypted.
     */
    fun encryptEncMessage(
        context: Context,
        phoneNumber: String,
        plainText: String,
        encoding: String,
        encodingPassword: String
    ): String {
        val encrypted: String? = safeRun<String?>(TAG, context, defaultValue = null) {
            LogUtils.d(context, TAG, "🔐 SiSa Encryption with $encoding encoding for: $phoneNumber")

            val textToEncrypt = if (plainText.length == 1) {
                // Add special char for single character messages
                plainText + WORKAROUND_SINGLE_CHAR_ADDITION
            } else {
                plainText
            }

            // 1. Get password
            val password = PasswordManager.getStoredPassword(context, phoneNumber)
            if (password.isEmpty()) {
                LogUtils.e(context, TAG, "❌ Password not available")
                return@safeRun null
            }

            // 2. Get current date for key derivation
            val timestamp = System.currentTimeMillis()
            val dateStr = getDateString(timestamp)

            // 3. Get or create key for this date (using cache for today's date)
            val aesKey = getOrCreateKeyForDate(context, phoneNumber, password, dateStr)
            if (aesKey == null) {
                LogUtils.e(context, TAG, "❌ Failed to get/create encryption key")
                return@safeRun null
            }

            // 4. Random IV, new for every message
            val iv = newRandomIv()

            // 5. Encrypt with GCM
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            val gcmSpec = GCMParameterSpec(GCM_TAG_LENGTH, iv)

            cipher.init(Cipher.ENCRYPT_MODE, aesKey, gcmSpec)
            val cipherText = cipher.doFinal(textToEncrypt.toByteArray(Charsets.UTF_8))

            // 6. Combine IV + ciphertext (the receiver reads the IV from here)
            val combined = iv + cipherText

            // 7. Encode and add prefix
            if (encoding == EncryptionMapper.ENCRYPTION_TEXT) {
                "${EncryptionMapper.SISA_ENCR_PREFIX}$combined"
            } else {
                val base = extractEncodingBase(encoding)
                val encodedResult = BaseXXXUtils.encode(combined, base, encodingPassword)

                val result = "${EncryptionMapper.SISA_ENCR_PREFIX}$encodedResult"

                if (BuildConfig.DEBUG && false) {
                    // Print IV and ciphertext as hex for clarity
                    val ivHex = iv.joinToString("") { "%02x".format(it) }
                    val ciphertextHex = cipherText.joinToString("") { "%02x".format(it) }
                    val combinedHex = combined.joinToString("") { "%02x".format(it) }

                    LogUtils.d("ECHECK","password ($password)")
                    LogUtils.d("ECHECK","iv (hex: $ivHex)")
                    LogUtils.d("ECHECK","ciphertext (hex: $ciphertextHex)")
                    LogUtils.d("ECHECK","combined (hex: $combinedHex)")

                    val digest = MessageDigest.getInstance("SHA-256")
                    val keyHash = if (aesKey.encoded != null) {
                        digest.digest(aesKey.encoded).take(8).joinToString("") { "%02x".format(it) }
                    } else {
                        // Se encoded è null, usa l'hash del toString() o dell'algoritmo
                        val fallbackString = "${aesKey.algorithm}:${aesKey.format}:${aesKey.hashCode()}"
                        digest.digest(fallbackString.toByteArray()).joinToString("") { "%02x".format(it) }
                    }

                    LogUtils.d(context, "ECHECK", "🔑 KEY HASH: $keyHash")



                    LogUtils.d("ECHECK","result ("+result+")")
                }

                result
            }
        }

        if (encrypted == null) {
            MainActivity.showToast(context.getString(R.string.sms_send_error, "SiSa"), true)
            throw IllegalStateException("SiSa encryption failed - message NOT sent")
        }
        return encrypted
    }

    /**
     * Decrypts the message trying current day and previous day
     * in order to jump the day gap (sent yesterday)
     * ULTIMA RATIO: If both fail, try DEFAULT encryption scheme
     */
    fun decryptMessage(context: Context,
                       phoneNumber: String,
                       encoding: String,
                       encodingPassword: String,
                       encryptedMessage: String,
                       timestamp: Long = 0): DecodeResult {
        return safeRun(TAG, context, defaultValue = DecodeResult(
            original = encryptedMessage,
            decoded = "[ERROR decrypting SiSa]",
            scheme = EncryptionMapper.ENCRYPTION_SISA,
            encoding = encoding,
            success = false,
            notes = "Exception during decryption",
        )) {
            LogUtils.d(context, TAG, "🔓 SiSa Decryption for: $phoneNumber")
            LogUtils.d(context, TAG, "📨 encryptedMessage: '$encryptedMessage'")
            LogUtils.d(context, TAG, "📨 encryptedMessage length: ${encryptedMessage.length}")
            LogUtils.d(context, TAG, "🔢 expected encoding: $encoding")
            LogUtils.d(context, TAG, "⏱️ timestamp: $timestamp (${Date(timestamp)})")

            // Check if it's a SiSa encrypted message
            val isSisaMessage = encryptedMessage.startsWith(EncryptionMapper.SISA_ENCR_PREFIX)

            if (!isSisaMessage) {
                LogUtils.d(context, TAG, "⚠️ Not identified as SiSa, trying encoding only")

                // First with the encoding and password of this chat: same settings, but no encryption
                decodeWithoutEncryption(encryptedMessage, extractEncodingBase(encoding), encodingPassword)?.let { text ->
                    return@safeRun DecodeResult(
                        original = encryptedMessage,
                        decoded = text,
                        scheme = EncryptionMapper.ENCRYPTION_TEXT,
                        encoding = encoding,
                        success = true,
                        notes = NOTE_ENCODED_ONLY,
                    )
                }

                // Try DEFAULT scheme immediately for non-SiSa messages
                val defaultEncoding = EncryptionMapper.DEFAULT_ENCODING.ifEmpty {
                    EncryptionMapper.ENCODING_BASE256  // Default fallback
                }

                val defaultScheme = EncryptionMapper.DEFAULT_ENCRYPTION_SCHEME.ifEmpty {
                    EncryptionMapper.ENCRYPTION_TEXT  // Default fallback
                }

                LogUtils.d(context, TAG, "📝 Using default scheme: $defaultScheme, encoding: $defaultEncoding")

                val result = tryDecryptionWithDefaultScheme(
                    context,
                    encryptedMessage,
                    defaultScheme,
                    defaultEncoding
                )

                return@safeRun if (result.success) {
                    //CRUCIAL: write DEFAULT in notes (recognized as DEFAULT)
                    result.copy(notes = "Decrypted with DEFAULT scheme (non-SiSa message)")
                } else {
                    // If DEFAULT scheme fails, return original as fallback
                    DecodeResult(
                        original = encryptedMessage,
                        decoded = encryptedMessage,
                        scheme = EncryptionMapper.ENCRYPTION_TEXT,
                        encoding = encoding,
                        success = false,
                        notes = "Not identified as SiSa and DEFAULT scheme failed",
                    )
                }
            }

            LogUtils.d(context, TAG, "✅ Identified as SiSa")

            // 2. Extract payload
            val encodedPayload = encryptedMessage.removePrefix(EncryptionMapper.SISA_ENCR_PREFIX).trim()
            LogUtils.d(context, TAG, "📦 encodedPayload: '$encodedPayload'")
            LogUtils.d(context, TAG, "📦 encodedPayload length: ${encodedPayload.length}")

            val base = extractEncodingBase(encoding)
            LogUtils.d(context, TAG, "🔢 base: $base")

            val decodedEncryptedCombined = try {
                if (encoding == EncryptionMapper.ENCRYPTION_SCHEME_TEXT) {
                    encodedPayload.toByteArray()
                } else {
                    BaseXXXUtils.decodeToBytes(encodedPayload, base, encodingPassword)
                }
            } catch (e: Exception) {
                // Expected when the partner uses another encoding password: not a bug, no report
                null
            }

            if (decodedEncryptedCombined == null) {
                LogUtils.e(context, TAG, "❌ Error decoding Base$base")
                return@safeRun DecodeResult(
                    original = encryptedMessage,
                    decoded = "[ERROR: Decoding Base$base failed]",
                    scheme = EncryptionMapper.ENCRYPTION_TEXT,
                    encoding = encoding,
                    success = false,
                    notes = "Base${base} decode error",
                )
            }

            LogUtils.d(context, TAG, "🔍 decodedEncryptedCombined length: ${decodedEncryptedCombined.size} bytes")
            LogUtils.d(context, TAG, "🔍 HEX: ${decodedEncryptedCombined.joinToString("") { "%02x".format(it) }}")

            if (decodedEncryptedCombined.size < IV_SIZE) {
                LogUtils.d(context, TAG, "❌ Data too short: ${decodedEncryptedCombined.size} < $IV_SIZE")
                return@safeRun DecodeResult(
                    original = encryptedMessage,
                    decoded = encryptedMessage,
                    scheme = EncryptionMapper.ENCRYPTION_TEXT,
                    encoding = encoding,
                    success = false,
                    notes = "Data too short (${decodedEncryptedCombined.size} byte, min $IV_SIZE)",
                )
            }

            // 3. Extract IV and ciphertext
            val iv = decodedEncryptedCombined.copyOfRange(0, IV_SIZE)
            val ciphertext = decodedEncryptedCombined.copyOfRange(IV_SIZE, decodedEncryptedCombined.size)

            LogUtils.d(context, TAG, "🔑 IV extracted (hex): ${iv.joinToString("") { "%02x".format(it) }}")
            LogUtils.d(context, TAG, "🔑 IV length: ${iv.size} bytes")
            LogUtils.d(context, TAG, "📦 ciphertext extracted (hex): ${ciphertext.joinToString("") { "%02x".format(it) }}")
            LogUtils.d(context, TAG, "📦 ciphertext length: ${ciphertext.size} bytes")

            // 4. Get password
            val password = PasswordManager.getStoredPassword(context, phoneNumber)
            LogUtils.d(context, TAG, "🔑 Stored password hash: ${if(password.isNotEmpty()) hashString(password).take(8) else "EMPTY"}")

            if (password.isEmpty()) {
                LogUtils.d(context, TAG, "❌ Password not configured")
                return@safeRun DecodeResult(
                    original = encryptedMessage,
                    decoded = "[ERROR: SiSa Password not configured]",
                    scheme = EncryptionMapper.ENCRYPTION_SISA,
                    encoding = encoding,
                    success = false,
                    notes = "Password missing",
                )
            }
            LogUtils.d(context, TAG, "🔑 Password length: ${password.length}")

            // 5. Try decryption with provided timestamp (or current time)
            val decryptionTimestamp = if (timestamp > 0) timestamp else System.currentTimeMillis()
            LogUtils.d(context, TAG, "⏱️ decryptionTimestamp: $decryptionTimestamp (${Date(decryptionTimestamp)})")

            if (BuildConfig.DEBUG && false) {
                LogUtils.d("DCHECK","Decrypting encrypted message ("+encryptedMessage+")")
                LogUtils.d("DCHECK","password ("+password+")")

                val ivHex = iv.joinToString("") { "%02x".format(it) }
                val ciphertextHex = ciphertext.joinToString("") { "%02x".format(it) }

                LogUtils.d("DCHECK","iv (hex: $ivHex)")
                LogUtils.d("DCHECK","ciphertext (hex: $ciphertextHex)")
                LogUtils.d("DCHECK","decryptionTimestamp ("+decryptionTimestamp+")")
            }

            // Try current day first
            LogUtils.d(context, TAG, "🔄 Trying current day decryption")
            var result = tryDecryptionWithDate(
                context, phoneNumber, password, ciphertext, iv,
                decryptionTimestamp, encoding, encryptedMessage
            )

            if (BuildConfig.DEBUG && false) {
                LogUtils.d("DCHECK","result.success ("+result.success+")")
                LogUtils.d("DCHECK","result.notes ("+result.notes+")")
            }

            // 6. If failed, try previous day
            if (!result.success) {
                LogUtils.d(context, TAG, "🔄 Current day failed, trying previous day")

                val calendar = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
                calendar.timeInMillis = decryptionTimestamp
                calendar.add(Calendar.DAY_OF_MONTH, -1)
                val previousDayTimestamp = calendar.timeInMillis

                LogUtils.d(context, TAG, "⏱️ previousDayTimestamp: $previousDayTimestamp (${Date(previousDayTimestamp)})")

                result = tryDecryptionWithDate(
                    context, phoneNumber, password, ciphertext, iv,
                    previousDayTimestamp, encoding, encryptedMessage
                )

                if (result.success) {
                    result = result.copy(notes = "SiSa decrypted with previous day's key")
                    LogUtils.d(context, TAG, "✅ Previous day decryption successful")
                } else {
                    LogUtils.d(context, TAG, "❌ Previous day decryption also failed")
                }
            }

            // 7. ULTIMA RATIO: If both today and yesterday failed, try DEFAULT encryption scheme
            if (!result.success) {
                LogUtils.d(context, TAG, "🔄 ULTIMA RATIO: Trying DEFAULT encryption scheme")

                val defaultEncoding = if (EncryptionMapper.DEFAULT_ENCODING.isNotEmpty()) {
                    EncryptionMapper.DEFAULT_ENCODING
                } else {
                    EncryptionMapper.ENCODING_BASE256  // Default fallback
                }

                val defaultScheme = if (EncryptionMapper.DEFAULT_ENCRYPTION_SCHEME.isNotEmpty()) {
                    EncryptionMapper.DEFAULT_ENCRYPTION_SCHEME
                } else {
                    EncryptionMapper.ENCRYPTION_TEXT  // Default fallback
                }

                LogUtils.d(context, TAG, "📝 Using default scheme: $defaultScheme, encoding: $defaultEncoding")

                result = tryDecryptionWithDefaultScheme(
                    context,
                    encryptedMessage,
                    defaultScheme,
                    defaultEncoding
                )

                if (result.success) {
                    result = result.copy(notes = "ULTIMA RATIO: Decrypted with DEFAULT scheme ($defaultScheme/$defaultEncoding)")
                    LogUtils.d(context, TAG, "✅ ULTIMA RATIO decryption successful")
                } else {
                    LogUtils.d(context, TAG, "❌ ULTIMA RATIO decryption also failed")
                }
            }

            // Remove workaround character if present
            if (result.decoded.contains(WORKAROUND_SINGLE_CHAR_ADDITION)) {
                LogUtils.d(context, TAG, "🔧 Removing workaround character")
                result.decoded = result.decoded.replace(WORKAROUND_SINGLE_CHAR_ADDITION, "")
            }

            LogUtils.d(context, TAG, "📄 Final decoded text: '${result.decoded.take(50)}...'")
            return@safeRun result
        }
    }

    /**
     * Decodes a message that was only encoded, not encrypted.
     * Returns null when it does not fit: that is expected (partner with other settings), so nothing is reported.
     */
    internal fun decodeWithoutEncryption(payload: String, base: Int, password: String): String? =
        try {
            val bytes = BaseXXXUtils.decodeToBytes(payload, base, password)
            // Strict UTF-8: a wrong alphabet must fail instead of giving random characters
            Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString().ifEmpty { null }
        } catch (e: Exception) {
            null
        }

    /**
     * Try decryption with the default scheme (no password)
     * This is the ULTIMA RATIO fallback when normal SiSa decryption fails
     */
    private fun tryDecryptionWithDefaultScheme(
        context: Context,
        encodedPayload: String,
        defaultScheme: String,
        defaultEncoding: String
    ): DecodeResult {
        return safeRun(TAG, context, defaultValue = DecodeResult(
            original = encodedPayload,
            decoded = encodedPayload,
            scheme = EncryptionMapper.ENCRYPTION_TEXT,
            encoding = defaultEncoding,
            success = false,
            notes = "ULTIMA RATIO: Exception during decryption"
        )) {
            LogUtils.d(context, TAG, "🔄 Trying DEFAULT scheme decryption")

            // If default scheme is SISA, try to decrypt with DEFAULT encoding but no password

            LogUtils.d(context, TAG, "📝 DEFAULT scheme is SISA, trying with no password")

            val base = extractEncodingBase(defaultEncoding)

            val plaintext = decodeWithoutEncryption(encodedPayload, base, "")

            if (plaintext == null) {
                LogUtils.w(context, TAG, "⚠️ Not decodable with DEFAULT scheme")
                return@safeRun DecodeResult(
                    original = encodedPayload,
                    decoded = encodedPayload,
                    scheme = EncryptionMapper.ENCRYPTION_TEXT,
                    encoding = defaultEncoding,
                    success = false,
                    notes = "ULTIMA RATIO: Base decode error"
                )
            }

            LogUtils.d(context, TAG, "✅ DEFAULT scheme decryption successful")
            return@safeRun DecodeResult(
                original = encodedPayload,
                decoded = plaintext,
                scheme = EncryptionMapper.ENCRYPTION_SISA,
                encoding = defaultEncoding,
                success = true,
                notes = "ULTIMA RATIO: Decoded with DEFAULT scheme (no password)"
            )
        }
    }
    /**
     * Try decryption with a specific date
     * taken from timestamp
     */
    /**
     * Try decryption with a specific date
     * taken from timestamp
     */
    private fun tryDecryptionWithDate(
        context: Context,
        phoneNumber: String,
        password: String,
        ciphertext: ByteArray,
        iv: ByteArray,
        timestamp: Long,
        encoding: String,
        encryptedMessage: String
    ): DecodeResult {
        return safeRun(TAG, context, defaultValue = DecodeResult(
            original = encryptedMessage,
            decoded = "[ERROR SiSa Decryption]",
            scheme = EncryptionMapper.ENCRYPTION_SISA,
            encoding = encoding,
            success = false,
            notes = "Exception during decryption with date",
        )) {
            val dateStr = getDateString(timestamp)
            LogUtils.d(context, TAG, "📅 Trying decryption with date: $dateStr")
            LogUtils.d(context, TAG, "📅 Password hash: ${hashString(password).take(8)}")

            // Get key for this date (from cache or derive)
            val aesKey = getOrCreateKeyForDate(context, phoneNumber, password, dateStr)
            if (aesKey == null) {
                LogUtils.e(context, TAG, "❌ Failed to get key for date $dateStr")
                return@safeRun DecodeResult(
                    original = encryptedMessage,
                    decoded = "[ERROR: Failed to get decryption key]",
                    scheme = EncryptionMapper.ENCRYPTION_SISA,
                    encoding = encoding,
                    success = false,
                    notes = "Key unavailable for date $dateStr",
                )
            }
            LogUtils.d(context, TAG, "✅ Key obtained for date $dateStr")

            // DEBUG: Log key hash (without exposing actual key)
            val digest = MessageDigest.getInstance("SHA-256")
            val keyHash = if (aesKey.encoded != null) {
                digest.digest(aesKey.encoded).take(8).joinToString("") { "%02x".format(it) }
            } else {
                val fallbackString = "${aesKey.algorithm}:${aesKey.format}:${aesKey.hashCode()}"
                digest.digest(fallbackString.toByteArray()).take(8).joinToString("") { "%02x".format(it) }
            }
            LogUtils.d(context, TAG, "🔑 KEY HASH: $keyHash")

            // Decrypt with the provided IV
            LogUtils.d(context, TAG, "🔓 Attempting decryption with GCM...")
            LogUtils.d(context, TAG, "  ciphertext length: ${ciphertext.size} bytes")
            LogUtils.d(context, TAG, "  ciphertext (hex): ${ciphertext.joinToString("") { "%02x".format(it) }}")
            LogUtils.d(context, TAG, "  iv (hex): ${iv.joinToString("") { "%02x".format(it) }}")

            val plaintextBytes = safeRun(TAG, context, defaultValue = null) {
                try {
                    decryptWithRetries(ciphertext, aesKey, iv)
                } catch (e: javax.crypto.AEADBadTagException) {
                    // Expected with another password, or with the key of another day: not a bug, no report
                    null
                }
            }

            if (plaintextBytes == null) {
                LogUtils.e(context, TAG, "❌ decryptWithRetries failed")
                return@safeRun DecodeResult(
                    original = encryptedMessage,
                    decoded = "[ERROR SiSa Decryption]",
                    scheme = EncryptionMapper.ENCRYPTION_SISA,
                    encoding = encoding,
                    success = false,
                    notes = "Decryption failed",
                )
            }

            LogUtils.d(context, TAG, "✅ Decryption successful, got ${plaintextBytes.size} bytes")
            LogUtils.d(context, TAG, "🔍 RAW decrypted bytes (hex): ${plaintextBytes.joinToString("") { "%02x".format(it) }}")
            LogUtils.d(context, TAG, "🔍 First 10 bytes as ints: ${plaintextBytes.take(10).map { it.toInt() }}")

            // Try to convert to string
            val plaintext = safeRun(TAG, context, defaultValue = null) {
                String(plaintextBytes, Charsets.UTF_8)
            }

            if (plaintext == null) {
                LogUtils.e(context, TAG, "❌ UTF-8 decoding failed")
                return@safeRun DecodeResult(
                    original = encryptedMessage,
                    decoded = "[ERROR: UTF-8 decoding failed]",
                    scheme = EncryptionMapper.ENCRYPTION_SISA,
                    encoding = encoding,
                    success = false,
                    notes = "UTF-8 decoding error",
                )
            }

            LogUtils.d(context, TAG, "🔍 Plaintext (raw): '$plaintext'")
            LogUtils.d(context, TAG, "🔍 Plaintext length: ${plaintext.length}")
            LogUtils.d(context, TAG, "🔍 Plaintext chars with codes: ${plaintext.take(20).map { "${it} (${it.code})" }}")

            // Verify that the decoded text is valid
            if (!isValidPlaintext(plaintext)) {
                LogUtils.d(context, TAG, "⚠️ Plaintext failed validation")
                LogUtils.d(context, TAG, "⚠️ First 20 chars (hex): ${plaintext.take(20).map { it.code.toString(16) }}")
                return@safeRun DecodeResult(
                    original = encryptedMessage,
                    decoded = plaintext,
                    scheme = EncryptionMapper.ENCRYPTION_SISA,
                    encoding = encoding,
                    success = false,
                    notes = "Invalid text with date $dateStr",
                )
            }

            LogUtils.d(context, TAG, "✅ Plaintext passed validation")
            DecodeResult(
                original = encryptedMessage,
                decoded = plaintext,
                scheme = EncryptionMapper.ENCRYPTION_SISA,
                encoding = encoding,
                success = true,
                notes = "SiSa decryption successful with date $dateStr",
            )
        }
    }

    /**
     * Get date string from timestamp (YYYYMMDD format)
     */
    private fun getDateString(timestamp: Long): String {
        val calendar = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
        calendar.timeInMillis = timestamp
        return SimpleDateFormat(DATE_FORMAT, Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(calendar.time)
    }

    // =============================================
    // 5. UTILITY FUNCTIONS
    // =============================================

    private fun decryptWithRetries(
        ciphertext: ByteArray,
        aesKey: SecretKey,
        iv: ByteArray,
        maxAttempts: Int = 3
    ): ByteArray {
        var lastException: Exception? = null

        for (attempt in 1..maxAttempts) {
            try {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                val gcmSpec = GCMParameterSpec(GCM_TAG_LENGTH, iv)
                cipher.init(Cipher.DECRYPT_MODE, aesKey, gcmSpec)
                return cipher.doFinal(ciphertext)
            } catch (e: javax.crypto.AEADBadTagException) {
                throw e // wrong key: trying again cannot help
            } catch (e: Exception) {
                lastException = e
                LogUtils.w(null, TAG, "⚠️ Decryption attempt $attempt failed: ${e.message}")
                if (attempt < maxAttempts) {
                    Thread.sleep(50)
                }
            }
        }

        throw lastException ?: Exception("Decryption failed after $maxAttempts attempts")
    }

    /**
     * should allow world languages
     * so the checks here are minimal
     */
    private fun isValidPlaintext(plaintext: String): Boolean {
        // empty?
        if (plaintext.isEmpty()) {
            LogUtils.d(null, TAG, "isValidPlaintext: false (empty)")
            return false
        }

        // Too long?
        if (plaintext.length > 100000) {
            LogUtils.d(null, TAG, "isValidPlaintext: false (too long: ${plaintext.length})")
            return false
        }

        // Valid utf-8
        if (plaintext.contains(Char(0))) {
            LogUtils.d(null, TAG, "isValidPlaintext: false (contains null char)")
            return false
        }

        return true
    }

    fun isSisaEncrypted(message: String): Boolean {
        return message.startsWith(EncryptionMapper.SISA_ENCR_PREFIX)
    }


    // =============================================
// 6. BYTE ARRAY ENCRYPTION FOR FILE TRANSFERS
// =============================================

    /**
     * Encrypt bytes with SiSa and encode using conversation's encoding
     */
    /**
     * Encrypt bytes with SiSa and encode using conversation's encoding
     */
    fun encryptBytes(
        context: Context,
        data: ByteArray,
        encodingBase: Int,
        encodingPassword: String,
        encryptionScheme: String,
        phoneNumber: String
    ): String {
        LogUtils.d(context, TAG, "🔐 SiSa encryptBytes for: $phoneNumber (${data.size} bytes)")
        LogUtils.d(context, TAG, "   encodingBase: $encodingBase")

        // 1. Get password for SiSa encryption
        val sisaPassword = PasswordManager.getStoredPassword(context, phoneNumber)
        if (sisaPassword.isEmpty()) {
            throw IllegalStateException("SiSa password not available for $phoneNumber")
        }

        // 2. Get current date for key derivation
        val timestamp = System.currentTimeMillis()
        val dateStr = getDateString(timestamp)

        // 3. Get or create AES key for this date
        val aesKey = getOrCreateKeyForDate(context, phoneNumber, sisaPassword, dateStr)
            ?: throw IllegalStateException("Failed to get encryption key for $phoneNumber")

        // 4. Random IV, new for every file chunk
        val iv = newRandomIv()

        // 5. Encrypt raw bytes with AES-GCM
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val gcmSpec = GCMParameterSpec(GCM_TAG_LENGTH, iv)
        cipher.init(Cipher.ENCRYPT_MODE, aesKey, gcmSpec)
        val cipherText = cipher.doFinal(data)

        // 6. Combine IV + ciphertext
        val combined = iv + cipherText

        // 7. Encode using conversation's encoding
        val encoded = BaseXXXUtils.encode(combined, encodingBase, encodingPassword)

        LogUtils.d(context, TAG, "✅ EncryptBytes success: ${encoded.length} chars")
        return encoded
    }

    /**
     * Decrypt bytes with SiSa after decoding using conversation's encoding
     */
    fun decryptBytes(
        context: Context,
        encodedData: String,
        encodingBase: Int,
        encodingPassword: String,
        encryptionScheme: String,
        phoneNumber: String,
        timestamp: Long = 0
    ): ByteArray {
        LogUtils.d(context, TAG, "🔓 SiSa decryptBytes for: $phoneNumber")
        LogUtils.d(context, TAG, "   encodingBase: $encodingBase")

        // 1. Decode using conversation's encoding
        val combined = BaseXXXUtils.decodeToBytes(encodedData, encodingBase, encodingPassword)

        if (combined.size < IV_SIZE) {
            throw IllegalArgumentException("Data too short: ${combined.size} < $IV_SIZE")
        }

        // 2. Extract IV and ciphertext
        val iv = combined.copyOfRange(0, IV_SIZE)
        val ciphertext = combined.copyOfRange(IV_SIZE, combined.size)

        // 3. Get SiSa password
        val sisaPassword = PasswordManager.getStoredPassword(context, phoneNumber)
        if (sisaPassword.isEmpty()) {
            throw IllegalStateException("SiSa password not available for $phoneNumber")
        }

        // 4. Determine which date to use
        val decryptionTimestamp = if (timestamp > 0) timestamp else System.currentTimeMillis()

        // Try current day
        var result = tryDecryptBytesWithDate(context, sisaPassword, ciphertext, iv, decryptionTimestamp)

        // If failed, try previous day
        if (result == null) {
            val calendar = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
            calendar.timeInMillis = decryptionTimestamp
            calendar.add(Calendar.DAY_OF_MONTH, -1)
            result = tryDecryptBytesWithDate(context, sisaPassword, ciphertext, iv, calendar.timeInMillis)
        }

        return result ?: throw IllegalStateException("Decryption failed for all dates")
    }

    /**
     * Try byte decryption with a specific date
     */
    private fun tryDecryptBytesWithDate(
        context: Context,
        sisaPassword: String,
        ciphertext: ByteArray,
        iv: ByteArray,
        timestamp: Long
    ): ByteArray? {
        return safeRun(TAG, context, defaultValue = null) {
            val dateStr = getDateString(timestamp)
            val aesKey = getOrCreateKeyForDate(context, "", sisaPassword, dateStr)
                ?: return@safeRun null

            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            val gcmSpec = GCMParameterSpec(GCM_TAG_LENGTH, iv)
            cipher.init(Cipher.DECRYPT_MODE, aesKey, gcmSpec)
            cipher.doFinal(ciphertext)
        }
    }

}
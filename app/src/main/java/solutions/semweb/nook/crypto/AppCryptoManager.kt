package solutions.semweb.nook.crypto

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import solutions.semweb.nook.LogUtils
import solutions.semweb.nook.safeRun
import java.security.MessageDigest
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

object AppCryptoManager {
    private const val TAG = "AppCryptoManager"
    private const val KEY_ALIAS = "nook_app_master_key"
    private const val SHARED_PREFS_NAME = "nook_secure_prefs_final"

    // Keys
    private var masterKey: SecretKey? = null
    private var hmacKey: SecretKeySpec? = null

    /** Why the master key is not available; empty if everything is fine */
    var keyProblem = ""
        private set

    // Mapping cache
    private val keyCache = mutableMapOf<String, String>()      // plain → encrypted
    val reverseCache = mutableMapOf<String, String>()   // encrypted → plain
    private var initialized = false

    // Synchronization lock
    private val cryptoLock = Any()

    // Context for safeRun
    private var appContext: Context? = null

    fun initializeSync(context: Context): Boolean {
        synchronized(cryptoLock) {
            if (initialized) {
                LogUtils.d(TAG, "✅ Already initialized")
                return true
            }

            LogUtils.d(TAG, "🔐 SYNCHRONOUS INIT STARTING")

            appContext = context.applicationContext

            return safeRun(TAG, appContext, defaultValue = false) {
                // Never a new key if there are already data: see MasterKey
                val loader = MasterKey.of(context, KEY_ALIAS, SHARED_PREFS_NAME)
                masterKey = loader.load()
                keyProblem = if (masterKey == null) loader.problem else ""

                if (masterKey == null) {
                    LogUtils.e(TAG, "❌ Master key not available: $keyProblem")
                    return@safeRun false
                }

                createHmacKeyFromMaster()

                loadKeyMappings(context)

                val testPassed = testQuickEncryption()

                if (!testPassed) {
                    LogUtils.e(TAG, "❌ Encryption test failed")
                    return@safeRun false
                }

                initialized = true
                LogUtils.d(TAG, "✅✅✅ SYNCHRONOUS INIT COMPLETE!")
                true
            } ?: false
        }
    }

    private fun testQuickEncryption(): Boolean {
        synchronized(cryptoLock) {
            return safeRun(TAG, appContext, defaultValue = false) {
                val testText = "test_quick_${System.currentTimeMillis()}"
                val encrypted = encrypt64Value(testText)
                val decrypted = decrypt64Value(encrypted)

                val success = decrypted == testText
                LogUtils.d(TAG, "🧪 Rapid test: ${if (success) "✅ OK" else "❌ FAILED"}")
                success
            } ?: false
        }
    }

    // =============================================
    // BASE64 DETECTION UTILITIES
    // =============================================

    // Smallest possible output of encrypt64Value: 12 (IV) + 1 (data) + 16 (tag) bytes = 40 Base64 chars
    private const val MIN_CIPHERTEXT_LENGTH = 40

    /**
     * Checks if a string is well-formed Base64 (alphabet, length, padding).
     * Pure check: it never decodes, so it never throws.
     */
    fun isValidBase64(str: String): Boolean {
        if (str.length < 16 || str.length % 4 != 0) return false

        val body = str.trimEnd('=')
        if (str.length - body.length > 2) return false

        return body.all { c ->
            c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '+' || c == '/'
        }
    }

    /**
     * True only if the string can be an output of encrypt64Value
     */
    fun isCiphertext(str: String): Boolean =
        str.length >= MIN_CIPHERTEXT_LENGTH && isValidBase64(str)

    /**
     * Checks if a string looks like it's already encrypted/encoded
     * Uses actual Base64 decoding for accuracy
     */
    fun looksLikeEncoded(str: String): Boolean {
        if (str.isEmpty() || str.length < 16) return false

        var score = 0

        // 1. Most reliable: Check if it's valid Base64
        if (isValidBase64(str)) {
            score += 5

            // If it's valid Base64, also check if it decodes to something that looks like encrypted data
            safeRun(TAG, appContext) {
                val decodedBytes = Base64.decode(str, Base64.DEFAULT)
                // Encrypted data is typically binary with high entropy
                if (decodedBytes.size > 16) {
                    val entropy = calculateEntropy(decodedBytes)
                    if (entropy > 7.0) score += 2 // High entropy suggests encrypted data
                }
            }
        }

        // 2. Check for our encryption markers
        if (str.startsWith("k_")) score += 2  // Key hash marker

        // 3. Check for absence of spaces and common plain text patterns
        if (!str.contains(" ")) score += 1

        // 4. Length check - encrypted data is typically longer than plain text
        if (str.length > 50) score += 1

        // 5. Negative indicators (things that suggest plain text)
        if (str.contains(Regex("[aeiou]{3,}", RegexOption.IGNORE_CASE))) score -= 3 // Has vowels (likely plain text)
        if (str.contains(Regex("[.,!?]"))) score -= 2 // Has punctuation
        if (str.contains(Regex("\\d{4,}"))) score -= 1 // Has long numbers (could be phone)

        LogUtils.d(TAG, "looksLikeEncoded score for '${str.take(30)}...': $score")

        // Threshold: score >= 6 means likely encoded
        return score >= 6
    }

    /**
     * Calculate Shannon entropy of byte array
     * Higher entropy (>7) suggests encrypted/compressed data
     * Lower entropy suggests plain text
     */
    private fun calculateEntropy(data: ByteArray): Double {
        if (data.isEmpty()) return 0.0

        val freq = IntArray(256)
        for (b in data) {
            freq[b.toInt() and 0xFF]++
        }

        var entropy = 0.0
        val len = data.size.toDouble()

        for (count in freq) {
            if (count > 0) {
                val p = count / len
                entropy -= p * (Math.log(p) / Math.log(2.0))
            }
        }

        return entropy
    }

    /**
     * Quick test to verify if a string is plain text
     */
    fun isLikelyPlainText(str: String): Boolean {
        if (str.isEmpty() || str.length < 5) return true

        // If it's valid Base64, it's definitely not plain text
        if (isValidBase64(str)) return false

        // Check for common plain text characteristics
        val hasSpaces = str.contains(" ")
        val hasVowels = str.contains(Regex("[aeiouAEIOU]"))
        val hasPunctuation = str.contains(Regex("[.,!?;:]"))
        val hasWords = str.split(Regex("\\s+")).any { it.length > 3 }

        // Plain text usually has at least some of these
        val plainTextScore = listOf(hasSpaces, hasVowels, hasPunctuation, hasWords).count { it }

        return plainTextScore >= 2
    }

    // =============================================
    // 2. HMAC MANAGEMENT FOR KEY NAMES
    // =============================================

    private fun createHmacKeyFromMaster() {
        synchronized(cryptoLock) {
            safeRun(TAG, appContext) {
                val masterKeyBytes = when (val key = masterKey) {
                    is SecretKeySpec -> key.encoded
                    else -> {
                        // For KeyStore keys - derive from alias
                        val digest = MessageDigest.getInstance("SHA-256")
                        digest.digest(KEY_ALIAS.toByteArray() + "HMAC_SALT".toByteArray())
                    }
                }

                // Derive HMAC keys
                val digest = MessageDigest.getInstance("SHA-256")
                val hmacKeyBytes = digest.digest(masterKeyBytes + "HMAC_KEY_DERIVATION".toByteArray())
                hmacKey = SecretKeySpec(hmacKeyBytes, "HmacSHA256")

                LogUtils.d(TAG, "✅ HMAC key derived")
            }

            // Deterministic fallback
            if (hmacKey == null) {
                val fallbackKey = "FALLBACK_HMAC_KEY_${KEY_ALIAS.hashCode()}".toByteArray()
                hmacKey = SecretKeySpec(fallbackKey, "HmacSHA256")
            }
        }
    }

    fun encrypt64Key(plainKey: String): String {
        synchronized(cryptoLock) {
            // If already in cache - use this
            keyCache[plainKey]?.let { return it }

            // or encrypt
            val encrypted: String = if (hmacKey != null) {
                safeRun(TAG, appContext, defaultValue = fallbackHash(plainKey)) {
                    val mac = Mac.getInstance("HmacSHA256")
                    mac.init(hmacKey)
                    val hashBytes = mac.doFinal(plainKey.toByteArray(Charsets.UTF_8))

                    // Base64 URL-safe
                    Base64.encodeToString(hashBytes, Base64.NO_WRAP)
                        .replace("/", "_")
                        .replace("+", "-")
                        .replace("=", "")
                        .take(32)
                } ?: fallbackHash(plainKey)
            } else {
                fallbackHash(plainKey)
            }

            // Add prefix and save in cache
            val result = "k_$encrypted"
            keyCache[plainKey] = result
            reverseCache[result] = plainKey

            return result
        }
    }

    private fun fallbackHash(keyName: String): String {
        return safeRun(TAG, appContext, defaultValue = "f_" + keyName.hashCode().toString(16).padStart(8, '0')) {
            val digest = MessageDigest.getInstance("SHA-256")
            val hashBytes = digest.digest(keyName.toByteArray(Charsets.UTF_8))
            Base64.encodeToString(hashBytes, Base64.NO_WRAP)
                .replace("/", "_")
                .replace("+", "-")
                .replace("=", "")
                .take(32)
        } ?: "f_" + keyName.hashCode().toString(16).padStart(8, '0')
    }

    // =============================================
    // 3. ENCRYPT/DECRYPT values
    // using standard Base64 and cipher
    // =============================================

    /**
     * Never gives back the clear text: it would be saved without protection.
     * @throws IllegalStateException if it is not possible to encrypt
     */
    fun encrypt64Value(data: String): String {
        synchronized(cryptoLock) {
            if (data.isEmpty()) return data
            val key = masterKey ?: throw IllegalStateException("Master key not available")

            val encrypted = withRetries {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, key)
                cipher.iv + cipher.doFinal(data.toByteArray(Charsets.UTF_8))
            }
            return Base64.encodeToString(encrypted, Base64.NO_WRAP)
        }
    }

    /** The Keystore is another process, and may fail for a moment */
    private fun <T> withRetries(action: () -> T): T {
        var last: Exception? = null
        for (attempt in 1..3) {
            try {
                return action()
            } catch (e: AEADBadTagException) {
                throw e         // wrong data: another attempt is of no use
            } catch (e: Exception) {
                last = e
                if (attempt < 3) Thread.sleep(50L * attempt)
            }
        }
        throw IllegalStateException("Encryption not available", last)
    }

    fun decrypt64Value(encryptedData: String): String {
        synchronized(cryptoLock) {
            if (masterKey == null || !isCiphertext(encryptedData)) {
                return encryptedData
            }

            return safeRun(TAG, appContext, defaultValue = encryptedData) {
                val combined = Base64.decode(encryptedData, Base64.DEFAULT)
                if (combined.size < 12) return@safeRun encryptedData

                val iv = combined.copyOfRange(0, 12)
                val ciphertext = combined.copyOfRange(12, combined.size)

                val decrypted = withRetries {
                    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                    cipher.init(Cipher.DECRYPT_MODE, masterKey, GCMParameterSpec(128, iv))
                    cipher.doFinal(ciphertext)
                }
                String(decrypted, Charsets.UTF_8)
            } ?: encryptedData
        }
    }

    // =============================================
    // 4. MAPPING MANAGEMENT
    // =============================================

    private fun loadKeyMappings(context: Context) {
        synchronized(cryptoLock) {
            safeRun(TAG, appContext) {
                val prefs = context.getSharedPreferences(SHARED_PREFS_NAME, Context.MODE_PRIVATE)
                val json = prefs.getString("key_mappings", null)

                if (json != null) {
                    val type = object : TypeToken<Map<String, String>>() {}.type
                    val mappings: Map<String, String> = Gson().fromJson(json, type)

                    mappings.forEach { (plainKey, encryptedKey) ->
                        keyCache[plainKey] = encryptedKey
                        reverseCache[encryptedKey] = plainKey
                    }

                    LogUtils.d(TAG, "✅ Loaded ${mappings.size} key mappings")
                }
            }
        }
    }

    private fun saveKeyMappings(context: Context) {
        synchronized(cryptoLock) {
            safeRun(TAG, appContext) {
                val prefs = context.getSharedPreferences(SHARED_PREFS_NAME, Context.MODE_PRIVATE)
                val json = Gson().toJson(keyCache)
                prefs.edit().putString("key_mappings", json).apply()
                LogUtils.d(TAG, "💾 Saved ${keyCache.size} mappings")
            }
        }
    }

    // =============================================
    // 5. SHARED PREFERENCES COMPLETE
    // =============================================

    fun createSecurePreferences(context: Context): SharedPreferences {
        LogUtils.d(TAG, "📁 Creating SecurePreferences")

        return object : SharedPreferences {
            private val delegate = context.getSharedPreferences(
                SHARED_PREFS_NAME,
                Context.MODE_PRIVATE
            )

            override fun contains(key: String): Boolean {
                synchronized(cryptoLock) {
                    val encryptedKey = encrypt64Key(key)
                    return delegate.contains(encryptedKey)
                }
            }

            override fun edit(): SharedPreferences.Editor {
                return SecureEditor(context)
            }

            inner class SecureEditor(private val context: Context) : SharedPreferences.Editor {
                private val editor = delegate.edit()
                private val changes = mutableMapOf<String, Pair<String?, Boolean>>()

                override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor {
                    return putString(key, value.toString())
                }

                override fun putFloat(key: String, value: Float): SharedPreferences.Editor {
                    return putString(key, value.toString())
                }

                override fun putInt(key: String, value: Int): SharedPreferences.Editor {
                    return putString(key, value.toString())
                }

                override fun putLong(key: String, value: Long): SharedPreferences.Editor {
                    return putString(key, value.toString())
                }

                override fun putString(key: String, value: String?): SharedPreferences.Editor {
                    synchronized(cryptoLock) {
                        val encryptedKey = encrypt64Key(key)
                        try {
                            val encryptedValue = if (value != null) encrypt64Value(value) else null
                            changes[encryptedKey] = Pair(encryptedValue, false)
                        } catch (e: IllegalStateException) {
                            // The old value remains: better than a new one in clear
                            LogUtils.e(TAG, "❌ Setting not saved: ${e.message}")
                        }
                    }
                    return this
                }

                override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor {
                    val json = if (values != null) Gson().toJson(values) else null
                    return putString(key, json)
                }

                override fun remove(key: String): SharedPreferences.Editor {
                    synchronized(cryptoLock) {
                        val encryptedKey = encrypt64Key(key)
                        changes[encryptedKey] = Pair(null, true)
                    }
                    return this
                }

                override fun clear(): SharedPreferences.Editor {
                    editor.clear()
                    return this
                }

                override fun apply() {
                    applyChanges()
                    saveKeyMappings(context)
                    editor.apply()
                }

                override fun commit(): Boolean {
                    applyChanges()
                    saveKeyMappings(context)
                    return editor.commit()
                }

                private fun applyChanges() {
                    synchronized(cryptoLock) {
                        changes.forEach { (encryptedKey, pair) ->
                            val (encryptedValue, isRemove) = pair
                            if (isRemove) {
                                editor.remove(encryptedKey)
                            } else if (encryptedValue != null) {
                                editor.putString(encryptedKey, encryptedValue)
                            } else {
                                editor.remove(encryptedKey)
                            }
                        }
                        changes.clear()
                    }
                }
            }

            override fun getAll(): MutableMap<String, *> {
                synchronized(cryptoLock) {
                    val map = mutableMapOf<String, Any>()
                    delegate.all.forEach { (encryptedKey, encryptedValue) ->
                        if (encryptedValue is String) {
                            val plainKey = reverseCache[encryptedKey]
                            if (plainKey != null) {
                                val decryptedValue = decrypt64Value(encryptedValue)
                                map[plainKey] = decryptedValue
                            }
                        }
                    }
                    return map
                }
            }

            override fun getBoolean(key: String, defValue: Boolean): Boolean {
                val value = getString(key, defValue.toString())
                return value?.toBooleanStrictOrNull() ?: defValue
            }

            override fun getFloat(key: String, defValue: Float): Float {
                val value = getString(key, defValue.toString())
                return value?.toFloatOrNull() ?: defValue
            }

            override fun getInt(key: String, defValue: Int): Int {
                val value = getString(key, defValue.toString())
                return value?.toIntOrNull() ?: defValue
            }

            override fun getLong(key: String, defValue: Long): Long {
                val value = getString(key, defValue.toString())
                return value?.toLongOrNull() ?: defValue
            }

            override fun getString(key: String, defValue: String?): String? {
                synchronized(cryptoLock) {
                    val encryptedKey = encrypt64Key(key)
                    val encryptedValue = delegate.getString(encryptedKey, null)

                    return if (encryptedValue != null) {
                        val decrypted = decrypt64Value(encryptedValue)
                        if (decrypted.isNotEmpty()) decrypted else defValue
                    } else {
                        defValue
                    }
                }
            }

            override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? {
                val json = getString(key, null)
                return if (json != null) {
                    safeRun<MutableSet<String>?>(TAG, appContext, defaultValue = defValues) {
                        Gson().fromJson(json, MutableSet::class.java) as MutableSet<String>
                    }
                } else {
                    defValues
                }
            }

            override fun registerOnSharedPreferenceChangeListener(
                listener: SharedPreferences.OnSharedPreferenceChangeListener
            ) {
                delegate.registerOnSharedPreferenceChangeListener(listener)
            }

            override fun unregisterOnSharedPreferenceChangeListener(
                listener: SharedPreferences.OnSharedPreferenceChangeListener
            ) {
                delegate.unregisterOnSharedPreferenceChangeListener(listener)
            }
        }
    }

    // =============================================
    // 6. TEST AND UTILITIES
    // =============================================

    fun testFullEncryption(context: Context): Boolean {
        synchronized(cryptoLock) {
            LogUtils.d(TAG, "🧪 FULL TEST IN PROGRESS...")

            return safeRun(TAG, appContext, defaultValue = false) {
                // Test 1: Encrypting/Decrypting values
                val testValue = "test_value_${System.currentTimeMillis()}"
                val encryptedValue = encrypt64Value(testValue)
                val decryptedValue = decrypt64Value(encryptedValue)

                val test1 = decryptedValue == testValue
                LogUtils.d(TAG, "Test valori: ${if (test1) "✅" else "❌"} ($decryptedValue)")

                // Test 2: Encrypting keys (deterministic)
                val testKey = "test_key_${System.currentTimeMillis()}"
                val encryptedKey1 = encrypt64Key(testKey)
                val encryptedKey2 = encrypt64Key(testKey) // should be the same!

                val test2 = encryptedKey1 == encryptedKey2
                LogUtils.d(TAG, "Deterministic key test: ${if (test2) "✅" else "❌"} ($encryptedKey1)")

                // Test 3: SharedPreferences complete
                val prefs = createSecurePreferences(context)
                val testKey3 = "test_pref_key"
                val testValue3 = "test_pref_value"

                prefs.edit().putString(testKey3, testValue3).commit()

                val readValue = prefs.getString(testKey3, null)
                val test3 = readValue == testValue3

                LogUtils.d(TAG, "Test SharedPreferences: ${if (test3) "✅" else "❌"} ($readValue)")

                // Cleanup
                prefs.edit().remove(testKey3).apply()

                val allPassed = test1 && test2 && test3
                LogUtils.d(TAG, "🧪 TEST COMPLETE: ${if (allPassed) "✅✅✅ PASSED" else "❌❌❌ FAILED"}")

                allPassed
            } ?: false
        }
    }

    fun isEncryptionActive(): Boolean {
        synchronized(cryptoLock) {
            return initialized && masterKey != null
        }
    }

    fun debugInfo(): String {
        synchronized(cryptoLock) {
            return buildString {
                append("🔐 CRYPTOGRAPHIC SYSTEM INFO:\n")
                append("• Initialized: $initialized\n")
                append("• Master key: ${if (masterKey != null) "✅" else "❌"}\n")
                append("• HMAC key: ${if (hmacKey != null) "✅" else "❌"}\n")
                append("• Mappings: ${keyCache.size} keys\n")
                append("• Key problem: ${keyProblem.ifEmpty { "-" }}\n")

                if (keyCache.isNotEmpty()) {
                    append("\n📋 FIRST 5 MAPPINGS:\n")
                    keyCache.entries.take(5).forEach { (plain, encrypted) ->
                        append("  '$plain' → '$encrypted'\n")
                    }
                }
            }
        }
    }

    /**
     * Verify all encrypted data in cache (debug utility)
     */
    fun verifyAllEncryptedData(context: Context): Boolean {
        synchronized(cryptoLock) {
            if (!initialized) {
                LogUtils.e(TAG, "❌ Cannot verify: Crypto not initialized")
                return false
            }

            LogUtils.d(TAG, "🔍 Verifying all encrypted data in cache...")

            var successCount = 0
            var failureCount = 0

            // Test a sample of the key cache
            val entriesToTest = keyCache.entries.take(100) // Limit to 100 to avoid performance issues
            entriesToTest.forEach { (plain, encrypted) ->
                safeRun(TAG, appContext) {
                    val decrypted = decrypt64Value(encrypted)
                    if (decrypted == plain) {
                        successCount++
                    } else {
                        failureCount++
                        LogUtils.e(TAG, "❌ Cache verification failed: '$plain' -> '$encrypted' -> '$decrypted'")
                    }
                }
            }

            LogUtils.d(TAG, "📊 Cache verification complete: $successCount successes, $failureCount failures")

            return failureCount == 0
        }
    }
}
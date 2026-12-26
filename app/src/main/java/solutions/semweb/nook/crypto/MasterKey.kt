package solutions.semweb.nook.crypto

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The key that protects the whole database, and with it the keys of all the documents.
 *
 * If it is lost or replaced, everything becomes unreadable for ever. So there is one rule: a new key is created
 * only if it is certain that there has never been one. In every doubt load() returns null, and NooK has to stop.
 */
class MasterKey(private val vault: Vault, private val notes: Notes, private val wait: (Long) -> Unit = { Thread.sleep(it) }) {

    /** The place of the key: the Keystore of Android */
    interface Vault {
        /** Null only if there is no key; an exception if it cannot be read */
        fun load(): SecretKey?
        fun create(): SecretKey
    }

    /** What we remember about the key. Nothing of this is secret, except the old key. */
    interface Notes {
        /** A known text, encrypted with the right key */
        var proof: String?
        /** Older versions, only if the Keystore did not work: a key saved in the private area of NooK */
        val oldKey: SecretKey?
        /** NooK has already saved something with a key */
        val hasOldData: Boolean
    }

    var problem: String = ""
        private set

    fun load(): SecretKey? {
        for (pause in PAUSES) {
            if (pause > 0) wait(pause)
            try {
                val key = tryOnce()
                if (key != null) return key
            } catch (e: Exception) {
                // The Keystore throws many kinds of exceptions, also undocumented ones. All mean: not now.
                problem = "${e.javaClass.simpleName}: ${e.message}"
            }
        }
        return null
    }

    private fun tryOnce(): SecretKey? {
        val existing = vault.load() ?: notes.oldKey
        if (existing != null) return existing.takeIf { isRight(it) }

        // The Keystore says "no key" also for some errors: we know better
        if (notes.proof != null || notes.hasOldData) {
            problem = "The key is missing, but there are data encrypted with it"
            return null
        }
        return vault.create().takeIf { isRight(it) }
    }

    /** Also proves that the key works, before anything is encrypted with it */
    private fun isRight(key: SecretKey): Boolean {
        val proof = notes.proof
        if (proof == null) {
            val new = encrypt(key, TEXT)
            if (decrypt(key, new) != TEXT) return false
            notes.proof = new
            return true
        }
        val isRight = decrypt(key, proof) == TEXT
        if (!isRight) problem = "This is another key"
        return isRight
    }

    private fun encrypt(key: SecretKey, text: String): String {
        val cipher = Cipher.getInstance(MODE)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        return Base64.encodeToString(cipher.iv + cipher.doFinal(text.toByteArray()), Base64.NO_WRAP)
    }

    private fun decrypt(key: SecretKey, text: String): String {
        val bytes = Base64.decode(text, Base64.NO_WRAP)
        val cipher = Cipher.getInstance(MODE)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes, 0, 12))
        return String(cipher.doFinal(bytes, 12, bytes.size - 12))
    }

    companion object {
        private const val MODE = "AES/GCM/NoPadding"
        private const val TEXT = "NooK master key"
        private val PAUSES = listOf(0L, 100L, 200L, 400L, 800L)

        fun of(context: Context, alias: String, securePreferences: String) =
            MasterKey(AndroidVault(alias), StoredNotes(context.applicationContext, securePreferences))
    }

    private class AndroidVault(private val alias: String) : Vault {
        private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

        override fun load(): SecretKey? {
            val store = store()
            if (!store.containsAlias(alias)) return null
            return store.getKey(alias, null) as? SecretKey ?: throw GeneralSecurityException("Key not readable")
        }

        override fun create(): SecretKey {
            // generateKey() replaces an existing key without a word
            if (store().containsAlias(alias)) throw GeneralSecurityException("There is already a key")
            return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
                init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .setUserAuthenticationRequired(false)
                    .setRandomizedEncryptionRequired(true)
                    .build())
            }.generateKey()
        }
    }

    private class StoredNotes(context: Context, securePreferences: String) : Notes {
        private val notes = context.getSharedPreferences("nook_key_store", Context.MODE_PRIVATE)
        private val data = context.getSharedPreferences(securePreferences, Context.MODE_PRIVATE)

        override var proof: String?
            get() = notes.getString("proof", null)
            set(value) {
                // commit: it must be on disk before the first data
                if (!notes.edit().putString("proof", value).commit()) throw GeneralSecurityException("Proof not saved")
            }

        override val oldKey: SecretKey?
            get() = notes.getString("crypto_key_data", null)
                ?.let { Base64.decode(it, Base64.DEFAULT) }
                ?.takeIf { it.isNotEmpty() }
                ?.let { SecretKeySpec(it, "AES") }

        override val hasOldData: Boolean get() = data.all.isNotEmpty()
    }
}

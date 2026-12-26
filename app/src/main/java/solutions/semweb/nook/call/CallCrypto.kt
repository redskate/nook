package solutions.semweb.nook.call

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Keys of ONE call.
 *
 * Every call has a new pair of keys (ECDH P-256), mixed with the password of the chat:
 * - who records everything and learns the password later still cannot listen to the call
 * - who can break ECDH (a future quantum computer) still needs the password
 * - who does not know the password cannot take part, nor put himself in the middle
 *
 * The keys are different for each direction and for audio and commands.
 */
class CallCrypto(private val roomId: String, private val callId: String, private val isCaller: Boolean) {

    companion object {
        private const val LABEL = "nook-call-v1"
        private const val PBKDF2_ITERATIONS = 100_000
        private const val TAG_BITS = 128
        private const val COUNTER_BYTES = 8
        const val OVERHEAD = COUNTER_BYTES + TAG_BITS / 8

        /** Slow on purpose (against attempts to guess the password): never on the main thread */
        fun passwordKey(password: String, roomId: String): ByteArray {
            val salt = "$LABEL|$roomId".toByteArray()
            val spec = PBEKeySpec(password.toCharArray(), salt, PBKDF2_ITERATIONS, 256)
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        }

        private fun hmac(key: ByteArray, vararg data: ByteArray): ByteArray =
            Mac.getInstance("HmacSHA256").run {
                init(SecretKeySpec(key, "HmacSHA256"))
                data.forEach { update(it) }
                doFinal()
            }
    }

    private val keyPair: KeyPair = KeyPairGenerator.getInstance("EC").run {
        initialize(ECGenParameterSpec("secp256r1"))
        generateKeyPair()
    }
    val publicKey: ByteArray = keyPair.public.encoded

    private lateinit var masterKey: ByteArray

    lateinit var audioOut: Sealer private set
    lateinit var audioIn: Opener private set
    lateinit var commandOut: Sealer private set
    lateinit var commandIn: Opener private set

    /** @throws GeneralSecurityException if the key of the partner is not valid */
    fun agree(partnerPublicKey: ByteArray, passwordKey: ByteArray) {
        val partner = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(partnerPublicKey))
        val shared = KeyAgreement.getInstance("ECDH").run {
            init(keyPair.private)
            doPhase(partner, true)
            generateSecret()
        }

        val callerKey = if (isCaller) publicKey else partnerPublicKey
        val calledKey = if (isCaller) partnerPublicKey else publicKey
        val transcript = ByteArrayOutputStream().apply {
            for (part in listOf(LABEL.toByteArray(), roomId.toByteArray(), callId.toByteArray(), callerKey, calledKey)) {
                write(ByteBuffer.allocate(4).putInt(part.size).array())
                write(part)
            }
        }.toByteArray()

        // HKDF: extract here, expand in key()
        masterKey = hmac(MessageDigest.getInstance("SHA-256").digest(transcript), shared, passwordKey)

        val me = if (isCaller) "caller" else "called"
        val other = if (isCaller) "called" else "caller"
        audioOut = Sealer(key("audio $me"))
        audioIn = Opener(key("audio $other"))
        commandOut = Sealer(key("command $me"))
        commandIn = Opener(key("command $other"))
    }

    private fun key(purpose: String): ByteArray = hmac(masterKey, purpose.toByteArray(), byteArrayOf(1))

    /** Proves to the partner that we know the password */
    fun myProof(): ByteArray = hmac(key(if (isCaller) "proof caller" else "proof called"), byteArrayOf(0))

    fun isPartnerProof(proof: ByteArray): Boolean =
        MessageDigest.isEqual(hmac(key(if (isCaller) "proof called" else "proof caller"), byteArrayOf(0)), proof)

    private class Nonce(counter: Long) {
        // Never used twice with the same key: the key lives for one call, and the counter only grows
        val bytes: ByteArray = ByteBuffer.allocate(12).putInt(0).putLong(counter).array()
    }

    class Sealer(key: ByteArray) {
        private val key = SecretKeySpec(key, "AES")
        private var counter = 0L

        @Synchronized
        fun seal(plain: ByteArray): ByteArray {
            counter++
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, Nonce(counter).bytes))
            return ByteBuffer.allocate(COUNTER_BYTES).putLong(counter).array() + cipher.doFinal(plain)
        }
    }

    class Opener(key: ByteArray) {
        private val key = SecretKeySpec(key, "AES")
        private var last = 0L

        /** Of the last packet that was good */
        val lastNumber: Long @Synchronized get() = last

        /** Null if it is false, changed, repeated or old */
        @Synchronized
        fun open(sealed: ByteArray): ByteArray? {
            if (sealed.size < OVERHEAD) return null
            val counter = ByteBuffer.wrap(sealed).long
            if (counter <= last) return null
            return try {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, Nonce(counter).bytes))
                val plain = cipher.doFinal(sealed, COUNTER_BYTES, sealed.size - COUNTER_BYTES)
                last = counter
                plain
            } catch (e: GeneralSecurityException) {
                null
            }
        }
    }
}

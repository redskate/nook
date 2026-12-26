package solutions.semweb.nook.relaying

import android.content.Context
import android.util.Base64
import solutions.semweb.nook.crypto.SisaCrypto
import solutions.semweb.nook.safeRun

class EncryptionManager private constructor(private val context: Context) {

    companion object {
        private const val TAG = "EncryptionManager"

        @Volatile
        private var instance: EncryptionManager? = null

        fun getInstance(context: Context): EncryptionManager {
            return instance ?: synchronized(this) {
                instance ?: EncryptionManager(context.applicationContext).also { instance = it }
            }
        }
    }

    fun encryptChunk(data: ByteArray, phoneNumber: String): ByteArray {
        return safeRun(TAG, context, defaultValue = ByteArray(0)) {
            val base64Data = Base64.encodeToString(data, Base64.NO_WRAP)
            val encrypted = SisaCrypto.encryptEncMessage(
                context,
                phoneNumber,
                base64Data,
                "aes",
                ""
            )
            encrypted.toByteArray(Charsets.UTF_8)
        } ?: ByteArray(0)
    }

    fun decryptChunk(data: ByteArray, phoneNumber: String): ByteArray {
        return safeRun(TAG, context, defaultValue = data) {
            val encryptedText = String(data, Charsets.UTF_8)
            val result = SisaCrypto.decryptMessage(
                context,
                phoneNumber,
                "aes",
                "",
                encryptedText,
                System.currentTimeMillis()
            )
            if (result.success) {
                Base64.decode(result.decoded, Base64.DEFAULT)
            } else {
                data
            }
        } ?: data
    }

    fun decryptCompleteFile(data: ByteArray, phoneNumber: String): ByteArray {
        return safeRun(TAG, context, defaultValue = ByteArray(0)) {
            val encryptedText = String(data, Charsets.UTF_8)

            // Try multiple decryption strategies
            val result = SisaCrypto.decryptMessage(
                context,
                phoneNumber,
                "aes",
                "",
                encryptedText,
                System.currentTimeMillis()
            )
            if (result.success) return@safeRun Base64.decode(result.decoded, Base64.DEFAULT)

            // Try decrypting as concatenated JSON chunks
            val concatenatedResult = decryptConcatenatedChunks(data, phoneNumber)
            if (concatenatedResult.isNotEmpty()) return@safeRun concatenatedResult

            // Try direct decryption
            return@safeRun tryDirectDecryption(data, phoneNumber)
        } ?: ByteArray(0)
    }

    private fun decryptConcatenatedChunks(encryptedData: ByteArray, phoneNumber: String): ByteArray {
        return safeRun(TAG, context, defaultValue = ByteArray(0)) {
            val text = String(encryptedData, Charsets.UTF_8)
            val outputStream = java.io.ByteArrayOutputStream()

            val lines = text.split("\n")
            for (line in lines) {
                if (line.isBlank()) continue
                safeRun(TAG, context) {
                    val json = org.json.JSONObject(line)
                    if (json.getString("type") == "chunk") {
                        val chunkData = Base64.decode(json.getString("data"), Base64.DEFAULT)
                        val decryptedChunk = decryptChunk(chunkData, phoneNumber)
                        outputStream.write(decryptedChunk)
                    }
                }
            }
            outputStream.toByteArray()
        } ?: ByteArray(0)
    }

    private fun tryDirectDecryption(encryptedData: ByteArray, phoneNumber: String): ByteArray {
        return safeRun(TAG, context, defaultValue = ByteArray(0)) {
            val encryptedText = String(encryptedData, Charsets.UTF_8)
            val decoded = safeRun(TAG, context, defaultValue = encryptedData) {
                Base64.decode(encryptedText, Base64.DEFAULT)
            } ?: encryptedData
            decryptChunk(decoded, phoneNumber)
        } ?: ByteArray(0)
    }

    fun extractOriginalFileName(storedFileName: String): String {
        return safeRun(TAG, context, defaultValue = storedFileName) {
            val parts = storedFileName.split("_", limit = 3)
            if (parts.size >= 3) parts[2] else storedFileName
        } ?: storedFileName
    }
}
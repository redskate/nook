package solutions.semweb.nook.chat

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Copies of the photos we have sent, to see them again: Android lets us read the original only for a short time.
 *
 * Every copy is encrypted (AES-256-GCM) with its own random key. The key is only in the message, in the
 * encrypted database: without the message nobody can read the copy, not even NooK.
 * The copies are never written to disk in clear, and are not part of the backups of Android.
 */
object SentPhotos {

    private const val MAX_SIDE = 2560
    private const val MAX_TOTAL_BYTES = 200L * 1024 * 1024
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128

    /** @return the key to keep in the message, or null if there is no copy */
    fun save(context: Context, fileId: String, photo: Uri): String? {
        val source = ImageSource.of {
            try {
                context.contentResolver.openInputStream(photo)
            } catch (e: SecurityException) {        // the permission has expired in the meantime
                null
            } ?: throw IOException("Not readable")
        }
        val (width, height) = source.size() ?: return null
        val scale = minOf(1f, MAX_SIDE.toFloat() / maxOf(width, height))
        val wantedWidth = (width * scale).toInt().coerceAtLeast(1)
        val wantedHeight = (height * scale).toInt().coerceAtLeast(1)
        val picture = source.decode(wantedWidth, wantedHeight) ?: return null

        val jpeg = ByteArrayOutputStream().also {
            val copy = if (picture.width > wantedWidth) Bitmap.createScaledBitmap(picture, wantedWidth, wantedHeight, true) else picture
            copy.compress(Bitmap.CompressFormat.JPEG, 88, it)
        }.toByteArray()

        val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val file = fileOf(context, fileId) ?: return null
        file.parentFile?.mkdirs()
        file.writeBytes(encrypt(jpeg, key, fileId))
        forgetOldest(directory(context))
        return Base64.encodeToString(key, Base64.NO_WRAP)
    }

    /** The photo in clear, only in memory. Null if there is no copy, or if it has been changed. */
    fun load(context: Context, fileId: String, key: String): ByteArray? {
        val file = fileOf(context, fileId)?.takeIf { it.isFile } ?: return null
        return try {
            decrypt(file.readBytes(), Base64.decode(key, Base64.NO_WRAP), fileId)
        } catch (e: GeneralSecurityException) {
            null
        } catch (e: IllegalArgumentException) {
            null
        } catch (e: IOException) {
            null
        }
    }

    fun sizeOf(context: Context, fileId: String): Long? = fileOf(context, fileId)?.takeIf { it.isFile }?.length()

    fun delete(context: Context, fileId: String) {
        fileOf(context, fileId)?.delete()
    }

    fun encrypt(data: ByteArray, key: ByteArray, fileId: String): ByteArray {
        val iv = ByteArray(IV_BYTES).also { SecureRandom().nextBytes(it) }
        return iv + cipher(Cipher.ENCRYPT_MODE, key, iv, fileId).doFinal(data)
    }

    fun decrypt(data: ByteArray, key: ByteArray, fileId: String): ByteArray {
        if (data.size <= IV_BYTES) throw GeneralSecurityException("Too short")
        val iv = data.copyOfRange(0, IV_BYTES)
        return cipher(Cipher.DECRYPT_MODE, key, iv, fileId).doFinal(data, IV_BYTES, data.size - IV_BYTES)
    }

    private fun cipher(mode: Int, key: ByteArray, iv: ByteArray, fileId: String): Cipher =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, iv))
            updateAAD(fileId.toByteArray())
        }

    private fun directory(context: Context) = File(context.noBackupFilesDir, "sent_photos")

    /** The id becomes the name of a file: nothing else than letters and digits */
    private fun fileOf(context: Context, fileId: String): File? =
        if (SecureFiles.isValidId(fileId)) File(directory(context), fileId)
        else null

    /** Of the oldest photos only the small preview remains in the chat */
    fun forgetOldest(directory: File, maxBytes: Long = MAX_TOTAL_BYTES) {
        val files = directory.listFiles()?.sortedByDescending { it.lastModified() } ?: return
        var total = 0L
        for (file in files) {
            total += file.length()
            if (total > maxBytes) file.delete()
        }
    }
}

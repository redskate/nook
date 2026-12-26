package solutions.semweb.nook.crypto

import android.content.Context
import solutions.semweb.nook.LogUtils
import solutions.semweb.nook.PhoneUtils
import solutions.semweb.nook.SharedPreferencesManager
import solutions.semweb.nook.safeRun

object PasswordManager {

    private const val TAG = "PasswordManager"

    fun getStoredPassword(context: Context, phoneNumber: String): String {
        val prefs = SharedPreferencesManager.getInstance(context)
        val normalizedNumber = PhoneUtils.normalizePhoneNumber(phoneNumber)
        val passwordKey = "encryption_password_$normalizedNumber"

        val encryptedPassword = prefs.prefs.getString(passwordKey, null)

        if (encryptedPassword.isNullOrEmpty()) {
            LogUtils.e(context, TAG, "❌ Password not found in preferences for: $passwordKey")
            return ""
        }

        // Decrypt the password
        val decryptedPassword = safeRun(
            tag = TAG,
            context = context,
            defaultValue = ""
        ) {
            CryptoManager.decryptSimplePassword(context, encryptedPassword)
        }

        if (decryptedPassword.isNotEmpty() && decryptedPassword != encryptedPassword) {
            LogUtils.d(context, TAG, "✅ Password successfully decrypted")
            return decryptedPassword
        } else {
            LogUtils.e(context, TAG, "❌ Password decryption returned invalid result")
            return ""
        }
    }

}
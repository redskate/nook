package solutions.semweb.nook.crypto

import android.app.AlertDialog
import android.content.Intent
import androidx.appcompat.app.AppCompatActivity
import solutions.semweb.nook.MainActivity
import solutions.semweb.nook.R
import solutions.semweb.nook.SharedPreferencesManager
import solutions.semweb.nook.chat.ChatActivity
import solutions.semweb.nook.chat.ChatManager
import solutions.semweb.nook.crypto.qr.QrKey
import solutions.semweb.nook.crypto.qr.QrKeyActivity
import solutions.semweb.nook.safeRun

/**
 * A second phone without SIM. The QR code contains everything: the own number, the partner and the key.
 * It can come from the main phone of the same person, or from the phone of the partner.
 * The chat is made here if it does not exist yet.
 */
object SparePhone {

    private const val TAG = "SparePhone"

    /** Without SIM and without a number taken over: here the relay cannot work */
    fun needsNumber(activity: AppCompatActivity) =
        !OwnNumber.hasSim(activity) && CryptoManager.getOwnPhoneNumber(activity.applicationContext).isEmpty()

    fun scan(activity: AppCompatActivity) {
        safeRun(TAG, activity) {
            QrKeyActivity.start(activity, partner = "", show = false, encoding = "") { key ->
                if (key.isForSpare) takeOver(activity, key)
                else tell(activity, activity.getString(R.string.spare_partner_code))
            }
        }
    }

    fun takeOver(activity: AppCompatActivity, key: QrKey) {
        val partner = if (key.partnerName.isEmpty()) key.partner else "${key.partnerName} (${key.partner})"
        AlertDialog.Builder(activity)
            .setTitle(R.string.spare_title)
            .setMessage(activity.getString(R.string.spare_question, key.owner, partner))
            .setPositiveButton(R.string.spare_use) { _, _ ->
                safeRun(TAG, activity) {
                    val chats = ChatManager(activity)
                    if (chats.getConversation(key.partner) == null) {
                        chats.createNormalChat(key.partner, key.partnerName.ifEmpty { null })
                    }
                    val conversation = chats.getConversation(key.partner)
                    if (conversation == null) {
                        tell(activity, activity.getString(R.string.spare_failed))
                        return@safeRun
                    }
                    SharedPreferencesManager.getInstance(activity).trust(key.partner, key.partnerName)
                    OwnNumber.useAsSpare(activity, key.owner)
                    EncryptionDialogHelper.saveEncryptionEncodingConfiguration(
                        EncryptionMapper.ENCRYPTION_SISA, key.encoding, key.password, key.encodingPassword,
                        conversation, chats, activity
                    )
                    // Always a new screen: it loads the key, and meets the partner with the right number
                    activity.startActivity(Intent(activity, ChatActivity::class.java).putExtra("phone_number", key.partner))
                    if (activity is ChatActivity) activity.finish()
                    else (activity as? MainActivity)?.loadChatConversations()
                }
            }
            .setNegativeButton(R.string.close_panel, null)
            .show()
    }

    fun tell(activity: AppCompatActivity, message: String) {
        AlertDialog.Builder(activity)
            .setTitle(R.string.spare_title)
            .setMessage(message)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }
}

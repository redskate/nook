package solutions.semweb.nook.chat

import android.content.Context
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.PopupMenu
import kotlinx.coroutines.runBlocking
import solutions.semweb.nook.call.CallManager
import solutions.semweb.nook.ChatConversation
import solutions.semweb.nook.Constants
import solutions.semweb.nook.LogUtils
import solutions.semweb.nook.MainActivity
import solutions.semweb.nook.R
import solutions.semweb.nook.SharedPreferencesManager
import solutions.semweb.nook.crypto.CryptoManager
import solutions.semweb.nook.crypto.EncryptionDialogHelper
import solutions.semweb.nook.data.database.DatabaseActor

object ChatContextMenuHelper {

    fun show(
        activity: AppCompatActivity,
        conversation: ChatConversation,
        anchorView: View,
        prefs: SharedPreferencesManager,
        chatManager: ChatManager,
        onConversationModified: () -> Unit,
        onChatDeleted: () -> Unit
    ) {
        val popupMenu = PopupMenu(activity, anchorView)

        // Title
        val menuTitle = activity.getString(R.string.conversation_menu_title)
        val titleItem = popupMenu.menu.add(0, 0, 0, menuTitle)
        titleItem.isEnabled = false

        // Pure SMS Toggle
        val pureSmsText = if (prefs.pureSmsMode) {
            activity.getString(R.string.chat_pure_sms_on)
        } else {
            activity.getString(R.string.chat_pure_sms_off)
        }
        val pureSmsItem = popupMenu.menu.add(0, 8, 0, pureSmsText)
        pureSmsItem.setIcon(if (prefs.pureSmsMode) {
            android.R.drawable.checkbox_on_background
        } else {
            android.R.drawable.checkbox_off_background
        })

        // Separator
        val separatorItem = popupMenu.menu.add(0, 9, 1, "──────────")
        separatorItem.isEnabled = false

        // Menu items
        popupMenu.menu.add(0, 1, 2, activity.getString(R.string.reset_to_default))
        popupMenu.menu.add(0, 2, 3, activity.getString(R.string.delete_chat))
        popupMenu.menu.add(0, 4, 4, activity.getString(R.string.edit_chat_name))

        if (!conversation.isYChat) {
            popupMenu.menu.add(0, 5, 5, activity.getString(R.string.set_encryption))
        }

        popupMenu.menu.add(0, 6, 6, activity.getString(R.string.export_encrypted_chat))
        popupMenu.menu.add(0, 7, 7, activity.getString(R.string.import_encrypted_chat))

        popupMenu.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                8 -> {
                    // Toggle pure SMS mode
                    val wasPureSms = prefs.pureSmsMode
                    prefs.pureSmsMode = !prefs.pureSmsMode

                    val message = if (prefs.pureSmsMode) {
                        activity.getString(R.string.chat_pure_sms_mode_active)
                    } else {
                        activity.getString(R.string.chat_relay_mode_active)
                    }
                    MainActivity.showToast(message, false, activity)

                    // If turning OFF pure SMS, restart relay just like when entering chat
                    if (wasPureSms && !prefs.pureSmsMode) {
                        if (activity is ChatActivity) {
                            activity.restartRelayForCurrentChat()
                        }
                    }
                    // Turning it ON: the partner must not see us in the relay any more
                    // and a call ends: with "only SMS" there are none
                    if (!wasPureSms) CallManager.getInstance(activity).hangUp()
                    if (!wasPureSms && activity is ChatActivity) {
                        activity.leaveRelayRoom()
                    }

                    val intent = android.content.Intent("${Constants.mainpackage}.CHAT_UPDATED")
                    activity.sendBroadcast(intent)
                    onConversationModified()
                    true
                }
                1 -> {
                    MainActivity.resetConversationToDefault(activity, conversation) {
                        onConversationModified()
                    }
                    true
                }
                2 -> {
                    AlertDialog.Builder(activity)
                        .setTitle(activity.getString(R.string.delete_chat_question))
                        .setMessage(activity.getString(R.string.delete_chat_message, conversation.contactName ?: conversation.phoneNumber))
                        .setPositiveButton(activity.getString(R.string.yes)) { _, _ ->
                            DatabaseActor.getInstance(activity).deleteChatConversationWithCallback(
                                phoneNumber = conversation.phoneNumber,
                                conversation.contactName,
                                onSuccess = {
                                    MainActivity.showToast(activity.getString(R.string.chat_deleted), false, activity)
                                    onChatDeleted()
                                },
                                onError = { error ->
                                    LogUtils.e("ChatContextMenu", "❌ Error deleting chat: $error")
                                    MainActivity.showToast(activity.getString(R.string.errorwhilechatdeleting), true, activity)
                                }
                            )
                        }
                        .setNegativeButton(activity.getString(R.string.no), null)
                        .show()
                    true
                }
                4 -> {
                    // Edit name - shared, so it works from the chat list AND from inside a chat
                    showRenameChatDialog(activity, conversation, prefs, chatManager, onConversationModified)
                    true
                }
                5 -> {
                    EncryptionDialogHelper.showEncryptionCodingSchemesDialogForChat(
                        conversation = conversation,
                        view = anchorView,
                        prefs = prefs,
                        chatManager = chatManager,
                        activity = activity
                    )
                    true
                }
                6 -> {
                    ChatImportExportManager(activity).showExport(conversation)
                    true
                }
                7 -> {
                    ChatImportExportManager(activity).showImport(onDone = onConversationModified)
                    true
                }
                else -> false
            }
        }
        popupMenu.show()
    }

    // Edit chat name — shared so it works from the chat list AND from inside a chat.
    private fun showRenameChatDialog(
        activity: AppCompatActivity,
        conversation: ChatConversation,
        prefs: SharedPreferencesManager,
        chatManager: ChatManager,
        onConversationModified: () -> Unit
    ) {
        val dialogView = activity.layoutInflater.inflate(R.layout.dialog_associate_user, null)

        val textPhoneTitle = dialogView.findViewById<TextView>(R.id.text_phone_title)
        val noEditTextPhone = dialogView.findViewById<TextView>(R.id.no_edit_text_phone)
        val yUserNameInput = dialogView.findViewById<TextView>(R.id.y_user_name_input)

        textPhoneTitle.setText(R.string.number_id)
        noEditTextPhone.text = conversation.phoneNumber

        // Decrypt the stored name for display (fall back to empty on error)
        val stored = conversation.contactName ?: ""
        val current = try {
            if (isLikelyEncrypted(stored)) CryptoManager.decryptSimplePassword(activity, stored) else stored
        } catch (e: Exception) {
            LogUtils.e("ChatContextMenu", "❌ Error decrypting name for display", e)
            ""
        }
        yUserNameInput.text = current

        AlertDialog.Builder(activity)
            .setTitle(R.string.edit_chat_name)
            .setView(dialogView)
            .setPositiveButton(activity.getString(R.string.save)) { dialog, _ ->
                val newName = yUserNameInput.text.toString().trim()
                if (newName.isNotEmpty() && newName != conversation.contactName) {
                    renameChat(activity, conversation, newName, prefs, chatManager, onConversationModified)
                }
                dialog.dismiss()
            }
            .setNegativeButton(activity.getString(R.string.cancel)) { dialog, _ ->
                dialog.dismiss()
            }
            .show()

        val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.showSoftInput(yUserNameInput, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun renameChat(
        activity: AppCompatActivity,
        conversation: ChatConversation,
        newName: String,
        prefs: SharedPreferencesManager,
        chatManager: ChatManager,
        onConversationModified: () -> Unit
    ) {
        Thread {
            try {
                runBlocking {
                    DatabaseActor.getInstance(activity).updateChatName(conversation.phoneNumber, newName)
                }
                prefs.updateChatName(conversation.phoneNumber, newName)
                chatManager.updateChatName(conversation.phoneNumber, newName)
                activity.runOnUiThread {
                    onConversationModified()
                    LogUtils.e("ChatContextMenu", "✅ Chat renamed: ${conversation.phoneNumber} -> $newName")
                }
            } catch (e: Exception) {
                LogUtils.e("ChatContextMenu", "❌ Error renaming chat", e)
                activity.runOnUiThread {
                    MainActivity.showToast(activity.getString(R.string.error_renaming_chat), true, activity)
                }
            }
        }.start()
    }

    // Detect whether a stored name is likely encrypted (so we show a blank field instead of garbage)
    private fun isLikelyEncrypted(text: String): Boolean {
        if (text.isEmpty()) return false
        val hasNonPrintable = text.any { it.code < 32 || it.code > 126 }
        val isBase64Like = text.matches(Regex("^[A-Za-z0-9+/=]+$")) && text.length > 20
        val isVeryLong = text.length > 50
        return hasNonPrintable || isBase64Like || isVeryLong
    }
}
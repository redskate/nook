package solutions.semweb.nook.chat

import android.view.View
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.PopupMenu
import solutions.semweb.nook.ChatConversation
import solutions.semweb.nook.Constants
import solutions.semweb.nook.LogUtils
import solutions.semweb.nook.MainActivity
import solutions.semweb.nook.R
import solutions.semweb.nook.SharedPreferencesManager
import solutions.semweb.nook.call.CallManager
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
                    // Edit name - keep this in each activity since dialogs differ
                    if (activity is solutions.semweb.nook.MainActivity) {
                        activity.showModifySmsChatNameDialog(conversation)
                    }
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
                    val exportManager = ChatImportExportManager.create(activity)
                    exportManager.showExportPasswordDialog(conversation, chatManager, true)
                    true
                }
                7 -> {
                    val importManager = ChatImportExportManager.create(activity)
                    importManager.showImportPasswordDialog()
                    true
                }
                else -> false
            }
        }
        popupMenu.show()
    }
}
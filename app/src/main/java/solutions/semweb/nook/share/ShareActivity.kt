package solutions.semweb.nook.share

import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.text.format.Formatter
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.RadioButton
import android.widget.ScrollView
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import solutions.semweb.nook.AppLockManager
import solutions.semweb.nook.BaseActivity
import solutions.semweb.nook.ChatConversation
import solutions.semweb.nook.LogUtils
import solutions.semweb.nook.MainActivity
import solutions.semweb.nook.R
import solutions.semweb.nook.SharedPreferencesManager
import solutions.semweb.nook.chat.ChatActivity
import solutions.semweb.nook.chat.ChatManager
import solutions.semweb.nook.chat.ChatMessageView
import solutions.semweb.nook.crypto.EncryptionMapper
import solutions.semweb.nook.relaying.FilePrivacyLevel
import solutions.semweb.nook.relaying.FileTransferManager
import solutions.semweb.nook.relaying.SignalingManager
import solutions.semweb.nook.relaying.WaitingFiles
import java.io.IOException

/**
 * "Share" of another app, with NooK as the target: to whom, how protected, and with which words.
 *
 * The files are copied into the chat at once, encrypted: the other app lets us read them only as long as this
 * window is open. Then they leave like all the files, as soon as the partner is there (see WaitingFiles).
 * A text is only written into the text field: the user sends it.
 */
class ShareActivity : BaseActivity() {

    private companion object {
        const val TAG = "ShareActivity"
        const val SHOWN_NAMES = 4
    }

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private lateinit var items: SharedItems
    private var files: List<SharedFile> = emptyList()
    private var isPrepared = false
    private var isBusy = false

    private val info: TextView by lazy { findViewById(R.id.share_info) }
    private val list: RecyclerView by lazy { findViewById(R.id.share_chats) }
    private val button: Button by lazy { findViewById(R.id.share_button) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_share)
        findViewById<View>(R.id.share_close).setOnClickListener { if (!isBusy) finish() }
        list.layoutManager = LinearLayoutManager(this)
        items = SharedItems.of(this, intent)
    }

    override fun onResume() {
        super.onResume()
        if (isPrepared || isBusy) return
        // The names of the chats are nobody's business as long as NooK is locked
        if (isLocked()) {
            tell(R.string.share_locked, R.string.share_open_nook) {
                startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            return
        }
        prepare()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    /** The timer of the lock does not run while NooK is closed: so the time is looked at here too */
    private fun isLocked(): Boolean {
        val prefs = SharedPreferencesManager.getInstance(this)
        if (!prefs.appProtectionEnabled) return false
        return AppLockManager.getInstance(this).isAppCurrentlyLocked() ||
            System.currentTimeMillis() - prefs.lastActiveTime >= prefs.appProtectionTimeout * 1000L
    }

    private fun tell(text: Int, action: Int = R.string.close_panel, onClick: () -> Unit = { finish() }) {
        info.setText(text)
        list.visibility = View.GONE
        button.visibility = View.VISIBLE
        button.setText(action)
        button.setOnClickListener { onClick() }
    }

    private fun prepare() {
        isBusy = true
        button.visibility = View.GONE
        info.setText(R.string.share_reading)
        scope.launch {
            val (readable, chats) = withContext(Dispatchers.IO) {
                items.uris.mapIndexedNotNull { index, uri -> SharedItems.describe(applicationContext, uri, index + 1) } to
                    ChatManager.getInstance(applicationContext).getAllConversations().sortedByDescending { it.lastTimestamp }
            }
            isBusy = false
            isPrepared = true
            files = readable
            show(chats)
        }
    }

    private fun show(chats: List<ChatConversation>) {
        val prefs = SharedPreferencesManager.getInstance(this)
        val most = FileTransferManager.getInstance(this).getMaxFileSize()
        val tooBig = files.firstOrNull { it.size > most }
        when {
            files.isEmpty() && items.text == null -> return tell(R.string.share_nothing)
            chats.isEmpty() -> return tell(R.string.share_no_chats)
            files.isNotEmpty() && (prefs.pureSmsMode || !SignalingManager.getInstance(this).isConfigured) ->
                return tell(R.string.share_only_sms)
            tooBig != null -> {
                tell(R.string.share_nothing)
                info.text = tooBig.name + "\n\n" + getString(R.string.file_too_large, most / 1024 / 1024)
                return
            }
        }
        val missing = items.uris.size - files.size
        info.text = listOfNotNull(
            if (files.isEmpty()) items.text!!.take(200) else describeFiles(),
            if (missing > 0) getString(R.string.share_unreadable, missing) else null,
            getString(R.string.share_to_whom)
        ).joinToString("\n\n")
        list.visibility = View.VISIBLE
        list.adapter = Chats(chats) { chosen(it) }
    }

    private fun describeFiles(): String {
        val names = files.take(SHOWN_NAMES).map { file ->
            "📎 " + file.name + if (file.size > 0) " (${Formatter.formatShortFileSize(this, file.size)})" else ""
        }
        val more = files.size - names.size
        return (names + if (more > 0) listOf("+ $more") else emptyList()).joinToString("\n")
    }

    private fun chosen(chat: ChatConversation) {
        if (isBusy) return
        if (files.isEmpty()) openChat(chat, draft = items.text) else askHow(chat)
    }

    /** The same panel as for a file chosen inside NooK */
    private fun askHow(chat: ChatConversation) {
        val panel = layoutInflater.inflate(R.layout.dialog_file_transfer_options, null)
        panel.findViewById<TextView>(R.id.options_file_name).text = describeFiles()
        panel.findViewById<TextView>(R.id.options_recipient).text = nameOf(chat)
        val high = panel.findViewById<RadioButton>(R.id.radio_high)
        val middle = panel.findViewById<RadioButton>(R.id.radio_middle)
        (if (chat.encryptionScheme == EncryptionMapper.ENCRYPTION_SISA) high else middle).isChecked = true
        val comment = panel.findViewById<EditText>(R.id.options_comment)
        items.text?.let { comment.setText(it) }

        AlertDialog.Builder(this)
            .setTitle(R.string.send_file_privacy_level)
            .setView(ScrollView(this).apply { addView(panel) })     // big fonts
            .setPositiveButton(R.string.share_send) { _, _ ->
                send(chat, if (middle.isChecked) FilePrivacyLevel.MIDDLE else FilePrivacyLevel.HIGH,
                    comment.text.toString().trim().takeIf { it.isNotEmpty() })
            }
            .setNegativeButton(R.string.close_panel, null)
            .show()
    }

    private fun send(chat: ChatConversation, level: FilePrivacyLevel, comment: String?) {
        isBusy = true
        list.visibility = View.GONE
        info.setText(R.string.share_copying)
        setFinishOnTouchOutside(false)
        scope.launch {
            val sent = withContext(Dispatchers.IO) {
                var count = 0
                files.forEachIndexed { index, file ->
                    // The words belong to all the files: once is enough
                    if (keep(file, chat, level, comment.takeIf { index == 0 })) count++
                }
                count
            }
            isBusy = false
            if (sent == files.size) return@launch openChat(chat, hasFiles = true)
            tell(R.string.share_nothing, R.string.close_panel) { if (sent > 0) openChat(chat, hasFiles = true) else finish() }
            info.text = getString(R.string.share_failed, files.size - sent, files.size)
        }
    }

    private suspend fun keep(file: SharedFile, chat: ChatConversation, level: FilePrivacyLevel, comment: String?): Boolean = try {
        val transfers = FileTransferManager.getInstance(applicationContext)
        transfers.setChatManager(ChatManager.getInstance(applicationContext))
        val id = transfers.keepForLater(file.uri, chat, level, comment, ChatMessageView.isVoiceName(file.name), file.name)
        WaitingFiles.getInstance(applicationContext).add(chat.id, id)
        true
    } catch (e: IOException) {
        LogUtils.w(applicationContext, TAG, "Not kept: ${e.message}")
        false
    } catch (e: SecurityException) {
        LogUtils.w(applicationContext, TAG, "Not readable any more: ${e.message}")
        false
    }

    private fun openChat(chat: ChatConversation, draft: String? = null, hasFiles: Boolean = false) {
        startActivity(Intent(this, ChatActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .putExtra("phone_number", chat.phoneNumber)
            .putExtra(ChatActivity.EXTRA_DRAFT, draft)
            .putExtra(ChatActivity.EXTRA_SHARED, hasFiles))
        finish()
    }

    /** While the files are copied the other app must not take them away */
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        @Suppress("DEPRECATION")
        if (!isBusy) super.onBackPressed()
    }

    private fun nameOf(chat: ChatConversation) = chat.contactName?.takeIf { it.isNotBlank() } ?: chat.phoneNumber

    private inner class Chats(
        private val chats: List<ChatConversation>, private val onClick: (ChatConversation) -> Unit
    ) : RecyclerView.Adapter<Row>() {
        override fun getItemCount(): Int = chats.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Row =
            Row(LayoutInflater.from(parent.context).inflate(R.layout.item_share_chat, parent, false))

        override fun onBindViewHolder(holder: Row, position: Int) {
            val chat = chats[position]
            val isProtected = chat.encryptionScheme == EncryptionMapper.ENCRYPTION_SISA
            (holder.itemView as TextView).text = (if (isProtected) "🔒 " else "🔓 ") + nameOf(chat)
            holder.itemView.setOnClickListener { onClick(chat) }
        }
    }

    private class Row(view: View) : RecyclerView.ViewHolder(view)
}

package solutions.semweb.nook.chat

import android.app.AlertDialog
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import solutions.semweb.nook.BuildConfig
import solutions.semweb.nook.ChatConversation
import solutions.semweb.nook.ChatMessage
import solutions.semweb.nook.LogUtils
import solutions.semweb.nook.MainActivity.Companion.showToast
import solutions.semweb.nook.R
import solutions.semweb.nook.SharedPreferencesManager
import solutions.semweb.nook.crypto.EncryptionMapper
import solutions.semweb.nook.crypto.OwnNumber
import solutions.semweb.nook.data.database.DatabaseActor
import solutions.semweb.nook.relaying.FilePrivacyLevel
import solutions.semweb.nook.relaying.FileTransferManager
import solutions.semweb.nook.relaying.SignalingManager
import solutions.semweb.nook.relaying.WaitingFiles
import solutions.semweb.nook.sms.DeletedSmsTombstones
import java.io.IOException

/**
 * Choosing several messages of a chat, to repeat or to delete them.
 *
 * As long as messages are being chosen a bar takes the place of the toolbar, a touch on a row chooses it,
 * and the list is not loaded again: nothing may move under the finger.
 */
class MessageSelection(
    private val activity: AppCompatActivity,
    private val list: RecyclerView,
    private val adapter: ChatMessagesAdapter,
    private val chatManager: ChatManager,
    private val chat: () -> ChatConversation?,
    private val reload: () -> Unit,
    private val filesAreWaiting: (ChatConversation) -> Unit
) {
    private companion object {
        const val TAG = "MessageSelection"

        /** Between two texts: they must arrive in the same order */
        const val PAUSE_MS = 800L

        /** The work goes on also if the chat is closed */
        val work = CoroutineScope(Dispatchers.IO + SupervisorJob())
    }

    private val app = activity.applicationContext
    private val prefs = SharedPreferencesManager.getInstance(app)
    private val relay = SignalingManager.getInstance(app)

    private val toolbar: View = activity.findViewById(R.id.chat_toolbar)
    private val bar: View = activity.findViewById(R.id.selection_bar)
    private val count: TextView = bar.findViewById(R.id.selection_count)
    private val all: Button = bar.findViewById(R.id.selection_all)
    private val repeat: Button = bar.findViewById(R.id.selection_repeat)
    private val delete: Button = bar.findViewById(R.id.selection_delete)

    private var mustReload = false

    private val backButton = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = end()
    }

    init {
        activity.onBackPressedDispatcher.addCallback(activity, backButton)
        adapter.onSelectionChanged = { showCount() }
        bar.findViewById<View>(R.id.selection_close).setOnClickListener { end() }
        all.setOnClickListener { adapter.selectAll(!adapter.isAllSelected) }
        repeat.setOnClickListener { askToRepeat() }
        delete.setOnClickListener { askToDelete() }

        // The whole row can be touched, and its links, photos and buttons do nothing
        val touch = GestureDetector(activity, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapUp(event: MotionEvent): Boolean {
                val row = list.findChildViewUnder(event.x, event.y) ?: return false
                val message = adapter.messageAt(list.getChildAdapterPosition(row)) ?: return false
                adapter.toggle(message.id)
                return true
            }
        })
        list.addOnItemTouchListener(object : RecyclerView.SimpleOnItemTouchListener() {
            override fun onInterceptTouchEvent(view: RecyclerView, event: MotionEvent): Boolean =
                adapter.isSelecting && touch.onTouchEvent(event)
        })
    }

    fun start(first: ChatMessage) {
        adapter.startSelection(first.id)
        toolbar.visibility = View.GONE
        bar.visibility = View.VISIBLE
        backButton.isEnabled = true
    }

    /** @return true if the list must not be loaded now: it happens at the end */
    fun postponesLoading(): Boolean {
        if (adapter.isSelecting) mustReload = true
        return adapter.isSelecting
    }

    private fun end() {
        adapter.endSelection()
        bar.visibility = View.GONE
        toolbar.visibility = View.VISIBLE
        backButton.isEnabled = false
        if (mustReload) {
            mustReload = false
            reload()
        }
    }

    private fun showCount() {
        val number = adapter.selectedMessages.size
        count.text = if (number == 0) activity.getString(R.string.selection_touch)
            else activity.getString(R.string.selection_count, number)
        all.setText(if (adapter.isAllSelected) R.string.selection_none else R.string.selection_all)
        for (button in listOf(repeat, delete)) {
            button.isEnabled = number > 0
            button.alpha = if (number > 0) 1f else 0.5f
        }
    }

    // ========== DELETE ==========

    private fun askToDelete() {
        val chosen = adapter.selectedMessages
        if (chosen.isEmpty()) return
        val files = chosen.count { ChatMessageView(it).isFile }
        val text = listOfNotNull(
            activity.getString(R.string.selection_delete_text),
            if (files > 0) activity.getString(R.string.selection_delete_files, files) else null
        )
        AlertDialog.Builder(activity)
            .setTitle(activity.getString(R.string.selection_delete_question, chosen.size))
            .setMessage(text.joinToString("\n\n"))
            .setPositiveButton(R.string.selection_delete) { _, _ -> deleteAll(chosen) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun deleteAll(chosen: List<ChatMessage>) {
        adapter.stopAudio()
        // Remember the deletions so the SMS catch-up won't re-import them later
        chat()?.phoneNumber?.let { phone ->
            chosen.forEach { if (!it.isOutgoing) DeletedSmsTombstones.add(app, phone, it.timestamp) }
        }
        end()
        work.launch {
            val database = DatabaseActor.getInstance(app)
            val failed = chosen.count { !database.deleteMessageById(it.id) }
            withContext(Dispatchers.Main) {
                if (failed > 0) showToast(app.getString(R.string.selection_delete_failed, failed), true)
                reloadIfOpen()
            }
        }
    }

    // ========== REPEAT ==========

    /** The chosen messages that can leave again, in the order in which they were born */
    private fun repeatable(chosen: List<ChatMessage>): List<ChatMessageView> =
        chosen.map { ChatMessageView(it) }.filter { message ->
            if (message.isFile) !prefs.pureSmsMode && relay.isConfigured && !message.isWaiting &&
                ReceivedFiles.find(app, message) != null
            else textOf(message) != null
        }

    private fun textOf(message: ChatMessageView): String? {
        if (message.isFile || message.isLine || message.unreadable != null || message.transferStatus != null) return null
        val text = message.message.text
        // A file received by an old version: the text is only its link
        if (ReceivedFiles.linkIn(text) != null) return null
        return withoutIndicator(text).trim().takeIf { it.isNotEmpty() && !ChatActivity.isWebRtcSignal(it) }
    }

    private fun askToRepeat() {
        val chosen = adapter.selectedMessages
        if (chosen.isEmpty()) return
        activity.lifecycleScope.launch {
            // Whether the files are still here is written on the disk
            val messages = withContext(Dispatchers.IO) { repeatable(chosen) }
            val partner = chat() ?: return@launch
            if (activity.isFinishing || !adapter.isSelecting) return@launch
            showRepeatQuestion(partner, messages, skipped = chosen.size - messages.size,
                hasFiles = chosen.any { ChatMessageView(it).isFile })
        }
    }

    private fun showRepeatQuestion(
        partner: ChatConversation, messages: List<ChatMessageView>, skipped: Int, hasFiles: Boolean
    ) {
        val name = partner.contactName ?: partner.phoneNumber
        val isHere = relay.isPeerInRoom(partner.phoneNumber)
        val texts = messages.count { !it.isFile }
        val received = messages.count { !it.isOutgoing }
        val isPlain = partner.encryptionScheme == EncryptionMapper.ENCRYPTION_SCHEME_TEXT &&
            partner.encoding == EncryptionMapper.ENCRYPTION_SCHEME_TEXT
        val skippedText = listOfNotNull(
            if (skipped > 0) activity.getString(R.string.selection_repeat_skipped, skipped) else null,
            if (hasFiles && prefs.pureSmsMode) activity.getString(R.string.selection_repeat_only_sms) else null
        )

        if (messages.isEmpty()) {
            AlertDialog.Builder(activity)
                .setTitle(R.string.selection_repeat_nothing)
                .setMessage(skippedText.joinToString("\n\n"))
                .setPositiveButton(R.string.ok, null)
                .show()
            return
        }
        // Without SIM there is no SMS: the choice stays as it is
        if (texts > 0 && !canSendText(partner)) {
            showToast(noSmsReason(partner), true)
            return
        }

        val text = listOfNotNull(
            activity.getString(R.string.selection_repeat_text, name),
            if (texts > 0 && !isHere) activity.getString(R.string.selection_repeat_sms, name) else null,
            if (texts < messages.size && !isHere) activity.getString(R.string.selection_repeat_files, name) else null,
            if (received > 0) activity.getString(R.string.selection_repeat_received, received, name) else null,
            if (isPlain) activity.getString(R.string.selection_repeat_plain) else null
        ) + skippedText
        AlertDialog.Builder(activity)
            .setTitle(activity.getString(R.string.selection_repeat_question, messages.size))
            .setMessage(text.joinToString("\n\n"))
            .setPositiveButton(R.string.selection_repeat) { _, _ -> repeatAll(partner, messages) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun canSendText(partner: ChatConversation): Boolean =
        relay.isPeerInRoom(partner.phoneNumber) || BuildConfig.DEBUG && prefs.isSmsLoopbackMode() || OwnNumber.hasSim(app)

    private fun noSmsReason(partner: ChatConversation): String =
        if (relay.isOnOtherPhone(partner.phoneNumber)) app.getString(R.string.logistics_other_phone)
        else app.getString(R.string.no_sim_no_sms, partner.contactName ?: partner.phoneNumber)

    private fun repeatAll(partner: ChatConversation, messages: List<ChatMessageView>) {
        end()
        work.launch {
            var failed = 0
            var files = 0
            for (message in messages) {
                val text = textOf(message)
                when {
                    message.isFile -> if (repeatFile(partner, message)) files++ else failed++
                    // The partner may have gone away in the meantime
                    text == null || !canSendText(partner) -> failed++
                    else -> {
                        chatManager.sendMessage(app, partner, text, chatManager.generateMessageId())
                        delay(PAUSE_MS)
                    }
                }
            }
            withContext(Dispatchers.Main) {
                if (failed > 0) showToast(app.getString(R.string.selection_repeat_failed, failed), true)
                reloadIfOpen()
                if (files > 0) filesAreWaiting(partner)
            }
        }
    }

    /** A new message with its own copy of the file: it leaves as soon as the partner is there, now or later */
    private suspend fun repeatFile(partner: ChatConversation, message: ChatMessageView): Boolean {
        val file = ReceivedFiles.find(app, message) ?: return false
        val name = if (message.photoKey != null) ReceivedFiles.sentPhotoName(message) else message.fileName
        // The best that this chat can do: never less than before
        val level = if (partner.encryptionScheme == EncryptionMapper.ENCRYPTION_SISA) FilePrivacyLevel.HIGH
            else FilePrivacyLevel.MIDDLE
        val transfers = FileTransferManager.getInstance(app)
        transfers.setChatManager(chatManager)
        return try {
            val id = transfers.keepCopyForLater(file, name, partner, level, message)
            WaitingFiles.getInstance(app).add(partner.id, id)
            true
        } catch (e: IOException) {
            LogUtils.w(app, TAG, "File not repeated: ${e.message}")
            false
        }
    }

    private fun reloadIfOpen() {
        if (!activity.isFinishing && !activity.isDestroyed) reload()
    }
}

package solutions.semweb.nook.chat

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.text.SpannableString
import android.text.Spanned
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
import android.text.style.UnderlineSpan
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.graphics.toColorInt
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListUpdateCallback
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import solutions.semweb.nook.MainActivity.Companion.showToast
import solutions.semweb.nook.ChatConversation
import solutions.semweb.nook.ChatMessage
import solutions.semweb.nook.Constants
import solutions.semweb.nook.R
import solutions.semweb.nook.relaying.IncomingProgress
import solutions.semweb.nook.SharedPreferencesManager
import solutions.semweb.nook.relaying.FileTransferManager
import solutions.semweb.nook.relaying.SeenReceipts
import solutions.semweb.nook.safeRun
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.regex.Pattern

/**
 * The list of messages of a chat.
 *
 * - MessageBubble       the views of a message, and how they go back to the initial state
 * - ChatMessageView     what the metadata of a message say
 * - ImagePreviews       photos
 * - ReceivedFileOpener  opening of files
 */
class ChatMessagesAdapter(
    private var messages: List<ChatMessage>,
    private val context: Context,
    private val onMessageLongClick: (ChatMessage) -> Unit,
    private val onLoadMoreClick: () -> Unit
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    companion object {
        private const val TYPE_MESSAGE = 0
        private const val TYPE_CONTINUATION = 1
        private const val TAG = "ChatMessagesAdapter"
        private const val PAYLOAD_WAITING = "waiting"
        private const val PAYLOAD_SENT = "sent"         // the whole bubble
        private const val PAYLOAD_RECEIPT = "receipt_update"
        private const val PAYLOAD_PROGRESS = "progress_update"
        private const val PAYLOAD_TRANSFER = "transfer_update"
        private const val PAYLOAD_AUDIO = "audio_update"
        private const val PAYLOAD_SELECTION = "selection"
        private const val SELECTED_COLOR = 0x554CAF50
        private const val RELAY_SIGN = "\uD83D\uDCE1 "
        private const val MODIFIED_SIGN = "\u270F\uFE0F "   // ✏️ : a message (or its comment) was edited
        private const val EMOTICON_FONT_SIZE = 80f

        // Metadata flag: message received in a SiSa chat but not verified by SiSa
        const val UNPROTECTED_KEY = "unprotected"

        // Metadata flag: the text could not be decoded or decrypted
        const val UNREADABLE_KEY = "unreadable"
    }

    private val adapterScope = CoroutineScope(Dispatchers.Main)
    private val previews = ImagePreviews(context, adapterScope)
    private val audio = AudioPlayer(context).apply {
        onChange = { id -> showAudioState(id) }
        onError = { showToast(context.getString(R.string.audio_not_playable), true) }
    }
    private val files = ReceivedFileOpener(context, adapterScope, audio) { currentConversation }
    private val prefs = SharedPreferencesManager.getInstance(context)

    private var currentConversation: ChatConversation? = null
    private var showContinuation = false
    private var isLoadingMore = false
    private var hasLoadedAll = false
    private var remainingMessages = 0
    private var regularFontSize = 14f
    private var isDefaultEncryptionMode = false
    private var adapterMsgSeq = 1

    var onReceiptStatusUpdated: ((Int) -> Unit)? = null  // Callback with adapter position
    var onContinuationStateChanged: ((show: Boolean, loading: Boolean) -> Unit)? = null

    class MessageViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val bubbles = HashMap<BubbleStyle, MessageBubble>()

        /** The bubble in its initial state, and all the others hidden */
        fun show(style: BubbleStyle): MessageBubble {
            hideAll()
            return bubble(style).apply { reset() }
        }

        val callLine: TextView = itemView.findViewById(R.id.call_log_line)

        fun hideAll() {
            BubbleStyle.values().forEach { itemView.findViewById<View>(it.layout).visibility = View.GONE }
            callLine.visibility = View.GONE
        }

        fun bubble(style: BubbleStyle): MessageBubble = bubbles.getOrPut(style) { MessageBubble(itemView, style) }
    }

    class ContinuationViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        val progressIndicator: com.google.android.material.progressindicator.CircularProgressIndicator =
            itemView.findViewById(R.id.continuation_progress)
        val textView: TextView = itemView.findViewById(R.id.continuation_text)
    }

    // ========== POSITIONS ==========

    /** The row "load more" is at the top if the new messages are at the bottom, and vice versa */
    private val isContinuationFirst: Boolean get() = prefs.msgSeq == 1

    private val firstMessagePosition: Int get() = if (showContinuation && isContinuationFirst) 1 else 0

    private fun isContinuation(position: Int): Boolean =
        showContinuation && position == (if (isContinuationFirst) 0 else messages.size)

    override fun getItemCount(): Int = messages.size + (if (showContinuation) 1 else 0)

    /** How many loaded messages are more recent than this one (used to hide retract/edit beyond the scan window). */
    fun countNewer(message: ChatMessage): Int = messages.count { it.timestamp > message.timestamp }

    override fun getItemViewType(position: Int): Int =
        if (isContinuation(position)) TYPE_CONTINUATION else TYPE_MESSAGE

    // ========== LIST ==========

    fun setConversation(conversation: ChatConversation) {
        this.currentConversation = conversation
    }

    fun updateMessages(newMessages: List<ChatMessage>) {
        messages = sorted(newMessages, prefs.msgSeq)
        countLoaded(newMessages.size)
        notifyDataSetChanged()
        if (isSelecting) {
            selected.retainAll(newMessages.map { it.id }.toSet())
            onSelectionChanged()
        }
    }

    fun addMessages(newMessages: List<ChatMessage>) = addMoreMessages(newMessages, prefs.msgSeq)

    fun addMoreMessages(newMessages: List<ChatMessage>, msgSeq: Int) {
        safeRun(TAG, context) {
            if (newMessages.isEmpty()) return@safeRun
            val before = messages
            val after = sorted(before + newMessages, msgSeq)
            messages = after
            countLoaded(newMessages.size)
            notifyInserted(before, after)
        }
    }

    private fun sorted(list: List<ChatMessage>, msgSeq: Int): List<ChatMessage> =
        if (msgSeq == 1) list.sortedBy { it.timestamp } else list.sortedByDescending { it.timestamp }

    private fun countLoaded(count: Int) {
        if (remainingMessages > 0) remainingMessages = maxOf(0, remainingMessages - count)
    }

    /** Tells the list exactly where the new rows are, or it would show rows in the wrong place */
    private fun notifyInserted(before: List<ChatMessage>, after: List<ChatMessage>) {
        val offset = firstMessagePosition
        DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize() = before.size
            override fun getNewListSize() = after.size
            override fun areItemsTheSame(old: Int, new: Int) = before[old].id == after[new].id
            override fun areContentsTheSame(old: Int, new: Int) = before[old] == after[new]
        }).dispatchUpdatesTo(object : ListUpdateCallback {
            override fun onInserted(position: Int, count: Int) = notifyItemRangeInserted(position + offset, count)
            override fun onRemoved(position: Int, count: Int) = notifyItemRangeRemoved(position + offset, count)
            override fun onMoved(from: Int, to: Int) = notifyItemMoved(from + offset, to + offset)
            override fun onChanged(position: Int, count: Int, payload: Any?) =
                notifyItemRangeChanged(position + offset, count, payload)
        })
    }

    private fun replaceMessage(messageId: Long, payload: String, change: (ChatMessage) -> ChatMessage): Int? {
        val index = messages.indexOfFirst { it.id == messageId }
        if (index < 0) return null
        messages = messages.toMutableList().also { it[index] = change(it[index]) }
        val position = index + firstMessagePosition
        notifyItemChanged(position, payload)
        return position
    }

    /** Update the progress percentage in the message text */
    fun updateMessageProgress(messageId: Long, progress: Int) {
        safeRun(TAG, context) {
            replaceMessage(messageId, PAYLOAD_PROGRESS) { message ->
                message.copy(
                    text = withoutProgress(message.text) + " [$progress%]",
                    metadata = message.metadata.orEmpty() + ("progress" to progress.toString())
                )
            }
        }
    }

    /** Update receipt status for a specific message and refresh only that item */
    fun updateMessageReceiptStatus(messageId: Long, metadata: Map<String, String>?) {
        safeRun(TAG, context) {
            val position = replaceMessage(messageId, PAYLOAD_RECEIPT) { message ->
                message.copy(metadata = message.metadata.orEmpty() + metadata.orEmpty())
            }
            // The activity scrolls if needed
            if (position != null) onReceiptStatusUpdated?.invoke(position)
        }
    }

    /** The partner has seen it */
    fun showSeen(messageId: Long) {
        replaceMessage(messageId, PAYLOAD_RECEIPT) { message ->
            val md = message.metadata.orEmpty() + (SeenReceipts.KEY_SEEN to "true")
            val full = if (md.containsKey(SeenReceipts.KEY_SEEN_TIME)) md
                else md + (SeenReceipts.KEY_SEEN_TIME to System.currentTimeMillis().toString())
            message.copy(metadata = full)
        }
    }

    /** A file that was waiting has left */
    fun showSent(messageId: Long) {
        replaceMessage(messageId, PAYLOAD_SENT) { message ->
            message.copy(metadata = message.metadata.orEmpty() + (ChatMessageView.KEY_WAITING to "false"))
        }
    }

    fun messageAt(position: Int): ChatMessage? = messages.getOrNull(position - firstMessagePosition)

    // ========== SELECTION (see MessageSelection) ==========

    private val selected = HashSet<Long>()

    var isSelecting = false
        private set

    var onSelectionChanged: () -> Unit = {}

    /** From the oldest to the newest */
    val selectedMessages: List<ChatMessage>
        get() = messages.filter { it.id in selected }.sortedWith(compareBy({ it.timestamp }, { it.id }))

    val isAllSelected: Boolean get() = messages.isNotEmpty() && messages.all { it.id in selected }

    fun startSelection(messageId: Long) {
        isSelecting = true
        selected.clear()
        selected.add(messageId)
        showSelection()
    }

    fun endSelection() {
        isSelecting = false
        selected.clear()
        showSelection()
    }

    fun toggle(messageId: Long) {
        if (!selected.remove(messageId)) selected.add(messageId)
        val index = messages.indexOfFirst { it.id == messageId }
        if (index >= 0) notifyItemChanged(index + firstMessagePosition, PAYLOAD_SELECTION)
        onSelectionChanged()
    }

    /** All the messages that are in the list now, or none */
    fun selectAll(all: Boolean) {
        selected.clear()
        if (all) messages.mapTo(selected) { it.id }
        showSelection()
    }

    private fun showSelection() {
        notifyItemRangeChanged(firstMessagePosition, messages.size, PAYLOAD_SELECTION)
        onSelectionChanged()
    }

    /** The row is reused: also the normal state must be written */
    private fun bindSelection(row: View, message: ChatMessage?) {
        if (!isSelecting || message == null) {
            row.background = null
            row.foreground = null
            return
        }
        val isSelected = message.id in selected
        row.setBackgroundColor(if (isSelected) SELECTED_COLOR else android.graphics.Color.TRANSPARENT)
        val mark = ContextCompat.getDrawable(context, if (isSelected) R.drawable.selection_on else R.drawable.selection_off)
        // On the side that the bubble leaves free
        row.foreground = android.graphics.drawable.LayerDrawable(arrayOf(mark)).apply {
            val side = if (message.isOutgoing) android.view.Gravity.START else android.view.Gravity.END
            setLayerGravity(0, side or android.view.Gravity.CENTER_VERTICAL)
            val margin = (12 * context.resources.displayMetrics.density).toInt()
            setLayerInsetRelative(0, margin, 0, margin, 0)
        }
    }

    // ========== SETTINGS ==========

    fun setLoadingState(loading: Boolean) {
        isLoadingMore = loading
        if (showContinuation) notifyItemChanged(if (isContinuationFirst) 0 else messages.size)
    }

    fun setDefaultEncryptionMode(enabled: Boolean) {
        if (isDefaultEncryptionMode != enabled) {
            isDefaultEncryptionMode = enabled
            notifyDataSetChanged()
        }
    }

    fun setMsgSeq(msgSeq: Int) {
        if (adapterMsgSeq != msgSeq) {
            adapterMsgSeq = msgSeq
            notifyDataSetChanged()
        }
    }

    fun setShowContinuation(
        show: Boolean,
        loading: Boolean = false,
        allLoaded: Boolean = false,
        remainingCount: Int = 0
    ) {
        val changed = showContinuation != show ||
                isLoadingMore != loading ||
                hasLoadedAll != allLoaded ||
                remainingMessages != remainingCount

        if (!changed) return

        showContinuation = show
        isLoadingMore = loading
        hasLoadedAll = allLoaded
        remainingMessages = remainingCount

        onContinuationStateChanged?.invoke(show, loading)
        notifyDataSetChanged()
    }

    fun setFontSize(newSize: Float) {
        regularFontSize = newSize
        notifyDataSetChanged()
    }

    // ========== ROWS ==========

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == TYPE_CONTINUATION) {
            ContinuationViewHolder(inflater.inflate(R.layout.item_continuation, parent, false))
        } else {
            MessageViewHolder(inflater.inflate(R.layout.item_chat_message, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int, payloads: MutableList<Any>) {
        // Only the receipt has changed: the rest of the row is not touched
        if (holder is MessageViewHolder && payloads.isNotEmpty() && payloads.all { it == PAYLOAD_RECEIPT }) {
            safeRun(TAG, context) {
                val message = messages.getOrNull(position - firstMessagePosition)?.let { ChatMessageView(it) }
                if (message != null) bindFooter(holder.bubble(BubbleStyle.of(message)), message)
            }
        } else if (holder is MessageViewHolder && payloads.isNotEmpty() && payloads.all { it == PAYLOAD_TRANSFER }) {
            safeRun(TAG, context) {
                val message = messages.getOrNull(position - firstMessagePosition)?.let { ChatMessageView(it) }
                if (message != null) bindProgress(holder.bubble(BubbleStyle.of(message)), message)
            }
        } else if (holder is MessageViewHolder && payloads.isNotEmpty() && payloads.all { it == PAYLOAD_WAITING }) {
            safeRun(TAG, context) {
                val message = messages.getOrNull(position - firstMessagePosition)?.let { ChatMessageView(it) }
                if (message != null) bindHeader(holder.bubble(BubbleStyle.of(message)), message)
            }
        } else if (holder is MessageViewHolder && payloads.isNotEmpty() && payloads.all { it == PAYLOAD_AUDIO }) {
            safeRun(TAG, context) {
                val message = messages.getOrNull(position - firstMessagePosition)?.let { ChatMessageView(it) }
                if (message != null) bindAudioState(holder.bubble(BubbleStyle.of(message)), message)
            }
        } else if (holder is MessageViewHolder && payloads.isNotEmpty() && payloads.all { it == PAYLOAD_SELECTION }) {
            bindSelection(holder.itemView, messages.getOrNull(position - firstMessagePosition))
        } else {
            onBindViewHolder(holder, position)
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (holder) {
            is ContinuationViewHolder -> bindContinuationViewHolder(holder, position)
            is MessageViewHolder -> bindMessage(holder, position)
        }
    }

    private fun bindContinuationViewHolder(holder: ContinuationViewHolder, position: Int) {
        safeRun(TAG, context) {
            if (!isContinuation(position)) {
                holder.progressIndicator.visibility = View.GONE
                holder.textView.text = ""
                holder.itemView.isClickable = false
                return@safeRun
            }

            if (isLoadingMore) {
                holder.progressIndicator.visibility = View.VISIBLE
                holder.itemView.isClickable = false
                holder.textView.text = context.getString(R.string.loading_messages)
            } else {
                holder.progressIndicator.visibility = View.GONE

                if (hasLoadedAll) {
                    holder.textView.text = context.getString(R.string.no_more_messages)
                    holder.itemView.isClickable = false
                } else {
                    val remainingText = if (remainingMessages > 0) {
                        val nextLoad = minOf(Constants.MESSAGES_LIMIT, remainingMessages)
                        val remainingFormatted = when {
                            remainingMessages > 1000 -> "${remainingMessages / 1000}k+"
                            remainingMessages > 100 -> "~${remainingMessages}"
                            else -> "$remainingMessages"
                        }

                        if (nextLoad == remainingMessages) {
                            if (nextLoad == 1)
                                context.getString(R.string.load_last_message)
                            else
                                context.getString(R.string.load_last_with_count, nextLoad)
                        } else {
                            context.getString(R.string.load_more_with_count, nextLoad, remainingMessages)
                        }
                    } else {
                        context.getString(R.string.load_more_messages)
                    }

                    holder.textView.text = remainingText
                    holder.itemView.isClickable = true
                }
            }

            holder.itemView.setOnClickListener {
                if (!isLoadingMore && !hasLoadedAll) {
                    onLoadMoreClick()
                    isLoadingMore = true
                    holder.progressIndicator.visibility = View.VISIBLE
                    holder.textView.text = context.getString(R.string.loading_messages)
                    holder.itemView.isClickable = false
                }
            }
        }
    }


    private fun bindMessage(holder: MessageViewHolder, position: Int) {
        safeRun(TAG, context) {
            val stored = messages.getOrNull(position - firstMessagePosition)
            bindSelection(holder.itemView, stored)
            if (stored == null) {
                holder.hideAll()
                return@safeRun
            }
            val message = ChatMessageView(stored)
            if (message.isLine) {
                holder.hideAll()
                bindCall(holder.callLine, message)
                return@safeRun
            }
            val bubble = holder.show(BubbleStyle.of(message))

            bindHeader(bubble, message)
            when {
                message.isAudio -> bindAudio(bubble, message)
                (message.isImage || message.isVideo) && bindImage(bubble, message) -> Unit
                else -> bindText(bubble, message, textOf(message))
            }
            bindProgress(bubble, message)
            bindFooter(bubble, message)
        }
    }

    private fun bindCall(view: TextView, message: ChatMessageView) {
        view.text = "${message.sign} ${message.message.text} · ${formatTimestamp(message.message.timestamp)}"
        view.textSize = regularFontSize
        view.visibility = View.VISIBLE
        view.setOnLongClickListener { onMessageLongClick(message.message); true }
    }

    /** Times and encryption */
    private fun bindHeader(bubble: MessageBubble, message: ChatMessageView) {
        val received = formatTimestamp(message.message.timestamp)
        if (message.isOutgoing) {
            val waiting = if (message.isWaiting) waitingText(message.message.id) else null
            if (waiting != null) shownWaiting[message.message.id] = waiting
            bubble.sentTime.setTextOrHide(if (waiting != null) "$waiting · $received" else received)
        } else {
            val sent = message.message.trans_timestamp.takeIf { it > 0 }?.let { formatTimestamp(it) } ?: received
            bubble.sentTime.setTextOrHide(sent)
            bubble.receivedTime?.setTextOrHide(if (received != sent) received else "")
        }
        val isPlain = bubble.style == BubbleStyle.IN_PLAIN || bubble.style == BubbleStyle.OUT_PLAIN
        bubble.indicator.setTextOrHide(if (isPlain) "⚠️" else message.indicator)
    }

    private fun textOf(message: ChatMessageView): String {
        val text = message.message.text
        // The warnings are only displayed: the stored text is not changed
        return when {
            !message.isOutgoing && message.unreadable == "sisa" ->
                context.getString(R.string.message_encrypted_unreadable_warning)
            !message.isOutgoing && message.unreadable == "true" ->
                context.getString(R.string.message_unreadable_warning)
            !message.isOutgoing && message.isUnprotected ->
                context.getString(R.string.message_not_protected_warning) + "\n\n" + text
            message.transferStatus == "incomplete" ->
                context.getString(R.string.file_incomplete, message.fileName) + "\n" +
                    context.getString(R.string.file_incomplete_details, message.missingChunks, message.totalChunks)
            message.transferStatus == "transferring" ->
                withoutProgress(text) + " [${message.transferProgress}%]"
            // A file we sent: always show which file it is (otherwise a document with a
            // comment showed only the comment), and add the comment underneath if there is one.
            message.isFile && message.isOutgoing -> {
                val head = "📄 ${message.fileName}" +
                    if (message.fileSize > 0) " (${formatSize(message.fileSize)})" else ""
                if (message.comment.isBlank()) head else head + "\n\n" + message.comment
            }
            message.isFile -> ChatMessageView.hideFileId(text)
            else -> text
        }
    }

    private fun bindText(bubble: MessageBubble, message: ChatMessageView, fullText: String) {
        val text = fullText.trim()
        val view = bubble.text
        view.text = makeLinksClickable(text, message.isOutgoing)
        view.movementMethod = LinkMovementMethod.getInstance()
        view.textSize = regularFontSize

        // Pure emoticon OR short text (<=3 chars)
        if (text.isNotEmpty() && (isPureEmoticon(text) || text.length <= 3)) {
            view.textSize = EMOTICON_FONT_SIZE
            view.setTextColor((if (isDarkTheme()) "#cccccc" else "#333333").toColorInt())
            bubble.removeFrame()
        }

        view.setOnClickListener { if (!message.isOutgoing || message.isFile) files.open(message) }
        view.setOnLongClickListener { onMessageLongClick(message.message); true }
    }

    /** Only the photo (or the first picture of the video), and the comment if there is one. False if not possible. */
    private fun bindImage(bubble: MessageBubble, message: ChatMessageView): Boolean {
        val isShown = previews.show(message, bubble) { bindText(bubble, message, textOf(message)) }
        if (!isShown) return false

        bubble.setBubblePadding(4)
        bindComment(bubble, message)
        bubble.image.setOnClickListener { files.open(message) }
        bubble.image.setOnLongClickListener { onMessageLongClick(message.message); true }
        return true
    }

    private fun bindAudio(bubble: MessageBubble, message: ChatMessageView) {
        bindComment(bubble, message)
        bubble.audio.visibility = View.VISIBLE
        bindAudioState(bubble, message)
        for (view in listOf(bubble.audioButton, bubble.audioLabel)) {
            view.setOnClickListener { files.playAudio(message) }
            view.setOnLongClickListener { onMessageLongClick(message.message); true }
        }
    }

    private fun bindAudioState(bubble: MessageBubble, message: ChatMessageView) {
        val isPlaying = audio.isPlaying(message.message.id)
        bubble.audioButton.setImageResource(if (isPlaying) R.drawable.ic_stop_circle else R.drawable.ic_play_circle)
        val progress = if (isPlaying) audio.progress() else null
        bubble.audioLabel.text = "🎵 " +
            if (progress != null) minutes(progress.first) + " / " + minutes(progress.second)
            else context.getString(R.string.audiofile_here) + "..."
    }

    private fun minutes(millis: Int): String {
        val seconds = millis / 1000
        return String.format(Locale.getDefault(), "%d:%02d", seconds / 60, seconds % 60)
    }

    private var audioClock: Job? = null

    private fun showAudioState(messageId: Long) {
        fun draw() {
            val index = messages.indexOfFirst { it.id == messageId }
            if (index >= 0) notifyItemChanged(index + firstMessagePosition, PAYLOAD_AUDIO)
        }
        draw()
        audioClock?.cancel()
        if (!audio.isPlaying(messageId)) return
        audioClock = adapterScope.launch {
            while (true) {
                delay(500)
                draw()
            }
        }
    }

    fun stopAudio() = audio.stop()

    // ========== SAVE AS ==========

    var onSaveAs: (name: String, file: ChatFile) -> Unit
        get() = files.onSaveAs
        set(value) { files.onSaveAs = value }

    fun saveAs(message: ChatMessage) = files.saveAs(ChatMessageView(message))

    private fun bindComment(bubble: MessageBubble, message: ChatMessageView) {
        if (message.comment.isBlank()) {
            bubble.text.visibility = View.GONE
            return
        }
        bubble.text.text = makeLinksClickable(message.comment, message.isOutgoing)
        bubble.text.movementMethod = LinkMovementMethod.getInstance()
        bubble.text.textSize = regularFontSize
        bubble.text.setOnLongClickListener { onMessageLongClick(message.message); true }
    }

    /** While a file is arriving: the bar, how much is here and how much is missing */
    private fun bindProgress(bubble: MessageBubble, message: ChatMessageView) {
        val bar = bubble.progress ?: return
        if (message.transferStatus != "waiting") return

        val state = IncomingProgress.of(message.message.id)
        val isInterrupted = isInterrupted(message.message)
        val text = transferText(message.message)
        shownTransfers[message.message.id] = text
        bubble.text.text = text

        // Nothing is known about this file any more, for example after a restart of the app
        if (state == null && isInterrupted) {
            bar.visibility = View.GONE
            bubble.percentage?.visibility = View.GONE
            return
        }
        val orange = ContextCompat.getColor(context, R.color.plaintext_incoming)
        bar.progressTintList = android.content.res.ColorStateList.valueOf(orange)
        bar.indeterminateTintList = android.content.res.ColorStateList.valueOf(orange)
        bar.visibility = View.VISIBLE
        bar.isIndeterminate = state == null
        if (state != null) {
            bar.progress = state.percent
            bubble.percentage?.setTextOrHide("${state.percent}%")
            bubble.percentage?.setTextColor(orange)
        }
    }

    /** Name of the file, how much is here, how much is missing, speed */
    private fun transferText(message: ChatMessage): String {
        val isInterrupted = isInterrupted(message)
        val amount = IncomingProgress.of(message.id)?.let {
            context.getString(R.string.transfer_amount,
                formatSize(it.received), formatSize(it.total), formatSize(it.missing))
        }
        val speed = IncomingProgress.speedOf(message.id)?.takeIf { !isInterrupted }?.let { formatSpeed(it) }
        return listOfNotNull(
            message.text.substringBefore('\n'),
            if (isInterrupted) context.getString(R.string.transfer_interrupted) else null,
            listOfNotNull(amount, speed).joinToString(" · ").ifEmpty { null }
        ).joinToString("\n")
    }

    /** In bits, as usual for networks: 1 kbit = 1000 bits */
    private fun formatSpeed(bytesPerSecond: Long): String {
        val kilobits = bytesPerSecond * 8 / 1000.0
        return if (kilobits < 1000) String.format(Locale.getDefault(), "%.0f kbit/s", kilobits)
        else String.format(Locale.getDefault(), "%.1f Mbit/s", kilobits / 1000)
    }

    private fun isInterrupted(message: ChatMessage): Boolean {
        val lastNews = IncomingProgress.of(message.id)?.updatedAt ?: message.timestamp
        return System.currentTimeMillis() - lastNews > IncomingProgress.SILENCE_LIMIT_MS
    }

    /** What the arriving files show now */
    private val shownTransfers = mutableMapOf<Long, String>()

    private val shownWaiting = mutableMapOf<Long, String>()

    /** Above our file, from the moment when it is written to the moment when it has left */
    private fun waitingText(messageId: Long): String {
        val percent = FileTransferManager.getInstance(context).waitingPercent(messageId)
            ?: return "🕓 " + context.getString(R.string.file_waiting)
        return "📤 " + context.getString(R.string.file_leaving) + " $percent%"
    }

    /** Called regularly while the chat is visible: changes only the rows that show something old */
    fun refreshTransfers() {
        messages.forEachIndexed { index, message ->
            val metadata = message.metadata ?: return@forEachIndexed
            if (metadata[ChatMessageView.KEY_WAITING] == "true") {
                val shown = shownWaiting[message.id] ?: return@forEachIndexed
                if (shown != waitingText(message.id)) notifyItemChanged(index + firstMessagePosition, PAYLOAD_WAITING)
                return@forEachIndexed
            }
            if (metadata["type"] != "webrtc_pseudo" || metadata["status"] != "waiting") return@forEachIndexed
            val shown = shownTransfers[message.id] ?: return@forEachIndexed
            if (shown != transferText(message)) notifyItemChanged(index + firstMessagePosition, PAYLOAD_TRANSFER)
        }
    }

    /** Relay and receipt */
    private fun bindFooter(bubble: MessageBubble, message: ChatMessageView) {
        bubble.resetFooter()
        // Seen implies deciphered, and deciphered implies arrived: green, blue, orange
        val isSeen = message.isSeen && prefs.tellSeen && bubble.receiptSeen != null
        val hasReceipt = (message.receipt != null || isSeen) && bubble.receiptStatus != null
        val edited = message.message.metadata?.get("ed") == "1"
        if (message.isRelay || hasReceipt || edited) bubble.footer?.visibility = View.VISIBLE
        if (message.isRelay) bubble.logistics?.setTextOrHide(if (edited) RELAY_SIGN + MODIFIED_SIGN else RELAY_SIGN)
        else if (edited) bubble.logistics?.setTextOrHide(MODIFIED_SIGN)
        if (!hasReceipt) return

        bubble.receiptArrived?.visibility = View.VISIBLE
        bubble.receiptArrived?.setImageResource(R.drawable.ic_check_green)
        receiptDateText(message)?.let { bubble.receiptTime?.setTextOrHide(it) }
        if (isSeen) bubble.receiptSeen?.visibility = View.VISIBLE
        val icon = when {
            isSeen || message.receipt == "OK" -> R.drawable.ic_check_blue
            message.receipt == "NOK" -> R.drawable.ic_cross_red
            else -> return
        }
        bubble.receiptStatus?.visibility = View.VISIBLE
        bubble.receiptStatus?.setImageResource(icon)
    }

    // ========== TEXT ==========

    private fun withoutProgress(text: String): String = text.replace(Regex(" \\[\\d+%\\]"), "")

    private fun formatSize(bytes: Long): String = when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> "${bytes / 1024} KB"
        else -> String.format(Locale.getDefault(), "%.1f MB", bytes / (1024.0 * 1024.0))
    }

    private fun isDarkTheme(): Boolean =
        context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES

    private fun makeLinksClickable(text: String, isOutGoing: Boolean): SpannableString {
        val spannableString = SpannableString(text)
        val urlPattern = Pattern.compile(
            "(https?://(?:www\\.|(?!www))[a-zA-Z0-9][a-zA-Z0-9-]+[a-zA-Z0-9]\\.[^\\s]{2,}|www\\.[a-zA-Z0-9][a-zA-Z0-9-]+[a-zA-Z0-9]\\.[^\\s]{2,}|https?://(?:www\\.|(?!www))[a-zA-Z0-9]+\\.[^\\s]{2,}|www\\.[a-zA-Z0-9]+\\.[^\\s]{2,})",
            Pattern.CASE_INSENSITIVE
        )

        val matcher = urlPattern.matcher(text)
        while (matcher.find()) {
            val url = matcher.group()
            val start = matcher.start()
            val end = matcher.end()

            val clickableSpan = object : ClickableSpan() {
                override fun onClick(widget: View) {
                    safeRun(TAG, context) {
                        val intent = Intent(
                            Intent.ACTION_VIEW,
                            Uri.parse(if (url.startsWith("http")) url else "http://$url")
                        )
                        context.startActivity(intent)
                    }
                }

                // ✅ Add this to set the link color to BLACK
                override fun updateDrawState(ds: android.text.TextPaint) {
                    super.updateDrawState(ds)

                    if (isOutGoing)
                        ds.color = ContextCompat.getColor(context, android.R.color.white)
                    else
                        ds.color = ContextCompat.getColor(context, android.R.color.black)
                    ds.isUnderlineText = true
                }
            }

            spannableString.setSpan(clickableSpan, start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            spannableString.setSpan(UnderlineSpan(), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }

        return spannableString
    }

    private fun formatTimestamp(timestamp: Long): String {
        val messageDate = Date(timestamp)
        val today = Calendar.getInstance()
        val messageCalendar = Calendar.getInstance().apply { time = messageDate }

        val isToday = today.get(Calendar.YEAR) == messageCalendar.get(Calendar.YEAR) &&
                today.get(Calendar.DAY_OF_YEAR) == messageCalendar.get(Calendar.DAY_OF_YEAR)

        return if (isToday) {
            SimpleDateFormat("HH:mm", Locale.getDefault()).format(messageDate)
        } else {
            SimpleDateFormat("dd/MM HH:mm", Locale.getDefault()).format(messageDate)
        }
    }



    /**
     * Date shown next to the receipt checks:
     *  - decryption/arrival date alone, until the partner has read the message;
     *  - once read, the read date alone if within 5 minutes of the decryption date,
     *    otherwise BOTH ("decryption → read"), since they differ enough to be worth seeing.
     * The read moment is when this phone learned the message had been read (local clock).
     */
    private fun receiptDateText(message: ChatMessageView): String? {
        val dec = message.receiptTime
        val seen = message.seenTime
        return when {
            seen != null && dec != null && (seen - dec).let { if (it < 0) -it else it } > 5 * 60_000L ->
                "${formatShortTime(dec)} → ${formatShortTime(seen)}"
            seen != null -> formatShortTime(seen)
            message.receipt != null && dec != null -> formatShortTime(dec)
            else -> null
        }
    }

    private fun formatShortTime(timestamp: Long): String {
        val date = Date(timestamp)
        val now = Date()
        val diff = now.time - date.time

        return if (diff < 24 * 60 * 60 * 1000) {
            SimpleDateFormat("HH:mm", Locale.getDefault()).format(date)
        } else {
            SimpleDateFormat("dd/MM HH:mm", Locale.getDefault()).format(date)
        }
    }

    private fun isPureEmoticon(trimmed: String): Boolean {

        if (trimmed.isEmpty() || trimmed.contains(" ")) return false
        if (trimmed.length > 20) return false

        // Check for presence of emoji characters (not just any Unicode)
        val hasEmoji = trimmed.codePoints().anyMatch { cp ->
            // Emoji ranges
            (cp in 0x1F600..0x1F64F) ||  // Emoticons
                    (cp in 0x1F300..0x1F5FF) ||  // Misc Symbols and Pictographs
                    (cp in 0x1F680..0x1F6FF) ||  // Transport and Map
                    (cp in 0x1F1E6..0x1F1FF) ||  // Flags
                    (cp in 0x2600..0x26FF)   ||  // Misc symbols
                    (cp in 0x2700..0x27BF)   ||  // Dingbats
                    (cp in 0xFE00..0xFE0F)   ||  // Variation Selectors
                    (cp in 0x1F900..0x1F9FF) ||  // Supplemental Symbols
                    (cp in 0x1FA00..0x1FA6F) ||  // Chess Symbols
                    (cp in 0x1FA70..0x1FAFF)     // Symbols Extended-A
        }

        return hasEmoji
    }
}

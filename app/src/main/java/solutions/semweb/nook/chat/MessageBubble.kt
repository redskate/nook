package solutions.semweb.nook.chat

import android.graphics.Color
import android.graphics.PorterDuff
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.content.ContextCompat
import solutions.semweb.nook.R

/**
 * The six bubbles of item_chat_message.xml. They have the same parts with different ids and colors,
 * so ChatMessagesAdapter can fill all of them in the same way.
 */
enum class BubbleStyle(
    val isOutgoing: Boolean,
    val layout: Int, val header: Int, val bubble: Int, val background: Int,
    val text: Int, val sentTime: Int, val receivedTime: Int?, val indicator: Int,
    val audio: Int, val audioButton: Int, val audioLabel: Int,
    val image: Int,
    val footer: Int? = null, val logistics: Int? = null,
    val receiptArrived: Int? = null, val receiptStatus: Int? = null, val receiptTime: Int? = null,
    val receiptSeen: Int? = null,
    val progress: Int? = null, val percentage: Int? = null
) {
    IN_ENCRYPTED(false,
        R.id.enc_incoming_message_layout, R.id.enc_incoming_header_container,
        R.id.enc_incoming_bubble_container, R.drawable.bubble_incoming,
        R.id.incoming_message_text, R.id.enc_incoming_sending_time_top, R.id.enc_incoming_time_top,
        R.id.enc_incoming_encryption_indicator,
        R.id.enc_incoming_audio_container, R.id.enc_incoming_audio_play_button, R.id.enc_incoming_audio_file_name,
        R.id.file_image_preview_enc,
        footer = R.id.enc_incoming_bottom_layout, logistics = R.id.enc_incoming_logistics,
        progress = R.id.webrtc_waiting_progress_enc, percentage = R.id.webrtc_progress_percentage_enc),

    IN_DEFAULT(false,
        R.id.default_encryption_incoming_message_layout, R.id.default_encryption_incoming_header_container,
        R.id.default_encryption_incoming_bubble_container, R.drawable.bubble_default_encryption_incoming,
        R.id.default_encryption_message_text, R.id.default_encryption_incoming_sending_time_top,
        R.id.default_encryption_incoming_receiving_time_top, R.id.default_encryption_incoming_indicator,
        R.id.default_enc_incoming_audio_container, R.id.default_enc_incoming_audio_play_button,
        R.id.default_enc_incoming_audio_file_name,
        R.id.file_image_preview_default,
        footer = R.id.default_enc_incoming_bottom_layout, logistics = R.id.default_enc_incoming_logistics,
        progress = R.id.webrtc_waiting_progress_default, percentage = R.id.webrtc_progress_percentage_default),

    IN_PLAIN(false,
        R.id.plaintext_incoming_message_layout, R.id.plaintext_incoming_header_container,
        R.id.plaintext_incoming_bubble_container, R.drawable.bubble_plaintext_incoming,
        R.id.plaintext_incoming_message_text, R.id.plaintext_incoming_sending_time_top,
        R.id.plaintext_incoming_receiving_time_top, R.id.plaintext_incoming_warning_icon,
        R.id.plaintext_incoming_audio_container, R.id.plaintext_incoming_audio_play_button,
        R.id.plaintext_incoming_audio_file_name,
        R.id.file_image_preview_plaintext,
        progress = R.id.webrtc_waiting_progress_plaintext, percentage = R.id.webrtc_progress_percentage),

    OUT_ENCRYPTED(true,
        R.id.enc_outgoing_message_layout, R.id.enc_outgoing_header_container,
        R.id.enc_outgoing_bubble_container, R.drawable.bubble_outgoing,
        R.id.enc_outgoing_message_text, R.id.enc_outgoing_time_top, null,
        R.id.enc_outgoing_encryption_indicator,
        R.id.enc_outgoing_audio_container, R.id.enc_outgoing_audio_play_button, R.id.enc_outgoing_audio_file_name,
        R.id.file_image_preview_enc_outgoing,
        footer = R.id.enc_outgoing_receipt_status_layout, logistics = R.id.enc_outgoing_logistics,
        receiptArrived = R.id.enc_outgoing_receipt_icon_msg_arrived,
        receiptStatus = R.id.enc_outgoing_receipt_icon_status, receiptTime = R.id.enc_outgoing_receipt_timestamp,
        receiptSeen = R.id.enc_outgoing_receipt_icon_seen),

    OUT_DEFAULT(true,
        R.id.default_encryption_outgoing_layout, R.id.default_encryption_outgoing_header_container,
        R.id.default_encryption_outgoing_bubble_container, R.drawable.bubble_default_encryption_outgoing,
        R.id.default_encryption_outgoing_text, R.id.default_encryption_outgoing_time_top, null,
        R.id.default_encryption_outgoing_indicator,
        R.id.default_enc_outgoing_audio_container, R.id.default_enc_outgoing_audio_play_button,
        R.id.default_enc_outgoing_audio_file_name,
        R.id.file_image_preview_default_outgoing,
        footer = R.id.default_encryption_outgoing_receipt_status_layout,
        logistics = R.id.default_encryption_outgoing_logistics,
        receiptArrived = R.id.default_encryption_outgoing_receipt_icon_arrived,
        receiptStatus = R.id.default_encryption_outgoing_receipt_icon_status,
        receiptTime = R.id.default_encryption_outgoing_receipt_timestamp,
        receiptSeen = R.id.default_encryption_outgoing_receipt_icon_seen),

    OUT_PLAIN(true,
        R.id.plaintext_outgoing_layout, R.id.plaintext_outgoing_header_container,
        R.id.plaintext_outgoing_bubble_container, R.drawable.bubble_plaintext_outgoing,
        R.id.plaintext_outgoing_message_text, R.id.plaintext_outgoing_time_top, null,
        R.id.plaintext_outgoing_warning_icon,
        R.id.plaintext_outgoing_audio_container, R.id.plaintext_outgoing_audio_play_button,
        R.id.plaintext_outgoing_audio_file_name,
        R.id.file_image_preview_plaintext_outgoing);

    companion object {
        private val DEFAULT_INDICATORS = setOf("@b1", "@b2", "@b3")

        fun of(message: ChatMessageView): BubbleStyle = when {
            message.indicator in DEFAULT_INDICATORS -> if (message.isOutgoing) OUT_DEFAULT else IN_DEFAULT
            message.isOutgoing -> if (message.indicator.isBlank()) OUT_PLAIN else OUT_ENCRYPTED
            message.indicator.isBlank() || !message.isDecoded && !message.isAudio -> IN_PLAIN
            else -> IN_ENCRYPTED
        }
    }
}

/**
 * The views of one bubble.
 *
 * Android uses the same row again for other messages: reset() brings back EVERY part to its initial
 * state, so nothing of the previous message (player, photo, colors, hidden text) can remain.
 * Whoever adds a part that changes must add it to reset() too.
 */
class MessageBubble(row: View, val style: BubbleStyle) {

    val layout: View = row.findViewById(style.layout)
    val header: View = layout.findViewById(style.header)
    val bubble: View = layout.findViewById(style.bubble)
    val text: TextView = layout.findViewById(style.text)
    val sentTime: TextView = layout.findViewById(style.sentTime)
    val receivedTime: TextView? = style.receivedTime?.let { layout.findViewById(it) }
    val indicator: TextView = layout.findViewById(style.indicator)
    val audio: View = layout.findViewById(style.audio)
    val audioButton: ImageView = layout.findViewById(style.audioButton)
    val audioLabel: TextView = layout.findViewById(style.audioLabel)
    val image: ImageView = layout.findViewById(style.image)
    val footer: View? = style.footer?.let { layout.findViewById(it) }
    val logistics: TextView? = style.logistics?.let { layout.findViewById(it) }
    val receiptArrived: ImageView? = style.receiptArrived?.let { layout.findViewById(it) }
    val receiptStatus: ImageView? = style.receiptStatus?.let { layout.findViewById(it) }
    val receiptTime: TextView? = style.receiptTime?.let { layout.findViewById(it) }
    val receiptSeen: View? = style.receiptSeen?.let { layout.findViewById(it) }
    val progress: ProgressBar? = style.progress?.let { layout.findViewById(it) }
    val percentage: TextView? = style.percentage?.let { layout.findViewById(it) }

    val textColor: Int = ContextCompat.getColor(
        row.context, if (style.isOutgoing) android.R.color.white else android.R.color.black)

    private val density = row.resources.displayMetrics.density
    private fun dp(value: Int): Int = (value * density + 0.5f).toInt()

    fun reset() {
        layout.visibility = View.VISIBLE
        header.visibility = View.VISIBLE

        // The background brings its own padding: ours must come afterwards
        bubble.setBackgroundResource(style.background)
        setBubblePadding(8)

        text.visibility = View.VISIBLE
        text.text = ""
        text.background = null
        text.setPadding(0, 0, 0, 0)
        text.setTextColor(textColor)
        clearClicks(text)

        indicator.setTextOrHide("")
        sentTime.setTextOrHide("")
        receivedTime?.setTextOrHide("")

        audio.visibility = View.GONE
        audioLabel.setTextColor(textColor)
        audioButton.setColorFilter(textColor, PorterDuff.Mode.SRC_IN)
        clearClicks(audioButton)
        clearClicks(audioLabel)

        image.visibility = View.GONE
        image.setImageDrawable(null)
        image.setBackgroundColor(Color.TRANSPARENT)
        image.tag = null                    // a photo still loading for the previous message is not shown
        clearClicks(image)

        progress?.visibility = View.GONE
        percentage?.visibility = View.GONE

        resetFooter()
    }

    /** Also used alone, when only the receipt changes */
    fun resetFooter() {
        footer?.visibility = View.GONE
        logistics?.setTextOrHide("")
        receiptArrived?.visibility = View.GONE
        receiptStatus?.visibility = View.GONE
        receiptTime?.visibility = View.GONE
        receiptSeen?.visibility = View.GONE
    }

    fun setBubblePadding(value: Int) {
        val padding = dp(value)
        bubble.setPadding(padding, padding, padding, padding)
    }

    /** For a big emoticon: only the emoticon, without bubble and header */
    fun removeFrame() {
        header.visibility = View.GONE
        // In the chats without encryption the colored bubble is a warning: it stays
        if (style != BubbleStyle.IN_PLAIN && style != BubbleStyle.OUT_PLAIN) {
            bubble.setBackgroundColor(Color.TRANSPARENT)
            setBubblePadding(0)
        }
    }

    fun setImageSize(width: Int, height: Int) {
        val params: ViewGroup.LayoutParams = image.layoutParams
        if (params.width != width || params.height != height) {
            params.width = width
            params.height = height
            image.layoutParams = params
        }
    }

    private fun clearClicks(view: View) {
        view.setOnClickListener(null)
        view.setOnLongClickListener(null)
        view.isClickable = false
        view.isLongClickable = false
    }
}

fun TextView.setTextOrHide(value: String) {
    text = value
    visibility = if (value.isEmpty()) View.GONE else View.VISIBLE
}

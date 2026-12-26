package solutions.semweb.nook.chat

import android.content.Context
import android.graphics.Color
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import solutions.semweb.nook.DecodedMessage
import solutions.semweb.nook.R
import solutions.semweb.nook.safeRun
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class ChatDecodedHistoryAdapter(
    private var messages: List<DecodedMessage>,
    private val onItemClick: (DecodedMessage) -> Unit,
    private val context: Context
) : RecyclerView.Adapter<ChatDecodedHistoryAdapter.ViewHolder>() {

    companion object {
        private const val TAG = "ChatDecodedHistory"
    }

    class ViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        val senderText: TextView = itemView.findViewById(R.id.sender_text)
        val timeText: TextView = itemView.findViewById(R.id.time_text)
        val previewText: TextView = itemView.findViewById(R.id.preview_text)
        val statusIcon: TextView = itemView.findViewById(R.id.status_icon)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_decoded_message, parent, false)
        return ViewHolder(view)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        safeRun(TAG, context) {
            val message = messages[position]
            val dateFormat = SimpleDateFormat("dd/MM HH:mm", Locale.getDefault())

            holder.senderText.text = message.senderName ?: message.sender
            holder.timeText.text = dateFormat.format(Date(message.timestamp))

            val preview = if (message.text.length > 50) {
                message.text.substring(0, 50) + "..."
            } else {
                message.text
            }
            holder.previewText.text = preview
            holder.statusIcon.text = if (message.isDecoded) "✅" else "❌"
            holder.statusIcon.setTextColor(
                if (message.isDecoded)
                    Color.parseColor("#4CAF50")
                else
                    Color.parseColor("#F44336")
            )

            // Tipo di messaggio internazionalizzato (se hai un TextView)
            /*
            val typeResId = when (message.messageType) {
                "sms" -> R.string.message_type_sms
                "encrypted" -> R.string.message_type_encrypted
                "plaintext" -> R.string.message_type_plaintext
                else -> R.string.message_type_unknown
            }
            holder.typeText.text = context.getString(typeResId)
            */

            holder.itemView.setOnClickListener {
                onItemClick(message)
            }
        }
    }

    override fun getItemCount(): Int = messages.size

}
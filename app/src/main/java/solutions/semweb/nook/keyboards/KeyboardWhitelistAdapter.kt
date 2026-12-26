package solutions.semweb.nook.keyboards

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import solutions.semweb.nook.R
import solutions.semweb.nook.safeRun

class KeyboardWhitelistAdapter(
    private val keyboards: List<String>,
    private val onRemoveClick: (String) -> Unit
) : RecyclerView.Adapter<KeyboardWhitelistAdapter.ViewHolder>() {

    companion object {
        private const val TAG = "KeyboardWhitelistAdapter"
    }

    class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val keyboardIdText: TextView = view.findViewById(R.id.keyboard_id_text)
        val removeButton: ImageButton = view.findViewById(R.id.remove_button)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        return safeRun(TAG, parent.context, defaultValue = ViewHolder(LayoutInflater.from(parent.context)
            .inflate(R.layout.item_keyboard_whitelist, parent, false))) {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_keyboard_whitelist, parent, false)
            ViewHolder(view)
        }
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        safeRun(TAG, holder.itemView.context) {
            val keyboardId = keyboards[position]

            // Show only the ID, trunked if too long
            val displayText = if (keyboardId.length > 30) {
                "${keyboardId.take(27)}..."
            } else {
                keyboardId
            }

            holder.keyboardIdText.text = displayText
            holder.removeButton.setOnClickListener {
                safeRun(TAG, holder.itemView.context) {
                    onRemoveClick(keyboardId)
                }
            }
        }
    }

    override fun getItemCount(): Int {
        return safeRun(TAG, defaultValue = 0) {
            keyboards.size
        }
    }
}
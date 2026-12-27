package solutions.semweb.nook.crypto

import android.app.AlertDialog
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.first
import solutions.semweb.nook.R
import solutions.semweb.nook.safeRun

/** Finds out the own number with an SMS to oneself. A phone without SIM is told how to get it from the other phone. */
object OwnNumberDialog {

    private const val TAG = "OwnNumberDialog"
    private const val WAIT = 2 * 60 * 1000L

    /** @param onChanged the number is known now, or has been removed */
    fun show(activity: AppCompatActivity, onChanged: () -> Unit) {
        safeRun(TAG, activity) {
            val view = activity.layoutInflater.inflate(R.layout.dialog_own_number, null)
            val info = view.findViewById<TextView>(R.id.own_number_info)
            val input = view.findViewById<EditText>(R.id.own_number_input)
            val button = view.findViewById<Button>(R.id.own_number_check)
            val state = view.findViewById<TextView>(R.id.own_number_state)
            val scope = MainScope()

            val dialog = AlertDialog.Builder(activity)
                .setTitle(R.string.my_phone_number)
                .setView(view)
                .setNegativeButton(R.string.close_panel, null)
                .create()
            dialog.setOnDismissListener {
                scope.cancel()
                OwnNumber.endCheck()
            }

            val hasSim = OwnNumber.hasSim(activity)
            info.setText(if (hasSim) R.string.own_number_info else R.string.own_number_no_sim)
            input.visibility = if (hasSim) View.VISIBLE else View.GONE
            if (hasSim) {
                val known = CryptoManager.getOwnPhoneNumber(activity.applicationContext)
                if (known.isNotEmpty()) input.setText(known)
            }

            if (!hasSim) {
                val isSpare = OwnNumber.isSpare(activity)
                button.setText(if (isSpare) R.string.own_number_forget else R.string.qr_key_scan)
                state.text = if (isSpare) activity.getString(R.string.own_number_spare, OwnNumber.saved(activity)) else ""
                button.setOnClickListener {
                    dialog.dismiss()
                    if (isSpare) {
                        OwnNumber.forget(activity)
                        onChanged()
                    } else SparePhone.scan(activity)
                }
            } else button.setOnClickListener {
                safeRun(TAG, activity) {
                    val number = OwnNumber.clean(input.text.toString())
                    if (number == null) {
                        state.setText(R.string.own_number_incomplete)
                        return@safeRun
                    }
                    button.isEnabled = false
                    input.isEnabled = false
                    state.setText(R.string.own_number_waiting)
                    OwnNumber.startCheck(activity, number)
                    scope.launch {
                        val result = withTimeoutOrNull(WAIT) { OwnNumber.check.first { it != null && it != OwnNumber.Check.Waiting } }
                        button.isEnabled = true
                        input.isEnabled = true
                        when (result) {
                            is OwnNumber.Check.Verified -> {
                                state.text = activity.getString(R.string.own_number_verified, result.number)
                                button.visibility = View.GONE
                                input.visibility = View.GONE
                                onChanged()
                                delay(3000)
                                dialog.dismiss()
                            }
                            is OwnNumber.Check.OtherSender ->
                                state.text = activity.getString(R.string.own_number_other_sender, result.sender)
                            else -> state.setText(R.string.own_number_timeout)
                        }
                    }
                }
            }
            dialog.show()
        }
    }
}

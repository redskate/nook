package solutions.semweb.nook.relaying

import android.app.Activity
import android.app.AlertDialog
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import solutions.semweb.nook.R

/**
 * "Configura relay specifico" dialog: set an alternative relay (your own or a community's), test it,
 * and decide with the checkbox whether NooK+ uses it for the chats. The Test button is a verification
 * aid; the checkbox is what turns the specific relay on or off.
 */
object CustomRelayDialog {

    fun show(activity: Activity) {
        val view = activity.layoutInflater.inflate(R.layout.dialog_custom_relay, null)
        val urlField = view.findViewById<EditText>(R.id.custom_relay_url)
        val secretField = view.findViewById<EditText>(R.id.custom_relay_secret)
        val testBtn = view.findViewById<Button>(R.id.custom_relay_test_btn)
        val progress = view.findViewById<ProgressBar>(R.id.custom_relay_progress)
        val status = view.findViewById<TextView>(R.id.custom_relay_status)
        val checkbox = view.findViewById<CheckBox>(R.id.custom_relay_checkbox)

        urlField.setText(RelayConfig.customUrl(activity))
        secretField.setText(RelayConfig.customSecret(activity))
        checkbox.isChecked = RelayConfig.isCustomEnabled(activity)

        testBtn.setOnClickListener {
            val url = urlField.text.toString().trim()
            val secret = secretField.text.toString()
            status.visibility = View.GONE
            progress.visibility = View.VISIBLE
            testBtn.isEnabled = false
            CoroutineScope(Dispatchers.Main).launch {
                val r = withContext(Dispatchers.IO) { RelayTester.test(activity, url, secret) }
                progress.visibility = View.GONE
                status.visibility = View.VISIBLE
                testBtn.isEnabled = true
                status.text = when (r) {
                    is RelayTester.Result.Ok -> activity.getString(R.string.custom_relay_ok)
                    is RelayTester.Result.AuthFailed -> activity.getString(R.string.custom_relay_auth_fail)
                    is RelayTester.Result.Unreachable ->
                        activity.getString(R.string.custom_relay_unreachable, r.reason)
                }
            }
        }

        AlertDialog.Builder(activity)
            .setTitle(R.string.custom_relay_title)
            .setView(view)
            .setPositiveButton(R.string.save) { _, _ ->
                val url = urlField.text.toString().trim()
                val secret = secretField.text.toString()
                // The checkbox decides; an empty URL can never be used.
                val enabled = url.isNotBlank() && checkbox.isChecked
                RelayConfig.saveCustom(activity, url, secret, enabled)
                // Rebuild the live relay connection so the new URL/secret take effect immediately
                // (a running line caches its config, so toggling alone would not switch relays).
                SignalingManager.getInstance(activity).reconnectForConfigChange()
                Toast.makeText(
                    activity,
                    if (enabled) R.string.custom_relay_saved_on else R.string.custom_relay_saved_off,
                    Toast.LENGTH_LONG
                ).show()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }
}

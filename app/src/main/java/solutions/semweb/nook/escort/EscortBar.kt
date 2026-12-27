package solutions.semweb.nook.escort

import android.Manifest
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.location.LocationManager
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.NumberPicker
import android.widget.TextView
import androidx.activity.result.ActivityResultLauncher
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import solutions.semweb.nook.BuildConfig
import solutions.semweb.nook.ChatConversation
import solutions.semweb.nook.MainActivity.Companion.showToast
import solutions.semweb.nook.R
import solutions.semweb.nook.crypto.EncryptionMapper
import solutions.semweb.nook.crypto.OwnNumber
import java.util.Locale

/** "Accompany me" in the chat: the panels, and the line that stays below the toolbar */
class EscortBar(
    private val activity: AppCompatActivity,
    private val chat: () -> ChatConversation?,
    private val askPermission: ActivityResultLauncher<Array<String>>
) {
    private companion object {
        const val MAX_HOURS = 12

        /** What has been asked must be done, also if the chat is closed */
        val work = CoroutineScope(Dispatchers.IO + SupervisorJob())
    }

    private val manager = EscortManager.getInstance(activity)
    private val escort = manager.escort

    private val bar: View = activity.findViewById(R.id.escort_bar)
    private val text: TextView = bar.findViewById(R.id.escort_text)
    private val main: Button = bar.findViewById(R.id.escort_main)
    private val more: Button = bar.findViewById(R.id.escort_more)

    init {
        activity.lifecycleScope.launch { escort.trips.collect { show() } }
    }

    fun show() {
        val partner = chat()
        val phone = partner?.phoneNumber
        val mine = phone?.let { escort.mine(it) }
        val his = phone?.let { escort.his(it) }
        if (partner == null || phone == null || mine == null && his == null) {
            bar.visibility = View.GONE
            return
        }
        val name = nameOf(partner)
        val isAlarm = (mine ?: his)?.stage != Trip.Stage.ON
        bar.setBackgroundColor(ContextCompat.getColor(activity, if (isAlarm) R.color.holo_red_dark else R.color.intensive_green))
        bar.visibility = View.VISIBLE
        if (mine != null) showMine(mine, name) else if (his != null) showHis(his, name)
    }

    private fun showMine(trip: Trip, name: String) {
        val end = EscortNotifier.timeOf(activity, trip.end)
        text.text = "🧭 " + activity.getString(R.string.escort_bar_mine, name, end) + "\n" +
            activity.getString(if (trip.isKnown) R.string.escort_bar_known else R.string.escort_bar_not_known, name)
        main.setText(R.string.escort_arrived)
        main.setOnClickListener { escort.finish(trip.phone, hasArrived = true) }
        more.visibility = View.VISIBLE
        more.setOnClickListener { showMore(trip) }
    }

    private fun showHis(trip: Trip, name: String) {
        val end = EscortNotifier.timeOf(activity, trip.end)
        val state = when {
            trip.askedAt == 0L -> null
            trip.answeredAt >= trip.askedAt ->
                activity.getString(R.string.escort_bar_answered, EscortNotifier.timeOf(activity, trip.answeredAt))
            else -> activity.getString(R.string.escort_bar_waiting, EscortNotifier.timeOf(activity, trip.askedAt))
        }
        val title = if (trip.stage == Trip.Stage.ALARM) "⚠️ " + activity.getString(R.string.escort_note_missing, name, end)
            else "🧭 " + activity.getString(R.string.escort_bar_his, name, end)
        text.text = listOfNotNull(title, state).joinToString("\n")
        main.setText(R.string.escort_where)
        main.setOnClickListener { ask(trip.phone) }
        more.visibility = View.GONE
    }

    private fun ask(phone: String) {
        work.launch {
            val result = escort.ask(phone)
            withContext(Dispatchers.Main) {
                when (result) {
                    Escort.Ask.TOO_EARLY -> showToast(activity.getString(R.string.escort_too_early), true)
                    Escort.Ask.NO_WAY -> showToast(activity.getString(R.string.escort_no_way), true)
                    else -> Unit        // the line says it
                }
            }
        }
    }

    private fun showMore(trip: Trip) {
        val choices = arrayOf(activity.getString(R.string.escort_late), activity.getString(R.string.escort_stop))
        AlertDialog.Builder(activity)
            .setTitle(R.string.escort_title)
            .setItems(choices) { _, which ->
                if (which == 0) askDelay(trip)
                else escort.finish(trip.phone, hasArrived = false)
            }
            .setNegativeButton(R.string.close_panel, null)
            .show()
    }

    // ========== BEGIN ==========

    /** The button with the pin: only the position, or being accompanied? */
    fun choose(sendPosition: () -> Unit) {
        val partner = chat() ?: return
        val name = nameOf(partner)
        val view = activity.layoutInflater.inflate(R.layout.dialog_position_choice, null)
        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.send_position)
            .setView(view)
            .setNegativeButton(R.string.close_panel, null)
            .create()
        view.findViewById<TextView>(R.id.choice_now_info).text = activity.getString(R.string.position_now_info, name)
        view.findViewById<TextView>(R.id.choice_escort_info).text = activity.getString(R.string.escort_info_short, name)
        view.findViewById<Button>(R.id.choice_now).setOnClickListener {
            dialog.dismiss()
            sendPosition()
        }
        view.findViewById<Button>(R.id.choice_escort).setOnClickListener {
            dialog.dismiss()
            prepare()
        }
        dialog.show()
    }

    /** Also called when the permission has been given */
    fun prepare() {
        val partner = chat() ?: return
        val name = nameOf(partner)
        escort.mine(partner.phoneNumber)?.let { return showMore(it) }
        when {
            partner.encryptionScheme != EncryptionMapper.ENCRYPTION_SISA -> tell(activity.getString(R.string.escort_needs_sisa, name))
            !OwnNumber.hasSim(activity) -> tell(activity.getString(R.string.escort_needs_sim))
            !PositionFinder.isAllowed(activity) -> askPermission.launch(
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
            !isLocationOn() -> AlertDialog.Builder(activity)
                .setTitle(R.string.location_services_disabled)
                .setMessage(R.string.location_services_disabled_message)
                .setPositiveButton(R.string.open_settings) { _, _ ->
                    activity.startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                }
                .setNegativeButton(R.string.close_panel, null)
                .show()
            else -> askTime(partner, name)
        }
    }

    private fun askTime(partner: ChatConversation, name: String) = askDuration(
        title = R.string.escort_title, question = R.string.escort_how_long, button = R.string.escort_begin,
        proposal = 60, info = activity.getString(R.string.escort_info, name), from = { System.currentTimeMillis() }
    ) { minutes -> begin(partner.phoneNumber, name, minutes) }

    /** Later than thought: counted from the agreed time, or from now if that is already over */
    private fun askDelay(trip: Trip) = askDuration(
        title = R.string.escort_late, question = R.string.escort_late_how_long, button = R.string.escort_late_ok,
        proposal = 30, info = null, from = { maxOf(trip.end, System.currentTimeMillis()) }
    ) { minutes -> escort.moveEnd(trip.phone, minutes) }

    /** Hours and minutes, and at once what time that will be */
    private fun askDuration(
        title: Int, question: Int, button: Int, proposal: Int, info: String?, from: () -> Long, onChosen: (Int) -> Unit
    ) {
        val view = activity.layoutInflater.inflate(R.layout.dialog_escort, null)
        val hours = view.findViewById<NumberPicker>(R.id.escort_hours)
        val minutes = view.findViewById<NumberPicker>(R.id.escort_minutes)
        val end = view.findViewById<TextView>(R.id.escort_end)
        view.findViewById<TextView>(R.id.escort_question).setText(question)
        view.findViewById<View>(R.id.escort_limits).visibility = if (info == null) View.GONE else View.VISIBLE
        view.findViewById<TextView>(R.id.escort_info).apply {
            text = info
            visibility = if (info == null) View.GONE else View.VISIBLE
        }

        // For a test nobody wants to wait five minutes
        val step = if (BuildConfig.DEBUG) 1 else 5
        hours.minValue = 0
        hours.maxValue = MAX_HOURS
        hours.value = proposal / 60
        minutes.minValue = 0
        minutes.maxValue = 60 / step - 1
        minutes.displayedValues = Array(60 / step) { String.format(Locale.getDefault(), "%02d", it * step) }
        minutes.value = proposal % 60 / step
        fun chosen() = hours.value * 60 + minutes.value * step

        val dialog = AlertDialog.Builder(activity)
            .setTitle(title)
            .setView(view)
            .setNegativeButton(R.string.close_panel, null)
            // Not in the text: with big fonts it would be hidden below
            .setPositiveButton(button) { _, _ -> if (chosen() > 0) onChosen(chosen()) }
            .create()
        dialog.show()
        val confirm = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        confirm.setBackgroundColor(ContextCompat.getColor(activity, R.color.intensive_green))
        confirm.setTextColor(ContextCompat.getColor(activity, R.color.white))
        confirm.isAllCaps = false
        confirm.textSize = 18f

        fun showEnd() {
            end.text = activity.getString(R.string.escort_until,
                EscortNotifier.timeOf(activity, from() + chosen() * Escort.MINUTE))
            end.visibility = if (chosen() > 0) View.VISIBLE else View.INVISIBLE
            confirm.isEnabled = chosen() > 0
            confirm.alpha = if (chosen() > 0) 1f else 0.4f
        }
        hours.setOnValueChangedListener { _, _, _ -> showEnd() }
        minutes.setOnValueChangedListener { _, _, _ -> showEnd() }
        showEnd()
    }

    /** What happens is always told, also when it does not work */
    private fun begin(phone: String, name: String, minutes: Int) {
        work.launch {
            val problem = manager.begin(phone, minutes)
            withContext(Dispatchers.Main) {
                if (activity.isFinishing || activity.isDestroyed) return@withContext
                show()
                val trip = escort.mine(phone)
                if (problem != null || trip == null) {
                    tell(listOfNotNull(activity.getString(R.string.escort_no_way), problem?.takeIf { it.isNotEmpty() }).joinToString("\n\n"))
                } else {
                    tell(activity.getString(R.string.escort_begun, name, EscortNotifier.timeOf(activity, trip.end)))
                }
            }
        }
    }

    private fun tell(message: String) {
        AlertDialog.Builder(activity)
            .setTitle(R.string.escort_title)
            .setMessage(message)
            .setPositiveButton(R.string.close_panel, null)
            .show()
    }

    private fun isLocationOn(): Boolean {
        val manager = activity.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        return listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER).any {
            try {
                manager.isProviderEnabled(it)
            } catch (e: IllegalArgumentException) {
                false
            }
        }
    }

    private fun nameOf(partner: ChatConversation) = partner.contactName?.takeIf { it.isNotBlank() } ?: partner.phoneNumber
}

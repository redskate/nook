package solutions.semweb.nook.call

import android.Manifest
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.view.View
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.ImageButton
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import solutions.semweb.nook.AppLockManager
import solutions.semweb.nook.BaseActivity
import solutions.semweb.nook.BuildConfig
import solutions.semweb.nook.R
import solutions.semweb.nook.chat.ChatActivity
import solutions.semweb.nook.chat.ChatManager
import java.util.Locale

/** The screen of a call. Closing it does not end the call. */
class CallActivity : BaseActivity() {

    companion object {
        private const val EXTRA_ANSWER = "answer"

        fun intent(context: Context, answer: Boolean): Intent = Intent(context, CallActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(EXTRA_ANSWER, answer)
    }

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private lateinit var calls: CallManager
    private var proximityLock: PowerManager.WakeLock? = null
    private var visible = false
    private var shownPhone = ""

    private val microphonePermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            acceptNow()
        } else {
            Toast.makeText(this, R.string.call_microphone_needed, Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        showOnLockedPhone()
        setContentView(R.layout.activity_call)
        volumeControlStream = AudioManager.STREAM_VOICE_CALL
        calls = CallManager.getInstance(this)

        findViewById<ImageButton>(R.id.call_answer).setOnClickListener { answer() }
        findViewById<ImageButton>(R.id.call_hang_up).setOnClickListener { calls.hangUp() }
        findViewById<ImageButton>(R.id.call_mute).setOnClickListener { calls.toggleMute() }
        findViewById<ImageButton>(R.id.call_speaker).setOnClickListener { calls.toggleSpeaker() }
        findViewById<ImageButton>(R.id.call_record).setOnClickListener {
            if (!calls.toggleRecording()) Toast.makeText(this, R.string.call_record_old_partner, Toast.LENGTH_LONG).show()
        }
        findViewById<View>(R.id.call_choice_redial).setOnClickListener {
            if (calls.state.value.later > 0) startLater() else askRedial()
        }
        mapOf(R.id.call_later_10 to 10, R.id.call_later_30 to 30, R.id.call_later_60 to 60).forEach { (id, minutes) ->
            findViewById<View>(id).setOnClickListener { calls.askLater(minutes) }
        }
        findViewById<View>(R.id.call_choice_write).setOnClickListener { writeMessage() }
        // Hidden also in the DEBUG version, until the coloured strip is pressed for long
        if (BuildConfig.DEBUG) findViewById<View>(R.id.call_quality).apply {
            setOnLongClickListener {
                calls.slowNetwork.toggle()
                showStatus(calls.state.value)
                true
            }
            setOnClickListener {
                if (calls.slowNetwork.isTesting) calls.slowNetwork.next()
                showStatus(calls.state.value)
            }
        }
        findViewById<View>(R.id.call_voice_message).setOnClickListener { sendVoiceMessage() }
        findViewById<View>(R.id.call_choice_close).setOnClickListener { calls.endSeen() }

        val power = getSystemService(POWER_SERVICE) as PowerManager
        if (power.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK)) {
            proximityLock = power.newWakeLock(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK, "nook:ear")
        }

        scope.launch { calls.state.collect { show(it) } }
        scope.launch { calls.speaker.collect { show(calls.state.value) } }
        scope.launch {
            while (isActive) {
                delay(1_000)
                if (calls.state.value.phase == CallPhase.ACTIVE) {
                    showStatus(calls.state.value)
                    // Talking is not inactivity: no app lock in the middle of a call
                    if (visible) AppLockManager.getInstance(this@CallActivity).resetInactivityTimer()
                }
            }
        }
        if (savedInstanceState == null) answerIfAsked(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        answerIfAsked(intent)
    }

    override fun onStart() {
        super.onStart()
        visible = true
        val state = calls.state.value
        if (!state.away || state.phase != CallPhase.ACTIVE) calls.ringingShown()
        // NooK is calling by itself, and the user has opened this screen: he is here
        if (state.away && state.phase != CallPhase.ACTIVE) calls.present()
        updateProximity(state)
    }

    override fun onStop() {
        visible = false
        updateProximity(calls.state.value)
        super.onStop()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun answerIfAsked(intent: Intent) {
        if (intent.getBooleanExtra(EXTRA_ANSWER, false)) answer()
    }

    // ---------- nobody has answered ----------

    /** The partner has said when: nothing more to ask */
    private fun startLater() {
        val time = calls.timeIn(calls.state.value.later)
        calls.startLater()
        Toast.makeText(this, getString(R.string.later_started, time), Toast.LENGTH_LONG).show()
        calls.endSeen()
    }

    private fun askRedial() {
        calls.keepEnd()
        val panel = layoutInflater.inflate(R.layout.dialog_redial, null)
        val minutes = listOf(1, 2, 5, 10)
        val times = listOf(1, 2, 3, 5)
        fun spinner(id: Int, values: List<Int>, first: Int) = panel.findViewById<Spinner>(id).apply {
            adapter = ArrayAdapter(this@CallActivity, android.R.layout.simple_spinner_item, values).apply {
                setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            }
            setSelection(values.indexOf(first))
        }
        val minutesView = spinner(R.id.redial_minutes, minutes, 5)
        val timesView = spinner(R.id.redial_times, times, 3)
        AlertDialog.Builder(this)
            .setTitle(R.string.redial_title)
            .setView(panel)
            .setPositiveButton(R.string.redial_start) { _, _ ->
                val every = minutes[minutesView.selectedItemPosition]
                calls.startRedial(every, times[timesView.selectedItemPosition])
                Toast.makeText(this, resources.getQuantityString(R.plurals.redial_started, every, every), Toast.LENGTH_LONG).show()
                calls.endSeen()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** Opens the chat with a text that can still be changed: nothing is sent by itself */
    private fun writeMessage() {
        startActivity(Intent(this, ChatActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .putExtra("phone_number", calls.state.value.phone)
            .putExtra(ChatActivity.EXTRA_DRAFT, getString(R.string.call_draft)))
        calls.endSeen()
        finish()
    }

    /** Better a message that arrives complete than a call that nobody understands */
    private fun sendVoiceMessage() {
        val phone = calls.state.value.phone
        calls.hangUp()
        startActivity(Intent(this, ChatActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .putExtra("phone_number", phone)
            .putExtra(ChatActivity.EXTRA_VOICE, true))
        finish()
    }

    private fun answer() {
        if (calls.state.value.away) {
            calls.present()
            return
        }
        if (calls.state.value.phase != CallPhase.RINGING) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            acceptNow()
        } else {
            microphonePermission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    /** Called by SMS: goes also to the chat of the partner, under this screen */
    private fun acceptNow() {
        val state = calls.state.value
        if (state.phase != CallPhase.RINGING) return
        calls.accept()
        // If NooK is locked with a password we only talk: the messages stay closed
        if (!state.bySms || AppLockManager.getInstance(this).isAppCurrentlyLocked()) return
        startActivities(arrayOf(
            Intent(this, ChatActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                .putExtra("phone_number", state.phone),
            Intent(this, CallActivity::class.java)
        ))
        finish()
    }

    private fun show(state: CallState) {
        if (state.phase == CallPhase.IDLE) {
            // Just opened for an own call: the engine starts in a moment
            if (shownPhone.isNotEmpty()) finish() else scope.launch {
                delay(1_500)
                if (calls.state.value.phase == CallPhase.IDLE) finish()
            }
            return
        }
        showName(state.phone)
        showStatus(state)

        val talking = state.phase == CallPhase.ACTIVE
        val askNow = calls.canWrite(state)
        setVisible(R.id.call_choices, askNow)
        val isLater = askNow && state.later > 0
        setVisible(R.id.call_choice_redial, calls.canRedial(state) || isLater)
        findViewById<TextView>(R.id.call_choice_redial).text =
            if (isLater) resources.getQuantityString(R.plurals.later_button, state.later, state.later)
            else getString(R.string.redial_button)
        setVisible(R.id.call_voice_message, talking && !state.away && state.isHopeless)
        setVisible(R.id.call_later_box, state.phase == CallPhase.RINGING)
        setVisible(R.id.call_answer_box, state.phase == CallPhase.RINGING || state.away && talking)
        setVisible(R.id.call_hang_up_box, state.phase != CallPhase.ENDED)
        setVisible(R.id.call_mute_box, talking && !state.away)
        setVisible(R.id.call_speaker_box, talking && !state.away)
        setVisible(R.id.call_record_box, talking && !state.away)
        findViewById<View>(R.id.call_record).isActivated = state.recording
        findViewById<TextView>(R.id.call_hang_up_label).setText(
            if (state.phase == CallPhase.RINGING) R.string.call_reject else R.string.call_hang_up)
        findViewById<View>(R.id.call_mute).isActivated = state.muted
        findViewById<View>(R.id.call_speaker).isActivated = calls.speaker.value
        updateProximity(state)
    }

    private fun setVisible(id: Int, visible: Boolean) {
        findViewById<View>(id).visibility = if (visible) View.VISIBLE else View.GONE
    }

    private fun showStatus(state: CallState) {
        findViewById<TextView>(R.id.call_status).text = when (state.phase) {
            CallPhase.INVITING -> getString(R.string.call_inviting)
            CallPhase.ANSWERING, CallPhase.CONNECTING -> getString(R.string.call_connecting)
            CallPhase.CALLING -> getString(R.string.call_calling)
            CallPhase.RINGING -> getString(R.string.call_incoming)
            CallPhase.ACTIVE -> {
                val seconds = (CallEngine.now() - state.activeSince) / 1_000
                val time = String.format(Locale.ROOT, "%02d:%02d", seconds / 60, seconds % 60)
                val recording = when {
                    state.recording && state.partnerRecording -> R.string.call_recording_both
                    state.recording -> R.string.call_recording
                    state.partnerRecording -> R.string.call_recording_partner
                    else -> null
                }?.let { "\n" + getString(it) }.orEmpty()
                when {
                    state.away -> getString(R.string.redial_answered)
                    state.partnerAway -> "$time\n${getString(R.string.redial_partner_away)}"
                    else -> time + recording
                }
            }
            CallPhase.ENDED ->
                if (state.later > 0 && !state.incoming) resources.getQuantityString(R.plurals.later_asked, state.later, state.later)
                else getString(endText(state.end))
            CallPhase.IDLE -> ""
        }
        showQuality(state)
    }

    /** The words say everything: the colour is only a help */
    private fun showQuality(state: CallState) {
        val view = findViewById<TextView>(R.id.call_quality)
        val isShown = state.phase == CallPhase.ACTIVE && !state.away
        view.visibility = if (isShown) View.VISIBLE else View.GONE
        if (!isShown) return

        val own = state.ownNetworkWeak
        val background: Int
        val textColor: Int
        when (state.quality) {
            Quality.GOOD -> {
                background = 0xFF2E7D32.toInt()
                textColor = Color.WHITE
                view.text = getString(if (state.voice == VoiceMode.NORMAL) R.string.call_quality_good else R.string.call_quality_saving)
            }
            Quality.WEAK -> {
                background = 0xFFFFB300.toInt()
                textColor = Color.BLACK
                view.text = getString(if (own) R.string.call_quality_weak_own else R.string.call_quality_weak) +
                    if (state.voice == VoiceMode.NORMAL) "" else "\n" + getString(R.string.call_voice_reduced)
            }
            Quality.INTERRUPTED -> {
                background = 0xFFC62828.toInt()
                textColor = Color.WHITE
                val left = (CallEngine.LOST_AFTER - (CallEngine.now() - state.silentSince)) / 1_000
                view.text = getString(
                    if (own) R.string.call_quality_interrupted_own else R.string.call_quality_interrupted,
                    left.coerceAtLeast(0).toInt())
            }
        }
        if (BuildConfig.DEBUG && calls.slowNetwork.isTesting) {
            val kilobits = calls.slowNetwork.kilobits
            view.append("\n\n🧪 TEST: " + (if (kilobits == 0) "rete vera" else "rete finta $kilobits kbit/s") + " · ${state.voice}\n" +
                calls.slowNetwork.measured().let { (rate, lost) -> "spedisco $rate kbit/s, persi $lost%" })
        }
        view.backgroundTintList = ColorStateList.valueOf(background)
        view.setTextColor(textColor)
    }

    private fun endText(end: CallEnd?): Int = when (end) {
        CallEnd.REJECTED -> R.string.call_end_rejected
        CallEnd.NO_ANSWER -> R.string.call_end_no_answer
        CallEnd.BUSY -> R.string.call_end_busy
        CallEnd.NOT_REACHABLE -> R.string.call_end_not_reachable
        CallEnd.WRONG_PASSWORD -> R.string.call_end_wrong_password
        CallEnd.NO_PASSWORD -> R.string.call_end_no_password
        CallEnd.LOST -> R.string.call_end_lost
        CallEnd.AUDIO_ERROR -> R.string.call_end_audio_error
        CallEnd.SMS_NOT_SENT -> R.string.call_end_sms_not_sent
        CallEnd.CALLER_GONE -> R.string.call_end_caller_gone
        CallEnd.AWAY -> R.string.redial_you_were_away
        CallEnd.HUNG_UP, null -> R.string.call_end_hung_up
    }

    private fun showName(phone: String) {
        if (phone == shownPhone) return
        shownPhone = phone
        val nameView = findViewById<TextView>(R.id.call_name)
        nameView.text = phone
        scope.launch {
            val name = withContext(Dispatchers.IO) {
                ChatManager(applicationContext).getConversation(phone)?.contactName
            }
            if (!name.isNullOrBlank()) nameView.text = name
        }
    }

    /** Phone at the ear: screen off, so the cheek does not press the buttons */
    private fun updateProximity(state: CallState) {
        val lock = proximityLock ?: return
        val wanted = visible && state.phase == CallPhase.ACTIVE && !state.away && !calls.speaker.value
        if (wanted && !lock.isHeld) lock.acquire(6 * 60 * 60 * 1000L)
        if (!wanted && lock.isHeld) lock.release()
    }

    @Suppress("DEPRECATION")
    private fun showOnLockedPhone() {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        }
    }
}

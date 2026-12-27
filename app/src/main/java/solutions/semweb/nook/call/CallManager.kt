package solutions.semweb.nook.call

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.text.format.DateFormat
import androidx.core.app.NotificationCompat
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import solutions.semweb.nook.ChatConversation
import solutions.semweb.nook.LogUtils
import solutions.semweb.nook.R
import solutions.semweb.nook.SharedPreferencesManager
import solutions.semweb.nook.chat.ChatManager
import solutions.semweb.nook.crypto.CryptoManager
import solutions.semweb.nook.crypto.EncryptionMapper
import solutions.semweb.nook.crypto.PasswordManager
import solutions.semweb.nook.relaying.SignalingManager
import solutions.semweb.nook.safeRun
import solutions.semweb.nook.sms.SMSSender
import java.util.Date

/** Connects the logic of the call (CallEngine) with relay, sounds, notifications and screen */
class CallManager private constructor(private val context: Context) {

    @SuppressLint("StaticFieldLeak")        // only the application context
    companion object {
        private const val TAG = "CallManager"
        const val RINGING_CHANNEL = "NooKCall_ringing"
        const val ONGOING_CHANNEL = "NooKCall_ongoing"
        private const val RINGING_NOTIFICATION = 2101
        private const val MISSED_NOTIFICATION = 2102
        const val ONGOING_NOTIFICATION = 2103
        private const val SHOW_END = 3_000L
        private const val SHOW_QUESTION = 60_000L
        private const val ENTRY_TIME = 15_000L
        private const val PARTNER_TIME = 3_000L
        private const val MIN_RING = 8_000L                 // less time than this to answer: missed
        private const val SAY_NO_TIME = 20_000L
        private const val KEEP_REQUESTS = 24 * 60 * 60 * 1000L

        @Volatile
        private var instance: CallManager? = null

        fun getInstance(context: Context): CallManager =
            instance ?: synchronized(this) {
                instance ?: CallManager(context.applicationContext).also { instance = it }
            }
    }

    private val mainScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val relay = SignalingManager.getInstance(context)
    private val sounds = CallSounds(context)
    private val notifications = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private var clearJob: Job? = null
    private var sayingNo = false

    private val _speaker = MutableStateFlow(false)
    val speaker: StateFlow<Boolean> = _speaker

    /** Does nothing in the published NooK: only the DEBUG version can switch it on */
    val slowNetwork = SlowNetwork()

    private val engine = CallEngine(
        transport = object : CallTransport {
            override fun roomId(phone: String): String? = relay.roomIdOf(phone)
            override fun isPartnerPresent(phone: String): Boolean = relay.isPeerInRoom(phone)
            override suspend fun sendCommand(phone: String, fields: Map<String, String>): Boolean =
                relay.sendCallCommand(phone, fields)
            override fun isRelaySilent(): Boolean = relay.isRelaySilent()
            override fun sendAudio(sealed: ByteArray): Boolean =
                slowNetwork.lets(sealed.size) && relay.sendCallAudio(sealed)
        },
        password = { phone -> PasswordManager.getStoredPassword(context, phone) },
        newAudio = { PhoneAudio(context) },
        log = { LogUtils.d(context, TAG, it) }
    )

    val state: StateFlow<CallState> = engine.state

    private val redialer = Redialer(mainScope, object : Redialer.Link {
        override val isInCall: Boolean get() = this@CallManager.isInCall
        override suspend fun call(phone: String): Boolean = callAgain(phone)
        override fun gaveUp(plan: RedialPlan) = showGaveUp()
    })

    /** NooK is going to call again by itself */
    val redial: StateFlow<RedialPlan?> = redialer.plan

    private val prefs = SharedPreferencesManager.getInstance(context)

    /** With "only SMS" there are no calls at all: neither out nor in */
    val isAllowed: Boolean get() = !prefs.pureSmsMode

    /** Ringing, calling or talking */
    val isInCall: Boolean
        get() = when (state.value.phase) {
            CallPhase.INVITING, CallPhase.ANSWERING,
            CallPhase.CALLING, CallPhase.RINGING, CallPhase.ACTIVE -> true
            CallPhase.CONNECTING -> !state.value.incoming
            else -> false
        }

    init {
        createChannels()
        relay.callListener = object : SignalingManager.CallListener {
            override fun onCallCommand(phone: String, json: JSONObject) {
                if (!isAllowed) return
                engine.onCommand(phone, json.keys().asSequence().associateWith { json.optString(it) })
            }
            override fun onCallAudio(phone: String, data: ByteArray) = engine.onAudio(data)
        }
        mainScope.launch {
            redialer.plan.collect { plan ->
                // Waiting: another text in the notification. Finished: nothing to keep any more.
                if (!isInCall) if (plan != null) CallService.start(context) else CallService.stop(context)
            }
        }
        mainScope.launch {
            var previous = CallState()
            engine.state.collect { now ->
                if (now.phase == CallPhase.ENDED || now.phase == CallPhase.IDLE) slowNetwork.reset()
                if (now.phase != previous.phase) onPhase(now, previous)
                else if (previous.away && !now.away) onPresent(now)
                previous = now
            }
        }
    }

    // ---------- what the user does ----------

    /** Permission for the microphone needed. The app must be visible. */
    fun call(phone: String) {
        if (!isAllowed || isInCall) return
        stopRedial()
        clearJob?.cancel()
        _speaker.value = false
        relay.holdForCall(true, phone)
        engine.call(phone)
    }

    /**
     * The partner is not in the relay: an SMS makes his phone ring, then we wait for him.
     * Same conditions as call(), and the chat must use SiSa.
     */
    fun callBySms(conversation: ChatConversation) {
        if (!isAllowed || isInCall) return
        stopRedial()
        clearJob?.cancel()
        _speaker.value = false
        relay.holdForCall(true, conversation.phoneNumber)
        ringBySms(conversation, away = false)
    }

    private fun ringBySms(conversation: ChatConversation, away: Boolean) {
        engine.callBySms(conversation.phoneNumber, away) {
            try {
                val sms = ChatManager(context).encEncodeMessage(
                    context, CallSms.create(System.currentTimeMillis()), EncryptionMapper.ENCRYPTION_SISA,
                    conversation.encoding, conversation.encodingPassword, conversation.phoneNumber)
                SMSSender.sendSms(context, conversation.phoneNumber, sms)
                true
            } catch (e: IllegalStateException) {
                LogUtils.e(context, TAG, "Call SMS not encrypted, not sent")
                false
            }
        }
    }

    /**
     * Looks at every message received.
     * @return true if it was the SMS of a call: it is not a message to show.
     */
    fun handleIncoming(text: String, verifiedBySisa: Boolean, phone: String): Boolean {
        val request = CallSms.parse(text) ?: return false
        if (!verifiedBySisa) return false
        val now = System.currentTimeMillis()
        // The search for lost SMS finds the old ones again
        if (!isNew(request.id, now)) return true
        if (!isAllowed) return true

        val remaining = request.remaining(now)
        when {
            remaining < MIN_RING || isInCall -> {
                // Older ones have been forgotten by isNew(), and would come again
                if (now - request.sentAt < 30 * KEEP_REQUESTS) {
                    CallLog.write(context, phone, CallLog.Kind.MISSED, at = minOf(request.sentAt, now))
                }
                if (now - request.sentAt < KEEP_REQUESTS) showMissed()
            }
            else -> engine.ringBySms(phone, remaining)
        }
        return true
    }

    @Synchronized
    private fun isNew(id: String, now: Long): Boolean {
        val store = context.getSharedPreferences("call_requests", Context.MODE_PRIVATE)
        if (store.contains(id)) return false
        val edit = store.edit().putLong(id, now)
        store.all.forEach { (old, time) -> if (time !is Long || now - time > 30 * KEEP_REQUESTS) edit.remove(old) }
        edit.apply()
        return true
    }

    /** Permission for the microphone needed. The app must be visible. */
    fun accept() {
        if (state.value.phase != CallPhase.RINGING) return
        _speaker.value = false
        CallService.start(context)
        sounds.stopTones()
        sounds.enterCall(speaker = false)
        if (state.value.bySms) openRoom(state.value.phone)
        engine.accept()
    }

    fun hangUp() = end(later = 0)

    /** Not now: the partner is asked to call again in so many minutes. Only while ringing. */
    fun askLater(minutes: Int) = end(minutes)

    private fun end(later: Int) {
        stopRedial()
        val now = state.value
        engine.hangUp(later)
        if (now.phase == CallPhase.RINGING && now.bySms) sayNo(now.phone)
    }

    /** The answer "no" goes through the relay, without another SMS: we enter just for this */
    private fun sayNo(phone: String) {
        if (!isAllowed) return
        sayingNo = true
        openRoom(phone)
        mainScope.launch {
            withTimeoutOrNull(SAY_NO_TIME) { while (engine.isAnswerPending) delay(200) }
            delay(1_500)            // the message is leaving
            sayingNo = false
            if (!isInCall) relay.holdForCall(false)
        }
    }

    // ---------- calling again ----------

    /** Nobody has answered. The app must be visible. */
    fun startRedial(minutes: Int, times: Int) {
        val now = state.value
        if (!isAllowed || !canRedial(now)) return
        CallService.start(context)
        redialer.start(now.phone, minutes, times)
    }

    /** The partner has asked to be called again: we do it, once */
    fun startLater() {
        val now = state.value
        if (!isAllowed || now.phase != CallPhase.ENDED || now.later <= 0) return
        CallService.start(context)
        redialer.start(now.phone, now.later, times = 1)
    }

    /** The time in so many minutes, as the phone writes it */
    fun timeIn(minutes: Int): String =
        DateFormat.getTimeFormat(context).format(Date(System.currentTimeMillis() + minutes * 60_000L))

    fun canRedial(state: CallState): Boolean =
        state.phase == CallPhase.ENDED && !state.incoming && state.activeSince == 0L && Redialer.isUnanswered(state.end)

    fun canWrite(state: CallState): Boolean = canRedial(state) ||
            state.phase == CallPhase.ENDED && !state.incoming && state.end == CallEnd.REJECTED

    /** The end is on the screen with the question what to do: it does not wait any longer */
    fun keepEnd() {
        clearJob?.cancel()
    }

    /** Back to nothing */
    fun endSeen() {
        clearJob?.cancel()
        engine.clear()
    }

    /** The user is at the phone, after a call that NooK has made by itself */
    fun present() = engine.present()

    private var entering = false        // for the next attempt we are entering the relay

    private fun stopRedial() {
        redialer.cancel()
        if (entering && !isInCall) relay.holdForCall(false)
        entering = false
    }

    private suspend fun callAgain(phone: String): Boolean {
        if (!isAllowed) return false
        val chat = withContext(Dispatchers.IO) { ChatManager(context).getConversation(phone) } ?: return false
        clearJob?.cancel()
        _speaker.value = false
        entering = true
        openRoom(phone)
        // The partner is seen a moment after our own entry
        withTimeoutOrNull(ENTRY_TIME) {
            while (relay.isRelaySilent()) delay(200)
            withTimeoutOrNull(PARTNER_TIME) { while (!relay.isPeerInRoom(phone)) delay(100) }
        }
        entering = false
        val started = when {
            isInCall -> false                       // he has just called us
            relay.isPeerInRoom(phone) -> {
                engine.call(phone, away = true)
                true
            }
            relay.isRelaySilent() || chat.encryptionScheme != EncryptionMapper.ENCRYPTION_SCHEME_SISA -> false
            else -> {
                ringBySms(chat, away = true)
                true
            }
        }
        if (!started && !isInCall) relay.holdForCall(false)
        return started
    }

    private fun openRoom(phone: String) {
        val myPhone = safeRun(TAG, context, defaultValue = "") { CryptoManager.getOwnPhoneNumber(context) }
        if (myPhone.isNotEmpty()) relay.openRoomForCall(myPhone, phone)
    }

    fun toggleMute() = engine.setMuted(!state.value.muted)

    private var recorder: CallRecorder? = null      // only on the main thread

    /** @return false if the NooK of the partner is too old to show it */
    fun toggleRecording(): Boolean {
        val now = state.value
        if (recorder != null) {
            engine.record(null)
            keepRecording(now.phone)
        } else if (now.phase == CallPhase.ACTIVE) {
            if (!now.partnerShowsRecording) return false
            recorder = CallRecorder(context).also { engine.record(it) }
        }
        return true
    }

    /** It becomes a voice message in the chat */
    private fun keepRecording(phone: String) {
        val finished = recorder ?: return
        recorder = null
        mainScope.launch {
            val isKept = withContext(Dispatchers.IO) { RecordedCalls.keep(context, phone, finished) }
            Toast.makeText(context, if (isKept) R.string.call_record_kept else R.string.call_record_failed, Toast.LENGTH_LONG).show()
        }
    }

    fun toggleSpeaker() {
        _speaker.value = !_speaker.value
        if (isInCall) sounds.setSpeaker(_speaker.value)
    }

    /** The screen is in front: the notification is not needed */
    fun ringingShown() = notifications.cancel(RINGING_NOTIFICATION)

    // ---------- what happens ----------

    private fun writeLog(now: CallState, previous: CallState) {
        val phone = now.phone.ifEmpty { previous.phone }
        if (phone.isEmpty()) return
        val kind = CallLog.kindOf(previous.phase, now) ?: return
        val seconds = if (now.activeSince > 0) (CallEngine.now() - now.activeSince) / 1_000 else 0
        val detail = if (now.later > 0) timeIn(now.later) else CallLog.duration(seconds)
        CallLog.write(context, phone, kind, detail, System.currentTimeMillis() - seconds * 1_000)
    }

    /** NooK had called by itself, now the user is here: from now on a normal call */
    private fun onPresent(now: CallState) {
        notifications.cancel(RINGING_NOTIFICATION)
        sounds.stopTones()
        if (!isInCall) return
        sounds.enterCall(_speaker.value)
        if (now.phase == CallPhase.CALLING) sounds.ringback()
    }

    private fun onPhase(now: CallState, previous: CallState) {
        LogUtils.d(context, TAG, "📞 ${previous.phase} -> ${now.phase} ${now.end ?: ""}")
        if (now.phase != CallPhase.RINGING) notifications.cancel(RINGING_NOTIFICATION)
        if (now.phase != CallPhase.ACTIVE) keepRecording(previous.phone)
        if (now.phase != CallPhase.ENDED && now.phase != CallPhase.IDLE) {
            clearJob?.cancel()
            // Ringing because of an SMS: the room of the chat on the screen stays open
            if (!now.bySms) relay.holdForCall(true, now.phone)
        }

        if (now.phase == CallPhase.ENDED || now.phase == CallPhase.IDLE && previous.phase != CallPhase.ENDED) {
            writeLog(now, previous)
        }

        when (now.phase) {
            CallPhase.INVITING -> CallService.start(context)
            CallPhase.ANSWERING -> Unit
            CallPhase.CONNECTING -> if (!now.incoming) {
                CallService.start(context)
                if (!now.away) sounds.enterCall(_speaker.value)
            }
            CallPhase.CALLING -> if (!now.away) sounds.ringback()
            CallPhase.RINGING -> {
                CallService.startRinging(context)
                sounds.ring()
                showRinging()
            }
            CallPhase.ACTIVE -> {
                sounds.stopTones()
                if (now.away) {
                    sounds.ring()                   // the partner has answered: the user must come
                    showRinging(answered = true)
                } else {
                    if (now.phone.digits() == redial.value?.phone?.digits()) redialer.cancel()     // we have met
                    sounds.enterCall(_speaker.value)
                }
            }
            CallPhase.ENDED -> {
                redialer.onEnd(now.end, now.later)
                release()
                if (!now.away && (now.end != CallEnd.HUNG_UP || previous.phase == CallPhase.ACTIVE)) sounds.ended()
                if (now.incoming && now.end == CallEnd.NO_ANSWER) showMissed()
                clearJob = mainScope.launch {
                    delay(if (canWrite(now) && redial.value == null) SHOW_QUESTION else SHOW_END)
                    sounds.stopTones()
                    engine.clear()
                }
            }
            CallPhase.IDLE -> release()
        }
    }

    private fun release() {
        sounds.stopTones()
        sounds.leaveCall()
        if (redial.value == null) CallService.stop(context) else CallService.start(context)
        if (!sayingNo) relay.holdForCall(false)
    }

    private fun String.digits() = filter { it.isDigit() }

    // ---------- notifications: never the name of the partner, they can be read on a locked phone ----------

    private fun createChannels() {
        notifications.createNotificationChannel(NotificationChannel(
            RINGING_CHANNEL, context.getString(R.string.call_channel_ringing), NotificationManager.IMPORTANCE_HIGH
        ).apply {
            setSound(null, null)            // the ringtone comes from CallSounds
            enableVibration(false)
        })
        notifications.createNotificationChannel(NotificationChannel(
            ONGOING_CHANNEL, context.getString(R.string.call_channel_ongoing), NotificationManager.IMPORTANCE_LOW))
    }

    private fun screenIntent(request: Int, answer: Boolean): PendingIntent = PendingIntent.getActivity(
        context, request, CallActivity.intent(context, answer),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    private fun hangUpIntent(): PendingIntent = PendingIntent.getBroadcast(
        context, 3, Intent(context, CallHangUpReceiver::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    /** @param answered not a call of the partner, but his answer to a call that NooK has made by itself */
    private fun showRinging(answered: Boolean = false) {
        val screen = screenIntent(1, answer = false)
        notifications.notify(RINGING_NOTIFICATION, NotificationCompat.Builder(context, RINGING_CHANNEL)
            .setSmallIcon(R.drawable.ic_call)
            .setContentTitle(context.getString(if (answered) R.string.redial_answered else R.string.call_incoming))
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setOngoing(true)
            .setContentIntent(screen)
            .setFullScreenIntent(screen, true)
            .addAction(R.drawable.ic_call_end, context.getString(if (answered) R.string.call_hang_up else R.string.call_reject), hangUpIntent())
            .addAction(R.drawable.ic_call, context.getString(R.string.call_answer), screenIntent(2, answer = true))
            .build())
        // Works only if NooK is visible: otherwise there is the notification
        context.startActivity(CallActivity.intent(context, answer = false))
    }

    private fun showGaveUp() = showNote(R.string.redial_gave_up)

    private fun showMissed() = showNote(R.string.call_missed)

    private fun showNote(text: Int) {
        notifications.notify(MISSED_NOTIFICATION, NotificationCompat.Builder(context, RINGING_CHANNEL)
            .setSmallIcon(R.drawable.ic_call)
            .setContentTitle(context.getString(text))
            .setCategory(NotificationCompat.CATEGORY_MISSED_CALL)
            .setAutoCancel(true)
            .setContentIntent(openNook())
            .build())
    }

    private fun openNook(): PendingIntent = PendingIntent.getActivity(
        context, 4, context.packageManager.getLaunchIntentForPackage(context.packageName) ?: Intent(),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    fun ongoingNotification(): Notification {
        val plan = redial.value
        return if (plan != null && plan.nextAt > 0 && !isInCall) waitingNotification(plan) else callNotification()
    }

    private fun waitingNotification(plan: RedialPlan) = NotificationCompat.Builder(context, ONGOING_CHANNEL)
        .setSmallIcon(R.drawable.ic_call)
        .setContentTitle(context.getString(R.string.redial_waiting,
            DateFormat.getTimeFormat(context).format(Date(plan.nextAt)), plan.done + 1, plan.times))
        .setOngoing(true)
        .setContentIntent(openNook())
        .addAction(R.drawable.ic_call_end, context.getString(R.string.cancel), hangUpIntent())
        .build()

    private fun callNotification() = NotificationCompat.Builder(context, ONGOING_CHANNEL)
        .setSmallIcon(R.drawable.ic_call)
        .setContentTitle(context.getString(
            if (state.value.phase == CallPhase.RINGING) R.string.call_incoming else R.string.call_ongoing))
        .setCategory(NotificationCompat.CATEGORY_CALL)
        .setOngoing(true)
        .setContentIntent(screenIntent(1, answer = false))
        .addAction(R.drawable.ic_call_end, context.getString(R.string.call_hang_up), hangUpIntent())
        .build()
}

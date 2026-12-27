package solutions.semweb.nook.escort

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import solutions.semweb.nook.ChatMessage
import solutions.semweb.nook.Constants
import solutions.semweb.nook.LogUtils
import solutions.semweb.nook.R
import solutions.semweb.nook.chat.ChatManager
import solutions.semweb.nook.chat.ChatMessageView
import solutions.semweb.nook.chat.PositionText
import solutions.semweb.nook.crypto.AppCryptoManager
import solutions.semweb.nook.data.database.DatabaseActor
import solutions.semweb.nook.safeRun
import solutions.semweb.nook.safeRunSuspend

/** Connects Escort with Android and with the chats */
class EscortManager private constructor(private val context: Context) {

    companion object {
        private const val TAG = "EscortManager"
        private const val KEY_TRIPS = "trips"
        private const val SEEN_MS = 2 * 24 * 60 * 60_000L

        @Volatile private var instance: EscortManager? = null

        fun getInstance(context: Context): EscortManager = instance ?: synchronized(this) {
            instance ?: EscortManager(context.applicationContext).also { instance = it }
        }
    }

    private val store = context.getSharedPreferences("escort", Context.MODE_PRIVATE)
    private val seen = context.getSharedPreferences("escort_seen", Context.MODE_PRIVATE)
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val chats: ChatManager by lazy { ChatManager.getInstance(context) }
    private val names = HashMap<String, String>()

    /** True only while a journey begins, or NooK has just come to the screen */
    @Volatile private var isOnScreen = false

    /** Why the last message has not left */
    @Volatile private var problem = ""

    val escort = Escort(AppLink(), scope)

    fun nameOf(phone: String): String = synchronized(names) {
        names.getOrPut(phone) { chats.getConversation(phone)?.contactName?.takeIf { it.isNotBlank() } ?: phone }
    }

    /** NooK is on the screen: if Android has stopped the service, now it can begin again */
    fun onScreen() {
        safeRun(TAG, context) {
            isOnScreen = true
            escort.wakeUp()
            isOnScreen = false
        }
    }

    /** @return null if it has begun; otherwise the technical reason, empty if there is simply no way to the partner */
    suspend fun begin(phone: String, minutes: Int): String? {
        isOnScreen = true
        problem = ""
        try {
            return if (escort.begin(phone, minutes)) null else problem
        } catch (e: RuntimeException) {
            LogUtils.e(context, TAG, "Not begun", e)
            return e.toString()
        } finally {
            isOnScreen = false
        }
    }

    /**
     * @return null if the message is something else; an empty text if there is nothing to show;
     *         otherwise the text for the chat, instead of what has been received
     */
    fun handleIncoming(text: String, verifiedBySisa: Boolean, phone: String): String? {
        if (!EscortSms.isOne(text)) return null
        if (!verifiedBySisa || !isNew(phone, text)) return ""
        val position = escort.onMessage(phone, EscortSms.parse(text) ?: return "") ?: return ""
        val message = textOf(position, phone)
        if (position.why != Why.ASKED) {
            EscortNotifier.show(context, phone, context.getString(R.string.escort_title), message.substringBefore("\n\n"), isAlarm = true)
        }
        return message
    }

    /** The search for lost SMS finds the old ones again */
    private fun isNew(phone: String, text: String): Boolean = synchronized(seen) {
        val key = Integer.toHexString(phone.hashCode()) + Integer.toHexString(text.hashCode()) + text.length
        if (seen.contains(key)) return false
        val now = System.currentTimeMillis()
        val edit = seen.edit().putLong(key, now)
        seen.all.forEach { (old, time) -> if (time !is Long || now - time > SEEN_MS) edit.remove(old) }
        edit.apply()
        true
    }

    private fun textOf(position: EscortSms.Position, phone: String): String {
        val reason = when (position.why) {
            Why.ASKED -> null
            Why.BATTERY -> context.getString(R.string.escort_why_battery, nameOf(phone))
            Why.NO_ANSWER -> context.getString(R.string.escort_why_silent, nameOf(phone))
        }
        val fix = position.fix
        val where = if (fix == null) context.getString(R.string.escort_not_found, EscortNotifier.timeOf(context, position.at))
            else context.getString(R.string.escort_position_at, EscortNotifier.timeOf(context, fix.time))
        val title = listOfNotNull(reason, where).joinToString("\n")
        return if (fix == null) title else PositionText.complete(title, fix.latitude, fix.longitude)
    }

    private inner class AppLink : Escort.Link {

        /** Who accompanies whom is nobody's business: encrypted like the messages */
        override fun load(): List<Trip> = safeRun(TAG, context, defaultValue = emptyList()) {
            val text = store.getString(KEY_TRIPS, null) ?: return@safeRun emptyList()
            AppCryptoManager.initializeSync(context)
            try {
                val list = JSONArray(AppCryptoManager.decrypt64Value(text))
                (0 until list.length()).map { tripOf(list.getJSONObject(it)) }
            } catch (e: JSONException) {
                LogUtils.w(context, TAG, "Journeys not readable: ${e.message}")
                emptyList()
            }
        }

        private fun tripOf(json: JSONObject) = Trip(
            phone = json.getString("phone"),
            isMine = json.getBoolean("mine"),
            id = json.getLong("id"),
            end = json.getLong("end"),
            stage = Trip.Stage.values()[json.getInt("stage")],
            isKnown = json.getBoolean("known"),
            ringingSince = json.getLong("ringing"),
            askedAt = json.getLong("asked"),
            answeredAt = json.getLong("answered"),
            isBatteryTold = json.getBoolean("battery")
        )

        override fun save(trips: List<Trip>) {
            safeRun(TAG, context) {
                if (trips.isEmpty()) {
                    store.edit().remove(KEY_TRIPS).apply()
                    return@safeRun
                }
                val list = JSONArray()
                for (trip in trips) list.put(JSONObject()
                    .put("phone", trip.phone).put("mine", trip.isMine).put("id", trip.id).put("end", trip.end)
                    .put("stage", trip.stage.ordinal).put("known", trip.isKnown).put("ringing", trip.ringingSince)
                    .put("asked", trip.askedAt).put("answered", trip.answeredAt).put("battery", trip.isBatteryTold))
                AppCryptoManager.initializeSync(context)
                store.edit().putString(KEY_TRIPS, AppCryptoManager.encrypt64Value(list.toString())).commit()
            }
        }

        override suspend fun send(phone: String, message: EscortSms): Boolean {
            var isSent = false
            safeRunSuspend(TAG, context, onError = { e: Exception -> problem = e.toString() }) {
                isSent = chats.sendHiddenMessage(phone, message.text())
            }
            return isSent
        }

        override suspend fun findPosition(): Fix? {
            var fix: Fix? = null
            safeRunSuspend(TAG, context) { fix = PositionFinder.find(context) }
            return fix
        }

        override fun note(phone: String, note: Escort.Note, trip: Trip) {
            val name = nameOf(phone)
            val end = EscortNotifier.timeOf(context, trip.end)
            val (sign, text) = when (note) {
                Escort.Note.I_BEGIN -> "🧭" to context.getString(R.string.escort_note_i_begin, name, end)
                Escort.Note.I_MOVE_END -> "🧭" to context.getString(R.string.escort_note_i_move_end, end)
                Escort.Note.POSITION_SENT -> "📍" to context.getString(R.string.escort_note_sent, name)
                Escort.Note.POSITION_NOT_SENT -> "⚠️" to context.getString(R.string.escort_note_not_sent, name)
                Escort.Note.I_AM_SILENT -> "⚠️" to context.getString(R.string.escort_note_i_am_silent, name)
                Escort.Note.BATTERY_TOLD -> "🔋" to context.getString(R.string.escort_note_battery, name)
                Escort.Note.I_ARRIVED -> "✅" to context.getString(R.string.escort_note_i_arrived, name)
                Escort.Note.I_STOP -> "⏹" to context.getString(R.string.escort_note_i_stop, name)
                Escort.Note.MINE_FORGOTTEN -> "⏹" to context.getString(R.string.escort_note_forgotten, name)
                Escort.Note.HE_BEGINS -> "🧭" to context.getString(R.string.escort_note_he_begins, name, end)
                Escort.Note.HE_MOVES_END -> "🧭" to context.getString(R.string.escort_note_he_moves_end, name, end)
                Escort.Note.HE_ARRIVED -> "✅" to context.getString(R.string.escort_note_he_arrived, name)
                Escort.Note.HE_STOPS -> "⏹" to context.getString(R.string.escort_note_he_stops, name)
                Escort.Note.HE_IS_MISSING -> "⚠️" to context.getString(R.string.escort_note_missing, name, end)
                Escort.Note.ALL_RIGHT -> return
            }
            val isNews = !trip.isMine
            write(phone, name, sign, text, isNews)
            // For the alarm there is another one
            if (isNews && note != Escort.Note.HE_IS_MISSING) {
                EscortNotifier.show(context, phone, context.getString(R.string.escort_title), "$sign $text", isAlarm = false)
            }
        }

        /** Stays on this phone: nothing is sent */
        private fun write(phone: String, name: String, sign: String, text: String, isNews: Boolean) {
            val time = System.currentTimeMillis()
            scope.launch {
                safeRunSuspend(TAG, context) {
                    val chat = chats.getConversation(phone) ?: return@safeRunSuspend
                    DatabaseActor.getInstance(context).addMessageToConversation(chat.phoneNumber, ChatMessage(
                        conversationId = chat.id, text = text, sender = chat.phoneNumber, senderName = name, timestamp = time,
                        isOutgoing = !isNews, isSent = true, metadata = mapOf(ChatMessageView.KEY_LINE to sign)))
                    context.sendBroadcast(Intent("${Constants.mainpackage}.CHAT_UPDATED").setPackage(context.packageName))
                }
            }
        }

        override fun alarm(phone: String, note: Escort.Note, trip: Trip) {
            val name = nameOf(phone)
            when (note) {
                Escort.Note.ALL_RIGHT -> EscortNotifier.show(context, phone, context.getString(R.string.escort_all_right),
                    context.getString(R.string.escort_all_right_text, name), isAlarm = true, withButtons = true)
                Escort.Note.I_AM_SILENT -> EscortNotifier.show(context, phone, context.getString(R.string.escort_all_right),
                    context.getString(R.string.escort_note_i_am_silent, name), isAlarm = true, withButtons = true)
                else -> EscortNotifier.show(context, phone, context.getString(R.string.escort_missing_title, name),
                    context.getString(R.string.escort_note_missing, name, EscortNotifier.timeOf(context, trip.end)), isAlarm = true)
            }
        }

        override fun calmDown(phone: String) = EscortNotifier.cancel(context, phone)

        override fun wakeAt(time: Long?) {
            safeRun(TAG, context) {
                val alarms = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
                val tick = PendingIntent.getBroadcast(context, 0,
                    Intent(context, EscortReceiver::class.java).setAction(EscortReceiver.TICK),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                when {
                    time == null -> alarms.cancel(tick)
                    // Without the permission it can come some minutes later
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !alarms.canScheduleExactAlarms() ->
                        alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, time, tick)
                    else -> alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, time, tick)
                }
            }
        }

        override fun keepAlive(mine: List<Trip>) = EscortService.update(context, mine.isNotEmpty(), isOnScreen)
    }
}

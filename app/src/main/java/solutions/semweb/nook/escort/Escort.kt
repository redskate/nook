package solutions.semweb.nook.escort

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * One journey, on one of the two phones.
 * @param isMine this phone is accompanied; otherwise its user accompanies the partner
 */
data class Trip(
    val phone: String,
    val isMine: Boolean,
    val id: Long,
    val end: Long,
    val stage: Stage = Stage.ON,
    /** Mine: the phone of the partner has confirmed */
    val isKnown: Boolean = false,
    /** Mine: since when the user is asked whether everything is all right */
    val ringingSince: Long = 0,
    /** The last question of the one who accompanies */
    val askedAt: Long = 0,
    /** The last position that answered a question */
    val answeredAt: Long = 0,
    val isBatteryTold: Boolean = false
) {
    enum class Stage { ON, RINGING, RINGING_AGAIN, ALARM }
}

/**
 * "Accompany me": A begins, for a certain time. B may ask where A is, and the phone of A answers by itself.
 * If the time is over and A does not say that he has arrived, his phone asks him, and after five minutes tells B
 * the position. The phone of B knows the time too: it raises the alarm also if the phone of A is dead.
 *
 * Only A can begin, everything B asks is visible to A, and A can stop at any moment.
 */
class Escort(
    private val link: Link,
    private val scope: CoroutineScope,
    private val now: () -> Long = System::currentTimeMillis
) {
    /** The rest of NooK, as seen from here */
    interface Link {
        fun load(): List<Trip>
        fun save(trips: List<Trip>)
        /** @return false if there is no way: neither the relay nor a SIM */
        suspend fun send(phone: String, message: EscortSms): Boolean
        /** Takes its time. Null if nothing at all is known. */
        suspend fun findPosition(): Fix?
        /** A line in the chat */
        fun note(phone: String, note: Note, trip: Trip)
        /** The user must react now, also if NooK is not on the screen */
        fun alarm(phone: String, note: Note, trip: Trip)
        /** The alarm is over */
        fun calmDown(phone: String)
        /** tick() must be called then. Null: not any more. */
        fun wakeAt(time: Long?)
        /** As long as there is a journey of this phone it must stay awake enough to answer */
        fun keepAlive(mine: List<Trip>)
    }

    enum class Note {
        I_BEGIN, I_MOVE_END, POSITION_SENT, POSITION_NOT_SENT, ALL_RIGHT, I_AM_SILENT, BATTERY_TOLD, I_ARRIVED, I_STOP, MINE_FORGOTTEN,
        HE_BEGINS, HE_MOVES_END, HE_ARRIVED, HE_STOPS, HE_IS_MISSING
    }

    enum class Ask { SENT, TOO_EARLY, NO_WAY, NOT_NOW }

    companion object {
        const val MINUTE = 60_000L
        private const val RING_AGAIN = 3 * MINUTE
        const val PATIENCE = 5 * MINUTE
        /** The phone of A is first: with a dead phone, B knows it a little later */
        private const val PARTNER_PATIENCE = PATIENCE + 2 * MINUTE
        private const val FORGET = 12 * 60 * MINUTE
        const val BETWEEN_QUESTIONS = MINUTE
        private const val QUESTION_VALID = 15 * MINUTE
        private const val OLD = 24 * 60 * MINUTE
    }

    private val _trips = MutableStateFlow(link.load())
    val trips: StateFlow<List<Trip>> = _trips

    fun mine(phone: String): Trip? = _trips.value.firstOrNull { it.isMine && it.phone == phone }
    fun his(phone: String): Trip? = _trips.value.firstOrNull { !it.isMine && it.phone == phone }

    /** To be called when NooK starts, also after a restart of the phone */
    fun wakeUp() = tick()

    private fun change(old: Trip?, new: Trip?) {
        _trips.value = _trips.value.filter { it != old } + listOfNotNull(new)
        link.save(_trips.value)
        link.keepAlive(_trips.value.filter { it.isMine })
        link.wakeAt(_trips.value.minOfOrNull { dueAt(it) })
    }

    // ========== THE ONE WHO IS ACCOMPANIED ==========

    /** @return false if the partner cannot be told: then nothing begins */
    suspend fun begin(phone: String, minutes: Int): Boolean {
        val time = now()
        val trip = Trip(phone, true, time / 1000, time / 1000 * 1000 + minutes * MINUTE)
        // At once, as long as NooK is on the screen: later Android would not allow it
        synchronized(this) { change(mine(phone), trip) }
        if (!link.send(phone, EscortSms.Start(trip.id, minutes))) {
            synchronized(this) { mine(phone)?.takeIf { it.id == trip.id }?.let { change(it, null) } }
            return false
        }
        link.note(phone, Note.I_BEGIN, trip)
        // The satellites need time: the first answer will be quicker, and something is known from the beginning
        scope.launch { link.findPosition() }
        return true
    }

    /** More time, also if the end is already over */
    fun moveEnd(phone: String, minutes: Int) {
        val trip = synchronized(this) {
            val old = mine(phone) ?: return
            val total = (maxOf(old.end, now()) + minutes * MINUTE - old.id * 1000 + MINUTE - 1) / MINUTE
            old.copy(end = old.id * 1000 + total * MINUTE, stage = Trip.Stage.ON, ringingSince = 0).also { change(old, it) }
        }
        link.calmDown(phone)
        link.note(phone, Note.I_MOVE_END, trip)
        scope.launch { link.send(phone, EscortSms.Start(trip.id, ((trip.end - trip.id * 1000) / MINUTE).toInt())) }
    }

    fun finish(phone: String, hasArrived: Boolean) {
        val trip = synchronized(this) { mine(phone)?.also { change(it, null) } } ?: return
        link.calmDown(phone)
        link.note(phone, if (hasArrived) Note.I_ARRIVED else Note.I_STOP, trip)
        scope.launch { link.send(phone, EscortSms.End(trip.id, hasArrived)) }
    }

    /** The battery is nearly empty: one last position, before it is too late */
    fun onBatteryLow() {
        val told = synchronized(this) {
            _trips.value.filter { it.isMine && !it.isBatteryTold }.onEach { change(it, it.copy(isBatteryTold = true)) }
        }
        told.forEach { sendPosition(it, Why.BATTERY) }
    }

    private fun sendPosition(trip: Trip, why: Why) {
        scope.launch {
            val fix = link.findPosition()
            // Stopped in the meantime: then nobody has a right to it
            if (mine(trip.phone)?.id != trip.id) return@launch
            val isSent = link.send(trip.phone, EscortSms.Position(why, now(), fix))
            link.note(trip.phone, when {
                !isSent -> Note.POSITION_NOT_SENT
                why == Why.NO_ANSWER -> Note.I_AM_SILENT
                why == Why.BATTERY -> Note.BATTERY_TOLD
                else -> Note.POSITION_SENT
            }, trip)
        }
    }

    // ========== THE ONE WHO ACCOMPANIES ==========

    suspend fun ask(phone: String): Ask {
        val trip = synchronized(this) {
            val old = his(phone) ?: return Ask.NOT_NOW
            if (now() - old.askedAt < BETWEEN_QUESTIONS) return Ask.TOO_EARLY
            old.copy(askedAt = now()).also { change(old, it) }
        }
        if (link.send(phone, EscortSms.Question(trip.id, now()))) return Ask.SENT
        synchronized(this) { his(phone)?.let { change(it, it.copy(askedAt = 0)) } }
        return Ask.NO_WAY
    }

    // ========== MESSAGES ==========

    /**
     * The same message may come twice: the search for lost SMS finds the old ones again. The caller remembers them.
     * @return a position that must appear in the chat; null if there is nothing to show
     */
    fun onMessage(phone: String, message: EscortSms): EscortSms.Position? {
        when (message) {
            is EscortSms.Start -> onStart(phone, message)
            is EscortSms.Known -> synchronized(this) {
                mine(phone)?.takeIf { it.id == message.id }?.let { change(it, it.copy(isKnown = true)) }
            }
            is EscortSms.Question -> onQuestion(phone, message)
            is EscortSms.End -> {
                val trip = synchronized(this) { his(phone)?.takeIf { it.id == message.id }?.also { change(it, null) } }
                if (trip != null) {
                    link.calmDown(phone)
                    link.note(phone, if (message.hasArrived) Note.HE_ARRIVED else Note.HE_STOPS, trip)
                }
            }
            is EscortSms.Position -> return onPosition(phone, message)
        }
        return null
    }

    private fun onStart(phone: String, message: EscortSms.Start) {
        val end = message.id * 1000 + message.minutes * MINUTE
        if (now() > end + PARTNER_PATIENCE) return       // found much too late
        val old: Trip?
        val trip: Trip
        synchronized(this) {
            old = his(phone)
            if (old != null && (message.id < old.id || message.id == old.id && end <= old.end)) return
            trip = if (old?.id == message.id) old.copy(end = end, stage = Trip.Stage.ON)
                else Trip(phone, false, message.id, end)
            change(old, trip)
        }
        link.calmDown(phone)
        link.note(phone, if (old?.id == message.id) Note.HE_MOVES_END else Note.HE_BEGINS, trip)
        scope.launch { link.send(phone, EscortSms.Known(message.id)) }
    }

    private fun onQuestion(phone: String, message: EscortSms.Question) {
        if (now() - message.at > QUESTION_VALID) return
        val trip = synchronized(this) {
            val old = mine(phone)?.takeIf { it.id == message.id } ?: return
            // Every answer may cost an SMS
            if (now() - old.askedAt < BETWEEN_QUESTIONS * 3 / 4) return
            old.copy(askedAt = now()).also { change(old, it) }
        }
        sendPosition(trip, Why.ASKED)
    }

    private fun onPosition(phone: String, message: EscortSms.Position): EscortSms.Position? {
        if (now() - message.at > OLD) return null
        synchronized(this) {
            val trip = his(phone) ?: return message
            change(trip, when (message.why) {
                Why.ASKED -> trip.copy(answeredAt = now())
                Why.NO_ANSWER -> trip.copy(stage = Trip.Stage.ALARM)       // not a second alarm for the same reason
                Why.BATTERY -> trip
            })
        }
        return message
    }

    // ========== TIME ==========

    private fun dueAt(trip: Trip): Long = when (trip.stage) {
        Trip.Stage.ON -> if (trip.isMine) trip.end else trip.end + PARTNER_PATIENCE
        Trip.Stage.RINGING -> trip.ringingSince + RING_AGAIN
        Trip.Stage.RINGING_AGAIN -> trip.ringingSince + PATIENCE
        Trip.Stage.ALARM -> trip.end + FORGET
    }

    /** May come late, or without need */
    fun tick() {
        while (true) {
            val time = now()
            val old: Trip
            val new: Trip?
            synchronized(this) {
                old = _trips.value.firstOrNull { dueAt(it) <= time } ?: run {
                    link.keepAlive(_trips.value.filter { it.isMine })
                    link.wakeAt(_trips.value.minOfOrNull { dueAt(it) })
                    return
                }
                new = when {
                    old.stage == Trip.Stage.ALARM || time > old.end + FORGET -> null
                    !old.isMine -> old.copy(stage = Trip.Stage.ALARM)
                    old.stage == Trip.Stage.ON -> old.copy(stage = Trip.Stage.RINGING, ringingSince = time)
                    old.stage == Trip.Stage.RINGING -> old.copy(stage = Trip.Stage.RINGING_AGAIN)
                    else -> old.copy(stage = Trip.Stage.ALARM)
                }
                change(old, new)
            }
            when {
                new == null -> {
                    link.calmDown(old.phone)
                    if (old.isMine) {
                        link.note(old.phone, Note.MINE_FORGOTTEN, old)
                        // Otherwise the partner would go on waiting for an answer
                        scope.launch { link.send(old.phone, EscortSms.End(old.id, false)) }
                    }
                }
                !new.isMine -> {
                    link.note(new.phone, Note.HE_IS_MISSING, new)
                    link.alarm(new.phone, Note.HE_IS_MISSING, new)
                }
                new.stage == Trip.Stage.ALARM -> {
                    link.alarm(new.phone, Note.I_AM_SILENT, new)
                    sendPosition(new, Why.NO_ANSWER)
                }
                else -> link.alarm(new.phone, Note.ALL_RIGHT, new)
            }
        }
    }
}

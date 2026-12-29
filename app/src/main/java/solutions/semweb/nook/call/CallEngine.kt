package solutions.semweb.nook.call

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.concurrent.Executors

enum class CallPhase {
    IDLE,
    INVITING,       // an SMS has been sent, waiting for the partner in the relay
    ANSWERING,      // answered to an SMS, entering the relay
    CONNECTING, CALLING, RINGING, ACTIVE, ENDED
}

enum class CallEnd {
    HUNG_UP, REJECTED, NO_ANSWER, BUSY, NOT_REACHABLE, WRONG_PASSWORD, NO_PASSWORD, LOST, AUDIO_ERROR,
    SMS_NOT_SENT, CALLER_GONE,
    AWAY            // NooK has called by itself, the partner has answered, but nobody came to this phone
}

data class CallState(
    val phase: CallPhase = CallPhase.IDLE,
    val phone: String = "",
    val incoming: Boolean = false,
    val bySms: Boolean = false,           // ringing because of an SMS: the relay is not open yet
    val activeSince: Long = 0L,           // System.nanoTime() / 1_000_000
    val end: CallEnd? = null,
    val muted: Boolean = false,
    val quality: Quality = Quality.GOOD,
    val away: Boolean = false,            // NooK is calling by itself: nobody is at this phone yet
    val partnerAway: Boolean = false,     // the same on the other side
    val later: Int = 0,                   // rejected, but with the wish to be called again in so many minutes
    val ownNetworkWeak: Boolean = false,  // the problem is certainly on this side
    val silentSince: Long = 0L,           // while interrupted, like activeSince
    val voice: VoiceMode = VoiceMode.NORMAL,    // with a weak network the voice needs less
    val isHopeless: Boolean = false,      // not even that is enough
    val recording: Boolean = false,       // on this phone
    val partnerRecording: Boolean = false,
    val partnerShowsRecording: Boolean = false      // his NooK is new enough to show it
)

/** The way to the partner. The relay sees only what goes through here. */
interface CallTransport {
    fun roomId(phone: String): String?
    fun isPartnerPresent(phone: String): Boolean
    /** Must arrive: waits for a short interruption of the network. False if not sent. */
    suspend fun sendCommand(phone: String, fields: Map<String, String>): Boolean
    /** The relay does not reach us either: the problem is the network of this phone */
    fun isRelaySilent(): Boolean
    /** Audio that cannot leave now is dropped */
    fun sendAudio(sealed: ByteArray): Boolean
}

interface CallAudio {
    fun start(onPacket: (ByteArray) -> Unit, onError: () -> Unit)
    fun play(packet: ByteArray)
    fun setMuted(muted: Boolean)
    /** Nobody is at the phone: no sound goes out, and none comes out */
    fun setWaiting(waiting: Boolean)
    /** From now on, as soon as possible */
    fun setMode(mode: VoiceMode)
    /** Null: nobody listens any more */
    fun setTap(tap: CallTap?)
    /** The connection got better or worse */
    fun beep(better: Boolean)
    fun stop()
}

/**
 * The logic of a call, without Android.
 *
 *   caller                              called
 *   invite  (public key)        ->
 *                               <-      ready    (public key)
 *   proof   (knows password)    ->
 *                               <-      ringing  (knows password)      only now the phone rings
 *                               <-      accept / reject / bye          encrypted commands
 *   audio                      <->      audio                          encrypted, each side at the same time
 *
 * Who does not know the password cannot even make the phone ring.
 *
 * Partner not in the relay: an encrypted SMS makes his phone ring first (see CallSms). He answers or
 * rejects, his app enters the relay, the caller sees him there and the same dialogue as above follows.
 * The answer has already been given, so the phone does not ring a second time.
 */
class CallEngine(
    private val transport: CallTransport,
    private val password: (phone: String) -> String,
    private val newAudio: () -> CallAudio,
    private val log: (String) -> Unit = {}
) {
    companion object {
        private const val HANDSHAKE_TIMEOUT = 12_000L
        private const val RING_TIMEOUT = 45_000L
        const val LOST_AFTER = 60_000L                  // time for a tunnel, a lift or another network
        private const val ANSWER_VALID = 40_000L
        private const val AWAY_TIMEOUT = 30_000L
        private const val LATER = "later:"
        private const val MAX_LATER = 24 * 60
        private const val VOICE = "voice:"
        private const val NARROW = "narrow"             // this phone understands VoiceMode.NARROW
        private const val REPEAT_WISH = 15_000L
        private const val SHOWS_RECORDING = "shows recording"
        private const val RECORDING = "recording:"

        fun now(): Long = System.nanoTime() / 1_000_000
    }

    private class Session(val id: String, val phone: String, val roomId: String, val incoming: Boolean) {
        val crypto = CallCrypto(roomId, id, isCaller = !incoming)
        @Volatile var agreed = false
        var proven = false                  // the partner knows the password
        @Volatile var audio: CallAudio? = null
        @Volatile var quality: CallQuality? = null
        val saver = VoiceSaver()
        var partnerShowsRecording = false
        var timer: Job? = null
    }

    // Everything happens here, one thing at a time. Only the audio has its own way.
    private val scope = CoroutineScope(
        SupervisorJob() + Executors.newSingleThreadExecutor { Thread(it, "nook-call") }.asCoroutineDispatcher()
    )
    // Commands leave in order, and waiting for the network does not stop the engine
    private val sender = CoroutineScope(
        SupervisorJob() + Executors.newSingleThreadExecutor { Thread(it, "nook-call-send") }.asCoroutineDispatcher()
    )

    private val _state = MutableStateFlow(CallState())
    val state: StateFlow<CallState> = _state

    @Volatile
    private var session: Session? = null
    private var cachedKey: Triple<String, String, ByteArray>? = null     // room, password, key

    // NooK is calling by itself, see Redialer. The microphone stays closed until present().
    private var away = false

    // Ringing or waiting because of an SMS: there is no session yet
    private var waiting: Job? = null

    private class Answer(val phone: String, val accept: Boolean, val later: Int = 0) {
        val until = now() + ANSWER_VALID
    }

    // Given before the call has reached us through the relay
    @Volatile
    private var answer: Answer? = null

    val isAnswerPending: Boolean get() = answer?.let { now() < it.until } == true

    private fun answerFor(phone: String): Answer? =
        answer?.takeIf { it.phone.digits() == phone.digits() && now() < it.until }

    private fun isBusy(): Boolean = session != null || when (_state.value.phase) {
        CallPhase.IDLE, CallPhase.ENDED -> false
        else -> true
    }

    // ---------- what the user does ----------

    fun call(phone: String, away: Boolean = false) = act {
        // An attempt of the partner that has not rung yet does not stop us
        session?.let { if (it.incoming && _state.value.phase == CallPhase.CONNECTING) drop(it) }
        if (isBusy()) return@act
        this.away = away
        startCall(phone)
    }

    /** The user has come to the phone, after a call that NooK has made by itself */
    fun present() = act {
        if (!away) return@act
        away = false
        _state.value = _state.value.copy(away = false)
        val s = session ?: return@act
        if (_state.value.phase == CallPhase.ACTIVE) {
            s.audio?.setWaiting(false)
            sendSecret(s, "here")
        }
    }

    /** The partner is not in the relay: sendSms makes his phone ring, then we wait for him */
    fun callBySms(phone: String, away: Boolean = false, sendSms: suspend () -> Boolean) = act {
        if (isBusy()) return@act
        if (password(phone).isEmpty()) {
            _state.value = CallState(CallPhase.ENDED, phone, end = CallEnd.NO_PASSWORD)
            return@act
        }
        answer = null
        this.away = away
        _state.value = CallState(CallPhase.INVITING, phone, away = away)
        waiting = scope.launch {
            val sent = withContext(sender.coroutineContext.minusKey(Job)) { sendSms() }
            if (!sent) {
                endWaiting(CallEnd.SMS_NOT_SENT)
                return@launch
            }
            val deadline = now() + CallSms.VALID_MS + 5_000
            while (now() < deadline) {
                if (transport.isPartnerPresent(phone)) {
                    waiting = null
                    startCall(phone)
                    return@launch
                }
                delay(200)
            }
            endWaiting(CallEnd.NO_ANSWER)
        }
    }

    /** An SMS of the partner, already verified, asks us to ring */
    fun ringBySms(phone: String, time: Long) = act {
        if (isBusy()) return@act
        answer = null
        away = false
        _state.value = CallState(CallPhase.RINGING, phone, incoming = true, bySms = true)
        waiting = scope.launch {
            delay(time)
            endWaiting(CallEnd.NO_ANSWER)
        }
    }

    private fun endWaiting(end: CallEnd) {
        waiting = null
        _state.value = _state.value.copy(phase = CallPhase.ENDED, end = end)
    }

    private fun startCall(phone: String) {
        val room = transport.roomId(phone)
        if (room == null) {
            _state.value = CallState(CallPhase.ENDED, phone, end = CallEnd.NOT_REACHABLE)
            return
        }
        if (password(phone).isEmpty()) {
            _state.value = CallState(CallPhase.ENDED, phone, end = CallEnd.NO_PASSWORD)
            return
        }
        val s = Session(newId(), phone, room, incoming = false)
        session = s
        _state.value = CallState(CallPhase.CONNECTING, phone, away = away)
        send(s, "invite", "key" to s.crypto.publicKey.toHex())
        timeout(s, HANDSHAKE_TIMEOUT, CallEnd.NOT_REACHABLE)
        passwordKey(s)      // ready when the answer comes
    }

    fun accept() = act {
        if (_state.value.phase != CallPhase.RINGING) return@act
        val s = session
        if (s != null && s.proven) {
            sendSecret(s, "accept")
            activate(s)
        } else {
            val phone = _state.value.phone
            answer = Answer(phone, accept = true)
            _state.value = CallState(CallPhase.ANSWERING, phone, incoming = true, bySms = true)
            waiting?.cancel()
            waiting = scope.launch {
                delay(ANSWER_VALID)
                session?.let { close(it) }
                endWaiting(CallEnd.CALLER_GONE)
            }
        }
    }

    /**
     * Ends the call in any phase: reject, cancel or hang up.
     * @param later only while ringing: the partner is asked to call again in so many minutes
     */
    fun hangUp(later: Int = 0) = act {
        val now = _state.value
        val s = session
        if (s == null || s.incoming && !s.proven) {
            when (now.phase) {
                // The partner gets the answer when he sees us in the relay
                CallPhase.RINGING -> {
                    stopWaiting()
                    answer = Answer(now.phone, accept = false, later = later)
                    _state.value = CallState(later = later)
                }
                CallPhase.INVITING, CallPhase.ANSWERING -> {
                    stopWaiting()
                    answer = null
                    s?.let { close(it) }
                    endWaiting(CallEnd.HUNG_UP)
                }
                else -> Unit
            }
            return@act
        }
        val reject = now.phase == CallPhase.RINGING
        if (reject && later > 0) {
            // Two messages: an older NooK understands only the second one
            tellPartner(s, LATER + later)
            _state.value = now.copy(later = later)
        }
        tellPartner(s, if (reject) "reject" else "bye")
        finish(s, CallEnd.HUNG_UP)
    }

    fun setMuted(muted: Boolean) = act {
        session?.audio?.setMuted(muted)
        _state.value = _state.value.copy(muted = muted)
    }

    /** The partner sees it on his screen: without a sound, and without being asked. Null: the end. */
    fun record(tap: CallTap?) = act {
        val s = session ?: return@act
        if (_state.value.phase != CallPhase.ACTIVE) return@act
        s.audio?.setTap(tap)
        _state.value = _state.value.copy(recording = tap != null)
        sendSecret(s, RECORDING + if (tap != null) "1" else "0")
    }

    /** Back to IDLE, after the end has been shown */
    fun clear() = act {
        if (session == null && _state.value.phase == CallPhase.ENDED) _state.value = CallState()
    }

    fun audioFailed() = act {
        val s = session ?: return@act
        tellPartner(s, "bye")
        finish(s, CallEnd.AUDIO_ERROR)
    }

    // ---------- what arrives ----------

    fun onCommand(phone: String, fields: Map<String, String>) = act {
        val id = fields["id"] ?: return@act
        val what = fields["what"] ?: return@act
        if (id.length != 32) return@act

        if (what == "invite") {
            onInvite(phone, id, fields["key"].fromHex() ?: return@act)
            return@act
        }

        val s = session ?: return@act
        if (s.id != id || s.phone.digits() != phone.digits()) return@act
        val phase = _state.value.phase

        when (what) {
            "ready" -> if (!s.incoming && phase == CallPhase.CONNECTING && !s.agreed) {
                val key = passwordKey(s)
                if (key != null && agree(s, fields["key"].fromHex(), key)) {
                    send(s, "proof", "proof" to s.crypto.myProof().toHex())
                }
            }
            "proof" -> if (s.incoming && !s.proven && s.agreed) {
                if (s.crypto.isPartnerProof(fields["proof"].fromHex() ?: ByteArray(0))) {
                    s.proven = true
                    stopWaiting()
                    send(s, "ringing", "proof" to s.crypto.myProof().toHex())
                    val given = answerFor(s.phone)
                    answer = null
                    when (given?.accept) {
                        true -> {
                            sendSecret(s, "accept")
                            activate(s)
                        }
                        false -> {
                            if (given.later > 0) sendSecret(s, LATER + given.later)
                            sendSecret(s, "reject")
                            drop(s)
                        }
                        null -> {
                            timeout(s, RING_TIMEOUT, CallEnd.NO_ANSWER)
                            _state.value = CallState(CallPhase.RINGING, s.phone, incoming = true)
                        }
                    }
                } else {
                    // Nothing to show here: this call has not rung
                    send(s, "refused", "why" to "password")
                    drop(s)
                }
            }
            "ringing" -> if (!s.incoming && phase == CallPhase.CONNECTING && s.agreed) {
                if (s.crypto.isPartnerProof(fields["proof"].fromHex() ?: ByteArray(0))) {
                    timeout(s, RING_TIMEOUT + 3_000, CallEnd.NO_ANSWER)
                    _state.value = _state.value.copy(phase = CallPhase.CALLING)
                } else {
                    finish(s, CallEnd.WRONG_PASSWORD)
                }
            }
            // Not encrypted, because there is no common key yet: valid only before the ring
            "refused" -> if (phase == CallPhase.CONNECTING) {
                finish(s, when (fields["why"]) {
                    "busy" -> CallEnd.BUSY
                    "password" -> CallEnd.WRONG_PASSWORD
                    else -> CallEnd.NOT_REACHABLE
                })
            }
            "secret" -> if (s.agreed) {
                val command = s.crypto.commandIn.open(fields["data"].fromHex() ?: ByteArray(0)) ?: return@act
                val text = String(command)
                if (text.startsWith(LATER)) {
                    val minutes = text.removePrefix(LATER).toIntOrNull() ?: return@act
                    if (!s.incoming && phase == CallPhase.CALLING && minutes in 1..MAX_LATER) {
                        _state.value = _state.value.copy(later = minutes)
                    }
                    return@act
                }
                if (text.startsWith(VOICE)) {
                    VoiceMode.of(text.removePrefix(VOICE).toIntOrNull())?.let { s.saver.partner(it, now()) }
                    return@act
                }
                when (text) {
                    NARROW -> s.saver.partnerKnowsNarrow = true
                    SHOWS_RECORDING -> {
                        s.partnerShowsRecording = true
                        if (phase == CallPhase.ACTIVE) _state.value = _state.value.copy(partnerShowsRecording = true)
                    }
                    RECORDING + "1", RECORDING + "0" ->
                        if (phase == CallPhase.ACTIVE) _state.value = _state.value.copy(partnerRecording = text.endsWith("1"))
                    "accept" -> if (!s.incoming && phase == CallPhase.CALLING) activate(s)
                    "wait" -> if (phase == CallPhase.ACTIVE) _state.value = _state.value.copy(partnerAway = true)
                    "here" -> if (phase == CallPhase.ACTIVE) _state.value = _state.value.copy(partnerAway = false)
                    "reject" -> finish(s, CallEnd.REJECTED)
                    "bye" -> if (s.incoming && !s.proven) drop(s) else finish(s, if (phase == CallPhase.RINGING) CallEnd.NO_ANSWER else CallEnd.HUNG_UP)
                }
            }
        }
    }

    private fun onInvite(phone: String, id: String, partnerKey: ByteArray) {
        val current = session
        if (current != null) {
            if (current.id == id) return
            val samePartner = current.phone.digits() == phone.digits()
            val phase = _state.value.phase
            // Both are calling each other in the same moment: the smaller id wins, on both phones
            val giveWay = samePartner && !current.incoming && phase == CallPhase.CONNECTING && id < current.id
            // The partner starts again: his app has been restarted
            val restarted = samePartner && current.incoming && phase == CallPhase.CONNECTING
            if (!giveWay && !restarted) {
                val bothCalling = samePartner && !current.incoming && phase == CallPhase.CONNECTING
                if (!bothCalling) refuse(phone, id, "busy")
                return
            }
            drop(current)
        }

        // Something else is on the screen: only the same partner can go on
        val now = _state.value
        val waitingForHim = when (now.phase) {
            CallPhase.INVITING, CallPhase.ANSWERING, CallPhase.RINGING -> true
            else -> false
        }
        if (waitingForHim && now.phone.digits() != phone.digits()) {
            refuse(phone, id, "busy")
            return
        }
        if (now.phase == CallPhase.INVITING) {
            // We were calling him: he does not need to ring us
            stopWaiting()
            answer = Answer(phone, accept = true)
            _state.value = now.copy(phase = CallPhase.ANSWERING)
        }

        val room = transport.roomId(phone) ?: return
        val s = Session(id, phone, room, incoming = true)
        session = s
        if (!waitingForHim) {
            away = false
            _state.value = CallState(CallPhase.CONNECTING, phone, incoming = true)
        }
        timeout(s, HANDSHAKE_TIMEOUT, null)

        val key = passwordKey(s)
        if (key == null) {
            refuse(phone, id, "password")
            drop(s)
        } else if (agree(s, partnerKey, key)) {
            send(s, "ready", "key" to s.crypto.publicKey.toHex())
        }
    }

    /** On the thread of the network: the audio does not wait for the rest */
    fun onAudio(sealed: ByteArray) {
        val s = session ?: return
        if (!s.agreed) return
        val packet = s.crypto.audioIn.open(sealed) ?: return
        s.quality?.received(s.crypto.audioIn.lastNumber, now(), VoicePacket.millis(packet))
        val audio = s.audio
        if (audio != null) audio.play(packet)
        // "accept" was lost, but the partner is already talking: only he can make this audio
        else if (!s.incoming) act { if (session === s && _state.value.phase == CallPhase.CALLING) activate(s) }
    }

    // ---------- inside ----------

    private fun act(action: suspend () -> Unit) {
        scope.launch { action() }
    }

    private fun agree(s: Session, partnerKey: ByteArray?, passwordKey: ByteArray): Boolean = try {
        s.crypto.agree(partnerKey ?: throw GeneralSecurityException("no key"), passwordKey)
        s.agreed = true
        true
    } catch (e: GeneralSecurityException) {
        log("Key of the partner not valid")
        if (s.incoming) drop(s) else finish(s, CallEnd.NOT_REACHABLE)
        false
    }

    private fun stopWaiting() {
        waiting?.cancel()
        waiting = null
    }

    private fun activate(s: Session) {
        stopWaiting()
        s.timer?.cancel()
        val quality = CallQuality(now())
        s.quality = quality
        val audio = newAudio()
        s.audio = audio
        val since = now()
        _state.value = CallState(CallPhase.ACTIVE, s.phone, s.incoming, activeSince = since, away = away,
            partnerShowsRecording = s.partnerShowsRecording)
        if (away) {
            audio.setWaiting(true)
            sendSecret(s, "wait")
        }
        sendSecret(s, NARROW)
        sendSecret(s, SHOWS_RECORDING)
        audio.start(
            onPacket = { packet ->
                if (session === s && !transport.sendAudio(s.crypto.audioOut.seal(packet))) quality.notSent(now(), VoicePacket.millis(packet))
            },
            onError = { if (session === s) audioFailed() }
        )

        s.timer = scope.launch {
            val beeps = BeepClock()
            var toldWish = VoiceMode.NORMAL
            var toldAt = 0L
            var repeatedAt = now()
            var mode = VoiceMode.NORMAL
            while (isActive) {
                delay(500)
                val time = now()
                if (away && time - since > AWAY_TIMEOUT) {
                    tellPartner(s, "bye")
                    finish(s, CallEnd.AWAY)
                    return@launch
                }
                val silentSince = quality.silentSince
                if (time - silentSince > LOST_AFTER) {
                    tellPartner(s, "bye")
                    finish(s, CallEnd.LOST)
                    return@launch
                }
                val level = quality.check(time)
                val wanted = s.saver.check(level, time)
                if (wanted != mode) {
                    mode = wanted
                    log("Voice: $mode")
                    audio.setMode(mode)
                }
                // In case something was lost
                if (time - repeatedAt > REPEAT_WISH) {
                    repeatedAt = time
                    sendSecret(s, SHOWS_RECORDING)
                    if (_state.value.recording) sendSecret(s, RECORDING + "1")
                }
                val wish = s.saver.wishToTell
                if (wish != toldWish || wish != VoiceMode.NORMAL && time - toldAt > REPEAT_WISH) {
                    toldWish = wish
                    toldAt = time
                    sendSecret(s, NARROW)           // in case it was lost
                    sendSecret(s, VOICE + wish.ordinal)
                }
                _state.value = _state.value.copy(       // the same values again change nothing
                    quality = level,
                    ownNetworkWeak = level != Quality.GOOD && (quality.isOwnNetworkWeak(time) || transport.isRelaySilent()),
                    silentSince = if (level == Quality.INTERRUPTED) silentSince else 0L,
                    voice = mode,
                    isHopeless = s.saver.isHopeless(time)
                )
                beeps.check(level, time)?.let { audio.beep(it) }
            }
        }
    }

    private fun finish(s: Session, end: CallEnd) {
        if (session !== s) return
        log("Call ended: $end")
        close(s)
        _state.value = _state.value.copy(phase = CallPhase.ENDED, end = end, quality = Quality.GOOD, ownNetworkWeak = false,
            voice = VoiceMode.NORMAL, isHopeless = false, recording = false, partnerRecording = false)
    }

    /** Ends without showing anything */
    private fun drop(s: Session) {
        if (session !== s) return
        close(s)
        // If the phone rings or waits because of an SMS, that goes on with its own time
        if (waiting == null) _state.value = CallState()
    }

    private fun close(s: Session) {
        session = null
        s.timer?.cancel()
        s.audio?.stop()
    }

    private fun timeout(s: Session, time: Long, end: CallEnd?) {
        s.timer?.cancel()
        s.timer = scope.launch {
            delay(time)
            if (session !== s) return@launch
            if (end == null) {
                drop(s)
            } else {
                if (!s.incoming) tellPartner(s, "bye")
                finish(s, end)
            }
        }
    }

    private fun tellPartner(s: Session, what: String) {
        // Before the keys the partner has not rung yet: his attempt ends by itself
        if (s.agreed) sendSecret(s, what)
    }

    private fun sendSecret(s: Session, what: String) =
        send(s, "secret", "data" to s.crypto.commandOut.seal(what.toByteArray()).toHex())

    private fun send(s: Session, what: String, vararg fields: Pair<String, String>) =
        send(s.phone, s.id, what, *fields)

    private fun refuse(phone: String, id: String, why: String) = send(phone, id, "refused", "why" to why)

    private fun send(phone: String, id: String, what: String, vararg fields: Pair<String, String>) {
        sender.launch {
            val sent = transport.sendCommand(phone, mapOf("id" to id, "what" to what) + fields)
            if (!sent) log("Command $what not sent")
        }
    }

    private fun passwordKey(s: Session): ByteArray? {
        val pw = password(s.phone)
        if (pw.isEmpty()) return null
        cachedKey?.let { (room, oldPw, key) -> if (room == s.roomId && oldPw == pw) return key }
        return CallCrypto.passwordKey(pw, s.roomId).also { cachedKey = Triple(s.roomId, pw, it) }
    }

    private fun newId(): String = ByteArray(16).also { SecureRandom().nextBytes(it) }.toHex()

    private fun String.digits() = filter { it.isDigit() }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    private fun String?.fromHex(): ByteArray? {
        if (this == null || length % 2 != 0 || length > 2_000) return null
        return ByteArray(length / 2) {
            val high = Character.digit(this[it * 2], 16)
            val low = Character.digit(this[it * 2 + 1], 16)
            if (high < 0 || low < 0) return null
            (high * 16 + low).toByte()
        }
    }
}

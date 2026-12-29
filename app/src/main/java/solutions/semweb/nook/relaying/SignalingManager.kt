package solutions.semweb.nook.relaying

import kotlinx.coroutines.sync.withLock
import solutions.semweb.nook.data.database.DatabaseActor
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import com.google.gson.Gson
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import solutions.semweb.nook.Constants
import solutions.semweb.nook.LogUtils
import solutions.semweb.nook.SharedPreferencesManager
import solutions.semweb.nook.chat.ChatManager
import solutions.semweb.nook.crypto.EncryptionChecker
import solutions.semweb.nook.crypto.EncryptionMapper
import solutions.semweb.nook.crypto.EncryptionVerifier
import solutions.semweb.nook.data.database.DatabaseManager
import solutions.semweb.nook.safeRun
import solutions.semweb.nook.safeRunSuspend
import solutions.semweb.nook.sound.ReceiptSound
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec


class SignalingManager private constructor(private val context: Context) {

    companion object {
        const val TAG = "SignalingManager"

        @Volatile
        private var instance: SignalingManager? = null

        fun getInstance(context: Context): SignalingManager {
            return instance ?: synchronized(this) {
                instance ?: SignalingManager(context.applicationContext).also { instance = it }
            }
        }
    }


    // ========== CORE COMPONENTS ==========
    private val signalingScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var chatManager: ChatManager? = null

    // Message flows
    private val _webSocketMessages = MutableSharedFlow<WebSocketMessage>(replay = 0)

    /** "relay-connected", "relay-disconnected", "relay-unavailable", "peer-joined", "peer-left" */
    val webSocketMessages: SharedFlow<WebSocketMessage> = _webSocketMessages
    private val _relayMessages = MutableSharedFlow<RelayMessage>(replay = 0)
    val relayMessages: SharedFlow<RelayMessage> = _relayMessages

    // ========== CONNECTION ==========

    /** A room that the user wants: as long as it is wanted, the connection is kept or opened again */
    private data class Target(val roomId: String, val peerPhone: String, val myPhone: String)

    /*
     * The main line belongs to the chat on the screen, or to a call. Beside it there may be second lines, for files
     * that wait for a partner. A room has never more than one line, because the server accepts a phone only once
     * in each room: if the chat of a second line is opened, the same line becomes the main one, and the other way round.
     */
    private val connectionLock = Any()
    private val lines = HashMap<String, Line>()     // room id -> line
    private var target: Target? = null              // the main line: callTarget, or else chatTarget
    private var chatTarget: Target? = null          // the chat on the screen
    private var callTarget: Target? = null          // a call: comes before the chat
    private val heldTargets = LinkedHashMap<String, Target>()       // second lines: room id -> room
    private val lineOwners = HashMap<String, MutableSet<String>>()  // room id -> who needs its second line
    private var roomOwner: Any? = null

    private val mainLine: Line? get() = synchronized(connectionLock) { target?.let { lines[it.roomId] } }

    private fun lineOf(phoneNumber: String): Line? {
        val phone = phoneNumber.filter { it.isDigit() }
        return synchronized(connectionLock) { lines.values.firstOrNull { it.target.peerPhone == phone } }
    }

    // ---------- calls ----------

    @Volatile
    var callListener: CallListener? = null

    interface CallListener {
        fun onCallCommand(phone: String, json: JSONObject)
        fun onCallAudio(phone: String, data: ByteArray)
    }

    private val MAX_CALL_QUEUE_PACKETS = 16L          // one or two seconds: more than this is audio too late

    // During a call: the relay is silent for so long, the connection is dead even if nobody has said it
    private val CALL_SILENCE = 8_000L
    private val CALL_ENTRY_TIME = 10_000L
    private val CALL_RETRY_DELAY = 1_500L

    private val MEMBER_CHECK_INTERVAL = 15_000L
    private val RETRY_DELAYS = longArrayOf(1_000, 2_000, 4_000, 8_000, 15_000, 30_000, 60_000)
    private val FAILURES_BEFORE_NOTICE = 3
    private val TAKE_TIME = 60_000L
    private val OTHER_PHONE_PAUSE = 120_000L
    private val STABLE_CONNECTION = 30_000L
    private val PEER_WAIT = 8_000L
    private val MAX_QUEUE_BYTES = 512 * 1024L
    private val QUEUE_WAIT = 60_000L

    // ========== PUBLIC API ==========

    fun setChatManager(manager: ChatManager) {
        chatManager = manager
    }

    /**
     * Enters the room of this chat, and stays there until leaveRoom().
     * Can be called again at any time: if the room is the same, the connection is not touched.
     *
     * @param owner whoever opens the room: only the last owner can close it
     * @return true if the relay is connected now. If false, the attempts go on.
     */
    suspend fun joinRoom(myPhone: String, peerPhone: String, owner: Any, timeoutMs: Long = 5_000L): Boolean {
        val wanted = targetFor(myPhone, peerPhone)
        val line = synchronized(connectionLock) {
            roomOwner = owner
            chatTarget = wanted
            openWantedRooms()
            if (target != wanted) return false     // a call is using another room: this one opens afterwards
            lines[wanted.roomId]?.takePlace()
            lines[wanted.roomId]
        } ?: return false
        return withTimeoutOrNull(timeoutMs) { line.inRoom.first { it } } ?: false
    }

    private fun targetFor(myPhone: String, peerPhone: String) =
        Target(generateRoomId(myPhone, peerPhone), peerPhone.filter { it.isDigit() }, myPhone.filter { it.isDigit() })

    /** Only inside connectionLock */
    private fun openWantedRooms() {
        val oldMain = target
        target = callTarget ?: chatTarget
        val wanted = (listOfNotNull(target) + heldTargets.values).associateBy { it.roomId }

        lines.keys.filter { it !in wanted }.forEach { lines.remove(it)?.stop() }
        for ((roomId, room) in wanted) {
            val line = lines[roomId]
            if (line?.isActive == true) {
                if (room == target) line.retryNow.trySend(Unit)
            } else {
                line?.stop()
                lines[roomId] = Line(room).also { it.start() }
            }
        }
        // A second line that is now the main one is already connected: the chat must know
        val main = target?.let { lines[it.roomId] }
        if (target != oldMain && main?.inRoom?.value == true) notifyUi(main, "relay-connected")
    }

    /** A second line to this partner, beside the chat on the screen. It is closed when the last owner leaves it. */
    fun holdSecondLine(myPhone: String, peerPhone: String, hold: Boolean, owner: String = "waiting") {
        val room = targetFor(myPhone, peerPhone)
        synchronized(connectionLock) {
            val owners = lineOwners.getOrPut(room.roomId) { HashSet() }
            if (hold) owners.add(owner) else owners.remove(owner)
            if (owners.isEmpty()) lineOwners.remove(room.roomId)
            val changed = if (owners.isNotEmpty()) heldTargets.put(room.roomId, room) == null
                else heldTargets.remove(room.roomId) != null
            if (changed) openWantedRooms()
        }
    }

    /** Connects again at once, also if the old connection still seems to be alive */
    fun renewLine(phoneNumber: String) {
        val line = lineOf(phoneNumber) ?: return
        line.client?.abort()
        line.retryNow.trySend(Unit)
    }

    /**
     * Tears down every live line and rebuilds the wanted ones, so the relay config (URL + secret)
     * is read again from scratch. Call this after the relay setting changes, because a running line
     * caches its serverUrl and token for its whole lifetime.
     */
    fun reconnectForConfigChange() {
        synchronized(connectionLock) {
            lines.values.forEach { it.stop() }
            lines.clear()
            openWantedRooms()
        }
    }

    /** False if this version of NooK has no address of a relay */
    val isConfigured: Boolean by lazy {
        try {
            RelayConfig.fromContext(context)
            true
        } catch (e: IllegalStateException) {
            false
        }
    }

    /** Does nothing if another chat screen has entered a room in the meantime */
    fun leaveRoom(owner: Any) {
        synchronized(connectionLock) {
            if (roomOwner !== owner) return
            roomOwner = null
            chatTarget = null
            openWantedRooms()
        }
    }

    /** True from the beginning to the end of a call: the room of the partner stays, whatever the chat screen does */
    fun holdForCall(hold: Boolean, phoneNumber: String = "") {
        synchronized(connectionLock) {
            callTarget = if (hold) callTarget ?: lineOf(phoneNumber)?.target ?: target else null
            openWantedRooms()
        }
    }

    /** Enters the room of a partner for a call, without a chat screen. Ends with holdForCall(false). */
    fun openRoomForCall(myPhone: String, peerPhone: String) {
        synchronized(connectionLock) {
            callTarget = targetFor(myPhone, peerPhone)
            openWantedRooms()
            callTarget?.let { lines[it.roomId] }?.takePlace()
        }
    }

    /** Another phone of the same user has this chat open: this one waits, until the user opens the chat here again */
    fun isOnOtherPhone(phoneNumber: String): Boolean = lineOf(phoneNumber)?.isOnOtherPhone == true

    /** The room of this phone number, if it is open */
    fun roomIdOf(phoneNumber: String): String? = synchronized(connectionLock) {
        lineOf(phoneNumber)?.target?.roomId
    }

    /** False if the audio cannot leave now: it is not kept, late audio is useless */
    fun sendCallAudio(data: ByteArray): Boolean {
        val client = mainLine?.client ?: return false
        return client.queueSize() < data.size * MAX_CALL_QUEUE_PACKETS && client.sendBytes(data)
    }

    /** True if the relay does not reach this phone: then the problem is on this side, not at the partner */
    fun isRelaySilent(): Boolean {
        val client = mainLine?.client ?: return true
        return !client.isConnected() || client.silentFor() > 6_500
    }

    /** The connection to one room, opened again as often as needed until stop() */
    private inner class Line(val target: Target) {

        @Volatile
        var client: SignalingWebSocketClient? = null
            private set
        val inRoom = MutableStateFlow(false)
        val peers = MutableStateFlow<Set<String>>(emptySet())

        @Volatile
        var isOnOtherPhone = false
            private set
        val deviceId: String by lazy {
            SignalingWebSocketClient.deviceIdOnSide(RelayConfig.fromContext(context).deviceId, target.myPhone, target.peerPhone)
        }

        /** The last connection has ended because of the other phone, and not for example because of the network */
        @Volatile
        private var wasPushedOut = false
        private var takeUntil = 0L

        /**
         * The user is here now: if his other phone has this chat open, it must give way. Only for a short time, a phone
         * that finds its network again an hour later must not push the other one out. Only inside connectionLock.
         */
        fun takePlace() {
            if (inRoom.value) return
            takeUntil = System.nanoTime() / 1_000_000 + TAKE_TIME
            retryNow.trySend(Unit)
        }

        private fun isTaking() = synchronized(connectionLock) { System.nanoTime() / 1_000_000 < takeUntil }

        /** Ends the pause between two attempts */
        val retryNow = Channel<Unit>(Channel.CONFLATED)
        private var job: Job? = null

        val isActive: Boolean get() = job?.isActive == true

        /** A call is going on here: the partner is waiting, so everything must be faster */
        private val isCallLine: Boolean
            get() = synchronized(connectionLock) { callTarget?.roomId == target.roomId }
        val isConnected: Boolean get() = client?.isConnected() == true
        val hasPartner: Boolean get() = isConnected && peers.value.isNotEmpty()

        /** Only inside connectionLock, like stop() */
        fun start() {
            job = signalingScope.launch { keepConnected() }
        }

        fun stop() {
            job?.cancel()
            job = null
            val old = client
            client = null
            old?.disconnect()
            inRoom.value = false
            peers.value = emptySet()
        }

        private suspend fun keepConnected() {
            val config = try {
                RelayConfig.fromContext(context)
            } catch (e: IllegalStateException) {
                LogUtils.e(context, TAG, "Relay not configured: ${e.message}")
                notifyUi(this, "relay-unavailable")
                return
            }
            val token = generateHmacToken(deviceId, config.secretKey)
            watchNetwork()

            var failures = 0
            while (true) {
                val startedAt = System.currentTimeMillis()
                val wasInRoom = runConnection(config, token)
                notifyUi(this, "relay-disconnected")

                if (wasPushedOut) {
                    failures = 0
                    // The chat waits for the user. Files that wait look from time to time whether the place is free.
                    while (!isTaking()) {
                        val isWoken = withTimeoutOrNull(OTHER_PHONE_PAUSE) { retryNow.receive() } != null
                        if (!isWoken && this !== mainLine) break
                    }
                    continue
                }

                val stable = wasInRoom && System.currentTimeMillis() - startedAt >= STABLE_CONNECTION
                failures = if (stable) 0 else failures + 1
                if (failures == FAILURES_BEFORE_NOTICE) notifyUi(this, "relay-unavailable")

                val normalPause = RETRY_DELAYS[failures.coerceIn(1, RETRY_DELAYS.size) - 1]
                val pause = if (isCallLine) minOf(normalPause, CALL_RETRY_DELAY) else normalPause
                LogUtils.d(context, TAG, "🔄 New connection in ${pause}ms at most (failures: $failures)")
                withTimeoutOrNull(pause) { retryNow.receive() }
            }
        }

        /** Returns when the connection has ended. True if we had been accepted in the room. */
        private suspend fun runConnection(config: RelayConfig, token: String): Boolean {
            val ended = CompletableDeferred<String>()
            var wasInRoom = false
            val isTakingPlace = isTaking()
            wasPushedOut = false
            lateinit var current: SignalingWebSocketClient

            // The callbacks of an old connection must not change the state of the new one
            fun ifCurrent(action: () -> Unit) = synchronized(connectionLock) {
                if (client === current) action()
            }

            current = SignalingWebSocketClient(
                serverUrl = config.serverUrl,
                roomId = target.roomId,
                deviceId = deviceId,
                token = token,
                takePlace = isTakingPlace,
                onInRoom = {
                    wasInRoom = true
                    ifCurrent {
                        inRoom.value = true
                        isOnOtherPhone = false
                        takeUntil = 0
                    }
                    notifyUi(this, "relay-connected")
                },
                onPeersChanged = { others ->
                    ifCurrent { peers.value = others }
                    notifyUi(this, if (others.isEmpty()) "peer-left" else "peer-joined")
                },
                onMessage = { message ->
                    signalingScope.launch(Dispatchers.Main) {
                        safeRun(TAG, context) { handleRelayMessage(message, target) }
                    }
                },
                onCallCommand = { json -> callListener?.onCallCommand(target.peerPhone, json) },
                onCallAudio = { data -> callListener?.onCallAudio(target.peerPhone, data) },
                onEnded = { reason ->
                    if (reason.startsWith(SignalingWebSocketClient.OTHER_PHONE)) {
                        isOnOtherPhone = true
                        wasPushedOut = true
                        // Refused although the user is here: a call is going on there. Do not insist.
                        if (isTakingPlace) synchronized(connectionLock) { takeUntil = 0 }
                    }
                    ended.complete(reason)
                }
            )

            val thisJob = currentCoroutineContext()
            synchronized(connectionLock) {
                thisJob.ensureActive()      // the room may have been left a moment ago
                client = current
            }
            try {
                try {
                    current.connect()
                } catch (e: IllegalArgumentException) {
                    ended.complete("Address of the relay not valid")
                }
                var asked = System.nanoTime()
                while (withTimeoutOrNull(if (isCallLine) 1_000 else MEMBER_CHECK_INTERVAL) { ended.await() } == null) {
                    if (isCallLine && current.silentFor() > (if (wasInRoom) CALL_SILENCE else CALL_ENTRY_TIME)) {
                        current.abort("silent during a call")
                        continue
                    }
                    if ((System.nanoTime() - asked) / 1_000_000 >= MEMBER_CHECK_INTERVAL - 500) {
                        asked = System.nanoTime()
                        current.requestMembers()
                    }
                }
            } finally {
                ifCurrent {
                    client = null
                    inRoom.value = false
                    peers.value = emptySet()
                }
                current.disconnect()
            }
            return wasInRoom
        }
    }

    /** Only the main line is shown in the chat */
    private fun notifyUi(line: Line, type: String) {
        if (line !== mainLine) return
        signalingScope.launch {
            _webSocketMessages.emit(WebSocketMessage(type = type, roomSize = line.peers.value.size + 1))
        }
    }

    // ---------- network changes (wifi <-> mobile) ----------

    private val networkWatched = AtomicBoolean(false)
    private var lastNetwork: Network? = null

    private fun watchNetwork() {
        if (!networkWatched.compareAndSet(false, true)) return
        try {
            val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            manager.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    val changed = lastNetwork != null && lastNetwork != network
                    lastNetwork = network
                    // The old connection belongs to the old network, but it may take a minute to notice
                    val open = synchronized(connectionLock) { lines.values.toList() }
                    if (changed) open.forEach { it.client?.abort() }
                    open.forEach { it.retryNow.trySend(Unit) }
                }
            })
        } catch (e: RuntimeException) {
            networkWatched.set(false)
            LogUtils.e(context, TAG, "Network changes not available: ${e.message}")
        }
    }

    // ---------- state ----------

    /** The main line is connected and accepted in the room */
    fun isWebSocketConnected(): Boolean = mainLine?.isConnected == true

    fun isWebSocketAvailable(): Boolean = isWebSocketConnected()

    fun requestRoomMembers() {
        mainLine?.client?.requestMembers()
    }

    /** On the main line or on a second one */
    fun isPeerInRoom(phoneNumber: String): Boolean = lineOf(phoneNumber)?.hasPartner == true

    fun getPeerList(): Set<String> = mainLine?.peers?.value.orEmpty()

    fun getRoomSize(peerPhone: String): Int =
        lineOf(peerPhone)?.takeIf { it.isConnected }?.let { it.peers.value.size + 1 } ?: 0

    fun isReceiptRequested(messageText: String): Boolean {
        if (isReceiptResponse(messageText)) return false
        // The sender asks for it. Whether we answer is decided by "send receipts", not by what we ask for.
        return messageText.contains(EncryptionMapper.RECEIPT_REQUEST_MARKER)
    }

    fun parseReceiptRequest(messageText: String): Long? {
        val marker = EncryptionMapper.RECEIPT_REQUEST_MARKER
        val markerIndex = messageText.lastIndexOf(marker)
        if (markerIndex == -1) return null
        val afterMarker = messageText.substring(markerIndex + marker.length)
        return safeRun(TAG, context, defaultValue=null) {
            afterMarker.takeWhile { it.isDigit() }.toLongOrNull()
        }
    }


    private suspend fun handleRelayMessage(message: WebSocketMessage, room: Target) {
        when (message.type) {
            "message" -> {
                val text = message.payload
                if (text.isNullOrEmpty()) {
                    LogUtils.e(context, "SignalingManager", "❌ Empty payload in message type!")
                    return
                }

                // Check if this is a File Transfer control or data message
                if (text.startsWith("#FT-CTRL|") || text.startsWith("#FT|")) {
                    safeRun(TAG, context) {
                        _relayMessages.emit(RelayMessage(
                            text = text,
                            senderPhone = room.peerPhone,
                            timestamp = message.timestamp ?: System.currentTimeMillis(),
                            roomId = room.roomId
                        ))
                    }
                    return
                }

                // The sender is the partner of the room, not what the message says
                val senderPhone = room.peerPhone

                val conversation = chatManager?.getConversation(senderPhone)
                if (conversation == null) {
                    LogUtils.e(context, "SignalingManager", "❌ No conversation found for $senderPhone")
                    return
                }

                LogUtils.d(context, "SignalingManager", "📨 Got conversation for $senderPhone")
                LogUtils.d(context, "SignalingManager", "   encryptionScheme: ${conversation.encryptionScheme}")

                safeRun(TAG, context) {
                    val decryptionResult = EncryptionChecker.decryptIfNeeded(
                        context = context,
                        body = text,
                        encryptionScheme = conversation.encryptionScheme,
                        encoding = conversation.encoding,
                        encodingPassword = conversation.encodingPassword,
                        phoneNumber = senderPhone,
                        timestamp = message.timestamp ?: System.currentTimeMillis()
                    )

                    chatManager?.handleIncomingMessage(
                        messageText0 = decryptionResult.decryptedText,
                        isDecoded = decryptionResult.isEncrypted,
                        conversation = conversation,
                        transTimestamp = -1,
                        timestamp = message.timestamp ?: System.currentTimeMillis(),
                        // What the message really used, not what the chat is configured for
                        usedScheme = decryptionResult.usedScheme,
                        usedEncoding = if (decryptionResult.isEncrypted) decryptionResult.usedEncoding else "",
                        usedEncodingPassword = decryptionResult.usedEncodingPassword,
                        decryptionNotes = decryptionResult.decryptionNotes,
                        multiPartSize = 1,
                        logistics = "R",
                        senderMsgId = message.muid
                    )

                    LogUtils.d(context, "SignalingManager", "✅ Message processed and forwarded to ChatManager")
                }
            }
            "retract" -> {
                val senderPhone = room.peerPhone
                val conversation = chatManager?.getConversation(senderPhone)
                if (conversation == null || (message.muid <= 0L && message.fid == null)) {
                    LogUtils.e(context, "SignalingManager", "❌ retract ignored (no conversation or no id)")
                    return
                }
                // Off the main thread: it loads/decrypts messages and deletes — must not freeze the UI.
                // The chat refreshes on its own via the CHAT_UPDATED broadcast that retractByKey sends.
                signalingScope.launch(Dispatchers.IO) {
                    chatManager?.retractByKey(conversation.phoneNumber, message.muid, message.fid)
                    LogUtils.d(context, "SignalingManager", "🗑️ retract applied (muid=${message.muid}, fid=${message.fid})")
                }
            }
            "edit" -> {
                val senderPhone = room.peerPhone
                val text = message.payload
                val conversation = chatManager?.getConversation(senderPhone)
                if (conversation == null || text.isNullOrEmpty() || (message.muid <= 0L && message.fid == null)) {
                    LogUtils.e(context, "SignalingManager", "❌ edit ignored (no conversation / text / id)")
                    return
                }
                // Off the main thread: decrypt the new text, then apply it to the matching message.
                signalingScope.launch(Dispatchers.IO) {
                    safeRun(TAG, context) {
                        val dr = EncryptionChecker.decryptIfNeeded(
                            context = context,
                            body = text,
                            encryptionScheme = conversation.encryptionScheme,
                            encoding = conversation.encoding,
                            encodingPassword = conversation.encodingPassword,
                            phoneNumber = senderPhone,
                            timestamp = message.timestamp ?: System.currentTimeMillis()
                        )
                        chatManager?.applyEditByKey(conversation.phoneNumber, message.muid, message.fid, dr.decryptedText)
                    }
                }
            }
        }
    }

    /**
     * Sends a text that is already encoded or encrypted.
     *
     * @return false if it has certainly not been sent: the caller can try again or use an SMS.
     */
    suspend fun sendRelayMessage(phoneNumber: String, encodedMessage: String, muid: Long = -1L): Boolean {
        val myPhone = safeRun(TAG, context, defaultValue = null) {
            solutions.semweb.nook.crypto.CryptoManager.getOwnPhoneNumber(context)
        } ?: return false

        // During a call the files leave one piece at a time, or the voice would wait behind them
        val maxQueue = if (synchronized(connectionLock) { callTarget != null }) 0L else MAX_QUEUE_BYTES
        return sendToPartner(phoneNumber, maxQueue) { room ->
            put("type", "message")
            put("from", myPhone.filter { it.isDigit() })
            put("to", room.peerPhone)
            put("text", encodedMessage)
            // Shared message id, so the partner can later match a "retract"/edit to this message
            if (muid > 0L) put("muid", muid)
        }
    }

    /**
     * Asks the partner's NooK to remove a message (relay only).
     * A text message is identified by [muid] (shared message id); a document/voice/video by [fid]
     * (shared file id).
     */
    suspend fun sendRetract(phoneNumber: String, muid: Long = -1L, fid: String? = null): Boolean {
        val myPhone = safeRun(TAG, context, defaultValue = null) {
            solutions.semweb.nook.crypto.CryptoManager.getOwnPhoneNumber(context)
        } ?: return false
        return sendToPartner(phoneNumber, MAX_QUEUE_BYTES) { room ->
            put("type", "retract")
            put("from", myPhone.filter { it.isDigit() })
            put("to", room.peerPhone)
            if (muid > 0L) put("muid", muid)
            if (fid != null) put("fid", fid)
        }
    }

    /**
     * Tells the partner to replace the text of a message (identified by [muid]) or the comment of an
     * object (identified by [fid]). [encodedText] is the new text, encoded like a normal message.
     */
    suspend fun sendEdit(phoneNumber: String, muid: Long = -1L, fid: String? = null, encodedText: String): Boolean {
        val myPhone = safeRun(TAG, context, defaultValue = null) {
            solutions.semweb.nook.crypto.CryptoManager.getOwnPhoneNumber(context)
        } ?: return false
        return sendToPartner(phoneNumber, MAX_QUEUE_BYTES) { room ->
            put("type", "edit")
            put("from", myPhone.filter { it.isDigit() })
            put("to", room.peerPhone)
            put("text", encodedText)
            if (muid > 0L) put("muid", muid)
            if (fid != null) put("fid", fid)
        }
    }

    /** Commands of a call: no phone numbers inside */
    suspend fun sendCallCommand(phoneNumber: String, fields: Map<String, String>): Boolean =
        sendToPartner(phoneNumber, MAX_QUEUE_BYTES) {
            fields.forEach { (name, value) -> put(name, value) }
            put("type", "call")
        }

    private suspend fun sendToPartner(
        phoneNumber: String,
        maxQueue: Long,
        fill: JSONObject.(Target) -> Unit
    ): Boolean {
        val line = lineOf(phoneNumber)
        if (line == null) {
            LogUtils.d(context, TAG, "📡 Not sent: no room open with this partner")
            return false
        }

        // The partner may be changing network: a short wait is better than a lost message
        if (!line.hasPartner) {
            withTimeoutOrNull(PEER_WAIT) { line.peers.first { it.isNotEmpty() } }
        }
        val client = line.client
        if (client == null || !line.hasPartner) {
            LogUtils.d(context, TAG, "📡 Not sent: the partner is not in the room")
            return false
        }

        // Files: do not fill the queue faster than the network, or OkHttp closes the connection
        val queueFree = withTimeoutOrNull(QUEUE_WAIT) {
            while (client.isConnected() && client.queueSize() > maxQueue) delay(20)
            client.isConnected()
        } ?: false
        if (!queueFree) return false

        val room = line.target
        return client.send(JSONObject().apply {
            fill(room)
            put("timestamp", System.currentTimeMillis())
            put("roomId", room.roomId)
            put("deviceId", line.deviceId)
        })
    }

    suspend fun updateMessageReceiptStatus(messageId: Long, response: String, receiptTimestamp: Long) {
        var isNews = false
        // Room must never be used on the main thread
        withContext<Unit>(Dispatchers.IO) {
            safeRunSuspend(TAG, context) {
              DatabaseActor.metadataLock.withLock {
                val databaseManager = DatabaseManager.getInstance(context)
                val messageEntity = databaseManager.database.chatMessageDao().findById(messageId)

                if (messageEntity != null) {
                    val message = messageEntity.toDomain(context)
                    if (message.metadata == null && !messageEntity.metadataJson.isNullOrEmpty()) {
                        // Not readable now: they must not be overwritten, the key of a file may be there
                        return@safeRunSuspend
                    }
                    val existingMetadata = message.metadata?.toMutableMap() ?: mutableMapOf()
                    // The same receipt can come again, for example when the SMS are scanned
                    isNews = messageEntity.isOutgoing && existingMetadata["rres"] != response
                    existingMetadata["rr"] = "true"
                    existingMetadata["rres"] = response
                    existingMetadata["rrt"] = receiptTimestamp.toString()

                    // The metadata column is encrypted, as everywhere else in the database
                    val metadataJson = EncryptionVerifier.encryptAndVerify(
                        Gson().toJson(existingMetadata), "metadataJson", "ChatMessage", context,
                        conversationId = messageEntity.conversationId
                    )
                    val db = databaseManager.database.openHelper.writableDatabase
                    db.execSQL(
                        "UPDATE chat_messages SET metadata_json = ?, updated_at = ? WHERE id = ?",
                        arrayOf(metadataJson, System.currentTimeMillis(), messageId)
                    )

                    val intent = Intent("${Constants.mainpackage}.MESSAGE_RECEIPT_UPDATED")
                    intent.putExtra("message_id", messageId)
                    intent.putExtra("receipt_response", response)
                    intent.putExtra("receipt_timestamp", receiptTimestamp)
                    intent.setPackage(context.packageName) // only for NooK, not for other apps
                    context.sendBroadcast(intent)
                }
              }
            }
            if (isNews) ReceiptSound.play(context)
        }
    }

    fun isReceiptResponse(messageText: String): Boolean =
        messageText.contains(EncryptionMapper.RECEIPT_RESPONSE_PREFIX)

    fun parseReceiptResponse(messageText: String): Triple<Long, Long, String>? {
        val content = messageText.substring(EncryptionMapper.RECEIPT_RESPONSE_PREFIX.length)
        val parts = content.split(",", limit = 3)
        if (parts.size != 3) return null
        return safeRun(TAG, context, defaultValue=null) {
            Triple(parts[0].toLong(), parts[1].toLong(), parts[2])
        }
    }

    internal fun generateRoomId(phone1: String, phone2: String): String {
        val clean1 = phone1.filter { it.isDigit() }
        val clean2 = phone2.filter { it.isDigit() }

        // CRITICAL: Sort using compareTo to ensure same order on both devices
        val (first, second) = if (clean1.compareTo(clean2) <= 0) {
            Pair(clean1, clean2)
        } else {
            Pair(clean2, clean1)
        }

        val hash = MessageDigest.getInstance("SHA-256")
            .digest("$first|$second".toByteArray())
            .joinToString("") { "%02x".format(it) }

        return "nook-$hash"
    }

    private fun generateHmacToken(deviceId: String, secretKey: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        val keySpec = SecretKeySpec(secretKey.toByteArray(), "HmacSHA256")
        mac.init(keySpec)
        val hash = mac.doFinal(deviceId.toByteArray())
        return hash.take(8).joinToString("") { "%02x".format(it) }.take(16)
    }
}
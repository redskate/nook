package solutions.semweb.nook.relaying

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import solutions.semweb.nook.LogUtils
import java.net.InetAddress
import java.net.Socket
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.SocketFactory

/**
 * ONE connection to ONE room of the relay. It is never reused: when it ends, SignalingManager
 * opens a new one. Who is in the room is decided only by the server.
 *
 * All the callbacks arrive on a background thread.
 */
class SignalingWebSocketClient(
    private val serverUrl: String,
    private val roomId: String,
    private val deviceId: String,
    private val token: String,
    private val takePlace: Boolean,                 // the user has just opened the chat on this phone
    private val onInRoom: () -> Unit,
    private val onPeersChanged: (Set<String>) -> Unit,
    private val onMessage: (WebSocketMessage) -> Unit,
    private val onCallCommand: (JSONObject) -> Unit,
    private val onCallAudio: (ByteArray) -> Unit,
    private val onEnded: (String) -> Unit          // exactly once, however the connection ends
) {

    companion object {
        const val TAG = "SignalingWebSocket"

        /** Answer of the relay: another phone of the same user is in this room */
        const val OTHER_PHONE = "4001"

        /**
         * The end of the device id says on which side of the pair the phone is, without telling its number:
         * two phones of the same user can be recognized, and are never partners.
         */
        fun deviceIdOnSide(deviceId: String, myPhone: String, peerPhone: String): String {
            val mine = myPhone.filter { it.isDigit() }
            val other = peerPhone.filter { it.isDigit() }
            return "$deviceId~" + if (mine <= other) 1 else 2
        }

        // Shared: every OkHttpClient has its own threads
        private val httpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .pingInterval(30, TimeUnit.SECONDS)
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .socketFactory(NoDelaySockets)
                .build()
        }
    }

    /** Small packets leave immediately instead of waiting for others: needed for the voice */
    private object NoDelaySockets : SocketFactory() {
        private val default = getDefault()
        private fun Socket.noDelay() = apply { tcpNoDelay = true }
        override fun createSocket(): Socket = default.createSocket().noDelay()
        override fun createSocket(host: String, port: Int): Socket = default.createSocket(host, port).noDelay()
        override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
            default.createSocket(host, port, localHost, localPort).noDelay()
        override fun createSocket(host: InetAddress, port: Int): Socket = default.createSocket(host, port).noDelay()
        override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
            default.createSocket(address, port, localAddress, localPort).noDelay()
    }

    private val mySide = "~" + deviceId.substringAfterLast("~", "?")

    private fun isOtherPhoneOfMine(id: String) = id != deviceId && id.endsWith(mySide)

    private val sessionId = UUID.randomUUID().toString().take(8)
    private val ended = AtomicBoolean(false)

    @Volatile
    private var webSocket: WebSocket? = null

    @Volatile
    private var inRoom = false

    @Volatile
    private var peers: Set<String> = emptySet()

    @Volatile
    private var lastHeardAt = System.nanoTime()

    /** Milliseconds without anything from the relay, which sends a ping every 5 seconds */
    fun silentFor(): Long = (System.nanoTime() - lastHeardAt) / 1_000_000

    fun connect() {
        lastHeardAt = System.nanoTime()
        val url = "${serverUrl.trimEnd('/')}/?room=$roomId&device=$deviceId&token=$token&session=$sessionId" + if (takePlace) "&take=1" else ""
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "NooK-Android/2.0")
            .build()
        webSocket = httpClient.newWebSocket(request, listener)
    }

    /** True when the server has accepted us in the room */
    fun isConnected(): Boolean = inRoom && !ended.get()

    /** Bytes accepted by send() and not yet given to the network */
    fun queueSize(): Long = webSocket?.queueSize() ?: 0L

    /** False when the message cannot leave */
    fun send(message: JSONObject): Boolean = isConnected() && webSocket?.send(message.toString()) == true

    /** Audio of a call, already encrypted */
    fun sendBytes(data: ByteArray): Boolean = isConnected() && webSocket?.send(data.toByteString()) == true

    fun requestMembers() {
        send(JSONObject().put("type", "list_members").put("roomId", roomId).put("deviceId", deviceId))
    }

    /** Normal end: the server tells the partner immediately */
    fun disconnect() {
        webSocket?.close(1000, "Bye")
        end("closed by the app")
    }

    /** The network has changed or is silent: this connection is dead, there is no use in waiting for an answer */
    fun abort(reason: String = "network changed") {
        webSocket?.cancel()
        end(reason)
    }

    private fun end(reason: String) {
        if (ended.compareAndSet(false, true)) {
            LogUtils.d(TAG, "Connection $sessionId ended: $reason")
            onEnded(reason)
        }
    }

    private fun setPeers(newPeers: Set<String>) {
        val others = newPeers.filterNot { it == deviceId || isOtherPhoneOfMine(it) }.toSet()
        val changed = synchronized(this) {
            val different = others != peers
            peers = others
            different
        }
        if (changed) {
            LogUtils.d(TAG, "Partners in the room: ${others.size}")
            onPeersChanged(others)
        }
    }

    private fun JSONArray?.toStringSet(): Set<String> =
        if (this == null) emptySet() else (0 until length()).map { getString(it) }.toSet()

    private val listener = object : WebSocketListener() {

        override fun onMessage(webSocket: WebSocket, text: String) {
            lastHeardAt = System.nanoTime()
            if (ended.get()) return
            val json = try {
                JSONObject(text)
            } catch (e: JSONException) {
                LogUtils.e(TAG, "Message of the relay not readable")
                return
            }

            val type = json.optString("type", "")
            val from = json.optString("deviceId", "")

            when (type) {
                "room-state" -> {
                    inRoom = true
                    onInRoom()
                    setPeers(json.optJSONArray("peers").toStringSet())
                }
                "list_members" -> setPeers(json.optJSONArray("members").toStringSet())
                "peer-left" -> setPeers(peers - from)
                "error" -> LogUtils.e(TAG, "Server error: ${json.optString("message", "")}")
                else -> if (isOtherPhoneOfMine(from)) Unit else {
                    // Whoever writes in the room is in the room. The ping carries the id of the partner.
                    if (from.isNotEmpty()) setPeers(peers + from)

                    if (type == "ping") {
                        webSocket.send(JSONObject()
                            .put("type", "pong")
                            .put("deviceId", deviceId)
                            .toString())
                    } else if (type == "call") {
                        onCallCommand(json)
                    } else if (type == "message") {
                        onMessage(WebSocketMessage(
                            type = type,
                            from = json.optString("from", ""),
                            to = json.optString("to", ""),
                            payload = json.optString("text", ""),
                            senderDeviceId = from,
                            timestamp = json.optLong("timestamp", System.currentTimeMillis()),
                            muid = json.optLong("muid", -1L)
                        ))
                    } else if (type == "retract") {
                        onMessage(WebSocketMessage(
                            type = type,
                            from = json.optString("from", ""),
                            to = json.optString("to", ""),
                            senderDeviceId = from,
                            timestamp = json.optLong("timestamp", System.currentTimeMillis()),
                            muid = json.optLong("muid", -1L),
                            fid = json.optString("fid", "").ifEmpty { null }
                        ))
                    } else if (type == "edit") {
                        onMessage(WebSocketMessage(
                            type = type,
                            from = json.optString("from", ""),
                            to = json.optString("to", ""),
                            payload = json.optString("text", ""),
                            senderDeviceId = from,
                            timestamp = json.optLong("timestamp", System.currentTimeMillis()),
                            muid = json.optLong("muid", -1L),
                            fid = json.optString("fid", "").ifEmpty { null }
                        ))
                    }
                }
            }
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            lastHeardAt = System.nanoTime()
            if (!ended.get()) onCallAudio(bytes.toByteArray())
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
            end("$code $reason")
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = end("$code $reason")

        // Normal on a phone: no exception mail for this
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) =
            end(t.message ?: t.javaClass.simpleName)
    }
}

package solutions.semweb.nook.relaying

import android.content.Context
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Tests a personal relay from inside the app: it connects once to a throwaway room with a token
 * built from the user's OWN secret, and reports whether the relay is reachable and whether the
 * secret is accepted. It stores nothing and joins no real conversation.
 *
 *  - room-state received      -> Ok           (reachable + TLS + secret accepted)
 *  - closed with code 1008     -> AuthFailed   (reachable, but the secret is wrong)
 *  - connection/handshake fail -> Unreachable  (bad URL, DNS, TLS, offline, proxy...)
 */
object RelayTester {

    sealed class Result {
        object Ok : Result()
        data class AuthFailed(val reason: String) : Result()
        data class Unreachable(val reason: String) : Result()
    }

    /** Same scheme as SignalingManager.generateHmacToken: HMAC-SHA256, first 8 bytes as hex (16 chars). */
    private fun token(deviceId: String, secret: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(), "HmacSHA256"))
        return mac.doFinal(deviceId.toByteArray()).take(8).joinToString("") { "%02x".format(it) }
    }

    /** Suspends up to ~10 s. Call it off the main thread. */
    suspend fun test(context: Context, rawUrl: String, secret: String): Result {
        val url = rawUrl.trim().trimEnd('/')
        if (!url.startsWith("ws://") && !url.startsWith("wss://"))
            return Result.Unreachable("URL must start with wss:// or ws://")
        if (secret.isBlank())
            return Result.Unreachable("A secret is required")

        val device = "__nooktest__-${UUID.randomUUID().toString().take(8)}~1"
        val session = UUID.randomUUID().toString().take(8)
        val room = "__nooktest__${UUID.randomUUID().toString().take(8)}"
        val full = "$url/?room=$room&device=$device&token=${token(device, secret)}&session=$session"

        val client = OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()

        val done = CompletableDeferred<Result>()
        val listener = object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                if (text.contains("room-state")) done.complete(Result.Ok)
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                done.complete(
                    if (code == 1008)
                        Result.AuthFailed(if (reason.isNotBlank()) reason else "Authentication failed")
                    else
                        Result.Unreachable("closed $code${if (reason.isNotBlank()) " $reason" else ""}")
                )
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                done.complete(Result.Unreachable(t.message ?: "connection failed"))
            }
        }

        val ws = client.newWebSocket(Request.Builder().url(full).build(), listener)
        val result = withTimeoutOrNull(10_000) { done.await() } ?: Result.Unreachable("timeout")
        ws.cancel()
        client.dispatcher.executorService.shutdown()
        return result
    }
}

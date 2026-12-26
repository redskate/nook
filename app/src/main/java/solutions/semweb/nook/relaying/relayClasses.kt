package solutions.semweb.nook.relaying

import android.content.Context
import solutions.semweb.nook.BuildConfig



/**
 * Represents a message received from or sent to the WebSocket relay server.
 */
data class WebSocketMessage(
    val type: String,
    val from: String = "",
    val to: String = "",
    val payload: String? = null,
    val senderDeviceId: String? = null,
    val roomSize: Int? = null,
    val timestamp: Long? = null
)

/**
 * Represents a relayed chat message received via the relay server.
 */
data class RelayMessage(
    val text: String = "",
    val senderPhone: String = "",
    val timestamp: Long = -1,
    val roomId: String = "",
    val isDecoded: Boolean = false
)

/**
 * Configuration for the signaling relay server.
 */
data class RelayConfig(
    val serverUrl: String,
    val secretKey: String,
    val deviceId: String
) {
    companion object {

        /**
         * Load from BuildConfig/SharedPreferences.
         */
        fun fromContext(context: Context): RelayConfig {
            val prefs = context.getSharedPreferences("signaling_relay", Context.MODE_PRIVATE)

            val serverUrl = BuildConfig.SIGNALING_RELAY_URL.takeIf { it.isNotEmpty() }
                ?: prefs.getString("relay_url", "wss://relay.example.com")
                ?: "wss://relay.example.com"

            val secretKey = BuildConfig.SIGNALING_RELAY_SECRET_KEY.takeIf { it.isNotEmpty() }
                ?: prefs.getString("secret_key", null)
                ?: throw IllegalStateException(
                    "Signaling secret key not configured! Set SIGNALING_RELAY_SECRET_KEY in BuildConfig or SharedPreferences"
                )

            val deviceId = prefs.getString("device_id", null) ?: run {
                val uniqueId = "${BuildConfig.APPLICATION_ID}-${System.currentTimeMillis()}"
                prefs.edit().putString("device_id", uniqueId).apply()
                uniqueId
            }

            return RelayConfig(
                serverUrl = serverUrl,
                secretKey = secretKey,
                deviceId = deviceId
            )
        }


        /**
         * Update configuration at runtime.
         */
        fun saveToPreferences(context: Context, serverUrl: String, secretKey: String) {
            context.getSharedPreferences("signaling_relay", Context.MODE_PRIVATE)
                .edit()
                .putString("relay_url", serverUrl)
                .putString("secret_key", secretKey)
                .apply()
        }

        // ========== RECEIPT TRACKING ==========

        /**
         * Temporarily store receipt requests to process them asynchronously.
         * Key: messageId, Value: receipt info
         */
        data class ReceiptRequest(
            val targetMessageId: Long,
            val senderPhone: String,
            val messageText: String,
            val timestamp: Long
        )

    }
}

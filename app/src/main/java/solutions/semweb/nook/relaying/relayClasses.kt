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
    val timestamp: Long? = null,
    // Sender's own message id (= its creation timestamp in ms). Travels with relay messages
    // so the two peers share a stable id, used by "retract"/edit. -1 when absent.
    val muid: Long = -1L,
    // Shared file id, used to retract a document/voice/video message (both peers hold the same one).
    val fid: String? = null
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
            val deviceId = deviceId(context)

            // Personal relay: used only when the user enabled it after a successful in-app test.
            // Its secret is the user's own; the built-in BuildConfig key is NEVER used here — that
            // key ships inside the APK and can be extracted, so it must not guard a third-party relay.
            if (prefs.getBoolean(KEY_USE_CUSTOM, false)) {
                val url = prefs.getString(KEY_CUSTOM_URL, null)?.takeIf { it.isNotBlank() }
                    ?: throw IllegalStateException("Personal relay enabled but no URL is set")
                val secret = prefs.getString(KEY_CUSTOM_SECRET, null)?.takeIf { it.isNotBlank() }
                    ?: throw IllegalStateException("Personal relay enabled but no secret is set")
                return RelayConfig(serverUrl = url, secretKey = secret, deviceId = deviceId)
            }

            val serverUrl = BuildConfig.SIGNALING_RELAY_URL.takeIf { it.isNotEmpty() }
                ?: prefs.getString("relay_url", "wss://relay.example.com")
                ?: "wss://relay.example.com"

            val secretKey = BuildConfig.SIGNALING_RELAY_SECRET_KEY.takeIf { it.isNotEmpty() }
                ?: prefs.getString("secret_key", null)
                ?: throw IllegalStateException(
                    "Signaling secret key not configured! Set SIGNALING_RELAY_SECRET_KEY in BuildConfig or SharedPreferences"
                )

            return RelayConfig(
                serverUrl = serverUrl,
                secretKey = secretKey,
                deviceId = deviceId
            )
        }

        // ---- Personal relay (stored in the same "signaling_relay" prefs) ----
        const val KEY_USE_CUSTOM = "use_custom_relay"
        const val KEY_CUSTOM_URL = "custom_relay_url"
        const val KEY_CUSTOM_SECRET = "custom_relay_secret"

        private fun customPrefs(context: Context) =
            context.getSharedPreferences("signaling_relay", Context.MODE_PRIVATE)

        /** The stable per-device id, created once and reused by every relay (standard or personal). */
        fun deviceId(context: Context): String {
            val prefs = customPrefs(context)
            return prefs.getString("device_id", null) ?: run {
                val uniqueId = "${BuildConfig.APPLICATION_ID}-${System.currentTimeMillis()}"
                prefs.edit().putString("device_id", uniqueId).apply()
                uniqueId
            }
        }

        fun isCustomEnabled(context: Context) = customPrefs(context).getBoolean(KEY_USE_CUSTOM, false)
        fun customUrl(context: Context): String = customPrefs(context).getString(KEY_CUSTOM_URL, "") ?: ""
        fun customSecret(context: Context): String = customPrefs(context).getString(KEY_CUSTOM_SECRET, "") ?: ""

        /** Saves the personal-relay fields. [enabled] is written only by the dialog after a green test. */
        fun saveCustom(context: Context, url: String, secret: String, enabled: Boolean) {
            customPrefs(context).edit()
                .putString(KEY_CUSTOM_URL, url.trim())
                .putString(KEY_CUSTOM_SECRET, secret)
                .putBoolean(KEY_USE_CUSTOM, enabled)
                .apply()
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

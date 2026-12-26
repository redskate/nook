package solutions.semweb.nook.relaying

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import solutions.semweb.nook.Constants
import solutions.semweb.nook.LogUtils
import solutions.semweb.nook.MainActivity
import solutions.semweb.nook.R
import solutions.semweb.nook.safeRun

class WebRTCFileTransferNotifier(private val context: Context) {

    companion object {
        const val CHANNEL_ID = "webrtc_file_transfer_channel"
        private const val CHANNEL_NAME = "WebRTC File Transfers"
        const val INCOMING_OFFER_CHANNEL_ID = "webrtc_incoming_offer_channel"
        private const val INCOMING_OFFER_CHANNEL_NAME = "Incoming File Transfers"
        private const val TAG = "WebRTCFileTransferNotifier"

        private var receiverRegistered = false
        private val responseCallbacks = mutableMapOf<String, (Boolean, String?) -> Unit>()

        fun createNotificationChannel(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                // Channel for ongoing transfers
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    CHANNEL_NAME,
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Shows progress of file transfers"
                    setShowBadge(false)
                }

                // Channel for incoming file offers (high importance)
                val incomingChannel = NotificationChannel(
                    INCOMING_OFFER_CHANNEL_ID,
                    INCOMING_OFFER_CHANNEL_NAME,
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Shows incoming file transfer requests"
                    setShowBadge(true)
                }

                val notificationManager = context.getSystemService(NotificationManager::class.java)
                notificationManager.createNotificationChannel(channel)
                notificationManager.createNotificationChannel(incomingChannel)
            }
        }

        fun showIncomingFileOffer(
            context: Context,
            fromPhone: String,
            fileName: String,
            fileSizeFormatted: String,
            addressPort: String,
            onResponse: (Boolean, String?) -> Unit
        ) {
            val notifier = WebRTCFileTransferNotifier(context)
            notifier.showFileOfferNotification(fromPhone, fileName, fileSizeFormatted, addressPort, onResponse)
        }

        fun showSimpleNotification(context: Context, title: String, message: String) {
            val notifier = WebRTCFileTransferNotifier(context)
            notifier.showNotification(title, message)
        }

        fun registerResponseReceiver(context: Context) {
            if (receiverRegistered) return

            val receiver = FileTransferResponseReceiver()
            val filter = IntentFilter().apply {
                addAction("${Constants.mainpackage}.ACCEPT_FILE_TRANSFER")
                addAction("${Constants.mainpackage}.REJECT_FILE_TRANSFER")
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                ContextCompat.registerReceiver(
                    context,
                    receiver,
                    filter,
                    ContextCompat.RECEIVER_NOT_EXPORTED
                )
            }

            receiverRegistered = true
            LogUtils.d("WebRTCFileTransferNotifier", "✅ Response receiver registered")
        }
    }

    private fun getNotificationManager(): NotificationManager {
        return context.getSystemService(NotificationManager::class.java)
    }

    fun showNotification(title: String, message: String) {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            context, 1001, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(message)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .build()
        getNotificationManager().notify(1001, notification)
    }

    fun showSendingProgress(transferId: String, fileName: String, percent: Int, bytesTransferred: Long, totalBytes: Long) {
        val transferredMB = bytesTransferred / (1024 * 1024)
        val totalMB = totalBytes / (1024 * 1024)
        val contentText = if (totalMB > 0) {
            "$percent% ($transferredMB/$totalMB MB)"
        } else {
            "$percent%"
        }

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setContentTitle("📤 Sending: $fileName")
            .setContentText(contentText)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setProgress(100, percent, false)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
        getNotificationManager().notify(transferId.hashCode(), notification)
    }

    // Without the name of the file: notifications can be read also on the locked screen

    fun showReceivingProgress(transferId: String, chunk: Int, total: Int, percent: Int) {
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setContentTitle(context.getString(R.string.receiving_file))
            .setContentText("$percent% ($chunk/$total chunks)")
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setProgress(100, percent, false)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
        getNotificationManager().notify(transferId.hashCode(), notification)
    }

    fun showFileReceived() {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            context, 2001, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(context, INCOMING_OFFER_CHANNEL_ID)
            .setContentTitle(context.getString(R.string.file_received))
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
        getNotificationManager().notify(2001, notification)
    }

    fun showFileSent(fileName: String, fileSizeFormatted: String) {
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setContentTitle(context.getString(R.string.file_sent))
            .setContentText("$fileName ($fileSizeFormatted)")
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
        getNotificationManager().notify(2002, notification)
    }

    fun showError(transferId: String, error: String) {
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setContentTitle(context.getString(R.string.transfer_failed) )
            .setContentText(error.take(100))
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
        getNotificationManager().notify(transferId.hashCode(), notification)
    }

    fun showFileOfferNotification(
        fromPhone: String,
        fileName: String,
        fileSizeFormatted: String,
        addressPort: String,
        onResponse: (Boolean, String?) -> Unit
    ) {
        val notificationId = (fromPhone + fileName).hashCode()
        val key = "$notificationId"

        // Store callback
        responseCallbacks[key] = onResponse

        // Create intent for accept action
        val acceptIntent = Intent(context, FileTransferResponseReceiver::class.java).apply {
            action = "${Constants.mainpackage}.ACCEPT_FILE_TRANSFER"
            putExtra("notification_id", notificationId)
            putExtra("from_phone", fromPhone)
            putExtra("file_name", fileName)
            putExtra("file_size", fileSizeFormatted)
            putExtra("address_port", addressPort)
        }

        val acceptPendingIntent = PendingIntent.getBroadcast(
            context,
            notificationId,
            acceptIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // Create intent for reject action
        val rejectIntent = Intent(context, FileTransferResponseReceiver::class.java).apply {
            action = "${Constants.mainpackage}.REJECT_FILE_TRANSFER"
            putExtra("notification_id", notificationId)
            putExtra("from_phone", fromPhone)
            putExtra("file_name", fileName)
        }

        val rejectPendingIntent = PendingIntent.getBroadcast(
            context,
            notificationId + 1,
            rejectIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // Create intent to open chat when notification is clicked
        val openChatIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("open_chat", true)
            putExtra("phone_number", fromPhone)
        }
        val openChatPendingIntent = PendingIntent.getActivity(
            context,
            notificationId + 2,
            openChatIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(context, INCOMING_OFFER_CHANNEL_ID)
            .setContentTitle("📁 Incoming file transfer")
            .setContentText("$fileName ($fileSizeFormatted) from $fromPhone")
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(openChatPendingIntent)
            .addAction(
                android.R.drawable.ic_menu_save,
                "Accept",
                acceptPendingIntent
            )
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                "Reject",
                rejectPendingIntent
            )
            .setAutoCancel(true)
            .setTimeoutAfter(60000)
            .build()

        getNotificationManager().notify(notificationId, notification)
        LogUtils.d("WebRTCFileTransferNotifier", "📢 Showed file offer notification for $fileName from $fromPhone")
    }

    fun clearNotification(transferId: String) {
        safeRun(
            tag = TAG,
            context = context,
            onError = { e ->
                LogUtils.e("WebRTCFileTransferNotifier", "Error clearing notification", e)
            }
        ) {
            getNotificationManager().cancel(transferId.hashCode())
        }
    }
}

// BroadcastReceiver for handling notification button clicks
class FileTransferResponseReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "FileTransferResponseReceiver"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        val notificationId = intent.getIntExtra("notification_id", -1)
        val fromPhone = intent.getStringExtra("from_phone") ?: return
        val fileName = intent.getStringExtra("file_name") ?: return
        val key = "$notificationId"

        LogUtils.d("FileTransferResponseReceiver", "Action: $action for file: $fileName from: $fromPhone")

        // Cancel the notification
        val notificationManager = context.getSystemService(NotificationManager::class.java)
        notificationManager.cancel(notificationId)

        when (action) {
            "${Constants.mainpackage}.ACCEPT_FILE_TRANSFER" -> {
                val fileSize = intent.getStringExtra("file_size") ?: "Unknown"
                val addressPort = intent.getStringExtra("address_port") ?: ""
                LogUtils.d("FileTransferResponseReceiver", "✅ User accepted file: $fileName")

                // Get the callback and invoke with true
                val callback = safeRun(
                    tag = TAG,
                    context = context,
                    defaultValue = null
                ) {
                    WebRTCFileTransferNotifier.Companion::class.java
                        .getDeclaredField("responseCallbacks")
                        .apply { isAccessible = true }
                        .get(null) as? MutableMap<String, (Boolean, String?) -> Unit>
                }

                callback?.get(key)?.invoke(true, addressPort)
                callback?.remove(key)
            }
            "${Constants.mainpackage}.REJECT_FILE_TRANSFER" -> {
                LogUtils.d("FileTransferResponseReceiver", "❌ User rejected file: $fileName")

                // Get the callback and invoke with false
                val callback = safeRun(
                    tag = TAG,
                    context = context,
                    defaultValue = null
                ) {
                    WebRTCFileTransferNotifier.Companion::class.java
                        .getDeclaredField("responseCallbacks")
                        .apply { isAccessible = true }
                        .get(null) as? MutableMap<String, (Boolean, String?) -> Unit>
                }

                callback?.get(key)?.invoke(false, null)
                callback?.remove(key)
            }
        }
    }
}
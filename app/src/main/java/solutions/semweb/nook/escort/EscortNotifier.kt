package solutions.semweb.nook.escort

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.text.format.DateFormat
import androidx.core.app.NotificationCompat
import solutions.semweb.nook.R
import solutions.semweb.nook.chat.ChatActivity
import java.util.Date

/** The notifications: one that stays while the phone can be asked, news, and the alarm */
object EscortNotifier {

    const val ONGOING_ID = 2201
    private const val ONGOING = "nook_escort"
    private const val NEWS = "nook_escort_news"
    private const val ALARM = "nook_escort_alarm"

    fun timeOf(context: Context, time: Long): String {
        val clock = DateFormat.getTimeFormat(context).format(Date(time))
        // "at 21:40" of yesterday would be misleading
        return if (android.text.format.DateUtils.isToday(time)) clock
            else DateFormat.getDateFormat(context).format(Date(time)) + " " + clock
    }

    private fun manager(context: Context): NotificationManager {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(
            ONGOING, context.getString(R.string.escort_title), NotificationManager.IMPORTANCE_LOW))
        manager.createNotificationChannel(NotificationChannel(
            NEWS, context.getString(R.string.escort_channel_news), NotificationManager.IMPORTANCE_HIGH))
        manager.createNotificationChannel(NotificationChannel(
            ALARM, context.getString(R.string.escort_channel_alarm), NotificationManager.IMPORTANCE_HIGH).apply {
            // Like an alarm clock: it must be heard also if the phone is silent
            setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM), AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
            enableVibration(true)
            vibrationPattern = longArrayOf(0, 600, 300, 600, 300, 600)
        })
        return manager
    }

    fun ongoing(context: Context, mine: List<Trip>): Notification {
        manager(context)
        val first = mine.firstOrNull()
        val text = mine.joinToString("\n") {
            context.getString(R.string.escort_bar_mine, nameOf(context, it.phone), timeOf(context, it.end))
        }
        return NotificationCompat.Builder(context, ONGOING)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentTitle(context.getString(R.string.escort_title))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .apply {
                if (first == null) return@apply
                setContentIntent(openChat(context, first.phone))
                // With several partners the button would not say whom it tells
                if (mine.size == 1) addAction(0, context.getString(R.string.escort_arrived), button(context, EscortReceiver.ARRIVED, first.phone))
            }
            .build()
    }

    fun show(context: Context, phone: String, title: String, text: String, isAlarm: Boolean, withButtons: Boolean = false) {
        manager(context).notify(idOf(phone), NotificationCompat.Builder(context, if (isAlarm) ALARM else NEWS)
            .setSmallIcon(if (isAlarm) android.R.drawable.ic_dialog_alert else android.R.drawable.ic_menu_mylocation)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(if (isAlarm) NotificationCompat.CATEGORY_ALARM else NotificationCompat.CATEGORY_STATUS)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setAutoCancel(true)
            .setContentIntent(openChat(context, phone))
            .apply {
                if (!withButtons) return@apply
                addAction(0, context.getString(R.string.escort_arrived), button(context, EscortReceiver.ARRIVED, phone))
                addAction(0, context.getString(R.string.escort_more_time), button(context, EscortReceiver.MORE_TIME, phone))
            }
            .build())
    }

    fun cancel(context: Context, phone: String) =
        context.getSystemService(NotificationManager::class.java).cancel(idOf(phone))

    fun nameOf(context: Context, phone: String): String = EscortManager.getInstance(context).nameOf(phone)

    private fun idOf(phone: String) = ("escort" + phone.filter { it.isDigit() }).hashCode()

    private fun button(context: Context, action: String, phone: String): PendingIntent = PendingIntent.getBroadcast(
        context, (action + phone).hashCode(),
        Intent(context, EscortReceiver::class.java).setAction(action).putExtra(EscortReceiver.EXTRA_PHONE, phone),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    private fun openChat(context: Context, phone: String): PendingIntent = PendingIntent.getActivity(
        context, idOf(phone),
        Intent(context, ChatActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .putExtra("phone_number", phone),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
}

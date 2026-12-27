package solutions.semweb.nook.escort

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** The clock, a restart of the phone, and the buttons of the notifications */
class EscortReceiver : BroadcastReceiver() {

    companion object {
        const val TICK = "solutions.semweb.nook.ESCORT_TICK"
        const val ARRIVED = "solutions.semweb.nook.ESCORT_ARRIVED"
        const val MORE_TIME = "solutions.semweb.nook.ESCORT_MORE_TIME"
        const val EXTRA_PHONE = "phone_number"
        const val MORE_MINUTES = 30
    }

    override fun onReceive(context: Context, intent: Intent) {
        val escort = EscortManager.getInstance(context).escort
        val phone = intent.getStringExtra(EXTRA_PHONE)
        when (intent.action) {
            ARRIVED -> if (phone != null) escort.finish(phone, hasArrived = true)
            MORE_TIME -> if (phone != null) escort.moveEnd(phone, MORE_MINUTES)
            TICK, Intent.ACTION_BOOT_COMPLETED -> escort.wakeUp()
        }
    }
}

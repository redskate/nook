package solutions.semweb.nook.crypto

import android.content.Context
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import solutions.semweb.nook.R
import solutions.semweb.nook.safeRun
import solutions.semweb.nook.sms.SMSSender
import java.security.SecureRandom

/**
 * The own phone number, if Android does not know it. NooK needs it to meet the partner on the relay.
 *
 * Nobody can simply type a number, he could pretend to be somebody else. There are two ways:
 * - NooK sends an SMS to the number, and it comes back to this phone (many SIMs do not tell their number)
 * - a spare phone without SIM gets it with the QR code of the key, from the phone that it replaces
 */
object OwnNumber {

    sealed class Check {
        object Waiting : Check()
        data class Verified(val number: String) : Check()
        /** The SMS came back, but from another number: usually a second SIM, or a wrong country code */
        data class OtherSender(val sender: String) : Check()
    }

    private const val TAG = "OwnNumber"
    private const val FILE = "own_number"
    private const val NUMBER = "number"
    private const val IS_SPARE = "is_spare"
    private const val SIM = "sim"
    private const val PENDING_NUMBER = "pending_number"
    private const val PENDING_CODE = "pending_code"
    private const val PENDING_TIME = "pending_time"
    private const val MAX_WAIT = 10 * 60 * 1000L
    private const val LETTERS = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"

    private val _check = MutableStateFlow<Check?>(null)
    val check: StateFlow<Check?> = _check.asStateFlow()

    private fun store(context: Context) = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** Empty if there is none, or if it belongs to a SIM that is not in this phone any more */
    fun saved(context: Context): String {
        val store = store(context)
        val number = store.getString(NUMBER, null).orEmpty()
        if (number.isEmpty()) return ""
        val isValid = if (store.getBoolean(IS_SPARE, false)) !hasSim(context) else {
            val now = currentSim()
            now == SubscriptionManager.INVALID_SUBSCRIPTION_ID || now == store.getInt(SIM, now)
        }
        return if (isValid) number else ""
    }

    fun isSpare(context: Context) = store(context).getBoolean(IS_SPARE, false) && saved(context).isNotEmpty()

    /** With a SIM the phone has its own number: it cannot take the one of another phone */
    fun hasSim(context: Context): Boolean = safeRun(TAG, context, defaultValue = true) {
        val phone = context.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
        @Suppress("DEPRECATION")
        (0 until phone.phoneCount).any { slot ->
            // An empty slot is not always "absent": some phones report an error for it
            phone.getSimState(slot) in listOf(
                TelephonyManager.SIM_STATE_READY, TelephonyManager.SIM_STATE_PIN_REQUIRED,
                TelephonyManager.SIM_STATE_PUK_REQUIRED, TelephonyManager.SIM_STATE_NETWORK_LOCKED
            )
        }
    } ?: true

    private fun currentSim() = SubscriptionManager.getDefaultSmsSubscriptionId()

    /** Only with the QR code of the phone that is replaced, and after a question to the user */
    fun useAsSpare(context: Context, number: String) {
        store(context).edit().clear().putString(NUMBER, number).putBoolean(IS_SPARE, true).apply()
    }

    fun forget(context: Context) = store(context).edit().clear().apply()

    // ---------- the check with an SMS ----------

    /** @return the number with its country code, null if it is not complete */
    fun clean(input: String): String? {
        var number = input.filter { it.isDigit() || it == '+' }
        if (number.startsWith("00")) number = "+" + number.drop(2)
        return number.takeIf { it.matches(Regex("\\+[1-9][0-9]{7,14}")) }
    }

    /** The network can leave out the country code of the sender */
    internal fun isSame(number: String, sender: String): Boolean {
        val own = number.filter { it.isDigit() }
        var other = sender.filter { it.isDigit() }
        if (sender.trim().startsWith("+")) return own == other
        other = other.trimStart('0')
        return other.length >= 8 && own.endsWith(other)
    }

    fun startCheck(context: Context, number: String) {
        val random = SecureRandom()
        val code = String(CharArray(10) { LETTERS[random.nextInt(LETTERS.length)] })
        store(context).edit()
            .putString(PENDING_NUMBER, number)
            .putString(PENDING_CODE, code)
            .putLong(PENDING_TIME, System.currentTimeMillis())
            .apply()
        _check.value = Check.Waiting
        SMSSender.sendSmsDirect(context, number, context.getString(R.string.own_number_sms, code))
    }

    fun endCheck() { _check.value = null }

    /** @return true if this SMS was only the check: it does not belong into a chat */
    fun onSms(context: Context, sender: String, body: String): Boolean {
        val store = store(context)
        val code = store.getString(PENDING_CODE, null) ?: return false
        val number = store.getString(PENDING_NUMBER, null) ?: return false
        if (code !in body) return false
        val age = System.currentTimeMillis() - store.getLong(PENDING_TIME, 0)
        if (age !in 0..MAX_WAIT) return false

        if (isSame(number, sender)) {
            store.edit().clear().putString(NUMBER, number).putInt(SIM, currentSim()).apply()
            _check.value = Check.Verified(number)
        } else {
            store.edit().remove(PENDING_CODE).remove(PENDING_NUMBER).remove(PENDING_TIME).apply()
            _check.value = Check.OtherSender(sender)
        }
        return true
    }
}

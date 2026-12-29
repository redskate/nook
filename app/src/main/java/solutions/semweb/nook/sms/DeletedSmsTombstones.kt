package solutions.semweb.nook.sms

import android.content.Context
import solutions.semweb.nook.PhoneUtils
import kotlin.math.abs

/**
 * Remembers the SMS that the user has deleted from a chat, so the SMS catch-up
 * scanner (SmsScanner) does not resurrect them from the Android SMS database.
 *
 * The Android SMS database is a durable source: the catch-up re-imports whatever is
 * not (any more) in a chat. A message the user deleted on purpose is therefore seen
 * as "missing" and re-imported. This store records a tombstone for each deleted SMS,
 * keyed by (contact number, SMS date) — the very same identity the scanner uses to
 * deduplicate (a timestamp match within ±10 s) — so a deleted SMS stays deleted while
 * genuinely missed ones are still recovered.
 *
 * Kept in its own small preferences file; deletions are rare, so it stays tiny.
 */
object DeletedSmsTombstones {
    private const val FILE = "nook_deleted_sms"
    private const val WINDOW_MS = 10_000L   // same window as SmsScanner's dedup

    private fun prefs(context: Context) =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    private fun key(phoneNumber: String) =
        "del_" + PhoneUtils.normalizePhoneNumber(phoneNumber)

    /** Remember that the SMS of this chat at this time was deleted by the user. */
    fun add(context: Context, phoneNumber: String, smsDate: Long) {
        if (smsDate <= 0L) return
        val k = key(phoneNumber)
        // A SharedPreferences string set must be copied before it is edited.
        val set = prefs(context).getStringSet(k, emptySet())?.toMutableSet() ?: mutableSetOf()
        if (set.add(smsDate.toString())) {
            prefs(context).edit().putStringSet(k, set).apply()
        }
    }

    /** True if an SMS from this chat at ~this time was deleted by the user. */
    fun contains(context: Context, phoneNumber: String, smsDate: Long): Boolean {
        val set = prefs(context).getStringSet(key(phoneNumber), emptySet()) ?: return false
        return set.any { stored ->
            val t = stored.toLongOrNull() ?: return@any false
            abs(t - smsDate) < WINDOW_MS
        }
    }

    /**
     * Drop every tombstone older than [cutoffMillis] (timestamp-only, no SMS is read or decrypted).
     * Safe because the automatic catch-up never looks back past the same horizon, so a tombstone
     * older than it can never be needed again by the automatic scan.
     */
    fun pruneOlderThan(context: Context, cutoffMillis: Long) {
        val p = prefs(context)
        val editor = p.edit()
        var changed = false
        for ((k, v) in p.all) {
            if (!k.startsWith("del_")) continue
            @Suppress("UNCHECKED_CAST")
            val set = (v as? Set<String>) ?: continue
            val kept = set.filterTo(mutableSetOf()) { (it.toLongOrNull() ?: 0L) >= cutoffMillis }
            if (kept.size != set.size) {
                if (kept.isEmpty()) editor.remove(k) else editor.putStringSet(k, kept)
                changed = true
            }
        }
        if (changed) editor.apply()
    }
}

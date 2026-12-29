package solutions.semweb.nook.relaying

import android.content.Context
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import solutions.semweb.nook.PhoneUtils

/**
 * Sender-side queue of relay operations (retract / edit) that could not be delivered because the
 * partner was not connected at that moment. The relay itself stores nothing; this queue lives only
 * on the sender's device and is flushed on the next shared presence on the relay.
 *
 * Each op carries what is needed to re-send:
 *  - kind "r" = retract, "e" = edit
 *  - muid     = shared message id for a text message (-1 when not used)
 *  - fid      = shared file id for a document/voice/video (null when not used)
 *  - text     = the already-encoded new text (edit only; null for retract)
 */
object PendingRelayOps {
    data class Op(val kind: String, val muid: Long, val fid: String?, val text: String?)

    private const val FILE = "nook_pending_ops"
    private val gson = Gson()
    private val listType = object : TypeToken<MutableList<Op>>() {}.type

    private fun prefs(context: Context) =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    private fun key(phoneNumber: String) =
        "ops_" + PhoneUtils.normalizePhoneNumber(phoneNumber)

    fun get(context: Context, phoneNumber: String): List<Op> {
        val s = prefs(context).getString(key(phoneNumber), null) ?: return emptyList()
        return try {
            gson.fromJson<MutableList<Op>>(s, listType) ?: emptyList()
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun set(context: Context, phoneNumber: String, ops: List<Op>) {
        val editor = prefs(context).edit()
        if (ops.isEmpty()) editor.remove(key(phoneNumber)) else editor.putString(key(phoneNumber), gson.toJson(ops))
        editor.apply()
    }

    fun add(context: Context, phoneNumber: String, op: Op) {
        set(context, phoneNumber, get(context, phoneNumber) + op)
    }
}

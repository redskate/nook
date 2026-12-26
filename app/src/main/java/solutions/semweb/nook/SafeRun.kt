package solutions.semweb.nook

import android.content.Context
import android.util.Log

/**
 * Safe execution with automatic exception reporting via email
 *
 * Usage:
 *   safeRun("TAG", context) { doSomething() }
 *   val result = safeRun("TAG", context) { riskyOperation() }
 *   val result = safeRun("TAG", context, defaultValue = 0) { riskyOperation() }
 *   safeRun("TAG", context, onError = { e -> showToast(e.message) }) { doSomething() }
 */

// ============================================
// No return value - CON ERROR HANDLER OPZIONALE
// ============================================
inline fun safeRun(
    tag: String = "SafeRun",
    context: Context? = null,
    noinline onError: ((Exception) -> Unit)? = null,  // ← Usa noinline invece di crossinline
    block: () -> Unit
) {
    try {
        block()
    } catch (e: Exception) {
        Log.e(tag, "❌ ${e.message}", e)
        reportException(tag, context, e)
        onError?.invoke(e)
    }
}

// ============================================
// With return value (null on error)
// ============================================
inline fun <T> safeRun(
    tag: String = "SafeRun",
    context: Context? = null,
    noinline onError: ((Exception) -> Unit)? = null,  // ← Usa noinline
    block: () -> T
): T? {
    return try {
        block()
    } catch (e: Exception) {
        Log.e(tag, "❌ ${e.message}", e)
        reportException(tag, context, e)
        onError?.invoke(e)
        null
    }
}

// ============================================
// With return value and default
// ============================================
inline fun <T> safeRun(
    tag: String = "SafeRun",
    context: Context? = null,
    defaultValue: T,
    noinline onError: ((Exception) -> Unit)? = null,  // ← Usa noinline
    block: () -> T
): T {
    return try {
        block()
    } catch (e: Exception) {
        Log.e(tag, "❌ ${e.message}", e)
        reportException(tag, context, e)
        onError?.invoke(e)
        defaultValue
    }
}

// ============================================
// Private reporting function
// ============================================
fun reportException(tag: String, context: Context?, e: Exception) {
    if (BuildConfig.DEBUG && context != null) {
        try {
            val prefs = SharedPreferencesManager.getInstance(context)
            if (!prefs.pureSmsMode && ExceptionEmailSender.isEnabled()) {
                ExceptionEmailSender(context).sendException(
                    throwable = e,
                    tag = tag,
                    message = e.message ?: "Exception in $tag"
                )
            }
        } catch (reportError: Exception) {
            Log.e("SafeRun", "Failed to report exception", reportError)
        }
    }
}

// ============================================
// SUSPEND VERSIONS (for coroutines)
// ============================================
suspend inline fun safeRunSuspend(
    tag: String = "SafeRun",
    context: Context? = null,
    noinline onError: (suspend (Exception) -> Unit)? = null,  // ← (suspend (Exception) -> Unit)
    block: suspend () -> Unit
) {
    try {
        block()
    } catch (e: Exception) {
        Log.e(tag, "❌ ${e.message}", e)
        reportException(tag, context, e)
        onError?.invoke(e)  // ← chiamata suspend
    }
}

suspend inline fun <T> safeRunSuspend(
    tag: String = "SafeRun",
    context: Context? = null,
    defaultValue: T? = null,
    noinline onError: (suspend (Exception) -> Unit)? = null,  // ← (suspend (Exception) -> Unit)
    block: suspend () -> T
): T? {
    return try {
        block()
    } catch (e: Exception) {
        Log.e(tag, "❌ ${e.message}", e)
        reportException(tag, context, e)
        onError?.invoke(e)  // ← chiamata suspend
        defaultValue
    }
}

suspend inline fun <T> safeRunSuspend(
    tag: String = "SafeRun",
    context: Context? = null,
    defaultValue: T? = null,
    noinline onError: ((Exception) -> Unit)? = null,  // ← Usa noinline
    crossinline block: suspend () -> T
): T? {
    return try {
        block()
    } catch (e: Exception) {
        Log.e(tag, "❌ ${e.message}", e)
        reportException(tag, context, e)
        onError?.invoke(e)
        defaultValue
    }
}
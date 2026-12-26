package solutions.semweb.nook.call

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** @param nextAt time of the next call, 0 while calling */
data class RedialPlan(val phone: String, val minutes: Int, val times: Int, val done: Int = 0, val nextAt: Long = 0L)

/**
 * Nobody has answered: calls again by itself, every few minutes and only a few times.
 * It stops as soon as the partner answers, rejects, or the user does not want it any more.
 */
class Redialer(
    private val scope: CoroutineScope,
    private val link: Link,
    private val minute: Long = 60_000L
) {
    interface Link {
        val isInCall: Boolean
        /** False if the call could not even begin */
        suspend fun call(phone: String): Boolean
        /** No more attempts, without success */
        fun gaveUp(plan: RedialPlan)
    }

    companion object {
        // An SMS rings for 90 seconds, then the call itself for 45
        private const val LONGEST_ATTEMPT = 4 * 60_000L

        /** Nobody was there. Who rejects the call must not be called again. */
        fun isUnanswered(end: CallEnd?): Boolean =
            end == CallEnd.NO_ANSWER || end == CallEnd.BUSY || end == CallEnd.NOT_REACHABLE
    }

    private val _plan = MutableStateFlow<RedialPlan?>(null)
    val plan: StateFlow<RedialPlan?> = _plan

    private var job: Job? = null
    private class Result(val end: CallEnd?, val later: Int = 0)

    private var attempt: CompletableDeferred<Result>? = null

    fun start(phone: String, minutes: Int, times: Int) {
        cancel()
        _plan.value = RedialPlan(phone, minutes, times, nextAt = System.currentTimeMillis() + minutes * minute)
        job = scope.launch { run() }
    }

    fun cancel() {
        job?.cancel()
        job = null
        attempt = null
        _plan.value = null
    }

    /**
     * Every call that ends is told here.
     * @param later the partner wants to be called again in so many minutes
     */
    fun onEnd(end: CallEnd?, later: Int = 0) {
        attempt?.complete(Result(end, later))
    }

    private suspend fun run() {
        var pause = _plan.value?.minutes ?: return
        while (true) {
            var now = _plan.value ?: return
            delay(pause * minute)
            while (link.isInCall) delay(1_000)          // the user is talking with somebody else

            now = now.copy(done = now.done + 1, nextAt = 0L)
            _plan.value = now
            val nobody = Result(CallEnd.NOT_REACHABLE)
            val waiting = CompletableDeferred<Result>()
            attempt = waiting
            val result = if (link.call(now.phone)) withTimeoutOrNull(LONGEST_ATTEMPT) { waiting.await() } ?: nobody else nobody
            attempt = null
            val end = result.end

            // Not now, but he wants to talk: at least once more, when he has said
            if (end == CallEnd.REJECTED && result.later > 0) {
                pause = result.later
                _plan.value = now.copy(times = maxOf(now.times, now.done + 1),
                    nextAt = System.currentTimeMillis() + pause * minute)
                continue
            }

            if (!isUnanswered(end) || now.done >= now.times) {
                job = null
                _plan.value = null
                if (isUnanswered(end)) link.gaveUp(now)
                return
            }
            pause = now.minutes
            _plan.value = now.copy(nextAt = System.currentTimeMillis() + pause * minute)
        }
    }
}

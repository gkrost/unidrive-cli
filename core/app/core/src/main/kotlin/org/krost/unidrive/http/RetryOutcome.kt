package org.krost.unidrive.http

import kotlinx.coroutines.delay

/** What one attempt inside [HttpRetryBudget.retrying] tells the loop to do; the provider's attempt classifies its response. */
sealed interface RetryOutcome<out T> {
    /** The server refused the token and this call has not refreshed yet: refresh and send again. */
    data object RetryAuth : RetryOutcome<Nothing>

    /** Waits [ms], then sends again. A [throttle] wait is recorded on the budget (storm breaker, spacing); a server error's is not. */
    data class Retry(
        val ms: Long,
        val throttle: Boolean,
    ) : RetryOutcome<Nothing>

    data class Done<T>(val value: T) : RetryOutcome<T>
}

/**
 * The loop every Dropbox and S3 call runs through: a slot from the budget before each attempt, one token refresh
 * when refused, and bounded waits between retries. [attempt] receives `refreshed` (the token was refreshed in this
 * call already) and `retries` (the waits so far, so the caller keeps its own cap). The budget's pacing and circuit
 * breaker apply to every attempt alike; a refresh counts as neither.
 */
suspend fun <T> HttpRetryBudget.retrying(
    attempt: suspend (refreshed: Boolean, retries: Int) -> RetryOutcome<T>,
): T {
    var refreshed = false
    var retries = 0
    while (true) {
        awaitSlot()
        when (val outcome = attempt(refreshed, retries)) {
            RetryOutcome.RetryAuth -> {
                check(!refreshed) { "the token was refreshed once already; a second refresh request is a bug in the caller" }
                refreshed = true
            }
            is RetryOutcome.Retry -> {
                if (outcome.throttle) recordThrottle(outcome.ms)
                delay(outcome.ms)
                retries++
            }
            is RetryOutcome.Done -> return outcome.value
        }
    }
}

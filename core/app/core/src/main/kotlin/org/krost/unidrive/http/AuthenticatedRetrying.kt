package org.krost.unidrive.http

/**
 * [retrying] for a provider whose requests carry a bearer token (Graph, Dropbox); the loop also owns the 401 handoff.
 *
 * [tokenFor] is the token source, called before every attempt as `(forceRefresh, rejected)`. When an attempt answers
 * [RetryOutcome.RetryAuth], the token it sent is named as `rejected` to the next call, which is the one replay: a
 * forced refresh is for that replay alone, so a throttle of the replayed request does not make the attempt after it
 * rotate the token again. [attempt] gets the token to send plus `refreshed` and `retries`, and keeps the per-status
 * decision (caps, back-off, Retry-After).
 */
suspend fun <T> HttpRetryBudget.retryingAuthenticated(
    tokenFor: suspend (forceRefresh: Boolean, rejected: String?) -> String,
    attempt: suspend (token: String, refreshed: Boolean, retries: Int) -> RetryOutcome<T>,
): T {
    var rejectedToken: String? = null
    return retrying { refreshed, retries ->
        val rejected = rejectedToken
        rejectedToken = null
        val token = tokenFor(rejected != null, rejected)
        val outcome = attempt(token, refreshed, retries)
        if (outcome === RetryOutcome.RetryAuth) rejectedToken = token
        outcome
    }
}

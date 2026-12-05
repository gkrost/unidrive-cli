package org.krost.unidrive.auth

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.krost.unidrive.RefreshTimedOutException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Serialises a provider's token refreshes and lets the persist step survive cancellation.
 *
 *   refreshMutex.withLock {
 *       if (a prior caller already refreshed) return current
 *       withTimeout(REFRESH_TIMEOUT) {                  // network call: cancellable, bounded
 *           commitIfCurrent(generation) { persist }     // NonCancellable
 *       }
 *   }
 *
 * The staleness predicate lives in the `isAlreadyFresh` lambda; force-refresh, failure recording and
 * persistence-error handling stay in the caller's `body`. A named latch makes "this provider has exactly one
 * refresh loop" visible.
 */
class RefreshableTokenLatch(
    private val timeout: Duration = REFRESH_TIMEOUT,
) {
    private val mutex = Mutex()

    // Credential generations: a sign-out or a reload of the stored credentials starts a new one. A refresh from an
    // older generation never stores its token: it would revive a signed-out account or overwrite the new sign-in.
    private val generationLock = Mutex()

    @Volatile
    private var generation = 0L

    /** The current credential generation; a refresh reads it before it reads the token it refreshes. */
    fun generation(): Long = generation

    /** Replaces the credentials in memory ([update]: forgotten or reloaded) and starts a new generation. */
    suspend fun replace(update: () -> Unit) {
        generationLock.withLock {
            generation++
            update()
        }
    }

    /**
     * Stores a refreshed token ([commit]: in memory and on disk) only while the generation is still [seen]; false
     * when the credentials were forgotten or replaced since, and then nothing is stored.
     */
    suspend fun commitIfCurrent(
        seen: Long,
        commit: suspend () -> Unit,
    ): Boolean =
        generationLock.withLock {
            if (generation != seen) return false
            // A cancellation must not tear the persist between "the provider took the new token" and "it is in
            // memory and on disk"; the network call around it stays cancellable.
            withContext(NonCancellable) { commit() }
            true
        }

    /**
     * Serialises concurrent refresh attempts; the network call is bounded by [REFRESH_TIMEOUT], the persist
     * survives cancellation through [commitIfCurrent].
     *
     * @param isAlreadyFresh called once the lock is held; a non-null value is returned and [body] skipped (another
     *   coroutine refreshed while this one queued). Null means "still stale, refresh."
     * @param body the network call and persist. Bounded so a token endpoint that accepts and then stalls cannot
     *   hold every request of the provider, and daemon shutdown, under the mutex until the client timeout.
     */
    suspend fun <T : Any> withRefresh(
        isAlreadyFresh: () -> T?,
        body: suspend () -> T,
    ): T =
        mutex.withLock {
            isAlreadyFresh()?.let { return@withLock it }
            // Dispatchers.Default keeps the deadline on the real clock: a test dispatcher's virtual clock would fire it early.
            val answer = withContext(Dispatchers.Default) { withTimeoutOrNull(timeout) { body() } }
            // The deadline is a transport failure, not a user cancellation: as a CancellationException a stalled
            // endpoint would read as "this caller was cancelled" (OneDrive declared the session expired, Dropbox
            // aborted callers silently). It says nothing about the credential and is retried later.
            answer ?: throw RefreshTimedOutException("token refresh timed out after $timeout")
        }

    companion object {
        /** How long one refresh (network call and persist) may take. */
        val REFRESH_TIMEOUT: Duration = 60.seconds
    }
}

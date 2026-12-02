package org.krost.unidrive.internxt

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import org.krost.unidrive.CloudItem

/** What the smoke's folder lifecycle needs from the provider: the live test hands in its [InternxtProvider], a unit test a fake. */
internal interface SmokeRemote {
    suspend fun createFolder(path: String)

    /** The folder's metadata once the drive listing knows it; throws while the listing lags the create. */
    suspend fun getMetadata(path: String): CloudItem

    suspend fun delete(path: String)
    fun close()
}

/**
 * #1235: Internxt's folder-content and delta routes lag the create — a folder create answering 201 does not mean the
 * next content GET answers — the same eventual consistency documented for the trash listing (`LAGGING_LISTING_WINDOW`).
 * Every visibility point of the smoke polls [awaitVisible] instead of asserting immediate visibility; the asserted
 * conditions themselves are unchanged.
 */
internal class SmokeVisibility(
    private val deadlineMs: Long = VISIBILITY_DEADLINE_MS,
    private val pollIntervalMs: Long = VISIBILITY_POLL_INTERVAL_MS,
) {
    /**
     * Re-observes [observe] every [pollIntervalMs] until it yields a value or [deadlineMs] passes, then fails naming
     * [what], the elapsed time and the last observation (a lagging route's error, e.g. the fresh folder's
     * content-listing 404). A route error is retried like an absent answer, so the failure message shows the state the
     * deadline actually ended on. A cancellation is not an observation: it propagates at once.
     */
    suspend fun <T> awaitVisible(
        what: String,
        observe: suspend () -> T?,
    ): T {
        val startedAt = System.currentTimeMillis()
        var lastObservation = "nothing observed yet"
        while (true) {
            val elapsedMs = System.currentTimeMillis() - startedAt
            try {
                observe()?.let { return it }
                lastObservation = "absent"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastObservation = "${e::class.simpleName}: ${e.message}"
            }
            if (elapsedMs >= deadlineMs) {
                error("$what did not become visible within ${deadlineMs / 1000} s (polled for $elapsedMs ms); last observation: $lastObservation")
            }
            delay(pollIntervalMs)
        }
    }

    /**
     * The smoke's throwaway remote folder: created, waited for until the drive listing knows it, handed to [block],
     * and deleted again whatever happens — a visibility wait that fails included, so no folder stays in the account.
     */
    suspend fun withFolder(
        remote: SmokeRemote,
        block: suspend (folder: String) -> Unit,
    ) {
        val folder = "/ud-smoke-${System.currentTimeMillis()}"
        remote.createFolder(folder)
        try {
            // The create returned, but the folder is not listable yet — getMetadata resolves through the parent's
            // content listing, the same route the sync's scope-root lookup walks, so no test starts before the
            // folder answers there.
            awaitVisible("smoke folder $folder in the drive listing") { remote.getMetadata(folder) }
            block(folder)
        } finally {
            runCatching { remote.delete(folder) }
            remote.close()
        }
    }

    companion object {
        /** The upper lag the smoke tolerates per visibility point and how often it re-observes. */
        const val VISIBILITY_DEADLINE_MS: Long = 90_000L
        const val VISIBILITY_POLL_INTERVAL_MS: Long = 3_000L
    }
}

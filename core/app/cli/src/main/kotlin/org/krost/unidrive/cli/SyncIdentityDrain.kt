package org.krost.unidrive.cli

import kotlinx.coroutines.Job
import kotlinx.coroutines.withTimeoutOrNull
import org.krost.unidrive.AccountOwner

/**
 * gkrost/unidrive-cli#1400: the one-shot exit's defined step for the background identity job [AccountOwner.recordInBackground]
 * starts: a bounded drain of the job before the run's provider closes and System.exit halts the JVM. The lookup overlaps
 * the pass, so a normal run finds its job already done here and the wait is zero; a pass that ended before the provider
 * answered would otherwise reach the exit with the lookup still running — neither the id nor the no-ID note is recorded,
 * and every short sync repeats the call. Bounded completion rather than cancellation, so the answer still lands; the
 * bound sits well past the fetch's own [AccountOwner.RECORD_TIMEOUT_MS], which is what limits a slow provider — it only
 * trips on a job wedged past that. A Ctrl-C teardown ([stopRequested]) keeps its old path: the job dies with the
 * cancelled pass.
 */
internal suspend fun drainIdentityJob(
    job: Job?,
    stopRequested: Boolean,
) {
    if (stopRequested) return
    runCatching { withTimeoutOrNull(IDENTITY_DRAIN_TIMEOUT_MS) { job?.join() } }
}

private const val IDENTITY_DRAIN_TIMEOUT_MS: Long = AccountOwner.RECORD_TIMEOUT_MS + 2_000L

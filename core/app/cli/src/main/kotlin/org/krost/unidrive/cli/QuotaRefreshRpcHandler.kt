package org.krost.unidrive.cli

import kotlinx.coroutines.CoroutineScope
import org.krost.unidrive.ipc.QuotaRefreshReply
import org.krost.unidrive.sync.IpcServer

/**
 * The `quota.refresh` verb (#1319; docs/dev/specs/unidrive-daemon-design.md section 4.19): the account's quota read now,
 * for a client that shows it when a person opens the view, where `daemon.status` serves a snapshot up to its TTL old.
 * READ class; it takes no members.
 *
 * - The reply is `{"ok":true,"quota":{…},"from_cache":true|false}`: `quota` is `daemon.status`'s object ([quotaStatusJson]),
 *   `from_cache` false when its values come from a fetch made or joined for this request
 *   ([QuotaSnapshotMonitor.refreshOnDemand]: the floor, the shared fetch, the failure that keeps the cached values).
 * - A provider without an account quota gets what `daemon.status` gives it: no `quota` member, so `{"ok":true}`.
 */
internal class QuotaRefreshRpcHandler(
    private val monitor: QuotaSnapshotMonitor,
    private val providerHasQuota: Boolean,
    // Where a fetch runs: the daemon's serve scope, so a caller that hangs up does not cancel the fetch other callers wait for.
    private val scope: CoroutineScope,
) {
    @Suppress("UNUSED_PARAMETER") // the verb takes no members; the signature is every handler's
    suspend fun handle(jsonRequest: String): String {
        if (!providerHasQuota) return QuotaRefreshReply().encode()
        val read = monitor.refreshOnDemand(scope)
        return QuotaRefreshReply(quota = quotaStatusJson(read.snapshot), fromCache = read.fromCache).encode()
    }

    companion object {
        /** The verb. */
        const val VERB = "quota.refresh"

        /** The `daemon.status` capability that says the daemon answers [VERB], listed where the provider reports an account quota. */
        const val CAPABILITY = "quota.refresh:v1"
    }
}

/**
 * Registers `quota.refresh` on [server] for every provider and answers the capabilities `daemon.status` lists for it: the
 * capability where the provider reports an account quota ([providerHasQuota]).
 */
internal fun registerQuotaRefreshVerb(
    server: IpcServer,
    monitor: QuotaSnapshotMonitor,
    providerHasQuota: Boolean,
    serveScope: CoroutineScope,
): List<String> {
    val handler = QuotaRefreshRpcHandler(monitor, providerHasQuota, serveScope)
    server.registerHandler(QuotaRefreshRpcHandler.VERB) { _, json -> handler.handle(json) }
    return listOfNotNull(QuotaRefreshRpcHandler.CAPABILITY.takeIf { providerHasQuota })
}

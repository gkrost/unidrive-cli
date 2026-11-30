package org.krost.unidrive.cli

import org.krost.unidrive.sync.IpcServer

/**
 * The `daemon.status` members that say how much a client may ask of the daemon at once (gkrost/unidrive-cli#445, contract
 * level 23). Additive and read-only; an older engine omits all three.
 *
 * - `upload_budget`: how many uploads the daemon runs at once, the guard's transfer semaphore (the provider's audited
 *   `maxConcurrentTransfers`, narrowed by the profile's `max_concurrent_transfers`). The uploads' own semaphore is fixed and
 *   a throttle does not narrow it (the download budget falls back to this very width), so this is the width at every moment.
 *   An upload beyond it waits in the daemon.
 * - `max_clients`: the connections the server serves at once ([IpcServer.maxClients], `UNIDRIVE_IPC_MAX_CLIENTS`).
 * - `max_request_bytes`: the longest request line the server accepts ([IpcServer.MAX_REQUEST_BYTES]).
 */
internal fun JsonMembers.putIpcLimits(
    uploadBudget: Int,
    maxClients: Int,
): JsonMembers =
    put("upload_budget", uploadBudget.toString())
        .put("max_clients", maxClients.toString())
        .put("max_request_bytes", IpcServer.MAX_REQUEST_BYTES.toString())

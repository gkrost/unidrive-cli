package org.krost.unidrive.hydration

import kotlinx.coroutines.flow.MutableSharedFlow
import java.nio.file.Files
import java.nio.file.Path

/**
 * gkrost/unidrive-cli#445: the upload's own first `uploading` (bytes_done 0), sent when it takes its transfer slot and before any
 * byte moves. `queued` says it waits; this says the wait is over, so a client starts its settle clock here and not at hand-over.
 * Only an upload under a handle sends it (the line names the handle); it is replayed to a reconnecting subscriber ([HydrationEvent.Uploading.slotStart]), the byte-progress lines are not.
 */
internal suspend fun announceUploadStart(
    events: MutableSharedFlow<HydrationEvent>,
    path: String,
    handleId: String?,
    cachePath: Path,
) {
    if (handleId == null) return
    val total = runCatching { Files.size(cachePath) }.getOrDefault(0L)
    events.emit(HydrationEvent.Uploading(path, handleId, 0L, total, slotStart = true))
}

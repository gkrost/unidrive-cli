package org.krost.unidrive.hydration

import org.krost.unidrive.io.LogPath
import org.krost.unidrive.telemetry.TransferHandle
import org.krost.unidrive.telemetry.TransferResult

// gkrost/unidrive-cli#1346: the terminal answer to a state read that failed before an upload's attempt loop: one failed
// Completed for the handle, the transfer recorded, and the row left pending wherever a rename put it — the next start
// replays it. Kept beside HydrationImpl so the hydration layer's largest file stays within its size-ratchet baseline.
internal suspend fun HydrationImpl.failedUploadCompletion(
    path: String,
    handleId: String,
    e: Exception,
    tx: TransferHandle?,
): HydrationEvent.Completed {
    runCatching { stateDb.markUploadFailed(path, java.time.Instant.now()) }
    val err = HydrationError.Generic(e.message ?: "upload failed")
    stampingEvents.emit(HydrationEvent.Failed(path, err, retryScheduled = false))
    tx?.finish(TransferResult.FAILED, errorClass = e.javaClass.simpleName, message = e.message)
    log.warn("upload of {} ended on a failed state read: the row stays pending for the next start", LogPath.of(path))
    log.debug("upload of {} ended on a failed state read", path)
    return HydrationEvent.Completed(path = path, handleId = handleId, direction = HydrationEvent.Completed.Direction.UPLOAD, ok = false, error = err)
}

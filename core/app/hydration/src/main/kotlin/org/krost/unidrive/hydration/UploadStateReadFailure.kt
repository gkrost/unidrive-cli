package org.krost.unidrive.hydration

import kotlinx.coroutines.CancellationException
import org.krost.unidrive.io.LogPath
import org.krost.unidrive.telemetry.TransferHandle
import org.krost.unidrive.telemetry.TransferResult

/** Ends the handle after a lookup failure. The target row may have moved, so leave it pending for replay. */
internal suspend fun HydrationImpl.failedUploadCompletion(
    path: String,
    handleId: String,
    e: Throwable,
    tx: TransferHandle?,
    attempted: Boolean = false,
): HydrationEvent.Completed {
    if (e is CancellationException || e !is Exception) throw e
    val err = HydrationError.Generic(e.message ?: "upload failed")
    stampingEvents.emit(HydrationEvent.Failed(path, err, retryScheduled = false))
    tx?.finish(TransferResult.FAILED, errorClass = e.javaClass.simpleName, message = e.message, attempted = attempted)
    log.warn("upload of {} ended on a failed state read: the row stays pending for the next start", LogPath.of(path))
    log.debug("upload of {} ended on a failed state read", path)
    return HydrationEvent.Completed(path = path, handleId = handleId, direction = HydrationEvent.Completed.Direction.UPLOAD, ok = false, error = err)
}

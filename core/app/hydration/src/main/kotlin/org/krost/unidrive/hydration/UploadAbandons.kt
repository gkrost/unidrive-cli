package org.krost.unidrive.hydration

import kotlinx.coroutines.CancellationException
import org.krost.unidrive.io.LogPath
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap

/**
 * gkrost/universal-drive-core#1385: the delete of a never-uploaded row first has the provider remove what the given-up upload of
 * the new file left in the cloud (a OneDrive session and the empty item it reserved, [org.krost.unidrive.CloudProvider.abandonNewUpload]),
 * because the row is its only record. A failure keeps the row: the unlink answers failed, with a warning naming the path, and the
 * next delete asks again. That is bounded: after [MAX_TRIES] failed deletes of the same path in a row, the delete goes on with a
 * warning that the cloud may keep an empty item there, so a cloud that keeps failing never makes the local file undeletable.
 */
internal class UploadAbandons(
    private val abandon: suspend (String) -> Unit,
) {
    private val failures = ConcurrentHashMap<String, Int>()

    /** Null when the delete of [path] may go on; else the answer that keeps its row. */
    @Suppress("TooGenericExceptionCaught") // whatever stops the abandon, the row stays for the next try
    suspend fun refusalOf(path: String): UnlinkResult? {
        try {
            abandon(path)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val tries = failures.merge(path, 1, Int::plus) ?: 1
            if (tries < MAX_TRIES) {
                log.warn("the upload of {} could not be abandoned ({}); the file stays until its delete is asked again", LogPath.of(path), e.javaClass.simpleName)
                log.debug("the upload of {} could not be abandoned: {}", path, e.message)
                return UnlinkResult.Failed(HydrationError.Generic(e.message ?: "the upload could not be abandoned"))
            }
            log.warn("the upload of {} could not be abandoned {} times ({}); the file goes, the cloud may keep an empty item at its path", LogPath.of(path), tries, e.javaClass.simpleName)
            log.debug("the upload of {} could not be abandoned {} times: {}", path, tries, e.message)
        }
        failures.remove(path)
        return null
    }

    companion object {
        const val MAX_TRIES: Int = 3
        private val log = LoggerFactory.getLogger(UploadAbandons::class.java)
    }
}

package org.krost.unidrive.hydration

import java.util.concurrent.ConcurrentHashMap

/**
 * The cold downloads of a mount that run now, one per path (the path's hydrate lock): the transfer that measures them
 * (gkrost/unidrive-cli#23, read by [progress]) and the staging file they write ([staging], for a streamed read, #1407).
 */
internal class RunningDownloads {
    private val transfers = ConcurrentHashMap<String, PauseGate.Transfer>()
    private val stagings = ConcurrentHashMap<String, StagedDownload>()

    /** Runs [block] as the download of [path]: registered for its length, removed when it ends however it ends. */
    suspend fun <T> track(
        path: String,
        transfer: PauseGate.Transfer,
        staging: StagedDownload,
        block: suspend () -> T,
    ): T {
        transfers[path] = transfer
        stagings[path] = staging
        try {
            return staging.countingDrops(block) // #1407: a streamed read counts the writers' drops of this staging
        } finally {
            transfers.remove(path, transfer)
            stagings.remove(path, staging)
        }
    }

    /** Bytes done and expected of the download of [path], null when none runs. */
    fun progress(path: String): MountEngine.DownloadProgress? = transfers[path]?.let { MountEngine.DownloadProgress(it.bytesDone(), it.bytesTotal) }

    /** The staging of the download of [path], null when none runs. */
    fun staging(path: String): StagedDownload? = stagings[path]
}

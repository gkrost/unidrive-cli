package org.krost.unidrive.hydration

import org.krost.unidrive.FrozenNames
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/**
 * The staging file of a hydration download and how many bytes have arrived in it (gkrost/unidrive-cli#23, #508).
 *
 * The mount hands the provider a staging path of its own (`<cache name>.hydrating-<uuid>`). The providers stream into a
 * staging file of THEIR own next to it and move that over the mount's path only at the end, so the mount's file stays
 * empty until then. Their name is the mount's name plus `.<random>.unidrive-tmp` (`writeStagedDownload`, localfs) or plus
 * `.unidrive-tmp` (Internxt). The random part means the provider's file cannot be named in advance: it is
 * found by listing the folder for the mount's name as a prefix.
 */
internal object HydrationStaging {
    const val PROVIDER_STAGING_SUFFIX = FrozenNames.STAGING_SUFFIX

    // The most a provider appends to the name it is given: `.` + a UUID + the suffix (writeStagedDownload).
    private const val PROVIDER_RESERVE_BYTES = 1 + 36 + PROVIDER_STAGING_SUFFIX.length
    private const val NAME_MAX_BYTES = 255

    /**
     * The mount's staging name for the cache file [cacheName]: `<cacheName>.hydrating-<uuid>`, or `.ud-<8 hex>.hydrating-<uuid>`
     * when that name would leave a provider no room for its own suffix inside one path component (archive#529). Without
     * the room the provider falls back to a short name of its own (`.ud-<hex>.unidrive-tmp`), which carries nothing of the
     * mount's name, and the bytes of the download could not be measured.
     */
    fun stagingName(cacheName: String): String {
        val suffix = ".hydrating-" + UUID.randomUUID()
        val bytes = cacheName.toByteArray(Charsets.UTF_8).size + suffix.length + PROVIDER_RESERVE_BYTES
        return if (bytes <= NAME_MAX_BYTES) cacheName + suffix else ".ud-" + UUID.randomUUID().toString().take(8) + suffix
    }

}

/**
 * One hydration download's staging, measured (gkrost/unidrive-cli#508): the bytes its current attempt has written, for the
 * stall watchdog and the readers' progress, and the bytes all its attempts moved, for the bandwidth meter.
 *
 * The provider's staging file is found by listing the folder once and then remembered: a sample stats one or two files,
 * however many readers poll and however many cached siblings the folder holds. The folder is listed again only while no
 * provider file is known (the attempt has not opened one yet, or it is gone: an attempt was abandoned, or the download ended).
 * Once the mount's own file holds bytes (the provider moved its file over it, or writes it directly) no listing is needed.
 *
 * An attempt the watchdog abandons ([attemptAbandoned]) takes its staging file with it, but its bytes crossed the line: the
 * most it was seen to hold is carried into [bytesMoved], so the meter is charged for every attempt, not only the last.
 *
 * A streamed read (#1407) takes one [snapshot] per poll, shared with the other readers of the download, and counts the drops
 * ([generation]): the writers' (`StagingDrops`, while [countingDrops] runs) and the abandoned attempts that held bytes.
 */
internal class StagedDownload(
    val path: Path,
) {
    @Volatile private var providerFile: Path? = null
    private var attemptMax = 0L
    private var carried = 0L
    private val listings = java.util.concurrent.atomic.AtomicInteger()
    private val drops = java.util.concurrent.atomic.AtomicLong()
    private val onDropped: () -> Unit = { drops.incrementAndGet() }
    private val sharing = Any()
    @Volatile private var shared: Snapshot? = null

    /**
     * How many times bytes a streamed read (#1407) may have read were dropped: a writer emptied or replaced the staging file,
     * or the watchdog abandoned an attempt that held bytes. A read that saw the file at one count and ends at another may hold
     * bytes of another attempt.
     */
    val generation: Long get() = drops.get()

    /** Runs [block], the download, with the writers' drops of this staging counted ([org.krost.unidrive.http.StagingDrops]). */
    suspend fun <T> countingDrops(block: suspend () -> T): T {
        org.krost.unidrive.http.StagingDrops.watch(path, onDropped)
        try {
            return block()
        } finally {
            org.krost.unidrive.http.StagingDrops.unwatch(path, onDropped)
        }
    }

    /**
     * One look at the staging for a streamed read (#1407): the [file] the current attempt writes (the mount's own once it holds
     * bytes, else the provider's; null while none is known), its [bytes], and the [generation] read before them, so a drop
     * between the look and the read's use of it is counted against the read, never missed.
     */
    class Snapshot internal constructor(
        val file: Path?,
        val bytes: Long,
        val generation: Long,
        internal val owner: StagedDownload,
        internal val seq: Long,
    )

    /**
     * A [Snapshot] for a reader whose previous one was [after]: a look another reader took since then is shared, so the readers
     * of one download list its folder about once per poll between them, not once each. A reader's first look is its own.
     */
    fun snapshot(after: Snapshot?): Snapshot =
        synchronized(sharing) {
            val latest = shared
            val seen = after?.takeIf { it.owner === this }?.seq
            if (latest != null && seen != null && latest.seq > seen) return latest
            val generation = drops.get()
            val (file, bytes) = sample()
            synchronized(this) { if (bytes > attemptMax) attemptMax = bytes }
            Snapshot(file, bytes, generation, this, (latest?.seq ?: 0L) + 1).also { shared = it }
        }

    /** How many times the folder was listed (tests). */
    internal val folderListings: Int get() = listings.get()

    /** The bytes the current attempt has written: the larger of the mount's file and the provider's. */
    fun bytes(): Long {
        val now = measure()
        synchronized(this) { if (now > attemptMax) attemptMax = now }
        return now
    }

    /** The bytes every attempt moved: those of the abandoned attempts and the most the current one was seen to hold. */
    fun bytesMoved(): Long {
        bytes()
        return synchronized(this) { carried + attemptMax }
    }

    /** The current attempt was abandoned (its staging file goes); the next one starts from no bytes. */
    fun attemptAbandoned() {
        val held =
            synchronized(this) {
                carried += attemptMax
                attemptMax.also { attemptMax = 0L }
            }
        providerFile = null
        if (held > 0L) drops.incrementAndGet()
    }

    private fun measure(): Long = sample().second

    // The file the current attempt writes and its length, from one look (null and 0: none known).
    private fun sample(): Pair<Path?, Long> {
        val own = sizeOrNull(path) ?: 0L
        if (own > 0L) return path to own
        providerFile?.let { known -> sizeOrNull(known)?.let { return known to it } }
        val found = findProviderFile() ?: return null to 0L
        providerFile = found
        return sizeOrNull(found)?.let { found to it } ?: (null to 0L)
    }

    // The largest file named after the mount's staging name with the providers' suffix (see [HydrationStaging]).
    private fun findProviderFile(): Path? {
        listings.incrementAndGet()
        val name = path.fileName.toString()
        return runCatching {
            Files.newDirectoryStream(path.parent) { p ->
                val n = p.fileName.toString()
                n.length > name.length && n.startsWith(name) && n.endsWith(HydrationStaging.PROVIDER_STAGING_SUFFIX) &&
                    !n.endsWith(".resume${FrozenNames.STAGING_SUFFIX}") && !n.endsWith(".resume-new${FrozenNames.STAGING_SUFFIX}")
            }.use { stream -> stream.maxByOrNull { sizeOrNull(it) ?: -1L } }
        }.getOrNull()
    }

    // java.io.File reports a missing file as length 0 without throwing; Files.size throws NoSuchFileException on every poll (#1087).
    private fun sizeOrNull(p: Path): Long? {
        val f = p.toFile()
        val length = f.length()
        return if (length == 0L && !f.exists()) null else length
    }
}

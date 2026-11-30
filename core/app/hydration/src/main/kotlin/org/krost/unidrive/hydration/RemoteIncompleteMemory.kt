package org.krost.unidrive.hydration

import org.krost.unidrive.PermanentDownloadFailureException
import org.krost.unidrive.RemoteContentRefusedDownloadException
import org.krost.unidrive.RemoteContentRefusedForVersionException
import org.krost.unidrive.RemoteIncompleteDownloadException
import org.krost.unidrive.sync.model.SyncEntry
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * What the daemon remembers of the cloud objects it found incomplete: the stored object is of a different size than
 * the drive reports (shorter, a truncated upload, or longer), so every download is refused with `remote_incomplete`. Without a memory each read or pin of such an
 * object asks the provider again (metadata calls and a GET answered with its headers) and logs again.
 *
 * The same holds for an object whose content failed its integrity check (`content_refused`): the provider refuses it
 * only after it downloaded the whole ciphertext, so each repeat would read the full object again to the same end.
 * Both are remembered here, each recalled with its own token.
 *
 * Keyed by remote id, in memory only: a restart forgets, and the first read afterwards asks once more. An entry
 * answers repeats only while the row still describes the same cloud version it was recorded against (size, hash,
 * modification time, the provider's version token and the content id, so a re-upload or a repaired object is noticed at
 * the next read) and for [ttlMs]; after that one real attempt revalidates it (a success removes it, a refusal records it
 * afresh).
 *
 * gkrost/unidrive-cli#438: the engine's own integrity check (`verify_integrity`) refusing the bytes against the row's
 * recorded hash is remembered the same way, with no [ttlMs]: the same version reads the same bytes, so only a new version
 * of the row (a changed hash, version token or content id, which a cloud file that changed while it was read brings with
 * the next listing) asks again. A provider's [RemoteContentRefusedForVersionException] (a plain file under X-tra) is kept the
 * same way.
 */
internal class RemoteIncompleteMemory(
    @Volatile var ttlMs: Long = DEFAULT_TTL_MS,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private data class Version(
        val size: Long,
        val hash: String?,
        val modified: Instant?,
        val versionToken: String?,
        val contentId: String?,
    )

    private data class Seen(
        val refusal: Refusal,
        val observedAtMs: Long,
        val version: Version,
        // True for a refusal no time revalidates (the engine's own hash mismatch): only another version does.
        val untilVersionChanges: Boolean = false,
    )

    private sealed interface Refusal {
        data class Incomplete(
            val storedBytes: Long,
            val declaredBytes: Long,
        ) : Refusal

        data class ContentRefused(
            val reason: String,
        ) : Refusal
    }

    private val seen = ConcurrentHashMap<String, Seen>()

    // Never cleared: the WARN of an object is logged once per daemon run.
    private val warned = ConcurrentHashMap.newKeySet<String>()

    /** How many objects are remembered as truncated (what `daemon.status.remote_incomplete.count` reports). */
    val count: Int get() = seen.values.count { it.refusal is Refusal.Incomplete }

    /**
     * The refusal to answer a read of [entry] with, or null when the provider has to be asked: nothing remembered,
     * the cloud version differs from the remembered one (the entry is dropped), or the entry is older than [ttlMs]
     * (kept until the attempt it makes ends).
     */
    fun recall(entry: SyncEntry): PermanentDownloadFailureException? {
        val id = idOf(entry) ?: return null
        val s = seen[id] ?: return null
        if (s.version != versionOf(entry)) {
            seen.remove(id, s)
            return null
        }
        if (!s.untilVersionChanges && clock() - s.observedAtMs >= ttlMs) return null
        return when (val r = s.refusal) {
            is Refusal.Incomplete -> {
                val comparison = if (r.storedBytes < r.declaredBytes) "shorter" else "longer"
                RemoteIncompleteDownloadException(
                    "Stored object is $comparison than the size the drive reports: ${r.storedBytes} of ${r.declaredBytes} bytes " +
                        "(remembered, the provider was not asked again)",
                    storedBytes = r.storedBytes,
                    declaredBytes = r.declaredBytes,
                )
            }
            is Refusal.ContentRefused ->
                RemoteContentRefusedDownloadException(
                    "Content refused: ${r.reason} (remembered, the provider was not asked again)",
                    reason = r.reason,
                )
        }
    }

    /** Records the provider's refusal of [entry]; true the first time in this run for this object (the WARN is due). */
    fun remember(
        entry: SyncEntry,
        refusal: PermanentDownloadFailureException,
        untilVersionChanges: Boolean = false,
    ): Boolean {
        val id = idOf(entry) ?: return false
        val remembered =
            when (refusal) {
                is RemoteIncompleteDownloadException -> Refusal.Incomplete(refusal.storedBytes, refusal.declaredBytes)
                is RemoteContentRefusedDownloadException -> Refusal.ContentRefused(refusal.reason)
                else -> return false
            }
        // A provider's version-bound refusal outlives [ttlMs] only on a row that names its revision: size and modification time
        // alone can stay the same over a repaired object (gkrost/unidrive-cli#1157).
        val bound = untilVersionChanges || (refusal is RemoteContentRefusedForVersionException && namesRevision(entry))
        seen[id] = Seen(remembered, clock(), versionOf(entry), bound)
        return warned.add(id)
    }

    /** The object downloaded whole: it is not truncated or refused (any more). */
    fun forget(entry: SyncEntry) {
        idOf(entry)?.let { seen.remove(it) }
    }

    private fun idOf(entry: SyncEntry): String? = entry.remoteId?.takeIf { it.isNotEmpty() }

    private fun namesRevision(entry: SyncEntry) = listOf(entry.remoteHash, entry.remoteVersion, entry.remoteContentId).any { !it.isNullOrEmpty() }

    private fun versionOf(entry: SyncEntry) =
        Version(entry.remoteSize, entry.remoteHash, entry.remoteModified, entry.remoteVersion, entry.remoteContentId)

    companion object {
        /** One hour: after it the next read revalidates with one real attempt. */
        const val DEFAULT_TTL_MS: Long = 60L * 60 * 1000

        /** gkrost/unidrive-cli#438: the `content_refused` reason of a download whose bytes do not hash to the row's recorded hash. */
        const val HASH_MISMATCH_REASON = "hash_mismatch"
    }
}

/**
 * Runs a download whose version-bound refusal ([RemoteContentRefusedForVersionException]) is passed on as a plain
 * [RemoteContentRefusedDownloadException], which [RemoteIncompleteMemory] keeps for its TTL only: for the read of another id
 * than the row's, whose refusal would otherwise be kept under the row's id until the row changes (gkrost/unidrive-cli#1157).
 */
internal inline fun <T> refusedForTtlOnly(download: () -> T): T =
    try {
        download()
    } catch (e: RemoteContentRefusedForVersionException) {
        throw RemoteContentRefusedDownloadException(e.message.orEmpty(), e.reason, e)
    }

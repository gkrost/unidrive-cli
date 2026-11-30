package org.krost.unidrive.xtra

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.krost.unidrive.CapabilityResult
import org.krost.unidrive.CloudItem
import org.krost.unidrive.CloudProvider
import org.krost.unidrive.DeltaPage
import org.krost.unidrive.ScanContext
import org.krost.unidrive.TrashItem

/**
 * The listing half of the X-tra layer (client-side encryption of a profile's file content, config key
 * `xtra_encryption`): every item this decorator hands up answers the plaintext size. What the provider stores is
 * the header plus the sealed content of [strategy], so its listed size is the ciphertext's — while the engines'
 * size contracts hold what a listing said against the bytes a download writes (the mount's #80 size confirmation,
 * the mirror's completeness check, the warm-cache size match and the incomplete-hydration guard), and those bytes
 * are the plaintext. A bounded prefix read selects the strategy named by each stored header before
 * [XtraEncryptionStrategy.plaintextSizeOf] inverts its overhead. An unknown or malformed header leaves the stored
 * size unchanged; its download fails closed. Trash entries have no readable path, so their stored sizes stay raw.
 *
 * A listing carries no header, so a file written under another algorithm than [strategy]'s is sized with
 * [strategy]'s overhead: a wrong plaintext size, or the ciphertext's. Its download is refused anyway
 * ([XtraAlgorithmMismatchException]); once the profile names its algorithm again the next listing sizes it right, and
 * the mount's #80 confirmation takes a download shorter than a stale row's size off this decorator's [getMetadata].
 *
 * The content half (the cipher, the receipts, the hash answers) lives in [XtraEncryptedProvider]; the CLI wires
 * the listings decorator below the cipher, so both halves see the same provider.
 */
class XtraPlaintextListings(
    private val inner: CloudProvider,
    private val strategy: XtraEncryptionStrategy,
) : CloudProvider by inner {
    private data class CacheKey(val id: String, val path: String, val size: Long, val revision: String)

    private val algorithmCache = object : LinkedHashMap<CacheKey, Byte>(512, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<CacheKey, Byte>?): Boolean = size > 4096
    }

    private val sizingStrategies: Map<Byte, XtraEncryptionStrategy> by lazy {
        listOf(
            strategy,
            AesGcmStrategy(lazy { error("Sizing does not load keys") }),
            AesGcmStrategy.symmetric(lazy { error("Sizing does not load keys") }),
            AgeV1Strategy(lazy { error("Sizing does not load keys") }, { error("Sizing does not request a passphrase") }),
            TinkStreamingStrategy(lazy { error("Sizing does not load keys") }, { error("Sizing does not request a passphrase") }),
        ).associateBy { it.algorithmId }
    }

    private suspend fun CloudItem.plaintextSizedFromHeader(): CloudItem {
        if (isFolder || deleted) return this
        if (trashed || accessRevoked) return this
        // An empty object holds no header, and a ranged read of it is refused (S3 answers 416).
        if (size == 0L) return this
        val cacheKey = (version ?: contentId ?: hash)?.let { CacheKey(id, path, size, it) }
        val cached = cacheKey?.let { synchronized(algorithmCache) { algorithmCache[it] } }
        val algorithm =
            cached ?: try {
                XtraHeader.algorithmId(inner.readContentPrefix(id, path, 6)) ?: return this
            } catch (_: UnsupportedOperationException) {
                // A provider that cannot read a bounded prefix: the profile's own strategy sizes the item, as before.
                return plaintextSized(strategy)
            }
        if (cached == null && cacheKey != null) synchronized(algorithmCache) { algorithmCache[cacheKey] = algorithm }
        val storedStrategy = sizingStrategies[algorithm] ?: return this
        return plaintextSized(storedStrategy)
    }

    private suspend fun List<CloudItem>.plaintextSizedItems(): List<CloudItem> =
        chunked(4).flatMap { group -> coroutineScope { group.map { async { it.plaintextSizedFromHeader() } }.awaitAll() } }

    override suspend fun listChildren(path: String): List<CloudItem> = inner.listChildren(path).plaintextSizedItems()

    override suspend fun getMetadata(path: String): CloudItem = inner.getMetadata(path).plaintextSizedFromHeader()

    override suspend fun delta(
        cursor: String?,
        onPageProgress: ((Int) -> Unit)?,
        scanContext: ScanContext?,
    ): DeltaPage =
        inner.delta(cursor, onPageProgress, scanContext).let { page ->
            page.copy(items = page.items.plaintextSizedItems())
        }

    override suspend fun deltaWithShared(cursor: String?): CapabilityResult<DeltaPage> =
        when (val result = inner.deltaWithShared(cursor)) {
            is CapabilityResult.Success ->
                CapabilityResult.Success(result.value.copy(items = result.value.items.plaintextSizedItems()))
            is CapabilityResult.Unsupported -> result
        }

    override suspend fun deltaFromLatest(scanContext: ScanContext?): CapabilityResult<DeltaPage> =
        when (val result = inner.deltaFromLatest(scanContext)) {
            is CapabilityResult.Success ->
                CapabilityResult.Success(result.value.copy(items = result.value.items.plaintextSizedItems()))
            is CapabilityResult.Unsupported -> result
        }

    override suspend fun move(
        fromPath: String,
        toPath: String,
    ): CloudItem = inner.move(fromPath, toPath).plaintextSizedAfterMove()

    override suspend fun moveById(
        remoteId: String,
        fromPath: String,
        toPath: String,
    ): CloudItem = inner.moveById(remoteId, fromPath, toPath).plaintextSizedAfterMove()

    // The move already happened: a failed prefix read leaves the stored size (the next listing sizes it) instead of
    // reporting a failure for a move a retry would find gone. Cancellation still propagates.
    private suspend fun CloudItem.plaintextSizedAfterMove(): CloudItem =
        try {
            plaintextSizedFromHeader()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            this
        }

    override suspend fun listTrash(): List<TrashItem> = inner.listTrash()
}

// The upload reply already knows which strategy wrote the file; listing replies select from the header above.
internal fun CloudItem.plaintextSized(strategy: XtraEncryptionStrategy): CloudItem =
    strategy.plaintextSizeOf(size)?.let { copy(size = it) } ?: this

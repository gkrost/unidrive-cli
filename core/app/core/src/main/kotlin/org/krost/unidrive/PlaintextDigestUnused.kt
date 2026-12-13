package org.krost.unidrive

import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

/**
 * In the coroutine context of a [CloudProvider.downloadWithHash] or [CloudProvider.downloadByIdWithHash] call whose caller
 * will not use the receipt's [DownloadReceipt.plaintextSha256]: the row names its content by the provider's own hash, so no
 * local SHA-256 is recorded (`Transfers.withLocalHash`), or a wrapper replaces the digest with one of its own (X-tra hashes
 * the plaintext it decrypted). A provider that computes the SHA-256 only for the receipt may then skip it; every other
 * field of the receipt is answered as before. A receipt without a digest is always safe: each reader of one falls back to
 * reading the file.
 */
object PlaintextDigestUnused : CoroutineContext.Element, CoroutineContext.Key<PlaintextDigestUnused> {
    override val key: CoroutineContext.Key<*> get() = this
}

/** False inside [PlaintextDigestUnused]: the caller of this download discards the receipt's SHA-256. */
suspend fun plaintextDigestWanted(): Boolean = coroutineContext[PlaintextDigestUnused] == null

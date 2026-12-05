package org.krost.unidrive

/**
 * The hash format of a provider's `remoteHash` strings, returned from [CloudProvider.hashAlgorithm] for
 * post-transfer verification. Null means the provider has no verifiable hash: callers MUST treat that as
 * "skip verification", never "verification passed".
 */
sealed class HashAlgorithm {
    /** OneDrive's QuickXorHash, encoded Base64. */
    object QuickXor : HashAlgorithm()

    /**
     * Plain MD5, lowercase hex, matching simple S3 ETags. A multipart ETag (`<hex>-<n>`) cannot be verified this
     * way and callers must skip it.
     */
    object Md5Hex : HashAlgorithm()

    /** SHA-256, lowercase hex. */
    object Sha256Hex : HashAlgorithm()

    /**
     * Dropbox's `content_hash`, lowercase hex: the file is split into 4 MiB blocks (the last one may be shorter),
     * each block is hashed with SHA-256, and the SHA-256 of the concatenated block digests is the result. An empty
     * file has no blocks, so its hash is the SHA-256 of nothing.
     */
    object DropboxContentHash : HashAlgorithm()
}

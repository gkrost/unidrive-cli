package org.krost.unidrive.io

import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

private const val DIGEST_BUFFER_BYTES = 64 * 1024

/**
 * Test seam: called on the calling thread as [fileDigestHex] starts, so a test can tell which thread hashed a file
 * (the sync engine must not do it on its event loop). Public because tests in another module use it.
 */
@Volatile
var fileDigestObserver: ((Path) -> Unit)? = null

/**
 * The lower-case hex digest of [path] under the JCA [algorithm], in constant memory. Nothing is caught: I/O failures
 * propagate, and an unknown [algorithm] fails with `NoSuchAlgorithmException` before the file is opened.
 */
fun fileDigestHex(
    path: Path,
    algorithm: String,
): String {
    fileDigestObserver?.invoke(path)
    val digest = MessageDigest.getInstance(algorithm)
    Files.newInputStream(path).use { input ->
        val buffer = ByteArray(DIGEST_BUFFER_BYTES)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
    }
    return HexFormat.of().formatHex(digest.digest())
}

fun fileSha256Hex(path: Path): String = fileDigestHex(path, "SHA-256")

/** The [org.krost.unidrive.UploadSource] form of [fileDigestHex]; a source with a real file goes through it, so [fileDigestObserver] still sees it. */
fun sourceDigestHex(
    source: org.krost.unidrive.UploadSource,
    algorithm: String,
): String {
    source.localPath?.let { return fileDigestHex(it, algorithm) }
    val digest = MessageDigest.getInstance(algorithm)
    source.open(0).use { input ->
        val buffer = ByteArray(DIGEST_BUFFER_BYTES)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
    }
    return HexFormat.of().formatHex(digest.digest())
}

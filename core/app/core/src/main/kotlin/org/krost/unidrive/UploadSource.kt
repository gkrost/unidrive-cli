package org.krost.unidrive

import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

/**
 * What an upload reads (GHSA-2gr6 item 2, docs/dev/specs/xtra-streaming.md): the bytes a provider sends, with what every
 * provider needs before the first byte. A [Path] gives all of it; a stream does not, so a source that is no file (X-tra's
 * re-derived ciphertext) has to promise the same:
 *
 * - [length] is exact and known up front (Content-Length, session and multipart creation, part counts);
 * - [open] gives a fresh stream at any absolute offset, any number of times and concurrently (chunk and part re-sends,
 *   session resume, digest passes);
 * - [modifiedMillis] and [createdMillis] are the times the provider records as the item's own (the plaintext's, never a
 *   temp file's);
 * - [resumeKey] is the identity of the provider's resume records; null means this upload never resumes (nothing written,
 *   nothing read);
 * - [ensureUnchanged] throws [UploadSourceChangedException] when the bytes behind the source changed since it was made.
 */
interface UploadSource {
    val length: Long

    val modifiedMillis: Long

    val createdMillis: Long?

    val resumeKey: String?

    /** The real file behind the source, when there is one (logging, a provider's fast local copy); null for a derived source. */
    val localPath: Path?

    /** A fresh stream positioned at [offset] (0 ≤ offset ≤ [length]); the caller closes it. */
    fun open(offset: Long = 0): InputStream

    /** Throws [UploadSourceChangedException] when the bytes behind the source are no longer the ones it was made from. */
    fun ensureUnchanged()
}

/** The bytes behind an [UploadSource] changed during the upload: the upload must start over (a retryable condition). */
class UploadSourceChangedException(
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

/**
 * A plain file as an [UploadSource]: what every upload of a local file is. [length] and the times are read once, at
 * construction; [ensureUnchanged] compares the size and the modification time again; [resumeKey] is the absolute path
 * string, which is what the providers' resume stores were keyed on before sources existed.
 */
class PathUploadSource(
    val path: Path,
) : UploadSource {
    private val attributes: BasicFileAttributes = Files.readAttributes(path, BasicFileAttributes::class.java)

    override val length: Long = attributes.size()

    override val modifiedMillis: Long = attributes.lastModifiedTime().toMillis()

    override val createdMillis: Long? = attributes.creationTime()?.toMillis()

    override val resumeKey: String = path.toAbsolutePath().toString()

    override val localPath: Path = path

    override fun open(offset: Long): InputStream {
        require(offset in 0..length) { "offset $offset outside 0..$length" }
        val input = Files.newInputStream(path)
        try {
            input.skipNBytes(offset)
        } catch (e: java.io.EOFException) {
            input.close()
            throw UploadSourceChangedException("$path ended before offset $offset", e)
        } catch (e: IOException) {
            input.close()
            throw e
        }
        return input
    }

    override fun ensureUnchanged() {
        val now =
            try {
                Files.readAttributes(path, BasicFileAttributes::class.java)
            } catch (e: IOException) {
                throw UploadSourceChangedException("$path is gone or unreadable: ${e.message}", e)
            }
        if (now.size() != length || now.lastModifiedTime().toMillis() != modifiedMillis) {
            throw UploadSourceChangedException(
                "$path changed during the upload: size $length → ${now.size()}, mtime $modifiedMillis → ${now.lastModifiedTime().toMillis()}",
            )
        }
    }
}

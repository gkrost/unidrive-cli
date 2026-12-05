package org.krost.unidrive

import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

/**
 * What an upload reads, with what every provider needs before the first byte (see docs/dev/specs/xtra-streaming.md).
 * A source that is no file (X-tra's re-derived ciphertext) must promise the same as a [Path]:
 *
 * - [length] is exact and known up front (Content-Length, session and multipart creation, part counts);
 * - [open] gives a fresh, caller-closed stream at any offset in `0..length` (EOF included), any number of times and
 *   concurrently;
 * - [modifiedMillis] and [createdMillis] are the times the provider records as the item's own (the plaintext's, never a
 *   temp file's);
 * - [resumeKey] identifies the provider's resume records; null means this upload never resumes;
 * - [ensureUnchanged] throws [UploadSourceChangedException] when the bytes behind the source changed since it was made.
 */
interface UploadSource {
    val length: Long

    val modifiedMillis: Long

    val createdMillis: Long?

    val resumeKey: String?

    /** The real file behind the source; null for a derived source. */
    val localPath: Path?

    fun open(offset: Long = 0): InputStream

    fun ensureUnchanged()
}

/** The bytes behind an [UploadSource] changed during the upload; retryable, from the start. */
class UploadSourceChangedException(
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

/** A plain file as an [UploadSource]. [length] and the times are read once; [ensureUnchanged] compares size and mtime again; [resumeKey] is the absolute path. */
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

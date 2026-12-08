package org.krost.unidrive.io

import org.krost.unidrive.http.UrlRedaction
import org.slf4j.LoggerFactory
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * How a cloud path is named in a WARN or ERROR line: a 12-hex-character HMAC-SHA256 of the path under a random key
 * that is made on first use and lives owner-only in the config folder. The same path gives the same text within one
 * install, so lines about one file can be matched, and another install, or anyone without the key, cannot turn the text
 * back into a path or test a guess. A converted site logs the clear path at DEBUG beside its WARN.
 *
 * Without [use], or when the key file cannot be read or made, a key lives in memory for the process: the text is still
 * a hash, stable until the process ends. The clear path is never the fallback.
 */
public object LogPath {
    private val log = LoggerFactory.getLogger(LogPath::class.java)

    internal const val KEY_FILE: String = "log-path.key"

    private val processKey: ByteArray by lazy { newKey() }

    private class State(
        val key: ByteArray,
        roots: List<String>,
        ignoreRootCase: Boolean,
    ) {
        // The roots, longest first, with no boundary that ends a match: an apostrophe, a bracket or ", " can sit
        // inside a file name, so a path is only ever hashed whole (message). On Windows a root matches any case.
        val rootsPattern: Regex? =
            roots.takeIf { it.isNotEmpty() }?.let { r ->
                val alternatives = r.sortedByDescending { it.length }.joinToString("|") { Regex.escape(it) }
                Regex("(?:$alternatives)", if (ignoreRootCase) setOf(RegexOption.IGNORE_CASE) else emptySet())
            }
    }

    @Volatile private var state: State? = null

    /** Reads or makes the key in [configDir] and remembers [roots] (sync roots, mount roots) for [message]. */
    public fun use(
        configDir: Path,
        roots: Collection<Path> = emptyList(),
    ) {
        use(configDir, roots, ignoreRootCase = Os.isWindows())
    }

    internal fun use(
        configDir: Path,
        roots: Collection<Path>,
        ignoreRootCase: Boolean,
    ) {
        state =
            State(
                loadKey(configDir.resolve(KEY_FILE)),
                roots.map { it.toString() }.filter { it.isNotEmpty() },
                ignoreRootCase,
            )
    }

    internal fun reset() {
        state = null
    }

    public fun of(path: Path): String = of(path.toString())

    public fun of(path: String): String = hash(current().key, path)

    /**
     * [text] hashed in full and redacted for urls, when [text] itself is a path under a known root. A line with words
     * around the path cannot be split — an apostrophe, a bracket or ", " can sit inside a file name — and gives null:
     * the caller keeps the full line at DEBUG and logs a fixed reason at WARN. A text without a known root is only
     * redacted for urls.
     */
    public fun message(text: String): String? {
        val s = current()
        val matches = s.rootsPattern?.findAll(text)?.toList() ?: emptyList()
        if (matches.isEmpty()) return UrlRedaction.redact(text)
        if (matches.size != 1 || matches.single().range.first != 0) return null
        return UrlRedaction.redact(hash(s.key, text))
    }

    private fun current(): State = state ?: State(processKey, emptyList(), ignoreRootCase = false)

    @Suppress("TooGenericExceptionCaught") // whatever goes wrong with the key, logging goes on with the process key
    private fun loadKey(keyFile: Path): ByteArray =
        try {
            readKey(keyFile) ?: makeKey(keyFile) ?: readKey(keyFile) ?: fallback("it is not a key")
        } catch (e: Exception) {
            fallback(e.javaClass.simpleName)
        }

    private fun readKey(keyFile: Path): ByteArray? =
        if (Files.isRegularFile(keyFile)) Files.readAllBytes(keyFile).takeIf { it.size == KEY_BYTES } else null

    // Written to an owner-only temp file and linked into place, so a second process never reads a half-written key.
    private fun makeKey(keyFile: Path): ByteArray? {
        val key = newKey()
        val temp = keyFile.resolveSibling("$KEY_FILE.${System.nanoTime()}.tmp")
        try {
            Files.write(createOwnerOnlyFile(temp), key)
            Files.createLink(keyFile, temp)
            return key
        } catch (_: FileAlreadyExistsException) {
            return null
        } finally {
            try {
                Files.deleteIfExists(temp)
            } catch (_: IOException) {
                // the temp file is owner-only; nothing more to do
            }
        }
    }

    private fun fallback(why: String): ByteArray {
        log.warn("The path hash key {} cannot be used ({}); hashes last until this process ends", KEY_FILE, why)
        return processKey
    }
}

private const val KEY_BYTES = 32
private const val HASH_CHARS = 12
private const val ALGORITHM = "HmacSHA256"

private fun newKey(): ByteArray = ByteArray(KEY_BYTES).also { SecureRandom().nextBytes(it) }

private fun hash(
    key: ByteArray,
    path: String,
): String {
    val mac = Mac.getInstance(ALGORITHM).apply { init(SecretKeySpec(key, ALGORITHM)) }
    return mac.doFinal(path.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }.take(HASH_CHARS)
}

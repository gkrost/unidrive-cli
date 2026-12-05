package org.krost.unidrive.http

/**
 * The part of a server's error body an exception text may quote: short, on one line, without what the body may
 * hold beside the reason. An exception text becomes a log line, an IPC reply, an audit entry and a notification,
 * and a gateway can echo a token, key or signed URL. [truncateErrorBody] passes JSON through whole; this stays
 * bounded whatever the body is.
 *
 * Kept: field names, short words and numbers (`retry_after`, an error class such as `MissingUploadsError`).
 * Masked: the value of a field named like a secret, a bearer token, an e-mail address, a UUID, a long hex id,
 * any long opaque string, and the query of every URL ([UrlRedaction]). The cut comes last, so it never leaves
 * half a secret behind.
 */
object ErrorBodyExcerpt {
    const val DEFAULT_MAX_CHARS = 300

    // The regexes see at most this much of a body; the rest is never quoted.
    private const val SCAN_LIMIT = 16_384

    private const val REDACTED = "<redacted>"
    private const val ID = "<id>"

    private val whitespace = Regex("""\s+""")

    // A JSON string field whose name says it holds a secret; the value goes, the name stays.
    private val secretField =
        Regex(
            """(?i)("[^"\\]*(?:token|secret|password|passwd|mnemonic|jwt|key|auth|credential|signature|cookie|session)[^"\\]*"\s*:\s*)"(?:[^"\\]|\\.)*"""",
        )

    // A JWT (base64url of a JSON object, `eyJ`), with or without its further segments.
    private val bearerToken = Regex("""eyJ[A-Za-z0-9_-]{8,}(?:\.[A-Za-z0-9_-]*)*""")
    private val email = Regex("""[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}""")
    private val uuid = Regex("""(?i)\b[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\b""")
    private val hexId = Regex("""(?i)\b[0-9a-f]{24,}\b""")

    // 32 or more token-alphabet characters mixing upper case, lower case and digits, as a random key does; no word,
    // slug or documentation path (`error-524`) looks like that.
    private const val TOKEN_CHAR = "[A-Za-z0-9+/_-]"
    private val opaque =
        Regex("""(?<!$TOKEN_CHAR)(?=$TOKEN_CHAR*[A-Z])(?=$TOKEN_CHAR*[a-z])(?=$TOKEN_CHAR*\d)$TOKEN_CHAR{32,}={0,2}""")

    /** [body] as an exception text may quote it: at most [maxChars] characters plus a length note. */
    fun of(
        body: String,
        maxChars: Int = DEFAULT_MAX_CHARS,
    ): String {
        if (body.isBlank()) return "<empty body>"
        val shaped = truncateErrorBody(body.take(SCAN_LIMIT))
        val oneLine = whitespace.replace(shaped.trim(), " ")
        val masked = mask(oneLine)
        if (masked.length <= maxChars && body.length <= SCAN_LIMIT) return masked
        return masked.take(maxChars).trimEnd() + " … [${body.length} chars]"
    }

    private fun mask(text: String): String {
        var out = secretField.replace(text) { "${it.groupValues[1]}\"$REDACTED\"" }
        out = UrlRedaction.redact(out)
        out = bearerToken.replace(out, REDACTED)
        out = email.replace(out, "<email>")
        out = uuid.replace(out, ID)
        out = hexId.replace(out, ID)
        out = opaque.replace(out, REDACTED)
        return out
    }
}

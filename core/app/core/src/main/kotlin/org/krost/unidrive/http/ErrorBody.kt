package org.krost.unidrive.http

import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException

/**
 * Collapses a non-JSON HTTP error body (HTML error page, captive-portal redirect, vendor 503 template) to a
 * first-line preview plus a char count; a JSON body passes through unchanged. One SharePoint 503 body is ~60
 * lines of inline CSS, which would otherwise drown the diagnostic hint and bloat `unidrive.log`.
 */
public fun truncateErrorBody(body: String): String {
    val trimmed = body.trimStart()
    if (trimmed.startsWith("{") || trimmed.startsWith("[")) return body
    val firstLine =
        body
            .lineSequence()
            .firstOrNull()
            ?.trim()
            .orEmpty()
            .take(200)
    val totalLen = body.length
    return if (totalLen <= 200) body else "$firstLine … [$totalLen chars, non-JSON body truncated]"
}

/**
 * Reads at most [maxBytes] off the raw response channel for diagnostics (HTML body sniff in error paths) and
 * runs the result through [truncateErrorBody]. `bodyAsText()` would materialise the whole response: a CDN that
 * misreports a 2.3 GB binary as `text/html` would OOM the diagnostic path. Returns `<body unavailable>` on any
 * failure but a cancellation, so a diagnostic never crashes its caller.
 */
@Suppress("TooGenericExceptionCaught") // a diagnostic read: any failure but a cancellation is "unavailable"
public suspend fun readBoundedErrorBody(
    response: HttpResponse,
    maxBytes: Int = 4096,
): String =
    try {
        readBoundedText(response.bodyAsChannel(), maxBytes)
    } catch (e: CancellationException) {
        throw e // a cancelled caller is cancelled, not handed a string
    } catch (_: Exception) {
        "<body unavailable>"
    }

// readAvailable returns whatever is buffered, not maxBytes: a body in several segments (a throttle answer with its
// retry hint at the end) needs a loop up to the bound or the end.
internal suspend fun readBoundedText(
    channel: ByteReadChannel,
    maxBytes: Int,
): String {
    val buf = ByteArray(maxBytes)
    var filled = 0
    while (filled < maxBytes) {
        val read = channel.readAvailable(buf, filled, maxBytes - filled)
        if (read < 0) break
        filled += read
    }
    return truncateErrorBody(String(buf, 0, filled, Charsets.UTF_8))
}

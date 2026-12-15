package org.krost.unidrive.http

import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.contentLength
import io.ktor.http.contentType
import java.io.IOException

/**
 * Throws [HtmlInsteadOfContentException] when a download response is `text/html`, before any byte is written.
 *
 * CDN edges sometimes answer 200 with HTML (captive portal, throttle redirect, expired-URL login page) instead of
 * the file. Written to disk that is a small HTML file in place of the user's data; for Internxt it is silent
 * corruption, since AES-CTR turns the HTML into high-entropy garbage that passes the NUL-stub sweep.
 *
 * Call at the top of every streaming-download `execute { response -> }` block. The message carries status,
 * content type, [contextMsg] and a 200-char snippet, read with a bound ([readBoundedErrorBody]) because a CDN
 * can attach a multi-GB body to a fake `text/html` response.
 *
 * A file that really is HTML (#1550: its name or the provider's MIME type says so) is served as `text/html` too. For
 * it pass [expectHtml]: the response is let through, unless it declares a length other than [expectedSize] (a
 * throttle or login page is rarely the size of the file it stands in for). Not a hash check; the caller's own
 * truncation and integrity checks still apply.
 */
public suspend fun assertNotHtml(
    response: HttpResponse,
    contextMsg: String? = null,
    expectHtml: Boolean = false,
    expectedSize: Long? = null,
) {
    val ct = response.contentType()
    if (ct != null && ct.match(ContentType.Text.Html)) {
        if (expectHtml) {
            val declared = response.contentLength()
            if (expectedSize == null || declared == null || declared == expectedSize) return
        }
        val snippet = readBoundedErrorBody(response, maxBytes = 4096).take(200)
        val ctxLabel = contextMsg?.let { " [$it]" }.orEmpty()
        throw HtmlInsteadOfContentException(
            "Download returned HTML instead of file bytes (status=${response.status.value}, " +
                "Content-Type=$ct)$ctxLabel: $snippet",
        )
    }
}

public class HtmlInsteadOfContentException(
    message: String,
) : IOException(message)

/** True when [name] or [mimeType] says the file is an HTML document, so a `text/html` download is its real content. */
public fun isHtmlDocument(
    name: String?,
    mimeType: String?,
): Boolean {
    if (mimeType != null && (mimeType.substringBefore(';').trim().equals("text/html", true) || mimeType.equals("application/xhtml+xml", true))) return true
    val ext = name?.substringAfterLast('.', "")?.lowercase().orEmpty()
    return ext == "html" || ext == "htm" || ext == "xhtml"
}

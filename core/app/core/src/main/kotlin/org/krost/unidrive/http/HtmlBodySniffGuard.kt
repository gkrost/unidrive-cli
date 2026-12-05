package org.krost.unidrive.http

import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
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
 */
public suspend fun assertNotHtml(
    response: HttpResponse,
    contextMsg: String? = null,
) {
    val ct = response.contentType()
    if (ct != null && ct.match(ContentType.Text.Html)) {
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

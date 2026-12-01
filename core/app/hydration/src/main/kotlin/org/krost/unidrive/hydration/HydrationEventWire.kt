package org.krost.unidrive.hydration

import org.krost.unidrive.http.UrlRedaction
import org.krost.unidrive.io.ndjsonString

/**
 * Serialise a HydrationEvent to a JSON-line string. Called by the
 * per-subscriber writer coroutine inside HydrationIpcHandler.
 */
fun serialiseHydrationEvent(e: HydrationEvent): String = when (e) {
    is HydrationEvent.Hydrating  -> """{"event":"hydrating","path":${jsonEsc(e.path)}}"""
    is HydrationEvent.Hydrated   -> """{"event":"hydrated","path":${jsonEsc(e.path)},"bytes":${e.bytes}}"""
    is HydrationEvent.Dehydrated -> """{"event":"dehydrated","path":${jsonEsc(e.path)}}"""
    is HydrationEvent.Skipped    -> """{"event":"skipped","path":${jsonEsc(e.path)}}"""
    is HydrationEvent.Queued -> {
        val handle = e.handleId?.let { ""","handle_id":${jsonEsc(it)}""" } ?: ""
        """{"event":"queued","path":${jsonEsc(e.path)}$handle}"""
    }
    is HydrationEvent.Uploading -> {
        """{"event":"uploading","path":${jsonEsc(e.path)},"handle_id":${jsonEsc(e.handleId)},""" +
            """"bytes_done":${e.bytesDone},"bytes_total":${e.bytesTotal}}"""
    }
    is HydrationEvent.Downloading -> {
        val handle = e.handleId?.let { ""","handle_id":${jsonEsc(it)}""" } ?: ""
        """{"event":"downloading","path":${jsonEsc(e.path)}$handle,"bytes_done":${e.bytesDone},"bytes_total":${e.bytesTotal}}"""
    }
    is HydrationEvent.Failed -> {
        val base = """{"event":"failed","path":${jsonEsc(e.path)},"error":${errorEsc(e.error.message)}"""
        // retry_scheduled is only serialized for upload attempts; download and
        // verb failures keep the pre-existing shape byte-identical.
        if (e.retryScheduled == null) "$base}" else "$base,\"retry_scheduled\":${e.retryScheduled}}"
    }
    is HydrationEvent.Completed -> {
        val direction = if (e.direction == HydrationEvent.Completed.Direction.UPLOAD) "upload" else "download"
        val base = """{"event":"completed","path":${jsonEsc(e.path)},"handle_id":${jsonEsc(e.handleId)},"direction":"$direction","ok":${e.ok}"""
        if (e.ok) {
            val sb = StringBuilder(base)
            if (e.skipped) sb.append(",\"skipped\":true")
            e.served?.let { sb.append(",\"cache_path\":").append(jsonEsc(it.cachePath.toString())).append(servedTail(it)) }
            if (e.entry != null) {
                sb.append(",\"entry\":")
                appendListEntry(sb, e.entry)
            }
            sb.append('}').toString()
        } else {
            "$base,\"error\":${errorEsc(e.error?.message ?: "unknown")}}"
        }
    }
    is HydrationEvent.Paused -> {
        val base = """{"event":"paused","reason":${jsonEsc(e.reason)},"since_ms":${e.sinceMs},"auto":${e.auto}"""
        if (e.untilMs == null) "$base}" else "$base,\"until_ms\":${e.untilMs}}"
    }
    is HydrationEvent.Resumed -> if (e.reason == null) """{"event":"resumed"}""" else """{"event":"resumed","reason":${jsonEsc(e.reason)}}"""
    is HydrationEvent.ScopeChanged -> """{"event":"scope.changed","included":[${e.included.joinToString(",") { jsonEsc(it) }}],"version":${jsonEsc(e.version)}}"""
    is HydrationEvent.ViewInvalidated -> {
        if (e.full) {
            """{"event":"view.invalidated","full":true}"""
        } else {
            val paths = e.paths.joinToString(",") { jsonEsc(it) }
            // archive#595: the rename hint is additive — omitted when empty, so consumers
            // written before it parse the line unchanged.
            val base = """{"event":"view.invalidated","paths":[$paths]"""
            if (e.moved.isEmpty()) {
                "$base}"
            } else {
                val moved = e.moved.joinToString(",") { """{"from":${jsonEsc(it.from)},"to":${jsonEsc(it.to)}}""" }
                "$base,\"moved\":[$moved]}"
            }
        }
    }
}

// The error text of a reply or event: a provider's exception message can quote a request URL whose query is a credential
// (a pre-authenticated download or upload URL). The stable tokens (`not_found`, `busy`, ...) pass unchanged.
internal fun errorEsc(s: String): String = jsonEsc(UrlRedaction.redact(s))

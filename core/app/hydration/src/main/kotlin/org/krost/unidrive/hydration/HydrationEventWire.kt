package org.krost.unidrive.hydration

import org.krost.unidrive.http.UrlRedaction

/**
 * The wire lines of the hydration events (the `hydration.subscribe` stream, docs/dev/specs/ipc-write-protocol.md section 4).
 * Split out of [HydrationIpcHandler] when the failed event joined the replies' render boundary (gkrost/unidrive-cli#266
 * slice I1, contract level 31): the events become typed DTOs in a later slice of #266, this is their hand-built form.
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
    is HydrationEvent.Failed -> failedEventLine(e)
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

/**
 * The `failed` event's line, through the replies' render boundary (toWire): a bare token stays bare, a parameterised
 * one keeps `"<token>: <payload>"`, and a Generic failure answers `provider_error` with the redacted text in `message`
 * — a member the event did not carry before contract level 31 (error.tokens:v1).
 */
private fun failedEventLine(e: HydrationEvent.Failed): String {
    val wire = e.error.toWire()
    val message = wire.message?.let { ""","message":${errorEsc(it)}""" } ?: ""
    val base = """{"event":"failed","path":${jsonEsc(e.path)},"error":${errorEsc(wire.error)}$message"""
    // retry_scheduled is only serialized for upload attempts; download and
    // verb failures keep the pre-existing shape byte-identical.
    return if (e.retryScheduled == null) "$base}" else "$base,\"retry_scheduled\":${e.retryScheduled}}"
}

// The error text of an event: a provider's exception message can quote a request URL whose query is a credential
// (a pre-authenticated download or upload URL). The stable tokens (`not_found`, `busy`, ...) pass unchanged.
private fun errorEsc(s: String): String = jsonEsc(UrlRedaction.redact(s))

// The members of an open's ok reply after cache_path (and the issued handle_id): also an async open_read's completed (#445 item 7).
internal fun servedTail(r: OpenResult.Ok): String {
    val excluded = if (r.excluded) ""","excluded":true""" else ""
    val contentId = r.contentId?.let { ""","content_id":${jsonEsc(it)}""" } ?: ""
    val etag = r.etag?.let { ""","etag":${jsonEsc(it)}""" } ?: ""
    val size = r.size?.let { ""","size":$it""" } ?: ""
    return "$excluded$contentId$etag$size"
}

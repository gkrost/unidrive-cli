package org.krost.unidrive.hydration

import org.krost.unidrive.ipc.OpenReply
import org.krost.unidrive.ipc.ViewPageReply

// The typed replies of gkrost/unidrive-cli#266 from the results of the hydration seam.

// `excluded` is only serialized when true — an additive wire field: a reply on the common (non-excluded) path is byte-identical
// to the pre-field contract. `handle_id` likewise only for an id the daemon issued: a client that named its own gets the reply it
// always got. `content_id` (gkrost/unidrive-cli#171) and `etag` (gkrost/unidrive-cli#707) only where open_read names the bytes it
// served; also an async open_read's completed (#445 item 7).
internal fun OpenResult.Ok.toWire(issuedHandleId: String? = null): OpenReply =
    OpenReply(cachePath = cachePath.toString(), handleId = issuedHandleId, excluded = excluded, contentId = contentId, etag = etag, size = size)

internal fun CreateResult.Ok.toWire(): OpenReply = OpenReply(cachePath = cachePath.toString(), handleId = handleId, excluded = excluded)

// view.page's reply: the page's place in the list, its entries as hydration.list writes them, and how far to trust it.
internal fun ViewPageResult.Ok.toWire(): ViewPageReply =
    ViewPageReply(kind = kind, offset = offset, entries = entries.map { it.toWire() }, skipped = skipped, nextOffset = nextOffset, end = nextOffset == null, state = state, asOfMs = asOfMs)

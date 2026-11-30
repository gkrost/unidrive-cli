package org.krost.unidrive.hydration

import org.krost.unidrive.io.ndjsonString
import org.krost.unidrive.ipc.ListEntry

internal fun serialiseListEntries(
    entries: List<ListResult.Entry>,
    complete: Boolean? = null,
    listedAtMs: Long? = null,
    nextCursor: String? = null,
): String {
    val sb = StringBuilder("""{"ok":true,"entries":[""")
    entries.forEachIndexed { i, e ->
        if (i > 0) sb.append(',')
        appendListEntry(sb, e)
    }
    sb.append(']')
    // gkrost/unidrive-cli#445: present only where the listing says; listed_at_ms is null while complete is false.
    if (complete != null) sb.append(""","complete":$complete,"listed_at_ms":${listedAtMs ?: "null"}""")
    // gkrost/unidrive-cli#445: a paged reply (ListPaging) names where the next page starts; absent on the last page.
    if (nextCursor != null) sb.append(""","next_cursor":""").append(ndjsonString(nextCursor))
    sb.append('}')
    return sb.toString()
}

// One entry exactly as hydration.list writes it, and hydration.stat under `entry`: the single serializer (the typed
// [ListEntry], gkrost/unidrive-cli#266) keeps the two shapes identical, so a client parses both with its list-entry parser
// (gkrost/unidrive-cli#415). It appends into the caller's builder, for the listing and view.page envelopes still built by hand.
internal fun appendListEntry(
    sb: StringBuilder,
    e: ListResult.Entry,
) {
    sb.append(e.toWire().encode())
}

// The additive fields (content_id gkrost/unidrive-cli#171, changed_by/changed_at_ms gkrost/unidrive-cli#849, the flags and
// view names) are left out where unset: [ListEntry] declares them with their unset value as the default.
internal fun ListResult.Entry.toWire(): ListEntry =
    ListEntry(
        path = path,
        size = size,
        mtimeMs = mtimeEpochMillis,
        hydrated = isHydrated,
        folder = isFolder,
        remoteModifiedMs = remoteModifiedEpochMillis,
        remoteId = remoteId,
        etag = etag,
        contentId = contentId,
        pendingUpload = pendingUpload,
        error = hasError,
        excluded = excluded,
        readOnly = readOnly,
        trashRoot = trashRoot,
        backupsRoot = backupsRoot,
        blocked = blocked,
        view = view,
        viewTarget = viewTarget,
        changedBy = changedBy,
        changedAtMs = changedAtMs,
    )

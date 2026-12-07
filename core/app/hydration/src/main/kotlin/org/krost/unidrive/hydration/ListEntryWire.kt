package org.krost.unidrive.hydration

import org.krost.unidrive.ipc.ListEntry
import org.krost.unidrive.ipc.ListReply
import org.krost.unidrive.ipc.UnsaidListReply

internal fun serialiseListEntries(
    entries: List<ListResult.Entry>,
    complete: Boolean? = null,
    listedAtMs: Long? = null,
    nextCursor: String? = null,
): String {
    val wire = entries.map { it.toWire() }
    // gkrost/unidrive-cli#445: complete and listed_at_ms are present only where the listing says; listed_at_ms is null while complete is false.
    // A paged reply (ListPaging) names where the next page starts in next_cursor; absent on the last page.
    return if (complete == null) UnsaidListReply(entries = wire, nextCursor = nextCursor).encode() else ListReply(entries = wire, complete = complete, listedAtMs = listedAtMs, nextCursor = nextCursor).encode()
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

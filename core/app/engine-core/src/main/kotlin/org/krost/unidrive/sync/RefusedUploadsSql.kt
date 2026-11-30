package org.krost.unidrive.sync

/**
 * gkrost/unidrive-cli#1162: the question "which alive rows had their upload refused `parent_gone` for this cloud folder?" that
 * [StateDatabase.pathsRefusedParentGone] asks after every finished upload, once per folder above it.
 *
 * `instr()` cannot use an index, so the query read every alive row: 77 ms on 42,000 rows, about 0.4 s per upload, growing with the
 * drive (a mount copying 336,000 files fell from 400 to 100 uploads a minute, 92 % of the engine's database time in this call).
 * The rows that carry a refusal are few, so a partial index holds only them: the explicit `IS NOT NULL` lets the planner prove the
 * index applies, and `+path` (as for [StateDatabase.BLOCKED_ROWS_SQL]) keeps `ORDER BY path` from sending it back to the path
 * index, so only the refused rows are read and sorted. An existing file gets the index at its next open; a build that does not know
 * it ignores it.
 */
internal object RefusedUploadsSql {
    const val PATHS_REFUSED_PARENT_GONE =
        "SELECT path, upload_refused FROM alive_entries WHERE upload_refused IS NOT NULL AND instr(upload_refused, ?) > 0 ORDER BY +path"

    /** The same question for many folders at once (an event asks for every folder above a file): one read, filtered by folder in memory. */
    const val PARENT_GONE_ROWS =
        "SELECT path, upload_refused FROM alive_entries WHERE upload_refused IS NOT NULL AND instr(upload_refused, '|parent_gone: ') > 0 ORDER BY +path"

    /** Appended to the clear of a refusal: only when the row still carries the stamp the caller saw. */
    const val IF_STAMP_STILL = " AND upload_refused=?"

    const val CREATE_INDEX =
        "CREATE INDEX IF NOT EXISTS idx_sync_entries_upload_refused " +
            "ON sync_entries(upload_refused) WHERE status='EXISTS' AND upload_refused IS NOT NULL"
}

/** A refused row as [refusedParentGone] reports it: the path and the stored refusal it was found with (the stamp a clear can be made conditional on). */
data class RefusedRow(val path: String, val stamp: String)

/**
 * The alive rows whose upload the provider refused `parent_gone` for any of [folders], in path order, each with the stamp it
 * carries now. One read for the whole set: [ParentBackOffers] asks for every folder above a file (or every folder an enumeration changed) at
 * once instead of once per folder. A row belongs to a folder when the text after its first `|parent_gone: ` is that folder.
 */
fun StateDatabase.refusedParentGone(folders: Collection<String>): List<RefusedRow> {
    if (folders.isEmpty()) return emptyList()
    val wanted = folders.toHashSet()
    return readForReport("refusedParentGone") { c ->
        c.prepareStatement(RefusedUploadsSql.PARENT_GONE_ROWS).use { stmt ->
            val rs = stmt.executeQuery()
            buildList {
                while (rs.next()) {
                    val stamp = rs.getString(2)
                    if (stamp.substringAfter("|parent_gone: ") in wanted) add(RefusedRow(rs.getString(1), stamp))
                }
            }
        }
    }
}

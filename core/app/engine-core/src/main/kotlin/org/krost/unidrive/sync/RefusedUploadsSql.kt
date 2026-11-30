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

    const val CREATE_INDEX =
        "CREATE INDEX IF NOT EXISTS idx_sync_entries_upload_refused " +
            "ON sync_entries(upload_refused) WHERE status='EXISTS' AND upload_refused IS NOT NULL"
}

package org.krost.unidrive.sync

private const val PARENT_GONE_PREFIX = "parent_gone: "

/** `IS NOT NULL` lets the partial index of the refused rows answer it (gkrost/unidrive-cli#1162): it ran over every alive row at every upload snapshot. */
internal const val PARENT_GONE_COUNT_SQL =
    "SELECT path, upload_refused, local_mtime, local_size, pending_upload FROM alive_entries " +
        "WHERE upload_refused IS NOT NULL AND instr(upload_refused, '|$PARENT_GONE_PREFIX') > 0"

/**
 * gkrost/unidrive-cli#1104: the alive rows whose upload the provider refused `parent_gone`, counted by the cloud folder the
 * refusal names. One aggregate over the `upload_refused` column (`<mtime>|<size>|[<retry at>|]parent_gone: <folder>`), taken with the
 * upload snapshot and never per status request. A row counts only while the refusal still holds for its bytes
 * ([UploadRefusals.reason]): one cleared by a retry has no refusal, one whose content changed since carries another watermark or was rewritten (which clears it).
 * A path the mount keeps local ([skips]: scope, ignore rules) is not in the upload queue, so its refusal is not counted.
 */
fun StateDatabase.parentGoneRefusalCounts(skips: (String) -> Boolean = { false }): Map<String, Int> {
    // [skips] may read rule files: asked after the read, not while it holds the state database.
    val rows = readForReport("parentGoneRefusalCounts") { c ->
        c.createStatement().use { stmt ->
            val rs = stmt.executeQuery(PARENT_GONE_COUNT_SQL)
            buildList { while (rs.next()) add(ParentGoneRow(rs.getString(1), rs.getString(2), rs.getObject(3) as Number?, rs.getObject(4) as Number?, rs.getInt(5) == 1)) }
        }
    }
    val counts = HashMap<String, Int>()
    for (row in rows) {
        if (skips(row.path)) continue
        // A never-uploaded row's baseline is the refused bytes, so a baseline that moved on means new content. A cloud row keeps the
        // cloud's version as its baseline (keepCloudBaseline), so its watermark is the refused bytes by definition; a rewrite clears it.
        val (mtime, size) =
            if (row.neverUploaded) {
                row.mtime?.toLong() to row.size?.toLong()
            } else {
                val w = row.refusal.split('|', limit = 3)
                w[0].toLongOrNull() to w.getOrNull(1)?.toLongOrNull()
            }
        val reason = UploadRefusals.reason(row.refusal, mtime, size) ?: continue
        if (reason.startsWith(PARENT_GONE_PREFIX)) counts.merge(reason.substring(PARENT_GONE_PREFIX.length), 1, Int::plus)
    }
    return counts
}

private class ParentGoneRow(val path: String, val refusal: String, val mtime: Number?, val size: Number?, val neverUploaded: Boolean)

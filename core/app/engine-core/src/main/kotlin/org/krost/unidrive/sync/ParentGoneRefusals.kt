package org.krost.unidrive.sync

private const val PARENT_GONE_PREFIX = "parent_gone: "

/**
 * gkrost/unidrive-cli#1104: the alive rows whose upload the provider refused `parent_gone`, counted by the cloud folder the
 * refusal names. One aggregate over the `upload_refused` column (`<mtime>|<size>|[<retry at>|]parent_gone: <folder>`), taken with the
 * upload snapshot and never per status request. A row counts only while the refusal still holds for its bytes
 * ([UploadRefusals.reason]): one cleared by a retry has no refusal, one whose content changed since carries another watermark or was rewritten (which clears it).
 */
fun StateDatabase.parentGoneRefusalCounts(): Map<String, Int> =
    readForReport("parentGoneRefusalCounts") { c ->
        val counts = HashMap<String, Int>()
        c.createStatement().use { stmt ->
            val rs = stmt.executeQuery("SELECT upload_refused, local_mtime, local_size, pending_upload FROM alive_entries WHERE instr(upload_refused, '|$PARENT_GONE_PREFIX') > 0")
            while (rs.next()) {
                val refusal = rs.getString(1)
                // A never-uploaded row's baseline is the refused bytes, so a baseline that moved on means new content. A cloud row keeps the
                // cloud's version as its baseline (keepCloudBaseline), so its watermark is the refused bytes by definition; a rewrite clears it.
                val (mtime, size) =
                    if (rs.getInt(4) == 1) {
                        rs.getObject(2)?.let { (it as Number).toLong() } to rs.getObject(3)?.let { (it as Number).toLong() }
                    } else {
                        val w = refusal.split('|', limit = 3)
                        w[0].toLongOrNull() to w.getOrNull(1)?.toLongOrNull()
                    }
                val reason = UploadRefusals.reason(refusal, mtime, size) ?: continue
                if (reason.startsWith(PARENT_GONE_PREFIX)) counts.merge(reason.substring(PARENT_GONE_PREFIX.length), 1, Int::plus)
            }
        }
        counts
    }

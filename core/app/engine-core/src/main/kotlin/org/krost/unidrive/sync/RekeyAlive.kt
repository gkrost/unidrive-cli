package org.krost.unidrive.sync

/**
 * gkrost/universal-drive-core#1587: the alive row at [pathRaw] that holds [fromId] takes [toId], in place. Every other column
 * stays, the marks an upsert clears among them (the upload refusal, the name block, the pending remote change): remote_id is
 * the primary key, so a row written anew under [toId] would lose them. A tombstone that holds [toId] (an earlier item at that
 * key) goes first. False, touching nothing, when no alive row at the path holds [fromId], or an alive row holds [toId].
 */
fun StateDatabase.rekeyAlive(
    pathRaw: String,
    fromId: String,
    toId: String,
): Boolean =
    withWriter("rekeyAlive") { c ->
        val path = PathNormalizer.nfc(pathRaw)
        val held =
            c.prepareStatement("SELECT 1 FROM sync_entries WHERE remote_id=? AND path=? AND status='EXISTS'").use { stmt ->
                stmt.setString(1, fromId)
                stmt.setString(2, path)
                stmt.executeQuery().use { it.next() }
            }
        val taken =
            c.prepareStatement("SELECT 1 FROM sync_entries WHERE remote_id=? AND status='EXISTS'").use { stmt ->
                stmt.setString(1, toId)
                stmt.executeQuery().use { it.next() }
            }
        if (!held || taken) return@withWriter false
        c.prepareStatement("DELETE FROM sync_entries WHERE remote_id=?").use { stmt ->
            stmt.setString(1, toId)
            if (stmt.executeUpdate() > 0) deadRows.forget() // a TRASHED or a DELETED row: the next ask counts the tombstones
        }
        c.prepareStatement("UPDATE sync_entries SET remote_id=? WHERE remote_id=? AND path=? AND status='EXISTS'").use { stmt ->
            stmt.setString(1, toId)
            stmt.setString(2, fromId)
            stmt.setString(3, path)
            stmt.executeUpdate() == 1
        }
    }

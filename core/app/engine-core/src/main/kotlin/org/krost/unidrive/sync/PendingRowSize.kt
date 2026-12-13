package org.krost.unidrive.sync

/**
 * The statement that gives a pending row the size of the bytes the client wrote, living beside [StateDatabase] rather than in
 * it: the size ratchet caps that file (gkrost/unidrive-cli#534), as [movePendingUploadRow] does. gkrost/unidrive-cli#1452: the
 * mount makes the row of a new file with a `local_size` of 0, and until its upload wrote the row back nothing told the row the
 * size, so `status` showed a file written through the mount as pending 0 B for the whole upload. Shaped like
 * [StateDatabase.markEdited]: `local_size` is the only column it sets, no flag moves, and only an alive, non-folder row whose
 * upload is pending takes it. An edit of a cloud-backed row stays out: its baseline is the cloud version its upload
 * rebaselines from. The upload that lands overwrites the size with the stats of the bytes it sent. True when a row was stamped.
 */
fun StateDatabase.recordPendingWriteSize(
    pathRaw: String,
    size: Long,
): Boolean =
    synchronized(this) {
        beginWrite()
        conn
            .prepareStatement(
                "UPDATE sync_entries SET local_size=? WHERE path=? AND status='EXISTS' AND is_folder=0 AND pending_upload=1",
            ).use { stmt ->
                stmt.setLong(1, size)
                stmt.setString(2, PathNormalizer.nfc(pathRaw))
                stmt.executeUpdate() == 1
            }.also { publishCommittedRows() } // the monitor is not taken through locked: publish as it would
    }

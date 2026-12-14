package org.krost.unidrive.sync

/**
 * gkrost/universal-drive-core#1450: sets or clears `is_pinned` on the live rows of [paths], in one transaction, and
 * answers how many rows changed. Only the flag is written: a row the daemon updates meanwhile keeps its other columns
 * (an upsert of a copy read earlier would put them back).
 */
fun StateDatabase.setPinned(
    paths: Collection<String>,
    pinned: Boolean,
): Int {
    if (paths.isEmpty()) return 0
    return withWriter("setPinned") { c ->
        c.prepareStatement("UPDATE sync_entries SET is_pinned = ? WHERE path = ? AND status = 'EXISTS' AND is_pinned <> ?").use { stmt ->
            var changed = 0
            for (path in paths) {
                stmt.setInt(1, if (pinned) 1 else 0)
                stmt.setString(2, PathNormalizer.nfc(path))
                stmt.setInt(3, if (pinned) 1 else 0)
                changed += stmt.executeUpdate()
            }
            changed
        }
    }
}

/** Clears `is_pinned` on every row: no pin rule is left (#1450). Answers how many rows changed. */
fun StateDatabase.clearAllPinned(): Int =
    withWriter("clearAllPinned") { c ->
        c.createStatement().use { it.executeUpdate("UPDATE sync_entries SET is_pinned = 0 WHERE is_pinned <> 0") }
    }

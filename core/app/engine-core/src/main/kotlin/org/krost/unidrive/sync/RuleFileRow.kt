package org.krost.unidrive.sync

/**
 * gkrost/unidrive-cli#1167: what the ignore probe needs to know of a rule file's row, nothing else.
 *
 * @property inCloud the row is a file the cloud holds (it has a remote id).
 * @property lost the row is a file only this computer has (no remote id) that says its bytes are here.
 */
data class RuleFileRow(
    val inCloud: Boolean,
    val lost: Boolean,
)

/**
 * The alive file rows named [names] (a file name, in any folder), keyed by their path, in one read. The ignore probe asks about
 * each rule file above each path; this answers all of them at once, so the probe does not read once per folder and name.
 */
fun StateDatabase.ruleFileRows(names: Collection<String>): Map<String, RuleFileRow> {
    if (names.isEmpty()) return emptyMap()
    // GLOB, not LIKE: case-sensitive like the `path = ?` of getEntry; a rule file name has no GLOB metacharacter.
    val where = names.joinToString(" OR ") { "path GLOB ?" }
    return readForReport("ruleFileRows") { c ->
        c
            .prepareStatement("SELECT path, remote_id, pending_upload, is_hydrated FROM alive_entries WHERE is_folder = 0 AND ($where)")
            .use { stmt ->
                names.forEachIndexed { i, name -> stmt.setString(i + 1, "*/$name") }
                stmt.executeQuery().use { rs ->
                    val rows = HashMap<String, RuleFileRow>()
                    while (rs.next()) {
                        // Like the row of getEntry: a pending upload surfaces no remote id.
                        val remote = rs.getString(2) != null && rs.getInt(3) != 1
                        rows[rs.getString(1)] = RuleFileRow(inCloud = remote, lost = !remote && rs.getInt(4) == 1)
                    }
                    rows
                }
            }
    }
}

/** The row of [path] read on its own: the same answer as its entry in [ruleFileRows], null without an alive file row. */
fun StateDatabase.ruleFileRow(path: String): RuleFileRow? =
    getEntry(path)?.takeUnless { it.isFolder }?.let {
        RuleFileRow(inCloud = it.remoteId != null, lost = it.remoteId == null && it.isHydrated)
    }

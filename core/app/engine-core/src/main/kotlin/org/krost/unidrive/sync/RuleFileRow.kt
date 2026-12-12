package org.krost.unidrive.sync

import org.krost.unidrive.FrozenNames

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

/** The rule file names the ignore probe reads, in the order [ruleFileRowsPredicate] and the sparse index spell them. */
internal val RULE_FILE_NAMES: List<String> = listOf(FrozenNames.IGNORE_FILE_NAME, ".gitignore")

/**
 * The WHERE terms that pick the alive rule-file rows named [names]: literal GLOBs (a bound parameter hides them from the
 * planner), case-sensitive like the `path = ?` of getEntry; a rule file name has no GLOB metacharacter. `path > ''` is
 * always true of a path and lets the planner SEARCH the sparse index [createRuleFileIndex] rather than scan a table.
 */
internal fun ruleFileRowsPredicate(names: Collection<String>): String =
    "is_folder = 0 AND path > '' AND (" + names.joinToString(" OR ") { "path GLOB '*/${it.replace("'", "''")}'" } + ")"

/**
 * A sparse index over the alive rule-file rows alone, so [ruleFileRows] touches those rows and not every row of the mount:
 * a GLOB that starts with `*` cannot seek a path index. Additive like the side tables: an older file gets it at its next open.
 */
internal fun createRuleFileIndex(stmt: java.sql.Statement) {
    stmt.executeUpdate(
        "CREATE INDEX IF NOT EXISTS idx_sync_entries_rule_files ON sync_entries(path) " +
            "WHERE status='EXISTS' AND ${ruleFileRowsPredicate(RULE_FILE_NAMES)}",
    )
}

/**
 * The alive file rows named [names] (a file name, in any folder), keyed by their path, in one read. The ignore probe asks about
 * each rule file above each path; this answers all of them at once, so the probe does not read once per folder and name.
 */
fun StateDatabase.ruleFileRows(names: Collection<String>): Map<String, RuleFileRow> {
    if (names.isEmpty()) return emptyMap()
    return readForReport("ruleFileRows") { c ->
        c
            .prepareStatement("SELECT path, remote_id, pending_upload, is_hydrated FROM alive_entries WHERE ${ruleFileRowsPredicate(names)}")
            .use { stmt ->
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

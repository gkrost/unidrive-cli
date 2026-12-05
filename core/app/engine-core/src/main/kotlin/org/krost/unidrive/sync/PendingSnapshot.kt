package org.krost.unidrive.sync

import java.nio.file.Path
import java.sql.Connection

/** The waiting rows and the file's own schema stamp, as they stood in one read transaction. */
class PendingSnapshot(
    val rows: List<StateDatabase.PendingRowDetail>,
    val schema: Int?,
)

fun StateDatabase.pendingSnapshot(): PendingSnapshot =
    readForReport("pendingSnapshot") { c ->
        val raw = c.connection
        val auto = raw.autoCommit
        raw.autoCommit = false
        try {
            PendingSnapshot(pendingRowDetails(), getSyncState(StateDatabase.SCHEMA_VERSION_KEY)?.toIntOrNull())
        } finally {
            try {
                raw.rollback()
            } finally {
                raw.autoCommit = auto
            }
        }
    }

/** The stamp of the state.db at [dbPath] when it is newer than this build supports, else null; opened read-only. */
fun newerSchemaOf(
    dbPath: Path,
    connector: StateDatabaseConnector = JdbcStateDatabaseConnector,
): Int? =
    connector.openReadOnly(dbPath).use { c -> stampOf(c)?.takeIf { it > StateDatabase.SCHEMA_VERSION } }

private fun stampOf(c: Connection): Int? =
    c.prepareStatement("SELECT value FROM sync_state WHERE key=?").use { st ->
        st.setString(1, StateDatabase.SCHEMA_VERSION_KEY)
        st.executeQuery().use { rs -> if (rs.next()) rs.getString(1)?.toIntOrNull() else null }
    }

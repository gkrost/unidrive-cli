package org.krost.unidrive.cli

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.krost.unidrive.sync.JdbcStateDatabaseConnector
import org.krost.unidrive.sync.StateDatabase
import org.krost.unidrive.sync.StateDatabaseConnector
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.SQLException

/**
 * gkrost/unidrive-cli#1198, `status --pending --json`: how many writes of a profile never reached the cloud, answered without a
 * daemon and without writing. state.db is opened read-only ([StateDatabase] `readOnly`: no migration, no schema stamp, no file
 * created) and no provider is built. Documented for clients in `docs/dev/specs/pending-writes-report.md`.
 *
 * Every outcome is one `answer`; only `ok` is `complete`. A client that acts on "nothing pending" must see `ok` and a zero count.
 */
internal object PendingWritesReport {
    const val CONTRACT_VERSION = 1

    private val newerSchema = Regex("""newer unidrive \(schema (\d+)""")

    fun read(
        configBase: Path,
        profile: String,
        holder: ProfileLockHolder,
        connector: StateDatabaseConnector = JdbcStateDatabaseConnector,
    ): JsonObject {
        // A daemon is named, never raced: its own `daemon.status` (`uploads.pending`) is the live answer.
        if (holder == ProfileLockHolder.DAEMON) return answer(profile, "daemon_running", daemonRunning = true)
        if (holder == ProfileLockHolder.OTHER) return answer(profile, "profile_in_use")
        val configDir = configBase.resolve(profile)
        val stateDbPath = configDir.resolve("state.db")
        if (!Files.exists(stateDbPath)) return answer(profile, "no_database")
        val db = StateDatabase(stateDbPath, readOnly = true, connector = connector)
        try {
            db.initialize()
            val split = PendingGate.splitOf(db, configBase, profile)
            val bytes = split.waiting.sumOf { db.getEntry(it.path)?.localSize ?: 0L }
            return answer(
                profile,
                "ok",
                stateSchema = schemaOf(stateDbPath, connector),
                uploads =
                    buildJsonObject {
                        put("count", split.waiting.size)
                        put("bytes", bytes)
                        put("failed", split.waiting.count { it.lastErrorAt != null })
                        put("kept_local", split.keptLocal.size)
                        put("gone", split.gone.size)
                    },
            )
        } catch (e: SQLException) {
            return answer(profile, if (isBusy(e)) "locked" else "unreadable")
        } catch (e: IllegalStateException) {
            // Newer schema, no schema stamp or a damaged file: the engine refuses each by its own check() or exception type.
            val newer = e.message?.let { newerSchema.find(it) }?.groupValues?.get(1)?.toIntOrNull()
            return if (newer != null) answer(profile, "newer_schema", stateSchema = newer) else answer(profile, "unreadable")
        } finally {
            db.close()
        }
    }

    private fun isBusy(e: SQLException): Boolean {
        val text = e.message.orEmpty()
        return "SQLITE_BUSY" in text || "SQLITE_LOCKED" in text || "database is locked" in text
    }

    // The stamp of the file itself, read with the same read-only door; null when it cannot be read.
    private fun schemaOf(
        stateDb: Path,
        connector: StateDatabaseConnector,
    ): Int? =
        try {
            connector.openReadOnly(stateDb).use { it.schemaStamp() }
        } catch (_: SQLException) {
            null
        }

    private fun Connection.schemaStamp(): Int? =
        prepareStatement("SELECT value FROM sync_state WHERE key='schema_version'").use { st ->
            st.executeQuery().use { rs -> if (rs.next()) rs.getString(1)?.toIntOrNull() else null }
        }

    private fun answer(
        profile: String,
        answer: String,
        daemonRunning: Boolean = false,
        stateSchema: Int? = null,
        uploads: JsonObject? = null,
    ): JsonObject =
        buildJsonObject {
            put("contract", "pending-writes")
            put("contract_version", CONTRACT_VERSION)
            put("profile", profile)
            put("answer", answer)
            put("complete", answer == "ok")
            put("daemon_running", daemonRunning)
            put("state_schema", stateSchema?.let { JsonPrimitive(it) } ?: JsonNull)
            put("uploads", uploads ?: JsonNull)
            // What state.db does not record: a local delete or move is found by the next scan, so a stopped profile cannot count it.
            put("not_tracked", JsonArray(listOf(JsonPrimitive("deletes"), JsonPrimitive("moves"))))
        }
}

package org.krost.unidrive.cli

import kotlinx.coroutines.runBlocking
import org.krost.unidrive.http.Priority
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.krost.unidrive.AuthenticationException
import org.krost.unidrive.ProviderRegistry
import org.krost.unidrive.QuotaInfo
import org.krost.unidrive.engine.QuotaState
import org.krost.unidrive.sync.IpcAuth
import org.krost.unidrive.sync.IpcAuthException
import org.krost.unidrive.sync.IpcEndpoint
import org.krost.unidrive.sync.StateDatabase
import picocli.CommandLine.Command
import picocli.CommandLine.Option
import picocli.CommandLine.ParentCommand
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@Command(name = "quota", description = ["Show storage quota"], mixinStandardHelpOptions = true)
class QuotaCommand : Runnable {
    @ParentCommand
    lateinit var parent: Main

    // archive#655: --json is the script/face-end read: it NEVER creates a provider, never touches the
    // network and NEVER auto-spawns a daemon (archive#642's ensureDaemonRunning is MountCommand's and
    // RefreshCommand's behavior, not this command's). It reads the running daemon's
    // daemon.status (the live snapshot, same shape) or, when no daemon runs, the cached
    // tuple from state.db (flagged stale).
    @Option(names = ["--json"], description = [
        "Print the quota snapshot as JSON: the running daemon's live snapshot, else the cached " +
            "one from state.db flagged stale. Read-only: no network, no daemon start.",
    ])
    var json: Boolean = false

    override fun run() {
        if (json) {
            val profile = parent.resolveCurrentProfile()
            val stateDb = parent.configBaseDir().resolve(profile.name).resolve("state.db")
            val code = runJson(profile.name, stateDb)
            if (code != 0) System.exit(code)
            return
        }
        // gkrost/unidrive-cli#706: a running daemon already holds the quota; a second sign-in beside it is the slow part.
        // #1319: it is asked for a fresh read first (`quota.refresh`), so the freed space shows at once; the daemon's
        // cached snapshot (labelled) is the fallback for a fresh read that failed, and the provider path stands under both.
        val daemonProfile = parent.resolveCurrentProfile()
        if (printFromDaemon(daemonProfile.name, parent.configBaseDir().resolve(daemonProfile.name), ProviderRegistry.getMetadata(daemonProfile.type)?.displayName)) return
        val provider = parent.createProvider()
        // UD-214: cache last-seen quota in state.db so an offline `unidrive quota`
        // run can still surface a useful number with "as of T" instead of failing
        // silently. Network-failure path reads the cached tuple; success path
        // overwrites it. Persisting via sync_state (key/value pairs) — no schema
        // change.
        val profile = parent.resolveCurrentProfile()
        val stateDb = parent.configBaseDir().resolve(profile.name).resolve("state.db")
        try {
            runBlocking(Priority.Foreground) {
                provider.authenticateOrSignIn()
                val quota = provider.quota()
                cacheQuota(stateDb, quota)
                println("Storage Quota (${provider.displayName}):")
                println("  Used:      ${CliProgressReporter.formatSize(quota.used)}")
                println("  Total:     ${CliProgressReporter.formatSize(quota.total)}")
                println("  Remaining: ${CliProgressReporter.formatSize(quota.remaining)}")
            }
        } catch (e: AuthenticationException) {
            parent.handleAuthError(e, provider)
        } catch (e: Exception) {
            // UD-214: on network / provider failure, try the cached snapshot.
            val cached = readCachedQuota(stateDb)
            if (cached != null) {
                val (quota, fetchedAt) = cached
                val ago = formatRelative(fetchedAt)
                System.err.println(
                    "Warning: live quota unavailable (${e.javaClass.simpleName}: ${e.message}); " +
                        "showing cached value as of $ago.",
                )
                println("Storage Quota (${provider.displayName}, cached):")
                println("  Used:      ${CliProgressReporter.formatSize(quota.used)}")
                println("  Total:     ${CliProgressReporter.formatSize(quota.total)}")
                println("  Remaining: ${CliProgressReporter.formatSize(quota.remaining)}")
                println("  As of:     ${fetchedAt.atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)}")
                return
            }
            throw e
        }
    }

    /**
     * #1319: the daemon part of plain `quota`. Asks the daemon holding [profileName]'s lock for a fresh read
     * (`quota.refresh`) and prints it; when that fails — an older daemon refuses the verb, or none answers — prints
     * the daemon's cached snapshot (labelled where it is stale) from `daemon.status`. Returns false when neither
     * printed (no usable account quota, or no daemon): the caller asks the provider, as before. [displayName] names
     * the account for a fresh reply, which carries no provider_name; [refresh] and [status] are the two round trips,
     * injectable so a test can record the order.
     */
    internal fun printFromDaemon(
        profileName: String,
        configDir: Path,
        displayName: String?,
        holder: ProfileLockHolder = profileLockHolder(configDir),
        refresh: (IpcEndpoint) -> String? = ::requestQuotaRefresh,
        status: (IpcEndpoint) -> String? = ::requestDaemonStatus,
    ): Boolean {
        if (runningDaemonStatusReply(profileName, configDir, holder, refresh)?.let { printDaemonQuota(it, name = displayName) } == true) return true
        return runningDaemonStatusReply(profileName, configDir, holder, status)?.let(::printDaemonQuota) == true
    }

    private fun cacheQuota(
        stateDb: java.nio.file.Path,
        quota: QuotaInfo,
    ) {
        if (!Files.exists(stateDb)) return // no state DB yet — nothing to update
        runCatching {
            val db = StateDatabase(stateDb)
            try {
                db.initialize()
                QuotaState(db).cache(quota.used, quota.total, quota.remaining, Instant.now())
            } finally {
                db.close()
            }
        } // best-effort: silent on failure — the live display already showed the user the real numbers.
    }

    private fun readCachedQuota(stateDb: java.nio.file.Path): Pair<QuotaInfo, Instant>? {
        if (!Files.exists(stateDb)) return null
        return runCatching {
            // Read-only: the cached read never writes (the cache is written by cacheQuota, writable, above).
            val db = StateDatabase(stateDb, readOnly = true)
            try {
                db.initialize()
                val cached = QuotaState(db)
                val used = cached.used ?: return@runCatching null
                val total = cached.total ?: return@runCatching null
                val remaining = cached.remaining ?: return@runCatching null
                val fetchedAt = cached.fetchedAt ?: return@runCatching null
                QuotaInfo(used = used, total = total, remaining = remaining) to fetchedAt
            } finally {
                db.close()
            }
        }.getOrNull()
    }

    private fun formatRelative(t: Instant): String {
        val ageMs = System.currentTimeMillis() - t.toEpochMilli()
        return when {
            ageMs < 60_000 -> "${ageMs / 1000}s ago"
            ageMs < 3_600_000 -> "${ageMs / 60_000}m ago"
            ageMs < 86_400_000 -> "${ageMs / 3_600_000}h ago"
            else -> "${ageMs / 86_400_000}d ago"
        }
    }

    // ── archive#655: the JSON read ──────────────────────────────────────────────────

    /**
     * Read-only snapshot for scripts and front-ends: the running daemon's `quota` object
     * verbatim (same shape as daemon.status), else the cached tuple from state.db flagged
     * stale. Neither exists → exit code 1 with the remedy. No provider, no network, no daemon
     * start — a stopped profile stays stopped.
     */
    internal fun runJson(
        profileName: String,
        stateDb: Path,
    ): Int {
        val socketPath = org.krost.unidrive.sync.IpcServer.defaultSocketPath(profileName)
        if (Files.exists(socketPath)) {
            val reply = queryDaemonStatus(socketPath, profileName)
            if (reply != null) {
                val quota = Json.parseToJsonElement(reply).jsonObject["quota"]
                if (quota != null) {
                    println(quota.toString())
                    return 0
                }
                // A daemon whose provider has no account quota (ProviderMetadata hasQuota
                // = false) serves no quota field at all — that is the answer, not an error.
                println("{\"quota\":null,\"reason\":\"provider has no account quota\"}")
                return 0
            }
            // Socket exists but the daemon did not answer (mid-shutdown): fall through to the cache.
        }
        val cached = readCachedQuota(stateDb)
        if (cached == null) {
            val line =
                "No running daemon and no cached quota for profile '$profileName'. " +
                    "Run 'unidrive -p $profileName quota' once (online) to seed the cache."
            throw LifecycleError("no_cached_quota", line)
        }
        val (quota, fetchedAt) = cached
        println(
            """{"used_bytes":${quota.used},"total_bytes":${quota.total},""" +
                """"fetched_at_ms":${fetchedAt.toEpochMilli()},"stale":true,"error":null}""",
        )
        return 0
    }

    /** One daemon.status round-trip over the authenticated IPC socket; null when it fails. */
    private fun queryDaemonStatus(
        socketPath: java.nio.file.Path,
        profileName: String,
    ): String? =
        try {
            val endpoint = IpcEndpoint(socketPath, parent.providerConfigDir(), profileName)
            requestDaemonStatus(endpoint)
        } catch (e: Exception) {
            if (e is IpcAuthException) throw e
            null
        }
}

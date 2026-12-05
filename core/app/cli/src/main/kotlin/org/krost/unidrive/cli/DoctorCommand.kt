package org.krost.unidrive.cli

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.krost.unidrive.s3.AnonymousProbeAnswer
import org.krost.unidrive.s3.S3Api
import org.krost.unidrive.s3.S3Config
import org.krost.unidrive.engine.CursorState
import org.krost.unidrive.engine.CursorStateView
import org.krost.unidrive.engine.QuotaState
import org.krost.unidrive.engine.ScopeState
import org.krost.unidrive.io.engineKey
import org.krost.unidrive.io.formatSizePrecise
import org.krost.unidrive.sync.ProfileMode
import org.krost.unidrive.sync.StateDatabase
import org.krost.unidrive.sync.StateDbCorruptException
import org.krost.unidrive.sync.SyncConfig
import org.krost.unidrive.sync.SyncEngine
import org.krost.unidrive.sync.UploadRefusals
import org.krost.unidrive.sync.ProfileInfo
import org.krost.unidrive.sync.DEFAULT_TOMBSTONE_RETENTION_DAYS
import org.krost.unidrive.sync.accumulating
import org.krost.unidrive.sync.deadLiveGauge
import org.krost.unidrive.sync.deadRowReasons
import org.krost.unidrive.sync.tombstoneRetentionDays
import org.krost.unidrive.sync.anyAliveFileRemoteId
import org.krost.unidrive.sync.hydratedFiles
import org.krost.unidrive.sync.summary
import org.krost.unidrive.sync.downloadQuarantinedPaths
import org.krost.unidrive.sync.writeUploadFailedPaths
import picocli.CommandLine.Command
import picocli.CommandLine.Option
import picocli.CommandLine.ParentCommand
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * UD-268: read-only one-shot diagnostic. Bundles the drift / staleness / health
 * checks an experienced operator would otherwise run manually with sqlite3 +
 * `find` + `grep audit-*.jsonl`. The 2026-05-17 Internxt audit reproduced this
 * end-to-end and took ~40 minutes for a single profile; doctor closes that
 * gap with a single command that completes in well under 30 s on a 200k-entry
 * profile.
 *
 * **Read-only by contract.** No `setSyncState`, no `upsertEntry`, no provider
 * calls, no network. Safe to run on a wedged or rate-limited profile. The unit
 * tests verify each check writes nothing to state.db.
 *
 * **Exit codes** reflect worst severity across all checks:
 *   - `0` — all checks OK
 *   - `1` — at least one warning
 *   - `2` — at least one error
 *
 * **v1 scope.** Seven checks land here; four from the ticket body
 * (state-vs-config drift, recent failure spike, credential health, JFR perf
 * snapshot) are deferred to a v2 ticket — they each need extra wiring
 * (SyncConfig delta, failures.jsonl reader, parent.checkCredentialHealth bind,
 * a JFR parser) that's better as its own focused commit. The four are
 * documented in the closing comment block so the next agent doesn't have to
 * re-derive them.
 */
@Command(
    name = "doctor",
    description = ["Read-only diagnostic: drift, staleness, destructive-activity, scope, hydration"],
    mixinStandardHelpOptions = true,
)
@Suppress("TooManyFunctions") // one command, one function per diagnostic section
class DoctorCommand : Runnable {
    @ParentCommand
    lateinit var parent: Main

    @Option(names = ["--json"], description = ["Emit a structured JSON report (one object per check + a summary)"])
    var json: Boolean = false

    @Option(
        names = ["--full"],
        description = [
            "Run expensive checks at full fidelity (full-disk-walk for orphans, full-table hydration scan).",
            "Default samples up to 5000 rows / 5000 disk files instead.",
        ],
    )
    var full: Boolean = false

    @Option(
        names = ["--offline"],
        description = [
            "Skip the one network check (an S3 profile's bucket-exposure probe, gkrost/unidrive-cli#1221).",
            "Everything else is local already. For scripted and air-gapped runs, where the endpoint must not be asked.",
        ],
    )
    var offline: Boolean = false

    override fun run() {
        // `--verbose` is parent-scoped (INHERIT) and re-used here to gate
        // per-row detail under each check (sample paths, per-day delete counts).
        // Same convention as the rest of the CLI: -v expands a summary into the
        // operator-friendly detail block.
        val detail = parent.verbose

        val profile = parent.resolveCurrentProfile()
        val profileDir = parent.providerConfigDir()
        val syncRoot = profile.syncRoot

        // PR archive#47 Codex P2: thread exclude_patterns through to the orphans check.
        // Mirrors SyncCommand.run wiring. Doctor is read-only and must still
        // run on a wedged config, so any error falls back to no excludes.
        val excludePatterns: List<String> =
            try {
                parent.loadSyncConfig().effectiveExcludePatterns(profile.name)
            } catch (_: Throwable) {
                emptyList()
            }

        // archive#450: where this profile's hydration cache lives and what it may grow to. Like the exclude
        // patterns above, a wedged config must not stop doctor: fall back to the config default (#404: off).
        val cacheDir = SyncEngine.hydrationCacheRoot(SyncEngine.defaultHydrationCacheRoot(), profile.name)
        val cacheBudget: Long =
            try {
                parent.loadSyncConfig().hydrationCacheMaxBytes(profile.name)
            } catch (_: Throwable) {
                SyncConfig.DEFAULT_HYDRATION_CACHE_MAX_BYTES
            }

        val checks =
            runChecks(
                profileDir,
                syncRoot,
                full,
                excludePatterns = excludePatterns,
                cacheDir = cacheDir,
                cacheBudgetBytes = cacheBudget,
                mode = profile.mode,
                tombstoneRetentionDays = runCatching { parent.loadSyncConfig().tombstoneRetentionDays(profile.name) }.getOrDefault(DEFAULT_TOMBSTONE_RETENTION_DAYS),
            ) + credentialProtectionCheck(profileDir, parent.configBaseDir().resolve("config.toml"), profile.name) +
            listOfNotNull(bucketExposureCheck(profile), objectExposureCheck(profile, profileDir))
        if (json) {
            println(renderJson(checks))
        } else {
            println(renderText(profile.name, checks, detail))
        }

        // Exit code reflects worst severity.
        val worst = checks.maxOfOrNull { it.severity.rank } ?: 0
        if (worst > 0) System.exit(worst)
    }

    // gkrost/unidrive-cli#607: the live and dead rows, why the dead ones are still there, and a WARN once they pile up.
    private fun checkStateRows(
        db: StateDatabase,
        retentionDays: Int,
        now: Instant,
    ): CheckResult {
        val gauge = db.deadLiveGauge()
        val summary = gauge.summary() + if (gauge.dead > 0) "; " + db.deadRowReasons(retentionDays, now).summary(retentionDays) else ""
        return CheckResult("state-rows", if (gauge.accumulating()) Severity.WARN else Severity.OK, summary, emptyList())
    }

    /**
     * Run every check against the profile dir + sync root. Pure (no I/O to the
     * outside world beyond the profile dir and the sync root) and returns the
     * full list of [CheckResult] for both text and JSON renderers.
     *
     * Exposed as `internal` so DoctorCommandTest can drive it with a seeded
     * temp dir, without needing to bootstrap a full Main + picocli pipeline.
     */
    // Every input of the checks is its own parameter so a test can seed one at a time.
    @Suppress("LongParameterList")
    internal fun runChecks(
        profileDir: Path,
        syncRoot: Path,
        full: Boolean,
        nowOverride: Instant? = null,
        excludePatterns: List<String> = emptyList(),
        cacheDir: Path? = null,
        cacheBudgetBytes: Long = SyncConfig.DEFAULT_HYDRATION_CACHE_MAX_BYTES,
        mode: ProfileMode? = null,
        tombstoneRetentionDays: Int = DEFAULT_TOMBSTONE_RETENTION_DAYS,
    ): List<CheckResult> {
        val now = nowOverride ?: Instant.now()
        val results = mutableListOf<CheckResult>()
        results += checkLockLiveness(profileDir)
        // Every later check needs a live state.db handle. We keep one open
        // across the run and close at the end so we don't pay sqlite open
        // cost per-check on a 200k-entry profile.
        val stateDb = profileDir.resolve("state.db")
        if (Files.exists(stateDb)) {
            // Read-only (mode=ro): no schema stamp or migration, so state.db stays byte-identical.
            val db = StateDatabase(stateDb, readOnly = true)
            try {
                val marker = results.size
                val outcome =
                    runCatching {
                        db.initialize()
                        results += checkCursorFreshness(db, now)
                        // A mount profile keeps the bytes of a hydrated row in its hydration cache, not under a sync root (archive#1083).
                        results +=
                            if (mode == ProfileMode.MOUNT && cacheDir != null) {
                                checkHydrationDrift(db, cacheDir, full, "missing from the hydration cache")
                            } else {
                                checkHydrationDrift(db, syncRoot, full)
                            }
                        // A mount profile has no sync root: there is nothing local to orphan (archive#1190).
                        results +=
                            if (mode == ProfileMode.MOUNT) {
                                CheckResult("local-orphans", Severity.OK, "skipped: no sync root (a mount profile)", emptyList())
                            } else {
                                checkLocalOrphans(db, syncRoot, full, excludePatterns)
                            }
                        results += checkEffectiveScope(db)
                        results += checkStateRows(db, tombstoneRetentionDays, now)
                        results += checkQuotaFreshness(db, now)
                        results += checkWriteUploadFailures(db, mode, full)
                        results += checkUnresolvableRows(db, mode, full)
                    }
                if (outcome.isFailure) {
                    // A read-only open does not run the additive migrations createTables() applies on a
                    // normal open, so a state.db stamped at the current version but missing a later
                    // additive column passes initialize() and the first read throws. Report it as a
                    // state-db error instead of aborting doctor with a stack trace.
                    results.subList(marker, results.size).clear()
                    val failure = outcome.exceptionOrNull()
                    // A damaged file is not an older schema (gkrost/unidrive-cli#581): "run sync once to upgrade it" is
                    // wrong advice for it, and a mount-mode profile never runs sync.
                    results += CheckResult(
                        "state-db",
                        Severity.ERR,
                        if (failure != null && StateDbCorruptException.isCorruption(failure)) {
                            (failure as? StateDbCorruptException ?: StateDbCorruptException(stateDb, failure)).message.orEmpty()
                        } else {
                            "state.db could not be read read-only (an older schema or an incomplete one): ${failure?.message}"
                        },
                        emptyList(),
                    )
                }
            } finally {
                db.close()
            }
        } else {
            results += CheckResult(
                "cursor-freshness",
                Severity.WARN,
                "no state.db at $stateDb — profile has never synced",
                emptyList(),
            )
        }
        if (cacheDir != null) results += checkHydrationCache(cacheDir, cacheBudgetBytes)
        results += checkRecentDestructive(profileDir, now)
        return results
    }

    // ────────────────────────────────────────────────────────────────────────
    // Individual checks. Each returns a single CheckResult.
    // ────────────────────────────────────────────────────────────────────────

    /**
     * **Check 1 — Daemon + lock liveness.** Reads `.lock.pid` under the profile
     * dir, compares to `ProcessHandle.of(pid)`. Stale lock (PID gone) is the
     * 2026-05-17-class issue the audit found (`2420` from a previous session).
     */
    internal fun checkLockLiveness(profileDir: Path): CheckResult {
        val name = "lock-liveness"
        val lockPid = profileDir.resolve(".lock.pid")
        if (!Files.exists(lockPid)) {
            return CheckResult(name, Severity.OK, "no lock file (no daemon running)", emptyList())
        }
        val pidStr = try {
            Files.readString(lockPid).trim()
        } catch (e: Exception) {
            return CheckResult(name, Severity.WARN, "lock file unreadable: ${e.message}", emptyList())
        }
        // The `.lock.pid` sidecar carries the mode-mutex wire format
        // `<pid> <mode>` (e.g. `551057 daemon`); parse only the first
        // whitespace-separated token, mirroring ProcessLock.readHolderPid.
        // A legacy pid-only file (`<pid>\n`) still parses cleanly.
        val pid = pidStr.substringBefore(' ').toLongOrNull()
            ?: return CheckResult(name, Severity.WARN, "lock file contents not a PID: '$pidStr'", emptyList())
        return if (isLockHolderAlive(pid, lockPid)) {
            CheckResult(name, Severity.OK, "daemon alive (PID $pid)", emptyList())
        } else {
            CheckResult(
                name,
                Severity.WARN,
                "stale lock — PID $pid is not running (consider removing $lockPid)",
                emptyList(),
            )
        }
    }

    /**
     * **Check 2 — Cursor freshness.** Reads `last_full_scan`, `delta_cursor`,
     * `pending_cursor`, `pending_cursor_complete`. Warns on > 7 days stale or
     * `pending_cursor_complete == "false"`. Stale cursors mean a missed-event
     * window — the engine will under-report local changes until the next full
     * scan.
     */
    internal fun checkCursorFreshness(
        db: StateDatabase,
        now: Instant,
    ): CheckResult {
        val name = "cursor-freshness"
        val cursor: CursorStateView = CursorState(db)
        val lastFullScan = cursor.lastFullScan
        val deltaCursor = cursor.deltaCursor
        val pendingCursor = cursor.pendingCursor
        val pendingComplete = cursor.pendingComplete.raw
        // Written beside pending_cursor_complete: what the gather could not read (archive#1234).
        val skippedPaths = cursor.skippedPaths
            ?.split('\n')?.filter { it.isNotEmpty() }.orEmpty()
        val detail = mutableListOf<String>()
        detail += "last_full_scan = ${lastFullScan ?: "(unset)"}"
        detail += "delta_cursor = ${deltaCursor ?: "(unset)"}"
        detail += "pending_cursor = ${pendingCursor ?: "(unset)"}"
        detail += "pending_cursor_complete = ${pendingComplete ?: "(unset)"}"
        detail += "pending_cursor_skipped_paths = ${skippedPaths.take(5).ifEmpty { listOf("(none)") }.joinToString()}"

        var severity = Severity.OK
        var summary = "fresh"

        if (lastFullScan != null) {
            val age = ageDaysOrNull(lastFullScan, now)
            if (age != null && age > 7) {
                severity = Severity.WARN
                summary = "last_full_scan is $age days old (> 7-day threshold)"
            }
        } else {
            severity = Severity.WARN
            summary = "last_full_scan never recorded"
        }
        if (pendingComplete == "false") {
            severity = Severity.WARN
            // archive#523: the promotion is unconditional, so this flag survives the run — a skipped
            // folder (the walk could not list it) reads the same as a mid-pass interruption.
            // archive#1234: when the gather named what it could not read, the summary names it too.
            summary =
                if (skippedPaths.isEmpty()) {
                    "pending_cursor_complete=false (the last gather was incomplete: a folder could not be listed, or the pass was interrupted — re-run sync; consider --reset if the skipped subtree matters)"
                } else {
                    val more = if (skippedPaths.size == 1) "" else " (and ${skippedPaths.size - 1} more)"
                    "pending_cursor_complete=false (the last gather could not read ${skippedPaths.first()}$more — items under it are not in the view; re-run sync; consider --reset if the skipped subtree matters)"
                }
        }
        return CheckResult(name, severity, summary, detail)
    }

    /**
     * **Check 3 — Hydration drift.** Sample up to 5000 rows (or all rows under
     * `--full`) with `is_hydrated=1`. For each, verify the file exists on disk
     * under `syncRoot`. The count of missing files is the seed UD-267 (the
     * dedicated hydration-drift ticket) will graduate into a sweeper. Severity:
     * `WARN` > 50, `ERR` > 1000. Sample worst 5 paths in detail.
     */
    internal fun checkHydrationDrift(
        db: StateDatabase,
        syncRoot: Path,
        full: Boolean,
        where: String = "missing on disk",
    ): CheckResult {
        val name = "hydration-drift"
        // #841 (#749-8): the sample alone, not every row as an object.
        val hydratedFiles = db.hydratedFiles(if (full) null else HYDRATION_SAMPLE)
        var missing = 0
        var invalid = 0
        val sampleMissing = mutableListOf<String>()
        for (entry in hydratedFiles) {
            val local = runCatching { syncRoot.resolve(entry.path.trimStart('/')) }.getOrNull()
            if (local == null) {
                invalid++
                if (sampleMissing.size < SAMPLE_DETAIL) sampleMissing += entry.path
            } else if (!Files.exists(local)) {
                missing++
                if (sampleMissing.size < SAMPLE_DETAIL) sampleMissing += entry.path
            }
        }
        val scope = if (full) "full table" else "sample ${hydratedFiles.size} rows"
        val severity = when {
            missing > 1000 -> Severity.ERR
            missing > 50 || invalid > 0 -> Severity.WARN
            else -> Severity.OK
        }
        val summary = "$missing of ${hydratedFiles.size} hydrated rows $where, $invalid invalid local name(s) ($scope)"
        val detail = mutableListOf<String>()
        if (sampleMissing.isNotEmpty()) {
            detail += "sample missing paths:"
            sampleMissing.forEach { detail += "  $it" }
        }
        return CheckResult(name, severity, summary, detail)
    }

    /**
     * **Check 4 — Local orphans.** Walks sync root (sampled to 5000 entries by
     * default, full walk under `--full`) and checks each file path against
     * `db.getEntry(...)`. The 2026-05-17 audit found 90 orphans on the
     * Internxt profile; severity escalates at > 100. Sample 5 in detail.
     *
     * Skips well-known sidecar dirs (`.unidrive-trash`, `.unidrive-versions`)
     * that legitimately hold files not in state.db.
     */
    internal fun checkLocalOrphans(
        db: StateDatabase,
        syncRoot: Path,
        full: Boolean,
        excludePatterns: List<String> = emptyList(),
    ): CheckResult {
        val name = "local-orphans"
        if (!Files.exists(syncRoot)) {
            return CheckResult(name, Severity.WARN, "sync root does not exist: $syncRoot", emptyList())
        }
        var orphanCount = 0
        var scanned = 0
        var excluded = 0
        val sampleOrphans = mutableListOf<String>()
        val sidecarDirs = setOf(".unidrive-trash", ".unidrive-versions")
        Files.walk(syncRoot).use { stream ->
            for (p in stream.iterator()) {
                if (p == syncRoot) continue
                if (Files.isDirectory(p)) continue
                val dbPath = engineKey(syncRoot.relativize(p))
                if (dbPath == "/") continue
                val rel = dbPath.removePrefix("/")
                // Skip sidecar dirs
                if (sidecarDirs.any { rel == it || rel.startsWith("$it/") }) continue
                // PR archive#47 Codex P2: skip configured excludes (same path-key
                // shape LocalScanner.isExcluded uses: leading slash, forward
                // slashes). Without this filter a profile with
                // exclude_patterns = ["/Videos/**"] reports every excluded
                // file as an orphan and falsely trips the WARN threshold.
                if (excludePatterns.any { pattern -> org.krost.unidrive.sync.Reconciler.matchesGlob(dbPath, pattern) }) {
                    excluded++
                    continue
                }
                scanned++
                if (db.getEntry(dbPath) == null) {
                    orphanCount++
                    if (sampleOrphans.size < SAMPLE_DETAIL) sampleOrphans += dbPath
                }
                if (!full && scanned >= ORPHAN_SAMPLE) break
            }
        }
        val scope = if (full) "full walk" else "sample $scanned files"
        val severity = if (orphanCount > 100) Severity.WARN else Severity.OK
        val excludedNote = if (excluded > 0) " (skipped $excluded excluded files)" else ""
        val summary = "$orphanCount orphans of $scanned files scanned ($scope)$excludedNote"
        val detail = mutableListOf<String>()
        if (sampleOrphans.isNotEmpty()) {
            detail += "sample orphans (on disk, no state.db row):"
            sampleOrphans.forEach { detail += "  $it" }
        }
        return CheckResult(name, severity, summary, detail)
    }

    /**
     * **Check 5 — Effective scope (UD-256).** Print `effective_scope` (if set)
     * so the operator sees what bare bidirectional would refuse. Informational
     * `OK` always — the persisted scope itself is not a problem, the absence
     * of it under bare bidirectional is, but that's already enforced by
     * SyncEngine and surfaced at command run time.
     */
    internal fun checkEffectiveScope(db: StateDatabase): CheckResult {
        val name = "effective-scope"
        val scope = ScopeState(db).effectiveScope
        return if (scope == null) {
            CheckResult(name, Severity.OK, "no narrowed scope (full-tree sync)", emptyList())
        } else {
            CheckResult(
                name,
                Severity.OK,
                "scope = $scope (UD-256: bare bidirectional would refuse without --full-tree)",
                emptyList(),
            )
        }
    }

    /**
     * **Check 6 — Quota freshness.** Warn if `quota_fetched_at` is > 7 days old.
     * The 2026-05-17 audit found a 17-day-stale cache (681 GB used vs cached
     * 359 GB).
     */
    internal fun checkQuotaFreshness(
        db: StateDatabase,
        now: Instant,
    ): CheckResult {
        val name = "quota-freshness"
        val fetchedAt = QuotaState(db).fetchedAtText
        if (fetchedAt == null) {
            // archive#532: a fresh state has never cached a quota — expected, not a warning.
            // It used to be the single WARN that made `doctor` exit non-zero on a
            // profile that had done nothing wrong.
            return CheckResult(name, Severity.OK, "no cached quota yet (run `unidrive quota` to enable the freshness check)", emptyList())
        }
        val age = ageDaysOrNull(fetchedAt, now)
        return if (age != null && age > 7) {
            CheckResult(name, Severity.WARN, "quota cache is $age days old (> 7-day threshold)", listOf("fetched_at = $fetchedAt"))
        } else {
            CheckResult(name, Severity.OK, "quota cache is fresh (age=${age ?: "?"} days)", listOf("fetched_at = $fetchedAt"))
        }
    }

    /**
     * **Check — Write-upload durability.** Reports rows that were written
     * locally (through a FUSE mount) but never uploaded to the cloud: a
     * `local:` synthetic `remote_id` AND a stamped `last_error_at` (an
     * `openForWrite` upload was attempted and failed). The co-daemon's
     * close() already returned 0 to the user, so without this surface the
     * data sits only on disk silently. WARN whenever any row that can still
     * recover exists — a name block, a refusal the provider gave for another
     * reason, a plain failed attempt — with sample paths in detail, each with
     * its cause (gkrost/unidrive-cli#852). The advice follows [mode]: a mount
     * profile has no `sync` to re-run, its daemon replays the uploads at
     * startup. Rows the provider's plan refuses as such (`plan_limit` — on
     * Internxt the empty files a free plan declines) recover only through the
     * plan or the content, not by acting on the file, so they are their own
     * informational [Severity.OK] check (`write-upload-plan-refusals`) with
     * the refusal's reason and never inflate the warning
     * (gkrost/unidrive-cli#852). The detail lists [SAMPLE_DETAIL] paths;
     * [full] lists every path, and the summary names `doctor --full` whenever
     * the sample hid rows — the pointer lives in the summary because the
     * detail block only prints under `-v` (gkrost/unidrive-cli#852). Read-only.
     */
    internal fun checkWriteUploadFailures(
        db: StateDatabase,
        mode: ProfileMode? = null,
        full: Boolean = false,
    ): List<CheckResult> {
        val name = "write-upload-failures"
        // Every matching row: the count and the cause split are exact even where the detail stays a sample.
        val rows = db.writeUploadFailedPaths(Int.MAX_VALUE)
        if (rows.isEmpty()) {
            return listOf(CheckResult(name, Severity.OK, "no files written locally but unsynced", emptyList()))
        }
        // The detail block samples [SAMPLE_DETAIL] paths; --full lists every path (gkrost/unidrive-cli#852).
        fun sampled(lines: List<String>): List<String> =
            if (full || lines.size <= SAMPLE_DETAIL) lines else lines.take(SAMPLE_DETAIL)

        // The detail block only prints under -v, so the pointer to the full list lives in the summary.
        fun fullListPointer(total: Int): String =
            if (!full && total > SAMPLE_DETAIL) "; `unidrive doctor --full --verbose` lists every path" else ""

        // Grouped by cause, most specific first: a name block, then a refusal
        // of the request itself, then a plain failed attempt.
        val (nameBlocked, afterNames) = rows.partition { it.nameBlock != null }
        val (refused, failed) = afterNames.partition { it.uploadRefused != null }
        // A plan refusal declines these bytes as such: only a changed plan or
        // content uploads them, so the row informs instead of warning.
        val (planRefused, otherRefused) = refused.partition {
            UploadRefusals.reason(it.uploadRefused, it.localMtime, it.localSize)?.let(UploadRefusals::isPlanLimit) == true
        }
        val results = mutableListOf<CheckResult>()
        val recoverableLines = buildList {
            for (row in nameBlocked) add("  ${row.path} — blocked by name: ${row.nameBlock?.substringBefore('|')}")
            for (row in otherRefused) {
                val reason = UploadRefusals.reason(row.uploadRefused, row.localMtime, row.localSize)
                add("  ${row.path} — refused by the provider${reason?.let { ": $it" } ?: ""}")
            }
            for (row in failed) add("  ${row.path} — upload attempt failed")
        }
        if (recoverableLines.isNotEmpty()) {
            val advice =
                if (mode == ProfileMode.MOUNT) {
                    "the daemon replays these uploads at startup — check it is running"
                } else {
                    "re-run sync to retry"
                }
            results +=
                CheckResult(
                    name,
                    Severity.WARN,
                    "${recoverableLines.size} file(s) written locally but not uploaded to cloud ($advice)" +
                        fullListPointer(recoverableLines.size),
                    listOf(if (full) "all unsynced paths (written locally, not uploaded), by cause:" else "sample unsynced paths (written locally, not uploaded), by cause:") +
                        sampled(recoverableLines),
                )
        }
        // Every row is plan-refused: the check stays present as OK, so a consumer keyed on the name never reads "not run" (gkrost/unidrive-cli#852 review).
        if (recoverableLines.isEmpty() && planRefused.isNotEmpty()) {
            results += CheckResult(name, Severity.OK, "no recoverable files written locally but unsynced", emptyList())
        }
        if (planRefused.isNotEmpty()) {
            val planLines =
                planRefused.map { row ->
                    "  ${row.path} — refused by the plan: ${UploadRefusals.reason(row.uploadRefused, row.localMtime, row.localSize)}"
                }
            results +=
                CheckResult(
                    "write-upload-plan-refusals",
                    Severity.OK,
                    "${planLines.size} file(s) the provider's plan refuses (a changed plan or content uploads them)" +
                        fullListPointer(planLines.size),
                    sampled(planLines),
                )
        }
        return results
    }

    /**
     * **Check — Rows listed but not resolvable (gkrost/unidrive-cli#40).** Alive rows whose download by the remote id they
     * keep answered "gone" and that nothing healed since: the mount's read tries the file at the row's path first and marks
     * the row only when that cannot stand in (nothing there, the same id, a folder, another row's id, a lookup the provider
     * would not answer); the mirror marks a row on a stable 404. The state view and the cloud disagree about these files,
     * so a client lists them and cannot read them. A refresh that delivers the item at the path adopts its current id and
     * ends the mark, and so does a read that comes through. WARN with the paths (sampled like the other path lists, all
     * of them under [full]); OK when there are none. Read-only.
     */
    internal fun checkUnresolvableRows(
        db: StateDatabase,
        mode: ProfileMode? = null,
        full: Boolean = false,
    ): CheckResult {
        val name = "unresolvable-rows"
        val rows = db.downloadQuarantinedPaths(Int.MAX_VALUE)
        if (rows.isEmpty()) return CheckResult(name, Severity.OK, "every listed file resolved when it was last read", emptyList())
        val advice =
            if (mode == ProfileMode.MOUNT) {
                "run `unidrive refresh`; the daemon log names each with its reason (#40)"
            } else {
                "re-run sync; a delivery of the item ends the mark"
            }
        val pointer = if (!full && rows.size > SAMPLE_DETAIL) "; `unidrive doctor --full --verbose` lists every path" else ""
        val lines = rows.map { (path, at) -> "  $path${at?.let { " — since $it" } ?: ""}" }
        return CheckResult(
            name,
            Severity.WARN,
            "${rows.size} listed file(s) whose cloud copy does not resolve by the id the state keeps ($advice)$pointer",
            listOf(if (full) "all unresolvable rows:" else "sample unresolvable rows:") +
                if (full || lines.size <= SAMPLE_DETAIL) lines else lines.take(SAMPLE_DETAIL),
        )
    }

    /**
     * **Check — Hydration cache size (archive#450).** Total bytes of the profile's hydration cache directory
     * against its budget (`hydration_cache_max_bytes`, 0 = unlimited, below 0 = the cache is off, #404). WARN
     * when over budget: the
     * eviction pass skips files with an open handle, a queued or failed upload, an unfinished create
     * or an unsynced edit, so a cache that stays over budget is holding bytes that exist nowhere else
     * (or the daemon has not run a pass yet). Read-only.
     */
    internal fun checkHydrationCache(
        cacheDir: Path,
        budgetBytes: Long,
    ): CheckResult {
        val name = "hydration-cache"
        var bytes = 0L
        var files = 0
        if (Files.isDirectory(cacheDir)) {
            Files.walk(cacheDir).use { stream ->
                for (p in stream.iterator()) {
                    if (Files.isRegularFile(p)) {
                        files++
                        bytes += runCatching { Files.size(p) }.getOrDefault(0L)
                    }
                }
            }
        }
        val budget =
            when {
                budgetBytes > 0 -> formatBytes(budgetBytes)
                budgetBytes == 0L -> "unlimited"
                else -> "off (no content cache)"
            }
        val summary = "$files file(s), ${formatBytes(bytes)} of $budget budget ($cacheDir)"
        val over = budgetBytes > 0 && bytes > budgetBytes
        return CheckResult(
            name,
            if (over) Severity.WARN else Severity.OK,
            if (over) "$summary: over budget (protected files cannot be evicted; the daemon trims at start and after each close)" else summary,
            emptyList(),
        )
    }

    private fun formatBytes(n: Long): String = if (n < 0) "$n B" else formatSizePrecise(n)

    /**
     * **Check 7 — Recent destructive activity.** Tails the last 7 days of
     * `audit-*.jsonl` files under the profile dir, counting `Delete` actions
     * per day. Severity: `WARN` if any day > 50, `ERR` if any day > 200. The
     * 2026-05-16 incident (405 deletes in a single day) would have surfaced
     * here on the very next session.
     *
     * Audit lines are JSON objects with `action`, `path`, `ts` (see
     * [org.krost.unidrive.sync.audit.AuditEntry]). We do shallow JSON parsing —
     * `JsonElement.jsonObject["action"]?.jsonPrimitive?.content` — rather than
     * deserializing to AuditEntry, because the schema may evolve and we only
     * care about two fields.
     */
    internal fun checkRecentDestructive(
        profileDir: Path,
        now: Instant,
    ): CheckResult {
        val name = "recent-destructive"
        if (!Files.isDirectory(profileDir)) {
            return CheckResult(name, Severity.OK, "no profile dir at $profileDir — nothing to check", emptyList())
        }
        val today = LocalDate.ofInstant(now, ZoneOffset.UTC)
        val perDay = sortedMapOf<LocalDate, Int>()
        val sampleDeletes = mutableListOf<String>()
        val parser = Json { ignoreUnknownKeys = true; isLenient = true }

        Files.list(profileDir).use { stream ->
            stream
                .filter { it.fileName.toString().startsWith("audit-") && it.fileName.toString().endsWith(".jsonl") }
                .forEach { file ->
                    // audit-YYYY-MM-DD.jsonl
                    val dateStr = file.fileName.toString().removePrefix("audit-").removeSuffix(".jsonl")
                    val date = try {
                        LocalDate.parse(dateStr)
                    } catch (_: Exception) {
                        return@forEach
                    }
                    if (today.toEpochDay() - date.toEpochDay() > 7) return@forEach
                    try {
                        Files.newBufferedReader(file).useLines { lines ->
                            for (line in lines) {
                                if (line.isBlank()) continue
                                val obj = try {
                                    parser.parseToJsonElement(line)
                                } catch (_: Exception) {
                                    continue
                                }
                                val action = obj.fieldString("action") ?: continue
                                if (action != "Delete") continue
                                perDay.merge(date, 1) { a, b -> a + b }
                                if (sampleDeletes.size < 3) {
                                    val path = obj.fieldString("path") ?: "?"
                                    sampleDeletes += "[$date] $path"
                                }
                            }
                        }
                    } catch (_: Exception) {
                        // unreadable audit file — skip silently; not the doctor's
                        // job to fix log-rotation issues.
                    }
                }
        }
        val worstDay = perDay.maxByOrNull { it.value }
        val severity = when {
            worstDay != null && worstDay.value > 200 -> Severity.ERR
            worstDay != null && worstDay.value > 50 -> Severity.WARN
            else -> Severity.OK
        }
        val summary = if (worstDay != null) {
            "worst day: ${worstDay.value} deletes on ${worstDay.key} " +
                "(total over ${perDay.size} day(s): ${perDay.values.sum()})"
        } else {
            "no deletes in last 7 days"
        }
        val detail = mutableListOf<String>()
        if (perDay.isNotEmpty()) {
            detail += "per-day delete counts:"
            for ((date, count) in perDay) detail += "  $date  $count"
        }
        if (sampleDeletes.isNotEmpty()) {
            detail += "sample destructive paths:"
            sampleDeletes.forEach { detail += "  $it" }
        }
        return CheckResult(name, severity, summary, detail)
    }

    /** What Check 8's probe came to, the three "no answer" kinds kept apart (review of #1232): a status, an endpoint
     *  that was not reached, and the 10 s guard that gave up. A redirect carries the region its answer names. */
    internal sealed interface BucketAnswer {
        data class Status(
            val code: Int,
            val bucketRegion: String? = null,
        ) : BucketAnswer

        data object Unreachable : BucketAnswer

        data object TimedOut : BucketAnswer
    }

    /**
     * **Check 8 — Bucket exposure (gkrost/unidrive-cli#1221, plan S9).** S3 profiles only, and the one doctor check
     * that touches the network: one credential-less GET of the bucket's first listing page
     * ([S3Api.anonymousProbe]). A 200 is the finding — the bucket lists for anyone, so the stored keys guard
     * nothing; a 403 is the clean answer; anything else (404 gone, an error page), a redirect to another region,
     * an unreachable endpoint and the 10 s guard's give-up are "not checked", each with its own why. Never writes.
     * Every other provider type contributes no line, so the doctor output of a non-S3 profile stays exactly as it was.
     */
    internal fun checkBucketExposure(
        answer: BucketAnswer,
        bucket: String,
    ): CheckResult {
        val name = "bucket-exposure"
        return when (answer) {
            is BucketAnswer.Status ->
                when (answer.code) {
                    200 ->
                        CheckResult(
                            name,
                            Severity.WARN,
                            "the bucket '$bucket' answers a listing with no credentials at all (its policy lets anyone list it; the stored keys guard nothing)",
                            listOf(
                                "close the bucket's public access in the provider's console, then re-run this check:",
                                "a refused (403) answer is the clean state (gkrost/unidrive-cli#1221)",
                            ),
                        )
                    403 -> CheckResult(name, Severity.OK, "the bucket refuses a credential-less listing (403)", emptyList())
                    301 ->
                        CheckResult(
                            name,
                            Severity.OK,
                            "not checked: the bucket answers 301 PermanentRedirect — it lies in another region than the profile says" +
                                (answer.bucketRegion?.let { " ($it)" } ?: ""),
                            emptyList(),
                        )
                    else ->
                        CheckResult(
                            name,
                            Severity.OK,
                            "not checked: the endpoint answered ${answer.code}, which is no exposure answer (a gone bucket, an error page)",
                            emptyList(),
                        )
                }
            BucketAnswer.Unreachable -> CheckResult(name, Severity.OK, "not checked: the endpoint was not reached", emptyList())
            BucketAnswer.TimedOut -> CheckResult(name, Severity.OK, "not checked: no answer within ${BUCKET_PROBE_TIMEOUT_MS / 1000} s (the probe waited, then gave up)", emptyList())
        }
    }

    /** The live wiring of Check 8: the resolved profile's bucket, probed once, blocked. Null for every non-S3 profile. */
    internal fun bucketExposureCheck(profile: ProfileInfo): CheckResult? {
        if (profile.type != "s3") return null
        if (offline) return CheckResult("bucket-exposure", Severity.OK, "not checked: --offline", emptyList())
        val config = anonymousConfig(profile) ?: return CheckResult("bucket-exposure", Severity.OK, "not checked: the profile names no bucket", emptyList())
        return checkBucketExposure(probeAnonymously(config) { it.anonymousProbe() }, config.bucket)
    }

    /**
     * **Check 9 — Object exposure (gkrost/unidrive-cli#1233).** S3 profiles only, the second credential-less probe: one
     * HEAD of an object key the state already knows ([S3Api.anonymousObjectHead]). A bucket that refuses an anonymous
     * listing (Check 8's clean 403) can still serve its objects, by a `s3:GetObject` policy or per-object ACLs. A 200 is
     * the finding; a 403 is clean; a 404 for a key the state knows is clean but odd (the object may be gone since the last
     * sync); anything else, no known key, an unreachable endpoint and the 10 s guard's give-up are "not checked", each
     * with its own why. Never writes. The key is not printed: a doctor report gets pasted into issues.
     */
    internal fun checkObjectExposure(
        answer: BucketAnswer?,
        bucket: String,
        hasKey: Boolean,
    ): CheckResult {
        val name = "object-exposure"
        if (!hasKey || answer == null) {
            return CheckResult(name, Severity.OK, "not checked: no known object (the state has no uploaded file to ask about)", emptyList())
        }
        return when (answer) {
            is BucketAnswer.Status ->
                when (answer.code) {
                    200 ->
                        CheckResult(
                            name,
                            Severity.WARN,
                            "an object of the bucket '$bucket' answers a read with no credentials at all (its policy or ACLs let anyone read its objects; the stored keys guard nothing)",
                            listOf(
                                "remove the public read grant (a bucket policy with s3:GetObject on *, or public object ACLs) in the provider's console, then re-run this check:",
                                "a refused (403) answer is the clean state (gkrost/unidrive-cli#1233)",
                            ),
                        )
                    403 -> CheckResult(name, Severity.OK, "a known object refuses a credential-less read (403)", emptyList())
                    404 ->
                        CheckResult(
                            name,
                            Severity.OK,
                            "a credential-less read of a known object answers 404: closed to anyone, but the object may be gone since the last sync",
                            emptyList(),
                        )
                    301 ->
                        CheckResult(
                            name,
                            Severity.OK,
                            "not checked: the bucket answers 301 PermanentRedirect — it lies in another region than the profile says" +
                                (answer.bucketRegion?.let { " ($it)" } ?: ""),
                            emptyList(),
                        )
                    else ->
                        CheckResult(
                            name,
                            Severity.OK,
                            "not checked: the endpoint answered ${answer.code}, which is no exposure answer (an error page)",
                            emptyList(),
                        )
                }
            BucketAnswer.Unreachable -> CheckResult(name, Severity.OK, "not checked: the endpoint was not reached", emptyList())
            BucketAnswer.TimedOut -> CheckResult(name, Severity.OK, "not checked: no answer within ${BUCKET_PROBE_TIMEOUT_MS / 1000} s (the probe waited, then gave up)", emptyList())
        }
    }

    // One live file's remote id (the object key) out of the profile's state.db, read-only; null when there is none or it cannot be read.
    internal fun knownObjectKey(profileDir: Path): String? {
        val stateDb = profileDir.resolve("state.db")
        if (!Files.exists(stateDb)) return null
        val db = StateDatabase(stateDb, readOnly = true)
        return try {
            db.initialize()
            db.anyAliveFileRemoteId()
        } catch (_: Exception) {
            null
        } finally {
            db.close()
        }
    }

    /** The live wiring of Check 9: one known key, one HEAD, blocked. Null for every non-S3 profile. */
    internal fun objectExposureCheck(
        profile: ProfileInfo,
        profileDir: Path,
    ): CheckResult? {
        if (profile.type != "s3") return null
        if (offline) return CheckResult("object-exposure", Severity.OK, "not checked: --offline", emptyList())
        val key = knownObjectKey(profileDir) ?: return checkObjectExposure(null, profile.rawProvider?.bucket.orEmpty(), hasKey = false)
        val config = anonymousConfig(profile) ?: return CheckResult("object-exposure", Severity.OK, "not checked: the profile names no bucket", emptyList())
        return checkObjectExposure(probeAnonymously(config) { it.anonymousObjectHead(key) }, config.bucket, hasKey = true)
    }

    // The profile's bucket with empty keys on purpose: the probes carry no credentials, that is the thing being asked.
    // The keys the profile stores are never read here (doctor stays read-only over the credential files).
    private fun anonymousConfig(profile: ProfileInfo): S3Config? {
        val properties = parent.rawProviderToProperties(profile.rawProvider)
        val bucket = properties["bucket"]?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val region = properties["region"]?.trim()?.takeIf { it.isNotEmpty() } ?: S3Config.DEFAULT_REGION
        val endpoint = properties["endpoint"]?.trim()?.takeIf { it.isNotEmpty() } ?: S3Config.awsEndpoint(region)
        return S3Config(bucket, region, endpoint, accessKey = "", secretKey = "")
    }

    // One probe, blocked, under the 10 s guard. The probe's null (unreachable) and the guard's null (gave up) are kept apart
    // with a sentinel: both surface as null out of withTimeoutOrNull (review of #1232, minor 3).
    private fun probeAnonymously(
        config: S3Config,
        probe: suspend (S3Api) -> AnonymousProbeAnswer?,
    ): BucketAnswer =
        runBlocking {
            val notReached = Any()
            val got =
                withTimeoutOrNull(BUCKET_PROBE_TIMEOUT_MS) {
                    S3Api(config).use { probe(it) ?: notReached }
                }
            when (got) {
                null -> BucketAnswer.TimedOut
                notReached -> BucketAnswer.Unreachable
                else -> BucketAnswer.Status((got as AnonymousProbeAnswer).status, got.bucketRegion)
            }
        }

    // ────────────────────────────────────────────────────────────────────────
    // Rendering.
    // ────────────────────────────────────────────────────────────────────────

    internal fun renderText(
        profileName: String,
        checks: List<CheckResult>,
        detail: Boolean,
    ): String =
        buildString {
            appendLine("unidrive doctor — profile '$profileName'")
            appendLine()
            for (c in checks) {
                val glyph = when (c.severity) {
                    Severity.OK -> "OK "
                    Severity.WARN -> "WARN"
                    Severity.ERR -> "ERR "
                }
                appendLine("[$glyph] ${c.check}: ${c.summary}")
                if (detail && c.detail.isNotEmpty()) {
                    for (line in c.detail) appendLine("       $line")
                }
            }
            appendLine()
            val warnCount = checks.count { it.severity == Severity.WARN }
            val errCount = checks.count { it.severity == Severity.ERR }
            appendLine("Summary: ${checks.size} checks, $warnCount warning(s), $errCount error(s)")
        }

    internal fun renderJson(checks: List<CheckResult>): String {
        val json = Json { prettyPrint = true }
        val element = buildJsonObject {
            put("version", JsonPrimitive(1))
            put("warn_count", JsonPrimitive(checks.count { it.severity == Severity.WARN }))
            put("err_count", JsonPrimitive(checks.count { it.severity == Severity.ERR }))
            put(
                "checks",
                buildJsonArray {
                    for (c in checks) {
                        add(
                            buildJsonObject {
                                put("check", JsonPrimitive(c.check))
                                put("severity", JsonPrimitive(c.severity.name.lowercase()))
                                put("summary", JsonPrimitive(c.summary))
                                put(
                                    "detail",
                                    buildJsonArray { c.detail.forEach { add(JsonPrimitive(it)) } },
                                )
                            },
                        )
                    }
                },
            )
        }
        return json.encodeToString(JsonElement.serializer(), element)
    }

    // ────────────────────────────────────────────────────────────────────────
    // Internals.
    // ────────────────────────────────────────────────────────────────────────

    internal data class CheckResult(
        val check: String,
        val severity: Severity,
        val summary: String,
        val detail: List<String>,
    )

    internal enum class Severity(val rank: Int) {
        OK(0),
        WARN(1),
        ERR(2),
    }

    companion object {
        // Sample sizes balance < 30 s completion against detecting drift on a
        // 200k-entry profile. 5000 rows ≈ 2.5 % of the worst-case profile size,
        // which is enough to surface > 50-missing-files warnings (the threshold)
        // with high probability while keeping disk I/O bounded.
        internal const val HYDRATION_SAMPLE = 5_000
        internal const val ORPHAN_SAMPLE = 5_000

        // The bucket-exposure probe is one request; ten seconds is generous for it (gkrost/unidrive-cli#1221).
        private const val BUCKET_PROBE_TIMEOUT_MS = 10_000L

        // Per-check sample size for detail blocks (sample worst-N paths).
        internal const val SAMPLE_DETAIL = 5

        /**
         * Parse an ISO-8601 instant string and return age in whole days, or
         * null if the timestamp is unparseable. Robust to legacy formats with
         * trailing Z / fractional seconds.
         */
        internal fun ageDaysOrNull(
            isoTimestamp: String,
            now: Instant,
        ): Long? =
            try {
                val ts = Instant.parse(isoTimestamp)
                Duration.between(ts, now).toDays()
            } catch (_: Exception) {
                null
            }

        /** Shallow JSON field accessor — only handles flat string fields. */
        internal fun JsonElement.fieldString(key: String): String? =
            try {
                val obj = (this as? JsonObject) ?: return null
                val v = obj[key] as? JsonPrimitive ?: return null
                v.contentOrNull
            } catch (_: Exception) {
                null
            }
    }
}

// ───────────────────────────────────────────────────────────────────────────
// DEFERRED v2 checks — moved out of this commit to keep the v1 surface
// reviewable. Each is straightforward to land as a follow-up:
//
// 8.  State-vs-config drift — compare `db.getSyncState("sync_root")` against
//     profile.syncRoot. UD-299 already detects this elsewhere; surface it
//     here in doctor.
// 9.  Recent failure spike — tail failures.jsonl in profileDir, bucket by
//     action+truncated-error, flag top-3. The 2026-05-17 sample would have
//     led with `down :: 429 1015` (861 entries).
// 10. Credential health — bind parent.checkCredentialHealth for the active
//     profile and surface the same OK/Warning/Missing/ExpiresIn result.
// 11. JFR-friendly perf snapshot — last_scan_secs_remote /
//     last_scan_count_remote → items/s. Warn if < 10 items/s
//     (likely Cloudflare 1015 rate-limited).
// ───────────────────────────────────────────────────────────────────────────

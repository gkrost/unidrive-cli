package org.krost.unidrive.cli

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.krost.unidrive.hydration.HydrateResult
import org.krost.unidrive.sync.Reconciler
import org.krost.unidrive.sync.StateDatabase
import org.krost.unidrive.sync.model.SyncEntry
import org.krost.unidrive.sync.clearAllPinned
import org.krost.unidrive.sync.setPinned
import org.slf4j.LoggerFactory

/**
 * gkrost/universal-drive-core#1450 B2: `pin` on a mount profile is a stored rule, applied eagerly (owner decision
 * 2026-12-11): the rules in `pin_rules` set `is_pinned` on the file rows they match, now and on rows that arrive later,
 * and the daemon downloads the newly pinned files at once. A pinned row keeps its cache copy when its last handle
 * closes, in the budget pass and in the start sweep (#404). `unpin` removes the rule and clears `is_pinned` on the rows
 * no other rule matches; their copies then fall to the usual reclaim. A rule matches as on a mirror profile
 * ([Reconciler.matchesGlob], the first matching rule decides; folders are never pinned).
 *
 * A pin that puts the pinned files past the cache budget still pins (owner decision 2026-12-14); its reply carries the
 * budget and the overshoot, and the CLI warns. [budgetBytes] is the profile's `hydration_cache_max_bytes`: 0 is
 * unlimited (no warning), below 0 is no content cache (every pinned byte is over it).
 *
 * The verbs (`hydration.pin`, `hydration.unpin`, request `{"verb":...,"pattern":"<glob>"}`) are WRITE class: the owner token.
 *   pin   reply: {"ok":true,"pinned":N,"pinned_bytes":B[,"budget_bytes":C,"over_by_bytes":O]}  N files the rule matches
 *   unpin reply: {"ok":true,"unpinned":N}  N rows no rule keeps pinned any more
 *   refusals:    missing_pattern, invalid_pattern (empty, or a glob the matcher cannot build), no_such_rule (unpin)
 */
internal class MountPins(
    private val db: StateDatabase,
    private val hydrate: suspend (String) -> HydrateResult,
    private val budgetBytes: Long,
    private val scope: CoroutineScope,
    private val matches: (path: String, pattern: String) -> Boolean = Reconciler.Companion::matchesGlob,
) {
    private val log = LoggerFactory.getLogger(MountPins::class.java)
    private val applying = Mutex()
    private val downloading = Mutex()

    suspend fun pin(json: String): String {
        val pattern = patternOf(json) ?: return refusal(json)
        val pinned =
            applying.withLock {
                db.addPinRule(pattern, pinned = true)
                download(apply(db.getAllEntries()))
                db.getAllEntries().filter { !it.isFolder && it.isPinned }
            }
        val matched = pinned.filter { matches(it.path, pattern) }
        val pinnedBytes = pinned.sumOf { it.remoteSize }
        val over = if (budgetBytes == 0L) 0L else pinnedBytes - budgetBytes.coerceAtLeast(0L)
        return buildJsonObject {
            put("ok", true)
            put("pinned", matched.size)
            put("pinned_bytes", pinnedBytes)
            if (over > 0) {
                put("budget_bytes", budgetBytes.coerceAtLeast(0L))
                put("over_by_bytes", over)
            }
        }.toString()
    }

    suspend fun unpin(json: String): String {
        val pattern = patternOf(json) ?: return refusal(json)
        val cleared =
            applying.withLock {
                if (db.getPinRules().none { it.first == pattern }) return reply("no_such_rule")
                db.removePinRule(pattern)
                val before = db.getAllEntries().count { it.isPinned }
                apply(db.getAllEntries())
                before - db.getAllEntries().count { it.isPinned }
            }
        return buildJsonObject {
            put("ok", true)
            put("unpinned", cleared)
        }.toString()
    }

    /**
     * Daemon start, before the cache sweep: logs the stored rules (rules an older `pin` left become live here, so they
     * are named before anything is downloaded) and sets `is_pinned` from them, so the sweep keeps the pinned copies.
     * Returns the pinned files without a local copy, for [download] after the sweep.
     */
    suspend fun applyAtStart(): List<String> {
        val rules = db.getPinRules()
        // No rule left (an unpin while the daemon was stopped): no row stays pinned.
        if (rules.isEmpty()) return emptyList<String>().also { db.clearAllPinned() }
        log.info("pin rules stored for this profile: {}", rules.joinToString { (p, pinned) -> if (pinned) p else "!$p" })
        return applying.withLock { apply(db.getAllEntries()) }
    }

    /** Rows were added or changed (a listing, a poll, a local write): the rules are applied to them. */
    fun onRowsChanged(
        paths: Collection<String>,
        full: Boolean,
    ) {
        if (db.getPinRules().isEmpty()) return
        scope.launch {
            applying.withLock { download(apply(if (full) db.getAllEntries() else db.getEntriesByPaths(paths).values)) }
        }
    }

    // Sets is_pinned on [rows] as the stored rules say; returns the pinned files without a local copy, to download (a pinned
    // file whose download failed is tried again here: at the next start, pin or change of its row).
    private fun apply(rows: Collection<SyncEntry>): List<String> {
        val rules = db.getPinRules()
        val (pin, unpin) = rows.filter { !it.isFolder }.partition { row -> rules.firstOrNull { (p, _) -> matches(row.path, p) }?.second == true }
        db.setPinned(unpin.filter { it.isPinned }.map { it.path }, pinned = false)
        db.setPinned(pin.filter { !it.isPinned }.map { it.path }, pinned = true)
        return pin.filter { !it.isHydrated }.map { it.path }
    }

    /** The eager download, one file at a time behind any earlier batch; a failure is logged and the row stays pinned. */
    fun download(paths: List<String>): Job =
        scope.launch {
            if (paths.isEmpty()) return@launch
            downloading.withLock {
                for (path in paths) {
                    val r = hydrate(path)
                    if (r is HydrateResult.Failed) {
                        log.warn("pinned file {} not downloaded: {}", org.krost.unidrive.io.LogPath.of(path), r.error.message)
                        log.debug("pinned file {} not downloaded", path)
                    }
                }
            }
        }

    private fun patternOf(json: String): String? {
        val pattern = ((Json.parseToJsonElement(json) as? JsonObject)?.get("pattern") as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (pattern.isNullOrEmpty()) return null
        return pattern.takeIf { runCatching { matches("/", it) }.isSuccess }
    }

    private fun refusal(json: String): String {
        val raw = (Json.parseToJsonElement(json) as? JsonObject)?.get("pattern")
        return reply(if (raw == null) "missing_pattern" else "invalid_pattern")
    }

    private fun reply(error: String): String =
        buildJsonObject {
            put("ok", false)
            put("error", error)
        }.toString()

    companion object {
        const val PIN = "hydration.pin"
        const val UNPIN = "hydration.unpin"
        val VERBS = listOf(PIN, UNPIN)
    }
}

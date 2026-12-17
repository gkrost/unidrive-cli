package org.krost.unidrive.cli

import kotlinx.coroutines.runBlocking
import org.krost.unidrive.http.Priority
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import org.krost.unidrive.AuthenticationException
import org.krost.unidrive.CloudItem
import org.krost.unidrive.CloudProvider
import org.krost.unidrive.engine.RemoteErrors
import org.krost.unidrive.engine.RemoteOperationGuard
import org.krost.unidrive.sync.IpcAuth
import org.krost.unidrive.sync.IpcAuthException
import org.krost.unidrive.sync.IpcEndpoint
import org.krost.unidrive.sync.IpcServer
import org.krost.unidrive.sync.StateDatabase
import picocli.CommandLine.Command
import picocli.CommandLine.Option
import picocli.CommandLine.Parameters
import picocli.CommandLine.ParentCommand
import java.nio.file.Files
import java.time.Instant
import java.util.concurrent.Callable

/**
 * `unidrive [-p <profile>] ls [<path>]` — list children of a remote folder (no recursion).
 *
 * Source of truth: when a daemon is running for the profile (its IPC socket
 * exists), `ls` queries the daemon's `state.db` view via `hydration.list` — the
 * SAME view the FUSE mount serves. This keeps the two surfaces consistent: a
 * remote change is reflected in `ls` exactly when (and only when) it is reflected
 * in the mount, so the two can never contradict each other during the stale
 * window. To pull fresh remote state into that view, run `unidrive refresh`.
 *
 * When no daemon is running (cold profile, no prior `sync`/`mount`), `ls` falls
 * back to a live `provider.listChildren(path)` query — the canonical way to
 * verify "did my upload land?" without a daemon. With no daemon there is no
 * mount view to disagree with, so the consistency concern does not apply.
 */
@Command(name = "ls", description = ["List children of a remote folder (no recursion)"], mixinStandardHelpOptions = true)
class LsCommand : Callable<Int> {
    @ParentCommand
    lateinit var parent: Main

    @Parameters(index = "0", arity = "0..1", defaultValue = "/", description = ["Remote path to list (default: /)"])
    lateinit var path: String

    @Option(
        names = ["--live"],
        description = [
            "Force a live provider query even when a daemon is running. By default " +
                "ls reads the daemon's state.db view (the same source the mount serves) " +
                "so the two surfaces stay consistent.",
        ],
    )
    var live: Boolean = false

    override fun call(): Int {
        val normalized = normalizeLsPath(path)
        val profile = parent.resolveCurrentProfile()
        val config = parent.loadSyncConfig()
        val socketPath = IpcServer.defaultSocketPath(profile.name)

        // Single source of truth: when a DAEMON serves this profile, read its
        // state.db view so ls agrees with the mount. --live opts out. A plain
        // `unidrive sync` watcher binds the same socket + hydration verbs, but its
        // snapshot is not the mount view — identify the daemon positively via the
        // lock-pid modeToken (the same signal `daemon status` uses) and otherwise
        // fall through to the documented live provider query.
        if (!live && daemonHoldsLock(parent.providerConfigDir()) && Files.exists(socketPath)) {
            val endpoint = IpcEndpoint(socketPath, parent.providerConfigDir(), profile.name)
            val entries = queryDaemonView(endpoint, normalized)
            if (entries != null) {
                val view = resolveDaemonView(normalized, entries) { queryDaemonView(endpoint, it) }
                // Undecidable: the parent lookup failed mid-way (daemon shut down between the two IPC
                // round-trips) — presence is undecidable from the view; the live query below answers.
                serveDaemonView(normalized, view)?.let { return it }
            }
            // Daemon socket exists but the query failed (mid-shutdown / stale
            // socket). Fall through to the live query rather than failing.
        }

        val provider = parent.createProvider()
        val listing =
            try {
                runBlocking(Priority.Foreground) {
                    provider.authenticateOrSignIn()
                    listLive(provider, normalized)
                }
            } catch (e: AuthenticationException) {
                parent.handleAuthError(e, provider)
                return 1
            } finally {
                provider.close()
            }
        // #1457: the provider's folder listings are not read-your-writes; stdout stays the listing alone for scripts.
        if (live) System.err.println(LIVE_LISTING_NOTE)
        if (listing == null) return noSuchPath(normalized)
        // The daemon's own guard (exclude patterns and, for a mount profile, the ignore rules), so the live
        // listing marks what the daemon's listing marks.
        val dbFile = parent.providerConfigDir().resolve("state.db")
        // Read-only: ls only marks exclusions against the rows; an open that writes would cost every
        // listing a commit and fail on a file the user made read-only. A read-only open refuses an
        // unstamped (pre-redesign) file; ls then lists without exclusion marks, as with no state.db at all
        // (initializeReadOnly closes its connection on that refusal).
        val db =
            if (Files.exists(dbFile)) {
                runCatching { StateDatabase(dbFile, readOnly = true).also { it.initialize() } }.getOrNull()
            } else {
                null
            }
        try {
            val guard =
                cliExclusionGuard(config, profile.name, profile.mode, db = db, lost = { path -> db?.getEntry(path)?.let { !it.isFolder && it.isPendingUpload } == true }) { path ->
                    db?.getEntry(path)?.let { !it.isFolder && it.remoteId != null } == true
                }
            printChildren(listing, guard)
        } finally {
            db?.close()
        }
        return 0
    }

    /**
     * Prints [view] and returns the exit code, or returns null for [DaemonLsView.Undecidable] (the caller lists live).
     * #825: the daemon view looks like a live listing, so a one-line note on stderr says where it comes from; stdout
     * stays the listing alone for scripts.
     */
    internal fun serveDaemonView(
        normalized: String,
        view: DaemonLsView,
    ): Int? {
        if (view == DaemonLsView.Undecidable) return null
        System.err.println(DAEMON_VIEW_NOTE)
        return when (view) {
            is DaemonLsView.Listing -> 0.also { printDaemonEntries(view.entries) }
            is DaemonLsView.SelfFile -> 0.also { printDaemonEntries(listOf(view.entry)) }
            else -> noSuchPath(normalized)
        }
    }

    private fun noSuchPath(normalized: String): Int {
        System.err.println("ls: no such remote path: $normalized")
        return 1
    }

    /**
     * Query the daemon's state.db view for the direct children of [normalized].
     * Returns the parsed entries, or null if the daemon could not be reached or
     * replied with an error (caller falls back to the live provider query).
     * `internal` so the ls-agrees-with-mount-view test can assert it returns the
     * same view `hydration.list` serves.
     */
    internal fun queryDaemonView(
        endpoint: IpcEndpoint,
        normalized: String,
        timeoutMs: Long = DAEMON_VIEW_TIMEOUT_MS,
    ): List<ViewEntryParsed>? {
        // hydration.list uses "prefix"; "/" and "" both mean root.
        val prefix = if (normalized == "/") "" else normalized
        return try {
            // A read-scope connection: ls only lists (docs/dev/specs/ipc-authentication.md). buildJsonObject escapes
            // what would end the request line (a newline in a path) and whatever else a JSON string must escape.
            val request = buildJsonObject { put("verb", "hydration.list"); put("prefix", prefix) }.toString()
            // A daemon that does not answer in time is no view: the live listing below answers.
            val line = (ipcRequest(endpoint, IpcAuth.Scope.READ, request, timeoutMs) as? IpcReply.Line)?.text
            val reply = line?.asJsonObjectOrNull()
            if (reply?.isOkReply() != true) return null
            parseListEntries(reply)
        } catch (e: IpcAuthException) {
            // Not answered without authentication; the live query below still answers.
            System.err.println("ls: ${e.message}; listing live instead")
            null
        } catch (e: java.io.IOException) {
            null
        }
    }

    private fun printDaemonEntries(entries: List<ViewEntryParsed>) {
        if (entries.isEmpty()) return
        val sorted =
            entries.sortedWith(
                compareByDescending<ViewEntryParsed> { it.isFolder }.thenBy { it.basename().lowercase() },
            )
        val nameWidth =
            sorted.maxOf { displayName(it.basename(), it.isFolder, it.excluded).length }.coerceAtMost(60)
        for (item in sorted) {
            val displayName = displayName(item.basename(), item.isFolder, item.excluded)
            val size = if (item.isFolder) "" else CliProgressReporter.formatSize(item.size)
            // Render mtime as ISO-8601, matching the live path's CloudItem.modified.toString().
            val mtime = if (item.mtimeMs > 0) Instant.ofEpochMilli(item.mtimeMs).toString() else "-"
            println("%-${nameWidth}s  %10s  %s".format(displayName, size, mtime))
        }
    }

    private fun ViewEntryParsed.basename(): String = path.substringAfterLast('/')

    private fun printChildren(children: List<CloudItem>, guard: RemoteOperationGuard) {
        if (children.isEmpty()) return
        // Sort: folders first, then files, each alphabetically by name.
        // Matches the Reconciler's ordering so `ls` output lines up with what a
        // subsequent `sync` would walk.
        val sorted =
            children.sortedWith(
                compareByDescending<CloudItem> { it.isFolder }.thenBy { it.name.lowercase() },
            )
        val nameWidth =
            sorted.maxOf {
                displayName(it.name, it.isFolder, guard.isExcludedPath(it.path, it.isFolder)).length
            }.coerceAtMost(60)
        for (item in sorted) {
            // Folder suffix is the classic ls-style trailing '/'; mtime is ISO-8601
            // (matches CloudItem.modified.toString()).
            val displayName = displayName(item.name, item.isFolder, guard.isExcludedPath(item.path, item.isFolder))
            val size = if (item.isFolder) "" else CliProgressReporter.formatSize(item.size)
            val mtime = item.modified?.toString() ?: "-"
            println("%-${nameWidth}s  %10s  %s".format(displayName, size, mtime))
        }
    }

    companion object {
        /** The stderr note of a listing served from the daemon's state.db view (#825). */
        internal const val DAEMON_VIEW_NOTE = "ls: (daemon view; --live asks the cloud)"

        /** The stderr note of `--live` (#1457): the cloud's folder listing can trail what the mount just wrote. */
        internal const val LIVE_LISTING_NOTE =
            "ls: (live listing from the provider; right after a write or a delete it can lag minutes behind what the mount shows)"

        /**
         * Root-absolute, trailing-slash-free form of the user-supplied [path].
         * `hydration.list` and state.db paths carry no trailing slash — without
         * trimming, `ls foo/` would compare `/foo/` against the stored `/foo`
         * and report an existing (empty) folder as missing.
         */
        internal fun normalizeLsPath(path: String): String =
            (if (path.startsWith("/")) path else "/$path").trimEnd('/').ifEmpty { "/" }

        internal fun displayName(name: String, isFolder: Boolean, excluded: Boolean): String {
            val baseName = if (isFolder) "$name/" else name
            return if (excluded) "$baseName [excluded]" else baseName
        }

        /** What `ls` should print when the daemon's state.db view is reachable. */
        internal sealed interface DaemonLsView {
            /** Direct children of the queried path (possibly empty — an existing folder). */
            data class Listing(val entries: List<ViewEntryParsed>) : DaemonLsView

            /** The queried path is a file: list that single entry, like `ls <file>`. */
            data class SelfFile(val entry: ViewEntryParsed) : DaemonLsView

            /** The parent view is enumerated and does not contain the path. */
            data object NoSuchPath : DaemonLsView

            /**
             * The parent query failed (daemon shut down between the two IPC
             * round-trips) — presence cannot be decided from the view; the
             * caller falls through to the live provider query.
             */
            data object Undecidable : DaemonLsView
        }

        /**
         * Resolve what `ls` should print for [normalized] given its [children]
         * from the daemon view. `hydration.list` answers a missing path with an
         * empty list, same as an empty folder — an empty non-root listing is
         * therefore resolved against the parent's view: absent there means the
         * path does not exist (ls stays consistent with the mount view), a file
         * there lists as that single entry. One caveat accepted for that
         * consistency: during a first enumeration the view can be incomplete,
         * so a not-yet-enumerated existing path reports as missing — `--live`
         * is the escape hatch.
         */
        internal fun resolveDaemonView(
            normalized: String,
            children: List<ViewEntryParsed>,
            parentQuery: (String) -> List<ViewEntryParsed>?,
        ): DaemonLsView =
            when {
                children.isNotEmpty() || normalized == "/" -> DaemonLsView.Listing(children)
                else -> {
                    val parent = parentQuery(normalized.substringBeforeLast('/').ifEmpty { "/" })
                    val self = parent?.find { it.path == normalized }
                    when {
                        parent == null -> DaemonLsView.Undecidable
                        self == null -> DaemonLsView.NoSuchPath
                        self.isFolder -> DaemonLsView.Listing(children)
                        else -> DaemonLsView.SelfFile(self)
                    }
                }
            }

        /**
         * Live listing of [normalized], or null when the path does not exist. Some
         * providers (localfs) return an empty list for a missing path instead of
         * throwing, which made `ls /typo` indistinguishable from an empty folder, so
         * an empty non-root listing is confirmed with [CloudProvider.getMetadata].
         * A file path lists as that single file, like `ls <file>`.
         *
         * #825: a provider that answers a missing folder with a not-found error (Internxt: `Folder not found: X in X`)
         * gets the same metadata probe, so `ls --live` says `no such remote path` instead of the provider's raw error,
         * and a file path that the folder walk refuses still lists. #1453: OneDrive refuses the children of a file with
         * a 422 `notSupported` instead, which gets the same probe ([RemoteErrors.isNotAFolder]); a path the probe says is
         * a folder fails with that refusal, never as an empty listing. Any other failure propagates.
         */
        @Suppress("TooGenericExceptionCaught") // classified by RemoteErrors.isNotFound/isNotAFolder, anything else is rethrown unchanged
        internal suspend fun listLive(
            provider: CloudProvider,
            normalized: String,
        ): List<CloudItem>? {
            var notAFolder: Exception? = null
            val children =
                try {
                    provider.listChildren(normalized)
                } catch (e: Exception) {
                    if (normalized == "/" || !(RemoteErrors.isNotFound(e) || RemoteErrors.isNotAFolder(e))) throw e
                    if (RemoteErrors.isNotAFolder(e)) notAFolder = e
                    null
                }
            if (normalized == "/" || !children.isNullOrEmpty()) return children
            val self = metadataOrNull(provider, normalized) ?: return null
            if (children == null) {
                if (!self.isFolder) return listOf(self)
                notAFolder?.let { throw it }
                return emptyList()
            }
            return if (self.isFolder) children else listOf(self)
        }

        // The metadata probe of [listLive]: null when the provider says [normalized] does not exist.
        @Suppress("TooGenericExceptionCaught") // classified by RemoteErrors.isNotFound, anything else is rethrown unchanged
        private suspend fun metadataOrNull(
            provider: CloudProvider,
            normalized: String,
        ): CloudItem? =
            try {
                provider.getMetadata(normalized)
            } catch (e: Exception) {
                if (RemoteErrors.isNotFound(e)) null else throw e
            }

        // hydration.list reply entry shape (serialiseListEntries in HydrationIpcHandler):
        //   {"path":"...","size":N,"mtime_ms":N,"hydrated":bool,"folder":bool[,<additive fields>]}
        // The fields after `folder` (remote_modified_ms, remote_id, etag, content_id, pending_upload, error, excluded,
        // blocked, ...) are additive and only `excluded` is read, so old and new daemon replies both parse.

        /**
         * Parse the `entries` array out of a `hydration.list` ok reply line. Mirrors the wire shape emitted by
         * [org.krost.unidrive.hydration.HydrationIpcHandler]'s serialiseListEntries. An entry without a path, a size,
         * an mtime and a folder flag is skipped. Throws [kotlinx.serialization.SerializationException] when [reply]
         * is not JSON.
         */
        fun parseListEntries(reply: String): List<ViewEntryParsed> =
            parseListEntries(Json.parseToJsonElement(reply) as? JsonObject ?: return emptyList())

        internal fun parseListEntries(reply: JsonObject): List<ViewEntryParsed> =
            (reply["entries"] as? JsonArray).orEmpty().mapNotNull { element ->
                val entry = element as? JsonObject ?: return@mapNotNull null
                ViewEntryParsed(
                    path = entry.string("path") ?: return@mapNotNull null,
                    size = entry.long("size") ?: return@mapNotNull null,
                    mtimeMs = entry.long("mtime_ms") ?: return@mapNotNull null,
                    isFolder = entry.boolean("folder") ?: return@mapNotNull null,
                    excluded = entry.boolean("excluded") == true,
                )
            }

        private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

        private fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull

        private fun JsonObject.boolean(key: String): Boolean? = (this[key] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull

        /** Public parse-result type so the parser is unit-testable without an IPC round-trip. */
        data class ViewEntryParsed(
            val path: String,
            val size: Long,
            val mtimeMs: Long,
            val isFolder: Boolean,
            val excluded: Boolean = false,
        )
    }
}

/**
 * True only when a DAEMON holds the profile lock — read from the lock-pid `modeToken`,
 * the same signal `daemon status` uses. A plain `unidrive sync` watcher binds the same
 * socket and hydration verbs but is NOT the mount view, so `ls` must mirror the daemon's
 * state.db view only in this case (otherwise it does the documented live provider query).
 */
/** How long `ls` waits for the daemon's `hydration.list` reply before it lists live instead. */
internal const val DAEMON_VIEW_TIMEOUT_MS = 30_000L

internal fun daemonHoldsLock(configDir: java.nio.file.Path): Boolean {
    val lockFile = configDir.resolve(".lock")
    val pidFile = lockFile.resolveSibling("${lockFile.fileName}.pid")
    return (readLockPid(pidFile) as? LockPidReadResult.Present)?.contents?.modeToken == "daemon"
}

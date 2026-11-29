package org.krost.unidrive.tracking

import org.krost.unidrive.CloudItem
import org.krost.unidrive.ProviderException
import org.krost.unidrive.RemoteConflictException
import java.time.Instant

/**
 * Tracking-set engine state model.
 *
 * Core invariant: a path is `Untracked` until the client has actually
 * crossed the sync boundary for it (downloaded or uploaded) at least
 * once. **Untracked paths are invisible to deletion logic** — this is
 * what makes the `.safe/` delete-cascade structurally impossible.
 *
 * The spec is verbatim from the clean-room research pass.
 */
enum class TrackState {
    /** Exists locally and/or remotely; client has NEVER touched it. Invisible to deletion logic. */
    Untracked,

    /** Both sides match the client's snapshot. */
    TrackedSynced,

    /** Local diverged, remote matches snapshot. */
    TrackedLocalMod,

    /** Remote diverged, local matches snapshot. */
    TrackedRemoteMod,

    /** Both diverged — conflict. */
    TrackedBothMod,

    /** Local vanished since snapshot; intent to propagate delete to remote (subject to batch guard). */
    TrackedLocalGone,

    /** Remote vanished since snapshot; intent to propagate delete to local (subject to batch guard). */
    TrackedRemoteGone,

    /** Both gone — cleanup. */
    TrackedBothGone,

    /** Crash-recoverable in-flight: upload started, may have partial remote state. */
    PendingUpload,

    /** Crash-recoverable in-flight: download started, may have partial local state. */
    PendingDownload,

    /** Crash-recoverable in-flight: local delete propagated, awaiting remote ack. */
    PendingDeleteLocal,

    /** Crash-recoverable in-flight: remote delete propagated, awaiting local ack. */
    PendingDeleteRemote,
}

/**
 * What the client knows about a path. Path is presentation; the durable
 * identity (per spec Amendment 1) is `(providerId, remoteFileId)` once known.
 *
 * For a `PendingDownload` or `PendingUpload` row created BEFORE the first
 * round-trip completes, `remoteFileId` may be null — we still want to
 * resume / not double-act on it after a crash. A non-null `remoteFileId` means the remote side was established by a
 * completed transfer or observation, which is what lets a hashless provider's row (no etag) read as remote-gone;
 * the one edge is `claim()`, which copies the id from `observeRemote` even for a tombstoned item.
 *
 * Snapshot fields capture the last successful sync. `localHash` / `localSize`
 * are what the bytes looked like the last time we observed them; `remoteEtag` /
 * `remoteSize` are what the server reported. A path is `TrackedSynced` when
 * the live observations match these snapshot fields.
 */
data class TrackingRecord(
    val path: String,
    val providerId: String,
    val remoteFileId: String?,
    val state: TrackState,
    val localHash: String?,
    val localSize: Long?,
    val remoteEtag: String?,
    val remoteSize: Long?,
    val lastSynced: Instant,
    /** The mtime of the bytes [localHash] was taken of (#745 finding 9: a scan reuses the hash while size and mtime hold). */
    val localMtime: Instant? = null,
    /**
     * gkrost/unidrive-cli#507: the provider's write token of the version [remoteEtag] describes ([CloudItem.version]; OneDrive:
     * the Graph eTag), as the last scan or transfer saw it. Null = the provider has none, or the row predates the column.
     */
    val remoteVersion: String? = null,
) {
    /**
     * gkrost/unidrive-cli#507: the `ifMatchETag` a replace or delete of this row's item carries. A provider with write tokens
     * of its own ([providerReportsVersions]; OneDrive) takes only that token, never the content hash: the scan-time
     * [remoteVersion], so a version saved in the cloud after the scan is refused instead of overwritten. A row without
     * one (written before the column) sends nothing, as before: the provider then fetches the current token itself.
     * Any other provider gets [remoteEtag], its token. The rule of `SyncEntry.ifMatchFor`, the mirror's and the mount's.
     */
    fun writeGuard(providerReportsVersions: Boolean): String? = if (providerReportsVersions) remoteVersion else remoteEtag

    /**
     * gkrost/unidrive-cli#507: this row with the version the scan saw for the bytes it records ([remote] names the same item
     * and content hash; a metadata change moves OneDrive's eTag, not its hash). The replace this pass may plan is then
     * guarded by the scan-time version, not by an older one that would be refused although the bytes are the same.
     */
    internal fun withScanVersion(remote: RemoteObservation): TrackingRecord {
        val seen = remote.version ?: return this
        val sameItem = remote.exists && remote.remoteFileId == remoteFileId
        val sameBytes = remoteEtag != null && remote.etag == remoteEtag
        return if (sameItem && sameBytes && seen != remoteVersion) copy(remoteVersion = seen) else this
    }
}

/**
 * A provider refused a conditional write because its token is stale: the typed conflict, or the provider's own HTTP 412
 * (OneDrive's delete, and its replace of a shared item). The SPI allows either (see `CloudProviderConformanceTest`).
 */
internal fun ProviderException.isStaleTokenRefusal(): Boolean = this is RemoteConflictException || httpStatus == 412

/**
 * Live observation of a local path. `null` means "doesn't exist locally".
 *
 * `inode` is platform-specific (`fileKey()` on POSIX, NTFS file id on
 * Windows when we can get it); it's a future hook for hard-link detection
 * and rename heuristics. Allowed to be null on systems where the JDK
 * can't get one — spec Amendment 1's identity story still works via
 * content-hash matching.
 */
data class LocalObservation(
    val exists: Boolean,
    val hash: String?,
    val size: Long?,
    val mtime: Instant?,
    val inode: String?,
)

/**
 * Live observation of a remote path. `null`-like (exists=false) means the
 * provider reports no such item. `etag` is the server's opaque change
 * marker — when this differs from the tracking snapshot's etag, the
 * remote has changed.
 *
 * `remoteFileId` is the stable identity for spec Amendment 1. Once we have it,
 * we should keep it across path moves.
 */
data class RemoteObservation(
    val exists: Boolean,
    val remoteFileId: String?,
    val etag: String?,
    val size: Long?,
    val hash: String?,
    val serverMtime: Instant?,
    /** gkrost/unidrive-cli#507: the item's write token ([CloudItem.version]), recorded as [TrackingRecord.remoteVersion]. */
    val version: String? = null,
)

/** The observation of this item; [exists] false for a tombstone. The content hash is the change marker (`etag`). */
internal fun CloudItem.observed(exists: Boolean = !deleted): RemoteObservation =
    RemoteObservation(exists, id, etag = hash, size = size, hash = hash, serverMtime = modified, version = version)

/**
 * Opt-in adoption strategy for hashless remote providers (e.g. Internxt,
 * whose API does not return a content hash). The safe default is [OFF]:
 * when both hashes are absent, content identity is unprovable, so the
 * engine surfaces a [ReconcileAction.ReportCollision] instead of silently
 * adopting. Operators who are confident their local and remote copies are
 * in sync can pass [SIZE] or [NAME] to opt in to a weaker match.
 *
 * [OFF]  — default; null-hash entries always produce ReportCollision.
 * [SIZE] — adopt when both hashes are null AND sizes are equal.
 * [NAME] — adopt when both hashes are null AND the path is the same
 *           (i.e. both sides simply exist — the weakest match; useful
 *           for a clean bulk first-scan where name-equality is sufficient
 *           evidence that the file is the same).
 */
enum class AutoMatchMode { OFF, SIZE, NAME }

/**
 * The pure output of the reconciler for one path. Sealed so the engine's
 * apply loop is exhaustive and so action-shape regressions are
 * compile-time visible.
 *
 * Actions are intentionally low-resolution: no batching, no parallelism
 * concerns, no rollback — those live in [BatchGuard] / [TrackingEngine].
 */
sealed class ReconcileAction {
    abstract val path: String

    /** Nothing to do — both sides agree with snapshot, or path is untracked-pure-local. */
    data class NoOp(override val path: String) : ReconcileAction()

    /** Download remote bytes to local. Transitions state to `PendingDownload` → `TrackedSynced`. */
    data class DownloadRemote(override val path: String) : ReconcileAction()

    /** Upload local bytes to remote. Transitions state to `PendingUpload` → `TrackedSynced`. */
    data class UploadLocal(override val path: String) : ReconcileAction()

    /** Local vanished since snapshot — propagate to remote (subject to batch guard). */
    data class PropagateLocalDelete(override val path: String) : ReconcileAction()

    /** Remote vanished since snapshot — propagate to local (subject to batch guard). */
    data class PropagateRemoteDelete(override val path: String) : ReconcileAction()

    /**
     * Both sides diverged from snapshot — conflict. The engine does NOT
     * silently auto-resolve; it records the collision and the user must
     * `unidrive ts claim <path>` to choose a winner. (Spec Amendment 2.)
     */
    data class ReportCollision(override val path: String, val reason: String) : ReconcileAction()

    /**
     * A collision the configured [TsConflictPolicy] resolves automatically as
     * keep-both. The reconciler only decides — it cannot allocate the
     * conflict-copy name, because the taken-name check is IO. The engine
     * applies it: the local bytes are preserved under a conflict-copy path
     * next to [path], uploaded and tracked as their own path; the canonical
     * path is synced to the remote it kept.
     *
     * The invariant the resolution establishes: no cross-attribution of bytes
     * to rows. The canonical row records the remote it kept — never the copy's
     * id/hash/etag, which would make the next pass read the canonical path as
     * remotely changed and download the old remote over the local bytes.
     */
    data class ResolveKeepBoth(override val path: String, val reason: String) : ReconcileAction()
}

/**
 * Conflict-resolution vocabulary for the tracking-set engine. Ts-local and
 * sealed on purpose: the legacy engine's `ConflictPolicy` enum carries
 * variants (`LOCAL_WINS` / `REMOTE_WINS`) this engine does not automate
 * (`ts claim` provides the local-wins shape by hand, `ts unclaim` + `ts sync`
 * the remote-wins shape), and mapping the two vocabularies together would
 * couple this module to the legacy engine's retirement path.
 */
sealed interface TsConflictPolicy {
    /**
     * Report every collision and take no automated action (the default, and
     * the only behaviour before conflict policy existed). The user resolves
     * with `ts claim` / `ts unclaim`.
     */
    data object REPORT : TsConflictPolicy

    /**
     * Keep both versions: at the untracked create-collision the local bytes
     * are uploaded under a conflict-copy path while the canonical path adopts
     * the pre-existing remote; at a tracked both-changed collision the local
     * edit survives as the conflict copy and the canonical path syncs to the
     * remote. Delete-meets-edit stays a reported collision under this policy
     * too — a resolution never resurrects a deleted path.
     */
    data object KEEP_BOTH : TsConflictPolicy
}

/** How many `(conflict copy n)` names [conflictCopyPath] tries before it refuses. */
internal const val KEEP_BOTH_MAX_NAME_ATTEMPTS: Int = 1000

/**
 * The keep-both conflict-copy path for [path]: `dir/stem (conflict copy).ext`,
 * then `dir/stem (conflict copy 2).ext`, … while [isTaken] says the name is in
 * use. The extension is taken from the file name only, so a dot in a folder
 * name never splits the path, and the stem is cut (on a code-point boundary)
 * so the whole name stays within the 255-UTF-16-unit component limit. Throws
 * [IllegalStateException] rather than reuse a taken name once
 * [KEEP_BOTH_MAX_NAME_ATTEMPTS] are spent.
 */
internal inline fun conflictCopyPath(
    path: String,
    isTaken: (String) -> Boolean,
): String {
    val cut = path.lastIndexOf('/')
    val dir = if (cut >= 0) path.substring(0, cut + 1) else ""
    val leaf = path.substring(cut + 1)
    val ext = leaf.substringAfterLast('.', "")
    val stem = if (ext.isNotEmpty()) leaf.substringBeforeLast('.') else leaf
    val dotExt = if (ext.isNotEmpty()) ".$ext" else ""
    for (n in 1..KEEP_BOTH_MAX_NAME_ATTEMPTS) {
        val counter = if (n == 1) "" else " $n"
        val tail = " (conflict copy)$counter$dotExt"
        val candidate = "$dir${org.krost.unidrive.io.NameLimit.fitStem(stem, tail.length)}$tail"
        if (!isTaken(candidate)) return candidate
    }
    error("no free conflict-copy name for $path after $KEEP_BOTH_MAX_NAME_ATTEMPTS attempts")
}

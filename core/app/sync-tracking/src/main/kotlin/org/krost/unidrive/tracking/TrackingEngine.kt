package org.krost.unidrive.tracking

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.krost.unidrive.Capability
import org.krost.unidrive.CloudProvider
import org.krost.unidrive.DeltaCursorExpiredException
import org.krost.unidrive.ProviderException
import org.krost.unidrive.foldersBeforeUpload
import org.krost.unidrive.io.LinkedEntries
import org.krost.unidrive.io.LogPath
import org.krost.unidrive.io.engineKey
import org.krost.unidrive.io.fileSha256Hex
import org.krost.unidrive.sync.ConflictLog
import org.krost.unidrive.sync.HashVerifier
import org.krost.unidrive.sync.Reconciler
import org.krost.unidrive.sync.TrashManager
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.util.UUID

/**
 * Orchestrator for the tracking-set engine.
 *
 * Per-pass flow:
 *   1. Walk local tree under [syncRoot] → map<path, LocalObservation>.
 *   2. Enumerate remote → map<path, RemoteObservation>.
 *   3. Union (local ∪ remote ∪ trackingSet.paths()) — this is what makes
 *      "remote vanished AND local already deleted" still observable.
 *   4. For each path, call [TrackingReconciler.reconcile] and collect
 *      actions. Adoption is decided in the same loop.
 *   5. [BatchGuard.inspect] the full action list. If it trips, drop ALL
 *      delete actions; keep uploads/downloads/collisions.
 *   6. Apply non-NoOp actions: persist `Pending*` row → do IO →
 *      persist final state. The Pending row is what makes the engine
 *      crash-safe: a kill mid-action leaves a row the next pass can
 *      reason about without producing a delete.
 *
 * The engine is deliberately simple. There's no concurrency control
 * here — runs a single pass single-threaded. Real-world parallelism is
 * a follow-up and is the obvious place for the next round of
 * regressions, so keeping it single-threaded keeps the structural-
 * safety story unambiguous.
 *
 * Adoption policy (spec Amendment 2): on first scan with a non-empty
 * `sync_root`, adopt only when local and remote contents match exactly.
 * Anything else surfaces as `ReportCollision` — the user must
 * `unidrive ts claim <path>` to assign a winner.
 */
// One parameter per engine dependency — each is optional with a safe default,
// and grouping them would invent a config object no second consumer shares.
@Suppress("LongParameterList")
class TrackingEngine(
    private val provider: CloudProvider,
    private val trackingSet: TrackingSet,
    private val syncRoot: Path,
    reconciler: TrackingReconciler? = null,
    private val batchGuard: BatchGuard = BatchGuard(),
    private val dryRun: Boolean = false,
    private val excludePatterns: List<String> = emptyList(),
    autoMatch: AutoMatchMode = AutoMatchMode.OFF,
    conflictPolicy: TsConflictPolicy = TsConflictPolicy.REPORT,
    /**
     * The conflict journal (JSONL + backup dir) for both conflict-recording
     * sites: the race-preservation backups and the keep-both audit trail. The
     * location is the caller's — the CLI supplies the legacy convention the
     * `unidrive conflicts` command reads (conflicts.jsonl in the profile's
     * provider config dir, backups under the profile data dir). Null (the
     * default, e.g. a claim-only construction) means no journal: a conflict
     * still leaves the user's file in place, but nothing is backed up or
     * journalled.
     */
    private val conflictLog: ConflictLog? = null,
    /** Hashes a local file's bytes (a seam: the #745 finding 9 tests count the reads). */
    private val localHasher: (Path) -> String = ::fileSha256Hex,
) {
    private val reconciler: TrackingReconciler =
        reconciler
            ?: TrackingReconciler(
                autoMatch,
                conflictPolicy,
                remoteHashMatches = { path, remoteHash ->
                    HashVerifier.matches(
                        syncRoot.resolve(stripLeadingSlash(path)),
                        remoteHash,
                        provider.hashAlgorithm(),
                    )
                },
            )
    private val log = LoggerFactory.getLogger(TrackingEngine::class.java)

    /**
     * Single sync pass. Returns the plan + apply result so the CLI can
     * render `ts status`-style summaries without re-running anything.
     */
    fun syncOnce(): PassReport =
        runBlocking {
            val scan = scanLocal()
            val localObs = scan.observations
            val remoteEnum = enumerateRemote()
            val remoteObs = remoteEnum.observations
            val tracked = trackingSet.paths()
            val universe = (localObs.keys + remoteObs.keys + tracked).toSortedSet()

            val plan = mutableListOf<ReconcileAction>()
            val collisions = mutableListOf<ReconcileAction.ReportCollision>()
            val adopted = mutableListOf<String>()
            val cleanedUp = mutableListOf<String>()

            for (path in universe) {
                // Default-ignore-list (keep-local): desktop/OS junk is never uploaded, adopted,
                // downloaded, or tombstoned. Skipping the whole path — not just its local
                // observation — is what guarantees "don't tombstone": an already-tracked path
                // that becomes excluded is left inert rather than read as locally-gone.
                if (isExcluded(path)) continue
                // A subtree the scan did not see (behind a junction or link, or unreadable) says nothing about
                // its files: absence there is not a local deletion, and nothing is uploaded, downloaded, adopted
                // or cleaned up for it either. The tracking rows stay as they are until the subtree is seen again.
                if (scan.isUnobserved(path)) continue
                val l = localObs[path] ?: LocalObservation(exists = false, hash = null, size = null, mtime = null, inode = null)
                val known = trackingSet.lookup(path)
                val r = remoteObs[path] ?: absentRemoteObservation(remoteEnum.incremental, known)
                // #507: the scan-time version of unchanged bytes becomes the row's, the guard of a replace this pass plans.
                val t = withScanVersion(known, r)

                // Adopt before reconcile so adopt-on-content-match doesn't
                // emit a spurious DownloadRemote on the same pass.
                if (reconciler.shouldAdopt(path, l, r, t)) {
                    if (!dryRun) {
                        trackingSet.adopt(path, provider.id, l, r)
                    }
                    adopted += path
                    continue
                }

                val action = reconciler.reconcile(path, l, r, t)
                if (action is ReconcileAction.NoOp) {
                    // Cleanup branch: tracked row with no observations on either side (spec "both
                    // gone" case); skip in dry-run. The complete check is the delete suppression's
                    // own rule: an incomplete listing's absence is "not seen", not "gone".
                    val bothGone = t != null && !l.exists && !r.exists
                    if (bothGone && remoteEnum.complete) {
                        if (!dryRun) trackingSet.remove(path)
                        cleanedUp += path
                    }
                    continue
                }
                if (action is ReconcileAction.ReportCollision) collisions += action
                plan += action
            }

            val verdict = batchGuard.inspect(plan, trackedTotal = tracked.size)
            val effectivePlan =
                when {
                    !remoteEnum.complete -> {
                        // Remote enumeration didn't see the full inventory
                        // (ProviderException mid-loop, a DeltaPage with
                        // complete=false, or no Delta capability at all).
                        // Tracked paths we didn't see look remote-absent to
                        // the reconciler and would otherwise emit
                        // PropagateRemoteDelete. Suppress all delete actions
                        // unconditionally to avoid propagating spurious
                        // deletes from a transient enumeration failure.
                        log.warn(
                            "Remote enumeration incomplete; suppressing delete actions for this pass " +
                                "(tracked rows that we didn't see are kept, not deleted).",
                        )
                        plan.filterNot {
                            it is ReconcileAction.PropagateLocalDelete ||
                                it is ReconcileAction.PropagateRemoteDelete
                        }
                    }
                    verdict is BatchGuard.Verdict.Deny -> {
                        log.warn("{}", verdict.describe())
                        plan.filterNot {
                            it is ReconcileAction.PropagateLocalDelete ||
                                it is ReconcileAction.PropagateRemoteDelete
                        }
                    }
                    else -> plan
                }

            val applied = if (dryRun) emptyList() else applyActions(effectivePlan)

            if (!dryRun) commitDeltaCursor(remoteEnum, applied, verdict)

            // After file deletes land, reap any remote directory they emptied (and
            // retry any directory whose reap was deferred on an earlier pass). The
            // engine tracks files only (folders are skipped in enumeration), so a
            // locally-deleted folder otherwise leaves an empty remote-directory
            // shell behind. Apply-only: dry-run deletes nothing and retries
            // nothing.
            val reapedDirs =
                if (dryRun) {
                    emptyList()
                } else {
                    // PropagateLocalDelete renders as "del-remote": the local file
                    // vanished, so its remote counterpart was deleted via
                    // provider.delete. Those are the deletions that can empty a
                    // remote directory.
                    val deletedFilePaths =
                        applied
                            .filter {
                                it.outcome == ApplyOutcome.SUCCESS &&
                                    it.action is ReconcileAction.PropagateLocalDelete
                            }
                            .map { it.action.path }
                    reapEmptyDirs(deletedFilePaths)
                }

            PassReport(
                plan = plan,
                effectivePlan = effectivePlan,
                applied = applied,
                adopted = adopted,
                collisions = collisions,
                guardVerdict = verdict,
                remoteEnumerationComplete = remoteEnum.complete,
                cleanedUp = cleanedUp,
                reapedDirs = reapedDirs,
            )
        }

    /**
     * Manual claim: resolve a [ReconcileAction.ReportCollision] (spec
     * Amendment 2) by declaring the local copy authoritative. The row is left
     * in `PendingUpload` with the local snapshot fields null: recording
     * hash(local) alongside etag(remote) would read as "both sides match the
     * snapshot", so the claimed copy would never be uploaded — and a later
     * remote edit would download straight over it. With the local side
     * unproven, the next pass reads localChanged against the observed remote
     * and re-emits the upload; if the remote changed after the claim, that is
     * a both-changed collision again, never a silent overwrite.
     */
    fun claim(path: String) {
        runBlocking {
            val l = observeLocal(path)
            val r = observeRemote(path)
            trackingSet.upsert(
                TrackingRecord(
                    path = path,
                    providerId = provider.id,
                    remoteFileId = r.remoteFileId,
                    state = TrackState.PendingUpload,
                    localHash = null,
                    localSize = null,
                    remoteEtag = r.etag,
                    remoteSize = r.size,
                    lastSynced = Instant.now(),
                    remoteVersion = r.version,
                ),
            )
        }
    }

    /** Remove [path] from the tracking set. */
    fun unclaim(path: String) {
        trackingSet.remove(path)
    }

    /**
     * The delta cursor moves only after the plan ran, and never on a dry run. A cursor saved before the apply
     * step would drop a remote edit whose download failed (the next incremental delta no longer lists it) and
     * the tombstones of deletes the batch guard held back. Holding the cursor replays them; the pass stays
     * idempotent because every action re-derives from observations.
     */
    private fun commitDeltaCursor(
        remoteEnum: RemoteEnumResult,
        applied: List<AppliedAction>,
        verdict: BatchGuard.Verdict,
    ) {
        if (!remoteEnum.complete) return
        when {
            applied.any { it.outcome == ApplyOutcome.FAILED } ->
                log.warn("Holding the delta cursor: an action failed, so the next pass replays the delta.")
            applied.any { it.outcome == ApplyOutcome.SKIPPED && it.action !is ReconcileAction.NoOp } ->
                log.warn(
                    "Holding the delta cursor: an action was skipped with its remote observation unresolved " +
                        "(a collision, or a change that landed mid-apply), so the next pass replays the delta; " +
                        "advancing past an unresolved collision would let the next pass upload over the other " +
                        "editor's bytes.",
                )
            verdict is BatchGuard.Verdict.Deny ->
                log.warn("Holding the delta cursor: the batch guard held deletes back, so the next pass replays them.")
            else -> trackingSet.saveDeltaCursor(remoteEnum.endCursor)
        }
    }

    private suspend fun applyActions(plan: List<ReconcileAction>): List<AppliedAction> {
        val out = mutableListOf<AppliedAction>()
        for (action in plan) {
            val applied =
                try {
                    when (action) {
                        is ReconcileAction.NoOp -> AppliedAction(action, ApplyOutcome.SKIPPED, null)
                        is ReconcileAction.ReportCollision -> AppliedAction(action, ApplyOutcome.SKIPPED, action.reason)
                        is ReconcileAction.DownloadRemote -> applyDownload(action)
                        is ReconcileAction.UploadLocal -> applyUpload(action)
                        is ReconcileAction.PropagateLocalDelete -> applyPropagateLocalDelete(action)
                        is ReconcileAction.PropagateRemoteDelete -> applyPropagateRemoteDelete(action)
                        is ReconcileAction.ResolveKeepBoth -> applyKeepBoth(action)
                    }
                } catch (e: CancellationException) {
                    // A stop is not a failure of this action: no failure count, log line or failure-log entry.
                    throw e
                } catch (e: Exception) {
                    log.warn("Apply failed for {}: {}", LogPath.of(action.path), e.javaClass.simpleName)
                    log.debug("Apply failed for {}: {}", action.path, e.message)
                    AppliedAction(action, ApplyOutcome.FAILED, e.message)
                }
            out += applied
        }
        return out
    }

    private suspend fun applyDownload(action: ReconcileAction.DownloadRemote): AppliedAction {
        val path = action.path
        val dest = syncRoot.resolve(stripLeadingSlash(path))
        // Step 1: persist PendingDownload BEFORE network call. This is what makes
        // crash-recovery work: even if we die here, the next pass will see local
        // absent + remote present + PendingDownload row, which still reconciles to
        // DownloadRemote (not a delete).
        val existing = trackingSet.lookup(path)
        val pending =
            TrackingRecord(
                path = path,
                providerId = provider.id,
                remoteFileId = existing?.remoteFileId,
                state = TrackState.PendingDownload,
                localHash = existing?.localHash,
                localSize = existing?.localSize,
                remoteEtag = existing?.remoteEtag,
                remoteSize = existing?.remoteSize,
                lastSynced = Instant.now(),
                remoteVersion = existing?.remoteVersion,
            )
        trackingSet.upsert(pending)

        Files.createDirectories(dest.parent ?: syncRoot)
        val staged = dest.resolveSibling(".${dest.fileName}.unidrive-download-${UUID.randomUUID()}")
        // The remote's identity is read BEFORE the bytes: the row must record
        // the etag of the version that was actually downloaded, not of
        // whatever a probe after the transfer happens to see. Verification
        // below binds the staged bytes to this metadata.
        val meta = provider.getMetadata(path)
        try {
            val written = provider.download(path, staged)
            val current = observeLocal(path)
            if (!matchesTrackedLocalSnapshot(existing, current)) {
                preserveConflict(path, dest, "remote download would overwrite local changes")
                if (existing == null) trackingSet.remove(path) else trackingSet.upsert(existing)
                return AppliedAction(action, ApplyOutcome.SKIPPED, "local changed after scan; preserved conflict copy")
            }
            if (!HashVerifier.verify(staged, meta.hash, provider.hashAlgorithm())) {
                throw ProviderException(
                    "download of $path does not match the remote hash reported before the transfer (${meta.hash})",
                )
            }
            if (written != meta.size) {
                throw ProviderException("download of $path wrote $written bytes, the remote item has ${meta.size}")
            }
            Files.move(staged, dest, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(staged)
        }

        val l = observeLocal(path)
        // Adopt the remote state of the version that was downloaded — the
        // metadata read before the transfer, never a fresh probe: a remote
        // change after the download must stay visible as a remote change on
        // the next pass, not be adopted as synced.
        trackingSet.adopt(path, provider.id, l, meta.observed(exists = true))
        return AppliedAction(action, ApplyOutcome.SUCCESS, null)
    }

    private suspend fun applyUpload(action: ReconcileAction.UploadLocal): AppliedAction {
        val path = action.path
        val src = syncRoot.resolve(stripLeadingSlash(path))
        val existing = trackingSet.lookup(path)
        val pending =
            TrackingRecord(
                path = path,
                providerId = provider.id,
                remoteFileId = existing?.remoteFileId,
                state = TrackState.PendingUpload,
                localHash = existing?.localHash,
                localSize = existing?.localSize,
                remoteEtag = existing?.remoteEtag,
                remoteSize = existing?.remoteSize,
                lastSynced = Instant.now(),
                remoteVersion = existing?.remoteVersion,
            )
        trackingSet.upsert(pending)

        // Ensure the remote parent directories exist before uploading a new file
        // into them — a first upload of /a/b/c.txt must create /a, then /a/b.
        // Create them ONE AT A TIME shallowest-first: a child folder can only be
        // created once its parent exists, so a single batch call (which may try
        // to create /a/b before /a commits) is not enough. createFolder tolerates
        // an already-existing folder, so this is idempotent.
        if (existing?.remoteFileId == null) {
            for (dir in provider.foldersBeforeUpload(ancestorDirsToRoot(path)).reversed()) { // shallowest-first
                try {
                    provider.createFolder(dir)
                } catch (e: Exception) {
                    log.debug("createFolder {} raised (likely already exists): {}", dir, e.message)
                }
            }
        }

        // Snapshot BEFORE the upload: an edit saved while the bytes are in flight
        // must still read as a local change on the next pass, not as synced.
        val l = observeLocal(path)
        // A replace carries the token the pass saw, like the delete does: a version saved in the cloud after the
        // scan is refused instead of overwritten (#507: OneDrive's scan-time eTag, see TrackingRecord.writeGuard).
        val ifMatch = existing?.takeIf { it.remoteFileId != null }?.writeGuard(provider.reportsItemVersions)
        val uploaded =
            try {
                provider.upload(src, path, existingRemoteId = existing?.remoteFileId, ifMatchETag = ifMatch)
            } catch (e: ProviderException) {
                if (!e.isStaleTokenRefusal()) throw e
                if (existing != null) trackingSet.upsert(existing)
                return AppliedAction(action, ApplyOutcome.SKIPPED, "remote changed after scan; upload refused, left as a collision")
            }
        if (uploaded.keptBoth && existing != null) {
            // #507: the provider refused the replace and kept both (OneDrive): the newer cloud version stays here, the local
            // bytes landed as uploaded.path. The row keeps the version it records, with the sent bytes as its local side, so
            // the next pass downloads the newer version here and the copy (the edit) beside it; the copy is never this row's.
            trackingSet.upsert(existing.copy(state = TrackState.TrackedSynced, localHash = l.hash, localSize = l.size, localMtime = l.mtime))
            return AppliedAction(action, ApplyOutcome.SUCCESS, "remote changed after scan; kept both, the local edit is ${uploaded.path}")
        }
        val r = observeRemote(path).copy(remoteFileId = uploaded.id, etag = uploaded.hash, hash = uploaded.hash, size = uploaded.size, version = uploaded.version)
        trackingSet.adopt(path, provider.id, l, r)
        return AppliedAction(action, ApplyOutcome.SUCCESS, null)
    }

    /**
     * Ancestor directories of [filePath], immediate parent up to — but not
     * including — the sync root. `/a/b/c.txt` → `["/a/b", "/a"]`; a root-level
     * file → `[]`.
     */
    private fun ancestorDirsToRoot(filePath: String): List<String> {
        val out = mutableListOf<String>()
        var current = filePath
        while (true) {
            val slash = current.lastIndexOf('/')
            if (slash <= 0) break
            current = current.substring(0, slash)
            out += current
        }
        return out
    }

    /**
     * Automated keep-both resolution of a [ReconcileAction.ResolveKeepBoth]
     * (the [TsConflictPolicy.KEEP_BOTH] shape of the two collision sites).
     *
     * The local bytes are preserved as a conflict copy next to the canonical
     * path — `stem (conflict copy).ext` with bounded rename attempts — and
     * uploaded, so the copy becomes its own tracked path and the next pass
     * does not rediscover it as an untracked both-exist collision. Then:
     *
     *  - untracked create-collision (no row at the canonical path): the
     *    pre-existing remote is adopted as-is — the canonical row records the
     *    UNCHANGED remote's id/etag with the local bytes it holds, never the
     *    copy's identity. Recording the copy's identity there would make the
     *    next pass read the path as remotely changed and download the old
     *    remote over the local bytes — the deferred-overwrite trap.
     *  - tracked both-changed: the remote is downloaded onto the canonical
     *    path (metadata read before the bytes, hash/size verified), and the
     *    row records the remote actually written.
     *
     * Crash-safety decomposes into the existing Pending* primitives: the copy
     * upload persists a `PendingUpload` row before any IO, the canonical
     * download persists `PendingDownload` before the transfer, so an
     * interrupted resolution re-derives per the reconciler's pending-recovery
     * short-circuits into a collision at worst — never a delete or an
     * overwrite of bytes the rows don't account for.
     */
    private suspend fun applyKeepBoth(action: ReconcileAction.ResolveKeepBoth): AppliedAction {
        val path = action.path
        val local = observeLocal(path)
        if (!local.exists) return AppliedAction(action, ApplyOutcome.SKIPPED, "local copy vanished before the resolution")
        val remote = observeRemote(path)
        if (!remote.exists) return AppliedAction(action, ApplyOutcome.SKIPPED, "remote copy vanished before the resolution")

        // 1. Allocate the copy path. A name is taken when it is occupied locally,
        //    remotely, or in the tracking set — the next pass must not collide on it.
        val copyPath =
            conflictCopyPath(path) { candidate ->
                Files.exists(syncRoot.resolve(stripLeadingSlash(candidate))) ||
                    trackingSet.lookup(candidate) != null ||
                    observeRemote(candidate).exists
            }

        // 2. Crash-safety: the copy's PendingUpload row goes down BEFORE any IO.
        trackingSet.upsert(
            TrackingRecord(
                path = copyPath,
                providerId = provider.id,
                remoteFileId = null,
                state = TrackState.PendingUpload,
                localHash = null,
                localSize = null,
                remoteEtag = null,
                remoteSize = null,
                lastSynced = Instant.now(),
            ),
        )

        // 3. Preserve the local bytes as the copy, locally.
        val copyLocal = syncRoot.resolve(stripLeadingSlash(copyPath))
        Files.createDirectories(copyLocal.parent ?: syncRoot)
        // No REPLACE_EXISTING: the taken-name check said the path was free; if that
        // raced, failing here leaves a resumable PendingUpload row, never a clobber.
        Files.copy(syncRoot.resolve(stripLeadingSlash(path)), copyLocal)

        // 4. Upload the copy and record its row against its own observations. The
        //    local snapshot is read BEFORE the transfer (an edit while the bytes
        //    are in flight stays a local change), and the landing is verified: a
        //    provider that auto-renames or merges the upload must not leave the
        //    row recording a path the bytes never reached.
        for (dir in provider.foldersBeforeUpload(ancestorDirsToRoot(copyPath)).reversed()) { // shallowest-first
            try {
                provider.createFolder(dir)
            } catch (e: Exception) {
                log.debug("createFolder {} raised (likely already exists): {}", dir, e.message)
            }
        }
        val localCopyObs = observeLocal(copyPath)
        provider.upload(copyLocal, copyPath, existingRemoteId = null)
        val remoteCopyObs = observeRemote(copyPath)
        if (!remoteCopyObs.exists) {
            throw ProviderException("conflict copy upload of $path did not land at $copyPath")
        }
        trackingSet.adopt(copyPath, provider.id, localCopyObs, remoteCopyObs)

        // 5. The canonical side.
        val existing = trackingSet.lookup(path)
        if (existing == null) {
            // Untracked create-collision: adopt the UNCHANGED remote at the
            // canonical path, with the local bytes the path actually holds.
            trackingSet.adopt(path, provider.id, local, remote)
        } else {
            // Tracked both-changed: download the remote onto the canonical path.
            // The local edit is already preserved at the copy, so this overwrite
            // is the resolution, not a loss. PendingDownload before the transfer.
            trackingSet.upsert(existing.copy(state = TrackState.PendingDownload, lastSynced = Instant.now()))
            val dest = syncRoot.resolve(stripLeadingSlash(path))
            // The remote's identity is read BEFORE the bytes (same discipline as
            // applyDownload): the row records the version that was actually written.
            val meta = provider.getMetadata(path)
            val staged = dest.resolveSibling(".${dest.fileName}.unidrive-download-${UUID.randomUUID()}")
            try {
                val written = provider.download(path, staged)
                val matchesMetadata =
                    HashVerifier.verify(staged, meta.hash, provider.hashAlgorithm()) && written == meta.size
                if (!matchesMetadata) {
                    throw ProviderException(
                        "conflict resolution download of $path does not match the metadata read before the " +
                            "transfer (hash ${meta.hash}, size ${meta.size}); wrote $written bytes",
                    )
                }
                Files.move(staged, dest, StandardCopyOption.REPLACE_EXISTING)
            } finally {
                Files.deleteIfExists(staged)
            }
            val l = observeLocal(path)
            trackingSet.adopt(path, provider.id, l, meta.observed(exists = true))
        }

        // 6. Audit trail. The copy path itself is the preserved version — the
        //    journal entry needs no backup copy of its own.
        conflictLog?.record(path, "kept-as-conflict-copy", "kept-canonical", "KEEP_BOTH", null)

        return AppliedAction(action, ApplyOutcome.SUCCESS, "kept both: local edit preserved at $copyPath")
    }

    private suspend fun applyPropagateLocalDelete(action: ReconcileAction.PropagateLocalDelete): AppliedAction {
        val path = action.path
        val existing = trackingSet.lookup(path) ?: return AppliedAction(action, ApplyOutcome.SKIPPED, "untracked")
        val pending = existing.copy(state = TrackState.PendingDeleteRemote, lastSynced = Instant.now())
        trackingSet.upsert(pending)
        // The row's etag is the content hash, which a provider with its own write token (OneDrive) would refuse: it gets the
        // row's scan-time version (#507), and a row from before the version column no guard rather than no delete.
        val ifMatch = existing.writeGuard(provider.reportsItemVersions)
        try {
            provider.delete(path, ifMatchETag = ifMatch)
        } catch (e: ProviderException) {
            if (!e.isStaleTokenRefusal()) throw e
            trackingSet.upsert(existing)
            return AppliedAction(action, ApplyOutcome.SKIPPED, "remote changed after scan; delete refused, left as a collision")
        }
        trackingSet.remove(path)
        return AppliedAction(action, ApplyOutcome.SUCCESS, null)
    }

    private suspend fun applyPropagateRemoteDelete(action: ReconcileAction.PropagateRemoteDelete): AppliedAction {
        val path = action.path
        val existing = trackingSet.lookup(path) ?: return AppliedAction(action, ApplyOutcome.SKIPPED, "untracked")
        val local = syncRoot.resolve(stripLeadingSlash(path))
        val current = observeLocal(path)
        if (!matchesTrackedLocalSnapshot(existing, current)) {
            preserveConflict(path, local, "remote deletion would discard local changes")
            return AppliedAction(action, ApplyOutcome.SKIPPED, "local changed after scan; preserved conflict copy")
        }
        val pending = existing.copy(state = TrackState.PendingDeleteLocal, lastSynced = Instant.now())
        trackingSet.upsert(pending)
        val trashed = TrashManager(syncRoot).trash(path)
        if (Files.exists(trashed) && !matchesTrackedLocalSnapshot(existing, makeLocalObs(trashed))) {
            // The move into trash closes the check/delete race: if bytes
            // changed between the first check and rename, restore them and
            // leave the path tracked for the next collision pass.
            if (!Files.exists(local)) Files.move(trashed, local)
            preserveConflict(path, if (Files.exists(local)) local else trashed, "remote deletion raced with local edit")
            trackingSet.upsert(existing)
            return AppliedAction(action, ApplyOutcome.SKIPPED, "local changed during delete; restored and preserved conflict copy")
        }
        trackingSet.remove(path)
        return AppliedAction(action, ApplyOutcome.SUCCESS, null)
    }

    /**
     * Reap remote directories emptied by file deletions.
     *
     * The engine tracks files only, so a locally-deleted folder propagates its
     * file deletions but leaves the empty remote directory behind. This deletes
     * those now-empty directories.
     *
     * Candidate set = the ancestor directories of every file deleted THIS pass
     * (`deletedFilePaths`) UNION the directories whose reap was deferred on an
     * earlier pass ([TrackingSet.pendingReaps]). The persisted set is what makes
     * reaping converge: the tracking row for a deleted file is removed the moment
     * its delete succeeds, so a directory skipped on the pass that emptied it
     * would otherwise never re-appear as a candidate. Persisting the deferral and
     * replaying it each pass gives an eventually-consistent provider time to
     * settle.
     *
     * Per candidate, after listing its children:
     *  - **empty** → confirmed against the provider's metadata before it is
     *    read as "exists and is empty" — a missing directory lists as empty on
     *    some providers (localfs), and an already-gone directory is not ours to
     *    remove: its pending reap is cleared and nothing is reported as reaped.
     *    A directory that is really there is deleted; on success, clear it from
     *    the pending set; on a provider error, persist it for retry on a later
     *    pass.
     *  - **non-empty** → it has a surviving child. If a TRACKED file still lives
     *    under it, the directory is legitimately populated and is retired from
     *    the pending set (not ours to reap). If no tracked descendant remains,
     *    the listing is treated as not-yet-consistent (a just-trashed file still
     *    shown) and the directory is persisted for a retry.
     *
     * Safety:
     *  - **Empty-verify before delete.** Some providers (Internxt) trash a folder
     *    by CASCADING its whole subtree — so a delete on a non-empty directory
     *    would take untracked children with it. We never rely on the provider to
     *    refuse a non-empty directory; the [CloudProvider.listChildren] gate above
     *    is the primary guard. A wrong deletion is never issued.
     *  - **Deepest-first**, so a nested empty tree collapses bottom-up: reaping
     *    `/a/b/c` first lets `/a/b` then become empty and be reaped in the same pass.
     *  - **Sync root is never a candidate** (ancestor walk is root-exclusive).
     *  - **Best-effort.** A provider error on one directory is logged, persisted
     *    for retry, and skipped; it never aborts the pass.
     */
    private suspend fun reapEmptyDirs(deletedFilePaths: List<String>): List<String> {
        val thisPassCandidates = deletedFilePaths.flatMap { ancestorDirsToRoot(it) }
        val candidates =
            (thisPassCandidates + trackingSet.pendingReaps())
                .distinct()
                // Deepest paths first so children are reaped before their parents.
                .sortedByDescending { it.count { ch -> ch == '/' } }
        if (candidates.isEmpty()) return emptyList()

        val trackedPaths = trackingSet.paths()
        val reaped = mutableListOf<String>()
        for (dir in candidates) {
            try {
                val children = provider.listChildren(dir)
                val stillPopulated = children.any { !it.deleted }
                if (stillPopulated) {
                    // A tracked file under this dir means it is legitimately
                    // populated → retire it. Otherwise the listing is treated as
                    // lagging → persist for a retry.
                    val prefix = "$dir/"
                    val hasTrackedChild = trackedPaths.any { it.startsWith(prefix) }
                    if (hasTrackedChild) {
                        trackingSet.removePendingReap(dir)
                    } else {
                        trackingSet.addPendingReap(dir)
                    }
                    continue
                }
                // An empty listing is confirmed against the provider before it is
                // read as "exists and is empty": a missing directory lists as
                // empty too (localfs answers an absent path with an empty list —
                // the same ambiguity `ls --live` resolves with getMetadata).
                // Without the confirmation the pass would report `rmdir` for a
                // directory that was already gone. Gone takes the not-found
                // outcome: the pending reap is cleared, nothing is deleted and
                // nothing is reported as reaped.
                if (!observeRemote(dir).exists) {
                    log.debug("Remote directory {} already gone, nothing to reap", dir)
                    trackingSet.removePendingReap(dir)
                    continue
                }
                provider.delete(dir)
                trackingSet.removePendingReap(dir)
                reaped += dir
            } catch (e: org.krost.unidrive.FolderNotEmptyException) {
                // Provider refused a non-empty directory — leave it but retry
                // later. Not all providers raise this (Internxt cascades), which
                // is why the listChildren gate above is the primary guard.
                log.debug("Skipped reaping non-empty directory {}: {}", dir, e.message)
                trackingSet.addPendingReap(dir)
            } catch (e: Exception) {
                if (org.krost.unidrive.engine.RemoteErrors.isNotFound(e)) {
                    // Already gone (trashed elsewhere, or an ancestor's reap
                    // cascaded): the goal is met, so a persisted retry is
                    // cleared rather than retried forever.
                    log.debug("Remote directory {} already gone, nothing to reap", dir)
                    trackingSet.removePendingReap(dir)
                } else {
                    log.warn("Failed to reap empty directory {}: {}", LogPath.of(dir), e.javaClass.simpleName)
                    log.debug("Failed to reap empty directory {}: {}", dir, e.message)
                    trackingSet.addPendingReap(dir)
                }
            }
        }
        return reaped
    }

    // ---- observation helpers ----

    /**
     * What a path's [RemoteObservation] should be when it is ABSENT from
     * this pass's `remoteObs` map.
     *
     * On a FULL enumeration (`incremental == false`) absence is
     * authoritative: the remote genuinely has no such item, so we return
     * `exists = false` — the reconciler may then legitimately
     * `PropagateRemoteDelete` for a tracked path that vanished.
     *
     * On an INCREMENTAL pass (resumed from a persisted cursor) the delta
     * only carries items that *changed* (or were explicitly deleted).
     * A tracked path missing from the delta is UNCHANGED-PRESENT, not
     * gone — so we synthesize its observation from the tracking record
     * (`exists = true`, etag/size from the snapshot) and the reconciler
     * yields NoOp. Explicit deletions still arrive as a `deleted`-flagged
     * delta item, which [enumerateRemote] maps to `exists = false` in
     * `remoteObs`, so genuine removals still propagate. An untracked path
     * (`track == null`) can't be in the delta as a no-change item; treat
     * its absence as `exists = false`, same as the full case.
     *
     * EXCEPTION — `PendingDeleteLocal`: the remote already vanished and the
     * engine crashed before finishing the local delete (and removing the
     * row). The remote's deletion tombstone was already consumed by an
     * earlier delta page, so this resumed page OMITS the path — and
     * synthesizing `exists = true` would mask `remoteGone`, leaving the
     * stale local file un-reaped (and resurrected on the next local edit).
     * Preserve remote-absence for these rows so the reconciler re-derives
     * `PropagateRemoteDelete` (retry the local delete) or both-gone cleanup.
     * This is asymmetric on purpose: a `PendingDeleteRemote` row is driven
     * by `localGone` (unaffected by this synthesis) and self-heals — forcing
     * its absence instead could conclude both-gone and remove the row
     * WITHOUT deleting a remote that may not have been deleted yet.
     */
    private fun absentRemoteObservation(
        incremental: Boolean,
        track: TrackingRecord?,
    ): RemoteObservation =
        if (incremental && track != null && track.state != TrackState.PendingDeleteLocal) {
            RemoteObservation(
                exists = true,
                remoteFileId = track.remoteFileId,
                etag = track.remoteEtag,
                size = track.remoteSize,
                hash = track.remoteEtag,
                serverMtime = null,
                version = track.remoteVersion,
            )
        } else {
            RemoteObservation(
                exists = false,
                remoteFileId = null,
                etag = null,
                size = null,
                hash = null,
                serverMtime = null,
            )
        }

    private fun scanLocal(): LocalScan {
        if (!Files.isDirectory(syncRoot)) return LocalScan(emptyMap(), emptySet())
        val out = mutableMapOf<String, LocalObservation>()
        val unobserved = mutableSetOf<String>()
        // A junction leads out of the sync root: its content is not observed (the walk does not enter it), and
        // neither is an entry that cannot be read. Both are reported as unobserved, never as absent.
        LinkedEntries.forEachEntry(
            syncRoot,
            onUnobserved = { p ->
                val rel = relativeOf(p)
                // A sync-root entry is the local mirror of a cloud name: hashed at WARN, clear at DEBUG.
                log.warn("Not observing {}: it leads out of the sync root or cannot be read; its tracked files are left as they are", LogPath.of(rel))
                log.debug("Not observing {}: it leads out of the sync root or cannot be read; its tracked files are left as they are", rel)
                unobserved += rel
            },
        ) { p, attrs ->
            if (attrs.isDirectory || Files.isDirectory(p)) return@forEachEntry
            val rel = relativeOf(p)
            // Keep-local: don't even hash excluded junk. The syncOnce universe loop also
            // skips these paths, so this is a perf guard; the correctness guard is there.
            if (isExcluded(rel)) return@forEachEntry
            out[rel] = makeLocalObs(p, trackingSet.lookup(rel))
        }
        return LocalScan(out, unobserved)
    }

    private fun relativeOf(p: Path): String = engineKey(syncRoot.relativize(p))

    /** True when [path] matches any configured exclude glob (shared default-ignore-list semantics). */
    private fun isExcluded(path: String): Boolean =
        path.startsWith("/.unidrive-trash/") || excludePatterns.any { Reconciler.matchesGlob(path, it) }

    private fun makeLocalObs(p: Path, track: TrackingRecord? = null): LocalObservation {
        val attrs = Files.readAttributes(p, java.nio.file.attribute.BasicFileAttributes::class.java)
        val size = attrs.size()
        val mtime = attrs.lastModifiedTime().toInstant()
        // #745 finding 9: the scan (the one caller that passes the row) reuses its hash while size and mtime hold; the
        // apply steps that delete or overwrite local bytes pass none and hash in full.
        val hash = track?.localHash?.takeIf { track.localSize == size && track.localMtime == mtime } ?: localHasher(p)
        return LocalObservation(
            exists = true,
            hash = hash,
            size = size,
            mtime = mtime,
            inode = attrs.fileKey()?.toString(),
        )
    }

    private fun observeLocal(path: String): LocalObservation {
        val p = syncRoot.resolve(stripLeadingSlash(path))
        return if (Files.exists(p) && !Files.isDirectory(p)) {
            makeLocalObs(p)
        } else {
            LocalObservation(exists = false, hash = null, size = null, mtime = null, inode = null)
        }
    }

    private suspend fun enumerateRemote(): RemoteEnumResult {
        if (!provider.capabilities().contains(Capability.Delta)) {
            log.warn(
                "Provider {} does not support Delta; tracking-set engine will see " +
                    "an empty remote view. EXPERIMENTAL — Delta integration has not " +
                    "been verified end-to-end against real providers.",
                provider.id,
            )
            // No remote view at all is treated as incomplete so the caller
            // doesn't interpret zero items seen as a universal-delete signal.
            return RemoteEnumResult(emptyMap(), complete = false, incremental = false)
        }
        // Resume from the cursor the last completed pass ended on (opaque to
        // the engine; the provider interprets it). Null on the first pass or
        // after a pass that never completed. A non-null cursor is an INCREMENTAL
        // delta only for a provider whose delta carries just changed + deleted
        // items (see absentRemoteObservation); a FULL-LISTING provider
        // ([CloudProvider.deltaIsFullListing]) re-lists everything, so absence is a deletion.
        val resumeCursor: String? = trackingSet.loadDeltaCursor()
        val incremental = resumeCursor != null && !provider.deltaIsFullListing
        return try {
            walkDelta(resumeCursor, incremental)
        } catch (e: DeltaCursorExpiredException) {
            // The resumed cursor aged out / the drive re-keyed (Graph 410). We
            // lost delta continuity — arbitrary changes INCLUDING deletions
            // happened in the gap and will never arrive incrementally. Recover
            // by clearing the cursor and re-enumerating the FULL inventory from
            // a null cursor (incremental = false), so genuine deletes during the
            // stale window are reaped and unchanged paths are not. A full pass
            // that itself fails falls back to complete = false (deletes
            // suppressed) — never throw out of enumerateRemote.
            log.warn(
                "Delta cursor expired ({}); clearing it and re-enumerating the full inventory.",
                e.message,
            )
            if (!dryRun) trackingSet.saveDeltaCursor(null)
            try {
                walkDelta(cursor = null, incremental = false)
            } catch (e2: ProviderException) {
                log.warn("Full re-enumeration after cursor expiry failed; marking pass incomplete: ${e2.message}")
                RemoteEnumResult(emptyMap(), complete = false, incremental = false)
            }
        }
    }

    /**
     * Walk the provider delta from [cursor], accumulating remote observations.
     * Reports the cursor the walk ends on in [RemoteEnumResult.endCursor]; it is
     * persisted by [syncOnce], and only after the plan was applied (never on a
     * dry run). A mid-loop [ProviderException] marks the pass
     * incomplete (deletes suppressed upstream) and leaves the prior persisted
     * cursor untouched. A [DeltaCursorExpiredException] is NOT swallowed here —
     * it propagates to [enumerateRemote] which drives the full-resync recovery.
     */
    private suspend fun walkDelta(
        cursor: String?,
        incremental: Boolean,
    ): RemoteEnumResult {
        val out = mutableMapOf<String, RemoteObservation>()
        val livePathById = mutableMapOf<String, String>()
        val trackedPaths = lazy { trackingSet.paths() }
        val absence = DeltaAbsence(trackingSet, provider.id)
        var nextCursor: String? = cursor
        var complete = true
        try {
            do {
                val page = provider.delta(nextCursor)
                if (!page.complete) {
                    complete = false
                }
                for (item in page.items) {
                    // For a tombstone, the tracked paths holding its id.
                    val idPaths =
                        if (item.deleted && item.id.isNotEmpty()) {
                            trackingSet.pathsByRemoteId(provider.id, item.id)
                        } else {
                            emptyList()
                        }
                    if (incremental && absence.coversSubtree(item, idPaths)) {
                        absence.markSubtreeAbsent(item.path, out, trackedPaths)
                    }
                    if (item.isFolder) continue
                    if (item.deleted) {
                        absence.markTombstoned(item, idPaths, out)
                        continue
                    }
                    // archive#401 detector: two live remote items sharing one path cannot both
                    // be represented in the path-keyed tracking set. Marking the pass
                    // incomplete suppresses delete actions for it (no wrong-twin reap
                    // on a name the provider resolves arbitrarily). No migration: the
                    // tracking store is frozen; the standing detector is the guard.
                    val prior = out[item.path]?.takeIf { it.exists }
                    if (prior != null && prior.remoteFileId != item.id) {
                        log.warn(
                            "#401: two live remote items share the path {} (ids {} and {}); " +
                                "marking this pass incomplete so deletes stay suppressed. " +
                                "Resolve the duplicate in the cloud.",
                            LogPath.of(item.path),
                            prior.remoteFileId,
                            item.id,
                        )
                        log.debug(
                            "#401: two live remote items share the path {} (ids {} and {}); " +
                                "marking this pass incomplete so deletes stay suppressed. " +
                                "Resolve the duplicate in the cloud.",
                            item.path,
                            prior.remoteFileId,
                            item.id,
                        )
                        complete = false
                        continue
                    }
                    out[item.path] = item.observed(exists = true)
                    if (incremental && item.id.isNotEmpty()) absence.markMovedAbsent(item, out, livePathById)
                }
                nextCursor = page.cursor
            } while (page.hasMore)
        } catch (e: DeltaCursorExpiredException) {
            throw e // recovery is enumerateRemote's responsibility, not a generic incomplete
        } catch (e: ProviderException) {
            log.warn("Remote enumeration failed mid-loop; marking pass incomplete: ${e.message}")
            complete = false
        }
        // An incomplete pass never advances the cursor (syncOnce saves it only for a complete one), so the
        // next pass re-enumerates safely (preserves the delete-suppression backup path's safety contract).
        return RemoteEnumResult(out, complete, incremental, nextCursor)
    }

    /** [track] with the version of [remote] when the scan saw a new one for the same bytes ([TrackingRecord.withScanVersion]), stored. */
    private fun withScanVersion(
        track: TrackingRecord?,
        remote: RemoteObservation,
    ): TrackingRecord? {
        val refreshed = track?.withScanVersion(remote) ?: return null
        if (refreshed !== track && !dryRun) trackingSet.upsert(refreshed)
        return refreshed
    }

    /** A missing snapshot is not evidence that an extant file is unchanged. */
    private fun matchesTrackedLocalSnapshot(record: TrackingRecord?, current: LocalObservation): Boolean {
        if (record == null) return !current.exists
        if (!current.exists) return record.localHash == null && record.localSize == null
        return record.localHash != null && record.localSize != null &&
            record.localHash == current.hash && record.localSize == current.size
    }

    /** Keep a durable conflict backup while leaving the user's current file in place. */
    private fun preserveConflict(path: String, local: Path, reason: String) {
        if (!Files.isRegularFile(local)) return
        val journal = conflictLog
        if (journal == null) {
            log.debug("No conflict journal supplied; the conflict at {} is not backed up or journalled", path)
        } else if (!journal.isAlreadyBackedUp(path, "local-changed", reason, local)) {
            journal.record(path, "local-changed", "remote-action-pending", reason, local)
        }
    }

    private suspend fun observeRemote(path: String): RemoteObservation =
        try {
            provider.getMetadata(path).observed()
        } catch (e: Exception) {
            // Only a proven absence is "the remote is not there": a throttle, a dropped connection or an expired token
            // must not be recorded as absence (the adopt below would then treat a live remote file as gone).
            if (!org.krost.unidrive.engine.RemoteErrors.isNotFound(e)) throw e
            RemoteObservation(
                exists = false,
                remoteFileId = null,
                etag = null,
                size = null,
                hash = null,
                serverMtime = null,
            )
        }

    private fun stripLeadingSlash(p: String): String = if (p.startsWith("/")) p.substring(1) else p
}

/** Outcome of a single applied action. */
enum class ApplyOutcome { SUCCESS, FAILED, SKIPPED }

data class AppliedAction(
    val action: ReconcileAction,
    val outcome: ApplyOutcome,
    val note: String?,
)

/** Per-pass summary suitable for `ts sync` / `ts status` rendering. */
/**
 * What the local walk saw: the files it observed, and the paths whose content it did not see (a junction or link that
 * leads out of the sync root, an entry that cannot be read). [isUnobserved] is true for such a path and everything below it.
 */
internal class LocalScan(
    val observations: Map<String, LocalObservation>,
    private val unobserved: Set<String>,
) {
    fun isUnobserved(path: String): Boolean {
        if (unobserved.isEmpty()) return false
        var prefix = path
        while (prefix.isNotEmpty()) {
            if (prefix in unobserved) return true
            prefix = prefix.substringBeforeLast('/', "")
        }
        return false
    }
}

data class PassReport(
    /** The full action list before [BatchGuard] / incomplete-enumeration suppression. */
    val plan: List<ReconcileAction>,
    /** What the engine actually attempted (deletes removed if guard tripped OR enumeration was incomplete). */
    val effectivePlan: List<ReconcileAction>,
    /** Per-action outcomes (empty in dry-run). */
    val applied: List<AppliedAction>,
    /** Paths adopted on this pass (both-sides-existed-with-matching-content). */
    val adopted: List<String>,
    /** Collisions surfaced for `ts claim` follow-up. */
    val collisions: List<ReconcileAction.ReportCollision>,
    /** The BatchGuard verdict; useful for rendering operator-facing warnings. */
    val guardVerdict: BatchGuard.Verdict,
    /**
     * False if remote enumeration didn't see the full inventory
     * (`ProviderException` mid-loop, a `DeltaPage.complete=false`, or no Delta
     * capability at all). When false, the engine suppresses delete actions to
     * avoid propagating spurious deletes from a transient failure.
     */
    val remoteEnumerationComplete: Boolean = true,
    /** Tracked paths removed because both local and remote vanished (spec "both gone" cleanup). */
    val cleanedUp: List<String> = emptyList(),
    /**
     * Remote directories deleted because this pass's file deletions emptied them.
     * Apply-only (empty in dry-run); each was verified empty via `listChildren`
     * before deletion. Deepest-first.
     */
    val reapedDirs: List<String> = emptyList(),
) {
    fun deleteCount(): Int =
        plan.count {
            it is ReconcileAction.PropagateLocalDelete || it is ReconcileAction.PropagateRemoteDelete
        }
}

/** Internal result type for [TrackingEngine.enumerateRemote]. */
private data class RemoteEnumResult(
    val observations: Map<String, RemoteObservation>,
    val complete: Boolean,
    /**
     * True iff this pass resumed from a persisted (non-null) delta cursor —
     * i.e. the provider returned an INCREMENTAL delta (only changed +
     * explicitly-deleted items). False on the first pass / post-reset, when
     * the delta is a FULL enumeration. SEPARATE from [complete]: a pass can
     * be incremental yet incomplete, or full yet complete.
     */
    val incremental: Boolean,
    /** The cursor the walk ended on; saved by [TrackingEngine.syncOnce] once the plan was applied. */
    val endCursor: String? = null,
)

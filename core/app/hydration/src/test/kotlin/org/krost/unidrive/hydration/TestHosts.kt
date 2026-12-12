package org.krost.unidrive.hydration

import org.krost.unidrive.CloudProvider
import org.krost.unidrive.engine.BackupsNamespace
import org.krost.unidrive.engine.RemoteGather.RemoteMerge
import org.krost.unidrive.engine.TrashNamespace
import org.krost.unidrive.engine.ViewNamespaces
import org.krost.unidrive.sync.ProgressReporter
import org.krost.unidrive.sync.StateDatabase
import org.krost.unidrive.sync.SyncEngine
import org.krost.unidrive.sync.audit.AuditLog
import org.krost.unidrive.sync.ignore.IgnoreSettings
import org.krost.unidrive.sync.model.ConflictPolicy
import java.nio.file.Path

// #265 E3: the one construction site for this suite. It builds a SyncEngine and does not read a host-selection
// property yet (E4 runs the suite on EngineCoreHost as well; E6 flips the default). The parameters are the ones the
// suite passes. An omitted argument keeps SyncEngine's default. cacheKey defaults to "" because no test passes
// providerId, and SyncEngine's own default for cacheKey is that providerId.
@Suppress("LongParameterList")
internal fun testHost(
    provider: CloudProvider,
    db: StateDatabase,
    syncRoot: Path,
    cacheRoot: Path? = null,
    cacheKey: String = "",
    reporter: ProgressReporter = ProgressReporter.Silent,
    conflictPolicy: ConflictPolicy = ConflictPolicy.KEEP_BOTH,
    standingScope: List<String> = emptyList(),
    syncPaths: List<String> = emptyList(),
    excludePatterns: List<String> = emptyList(),
    viewInvalidationSink: (
        changedPaths: Set<String>,
        full: Boolean,
        moved: List<RemoteMerge.Move>,
    ) -> Unit = { _, _, _ -> },
    auditLog: AuditLog? = null,
    trashNamespace: TrashNamespace = TrashNamespace(),
    verifyIntegrity: Boolean = false,
    backupsNamespace: BackupsNamespace = BackupsNamespace(),
    mountIgnore: IgnoreSettings? = null,
    viewNamespaces: ViewNamespaces = ViewNamespaces.NONE,
): SyncEngine =
    SyncEngine(
        provider = provider,
        db = db,
        syncRoot = syncRoot,
        cacheRoot = cacheRoot,
        cacheKey = cacheKey,
        reporter = reporter,
        conflictPolicy = conflictPolicy,
        standingScope = standingScope,
        syncPaths = syncPaths,
        excludePatterns = excludePatterns,
        viewInvalidationSink = viewInvalidationSink,
        auditLog = auditLog,
        trashNamespace = trashNamespace,
        verifyIntegrity = verifyIntegrity,
        backupsNamespace = backupsNamespace,
        mountIgnore = mountIgnore,
        viewNamespaces = viewNamespaces,
    )

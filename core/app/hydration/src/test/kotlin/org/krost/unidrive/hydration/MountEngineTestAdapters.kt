package org.krost.unidrive.hydration

import org.krost.unidrive.engine.MountHost
import java.nio.file.Files
import java.nio.file.Path

// archive#560 U3: the mount operations moved from SyncEngine to MountEngine. These test-only adapters forward to
// the host's one mount front-end (MountEngine.over), the same instance its HydrationImpl uses. The receiver is
// MountHost (#265 E3), so the same calls compile on the SyncEngine this suite builds today and on EngineCoreHost
// when the suite switches. The production daemon still builds a SyncEngine until that switch, and this module's
// tests keep a test-scope dependency on :app:sync; :app:sync's tests do not depend on this module.

internal val MountHost.mount: MountEngine get() = MountEngine.over(this)

internal suspend fun MountHost.ensureHydrated(path: String): Path = mount.ensureHydrated(path)

internal suspend fun MountHost.uploadFromCache(
    path: String,
    cachePath: Path,
    ifMatchETag: String? = null,
    onProgress: ((Long, Long) -> Unit)? = null,
) = mount.uploadFromCache(path, cachePath, ifMatchETag, onProgress)

internal suspend fun MountHost.createRemoteFolder(path: String) = mount.createRemoteFolder(path)

internal suspend fun MountHost.deleteRemote(path: String) = mount.deleteRemote(path)

internal suspend fun MountHost.renameRemote(
    oldPath: String,
    newPath: String,
) = mount.renameRemote(oldPath, newPath)

internal suspend fun MountHost.remoteItemOrNull(path: String) = mount.remoteItemOrNull(path)

// #265 E3: the host's cache file of [path], through the mount's wiring (MountEngine.resolveCachePath), so a mount-only
// test needs no SyncEngine for it. On a SyncEngine receiver its own member resolveCachePath wins.
internal fun MountHost.resolveCachePath(path: String): Path = mount.resolveCachePath(path)

// The one audit file an AuditLog of a test wrote into [dir] (`AuditLog.pathForToday` is internal to :app:sync).
internal fun auditFileIn(dir: Path): Path =
    Files.list(dir).use { files -> files.filter { it.fileName.toString().let { n -> n.startsWith("audit-") && n.endsWith(".jsonl") } }.toList() }.single()

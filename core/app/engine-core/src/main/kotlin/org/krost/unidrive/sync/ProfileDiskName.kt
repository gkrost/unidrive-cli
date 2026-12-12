package org.krost.unidrive.sync

import org.krost.unidrive.FrozenNames
import org.krost.unidrive.io.Os
import org.krost.unidrive.io.OwnerOnly
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

/**
 * The canonical-name rule of a profile on disk, in the engine core since #265 E1: the hydration cache
 * ([HydrationCacheLayout]) and the IPC socket ([IpcSocketPaths], whose companion [IpcServer] exposes) must never
 * disagree about what identifies a profile on disk, and the shared core's host derives its cache folder from it
 * without :app:sync on the classpath.
 */
object ProfileDiskName {
    private const val MAX_SOCKET_PATH_LENGTH = 90

    /**
     * archive#135: the one canonical on-disk name for a profile — verbatim when it is short
     * enough for every consumer, the 8-hex SHA-1 truncation when the socket path would
     * exceed [MAX_SOCKET_PATH_LENGTH]. The hydration cache root derives its directory from
     * the same function, so the socket and the cache never disagree about what
     * identifies a profile on disk. The `.meta` sidecar keeps already-deployed hashed
     * sockets resolvable.
     */
    fun canonicalDiskName(profileName: String): String = canonicalDiskName(profileName, diskNameDirectory())

    fun canonicalDiskName(
        profileName: String,
        socketDirectory: Path,
    ): String {
        if (socketDirectory.resolve(FrozenNames.IPC_SOCKET_PREFIX + profileName + FrozenNames.IPC_SOCKET_SUFFIX).toString().length <= MAX_SOCKET_PATH_LENGTH) return profileName
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(profileName.toByteArray(Charsets.UTF_8)), 0, 4)
    }

    /**
     * The default folder, whatever [IpcSocketDir.OVERRIDE_ENV] says: the folder the canonical on-disk name of a profile
     * is measured against ([canonicalDiskName]), so the hydration cache folder of a profile does not move with the socket.
     */
    fun diskNameDirectory(): Path =
        legacySocketDirectory(
            Path.of(System.getProperty("java.io.tmpdir")),
            Os.isWindows(),
        )

    /** The socket folder of a plain (no override) start: the Windows temp folder's fixed name, else the per-user POSIX one. */
    fun legacySocketDirectory(
        tmpDir: Path,
        windows: Boolean,
    ): Path {
        if (windows) return tmpDir.resolve(IpcSocketDir.WINDOWS_DIR_NAME)
        return IpcSocketDir.posixSocketDirectory(tmpDir, OwnerOnly.posixUid())
    }
}

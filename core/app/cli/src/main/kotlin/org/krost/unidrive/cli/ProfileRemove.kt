package org.krost.unidrive.cli

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.krost.unidrive.FrozenNames
import org.krost.unidrive.sync.IpcAuth
import org.krost.unidrive.sync.IpcEndpoint
import org.krost.unidrive.sync.IpcServer
import org.krost.unidrive.sync.ProcessLock
import org.krost.unidrive.sync.SyncConfig
import org.krost.unidrive.sync.SyncEngine
import org.krost.unidrive.sync.Vault
import org.krost.unidrive.io.VAULT_PASSPHRASE_ENV
import org.krost.unidrive.sync.isValidProfileName
import org.krost.unidrive.sync.removeProfileSection
import org.krost.unidrive.sync.setDefaultProfile
import java.io.IOException
import java.net.UnixDomainSocketAddress
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/** Test seams of `profile remove`; production uses the defaults and never reassigns them. */
internal object ProfileRemoveHooks {
    /** The IPC socket of a profile. */
    var socketPath: (String) -> Path = { IpcServer.defaultSocketPath(it) }

    /** Whether a FUSE mount is live for the daemon on this socket. */
    var liveMount: (Path) -> Boolean = { StaleMountDetector.hasLiveMountForSocket(it.toString()) }

    /** Asks the daemon on the endpoint to shut down over IPC; true once it accepted the request. Throws a missing presence proof. */
    var requestShutdown: (IpcEndpoint) -> Boolean = { endpoint ->
        when (val reply = requestDaemonShutdownReply(endpoint)) {
            is ShutdownReply.NoProof -> throw reply.error
            else -> reply == ShutdownReply.Accepted
        }
    }

    /** How long `--stop` waits for the daemon to let go of the profile. */
    var stopWaitMs: Long = 15_000

    /** Where the hydration caches live; the pending-upload gate looks for the files of a mount profile's rows there. */
    var cacheRoot: () -> Path = { SyncEngine.defaultHydrationCacheRoot() }

    /** Test seam: runs after the pending check has read the rows and before the profile lock is taken (the window a daemon can start in). */
    var afterPendingCheck: () -> Unit = {}

    /**
     * Where the vault passphrase comes from (#749 finding 7); the argument says whether a console prompt is allowed.
     * The `--json` form passes false: the chain then tries the environment, the systemd credential and a configured
     * unlock helper, and never prompts.
     */
    var vaultSources: (interactive: Boolean) -> PassphraseSources = { interactive ->
        if (interactive) PassphraseSources() else PassphraseSources(consolePresent = { false })
    }
}

/** What a caller adds to a removal: `--force-mount`, and the presence proof asked for once the removal is confirmed. */
internal class RemoveGuard(
    val forceMount: Boolean = false,
    val authorize: () -> Unit = {},
)

/**
 * The safe `profile remove`, shared by the console and the `--json` form.
 *
 * It refuses while a process holds the profile (the process lock, or a socket that answers) and
 * never starts a daemon; `--stop` asks the running daemon to shut down over IPC, waits a bounded
 * time and proceeds only once the profile is free. A stopped profile whose state.db still holds uploads
 * on their way (pending, failed ones apart) is refused unless the caller passes the override. It removes the config section, the profile
 * folder (state, credentials), the IPC token files and the socket. It never deletes the local
 * sync root or mount root, even when that folder lies inside the profile folder: it is reported
 * as kept. Nothing it returns or throws carries a secret, only names and counts.
 */
internal object ProfileRemover {
    /** Who holds a profile: nobody, a daemon (the socket answers or the lock says so), or another unidrive process. Shared by `logout`. */
    internal enum class Holder { NONE, DAEMON, OTHER }

    /** What [remove] did. */
    class Result(
        val json: JsonObject,
        val profileDir: Path,
        val deletedProfileDir: Boolean,
        /** True when the profile's vault entry was dropped. */
        val vaultEntryRemoved: Boolean = false,
        /** Why the vault entry could not be dropped and how to drop it later; null when there was nothing to keep. */
        val vaultWarning: String? = null,
        /** The hydration and ignore-rules caches kept (in that order) because the hydration cache holds edits that never reached the cloud; empty otherwise. */
        val keptCaches: List<Path?> = emptyList(),
        /** True when a cache folder (hydration or ignore rules) was deleted. */
        val cachesRemoved: Boolean = false,
        /** The profile `[general] default_profile` names after the removal, when the removed one was the default. */
        val newDefault: String? = null,
    )

    /** The config of [configDir] as text and parsed, or a [LifecycleError] naming why it cannot be read. */
    private fun readConfig(configDir: Path): Pair<String, org.krost.unidrive.sync.RawSyncConfig> {
        val configPath = configDir.resolve("config.toml")
        if (!Files.exists(configPath)) throw LifecycleError("config_not_found", "no config.toml in $configDir")
        val content = Files.readString(configPath)
        val raw =
            try {
                SyncConfig.parseRaw(content, configPath.toString())
            } catch (_: Exception) {
                // The parser's message can quote the offending config line, which may hold a credential.
                throw LifecycleError("config_invalid", "config.toml could not be parsed")
            }
        return content to raw
    }

    /** The profile entry to remove, or a [LifecycleError] naming why there is none. */
    private fun lookup(
        raw: org.krost.unidrive.sync.RawSyncConfig,
        name: String,
    ): org.krost.unidrive.sync.RawProvider {
        if (!isValidProfileName(name)) throw LifecycleError("invalid_profile_name", "'$name' is not a valid profile name")
        return raw.providers[name] ?: throw LifecycleError("profile_not_found", "profile '$name' is not configured")
    }

    /** Refuses while another process holds the profile; a daemon is only tolerated when [stop] will deal with it. */
    private fun refuseIfHeld(
        holder: Holder,
        name: String,
        stop: Boolean,
    ) {
        if (holder == Holder.OTHER) {
            throw LifecycleError("profile_in_use", "profile '$name' is in use by another unidrive process; stop it first")
        }
        if (holder == Holder.DAEMON && !stop) {
            throw LifecycleError("daemon_running", "a daemon is running for profile '$name'; stop it first, or run again with --stop")
        }
    }

    /**
     * Refuses a profile whose state.db still holds uploads that are on their way. The state.db is opened read-only and
     * the rows are those the daemon reports as `uploads.pending` (the same rule, [PendingGate]): rows the keep-local
     * rules hold back are not on their way, and a row whose file is gone is dropped under the profile lock (#86). `failed` is the subset
     * with a failed attempt on record. Failed uploads alone do not block: the user decides about those. The refusal
     * carries the first few paths as `paths`. A missing state.db has nothing pending; one that exists but cannot be read
     * is refused, since nothing can be said about it.
     * Shared with `logout`, which refuses for the same reason (without credentials the pending uploads cannot finish).
     *
     * The rows judged gone are dropped only with [lockHeld]: a daemon could start after the rows were read and write the file of
     * one of them, and the row would then be a new pending upload. Called without the profile lock (the early look of
     * `profile remove`), nothing is deleted; the removal looks again once it holds the lock (review of #89, P1).
     */
    internal fun refuseIfUploadsPending(
        profileDir: Path,
        name: String,
        lockHeld: Boolean = true,
    ) {
        val stateDb = profileDir.resolve("state.db")
        if (!Files.exists(stateDb)) return
        val split =
            PendingGate.split(stateDb, profileDir.parent, name)
                ?: throw LifecycleError("state_unreadable", "the state of profile '$name' could not be read; nothing was removed")
        ProfileRemoveHooks.afterPendingCheck()
        if (lockHeld) PendingGate.dropGone(stateDb, split.gone, name)
        val pending = split.waiting.size
        val failed = split.waiting.count { it.lastErrorAt != null }
        if (pending - failed > 0) {
            throw LifecycleError(
                "uploads_pending",
                "profile '$name' still has uploads that never reached the cloud ($pending pending, $failed of them failed); " +
                    "let them finish, or run again with --force-pending",
                details =
                    buildJsonObject {
                        put("pending", pending)
                        put("failed", failed)
                        put("paths", JsonArray(split.detailPaths().map { JsonPrimitive(it) }))
                    },
            )
        }
    }

    // Stopping the daemon would orphan a live FUSE mount it serves.
    private fun refuseIfMountLive(
        socket: Path,
        name: String,
        forceMount: Boolean,
    ) {
        if (forceMount || !ProfileRemoveHooks.liveMount(socket)) return
        throw LifecycleError(
            "mount_live",
            "a FUSE mount served by the daemon of profile '$name' is still live; stopping it would orphan the mount " +
                "(reads then fail with EIO/ENOENT). Unmount it first, or run again with --force-mount",
        )
    }

    /** Asks the daemon to stop over IPC and waits a bounded time for the profile to be free; never kills it. */
    private fun stopDaemon(
        profileDir: Path,
        socket: Path,
        name: String,
    ) {
        val accepted = ProfileRemoveHooks.requestShutdown(IpcEndpoint(socket, profileDir, name))
        if (!accepted) {
            throw LifecycleError("daemon_stop_failed", "the daemon of profile '$name' did not accept the stop request; nothing was removed")
        }
        val deadline = System.currentTimeMillis() + ProfileRemoveHooks.stopWaitMs
        while (holderOf(profileDir, socket) != Holder.NONE) {
            if (System.currentTimeMillis() >= deadline) {
                throw LifecycleError(
                    "daemon_stop_failed",
                    "the daemon of profile '$name' did not stop within ${ProfileRemoveHooks.stopWaitMs / 1000} s; nothing was removed",
                )
            }
            Thread.sleep(100)
        }
    }

    /** Who holds [profileDir]: nobody, a daemon (shared with `logout`, which hands a sign-out to it), or another unidrive process. */
    internal fun holderOf(
        profileDir: Path,
        socket: Path,
    ): Holder {
        val lock = ProcessLock(profileDir.resolve(".lock"))
        // Read-only: no file is created and no PID is stamped; null means somebody holds the lock.
        val hold = lock.tryHoldReadOnly()
        if (hold == null) {
            return if (lock.readLiveHolderInfo()?.mode == ProcessLock.Mode.DAEMON) Holder.DAEMON else Holder.OTHER
        }
        hold.close()
        return if (socketAnswers(socket)) Holder.DAEMON else Holder.NONE
    }

    /** True when something accepts a connection on [socket]. Sends nothing, so no daemon is disturbed. */
    private fun socketAnswers(socket: Path): Boolean {
        if (!Files.exists(socket)) return false
        return try {
            SocketChannel.open(UnixDomainSocketAddress.of(socket)).close()
            true
        } catch (_: IOException) {
            false
        }
    }

    /**
     * Removes the profile [name] from the config in [configDir]. [confirm] is asked once all checks
     * have passed and before anything is stopped or deleted; false cancels and returns null.
     * Throws [LifecycleError] for every refusal.
     */
    @Suppress("LongParameterList")
    fun remove(
        configDir: Path,
        name: String,
        keepData: Boolean,
        stop: Boolean,
        forcePending: Boolean = false,
        interactive: Boolean = false,
        guard: RemoveGuard = RemoveGuard(),
        confirm: () -> Boolean = { true },
    ): Result? {
        val configPath = configDir.resolve("config.toml")
        val (_, raw) = readConfig(configDir)
        lookup(raw, name)
        val profileDir = configDir.resolve(name)
        val socket = ProfileRemoveHooks.socketPath(name)

        val holder = holderOf(profileDir, socket)
        refuseIfHeld(holder, name, stop)
        if (stop && holder == Holder.DAEMON) refuseIfMountLive(socket, name, guard.forceMount)
        if (holder == Holder.NONE && !forcePending) refuseIfUploadsPending(profileDir, name, lockHeld = false)
        if (!confirm()) return null
        guard.authorize()

        // The passphrase is resolved before any lock is taken: the console form may prompt for it.
        val vault = Vault(configDir.resolve("vault.enc"))
        val vaultPassphrase = vaultPassphraseFor(vault, configDir, raw, interactive)

        var daemonStopped = false
        if (holderOf(profileDir, socket) == Holder.DAEMON) {
            stopDaemon(profileDir, socket, name)
            daemonStopped = true
        }

        // From here on a racing start is refused by the lock this process holds.
        val guard = ProcessLock(profileDir.resolve(".lock"))
        val dirExists = Files.isDirectory(profileDir)
        val guarded = dirExists && guard.tryLock(ProcessLock.Mode.SYNC)
        if (dirExists && !guarded) {
            throw LifecycleError("profile_in_use", "profile '$name' was taken by another unidrive process; nothing was removed")
        }

        val warnings = mutableListOf<String>()
        var credentialsRemoved = false
        var credentialsKept = false
        var tokensRemoved = false
        var socketRemoved = false
        var removedMode: String? = null
        var syncRoot = ""
        var wasDefault = false
        var newDefault: String? = null
        var cachesRemoved = false
        var keptCaches: List<Path?> = emptyList()
        var vaultDrop = VaultDrop(removed = false, kept = false, warning = null)
        try {
            // The look that may delete rows runs here, under the lock: no daemon can start between the check and the deletion.
            if (guarded && holder == Holder.NONE && !forcePending) refuseIfUploadsPending(profileDir, name)
            ConfigFileTransaction.withLock(configPath) {
                val (content, latestRaw) = readConfig(configDir)
                val latestProvider = lookup(latestRaw, name)
                syncRoot = localRootOf(name, latestRaw, latestProvider).toString()
                wasDefault = latestRaw.general.default_profile == name
                removedMode = latestProvider.mode
                // Decided first, from the state.db, before anything is deleted: the cache may hold the only copy of unsent edits.
                val cacheHoldsEdits = cacheHoldsUnsentEdits(profileDir, configDir, name)
                var newText = removeProfileSection(content.lines(), name).joinToString("\n")
                if (wasDefault) {
                    newDefault = (latestRaw.providers.keys - name).singleOrNull()
                    newText = setDefaultProfile(newText, newDefault)
                }
                try {
                    ConfigFileTransaction.writeAtomically(configPath, newText)
                } catch (e: IOException) {
                    throw LifecycleError("config_write_failed", "config.toml could not be written: ${e.javaClass.simpleName}; nothing was removed", e)
                }
                // Under the config lock, as `vault encrypt` writes the vault: the two cannot interleave.
                vaultDrop = dropVaultEntry(vault, vaultPassphrase, name)
                vaultDrop.warning?.let { warnings += it }

                // The IPC tokens and socket belong to a daemon that is gone: always removed, also with --keep-data.
                val cacheResult = removeCaches(name, syncRoot, cacheHoldsEdits, keepData, warnings)
                cachesRemoved = cacheResult.removed
                keptCaches = cacheResult.kept
                tokensRemoved = removeIpcTokens(profileDir, warnings)
                socketRemoved = removeSocket(socket, warnings)

                val present = StoragePermissions.SIGN_OUT_FILES.filter { Files.exists(profileDir.resolve(it), LinkOption.NOFOLLOW_LINKS) }
                if (keepData) {
                    credentialsKept = present.isNotEmpty()
                } else {
                    for (file in present) if (ProfilePurge.deleteQuietly(profileDir.resolve(file), warnings)) credentialsRemoved = true
                    credentialsKept = present.any { Files.exists(profileDir.resolve(it), LinkOption.NOFOLLOW_LINKS) }
                    if (dirExists) ProfilePurge.purge(profileDir, ProfilePurge.ProtectedRoot.of(syncRoot), warnings, isTop = true)
                }
            }
        } finally {
            if (guarded) guard.unlock()
        }
        if (!keepData) deleteEmptiedProfileDir(profileDir, warnings)
        val profileDirGone = dirExists && !Files.exists(profileDir)
        val stateRemoved = dirExists && !keepData && warnings.none { it.startsWith("state: ") }
        val json =
            RemovalFacts(
                name, removedMode, daemonStopped, wasDefault, if (wasDefault) newDefault else raw.general.default_profile,
                RemovedFlags(stateRemoved, credentialsRemoved, tokensRemoved, socketRemoved, cachesRemoved),
                KeptFlags(syncRoot, Files.isDirectory(profileDir), credentialsKept, keptCaches),
                vaultDrop, warnings,
            ).toJson()
        return Result(json, profileDir, profileDirGone, vaultDrop.removed, vaultDrop.warning, keptCaches, cachesRemoved, newDefault.takeIf { wasDefault })
    }
}

private class RemovedFlags(
    val stateFolder: Boolean,
    val credentials: Boolean,
    val ipcTokens: Boolean,
    val socket: Boolean,
    val caches: Boolean,
)

private class KeptFlags(
    val syncRoot: String,
    val stateFolder: Boolean,
    val credentials: Boolean,
    val caches: List<Path?>,
)

/** What a removal did, as the one JSON object both forms report. */
private class RemovalFacts(
    val name: String,
    val mode: String?,
    val daemonStopped: Boolean,
    val wasDefault: Boolean,
    val defaultProfile: String?,
    val removed: RemovedFlags,
    val kept: KeptFlags,
    val vaultDrop: VaultDrop,
    val warnings: List<String>,
) {
    fun toJson(): JsonObject =
        buildJsonObject {
            put("ok", true)
            put("profile", name)
            put("mode", mode)
            put("daemon_stopped", daemonStopped)
            put("was_default_profile", wasDefault)
            put("default_profile", defaultProfile)
            put(
                "removed",
                buildJsonObject {
                    put("config_section", true)
                    put("state_folder", removed.stateFolder)
                    put("credentials", removed.credentials)
                    put("ipc_tokens", removed.ipcTokens)
                    put("socket", removed.socket)
                    put("vault_entry", vaultDrop.removed)
                    put("caches", removed.caches)
                },
            )
            put(
                "kept",
                buildJsonObject {
                    // The local root is never touched: for a mirror profile the sync root, for a mount profile the mount root.
                    put("sync_root", kept.syncRoot)
                    put("state_folder", kept.stateFolder)
                    put("credentials", kept.credentials)
                    // True when the vault could not be opened or written: it may still hold the profile's entry.
                    put("vault_entry", vaultDrop.kept)
                    // Credentials held outside the profile folder (an OS secret store) are not touched.
                    put("secret_store", "not touched")
                    // Set when the hydration cache holds edits that never reached the cloud: it is kept at this path.
                    put("hydration_cache", kept.caches.getOrNull(0)?.toString())
                    put("ignore_rules_cache", kept.caches.getOrNull(1)?.toString())
                },
            )
            put("warnings", JsonArray(warnings.map { JsonPrimitive(it) }))
        }
}

/**
 * True when the profile's caches may hold the only copy of an edit that never reached the cloud: its state.db has rows
 * waiting for upload (failed ones included), judged by the rule `profile remove` and `logout` gate on ([PendingGate]).
 * A state.db that cannot be read is judged the conservative way; a profile without one has nothing pending.
 */
private fun cacheHoldsUnsentEdits(
    profileDir: Path,
    configDir: Path,
    name: String,
): Boolean {
    val stateDb = profileDir.resolve("state.db")
    if (!Files.exists(stateDb)) return false
    val split = PendingGate.split(stateDb, configDir, name) ?: return true
    return split.waiting.isNotEmpty()
}

private class CacheResult(
    val removed: Boolean,
    val kept: List<Path?>,
)

/**
 * Deletes the profile's hydration cache and ignore-rules cache, found by the resolver the daemon uses
 * ([ProfileRemoveHooks.cacheRoot] with [SyncEngine.hydrationCacheRoot] / [SyncEngine.ignoreRuleFilesRoot]). Links are
 * entries, never followed. With [holdsEdits] both stay (the rule-file cache holds copies of pending rule files too) and the
 * hydration path is reported. A failed delete is a `cache:` warning and never aborts the removal.
 */
private fun removeCaches(
    name: String,
    syncRoot: String,
    holdsEdits: Boolean,
    keepData: Boolean,
    warnings: MutableList<String>,
): CacheResult {
    val cacheRoot = ProfileRemoveHooks.cacheRoot()
    val hydration = SyncEngine.hydrationCacheRoot(cacheRoot, name)
    val rules = SyncEngine.ignoreRuleFilesRoot(cacheRoot, name)
    if (holdsEdits || keepData) {
        // Only folders that exist are reported. With --keep-data the kept state.db still points at the cache.
        val kept = listOf(hydration, rules).map { dir -> dir.takeIf { Files.exists(it, LinkOption.NOFOLLOW_LINKS) } }
        if (kept.all { it == null }) return CacheResult(false, emptyList())
        val why = if (holdsEdits) "the hydration cache holds edits that never reached the cloud" else "--keep-data keeps the state.db that points at them"
        warnings += "cache: kept ${kept.filterNotNull().joinToString(" and ")}, $why"
        return CacheResult(false, kept)
    }
    var removed = false
    for (dir in listOf(hydration, rules)) {
        if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) continue
        val local = mutableListOf<String>()
        if (ProfilePurge.purge(dir, ProfilePurge.ProtectedRoot.of(syncRoot), local)) removed = true
        warnings += local.map { "cache: ${it.removePrefix("state: ")} (in $dir)" }
    }
    return CacheResult(removed, emptyList())
}

/** What became of the profile's vault entry: dropped, or kept with the reason and the way to drop it later. */
private class VaultDrop(
    val removed: Boolean,
    val kept: Boolean,
    val warning: String?,
)

/**
 * Drops the vault entry of [name] (#749 finding 7). The vault holds fields cut out of the profile's config section, so
 * the entry goes whenever the section goes, also with `--keep-data`. A vault that cannot be opened (no passphrase
 * source, a wrong passphrase, a damaged file) or written is left as it is; the result names the reason and
 * `vault forget`, never a secret.
 */
private fun dropVaultEntry(
    vault: Vault,
    resolution: PassphraseResolution?,
    name: String,
): VaultDrop {
    if (resolution == null) return VaultDrop(removed = false, kept = false, warning = null)
    val reason =
        when (resolution) {
            is PassphraseResolution.Refused -> "the vault is locked: ${resolution.detail}"
            is PassphraseResolution.Secret ->
                try {
                    var stale: String? = null
                    val removed = forgetVaultEntry(vault, resolution.chars, name) { stale = "vault: $VAULT_STALE_MARKER_WARNING" }
                    return VaultDrop(removed = removed, kept = false, warning = stale)
                } catch (_: javax.crypto.AEADBadTagException) {
                    "wrong vault passphrase"
                } catch (e: java.security.GeneralSecurityException) {
                    "the vault could not be decrypted (${e.javaClass.simpleName})"
                } catch (e: IOException) {
                    "the vault could not be read or written (${e.javaClass.simpleName})"
                } catch (e: kotlin.coroutines.cancellation.CancellationException) {
                    throw e
                } catch (e: IllegalStateException) {
                    // A file too short to be a vault.
                    "the vault is damaged (${e.javaClass.simpleName})"
                } catch (e: IllegalArgumentException) {
                    // Decrypted bytes that are not the vault's JSON (a SerializationException is one).
                    "the vault is damaged (${e.javaClass.simpleName})"
                } finally {
                    resolution.chars.fill('\u0000')
                }
        }
    return VaultDrop(
        removed = false,
        kept = true,
        warning = "vault: the vault entry of profile '$name' could not be dropped ($reason); " +
            "drop it later with `unidrive vault forget $name`",
    )
}

/**
 * The local root of [name] as the engine resolves it (#749 finding 11): a `~` is expanded against the home folder, a profile
 * without `sync_root` inherits `[general] sync_root`, and the path is absolute and normalised. A profile of an unknown type,
 * which [SyncConfig.resolveProfile] refuses, gets the same resolution here: its root must be protected all the same.
 */
internal fun localRootOf(
    name: String,
    raw: org.krost.unidrive.sync.RawSyncConfig,
    provider: org.krost.unidrive.sync.RawProvider,
): Path =
    try {
        SyncConfig.resolveProfile(name, raw).syncRoot
    } catch (_: IllegalArgumentException) {
        val home = System.getenv("HOME") ?: System.getProperty("user.home")
        (provider.sync_root ?: raw.general.sync_root)
            ?.let { if (it.startsWith("~")) Path.of(home, it.substring(1)) else Path.of(it) }
            ?.toAbsolutePath()
            ?.normalize()
            ?: SyncConfig.defaultSyncRoot(provider.type ?: name)
    }

/** The vault passphrase for dropping the profile's entry, or null when there is no vault; prompts only when [interactive]. */
private fun vaultPassphraseFor(
    vault: Vault,
    configDir: Path,
    raw: org.krost.unidrive.sync.RawSyncConfig,
    interactive: Boolean,
): PassphraseResolution? =
    if (!vault.exists()) {
        null
    } else {
        resolvePassphrase(
            secretKind = "vault",
            envName = VAULT_PASSPHRASE_ENV,
            credentialName = FrozenNames.SYSTEMD_CREDENTIAL_VAULT_PASS,
            configDir = configDir,
            helperConfig = raw.general.unlock_helper,
            prompt = "Vault passphrase: ",
            sources = ProfileRemoveHooks.vaultSources(interactive),
        )
    }

/** Deletes the IPC token files of [profileDir]; true when at least one was there. */
private fun removeIpcTokens(
    profileDir: Path,
    warnings: MutableList<String>,
): Boolean {
    var removed = false
    for (scope in IpcAuth.Scope.entries) {
        if (ProfilePurge.deleteQuietly(IpcAuth.tokenFile(profileDir, scope), warnings)) removed = true
    }
    return removed
}

/** Deletes the IPC [socket] and its `.meta` companion; true when the socket was there. */
private fun removeSocket(
    socket: Path,
    warnings: MutableList<String>,
): Boolean {
    val removed = ProfilePurge.deleteQuietly(socket, warnings)
    ProfilePurge.deleteQuietly(socket.resolveSibling("${socket.fileName}.meta"), warnings)
    return removed
}

/** Deletes the lock files and then [profileDir] itself, once the purge emptied it and the lock is released. */
private fun deleteEmptiedProfileDir(
    profileDir: Path,
    warnings: MutableList<String>,
) {
    if (!Files.isDirectory(profileDir)) return
    ProfilePurge.deleteQuietly(profileDir.resolve(".lock"), warnings)
    ProfilePurge.deleteQuietly(profileDir.resolve(".lock.pid"), warnings)
    // Fails quietly while the folder still holds the local root or an entry that could not be deleted.
    runCatching { Files.deleteIfExists(profileDir) }
}

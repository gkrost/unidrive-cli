package org.krost.unidrive.cli

import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.krost.unidrive.io.ndjsonString
import org.krost.unidrive.ipc.OkReply
import org.krost.unidrive.sync.ConfigValueException
import org.krost.unidrive.sync.GuessBackoff
import org.krost.unidrive.sync.IpcAuth
import org.krost.unidrive.sync.IpcServer
import org.krost.unidrive.sync.PresencePolicy
import org.krost.unidrive.sync.PresenceProofs
import org.krost.unidrive.sync.ProfileMode
import org.krost.unidrive.sync.ProfileInfo
import org.krost.unidrive.sync.RawGeneral
import org.krost.unidrive.sync.RawProvider
import org.krost.unidrive.telemetry.TransferHistory
import org.slf4j.LoggerFactory

/**
 * The IPC surface a daemon serves before its provider exists (issue#796): the auth + socket come
 * up ahead of the provider build, the pre-provider verbs register, and a locked start binds and
 * waits for `vault.unlock` here. `daemon run` calls it from the lifecycle before the provider
 * tail; everything it returns feeds that tail.
 */
internal class PreProviderIpc(
    val server: IpcServer,
    /** The SupervisorJob of [serveScope]; the tail's finally cancels and joins it. */
    val serveJob: Job,
    val serveScope: CoroutineScope,
    val vaultRpc: VaultRpcHandler,
    val hydrationLink: DaemonHydrationLink,
    var transferHistory: TransferHistory?,
    var historyRpc: HistoryRpcHandler?,
    /** True when a locked start already bound the socket (the tail must not bind again). */
    val socketBoundEarly: Boolean,
    /**
     * True when the daemon was shut down while still locked (issue#796 review): the lifecycle must
     * not run its provider tail — it goes straight to cleanup, which the outer finally runs.
     */
    val shutDownWhileLocked: Boolean,
) {
    /** gkrost/unidrive-cli#798: the presence proofs of this run; the status renderers ask it for `user-presence:v1`. */
    lateinit var presence: PresenceProofs
}

/**
 * gkrost/unidrive-cli#798: `[general] require_presence` of a `daemon run`. A value outside the three is a config error
 * (exit 78 with the value named), never read as off.
 */
internal fun presenceSettings(
    main: Main,
    profile: ProfileInfo,
): PresenceSettings =
    try {
        PresenceSettings.of(main.rawGeneral(), profile.rawProvider, profile.name)
    } catch (e: ConfigValueException) {
        System.err.println("Error: ${e.message}")
        kotlin.system.exitProcess(main.MODE_REFUSAL_EXIT)
    }

/**
 * gkrost/unidrive-cli#798: `[general] require_presence` of this run, and the nonce source and monotonic clock of its
 * presence proofs (seams, so the corpus can pin nonces and let one expire).
 */
internal class PresenceSettings(
    val policy: PresencePolicy = PresencePolicy.OFF,
    val nonces: () -> ByteArray = { IpcAuth.randomBytes(PresenceProofs.NONCE_BYTES) },
    val nowNanos: () -> Long = System::nanoTime,
) {
    companion object {
        /**
         * The settings of [profile]: its own `require_presence` in [provider] when set (#1553), else [general]'s; a value
         * outside the three throws [ConfigValueException].
         */
        fun of(
            general: RawGeneral,
            provider: RawProvider? = null,
            profile: String = "",
        ): PresenceSettings = PresenceSettings(PresencePolicy.effective(general.require_presence, provider?.require_presence, profile))
    }
}

private val preProviderLog = LoggerFactory.getLogger(DaemonRuntime::class.java)

// gkrost/unidrive-cli#1329: the locked phase's answer to a verb it has not registered. A documented verb answers
// vault_locked, logged once per verb (#1329 review: a front-end retrying a locked daemon leaves a trace without flooding
// the log); any other name stays unknown_verb (null).
private fun lockedPhaseReply(): (String) -> String? {
    val refused = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    return { verb ->
        if (verb in IpcAuth.VERB_CLASSES) {
            if (refused.add(verb)) preProviderLog.info("IPC: verb '{}' refused by the phase gate (repeats of this verb are not logged)", verb)
            VaultRpcHandler.VAULT_LOCKED
        } else {
            null
        }
    }
}

/**
 * Issues this start's IPC tokens (only the lock holder gets here, so a refused second start never
 * rotates a running daemon's tokens), creates the server, registers the verb set that exists
 * before the provider does — `daemon.status` delegates (the locked shape until the unlocked tail
 * swaps itself in), the vault verbs answer per gate phase (`vault_absent` on a daemon without
 * vault.enc), `daemon.shutdown` is provider-free — and, on a locked start, binds the socket and
 * waits for `vault.unlock` before returning: the provider tail (and with it every profile that
 * reads vaulted fields) runs when the verb answers.
 */
/**
 * The lifecycle seams of the pre-provider IPC: where the server registers itself, what the
 * delegating `daemon.status` answers before the tail swaps in, the start instant, and the close.
 */
internal class PreProviderHooks(
    val registerIpcServer: (IpcServer) -> Unit,
    val statusHandler: () -> (suspend () -> String)?,
    val startedAtMs: () -> Long,
    val setStartedAtMs: (Long) -> Unit,
    val close: () -> Unit,
    /** Suspends until the daemon's shutdown was requested (`daemon.shutdown` or a stop). */
    val awaitShutdown: suspend () -> Unit,
    /** issue#37: names the client that asked for the shutdown over IPC (its name and scope), for the stop line; null where the connection has neither. */
    val noteShutdownRequester: (String?) -> Unit,
)

internal suspend fun servePreProviderIpc(
    ipcTokenDir: Path,
    profileName: String,
    socketPath: Path,
    profileMode: ProfileMode,
    vault: DaemonVault?,
    presenceSettings: PresenceSettings,
    hooks: PreProviderHooks,
): PreProviderIpc {
    val ipcAuth = IpcAuth.issueOrReport(ipcTokenDir, profileName, BuildInfo.versionString())
    // gkrost/unidrive-cli#798: the anchor sits beside the IPC tokens; the gate runs before every handler, so it is set
    // before the socket listens. The verbs exist on every daemon (the bind-last guarantee), whatever the policy.
    // gkrost/unidrive-cli#1046 item 1: one growing wrong-passphrase delay for the vault verbs and the presence verbs.
    val guessBackoff = GuessBackoff()
    val presence =
        PresenceProofs(
            ipcTokenDir.resolve(PresenceProofs.ANCHOR_FILE), profileName, presenceSettings.policy,
            vault?.passphraseMatches, presenceSettings.nonces, presenceSettings.nowNanos, backoff = guessBackoff,
        )
    ipcAuth.presence = presence

    Files.createDirectories(socketPath.parent)
    val server = IpcServer(socketPath, auth = ipcAuth)
    hooks.registerIpcServer(server)

    // Use supervisorScope-with-explicit-cancel so the SERVE block returns
    // promptly on close(). A plain coroutineScope would wait for the
    // hydration.events.collect launch (infinite flow) and any handler
    // children spawned by IpcServer/HydrationIpcHandler to complete —
    // they don't. Solution: launch the long-lived children under a
    // dedicated SupervisorJob that we cancel before the scope exits.
    // The scope logs with the daemon's log properties (start()) (gkrost/unidrive-cli#225).
    val serveJob = SupervisorJob()
    val serveScope = serveScopeOf(kotlin.coroutines.coroutineContext, serveJob)
    // The engine's two hooks into the hydration layer (see DaemonHydrationLink). Declared outside the
    // tail's try: its finally joins the hydration uploads through it.
    val hydrationLink = DaemonHydrationLink()
    // archive#652: opened with the mount's hydration layer, closed (flushed) after its uploads have been joined.
    var transferHistory: TransferHistory? = null
    var historyRpc: HistoryRpcHandler? = null
    // Coroutine-debug probes (archive#613 ask 1): with UNIDRIVE_COROUTINE_DEBUG=1 the
    // daemon captures suspension stacks at start and dumps every live coroutine when a
    // coroutine-dump.trigger file appears in the profile folder — a hung upload becomes one
    // stack trace instead of a silent wait. Off by default; see CoroutineDebug.
    if (CoroutineDebug.enabled()) {
        CoroutineDebug.install()
        CoroutineDebug.watchForDumpRequests(ipcTokenDir, serveScope)
    }

    val vaultRpc = VaultRpcHandler(vault, backoff = guessBackoff)
    server.registerHandler("daemon.status") { _, _ ->
        hooks.statusHandler()?.invoke()
            ?: lockedDaemonStatusJson(
                modeJson = ndjsonString(profileMode.wireName),
                capabilitiesJson = presence.withCapability(lockedCapabilitiesJson(profileMode)),
                presenceJson = presence.statusJson(),
                uptimeMs = System.currentTimeMillis() - hooks.startedAtMs(),
                clientsConnected = server.clientCount,
                ipcJson = ipcStatusJson(server.requestCounts()).toString(),
            )
    }
    server.registerHandler("vault.unlock") { _, json -> vaultRpc.unlockVerb(json) }
    server.registerHandler("vault.lock") { _, _ -> vaultRpc.lockVerb() }
    // gkrost/unidrive-cli#861: the Internxt sign-in in the vault; a locked daemon answers vault_locked.
    server.registerHandler(VaultRpcHandler.INTERNXT_PASSWORD_SET) { _, json -> vaultRpc.internxtPasswordSetVerb(json) }
    server.registerHandler(VaultRpcHandler.INTERNXT_PASSWORD_CLEAR) { _, json -> vaultRpc.internxtPasswordClearVerb(json) }
    server.registerHandler(PresenceProofs.CHALLENGE) { connId, json -> presence.challengeVerb(json, connId) }
    server.registerHandler(PresenceProofs.ENROLL) { _, json -> presence.enroll(json) }
    server.registerHandler("daemon.shutdown") { connId, _ ->
        // issue#37: the stop line names the client that asked — its identity and scope. Both are read here,
        // while the connection's session still exists; the close follows the reply. The name is the one the
        // handshake carried (unverified, like the sign-out line's), for the log only.
        val askedBy = server.clientOf(connId)?.let { client -> "$client (scope ${server.scopeOf(connId) ?: "unknown"})" }
        hooks.noteShutdownRequester(askedBy)
        server.scheduleAfterReply(connId) { hooks.close() }
        OkReply().encode()
    }

    var socketBoundEarly = false
    var shutDownWhileLocked = false
    val gate = vault?.gate
    if (gate != null && gate.locked) {
        // issue#796 (decision D6): a locked start serves the locked status and waits for
        // vault.unlock; the provider tail runs when the verb answers. The reason is the one line
        // in the start log a front-end reads. The wait also ends on the daemon's shutdown — a
        // still-locked daemon must honor daemon.shutdown (issue#796 review): it holds the profile
        // lock, the state database and the socket, and none of those may outlive the ack.
        // gkrost/unidrive-cli#1329: until the unlocked tail serves, a documented verb (the class table) this phase has not
        // registered answers vault_locked; any other name stays unknown_verb. The scope and presence gate still runs first.
        server.unregisteredVerbReply = lockedPhaseReply()
        server.start(serveScope)
        socketBoundEarly = true
        hooks.setStartedAtMs(System.currentTimeMillis())
        System.err.println("daemon locked, waiting for vault.unlock: ${gate.startReason}")
        preProviderLog.info("daemon: started locked ({}); profiles that read vaulted fields wait for vault.unlock", gate.startReason)
        val unlockArrived = CompletableDeferred<Unit>()
        val shutdownArrived = CompletableDeferred<Unit>()
        serveScope.launch { gate.awaitUnlock(); unlockArrived.complete(Unit) }
        serveScope.launch { hooks.awaitShutdown(); shutdownArrived.complete(Unit) }
        shutDownWhileLocked =
            kotlinx.coroutines.selects.select {
                unlockArrived.onAwait { false }
                shutdownArrived.onAwait { true }
            }
        if (shutDownWhileLocked) preProviderLog.info("daemon: shutting down while locked")
    }
    return PreProviderIpc(
        server, serveJob, serveScope, vaultRpc, hydrationLink, transferHistory, historyRpc, socketBoundEarly, shutDownWhileLocked,
    ).also { it.presence = presence }
}

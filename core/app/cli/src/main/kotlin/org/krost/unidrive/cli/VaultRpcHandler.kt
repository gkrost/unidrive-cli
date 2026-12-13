package org.krost.unidrive.cli

import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonPrimitive
import org.krost.unidrive.ipc.ErrorReply
import org.krost.unidrive.ipc.InternxtPasswordClearReply
import org.krost.unidrive.ipc.InternxtPasswordSetReply
import org.krost.unidrive.ipc.IpcErrorTokens
import org.krost.unidrive.ipc.OkReply
import org.krost.unidrive.sync.GuessBackoff

/**
 * The IPC handlers for `vault.unlock` and `vault.lock` (issue#796, decisions D2 and D6). Both are
 * ADMIN-class verbs (`IpcAuth.VERB_CLASSES`): full scope only, so a read-scope connection is
 * refused by the handshake before this handler runs.
 *
 * - `vault.unlock {passphrase}`: checks the passphrase against the vault file. A wrong passphrase
 *   is the refusal `vault_bad_passphrase` after the failure delay (the same idea as the IPC
 *   handshake's delay), a missing or non-string param answers `missing_passphrase` /
 *   `invalid_passphrase`. On success the vault data is in memory and the daemon moves on: a locked
 *   start runs its provider tail (the waiting profiles start), a locked running daemon resumes the
 *   dependents its `vault.lock` paused.
 * - `vault.lock`: drops the in-memory vault data and pauses the profiles that depend on it (the
 *   same pause gate `daemon.pause` uses, reason `vault_locked`). Idempotent: locking a waiting or
 *   already-locked daemon answers ok and changes nothing. The hook for the later "forget keys on
 *   session lock" mode.
 *
 * The verbs are registered on every daemon (the bind-last guarantee: a verb the class table names
 * always has a handler); a daemon without `vault.enc` answers both `vault_absent`, and its
 * capabilities do not advertise `vault-unlock:v1`. The whole transition of each verb — the phase
 * prerequisite, the vault read, the data drop, the pause/resume of the dependents — is one step
 * under a shared mutex, so a lock and an unlock cannot interleave their side effects and no stale
 * write survives the other verb (issue#796 review). The passphrase never reaches the log: the
 * request line is logged as its shape only (`IpcServer.requestShape`), and this handler does not
 * put the param into any message.
 */
internal class VaultRpcHandler(
    // Null where vault.enc does not exist: both verbs answer vault_absent, nothing else runs.
    private val vault: DaemonVault?,
    // The first wrong-passphrase delay; a seam so tests do not wait.
    failureDelayMs: Long = FAILURE_DELAY_MS,
    delayFn: suspend (Long) -> Unit = { delay(it) },
    // The daemon's one growing delay for wrong passphrases, shared with presence.enroll (gkrost/unidrive-cli#1046 item 1).
    private val backoff: GuessBackoff = GuessBackoff(failureDelayMs, delayFn),
) {
    /**
     * What to pause when [lockVerb] locks a running daemon, and what to resume when [unlockVerb]
     * unlocks it again. The lifecycle wires these to the pause gate once the tail has built it;
     * null while the daemon still waits (nothing is running to pause).
     */
    @Volatile var onLocked: (() -> Unit)? = null

    @Volatile var onResumed: (() -> Unit)? = null

    private val gate: VaultGate? get() = vault?.gate

    // Serializes the two verbs' transitions against each other: phase prerequisite, vault read and
    // cache install, phase flip, data drop, dependent pause/resume are one step (issue#796 review).
    // The wrong-passphrase delay is deliberately spent outside it (inside the backoff's one-at-a-time turn).
    private val transition = Mutex()

    suspend fun unlockVerb(jsonRequest: String): String {
        val body = jsonRequest.asJsonObjectOrNull()
        val element = body?.get("passphrase") ?: return MISSING_PASSPHRASE
        val passphrase =
            (element as? JsonPrimitive)?.takeIf { it.isString }?.content?.toCharArray()
                ?: return INVALID_PASSPHRASE
        try {
            val gate = this.gate ?: return VAULT_ABSENT
            return backoff.oneAtATime {
                unlockWithGate(gate, passphrase).also { if (it == BAD_PASSPHRASE) backoff.failed("vault.unlock") else if (it == OK) backoff.succeeded() }
            }
        } finally {
            passphrase.fill('\u0000')
        }
    }

    /**
     * The whole unlock transition under the shared mutex: the phase prerequisite is re-checked
     * inside it, the vault read installs the data, the phase flips — a lock that started before
     * this unlock waits, and one that starts after sees the daemon unlocked (issue#796 review).
     * [passphrase] is scrubbed by the caller.
     */
    private suspend fun unlockWithGate(
        gate: VaultGate,
        passphrase: CharArray,
    ): String =
        transition.withLock {
            when {
                !gate.locked -> ALREADY_UNLOCKED
                else ->
                    when (requireNotNull(vault).unlockAttempt(passphrase)) {
                        is VaultUnlockOutcome.Ok -> {
                            val previous = gate.markUnlocked()
                            if (previous == VaultGate.Phase.LOCKED_RUNNING) onResumed?.invoke()
                            OK
                        }
                        VaultUnlockOutcome.BadPassphrase -> BAD_PASSPHRASE
                        is VaultUnlockOutcome.Failed -> UNLOCK_FAILED
                    }
            }
        }

    /** The whole lock transition under the same mutex: phase flip, data drop, dependent pause. */
    suspend fun lockVerb(): String {
        val gate = this.gate ?: return VAULT_ABSENT
        return transition.withLock {
            if (gate.markLocked()) {
                requireNotNull(vault).dropData()
                onLocked?.invoke()
            }
            OK
        }
    }

    /**
     * `vault.internxt_password.set {passphrase, email, password}` (gkrost/unidrive-cli#861): stores the Internxt sign-in of
     * the daemon's profile in vault.enc and in the daemon's in-memory vault data, so an expired session is signed in again
     * with it without a second unlock. Refused while the vault is locked (`vault_locked`) and on a daemon whose profile is
     * no Internxt profile (`login_not_supported`). The password is checked for shape only: a wrong one shows at the next
     * sign-in, which then reports the session as needing a sign-in.
     */
    suspend fun internxtPasswordSetVerb(jsonRequest: String): String {
        val body = jsonRequest.asJsonObjectOrNull()
        val email = (body?.get("email") as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
        val password = body?.get("password")
        val refusal =
            when {
                email.isNullOrEmpty() -> MISSING_EMAIL
                password == null -> MISSING_PASSWORD
                password !is JsonPrimitive || !password.isString || password.content.isEmpty() -> INVALID_PASSWORD
                else -> null
            }
        return rewriteVerb(INTERNXT_PASSWORD_SET, body, refusal) { profile, data ->
            withVaultInternxtPassword(data, profile, requireNotNull(email), (password as JsonPrimitive).content)
        }.line { InternxtPasswordSetReply(staleMarker = it).encode() }
    }

    /** `vault.internxt_password.clear {passphrase}` (gkrost/unidrive-cli#861): removes the entry; `removed` says whether there was one. */
    suspend fun internxtPasswordClearVerb(jsonRequest: String): String {
        var removed = false
        return rewriteVerb(INTERNXT_PASSWORD_CLEAR, jsonRequest.asJsonObjectOrNull(), refusal = null) { profile, data ->
            removed = internxtPasswordSection(profile) in data
            withoutVaultInternxtPassword(data, profile)
        }.line { InternxtPasswordClearReply(removed = removed, staleMarker = it).encode() }
    }

    // One vault rewrite of the internxt_password verbs under the transition mutex: [Rewrite.Written] when it was written
    // (with whether its stale sealing marker stayed), else the refusal line. [refusal] is the request's own refusal,
    // answered after the passphrase and the vault are checked.
    private sealed class Rewrite {
        class Written(val staleMarker: Boolean) : Rewrite()

        class Refused(val line: String) : Rewrite()

        /** The refusal line, or the success line [written] builds from whether the stale marker stayed. */
        fun line(written: (staleMarker: Boolean) -> String): String =
            when (this) {
                is Written -> written(staleMarker)
                is Refused -> line
            }
    }

    private suspend fun rewriteVerb(
        verb: String,
        body: kotlinx.serialization.json.JsonObject?,
        refusal: String?,
        change: (String, Map<String, Map<String, String>>) -> Map<String, Map<String, String>>,
    ): Rewrite {
        val element = body?.get("passphrase") ?: return Rewrite.Refused(MISSING_PASSPHRASE)
        val passphrase =
            (element as? JsonPrimitive)?.takeIf { it.isString }?.content?.toCharArray() ?: return Rewrite.Refused(INVALID_PASSPHRASE)
        try {
            val vault = this.vault ?: return Rewrite.Refused(VAULT_ABSENT)
            val profile = vault.internxtProfile ?: return Rewrite.Refused(NOT_INTERNXT)
            if (refusal != null) return Rewrite.Refused(refusal)
            return backoff.oneAtATime {
                transition.withLock {
                    if (vault.gate.locked) return@withLock Rewrite.Refused(VAULT_LOCKED)
                    when (val outcome = vault.rewrite(passphrase) { data -> change(profile, data) }) {
                        is VaultUnlockOutcome.Ok -> Rewrite.Written(outcome.staleMarker)
                        VaultUnlockOutcome.BadPassphrase -> Rewrite.Refused(BAD_PASSPHRASE)
                        is VaultUnlockOutcome.Failed -> Rewrite.Refused(WRITE_FAILED)
                    }
                }.also { if (it is Rewrite.Refused && it.line == BAD_PASSPHRASE) backoff.failed(verb) else if (it is Rewrite.Written) backoff.succeeded() }
            }
        } finally {
            passphrase.fill('\u0000')
        }
    }

    companion object {
        /** The first wrong-passphrase delay (the IPC handshake's failure delay); it doubles per wrong guess in a row ([GuessBackoff]). */
        const val FAILURE_DELAY_MS: Long = 250L

        private val OK = OkReply().encode()
        private val MISSING_PASSPHRASE = refusal("missing_passphrase")
        private val INVALID_PASSPHRASE = refusal("invalid_passphrase")
        private val ALREADY_UNLOCKED = refusal("already_unlocked")
        private val BAD_PASSPHRASE = refusal("vault_bad_passphrase")
        private val UNLOCK_FAILED = refusal("vault_unlock_failed")
        private val VAULT_ABSENT = refusal("vault_absent")

        const val INTERNXT_PASSWORD_SET: String = "vault.internxt_password.set"
        const val INTERNXT_PASSWORD_CLEAR: String = "vault.internxt_password.clear"
        /** Also the answer of a locked start to the documented verbs it has not registered (gkrost/unidrive-cli#1329). */
        internal val VAULT_LOCKED = refusal(IpcErrorTokens.VaultLocked.token, "the vault is locked; unlock it first")
        private val NOT_INTERNXT = refusal("login_not_supported", "this daemon's profile is no Internxt profile")
        private val MISSING_EMAIL = refusal("missing_email", "the request names no e-mail")
        private val MISSING_PASSWORD = refusal("missing_password", "the request carries no password")
        private val INVALID_PASSWORD = refusal("invalid_password", "the password must be a non-empty string")
        private val WRITE_FAILED = refusal("vault_write_failed", "the vault could not be written; it was kept as it was")

        private fun refusal(
            error: String,
            message: String? = null,
        ): String = ErrorReply(error = error, message = message).encode()
    }
}

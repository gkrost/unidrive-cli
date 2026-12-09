package org.krost.unidrive.cli

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.krost.unidrive.CloudProvider
import org.krost.unidrive.auth.CredentialProtectionException
import org.krost.unidrive.io.LogPath
import org.krost.unidrive.ipc.AuthLogoutReply
import org.krost.unidrive.ipc.ErrorReply
import org.krost.unidrive.ipc.UploadsPendingReply
import org.krost.unidrive.sync.PendingUploads
import org.krost.unidrive.sync.StateDatabase
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path

/**
 * The `auth.logout` IPC verb (docs/dev/specs/unidrive-daemon-design.md §4.10): a front-end signs an
 * account out while its daemon is running. The daemon — the profile-lock holder — revokes the
 * provider's token where the provider has a revoke call, deletes the credential files (not the account name, which belongs to the kept state) and goes on running
 * without credentials; the sync state is never touched (a front-end's sign-out must not lose it, and the
 * daemon holds state.db open). The reply says what happened; the CLI's `logout --json` wraps it.
 *
 * - Refused with `uploads_pending` (with `pending` / `failed` counts and the first few `paths`) while the state.db still holds
 *   uploads on their way — without credentials they cannot finish; `profile remove` counts them by the
 *   same rule. `"force":true` signs out anyway.
 * - Refused with `credential_protection_unavailable` when a credential marker's OS secret-store item
 *   could not be removed; nothing is deleted, the sign-out can be retried.
 * - `revoked` is true only when the provider confirmed the revocation, false when it could not be reached
 *   or refused it (the local cleanup goes on either way), null when nothing was asked of the provider.
 *   `revocation` says why: `revoked`, `failed`, `unsupported` (the provider has no revoke call: only the
 *   local credentials went; archive#1052) or `not_signed_in` (no valid credential to revoke).
 *
 * Admin class: a `read` connection gets `forbidden` ([IpcAuth] default).
 *
 * A successful sign-out writes one INFO line ([logSignOut]) that says who asked: the client name and the scope of the
 * connection the verb came in on ([SignOutCaller], from its handshake), whether `force` was set, and whether any
 * credential file was removed. A refused sign-out writes none.
 */
internal class AuthLogoutRpcHandler(
    private val profileDir: Path,
    private val db: StateDatabase,
    private val providerFactory: () -> CloudProvider,
    // The daemon's own provider instance forgets the credentials it holds in memory (CloudProvider.forgetCredentials):
    // it stops reporting itself authenticated and no later request uses the old token.
    private val forgetCredentials: suspend () -> Unit,
    // The uploads that can still happen: the daemon counts `uploads.pending` by the same rows, so the two agree (#86).
    // Without a hydration layer (a mirror daemon) every pending row counts.
    private val pendingRows: () -> PendingUploads.Split = { PendingUploads.split(db.pendingUploadRows(), { false }, null) },
    // The daemon's one auth-mutation lock, shared with AuthLoginRpcHandler: the IPC handlers run in
    // parallel, and a sign-out that ran its forget + credential-file deletion through a sign-in that
    // stored credentials and reloaded them would leave the daemon holding credentials in memory with
    // no file on disk, both replies saying success.
    private val oneAtATime: Mutex = Mutex(),
) {
    private val log = LoggerFactory.getLogger(AuthLogoutRpcHandler::class.java)

    suspend fun handle(jsonRequest: String, caller: SignOutCaller? = null): String =
        oneAtATime.withLock {
            try {
                handleLocked(jsonRequest, caller)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) { // whatever the cleanup throws is answered as internal_error
                log.warn("auth.logout: cleanup failed ({})", e.javaClass.simpleName)
                refusal("internal_error", "unexpected failure: ${e.javaClass.simpleName}")
            }
        }

    private suspend fun handleLocked(jsonRequest: String, caller: SignOutCaller?): String {
        val body = jsonRequest.asJsonObjectOrNull()
        val force =
            when (val element = body?.get("force")) {
                null -> false
                else -> element.strictBooleanOrNull() ?: return INVALID_FORCE
            }
        if (!force) {
            val split = pendingRows()
            val pending = split.waiting.size
            val failed = split.waiting.count { it.lastErrorAt != null }
            if (pending - failed > 0) {
                return UploadsPendingReply(pending = pending, failed = failed, paths = split.detailPaths()).encode()
            }
        }
        // Any failure of the revocation attempt (the provider unreachable, the revocation refused) means
        // "not confirmed": the sign-out still goes on with the local cleanup, and the reply says false.
        @Suppress("TooGenericExceptionCaught")
        val revocation =
            try {
                val provider = providerFactory()
                try {
                    signOutProvider(provider)
                } finally {
                    provider.close()
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: CredentialProtectionException) {
                log.warn("auth.logout: the credential marker of '{}' could not be removed from the secret store: {}", LogPath.of(profileDir), e.javaClass.simpleName)
                log.debug("auth.logout: the credential marker of '{}' could not be removed from the secret store: {}", profileDir, e.message)
                return CREDENTIAL_PROTECTION
            } catch (e: Exception) {
                log.warn("auth.logout: revoking the token of '{}' failed: {}", LogPath.of(profileDir), e.javaClass.simpleName)
                log.debug("auth.logout: revoking the token of '{}' failed: {}", profileDir, e.javaClass.simpleName)
                Revocation.FAILED
            }
        // Before the files go: a refresh the daemon's instance still had under way stores nothing from now on, and one
        // that stored its token before this is deleted with the rest below.
        forgetCredentials()
        var credentialsRemoved = false
        for (name in StoragePermissions.SIGN_OUT_FILES) {
            if (Files.deleteIfExists(profileDir.resolve(name))) credentialsRemoved = true
        }
        logSignOut(
            profileDir,
            SignOutFacts(VERB, profileDir.fileName.toString(), stateKept = true, credentialsRemoved = credentialsRemoved, forcePending = force, via = "daemon", caller = caller),
        )
        return AuthLogoutReply(revoked = revocation.revoked, revocation = revocation.token, credentialsRemoved = credentialsRemoved).encode()
    }

    companion object {
        const val VERB: String = "auth.logout"

        private val INVALID_FORCE = refusal("invalid_force")
        private val CREDENTIAL_PROTECTION = refusal("credential_protection_unavailable")

        private fun refusal(
            error: String,
            message: String? = null,
        ): String = ErrorReply(error = error, message = message).encode()
    }
}

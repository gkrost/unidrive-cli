package org.krost.unidrive.cli

import kotlinx.coroutines.runBlocking
import org.krost.unidrive.AuthenticationException
import org.krost.unidrive.CloudItem
import org.krost.unidrive.CloudProvider
import org.krost.unidrive.auth.CredentialLockedException
import org.krost.unidrive.authenticateAndLog
import org.krost.unidrive.http.Priority
import org.krost.unidrive.sync.RawProvider
import java.nio.file.Path

/**
 * #1133: turning `xtra_encryption` on for a profile with no sync state looks at the remote root first. Nothing
 * re-encrypts what the cloud already holds, so a plain file there would list with a wrong size and fail to download.
 * A listing of the root is enough (no header reads). The only way to turn X-tra on is `profile set xtra_encryption`;
 * `xtra init` only creates a key and names an algorithm.
 */
internal object XtraEnableProbe {
    @Volatile
    internal var createProvider: (Main, String) -> CloudProvider = Main::createProviderForName

    /** Lists the remote root of a profile. A seam so tests answer from a fake provider instead of a real drive. */
    @Volatile
    internal var listRoot: (Main, String) -> List<CloudItem> = { main, profile ->
        val provider = createProvider(main, profile)
        try {
            runBlocking(Priority.Foreground) {
                provider.authenticateAndLog()
                provider.listChildren("/")
            }
        } finally {
            provider.close()
        }
    }

    /** [check] where the edit turns xtra_encryption on, without --force, for a profile with no sync state. */
    fun guard(
        main: Main,
        profile: String,
        key: String,
        force: Boolean,
        current: RawProvider,
        edited: RawProvider,
        configDir: Path,
    ) {
        if (key != ProfileSettings.XTRA_ENCRYPTION || force) return
        if (current.xtra_encryption == true || edited.xtra_encryption != true) return
        if (ProfileSettings.hasSyncState(configDir.resolve(profile))) return
        check(main, profile)
    }

    /** Throws the refusal when the remote root of [profile] is not empty, or cannot be listed (fail closed). */
    fun check(
        main: Main,
        profile: String,
    ) {
        val items =
            try {
                listRoot(main, profile)
            } catch (@Suppress("TooGenericExceptionCaught", "SwallowedException") e: Exception) {
                val advice =
                    when (e) {
                        is CredentialLockedException -> "Unlock the credentials for this profile and retry."
                        is AuthenticationException -> "Sign in to this profile and retry."
                        else -> "Pass --force to turn it on anyway."
                    }
                throw ProfileCommandError(
                    "remote_unlistable",
                    "could not list the remote of profile '$profile' (${e.javaClass.simpleName}), so it is not known whether it " +
                        "already holds plain files. X-tra does not encrypt files already stored. $advice",
                )
            }
        if (items.any { !it.deleted }) {
            throw ProfileCommandError(
                "remote_not_empty",
                "the remote of profile '$profile' is not empty. X-tra does not encrypt files already stored: plain files " +
                    "would list with a wrong size and fail to download. Use an empty remote, or pass --force to turn it on anyway.",
            )
        }
    }
}

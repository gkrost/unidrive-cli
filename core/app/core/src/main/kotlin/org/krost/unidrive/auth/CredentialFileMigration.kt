package org.krost.unidrive.auth

import kotlinx.serialization.json.JsonElement
import java.nio.file.Path

/**
 * gkrost/unidrive-cli#1016: what a rewrite of one profile's credential files under the current seal policy did.
 * [rewritten] counts the files that changed protection; [failed] names the files that could not be rewritten (file
 * names only, never a message that could quote a value) and [locked] those sealed under a key this process lacks.
 * The old file of a failed or locked one is intact.
 */
public data class CredentialMigrationResult(
    val rewritten: Int = 0,
    val failed: List<String> = emptyList(),
    val locked: List<String> = emptyList(),
) {
    public val complete: Boolean get() = failed.isEmpty() && locked.isEmpty()
}

public object CredentialFileMigration {
    /** Rewrites each of [fileNames] in [profileDir] that exists, through [protector]; one file's failure does not stop the others. */
    public fun migrate(
        profileDir: Path,
        fileNames: List<String>,
        protector: CredentialProtector?,
    ): CredentialMigrationResult {
        var rewritten = 0
        val failed = mutableListOf<String>()
        val locked = mutableListOf<String>()
        for (name in fileNames) {
            try {
                if (CredentialStore(profileDir, name, JsonElement.serializer(), protector = protector).migrate()) rewritten++
            } catch (_: CredentialLockedException) {
                locked += name
            } catch (_: Exception) {
                failed += name
            }
        }
        return CredentialMigrationResult(rewritten, failed, locked)
    }
}

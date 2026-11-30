package org.krost.unidrive.cli

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.krost.unidrive.ProviderRegistry
import org.krost.unidrive.auth.CredentialProtector
import org.krost.unidrive.sync.ConfigSecretSeal
import org.krost.unidrive.sync.SyncConfig
import java.nio.file.Files
import java.nio.file.Path

/*
 * gkrost/unidrive-cli#1016: `vault seal-credentials on|off` rewrites every configured profile's credential files, and
 * config.toml's provider secret fields, under the new policy while the command holds the vault open, and reports per
 * profile what is true. The seal key must already be installed in this process (installCredentialSeal) so the
 * protectors see the new policy. Every rewrite is the credential store's atomic replace (temp file, fsync, atomic
 * move), so a failed one leaves the old file intact.
 */

/** What `files` says of one profile: every file is under the policy now (or there is none), is waiting, or could not be rewritten. */
internal enum class SealFiles(val token: String) { MIGRATED("migrated"), PENDING("pending"), FAILED("failed") }

internal data class ProfileSealResult(
    val name: String,
    val files: SealFiles,
    /** A stable token naming why the profile is not migrated: `profile_running`, `files_locked`, `rewrite_failed`, `unknown_provider`. */
    val reason: String? = null,
)

internal data class SealMigrationReport(
    val profiles: List<ProfileSealResult>,
    val configSecretsMigrated: Boolean,
)

internal fun migrateSealPolicy(
    baseDir: Path,
    lockHolder: (Path) -> ProfileLockHolder = { profileLockHolder(it) },
    configProtector: CredentialProtector? = ConfigSecretSeal.defaultProtector(),
): SealMigrationReport {
    val configPath = baseDir.resolve("config.toml")
    val names =
        runCatching {
            if (Files.exists(configPath)) {
                SyncConfig.parseRaw(Files.readString(configPath), configPath.toString()).providers.map { (name, raw) -> name to raw.type }
            } else {
                emptyList()
            }
        }.getOrDefault(emptyList())
    val profiles =
        names.map { (name, type) ->
            val dir = baseDir.resolve(name)
            val factory = type?.let { ProviderRegistry.get(it) }
            when {
                factory == null -> ProfileSealResult(name, SealFiles.PENDING, "unknown_provider")
                lockHolder(dir) != ProfileLockHolder.NONE -> ProfileSealResult(name, SealFiles.PENDING, "profile_running")
                else -> {
                    val result = runCatching { factory.migrateCredentialFiles(dir) }.getOrNull()
                    when {
                        result == null || result.failed.isNotEmpty() -> ProfileSealResult(name, SealFiles.FAILED, "rewrite_failed")
                        result.locked.isNotEmpty() -> ProfileSealResult(name, SealFiles.PENDING, "files_locked")
                        else -> ProfileSealResult(name, SealFiles.MIGRATED)
                    }
                }
            }
        }
    return SealMigrationReport(profiles, ConfigSecretMigration.migrate(configPath, configProtector))
}

/** The `profiles` and `config_secrets` members of the `--json` answer; names and tokens only, never a value. */
internal fun SealMigrationReport.toJson(): Pair<JsonArray, String> =
    buildJsonArray {
        for (p in profiles) {
            add(
                buildJsonObject {
                    put("name", p.name)
                    put("files", p.files.token)
                    p.reason?.let { put("reason", it) }
                },
            )
        }
    } to if (configSecretsMigrated) "migrated" else "pending"

internal fun SealMigrationReport.humanLines(): List<String> =
    profiles.map { p -> "Profile ${p.name}: files ${p.files.token}" + (p.reason?.let { " (${it})" } ?: "") } +
        "config.toml secret fields: ${if (configSecretsMigrated) "migrated" else "pending"}"

/** [migrateSealPolicy] with the seal key of the just-written vault [data] installed for the duration, and removed again after. */
internal fun migrateUnderVaultPolicy(
    baseDir: Path,
    data: Map<String, Map<String, String>>,
): SealMigrationReport {
    installCredentialSeal(data)
    try {
        return migrateSealPolicy(baseDir)
    } finally {
        installCredentialSeal(null)
    }
}

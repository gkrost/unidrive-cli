package org.krost.unidrive.cli

import org.krost.unidrive.auth.AtRestProtection
import java.nio.file.Path

/**
 * `doctor`'s `credential-protection` check (#1174, #1175): the protection each stored credential of the profile has, read
 * from the files alone (no store is asked, nothing is decoded): its credential files, and its secret fields in
 * config.toml. A plain-text one is a WARN naming the remedy; names files and fields, never a value.
 */
internal fun credentialProtectionCheck(
    profileDir: Path,
    configPath: Path,
    profile: String,
): DoctorCommand.CheckResult {
    val rows =
        StoragePermissions.SIGN_OUT_FILES.mapNotNull { name -> AtRestProtection.ofFile(profileDir.resolve(name))?.let { name to it } } +
            listOfNotNull(configSecretProtection(configPath, profile)?.let { "config.toml secret fields" to it })
    if (rows.isEmpty()) return DoctorCommand.CheckResult(CHECK, DoctorCommand.Severity.OK, "no stored credentials", emptyList())
    val summary = rows.joinToString("; ") { (what, protection) -> "$what: ${protection.token}" }
    val plain = rows.filter { it.second == AtRestProtection.PLAINTEXT }.map { it.first }
    if (plain.isEmpty()) return DoctorCommand.CheckResult(CHECK, DoctorCommand.Severity.OK, summary, emptyList())
    return DoctorCommand.CheckResult(
        CHECK,
        DoctorCommand.Severity.WARN,
        summary,
        listOf(
            "not encrypted, only owner-only: ${plain.joinToString(", ")}",
            "on Linux: install libsecret-tools and unlock the user keyring (the next unlocked start moves them into the Secret Service), " +
                "or turn on `unidrive vault seal-credentials on`",
        ),
    )
}

private const val CHECK = "credential-protection"

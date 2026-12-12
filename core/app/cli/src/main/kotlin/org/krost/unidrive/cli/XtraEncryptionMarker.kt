package org.krost.unidrive.cli

import org.krost.unidrive.sync.ProfileInfo
import org.krost.unidrive.sync.RawProvider
import java.nio.file.Files
import java.nio.file.Path

/**
 * #1041: the profile remembers that X-tra encryption was on, in a file of its own folder beside state.db (not in
 * state.db, which `profile reset-state all` rewrites). config.toml alone decided before, so a hand edit or a restored
 * older config that drops `xtra_encryption` uploaded plaintext from the next start. The marker is written by the first
 * provider built with encryption on (an existing encrypted profile gets it on its first start) and by
 * `profile set ... xtra_encryption true`; only `profile set ... xtra_encryption false` (or `--unset`) clears it.
 * Only on/off is remembered: a changed algorithm is caught per file by the algorithm byte.
 */
internal object XtraEncryptionMarker {
    const val FILE_NAME = "xtra-encryption-on"

    fun isSet(profileDir: Path): Boolean = Files.exists(profileDir.resolve(FILE_NAME))

    fun set(profileDir: Path) {
        val file = profileDir.resolve(FILE_NAME)
        if (Files.exists(file)) return
        Files.createDirectories(profileDir)
        Files.writeString(file, "xtra_encryption was on for this profile; turn it off with `unidrive profile set <profile> xtra_encryption false`.\n")
    }

    fun clear(profileDir: Path) {
        Files.deleteIfExists(profileDir.resolve(FILE_NAME))
    }

    /** The refusal line when [profileDir] remembers encryption and [rp] has it off; null when the profile may run. */
    fun droppedLine(
        profile: String,
        rp: RawProvider?,
        profileDir: Path,
    ): String? {
        if (rp?.xtra_encryption == true || !isSet(profileDir)) return null
        return "profile '$profile' was encrypted (X-tra), but config.toml no longer sets xtra_encryption = true; " +
            "refusing to start, so nothing is uploaded in plaintext and no stored ciphertext is downloaded as content. " +
            "Restore xtra_encryption = true, or turn encryption off on purpose with " +
            "`unidrive profile set $profile xtra_encryption false` (files already stored stay encrypted)."
    }
}

/** Refuses (exit 78, a config-shaped refusal the service unit does not restart) when [XtraEncryptionMarker.droppedLine] says so. */
internal fun Main.refuseIfXtraEncryptionDropped(
    profile: String,
    rp: RawProvider?,
    profileDir: Path,
) {
    refuseIfXtraNamesBlocked(profile, rp, profileDir)
    val line = XtraEncryptionMarker.droppedLine(profile, rp, profileDir) ?: return
    refuse("xtra_encryption_dropped", line, listOf("Error: $line"), exitCode = MODE_REFUSAL_EXIT)
}

/** The daemon's and the mount's start gate: [profile] as config.toml has it, against the marker in its folder. */
internal fun Main.refuseIfXtraEncryptionDropped(profile: ProfileInfo) =
    refuseIfXtraEncryptionDropped(profile.name, profile.rawProvider, configBaseDir().resolve(profile.name))

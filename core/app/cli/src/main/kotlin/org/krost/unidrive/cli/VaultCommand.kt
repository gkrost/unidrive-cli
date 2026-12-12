package org.krost.unidrive.cli

import org.krost.unidrive.sync.ConfigSecrets
import org.krost.unidrive.sync.SyncConfig
import org.krost.unidrive.sync.Vault
import org.krost.unidrive.sync.escapeTomlValue
import org.krost.unidrive.xtra.XtraAgeKeyStore
import org.krost.unidrive.xtra.XtraKeyManager
import org.krost.unidrive.xtra.XtraSymmetricKeyStore
import org.krost.unidrive.xtra.XtraTinkKeyStore
import picocli.CommandLine.Command
import picocli.CommandLine.Option
import picocli.CommandLine.Parameters
import picocli.CommandLine.ParentCommand
import java.nio.file.Files

@Command(
    name = "vault",
    description = ["Manage encrypted credential vault"],
    mixinStandardHelpOptions = true,
    subcommands = [
        VaultInitCommand::class,
        VaultEncryptCommand::class,
        VaultDecryptCommand::class,
        VaultChangePassphraseCommand::class,
        VaultForgetCommand::class,
        VaultXtraSetCommand::class,
        VaultXtraClearCommand::class,
        VaultSealCredentialsCommand::class,
        VaultInternxtPasswordSetCommand::class,
        VaultInternxtPasswordClearCommand::class,
    ],
)
class VaultCommand : Runnable {
    @ParentCommand
    lateinit var parent: Main

    override fun run() {
        println("Usage: unidrive vault <init|encrypt|decrypt|change-passphrase|forget|xtra-set|xtra-clear|seal-credentials|internxt-password-set|internxt-password-clear>")
    }
}

// ── vault init ───────────────────────────────────────────────────────────────

@Command(name = "init", description = ["Initialize a new credential vault"], mixinStandardHelpOptions = true)
class VaultInitCommand : java.util.concurrent.Callable<Int> {
    @ParentCommand
    lateinit var vaultCmd: VaultCommand

    // issue#796: a client can set up the vault without a console (issue#796); the
    // passphrase is never an argument.
    @Option(
        names = ["--passphrase-stdin"],
        description = [
            "Read the new vault passphrase from the first line of standard input instead of the " +
                "terminal (no confirmation line; no interactive terminal required)",
        ],
    )
    var passphraseStdin: Boolean = false

    @Option(names = ["--json"], description = ["Print the result (or the refusal, with a stable error token) as one JSON object; never prompts"])
    var json: Boolean = false

    override fun call(): Int {
        if (json) return vaultInitJson(vaultCmd.parent.configBaseDir(), passphraseStdin)
        val vault = Vault(vaultCmd.parent.configBaseDir().resolve("vault.enc"))
        if (vault.exists()) {
            System.err.println("Vault already exists. Use 'vault change-passphrase' to update.")
            System.exit(1)
        }

        val pass1 =
            if (passphraseStdin) {
                readPassphraseStdin("--passphrase-stdin")
            } else {
                val console = System.console()
                if (console == null) {
                    System.err.println("Error: interactive terminal required.")
                    System.exit(1)
                }
                val pass = console.readPassword("New vault passphrase (min ${Vault.MIN_PASSPHRASE_LENGTH} chars): ") ?: run {
                    System.err.println("Error: could not read passphrase.")
                    kotlin.system.exitProcess(1)
                }
                val confirmed = console.readPassword("Confirm passphrase: ") ?: run {
                    System.err.println("Error: could not read passphrase.")
                    kotlin.system.exitProcess(1)
                }
                if (!pass.contentEquals(confirmed)) {
                    System.err.println("Passphrases do not match.")
                    System.exit(1)
                }
                pass
            }

        if (pass1.size < Vault.MIN_PASSPHRASE_LENGTH) {
            System.err.println("Passphrase must be at least ${Vault.MIN_PASSPHRASE_LENGTH} characters.")
            System.exit(1)
        }

        // init's write, reported (#1386): a marker left by a deleted vault may not be removable.
        val outcome = vault.writeReporting(pass1, emptyMap())
        println("Vault initialized at ${vaultCmd.parent.configBaseDir().resolve("vault.enc")}")
        warnIfMarkerStale(outcome.markerStale)
        return 0
    }
}

// ── vault encrypt ────────────────────────────────────────────────────────────

@Command(name = "encrypt", description = ["Move config credentials into the vault"], mixinStandardHelpOptions = true)
class VaultEncryptCommand : java.util.concurrent.Callable<Int> {
    @ParentCommand
    lateinit var vaultCmd: VaultCommand

    // issue#796: the passphrase from standard input instead of the terminal; never an argument.
    @Option(
        names = ["--passphrase-stdin"],
        description = [
            "Read the vault passphrase from the first line of standard input instead of the " +
                "terminal (no interactive terminal required)",
        ],
    )
    var passphraseStdin: Boolean = false

    @Option(names = ["--json"], description = ["Print the result (or the refusal, with a stable error token) as one JSON object; never prompts"])
    var json: Boolean = false

    override fun call(): Int {
        val baseDir = vaultCmd.parent.configBaseDir()
        if (json) return vaultEncryptJson(baseDir, passphraseStdin) { vault, passphrase, onStale -> moveCredentials(baseDir, vault, passphrase, onStale) }
        val vault = Vault(baseDir.resolve("vault.enc"))
        if (!vault.exists()) {
            System.err.println("No vault found. Run 'unidrive vault init' first.")
            System.exit(1)
        }

        val passphrase =
            if (passphraseStdin) readPassphraseStdin("--passphrase-stdin") else readPassphrase("Vault passphrase: ")

        var stale = false
        when (val moved = moveCredentials(baseDir, vault, passphrase) { stale = true }) {
            null -> println("No config.toml found — nothing to encrypt.")
            0 -> println("No sensitive credentials found in config.toml.")
            else -> println("Encrypted credentials for $moved profile(s).")
        }
        warnIfMarkerStale(stale)
        return 0
    }

    // Moves the config secrets into [vault]: the number of profiles moved (0: none held a secret), null without a config.toml.
    private fun moveCredentials(
        baseDir: java.nio.file.Path,
        vault: Vault,
        passphrase: CharArray,
        onStaleMarker: () -> Unit,
    ): Int? {
        val configPath = baseDir.resolve("config.toml")
        return ConfigFileTransaction.withLock(configPath) {
            if (!Files.exists(configPath)) return@withLock null
            val mutableData = vault.read(passphrase).toMutableMap()
            val configLines = Files.readAllLines(configPath)
            val raw = SyncConfig.parseRaw(configLines.joinToString("\n"), configPath.toString())
            val vaultedCreds = mutableMapOf<String, Map<String, String>>()
            for ((profileName, rp) in raw.providers) {
                // issue#786: config secret fields are protected at rest; the vault stores the decoded value,
                // never the at-rest reference (which would be useless outside this machine/user).
                val creds = secretCreds(ConfigSecrets.decode(rp, profileName, configPath) ?: rp)
                if (creds.isNotEmpty()) {
                    mutableData[profileName] = (mutableData[profileName] ?: emptyMap()) + creds
                    vaultedCreds[profileName] = creds
                }
            }
            if (vaultedCreds.isEmpty()) return@withLock 0
            val filteredLines = filterVaultedLines(configLines, vaultedCreds)
            // A committed write whose stale marker stays is still the vault's copy: config.toml is cut all the same (#1386).
            if (vault.writeReporting(passphrase, mutableData).markerStale) onStaleMarker()
            ConfigFileTransaction.writeAtomically(configPath, filteredLines.joinToString("\n"))
            vaultedCreds.size
        }
    }

    /** The sensitive fields of a parsed provider profile that move into the vault. */
    private fun secretCreds(rp: org.krost.unidrive.sync.RawProvider): Map<String, String> {
        val creds = mutableMapOf<String, String>()
        extractIfPresent(rp.access_key_id, "access_key_id", creds)
        extractIfPresent(rp.secret_access_key, "secret_access_key", creds)
        extractIfPresent(rp.password, "password", creds)
        extractIfPresent(rp.client_id, "client_id", creds)
        extractIfPresent(rp.client_secret, "client_secret", creds)
        return creds
    }

    private fun extractIfPresent(
        value: String?,
        key: String,
        target: MutableMap<String, String>,
    ) {
        if (!value.isNullOrBlank()) target[key] = value
    }
}

/** The named sensitive field of a parsed provider profile; the vault filter's post-check reads it, and so does the locked-start check (issue#796). */
internal fun rawProviderSecret(
    profile: org.krost.unidrive.sync.RawProvider?,
    key: String,
): String? =
    when (key) {
        "access_key_id" -> profile?.access_key_id
        "secret_access_key" -> profile?.secret_access_key
        "password" -> profile?.password
        "client_id" -> profile?.client_id
        "client_secret" -> profile?.client_secret
        else -> null
    }

/**
 * The indices in [range] whose line sets [key]: leading whitespace and any spacing around the `=` (ktoml
 * accepts `key<TAB>=`), and only a whole bare key matches, not one that merely starts with the same characters.
 */
private fun linesSettingKey(
    configLines: List<String>,
    range: IntRange,
    key: String,
): List<Int> {
    val keyPattern = Regex("""^\s*${Regex.escape(key)}\s*=""")
    return range.filter { keyPattern.containsMatchIn(configLines[it]) }
}

/**
 * The config lines left after the vaulted credentials are cut out of their `[providers.<name>]` sections
 * (issue#83 C). Header and key shapes are the tolerant ones ktoml accepts — inner and trailing whitespace in
 * the header, a trailing comment, spacing around the `=` — so a secret is not left behind in a shape the
 * strict match used to miss; any header line closes the section before it. As the backstop, the filtered
 * lines are re-parsed and the function refuses (naming the profile and key, never the value) if ktoml still
 * reads a vaulted value out of them: what the parser still finds would win over the vault.
 */
internal fun filterVaultedLines(
    configLines: List<String>,
    vaulted: Map<String, Map<String, String>>,
): List<String> {
    val headerPattern = Regex("""^\s*\[([^\]]+)]\s*(?:#.*)?$""")
    val sectionRanges = mutableMapOf<String, IntRange>()
    var currentSection: String? = null
    var currentStart = -1
    for ((idx, line) in configLines.withIndex()) {
        val header = headerPattern.matchEntire(line)?.groupValues?.get(1)?.trim()
        if (header != null) {
            if (currentSection != null) {
                sectionRanges[currentSection] = currentStart until idx
            }
            currentSection = header
            currentStart = idx
        }
    }
    if (currentSection != null) {
        sectionRanges[currentSection] = currentStart until configLines.size
    }

    val linesToRemove = mutableSetOf<Int>()
    for ((profileName, creds) in vaulted) {
        // Scoped to this profile's section only.
        val range = sectionRanges["providers.$profileName"] ?: continue
        linesToRemove += creds.keys.flatMap { key -> linesSettingKey(configLines, range, key) }
    }

    val filteredLines = configLines.filterIndexed { idx, _ -> idx !in linesToRemove }
    val remaining = SyncConfig.parseRaw(filteredLines.joinToString("\n"))
    val leftBehind =
        vaulted.flatMapTo(mutableListOf()) { (profileName, creds) ->
            val profile = remaining.providers[profileName]
            creds.keys.filter { rawProviderSecret(profile, it) != null }.map { "$profileName.$it" }
        }
    check(leftBehind.isEmpty()) {
        "vault encrypt would leave ${leftBehind.joinToString()} as plaintext in config.toml; " +
            "nothing was written — the config uses a key or section shape this command cannot cut, please report it"
    }
    return filteredLines
}

// ── vault decrypt ────────────────────────────────────────────────────────────

@Command(name = "decrypt", description = ["Restore credentials from vault to config.toml"], mixinStandardHelpOptions = true)
class VaultDecryptCommand : java.util.concurrent.Callable<Int> {
    @ParentCommand
    lateinit var vaultCmd: VaultCommand

    @Option(
        names = ["--passphrase-stdin"],
        description = [
            "Read the vault passphrase from the first line of standard input instead of the " +
                "terminal (no interactive terminal required)",
        ],
    )
    var passphraseStdin: Boolean = false

    @Option(names = ["--json"], description = ["Print the result (or the refusal, with a stable error token) as one JSON object; never prompts"])
    var json: Boolean = false

    override fun call(): Int {
        val baseDir = vaultCmd.parent.configBaseDir()
        if (json) return vaultDecryptJson(baseDir, passphraseStdin)
        val vault = Vault(baseDir.resolve("vault.enc"))
        if (!vault.exists()) {
            System.err.println("No vault found.")
            System.exit(1)
        }

        val passphrase =
            if (passphraseStdin) readPassphraseStdin("--passphrase-stdin") else readPassphrase("Vault passphrase: ")
        val report = decryptVaultReport(baseDir, passphrase) { System.err.println("Warning: $it") }
        println(report.message)
        warnIfMarkerStale(report.staleMarker)
        return 0
    }
}

/**
 * `vault decrypt` past the passphrase: restores the vault of [baseDir] into its config.toml; returns the line to print.
 * An entry whose profile is no longer configured (#749 finding 7: a `profile remove` that found the vault locked) has no
 * section to go back into: it is skipped with one [warn] naming `vault forget`, and stays in the vault, which is then
 * rewritten with only those entries instead of deleted.
 */
internal fun decryptVault(
    baseDir: java.nio.file.Path,
    passphrase: CharArray,
    warn: (String) -> Unit,
): String = decryptVaultReport(baseDir, passphrase, warn).message

/**
 * What `vault decrypt` did: the line to print, how many profiles went back into config.toml, the profiles left in the
 * vault with no config section, and whether the rewritten vault left a stale sealing marker (#1386).
 */
internal class DecryptReport(
    val message: String,
    val restoredProfiles: Int,
    val orphans: List<String>,
    val staleMarker: Boolean = false,
)

internal fun decryptVaultReport(
    baseDir: java.nio.file.Path,
    passphrase: CharArray,
    warn: (String) -> Unit,
): DecryptReport {
    val vault = Vault(baseDir.resolve("vault.enc"))
    val configPath = baseDir.resolve("config.toml")
    var restoredProfiles = 0
    var orphanNames = emptyList<String>()
    var stale = false
    val message = ConfigFileTransaction.withLock(configPath) {
        // #1038: read under the lock, so what is written back below is not an older generation of the vault.
        val all = vault.read(passphrase)
        // Reserved entries are no profile's: they have no config section to go back into and stay in the vault
        // (the X-tra passphrase, issue#796; the credential seal key, #797). A seal key that is switched off is a leftover
        // like any other once no credentials file is sealed under it.
        val sealEnabled = all[CREDENTIAL_SEAL_SECTION]?.get("enabled") == "true"
        val sealKept = all[CREDENTIAL_SEAL_SECTION] != null && (sealEnabled || anyCredentialsSealed(baseDir))
        val reserved = all.filterKeys { isReservedVaultSection(it) && (it != CREDENTIAL_SEAL_SECTION || sealKept) }
        val data = all.filterKeys { !isReservedVaultSection(it) }
        val sealWhy = if (sealKept && !sealEnabled) " (sealing is off, but a credentials file or config.toml field is still sealed under it)" else ""
        val keeps =
            listOfNotNull(
                if (CREDENTIAL_SEAL_SECTION in reserved) "the credential seal key$sealWhy" else null,
                if (XTRA_VAULT_ENTRY in reserved) "the X-tra passphrase (drop it with `unidrive vault xtra-clear`)" else null,
                if (reserved.keys.any { it.startsWith(INTERNXT_PASSWORD_SECTION_PREFIX) }) {
                    "the Internxt password (drop it with `unidrive vault internxt-password-clear`)"
                } else {
                    null
                },
            ).joinToString(" and ")
        if (data.isEmpty()) {
            if (reserved.isEmpty()) {
                vault.delete()
                return@withLock "Vault is empty — nothing to restore."
            }
            if (reserved.keys == setOf(XTRA_VAULT_ENTRY)) {
                return@withLock "The vault holds only the X-tra passphrase, which stays in it; drop it with `unidrive vault xtra-clear`, then decrypt again."
            }
            return@withLock "Nothing to restore; the vault keeps only $keeps."
        }
        val configContent = if (Files.exists(configPath)) Files.readString(configPath) else "[general]\n"
        val configured = SyncConfig.parseRaw(configContent, configPath.toString()).providers.keys
        val restorable = data.filterKeys { it in configured }
        val orphans = data - restorable.keys
        restoredProfiles = restorable.size
        orphanNames = orphans.keys.toList()
        for (name in orphans.keys) {
            warn("the vault entry of profile '$name' has no config section and was not restored; drop it with `unidrive vault forget $name`")
        }
        if (restorable.isNotEmpty()) {
            ConfigFileTransaction.writeAtomically(configPath, restoreVaultCredentials(configContent, restorable))
        }
        val kept = orphans + reserved
        if (kept.isEmpty()) {
            vault.delete()
            "Credentials restored to config.toml. Vault deleted."
        } else if (orphans.isEmpty()) {
            stale = vault.writeReporting(passphrase, kept).markerStale
            "Credentials restored to config.toml; the vault keeps only $keeps."
        } else {
            stale = vault.writeReporting(passphrase, kept).markerStale
            "Credentials of ${restorable.size} profile(s) restored to config.toml; the vault keeps ${orphans.size} orphan entry(ies)" +
                (if (reserved.isEmpty()) "." else " and $keeps.")
        }
    }
    return DecryptReport(message, restoredProfiles, orphanNames, stale)
}

internal fun restoreVaultCredentials(configContent: String, data: Map<String, Map<String, String>>): String {
    val lines = configContent.lines().toMutableList()
    for ((profileName, creds) in data) {
        val sectionHeader = "[providers.$profileName]"
        val sectionIdx = lines.indexOfFirst { it.trim().substringBefore('#').trim() == sectionHeader }
        require(sectionIdx >= 0) { "Cannot restore vault: config has no $sectionHeader section; vault kept." }
        require(creds.keys.all { it in Vault.SENSITIVE_FIELDS }) { "Cannot restore unknown vault fields; vault kept." }

        // Find insertion point: after last key in section, before next section
        var insertIdx = sectionIdx + 1
        while (insertIdx < lines.size) {
            val trimmed = lines[insertIdx].trim()
            if (trimmed.startsWith("[") && trimmed != sectionHeader) break
            insertIdx++
        }
        // Insert before the blank line preceding next section
        if (insertIdx > 0 && lines[insertIdx - 1].isBlank()) insertIdx--

        val credLines = creds.entries.map { (k, v) -> "$k = \"${escapeTomlValue(v)}\"" }
        lines.addAll(insertIdx, credLines)
    }

    val restored = lines.joinToString("\n")
    val parsed = SyncConfig.parseRaw(restored)
    for ((name, creds) in data) {
        val profile = requireNotNull(parsed.providers[name]) { "Cannot restore vault profile; vault kept." }
        val values = mapOf(
            "access_key_id" to profile.access_key_id,
            "secret_access_key" to profile.secret_access_key,
            "password" to profile.password,
            "client_id" to profile.client_id,
            "client_secret" to profile.client_secret,
        )
        require(creds.all { (key, value) -> values[key] == value }) {
            "Cannot verify restored credentials; vault kept."
        }
    }
    return restored
}

// ── vault change-passphrase ──────────────────────────────────────────────────

@Command(name = "change-passphrase", description = ["Change the vault passphrase"], mixinStandardHelpOptions = true)
class VaultChangePassphraseCommand : java.util.concurrent.Callable<Int> {
    @ParentCommand
    lateinit var vaultCmd: VaultCommand

    // issue#796: a client can re-key the vault without a console (issue#796); the
    // passphrases are never arguments.
    @Option(
        names = ["--passphrase-stdin"],
        description = [
            "Read the current vault passphrase from the first line of standard input instead of " +
                "the terminal (no interactive terminal required)",
        ],
    )
    var passphraseStdin: Boolean = false

    @Option(
        names = ["--new-passphrase-stdin"],
        description = [
            "Read the new vault passphrase from the first line of standard input instead of the " +
                "terminal (no confirmation line; no interactive terminal required)",
        ],
    )
    var newPassphraseStdin: Boolean = false

    @Option(names = ["--json"], description = ["Print the result (or the refusal, with a stable error token) as one JSON object; never prompts for a passphrase on the terminal (with [general] require_presence set, an OS presence prompt can still appear)"])
    var json: Boolean = false

    override fun call(): Int {
        if (json) {
            return vaultChangePassphraseJson(vaultCmd.parent.configBaseDir(), { vaultCmd.parent.resolveCurrentProfile().name }, passphraseStdin, newPassphraseStdin)
        }
        val vault = Vault(vaultCmd.parent.configBaseDir().resolve("vault.enc"))
        if (!vault.exists()) {
            System.err.println("No vault found. Run 'unidrive vault init' first.")
            System.exit(1)
        }

        return vaultChangePassphraseConsole(
            vault,
            vaultCmd.parent.configBaseDir(),
            { vaultCmd.parent.resolveCurrentProfile().name },
            readOld = { if (passphraseStdin) readPassphraseStdin("--passphrase-stdin") else readPassphrase("Current passphrase: ") },
            readNew = { if (newPassphraseStdin) readPassphraseStdin("--new-passphrase-stdin") else readNewPassphraseFromConsole() },
        )
    }
}

/**
 * The re-key of the console form once the vault is open: the current passphrase is checked before [readNew] prompts
 * (#1325), then the length floor, the presence proof and the locked write (#1038). The reads are lambdas so a test
 * can hand in arrays it keeps references to; both passphrases are zeroed once the write answered — on the success
 * path and on every failure path (#1322), as the `--json` core zeroes them.
 */
internal fun vaultChangePassphraseConsole(
    vault: Vault,
    configDir: java.nio.file.Path,
    profile: () -> String,
    readOld: () -> CharArray,
    readNew: () -> CharArray,
): Int {
    val oldPass = readOld()
    var newPass: CharArray? = null
    try {
        // Checks the current passphrase before the prompts; the contents re-keyed are read again under the lock below.
        vault.read(oldPass)
        val newPass1 = readNew()
        newPass = newPass1
        if (newPass1.size < Vault.MIN_PASSPHRASE_LENGTH) {
            System.err.println("Passphrase must be at least ${Vault.MIN_PASSPHRASE_LENGTH} characters.")
            System.exit(1)
        }

        // #1325: re-keying the vault is destructive; the proof is asked once both passphrases are in, before the write.
        requireVaultRekeyProof(configDir, profile)

        // #1038: the vault writers serialize on the config lock; a write made while the prompts waited is kept.
        val outcome =
            ConfigFileTransaction.withLock(configDir.resolve("config.toml")) {
                vault.writeReporting(newPass1, vault.read(oldPass))
            }
        println("Vault passphrase changed.")
        // Committed with a warning: the exit status stays 0, because the new passphrase is the one that opens the vault.
        if (outcome is org.krost.unidrive.sync.VaultWriteOutcome.CommittedMarkerStale) System.err.println("Warning: $STALE_MARKER_WARNING.")
        return 0
    } finally {
        oldPass.fill('\u0000')
        newPass?.fill('\u0000')
    }
}

// The new passphrase's console prompts (with the confirmation line); the stdin path is [readPassphraseStdin].
// [prompt] is a parameter so a test can hand in arrays it keeps references to. The confirmation copy's only use
// is the comparison, and it is zeroed once the comparison answered — also on a mismatch (#1322, review round);
// the entered copy stays the caller's to zero (the re-key core's finally).
internal fun readNewPassphraseFromConsole(prompt: (String) -> CharArray? = ::consoleReadPassword): CharArray {
    val pass = prompt("New passphrase (min ${Vault.MIN_PASSPHRASE_LENGTH} chars): ") ?: run {
        System.err.println("Error: could not read passphrase.")
        kotlin.system.exitProcess(1)
    }
    val confirmed = prompt("Confirm new passphrase: ") ?: run {
        System.err.println("Error: could not read passphrase.")
        kotlin.system.exitProcess(1)
    }
    val matches = pass.contentEquals(confirmed)
    confirmed.fill('\u0000')
    if (!matches) {
        System.err.println("Passphrases do not match.")
        System.exit(1)
    }
    return pass
}

// The console's password read; a JVM without a console is refused before any prompt.
internal fun consoleReadPassword(prompt: String): CharArray? {
    val console = System.console()
    if (console == null) {
        System.err.println("Error: interactive terminal required.")
        System.exit(1)
    }
    return console.readPassword(prompt)
}

// ── vault forget ─────────────────────────────────────────────────────────────

@Command(
    name = "forget",
    description = ["Drop the vault entry of a profile that is no longer configured (one `profile remove` could not drop)"],
    mixinStandardHelpOptions = true,
)
class VaultForgetCommand : java.util.concurrent.Callable<Int> {
    @ParentCommand
    lateinit var vaultCmd: VaultCommand

    @Parameters(index = "0", description = ["Profile whose vault entry is dropped"])
    lateinit var profile: String

    @Option(
        names = ["--passphrase-stdin"],
        description = [
            "Read the vault passphrase from the first line of standard input instead of the " +
                "terminal (no interactive terminal required)",
        ],
    )
    var passphraseStdin: Boolean = false

    @Option(names = ["--json"], description = ["Print the result (or the refusal, with a stable error token) as one JSON object; never prompts"])
    var json: Boolean = false

    override fun call(): Int {
        val baseDir = vaultCmd.parent.configBaseDir()
        if (json) return vaultForgetJson(baseDir, profile, passphraseStdin)
        val vault = Vault(baseDir.resolve("vault.enc"))
        if (!vault.exists()) {
            System.err.println("No vault found.")
            return 1
        }
        if (isReservedVaultSection(profile)) {
            System.err.println(
                "'$profile' is a reserved vault entry, not a profile: the X-tra passphrase goes with 'unidrive vault xtra-clear', " +
                    "and the credential seal key stays while sealed files may need it.",
            )
            return 1
        }
        val configPath = baseDir.resolve("config.toml")
        val passphrase =
            if (passphraseStdin) readPassphraseStdin("--passphrase-stdin") else readPassphrase("Vault passphrase: ")
        var stale = false
        val dropped =
            ConfigFileTransaction.withLock(configPath) {
                // The entry of a configured profile is the only copy of its credentials: never dropped here.
                if (Files.exists(configPath) &&
                    profile in SyncConfig.parseRaw(Files.readString(configPath), configPath.toString()).providers
                ) {
                    null
                } else {
                    forgetVaultEntry(vault, passphrase, profile) { stale = true }
                }
            }
        when (dropped) {
            null -> {
                System.err.println("Profile '$profile' is still configured; remove it with 'unidrive profile remove $profile'.")
                return 1
            }
            true -> println("Dropped the vault entry of profile '$profile'.")
            false -> println("The vault holds no entry for profile '$profile'.")
        }
        warnIfMarkerStale(stale)
        return 0
    }
}

/**
 * Drops [name]'s entry from [vault]; true when there was one. The other entries are written back unchanged. A write
 * that committed but left the stale sealing marker calls [onStaleMarker] (#1386).
 */
internal fun forgetVaultEntry(
    vault: Vault,
    passphrase: CharArray,
    name: String,
    onStaleMarker: () -> Unit = {},
): Boolean {
    val data = vault.read(passphrase)
    // The seal key is never dropped here; the X-tra entry is, by `vault xtra-clear` (the `vault forget` command refuses both).
    if (name == CREDENTIAL_SEAL_SECTION) return false
    // A profile's entry goes with its vaulted Internxt sign-in (#861), also when that is all the vault holds for it.
    val names = if (isReservedVaultSection(name)) setOf(name) else setOf(name, internxtPasswordSection(name))
    if (names.none { it in data }) return false
    if (vault.writeReporting(passphrase, data - names).markerStale) onStaleMarker()
    return true
}

// ── vault xtra-set / xtra-clear ──────────────────────────────────────────────

@Command(
    name = "xtra-set",
    description = ["Store the X-tra passphrase in the vault, so vault.unlock releases it to a daemon with no other source"],
    mixinStandardHelpOptions = true,
)
class VaultXtraSetCommand : java.util.concurrent.Callable<Int> {
    @ParentCommand
    lateinit var vaultCmd: VaultCommand

    @Option(
        names = ["--passphrase-stdin"],
        description = [
            "Read the vault passphrase from the first line of standard input instead of the " +
                "terminal (no interactive terminal required)",
        ],
    )
    var passphraseStdin: Boolean = false

    @Option(
        names = ["--xtra-passphrase-stdin"],
        description = [
            "Read the X-tra passphrase from the next line of standard input (after the vault passphrase " +
                "when --passphrase-stdin is given) instead of the terminal; no confirmation line",
        ],
    )
    var xtraPassphraseStdin: Boolean = false

    @Option(names = ["--json"], description = ["Print the result (or the refusal, with a stable error token) as one JSON object; never prompts"])
    var json: Boolean = false

    override fun call(): Int {
        val configDir = vaultCmd.parent.configBaseDir()
        if (json) return xtraSetJson(configDir, passphraseStdin, xtraPassphraseStdin)
        val vault = Vault(configDir.resolve("vault.enc"))
        if (!vault.exists()) {
            System.err.println("No vault found. Run 'unidrive vault init' first.")
            return 1
        }
        val vaultPass =
            if (passphraseStdin) readPassphraseStdin("--passphrase-stdin") else readPassphrase("Vault passphrase: ")
        val xtraPass =
            if (xtraPassphraseStdin) {
                readPassphraseStdin("--xtra-passphrase-stdin")
            } else {
                val console = System.console()
                if (console == null) {
                    System.err.println("Error: interactive terminal required.")
                    System.exit(1)
                }
                val pass = console.readPassword("X-tra passphrase: ") ?: run {
                    System.err.println("Error: could not read passphrase.")
                    kotlin.system.exitProcess(1)
                }
                val confirmed = console.readPassword("Confirm X-tra passphrase: ") ?: run {
                    System.err.println("Error: could not read passphrase.")
                    kotlin.system.exitProcess(1)
                }
                if (!pass.contentEquals(confirmed)) {
                    System.err.println("Passphrases do not match.")
                    System.exit(1)
                }
                pass
            }
        // The vault answers ahead of the helper and the console, so a wrong value would shadow a correct one:
        // prove it against the key files the daemon will load with it before it is stored.
        val present = XtraAlgorithm.entries.filter { Files.exists(configDir.resolve(it.keyFileName)) }
        val opening = present.filter { xtraKeyFileOpens(it, configDir, xtraPass) }
        if (present.isNotEmpty() && opening.isEmpty()) {
            System.err.println("Error: the passphrase opens none of ${present.joinToString { it.keyFileName }}; nothing was stored.")
            xtraPass.fill('\u0000')
            return 1
        }
        val configPath = configDir.resolve("config.toml")
        val outcome =
            ConfigFileTransaction.withLock(configPath) {
                vault.writeReporting(vaultPass, setVaultXtraPassphrase(vault.read(vaultPass), String(xtraPass)))
            }
        xtraPass.fill('\u0000')
        println("Stored the X-tra passphrase in the vault.")
        (present - opening.toSet()).forEach {
            println("Note: ${it.keyFileName} is not under this passphrase (all X-tra key files share one); change it: ${it.changePassphraseCommand}")
        }
        println("A running daemon keeps its in-memory vault data until its next vault.unlock or a restart.")
        warnIfMarkerStale(outcome.markerStale)
        return 0
    }
}

@Command(
    name = "xtra-clear",
    description = ["Drop the X-tra passphrase from the vault"],
    mixinStandardHelpOptions = true,
)
class VaultXtraClearCommand : java.util.concurrent.Callable<Int> {
    @ParentCommand
    lateinit var vaultCmd: VaultCommand

    @Option(
        names = ["--passphrase-stdin"],
        description = [
            "Read the vault passphrase from the first line of standard input instead of the " +
                "terminal (no interactive terminal required)",
        ],
    )
    var passphraseStdin: Boolean = false

    @Option(names = ["--json"], description = ["Print the result (or the refusal, with a stable error token) as one JSON object; never prompts"])
    var json: Boolean = false

    override fun call(): Int {
        val baseDir = vaultCmd.parent.configBaseDir()
        if (json) return xtraClearJson(baseDir, passphraseStdin)
        val vault = Vault(baseDir.resolve("vault.enc"))
        if (!vault.exists()) {
            System.err.println("No vault found.")
            return 1
        }
        val passphrase =
            if (passphraseStdin) readPassphraseStdin("--passphrase-stdin") else readPassphrase("Vault passphrase: ")
        var stale = false
        val dropped =
            ConfigFileTransaction.withLock(baseDir.resolve("config.toml")) {
                forgetVaultEntry(vault, passphrase, XTRA_VAULT_ENTRY) { stale = true }
            }
        println(if (dropped) "Dropped the X-tra passphrase from the vault." else "The vault holds no X-tra passphrase.")
        println("A running daemon keeps its in-memory vault data until its next vault.unlock or a restart.")
        warnIfMarkerStale(stale)
        return 0
    }
}

/** Whether [passphrase] opens [algorithm]'s key file in [configDir]; true when the file does not exist. */
internal fun xtraKeyFileOpens(
    algorithm: XtraAlgorithm,
    configDir: java.nio.file.Path,
    passphrase: CharArray,
): Boolean {
    val keyPath = configDir.resolve(algorithm.keyFileName)
    if (!Files.exists(keyPath)) return true
    return when (algorithm) {
        XtraAlgorithm.AES_GCM_SYM -> XtraSymmetricKeyStore(keyPath).opens(passphrase)
        XtraAlgorithm.AES_GCM -> runCatching { XtraKeyManager(keyPath).load(passphrase) }.isSuccess
        XtraAlgorithm.AGE_V1 -> XtraAgeKeyStore(keyPath).opens(passphrase)
        XtraAlgorithm.TINK_AES_GCM -> XtraTinkKeyStore(keyPath).opens(passphrase)
    }
}

/** [data] with the X-tra passphrase set to [passphrase] (an empty one is refused); the other entries are unchanged. */
internal fun setVaultXtraPassphrase(
    data: Map<String, Map<String, String>>,
    passphrase: String,
): Map<String, Map<String, String>> {
    require(passphrase.isNotEmpty()) { "the X-tra passphrase must not be empty" }
    return data + (XTRA_VAULT_ENTRY to mapOf(XTRA_VAULT_FIELD to passphrase))
}

// ── vault seal-credentials ───────────────────────────────────────────────────

/**
 * gkrost/unidrive-cli#797 (P3): turns the vault-key seal of the credential files on or off (the Internxt mnemonic in
 * credentials.json, the OneDrive and Dropbox OAuth tokens in token.json, and their pending sign-ins). `on`
 * creates the seal key in the vault on first use; `off` keeps it, so files sealed earlier can still be read. Each
 * file is re-sealed (or, after `off`, rewritten platform-only) by this command (#1016), except a profile a running
 * daemon holds, which is reported pending.
 */
@Command(
    name = "seal-credentials",
    description = ["Seal the credential files under a key kept in the vault (on), or keep only the platform protection (off)"],
    mixinStandardHelpOptions = true,
)
class VaultSealCredentialsCommand : java.util.concurrent.Callable<Int> {
    @ParentCommand
    lateinit var vaultCmd: VaultCommand

    @Parameters(index = "0", paramLabel = "on|off", description = ["on or off"])
    lateinit var state: String

    @Option(
        names = ["--passphrase-stdin"],
        description = [
            "Read the vault passphrase from the first line of standard input instead of the " +
                "terminal (no interactive terminal required)",
        ],
    )
    var passphraseStdin: Boolean = false

    @Option(names = ["--json"], description = ["Print the result (or the refusal, with a stable error token) as one JSON object; never prompts"])
    var json: Boolean = false

    override fun call(): Int {
        if (json) return vaultSealCredentialsJson(vaultCmd.parent.configBaseDir(), state, passphraseStdin)
        val enabled =
            when (state) {
                "on" -> true
                "off" -> false
                else -> {
                    System.err.println("Error: expected on or off, got '$state'.")
                    return 2
                }
            }
        val baseDir = vaultCmd.parent.configBaseDir()
        val vault = Vault(baseDir.resolve("vault.enc"))
        if (!vault.exists()) {
            System.err.println("No vault found. Run 'unidrive vault init' first.")
            return 1
        }
        val passphrase =
            if (passphraseStdin) readPassphraseStdin("--passphrase-stdin") else readPassphrase("Vault passphrase: ")
        // The vault writers serialize on the config lock (vault encrypt / decrypt / forget).
        // writeReporting (#1386): a stale marker that cannot be removed is a warning after the report, not a failure.
        val (written, outcome) =
            ConfigFileTransaction.withLock(baseDir.resolve("config.toml")) {
                withCredentialSeal(vault.read(passphrase), enabled).let { it to vault.writeReporting(passphrase, it) }
            }
        val report = migrateUnderVaultPolicy(baseDir, written)
        println(
            if (enabled) {
                "Credential sealing is on: each credential file (Internxt credentials.json, OneDrive and Dropbox token.json) " +
                    "is sealed now, per profile below. " +
                    "A profile with a running daemon stays pending until its daemon's next vault.unlock or restart; run the command again after it stops."
            } else {
                "Credential sealing is off: sealed credentials are rewritten with the platform protection only " +
                    "now, per profile below. A profile with a running daemon stays pending until its daemon's next vault.unlock or restart; run the command again after it stops."
            },
        )
        report.humanLines().forEach(::println)
        if (outcome is org.krost.unidrive.sync.VaultWriteOutcome.CommittedMarkerStale) System.err.println("Warning: $SEAL_STALE_MARKER_WARNING.")
        return 0
    }
}

// ── Shared helpers ───────────────────────────────────────────────────────────

internal fun readPassphrase(prompt: String): CharArray {
    val console = System.console()
    if (console == null) {
        System.err.println("Error: interactive terminal required.")
        System.exit(1)
    }
    return console!!.readPassword(prompt) ?: run {
        System.err.println("Error: could not read passphrase.")
        kotlin.system.exitProcess(1)
    }
}

/**
 * The first line of standard input, read byte by byte so nothing past the line terminator is
 * consumed (the same shape `auth login --password-stdin` reads). Empty input is a refusal naming
 * the flag, never a blank passphrase.
 */
internal fun readPassphraseStdin(
    flag: String,
    json: Boolean = false,
): CharArray {
    val bytes = java.io.ByteArrayOutputStream()
    while (true) {
        val b = System.`in`.read()
        if (b < 0 || b == '\n'.code) break
        bytes.write(b)
    }
    val line = bytes.toString(Charsets.UTF_8).removeSuffix("\r")
    if (line.isEmpty()) {
        if (json) throw LifecycleError("empty_passphrase", "$flag was given but standard input held no passphrase", exitCode = 78)
        System.err.println("Error: $flag was given but standard input held no passphrase.")
        kotlin.system.exitProcess(1)
    }
    return line.toCharArray()
}

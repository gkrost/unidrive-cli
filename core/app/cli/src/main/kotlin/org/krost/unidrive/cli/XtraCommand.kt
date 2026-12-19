package org.krost.unidrive.cli

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.krost.unidrive.sync.ProfileKeyEdit
import org.krost.unidrive.sync.SyncConfig
import org.krost.unidrive.sync.editProfileKey
import org.krost.unidrive.xtra.XtraAgeKeyStore
import org.krost.unidrive.xtra.XtraKeyManager
import org.krost.unidrive.xtra.XtraSymmetricKeyStore
import org.krost.unidrive.xtra.XtraTinkKeyStore
import org.krost.unidrive.xtra.createOwnerOnlyExclusively
import picocli.CommandLine.Command
import picocli.CommandLine.Option
import picocli.CommandLine.ParentCommand
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.Callable

/**
 * Key management of the X-tra layer (client-side encryption of a profile's file content, config key
 * `xtra_encryption`). One key per installation and algorithm, beside config.toml: `init` creates the symmetric
 * aes-gcm-sym master key (`--algorithm aes-gcm` the older RSA pair); export it to a second machine with `export-key`
 * and `import-key`; a lost key loses the encrypted content — nothing else can decrypt it. The `-age` verbs do the
 * same for the age-v1 algorithm's identity (`xtra_algorithm = "age-v1"`, file `xtra-age.key`), whose recovery story
 * is stronger: the export is the standard age identity, so `age -d -i <identity-file>` decrypts the age file that
 * begins after the stored object's 266-byte XTRA header, not the raw object.
 */
@Command(
    name = "xtra",
    description = ["Manage X-tra client-side encryption (the key of profiles with xtra_encryption = true)"],
    mixinStandardHelpOptions = true,
    subcommands = [
        XtraInitCommand::class,
        XtraExportCommand::class,
        XtraImportCommand::class,
        XtraChangePassphraseCommand::class,
        XtraInitAgeCommand::class,
        XtraExportAgeCommand::class,
        XtraImportAgeCommand::class,
        XtraChangePassphraseAgeCommand::class,
        XtraInitTinkCommand::class,
        XtraChangePassphraseTinkCommand::class,
        XtraNameDisclaimerCommand::class,
    ],
)
class XtraCommand : Runnable {
    @ParentCommand
    lateinit var parent: Main

    override fun run() {
        println("Usage: unidrive xtra <init [--algorithm aes-gcm-sym|aes-gcm]|export-key|import-key|change-passphrase|init-age|export-age|import-age|change-passphrase-age|init-tink|change-passphrase-tink|name-disclaimer>")
    }
}

// ── The two key files the generic verbs manage ───────────────────────────────

/**
 * `init`, `export-key`, `import-key` and `change-passphrase` manage the key file of [XtraAlgorithm.AES_GCM_SYM] (the
 * symmetric master key, what `init` creates when no `--algorithm` is named) or of [XtraAlgorithm.AES_GCM] (the RSA
 * pair). Without `--algorithm`, `init` creates the symmetric key and the other three take xtra.key where it exists
 * ([XtraAlgorithm.keyVerbDefault]), so the commands an installation used before the symmetric default still act on
 * its RSA key file. age-v1 and tink-aes-gcm keep their own verbs.
 */
internal fun keyVerbAlgorithm(
    option: String?,
    fallback: XtraAlgorithm,
): XtraAlgorithm? {
    if (option == null) return fallback
    val named = XtraAlgorithm.named(option.trim().lowercase())
    if (named == XtraAlgorithm.AES_GCM_SYM || named == XtraAlgorithm.AES_GCM) return named
    System.err.println(
        "--algorithm takes aes-gcm-sym or aes-gcm, got '$option' (age-v1 and tink-aes-gcm have their own verbs: init-age, init-tink).",
    )
    return null
}

/** One line naming the algorithm of a key file, and whether it holds against a quantum attacker. */
internal fun algorithmLine(algorithm: XtraAlgorithm): String =
    when (algorithm) {
        XtraAlgorithm.AES_GCM_SYM ->
            "Algorithm: aes-gcm-sym (symmetric: passphrase -> PBKDF2 -> AES-256-GCM master key -> AES-256-GCM file keys; quantum-resistant)"
        XtraAlgorithm.AES_GCM -> "Algorithm: aes-gcm (file keys wrapped with RSA-2048; not quantum-resistant)"
        else -> "Algorithm: ${algorithm.configName}" + if (algorithm.quantumResistant) " (quantum-resistant)" else " (not quantum-resistant)"
    }

/** Loads [keyPath] as [algorithm]'s key file under [passphrase]; throws on a wrong passphrase or a file that is not one. */
internal fun loadKeyFile(
    algorithm: XtraAlgorithm,
    keyPath: java.nio.file.Path,
    passphrase: CharArray,
) {
    when (algorithm) {
        XtraAlgorithm.AES_GCM_SYM -> XtraSymmetricKeyStore(keyPath).load(passphrase)
        else -> XtraKeyManager(keyPath).load(passphrase)
    }
}

private fun readConfig(configPath: java.nio.file.Path): Pair<String, org.krost.unidrive.sync.RawSyncConfig>? {
    if (!Files.exists(configPath)) return null
    val text = Files.readString(configPath)
    return runCatching { text to SyncConfig.parseRaw(text, configPath.toString()) }.getOrNull()
}

/**
 * The profile `xtra init` acts on, resolved before any key is made. Without `-p`: `[general] default_profile`, else the
 * only profile, else none (the key is the installation's, so `init` still makes it). With `-p`, the rules of the other
 * commands ([Main.resolveCurrentProfile]): the profile of that exact name, else the one profile of that provider type
 * (case-insensitive), and nothing else. An explicit selector that names no profile, or several of one type, is refused
 * with [IllegalArgumentException]; it is never replaced by another profile. (Where [Main.resolveCurrentProfile] takes a
 * lowercase type name with no section of its own as a section-less profile, there is nothing to name an algorithm on, so
 * the one section of that type is the answer here.)
 */
internal fun resolveInitProfile(
    configDir: java.nio.file.Path,
    selector: String?,
): String? {
    val raw = readConfig(configDir.resolve("config.toml"))?.second
    if (selector == null) {
        if (raw == null) return null
        return runCatching { SyncConfig.resolveDefaultProfile(raw) }.getOrNull()?.takeIf { it in raw.providers }
    }
    require(raw != null && raw.providers.isNotEmpty()) {
        "-p '$selector' names no profile: ${configDir.resolve("config.toml")} is missing, unreadable or has no profile."
    }
    if (selector in raw.providers) return selector
    val ofType = profilesOfType(selector, raw)
    require(ofType.isNotEmpty()) { "Unknown profile: $selector. Configured profiles: ${raw.providers.keys.joinToString(", ")}." }
    require(ofType.size == 1) { "-p '$selector' matches several profiles of that type (${ofType.joinToString(", ")}); name one of them." }
    System.err.println("Using profile '${ofType.single()}' (matched by type '$selector')")
    return ofType.single()
}

/** The guarded command that names [algorithm] on [profile]: `--force` where the profile has sync state, as `profile set` asks. */
private fun nameAlgorithmCommand(
    configDir: java.nio.file.Path,
    profile: String,
    algorithm: XtraAlgorithm,
): String =
    "unidrive profile set $profile xtra_algorithm ${algorithm.configName}" +
        if (ProfileSettings.hasSyncState(configDir.resolve(profile))) " --force" else ""

/**
 * Owner decision (#1006): `xtra init` writes the algorithm it created a key for into [profile]'s section (the one
 * [resolveInitProfile] chose), so the profile names its algorithm explicitly. It does not where the profile already names
 * one or already runs encrypted (an unset encrypted profile is aes-gcm and stays it), nor where it has sync state and the
 * algorithm would change what it reads as: the files it stored were sealed with what it reads as now, so that change
 * stays the explicit, guarded `profile set ... --force`. The line returned says what happened, null when there is nothing
 * to say (no profile, no config).
 */
internal fun pinProfileAlgorithm(
    configDir: java.nio.file.Path,
    profile: String?,
    algorithm: XtraAlgorithm,
): String? {
    if (profile == null) return null
    val configPath = configDir.resolve("config.toml")
    if (!Files.exists(configPath)) return null
    return ConfigFileTransaction.withLock(configPath) {
        val (text, raw) = readConfig(configPath) ?: return@withLock null
        val rp = raw.providers[profile] ?: return@withLock null
        val effective = ProfileSettings.effectiveXtraAlgorithm(rp)
        val command = nameAlgorithmCommand(configDir, profile, algorithm)
        if (rp.xtra_encryption == true || ProfileSettings.storedXtraAlgorithm(rp) != null) {
            return@withLock "Note: profile '$profile' keeps its algorithm ($effective); to write its new files with this key: $command"
        }
        if (effective != algorithm.configName && ProfileSettings.hasSyncState(configDir.resolve(profile))) {
            return@withLock "Note: profile '$profile' has sync state and reads as $effective, which its stored files may be sealed with; " +
                "xtra_algorithm was not written. To name ${algorithm.configName} anyway: $command"
        }
        val line = "${ProfileSettings.XTRA_ALGORITHM} = \"${algorithm.configName}\""
        val edited = (editProfileKey(text, profile, ProfileSettings.XTRA_ALGORITHM, line) as? ProfileKeyEdit.Edited)?.text
            ?: return@withLock null
        writeConfigAtomically(configPath, edited)
        "Set $line on profile '$profile'."
    }
}

// ── xtra init ─────────────────────────────────────────────────────────────────

@Command(
    name = "init",
    description = [
        "Generate a new encryption key: the symmetric aes-gcm-sym master key (the default, quantum-resistant), " +
            "or with --algorithm aes-gcm the RSA key pair of the older aes-gcm algorithm",
    ],
    mixinStandardHelpOptions = true,
)
class XtraInitCommand : Callable<Int> {
    @ParentCommand
    lateinit var xtraCmd: XtraCommand

    @Option(names = ["--algorithm"], description = ["aes-gcm-sym (default) or aes-gcm"])
    var algorithmName: String? = null

    @Option(names = ["--json"], description = ["Answer one JSON object; never prompts (needs --passphrase-stdin)"])
    var json: Boolean = false

    @Option(names = ["--passphrase-stdin"], description = ["With --json: read the new passphrase from the first line of standard input"])
    var passphraseStdin: Boolean = false

    override fun call(): Int {
        if (json) return xtraInitJson(xtraCmd.parent, algorithmName, passphraseStdin)
        if (passphraseStdin) { System.err.println("--passphrase-stdin is only read together with --json."); return 1 }
        val algorithm = keyVerbAlgorithm(algorithmName, XtraAlgorithm.NEW_KEY_DEFAULT) ?: return 1
        val configDir = xtraCmd.parent.configBaseDir()
        val keyPath = configDir.resolve(algorithm.keyFileName)
        if (Files.exists(keyPath)) {
            System.err.println("Key already exists at $keyPath. Use '${algorithm.changePassphraseCommand}' to update it.")
            return 1
        }
        // An explicit -p that selects nothing, or several profiles, is refused here, before a key exists.
        val profile =
            try {
                resolveInitProfile(configDir, xtraCmd.parent.provider)
            } catch (e: IllegalArgumentException) {
                System.err.println("Error: ${e.message} Nothing was created.")
                return 1
            }
        try {
            if (!generate(algorithm, keyPath)) return 1
        } catch (e: IllegalStateException) {
            // Another initialization created the key file first (create-new install): its key stands, this one is gone.
            System.err.println("Error: ${e.message}")
            return 1
        }
        println(algorithmLine(algorithm))
        pinProfileAlgorithm(configDir, profile, algorithm)?.let(::println)
        println()
        println("WARNING: If you lose this key, encrypted files CANNOT be recovered.")
        println("Back up immediately: unidrive xtra export-key --algorithm ${algorithm.configName} --output /safe/location/")
        return 0
    }

    private fun generate(
        algorithm: XtraAlgorithm,
        keyPath: java.nio.file.Path,
    ): Boolean {
        if (algorithm == XtraAlgorithm.AES_GCM_SYM) {
            // The master key's passphrase comes from the same chain the daemon loads it with, so what is generated
            // here decrypts there by construction (as for init-age and init-tink).
            xtraCmd.parent.withXtraPassphrase(XTRA_PASSPHRASE_INIT_REASON) { XtraSymmetricKeyStore(keyPath).generate(it) }
            println("Symmetric master key generated at $keyPath")
            return true
        }
        val console = System.console() ?: run { System.err.println("No console available"); return false }
        val pass = console.readPassword("New passphrase (min ${XtraKeyManager.MIN_PASSPHRASE_LENGTH} chars): ")
            ?: run { System.err.println("No passphrase read"); return false }
        val confirm = console.readPassword("Confirm passphrase: ")
        if (!pass.contentEquals(confirm)) { System.err.println("Passphrases don't match"); return false }
        XtraKeyManager(keyPath).generate(pass)
        println("Key pair generated at $keyPath")
        return true
    }
}

// ── xtra export-key ───────────────────────────────────────────────────────────

@Command(name = "export-key", description = ["Export the encryption key for backup"], mixinStandardHelpOptions = true)
class XtraExportCommand : Callable<Int> {
    @ParentCommand
    lateinit var xtraCmd: XtraCommand

    @Option(names = ["--output"], required = true, description = ["Output directory (the file lands under the key file's name: xtra-sym.key or xtra.key)"])
    lateinit var output: String

    @Option(names = ["--algorithm"], description = ["aes-gcm-sym or aes-gcm (default: aes-gcm where xtra.key exists, else aes-gcm-sym)"])
    var algorithmName: String? = null

    @Option(names = ["--json"], description = ["Answer one JSON object (the refusals carry a stable error token)"])
    var json: Boolean = false

    override fun call(): Int {
        if (json) return xtraExportJson(xtraCmd.parent, output, algorithmName)
        val configDir = xtraCmd.parent.configBaseDir()
        val algorithm = keyVerbAlgorithm(algorithmName, XtraAlgorithm.keyVerbDefault(configDir)) ?: return 1
        val keyPath = configDir.resolve(algorithm.keyFileName)
        if (!Files.exists(keyPath)) { System.err.println("No key found at $keyPath. Run '${algorithm.initCommand}' first."); return 1 }
        val dest = Paths.get(output).resolve(algorithm.keyFileName)
        if (Files.exists(dest)) {
            System.err.println("A file already exists at $dest; remove it or export elsewhere — an export never overwrites one.")
            return 1
        }
        if (!guardExport(xtraCmd.parent, "xtra.export_key", Paths.get(output), algorithm.configName)) return 1
        // The export is the backup that decrypts everything; it is written owner-only and atomically, like the
        // installation's own copy. Both key files open only under their passphrase, so the export is the file as stored.
        // A create-new, so a file that lands at dest after the check above is refused too (#1066).
        if (!exportExclusively(dest, Files.readAllBytes(keyPath))) return 1
        println("Key exported to $dest")
        println(algorithmLine(algorithm))
        println("WARNING: this file decrypts everything the key encrypts — store it accordingly.")
        return 0
    }
}

/**
 * The algorithm of the backup in [inputDir] when `import-key` names none: read from what the folder holds, never from
 * this installation (a clean one would otherwise look for xtra-sym.key and miss an RSA backup). Exactly one of
 * xtra-sym.key and xtra.key must be there, and its content must be that kind of key file (a symmetric key file starts
 * with `XSYM`, an RSA one never does). Null after printing why not.
 */
internal fun importAlgorithmOf(inputDir: java.nio.file.Path): XtraAlgorithm? {
    val present = listOf(XtraAlgorithm.AES_GCM_SYM, XtraAlgorithm.AES_GCM).filter { Files.isRegularFile(inputDir.resolve(it.keyFileName)) }
    if (present.isEmpty()) {
        System.err.println("Error: no X-tra key file (xtra-sym.key or xtra.key) in $inputDir; nothing was imported.")
        return null
    }
    if (present.size > 1) {
        System.err.println("Error: $inputDir holds both xtra-sym.key and xtra.key; name one with --algorithm aes-gcm-sym or --algorithm aes-gcm.")
        return null
    }
    val algorithm = present.single()
    val head = Files.newInputStream(inputDir.resolve(algorithm.keyFileName)).use { it.readNBytes(4) }
    val symmetric = head.contentEquals("XSYM".toByteArray(Charsets.US_ASCII))
    if (symmetric != (algorithm == XtraAlgorithm.AES_GCM_SYM)) {
        System.err.println(
            "Error: ${algorithm.keyFileName} in $inputDir is ${if (symmetric) "a symmetric (aes-gcm-sym)" else "not a symmetric"} key file; " +
                "its name and content disagree, nothing was imported.",
        )
        return null
    }
    return algorithm
}

// ── xtra import-key ───────────────────────────────────────────────────────────

@Command(name = "import-key", description = ["Import an encryption key from another machine"], mixinStandardHelpOptions = true)
class XtraImportCommand : Callable<Int> {
    @ParentCommand
    lateinit var xtraCmd: XtraCommand

    @Option(names = ["--input"], required = true, description = ["Directory that holds the key file (xtra-sym.key or xtra.key)"])
    lateinit var input: String

    @Option(names = ["--algorithm"], description = ["aes-gcm-sym or aes-gcm (default: the kind of key file the --input folder holds)"])
    var algorithmName: String? = null

    @Option(
        names = ["--force"],
        description = ["Replace an existing key (every file the replaced key encrypted becomes unreadable unless it was exported)"],
    )
    var force: Boolean = false

    // Whatever the probe load throws, the answer is the same: refuse, the local key stays.
    @Suppress("TooGenericExceptionCaught")
    override fun call(): Int {
        val configDir = xtraCmd.parent.configBaseDir()
        val inputDir = Paths.get(input)
        val algorithm =
            (if (algorithmName != null) keyVerbAlgorithm(algorithmName, XtraAlgorithm.NEW_KEY_DEFAULT) else importAlgorithmOf(inputDir))
                ?: return 1
        val src = inputDir.resolve(algorithm.keyFileName)
        if (!Files.exists(src)) { System.err.println("Error: no key found at $src; nothing was imported."); return 1 }
        val keyPath = configDir.resolve(algorithm.keyFileName)
        val data = Files.readAllBytes(src)
        // The passphrase the imported key must work under is this installation's — the daemon loads the imported
        // key with xtraPassphrase(), so it is resolved here, before the probe, where its own error stands.
        // With or without a profile, it is the import that asks: the refusal names the import, never a
        // profile's xtra_encryption (#1363).
        val passphrase = xtraCmd.parent.xtraPassphrase(reason = XTRA_PASSPHRASE_IMPORT_REASON)
        // Prove the import is a key before it can replace one: it must load from a temp path, so a wrong file
        // fails here with the installation's key untouched.
        var probe: Path? = null
        try {
            probe = XtraImportProbe.create(data)
            loadKeyFile(algorithm, probe, passphrase)
        } catch (e: Exception) {
            System.err.println("The imported file is not a usable X-tra key (${e.javaClass.simpleName}: ${e.message}); the local key is untouched.")
            return 1
        } finally {
            probe?.let(Files::deleteIfExists)
            // #1322: the probe load is the passphrase's last use (the install below takes the file as stored).
            passphrase.fill('\u0000')
        }
        try {
            when (algorithm) {
                XtraAlgorithm.AES_GCM_SYM -> XtraSymmetricKeyStore(keyPath).importKey(data, force)
                else -> XtraKeyManager(keyPath).importKey(data, force)
            }
        } catch (e: IllegalStateException) {
            System.err.println("Error: ${e.message}")
            return 1
        } catch (e: IllegalArgumentException) {
            System.err.println("Error: ${e.message}")
            return 1
        }
        println("Key imported from $src")
        println(algorithmLine(algorithm))
        return 0
    }
}

// ── xtra change-passphrase ────────────────────────────────────────────────────

@Command(name = "change-passphrase", description = ["Change the encryption key's passphrase (the key itself is unchanged)"], mixinStandardHelpOptions = true)
class XtraChangePassphraseCommand : Callable<Int> {
    @ParentCommand
    lateinit var xtraCmd: XtraCommand

    @Option(names = ["--algorithm"], description = ["aes-gcm-sym or aes-gcm (default: aes-gcm where xtra.key exists, else aes-gcm-sym)"])
    var algorithmName: String? = null

    // Test seam: the console the passphrases are read from; a test drives the verb with a scripted one.
    internal var consoleSource: () -> WizardConsole? = { System.console()?.asWizardConsole() }

    override fun call(): Int {
        val configDir = xtraCmd.parent.configBaseDir()
        val algorithm = keyVerbAlgorithm(algorithmName, XtraAlgorithm.keyVerbDefault(configDir)) ?: return 1
        val keyPath = configDir.resolve(algorithm.keyFileName)
        if (!Files.exists(keyPath)) { System.err.println("No key found at $keyPath. Run '${algorithm.initCommand}' first."); return 1 }
        val console = consoleSource() ?: run { System.err.println("No console available"); return 1 }
        val current = console.readPassword("Current passphrase: ") ?: return 1
        val rewrap: (CharArray) -> Unit =
            when (algorithm) {
                XtraAlgorithm.AES_GCM_SYM -> XtraSymmetricKeyStore(keyPath).also { it.load(current) }::changePassphrase
                else -> XtraKeyManager(keyPath).also { it.load(current) }::changePassphrase
            }
        val newPass = console.readPassword("New passphrase (min ${XtraKeyManager.MIN_PASSPHRASE_LENGTH} chars): ")
            ?: return 1
        val confirm = console.readPassword("Confirm passphrase: ")
        if (!newPass.contentEquals(confirm)) { System.err.println("Passphrases don't match"); return 1 }
        // Re-wraps the same key under the new passphrase; a fresh generate would orphan every file already
        // encrypted with the old key.
        val newForVault = newPass.copyOf()
        // A key file another run replaced since the load is the store's refusal (#1065), answered as a lost race.
        if (!refusesLostRace { rewrap(newPass) }) {
            newForVault.fill('\u0000')
            return 1
        }
        println("Passphrase changed successfully.")
        XtraAlgorithm.sharedPassphraseReminders(keyPath.parent, algorithm).forEach(::println)
        return try {
            xtraCmd.parent.updateVaultXtraAfterChange(newForVault)
        } finally {
            newForVault.fill('\u0000')
        }
    }
}

// ── xtra init-age ─────────────────────────────────────────────────────────────

@Command(name = "init-age", description = ["Generate the age-v1 encryption identity (xtra_algorithm = \"age-v1\") up front"], mixinStandardHelpOptions = true)
class XtraInitAgeCommand : Callable<Int> {
    @ParentCommand
    lateinit var xtraCmd: XtraCommand

    override fun call(): Int {
        val keyPath = xtraCmd.parent.configBaseDir().resolve("xtra-age.key")
        if (Files.exists(keyPath)) {
            System.err.println("An identity already exists at $keyPath. Use 'xtra change-passphrase-age' to update it.")
            return 1
        }
        // The identity's passphrase comes from the same chain the daemon loads it with, so what is generated here
        // decrypts there by construction — this is the first content operation's silent generate, made explicit.
        if (!refusesLostRace { xtraCmd.parent.withXtraPassphrase(XTRA_PASSPHRASE_INIT_AGE_REASON) { XtraAgeKeyStore(keyPath).generate(it) } }) return 1
        println("Age identity generated at $keyPath")
        println()
        println("WARNING: If you lose this identity, age-encrypted files CANNOT be recovered.")
        println("Back up immediately: unidrive xtra export-age --output /safe/location/")
        return 0
    }
}

// ── xtra export-age ───────────────────────────────────────────────────────────

@Command(
    name = "export-age",
    description = ["Export the age identity for backup (standard age format; age decrypts the age file after the stored object's 266-byte XTRA header)"],
    mixinStandardHelpOptions = true,
)
class XtraExportAgeCommand : Callable<Int> {
    @ParentCommand
    lateinit var xtraCmd: XtraCommand

    @Option(names = ["--output"], required = true, description = ["Output directory (the file lands as xtra-age-identity.txt)"])
    lateinit var output: String

    override fun call(): Int {
        val keyPath = xtraCmd.parent.configBaseDir().resolve("xtra-age.key")
        if (!Files.exists(keyPath)) { System.err.println("No age identity found. Run 'unidrive xtra init-age' first."); return 1 }
        val dest = Paths.get(output).resolve("xtra-age-identity.txt")
        if (Files.exists(dest)) {
            System.err.println("A file already exists at $dest; remove it or export elsewhere — an export never overwrites one.")
            return 1
        }
        if (!guardExport(xtraCmd.parent, "xtra.export_age", Paths.get(output), XtraAlgorithm.AGE_V1.configName)) return 1
        // The export is the identity itself — the file 'age -d -i' takes — so it is written owner-only and atomically,
        // like the installation's own copy, and as a create-new (#1066).
        val identity = xtraCmd.parent.withXtraPassphrase(XTRA_PASSPHRASE_EXPORT_AGE_REASON) { XtraAgeKeyStore(keyPath).exportIdentity(it) }
        if (!exportExclusively(dest, identity.toByteArray())) return 1
        println("Age identity exported to $dest")
        println("WARNING: this file decrypts everything the identity encrypts — store it accordingly.")
        println("It is the standard age identity. age -d -i '$dest' decrypts the age file that begins after the stored object's 266-byte XTRA header, not the raw object.")
        return 0
    }
}

// ── xtra import-age ───────────────────────────────────────────────────────────

@Command(name = "import-age", description = ["Import an age identity from another machine"], mixinStandardHelpOptions = true)
class XtraImportAgeCommand : Callable<Int> {
    @ParentCommand
    lateinit var xtraCmd: XtraCommand

    @Option(names = ["--input"], required = true, description = ["Directory that holds xtra-age-identity.txt"])
    lateinit var input: String

    @Option(
        names = ["--force"],
        description = ["Replace an existing identity (every file the replaced identity encrypted becomes unreadable unless it was exported)"],
    )
    var force: Boolean = false

    // Whatever the probe decode throws, the answer is the same: refuse, the local identity stays.
    @Suppress("TooGenericExceptionCaught")
    override fun call(): Int {
        val src = Paths.get(input).resolve("xtra-age-identity.txt")
        if (!Files.exists(src)) { System.err.println("No identity file found at $src"); return 1 }
        val keyPath = xtraCmd.parent.configBaseDir().resolve("xtra-age.key")
        val encoded = Files.readString(src).trim()
        // The identity string carries no passphrase; the envelope it lands in uses this installation's — resolved
        // here, before the probe, where its own error stands.
        val passphrase = xtraCmd.parent.xtraPassphrase(reason = XTRA_PASSPHRASE_IMPORT_AGE_REASON)
        // #1322: the install is the passphrase's last use; zeroed once it answered, on every exit.
        try {
            val store = XtraAgeKeyStore(keyPath)
            // Prove the import is an identity before it can replace one: a wrong file fails here with the local
            // identity untouched.
            try {
                store.probeIdentity(encoded)
            } catch (e: Exception) {
                System.err.println("The imported file is not a usable age identity (${e.javaClass.simpleName}: ${e.message}); the local identity is untouched.")
                return 1
            }
            if (!refusesLostRace { store.importIdentity(encoded, passphrase, force) }) return 1
        } finally {
            passphrase.fill('\u0000')
        }
        println("Age identity imported from $src")
        return 0
    }
}

// ── xtra change-passphrase-age ────────────────────────────────────────────────

@Command(name = "change-passphrase-age", description = ["Change the age identity's passphrase (the identity itself is unchanged)"], mixinStandardHelpOptions = true)
class XtraChangePassphraseAgeCommand : Callable<Int> {
    @ParentCommand
    lateinit var xtraCmd: XtraCommand

    override fun call(): Int {
        val keyPath = xtraCmd.parent.configBaseDir().resolve("xtra-age.key")
        if (!Files.exists(keyPath)) { System.err.println("No age identity found. Run 'unidrive xtra init-age' first."); return 1 }
        val console = System.console() ?: run { System.err.println("No console available"); return 1 }
        val current = console.readPassword("Current passphrase: ") ?: return 1
        val newPass = console.readPassword("New passphrase (min ${XtraKeyManager.MIN_PASSPHRASE_LENGTH} chars): ")
            ?: return 1
        val confirm = console.readPassword("Confirm passphrase: ")
        if (!newPass.contentEquals(confirm)) { System.err.println("Passphrases don't match"); return 1 }
        // Re-wraps the same identity under the new passphrase; a fresh generate would orphan every file already
        // encrypted to the old one.
        val newForVault = newPass.copyOf()
        XtraAgeKeyStore(keyPath).changePassphrase(current, newPass)
        println("Passphrase changed successfully.")
        XtraAlgorithm.sharedPassphraseReminders(keyPath.parent, XtraAlgorithm.AGE_V1).forEach(::println)
        return try {
            xtraCmd.parent.updateVaultXtraAfterChange(newForVault)
        } finally {
            newForVault.fill('\u0000')
        }
    }
}

// ── xtra init-tink ────────────────────────────────────────────────────────────

@Command(name = "init-tink", description = ["Generate the tink-aes-gcm encryption keyset (xtra_algorithm = \"tink-aes-gcm\") up front"], mixinStandardHelpOptions = true)
class XtraInitTinkCommand : Callable<Int> {
    @ParentCommand
    lateinit var xtraCmd: XtraCommand

    override fun call(): Int {
        val keyPath = xtraCmd.parent.configBaseDir().resolve(XtraAlgorithm.TINK_AES_GCM.keyFileName)
        if (Files.exists(keyPath)) {
            System.err.println("A keyset already exists at $keyPath. Use 'xtra change-passphrase-tink' to update it.")
            return 1
        }
        // The keyset's passphrase comes from the same chain the daemon loads it with, so what is generated here
        // decrypts there by construction — the same up-front generate the other algorithms' init verbs make.
        if (!refusesLostRace { xtraCmd.parent.withXtraPassphrase(XTRA_PASSPHRASE_INIT_TINK_REASON) { XtraTinkKeyStore(keyPath).generate(it) } }) return 1
        println("Tink keyset generated at $keyPath")
        println()
        println("WARNING: If you lose this keyset, tink-encrypted files CANNOT be recovered.")
        println("Unlike age-v1 there is no external recovery tool: only this engine's keyset decrypts the stored files.")
        println("Back up xtra-tink.key itself (it decrypts only under its passphrase).")
        return 0
    }
}

// ── xtra change-passphrase-tink ───────────────────────────────────────────────

@Command(name = "change-passphrase-tink", description = ["Change the tink keyset's passphrase (the keyset itself is unchanged)"], mixinStandardHelpOptions = true)
class XtraChangePassphraseTinkCommand : Callable<Int> {
    @ParentCommand
    lateinit var xtraCmd: XtraCommand

    override fun call(): Int {
        val keyPath = xtraCmd.parent.configBaseDir().resolve(XtraAlgorithm.TINK_AES_GCM.keyFileName)
        if (!Files.exists(keyPath)) { System.err.println("No tink keyset found. Run 'unidrive xtra init-tink' first."); return 1 }
        val console = System.console() ?: run { System.err.println("No console available"); return 1 }
        val current = console.readPassword("Current passphrase: ") ?: return 1
        val newPass = console.readPassword("New passphrase (min ${XtraKeyManager.MIN_PASSPHRASE_LENGTH} chars): ")
            ?: return 1
        val confirm = console.readPassword("Confirm passphrase: ")
        if (!newPass.contentEquals(confirm)) { System.err.println("Passphrases don't match"); return 1 }
        // Re-wraps the same keyset under the new passphrase; a fresh generate would orphan every file it sealed.
        val newForVault = newPass.copyOf()
        XtraTinkKeyStore(keyPath).changePassphrase(current, newPass)
        println("Passphrase changed successfully.")
        XtraAlgorithm.sharedPassphraseReminders(keyPath.parent, XtraAlgorithm.TINK_AES_GCM).forEach(::println)
        return try {
            xtraCmd.parent.updateVaultXtraAfterChange(newForVault)
        } finally {
            newForVault.fill('\u0000')
        }
    }
}

/**
 * Runs a key store's install or re-wrap; false after printing the refusal when another run's key file stands (the
 * create-new install's [IllegalStateException], #1066) or replaced the loaded one (the re-wrap's, #1065), as `xtra init`
 * answers it.
 */
private inline fun refusesLostRace(install: () -> Unit): Boolean =
    try {
        install()
        true
    } catch (e: IllegalStateException) {
        System.err.println("Error: ${e.message}")
        false
    }

/** The seam of the export guard: the live unidrive FUSE mountpoints. */
internal object XtraExportHooks {
    var liveMounts: () -> List<java.nio.file.Path> = { StaleMountDetector.unidriveFuseMountpoints().map(java.nio.file.Path::of) }
}

// Both exports: a directory inside a sync root, mount root or live mount is refused, then the presence proof is asked for.
private fun guardExport(
    main: Main,
    verb: String,
    directory: java.nio.file.Path,
    algorithm: String,
): Boolean =
    try {
        requireExportGuards(main, verb, directory, algorithm)
        true
    } catch (e: LifecycleError) {
        System.err.println("Error: ${e.token}: ${e.message}")
        false
    }

/** The guards of an export: not inside a sync root, and the presence proof where `[general] require_presence` asks for one. */
internal fun requireExportGuards(
    main: Main,
    verb: String,
    directory: java.nio.file.Path,
    algorithm: String,
) {
    val configDir = main.configBaseDir()
    refuseInsideSyncRoot(configDir, directory)
    val params =
        buildJsonObject {
            put("directory", directory.toAbsolutePath().normalize().toString())
            put("algorithm", algorithm)
        }
    CliPresence.proofFor(configDir, { main.resolveCurrentProfile().name }, verb, params)
}

// Real paths on both sides, so a symlink on the way into a root is caught, also where the export or the root is yet to be created.
private fun refuseInsideSyncRoot(
    configDir: java.nio.file.Path,
    directory: java.nio.file.Path,
) {
    val target = realPathOf(directory)
    // A mountpoint from the mount table is already a real path; resolving it would reach into the FUSE file system.
    val hit =
        configuredRootHolding(configDir, target)
            ?: XtraExportHooks.liveMounts().firstOrNull { target.startsWith(it) }?.let { "the Universal Drive mount at $it" }
            ?: return
    throw LifecycleError("inside_sync_root", "$directory lies inside $hit; the export would be uploaded next to the data it decrypts")
}

private fun configuredRootHolding(
    configDir: java.nio.file.Path,
    target: java.nio.file.Path,
): String? {
    val configFile = configDir.resolve("config.toml")
    if (!Files.exists(configFile)) return null
    val raw =
        try {
            org.krost.unidrive.sync.SyncConfig.parseRaw(Files.readString(configFile), configFile.toString())
        } catch (_: Exception) {
            throw LifecycleError("config_invalid", "config.toml could not be parsed; the sync roots an export must stay out of are unknown")
        }
    for ((name, provider) in raw.providers) {
        val root = realPathOf(localRootOf(name, raw, provider))
        if (target.startsWith(root)) return "the sync root or mount root of profile '$name' ($root)"
    }
    return null
}

// The real path of the deepest existing ancestor plus the rest, which is how Files.createDirectories will follow it.
internal fun realPathOf(path: java.nio.file.Path): java.nio.file.Path {
    val absolute = path.toAbsolutePath()
    var existing: java.nio.file.Path? = absolute
    while (existing != null && !Files.exists(existing)) existing = existing.parent
    if (existing == null) return absolute.normalize()
    return try {
        existing.toRealPath().resolve(existing.relativize(absolute)).normalize()
    } catch (_: java.io.IOException) {
        absolute.normalize()
    }
}

/** Writes an export to [dest] as a create-new; false after printing the refusal when something is there (#1066). */
private fun exportExclusively(
    dest: java.nio.file.Path,
    bytes: ByteArray,
): Boolean =
    try {
        createOwnerOnlyExclusively(dest, bytes)
        true
    } catch (_: java.nio.file.FileAlreadyExistsException) {
        System.err.println("A file already exists at $dest; remove it or export elsewhere — an export never overwrites one.")
        false
    }

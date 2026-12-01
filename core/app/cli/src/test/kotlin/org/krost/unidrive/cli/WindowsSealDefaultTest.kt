package org.krost.unidrive.cli

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.krost.unidrive.auth.CredentialProtectors
import org.krost.unidrive.auth.CredentialSeal
import org.krost.unidrive.auth.CredentialProtector
import org.krost.unidrive.auth.KeyedCredentialProtector
import org.krost.unidrive.auth.OwnerOnlyFileProtector
import org.krost.unidrive.auth.WindowsDpapiCredentialProtector
import org.krost.unidrive.io.Os
import org.krost.unidrive.onedrive.OAuthService
import org.krost.unidrive.onedrive.OneDriveConfig
import org.krost.unidrive.onedrive.model.Token
import org.krost.unidrive.sync.ProfileInfo
import org.krost.unidrive.sync.RawProvider
import org.krost.unidrive.sync.Vault
import picocli.CommandLine
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * #1176: the engine's contract for the Windows default of credential sealing
 * (docs/dev/specs/windows-credential-sealing-design.md). Sealing is on when Windows Hello is enrolled, and the default
 * lives in the client's enrollment, which runs `vault init`, writes `[general] unlock_helper`, then
 * `vault seal-credentials on`. These tests pin what the engine does for those commands and afterwards, with profiles or
 * without; they do not pin the client. An install without Hello keeps the platform protection (DPAPI on Windows), and a
 * start with no console never waits for a prompt. Temp config dirs only; the unlock helper is a stand-in answered through
 * [PassphraseSources], so no helper process or Hello prompt is involved. Runs in the `windows-security` job, where the
 * platform layer is real DPAPI.
 */
class WindowsSealDefaultTest {
    private lateinit var dir: Path
    private lateinit var helper: Path
    private val originalIn: java.io.InputStream = System.`in`
    private val pass = "hello-keyring-passphrase-123"

    @BeforeTest
    fun setUp() {
        dir = Files.createTempDirectory("unidrive-seal-default-")
        // The helper must be an absolute path to a regular file (UnlockHelper.checkConfigured); it is never started here.
        helper = Files.writeString(dir.resolve("unidrive-unlock.exe"), "stand-in")
        // POSIX: the helper and its folder must not be writable by group or others (UnlockHelperTrust). writeString follows
        // the umask, so under 0002 the stand-in came out group-writable and was refused as helper_untrusted. Set the modes
        // an installed helper has instead of inheriting them.
        if (Files.getFileStore(dir).supportsFileAttributeView("posix")) {
            Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"))
            Files.setPosixFilePermissions(helper, PosixFilePermissions.fromString("rwxr-xr-x"))
        }
        CredentialSeal.clear()
    }

    @AfterTest
    fun tearDown() {
        System.setIn(originalIn)
        CredentialSeal.clear()
        dir.toFile().deleteRecursively()
    }

    private fun run(
        vararg args: String,
        stdin: String = "$pass\n",
    ): Pair<Int, String> {
        System.setIn(ByteArrayInputStream(stdin.toByteArray(Charsets.UTF_8)))
        val out = ByteArrayOutputStream()
        val origOut = System.out
        System.setOut(PrintStream(out, true, Charsets.UTF_8))
        try {
            return CommandLine(Main()).execute("-c", dir.toString(), *args) to out.toString(Charsets.UTF_8)
        } finally {
            System.setOut(origOut)
        }
    }

    private val config: Path get() = dir.resolve("config.toml")

    // A TOML literal string: the helper path is written as is, backslashes and all. Profiles already in config.toml stay.
    private fun writeGeneral(withHelper: Boolean) {
        val profiles = if (Files.exists(config)) Files.readString(config).substringAfter("\n[", "").let { if (it.isEmpty()) "" else "\n[$it" } else ""
        Files.writeString(config, "[general]\n" + (if (withHelper) "unlock_helper = '$helper'\n" else "") + profiles)
    }

    private fun addOneDriveProfile(name: String) =
        Files.writeString(
            config,
            (if (Files.exists(config)) Files.readString(config) else "[general]\n") + "\n[providers.$name]\ntype = \"onedrive\"\nmode = \"mirror\"\nsync_root = '${dir.resolve("sync-$name")}'\n",
        )

    /**
     * The engine commands of a Hello enrollment, in the order the Windows client runs them (the client's behaviour, not
     * engine code): `vault init`, the `[general] unlock_helper` entry, `vault seal-credentials on`. Returns the answer's
     * `profiles`.
     */
    private fun enrollHello(sealOn: Boolean = true): List<JsonObject> {
        assertEquals(0, run("vault", "init", "--passphrase-stdin").first, "vault init")
        writeGeneral(withHelper = true)
        if (!sealOn) return emptyList()
        val (code, out) = run("vault", "seal-credentials", "on", "--passphrase-stdin", "--json")
        assertEquals(0, code, out)
        val json = Json.parseToJsonElement(out.trim()).jsonObject
        assertEquals("on", json.getValue("sealing").jsonPrimitive.content)
        assertEquals("migrated", json.getValue("config_secrets").jsonPrimitive.content)
        return json.getValue("profiles").jsonArray.map { it.jsonObject }
    }

    private fun List<JsonObject>.files(name: String): Pair<String, String?> =
        single { it.getValue("name").jsonPrimitive.content == name }.let {
            it.getValue("files").jsonPrimitive.content to it["reason"]?.jsonPrimitive?.content
        }

    private class Asked {
        val env = mutableListOf<String>()
        var helper = 0
        var consoleRead = 0
    }

    /**
     * The sources of a run with no environment value and a helper that answers [helperAnswer]. A [console] that is not null
     * is an attached console that answers it; null is no console at all (headless, as for a service).
     */
    private fun sources(
        asked: Asked,
        console: CharArray? = null,
        helperAnswer: () -> UnlockHelper.Result,
    ) = PassphraseSources(
        env = { asked.env += it; null },
        consolePresent = { console != null },
        consoleRead = { asked.consoleRead++; console },
        helper = { _, _, _ -> asked.helper++; helperAnswer() },
    )

    /** A command process that opens the vault through the unlock helper, as a CLI command run by the client does. */
    private fun openVaultThroughHelper(asked: Asked) {
        Main().apply {
            configDir = dir.toString()
            nonInteractive = true
            passphraseSourcesFactory = { sources(asked) { UnlockHelper.Result.Secret(pass.toCharArray()) } }
        }.openVaultForSealedConfig()
    }

    /** The first credential of [profile]: the sign-in save of OneDrive's token, with the provider factory's default protector. */
    private fun firstSignInWrite(profile: String): String {
        val profileDir = Files.createDirectories(dir.resolve(profile))
        val token = Token(accessToken = "A".repeat(64), tokenType = "Bearer", expiresAt = System.currentTimeMillis() + 3_600_000L, refreshToken = "refresh-secret")
        OAuthService(OneDriveConfig(tokenPath = profileDir, credentialProtector = testProtector())).use {
            runBlocking { it.saveToken(token, signIn = true) }
        }
        return Files.readString(profileDir.resolve("token.json"))
    }

    private fun testProtector(): CredentialProtector =
        protectorFor(System.getProperty("os.name")) { CredentialProtectors.sealableAtRestDefault() }

    private fun sealSection(): Map<String, String>? = Vault(dir.resolve("vault.enc")).read(pass.toCharArray())[CREDENTIAL_SEAL_SECTION]

    @Test
    fun `the Linux and macOS runs inject the file-only protector and never build the platform default`() {
        for (osName in listOf("Linux", "Mac OS X")) {
            val p = protectorFor(osName) { error("the platform default must not be built on $osName") }
            assertIs<KeyedCredentialProtector>(p, osName)
        }
        var built = 0
        protectorFor("Windows 11") { built++; OwnerOnlyFileProtector }
        assertEquals(1, built, "Windows keeps the production default (real DPAPI)")
    }

    @Test
    fun `the enrollment's engine commands on a fresh install leave sealing on before any profile exists`() {
        assertEquals(emptyList(), enrollHello(), "a first-run enrollment comes before any profile")
        assertEquals("true", sealSection()?.get("enabled"), "the vault holds the seal policy, on")
    }

    @Test
    fun `a profile created after the enrollment is sealed from its first write by a process that opened the vault`() {
        enrollHello()
        addOneDriveProfile("od")
        val asked = Asked()
        openVaultThroughHelper(asked)
        assertEquals(1, asked.helper, "the vault was opened through the unlock helper")
        assertEquals(true, CredentialSeal.current()?.enabled, "the process holds the vault's seal key, switched on")
        val stored = firstSignInWrite("od")
        assertTrue(stored.startsWith(KeyedCredentialProtector.PREFIX), "the profile's first token.json is sealed")
        assertFalse(stored.contains("refresh-secret"), "no plaintext token on disk")
    }

    @Test
    fun `an unlock helper and a vault without a seal decision do not seal`() {
        enrollHello(sealOn = false)
        addOneDriveProfile("od")
        openVaultThroughHelper(Asked())
        assertNull(CredentialSeal.current(), "no seal key: the engine does not infer Hello from the helper path")
        assertFalse(firstSignInWrite("od").startsWith(KeyedCredentialProtector.PREFIX), "the first token.json keeps the platform protection only")
    }

    @Test
    fun `enrolling on an install with profiles seals a stopped profile now and a running one at its next vault-opening read`() {
        addOneDriveProfile("idle")
        addOneDriveProfile("busy")
        for (name in listOf("idle", "busy")) assertFalse(firstSignInWrite(name).startsWith(KeyedCredentialProtector.PREFIX), "$name: written before Hello")
        // A lock sidecar that cannot be read counts as a live holder (profileLockHolder): the daemon of "busy" runs.
        Files.writeString(dir.resolve("busy").resolve(".lock.pid"), "not a pid")
        val profiles = enrollHello()
        assertEquals("migrated" to null, profiles.files("idle"))
        assertEquals("pending" to "profile_running", profiles.files("busy"))
        assertTrue(KeyedCredentialProtector.isSealed(dir.resolve("idle").resolve("token.json")), "the stopped profile is sealed by the command")
        assertFalse(KeyedCredentialProtector.isSealed(dir.resolve("busy").resolve("token.json")), "the running profile's file is left to its daemon")
        // The daemon stops; the next process that opens the vault and reads the token rewrites it sealed.
        Files.delete(dir.resolve("busy").resolve(".lock.pid"))
        openVaultThroughHelper(Asked())
        OAuthService(OneDriveConfig(tokenPath = dir.resolve("busy"), credentialProtector = testProtector())).use {
            assertEquals("refresh-secret", runBlocking { it.loadToken() }?.refreshToken)
        }
        assertTrue(KeyedCredentialProtector.isSealed(dir.resolve("busy").resolve("token.json")), "sealed at its next vault-opening read")
    }

    @Test
    fun `an install without Hello and without a vault writes the first credential with the platform protection only`() {
        addOneDriveProfile("od")
        val main = Main().apply { configDir = dir.toString() }
        val profile = ProfileInfo("od", "onedrive", dir.resolve("sync-od"), RawProvider(type = "onedrive"))
        // No vault.enc: the start is Ready before any passphrase source is consulted (existing behaviour, pinned here).
        assertIs<DaemonVaultStart.Ready>(main.resolveDaemonVaultStart(profile, main.rawGeneral()))
        assertNull(CredentialSeal.current())
        val stored = firstSignInWrite("od")
        assertFalse(stored.startsWith(KeyedCredentialProtector.PREFIX), "not sealed")
        if (Os.of(System.getProperty("os.name")).isWindows) {
            assertTrue(stored.startsWith(WindowsDpapiCredentialProtector.PREFIX), "Windows: the token is a DPAPI reference")
        }
    }

    @Test
    fun `a headless start with a vault but no Hello and no source consults the chain and runs unsealed`() {
        // A vault made for `vault encrypt` or the X-tra passphrase: no unlock helper, no seal decision, no console.
        assertEquals(0, run("vault", "init", "--passphrase-stdin").first, "vault init")
        writeGeneral(withHelper = false)
        addOneDriveProfile("od")
        val asked = Asked()
        val main =
            Main().apply {
                configDir = dir.toString()
                passphraseSourcesFactory = { sources(asked) { error("no helper is configured") } }
            }
        val profile = ProfileInfo("od", "onedrive", dir.resolve("sync-od"), RawProvider(type = "onedrive"))
        assertIs<DaemonVaultStart.Ready>(main.resolveDaemonVaultStart(profile, main.rawGeneral()), "nothing of the profile is in the vault")
        assertTrue("UNIDRIVE_VAULT_PASS" in asked.env, "the start consulted the passphrase chain")
        assertEquals(0, asked.helper, "no helper is configured")
        assertNull(CredentialSeal.current())
        assertFalse(firstSignInWrite("od").startsWith(KeyedCredentialProtector.PREFIX), "not sealed")
    }

    private fun sealedProfileStart(
        asked: Asked,
        console: CharArray?,
    ): DaemonVaultStart {
        enrollHello()
        addOneDriveProfile("od")
        // Sealed earlier, by a process that had the key.
        Files.createDirectories(dir.resolve("od"))
        Files.writeString(dir.resolve("od").resolve("token.json"), KeyedCredentialProtector.PREFIX + "c2VhbGVk")
        val profile = ProfileInfo("od", "onedrive", dir.resolve("sync-od"), RawProvider(type = "onedrive"))
        val main =
            Main().apply {
                configDir = dir.toString()
                // Hello with no interactive session: the helper answers `unavailable` (a soft code, unlock-helper-protocol.md).
                passphraseSourcesFactory = { sources(asked, console) { UnlockHelper.Result.Soft("unavailable") } }
            }
        return main.resolveDaemonVaultStart(profile, main.rawGeneral())
    }

    @Test
    fun `a headless daemon start of a sealed profile starts locked when no source answers and no console is attached`() {
        val asked = Asked()
        val start = assertIs<DaemonVaultStart.Locked>(sealedProfileStart(asked, console = null))
        assertEquals(1, asked.helper, "the helper was asked once")
        assertTrue(start.reason.contains("unavailable"), start.reason)
        assertNull(CredentialSeal.current(), "locked: no seal key in the process")
    }

    @Test
    fun `a daemon start with a console attached asks there after the helper's unavailable`() {
        val asked = Asked()
        assertIs<DaemonVaultStart.Ready>(sealedProfileStart(asked, console = pass.toCharArray()))
        assertEquals(1, asked.helper)
        assertEquals(1, asked.consoleRead, "a start with a console falls through to its prompt: that is not headless")
        assertEquals(true, CredentialSeal.current()?.enabled, "the typed passphrase opened the vault and its seal key")
    }
}

/**
 * The protector of these tests: the production sealable default only on Windows, where the platform layer is real DPAPI.
 * Elsewhere the same seal over the owner-only file, so no test reaches a Secret Service or Keychain entry that the temp
 * dir's teardown would not remove (#1175).
 */
private fun protectorFor(
    osName: String,
    production: () -> CredentialProtector,
): CredentialProtector =
    if (Os.of(osName).isWindows) production() else KeyedCredentialProtector(OwnerOnlyFileProtector)

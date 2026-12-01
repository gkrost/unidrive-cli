package org.krost.unidrive.cli

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.krost.unidrive.auth.CredentialProtectors
import org.krost.unidrive.auth.CredentialSeal
import org.krost.unidrive.auth.KeyedCredentialProtector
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
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * #1176: the Windows default of credential sealing (docs/dev/specs/windows-credential-sealing-design.md). Sealing is on
 * when Windows Hello is enrolled, and the default lives in the enrollment path: the client's enrollment runs `vault init`,
 * writes `[general] unlock_helper`, then `vault seal-credentials on`. An install without Hello keeps the platform
 * protection (DPAPI on Windows) and never waits for a prompt. Temp config dirs only; the unlock helper is a stand-in
 * answered through [PassphraseSources], so no helper process, Hello prompt or console is involved. Runs in the
 * `windows-security` job, where the platform layer is real DPAPI.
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

    // A TOML literal string: the helper path is written as is, backslashes and all.
    private fun writeGeneral(withHelper: Boolean) = Files.writeString(config, "[general]\n" + if (withHelper) "unlock_helper = '$helper'\n" else "")

    private fun addOneDriveProfile(name: String) =
        Files.writeString(
            config,
            Files.readString(config) + "\n[providers.$name]\ntype = \"onedrive\"\nmode = \"mirror\"\nsync_root = '${dir.resolve("sync-$name")}'\n",
        )

    /** The engine side of a first-run Hello enrollment on a fresh install, in the client's order. */
    private fun enrollHello(sealOn: Boolean = true) {
        assertEquals(0, run("vault", "init", "--passphrase-stdin").first, "vault init")
        writeGeneral(withHelper = true)
        if (!sealOn) return
        val (code, out) = run("vault", "seal-credentials", "on", "--passphrase-stdin", "--json")
        assertEquals(0, code, out)
        val json = Json.parseToJsonElement(out.trim()).jsonObject
        assertEquals("on", json.getValue("sealing").jsonPrimitive.content)
        assertEquals(0, json.getValue("profiles").jsonArray.size, "a first-run enrollment comes before any profile")
        assertEquals("migrated", json.getValue("config_secrets").jsonPrimitive.content)
    }

    private class Asked {
        var helper = 0
        var console = 0
    }

    /** The sources of a run with no environment, no console that can be read, and a helper that answers [helperAnswer]. */
    private fun sources(
        asked: Asked,
        helperAnswer: () -> UnlockHelper.Result,
    ) = PassphraseSources(
        env = { null },
        consolePresent = { false },
        consoleRead = { asked.console++; error("a headless run must never read a console") },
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
        OAuthService(OneDriveConfig(tokenPath = profileDir, credentialProtector = CredentialProtectors.sealableAtRestDefault())).use {
            runBlocking { it.saveToken(token, signIn = true) }
        }
        return Files.readString(profileDir.resolve("token.json"))
    }

    private fun sealSection(): Map<String, String>? = Vault(dir.resolve("vault.enc")).read(pass.toCharArray())[CREDENTIAL_SEAL_SECTION]

    @Test
    fun `the enrollment's engine commands on a fresh install leave sealing on before any profile exists`() {
        enrollHello()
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
    fun `an install without Hello keeps the platform protection and its daemon start asks no passphrase source`() {
        writeGeneral(withHelper = false)
        addOneDriveProfile("od")
        val asked = Asked()
        val main =
            Main().apply {
                configDir = dir.toString()
                passphraseSourcesFactory = { sources(asked) { error("no helper is configured") } }
            }
        val profile = ProfileInfo("od", "onedrive", dir.resolve("sync-od"), RawProvider(type = "onedrive"))
        assertIs<DaemonVaultStart.Ready>(main.resolveDaemonVaultStart(profile, main.rawGeneral()))
        assertEquals(0, asked.helper + asked.console, "no vault: nothing is asked")
        assertNull(CredentialSeal.current())
        val stored = firstSignInWrite("od")
        assertFalse(stored.startsWith(KeyedCredentialProtector.PREFIX), "not sealed")
        if (Os.of(System.getProperty("os.name")).isWindows) {
            assertTrue(stored.startsWith(WindowsDpapiCredentialProtector.PREFIX), "Windows: the token is a DPAPI reference")
        }
    }

    @Test
    fun `a headless daemon start of a sealed profile starts locked when no source answers and never reads a console`() {
        enrollHello()
        addOneDriveProfile("od")
        // Sealed earlier, by a process that had the key.
        Files.createDirectories(dir.resolve("od"))
        Files.writeString(dir.resolve("od").resolve("token.json"), KeyedCredentialProtector.PREFIX + "c2VhbGVk")
        val profile = ProfileInfo("od", "onedrive", dir.resolve("sync-od"), RawProvider(type = "onedrive"))
        // Hello with no interactive session: the helper answers `unavailable` (a soft code, unlock-helper-protocol.md).
        val asked = Asked()
        val main =
            Main().apply {
                configDir = dir.toString()
                passphraseSourcesFactory = { sources(asked) { UnlockHelper.Result.Soft("unavailable") } }
            }
        val start = assertIs<DaemonVaultStart.Locked>(main.resolveDaemonVaultStart(profile, main.rawGeneral()))
        assertEquals(1, asked.helper, "the helper was asked once")
        assertEquals(0, asked.console, "no console was read")
        assertTrue(start.reason.contains("unavailable"), start.reason)
        assertNull(CredentialSeal.current(), "locked: no seal key in the process")
    }
}

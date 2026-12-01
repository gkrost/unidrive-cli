package org.krost.unidrive.cli

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.krost.unidrive.BeginAuthResult
import org.krost.unidrive.CloudProvider
import org.krost.unidrive.CompleteAuthResult
import org.krost.unidrive.ProviderFactory
import org.krost.unidrive.ProviderMetadata
import org.krost.unidrive.ProviderRegistry
import org.krost.unidrive.auth.AtRestProtection
import org.krost.unidrive.auth.CredentialProtectors
import org.krost.unidrive.auth.CredentialSeal
import org.krost.unidrive.auth.CredentialStore
import org.krost.unidrive.auth.KeyedCredentialProtector
import org.krost.unidrive.io.VAULT_PASSPHRASE_ENV
import org.krost.unidrive.sync.ConfigSecretSeal
import org.krost.unidrive.sync.SyncConfig
import org.krost.unidrive.sync.Vault
import org.krost.unidrive.testing.FakeSecretService
import org.krost.unidrive.testing.TestScratch
import picocli.CommandLine
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * #1175, #1178, #1174: a credential written by this process is written protected at once: `profile add --secret-stdin`
 * (S3) with a Secret Service or with the vault seal, a sign-in with sealing on (the vault is opened first), and a
 * plaintext config migrated with no old value left anywhere in the folder. When the protection it should have is not
 * there, the command says so. Fake stores and temp folders only; no real keyring, no provider call.
 */
class SecretsWrittenProtectedTest {
    private val dir: Path = TestScratch.directory("secrets-written-protected")
    private val configPath: Path = dir.resolve("config.toml")
    private val pass = "seal-vault-pass-123"
    private val stdinValue = listOf("synthetic", "stdin", "value").joinToString("-")
    private val out = ByteArrayOutputStream()
    private val originalOut = System.out
    private val originalIn = System.`in`

    @BeforeTest
    fun setUp() {
        CredentialSeal.clear()
        LifecycleHooks.factoryFor = { ProviderRegistry.get(it) }
        LogoutHooks.socketPath = { dir.resolve("no-daemon").resolve("$it.sock") }
    }

    @AfterTest
    fun tearDown() {
        CredentialSeal.clear()
        System.setOut(originalOut)
        System.setIn(originalIn)
        LifecycleHooks.factoryFor = { ProviderRegistry.get(it) }
        LogoutHooks.socketPath = { org.krost.unidrive.sync.IpcServer.defaultSocketPath(it) }
        dir.toFile().deleteRecursively()
    }

    /** No file under the config folder holds [secret]: not config.toml, not a temp file, not a lock or a backup. */
    private fun assertNowhereOnDisk(secret: String) {
        Files.walk(dir).use { paths ->
            paths.filter(Files::isRegularFile).forEach { p ->
                assertFalse(secret in String(Files.readAllBytes(p), Charsets.ISO_8859_1), "the secret is on disk in ${dir.relativize(p)}")
            }
        }
    }

    private fun storedField(
        profile: String,
        field: String,
    ): String {
        val rp = assertNotNull(SyncConfig.parseRaw(Files.readString(configPath)).providers[profile])
        return assertNotNull(if (field == "secret_access_key") rp.secret_access_key else rp.access_key_id)
    }

    /** The vault with sealing on, as `vault init` + `vault seal-credentials on` leave it, and no key in this process. */
    private fun vaultWithSealingOn() {
        val vault = Vault(dir.resolve("vault.enc"))
        vault.init(pass.toCharArray())
        vault.write(pass.toCharArray(), withCredentialSeal(vault.read(pass.toCharArray()), enabled = true))
        CredentialSeal.clear()
    }

    /** How often this test's runs asked for the vault passphrase. */
    private var passphraseAsked = 0
    private val err = ByteArrayOutputStream()

    /**
     * Runs the command line with [passphrase] as the vault passphrase in the environment (the only source; null: none),
     * and answers its standard output; standard error lands in [err].
     */
    private fun runRaw(
        vararg args: String,
        stdin: String = "",
        passphrase: String? = pass,
    ): String {
        val main =
            Main().apply {
                passphraseSourcesFactory = {
                    PassphraseSources(
                        env = { name -> if (name == VAULT_PASSPHRASE_ENV) passphrase.also { passphraseAsked++ } else null },
                        consolePresent = { false },
                        consoleRead = { null },
                    )
                }
            }
        System.setIn(ByteArrayInputStream(stdin.toByteArray(Charsets.UTF_8)))
        out.reset()
        err.reset()
        val originalErr = System.err
        System.setOut(PrintStream(out, true, Charsets.UTF_8))
        System.setErr(PrintStream(err, true, Charsets.UTF_8))
        try {
            CommandLine(main).execute("-c", dir.toString(), *args)
        } finally {
            System.setOut(originalOut)
            System.setErr(originalErr)
        }
        return out.toString(Charsets.UTF_8)
    }

    private fun run(
        vararg args: String,
        stdin: String = "",
        withPassphrase: Boolean = true,
        passphrase: String? = if (withPassphrase) pass else null,
    ): JsonObject = Json.parseToJsonElement(runRaw(*args, stdin = stdin, passphrase = passphrase).trim().lines().last()).jsonObject

    private fun profileAddS3(
        withPassphrase: Boolean = true,
        passphrase: String? = if (withPassphrase) pass else null,
    ): JsonObject =
        run(
            "profile", "add", "--type", "s3", "--name", "bench", "--mode", "mount",
            "--option", "access_key_id=AKIDEXAMPLE123456", "--option", "bucket=unidrive-cli-bench", "--secret-stdin", "--json",
            stdin = "$stdinValue\n",
            passphrase = passphrase,
        )

    // ── #1175: profile add --secret-stdin ─────────────────────────────────────

    @Test
    fun `profile add --secret-stdin for S3 with a Secret Service leaves no plaintext secret in config toml`() {
        val store = FakeSecretService()
        System.setIn(ByteArrayInputStream("$stdinValue\n".toByteArray(Charsets.UTF_8)))
        val created =
            ProfileCreator.create(
                dir,
                NewProfile("s3", "bench", "mount", null, null, listOf("access_key_id=AKIDEXAMPLE123456", "bucket=unidrive-cli-bench"), false, secretStdin = true),
                secretProtector = ConfigSecretSeal.sealableProtector(store.atRest()),
            )

        assertEquals("true", created.getValue("ok").jsonPrimitive.content)
        assertEquals(AtRestProtection.SECRET_SERVICE, AtRestProtection.of(storedField("bench", "secret_access_key")))
        assertEquals(AtRestProtection.SECRET_SERVICE, AtRestProtection.of(storedField("bench", "access_key_id")))
        assertTrue(stdinValue in store.secrets)
        assertNowhereOnDisk(stdinValue)
        assertNowhereOnDisk("AKIDEXAMPLE123456")
    }

    @Test
    fun `profile add --secret-stdin for S3 with sealing on opens the vault and writes the sealed form at once`() {
        vaultWithSealingOn()

        val reply = profileAddS3()

        assertEquals("true", reply.getValue("ok").jsonPrimitive.content, reply.toString())
        assertEquals(AtRestProtection.SEALED, AtRestProtection.of(storedField("bench", "secret_access_key")))
        assertEquals(AtRestProtection.SEALED, AtRestProtection.of(storedField("bench", "access_key_id")))
        assertNowhereOnDisk(stdinValue)
        assertFalse("not sealed" in reply.toString(), reply.toString())
    }

    @Test
    fun `profile add with sealing on and no passphrase source says the secret is not sealed yet`() {
        vaultWithSealingOn()
        sealedFileOfAnotherProfile()

        val reply = profileAddS3(withPassphrase = false)

        assertEquals("true", reply.getValue("ok").jsonPrimitive.content, reply.toString())
        assertNull(CredentialSeal.current())
        assertContains(reply.getValue("warnings").toString(), "not sealed yet")
        assertFalse(stdinValue in reply.toString())
    }

    // Review of #1196: a profile with no secret never opens the vault (no unlock helper prompt for nothing to seal).
    @Test
    fun `profile add of a profile without a secret does not open the vault`() {
        vaultWithSealingOn()
        sealedFileOfAnotherProfile()
        val root = Files.createDirectories(dir.resolve("local-root"))

        val reply = run("profile", "add", "--type", "localfs", "--name", "lo", "--mode", "mount", "--option", "root_path=$root", "--json")

        assertEquals("true", reply.getValue("ok").jsonPrimitive.content, reply.toString())
        assertEquals(0, passphraseAsked, "no passphrase source was asked")
        assertNull(CredentialSeal.current())
    }

    @Test
    fun `a wrong vault passphrase is named as the cause, not a missing source`() {
        vaultWithSealingOn()
        sealedFileOfAnotherProfile()

        val reply = profileAddS3(passphrase = "not-the-vault-passphrase")

        val warning = reply.getValue("warnings").toString()
        assertContains(warning, "not sealed yet")
        assertContains(warning, "was refused")
    }

    @Test
    fun `in text mode the not-sealed note is printed on standard error`() {
        vaultWithSealingOn()
        sealedFileOfAnotherProfile()

        val stdout =
            runRaw(
                "profile", "add", "--type", "s3", "--name", "bench", "--mode", "mount",
                "--option", "access_key_id=AKIDEXAMPLE123456", "--option", "bucket=unidrive-cli-bench", "--secret-stdin",
                stdin = "$stdinValue\n",
                passphrase = null,
            )

        assertContains(stdout, "added")
        assertContains(err.toString(Charsets.UTF_8), "Note: the secret fields of profile 'bench' in config.toml is not sealed yet")
    }

    // ── #1175: the migration of a plaintext config ─────────────────────────────

    private fun writePlaintextConfig() {
        Files.writeString(
            configPath,
            "[general]\n\n[providers.bench]\ntype = \"s3\"\nmode = \"mount\"\nbucket = \"b\"\n" +
                "access_key_id = \"AKIDEXAMPLE123456\"\nsecret_access_key = \"$stdinValue\"\n",
        )
    }

    @Test
    fun `a plaintext config is moved into the Secret Service by the next start and no old value is left`() {
        writePlaintextConfig()
        val store = FakeSecretService()

        assertTrue(ConfigSecretMigration.migrate(configPath, ConfigSecretSeal.sealableProtector(store.atRest())))

        assertEquals(AtRestProtection.SECRET_SERVICE, AtRestProtection.of(storedField("bench", "secret_access_key")))
        assertNowhereOnDisk(stdinValue)
        assertNowhereOnDisk("AKIDEXAMPLE123456")
    }

    @Test
    fun `a plaintext config is sealed by the next unlocked start where no Secret Service answers`() {
        writePlaintextConfig()
        val store = FakeSecretService().apply { reachable = false }
        vaultWithSealingOn()
        installCredentialSeal(Vault(dir.resolve("vault.enc")).read(pass.toCharArray()))

        assertTrue(ConfigSecretMigration.migrate(configPath, ConfigSecretSeal.sealableProtector(store.atRest())))

        assertEquals(AtRestProtection.SEALED, AtRestProtection.of(storedField("bench", "secret_access_key")))
        assertNowhereOnDisk(stdinValue)
    }

    // ── #1178: sign-ins with sealing on ───────────────────────────────────────

    /** A device-code provider whose completion stores its token the way OneDrive and Dropbox do (the sealable default). */
    private class TokenWritingFactory : ProviderFactory {
        override val id = "onedrive"
        override val metadata = ProviderMetadata("onedrive", "Fake", "test", "oauth", "none", "x", true, false, null, "Test")

        override fun create(
            properties: Map<String, String?>,
            tokenPath: Path,
        ): CloudProvider = throw UnsupportedOperationException()

        override fun isAuthenticated(
            properties: Map<String, String?>,
            profileDir: Path,
        ) = false

        override fun supportsInteractiveAuth() = true

        override suspend fun beginInteractiveAuth(profileDir: Path): BeginAuthResult =
            BeginAuthResult.of("handle-1", emptyMap(), Instant.parse("2030-01-01T00:00:00Z"), 5)

        override suspend fun completeInteractiveAuth(
            profileDir: Path,
            continuationHandle: String,
            secret: String?,
        ): CompleteAuthResult {
            CredentialStore(profileDir, "token.json", kotlinx.serialization.json.JsonElement.serializer(), protector = CredentialProtectors.sealableAtRestDefault())
                .saveReplacingSealed(Json.parseToJsonElement("""{"refresh_token":"$REFRESH"}"""))
            return CompleteAuthResult.Success(account = null)
        }

        companion object {
            const val REFRESH = "refresh-token-from-sign-in"
        }
    }

    private fun onedriveProfile() {
        Files.writeString(configPath, "[general]\ndefault_profile = \"od\"\n\n[providers.od]\ntype = \"onedrive\"\nmode = \"mount\"\n")
        val fake = TokenWritingFactory()
        LifecycleHooks.factoryFor = { if (it == "onedrive") fake else ProviderRegistry.get(it) }
    }

    /** What makes sealing evident to a process that has not opened the vault: a file sealed under its key. */
    private fun sealedFileOfAnotherProfile() {
        val other = Files.createDirectories(dir.resolve("other"))
        Files.writeString(other.resolve("token.json"), KeyedCredentialProtector.PREFIX + "c2VhbGVk")
    }

    @Test
    fun `a sign-in with sealing on and the vault reachable writes the sealed token at once`() {
        onedriveProfile()
        vaultWithSealingOn()

        val reply = run("auth", "complete", "--profile", "od", "--handle", "handle-1", "--json")

        assertEquals("authenticated", reply.getValue("status").jsonPrimitive.content, reply.toString())
        assertEquals(AtRestProtection.SEALED, AtRestProtection.ofFile(dir.resolve("od").resolve("token.json")))
        assertNowhereOnDisk(TokenWritingFactory.REFRESH)
        assertNull(reply["warnings"])
    }

    @Test
    fun `a sign-in with sealing on that cannot open the vault says the token is not sealed yet`() {
        onedriveProfile()
        vaultWithSealingOn()
        sealedFileOfAnotherProfile()

        val reply = run("auth", "complete", "--profile", "od", "--handle", "handle-1", "--json", withPassphrase = false)

        assertEquals("authenticated", reply.getValue("status").jsonPrimitive.content, reply.toString())
        val warning = reply.getValue("warnings").toString()
        assertContains(warning, "not sealed yet")
        assertContains(warning, "vault.unlock")
    }

    // Review of #1196: `auth begin` stores no credential, so it asks for no vault passphrase (no unlock prompt).
    @Test
    fun `auth begin does not open the vault`() {
        onedriveProfile()
        vaultWithSealingOn()
        sealedFileOfAnotherProfile()

        val reply = run("auth", "begin", "--profile", "od", "--json")

        assertEquals("handle-1", reply.getValue("handle").jsonPrimitive.content, reply.toString())
        assertEquals(0, passphraseAsked, "no passphrase source was asked")
        assertNull(CredentialSeal.current())
    }

    @Test
    fun `a sign-in with a vault whose sealing is off writes no warning and prompts nobody`() {
        onedriveProfile()
        Vault(dir.resolve("vault.enc")).init(pass.toCharArray())

        val reply = run("auth", "complete", "--profile", "od", "--handle", "handle-1", "--json", withPassphrase = false)

        assertEquals("authenticated", reply.getValue("status").jsonPrimitive.content, reply.toString())
        assertNull(reply["warnings"])
    }

    // ── the fallback says so ─────────────────────────────────────────────────

    @Test
    fun `plain text where a Secret Service was to be asked is named, and sealing that did not happen is named`() {
        assertContains(protectionNotes("x", AtRestProtection.PLAINTEXT, sealingExpected = false, storeExpected = true).single(), "plain text")
        assertContains(protectionNotes("x", AtRestProtection.SECRET_SERVICE, sealingExpected = true, storeExpected = true).single(), "not sealed yet")
        assertEquals(emptyList(), protectionNotes("x", AtRestProtection.PLAINTEXT, sealingExpected = false, storeExpected = false))
        assertEquals(emptyList(), protectionNotes("x", AtRestProtection.SECRET_SERVICE, sealingExpected = false, storeExpected = true))
        assertEquals(emptyList(), protectionNotes("x", AtRestProtection.SEALED, sealingExpected = true, storeExpected = true))
    }

    @Test
    fun `doctor names the protection of each stored credential and warns on plain text`() {
        writePlaintextConfig()
        val profileDir = Files.createDirectories(dir.resolve("bench"))
        Files.writeString(profileDir.resolve("token.json"), """{"refresh_token":"x"}""")

        val plain = credentialProtectionCheck(profileDir, configPath, "bench")
        assertEquals(DoctorCommand.Severity.WARN, plain.severity)
        assertContains(plain.summary, "token.json: plaintext")
        assertContains(plain.summary, "config.toml secret fields: plaintext")
        assertFalse(stdinValue in plain.toString())

        val store = FakeSecretService()
        ConfigSecretMigration.migrate(configPath, ConfigSecretSeal.sealableProtector(store.atRest()))
        Files.writeString(profileDir.resolve("token.json"), KeyedCredentialProtector.PREFIX + "c2VhbGVk")
        val guarded = credentialProtectionCheck(profileDir, configPath, "bench")
        assertEquals(DoctorCommand.Severity.OK, guarded.severity)
        assertEquals("token.json: sealed; config.toml secret fields: secret_service", guarded.summary)
    }
}

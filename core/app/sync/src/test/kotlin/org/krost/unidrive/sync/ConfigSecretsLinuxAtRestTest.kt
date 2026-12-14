package org.krost.unidrive.sync

import org.krost.unidrive.auth.AtRestProtection
import org.krost.unidrive.auth.CredentialBackendUnavailableException
import org.krost.unidrive.auth.CredentialProtectionException
import org.krost.unidrive.auth.CredentialSeal
import org.krost.unidrive.auth.CredentialSealKey
import org.krost.unidrive.auth.KeyedCredentialProtector
import org.krost.unidrive.testing.FakeSecretService
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * #1175: config.toml's provider secret fields under the Linux at-rest default (the Secret Service where one answers, the
 * plain field where none does), with the vault seal over it as ConfigSecretSeal builds it. A fake store throughout.
 */
class ConfigSecretsLinuxAtRestTest {
    private val dir: Path = Files.createTempDirectory("config-secrets-linux-at-rest")
    private val configPath: Path = dir.resolve("config.toml")
    private val store = FakeSecretService()
    private var sealKey: CredentialSealKey? = null
    private val fieldValue = listOf("synthetic", "field", "value").joinToString("-")

    @AfterTest
    fun tearDown() {
        dir.toFile().deleteRecursively()
    }

    private fun protector() = KeyedCredentialProtector(store.atRest()) { CredentialSeal.Snapshot(sealKey) }

    private fun config(secretValue: String) =
        "[providers.s3a]\ntype = \"s3\"\nbucket = \"b\"\naccess_key_id = \"AKIAEXAMPLE\"\nsecret_access_key = \"$secretValue\"\n"

    private fun stored(field: String): String =
        assertNotNull(SyncConfig.parseRaw(Files.readString(configPath)).providers["s3a"]).let {
            if (field == "secret_access_key") it.secret_access_key!! else it.access_key_id!!
        }

    private fun decoded(): RawProvider? =
        ConfigSecrets.decode(SyncConfig.parseRaw(Files.readString(configPath)).providers["s3a"], "s3a", configPath, protector())

    @Test
    fun `with a Secret Service a plaintext config is migrated into it and no value is left in the file`() {
        Files.writeString(configPath, config(fieldValue))

        val migrated = assertNotNull(ConfigSecrets.migrateText(Files.readString(configPath), configPath, protector()))
        Files.writeString(configPath, migrated.text)

        assertEquals(2, migrated.count)
        assertFalse(fieldValue in Files.readString(configPath))
        assertFalse("AKIAEXAMPLE" in Files.readString(configPath))
        assertEquals(AtRestProtection.SECRET_SERVICE, AtRestProtection.of(stored("secret_access_key")))
        assertEquals(fieldValue, decoded()?.secret_access_key)
        assertNull(ConfigSecrets.migrateText(Files.readString(configPath), configPath, protector()), "a second start has nothing to do")
    }

    // Review of #1196: a field written into the store by a desktop CLI, read by a process that cannot reach the store.
    @Test
    fun `a field kept in a store that cannot be asked now is a retryable failure, never missing or plaintext`() {
        Files.writeString(configPath, ConfigSecrets.protectText(config(fieldValue), configPath, protector()))
        store.reachable = false

        val e = assertFailsWith<CredentialBackendUnavailableException> { decoded() }
        assertContains(e.message.orEmpty(), "profile 's3a'")
        assertContains(e.message.orEmpty(), "Secret Service")
        assertFalse(fieldValue in e.message.orEmpty())
        assertEquals(Files.readString(configPath), ConfigSecrets.protectText(Files.readString(configPath), configPath, protector()), "left untouched")
    }

    // #1412, D-A: a locked keyring is a store; a plaintext field is refused, as for a failed write, never "protected" plain.
    @Test
    fun `under a locked keyring a plaintext config is refused, not kept plain`() {
        Files.writeString(configPath, config(fieldValue))
        store.locked = true

        assertFailsWith<CredentialBackendUnavailableException> { ConfigSecrets.migrateText(Files.readString(configPath), configPath, protector()) }
        assertFailsWith<CredentialBackendUnavailableException> { ConfigSecrets.protectText(config(fieldValue), configPath, protector()) }
    }

    @Test
    fun `without a Secret Service the plain field stays and is not rewritten on every write`() {
        store.reachable = false
        val text = config(fieldValue)

        assertEquals(text, ConfigSecrets.protectText(text, configPath, protector()))
        assertNull(ConfigSecrets.migrateText(text, configPath, protector()))
    }

    @Test
    fun `without a Secret Service but with the vault seal on the fields are sealed`() {
        store.reachable = false
        sealKey = CredentialSealKey(CredentialSealKey.generateSecret(), enabled = true)
        Files.writeString(configPath, ConfigSecrets.protectText(config(fieldValue), configPath, protector()))

        assertFalse(fieldValue in Files.readString(configPath))
        assertEquals(AtRestProtection.SEALED, AtRestProtection.of(stored("secret_access_key")))
        assertEquals(fieldValue, decoded()?.secret_access_key)
    }

    @Test
    fun `another computer's reference is refused and left untouched, with or without a Secret Service`() {
        for (reachable in listOf(true, false)) {
            store.reachable = reachable
            val text = config("unidrive-dpapi-v1:AAAA")
            val written = ConfigSecrets.protectText(text, configPath, protector())
            Files.writeString(configPath, written)
            assertEquals("unidrive-dpapi-v1:AAAA", stored("secret_access_key"), "reachable=$reachable")
            val e = assertFailsWith<CredentialProtectionException> { decoded() }
            assertContains(e.message.orEmpty(), "another computer")
        }
    }
}

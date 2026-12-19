package org.krost.unidrive.internxt

import kotlinx.serialization.encodeToString
import org.krost.unidrive.CredentialHealth
import org.krost.unidrive.UnidriveJson
import org.krost.unidrive.auth.CredentialBackendUnavailableException
import org.krost.unidrive.auth.CredentialData
import org.krost.unidrive.auth.CredentialProtectionException
import org.krost.unidrive.auth.CredentialProtector
import org.krost.unidrive.internxt.model.InternxtCredentials
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.krost.unidrive.testing.TestScratch

class InternxtProviderFactoryTest {
    private val profileDir = TestScratch.directory("internxt-factory-test")
    private val factory = InternxtProviderFactory(credentialProtector = null)

    @AfterTest
    fun tearDown() {
        profileDir.toFile().deleteRecursively()
    }

    @Test
    fun `description identifies the stored account without authenticating`() {
        val credentials =
            InternxtCredentials(
                jwt = "jwt",
                mnemonic = "mnemonic",
                rootFolderId = "root",
                email = "person@example.com",
            )
        Files.writeString(profileDir.resolve("credentials.json"), UnidriveJson.encodeToString(credentials))

        assertEquals("internxt (person@example.com)", factory.describeConnection(emptyMap(), profileDir))
    }

    @Test
    fun `description handles missing and unreadable credentials`() {
        assertEquals("internxt (no credentials)", factory.describeConnection(emptyMap(), profileDir))
        Files.writeString(profileDir.resolve("credentials.json"), "not json")
        assertEquals("internxt (credentials unreadable)", factory.describeConnection(emptyMap(), profileDir))
    }

    private fun protectorFailing(error: CredentialProtectionException) =
        object : CredentialProtector {
            override fun protect(id: String, plaintext: String): String = plaintext

            override fun decode(id: String, stored: String): CredentialData = throw error

            override fun delete(id: String) = Unit
        }

    // gkrost/unidrive-cli#1166: the start waits only when the store could not be asked. If either test is removed or
    // loosened, a credential whose keyring entry is gone restarts the daemon for ever, or a locked keyring is refused at once.
    @Test
    fun `a keyring that cannot be asked reads as a retryable missing credential`() {
        Files.writeString(profileDir.resolve("credentials.json"), "{}")
        val health = InternxtProviderFactory(protectorFailing(CredentialBackendUnavailableException("keyring locked")))
            .checkCredentialHealth(emptyMap(), profileDir)

        assertEquals(CredentialHealth.Missing("keyring locked", retryable = true), health)
    }

    @Test
    fun `a keyring entry that is gone reads as a final missing credential`() {
        Files.writeString(profileDir.resolve("credentials.json"), "{}")
        val health = InternxtProviderFactory(protectorFailing(CredentialProtectionException("no entry")))
            .checkCredentialHealth(emptyMap(), profileDir)

        assertEquals(CredentialHealth.Missing("no entry", retryable = false), health)
    }

    // #1440 item 1: the creates send the plain name only and no create encrypts a name, so the provider's
    // encryption line must not claim GCM-encrypted names.
    @Test
    fun `the encryption description does not claim encrypted names`() {
        val encryption = factory.metadata.encryption

        assertFalse("GCM" in encryption, "no name is encrypted any more: $encryption")
        assertTrue("names in plain text" in encryption, "the line says the names are not encrypted: $encryption")
    }
}

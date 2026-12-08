package org.krost.unidrive.cli

import kotlinx.serialization.builtins.serializer
import org.krost.unidrive.auth.CredentialData
import org.krost.unidrive.auth.CredentialLockedException
import org.krost.unidrive.auth.CredentialProtector
import org.krost.unidrive.auth.CredentialSeal
import org.krost.unidrive.auth.CredentialStore
import org.krost.unidrive.auth.KeyedCredentialProtector
import org.krost.unidrive.io.OwnerOnly
import org.krost.unidrive.io.VAULT_PASSPHRASE_ENV
import org.krost.unidrive.sync.ProfileInfo
import org.krost.unidrive.sync.RawGeneral
import org.krost.unidrive.sync.Vault
import org.krost.unidrive.testing.TestScratch
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail

class SealingMarkerTest {
    private val dir: Path = TestScratch.directory("sealing-marker")
    private val pass = "sealing-marker-pass-123".toCharArray()
    private val vaultPath: Path get() = dir.resolve("vault.enc")
    private val marker: Path get() = Vault(vaultPath).sealingMarker

    @BeforeTest
    fun setUp() {
        CredentialSeal.clear()
        Vault(vaultPath).init(pass)
    }

    @AfterTest
    fun tearDown() {
        CredentialSeal.clear()
        dir.toFile().deleteRecursively()
    }

    private fun sealOn(enabled: Boolean) {
        val vault = Vault(vaultPath)
        vault.write(pass, withCredentialSeal(vault.read(pass), enabled))
    }

    private fun lockedMain(): Main =
        Main().apply {
            configDir = dir.toString()
            nonInteractive = true
            passphraseSourcesFactory = { PassphraseSources(env = { null }, consolePresent = { false }, consoleRead = { null }) }
        }

    private fun profile() = ProfileInfo("local", "localfs", dir.resolve("local"), null)

    private class RecordingProtector : CredentialProtector {
        val writes = mutableListOf<String>()

        override fun protect(id: String, plaintext: String): String {
            writes += id
            return "platform:$plaintext"
        }

        override fun decode(id: String, stored: String) = CredentialData(stored.removePrefix("platform:"), true)

        override fun delete(id: String) = Unit
    }

    @Test
    fun `seal credentials on writes the marker and off removes it`() {
        assertFalse(Files.exists(marker))
        sealOn(true)
        assertTrue(Files.exists(marker))
        sealOn(false)
        assertFalse(Files.exists(marker))
    }

    @Test
    fun `the migration under the vault policy leaves the marker as the vault says`() {
        val vault = Vault(vaultPath)
        val on = withCredentialSeal(vault.read(pass), true)
        vault.write(pass, on)
        migrateUnderVaultPolicy(dir, on)
        assertTrue(Files.exists(marker))
        val off = withCredentialSeal(on, false)
        vault.write(pass, off)
        migrateUnderVaultPolicy(dir, off)
        assertFalse(Files.exists(marker))
    }

    @Test
    fun `the marker is owner only`() {
        sealOn(true)
        assertEquals(OwnerOnly.Outcome.Unchanged, OwnerOnly.restrictFile(marker))
    }

    @Test
    fun `with the marker and no seal key a start is locked and never falls back`() {
        sealOn(true)
        val main = lockedMain()
        val start = main.resolveDaemonVaultStart(profile(), RawGeneral())
        assertIs<DaemonVaultStart.Locked>(start)
        assertTrue(CredentialSeal.keyRequired())
    }

    @Test
    fun `with the marker and an attached console a start is locked and never reads the console`() {
        sealOn(true)
        val main =
            Main().apply {
                configDir = dir.toString()
                passphraseSourcesFactory =
                    { PassphraseSources(env = { null }, consolePresent = { true }, consoleRead = { fail("the marked start read the console") }) }
            }
        assertIs<DaemonVaultStart.Locked>(main.resolveDaemonVaultStart(profile(), RawGeneral()))
        assertTrue(CredentialSeal.keyRequired())
    }

    @Test
    fun `with the marker and a locked vault a token refresh writes nothing`() {
        sealOn(true)
        lockedMain().resolveDaemonVaultStart(profile(), RawGeneral())
        val inner = RecordingProtector()
        val store = CredentialStore(dir.resolve("local"), "token.json", String.serializer(), { true }, KeyedCredentialProtector(inner))
        assertFailsWith<CredentialLockedException> { store.save("refreshed") }
        assertEquals(emptyList(), inner.writes)
        assertFalse(Files.exists(dir.resolve("local").resolve("token.json")))
    }

    @Test
    fun `an install without the marker keeps todays start and fallback`() {
        val main = lockedMain()
        val start = main.resolveDaemonVaultStart(profile(), RawGeneral())
        assertIs<DaemonVaultStart.Ready>(start)
        assertFalse(CredentialSeal.keyRequired())
        val inner = RecordingProtector()
        CredentialStore(dir.resolve("local"), "token.json", String.serializer(), { true }, KeyedCredentialProtector(inner)).save("refreshed")
        assertEquals(1, inner.writes.size)
    }

    @Test
    fun `a writer already running when the vault locks refuses new writes after it`() {
        sealOn(true)
        // The daemon started unlocked, with the seal key installed, and its writer was live before the lock.
        val started =
            Main().apply {
                configDir = dir.toString()
                nonInteractive = true
                passphraseSourcesFactory = {
                    PassphraseSources(env = { name -> if (name == VAULT_PASSPHRASE_ENV) pass.concatToString() else null }, consolePresent = { false }, consoleRead = { null })
                }
            }
        assertIs<DaemonVaultStart.Ready>(started.resolveDaemonVaultStart(profile(), RawGeneral()))
        assertEquals(true, CredentialSeal.current()?.enabled, "the unlocked start installed the seal key")
        val inner = RecordingProtector()
        val store = CredentialStore(dir.resolve("local"), "token.json", String.serializer(), { true }, KeyedCredentialProtector(inner))
        store.save("while-unlocked")
        assertEquals(1, inner.writes.size, "the writer was live before the lock")

        started.dropVaultData()

        assertEquals(CredentialSeal.Snapshot(key = null, keyRequired = true), CredentialSeal.snapshot(), "the lock published key and policy together")
        // A fresh entry: no sealed file to guard it, so the refusal can only come from the locked policy.
        val other = CredentialStore(dir.resolve("other"), "token.json", String.serializer(), { true }, KeyedCredentialProtector(RecordingProtector()))
        assertFailsWith<CredentialLockedException> { other.save("while-locked") }
        assertFalse(Files.exists(dir.resolve("other").resolve("token.json")))
    }

    @Test
    fun `an unlock of a vault without a seal section ends the locked policy a stale marker published`() {
        // An interrupted first enablement: the marker exists beside the previous vault, which has no seal section.
        org.krost.unidrive.io.createOwnerOnlyFile(marker)
        val main = lockedMain()
        assertIs<DaemonVaultStart.Locked>(main.resolveDaemonVaultStart(profile(), RawGeneral()))
        assertEquals(CredentialSeal.Snapshot(key = null, keyRequired = true), CredentialSeal.snapshot(), "the locked start follows the marker")

        assertIs<VaultUnlockOutcome.Ok>(main.daemonUnlockVault(pass))

        assertFalse(Files.exists(marker), "the unlock's read repaired the stale marker")
        assertEquals(CredentialSeal.Snapshot(key = null, keyRequired = false), CredentialSeal.snapshot(), "key and policy come from the authenticated vault together")
    }

    @Test
    fun `after locked start and successful unlock of a marker-only vault a credential write succeeds in the same process`() {
        org.krost.unidrive.io.createOwnerOnlyFile(marker)
        val main = lockedMain()
        assertIs<DaemonVaultStart.Locked>(main.resolveDaemonVaultStart(profile(), RawGeneral()))
        val inner = RecordingProtector()
        val store = CredentialStore(dir.resolve("local"), "token.json", String.serializer(), { true }, KeyedCredentialProtector(inner))
        assertFailsWith<CredentialLockedException> { store.save("while-locked") }

        assertIs<VaultUnlockOutcome.Ok>(main.daemonUnlockVault(pass))

        store.save("after-unlock")
        assertEquals(1, inner.writes.size)
    }

    @Test
    fun `an unlock of a sealing-on vault installs the key and a lock then requires it again`() {
        sealOn(true)
        val main = lockedMain()
        assertIs<DaemonVaultStart.Locked>(main.resolveDaemonVaultStart(profile(), RawGeneral()))
        assertIs<VaultUnlockOutcome.Ok>(main.daemonUnlockVault(pass))
        assertEquals(true, CredentialSeal.current()?.enabled)
        assertFalse(CredentialSeal.keyRequired())
        main.dropVaultData()
        assertEquals(CredentialSeal.Snapshot(key = null, keyRequired = true), CredentialSeal.snapshot())
    }

    @Test
    fun `a wrong passphrase unlock leaves the locked policy standing`() {
        org.krost.unidrive.io.createOwnerOnlyFile(marker)
        val main = lockedMain()
        main.resolveDaemonVaultStart(profile(), RawGeneral())
        assertIs<VaultUnlockOutcome.BadPassphrase>(main.daemonUnlockVault("not-the-passphrase-123".toCharArray()))
        assertEquals(CredentialSeal.Snapshot(key = null, keyRequired = true), CredentialSeal.snapshot())
    }

    @Test
    fun `a corrupt marker never stops a start`() {
        sealOn(true)
        Files.writeString(marker, "garbage \u0000 not empty")
        val start = lockedMain().resolveDaemonVaultStart(profile(), RawGeneral())
        assertIs<DaemonVaultStart.Locked>(start)
    }
}

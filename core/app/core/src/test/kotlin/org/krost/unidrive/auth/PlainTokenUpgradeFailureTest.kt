package org.krost.unidrive.auth

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.serialization.Serializable
import kotlinx.serialization.serializer
import org.junit.Assume.assumeTrue
import org.krost.unidrive.io.WindowsAclProbe
import org.krost.unidrive.testing.FakeSecretService
import org.krost.unidrive.testing.TestScratch
import org.slf4j.LoggerFactory
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * #1412, owner decisions 2026-12-10 ("warn once and load") and 2026-12-14 (D-A: a locked keyring is not "no store"):
 * - a readable plain token loads where the store refuses to take it (a locked keyring) or where there is no store, made
 *   owner-only and named once in a WARN, and its refresh stays plain;
 * - a new credential, a sealed file and a file kept in the store are refused under a locked keyring, never written plain.
 * A fake store throughout; no test reaches a real keyring.
 */
class PlainTokenUpgradeFailureTest {
    @Serializable
    private data class Tok(val access: String, val refresh: String)

    private val dir: Path = TestScratch.directory("plain-upgrade-failure")
    private val store = FakeSecretService()
    private val token = Tok("access-token-value", "refresh-token-secret")
    private val file: Path get() = dir.resolve("token.json")
    private var sealKey: CredentialSealKey? = null
    private var keyRequired = false

    @AfterTest
    fun tearDown() {
        dir.toFile().deleteRecursively()
    }

    private fun tokenStore(protector: CredentialProtector = sealable()) = CredentialStore(dir, "token.json", serializer<Tok>(), protector = protector)

    private fun sealable(atRest: LinuxAtRestCredentialProtector = store.atRest()) =
        KeyedCredentialProtector(atRest) { CredentialSeal.Snapshot(sealKey, keyRequired) }

    /** A desktop keyring that refuses every write and read: the probe finds [SecretServiceState.LOCKED]. */
    private fun lockKeyring() {
        store.locked = true
    }

    // The save leaves the file owner-only on every platform; only a POSIX file system takes a mode (Windows: an ACL).
    private fun writePlainToken(mode: String = "rw-------") {
        tokenStore(OwnerOnlyFileProtector).save(token)
        if (posix()) Files.setPosixFilePermissions(file, PosixFilePermissions.fromString(mode))
    }

    private fun mode(path: Path) = PosixFilePermissions.toString(Files.getPosixFilePermissions(path))

    /** Runs [block] and returns what it produced (or threw) with every WARN or ERROR logged under `org.krost` meanwhile. */
    private fun <R> warnings(block: () -> R): Pair<Result<R>, List<ILoggingEvent>> {
        val logger = LoggerFactory.getLogger("org.krost") as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        val result =
            try {
                runCatching(block)
            } finally {
                logger.detachAppender(appender)
            }
        return result to appender.list.filter { it.level.isGreaterOrEqual(Level.WARN) }
    }

    private fun text(events: List<ILoggingEvent>) =
        events.joinToString("\n") { e ->
            e.formattedMessage + generateSequence(e.throwableProxy) { it.cause }.joinToString { it.message.orEmpty() }
        }

    private fun posix() = Files.getFileStore(dir).supportsFileAttributeView("posix")

    private fun assumePosix() = assumeTrue("POSIX permissions", posix())

    private fun assumeWindows() = assumeTrue("Windows ACLs only", WindowsAclProbe.isWindows)

    /** Windows: lets Users read [path], so a case can see the owner-only ACL come back. */
    private fun grantUsersRead(path: Path) {
        WindowsAclProbe.grantRead(path, WindowsAclProbe.USERS_SID)
        assertTrue(";BU)" in WindowsAclProbe.dacl(path), "precondition: Users can read the file")
    }

    /** Windows: [path] has a protected DACL for the user, SYSTEM and Administrators only, the form of a POSIX `rw-------`. */
    private fun assertOwnerOnlyAcl(path: Path) {
        val dacl = WindowsAclProbe.dacl(path)
        assertTrue(dacl.startsWith("D:P"), "protected: $dacl")
        assertEquals(setOf(WindowsAclProbe.userSddlSid, "SY", "BA"), WindowsAclProbe.aces(dacl).map { it.substringAfterLast(';') }.toSet(), dacl)
    }

    @Test
    fun `a readable owner-only plain token loads when its protection upgrade fails`() {
        writePlainToken()
        lockKeyring()

        assertEquals(token, tokenStore().load())
    }

    @Test
    fun `a failed protection upgrade leaves the plain file as it was and puts nothing in the store`() {
        writePlainToken()
        val before = Files.readString(file)
        lockKeyring()

        assertEquals(token, tokenStore().load())

        assertEquals(before, Files.readString(file), "the file is not rewritten")
        assertTrue(store.secrets.isEmpty(), "nothing reached the store")
    }

    @Test
    fun `a plain token kept unencrypted is named in one WARN per file and process`() {
        writePlainToken()
        lockKeyring()

        val (first, warnedFirst) = warnings { tokenStore().load() }
        val (second, warnedSecond) = warnings { tokenStore().load() }

        assertEquals(token, first.getOrThrow())
        assertEquals(token, second.getOrThrow())
        assertEquals(1, warnedFirst.size, text(warnedFirst))
        assertEquals(0, warnedSecond.size, text(warnedSecond))
    }

    @Test
    fun `the WARN of a kept plain token carries no token material, no clear path and no protector message`() {
        writePlainToken()
        lockKeyring()

        val (loaded, warned) = warnings { tokenStore().load() }

        assertEquals(token, loaded.getOrThrow())
        val logged = text(warned)
        assertTrue(logged.isNotEmpty(), "the load warns")
        assertFalse("access-token-value" in logged, logged)
        assertFalse("refresh-token-secret" in logged, logged)
        assertFalse(dir.toString() in logged, "the WARN names the file by LogPath, not its clear path: $logged")
        assertFalse("fake Secret Service" in logged, "a protector's message may name a path: fixed text only: $logged")
    }

    @Test
    fun `a plain token kept after a failed upgrade is owner-only`() {
        assumePosix()
        writePlainToken("rw-r--r--")
        lockKeyring()

        assertEquals(token, tokenStore().load())

        assertEquals("rw-------", mode(file))
    }

    // The Windows form of the case above: the kept file gets the owner-only ACL back.
    @Test
    fun `on Windows a plain token kept after a failed upgrade gets an owner-only ACL`() {
        assumeWindows()
        writePlainToken()
        grantUsersRead(file)
        lockKeyring()

        assertEquals(token, tokenStore().load())

        assertOwnerOnlyAcl(file)
    }

    // F1: the #1412 host itself (no store at all) read the plain token as protected: no WARN, the file left as it was.
    @Test
    fun `on a host with no store a plain token is made owner-only and named in one WARN`() {
        assumePosix()
        writePlainToken("rw-r--r--")
        store.reachable = false

        val (loaded, warned) = warnings { tokenStore().load() }

        assertEquals(token, loaded.getOrThrow())
        assertEquals("rw-------", mode(file))
        assertEquals(1, warned.size, text(warned))
    }

    // The Windows form of the case above.
    @Test
    fun `on Windows on a host with no store a plain token gets an owner-only ACL and is named in one WARN`() {
        assumeWindows()
        writePlainToken()
        grantUsersRead(file)
        store.reachable = false

        val (loaded, warned) = warnings { tokenStore().load() }

        assertEquals(token, loaded.getOrThrow())
        assertOwnerOnlyAcl(file)
        assertEquals(1, warned.size, text(warned))
    }

    // F8: the permissions of a link's target are not the token file's to change.
    @Test
    fun `a symlinked plain token is refused, and its target's permissions stay as they were`() {
        assumePosix()
        val target = Files.writeString(dir.resolve("elsewhere.json"), """{"access":"a","refresh":"r"}""")
        Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("rw-r--r--"))
        Files.createSymbolicLink(file, target)
        lockKeyring()

        val (loaded, warned) = warnings { tokenStore().load() }

        assertIs<IOException>(loaded.exceptionOrNull())
        assertEquals("rw-r--r--", mode(target))
        // F5.2: the failure is named by LogPath; an I/O message names the path in clear.
        assertFalse(dir.toString() in text(warned), text(warned))
    }

    @Test
    fun `an unreadable plain token does not load`() {
        writePlainToken()
        lockKeyring()
        val s = tokenStore().apply { readFile = { throw AccessDeniedException(it.toString()) } }

        assertFailsWith<AccessDeniedException> { s.load() }
    }

    // D-A: the refresh of a plain token stays plain where the keyring is locked.
    @Test
    fun `under a locked keyring the refresh of a plain token stays plain and owner-only`() {
        assumePosix()
        writePlainToken("rw-r--r--")
        lockKeyring()
        val refreshed = token.copy(access = "access-after-refresh")

        tokenStore().save(refreshed)

        assertEquals(AtRestProtection.PLAINTEXT, AtRestProtection.ofFile(file))
        assertEquals("rw-------", mode(file))
        assertEquals(refreshed, tokenStore().load())
        assertTrue(store.secrets.isEmpty())
    }

    // The Windows form of the case above.
    @Test
    fun `on Windows under a locked keyring the refresh of a plain token stays plain with an owner-only ACL`() {
        assumeWindows()
        writePlainToken()
        grantUsersRead(file)
        lockKeyring()
        val refreshed = token.copy(access = "access-after-refresh")

        tokenStore().save(refreshed)

        assertEquals(AtRestProtection.PLAINTEXT, AtRestProtection.ofFile(file))
        assertOwnerOnlyAcl(file)
        assertEquals(refreshed, tokenStore().load())
        assertTrue(store.secrets.isEmpty())
    }

    // D-A: a new credential (a sign-in, a re-auth with no file) is not written plain where a keyring exists but is locked.
    @Test
    fun `under a locked keyring a new credential is refused, by a sign-in or a save`() {
        lockKeyring()

        assertFailsWith<CredentialBackendUnavailableException> { tokenStore().saveReplacingSealed(token) }
        assertFailsWith<CredentialBackendUnavailableException> { tokenStore().save(token) }

        assertFalse(Files.exists(file), "no plain file was written")
    }

    // F3 (owner decision 2026-12-14): with sealing on, a refresh the locked keyring refused takes the vault seal over the
    // owner-only file, never plain JSON.
    @Test
    fun `under a locked keyring with sealing on the refresh of a plain token is sealed over the owner-only file`() {
        writePlainToken()
        sealKey = CredentialSealKey(CredentialSealKey.generateSecret(), enabled = true)
        lockKeyring()
        val refreshed = token.copy(access = "access-after-refresh")

        tokenStore().save(refreshed)

        assertEquals(AtRestProtection.SEALED, AtRestProtection.ofFile(file))
        assertFalse("refresh-token-secret" in Files.readString(file))
        assertEquals(refreshed, tokenStore().load(), "and it keeps loading")
    }

    // F3: a token sealed over the owner-only file is refreshed into the same form, and sync keeps reading it.
    @Test
    fun `under a locked keyring with sealing on the refresh of a sealed token stays sealed and keeps loading`() {
        sealKey = CredentialSealKey(CredentialSealKey.generateSecret(), enabled = true)
        store.reachable = false
        tokenStore().save(token)
        assertEquals(AtRestProtection.SEALED, AtRestProtection.ofFile(file))
        store.reachable = true
        lockKeyring()
        val refreshed = token.copy(access = "rotated")

        tokenStore().save(refreshed)

        assertEquals(AtRestProtection.SEALED, AtRestProtection.ofFile(file))
        assertFalse("refresh-token-secret" in Files.readString(file))
        assertEquals(refreshed, tokenStore().load())
        tokenStore().save(refreshed.copy(access = "rotated-again"))
        assertEquals(refreshed.copy(access = "rotated-again"), tokenStore().load())
    }

    // N1: a file sealed over a store reference is never replaced by the seal over the owner-only file, whatever refuses.
    @Test
    fun `with sealing on a file sealed over a store reference is never replaced by a seal over the owner-only file`() {
        sealKey = CredentialSealKey(CredentialSealKey.generateSecret(), enabled = true)
        tokenStore().save(token)
        val before = Files.readString(file)
        assertTrue(before.startsWith(KeyedCredentialProtector.PREFIX + LinuxSecretServiceCredentialProtector.STORED_PREFIX))
        lockKeyring()

        assertFailsWith<CredentialBackendUnavailableException> { tokenStore().save(token.copy(access = "rotated")) }
        assertEquals(before, Files.readString(file), "byte-identical")

        // Even a protector that calls its refusal "kept as it is" does not get the reference replaced.
        val refusing =
            object : CredentialProtector {
                override fun protect(id: String, plaintext: String): String = throw CredentialUpgradeRefusedException("refused (test)")

                override fun decode(id: String, stored: String): CredentialData = CredentialData(stored, true)

                override fun delete(id: String) = Unit
            }
        assertFailsWith<CredentialUpgradeRefusedException> { tokenStore(KeyedCredentialProtector(refusing) { CredentialSeal.Snapshot(sealKey) }).save(token) }
        assertEquals(before, Files.readString(file), "byte-identical")
    }

    // N3(b): sealing off with the key present, a file sealed over the owner-only file is not unsealed under a locked
    // keyring: the refresh is refused and the file stays as it was.
    @Test
    fun `under a locked keyring with sealing off a refresh of a file sealed over the owner-only file is refused`() {
        val secret = CredentialSealKey.generateSecret()
        sealKey = CredentialSealKey(secret, enabled = true)
        store.reachable = false
        tokenStore().save(token)
        val before = Files.readString(file)
        assertEquals(AtRestProtection.SEALED, AtRestProtection.of(before))
        sealKey = CredentialSealKey(secret, enabled = false)
        store.reachable = true
        lockKeyring()

        assertFailsWith<CredentialBackendUnavailableException> { tokenStore().save(token.copy(access = "rotated")) }

        assertEquals(before, Files.readString(file))
    }

    // F2 (D-A): a sign-in brings a new credential: refused under a locked keyring whatever plain file it would replace.
    @Test
    fun `under a locked keyring a sign-in over a plain, an empty or a garbage file is refused`() {
        lockKeyring()
        for (content in listOf("""{"access":"old-access","refresh":"old-refresh"}""", "", "not a credential")) {
            Files.writeString(file, content)

            assertFailsWith<CredentialBackendUnavailableException>(content) { tokenStore().saveReplacingSealed(token) }

            assertEquals(content, Files.readString(file), "the file stays as it was")
        }
    }

    // F2: only a refresh of a file that parses as a credential stays plain.
    @Test
    fun `under a locked keyring a refresh over an empty or a garbage file is refused`() {
        lockKeyring()
        for (content in listOf("", "not a credential")) {
            Files.writeString(file, content)

            assertFailsWith<CredentialBackendUnavailableException>(content) { tokenStore().save(token) }

            assertEquals(content, Files.readString(file))
        }
    }

    @Test
    fun `a Secret Service token whose re-seal fails is never rewritten in plain`() {
        tokenStore().save(token)
        val before = Files.readString(file)
        assertEquals(AtRestProtection.SECRET_SERVICE, AtRestProtection.of(before))
        sealKey = CredentialSealKey(CredentialSealKey.generateSecret(), enabled = true)
        lockKeyring()

        runCatching { tokenStore().load() }

        assertEquals(before, Files.readString(file), "the reference stays")
        assertFalse("refresh-token-secret" in Files.readString(file))
    }

    // F3c: `vault seal-credentials off` rewrites each file platform-only (CredentialFileMigration -> migrate()); under a
    // locked keyring there is no platform form to move to, and the file must stay sealed.
    @Test
    fun `turning sealing off under a locked keyring leaves a sealed token sealed`() {
        val secret = CredentialSealKey.generateSecret()
        sealKey = CredentialSealKey(secret, enabled = true)
        store.reachable = false
        tokenStore().save(token)
        val before = Files.readString(file)
        assertEquals(AtRestProtection.SEALED, AtRestProtection.of(before))
        sealKey = CredentialSealKey(secret, enabled = false)
        store.reachable = true
        lockKeyring()

        val result = CredentialFileMigration.migrate(dir, listOf("token.json"), sealable())

        assertEquals(listOf("token.json"), result.failed)
        assertEquals(before, Files.readString(file), "the sealed file stays")
        assertEquals(token, tokenStore().load(), "and it still reads")
        assertEquals(before, Files.readString(file))
    }

    // F4: a sign-out of a file kept in the store always removes the store's entry, and a failure to do so surfaces.
    @Test
    fun `a sign-out of a token kept in the store removes its entry, or fails and keeps the file`() {
        tokenStore().save(token)
        assertEquals(AtRestProtection.SECRET_SERVICE, AtRestProtection.ofFile(file))
        store.reachable = false

        assertFailsWith<CredentialBackendUnavailableException> { tokenStore().delete() }
        assertTrue(Files.exists(file), "the file stays, so the entry is not orphaned")
        assertTrue(store.secrets.isNotEmpty())

        store.reachable = true
        tokenStore().delete()
        assertFalse(Files.exists(file))
        assertTrue(store.secrets.isEmpty(), "the entry went with the file")
    }

    // The fallback covers a store that refused the write, not the vault-locked policy, which refuses all writes.
    @Test
    fun `a plain token is still refused while sealing is required and the vault is locked`() {
        writePlainToken()
        keyRequired = true

        assertFailsWith<CredentialLockedException> { tokenStore().load() }
    }
}

package org.krost.unidrive.auth

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.serialization.Serializable
import kotlinx.serialization.serializer
import org.junit.Assume.assumeTrue
import org.krost.unidrive.testing.FakeSecretService
import org.krost.unidrive.testing.TestScratch
import org.slf4j.LoggerFactory
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * #1412 (owner decision 2026-12-10, "warn once and load"): a store that answers the probe and then refuses the write
 * (a locked gnome-keyring, which answers a search that has no match) must not stop a readable, owner-only plain token
 * from loading. The file stays as it is, and the load logs one WARN. A protected value is never rewritten in plain.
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

    /** The keyring answers the probe and refuses every write: a locked gnome-keyring as a lookup probe sees it. */
    private fun lockKeyring() {
        store.failProtects = Int.MAX_VALUE
    }

    private fun writePlainToken() = tokenStore(OwnerOnlyFileProtector).save(token)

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
    fun `a failed protection upgrade logs exactly one WARN per load`() {
        writePlainToken()
        lockKeyring()

        repeat(2) { n ->
            val (loaded, warned) = warnings { tokenStore().load() }
            assertEquals(token, loaded.getOrThrow(), "load ${n + 1}")
            assertEquals(1, warned.size, "load ${n + 1}: ${warned.map { it.formattedMessage }}")
        }
    }

    @Test
    fun `the WARN of a failed protection upgrade carries no token material and no clear path`() {
        writePlainToken()
        lockKeyring()

        val (loaded, warned) = warnings { tokenStore().load() }

        assertEquals(token, loaded.getOrThrow())
        val logged =
            warned.joinToString("\n") { e ->
                e.formattedMessage + generateSequence(e.throwableProxy) { it.cause }.joinToString { it.message.orEmpty() }
            }
        assertTrue(logged.isNotEmpty(), "the load warns")
        assertFalse("access-token-value" in logged, logged)
        assertFalse("refresh-token-secret" in logged, logged)
        assertFalse(dir.toString() in logged, "the WARN names the file by LogPath, not its clear path: $logged")
    }

    // The upgrade would have left the file owner-only; keeping it plain must not leave it wider.
    @Test
    fun `a plain token kept after a failed upgrade is owner-only`() {
        assumeTrue("POSIX permissions", Files.getFileStore(dir).supportsFileAttributeView("posix"))
        writePlainToken()
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"))
        lockKeyring()

        assertEquals(token, tokenStore().load())

        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
    }

    @Test
    fun `an unreadable plain token does not load`() {
        writePlainToken()
        lockKeyring()
        val s = tokenStore().apply { readFile = { throw AccessDeniedException(it.toString()) } }

        assertFailsWith<AccessDeniedException> { s.load() }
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

    @Test
    fun `a sealed token whose platform-only rewrite fails is never rewritten in plain`() {
        val secret = CredentialSealKey.generateSecret()
        sealKey = CredentialSealKey(secret, enabled = true)
        store.reachable = false
        tokenStore().save(token)
        val before = Files.readString(file)
        assertEquals(AtRestProtection.SEALED, AtRestProtection.of(before))
        // Sealing turned off: the sealed value reads as unprotected, and the store is asked to take it platform-only.
        sealKey = CredentialSealKey(secret, enabled = false)
        store.reachable = true
        lockKeyring()

        runCatching { tokenStore().load() }

        assertEquals(before, Files.readString(file), "the sealed file stays")
        assertFalse("refresh-token-secret" in Files.readString(file))
    }

    // The fallback covers a store that refused the write, not the vault-locked policy, which refuses all writes.
    @Test
    fun `a plain token is still refused while sealing is required and the vault is locked`() {
        writePlainToken()
        keyRequired = true

        assertFailsWith<CredentialLockedException> { tokenStore().load() }
    }
}

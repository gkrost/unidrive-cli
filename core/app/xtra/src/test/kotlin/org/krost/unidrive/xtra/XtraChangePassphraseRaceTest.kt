package org.krost.unidrive.xtra

import com.google.crypto.tink.InsecureSecretKeyAccess
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.TinkProtoKeysetFormat
import kage.crypto.x25519.X25519Identity
import org.krost.unidrive.testing.TestScratch
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull

/**
 * #1065: a change-passphrase and an import of the same key file must not interleave so that the change writes the key the
 * import retired over the imported one. The age and Tink stores load inside the change, so the load and the write run
 * under the imports' key-file lock; the RSA and symmetric stores re-wrap a key loaded earlier, so under that lock the file
 * must still be the one it was loaded from, or the change is refused.
 */
class XtraChangePassphraseRaceTest {
    private val pass = "race-pass-12345".toCharArray()
    private val newPass = "race-pass-new-678".toCharArray()

    /**
     * Holds the key-file lock of [keyPath], starts [change] on another thread, waits until it blocks on that lock (or ends,
     * when it does not take it), runs [install] as the other run's import, releases. What [change] threw, or null.
     */
    private fun changeWhileLockHeld(
        keyPath: Path,
        change: () -> Unit,
        install: () -> Unit,
    ): Throwable? {
        var failure: Throwable? = null
        val thread = Thread { failure = runCatching(change).exceptionOrNull() }
        withKeyFileLock(keyPath) {
            thread.start()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
            while (thread.isAlive && !waitsForKeyFileLock(thread) && System.nanoTime() < deadline) Thread.sleep(5)
            install()
        }
        thread.join(TimeUnit.MINUTES.toMillis(2))
        return failure
    }

    private fun waitsForKeyFileLock(thread: Thread): Boolean =
        thread.state == Thread.State.BLOCKED && thread.stackTrace.any { it.methodName == "withKeyFileLock" }

    private fun ageKeyFile(
        scratch: Path,
        identity: String,
    ): ByteArray {
        val other = scratch.resolve("other-age.key")
        XtraAgeKeyStore(other).importIdentity(identity, pass)
        return Files.readAllBytes(other)
    }

    @Test
    fun `age change-passphrase waits for the key-file lock, so an identity imported meanwhile is re-wrapped, not lost`() {
        val scratch = TestScratch.directory("xtra-change-race-age")
        val path = scratch.resolve("xtra-age.key")
        XtraAgeKeyStore(path).generate(pass)
        val imported = X25519Identity.Companion.new().encodeToString()
        val importedFile = ageKeyFile(scratch, imported)

        val failure = changeWhileLockHeld(path, { XtraAgeKeyStore(path).changePassphrase(pass, newPass) }) { Files.write(path, importedFile) }

        assertNull(failure, "the change runs after the import, on the imported identity")
        assertEquals(imported, XtraAgeKeyStore(path).exportIdentity(newPass), "the imported identity is installed, under the new passphrase")
    }

    @Test
    fun `Tink change-passphrase waits for the key-file lock, so a keyset imported meanwhile is re-wrapped, not lost`() {
        val scratch = TestScratch.directory("xtra-change-race-tink")
        val path = scratch.resolve("xtra-tink.key")
        XtraTinkKeyStore(path).generate(pass)
        val other = scratch.resolve("other-tink.key")
        XtraTinkKeyStore(other).generate(pass)
        val imported = TinkProtoKeysetFormat.serializeKeyset(XtraTinkKeyStore(other).load(pass), InsecureSecretKeyAccess.get(), RegistryConfiguration.get())
        val importedFile = Files.readAllBytes(other)

        val failure = changeWhileLockHeld(path, { XtraTinkKeyStore(path).changePassphrase(pass, newPass) }) { Files.write(path, importedFile) }

        assertNull(failure, "the change runs after the import, on the imported keyset")
        val installed = TinkProtoKeysetFormat.serializeKeyset(XtraTinkKeyStore(path).load(newPass), InsecureSecretKeyAccess.get(), RegistryConfiguration.get())
        assertContentEquals(imported, installed, "the imported keyset is installed, under the new passphrase")
    }

    private fun rsaKeyFile(scratch: Path): ByteArray {
        val other = scratch.resolve("other.key")
        XtraKeyManager(other).generate(pass)
        return Files.readAllBytes(other)
    }

    @Test
    fun `RSA change-passphrase over a key imported since its load refuses and keeps the imported key`() {
        val scratch = TestScratch.directory("xtra-change-stale-rsa")
        val path = scratch.resolve("xtra.key")
        XtraKeyManager(path).generate(pass)
        val loaded = XtraKeyManager(path).also { it.load(pass) }
        val imported = rsaKeyFile(scratch)
        XtraKeyManager(path).importKey(imported, force = true)

        assertFailsWith<IllegalStateException> { loaded.changePassphrase(newPass) }
        assertContentEquals(imported, Files.readAllBytes(path), "the imported key stays installed")
    }

    @Test
    fun `RSA change-passphrase waits for the key-file lock, so a key installed meanwhile is not overwritten`() {
        val scratch = TestScratch.directory("xtra-change-race-rsa")
        val path = scratch.resolve("xtra.key")
        XtraKeyManager(path).generate(pass)
        val loaded = XtraKeyManager(path).also { it.load(pass) }
        val imported = rsaKeyFile(scratch)

        val failure = changeWhileLockHeld(path, { loaded.changePassphrase(newPass) }) { Files.write(path, imported) }

        assertIs<IllegalStateException>(failure, "the change sees the installed key is not the one it loaded")
        assertContentEquals(imported, Files.readAllBytes(path), "the imported key stays installed")
    }

    private fun symmetricKeyFile(scratch: Path): ByteArray {
        val other = scratch.resolve("other-sym.key")
        XtraSymmetricKeyStore(other).generate(pass)
        return Files.readAllBytes(other)
    }

    @Test
    fun `symmetric change-passphrase over a key imported since its load refuses and keeps the imported key`() {
        val scratch = TestScratch.directory("xtra-change-stale-sym")
        val path = scratch.resolve("xtra-sym.key")
        XtraSymmetricKeyStore(path).generate(pass)
        val loaded = XtraSymmetricKeyStore(path).also { it.load(pass) }
        val imported = symmetricKeyFile(scratch)
        XtraSymmetricKeyStore(path).importKey(imported, force = true)

        assertFailsWith<IllegalStateException> { loaded.changePassphrase(newPass) }
        assertContentEquals(imported, Files.readAllBytes(path), "the imported key stays installed")
    }

    @Test
    fun `symmetric change-passphrase waits for the key-file lock, so a key installed meanwhile is not overwritten`() {
        val scratch = TestScratch.directory("xtra-change-race-sym")
        val path = scratch.resolve("xtra-sym.key")
        XtraSymmetricKeyStore(path).generate(pass)
        val loaded = XtraSymmetricKeyStore(path).also { it.load(pass) }
        val imported = symmetricKeyFile(scratch)

        val failure = changeWhileLockHeld(path, { loaded.changePassphrase(newPass) }) { Files.write(path, imported) }

        assertIs<IllegalStateException>(failure, "the change sees the installed key is not the one it loaded")
        assertContentEquals(imported, Files.readAllBytes(path), "the imported key stays installed")
    }

    @Test
    fun `a loaded symmetric key can change its passphrase twice in a row`() {
        val path = TestScratch.directory("xtra-change-twice").resolve("xtra-sym.key")
        val store = XtraSymmetricKeyStore(path).also { it.generate(pass) }
        store.changePassphrase(newPass)
        store.changePassphrase(pass)
        XtraSymmetricKeyStore(path).load(pass)
    }
}

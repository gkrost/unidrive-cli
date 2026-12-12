package org.krost.unidrive.auth

import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Assume.assumeTrue
import kotlin.test.BeforeTest
import org.krost.unidrive.testing.TestScratch

class LinuxSecretServiceCredentialProtectorTest {
    private val dir = TestScratch.directory("fake-secret-tool")
    private val state = Files.createDirectory(dir.resolve("items"))
    private val labels = Files.createDirectory(dir.resolve("labels"))
    private val unavailable = dir.resolve("unavailable")
    private val hang = dir.resolve("hang")
    private val executable = dir.resolve("secret-tool")

    @BeforeTest
    fun setUp() {
        assumeTrue("Fake secret-tool harness requires Linux", System.getProperty("os.name").lowercase().contains("linux"))
        Files.writeString(
            executable,
            """
            #!/bin/sh
            set -eu
            [ ! -e '$unavailable' ] || { echo 'secret-tool: Cannot autolaunch D-Bus without X11' >&2; exit 1; }
            [ ! -e '$hang' ] || exec sleep 20
            command="${'$'}1"
            shift
            # Items are keyed by the full (application, credential, revision) tuple, as the Secret Service matches them;
            # a store with the same attributes replaces the item. The label is kept beside each item.
            case "${'$'}command" in
              store)
                printf '%s' "${'$'}1" > '$dir'/last-label
                item="${'$'}3.${'$'}5.${'$'}7"
                cat > '$state'/"${'$'}item"
                printf '%s' "${'$'}{1#--label=}" > '$labels'/"${'$'}item"
                ;;
              lookup)
                item="${'$'}2.${'$'}4.${'$'}6"
                [ -f '$state'/"${'$'}item" ] || exit 1
                cat '$state'/"${'$'}item"
                ;;
              clear)
                if [ "${'$'}#" -ge 6 ]; then
                  rm -f '$state'/"${'$'}2.${'$'}4.${'$'}6" '$labels'/"${'$'}2.${'$'}4.${'$'}6"
                else
                  rm -f '$state'/"${'$'}2.${'$'}4."* '$labels'/"${'$'}2.${'$'}4."*
                fi
                ;;
              *) exit 2 ;;
            esac
            """.trimIndent(),
        )
        Files.setPosixFilePermissions(executable, PosixFilePermissions.fromString("rwx------"))
    }

    @AfterTest
    fun cleanup() {
        dir.toFile().deleteRecursively()
    }

    @Test
    fun `stores each version by reference and resolves the referenced secret`() {
        val protector = LinuxSecretServiceCredentialProtector(executable.toString())
        val value = "{\"jwt\":\"private-token\"}"
        val first = protector.protect("/profile/credentials.json", value)
        val second = protector.protect("/profile/credentials.json", "rotated")

        assertNotEquals(first, second)
        assertEquals(value, protector.decode("/profile/credentials.json", first).plaintext)
        assertEquals("rotated", protector.decode("/profile/credentials.json", second).plaintext)
        assertTrue(first.startsWith("unidrive-secret-service-v1:"))
    }

    // #1481: the label is display text in the user's keyring manager, so it names the product; entries are found by their
    // attributes, which stay frozen, so an entry stored under the old label still resolves.
    @Test
    fun `the keyring entry's label names the product`() {
        val protector = LinuxSecretServiceCredentialProtector(executable.toString())
        val stored = protector.protect("/profile/credentials.json", "secret")

        assertEquals("--label=${org.krost.unidrive.ProductNames.PRODUCT_NAME} provider credentials", Files.readString(dir.resolve("last-label")))
        assertEquals("--label=Universal Drive provider credentials", Files.readString(dir.resolve("last-label")))
        assertEquals("secret", protector.decode("/profile/credentials.json", stored).plaintext)
    }

    // #1481: an entry stored before the rename, under the old label, still decodes, because the lookup matches the frozen
    // attributes and never the label; replacing the credential leaves one entry, under the new label.
    @Test
    fun `an entry stored under the old label still decodes, and replacing it leaves one entry under the new label`() {
        val id = "/profile/credentials.json"
        val key = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(id.toByteArray()))
        val revision = "00000000-0000-0000-0000-0000000014a1"
        val item = "${org.krost.unidrive.FrozenNames.SECRET_SERVICE_APPLICATION}.$key.$revision"
        Files.writeString(state.resolve(item), "stored-before-the-rename")
        Files.writeString(labels.resolve(item), "Unidrive provider credentials")
        // The same credential under another application is not this entry: the lookup matches the whole tuple.
        Files.writeString(state.resolve("other-app.$key.00000000-0000-0000-0000-0000000014a2"), "not-ours")
        val protector = LinuxSecretServiceCredentialProtector(executable.toString())
        val oldReference = "${LinuxSecretServiceCredentialProtector.STORED_PREFIX}$revision"

        assertEquals("stored-before-the-rename", protector.decode(id, oldReference).plaintext)
        assertFailsWith<CredentialProtectionException> {
            protector.decode(id, "${LinuxSecretServiceCredentialProtector.STORED_PREFIX}00000000-0000-0000-0000-0000000014a2")
        }

        val newReference = protector.protect(id, "stored-after-the-rename")
        protector.discard(id, oldReference)

        assertEquals("stored-after-the-rename", protector.decode(id, newReference).plaintext)
        val ours = Files.list(state).use { s -> s.map { it.fileName.toString() }.filter { !it.startsWith("other-app.") }.toList() }
        assertEquals(1, ours.size, "one entry for the credential: $ours")
        assertEquals("Universal Drive provider credentials", Files.readString(labels.resolve(ours.single())))
    }

    @Test
    fun `missing or locked Secret Service fails closed`() {
        Files.createFile(unavailable)
        val protector = LinuxSecretServiceCredentialProtector(executable.toString())

        val error = assertFailsWith<CredentialProtectionException> {
            protector.protect("/profile/credentials.json", "secret")
        }

        assertTrue(error.message.orEmpty().contains("unavailable or locked"))
        assertFalse(Files.list(state).use { it.findAny().isPresent })
    }

    @Test
    fun `missing keyring item for a protected marker never falls back to marker text`() {
        val protector = LinuxSecretServiceCredentialProtector(executable.toString())
        val marker = "unidrive-secret-service-v1:00000000-0000-0000-0000-000000000001"

        val error = assertFailsWith<CredentialProtectionException> {
            protector.decode("/profile/credentials.json", marker)
        }

        // gkrost/unidrive-cli#1166: a completed lookup that found nothing is final, never a reason to wait.
        assertFalse(error is CredentialBackendUnavailableException, "an absent entry is not a temporary failure")
        assertTrue(error.message.orEmpty().contains("no entry"))
    }

    @Test
    fun `an unreachable Secret Service is reported as a temporary failure`() {
        Files.createFile(unavailable)
        val protector = LinuxSecretServiceCredentialProtector(executable.toString())
        val marker = "unidrive-secret-service-v1:00000000-0000-0000-0000-000000000001"

        assertFailsWith<CredentialBackendUnavailableException> { protector.decode("/profile/credentials.json", marker) }
    }

    @Test
    fun `a missing secret-tool executable is not a temporary failure`() {
        val protector = LinuxSecretServiceCredentialProtector(dir.resolve("no-such-tool").toString())
        val marker = "unidrive-secret-service-v1:00000000-0000-0000-0000-000000000001"

        val error = assertFailsWith<CredentialProtectionException> { protector.decode("/profile/credentials.json", marker) }
        assertFalse(error is CredentialBackendUnavailableException)
    }

    @Test
    fun `hung Secret Service process is terminated and reported`() {
        Files.createFile(hang)
        val protector = LinuxSecretServiceCredentialProtector(executable.toString(), timeoutSeconds = 1)

        val error = assertFailsWith<CredentialProtectionException> {
            protector.protect("/profile/credentials.json", "secret")
        }

        assertTrue(error.message.orEmpty().contains("timed out"))
        assertTrue(error is CredentialBackendUnavailableException, "a timeout may pass: it is a temporary failure")
    }

    // #1174: the Linux at-rest default asks this before it writes to the store; the probe reads and writes nothing.
    @Test
    fun `the reachability probe tells a store that answers from one that cannot be asked`() {
        assertTrue(LinuxSecretServiceCredentialProtector(executable.toString()).isReachable(), "no such entry is an answer")
        assertFalse(LinuxSecretServiceCredentialProtector(dir.resolve("no-such-tool").toString()).isReachable(), "secret-tool missing")
        Files.createFile(unavailable)
        assertFalse(LinuxSecretServiceCredentialProtector(executable.toString()).isReachable(), "no D-Bus session")
        assertFalse(Files.list(state).use { it.findAny().isPresent }, "the probe stores nothing")
    }

    @Test
    fun `without a Secret Service the at-rest default keeps the value as it is, with one the store holds it`() {
        val reachable = LinuxAtRestCredentialProtector(LinuxSecretServiceCredentialProtector(executable.toString()))
        val reference = reachable.protect("/profile/token.json", "refresh-token-secret")
        assertTrue(reference.startsWith(LinuxSecretServiceCredentialProtector.STORED_PREFIX))
        assertEquals("refresh-token-secret", reachable.decode("/profile/token.json", reference).plaintext)

        Files.createFile(unavailable)
        val absent = LinuxAtRestCredentialProtector(LinuxSecretServiceCredentialProtector(executable.toString()))
        assertEquals("other-secret", absent.protect("/profile/token.json", "other-secret"))
    }

    @Test
    fun `delete succeeds repeatedly when no item matches`() {
        val protector = LinuxSecretServiceCredentialProtector(executable.toString())

        protector.delete("/profile/credentials.json")
        protector.delete("/profile/credentials.json")

        assertFalse(Files.list(state).use { it.findAny().isPresent })
    }
}

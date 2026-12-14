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
    private val locked = dir.resolve("locked")
    private val prompt = dir.resolve("prompt")
    private val storeFails = dir.resolve("store-fails")
    private val lookupFails = dir.resolve("lookup-fails")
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
            # A locked keyring (#1412): a search with no match is answered without unlocking anything, as gnome-keyring
            # does, while a write, or a read of an item that exists, needs the unlock. `locked` refuses it at once (no
            # prompter on a headless host); `prompt` waits for an unlock prompt nobody answers.
            [ ! -e '$prompt' ] || [ "${'$'}1" != store ] || exec sleep 20
            [ ! -e '$locked' ] || [ "${'$'}1" != store ] || { echo 'secret-tool: Cannot create an item in a locked collection' >&2; exit 1; }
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
                # A store that wrote the item and still reports a failure.
                [ ! -e '$storeFails' ] || { echo 'secret-tool: the prompt was dismissed' >&2; exit 1; }
                ;;
              lookup)
                item="${'$'}2.${'$'}4.${'$'}6"
                [ -f '$state'/"${'$'}item" ] || exit 1
                [ ! -e '$locked' ] || { echo 'secret-tool: Cannot get secret of a locked object' >&2; exit 1; }
                [ ! -e '$lookupFails' ] || { echo 'secret-tool: the connection was closed' >&2; exit 1; }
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

    // #1174: the Linux at-rest default asks this before it writes to the store; the probe leaves nothing behind (#1412).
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
        val absent = LinuxAtRestCredentialProtector(protector(noBus))
        assertEquals("other-secret", absent.protect("/profile/token.json", "other-secret"))
    }

    // #1412: a locked gnome-keyring answers a lookup that has no match, so only a write tells it from an open one.
    @Test
    fun `a locked keyring that refuses a write is not reported reachable`() {
        Files.createFile(locked)

        assertFalse(LinuxSecretServiceCredentialProtector(executable.toString()).isReachable())
        assertFalse(Files.list(state).use { it.findAny().isPresent }, "the probe leaves no entry")
    }

    // The environments the probe tells apart (#1412, D-A). A bus address is enough for "a session bus"; nothing connects.
    private val desktop = mapOf("DBUS_SESSION_BUS_ADDRESS" to "unix:path=/nonexistent/bus", "DISPLAY" to ":0", "XDG_SESSION_TYPE" to "x11")
    private val headless = mapOf("DBUS_SESSION_BUS_ADDRESS" to "unix:path=/nonexistent/bus", "XDG_SESSION_TYPE" to "tty")
    private val noBus = mapOf("XDG_RUNTIME_DIR" to "/nonexistent/run")

    private fun protector(
        environment: Map<String, String>,
        tool: java.nio.file.Path = executable,
        timeoutSeconds: Long = 10,
    ) = LinuxSecretServiceCredentialProtector(tool.toString(), timeoutSeconds) { environment[it] }

    private fun noItems() = Files.list(state).use { !it.findAny().isPresent }

    @Test
    fun `the probe tells an open store, a locked desktop keyring, a headless host, no bus and no secret-tool apart`() {
        assertEquals(SecretServiceState.OK, protector(desktop).probe())
        assertEquals(SecretServiceState.NOT_INSTALLED, protector(desktop, dir.resolve("no-such-tool")).probe())
        Files.createFile(locked)
        assertEquals(SecretServiceState.LOCKED, protector(desktop).probe())
        assertEquals(SecretServiceState.LOCKED, protector(mapOf("DBUS_SESSION_BUS_ADDRESS" to "x", "WAYLAND_DISPLAY" to "wayland-0")).probe())
        // The production case: D-Bus activation started a keyring on a server without a desktop session.
        assertEquals(SecretServiceState.HEADLESS, protector(headless).probe())
        assertEquals(SecretServiceState.NO_SESSION_BUS, protector(noBus).probe())
        assertTrue(noItems(), "the probe leaves no entry")
    }

    @Test
    fun `an unanswered unlock prompt is a locked desktop keyring, and a headless host once the timeout passes`() {
        Files.createFile(prompt)

        assertEquals(SecretServiceState.LOCKED, protector(desktop, timeoutSeconds = 1).probe())
        assertEquals(SecretServiceState.HEADLESS, protector(headless, timeoutSeconds = 1).probe())
    }

    @Test
    fun `a hung secret-tool is not reported reachable once the timeout passes`() {
        Files.createFile(hang)

        assertFalse(LinuxSecretServiceCredentialProtector(executable.toString(), timeoutSeconds = 1).isReachable())
    }

    // F5: an entry the store wrote before it reported failure is removed too.
    @Test
    fun `a probe whose store reports failure leaves no entry behind`() {
        Files.createFile(storeFails)

        assertEquals(SecretServiceState.LOCKED, protector(desktop).probe())
        assertTrue(noItems(), "the probe's entry is cleared")
    }

    // F5: the probe clears its own entry by revision, never a real credential's.
    @Test
    fun `the probe leaves an existing entry untouched`() {
        val p = protector(desktop)
        val reference = p.protect("/profile/token.json", "refresh-token-secret")

        assertEquals(SecretServiceState.OK, p.probe())

        assertEquals("refresh-token-secret", p.decode("/profile/token.json", reference).plaintext)
    }

    @Test
    fun `the probe's entry carries its own label`() {
        protector(desktop).probe()

        assertEquals("--label=${org.krost.unidrive.ProductNames.PRODUCT_NAME} reachability probe", Files.readString(dir.resolve("last-label")))
    }

    // F6: a stored copy of a real credential that cannot be read back is not left in the keyring.
    @Test
    fun `a store whose read-back fails leaves no copy of the credential behind`() {
        Files.createFile(lookupFails)

        assertFailsWith<CredentialProtectionException> { protector(desktop).protect("/profile/token.json", "refresh-token-secret") }

        assertTrue(noItems(), "the stored copy is cleared")
    }

    @kotlinx.serialization.Serializable
    private data class Tok(val access: String, val refresh: String)

    private val token = Tok("access-token-value", "refresh-token-secret")

    /** The OneDrive token store as the Linux default builds it, over this fake `secret-tool`, with no vault key. */
    private fun tokenStore(
        profile: java.nio.file.Path,
        environment: Map<String, String>,
        tool: java.nio.file.Path = executable,
        timeoutSeconds: Long = 10,
    ): CredentialStore<Tok> {
        val atRest = LinuxAtRestCredentialProtector(protector(environment, tool, timeoutSeconds))
        return CredentialStore(profile, "token.json", kotlinx.serialization.serializer<Tok>(), protector = KeyedCredentialProtector(atRest) { CredentialSeal.Snapshot() })
    }

    private fun plainTokenProfile(mode: String = "rw-------"): java.nio.file.Path =
        Files.createDirectory(dir.resolve("profile")).also {
            CredentialStore(it, "token.json", kotlinx.serialization.serializer<Tok>()).save(token)
            Files.setPosixFilePermissions(it.resolve("token.json"), PosixFilePermissions.fromString(mode))
        }

    private fun <R> warnings(block: () -> R): Pair<R, List<ch.qos.logback.classic.spi.ILoggingEvent>> {
        val logger = org.slf4j.LoggerFactory.getLogger("org.krost") as ch.qos.logback.classic.Logger
        val appender = ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        val result = try { block() } finally { logger.detachAppender(appender) }
        return result to appender.list.filter { it.level.isGreaterOrEqual(ch.qos.logback.classic.Level.WARN) && it.loggerName == CredentialStore::class.java.name }
    }

    // #1412, as seen on a headless server: gnome-keyring started by D-Bus activation, its login keyring locked, no one
    // to unlock it. F1: the token is made owner-only and named once.
    @Test
    fun `on a headless host with a locked keyring a plain token loads, made owner-only and named in one WARN`() {
        val profile = plainTokenProfile("rw-r--r--")
        Files.createFile(locked)

        val (loaded, warned) = warnings { tokenStore(profile, headless).load() }

        assertEquals(token, loaded)
        assertEquals(1, warned.size, warned.map { it.formattedMessage }.toString())
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(profile.resolve("token.json"))))
    }

    @Test
    fun `on a headless host with a locked keyring a new or refreshed token is saved plain, not refused`() {
        val profile = plainTokenProfile()
        Files.createFile(locked)
        val refreshed = token.copy(access = "access-after-refresh")

        tokenStore(profile, headless).save(refreshed)
        Files.delete(profile.resolve("token.json"))
        tokenStore(profile, headless).saveReplacingSealed(refreshed)

        assertEquals(refreshed, tokenStore(profile, headless).load())
        assertEquals(AtRestProtection.PLAINTEXT, AtRestProtection.ofFile(profile.resolve("token.json")))
        assertTrue(noItems(), "nothing reached the keyring")
    }

    // D-A: on a desktop a locked keyring is a store: the plain token loads and stays plain, a new one is refused.
    @Test
    fun `on a desktop with a locked keyring a plain token loads and a new credential is refused`() {
        val profile = plainTokenProfile()
        Files.createFile(locked)

        assertEquals(token, tokenStore(profile, desktop).load())
        Files.delete(profile.resolve("token.json"))
        assertFailsWith<CredentialBackendUnavailableException> { tokenStore(profile, desktop).saveReplacingSealed(token) }
        assertFalse(Files.exists(profile.resolve("token.json")))
    }

    @Test
    fun `a plain token loads when secret-tool is missing, has no session bus or hangs`() {
        val profile = plainTokenProfile()
        assertEquals(token, tokenStore(profile, desktop, dir.resolve("no-such-tool")).load(), "secret-tool missing")
        Files.createFile(unavailable)
        assertEquals(token, tokenStore(profile, noBus).load(), "no D-Bus session")
        Files.delete(unavailable)
        Files.createFile(hang)
        assertEquals(token, tokenStore(profile, headless, timeoutSeconds = 1).load(), "hung secret-tool")
    }

    // D-B: Internxt keeps the strict store. A legacy plain mnemonic with sealing off is refused on a locked keyring.
    @Test
    fun `an Internxt legacy plain mnemonic is refused on a locked keyring with sealing off`() {
        val profile = Files.createDirectory(dir.resolve("internxt"))
        CredentialStore(profile, "credentials.json", kotlinx.serialization.serializer<Tok>()).save(token)
        val before = Files.readString(profile.resolve("credentials.json"))
        Files.createFile(locked)
        val internxt = KeyedCredentialProtector(LinuxSealFallbackCredentialProtector(protector(desktop), { false })) { CredentialSeal.Snapshot() }

        assertFailsWith<CredentialBackendUnavailableException> {
            CredentialStore(profile, "credentials.json", kotlinx.serialization.serializer<Tok>(), protector = internxt).load()
        }
        assertEquals(before, Files.readString(profile.resolve("credentials.json")))
    }

    @Test
    fun `delete succeeds repeatedly when no item matches`() {
        val protector = LinuxSecretServiceCredentialProtector(executable.toString())

        protector.delete("/profile/credentials.json")
        protector.delete("/profile/credentials.json")

        assertFalse(Files.list(state).use { it.findAny().isPresent })
    }
}

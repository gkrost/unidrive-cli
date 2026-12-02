package org.krost.unidrive.cli

import org.krost.unidrive.auth.CredentialSeal
import org.krost.unidrive.auth.CredentialSealKey
import org.krost.unidrive.auth.KeyedCredentialProtector
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * gkrost/unidrive-cli#1016: what [migrateSealPolicy] does with a profile that a running daemon holds, and with one whose
 * file cannot be rewritten. Temp dirs only; nothing is started (the lock holder is a fake).
 */
class SealMigrationPolicyTest {
    private lateinit var dir: Path
    private val body = """{"accessToken":"TOKEN-SECRET-zzz"}"""

    @BeforeTest
    fun setUp() {
        dir = Files.createTempDirectory("unidrive-seal-policy-")
        Files.writeString(
            dir.resolve("config.toml"),
            """
            [general]

            [providers.running]
            type = "onedrive"
            mode = "mirror"
            sync_root = "${toml(dir.resolve("s1"))}"

            [providers.stopped]
            type = "onedrive"
            mode = "mirror"
            sync_root = "${toml(dir.resolve("s2"))}"

            [providers.broken]
            type = "onedrive"
            mode = "mirror"
            sync_root = "${toml(dir.resolve("s3"))}"
            """.trimIndent(),
        )
        for (name in listOf("running", "stopped", "broken")) {
            Files.createDirectories(dir.resolve(name))
            Files.writeString(dir.resolve(name).resolve("token.json"), body)
        }
        CredentialSeal.install(CredentialSealKey(ByteArray(32) { 5 }, enabled = true))
    }

    @AfterTest
    fun tearDown() {
        CredentialSeal.clear()
        dir.toFile().deleteRecursively()
    }

    private fun holder(it: Path) = if (it.fileName.toString() == "running") ProfileLockHolder.DAEMON else ProfileLockHolder.NONE

    private fun toml(p: Path) = p.toString().replace('\\', '/')

    @Test
    fun `a profile a running daemon holds is pending and its files are not touched`() {
        val report = migrateSealPolicy(dir, lockHolder = ::holder, configProtector = null)
        val running = report.profiles.single { it.name == "running" }
        assertEquals(SealFiles.PENDING, running.files)
        assertEquals("profile_running", running.reason)
        assertEquals(body, Files.readString(dir.resolve("running").resolve("token.json")), "the daemon's file is byte-identical")
    }

    @Test
    fun `a pending profile does not stop the other profiles from migrating`() {
        val report = migrateSealPolicy(dir, lockHolder = ::holder, configProtector = null)
        assertEquals(SealFiles.MIGRATED, report.profiles.single { it.name == "stopped" }.files)
        assertTrue(KeyedCredentialProtector.isSealed(dir.resolve("stopped").resolve("token.json")))
    }

    @Test
    fun `a file that cannot be rewritten is failed and its old content stays intact`() {
        // A sealed value that does not open under this key: the rewrite cannot read it, so nothing is written.
        val damaged = KeyedCredentialProtector.PREFIX + "bm90LWEtc2VhbGVkLXZhbHVl"
        Files.writeString(dir.resolve("broken").resolve("token.json"), damaged)
        CredentialSeal.install(CredentialSealKey(ByteArray(32) { 5 }, enabled = false))
        val report = migrateSealPolicy(dir, lockHolder = ::holder, configProtector = null)
        val broken = report.profiles.single { it.name == "broken" }
        assertEquals(SealFiles.FAILED, broken.files)
        assertEquals("rewrite_failed", broken.reason)
        assertEquals(damaged, Files.readString(dir.resolve("broken").resolve("token.json")))
        assertFalse(report.profiles.single { it.name == "stopped" }.files == SealFiles.FAILED, "another profile is not failed by it")
    }

    @Test
    fun `the json members carry names and tokens only`() {
        val (profiles, configSecrets) = migrateSealPolicy(dir, lockHolder = ::holder, configProtector = null).toJson()
        assertEquals("migrated", configSecrets)
        val text = profiles.toString()
        assertTrue(text.contains("\"files\":\"pending\"") && text.contains("\"reason\":\"profile_running\""), text)
        assertFalse(text.contains("TOKEN-SECRET"), text)
    }
}

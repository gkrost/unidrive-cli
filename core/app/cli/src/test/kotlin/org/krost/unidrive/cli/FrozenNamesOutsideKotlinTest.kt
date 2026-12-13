package org.krost.unidrive.cli

import org.krost.unidrive.FrozenNames
import org.krost.unidrive.sync.IpcServer
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * #1480: the files that cannot reference [FrozenNames] (systemd units, logback.xml, the launcher templates) keep its
 * literals byte for byte, and the IPC socket name is still `unidrive-<disk name>.sock`. FrozenNamesKeepTheirBytesTest pins
 * the constants; this test pins the copies. Removing or loosening it lets a text rename move a credential, a log or a
 * startup cache, or the socket the clients look for.
 */
class FrozenNamesOutsideKotlinTest {
    private fun repoFile(relative: String): String {
        var d: Path? = Path.of(System.getProperty("user.dir")).toAbsolutePath()
        while (d != null) {
            if (Files.exists(d.resolve("dist/install.sh"))) return Files.readString(d.resolve(relative))
            d = d.parent
        }
        error("dist/install.sh not found above ${System.getProperty("user.dir")}")
    }

    @Test
    fun `the systemd units load the vault passphrase under SYSTEMD_CREDENTIAL_VAULT_PASS`() {
        for (unit in listOf("dist/universal-drive.service", "dist/universal-drive@.service")) {
            val directives = repoFile(unit).lines().map { it.trim() }
            assertTrue("LoadCredentialEncrypted=${FrozenNames.SYSTEMD_CREDENTIAL_VAULT_PASS}" in directives, unit)
        }
    }

    @Test
    fun `logback writes the shared log as LOG_FILE_BASE_NAME`() {
        val xml =
            javaClass.classLoader.getResourceAsStream("logback.xml")?.use { String(it.readAllBytes()) }
                ?: fail("logback.xml not on the test classpath")
        assertTrue("<fileNamePattern>\${LOG_DIR}/${FrozenNames.LOG_FILE_BASE_NAME}.%d{yyyy-MM-dd}.log</fileNamePattern>" in xml)
    }

    @Test
    fun `logback writes into the DATA_DIR_NAME folder`() {
        val xml =
            javaClass.classLoader.getResourceAsStream("logback.xml")?.use { String(it.readAllBytes()) }
                ?: fail("logback.xml not on the test classpath")
        assertTrue("<property name=\"LOG_DIR\" value=\"\${LOCALAPPDATA:-\${user.home}/.local/share}/${FrozenNames.DATA_DIR_NAME}\"/>" in xml)
    }

    @Test
    fun `install sh deletes the stale startup caches by AOT_CACHE_FILE and CDS_ARCHIVE_FILE`() {
        val lines = repoFile("dist/install.sh").lines().map { it.trim() }
        assertTrue("rm -f \"\${INSTALL_LIB}/${FrozenNames.CDS_ARCHIVE_FILE}\" \"\${INSTALL_LIB}/${FrozenNames.AOT_CACHE_FILE}\"" in lines)
    }

    @Test
    fun `the launchers name the startup caches AOT_CACHE_FILE and CDS_ARCHIVE_FILE`() {
        val sh = repoFile("dist/launcher/unidrive.sh.tmpl")
        assertTrue("/${FrozenNames.CDS_ARCHIVE_FILE}\"" in sh)
        val ps1 = repoFile("dist/launcher/unidrive.ps1.tmpl")
        assertTrue("'${FrozenNames.AOT_CACHE_FILE}'" in ps1)
        assertTrue("'${FrozenNames.CDS_ARCHIVE_FILE}'" in ps1)
    }

    @Test
    fun `the PowerShell launcher probes the CDS archive with CDS_PROBE_FILE`() {
        assertTrue("'${FrozenNames.CDS_PROBE_FILE}'" in repoFile("dist/launcher/unidrive.ps1.tmpl"))
    }

    @Test
    fun `a profile's socket is named unidrive-disk-name-sock`() {
        // The disk name is the profile's, or its 8-hex hash when the test's temp folder makes the path too long.
        val name = IpcServer.socketBaseName("w")
        assertTrue(Regex("unidrive-(w|[0-9a-f]{8})\\.sock").matches(name), name)
    }
}

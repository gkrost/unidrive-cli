package org.krost.unidrive.cli

import java.nio.file.Files
import java.nio.file.Path
import java.util.HexFormat
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.krost.unidrive.FrozenNames
import org.krost.unidrive.testing.TestScratch

/** Runs against a temp dir only: the real Startup folder and %LOCALAPPDATA%\unidrive are never touched. */
class LegacyLogonEntryTest {
    private lateinit var dir: Path

    @BeforeTest
    fun setUp() {
        dir = TestScratch.directory("legacy-logon-entry")
    }

    @AfterTest
    fun tearDown() {
        dir.toFile().deleteRecursively()
    }

    private companion object {
        // Byte for byte what the deploy task wrote before the tray took autostart over.
        const val DEPLOYED_VBS =
            "Set ws = CreateObject(\"WScript.Shell\")\r\n" +
                "ws.Run \"\"\"\" & \"C:\\\\Users\\\\alice\\\\AppData\\\\Local\\\\unidrive\\\\unidrive-watch.cmd\" & \"\"\"\", 0, False\r\n"

        const val DEPLOYED_WATCH =
            "@echo off\r\n" +
                ":loop\r\n" +
                "powershell -NoProfile -ExecutionPolicy Bypass -File \"C:\\Users\\alice\\AppData\\Local\\unidrive\\unidrive.ps1\" autostart\r\n" +
                "if exist \"C:\\Users\\alice\\AppData\\Local\\unidrive\\stop\" (\r\n" +
                "    del \"C:\\Users\\alice\\AppData\\Local\\unidrive\\stop\"\r\n" +
                "    exit /b 0\r\n" +
                ")\r\n" +
                "set \"exit_code=%ERRORLEVEL%\"\r\n" +
                "if \"%exit_code%\"==\"78\" exit /b 78\r\n" +
                "timeout /t 30 /nobreak >nul\r\n" +
                "goto loop\r\n"

        // #1480: the same two files as the hex of their bytes, which a sed or IDE rename of "unidrive" cannot rewrite.
        // The files are on users' disks; if these pins go, a rename of the matched names makes the cleanup keep them.
        const val DEPLOYED_VBS_HEX =
            "536574207773203d204372656174654f626a6563742822575363726970742e5368656c6c22290d0a77732e52756e2022" +
                "22222220262022433a5c5c55736572735c5c616c6963655c5c417070446174615c5c4c6f63616c5c5c756e6964726976" +
                "655c5c756e6964726976652d77617463682e636d6422202620222222222c20302c2046616c73650d0a"

        const val DEPLOYED_WATCH_HEX =
            "406563686f206f66660d0a3a6c6f6f700d0a706f7765727368656c6c202d4e6f50726f66696c65202d45786563757469" +
                "6f6e506f6c69637920427970617373202d46696c652022433a5c55736572735c616c6963655c417070446174615c4c6f" +
                "63616c5c756e6964726976655c756e6964726976652e70733122206175746f73746172740d0a69662065786973742022" +
                "433a5c55736572735c616c6963655c417070446174615c4c6f63616c5c756e6964726976655c73746f702220280d0a20" +
                "20202064656c2022433a5c55736572735c616c6963655c417070446174615c4c6f63616c5c756e6964726976655c7374" +
                "6f70220d0a2020202065786974202f6220300d0a290d0a7365742022657869745f636f64653d254552524f524c455645" +
                "4c25220d0a6966202225657869745f636f646525223d3d223738222065786974202f622037380d0a74696d656f757420" +
                "2f74203330202f6e6f627265616b203e6e756c0d0a676f746f206c6f6f700d0a"
    }

    @Test
    fun `the vbs an earlier deploy wrote, pinned by its bytes, is still recognised and removed`() {
        val vbs = dir.resolve(FrozenNames.LEGACY_STARTUP_VBS)
        Files.write(vbs, HexFormat.of().parseHex(DEPLOYED_VBS_HEX))

        assertEquals(LegacyLogonEntry.Outcome.REMOVED, LegacyLogonEntry.removeFromStartup(dir))
        assertFalse(Files.exists(vbs))
    }

    @Test
    fun `the restart loop an earlier deploy wrote, pinned by its bytes, is still recognised and removed`() {
        val watch = dir.resolve(FrozenNames.LEGACY_WATCH_CMD)
        Files.write(watch, HexFormat.of().parseHex(DEPLOYED_WATCH_HEX))

        assertEquals(LegacyLogonEntry.Outcome.REMOVED, LegacyLogonEntry.removeWatchWrapper(dir))
        assertFalse(Files.exists(watch))
    }

    @Test
    fun `the vbs an earlier deploy wrote is removed and the rest of the Startup folder stays`() {
        val vbs = dir.resolve("unidrive.vbs")
        Files.writeString(vbs, DEPLOYED_VBS)
        val neighbour = dir.resolve("other-app.lnk")
        Files.writeString(neighbour, "x")

        assertEquals(LegacyLogonEntry.Outcome.REMOVED, LegacyLogonEntry.removeFromStartup(dir))

        assertFalse(Files.exists(vbs))
        assertTrue(Files.exists(neighbour))
    }

    @Test
    fun `a unidrive vbs with other content is not ours and is kept`() {
        val vbs = dir.resolve("unidrive.vbs")
        val edited = DEPLOYED_VBS + "WScript.Echo \"hello\"\r\n"
        Files.writeString(vbs, edited)

        assertEquals(LegacyLogonEntry.Outcome.KEPT_FOREIGN, LegacyLogonEntry.removeFromStartup(dir))

        assertEquals(edited, Files.readString(vbs))
    }

    @Test
    fun `a vbs that starts another program is kept`() {
        val vbs = dir.resolve("unidrive.vbs")
        val other = DEPLOYED_VBS.replace("unidrive-watch.cmd", "something-else.cmd")
        Files.writeString(vbs, other)

        assertEquals(LegacyLogonEntry.Outcome.KEPT_FOREIGN, LegacyLogonEntry.removeFromStartup(dir))

        assertEquals(other, Files.readString(vbs))
    }

    @Test
    fun `no vbs and no Startup folder are both fine`() {
        assertEquals(LegacyLogonEntry.Outcome.ABSENT, LegacyLogonEntry.removeFromStartup(dir))
        assertEquals(LegacyLogonEntry.Outcome.ABSENT, LegacyLogonEntry.removeFromStartup(dir.resolve("missing")))
    }

    @Test
    fun `the restart loop wrapper deploy wrote is removed, an edited one is kept`() {
        val watch = dir.resolve("unidrive-watch.cmd")
        Files.writeString(watch, DEPLOYED_WATCH)
        assertEquals(LegacyLogonEntry.Outcome.REMOVED, LegacyLogonEntry.removeWatchWrapper(dir))
        assertFalse(Files.exists(watch))

        val edited = DEPLOYED_WATCH.replace("autostart", "sync --watch")
        Files.writeString(watch, edited)
        assertEquals(LegacyLogonEntry.Outcome.KEPT_FOREIGN, LegacyLogonEntry.removeWatchWrapper(dir))
        assertEquals(edited, Files.readString(watch))
    }
}

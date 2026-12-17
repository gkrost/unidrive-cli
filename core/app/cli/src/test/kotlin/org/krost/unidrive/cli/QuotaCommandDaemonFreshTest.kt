package org.krost.unidrive.cli

import org.krost.unidrive.sync.IpcEndpoint
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * #1319: plain `quota` asks the running daemon for a fresh read (`quota.refresh`) and prints it; the daemon's cached
 * snapshot (labelled) is the fallback only when the fresh read fails, and when neither answers the caller asks the
 * provider, as before.
 */
class QuotaCommandDaemonFreshTest {
    private val out = ByteArrayOutputStream()
    private val err = ByteArrayOutputStream()

    private fun runPrintFromDaemon(
        refresh: (IpcEndpoint) -> String?,
        status: (IpcEndpoint) -> String?,
    ): Boolean {
        val dir = Files.createTempDirectory("quota-daemon-fresh")
        try {
            System.setOut(PrintStream(out, true, Charsets.UTF_8))
            System.setErr(PrintStream(err, true, Charsets.UTF_8))
            return QuotaCommand().printFromDaemon("p", dir, "Fake Drive", holder = ProfileLockHolder.DAEMON, refresh = refresh, status = status)
        } finally {
            System.setOut(System.out)
            System.setErr(System.err)
            dir.toFile().deleteRecursively()
        }
    }

    // A usable `quota.refresh` reply (the fresh shape the daemon answers, #1555).
    private val fresh =
        """{"ok":true,"quota":{"used_bytes":31,"total_bytes":1073741824,"fetched_at_ms":1700000000000,"stale":false,"error":null},"from_cache":false}"""

    private val cachedStatus =
        """{"ok":true,"provider_name":"Fake Drive","quota":{"used_bytes":31,"total_bytes":1073741824,"fetched_at_ms":1700000000000,"stale":false,"error":null}}"""

    @Test
    fun `quota asks the running daemon for a fresh read and prints it without asking daemon status`() {
        val asked = mutableListOf<String>()

        val printed =
            runPrintFromDaemon(
                refresh = { asked += "quota.refresh"; fresh },
                status = { asked += "daemon.status"; cachedStatus },
            )

        assertTrue(printed, "the fresh reading printed")
        assertEquals(listOf("quota.refresh"), asked, "the daemon is asked for a fresh read first, and only that")
        assertTrue(out.toString(Charsets.UTF_8).startsWith("Storage Quota (Fake Drive):"), out.toString(Charsets.UTF_8))
        assertFalse("cached" in out.toString(Charsets.UTF_8), "a fresh reading is not labelled cached")
        assertEquals("", err.toString(Charsets.UTF_8))
    }

    @Test
    fun `quota prints the daemon's cached snapshot labelled when the fresh read fails`() {
        val asked = mutableListOf<String>()

        val printed =
            runPrintFromDaemon(
                refresh = { asked += "quota.refresh"; null }, // an older daemon that refuses the verb, or none that answers
                status = { asked += "daemon.status"; cachedStatus },
            )

        assertTrue(printed, "the cached snapshot printed")
        assertEquals(listOf("quota.refresh", "daemon.status"), asked, "the cached snapshot is the fallback, asked after the fresh read failed")
        assertTrue(out.toString(Charsets.UTF_8).startsWith("Storage Quota (Fake Drive):"), out.toString(Charsets.UTF_8))
        assertEquals("", err.toString(Charsets.UTF_8), "a cached snapshot that is not stale is not labelled")
    }

    @Test
    fun `quota prints the daemon's cached snapshot labelled stale when that snapshot is stale`() {
        val staleStatus =
            """{"ok":true,"provider_name":"Fake Drive","quota":{"used_bytes":31,"total_bytes":1073741824,"fetched_at_ms":1700000000000,"stale":true,"error":"HTTP 503"}}"""

        val printed =
            runPrintFromDaemon(
                refresh = { null },
                status = { staleStatus },
            )

        assertTrue(printed)
        assertTrue("Storage Quota (Fake Drive, cached):" in out.toString(Charsets.UTF_8), out.toString(Charsets.UTF_8))
        assertTrue("As of:" in out.toString(Charsets.UTF_8), out.toString(Charsets.UTF_8))
        assertTrue("HTTP 503" in err.toString(Charsets.UTF_8), err.toString(Charsets.UTF_8))
    }

    // Invariant: when neither round trip answers, nothing is printed and the caller keeps its provider path.
    @Test
    fun `quota asks the provider itself when the daemon answers neither`() {
        val printed =
            runPrintFromDaemon(
                refresh = { null },
                status = { null },
            )

        assertFalse(printed, "no daemon answer means the provider path runs")
        assertEquals("", out.toString(Charsets.UTF_8))
        assertEquals("", err.toString(Charsets.UTF_8))
    }

    // Invariant: only a daemon holder is asked; no daemon (or another holder) means no IPC.
    @Test
    fun `only a daemon holder is asked for the fresh read`() {
        val dir = Files.createTempDirectory("quota-daemon-fresh-holder")
        try {
            var asked = 0
            val printed =
                QuotaCommand().printFromDaemon(
                    "p",
                    dir,
                    "Fake Drive",
                    holder = ProfileLockHolder.NONE,
                    refresh = { asked++; fresh },
                    status = { asked++; cachedStatus },
                )
            assertFalse(printed)
            assertEquals(0, asked)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}

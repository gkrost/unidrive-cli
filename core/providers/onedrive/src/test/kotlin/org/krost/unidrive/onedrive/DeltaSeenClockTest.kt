package org.krost.unidrive.onedrive

import org.krost.unidrive.testing.TestScratch
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DeltaSeenClockTest {
    private val start = Instant.parse("2026-11-29T10:15:30Z")
    private var now = start
    private val writes = mutableListOf<String>()

    private fun clock(file: Path) =
        DeltaSeenClock(file, now = { now }, write = { path, text ->
            writes += text
            Files.writeString(path, text)
        })

    @Test
    fun `an unchanged cursor is not rewritten`() {
        val file = TestScratch.directory("delta-seen").resolve("delta_last_seen")
        val clock = clock(file)

        assertTrue(clock.record(), "the first pass writes")
        now = start.plusSeconds(60)
        assertEquals(false, clock.record(), "a pass a minute later stamps the same hour")
        now = start.plusSeconds(120)
        assertEquals(false, clock.record())

        assertEquals(1, writes.size, "one write for three passes: $writes")
    }

    @Test
    fun `a cursor stamp that moved to the next hour is written`() {
        val file = TestScratch.directory("delta-seen").resolve("delta_last_seen")
        val clock = clock(file)
        clock.record()

        now = start.plus(Duration.ofHours(1))
        assertTrue(clock.record())

        assertEquals(2, writes.size)
        assertEquals(Instant.parse("2026-11-29T11:00:00Z"), Instant.parse(Files.readString(file)))
    }

    @Test
    fun `the cursor stamp on disk is read once`() {
        val dir = TestScratch.directory("delta-seen")
        val file = dir.resolve("delta_last_seen")
        Files.writeString(file, "2026-10-01T00:00:00Z")
        val clock = clock(file)

        assertEquals(Instant.parse("2026-10-01T00:00:00Z"), clock.lastSeen())
        Files.delete(file)
        assertEquals(Instant.parse("2026-10-01T00:00:00Z"), clock.lastSeen(), "the second call answers from memory")
    }

    @Test
    fun `a missing or unreadable cursor stamp reads as none`() {
        val dir = TestScratch.directory("delta-seen")
        assertNull(clock(dir.resolve("delta_last_seen")).lastSeen())
        Files.writeString(dir.resolve("garbage"), "not a time")
        assertNull(clock(dir.resolve("garbage")).lastSeen())
    }

    @Test
    fun `a stamp already on disk for this hour is not written again after a restart`() {
        val file = TestScratch.directory("delta-seen").resolve("delta_last_seen")
        Files.writeString(file, "2026-11-29T10:00:00Z")

        assertEquals(false, clock(file).record())
        assertEquals(0, writes.size)
    }
}

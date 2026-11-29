package org.krost.unidrive.internxt

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.krost.unidrive.testing.TestScratch

/** gkrost/unidrive-cli#1079: the per-upload tombstone sweep is gated, and one pass reads each sidecar once. */
class UploadTombstoneSweepGateTest {
    private val dir: Path = TestScratch.directory("ud-tomb-gate-")

    @AfterTest
    fun cleanUp() {
        dir.toFile().deleteRecursively()
    }

    private fun seed(n: Int) {
        repeat(n) { Files.writeString(dir.resolve("h$it.json"), "{ torn sidecar") }
    }

    @Test
    fun `a burst of uploads causes one sweep per interval`() {
        val store = UploadTombstoneStore(dir)
        seed(300)
        var now = 1_000L
        repeat(300) { store.gcIfDue(Long.MAX_VALUE, intervalMs = 600_000L, nowMs = { now }) }
        assertEquals(1, store.sweepCount.get(), "the first upload sweeps, the other 299 of the burst do not")

        now += 599_999L
        store.gcIfDue(Long.MAX_VALUE, intervalMs = 600_000L, nowMs = { now })
        assertEquals(1, store.sweepCount.get(), "just inside the interval: still no sweep")

        now += 1L
        store.gcIfDue(Long.MAX_VALUE, intervalMs = 600_000L, nowMs = { now })
        assertEquals(2, store.sweepCount.get(), "the interval elapsed: the next upload sweeps again")
    }

    @Test
    fun `a caller that claims the gate after another's sweep finished does not sweep again`() {
        val store = UploadTombstoneStore(dir)
        seed(1)
        var nested = false
        // The second caller's claim is held back until the first caller's whole sweep has run and released the flag.
        store.beforeSweepClaim = {
            if (!nested) {
                nested = true
                store.gcIfDue(Long.MAX_VALUE, intervalMs = 600_000L, nowMs = { 1_000L })
            }
        }

        store.gcIfDue(Long.MAX_VALUE, intervalMs = 600_000L, nowMs = { 1_000L })

        assertEquals(1, store.sweepCount.get(), "both found the interval due, but only one sweeps in it")
    }

    @Test
    fun `each sidecar is read at most once per sweep`() {
        val store = UploadTombstoneStore(dir)
        seed(300)
        val reads = HashMap<String, Int>()
        store.sidecarReadObserver = { reads.merge(it, 1, Int::plus) }
        // Everything is younger than the grace period unless told otherwise, so age the sidecars past it.
        val old = java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() - 2L * 60L * 60L * 1000L)
        Files.list(dir).use { it.forEach { p -> Files.setLastModifiedTime(p, old) } }

        store.gcIfDue(Long.MAX_VALUE)

        assertEquals(300, reads.size, "the sweep looked at every sidecar")
        assertTrue(reads.values.all { it == 1 }, "and read none of them twice: $reads")
    }

    @Test
    fun `concurrent uploads share one in-flight sweep`() {
        val store = UploadTombstoneStore(dir)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        seed(1)
        store.sidecarReadObserver = {
            entered.countDown()
            release.await(10, TimeUnit.SECONDS)
        }
        val pool = Executors.newFixedThreadPool(2)
        try {
            val old = java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() - 2L * 60L * 60L * 1000L)
            Files.setLastModifiedTime(dir.resolve("h0.json"), old)
            val first = pool.submit { store.gcIfDue(Long.MAX_VALUE, intervalMs = 0L) }
            assertTrue(entered.await(10, TimeUnit.SECONDS), "the first sweep is running")
            // intervalMs = 0 makes a second sweep "due"; only single-flight keeps it out.
            pool.submit { store.gcIfDue(Long.MAX_VALUE, intervalMs = 0L) }.get(10, TimeUnit.SECONDS)
            assertEquals(1, store.sweepCount.get(), "a caller that finds a sweep running returns without sweeping")
            release.countDown()
            first.get(10, TimeUnit.SECONDS)
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }
}

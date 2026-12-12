package org.krost.unidrive.http

import org.junit.Assume
import org.krost.unidrive.testing.TestScratch
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.util.Locale
import kotlin.test.Test

/**
 * #1407: what the staging file costs for a body that arrives in 8 KiB chunks, as the network stack hands it over.
 * Not part of the suite: runs only with UNIDRIVE_BENCH_STAGING=1. UNIDRIVE_BENCH_MB (default 600) is the size of one
 * download, UNIDRIVE_BENCH_RUNS (default 3) the runs after a warm-up. Each line gives wall time and the CPU (user and
 * system) of the writing thread. It uses only the public API of [ResumableStaging], so the same file runs against a
 * build before and after a change of the write path.
 */
class StagingWriteBench {
    @Test
    fun `staging writes`() {
        Assume.assumeTrue(System.getenv("UNIDRIVE_BENCH_STAGING") == "1")
        val mb = System.getenv("UNIDRIVE_BENCH_MB")?.toInt() ?: 600
        val runs = System.getenv("UNIDRIVE_BENCH_RUNS")?.toInt() ?: 3
        val dir = TestScratch.directory("staging-write-bench")
        val chunk = ByteArray(8 * 1024) { (it % 251).toByte() }
        val threads = ManagementFactory.getThreadMXBean()
        try {
            for (run in 0..runs) {
                val destination = dir.resolve("bench-$run.bin")
                val total = mb.toLong() * 1024 * 1024
                val staging = ResumableStaging.open(destination, ResumeIdentity("bench", "v1", total))!!
                val cpu0 = threads.currentThreadCpuTime
                val user0 = threads.currentThreadUserTime
                val t0 = System.nanoTime()
                var written = 0L
                while (written < total) {
                    staging.write(chunk, 0, chunk.size)
                    written += chunk.size
                }
                kotlinx.coroutines.runBlocking { staging.commit(destination) }
                val wallMs = (System.nanoTime() - t0) / 1_000_000
                val cpuMs = (threads.currentThreadCpuTime - cpu0) / 1_000_000
                val userMs = (threads.currentThreadUserTime - user0) / 1_000_000
                check(Files.size(destination) == total)
                Files.delete(destination)
                println(
                    String.format(
                        Locale.ROOT, "STAGING-BENCH %s mb=%d wall_ms=%d cpu_ms=%d user_ms=%d sys_ms=%d",
                        if (run == 0) "warmup" else "run$run", mb, wallMs, cpuMs, userMs, cpuMs - userMs,
                    ),
                )
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}

package org.krost.unidrive.http

import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assume
import org.krost.unidrive.testing.TestScratch
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Locale
import kotlin.test.Test

/**
 * #1406: what the SHA-256 of a downloaded file costs when it is read back from the staged file (the second pass the hydration
 * path made for a row that owes one) and when it is taken as the body is written. Not part of the suite: runs only with
 * UNIDRIVE_BENCH_HASH=1. UNIDRIVE_BENCH_MB (default 600) is the size of one download, UNIDRIVE_BENCH_RUNS (default 3) the runs after a
 * warm-up. Each line gives wall time and the CPU of the whole process (the body source is the same in both variants).
 * The second pass reads a file the page cache still holds; a cold or evicted file makes it slower, so the numbers are a floor.
 */
class StagedHashBench {
    private val os = ManagementFactory.getOperatingSystemMXBean() as com.sun.management.OperatingSystemMXBean

    private fun passOver(file: Path): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(1024 * 1024)
        Files.newInputStream(file).use { input ->
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    @Test
    fun `second pass against hash in the stream`() {
        Assume.assumeTrue(System.getenv("UNIDRIVE_BENCH_HASH") == "1")
        val mb = System.getenv("UNIDRIVE_BENCH_MB")?.toInt() ?: 600
        val runs = System.getenv("UNIDRIVE_BENCH_RUNS")?.toInt() ?: 3
        val dir = TestScratch.directory("staged-hash-bench")
        val chunk = ByteArray(8 * 1024) { (it % 251).toByte() }
        val total = mb.toLong() * 1024 * 1024
        fun body(scope: kotlinx.coroutines.CoroutineScope): ByteChannel {
            val ch = ByteChannel()
            scope.async(kotlinx.coroutines.Dispatchers.IO) {
                var sent = 0L
                while (sent < total) {
                    ch.writeFully(chunk, 0, chunk.size)
                    sent += chunk.size
                }
                ch.close()
            }
            return ch
        }
        try {
            for (variant in listOf("second-pass", "in-stream")) {
                for (run in 0..runs) {
                    val destination = dir.resolve("bench-$variant-$run.bin")
                    var passMs = 0L
                    val cpu0 = os.processCpuTime
                    val t0 = System.nanoTime()
                    val sha =
                        runBlocking {
                            if (variant == "in-stream") {
                                writeStagedDownloadHashing(body(this), destination, total, "bench").sha256
                            } else {
                                writeStagedDownload(body(this), destination, total, "bench")
                                val p0 = System.nanoTime()
                                passOver(destination).also { passMs = (System.nanoTime() - p0) / 1_000_000 }
                            }
                        }
                    val wallMs = (System.nanoTime() - t0) / 1_000_000
                    val cpuMs = (os.processCpuTime - cpu0) / 1_000_000
                    check(Files.size(destination) == total && sha!!.length == 64)
                    Files.delete(destination)
                    println(String.format(Locale.ROOT, "HASH-BENCH %s %s mb=%d wall_ms=%d process_cpu_ms=%d second_pass_ms=%d", variant, if (run == 0) "warmup" else "run$run", mb, wallMs, cpuMs, passMs))
                }
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}

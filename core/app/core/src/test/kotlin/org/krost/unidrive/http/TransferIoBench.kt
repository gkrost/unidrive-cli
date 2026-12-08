package org.krost.unidrive.http

import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.timeout
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.runBlocking
import org.junit.Assume
import org.krost.unidrive.testing.LoopbackTls
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random
import kotlin.test.Test

/**
 * #1365: the loopback measurement behind [CoalescingSslSocketFactory].
 * Not part of the suite: runs only with UNIDRIVE_BENCH_TRANSFER_IO=1. UNIDRIVE_BENCH_MB (default 200) is the size of
 * one upload and one download, UNIDRIVE_BENCH_RUNS (default 3) the runs after a warm-up run, UNIDRIVE_BENCH_VARIANTS
 * (default base,gather; also sockbuf1m) the clients compared. Each line gives wall time, the CPU of the
 * JVM's threads except the server's (user and system), and the count and average size of the plain socket's writes
 * and reads (what `jdk.SocketWrite` / `jdk.SocketRead` see) and of the download's writes into the staging file.
 *
 * Loopback is not a network: on loopback the sender's kernel also does the receiver's work, so system time per MB
 * is higher than on a NIC, and its share says nothing about Windows over Wi-Fi or Ethernet.
 */
class TransferIoBench {
    private data class Variant(
        val name: String,
        val gather: Boolean = false,
        val socketBuffer: Int = 0,
    )

    private data class Cpu(
        val totalNs: Long,
        val userNs: Long,
    )

    private val counts = IoCounts()
    private val fileWrites = AtomicLong()
    private val fileWriteBytes = AtomicLong()
    private val threads = ManagementFactory.getThreadMXBean()

    // CPU of every live thread except the server's: total and user (system = total - user).
    private fun cpu(): Map<Long, Cpu> {
        val ids = threads.allThreadIds
        val infos = threads.getThreadInfo(ids)
        return ids.indices
            .filter { infos[it] != null && !infos[it].threadName.startsWith("loopback-transfer") }
            .associate { ids[it] to Cpu(threads.getThreadCpuTime(ids[it]), threads.getThreadUserTime(ids[it])) }
            .filterValues { it.totalNs >= 0 }
    }

    private fun client(variant: Variant): HttpClient =
        buildUnidriveHttpClient(
            LoopbackTls.clientTls,
            rawSockets = CountingSocketFactory(counts, variant.socketBuffer),
            gatherTlsWrites = variant.gather,
        ) { install(HttpTimeout) }

    private fun measure(
        label: String,
        variant: Variant,
        mb: Long,
        block: () -> Unit,
    ): String {
        counts.reset()
        fileWrites.set(0)
        fileWriteBytes.set(0)
        val before = cpu()
        val t0 = System.nanoTime()
        block()
        val wallMs = (System.nanoTime() - t0) / 1_000_000
        var total = 0L
        var user = 0L
        for ((id, a) in cpu()) {
            val b = before[id] ?: Cpu(0, 0)
            total += a.totalNs - b.totalNs
            user += a.userNs - b.userNs
        }
        val sysMs = (total - user) / 1_000_000
        return String.format(
            Locale.ROOT,
            "%-5s %-10s wall=%6d ms cpu=%6d ms user=%6d sys=%6d (%.2f ms/MB, sys %.2f ms/MB) sock w=%7d avg=%6d r=%7d avg=%6d file w=%6d avg=%6d",
            label,
            variant.name,
            wallMs,
            total / 1_000_000,
            user / 1_000_000,
            sysMs,
            total / 1_000_000.0 / mb,
            sysMs.toDouble() / mb,
            counts.writes.get(),
            counts.averageWrite(),
            counts.reads.get(),
            counts.averageRead(),
            fileWrites.get(),
            if (fileWrites.get() == 0L) 0 else fileWriteBytes.get() / fileWrites.get(),
        )
    }

    @Test
    fun `measure transfer io`() {
        Assume.assumeTrue(System.getenv("UNIDRIVE_BENCH_TRANSFER_IO") == "1")
        val mb = System.getenv("UNIDRIVE_BENCH_MB")?.toLong() ?: 200L
        val runs = System.getenv("UNIDRIVE_BENCH_RUNS")?.toInt() ?: 3
        val all =
            listOf(
                Variant("base"),
                Variant("gather", gather = true),
                Variant("sockbuf1m", socketBuffer = 1024 * 1024),
            )
        val wanted = (System.getenv("UNIDRIVE_BENCH_VARIANTS") ?: "base,gather").split(',').map { it.trim() }.toSet()
        val variants = all.filter { it.name in wanted }
        val size = mb * 1024 * 1024
        val dir = Files.createTempDirectory("ud-bench-1365")
        val file = dir.resolve("up.bin")
        Files.newOutputStream(file).use { out ->
            val block = Random(7).nextBytes(1024 * 1024)
            repeat(mb.toInt()) { out.write(block) }
        }
        val lines = mutableListOf<String>()
        LoopbackTransferServer(size).use { server ->
            // Run 0 is the warm-up (JIT, TLS); the variants alternate within a run so drift hits them alike.
            repeat(runs + 1) { run ->
                for (v in variants) {
                    client(v).use { c ->
                        runBlocking { upload(c, server.port, file, 1) } // the handshake, outside the window
                        lines += "run$run " + measure("up", v, mb) { runBlocking { upload(c, server.port, file, size) } }
                    }
                    client(v).use { c ->
                        runBlocking { upload(c, server.port, file, 1) }
                        lines += "run$run " + measure("down", v, mb) { runBlocking { download(c, server.port, dir.resolve("down.bin"), size) } }
                    }
                }
            }
        }
        val report = lines.joinToString("\n")
        println(report)
        System.getenv("UNIDRIVE_BENCH_OUT")?.let { Files.writeString(Path.of(it), report) }
    }

    // The OneDrive upload session's shape: 10 MiB chunk PUTs of the file, each under the upload watchdog.
    private suspend fun upload(
        c: HttpClient,
        port: Int,
        file: Path,
        size: Long,
    ) {
        val chunk = 10L * 1024 * 1024
        var from = 0L
        while (from < size) {
            val n = minOf(chunk, size - from)
            val progress = UploadProgress(n)
            withUploadWatchdog(progress, UploadWatchdogLimits.DEFAULT.idleWindowMs, 60_000) {
                c.put("https://127.0.0.1:$port/up") {
                    timeout { requestTimeoutMillis = 600_000 }
                    header("Content-Range", "bytes $from-${from + n - 1}/$size")
                    setBody(progressTrackingFileRangeBody(file, from, n, progress))
                }.bodyAsText()
            }
            from += n
        }
    }

    // The OneDrive download's shape: a resumable staging file next to the destination, committed at the end.
    private suspend fun download(
        c: HttpClient,
        port: Int,
        destination: Path,
        size: Long,
    ) {
        c.prepareGet("https://127.0.0.1:$port/down").execute { response ->
            val staging = ResumableStaging.open(destination, ResumeIdentity("id", "v1", size), expectedOffset = 0L)!!
            try {
                staging.append(response.bodyAsChannel()) { _, n ->
                    fileWrites.incrementAndGet()
                    fileWriteBytes.addAndGet(n.toLong())
                }
                check(staging.offset == size) { "got ${staging.offset} of $size" }
                staging.commit(destination)
            } finally {
                staging.release()
            }
        }
        Files.deleteIfExists(destination)
    }
}

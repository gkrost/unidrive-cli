package org.krost.unidrive.cli

import org.junit.Assume.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.krost.unidrive.testing.TestScratch

/**
 * The Linux launcher runs unidrive on the system's JDK and requires Java 25+ (the jar is compiled for it). The template is rendered like the deploys render it
 * and run by the real bash against fake JDKs: each fake `java` prints which JDK it is and its arguments.
 */
class LauncherShTemplateTest {
    private lateinit var dir: Path

    @BeforeTest
    fun setUp() {
        assumeTrue("bash launcher: Linux/macOS only", !System.getProperty("os.name").lowercase().contains("win"))
        dir = TestScratch.directory("launcher-sh")
    }

    @AfterTest
    fun tearDown() {
        if (::dir.isInitialized) dir.toFile().deleteRecursively()
    }

    private fun launcherDir(): Path {
        var d: Path? = Path.of(System.getProperty("user.dir")).toAbsolutePath()
        while (d != null) {
            val candidate = d.resolve("dist/launcher/unidrive.sh.tmpl")
            if (Files.exists(candidate)) return candidate.parent
            d = d.parent
        }
        error("dist/launcher/unidrive.sh.tmpl not found above ${System.getProperty("user.dir")}")
    }

    /** A fake JDK `<root>/<name>` whose `release` says [version]; returns its bin/java. */
    private fun fakeJdk(root: Path, name: String, version: String): Path {
        val home = root.resolve(name)
        Files.createDirectories(home.resolve("bin"))
        Files.writeString(home.resolve("release"), "IMPLEMENTOR=\"fake\"\nJAVA_VERSION=\"$version\"\n")
        val java = home.resolve("bin/java")
        Files.writeString(java, "#!/bin/sh\necho \"JAVA:$name\"\nfor a in \"\$@\"; do echo \"ARG:\$a\"; done\n")
        java.toFile().setExecutable(true)
        return java
    }

    private data class Run(val exit: Int, val java: String?, val args: List<String>, val stderr: String)

    /** Renders the template the way build.gradle.kts / install.sh do and runs it with `java` on PATH -> [pathJava]. */
    private fun run(
        pathJava: Path?,
        vararg passArgs: String,
        env: Map<String, String> = emptyMap(),
        jar: String = "/opt/unidrive.jar",
    ): Run {
        val flags = launcherDir().resolve("jvm-flags.txt").toFile().readLines()
            .map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
        val script = dir.resolve("unidrive")
        Files.writeString(
            script,
            launcherDir().resolve("unidrive.sh.tmpl").toFile().readText()
                .replace("@STATIC_FLAGS_SH@", flags.joinToString(" ") { "\"$it\"" })
                .replace("@JAR@", jar)
                .replace("@COROUTINES_DEBUG_AGENT@", ""),
        )
        val pathBin = Files.createDirectories(dir.resolve("pathbin"))
        Files.deleteIfExists(pathBin.resolve("java"))
        if (pathJava != null) Files.createSymbolicLink(pathBin.resolve("java"), pathJava)
        val pb = ProcessBuilder(listOf("bash", script.toString()) + passArgs)
        pb.environment().apply {
            put("PATH", "$pathBin:/usr/bin:/bin")
            put("UNIDRIVE_JVM_DIR", dir.resolve("jvm").toString())
            put("UNIDRIVE_DIAG_DIR", dir.resolve("diag").toString())
            remove("UNIDRIVE_JAVA")
            putAll(env)
        }
        val err = dir.resolve("stderr.txt")
        val p = pb.redirectError(err.toFile()).start()
        val out = p.inputStream.bufferedReader().readText()
        assertTrue(p.waitFor(30, TimeUnit.SECONDS), "launcher did not finish")
        val lines = out.lines()
        return Run(
            p.exitValue(),
            lines.firstOrNull { it.startsWith("JAVA:") }?.removePrefix("JAVA:"),
            lines.filter { it.startsWith("ARG:") }.map { it.removePrefix("ARG:") },
            Files.readString(err),
        )
    }

    @Test
    fun `a Java 21 on PATH is passed over for the newest 25+ JDK in the JVM folder`() {
        val jvm = dir.resolve("jvm")
        val j21 = fakeJdk(jvm, "jdk-21", "21.0.12")
        fakeJdk(jvm, "jdk-25", "25.0.4")
        fakeJdk(jvm, "jdk-27", "27")
        val r = run(j21, "status")
        assertEquals(0, r.exit, r.stderr)
        assertEquals("jdk-27", r.java)
    }

    @Test
    fun `a 25+ java on PATH is used as is`() {
        val jvm = dir.resolve("jvm")
        val j25 = fakeJdk(jvm, "jdk-25", "25.0.4")
        fakeJdk(jvm, "jdk-27", "27")
        assertEquals("jdk-25", run(j25, "status").java)
    }

    @Test
    fun `UNIDRIVE_JAVA wins over every other candidate`() {
        val jvm = dir.resolve("jvm")
        fakeJdk(jvm, "jdk-25", "25.0.4")
        val chosen = fakeJdk(dir.resolve("elsewhere"), "jdk-25-explicit", "25.0.4")
        val r = run(null, "status", env = mapOf("UNIDRIVE_JAVA" to chosen.toString()))
        assertEquals("jdk-25-explicit", r.java)
    }

    @Test
    fun `a Java older than 25 is refused with an actionable message`() {
        val j17 = fakeJdk(dir.resolve("jvm"), "jdk-21", "21.0.12")
        val r = run(j17, "status")
        assertEquals(1, r.exit)
        assertEquals(null, r.java, "java must not be started")
        assertTrue(r.stderr.contains("needs Java 25 or newer, found Java 21"), r.stderr)
    }

    // -Xms64m: JDK <= 25 otherwise commit 1/64 of RAM as the initial heap; the spike measured a one-shot
    // sync at ~385 MB RSS without it and ~200 MB with it. If this flag is dropped, that footprint returns.
    @Test
    fun `the launcher passes the small initial heap from jvm-flags txt before the jar`() {
        val j25 = fakeJdk(dir.resolve("jvm"), "jdk-25", "25.0.4")
        val r = run(j25, "status")
        assertTrue("-Xms64m" in r.args, r.args.toString())
        assertTrue(r.args.indexOf("-Xms64m") < r.args.indexOf("-jar"), r.args.toString())
        assertEquals(listOf("/opt/unidrive.jar", "status"), r.args.takeLast(2))
    }

    // Java tries IPv4 first by default; on a dual-stack line with a flaky carrier-NAT IPv4 (measured: 58/300
    // IPv4 connects failed, 0/300 IPv6) three failures in a row aborted every first enumeration. If this
    // flag is dropped, such lines lose every long listing again.
    @Test
    fun `the launcher lets the operating system order IPv4 and IPv6`() {
        val j25 = fakeJdk(dir.resolve("jvm"), "jdk-25", "25.0.4")
        val r = run(j25, "status")
        assertTrue("-Djava.net.preferIPv6Addresses=system" in r.args, r.args.toString())
        assertTrue(r.args.indexOf("-Djava.net.preferIPv6Addresses=system") < r.args.indexOf("-jar"), r.args.toString())
    }

    // gkrost/unidrive-cli#522: without the JFR redact key *pass*, a recording of a run whose vault or
    // X-tra passphrase rode the environment (UNIDRIVE_VAULT_PASS, UNIDRIVE_XTRA_PASS, #785) carries the
    // passphrase in cleartext — the JEP 536 default patterns (*password*, *pwd*, *token*, ...) do not
    // match plain PASS, and the option takes one glob, so the family name covers both vars. If this flag
    // is dropped, every shared recording leaks those passphrases again. Java 25 and 26 reject the option
    // ("Unknown argument 'redact-key'") and do not start, so only a 27+ runtime may receive it.
    @Test
    fun `the launcher passes the JFR passphrase redact key to a Java 27 runtime before the jar`() {
        val j27 = fakeJdk(dir.resolve("jvm"), "jdk-27", "27.0.1")
        val r = run(j27, "status")
        assertTrue("-XX:FlightRecorderOptions=redact-key=+*pass*" in r.args, r.args.toString())
        assertTrue(
            r.args.indexOf("-XX:FlightRecorderOptions=redact-key=+*pass*") < r.args.indexOf("-jar"),
            r.args.toString(),
        )
    }

    @Test
    fun `the launcher withholds the JFR redact key from Java 25 and 26 which reject it`() {
        for ((name, version) in listOf("jdk-25" to "25.0.4", "jdk-26" to "26.0.2")) {
            val jdk = fakeJdk(dir.resolve("jvm-$name"), name, version)
            val r = run(jdk, "status")
            assertEquals(0, r.exit, r.stderr)
            assertTrue(r.args.none { it.startsWith("-XX:FlightRecorderOptions") }, "$name: ${r.args}")
        }
    }
    // One FIXED dump file per profile: HotSpot does not overwrite an existing dump, so an OOM restart loop
    // cannot stack a fresh ~2 GB hprof — which holds decrypted tokens — on every restart. The path has no
    // trailing separator, so the JVM treats it as a FILE name and dumps exactly there; the GC log's profile
    // detection names it, one-shots give the default one.
    // GHSA-2gr6: the dump holds the decrypted secrets, so it is off unless UNIDRIVE_HEAP_DUMP=1 asks for it.
    @Test
    fun `the launcher pins the heap dump to one file per profile`() {
        val j25 = fakeJdk(dir.resolve("jvm"), "jdk-25", "25.0.4")
        val asked = mapOf("UNIDRIVE_HEAP_DUMP" to "1")
        fun dumpFile(r: Run): String =
            Path.of(r.args.last { it.startsWith("-XX:HeapDumpPath=") }.removePrefix("-XX:HeapDumpPath=")).fileName.toString()
        assertEquals("heap-work.hprof", dumpFile(run(j25, "-p", "work", "daemon", "run", env = asked)))
        assertEquals("heap-default.hprof", dumpFile(run(j25, "status", env = asked)))
        assertTrue(run(j25, "-p", "work", "daemon", "run", env = asked).args.contains("-XX:+HeapDumpOnOutOfMemoryError"))
    }

    @Test
    fun `the launcher writes no heap dump unless asked for`() {
        val j25 = fakeJdk(dir.resolve("jvm"), "jdk-25", "25.0.4")
        for (env in listOf(emptyMap(), mapOf("UNIDRIVE_HEAP_DUMP" to "yes"))) {
            val args = run(j25, "-p", "work", "daemon", "run", env = env).args
            assertTrue(args.none { it == "-XX:+HeapDumpOnOutOfMemoryError" || it.startsWith("-XX:HeapDumpPath=") }, "no dump for $env: $args")
        }
    }

    @Test
    fun `asked for a heap dump the launcher refuses a diagnostics dir others can read`() {
        val j25 = fakeJdk(dir.resolve("jvm"), "jdk-25", "25.0.4")
        val open = Files.createDirectories(dir.resolve("open-diag"))
        Files.setPosixFilePermissions(open, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"))
        val r = run(j25, "-p", "work", "daemon", "run", env = mapOf("UNIDRIVE_HEAP_DUMP" to "1", "UNIDRIVE_DIAG_DIR" to open.toString()))
        assertTrue(r.args.none { it == "-XX:+HeapDumpOnOutOfMemoryError" }, "no dump into a 755 dir: ${r.args}")
        assertTrue(r.stderr.contains("UNIDRIVE_HEAP_DUMP=1 ignored"), r.stderr)
    }

    // gkrost/unidrive-cli#1028 item 8: an idle daemon returns the heap an upload burst grew through a periodic G1
    // collection; a ~1 s one-shot JVM never reaches the interval, so it does not carry the flag.
    @Test
    fun `the launcher arms the periodic G1 collection for every daemon command`() {
        val j25 = fakeJdk(dir.resolve("jvm"), "jdk-25", "25.0.4")
        for (pass in listOf(arrayOf("daemon", "run"), arrayOf("-p", "work", "daemon", "run"), arrayOf("sync", "--watch"), arrayOf("autostart"))) {
            assertTrue(run(j25, *pass).args.contains("-XX:G1PeriodicGCInterval=300000"), "periodic GC for ${pass.toList()}")
            assertTrue(run(j25, *pass).args.contains("-XX:TrimNativeHeapInterval=60000"), "native heap trim for ${pass.toList()}")
        }
    }

    // The daemon is `sync -w` and `sync --force-delete --watch` too (SyncCommand takes either spelling in any position).
    @Test
    fun `the launcher arms the periodic G1 collection for every spelling of sync watch`() {
        val j25 = fakeJdk(dir.resolve("jvm"), "jdk-25", "25.0.4")
        val spellings = listOf(
            arrayOf("sync", "-w"),
            arrayOf("sync", "--force-delete", "--watch"),
            arrayOf("sync", "--dry-run", "-w", "--force-delete"),
            arrayOf("sync", "-yw"),
            arrayOf("-p", "work", "sync", "--exclude", "*.tmp", "-w"),
            arrayOf("-v", "-p=work", "sync", "work", "--watch"),
        )
        for (pass in spellings) {
            val r = run(j25, *pass)
            assertTrue(r.args.contains("-XX:G1PeriodicGCInterval=300000"), "periodic GC for ${pass.toList()}")
            assertTrue(r.args.contains("-XX:TrimNativeHeapInterval=60000"), "native heap trim for ${pass.toList()}")
            assertTrue(r.args.any { it.startsWith("-Xlog:gc*:file=") }, "GC log for ${pass.toList()}")
        }
    }

    // An option VALUE spelled like a command selected the daemon block for a one-shot: `-p autostart status`.
    @Test
    fun `the launcher does not take an option value for the command`() {
        val j25 = fakeJdk(dir.resolve("jvm"), "jdk-25", "25.0.4")
        val oneShots = listOf(
            arrayOf("-p", "autostart", "status"),
            arrayOf("--provider", "autostart", "ls"),
            arrayOf("-c", "autostart", "status"),
            arrayOf("--config-dir", "daemon", "run", "status"),
            arrayOf("status", "autostart"),
            arrayOf("sync", "--exclude", "-w"),
            arrayOf("sync", "--exclude", "--watch"),
            arrayOf("ls", "--watch"),
        )
        for (pass in oneShots) {
            val r = run(j25, *pass)
            assertTrue(r.args.none { it.startsWith("-XX:G1PeriodicGC") }, "no periodic GC for ${pass.toList()}")
            assertTrue(r.args.none { it.startsWith("-XX:TrimNativeHeap") }, "no native heap trim for ${pass.toList()}")
            assertTrue(r.args.none { it.startsWith("-Xlog:gc*") }, "no GC log for ${pass.toList()}")
        }
    }

    @Test
    fun `the launcher skips the value of every valued global and sync option`() {
        fun names(prefix: String): Set<String> {
            val line = launcherDir().resolve("unidrive.sh.tmpl").toFile().readLines().single { it.trimStart().startsWith(prefix) }
            return Regex("(--?[A-Za-z][A-Za-z-]*)").findAll(line.substringAfter("=(")).map { it.groupValues[1] }.toSet()
        }
        // --profile is no option of Main; the template (and its profile reader) still accepts it as a spelling of -p.
        assertEquals(LauncherValuedOptions.global() + "--profile", names("global_valued=("))
        assertEquals(LauncherValuedOptions.sync(), names("sync_valued=("))
    }

    @Test
    fun `the launcher arms no periodic G1 collection for a one-shot command`() {
        val j25 = fakeJdk(dir.resolve("jvm"), "jdk-25", "25.0.4")
        for (pass in listOf(arrayOf("status"), arrayOf("sync", "--once"), arrayOf("-p", "work", "ls"), arrayOf("daemon", "stop"))) {
            assertTrue(run(j25, *pass).args.none { it.startsWith("-XX:G1PeriodicGC") }, "no periodic GC for ${pass.toList()}")
            assertTrue(run(j25, *pass).args.none { it.startsWith("-XX:TrimNativeHeap") }, "no native heap trim for ${pass.toList()}")
        }
    }

    // gkrost/unidrive-cli#201: the value of a valued option of `daemon run` is not the profile: --upload-concurrency 8
    // made the profile `8`, so every daemon started with that concurrency shared gc-8.log and heap-8.hprof.
    @Test
    fun `the launcher does not take the value of a daemon run option for the profile`() {
        val j25 = fakeJdk(dir.resolve("jvm"), "jdk-25", "25.0.4")
        fun logAndDump(r: Run): Pair<String, String> =
            Path.of(r.args.last { it.startsWith("-Xlog:gc*:file=") }.removePrefix("-Xlog:gc*:file=").substringBefore(":time,")).fileName.toString() to
                Path.of(r.args.last { it.startsWith("-XX:HeapDumpPath=") }.removePrefix("-XX:HeapDumpPath=")).fileName.toString()
        val work = "gc-work.log" to "heap-work.hprof"
        assertEquals(work, logAndDump(run(j25, "-p", "work", "daemon", "run", "--upload-concurrency", "8", env = mapOf("UNIDRIVE_HEAP_DUMP" to "1"))))
        assertEquals(work, logAndDump(run(j25, "-p", "work", "daemon", "run", "--poll-interval", "30", env = mapOf("UNIDRIVE_HEAP_DUMP" to "1"))))
        assertEquals(work, logAndDump(run(j25, "-p", "work", "daemon", "run", "--upload-concurrency", "8", "--poll-interval", "30", env = mapOf("UNIDRIVE_HEAP_DUMP" to "1"))))
        assertEquals(work, logAndDump(run(j25, "-p", "work", "daemon", "run", "--upload-concurrency=8", env = mapOf("UNIDRIVE_HEAP_DUMP" to "1"))))
        assertEquals("gc-y.log" to "heap-y.hprof", logAndDump(run(j25, "daemon", "run", "--upload-concurrency", "8", "y", env = mapOf("UNIDRIVE_HEAP_DUMP" to "1"))))
    }

    @Test
    fun `the launcher skips the value of every valued option of daemon run`() {
        val line = launcherDir().resolve("unidrive.sh.tmpl").toFile().readLines().single { it.trimStart().startsWith("daemon_run_valued=(") }
        val named = Regex("(--[a-z-]+)").findAll(line).map { it.groupValues[1] }.toSet()
        assertEquals(DaemonRunValuedOptions.fromCommand(), named, "valued options of daemon run vs the template: $line")
    }

    // gkrost/unidrive-cli#572: the dynamic CDS archive beside the jar is dumped when a run exits and mapped
    // from the next run on. Its path is per-install stable, and the flags ride only when the jar's folder is
    // writable: an unwritable archive path makes the JVM exit 127 after an otherwise successful run.
    @Test
    fun `the launcher arms the dynamic CDS archive beside a writable jar folder`() {
        val j25 = fakeJdk(dir.resolve("jvm"), "jdk-25", "25.0.4")
        val jarDir = Files.createDirectory(dir.resolve("deploy"))
        val r = run(j25, "status", jar = jarDir.resolve("unidrive.jar").toString())
        assertTrue("-XX:+AutoCreateSharedArchive" in r.args, r.args.toString())
        assertTrue("-XX:SharedArchiveFile=$jarDir/unidrive.jsa" in r.args, r.args.toString())
        assertTrue("-Xlog:cds*=off" in r.args, "the first run's CDS messages stay off stdout: ${r.args}")
        assertTrue(r.args.indexOf("-XX:+AutoCreateSharedArchive") < r.args.indexOf("-jar"), r.args.toString())
    }

    @Test
    fun `the launcher arms no CDS archive when the jar's folder is missing`() {
        val j25 = fakeJdk(dir.resolve("jvm"), "jdk-25", "25.0.4")
        val r = run(j25, "status", jar = dir.resolve("nowhere").resolve("unidrive.jar").toString())
        assertTrue(r.args.none { it.startsWith("-XX:+AutoCreateSharedArchive") || it.startsWith("-XX:SharedArchiveFile=") }, r.args.toString())
    }
}

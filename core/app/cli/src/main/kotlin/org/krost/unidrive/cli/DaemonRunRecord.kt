package org.krost.unidrive.cli

import org.krost.unidrive.io.OwnerOnlyAtomicWrite
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean

/**
 * gkrost/unidrive-cli#37: why a daemon stopped, and whether its previous run stopped in order.
 *
 * The run record is `daemon.run` in the profile's config folder: `pid`, `started` and `clean` as `key=value` lines,
 * written at start with `clean=false` and rewritten with `clean=true` by an orderly stop (for a signal: once the cleanup
 * has finished within its deadline). Writes are serialised and replace the file atomically, owner-only. A hard kill (TerminateProcess
 * on Windows skips the shutdown hooks) leaves it unmarked, and the next start says so in one line. A record that is
 * missing, unreadable or cannot be written never stops a daemon from starting.
 */
internal class DaemonRunRecord(
    private val file: Path,
    private val pid: Long = ProcessHandle.current().pid(),
    private val now: () -> Instant = { Instant.now() },
    private val info: (String) -> Unit = { log.info("{}", it) },
    private val warn: (String) -> Unit = { log.warn("{}", it) },
    private val beforeCommit: (Path) -> Unit = {}, // test seam: runs once the temp file is written, before it replaces the record
) {
    /** What the record of a previous run says. */
    internal data class Previous(val pid: String?, val started: String?, val clean: Boolean, val fatal: String?)

    private val stopLogged = AtomicBoolean(false)
    private var started: String = ""
    private var begun = false
    private var awaitingOutcome = false

    /** Reports an unclean previous run in one line, then writes this run's record (not clean yet). */
    @Synchronized
    fun begin() {
        previous()?.takeUnless { it.clean }?.let {
            warn(
                "the previous daemon did not stop in order (pid ${it.pid ?: "unknown"}, started ${it.started ?: "unknown"}" +
                    (it.fatal?.let { f -> ", ended with $f" } ?: "") + ")",
            )
        }
        started = now().toString()
        begun = true
        write(clean = false, fatal = null)
    }

    /** Runs the serve loop: its return is a requested stop, an error out of it a fatal one (rethrown). */
    @Suppress("TooGenericExceptionCaught")
    fun <T> around(block: () -> T): T {
        val result =
            try {
                block()
            } catch (e: Throwable) {
                fatal(e)
                throw e
            }
        requested()
        return result
    }

    /** A stop seen by the shutdown hook first: SIGTERM, SIGINT, a console event, or an exit. Logs only: the outcome is [settled]. */
    fun signalled() = stop("shutdown hook (signal or exit)", clean = null)

    /** The hook's stop end to end: the reason at once, the mark after [awaitCleanup], clean only if it completed in time. */
    fun onShutdownSignal(awaitCleanup: () -> Boolean) {
        signalled()
        if (awaitCleanup()) settled(clean = true) else settled(clean = false, why = "shutdown timed out")
    }

    /** Writes the outcome of a stop that [signalled] logged; a no-op for any other stop, which wrote its own. */
    @Synchronized
    fun settled(
        clean: Boolean,
        why: String? = null,
    ) {
        if (awaitingOutcome) write(clean, why)
    }

    /** A stop asked for over IPC (`daemon.shutdown`), or the serve loop ending without a signal. */
    fun requested() = stop("daemon.shutdown (or the end of the run)", clean = true)

    /** A stop by an error that ended the run; the record stays unmarked and names the error's type. */
    fun fatal(e: Throwable) = stop("fatal error ${e.javaClass.name}", clean = false, fatal = e.javaClass.name)

    /** Logs the reason of the first stop only, and marks the record clean when the stop was orderly. */
    @Synchronized
    private fun stop(
        reason: String,
        clean: Boolean?,
        fatal: String? = null,
    ) {
        if (!begun || !stopLogged.compareAndSet(false, true)) return
        info("daemon: stopping, reason: $reason")
        if (clean == null) awaitingOutcome = true else write(clean, fatal)
    }

    private fun previous(): Previous? =
        try {
            if (!Files.isRegularFile(file)) {
                null
            } else {
                val kv =
                    Files
                        .readAllLines(file)
                        .mapNotNull { l -> l.indexOf('=').takeIf { it > 0 }?.let { l.substring(0, it) to l.substring(it + 1) } }
                        .toMap()
                if ("clean" !in kv) {
                    warn("the daemon run record $file is unreadable; ignored")
                    null
                } else {
                    Previous(kv["pid"], kv["started"], kv["clean"] == "true", kv["fatal"])
                }
            }
        } catch (e: java.io.IOException) {
            warn("the daemon run record $file is unreadable (${e.javaClass.simpleName}); ignored")
            null
        }

    private fun write(
        clean: Boolean,
        fatal: String?,
    ) {
        try {
            val text = listOfNotNull("pid=$pid", "started=$started", "clean=$clean", fatal?.let { "fatal=$it" }).joinToString("\n", postfix = "\n")
            OwnerOnlyAtomicWrite.replace(file, text.toByteArray(Charsets.UTF_8), beforeCommit = beforeCommit)
        } catch (e: java.io.IOException) {
            warn("the daemon run record $file could not be written (${e.javaClass.simpleName})")
        }
    }

    companion object {
        const val FILE_NAME = "daemon.run"
        private val log = LoggerFactory.getLogger(DaemonRunRecord::class.java)
    }
}

package org.krost.unidrive.cli

import org.krost.unidrive.io.OwnerOnlyAtomicWrite
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * gkrost/unidrive-cli#37: why a daemon stopped, and whether its previous run stopped in order.
 *
 * The run record is `daemon.run` in the profile's config folder: `pid`, `started`, `last_seen` and `clean` as `key=value`
 * lines, written at start with `clean=false` and rewritten with `clean=true` by an orderly stop (for a signal: once the
 * cleanup has finished within its deadline). While the run is alive, [touch] rewrites it with the current `last_seen`
 * ([TOUCH_INTERVAL_MS], the health line's cadence), so a run that did not stop in order says when it was last alive.
 * Writes are serialised and replace the file atomically, owner-only. A hard kill (TerminateProcess
 * on Windows skips the shutdown hooks) leaves it unmarked, and the next start says so in one line. A record that is
 * missing, unreadable or cannot be written never stops a daemon from starting — nor breaks a touch.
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
    internal data class Previous(val pid: String?, val started: String?, val lastSeen: String?, val clean: Boolean, val fatal: String?)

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
                    (it.lastSeen?.let { ls -> ", last seen $ls" } ?: "") +
                    (it.fatal?.let { f -> ", ended with $f" } ?: "") + ")",
            )
        }
        started = now().toString()
        begun = true
        write(clean = false, fatal = null)
    }

    /**
     * issue#37: rewrites the record with the current `last_seen`, so a run that did not stop in order says when it
     * was last alive. A no-op before [begin] and once a stop was seen (it can never overwrite the stop's outcome).
     * Like every write of the record, a failing one is a warn line, never a break of the run.
     */
    @Suppress("TooGenericExceptionCaught")
    @Synchronized
    fun touch() {
        if (!begun || stopLogged.get()) return
        runCatching { write(clean = false, fatal = null, lastSeen = now().toString()) }
            .onFailure { warn("the daemon run record $file could not be touched (${it.javaClass.simpleName})") }
    }

    /** issue#37: [touch] every [intervalMs] on a daemon thread of its own, until the process ends; late touches are no-ops. */
    fun touchEvery(intervalMs: Long) {
        thread(isDaemon = true, name = "daemon-run-record-touch") {
            while (true) {
                Thread.sleep(intervalMs)
                touch()
            }
        }
    }

    /** issue#37: who asked for the stop over IPC, read once the run ends ([requested] names it); the command wires it to the runtime. */
    internal var requestedBy: () -> String? = { null }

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
        requested(requestedBy())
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

    /** A stop asked for over IPC (`daemon.shutdown`, asked by [by] — the client's name and scope), or the serve loop ending without a signal. */
    fun requested(by: String? = null) = stop("daemon.shutdown (or the end of the run)" + (by?.let { ", asked by $it" } ?: ""), clean = true)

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
                    Previous(kv["pid"], kv["started"], kv["last_seen"], kv["clean"] == "true", kv["fatal"])
                }
            }
        } catch (e: java.io.IOException) {
            warn("the daemon run record $file is unreadable (${e.javaClass.simpleName}); ignored")
            null
        }

    private fun write(
        clean: Boolean,
        fatal: String?,
        lastSeen: String? = null,
    ) {
        try {
            val text =
                listOfNotNull("pid=$pid", "started=$started", lastSeen?.let { "last_seen=$it" }, "clean=$clean", fatal?.let { "fatal=$it" })
                    .joinToString("\n", postfix = "\n")
            OwnerOnlyAtomicWrite.replace(file, text.toByteArray(Charsets.UTF_8), beforeCommit = beforeCommit)
        } catch (e: java.io.IOException) {
            warn("the daemon run record $file could not be written (${e.javaClass.simpleName})")
        }
    }

    companion object {
        const val FILE_NAME = "daemon.run"

        /** issue#37: how often the run's `last_seen` is rewritten — the health line's cadence (`daemon run` passes the same). */
        const val TOUCH_INTERVAL_MS: Long = 60_000L

        private val log = LoggerFactory.getLogger(DaemonRunRecord::class.java)
    }
}

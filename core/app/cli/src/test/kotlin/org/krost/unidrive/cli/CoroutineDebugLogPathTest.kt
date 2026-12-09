package org.krost.unidrive.cli

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.debug.DebugProbes
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.krost.unidrive.io.LogPath
import org.krost.unidrive.testing.TestScratch
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * #1161 (S7, `cli` group, review of #1420): the dump-trigger WARN of the coroutine-debug watcher names the
 * trigger's path only as its `LogPath` hash — the failure's message wraps the clear path (a delete failure's
 * `FileSystemException` text carries it), so at WARN only its simple name stands (D2); the clear path and the
 * full message stay on the DEBUG line beside it.
 */
class CoroutineDebugLogPathTest {
    private lateinit var dir: Path
    private lateinit var trigger: Path
    private lateinit var appender: ListAppender<ILoggingEvent>

    @AfterTest
    fun tearDown() {
        CoroutineDebug.onFailure = { _, _ -> }
        (LoggerFactory.getLogger(CoroutineDebug::class.java) as Logger).detachAppender(appender)
        appender.stop()
        runCatching { DebugProbes.uninstall() }
    }

    /** Starts the watcher on a trigger that cannot be deleted (a non-empty folder) and waits for its failure. */
    private suspend fun watchUndeletableTrigger() {
        CoroutineDebug.install()
        dir = TestScratch.directory("coroutine-logpath-test")
        trigger = dir.resolve(CoroutineDebug.TRIGGER_FILE_NAME)
        Files.createDirectory(trigger)
        Files.writeString(trigger.resolve("child"), "x")
        val logger = LoggerFactory.getLogger(CoroutineDebug::class.java) as Logger
        appender = ListAppender<ILoggingEvent>().also { it.start() }
        logger.addAppender(appender)
        val deleteFailed = CompletableDeferred<Unit>()
        CoroutineDebug.onFailure = { what, _ -> if (what == "delete trigger") deleteFailed.complete(Unit) }
        // The watcher gets a thread of its own, like CoroutineDebugTest: a busy shared pool could delay its 2 s poll.
        val watcherThread =
            Executors.newSingleThreadExecutor { Thread(it, "coroutine-logpath-watcher-test").apply { isDaemon = true } }
        val scope = CoroutineScope(watcherThread.asCoroutineDispatcher())
        try {
            CoroutineDebug.watchForDumpRequests(dir, scope)
            // The hook runs after the WARN and the DEBUG line are logged, so both are captured on return.
            withTimeout(20_000) { deleteFailed.await() }
        } finally {
            scope.cancel()
            watcherThread.shutdownNow()
        }
    }

    private fun warnLine(): String =
        appender.list
            .first { it.level == ch.qos.logback.classic.Level.WARN && it.formattedMessage.contains("dump trigger") }
            .formattedMessage

    private fun debugLine(): String =
        appender.list
            .first { it.level == ch.qos.logback.classic.Level.DEBUG && it.formattedMessage.contains("dump trigger") }
            .formattedMessage

    @Test
    fun `an_undeletable_dump_trigger_warns_with_the_path_hash_and_no_clear_path`() = runBlocking {
        watchUndeletableTrigger()

        val warn = warnLine()
        assertTrue(warn.contains(LogPath.of(trigger)), warn)
        assertFalse(warn.contains(trigger.toString()), warn)
        assertFalse(warn.contains("Directory not empty"), warn)
    }

    @Test
    fun `an_undeletable_dump_trigger_logs_the_clear_path_and_the_reason_at_debug`() = runBlocking {
        watchUndeletableTrigger()

        val debug = debugLine()
        assertTrue(debug.contains(trigger.toString()), debug)
    }
}

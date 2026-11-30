package org.krost.unidrive.cli

import ch.qos.logback.classic.LoggerContext
import org.krost.unidrive.testing.TestScratch
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * gkrost/unidrive-cli#1121 (#225): the build and profile of a daemon are logback context properties printed by the log
 * pattern, so a line from any thread names them, and two daemons (two processes, two logger contexts) tell apart.
 */
class LogContextPropertyTest {
    private lateinit var dir: Path
    private val contexts = mutableListOf<LoggerContext>()

    @BeforeTest
    fun setUp() {
        dir = TestScratch.directory("log-context-property-test")
    }

    @AfterTest
    fun tearDown() {
        contexts.forEach { it.stop() }
        runCatching { dir.toFile().deleteRecursively() }
    }

    /** What a daemon of [profile] writes into its own log from a thread that is no coroutine and has no MDC, as one line. */
    private fun lineOfBareThread(profile: String): String {
        val context = LoggerContext().also { contexts += it; it.setMDCAdapter(ch.qos.logback.classic.util.LogbackMDCAdapter()) }
        val logger = context.getLogger("org.krost.unidrive.probe")
        context.getLogger(ch.qos.logback.classic.Logger.ROOT_LOGGER_NAME).addAppender(LogOwnership.ownedAppender(context, dir, profile, retention = false))
        stampDaemonLog(profile, context)
        val bare = Thread({ logger.info("from a bare thread") }, "bare-$profile")
        bare.start()
        bare.join()
        context.stop()
        return Files.readAllLines(dir.resolve(LogOwnership.ownedFileName(profile))).single()
    }

    @Test
    fun `a line of a thread outside any coroutine context names the daemon's profile and build`() {
        val line = lineOfBareThread("alpha")
        assertTrue(line.contains("[${BuildInfo.COMMIT}] [alpha] "), line)
    }

    @Test
    fun `two daemons' lines are told apart by their profile`() {
        val alpha = lineOfBareThread("alpha")
        val beta = lineOfBareThread("beta")
        assertTrue(alpha.contains("[alpha]") && !alpha.contains("[beta]"), alpha)
        assertTrue(beta.contains("[beta]") && !beta.contains("[alpha]"), beta)
    }

    @Test
    fun `the shipped log patterns print the properties and no longer the MDC keys of build and profile`() {
        val xml = javaClass.getResource("/logback.xml")!!.readText()
        val patterns = Regex("<pattern>(.*)</pattern>").findAll(xml).map { it.groupValues[1] }.toList()
        assertEquals(3, patterns.size)
        for (pattern in patterns) {
            assertTrue(pattern.contains("%property{build}") && pattern.contains("%property{profile}"), pattern)
            assertFalse(pattern.contains("%X{build") || pattern.contains("%X{profile"), pattern)
        }
    }
}

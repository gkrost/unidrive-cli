package org.krost.unidrive.hydration

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.runBlocking
import org.krost.unidrive.CloudItem
import org.krost.unidrive.NameRefusedException
import org.krost.unidrive.io.LogPath
import org.slf4j.LoggerFactory
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * #1161 (S7, `hydration` group): the `#22` scope-root WARN lines name the root — a cloud path — only as its
 * `LogPath` hash. The create failure's message can carry a provider body with names in it, so at WARN only its kind
 * stands; the reason token of a name refusal is a fixed word and stays. The clear values stay on the DEBUG line
 * beside each WARN. Four sites, one representative per argument shape (count; failure message; refusal reason;
 * sibling name).
 */
class ScopeRootLogPathTest {
    private lateinit var appender: ListAppender<ILoggingEvent>
    private val logger = LoggerFactory.getLogger(ScopeRootCreator::class.java) as Logger
    private val root = "/docs"

    /** An ops stand-in whose listing of the root's parent throws, so the create fails the name-free way. */
    private class FailingOps(private val failure: Exception) : ScopeRootCreator.Ops {
        override fun creatableRoots(): Set<String> = setOf("/docs")
        override fun hasRemoteRow(path: String): Boolean = false
        override fun isNameBlocked(path: String): Boolean = false
        override suspend fun listChildren(path: String): List<CloudItem> = throw failure
        override suspend fun createFolder(path: String): CloudItem = error("not used")
        override suspend fun adoptExisting(path: String): ExistingFolder = error("not used")
        override fun recordRefused(
            path: String,
            reason: String,
            sibling: String?,
        ) = Unit
        override fun folderChanged(parent: String) = Unit
    }

    @BeforeTest
    fun setUp() {
        appender = ListAppender<ILoggingEvent>().also { it.start() }
        logger.addAppender(appender)
    }

    @AfterTest
    fun tearDown() {
        logger.detachAppender(appender)
        appender.stop()
    }

    private fun line(
        level: Level,
        marker: String,
    ): String = appender.list.first { it.level == level && it.formattedMessage.contains(marker) }.formattedMessage

    private suspend fun failTimes(times: Int) {
        val creator = ScopeRootCreator(FailingOps(IllegalStateException("listing blew up (test)")), logger)
        repeat(times) { creator.createMissing() }
    }

    @Test
    fun `a_scope_root_given_up_on_warns_with_the_root_hash_and_no_clear_path`() = runBlocking {
        failTimes(times = 3) // MAX_CONSECUTIVE_FAILURES

        val warn = line(Level.WARN, "failed 3 enumerations in a row")
        assertTrue(warn.contains(LogPath.of(root)), warn)
        assertFalse(warn.contains(root), warn)
    }

    @Test
    fun `a_scope_root_given_up_on_logs_the_root_at_debug`() = runBlocking {
        failTimes(times = 3) // MAX_CONSECUTIVE_FAILURES

        assertTrue(line(Level.DEBUG, "failed 3 enumerations in a row").contains(root))
    }

    @Test
    fun `a_failing_scope_root_warns_with_the_root_hash_and_neither_the_clear_path_nor_the_message`() = runBlocking {
        ScopeRootCreator(FailingOps(IllegalStateException("listing blew up (test)")), logger).createMissing()

        val warn = line(Level.WARN, "could not be created")
        assertTrue(warn.contains(LogPath.of(root)), warn)
        assertFalse(warn.contains(root), warn)
        assertFalse(warn.contains("listing blew up"), warn)
    }

    @Test
    fun `a_failing_scope_root_logs_the_root_and_the_message_at_debug`() = runBlocking {
        ScopeRootCreator(FailingOps(IllegalStateException("listing blew up (test)")), logger).createMissing()

        val debug = line(Level.DEBUG, "could not be created")
        assertTrue(debug.contains(root), debug)
        assertTrue(debug.contains("listing blew up"), debug)
    }

    @Test
    fun `a_refused_scope_root_warns_with_the_level_hash_and_no_clear_path`() = runBlocking {
        val ops = RefusingOps()
        ScopeRootCreator(ops, logger).createMissing()

        val warn = line(Level.WARN, "refuses the scope root folder")
        assertTrue(warn.contains(LogPath.of(ops.blockedLevel)), warn)
        assertFalse(warn.contains(ops.blockedLevel), warn)
        assertTrue(warn.contains("similar_name"), warn)
    }

    @Test
    fun `a_refused_scope_root_logs_the_level_at_debug`() = runBlocking {
        val ops = RefusingOps()
        ScopeRootCreator(ops, logger).createMissing()

        assertTrue(line(Level.DEBUG, "refuses the scope root folder").contains(ops.blockedLevel))
    }

    @Test
    fun `a_name_taken_scope_root_warns_with_the_level_and_the_name_as_hashes`() = runBlocking {
        val ops = TakenOps()
        ScopeRootCreator(ops, logger).createMissing()

        val warn = line(Level.WARN, "under that name")
        assertTrue(warn.contains(LogPath.of(ops.level)), warn)
        assertTrue(warn.contains(LogPath.of(ops.remoteName)), warn)
        assertFalse(warn.contains(ops.level), warn)
        assertFalse(warn.contains(ops.remoteName), warn)
    }

    @Test
    fun `a_name_taken_scope_root_logs_the_level_and_the_name_at_debug`() = runBlocking {
        val ops = TakenOps()
        ScopeRootCreator(ops, logger).createMissing()

        val debug = line(Level.DEBUG, "under that name")
        assertTrue(debug.contains(ops.level), debug)
        assertTrue(debug.contains(ops.remoteName), debug)
    }

    /** Ops whose root's first level is refused by the drive's name rule. */
    private class RefusingOps : ScopeRootCreator.Ops {
        val blockedLevel = "/docs"

        override fun creatableRoots(): Set<String> = setOf(blockedLevel)
        override fun hasRemoteRow(path: String): Boolean = false
        override fun isNameBlocked(path: String): Boolean = false
        override suspend fun listChildren(path: String): List<CloudItem> = emptyList()
        override suspend fun createFolder(path: String): CloudItem = throw NameRefusedException("409", reason = NameRefusedException.SIMILAR_NAME)
        override suspend fun adoptExisting(path: String): ExistingFolder = ExistingFolder.Unknown
        override fun recordRefused(
            path: String,
            reason: String,
            sibling: String?,
        ) = Unit

        override fun folderChanged(parent: String) = Unit
    }

    /** Ops whose root's parent holds a file under the root's exact name. */
    private class TakenOps : ScopeRootCreator.Ops {
        val level = "/docs"
        val remoteName = "docs"
        private val items =
            listOf(
                CloudItem(id = "f", name = remoteName, path = level, size = 3, isFolder = false, modified = null, created = null, hash = null, mimeType = null),
            )

        override fun creatableRoots(): Set<String> = setOf(level)
        override fun hasRemoteRow(path: String): Boolean = false
        override fun isNameBlocked(path: String): Boolean = false
        override suspend fun listChildren(path: String): List<CloudItem> = items
        override suspend fun createFolder(path: String): CloudItem = error("not used")
        override suspend fun adoptExisting(path: String): ExistingFolder = ExistingFolder.Unknown
        override fun recordRefused(
            path: String,
            reason: String,
            sibling: String?,
        ) = Unit

        override fun folderChanged(parent: String) = Unit
    }
}

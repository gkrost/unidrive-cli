package org.krost.unidrive.dropbox

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonPrimitive
import org.krost.unidrive.ProviderException
import org.krost.unidrive.dropbox.FakeDropbox.Answer
import org.krost.unidrive.dropbox.FakeDropbox.Companion.file
import org.krost.unidrive.io.LogPath
import org.krost.unidrive.testing.TestScratch
import org.slf4j.LoggerFactory
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * #1161 (S7, `providers` group, dropbox): the WARN of a case rename whose item could be put back nowhere
 * names the parking path — which embeds the parent folder's path — only as its `LogPath` hash; the clear
 * path stays on the DEBUG line beside it. The guard never sees the site (the argument is `parked`), so this
 * test is its only enforcement. No [LogPath.use] here: the per-process fallback key proves the hash.
 */
class DropboxLogPathTest {
    private val dir = TestScratch.directory("dropbox-logpath")
    private val fake = FakeDropbox()
    private val provider = FakeDropbox.provider(fake, dir)

    private lateinit var appender: ListAppender<ILoggingEvent>

    @BeforeTest
    fun setUp() {
        appender = ListAppender<ILoggingEvent>().also { it.start() }
        (LoggerFactory.getLogger(DropboxProvider::class.java) as Logger).addAppender(appender)
    }

    @AfterTest
    fun tearDown() {
        (LoggerFactory.getLogger(DropboxProvider::class.java) as Logger).detachAppender(appender)
        appender.stop()
    }

    /** The first move parks the item under the hidden name; every later move is refused. */
    private fun refuseEveryMoveAfterThePark() {
        var moveNo = 0
        fake.on("files/move_v2") { call ->
            moveNo++
            if (moveNo > 1) {
                Answer(status = 409, body = """{"error_summary":"to/conflict/.."}""")
            } else {
                Answer(body = """{"metadata":${file(call.args!!["to_path"]!!.jsonPrimitive.content, "id:1")}}""")
            }
        }
    }

    private fun parkedPath(): String = fake.callsTo("files/move_v2").first().args!!["to_path"]!!.jsonPrimitive.content

    @Test
    fun `a case rename put back nowhere warns with the parking path hash and no clear path`() =
        runTest {
            refuseEveryMoveAfterThePark()

            assertFailsWith<ProviderException> { provider.moveById("id:1", "/Docs/a.txt", "/Docs/A.txt") }

            val warnEvent =
                appender.list
                    .firstOrNull { it.level.levelStr == "WARN" && it.formattedMessage.startsWith("Dropbox case rename failed") }
                    ?: error("no WARN of a failed case rename; got ${appender.list.map { "${it.level}: ${it.formattedMessage}" }}")
            val warn = warnEvent.formattedMessage
            val parked = parkedPath()
            assertFalse(warn.contains(parked), warn)
            assertFalse(warn.contains("/Docs"), warn)
            assertTrue(warn.contains(LogPath.of(parked)), "the WARN carries the hash of the parking path: $warn")
            // The rollback's message embeds the clear parked and original paths: no Throwable on the WARN,
            // the kind instead (the Throwable and its message stay on the DEBUG twin).
            assertTrue(warn.contains("Exception"), warn)
            assertNull(warnEvent.throwableProxy, "the WARN must not carry the rollback Throwable: $warn")
        }

    @Test
    fun `a case rename put back nowhere names the parking path at debug`() =
        runTest {
            refuseEveryMoveAfterThePark()

            assertFailsWith<ProviderException> { provider.moveById("id:1", "/Docs/a.txt", "/Docs/A.txt") }

            val debug =
                appender.list
                    .firstOrNull { it.level.levelStr == "DEBUG" && it.formattedMessage.startsWith("Dropbox case rename failed") }
                    ?.formattedMessage
                    ?: error("no DEBUG beside the failed case rename; got ${appender.list.map { "${it.level}: ${it.formattedMessage}" }}")
            assertTrue(debug.contains(parkedPath()), "the DEBUG line names the clear parking path: $debug")
        }
}

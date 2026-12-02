package org.krost.unidrive.internxt

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.krost.unidrive.CloudItem
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The smoke's folder lifecycle and its visibility wait, on a fake remote (gkrost/unidrive-cli#1235). */
class SmokeVisibilityTest {
    /** The live lag is too long to wait out a failure; the shape of the poll is the same. */
    private val quick = SmokeVisibility(deadlineMs = 1_000, pollIntervalMs = 25)

    @Test
    fun `a folder that never becomes visible is deleted once and closed, and no test runs on it`() = runBlocking {
        val remote = FakeRemote { throw IOException("content route 404") }
        var ran = 0

        val failure = assertFailsWith<IllegalStateException> { quick.withFolder(remote) { ran++ } }

        assertEquals(0, ran)
        assertEquals(remote.created, remote.deleted)
        assertEquals(1, remote.closed)
        assertTrue("did not become visible" in failure.message.orEmpty(), failure.message)
        assertTrue("IOException: content route 404" in failure.message.orEmpty(), "the failure names the route error: ${failure.message}")
    }

    @Test
    fun `a visible folder is handed to the test only once it answers and deleted afterwards, also when the test fails`() = runBlocking {
        var answers = 0
        val remote = FakeRemote {
            if (++answers < 2) throw IOException("content route 404") else folder()
        }
        var deletedWhenTheTestRan = -1

        assertFailsWith<IllegalStateException> {
            quick.withFolder(remote) { folder ->
                deletedWhenTheTestRan = remote.deleted.size
                assertEquals(remote.created, listOf(folder))
                assertEquals(2, answers)
                error("the test itself failed")
            }
        }

        assertEquals(0, deletedWhenTheTestRan)
        assertEquals(remote.created, remote.deleted)
        assertEquals(1, remote.closed)
    }

    @Test
    fun `a route error is retried and the failure names it`() = runBlocking {
        var calls = 0

        val failure =
            assertFailsWith<IllegalStateException> {
                quick.awaitVisible("the folder") {
                    calls++
                    throw IOException("content route 404")
                }
            }

        assertTrue(calls > 1, "polled again: $calls calls")
        assertTrue("IOException: content route 404" in failure.message.orEmpty(), failure.message)
    }

    @Test
    fun `a lagging route that answers on a later poll resolves`() = runBlocking {
        var calls = 0
        val item = folder()

        val seen =
            quick.awaitVisible("the folder") {
                if (++calls < 3) throw IOException("content route 404") else item
            }

        assertEquals(item, seen)
        assertEquals(3, calls)
    }

    @Test
    fun `a cancellation thrown by the probe propagates at once`() = runBlocking {
        var calls = 0
        // A retry would wait a minute: the test's own timeout would catch it.
        val slow = SmokeVisibility(deadlineMs = 60_000, pollIntervalMs = 60_000)

        assertFailsWith<CancellationException> {
            slow.awaitVisible("the folder") {
                calls++
                throw CancellationException("the test was stopped")
            }
        }

        assertEquals(1, calls, "not polled again")
    }

    private fun folder() = CloudItem(id = "id", name = "ud-smoke", path = "/ud-smoke", size = 0, isFolder = true, modified = null, created = null, hash = null, mimeType = null)

    private class FakeRemote(
        private val answer: suspend () -> CloudItem,
    ) : SmokeRemote {
        val created = mutableListOf<String>()
        val deleted = mutableListOf<String>()
        var closed = 0

        override suspend fun createFolder(path: String) {
            created += path
        }

        override suspend fun getMetadata(path: String): CloudItem = answer()

        override suspend fun delete(path: String) {
            deleted += path
        }

        override fun close() {
            closed++
        }
    }
}

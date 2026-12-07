package org.krost.unidrive.hydration

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The teardown check of [TestUploadScope]: an upload a test left running ends before the test's database closes, and one
 * that would not end fails the test instead of meeting the closed database in a later one.
 */
class TestUploadScopeTest {
    @Test
    fun `drain waits for an upload still running and for the one it submits on the same scope`() {
        val uploads = TestUploadScope()
        val gate = CompletableDeferred<Unit>()
        val followUpRan = CompletableDeferred<Unit>()
        uploads.scope.launch {
            gate.await()
            // As an upload that met a conflict submits the upload of its conflict copy.
            uploads.scope.launch { followUpRan.complete(Unit) }
        }
        uploads.scope.launch { gate.complete(Unit) }

        uploads.drain()

        assertTrue(followUpRan.isCompleted, "the follow-up upload ended before the drain returned")
    }

    @Test
    fun `drain fails on an upload that does not end within the bound, and cancels it`() {
        val uploads = TestUploadScope()
        val stuck = uploads.scope.launch { awaitCancellation() }

        assertFailsWith<AssertionError> { uploads.drain(boundMs = 0) }

        assertTrue(stuck.isCancelled && stuck.isCompleted, "the stuck upload ended before the database closes")
    }

    @Test
    fun `nothing launched after the drain runs`() {
        val uploads = TestUploadScope()
        uploads.drain()

        val late = uploads.scope.launch { error("a late upload must not run against the closed database") }

        assertTrue(late.isCancelled)
        assertFalse(uploads.scope.coroutineContext[kotlinx.coroutines.Job]!!.isActive)
    }

    @Test
    fun `an upload that failed does not fail the drain or the uploads beside it`() {
        val uploads = TestUploadScope()
        val failed = CompletableDeferred<Throwable>()
        val sibling = CompletableDeferred<Unit>()
        uploads.scope.launch(CoroutineExceptionHandler { _, e -> failed.complete(e) }) { throw IllegalStateException("upload failed") }
        uploads.scope.launch { sibling.complete(Unit) }

        uploads.drain()

        assertTrue(failed.isCompleted)
        assertTrue(sibling.isCompleted)
    }
}

package org.krost.unidrive.hydration

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.assertEquals

/**
 * The upload scope a test hands its [HydrationImpl] instead of the default one, which no test owns: an upload the test
 * started and did not wait for (a write it never awaited, the upload of a conflict copy) otherwise outlives the test and
 * meets the database the test closed, and an exception it throws there lands, uncaught, in whichever test runs next.
 *
 * [drain] in the teardown, before the database closes.
 */
internal class TestUploadScope {
    private val job = SupervisorJob()
    val scope = CoroutineScope(job + Dispatchers.IO)

    /**
     * Waits up to [boundMs] for every job on the scope, also those a job launched while the drain waited (an upload
     * submits the upload of its conflict copy on the same scope), then cancels the scope and waits for it to end. Fails
     * when a job was still running at the bound: the test left work behind it never meant to wait that long for.
     * Nothing runs on the scope once this returns, whatever it answers.
     */
    fun drain(boundMs: Long = DRAIN_MS) {
        val left =
            runBlocking {
                withTimeoutOrNull(boundMs) {
                    while (true) {
                        val running = job.children.toList()
                        if (running.isEmpty()) break
                        running.joinAll()
                    }
                }
                job.children.count().also { job.cancelAndJoin() }
            }
        assertEquals(0, left, "jobs still ran on the upload scope $boundMs ms after the test; cancelled before the database closes")
    }

    private companion object {
        const val DRAIN_MS = 10_000L
    }
}

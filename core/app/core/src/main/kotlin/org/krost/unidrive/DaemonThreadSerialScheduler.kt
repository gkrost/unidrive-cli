package org.krost.unidrive

import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Runs a provider's notification-socket work that must not block the socket library's event thread (a token supplier
 * or endpoint poll is an HTTP round-trip) plus its delayed retries, on one daemon thread created with the first task:
 * an idle socket costs no thread and a leaked one cannot keep the JVM alive. Serial, so the owner's state needs no lock.
 * A provider keeps its own seam interface for tests to drive time by hand; this is the production implementation.
 */
class DaemonThreadSerialScheduler(name: String) {
    private val executor =
        ScheduledThreadPoolExecutor(1) { task ->
            Thread(task, name).apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }

    fun execute(task: Runnable) {
        try {
            executor.execute(task)
        } catch (_: RejectedExecutionException) {
            // shut down by shutdown(); nothing left to do
        }
    }

    fun schedule(
        delayMs: Long,
        task: Runnable,
    ) {
        try {
            executor.schedule(task, delayMs, TimeUnit.MILLISECONDS)
        } catch (_: RejectedExecutionException) {
            // shut down by shutdown(); nothing left to do
        }
    }

    fun shutdown() {
        executor.shutdownNow()
    }
}

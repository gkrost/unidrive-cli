package org.krost.unidrive.cli

/**
 * gkrost/universal-drive-core#1455: one INFO line per step of a daemon's orderly stop, with its duration, so a stop that
 * ran past its deadline names the step. The line is written when the step ends, also when it throws (the exception then
 * propagates unchanged), so the lines come in the order the steps ran.
 */
internal class ShutdownPhases(
    private val info: (String) -> Unit,
    @PublishedApi internal val nowNanos: () -> Long = System::nanoTime,
    @PublishedApi internal val debug: (String, Throwable) -> Unit = { _, _ -> },
) {
    @Suppress("TooGenericExceptionCaught")
    inline fun <T> phase(
        name: String,
        block: () -> T,
    ): T {
        val start = nowNanos()
        var outcome = "done"
        try {
            return block()
        } catch (t: Throwable) {
            outcome = "failed: ${t.javaClass.simpleName}"
            throw t
        } finally {
            report(name, outcome, (nowNanos() - start) / NANOS_PER_MS)
        }
    }

    /** A phase whose failure the stop swallows and goes on from: the line says "failed" and nothing propagates. */
    @Suppress("TooGenericExceptionCaught", "SwallowedException")
    inline fun quietly(
        name: String,
        block: () -> Unit,
    ) {
        try {
            phase(name, block)
        } catch (t: Throwable) {
            // the INFO line is already written by phase; the message and stack go to DEBUG
            debug("shutdown phase '$name' failed", t)
        }
    }

    @PublishedApi
    internal fun report(
        name: String,
        outcome: String,
        millis: Long,
    ) = info("daemon: shutdown phase '$name' $outcome in $millis ms")

    @PublishedApi internal companion object {
        const val NANOS_PER_MS = 1_000_000L
    }
}

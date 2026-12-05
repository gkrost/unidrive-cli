package org.krost.unidrive

/**
 * Heartbeat for long-running scans. Fires [onFire] when the count has advanced by [intervalItems] or [intervalMs] of
 * wall-clock have elapsed since the last fire, whichever comes first; both counters reset on every fire. The defaults
 * are shared by the local and remote scan heartbeats. Tests inject [clock].
 *
 * Lives in `:app:core` so a provider can use it without depending on the sync engine. Not thread-safe: each scan owns
 * its instance.
 */
class ScanHeartbeat(
    private val onFire: (count: Int) -> Unit,
    private val intervalItems: Int = DEFAULT_INTERVAL_ITEMS,
    private val intervalMs: Long = DEFAULT_INTERVAL_MS,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private var lastFireItems: Int = 0
    private var lastFireMs: Long = clock()

    /** Fires [onFire] if either threshold has been crossed since the last fire; an unchanged count within [intervalMs] is a no-op. */
    fun tick(currentCount: Int) {
        val now = clock()
        if (currentCount - lastFireItems >= intervalItems || now - lastFireMs >= intervalMs) {
            onFire(currentCount)
            lastFireItems = currentCount
            lastFireMs = now
        }
    }

    companion object {
        const val DEFAULT_INTERVAL_ITEMS: Int = 5_000
        const val DEFAULT_INTERVAL_MS: Long = 10_000L
    }
}

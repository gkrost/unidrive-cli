package org.krost.unidrive.http

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** #1415 R2: the floor of the slow-stream re-dial, on a clock the test moves. A history at 100 MB/s puts the floor at 25 MB/s. */
class SlowStreamRedialTest {
    private var now = 0L
    private val policy = SlowStreamPolicy(enabled = true, minObjectBytes = 0L, minSampleBytes = 0L)

    private fun streams(
        policy: SlowStreamPolicy = this.policy,
        history: List<Double> = listOf(100e6, 100e6, 100e6),
    ) = SlowStreams(policy, DownloadRates().apply { history.forEach(::record) }) { now }

    // Feeds [bytesPerSecond] for [ms] in 100 ms steps.
    private fun StreamGauge.feed(
        bytesPerSecond: Long,
        ms: Long,
    ) {
        repeat((ms / STEP_MS).toInt()) {
            now += STEP_MS * 1_000_000
            onBytes((bytesPerSecond * STEP_MS / 1000).toInt())
        }
    }

    @Test
    fun `a stream under the floor for a whole window ends, and not before`() {
        val gauge = streams().gauge(objectSize = GIB, remaining = GIB, redials = 0, resume = true)
        assertTrue(gauge.armed)

        gauge.feed(2_000_000, 19_900) // 2 MB/s, 8 % of the median, for just under 20 s
        val e = assertFailsWith<SlowStreamException> { gauge.feed(2_000_000, 200) }

        assertEquals(2e6, e.bytesPerSecond, 1e5)
        assertEquals(100e6, e.medianBytesPerSecond)
    }

    @Test
    fun `a stream above the floor is left alone`() {
        val gauge = streams().gauge(objectSize = GIB, remaining = GIB, redials = 0, resume = true)

        gauge.feed(30_000_000, 60_000) // 30 MB/s, above 25 MB/s

        assertEquals(30_000_000L * 60, gauge.bytes)
    }

    @Test
    fun `the rate is the one of the last window, so a stream that slows down late still ends`() {
        val gauge = streams().gauge(objectSize = 100L * GIB, remaining = 100L * GIB, redials = 0, resume = true)

        gauge.feed(60_000_000, 60_000) // a minute fast: the whole-stream average stays far above the floor
        gauge.feed(2_000_000, 10_000) // the last window still holds 10 s of the fast part: 31 MB/s
        assertFailsWith<SlowStreamException> { gauge.feed(2_000_000, 10_000) }
    }

    @Test
    fun `a stream whose rest arrives within one more window is left to finish`() {
        val gauge = streams().gauge(objectSize = GIB, remaining = 50_000_000, redials = 0, resume = true)

        gauge.feed(2_000_000, 24_000) // 48 MB of 50 MB: the last 2 MB take a second, less than a window

        assertEquals(48_000_000L, gauge.bytes)
    }

    @Test
    fun `no floor when it is off, out of re-dials, too small, too little history or not resumable`() {
        val cases =
            listOf(
                streams(policy = policy.copy(enabled = false)).gauge(GIB, GIB, 0, true),
                streams().gauge(GIB, GIB, redials = SlowStreamPolicy.DEFAULT_MAX_REDIALS, resume = true),
                streams(policy = policy.copy(minObjectBytes = 2 * GIB)).gauge(GIB, GIB, 0, true),
                streams(history = listOf(100e6, 100e6)).gauge(GIB, GIB, 0, true),
                streams().gauge(GIB, GIB, 0, resume = false),
            )
        for (gauge in cases) {
            assertFalse(gauge.armed)
            gauge.feed(1_000_000, 60_000)
        }
    }

    @Test
    fun `a completed stream leaves its rate in the history, a small one does not`() {
        val s = streams(policy = policy.copy(minSampleBytes = 10_000_000), history = emptyList())

        s.gauge(GIB, GIB, 0, true).apply { feed(40_000_000, 1_000) }.completed()
        s.gauge(GIB, GIB, 0, true).apply { feed(4_000_000, 1_000) }.completed() // 4 MB: under the sample minimum

        assertEquals(1, s.rates.size)
        assertEquals(40e6, s.rates.median(1)!!, 1.0)
    }

    // Feeds each gauge its rate for [ms] in 100 ms steps, the clock moving once per step; answers the gauges that ended.
    private fun feedTogether(
        gauges: List<Pair<StreamGauge, Long>>,
        ms: Long,
    ): Set<Int> {
        val ended = mutableSetOf<Int>()
        repeat((ms / STEP_MS).toInt()) {
            now += STEP_MS * 1_000_000
            gauges.forEachIndexed { i, (gauge, bytesPerSecond) ->
                if (i in ended) return@forEachIndexed
                try {
                    gauge.onBytes((bytesPerSecond * STEP_MS / 1000).toInt())
                } catch (_: SlowStreamException) {
                    ended += i
                    gauge.close()
                }
            }
        }
        return ended
    }

    @Test
    fun `four streams sharing the line at a quarter of the solo rate each are left alone`() {
        val s = streams()
        val gauges = List(4) { s.gauge(GIB, GIB, 0, true) to 20_000_000L } // 20 MB/s each, under 25 MB/s alone, 80 MB/s per line

        assertEquals(emptySet(), feedTogether(gauges, 60_000))
        assertEquals(4, s.openStreams)
        gauges.forEach { it.first.completed() }
        assertEquals(0, s.openStreams)
    }

    @Test
    fun `one of four streams far below its share ends`() {
        val s = streams()
        val gauges = List(3) { s.gauge(GIB, GIB, 0, true) to 30_000_000L } + (s.gauge(GIB, GIB, 0, true) to 2_000_000L) // 8 MB/s per line

        assertEquals(setOf(3), feedTogether(gauges, 30_000))
        assertEquals(3, s.openStreams, "the ended stream no longer counts")
    }

    @Test
    fun `streams that closed count only for the part of the window they were open`() {
        val s = streams()
        val others = List(3) { s.gauge(GIB, GIB, 0, true) }
        val gauge = s.gauge(GIB, GIB, 0, true)
        others.forEach(StreamGauge::close) // the line is this stream's alone from now on

        assertFailsWith<SlowStreamException> { gauge.feed(20_000_000, 30_000) } // 20 MB/s, alone, under 25 MB/s
    }

    @Test
    fun `a completed stream that shared the line leaves no rate`() {
        val s = streams(history = emptyList())
        val a = s.gauge(GIB, GIB, 0, true)
        val b = s.gauge(GIB, GIB, 0, true)

        feedTogether(listOf(a to 20_000_000L, b to 20_000_000L), 1_000)
        a.completed()
        b.completed()

        assertEquals(0, s.rates.size, "two-up rates describe the line, not what one stream gets")
    }

    @Test
    fun `a stream-time reading taken before a later open counts no negative span`() {
        val s = streams(history = emptyList())
        s.gauge(GIB, GIB, 0, true) // one stream open from 0
        now = 10_000_000_000L
        s.gauge(GIB, GIB, 0, true) // a second opens at 10 s
        now = 15_000_000_000L

        assertEquals(20e9, s.streamTime(now), "10 s alone and 5 s as one of two")
        assertEquals(10e9, s.streamTime(4_000_000_000L), "a reading whose clock was taken at 4 s, before the second open: nothing after it, nothing taken back")
    }

    @Test
    fun `the median is that of the newest streams and needs enough of them`() {
        val rates = DownloadRates(capacity = 3)
        assertNull(rates.median(1))
        listOf(1.0, 2.0, 30.0, 40.0).forEach(rates::record) // the first falls out
        assertEquals(30.0, rates.median(3))
        assertNull(rates.median(4))
        rates.record(Double.NaN)
        rates.record(0.0)
        assertEquals(3, rates.size, "an unusable rate is not recorded")
    }

    @Test
    fun `the profile key is a boolean, off unless true`() {
        assertFalse(SlowStreamPolicy.resolve(null).enabled)
        assertFalse(SlowStreamPolicy.resolve("FALSE").enabled)
        assertTrue(SlowStreamPolicy.resolve(" True ").enabled)
        val defaults = SlowStreamPolicy.resolve("true")
        assertEquals(25, defaults.floorPercent)
        assertEquals(20_000L, defaults.windowMs)
        assertEquals(3, defaults.maxRedials)
        for (bad in listOf("yes", "1", "on")) assertFailsWith<IllegalArgumentException>(bad) { SlowStreamPolicy.resolve(bad) }
    }

    private companion object {
        const val STEP_MS = 100L
        const val GIB = 1024L * 1024 * 1024
    }
}

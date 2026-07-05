package io.github.jeanelsner.refillomat.monitor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TrafficEstimatorTest {

    private val anchor = TrafficAnchor(
        epochMs = 1_000L,
        activeLeftGb = 0.8,
        counterBytes = 5_000_000_000L,
    )
    private val estimator = TrafficEstimator(anchor, thresholdGb = 0.2)

    @Test
    fun `estimate subtracts bytes used since anchor`() {
        // 300 MB through the interface since the anchor → 0.8 − 0.3.
        assertEquals(0.5, estimator.estimateLeftGb(5_300_000_000L)!!, 1e-9)
    }

    @Test
    fun `estimate unchanged when no traffic flowed`() {
        assertEquals(0.8, estimator.estimateLeftGb(5_000_000_000L)!!, 1e-9)
    }

    @Test
    fun `counter reset (reboot) yields no estimate and forces a check`() {
        assertNull(estimator.estimateLeftGb(1_000_000L))
        assertTrue(estimator.shouldCheckNow(1_000_000L))
    }

    @Test
    fun `no anchor forces a check`() {
        val fresh = TrafficEstimator(null, thresholdGb = 0.2)
        assertNull(fresh.estimateLeftGb(123L))
        assertTrue(fresh.shouldCheckNow(123L))
    }

    @Test
    fun `check triggers at threshold plus margin, not before`() {
        // Estimate 0.26 GB: above threshold+margin (0.25) → no check yet.
        assertFalse(estimator.shouldCheckNow(5_540_000_000L))
        // Estimate 0.25 GB: at the trigger line → check.
        assertTrue(estimator.shouldCheckNow(5_550_000_000L))
        // Deep below → certainly check.
        assertTrue(estimator.shouldCheckNow(5_790_000_000L))
    }

    @Test
    fun `sample cadence follows traffic activity`() {
        assertEquals(SAMPLE_SLOW_SECONDS, TrafficEstimator.nextSampleDelaySeconds(0L))
        assertEquals(SAMPLE_SLOW_SECONDS, TrafficEstimator.nextSampleDelaySeconds(ACTIVE_TRAFFIC_BYTES - 1))
        assertEquals(SAMPLE_FAST_SECONDS, TrafficEstimator.nextSampleDelaySeconds(ACTIVE_TRAFFIC_BYTES))
        assertEquals(SAMPLE_FAST_SECONDS, TrafficEstimator.nextSampleDelaySeconds(TURBO_TRAFFIC_BYTES - 1))
        assertEquals(SAMPLE_TURBO_SECONDS, TrafficEstimator.nextSampleDelaySeconds(TURBO_TRAFFIC_BYTES))
    }

    @Test
    fun `trigger margin scales with local burn rate`() {
        // Regression for 2026-07-05 01:02: streaming at ~0.14 GB/min burned
        // 422 MB in one 3-min sample window; the fixed 0.05 GB margin fired
        // at est 0.05 GB — almost too late. With the rate-scaled margin the
        // same estimate (0.5 GB) must already trigger: it cannot survive the
        // 3-min lookahead (0.2 + 0.14*3 = 0.62 ≥ 0.5).
        assertTrue(estimator.shouldCheckNow(5_300_000_000L, localRateGbPerMin = 0.14, lookaheadMin = 3.0))
        // Idle link: same estimate, no rate → no trigger.
        assertFalse(estimator.shouldCheckNow(5_300_000_000L, localRateGbPerMin = 0.0, lookaheadMin = 3.0))
        // Moderate rate that survives the lookahead comfortably → no trigger.
        assertFalse(estimator.shouldCheckNow(5_300_000_000L, localRateGbPerMin = 0.02, lookaheadMin = 3.0))
    }
}

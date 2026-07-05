package io.github.jeanelsner.refillomat.monitor

import io.github.jeanelsner.refillomat.api.DataStatus
import io.github.jeanelsner.refillomat.api.Volume
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private fun makePoller(
    bootstrapSamples: Int = 2,
    bootstrapIntervalMin: Double = 5.0,
    state: PollerState = PollerState(),
) = AdaptivePoller(
    PollerSettings(
        maxIntervalMin = 30.0,
        minIntervalMin = 3.0,
        jitter = 0.0, // deterministic for testing
        safetyFactor = 3.0,
        bootstrapSamples = bootstrapSamples,
        bootstrapIntervalMin = bootstrapIntervalMin,
        thresholdGb = 0.2,
    ),
    state,
)

private fun statusWithRefill(left: Double) = DataStatus(
    tariff = Volume("DATA", 25.0, 0.0, 25.0, "GB", null, ""),
    refill = Volume("REFILLABLE_DATA", 1 - left, left, 1.0, "GB", null, ""),
)

class AdaptivePollerTest {

    @Test
    fun `bootstrap uses bootstrap interval`() {
        val poller = makePoller()
        // No rate samples yet → bootstrap cadence.
        assertEquals(5.0, poller.nextIntervalMinutes(), 0.0)
    }

    @Test
    fun `idle falls back to slowest`() {
        val poller = makePoller(state = PollerState(rateEwma = 0.0, rateSamples = 5, lastActiveLeftGb = 0.8))
        assertEquals(30.0, poller.nextIntervalMinutes(), 0.0)
    }

    @Test
    fun `fast consumption speeds up and clamps to floor`() {
        // Burning 1 GB/min: (0.8 - 0.2) / 1.0 / 3 = 0.2 min → clamped to fastest (3).
        val poller = makePoller(state = PollerState(rateEwma = 1.0, rateSamples = 5, lastActiveLeftGb = 0.8))
        assertEquals(3.0, poller.nextIntervalMinutes(), 0.0)
    }

    @Test
    fun `moderate consumption lands between bounds`() {
        // 0.05 GB/min: (0.8 - 0.2) / 0.05 / 3 = 4 min → within [3, 30].
        val poller = makePoller(state = PollerState(rateEwma = 0.05, rateSamples = 5, lastActiveLeftGb = 0.8))
        assertEquals(4.0, poller.nextIntervalMinutes(), 1e-9)
    }

    @Test
    fun `rate ignores refill resets`() {
        val poller = makePoller()
        poller.updateRate(statusWithRefill(0.3), nowSec = 0.0) // first sample, sets baseline
        poller.updateRate(statusWithRefill(1.0), nowSec = 60.0) // jumped up: refill, must be ignored
        assertNull(poller.rateEwma)
    }

    @Test
    fun `predicts after single sample not static bootstrap`() {
        // One rate sample must be enough to start predicting — the old code sat
        // at the static bootstrap cadence until it had `bootstrapSamples`.
        val poller = makePoller(bootstrapSamples = 3, bootstrapIntervalMin = 5.0)
        poller.updateRate(statusWithRefill(0.64), nowSec = 0.0)
        poller.updateRate(statusWithRefill(0.31), nowSec = 5.38 * 60)
        assertNotNull(poller.rateEwma)
        // Near the threshold at ~0.06 GB/min it should floor at minInterval (3),
        // not the static bootstrap interval (5).
        assertEquals(3.0, poller.nextIntervalMinutes(), 1e-9)
    }

    @Test
    fun `big drop forces fast check`() {
        val poller = makePoller(bootstrapSamples = 1)
        poller.updateRate(statusWithRefill(1.0), nowSec = 0.0)
        poller.updateRate(statusWithRefill(0.4), nowSec = 2.0 * 60) // 60% gone in one interval
        assertTrue(poller.lastDropFraction > 0.4)
        assertEquals(3.0, poller.nextIntervalMinutes(), 1e-9) // minInterval floor
    }

    @Test
    fun `first cycle refills before zero under steady streaming`() {
        // Regression for the observed log: start at 0.64 GB refillable, steady
        // ~0.06 GB/min. The old code hit 0 before the predictor engaged.
        val poller = makePoller(bootstrapSamples = 3, bootstrapIntervalMin = 5.0)
        val rate = 0.06 // GB/min actually consumed
        var active = 0.64
        var tSec = 0.0
        var refilledAt: Double? = null
        repeat(60) {
            val status = statusWithRefill(active)
            poller.updateRate(status, nowSec = tSec)
            if (refilledAt == null && poller.shouldAutoRefill(status)) {
                refilledAt = active
                return@repeat
            }
            val gapMin = poller.nextIntervalMinutes()
            tSec += gapMin * 60.0
            active = (active - rate * gapMin).coerceAtLeast(0.0)
        }
        assertNotNull("never triggered a refill", refilledAt)
        assertTrue("refilled only after the budget already hit zero", refilledAt!! > 0.0)
    }

    @Test
    fun `state survives export and restore`() {
        // Android may kill the process between polls: the EWMA state must
        // round-trip through PollerState without changing behavior.
        val poller = makePoller(bootstrapSamples = 1)
        poller.updateRate(statusWithRefill(0.8), nowSec = 0.0)
        poller.updateRate(statusWithRefill(0.7), nowSec = 10.0 * 60)

        val restored = makePoller(bootstrapSamples = 1, state = poller.exportState())
        assertEquals(poller.rateEwma!!, restored.rateEwma!!, 0.0)
        assertEquals(poller.rateSamples, restored.rateSamples)
        assertEquals(poller.nextIntervalMinutes(), restored.nextIntervalMinutes(), 0.0)
        // The restored instance keeps accumulating on the same baseline.
        restored.updateRate(statusWithRefill(0.6), nowSec = 20.0 * 60)
        assertEquals(2, restored.rateSamples)
    }

    @Test
    fun `refill resets baseline via onRefillCompleted`() {
        val poller = makePoller(bootstrapSamples = 1)
        poller.updateRate(statusWithRefill(0.3), nowSec = 0.0)
        poller.onRefillCompleted()
        // Next sample after the refill must not count the jump as consumption.
        poller.updateRate(statusWithRefill(1.0), nowSec = 5.0 * 60)
        assertNull(poller.rateEwma)
        assertEquals(0.0, poller.lastDropFraction, 0.0)
    }
}

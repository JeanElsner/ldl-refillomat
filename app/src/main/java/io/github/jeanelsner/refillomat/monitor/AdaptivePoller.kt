/*
 * Adaptive polling and auto-refill decision logic.
 *
 * Kotlin port of the rate/interval math in refillomat's monitor.py. Each
 * poll records the remaining active budget; from the drop between polls we
 * keep an exponentially-weighted moving average of the consumption rate
 * (GB/min) and use it to predict how long until the budget reaches the
 * refill threshold:
 *
 *     t_to_threshold = (active_left - threshold) / rate
 *     interval       = clamp(t_to_threshold / safety_factor, fastest, slowest)
 *
 * Unlike the desktop app (where this state lives in a long-running QThread),
 * Android may kill the process between polls, so all state is exposed as a
 * serializable [PollerState] snapshot.
 */
package io.github.jeanelsner.refillomat.monitor

import io.github.jeanelsner.refillomat.api.DataStatus
import io.github.jeanelsner.refillomat.api.DEFAULT_REFILL_OPTION_ID
import kotlin.random.Random

/** EWMA weight for the newest rate sample (higher = more reactive). */
const val EWMA_ALPHA = 0.4

/** Absolute lower bound on any poll gap, regardless of settings, in seconds. */
const val HARD_MIN_SECONDS = 30.0

/**
 * If a single poll consumes more than this fraction of the budget's max,
 * force the next check to the fastest cadence.
 */
const val BIG_DROP_FRACTION = 0.4

/**
 * Refill preemptively if the budget would fall below this (GB) before the
 * next scheduled check — guarantees we never coast into zero.
 */
const val SAFETY_FLOOR_GB = 0.05

/** User-configurable polling/refill behavior (mirrors the desktop config). */
data class PollerSettings(
    val autoRefill: Boolean = true,
    val thresholdGb: Double = 0.2,
    val maxIntervalMin: Double = 30.0,
    val minIntervalMin: Double = 3.0,
    val jitter: Double = 0.2,
    val safetyFactor: Double = 3.0,
    val bootstrapSamples: Int = 3,
    val bootstrapIntervalMin: Double = 5.0,
    val refillOptionId: String = DEFAULT_REFILL_OPTION_ID,
    /**
     * Time checks from this phone's own mobile-interface byte counters
     * (see TrafficEstimator). Only meaningful when the Lidl Connect SIM
     * is in this phone — off by default.
     */
    val watchTraffic: Boolean = false,
)

/** Snapshot of the adaptive-rate state, persisted between WorkManager runs. */
data class PollerState(
    val lastSampleTimeSec: Double? = null,
    val lastSampleActiveGb: Double? = null,
    val rateEwma: Double? = null,
    val rateSamples: Int = 0,
    val lastDropFraction: Double = 0.0,
    val lastActiveLeftGb: Double? = null,
)

class AdaptivePoller(
    var settings: PollerSettings,
    state: PollerState = PollerState(),
    private val random: Random = Random.Default,
) {
    private var lastSampleTimeSec: Double? = state.lastSampleTimeSec
    private var lastSampleActiveGb: Double? = state.lastSampleActiveGb
    var rateEwma: Double? = state.rateEwma
        private set
    var rateSamples: Int = state.rateSamples
        private set
    var lastDropFraction: Double = state.lastDropFraction
        private set
    private var lastActiveLeftGb: Double? = state.lastActiveLeftGb

    fun exportState() = PollerState(
        lastSampleTimeSec = lastSampleTimeSec,
        lastSampleActiveGb = lastSampleActiveGb,
        rateEwma = rateEwma,
        rateSamples = rateSamples,
        lastDropFraction = lastDropFraction,
        lastActiveLeftGb = lastActiveLeftGb,
    )

    /** Record a poll result at [nowSec] and update the consumption-rate estimate. */
    fun updateRate(status: DataStatus, nowSec: Double) {
        val active = status.activeLeftGb
        lastActiveLeftGb = active
        val prevTime = lastSampleTimeSec
        val prevActive = lastSampleActiveGb
        if (prevTime != null && prevActive != null) {
            val dtMin = (nowSec - prevTime) / 60.0
            if (dtMin > 0) {
                val drop = prevActive - active
                if (drop >= 0) { // ignore increases (a refill/reset happened)
                    val rate = drop / dtMin
                    rateEwma = rateEwma?.let { EWMA_ALPHA * rate + (1 - EWMA_ALPHA) * it } ?: rate
                    rateSamples += 1
                    lastDropFraction = drop / budgetMax(status)
                }
            }
        }
        lastSampleTimeSec = nowSec
        lastSampleActiveGb = active
    }

    /**
     * Forget the sampling baseline after a refill so the next poll
     * re-measures instead of seeing a fake refill.
     */
    fun onRefillCompleted() {
        lastSampleTimeSec = null
        lastSampleActiveGb = null
        lastDropFraction = 0.0
    }

    fun nextIntervalMinutes(): Double {
        val lo = settings.minIntervalMin
        val hi = settings.maxIntervalMin
        // Truly blind only until the first rate sample exists.
        val rate = rateEwma ?: return settings.bootstrapIntervalMin
        // A large single-poll drop means usage just spiked — check again soon.
        if (lastDropFraction > BIG_DROP_FRACTION) {
            return lo
        }
        val active = lastActiveLeftGb ?: 0.0
        var base = if (rate <= 1e-9) {
            hi
        } else {
            val tToThreshold = ((active - settings.thresholdGb) / rate).coerceAtLeast(0.0)
            tToThreshold / settings.safetyFactor.coerceAtLeast(0.1)
        }
        base = clamp(base, lo, hi)
        // During the warm-up window, never poll slower than the bootstrap
        // cadence even if an early (noisy) rate reads near zero.
        if (rateSamples < settings.bootstrapSamples) {
            base = minOf(base, settings.bootstrapIntervalMin)
        }
        return base
    }

    /** Jittered interval in seconds, never below [HARD_MIN_SECONDS]. */
    fun nextIntervalSeconds(): Double {
        val jitter = clamp(settings.jitter, 0.0, 0.9)
        val factor = 1.0 + (random.nextDouble() * 2 - 1) * jitter
        return (nextIntervalMinutes() * 60.0 * factor).coerceAtLeast(HARD_MIN_SECONDS)
    }

    fun shouldAutoRefill(status: DataStatus): Boolean {
        if (!settings.autoRefill || status.refill == null) {
            return false
        }
        val active = status.activeLeftGb
        if (active < settings.thresholdGb) {
            return true
        }
        // Preemptive: refill now if the budget would not survive until the
        // next scheduled check (worst case with jitter).
        val rate = rateEwma ?: 0.0
        if (rate > 0) {
            val worstCaseGapMin = nextIntervalMinutes() * (1.0 + settings.jitter)
            if (active - rate * worstCaseGapMin < SAFETY_FLOOR_GB) {
                return true
            }
        }
        return false
    }

    private companion object {
        fun budgetMax(status: DataStatus): Double {
            for (volume in listOf(status.refill, status.tariff)) {
                if (volume != null && volume.max > 0.0) {
                    return volume.max
                }
            }
            return 1.0
        }

        fun clamp(value: Double, lo: Double, hi: Double): Double {
            val (l, h) = if (lo <= hi) lo to hi else hi to lo
            return value.coerceIn(l, h)
        }
    }
}

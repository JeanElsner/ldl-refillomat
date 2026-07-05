/*
 * Dead-reckoning of the remaining data budget from the device's own
 * mobile-interface byte counters (which include tethered/hotspot traffic,
 * since hotspot clients are NATed out through the mobile interface).
 *
 * The API poll provides ground truth ("anchor": budget left + counter value
 * at poll time); between anchors the counter delta estimates the drain:
 *
 *     estimate_left = anchor_left − (counter_now − counter_anchor) / GB
 *
 * The estimate only *times* the next real check — refill decisions are
 * always made on fresh API data, so metering differences between the
 * device and the carrier are corrected at every anchor and never
 * accumulate. Only meaningful when the Lidl Connect SIM is in this phone,
 * hence strictly optional (PollerSettings.watchTraffic).
 */
package io.github.jeanelsner.refillomat.monitor

/** Carriers meter in decimal GB. Drift against the anchor is corrected per poll. */
const val BYTES_PER_GB = 1_000_000_000.0

/** Trigger the real API check at least this many GB before the refill threshold. */
const val TRIGGER_MARGIN_GB = 0.05

/** Sampling cadence under extreme load (a sample window burns >20% of a 1 GB budget)… */
const val SAMPLE_TURBO_SECONDS = 60L

/** …while ordinary traffic is flowing… */
const val SAMPLE_FAST_SECONDS = 180L

/** …and while the mobile interface is (nearly) idle. */
const val SAMPLE_SLOW_SECONDS = 360L

/** Bytes between samples above which the link counts as actively in use. */
const val ACTIVE_TRAFFIC_BYTES = 20_000_000L

/** Bytes between samples above which sampling switches to the turbo cadence. */
const val TURBO_TRAFFIC_BYTES = 200_000_000L

/** Ground truth from the last API poll, persisted between worker runs. */
data class TrafficAnchor(
    val epochMs: Long,
    val activeLeftGb: Double,
    val counterBytes: Long,
)

class TrafficEstimator(
    private val anchor: TrafficAnchor?,
    private val thresholdGb: Double,
) {

    /**
     * Estimated active budget right now, or null without a usable anchor
     * (never polled yet, or the counter went backwards — a reboot reset it).
     */
    fun estimateLeftGb(counterBytes: Long): Double? {
        val a = anchor ?: return null
        if (counterBytes < a.counterBytes) return null
        return a.activeLeftGb - (counterBytes - a.counterBytes) / BYTES_PER_GB
    }

    /**
     * True when a real API check is due: the estimate would cross the
     * refill threshold before the next sample at the current local burn
     * rate, or there is no usable anchor to reckon from.
     *
     * The margin scales with [localRateGbPerMin]: at heavy streaming a
     * whole sample window can burn hundreds of MB (observed: 422 MB in
     * 3 min), so a fixed margin would fire far too late.
     */
    fun shouldCheckNow(
        counterBytes: Long,
        localRateGbPerMin: Double = 0.0,
        lookaheadMin: Double = 0.0,
    ): Boolean {
        val estimate = estimateLeftGb(counterBytes) ?: return true
        val margin = maxOf(TRIGGER_MARGIN_GB, localRateGbPerMin * lookaheadMin)
        return estimate <= thresholdGb + margin
    }

    companion object {
        /** Sample quickly while bytes are flowing, slowly while idle. */
        fun nextSampleDelaySeconds(bytesSinceLastSample: Long): Long = when {
            bytesSinceLastSample >= TURBO_TRAFFIC_BYTES -> SAMPLE_TURBO_SECONDS
            bytesSinceLastSample >= ACTIVE_TRAFFIC_BYTES -> SAMPLE_FAST_SECONDS
            else -> SAMPLE_SLOW_SECONDS
        }
    }
}

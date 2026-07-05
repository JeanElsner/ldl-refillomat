/*
 * Local traffic sampler for the optional watchTraffic mode.
 *
 * A lightweight self-rescheduling chain, independent of the API-polling
 * chain: each run reads the mobile-interface byte counters (two longs, no
 * network, no permissions), dead-reckons the remaining budget against the
 * last API anchor, and triggers a real API check early when the estimate
 * approaches the refill threshold. Runs every 3 min while traffic flows,
 * every 6 min while idle; the chain dies by simply not rescheduling when
 * the mode is toggled off.
 */
package io.github.jeanelsner.refillomat.work

import android.content.Context
import android.net.TrafficStats
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import io.github.jeanelsner.refillomat.config.AppStorage
import io.github.jeanelsner.refillomat.monitor.BYTES_PER_GB
import io.github.jeanelsner.refillomat.monitor.TrafficEstimator
import io.github.jeanelsner.refillomat.util.AppLog
import java.util.concurrent.TimeUnit

class TrafficSamplerWorker(appContext: Context, params: WorkerParameters) :
    Worker(appContext, params) {

    override fun doWork(): Result {
        val context = applicationContext
        val storage = AppStorage(context)
        val settings = storage.loadSettings()
        if (!settings.watchTraffic) {
            return Result.success() // mode off — let the chain end
        }
        val counter = mobileBytes()
        if (counter < 0) {
            return Result.success() // counters unsupported on this device
        }

        val estimator = TrafficEstimator(storage.loadTrafficAnchor(), settings.thresholdGb)
        val estimate = estimator.estimateLeftGb(counter)
        val nowMs = System.currentTimeMillis()

        // Local burn rate from the previous sample, for the predictive trigger.
        val lastBytes = storage.lastSampleCounterBytes
        val lastMs = storage.lastSampleEpochMs
        val delta = if (lastBytes in 0..counter) counter - lastBytes else counter
        val dtMin = if (lastMs in 1..nowMs) (nowMs - lastMs) / 60_000.0 else 0.0
        val localRateGbPerMin = if (dtMin > 0.05) delta / BYTES_PER_GB / dtMin else 0.0
        storage.lastSampleCounterBytes = counter
        storage.lastSampleEpochMs = nowMs

        val delaySeconds = TrafficEstimator.nextSampleDelaySeconds(delta)
        if (estimator.shouldCheckNow(counter, localRateGbPerMin, lookaheadMin = delaySeconds / 60.0)) {
            // The estimate would cross the threshold before the next sample
            // (or there is no anchor): get ground truth now. The poll
            // re-anchors, so this cannot re-trigger every sample.
            AppLog.log(
                context,
                "traffic: est ${estimate?.let { "%.2f GB".format(it) } ?: "no anchor"} → API check now",
            )
            PollWorker.pollNow(context)
        } else if (estimate != null) {
            AppLog.log(
                context,
                "traffic: est %.2f GB (Δ%.0f MB, %.1f MB/min) → sample in %d s".format(
                    estimate, delta / 1e6, localRateGbPerMin * 1024, delaySeconds,
                ),
            )
        }
        scheduleNext(context, delaySeconds)
        return Result.success()
    }

    companion object {
        private const val UNIQUE_WORK_NAME = "refillomat-traffic-sample"

        /** Combined mobile rx+tx bytes since boot, or -1 when unsupported. */
        fun mobileBytes(): Long {
            val rx = TrafficStats.getMobileRxBytes()
            val tx = TrafficStats.getMobileTxBytes()
            return if (rx < 0 || tx < 0) -1 else rx + tx
        }

        fun scheduleNext(context: Context, delaySeconds: Long) {
            val request = OneTimeWorkRequestBuilder<TrafficSamplerWorker>()
                .setInitialDelay(delaySeconds, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context)
                .enqueueUniqueWork(UNIQUE_WORK_NAME, ExistingWorkPolicy.REPLACE, request)
        }

        /** Start (or restart) the sampling chain immediately. */
        fun start(context: Context) = scheduleNext(context, 0)

        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(UNIQUE_WORK_NAME)
        }
    }
}

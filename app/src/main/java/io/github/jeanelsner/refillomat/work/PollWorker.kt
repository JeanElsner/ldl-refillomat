/*
 * The polling worker — Android counterpart of Monitor.run() in the desktop
 * app's monitor.py.
 *
 * Where the desktop app keeps a long-running thread that sleeps between
 * polls, Android would kill such a thread as soon as the app leaves the
 * foreground. Instead, each run of this worker performs exactly one poll
 * cycle (query → maybe refill → persist state) and then schedules its own
 * successor as a one-shot WorkManager request delayed by the adaptive
 * interval. One-shot self-rescheduling is used instead of periodic work
 * because periodic work has a fixed >= 15 min period, while the adaptive
 * interval needs to tighten down to 3 min as data burns down.
 */
package io.github.jeanelsner.refillomat.work

import android.content.Context
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import io.github.jeanelsner.refillomat.api.AuthenticationException
import io.github.jeanelsner.refillomat.api.DataStatus
import io.github.jeanelsner.refillomat.api.LidlConnectApi
import io.github.jeanelsner.refillomat.api.LidlConnectException
import io.github.jeanelsner.refillomat.config.AppStorage
import io.github.jeanelsner.refillomat.config.UiSnapshot
import io.github.jeanelsner.refillomat.monitor.AdaptivePoller
import io.github.jeanelsner.refillomat.monitor.SAMPLE_FAST_SECONDS
import io.github.jeanelsner.refillomat.monitor.TrafficAnchor
import io.github.jeanelsner.refillomat.notify.Notifications
import io.github.jeanelsner.refillomat.util.AppLog
import java.util.concurrent.TimeUnit

class PollWorker(appContext: Context, params: WorkerParameters) : Worker(appContext, params) {

    // WorkManager's REPLACE policy does not stop an already-running worker,
    // so a sampler-triggered "poll now" can overlap the scheduled poll.
    // Two overlapping password-grant logins make the backend answer 401
    // (observed 2026-07-05) — serialize all poll cycles in-process instead.
    override fun doWork(): Result = synchronized(POLL_LOCK) { doPollCycle() }

    private fun doPollCycle(): Result {
        val context = applicationContext
        val storage = AppStorage(context)
        val msisdn = storage.msisdn
        val password = storage.loadPassword()
        if (msisdn.isEmpty() || password == null) {
            // Not configured yet — stop the chain; the UI restarts it after login.
            return Result.failure()
        }

        val settings = storage.loadSettings()
        val poller = AdaptivePoller(settings, storage.loadPollerState())
        val api = LidlConnectApi(msisdn, password)
        val manualRefill = inputData.getBoolean(INPUT_MANUAL_REFILL, false)
        val now = System.currentTimeMillis()

        try {
            var status = api.dataStatus()
            val balance = try {
                api.balanceEur()
            } catch (e: LidlConnectException) {
                null
            }
            poller.updateRate(status, nowSec = now / 1000.0)

            var refilledAt: Long? = null
            if (manualRefill || poller.shouldAutoRefill(status)) {
                AppLog.log(
                    context,
                    if (manualRefill) {
                        "manual refill requested (active %.2f GB)".format(status.activeLeftGb)
                    } else {
                        "auto-refill triggered (active %.2f GB < threshold)".format(status.activeLeftGb)
                    },
                )
                val previousLeft = status.refill?.left ?: 0.0
                // The known backend quirk: the mutation may report an error
                // although the refill is executed anyway, so ignore the
                // immediate result and verify by watching the volume.
                api.refill(settings.refillOptionId)
                val newStatus = api.waitForRefill(previousLeft)
                if (newStatus != null) {
                    poller.onRefillCompleted()
                    status = newStatus
                    refilledAt = System.currentTimeMillis()
                    AppLog.log(context, "refill confirmed: %.2f GB left".format(newStatus.activeLeftGb))
                    Notifications.notifyRefill(context, newStatus)
                } else {
                    AppLog.log(context, "refill NOT confirmed within 2 min")
                    Notifications.notifyError(
                        context,
                        "Refill could not be confirmed within 2 minutes — check the customer portal.",
                    )
                }
            }

            storage.savePollerState(poller.exportState())
            val delaySeconds = poller.nextIntervalSeconds()
            AppLog.log(
                context,
                "poll: active %.2f GB, balance %s, rate %s → next in %.1f min".format(
                    status.activeLeftGb,
                    balance?.let { "%.2f €".format(it) } ?: "–",
                    poller.rateEwma?.let { "%.1f MB/min".format(it * 1024) } ?: "–",
                    delaySeconds / 60.0,
                ),
            )
            storage.saveSnapshot(
                snapshotFrom(status, balance, poller.rateEwma, now, delaySeconds, refilledAt, storage),
            )
            if (settings.watchTraffic) {
                // Fresh ground truth: re-anchor the dead-reckoning estimator
                // and make sure the sampling chain is alive.
                val counter = TrafficSamplerWorker.mobileBytes()
                if (counter >= 0) {
                    storage.saveTrafficAnchor(
                        TrafficAnchor(
                            epochMs = System.currentTimeMillis(),
                            activeLeftGb = status.activeLeftGb,
                            counterBytes = counter,
                        ),
                    )
                }
                TrafficSamplerWorker.scheduleNext(context, SAMPLE_FAST_SECONDS)
            }
            scheduleNext(context, delaySeconds)
            return Result.success()
        } catch (e: AuthenticationException) {
            // Wrong credentials (or captcha/MFA demanded): do NOT keep retrying —
            // repeated failed logins can trigger the captcha. The UI re-arms
            // the chain once the user fixes the login.
            storage.saveSnapshot(storage.loadSnapshot().copy(lastError = e.message, nextCheckEpochMs = null))
            AppLog.log(context, "AUTH ERROR: ${e.message} — polling stopped")
            Notifications.notifyError(context, "Login failed: ${e.message}")
            return Result.failure()
        } catch (e: Exception) {
            // Network hiccup etc. — like the desktop loop, log and keep going.
            val delaySeconds = poller.nextIntervalSeconds()
            AppLog.log(
                context,
                "error: ${e.javaClass.simpleName}: ${e.message} → retry in %.1f min".format(delaySeconds / 60.0),
            )
            storage.saveSnapshot(
                storage.loadSnapshot().copy(
                    lastError = "${e.javaClass.simpleName}: ${e.message}",
                    nextCheckEpochMs = now + (delaySeconds * 1000).toLong(),
                ),
            )
            scheduleNext(context, delaySeconds)
            return Result.success()
        }
    }

    private fun snapshotFrom(
        status: DataStatus,
        balance: Double?,
        rate: Double?,
        checkedAt: Long,
        delaySeconds: Double,
        refilledAt: Long?,
        storage: AppStorage,
    ): UiSnapshot = UiSnapshot(
        refillLeftGb = status.refill?.left,
        refillMaxGb = status.refill?.max,
        tariffLeftGb = status.tariff?.left,
        tariffMaxGb = status.tariff?.max,
        balanceEur = balance,
        rateGbPerMin = rate,
        lastCheckEpochMs = checkedAt,
        nextCheckEpochMs = checkedAt + (delaySeconds * 1000).toLong(),
        lastRefillEpochMs = refilledAt ?: storage.loadSnapshot().lastRefillEpochMs,
        lastError = null,
    )

    companion object {
        private const val UNIQUE_WORK_NAME = "refillomat-poll"
        private const val INPUT_MANUAL_REFILL = "manual_refill"
        private val POLL_LOCK = Any()

        /** Schedule the next poll cycle, replacing any pending one. */
        fun scheduleNext(context: Context, delaySeconds: Double) {
            val request = OneTimeWorkRequestBuilder<PollWorker>()
                .setInitialDelay(delaySeconds.toLong(), TimeUnit.SECONDS)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build(),
                )
                .build()
            WorkManager.getInstance(context)
                .enqueueUniqueWork(UNIQUE_WORK_NAME, ExistingWorkPolicy.REPLACE, request)
        }

        /** Poll right now (optionally booking a refill), replacing any pending poll. */
        fun pollNow(context: Context, manualRefill: Boolean = false) {
            val request = OneTimeWorkRequestBuilder<PollWorker>()
                .setInputData(Data.Builder().putBoolean(INPUT_MANUAL_REFILL, manualRefill).build())
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build(),
                )
                .build()
            WorkManager.getInstance(context)
                .enqueueUniqueWork(UNIQUE_WORK_NAME, ExistingWorkPolicy.REPLACE, request)
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(UNIQUE_WORK_NAME)
        }
    }
}

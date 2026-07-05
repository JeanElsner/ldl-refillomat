/*
 * Settings, poller-state and credential persistence.
 *
 * Counterpart of the desktop app's config.py: settings live in
 * SharedPreferences (as JSON blobs) and the account password is encrypted
 * with an AES key held in the Android Keystore — the platform equivalent
 * of the OS keyring used on the desktop.
 */
package io.github.jeanelsner.refillomat.config

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import io.github.jeanelsner.refillomat.monitor.PollerSettings
import io.github.jeanelsner.refillomat.monitor.PollerState
import io.github.jeanelsner.refillomat.monitor.TrafficAnchor
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Last poll outcome, persisted for the UI between worker runs. */
data class UiSnapshot(
    val refillLeftGb: Double? = null,
    val refillMaxGb: Double? = null,
    val tariffLeftGb: Double? = null,
    val tariffMaxGb: Double? = null,
    val balanceEur: Double? = null,
    val rateGbPerMin: Double? = null,
    val lastCheckEpochMs: Long? = null,
    val nextCheckEpochMs: Long? = null,
    val lastRefillEpochMs: Long? = null,
    val lastError: String? = null,
)

class AppStorage(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences("refillomat", Context.MODE_PRIVATE)

    // -- account ---------------------------------------------------------------

    var msisdn: String
        get() = prefs.getString(KEY_MSISDN, "") ?: ""
        set(value) = prefs.edit().putString(KEY_MSISDN, value).apply()

    fun savePassword(password: String) {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val ciphertext = cipher.doFinal(password.toByteArray(Charsets.UTF_8))
        prefs.edit()
            .putString(KEY_PASSWORD_IV, Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            .putString(KEY_PASSWORD_CT, Base64.encodeToString(ciphertext, Base64.NO_WRAP))
            .apply()
    }

    fun loadPassword(): String? {
        val iv = prefs.getString(KEY_PASSWORD_IV, null) ?: return null
        val ct = prefs.getString(KEY_PASSWORD_CT, null) ?: return null
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE,
                getOrCreateKey(),
                GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)),
            )
            String(cipher.doFinal(Base64.decode(ct, Base64.NO_WRAP)), Charsets.UTF_8)
        } catch (e: Exception) {
            // Key invalidated or data corrupted — treat as "no stored password".
            null
        }
    }

    fun clearPassword() {
        prefs.edit().remove(KEY_PASSWORD_IV).remove(KEY_PASSWORD_CT).apply()
    }

    // -- settings ----------------------------------------------------------------

    fun loadSettings(): PollerSettings {
        val raw = prefs.getString(KEY_SETTINGS, null) ?: return PollerSettings()
        return try {
            val json = JSONObject(raw)
            val defaults = PollerSettings()
            PollerSettings(
                autoRefill = json.optBoolean("auto_refill", defaults.autoRefill),
                thresholdGb = json.optDouble("threshold_gb", defaults.thresholdGb),
                maxIntervalMin = json.optDouble("max_interval_min", defaults.maxIntervalMin),
                minIntervalMin = json.optDouble("min_interval_min", defaults.minIntervalMin),
                jitter = json.optDouble("jitter", defaults.jitter),
                safetyFactor = json.optDouble("safety_factor", defaults.safetyFactor),
                bootstrapSamples = json.optInt("bootstrap_samples", defaults.bootstrapSamples),
                bootstrapIntervalMin = json.optDouble("bootstrap_interval_min", defaults.bootstrapIntervalMin),
                refillOptionId = json.optString("refill_option_id", defaults.refillOptionId),
                watchTraffic = json.optBoolean("watch_traffic", defaults.watchTraffic),
            )
        } catch (e: Exception) {
            PollerSettings()
        }
    }

    fun saveSettings(settings: PollerSettings) {
        val json = JSONObject()
            .put("auto_refill", settings.autoRefill)
            .put("threshold_gb", settings.thresholdGb)
            .put("max_interval_min", settings.maxIntervalMin)
            .put("min_interval_min", settings.minIntervalMin)
            .put("jitter", settings.jitter)
            .put("safety_factor", settings.safetyFactor)
            .put("bootstrap_samples", settings.bootstrapSamples)
            .put("bootstrap_interval_min", settings.bootstrapIntervalMin)
            .put("refill_option_id", settings.refillOptionId)
            .put("watch_traffic", settings.watchTraffic)
        prefs.edit().putString(KEY_SETTINGS, json.toString()).apply()
    }

    // -- poller state ------------------------------------------------------------

    fun loadPollerState(): PollerState {
        val raw = prefs.getString(KEY_POLLER_STATE, null) ?: return PollerState()
        return try {
            val json = JSONObject(raw)
            PollerState(
                lastSampleTimeSec = json.optDoubleOrNull("last_sample_time_sec"),
                lastSampleActiveGb = json.optDoubleOrNull("last_sample_active_gb"),
                rateEwma = json.optDoubleOrNull("rate_ewma"),
                rateSamples = json.optInt("rate_samples", 0),
                lastDropFraction = json.optDouble("last_drop_fraction", 0.0),
                lastActiveLeftGb = json.optDoubleOrNull("last_active_left_gb"),
            )
        } catch (e: Exception) {
            PollerState()
        }
    }

    fun savePollerState(state: PollerState) {
        val json = JSONObject()
            .put("last_sample_time_sec", state.lastSampleTimeSec)
            .put("last_sample_active_gb", state.lastSampleActiveGb)
            .put("rate_ewma", state.rateEwma)
            .put("rate_samples", state.rateSamples)
            .put("last_drop_fraction", state.lastDropFraction)
            .put("last_active_left_gb", state.lastActiveLeftGb)
        prefs.edit().putString(KEY_POLLER_STATE, json.toString()).apply()
    }

    fun clearPollerState() {
        prefs.edit().remove(KEY_POLLER_STATE).apply()
    }

    // -- traffic anchor (watchTraffic mode) ----------------------------------------

    fun loadTrafficAnchor(): TrafficAnchor? {
        val raw = prefs.getString(KEY_TRAFFIC_ANCHOR, null) ?: return null
        return try {
            val json = JSONObject(raw)
            TrafficAnchor(
                epochMs = json.getLong("epoch_ms"),
                activeLeftGb = json.getDouble("active_left_gb"),
                counterBytes = json.getLong("counter_bytes"),
            )
        } catch (e: Exception) {
            null
        }
    }

    fun saveTrafficAnchor(anchor: TrafficAnchor) {
        val json = JSONObject()
            .put("epoch_ms", anchor.epochMs)
            .put("active_left_gb", anchor.activeLeftGb)
            .put("counter_bytes", anchor.counterBytes)
        prefs.edit().putString(KEY_TRAFFIC_ANCHOR, json.toString()).apply()
    }

    fun clearTrafficAnchor() {
        prefs.edit()
            .remove(KEY_TRAFFIC_ANCHOR)
            .remove(KEY_LAST_SAMPLE_BYTES)
            .remove(KEY_LAST_SAMPLE_EPOCH_MS)
            .apply()
    }

    /** Counter value at the previous traffic sample; -1 when unknown. */
    var lastSampleCounterBytes: Long
        get() = prefs.getLong(KEY_LAST_SAMPLE_BYTES, -1L)
        set(value) = prefs.edit().putLong(KEY_LAST_SAMPLE_BYTES, value).apply()

    /** Wall-clock time of the previous traffic sample; -1 when unknown. */
    var lastSampleEpochMs: Long
        get() = prefs.getLong(KEY_LAST_SAMPLE_EPOCH_MS, -1L)
        set(value) = prefs.edit().putLong(KEY_LAST_SAMPLE_EPOCH_MS, value).apply()

    // -- UI snapshot ---------------------------------------------------------------

    fun loadSnapshot(): UiSnapshot {
        val raw = prefs.getString(KEY_SNAPSHOT, null) ?: return UiSnapshot()
        return try {
            val json = JSONObject(raw)
            UiSnapshot(
                refillLeftGb = json.optDoubleOrNull("refill_left_gb"),
                refillMaxGb = json.optDoubleOrNull("refill_max_gb"),
                tariffLeftGb = json.optDoubleOrNull("tariff_left_gb"),
                tariffMaxGb = json.optDoubleOrNull("tariff_max_gb"),
                balanceEur = json.optDoubleOrNull("balance_eur"),
                rateGbPerMin = json.optDoubleOrNull("rate_gb_per_min"),
                lastCheckEpochMs = json.optLongOrNull("last_check_epoch_ms"),
                nextCheckEpochMs = json.optLongOrNull("next_check_epoch_ms"),
                lastRefillEpochMs = json.optLongOrNull("last_refill_epoch_ms"),
                lastError = json.optString("last_error").ifEmpty { null },
            )
        } catch (e: Exception) {
            UiSnapshot()
        }
    }

    fun saveSnapshot(snapshot: UiSnapshot) {
        val json = JSONObject()
            .put("refill_left_gb", snapshot.refillLeftGb)
            .put("refill_max_gb", snapshot.refillMaxGb)
            .put("tariff_left_gb", snapshot.tariffLeftGb)
            .put("tariff_max_gb", snapshot.tariffMaxGb)
            .put("balance_eur", snapshot.balanceEur)
            .put("rate_gb_per_min", snapshot.rateGbPerMin)
            .put("last_check_epoch_ms", snapshot.lastCheckEpochMs)
            .put("next_check_epoch_ms", snapshot.nextCheckEpochMs)
            .put("last_refill_epoch_ms", snapshot.lastRefillEpochMs)
            .put("last_error", snapshot.lastError ?: "")
        prefs.edit().putString(KEY_SNAPSHOT, json.toString()).apply()
    }

    private companion object {
        const val KEY_MSISDN = "msisdn"
        const val KEY_PASSWORD_IV = "password_iv"
        const val KEY_PASSWORD_CT = "password_ct"
        const val KEY_SETTINGS = "settings"
        const val KEY_POLLER_STATE = "poller_state"
        const val KEY_SNAPSHOT = "snapshot"
        const val KEY_TRAFFIC_ANCHOR = "traffic_anchor"
        const val KEY_LAST_SAMPLE_BYTES = "last_sample_bytes"
        const val KEY_LAST_SAMPLE_EPOCH_MS = "last_sample_epoch_ms"

        const val KEYSTORE_ALIAS = "refillomat-password"
        const val TRANSFORMATION = "AES/GCM/NoPadding"

        fun getOrCreateKey(): SecretKey {
            val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            (keyStore.getKey(KEYSTORE_ALIAS, null) as? SecretKey)?.let { return it }
            val generator = KeyGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore",
            )
            generator.init(
                KeyGenParameterSpec.Builder(
                    KEYSTORE_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build(),
            )
            return generator.generateKey()
        }

        fun JSONObject.optDoubleOrNull(key: String): Double? =
            if (isNull(key)) null else optDouble(key).takeUnless { it.isNaN() }

        fun JSONObject.optLongOrNull(key: String): Long? =
            if (isNull(key)) null else optLong(key)
    }
}

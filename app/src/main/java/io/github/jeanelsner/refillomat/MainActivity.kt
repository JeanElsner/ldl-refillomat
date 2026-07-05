package io.github.jeanelsner.refillomat

import android.Manifest
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationManagerCompat
import io.github.jeanelsner.refillomat.api.AuthenticationException
import io.github.jeanelsner.refillomat.api.LidlConnectApi
import io.github.jeanelsner.refillomat.config.AppStorage
import io.github.jeanelsner.refillomat.config.UiSnapshot
import io.github.jeanelsner.refillomat.monitor.PollerSettings
import io.github.jeanelsner.refillomat.monitor.TrafficEstimator
import io.github.jeanelsner.refillomat.util.AppLog
import io.github.jeanelsner.refillomat.work.PollWorker
import io.github.jeanelsner.refillomat.work.TrafficSamplerWorker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    App()
                }
            }
        }
    }
}

private enum class Screen { Status, Settings, Log }

@Composable
private fun App() {
    val context = LocalContext.current
    val storage = remember { AppStorage(context) }
    var loggedIn by remember {
        mutableStateOf(storage.msisdn.isNotEmpty() && storage.loadPassword() != null)
    }
    var screen by remember { mutableStateOf(Screen.Status) }

    if (!loggedIn) {
        LoginScreen(storage = storage, onLoggedIn = { loggedIn = true })
        return
    }
    when (screen) {
        Screen.Status -> StatusScreen(
            storage = storage,
            onOpenSettings = { screen = Screen.Settings },
            onOpenLog = { screen = Screen.Log },
            onLogout = {
                PollWorker.cancel(context)
                TrafficSamplerWorker.cancel(context)
                storage.clearPassword()
                storage.clearPollerState()
                storage.clearTrafficAnchor()
                loggedIn = false
            },
        )
        Screen.Settings -> SettingsScreen(storage = storage, onBack = { screen = Screen.Status })
        Screen.Log -> LogScreen(onBack = { screen = Screen.Status })
    }
}

@Composable
private fun Header(
    title: String,
    onBack: (() -> Unit)? = null,
    actions: @Composable () -> Unit = {},
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth(),
    ) {
        if (onBack != null) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
            }
        }
        Text(
            title,
            style = MaterialTheme.typography.headlineMedium,
            modifier = Modifier.weight(1f),
        )
        actions()
    }
}

// -- login ----------------------------------------------------------------------

@Composable
private fun LoginScreen(storage: AppStorage, onLoggedIn: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var msisdn by remember { mutableStateOf(storage.msisdn) }
    var password by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Text("ldl-refillomat", style = MaterialTheme.typography.headlineLarge)
        Text(
            "Log in with your Lidl Connect credentials (kundenkonto.lidl-connect.de).",
            style = MaterialTheme.typography.bodyMedium,
        )
        Spacer(Modifier.height(24.dp))
        OutlinedTextField(
            value = msisdn,
            onValueChange = { msisdn = it.trim() },
            label = { Text("Phone number") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = password,
            onValueChange = { password = it },
            label = { Text("Password") },
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        error?.let {
            Spacer(Modifier.height(8.dp))
            Text(it, color = MaterialTheme.colorScheme.error)
        }
        Spacer(Modifier.height(16.dp))
        Button(
            onClick = {
                busy = true
                error = null
                scope.launch {
                    try {
                        // Validate before storing anything, like the desktop login dialog.
                        withContext(Dispatchers.IO) { LidlConnectApi(msisdn, password).login() }
                        storage.msisdn = msisdn
                        storage.savePassword(password)
                        storage.clearPollerState()
                        AppLog.log(context, "logged in as $msisdn")
                        PollWorker.pollNow(context)
                        onLoggedIn()
                    } catch (e: AuthenticationException) {
                        error = e.message
                    } catch (e: Exception) {
                        error = "${e.javaClass.simpleName}: ${e.message}"
                    } finally {
                        busy = false
                    }
                }
            },
            enabled = !busy && msisdn.isNotEmpty() && password.isNotEmpty(),
            modifier = Modifier.fillMaxWidth(),
        ) {
            if (busy) {
                CircularProgressIndicator(modifier = Modifier.height(20.dp))
            } else {
                Text("Log in")
            }
        }
    }
}

// -- status ---------------------------------------------------------------------

@Composable
private fun StatusScreen(
    storage: AppStorage,
    onOpenSettings: () -> Unit,
    onOpenLog: () -> Unit,
    onLogout: () -> Unit,
) {
    val context = LocalContext.current
    var snapshot by remember { mutableStateOf(storage.loadSnapshot()) }
    var autoRefill by remember { mutableStateOf(storage.loadSettings().autoRefill) }
    var watchTraffic by remember { mutableStateOf(storage.loadSettings().watchTraffic) }
    var estimatedLeftGb by remember { mutableStateOf<Double?>(null) }
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }

    // Ask for notification permission once (Android 13+).
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { }
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= 33 &&
            !NotificationManagerCompat.from(context).areNotificationsEnabled()
        ) {
            permissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    // The worker writes its results to storage; re-read once a second while
    // visible (also drives the countdown).
    LaunchedEffect(Unit) {
        while (true) {
            snapshot = storage.loadSnapshot()
            nowMs = System.currentTimeMillis()
            estimatedLeftGb = if (watchTraffic) {
                val counter = TrafficSamplerWorker.mobileBytes()
                if (counter >= 0) {
                    TrafficEstimator(storage.loadTrafficAnchor(), storage.loadSettings().thresholdGb)
                        .estimateLeftGb(counter)
                } else {
                    null
                }
            } else {
                null
            }
            delay(1000)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Header("ldl-refillomat") {
            IconButton(onClick = onOpenLog) {
                Icon(Icons.AutoMirrored.Filled.List, contentDescription = "Log")
            }
            IconButton(onClick = onOpenSettings) {
                Icon(Icons.Filled.Settings, contentDescription = "Settings")
            }
        }

        snapshot.lastError?.let {
            Card {
                Text(
                    "⚠ $it",
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(12.dp),
                )
            }
        }

        VolumeCard(
            title = "Refill volume",
            left = snapshot.refillLeftGb,
            max = snapshot.refillMaxGb,
        )
        VolumeCard(
            title = "Plan volume",
            left = snapshot.tariffLeftGb,
            max = snapshot.tariffMaxGb,
        )

        Card {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                InfoRow("Balance", snapshot.balanceEur?.let { "%.2f €".format(it) })
                InfoRow(
                    "Usage rate",
                    snapshot.rateGbPerMin?.let { "%.1f MB/min".format(it * 1024) },
                )
                if (watchTraffic) {
                    InfoRow(
                        "Est. remaining now",
                        estimatedLeftGb?.let { "%.2f GB".format(it.coerceAtLeast(0.0)) },
                    )
                }
                InfoRow("Last check", snapshot.lastCheckEpochMs?.let(::formatTime))
                InfoRow("Next check", countdownText(snapshot, nowMs))
                InfoRow(
                    "Last refill",
                    snapshot.lastRefillEpochMs?.let { formatTime(it) } ?: "—",
                )
            }
        }

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Auto-refill", style = MaterialTheme.typography.bodyLarge)
            Switch(
                checked = autoRefill,
                onCheckedChange = { checked ->
                    autoRefill = checked
                    storage.saveSettings(storage.loadSettings().copy(autoRefill = checked))
                },
            )
        }

        Column {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Watch local traffic", style = MaterialTheme.typography.bodyLarge)
                Switch(
                    checked = watchTraffic,
                    onCheckedChange = { checked ->
                        watchTraffic = checked
                        storage.saveSettings(storage.loadSettings().copy(watchTraffic = checked))
                        if (checked) {
                            AppLog.log(context, "traffic watching enabled")
                            // Sampler needs a fresh anchor — poll right away.
                            PollWorker.pollNow(context)
                        } else {
                            AppLog.log(context, "traffic watching disabled")
                            TrafficSamplerWorker.cancel(context)
                            storage.clearTrafficAnchor()
                        }
                    },
                )
            }
            Text(
                "Times checks from this phone's own data usage (incl. hotspot). " +
                    "Only enable when the Lidl Connect SIM is in this phone.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { PollWorker.pollNow(context) }) {
                Text("Check now")
            }
            OutlinedButton(onClick = { PollWorker.pollNow(context, manualRefill = true) }) {
                Text("Refill now")
            }
        }

        TextButton(onClick = onLogout) {
            Text("Log out")
        }
    }
}

@Composable
private fun VolumeCard(title: String, left: Double?, max: Double?) {
    Card {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text(
                    if (left != null && max != null) {
                        "%.2f / %.0f GB".format(left, max)
                    } else {
                        "—"
                    },
                    style = MaterialTheme.typography.titleMedium,
                )
            }
            LinearProgressIndicator(
                progress = {
                    if (left != null && max != null && max > 0) {
                        (left / max).toFloat()
                    } else {
                        0f
                    }
                },
                drawStopIndicator = {}, // no end-of-track dot
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun InfoRow(label: String, value: String?) {
    Row(
        horizontalArrangement = Arrangement.SpaceBetween,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium)
        Text(value ?: "—", style = MaterialTheme.typography.bodyMedium)
    }
}

// -- settings -------------------------------------------------------------------

@Composable
private fun SettingsScreen(storage: AppStorage, onBack: () -> Unit) {
    val current = remember { storage.loadSettings() }
    var thresholdGb by remember { mutableStateOf(current.thresholdGb.toPlainString()) }
    var minIntervalMin by remember { mutableStateOf(current.minIntervalMin.toPlainString()) }
    var maxIntervalMin by remember { mutableStateOf(current.maxIntervalMin.toPlainString()) }
    var jitter by remember { mutableStateOf(current.jitter.toPlainString()) }
    var safetyFactor by remember { mutableStateOf(current.safetyFactor.toPlainString()) }
    var bootstrapSamples by remember { mutableStateOf(current.bootstrapSamples.toString()) }
    var bootstrapIntervalMin by remember { mutableStateOf(current.bootstrapIntervalMin.toPlainString()) }
    var refillOptionId by remember { mutableStateOf(current.refillOptionId) }
    var error by remember { mutableStateOf<String?>(null) }

    fun applyDefaults(defaults: PollerSettings) {
        thresholdGb = defaults.thresholdGb.toPlainString()
        minIntervalMin = defaults.minIntervalMin.toPlainString()
        maxIntervalMin = defaults.maxIntervalMin.toPlainString()
        jitter = defaults.jitter.toPlainString()
        safetyFactor = defaults.safetyFactor.toPlainString()
        bootstrapSamples = defaults.bootstrapSamples.toString()
        bootstrapIntervalMin = defaults.bootstrapIntervalMin.toPlainString()
        refillOptionId = defaults.refillOptionId
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Header("Settings", onBack = onBack)

        NumberField("Refill threshold (GB)", thresholdGb) { thresholdGb = it }
        NumberField("Fastest check interval (min)", minIntervalMin) { minIntervalMin = it }
        NumberField("Slowest check interval (min)", maxIntervalMin) { maxIntervalMin = it }
        NumberField("Interval jitter (0–0.9)", jitter) { jitter = it }
        NumberField("Safety factor (checks before threshold)", safetyFactor) { safetyFactor = it }
        NumberField("Bootstrap samples", bootstrapSamples) { bootstrapSamples = it }
        NumberField("Bootstrap interval (min)", bootstrapIntervalMin) { bootstrapIntervalMin = it }
        OutlinedTextField(
            value = refillOptionId,
            onValueChange = { refillOptionId = it.trim() },
            label = { Text("Refill tariff-option id") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )

        error?.let {
            Text(it, color = MaterialTheme.colorScheme.error)
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                error = validateAndSave(
                    storage, thresholdGb, minIntervalMin, maxIntervalMin, jitter,
                    safetyFactor, bootstrapSamples, bootstrapIntervalMin, refillOptionId,
                )
                if (error == null) {
                    onBack()
                }
            }) {
                Text("Save")
            }
            OutlinedButton(onClick = { applyDefaults(PollerSettings()) }) {
                Text("Reset to defaults")
            }
        }
        Text(
            "Changes apply from the next check on.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun NumberField(label: String, value: String, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
}

/** Parse + validate the fields; persist and return null, or return an error message. */
private fun validateAndSave(
    storage: AppStorage,
    thresholdGb: String,
    minIntervalMin: String,
    maxIntervalMin: String,
    jitter: String,
    safetyFactor: String,
    bootstrapSamples: String,
    bootstrapIntervalMin: String,
    refillOptionId: String,
): String? {
    fun num(label: String, raw: String): Double =
        raw.replace(',', '.').toDoubleOrNull()
            ?: throw IllegalArgumentException("$label: not a number")
    try {
        val threshold = num("Threshold", thresholdGb)
        val minI = num("Fastest interval", minIntervalMin)
        val maxI = num("Slowest interval", maxIntervalMin)
        val jit = num("Jitter", jitter)
        val safety = num("Safety factor", safetyFactor)
        val samples = bootstrapSamples.toIntOrNull()
            ?: throw IllegalArgumentException("Bootstrap samples: not a whole number")
        val bootI = num("Bootstrap interval", bootstrapIntervalMin)
        if (threshold < 0) throw IllegalArgumentException("Threshold must be ≥ 0")
        if (minI <= 0 || maxI <= 0 || minI > maxI) {
            throw IllegalArgumentException("Intervals must be > 0 and fastest ≤ slowest")
        }
        if (jit < 0 || jit > 0.9) throw IllegalArgumentException("Jitter must be within 0–0.9")
        if (safety <= 0) throw IllegalArgumentException("Safety factor must be > 0")
        if (samples < 1) throw IllegalArgumentException("Bootstrap samples must be ≥ 1")
        if (bootI <= 0) throw IllegalArgumentException("Bootstrap interval must be > 0")
        if (refillOptionId.isEmpty()) throw IllegalArgumentException("Tariff-option id must not be empty")
        storage.saveSettings(
            storage.loadSettings().copy(
                thresholdGb = threshold,
                minIntervalMin = minI,
                maxIntervalMin = maxI,
                jitter = jit,
                safetyFactor = safety,
                bootstrapSamples = samples,
                bootstrapIntervalMin = bootI,
                refillOptionId = refillOptionId,
            ),
        )
        return null
    } catch (e: IllegalArgumentException) {
        return e.message
    }
}

private fun Double.toPlainString(): String =
    if (this == toLong().toDouble()) toLong().toString() else toString()

// -- log ------------------------------------------------------------------------

@Composable
private fun LogScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    var lines by remember { mutableStateOf(AppLog.read(context)) }

    LaunchedEffect(Unit) {
        while (true) {
            lines = AppLog.read(context)
            delay(2000)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
    ) {
        Header("Log", onBack = onBack) {
            TextButton(onClick = {
                AppLog.clear(context)
                lines = emptyList()
            }) {
                Text("Clear")
            }
        }
        if (lines.isEmpty()) {
            Text(
                "No entries yet — the log fills as checks run.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        // Newest first — the interesting entry is always on top.
        LazyColumn(modifier = Modifier.weight(1f)) {
            items(lines.asReversed()) { line ->
                Text(
                    line,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    lineHeight = 15.sp,
                )
            }
        }
    }
}

private fun formatTime(epochMs: Long): String =
    SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(epochMs))

private fun countdownText(snapshot: UiSnapshot, nowMs: Long): String {
    val next = snapshot.nextCheckEpochMs ?: return "—"
    val seconds = (next - nowMs) / 1000
    return if (seconds <= 0) {
        "due"
    } else {
        "in %d:%02d min".format(seconds / 60, seconds % 60)
    }
}

package com.ezhou.adbconnect.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.ezhou.adbconnect.MetricEvent
import com.ezhou.adbconnect.Metrics
import com.ezhou.adbconnect.MetricsSnapshot
import com.ezhou.adbconnect.NetworkGate
import com.ezhou.adbconnect.StayAwake
import com.ezhou.adbconnect.TokenStore
import com.ezhou.adbconnect.WirelessDebugging
import com.ezhou.adbconnect.net.isListeningOnThisDevice
import com.ezhou.adbconnect.pendingUpdateFile
import com.ezhou.adbconnect.service.LISTEN_PORT
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val GRANT_COMMAND =
    "adb shell pm grant com.ezhou.adbconnect android.permission.WRITE_SECURE_SETTINGS"

private data class UiState(
    val serviceRunning: Boolean = false,
    val permissionGranted: Boolean = false,
    val debuggingEnabled: Boolean = false,
    val port: Int? = null,
    val dozeExempt: Boolean = false,
    val token: String = "",
    val busy: Boolean = false,
    val lastError: String? = null,
    val metrics: MetricsSnapshot? = null,
    val pendingUpdate: Boolean = false,
    val awakeEnabled: Boolean = true,
    val awakeWindowMinutes: Int = 30,
    val awakeDeadlineMs: Long? = null,
    val wakePermissionGranted: Boolean = false,
    val currentSsid: String? = null,
    val allowedSsids: Set<String> = emptySet(),
    val canReadSsid: Boolean = false,
)

@Composable
fun AdbConnectScreen(onInstallUpdate: () -> Unit) {
    val context = LocalContext.current
    var state by remember { mutableStateOf(UiState(token = TokenStore.getOrCreate(context))) }
    val scope = rememberCoroutineScope()

    // Scoped to STARTED, not to the composition: the foreground service keeps this process alive
    // forever, so a plain LaunchedEffect leaves the Activity composed after onStop and the poll
    // runs 28800 times a day against a screen nobody is looking at.
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                val (serviceRunning, metricsSnapshot) = withContext(Dispatchers.IO) {
                    isListeningOnThisDevice(LISTEN_PORT) to Metrics.snapshot(context)
                }
                val status = WirelessDebugging.statusWithoutPort(context)
                state = state.copy(
                    serviceRunning = serviceRunning,
                    permissionGranted = status.permissionGranted,
                    debuggingEnabled = status.enabled,
                    port = state.port.takeIf { status.enabled },
                    dozeExempt = isIgnoringBatteryOptimizations(context),
                    metrics = metricsSnapshot,
                    pendingUpdate = pendingUpdateFile(context).exists(),
                    awakeEnabled = StayAwake.isEnabled(context),
                    awakeWindowMinutes = StayAwake.windowMinutes(context),
                    awakeDeadlineMs = StayAwake.deadlineMs(context),
                    wakePermissionGranted = StayAwake.isWakePermissionGranted(context),
                    currentSsid = NetworkGate.currentSsid(context),
                    allowedSsids = NetworkGate.allowedNetworks(context),
                    canReadSsid = NetworkGate.canReadSsid(context),
                )
                delay(3000)
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text("ADB Connection Service", style = MaterialTheme.typography.headlineSmall)

        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            StatusRow("Service running", if (state.serviceRunning) "yes" else "no")
            StatusRow("Listen port", LISTEN_PORT.toString())
            StatusRow("WRITE_SECURE_SETTINGS granted", if (state.permissionGranted) "yes" else "no")
            StatusRow("Wireless debugging", if (state.debuggingEnabled) "on" else "off")
            StatusRow("Debugging port", state.port?.toString() ?: "unknown")
            StatusRow("Reachable while idle", if (state.dozeExempt) "yes" else "no — see below")
        }

        if (!state.dozeExempt) {
            Text(
                "Android is free to cut this app off the network once the phone has been idle a " +
                    "while, which is when the PC needs it most. Exempt it from battery " +
                    "optimisation — bootstrap.sh does this over adb, or tap here.",
                style = MaterialTheme.typography.bodyMedium,
            )
            Button(onClick = { context.startActivity(batteryOptimizationSettingsIntent(context)) }) {
                Text("Exempt from battery optimisation")
            }
        }

        KeepAwakeSection(
            enabled = state.awakeEnabled,
            windowMinutes = state.awakeWindowMinutes,
            deadlineMs = state.awakeDeadlineMs,
            wakePermissionGranted = state.wakePermissionGranted,
            onEnabledChange = {
                StayAwake.setEnabled(context, it)
                state = state.copy(awakeEnabled = it, awakeDeadlineMs = StayAwake.deadlineMs(context))
            },
            onWindowChange = {
                StayAwake.setWindowMinutes(context, it)
                state = state.copy(awakeWindowMinutes = it)
            },
        )

        AllowedNetworksSection(
            currentSsid = state.currentSsid,
            allowedSsids = state.allowedSsids,
            canReadSsid = state.canReadSsid,
            onAllow = { ssid ->
                NetworkGate.allow(context, ssid)
                NetworkGate.apply(context, onWifi = true, ssid = ssid)
                state = state.copy(allowedSsids = NetworkGate.allowedNetworks(context))
            },
            onRemove = { ssid ->
                NetworkGate.remove(context, ssid)
                val liveSsid = NetworkGate.currentSsid(context)
                NetworkGate.apply(context, onWifi = NetworkGate.isOnWifi(context), ssid = liveSsid)
                state = state.copy(
                    currentSsid = liveSsid,
                    allowedSsids = NetworkGate.allowedNetworks(context),
                )
            },
        )

        state.metrics?.let { UsageSection(it) }

        if (state.pendingUpdate) {
            Text(
                "A new build has been pushed to this phone. If no notification appeared, install it " +
                    "here.",
                style = MaterialTheme.typography.bodyMedium,
            )
            Button(onClick = onInstallUpdate) { Text("Install pushed update") }
        }

        if (!state.permissionGranted) {
            Text(
                "Grant this once (bootstrap.sh does it automatically), then relaunch:",
                style = MaterialTheme.typography.bodyMedium,
            )
            SelectableMono(GRANT_COMMAND)
        }

        Text("Auth token (read by the LAN script, never type this by hand)", style = MaterialTheme.typography.labelLarge)
        SelectableMono(state.token)

        Button(
            onClick = {
                scope.launch {
                    Metrics.record(context, MetricEvent.ENABLE_MANUAL)
                    state = state.copy(busy = true, lastError = null)
                    val status = WirelessDebugging.enable(context)
                    state = state.copy(
                        busy = false,
                        permissionGranted = status.permissionGranted,
                        debuggingEnabled = status.enabled,
                        port = status.port,
                        lastError = status.error,
                    )
                }
            },
            enabled = !state.busy,
        ) {
            Text(if (state.busy) "Enabling…" else "Enable wireless debugging now")
        }

        state.lastError?.let {
            Text(it, color = MaterialTheme.colorScheme.error)
        }
    }
}

private fun isIgnoringBatteryOptimizations(context: Context): Boolean =
    context.getSystemService(PowerManager::class.java)
        .isIgnoringBatteryOptimizations(context.packageName)

/**
 * ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS shows a one-tap dialog but is Play-policy restricted;
 * this app is sideloaded, so it is the right one. Should a future Android refuse to resolve it, the
 * settings list still gets the user to the same toggle in two more taps.
 */
private fun batteryOptimizationSettingsIntent(context: Context): Intent {
    val request = Intent(
        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
        Uri.parse("package:${context.packageName}"),
    )
    return if (request.resolveActivity(context.packageManager) != null) {
        request
    } else {
        Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
    }
}

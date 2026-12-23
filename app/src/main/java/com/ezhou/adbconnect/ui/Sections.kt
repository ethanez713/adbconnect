package com.ezhou.adbconnect.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.ezhou.adbconnect.EventCount
import com.ezhou.adbconnect.MetricEvent
import com.ezhou.adbconnect.MetricsSnapshot
import com.ezhou.adbconnect.NetworkGate
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

private val awakeWindowChoices = listOf(15, 30, 60, 120)
private val clockFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

@Composable
internal fun KeepAwakeSection(
    enabled: Boolean,
    windowMinutes: Int,
    deadlineMs: Long?,
    wakePermissionGranted: Boolean,
    onEnabledChange: (Boolean) -> Unit,
    onWindowChange: (Int) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Keep awake during adb sessions", style = MaterialTheme.typography.titleSmall)
            Switch(checked = enabled, onCheckedChange = onEnabledChange)
        }
        if (enabled) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                awakeWindowChoices.forEach { minutes ->
                    FilterChip(
                        selected = minutes == windowMinutes,
                        onClick = { onWindowChange(minutes) },
                        label = { Text(if (minutes < 60) "$minutes min" else "${minutes / 60} h") },
                    )
                }
            }
            StatusRow(
                "Stay awake while charging",
                deadlineMs?.let { "until ${Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).format(clockFormatter)}" }
                    ?: "idle",
            )
            StatusRow("Wake screen permission", if (wakePermissionGranted) "granted" else "no — run bootstrap.sh")
        }
    }
}

@Composable
internal fun AllowedNetworksSection(
    currentSsid: String?,
    allowedSsids: Set<String>,
    canReadSsid: Boolean,
    onAllow: (String) -> Unit,
    onRemove: (String) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Auto-enable on these Wi-Fi networks", style = MaterialTheme.typography.titleSmall)
        StatusRow("Current network", currentSsid ?: "unknown")
        if (!canReadSsid) {
            val missingPermission = !NetworkGate.hasLocationPermission(LocalContext.current)
            Text(
                if (missingPermission) {
                    "Location permission missing — run bootstrap.sh"
                } else {
                    "Turn Location on to recognise networks"
                },
                style = MaterialTheme.typography.bodyMedium,
            )
        } else if (currentSsid != null && currentSsid !in allowedSsids) {
            Button(onClick = { onAllow(currentSsid) }) {
                Text("Allow this network")
            }
        }
        allowedSsids.sorted().forEach { ssid ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    ssid,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { onRemove(ssid) }) { Text("Remove") }
            }
        }
    }
}

private val dateFormatter: DateTimeFormatter = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM)
private val countColumnWidth = 48.dp

@Composable
internal fun UsageSection(metrics: MetricsSnapshot) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("Usage", style = MaterialTheme.typography.titleSmall)
        Row(modifier = Modifier.fillMaxWidth()) {
            Text("", modifier = Modifier.weight(1f))
            Text(
                "30d",
                style = MaterialTheme.typography.labelSmall,
                textAlign = TextAlign.End,
                modifier = Modifier.width(countColumnWidth),
            )
            Text(
                "all",
                style = MaterialTheme.typography.labelSmall,
                textAlign = TextAlign.End,
                modifier = Modifier.width(countColumnWidth),
            )
        }
        MetricEvent.entries.forEach { event ->
            val count = metrics.counts[event] ?: EventCount(0, 0)
            MetricRow(
                label = event.label,
                last30 = count.last30,
                total = count.total,
                indent = if (event.breaksDownEnable) 12.dp else 0.dp,
            )
        }
        Text(
            "Tracking since ${metrics.since.format(dateFormatter)}",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun MetricRow(label: String, last30: Long, total: Long, indent: Dp) {
    Row(modifier = Modifier.fillMaxWidth()) {
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f).padding(start = indent),
        )
        Text(
            last30.toString(),
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.End,
            modifier = Modifier.width(countColumnWidth),
        )
        Text(
            total.toString(),
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.End,
            modifier = Modifier.width(countColumnWidth),
        )
    }
}

@Composable
internal fun StatusRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium)
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
internal fun SelectableMono(text: String) {
    SelectionContainer {
        Text(
            text,
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .padding(12.dp),
        )
    }
}

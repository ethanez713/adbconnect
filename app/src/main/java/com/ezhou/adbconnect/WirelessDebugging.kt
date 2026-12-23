package com.ezhou.adbconnect

import android.content.Context
import android.os.Build
import android.os.SystemClock
import com.ezhou.adbconnect.net.findAdbTlsConnectPort
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Long enough for an adbd that is already advertising to resolve (nearly all do so under 2s), short
 * enough to leave room for a restart. The three phases together, and the port finder's default
 * window, must stay under the response budget in ControlEndpoints. */
private const val ALREADY_ON_PROBE_MS = 3_000L
private const val RESTART_GAP_MS = 1_000L
private const val RESTART_RESOLVE_MS = 8_000L
private const val FRESH_RESOLVE_MS = 11_000L

data class DebuggingStatus(val enabled: Boolean, val port: Int?, val permissionGranted: Boolean) {
    val error: String?
        get() = if (permissionGranted) null else "WRITE_SECURE_SETTINGS not granted"

    fun toJson(): JSONObject = JSONObject().apply {
        put("ok", true)
        put("debuggingEnabled", enabled)
        put("port", port ?: JSONObject.NULL)
        put("model", Build.MODEL)
        put("permissionGranted", permissionGranted)
        error?.let { put("error", it) }
    }
}

object WirelessDebugging {
    fun statusWithoutPort(context: Context) = DebuggingStatus(
        enabled = SecureSettingsWriter.isWirelessDebuggingEnabled(context),
        port = null,
        permissionGranted = SecureSettingsWriter.isPermissionGranted(context),
    )

    suspend fun status(context: Context): DebuggingStatus {
        val status = statusWithoutPort(context)
        return if (status.enabled) status.copy(port = findAdbTlsConnectPort(context)) else status
    }

    /** Off the caller's thread because the settings write can block for as long as the system's
     * per-network consent prompt is on screen, and the in-app button calls this from the main one. */
    suspend fun enable(context: Context): DebuggingStatus = withContext(Dispatchers.IO) {
        val before = statusWithoutPort(context)
        if (!before.permissionGranted) {
            Metrics.record(context, MetricEvent.ENABLE_DENIED)
            return@withContext before
        }
        val startedAt = SystemClock.elapsedRealtime()
        val port = turnOnAndFindPort(
            alreadyOn = before.enabled,
            write = { on ->
                if (on) SecureSettingsWriter.enableWirelessDebugging(context)
                else SecureSettingsWriter.disableWirelessDebugging(context)
            },
            findPort = { timeoutMs -> findAdbTlsConnectPort(context, timeoutMs) },
            record = { Metrics.record(context, it) },
        )
        if (port != null) {
            Metrics.record(context, MetricEvent.ENABLE_PORT_FOUND)
            Metrics.record(context, resolveLatencyBucket(SystemClock.elapsedRealtime() - startedAt))
        } else {
            Metrics.record(context, MetricEvent.ENABLE_PORT_TIMEOUT)
        }
        statusWithoutPort(context).copy(port = port)
    }

    private fun resolveLatencyBucket(ms: Long): MetricEvent = when {
        ms < 2_000 -> MetricEvent.ENABLE_PORT_LT2S
        ms < 4_000 -> MetricEvent.ENABLE_PORT_LT4S
        ms < 8_000 -> MetricEvent.ENABLE_PORT_LT8S
        else -> MetricEvent.ENABLE_PORT_GTE8S
    }
}

/**
 * The setting can read on while adbd has no TLS listener. Writing 1 over 1 fires no change, so the
 * system never restarts adbd; only an off/on edge does, same as the toggle in Settings.
 */
internal suspend fun turnOnAndFindPort(
    alreadyOn: Boolean,
    write: (on: Boolean) -> Unit,
    findPort: suspend (timeoutMs: Long) -> Int?,
    record: (MetricEvent) -> Unit,
): Int? {
    if (!alreadyOn) {
        record(MetricEvent.ENABLE_FLIPPED)
        write(true)
        return findPort(FRESH_RESOLVE_MS)
    }
    record(MetricEvent.ENABLE_ALREADY_ON)
    findPort(ALREADY_ON_PROBE_MS)?.let { return it }

    record(MetricEvent.ENABLE_RESTARTED)
    write(false)
    // Both writes land on the same system handler; without a gap the off edge can be coalesced away
    // before adbd is ever torn down.
    delay(RESTART_GAP_MS)
    write(true)
    return findPort(RESTART_RESOLVE_MS)
}

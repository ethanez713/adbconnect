package com.ezhou.adbconnect.service

import android.content.Context
import android.os.Build
import com.ezhou.adbconnect.DebuggingStatus
import com.ezhou.adbconnect.MAX_APK_BYTES
import com.ezhou.adbconnect.MetricEvent
import com.ezhou.adbconnect.Metrics
import com.ezhou.adbconnect.StageOutcome
import com.ezhou.adbconnect.StayAwake
import com.ezhou.adbconnect.TokenStore
import com.ezhou.adbconnect.WirelessDebugging
import com.ezhou.adbconnect.net.HttpRequest
import com.ezhou.adbconnect.net.HttpResponse
import com.ezhou.adbconnect.net.TokenGatedRoutes
import com.ezhou.adbconnect.net.errorResponse
import com.ezhou.adbconnect.stageAndPrompt
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import org.json.JSONObject

/** Two seconds inside the 15s tools/adbwake allows, and two past the port finder's window, so a
 * full-length lookup still gets its answer out. */
private const val RESPONSE_BUDGET_MS = 13_000L

/** Long enough for a write that needs no consent to land. */
private const val CONSENT_GRACE_MS = 2_000L

private val enableInFlight = AtomicBoolean(false)
private val installInFlight = AtomicBoolean(false)

/** The contract with tools/adbwake and tools/adbpush: a change to a path, a status or a JSON field
 * here has to land there too. */
internal fun controlEndpoints(context: Context) = TokenGatedRoutes(
    routes = mapOf(
        "GET /status" to { _ -> status(context) },
        "GET /enable" to { _ -> enable(context) },
        "POST /install" to { request -> install(context, request) },
    ),
    token = { TokenStore.getOrCreate(context) },
    onRejected = { Metrics.record(context, MetricEvent.AUTH_REJECTED) },
)

private fun status(context: Context): HttpResponse {
    Metrics.record(context, MetricEvent.STATUS_REMOTE)
    val status = answerWithin(RESPONSE_BUDGET_MS) { runBlocking { WirelessDebugging.status(context) } }
    return debuggingResponse(context, status)
}

private fun enable(context: Context): HttpResponse {
    Metrics.record(context, MetricEvent.ENABLE_REMOTE)
    StayAwake.touch(context)
    // A write parked on the consent dialog stays parked until it is tapped, so a caller that retries
    // would only stack up threads waiting on the same tap and pay the full budget each time to learn
    // nothing new.
    if (!enableInFlight.compareAndSet(false, true)) return joinEnable(context)
    val status = answerWithin(RESPONSE_BUDGET_MS) {
        try {
            runBlocking { WirelessDebugging.enable(context) }
        } finally {
            enableInFlight.set(false)
        }
    }
    return debuggingResponse(context, status)
}

private fun joinEnable(context: Context): HttpResponse {
    val status = answerWithin(RESPONSE_BUDGET_MS) {
        val finished = awaitEnable(
            inFlight = enableInFlight::get,
            enabled = { WirelessDebugging.statusWithoutPort(context).enabled },
            graceMs = CONSENT_GRACE_MS,
        )
        if (finished) runBlocking { WirelessDebugging.status(context) } else null
    }
    return debuggingResponse(context, status)
}

/** False when the write already running is parked on the consent dialog. */
internal fun awaitEnable(inFlight: () -> Boolean, enabled: () -> Boolean, graceMs: Long): Boolean {
    val started = System.nanoTime()
    while (inFlight()) {
        val waitedMs = (System.nanoTime() - started) / 1_000_000
        if (waitedMs >= graceMs && !enabled()) return false
        Thread.sleep(50)
    }
    return true
}

private fun debuggingResponse(context: Context, status: DebuggingStatus?): HttpResponse {
    if (status != null) return HttpResponse(200, status.toJson())
    Metrics.record(context, MetricEvent.REQUEST_STALLED)
    return HttpResponse(503, stalledJson(WirelessDebugging.statusWithoutPort(context)))
}

/**
 * The first time wireless debugging is enabled on a given Wi-Fi network Android puts up "Allow
 * wireless debugging on this network?", and the write to `adb_wifi_enabled` does not return until
 * someone taps it. No permission this app can hold dismisses that dialog, so the most it can do is
 * name the tap it is waiting for.
 *
 * Which call stalled cannot be seen from outside the phone, but the setting can: if it reads on, the
 * write landed and port discovery is what overran; if off, the write is still parked.
 */
private fun stalledJson(status: DebuggingStatus): JSONObject = JSONObject().apply {
    put("ok", false)
    put("awaitingConsent", !status.enabled)
    put(
        "error",
        if (status.enabled) {
            "debugging is on but the adb port did not resolve within ${RESPONSE_BUDGET_MS}ms"
        } else {
            "waiting for the on-device \"Allow wireless debugging on this network?\" prompt"
        },
    )
    put("debuggingEnabled", status.enabled)
    put("permissionGranted", status.permissionGranted)
    put("model", Build.MODEL)
}

/**
 * The PC streams an APK up when it cannot reach adb but can still reach this listener. What makes
 * accepting a pushed executable safe is [stageAndPrompt]; this only bounds the upload and gets it to
 * disk.
 */
private fun install(context: Context, request: HttpRequest): HttpResponse {
    Metrics.record(context, MetricEvent.INSTALL_REMOTE)
    val length = request.contentLength
    if (length == null || length <= 0) return errorResponse(400, "missing or invalid Content-Length")
    if (length > MAX_APK_BYTES) {
        Metrics.record(context, MetricEvent.INSTALL_REJECTED)
        return errorResponse(413, "APK exceeds $MAX_APK_BYTES bytes")
    }
    if (!installInFlight.compareAndSet(false, true)) {
        return errorResponse(503, "an install is already in progress")
    }
    val upload = File(context.cacheDir, "upload.apk")
    return try {
        copyExactly(request.body, upload, length)
        when (val outcome = stageAndPrompt(context, upload)) {
            is StageOutcome.Ok -> HttpResponse(200, stagedJson(outcome))
            is StageOutcome.Rejected -> {
                Metrics.record(context, MetricEvent.INSTALL_REJECTED)
                errorResponse(400, outcome.reason)
            }
        }
    } catch (e: IOException) {
        Metrics.record(context, MetricEvent.INSTALL_REJECTED)
        errorResponse(400, "upload failed: ${e.message}")
    } finally {
        upload.delete()
        installInFlight.set(false)
    }
}

private fun stagedJson(staged: StageOutcome.Ok) = JSONObject().apply {
    put("ok", true)
    put("staged", true)
    put("pendingUserAction", true)
    put("versionCode", staged.versionCode)
    put("versionName", staged.versionName ?: JSONObject.NULL)
    put("model", Build.MODEL)
}

/** Streamed so a large APK never sits in memory. A stream that ends early is a truncated upload, not
 * a short APK. */
internal fun copyExactly(input: InputStream, dest: File, length: Long) {
    val buffer = ByteArray(8192)
    var remaining = length
    dest.outputStream().use { out ->
        while (remaining > 0) {
            val read = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (read == -1) throw IOException("stream ended $remaining bytes short of Content-Length")
            out.write(buffer, 0, read)
            remaining -= read
        }
    }
}

/**
 * Null once [budgetMs] has passed. The settings write and NSD discovery are both binder calls into
 * system services and neither is guaranteed to come back, so [work] runs on a thread this one is
 * willing to abandon: a caller that gets no answer cannot tell a wedged phone from an absent one.
 */
internal fun <T : Any> answerWithin(budgetMs: Long, work: () -> T?): T? {
    val answer = ArrayBlockingQueue<Result<T?>>(1)
    thread(name = "adbconnect-work", isDaemon = true) { answer.offer(runCatching(work)) }
    return answer.poll(budgetMs, TimeUnit.MILLISECONDS)?.getOrThrow()
}

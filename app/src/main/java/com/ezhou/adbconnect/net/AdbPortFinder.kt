package com.ezhou.adbconnect.net

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import com.ezhou.adbconnect.MetricEvent
import com.ezhou.adbconnect.Metrics
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.BlockingQueue
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val TAG = "AdbPortFinder"
private const val SERVICE_TYPE = "_adb-tls-connect._tcp"
private const val NO_PORT = -1
private const val RESOLVE_TIMEOUT_MS = 3_000L
private const val RETRY_DELAY_MS = 500L

/**
 * The port this phone's own adbd is listening on, or null if none turned up within [timeoutMs].
 *
 * adbd takes up to several seconds to start advertising after `adb_wifi_enabled` flips, so discovery
 * runs for the whole window instead of sampling once. The default window sits just inside the
 * service's per-request response budget.
 *
 * Discovery runs on a thread the caller is willing to abandon: `discoverServices` is a binder call
 * that is not guaranteed to return, and cancelling a coroutine cannot unblock a thread stuck in one.
 */
suspend fun findAdbTlsConnectPort(context: Context, timeoutMs: Long = 11_000): Int? {
    val nsdManager = context.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return null
    val answer = ArrayBlockingQueue<Int>(1)

    thread(name = "adb-port-finder", isDaemon = true) {
        val advertised = LinkedBlockingQueue<NsdServiceInfo>()
        val listener = discoveryListener(advertised, onStartFailed = { answer.offer(NO_PORT) })
        try {
            nsdManager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
            val port = firstPortOnThisDevice(
                advertised,
                timeoutMs,
                resolve = { nsdManager.resolvePort(context, it) },
                isOnThisDevice = ::isListeningOnThisDevice,
            )
            answer.offer(port ?: NO_PORT)
        } catch (e: Exception) {
            Log.w(TAG, "discovery failed", e)
            answer.offer(NO_PORT)
        } finally {
            runCatching { nsdManager.stopServiceDiscovery(listener) }
        }
    }

    val port = withContext(Dispatchers.IO) { answer.poll(timeoutMs, TimeUnit.MILLISECONDS) }
    return port?.takeIf { it != NO_PORT }
}

/**
 * Every phone on the LAN with wireless debugging on advertises the same service type, so an advert
 * counts only once its port is confirmed open here. One that fails stays in rotation, because this
 * phone's own can be seen a moment before it resolves.
 */
internal fun <T> firstPortOnThisDevice(
    advertised: BlockingQueue<T>,
    timeoutMs: Long,
    retryDelayMs: Long = RETRY_DELAY_MS,
    resolve: (T) -> Int?,
    isOnThisDevice: (Int) -> Boolean,
): Int? {
    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
    while (true) {
        val candidate = advertised.poll(deadline - System.nanoTime(), TimeUnit.NANOSECONDS) ?: return null
        val port = resolve(candidate)
        if (port != null && isOnThisDevice(port)) return port
        if (System.nanoTime() >= deadline) return null
        if (advertised.isEmpty()) Thread.sleep(retryDelayMs)
        advertised.add(candidate)
    }
}

private fun discoveryListener(advertised: BlockingQueue<NsdServiceInfo>, onStartFailed: () -> Unit) =
    object : NsdManager.DiscoveryListener {
        override fun onServiceFound(service: NsdServiceInfo) {
            if (service.serviceType.trimEnd('.').endsWith(SERVICE_TYPE)) advertised.add(service)
        }

        override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
            Log.w(TAG, "discovery start failed: $errorCode")
            onStartFailed()
        }

        override fun onDiscoveryStarted(serviceType: String) {}
        override fun onServiceLost(service: NsdServiceInfo) {}
        override fun onDiscoveryStopped(serviceType: String) {}
        override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
    }

private fun NsdManager.resolvePort(context: Context, service: NsdServiceInfo): Int? {
    val answer = ArrayBlockingQueue<Int>(1)
    @Suppress("DEPRECATION")
    resolveService(
        service,
        object : NsdManager.ResolveListener {
            override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "resolve failed for ${serviceInfo.serviceName}: $errorCode")
                Metrics.record(context, MetricEvent.ENABLE_RESOLVE_FAILED)
                answer.offer(NO_PORT)
            }

            override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                answer.offer(serviceInfo.port)
            }
        },
    )
    return answer.poll(RESOLVE_TIMEOUT_MS, TimeUnit.MILLISECONDS)?.takeIf { it != NO_PORT }
}

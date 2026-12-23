package com.ezhou.adbconnect.net

import android.util.Log
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.json.JSONObject

private const val TAG = "LanHttpServer"
private const val MAX_CONNECTIONS = 16
private const val MAX_HEAD_BYTES = 16 * 1024
private const val READ_TIMEOUT_MS = 10_000
private const val REBIND_DELAY_MS = 30_000L
private const val STOP_TIMEOUT_MS = 1_000L

internal class HttpRequest(
    val method: String,
    val path: String,
    val query: Map<String, String>,
    val contentLength: Long?,
    val body: InputStream,
)

internal class HttpResponse(val status: Int, val json: JSONObject)

internal fun errorResponse(status: Int, message: String) =
    HttpResponse(status, JSONObject().put("ok", false).put("error", message))

/**
 * A minimal HTTP/1.1 listener: one accept thread, one short-lived thread per connection, one JSON
 * response, then close.
 *
 * It is the only thing on the phone that still answers when adb does not, so it has to outlive
 * anything a peer or the network stack does to it. An uncaught throw on any Android thread kills the
 * whole process, so nothing a connection does may escape its thread, and a listening socket that
 * fails is bound again rather than given up on.
 */
internal class LanHttpServer(
    private val port: Int,
    private val rebindDelayMs: Long = REBIND_DELAY_MS,
    private val headTimeoutMs: Int = READ_TIMEOUT_MS,
    private val onListenFailed: () -> Unit = {},
    private val handle: (HttpRequest) -> HttpResponse,
) {
    @Volatile
    private var running = false

    @Volatile
    private var serverSocket: ServerSocket? = null

    private var acceptThread: Thread? = null

    private val connectionSlots = Semaphore(MAX_CONNECTIONS)

    fun start() {
        running = true
        acceptThread = thread(name = "adbconnect-accept") {
            try {
                listenUntilStopped()
            } catch (e: InterruptedException) {
                // stop() cutting the wait before a rebind short.
            }
        }
    }

    /** Waits for the accept thread, because closing a socket another thread is blocked on frees the
     * port only once that thread has let go, and a replacement may bind it straight away. */
    fun stop() {
        running = false
        runCatching { serverSocket?.close() }
        acceptThread?.interrupt()
        acceptThread?.join(STOP_TIMEOUT_MS)
    }

    private fun listenUntilStopped() {
        while (running) {
            try {
                listen()
            } catch (e: IOException) {
                if (!running) return
                Log.e(TAG, "listener on $port failed; binding again in ${rebindDelayMs}ms", e)
                onListenFailed()
                Thread.sleep(rebindDelayMs)
            }
        }
    }

    private fun listen() {
        ServerSocket().use { socket ->
            serverSocket = socket
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(port))
            while (running) serveOnOwnThread(socket.accept())
        }
    }

    private fun serveOnOwnThread(client: Socket) {
        if (!connectionSlots.tryAcquire()) {
            runCatching { client.close() }
            return
        }
        thread(name = "adbconnect-conn") {
            try {
                client.use { serve(it) }
            } catch (e: Exception) {
                Log.w(TAG, "connection failed", e)
            } finally {
                connectionSlots.release()
            }
        }
    }

    private fun serve(client: Socket) {
        client.soTimeout = headTimeoutMs
        val input = BufferedInputStream(client.getInputStream())
        val head = readRequestHead(input, headTimeoutMs) ?: return
        client.soTimeout = READ_TIMEOUT_MS
        val request = parseRequest(head, input)
        val response = if (request == null) {
            errorResponse(400, "bad request")
        } else {
            try {
                handle(request)
            } catch (e: Exception) {
                Log.w(TAG, "${request.method} ${request.path} failed", e)
                errorResponse(500, "internal error")
            }
        }
        writeResponse(client.getOutputStream(), response)
    }
}

/**
 * Reads up to the blank line one byte at a time: a buffered character reader would read ahead and
 * swallow the start of a POST body. Null means there is no request to answer: the peer hung up
 * (which is what a port probe looks like), sent too much, or took too long over it.
 */
internal fun readRequestHead(input: InputStream, timeoutMs: Int): List<String>? {
    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.toLong())
    val head = ByteArrayOutputStream()
    var crlfState = 0 // advances through \r \n \r \n; 4 = blank line reached
    while (crlfState != 4) {
        val c = input.read()
        if (c == -1 || head.size() == MAX_HEAD_BYTES || System.nanoTime() > deadline) return null
        head.write(c)
        crlfState = when (c) {
            '\r'.code -> if (crlfState == 2) 3 else 1
            '\n'.code -> if (crlfState == 1) 2 else if (crlfState == 3) 4 else 0
            else -> 0
        }
    }
    return head.toString("US-ASCII").split("\r\n").filter { it.isNotEmpty() }
}

internal fun parseRequest(head: List<String>, body: InputStream): HttpRequest? {
    val requestLine = head.firstOrNull()?.split(" ") ?: return null
    if (requestLine.size < 2) return null
    val (method, target) = requestLine
    return HttpRequest(
        method = method,
        path = target.substringBefore('?'),
        query = parseQuery(target.substringAfter('?', missingDelimiterValue = "")),
        contentLength = head.drop(1)
            .firstOrNull { it.startsWith("content-length:", ignoreCase = true) }
            ?.substringAfter(':')?.trim()?.toLongOrNull(),
        body = body,
    )
}

/** A pair that will not decode is dropped: URLDecoder throws on a malformed %-escape, and this runs
 * before the token has been checked. */
private fun parseQuery(query: String): Map<String, String> =
    query.split("&").mapNotNull { pair ->
        val separator = pair.indexOf('=')
        if (separator < 0) return@mapNotNull null
        runCatching {
            URLDecoder.decode(pair.substring(0, separator), "UTF-8") to
                URLDecoder.decode(pair.substring(separator + 1), "UTF-8")
        }.getOrNull()
    }.toMap()

private fun writeResponse(output: OutputStream, response: HttpResponse) {
    val reason = when (response.status) {
        200 -> "OK"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        404 -> "Not Found"
        413 -> "Content Too Large"
        503 -> "Service Unavailable"
        else -> "Internal Server Error"
    }
    val body = response.json.toString().toByteArray(Charsets.UTF_8)
    val head = "HTTP/1.1 ${response.status} $reason\r\n" +
        "Content-Type: application/json\r\n" +
        "Content-Length: ${body.size}\r\n" +
        "Connection: close\r\n\r\n"
    output.write(head.toByteArray(Charsets.US_ASCII))
    output.write(body)
    output.flush()
}

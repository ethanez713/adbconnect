package com.ezhou.adbconnect.net

import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LanHttpServerTest {
    private val listenPort = ServerSocket(0).use { it.localPort }
    private var server: LanHttpServer? = null

    @After
    fun stop() {
        server?.stop()
    }

    private fun start(
        headTimeoutMs: Int = 5_000,
        onListenFailed: () -> Unit = {},
        handle: (HttpRequest) -> HttpResponse = { HttpResponse(200, JSONObject().put("ok", true)) },
    ) {
        server = LanHttpServer(listenPort, rebindDelayMs = 50, headTimeoutMs, onListenFailed, handle).apply { start() }
    }

    private fun connect(): Socket {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (true) {
            try {
                return Socket().apply {
                    connect(InetSocketAddress(InetAddress.getLoopbackAddress(), listenPort), 1_000)
                    soTimeout = 5_000
                }
            } catch (e: IOException) {
                if (System.nanoTime() > deadline) throw e
                Thread.sleep(20)
            }
        }
    }

    private fun send(raw: String): String = connect().use {
        it.getOutputStream().write(raw.toByteArray(Charsets.US_ASCII))
        it.getInputStream().readBytes().toString(Charsets.UTF_8)
    }

    private fun get(target: String) = send("GET $target HTTP/1.1\r\nHost: phone\r\n\r\n")

    @Test
    fun answersWithStatusLineLengthAndJsonBody() {
        start()
        assertEquals(
            "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 11\r\n" +
                "Connection: close\r\n\r\n{\"ok\":true}",
            get("/status"),
        )
    }

    @Test
    fun postBodyReachesTheHandlerWhole() {
        start { request ->
            val body = ByteArray(request.contentLength!!.toInt())
            DataInputStream(request.body).readFully(body)
            HttpResponse(200, JSONObject().put("body", String(body)))
        }
        val response = send("POST /install HTTP/1.1\r\ncontent-length: 9\r\n\r\nPK\r\n\r\napk")
        assertEquals("PK\r\n\r\napk", JSONObject(response.substringAfter("\r\n\r\n")).getString("body"))
    }

    @Test
    fun aThrowingHandlerAnswers500AndTheListenerSurvives() {
        var calls = 0
        start { if (calls++ == 0) error("boom") else HttpResponse(200, JSONObject()) }
        assertTrue(get("/enable").startsWith("HTTP/1.1 500 "))
        assertTrue(get("/enable").startsWith("HTTP/1.1 200 "))
    }

    @Test
    fun malformedRequestsDoNotStopTheListener() {
        start()
        assertTrue(send("nonsense\r\n\r\n").startsWith("HTTP/1.1 400 "))
        assertTrue(get("/status?token=%zz").startsWith("HTTP/1.1 200 "))
        connect().close()
        assertTrue(get("/status").startsWith("HTTP/1.1 200 "))
    }

    @Test
    fun aPortThatIsBusyAtStartIsBoundOnceItFrees() {
        val failed = CountDownLatch(1)
        ServerSocket(listenPort).use {
            start(onListenFailed = { failed.countDown() })
            assertTrue(failed.await(5, TimeUnit.SECONDS))
        }
        assertTrue(get("/status").startsWith("HTTP/1.1 200 "))
    }

    @Test
    fun idleConnectionsAreCappedAndTheirSlotsComeBack() {
        start(headTimeoutMs = 700)
        val idle = List(16) { connect() }
        try {
            Thread.sleep(200)
            assertEquals("the connection past the cap is closed unanswered", -1, connect().use { it.getInputStream().read() })
            Thread.sleep(1_000)
            assertTrue(get("/status").startsWith("HTTP/1.1 200 "))
        } finally {
            idle.forEach { it.close() }
        }
    }

    @Test
    fun aReplacementCanBindAsSoonAsStopReturns() {
        repeat(200) {
            start()
            connect().close()
            server!!.stop()
            ServerSocket().use {
                it.reuseAddress = true
                it.bind(InetSocketAddress(listenPort))
            }
        }
    }

    @Test
    fun aHeadThatNeverEndsIsAbandoned() {
        val endless = object : InputStream() {
            override fun read(): Int = 'a'.code
        }
        assertNull(readRequestHead(endless, timeoutMs = 5_000))

        val dripping = object : InputStream() {
            override fun read(): Int = 'a'.code.also { Thread.sleep(20) }
        }
        assertNull(readRequestHead(dripping, timeoutMs = 100))
    }

    @Test
    fun parsesPathQueryAndLength() {
        val request = parseRequest(
            listOf("GET /enable?token=a%20b&flag&bad=%zz HTTP/1.1", "Content-Length: 12"),
            ByteArrayInputStream(ByteArray(0)),
        )!!
        assertEquals("/enable", request.path)
        assertEquals(mapOf("token" to "a b"), request.query)
        assertEquals(12L, request.contentLength)
    }
}

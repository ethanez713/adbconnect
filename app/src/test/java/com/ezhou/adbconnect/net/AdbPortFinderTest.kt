package com.ezhou.adbconnect.net

import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.LinkedBlockingQueue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdbPortFinderTest {
    private fun find(
        vararg adverts: String,
        timeoutMs: Long = 2_000,
        resolve: (String) -> Int?,
        isOnThisDevice: (Int) -> Boolean,
    ) = firstPortOnThisDevice(
        LinkedBlockingQueue(adverts.toList()), timeoutMs, retryDelayMs = 5, resolve, isOnThisDevice,
    )

    @Test
    fun anotherPhonesAdvertIsPassedOver() {
        val ports = mapOf("other phone" to 40_000, "this phone" to 41_000)
        assertEquals(41_000, find("other phone", "this phone", resolve = ports::get, isOnThisDevice = { it == 41_000 }))
    }

    @Test
    fun anAdvertThatFailsToResolveIsTriedAgain() {
        var attempts = 0
        assertEquals(
            41_000,
            find("this phone", resolve = { if (++attempts < 3) null else 41_000 }, isOnThisDevice = { true }),
        )
    }

    @Test
    fun onlyForeignAdvertsTimeOutToNull() {
        assertNull(find("other phone", timeoutMs = 50, resolve = { 40_000 }, isOnThisDevice = { false }))
        assertNull(find(timeoutMs = 50, resolve = { 40_000 }, isOnThisDevice = { true }))
    }

    @Test
    fun loopbackCheckTellsOpenFromClosed() {
        val port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use {
            assertTrue(isListeningOnThisDevice(it.localPort))
            it.localPort
        }
        assertFalse(isListeningOnThisDevice(port))
    }
}

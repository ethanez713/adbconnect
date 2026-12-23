package com.ezhou.adbconnect

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WirelessDebuggingTest {
    private val writes = mutableListOf<Boolean>()

    private fun enable(alreadyOn: Boolean, vararg ports: Int?): Int? = runBlocking {
        val answers = ports.iterator()
        turnOnAndFindPort(alreadyOn, write = { writes += it }, findPort = { answers.next() }, record = {})
    }

    @Test
    fun aListeningAdbdIsLeftRunning() {
        assertEquals(40_000, enable(alreadyOn = true, 40_000))
        assertTrue(writes.isEmpty())
    }

    @Test
    fun onWithoutAListenerIsSwitchedOffThenOn() {
        assertEquals(40_000, enable(alreadyOn = true, null, 40_000))
        assertEquals(listOf(false, true), writes)
    }

    @Test
    fun offIsSwitchedOnOnce() {
        assertNull(enable(alreadyOn = false, null))
        assertEquals(listOf(true), writes)
    }

    @Test
    fun statusJsonKeepsTheFieldsAdbwakeReads() {
        val found = DebuggingStatus(enabled = true, port = 40_000, permissionGranted = true).toJson()
        assertTrue(found.getBoolean("ok") && found.getBoolean("permissionGranted"))
        assertEquals(40_000, found.getInt("port"))

        val denied = DebuggingStatus(enabled = false, port = null, permissionGranted = false).toJson()
        assertTrue(denied.isNull("port") && denied.has("port") && denied.has("error"))
    }
}

package com.ezhou.adbconnect.service

import java.io.ByteArrayInputStream
import java.io.IOException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ControlEndpointsTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun workThatOverrunsItsBudgetIsAbandoned() {
        assertNull(answerWithin(50) { Thread.sleep(2_000) })
        assertEquals("done", answerWithin(2_000) { "done" })
    }

    @Test
    fun workThatFailsIsReportedAsAFailureNotAStall() {
        assertThrows(IllegalStateException::class.java) { answerWithin(2_000) { error("boom") } }
    }

    @Test
    fun aSecondEnableWaitsForTheFirstInsteadOfBlamingConsent() {
        val busyUntil = System.nanoTime() + 300_000_000
        assertTrue(awaitEnable(inFlight = { System.nanoTime() < busyUntil }, enabled = { true }, graceMs = 50))
    }

    @Test
    fun aSecondEnableGivesUpWhileTheFirstAwaitsConsent() {
        assertFalse(awaitEnable(inFlight = { true }, enabled = { false }, graceMs = 50))
    }

    @Test
    fun anUploadIsCopiedToItsDeclaredLength() {
        val dest = tempFolder.newFile()
        val sent = ByteArray(20_000) { it.toByte() }
        copyExactly(ByteArrayInputStream(sent + 1), dest, sent.size.toLong())
        assertArrayEquals(sent, dest.readBytes())
    }

    @Test
    fun aTruncatedUploadFails() {
        assertThrows(IOException::class.java) {
            copyExactly(ByteArrayInputStream(ByteArray(10)), tempFolder.newFile(), 11)
        }
    }
}

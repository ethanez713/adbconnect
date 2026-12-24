package com.ezhou.adbconnect.ui

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

private const val TOKEN = "0123456789abcdef"

class TokenRevealTest {

    private val reveal = TokenReveal()

    private val screen = object : LifecycleOwner {
        override val lifecycle = LifecycleRegistry.createUnsafe(this)
    }.apply {
        lifecycle.addObserver(reveal)
        lifecycle.currentState = Lifecycle.State.RESUMED
    }

    @Test
    fun startsHiddenAndTogglesOnTap() {
        assertFalse(reveal.revealed)
        reveal.toggle()
        assertTrue(reveal.revealed)
        reveal.toggle()
        assertFalse(reveal.revealed)
    }

    @Test
    fun leavingTheScreenHidesItAndComingBackKeepsItHidden() {
        reveal.toggle()
        screen.lifecycle.currentState = Lifecycle.State.STARTED
        assertFalse(reveal.revealed)
        screen.lifecycle.currentState = Lifecycle.State.RESUMED
        assertFalse(reveal.revealed)
    }

    @Test
    fun theMaskGivesAwayNeitherTheTokenNorItsLength() {
        assertEquals(TOKEN, tokenText(TOKEN, revealed = true))
        val masked = tokenText(TOKEN, revealed = false)
        assertTrue(masked.none { it in TOKEN })
        assertEquals(masked, tokenText(TOKEN + TOKEN, revealed = false))
    }
}

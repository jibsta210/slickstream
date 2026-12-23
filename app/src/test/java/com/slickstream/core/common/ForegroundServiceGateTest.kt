package com.slickstream.core.common

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ForegroundServiceGateTest {
    private val gate = ForegroundServiceGate()
    private var stops = 0

    @Test
    fun `a stop before the service is in the foreground is left to the service`() {
        gate.start {}
        gate.stop { stops++ }
        assertEquals(0, stops)
        assertTrue(gate.onStarted())
    }

    @Test
    fun `a stop after the service is up goes straight through`() {
        gate.start {}
        assertFalse(gate.onStarted())
        gate.stop { stops++ }
        assertEquals(1, stops)
    }

    @Test
    fun `a new start cancels a held stop`() {
        gate.start {}
        gate.stop { stops++ }
        gate.start {}
        assertFalse(gate.onStarted())
        assertFalse(gate.onStarted())
        assertEquals(0, stops)
    }

    @Test
    fun `only the last pending start carries out a held stop`() {
        gate.start {}
        gate.start {}
        gate.stop { stops++ }
        assertFalse(gate.onStarted())
        assertTrue(gate.onStarted())
    }

    @Test
    fun `a refused start leaves nothing pending`() {
        assertThrows(IllegalStateException::class.java) { gate.start { error("not allowed") } }
        gate.stop { stops++ }
        assertEquals(1, stops)
    }
}

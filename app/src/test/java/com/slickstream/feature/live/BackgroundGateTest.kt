package com.slickstream.feature.live

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackgroundGateTest {

    @Test fun repairsRunNormallyOnScreen() {
        val gate = BackgroundGate()
        assertFalse(gate.deferRestart())
        assertFalse(gate.consumeRestart())
    }

    @Test fun aRepairOffScreenWaitsForTheReturnAndRunsOnce() {
        val gate = BackgroundGate()
        assertTrue(gate.set(true))
        assertTrue(gate.deferRestart())
        assertTrue(gate.deferRestart())
        assertTrue(gate.set(false))
        assertTrue(gate.consumeRestart())
        assertFalse(gate.consumeRestart())
        assertFalse(gate.deferRestart())
    }

    @Test fun repeatedLifecycleSignalsAreIgnored() {
        val gate = BackgroundGate()
        assertFalse(gate.set(false))
        assertTrue(gate.set(true))
        assertFalse(gate.set(true))
        assertTrue(gate.inBackground)
    }

    @Test fun aSourceThatRecoversOffScreenDropsTheRestart() {
        val gate = BackgroundGate()
        gate.set(true)
        gate.deferRestart()
        gate.consumeRestart()
        gate.set(false)
        assertFalse(gate.consumeRestart())
    }
}

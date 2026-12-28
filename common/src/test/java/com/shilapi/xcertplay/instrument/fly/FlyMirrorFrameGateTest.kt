package com.shilapi.xcertplay.instrument.fly

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FlyMirrorFrameGateTest {
    @Test fun aFrameThatArrivesWhileADrawIsPostedIsDrawnNext() {
        val gate = FlyMirrorFrameGate()
        assertTrue(gate.onFrameArrived())
        assertFalse(gate.onFrameArrived())
        gate.beginDraw()
        gate.noteConsumedOne()
        assertTrue(gate.shouldDrawAgain())
        assertFalse(gate.shouldDrawAgain())
    }

    @Test fun clusterDrawsAreAtLeast66msApartUnlessTheCropIsPending() {
        val gate = FlyMirrorFrameGate()
        assertTrue(gate.shouldDrawCluster(nowMs = 1_000L, cropPending = false))
        gate.noteClusterDrawn(1_000L)
        assertFalse(gate.shouldDrawCluster(nowMs = 1_065L, cropPending = false))
        assertTrue(gate.shouldDrawCluster(nowMs = 1_066L, cropPending = false))
        assertTrue(gate.shouldDrawCluster(nowMs = 1_010L, cropPending = true))
    }

    @Test fun theThirdFaultAsksForRecoveryOnce() {
        val gate = FlyMirrorFrameGate()
        assertFalse(gate.noteFault())
        assertFalse(gate.noteFault())
        assertTrue(gate.noteFault())
        assertFalse(gate.noteFault())
        gate.noteSuccess()
        assertFalse(gate.noteFault())
        assertFalse(gate.noteFault())
        assertFalse("recovery is not requested again after it already fired", gate.noteFault())
    }

    @Test fun aFailedAttemptRetriesUntilRecoveryThenStops() {
        val gate = FlyMirrorFrameGate()
        assertTrue(gate.onFrameArrived())
        assertFalse(gate.onFrameArrived())
        gate.beginDraw()
        assertFalse(gate.noteFault())
        assertTrue("the unconsumed frame is tried again", gate.shouldDrawAgain())
        gate.beginDraw()
        assertFalse(gate.noteFault())
        assertTrue(gate.shouldDrawAgain())
        gate.beginDraw()
        assertTrue(gate.noteFault())
        assertFalse("recovery stops the tight retry", gate.shouldDrawAgain())
        assertTrue("a later arrival can still be drawn", gate.onFrameArrived())
    }

    @Test fun anAbortedAttemptDropsTheBacklog() {
        val gate = FlyMirrorFrameGate()
        assertTrue(gate.onFrameArrived())
        gate.beginDraw()
        gate.noteAborted()
        assertFalse(gate.shouldDrawAgain())
    }
}

package com.shilapi.xcertplay.instrument.fly

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClusterFlySessionTest {

    private val session = ClusterFlySession()

    private fun openConditions(
        navigationArmed: Boolean = true,
        deviceProvisioned: Boolean = true,
        reversing: Boolean = false,
        radar: Boolean = false,
        ecall: Boolean = false,
        millisSinceLastClusterCommand: Long = 1_000L,
    ) = FlyConditions(
        navigationArmed = navigationArmed,
        deviceProvisioned = deviceProvisioned,
        reversing = reversing,
        radar = radar,
        ecall = ecall,
        millisSinceLastClusterCommand = millisSinceLastClusterCommand,
    )

    private fun pushing(): ClusterFlySession {
        session.onLeft(1_000L, openConditions())
        session.onFlyScheduled(2_000L)
        session.onWaitTimeout(2_000L)
        session.onDisplayReady(2_050L)
        return session
    }

    @Test
    fun `no picture before the left step is due`() {
        val left = session.onLeft(1_000L, openConditions())
        assertEquals(FlyPhase.ARMING, left.phase)
        assertFalse(left.push)
        assertEquals(FlyPhase.ARMING, session.onWaitTimeout(1_050L).phase)
    }

    @Test
    fun `a wait with no display starts nothing`() {
        session.onLeft(1_000L, openConditions())
        session.onFlyScheduled(2_000L)
        val late = session.onWaitTimeout(2_000L)
        assertFalse(late.push)
        assertEquals(FlyPhase.WAITING_FOR_VIDEO, late.phase)
    }

    @Test
    fun `a second left already flying sends nothing`() {
        pushing()
        val again = session.onLeft(2_000L, openConditions(millisSinceLastClusterCommand = 1_000))
        assertTrue(again.steps.isEmpty())
        assertTrue(again.push)
    }

    @Test
    fun `radar during playback stops the picture without a close command`() {
        pushing()
        val safety = session.onSafety(openConditions(radar = true), 2_000L)
        assertFalse(safety.push)
        assertTrue(safety.steps.isEmpty())
        assertEquals(FlyBlock.RADAR, safety.warning)
    }

    @Test
    fun `right stops the picture before the close commands`() {
        pushing()
        val right = session.onRight(5_000L, openConditions(millisSinceLastClusterCommand = 5_000))
        assertFalse(right.push)
        assertEquals(FlyPhase.CLOSING, right.phase)
        assertEquals(FlyCommand.FLY_RIGHT, right.steps.first().command)
    }

    @Test
    fun `a display under radar is refused`() {
        session.onLeft(1_000L, openConditions())
        session.onFlyScheduled(2_000L)
        session.onWaitTimeout(2_000L)
        session.onSafety(openConditions(radar = true), 2_020L)

        val display = session.onDisplayReady(2_050L)

        assertFalse(display.push)
        assertEquals(FlyPhase.WAITING_FOR_VIDEO, display.phase)
        assertEquals(FlyBlock.RADAR, display.warning)
    }

    @Test
    fun `a right inside one second still closes at the boundary`() {
        pushing()

        val right = session.onRight(2_000L, openConditions(millisSinceLastClusterCommand = 200))

        assertFalse(right.push)
        assertEquals(FlyPhase.CLOSING, right.phase)
        assertEquals(2_800L, right.steps.first().sendAtMillis)
    }

    @Test
    fun `a too soon close under radar stays owed until it clears`() {
        pushing()

        val right = session.onRight(3_200L, openConditions(radar = true, millisSinceLastClusterCommand = 200))
        assertEquals(FlyPhase.CLOSING, right.phase)
        assertTrue(right.steps.isEmpty())
        assertFalse(right.push)

        val cleared = session.onSafety(openConditions(millisSinceLastClusterCommand = 5_000), 6_000L)

        assertEquals(FlyPhase.CLOSING, cleared.phase)
        assertEquals(FlyCommand.FLY_RIGHT, cleared.steps.first().command)
    }

    @Test
    fun `radar during playback closes once it clears`() {
        pushing()
        val radar = session.onSafety(openConditions(radar = true), 2_000L)
        assertFalse(radar.push)
        assertTrue(radar.steps.isEmpty())

        val cleared = session.onSafety(openConditions(millisSinceLastClusterCommand = 5_000), 6_000L)

        assertEquals(FlyPhase.CLOSING, cleared.phase)
        assertEquals(FlyCommand.FLY_RIGHT, cleared.steps.first().command)
        assertEquals(FlyCommand.NAV_OFF, cleared.steps.last().command)
    }

    @Test
    fun `abort from arming returns to idle with nav off retraction and no fly right`() {
        session.onLeft(1_000L, openConditions())
        assertEquals(FlyPhase.ARMING, session.currentPhase)

        val effect = session.onAbort(1_050L)
        assertEquals(FlyPhase.IDLE, effect.phase)
        assertEquals(FlyPhase.IDLE, session.currentPhase)
        assertFalse(effect.push)
        assertEquals(listOf(FlyCommand.NAV_OFF), effect.steps.map { it.command })
        assertTrue(effect.steps.all { it.retraction })
        assertFalse(effect.steps.any { it.command == FlyCommand.FLY_RIGHT })

        val next = session.onLeft(3_100L, openConditions())
        assertEquals(FlyPhase.ARMING, next.phase)
        assertEquals(FlyCommand.NAV_ON, next.steps.first().command)
    }

    @Test
    fun `abort from waiting returns to idle with nav off retraction and no fly right`() {
        session.onLeft(1_000L, openConditions())
        session.onFlyScheduled(2_000L)
        session.onWaitTimeout(2_000L)
        assertEquals(FlyPhase.WAITING_FOR_VIDEO, session.currentPhase)

        val effect = session.onAbort(2_400L)
        assertEquals(FlyPhase.IDLE, session.currentPhase)
        assertEquals(listOf(FlyCommand.NAV_OFF), effect.steps.map { it.command })
        assertFalse(effect.steps.any { it.command == FlyCommand.FLY_RIGHT })
    }

    @Test
    fun `abort during pushing does not drop the layer`() {
        pushing()
        val effect = session.onAbort(3_000L)
        assertEquals(FlyPhase.PUSHING, effect.phase)
        assertTrue(effect.steps.isEmpty())
        assertTrue(effect.push)
    }

    @Test
    fun `a display while waiting starts the picture`() {
        val session = ClusterFlySession()
        val now = 10_000L
        val opened = session.onLeft(now, openConditions())
        val due = opened.steps.first { it.command == FlyCommand.FLY_LEFT }.sendAtMillis
        session.onFlyScheduled(due)
        assertEquals(FlyPhase.ARMING, session.onWaitTimeout(due - 1).phase)
        assertEquals(FlyPhase.WAITING_FOR_VIDEO, session.onWaitTimeout(due).phase)
        val effect = session.onDisplayReady(due + 1)
        assertEquals(FlyPhase.PUSHING, effect.phase)
        assertTrue(effect.push)
    }

    @Test
    fun `a display while arming does nothing`() {
        val session = ClusterFlySession()
        val effect = session.onLeft(10_000L, openConditions()).let {
            session.onDisplayReady(10_000L)
        }
        assertEquals(FlyPhase.ARMING, effect.phase)
        assertFalse(effect.push)
    }

    @Test
    fun `a display while idle does nothing`() {
        val effect = ClusterFlySession().onDisplayReady(0L)
        assertEquals(FlyPhase.IDLE, effect.phase)
        assertFalse(effect.push)
    }
}

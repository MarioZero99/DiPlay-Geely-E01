package com.shilapi.xcertplay.instrument.fly

import org.junit.Assert.assertEquals
import org.junit.Test

class ClusterFlySequencerTest {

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

    @Test
    fun `open sets navigation flag then triggers 1885 left after short broadcast gap`() {
        val steps = ClusterFlySequencer.open(1_000L, openConditions())
        assertEquals(
            listOf(
                FlyStep(FlyCommand.NAV_ON, 1_000L),
                FlyStep(FlyCommand.FLY_LEFT, 2_000L),
            ),
            steps,
        )
        assertEquals(ClusterFlySequencer.NAV_TO_FLY_DELAY_MILLIS, steps[1].sendAtMillis - steps[0].sendAtMillis)
    }

    @Test
    fun `close sends 1885 right while navigation is still armed then clears navigation flag`() {
        val steps = ClusterFlySequencer.close(5_000L, openConditions(millisSinceLastClusterCommand = 5_000))
        assertEquals(
            listOf(
                FlyStep(FlyCommand.FLY_RIGHT, 5_000L),
                FlyStep(FlyCommand.NAV_OFF, 6_000L),
            ),
            steps,
        )
        assertEquals(ClusterFlySequencer.MCU_GAP_MILLIS, steps[1].sendAtMillis - steps[0].sendAtMillis)
    }

    @Test
    fun `nav state uses 10 and 12 to avoid triggering 1900`() {
        assertEquals(10, ClusterFlySequencer.STATE_NAV_ON)
        assertEquals(12, ClusterFlySequencer.STATE_NAV_OFF)
    }

    @Test
    fun `ecall produces no command`() {
        assertEquals(emptyList<FlyStep>(), ClusterFlySequencer.open(0L, openConditions(ecall = true)))
    }
}

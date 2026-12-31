package com.shilapi.xcertplay.vehicle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class XingruiVehicleTelemetryProbeTest {
    @Test
    fun probeLogsGracefulFailureWhenEcarxFrameworkIsAbsent() {
        val lines = mutableListOf<String>()
        XingruiVehicleTelemetryProbe.probeNow(RuntimeEnvironment.getApplication()) { lines += it }
        assertEquals(1, lines.size)
        assertTrue(lines[0].startsWith("vehicle.probe Vehicle.create failed: ClassNotFoundException"))
    }
}

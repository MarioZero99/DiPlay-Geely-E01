package com.shilapi.xcertplay.navigation

import com.shilapi.xcertplay.iap2.wire.Iap2Frame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class CarPlayRouteGuidanceStateTest {
    private fun tlv(id: Int, data: ByteArray): ByteArray {
        val len = 4 + data.size
        return byteArrayOf(
            (len ushr 8).toByte(),
            (len and 0xFF).toByte(),
            (id ushr 8).toByte(),
            (id and 0xFF).toByte(),
        ) + data
    }

    private fun frame(messageId: Int, vararg params: ByteArray): Iap2Frame {
        val out = ByteArrayOutputStream()
        params.forEach { out.write(it) }
        return Iap2Frame(messageId, out.toByteArray())
    }

    private fun u16(v: Int) = byteArrayOf((v ushr 8).toByte(), (v and 0xFF).toByte())

    private fun u32(v: Long) = byteArrayOf(
        ((v ushr 24) and 0xFF).toByte(),
        ((v ushr 16) and 0xFF).toByte(),
        ((v ushr 8) and 0xFF).toByte(),
        (v and 0xFF).toByte(),
    )

    private fun u64(v: Long) = u32(v ushr 32) + u32(v and 0xFFFFFFFFL)

    @Test
    fun parsesActiveRouteAndManeuver() {
        val state = CarPlayRouteGuidanceState()

        val route = state.accept(
            frame(
                CarPlayRouteGuidanceState.ROUTE_GUIDANCE_UPDATE,
                tlv(1, byteArrayOf(1)), // active
                tlv(3, "Current Rd".toByteArray(Charsets.UTF_8)),
                tlv(6, u64(180)), // 3 min remaining
                tlv(7, u32(2500)), // 2.5 km total
                tlv(10, u32(79)), // 79 m to next turn
                tlv(13, u16(7)), // maneuver index 7
            ),
        )
        assertNotNull(route)
        assertTrue(route!!.routeActive)
        assertEquals(79, route.distanceMeters)
        assertEquals(2500L, route.remainingMeters)
        assertEquals(180L, route.remainingSeconds)
        assertEquals("Current Rd", route.roadName)

        val updated = state.accept(
            frame(
                CarPlayRouteGuidanceState.ROUTE_GUIDANCE_MANEUVER_UPDATE,
                tlv(1, u16(7)),
                tlv(3, byteArrayOf(1)), // left turn
                tlv(4, "顺通路".toByteArray(Charsets.UTF_8)),
                tlv(8, byteArrayOf(0)), // right-hand traffic
            ),
        )
        assertNotNull(updated)
        assertEquals(1, updated!!.maneuverType)
        assertEquals(0, updated.drivingSide)
        assertEquals("顺通路", updated.roadName)
    }

    @Test
    fun clearsOnArrivedOrNoRoute() {
        val state = CarPlayRouteGuidanceState()
        state.accept(
            frame(
                CarPlayRouteGuidanceState.ROUTE_GUIDANCE_UPDATE,
                tlv(1, byteArrayOf(1)),
                tlv(10, u32(120)),
            ),
        )

        val cleared = state.accept(
            frame(
                CarPlayRouteGuidanceState.ROUTE_GUIDANCE_UPDATE,
                tlv(1, byteArrayOf(0)),
            ),
        )
        assertNotNull(cleared)
        assertFalse(cleared!!.routeActive)
        assertNull(
            state.accept(
                frame(
                    CarPlayRouteGuidanceState.ROUTE_GUIDANCE_UPDATE,
                    tlv(1, byteArrayOf(2)),
                ),
            ),
        )
    }

    @Test
    fun ignoresEmptyTransientManeuverList() {
        val state = CarPlayRouteGuidanceState()
        state.accept(
            frame(
                CarPlayRouteGuidanceState.ROUTE_GUIDANCE_UPDATE,
                tlv(1, byteArrayOf(1)),
                tlv(10, u32(300)),
                tlv(13, u16(2)),
            ),
        )

        val transient = state.accept(
            frame(
                CarPlayRouteGuidanceState.ROUTE_GUIDANCE_UPDATE,
                tlv(13, ByteArray(0)),
            ),
        )
        assertNull(transient)
        assertTrue(state.current.routeActive)
        assertEquals(300, state.current.distanceMeters)
    }

    @Test
    fun partialManeuverUpdatePreservesOmittedFields() {
        val state = CarPlayRouteGuidanceState()
        state.accept(
            frame(
                CarPlayRouteGuidanceState.ROUTE_GUIDANCE_UPDATE,
                tlv(1, byteArrayOf(1)),
                tlv(10, u32(100)),
                tlv(13, u16(5)),
            ),
        )
        state.accept(
            frame(
                CarPlayRouteGuidanceState.ROUTE_GUIDANCE_MANEUVER_UPDATE,
                tlv(1, u16(5)),
                tlv(3, byteArrayOf(2)), // right turn
                tlv(4, "Old Rd".toByteArray(Charsets.UTF_8)),
                tlv(8, byteArrayOf(1)), // left-hand traffic
            ),
        )

        val partial = state.accept(
            frame(
                CarPlayRouteGuidanceState.ROUTE_GUIDANCE_MANEUVER_UPDATE,
                tlv(1, u16(5)),
                tlv(4, "New Rd".toByteArray(Charsets.UTF_8)),
            ),
        )
        assertNotNull(partial)
        assertEquals(2, partial!!.maneuverType)
        assertEquals(1, partial.drivingSide)
        assertEquals("New Rd", partial.roadName)
    }
}

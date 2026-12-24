package com.shilapi.xcertplay.instrument.fly

import com.shilapi.xcertplay.navigation.CarPlayRouteGuidance
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class XingruiTbtEncoderTest {
    @Test
    fun encodesMetersAndKilometersAt1000mThreshold() {
        val meters = XingruiTbtEncoder.encode(
            CarPlayRouteGuidance(
                routeActive = true,
                maneuverType = 1, // left
                drivingSide = 0,
                distanceMeters = 79,
                remainingMeters = 1250L,
                remainingSeconds = 180L,
                roadName = "顺通路",
            ),
        )
        // Icon 2 = left
        assertArrayEquals(byteArrayOf(7, 2), meters.first { it[0].toInt() == 7 })
        // Total distance 1250m -> km unit (0), round(1250/100) = 13
        assertArrayEquals(byteArrayOf(8, 0), meters.first { it[0].toInt() == 8 })
        assertArrayEquals(byteArrayOf(9, 0, 13), meters.first { it[0].toInt() == 9 })
        // Next turn 79m -> meter unit (1), 79 * 10 = 790 (0x0316)
        assertArrayEquals(byteArrayOf(10, 1), meters.first { it[0].toInt() == 10 })
        assertArrayEquals(byteArrayOf(11, 0x03, 0x16), meters.first { it[0].toInt() == 11 })
        // ETA 180s -> 3 min
        assertArrayEquals(byteArrayOf(12, 0, 3), meters.first { it[0].toInt() == 12 })
        // Active finish flag
        assertArrayEquals(byteArrayOf(15, 0), meters.first { it[0].toInt() == 15 })
        // Road length 3 chars, 1 chunk of 6 UTF-16LE bytes, header 0x11
        assertArrayEquals(byteArrayOf(13, 3), meters.first { it[0].toInt() == 13 })
        val chunk = meters.first { it[0].toInt() == 14 }
        assertEquals(9, chunk.size)
        assertEquals(6, chunk[1].toInt() and 0xFF)
        assertEquals(0x11, chunk[2].toInt() and 0xFF)
    }

    @Test
    fun diffSkipsUnchangedRoadChunksAndIncludesFinishFlag() {
        val first = XingruiTbtEncoder.encode(
            CarPlayRouteGuidance(
                routeActive = true,
                maneuverType = 1,
                distanceMeters = 500,
                remainingMeters = 1000L,
                remainingSeconds = 120L,
                roadName = "顺通路",
            ),
        )
        val second = XingruiTbtEncoder.encode(
            CarPlayRouteGuidance(
                routeActive = true,
                maneuverType = 1,
                distanceMeters = 450,
                remainingMeters = 950L,
                remainingSeconds = 120L,
                roadName = "顺通路",
            ),
        )
        val delta = XingruiTbtEncoder.diff(first, second)
        val subs = delta.map { it[0].toInt() and 0xFF }.toSet()
        assertTrue(8 in subs && 9 in subs && 11 in subs && 15 in subs)
        assertTrue(10 !in subs && 13 !in subs && 14 !in subs && 7 !in subs && 12 !in subs)
        assertTrue(XingruiTbtEncoder.diff(second, second).isEmpty())
    }

    @Test
    fun chunksLongRoadNamesAndCapsAt40Chars() {
        val longName = "A".repeat(45)
        val frames = XingruiTbtEncoder.encode(
            CarPlayRouteGuidance(routeActive = true, distanceMeters = 100, roadName = longName),
        )
        assertArrayEquals(byteArrayOf(13, 40), frames.first { it[0].toInt() == 13 })
        val chunks = frames.filter { it[0].toInt() == 14 }
        assertEquals(4, chunks.size)
        assertEquals(0x41, chunks[0][2].toInt() and 0xFF)
        assertEquals(0x44, chunks[3][2].toInt() and 0xFF)
    }

    @Test
    fun inactiveGuidanceProducesClearFrames() {
        val frames = XingruiTbtEncoder.encode(CarPlayRouteGuidance(routeActive = false))
        assertArrayEquals(byteArrayOf(15, 1), frames.first { it[0].toInt() == 15 })
        assertArrayEquals(byteArrayOf(14, 2, 0x11, 0x20, 0x00), frames.first { it[0].toInt() == 14 })
    }

    @Test
    fun diffClearsRemovedRemainingDistanceAndEta() {
        val withValues = XingruiTbtEncoder.encode(
            CarPlayRouteGuidance(
                routeActive = true,
                maneuverType = 1,
                distanceMeters = 200,
                remainingMeters = 1500L,
                remainingSeconds = 180L,
                roadName = "顺通路",
            ),
        )
        val withoutOptionals = XingruiTbtEncoder.encode(
            CarPlayRouteGuidance(
                routeActive = true,
                maneuverType = 1,
                distanceMeters = 200,
                remainingMeters = null,
                remainingSeconds = null,
                roadName = "顺通路",
            ),
        )
        val delta = XingruiTbtEncoder.diff(withValues, withoutOptionals)
        assertArrayEquals(byteArrayOf(8, 0), delta.first { it[0].toInt() == 8 })
        assertArrayEquals(byteArrayOf(9, 0, 0), delta.first { it[0].toInt() == 9 })
        assertArrayEquals(byteArrayOf(12, 0, 0), delta.first { it[0].toInt() == 12 })
        assertArrayEquals(byteArrayOf(15, 0), delta.first { it[0].toInt() == 15 })
    }
}

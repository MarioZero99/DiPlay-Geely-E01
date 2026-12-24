package com.shilapi.xcertplay.navigation

import com.shilapi.xcertplay.iap2.wire.Iap2Frame
import java.nio.charset.Charset

/**
 * Current turn-by-turn navigation guidance derived from iAP2 RouteGuidanceUpdate (0x5201)
 * and RouteGuidanceManeuverUpdate (0x5202).
 */
data class CarPlayRouteGuidance(
    val routeActive: Boolean = false,
    val maneuverType: Int = 0,
    val drivingSide: Int = 0,
    val distanceMeters: Int = 0,
    val remainingMeters: Long? = null,
    val remainingSeconds: Long? = null,
    val roadName: String = "",
)

/**
 * Stateful parser for Apple CarPlay iAP2 RouteGuidance messages (`0x5201` and `0x5202`).
 *
 * Parameter IDs match iAP2 RouteGuidanceDisplayComponent and `06Link`'s `BydHudRouteState`:
 * - `0x5201` (`RouteGuidanceUpdate`):
 *   - `1` (u8): state (`0` = no route, `2` = arrived/cancelled -> clear; other non-zero -> active)
 *   - `3` (utf8): current road name
 *   - `5` (u64): arrival epoch seconds
 *   - `6` (u64): remaining time in seconds
 *   - `7` (u32): remaining distance in meters
 *   - `10` (u32): distance to next maneuver in meters
 *   - `13` (u16 list): active maneuver index (empty payload indicates no maneuvers)
 * - `0x5202` (`RouteGuidanceManeuverUpdate`):
 *   - `1` (u16): maneuver index
 *   - `3` (u8): Apple maneuver type
 *   - `4` (utf8): after-maneuver road name
 *   - `8` (u8): driving side (`1` = left-hand traffic, `0` = right-hand traffic)
 */
class CarPlayRouteGuidanceState {
    private data class Maneuver(
        val type: Int,
        val drivingSide: Int,
        val roadName: String,
    )

    private val maneuvers = mutableMapOf<Int, Maneuver>()
    private var routeActive: Boolean = false
    private var activeIndex: Int? = null
    private var distanceMeters: Int = 0
    private var remainingMeters: Long? = null
    private var remainingSeconds: Long? = null
    private var currentRoad: String = ""
    private var lastEmitted: CarPlayRouteGuidance = CarPlayRouteGuidance()

    var sessionActive: Boolean = true
        private set

    val current: CarPlayRouteGuidance
        get() = lastEmitted

    /** Starts a fresh CarPlay session and clears retained navigation state. */
    fun startSession() {
        sessionActive = true
        resetFields()
        lastEmitted = CarPlayRouteGuidance()
    }

    /**
     * Ends the CarPlay session. Returns an inactive [CarPlayRouteGuidance] when an active route
     * was previously emitted so callers can clear cluster guidance cleanly.
     */
    fun endSession(): CarPlayRouteGuidance? {
        sessionActive = false
        return clear()
    }

    /** Clears active navigation state. Returns the cleared snapshot if it changed, else null. */
    fun clear(): CarPlayRouteGuidance? {
        val wasActive = lastEmitted.routeActive
        resetFields()
        val next = CarPlayRouteGuidance()
        if (next == lastEmitted) return null
        lastEmitted = next
        return if (wasActive) next else null
    }

    /**
     * Parses a `0x5201` or `0x5202` frame and returns the updated [CarPlayRouteGuidance] if the
     * observable guidance changed, or `null` otherwise.
     */
    fun accept(frame: Iap2Frame): CarPlayRouteGuidance? {
        if (!sessionActive) return null
        return when (frame.messageId) {
            ROUTE_GUIDANCE_UPDATE -> parseRouteUpdate(frame.payload)
            ROUTE_GUIDANCE_MANEUVER_UPDATE -> parseManeuverUpdate(frame.payload)
            else -> null
        }
    }

    private fun parseRouteUpdate(payload: ByteArray): CarPlayRouteGuidance? {
        var state: Int? = null
        var firstManeuverIndex: Int? = null
        var sawManeuverList = false
        var nextDistance: Int? = null

        var offset = 0
        while (offset + 4 <= payload.size) {
            val length = u16(payload, offset)
            if (length < 4 || offset + length > payload.size) break
            val paramId = u16(payload, offset + 2)
            val dataOffset = offset + 4
            val dataLen = length - 4

            when (paramId) {
                PARAM_ROUTE_STATE -> if (dataLen >= 1) {
                    state = payload[dataOffset].toInt() and 0xFF
                }
                PARAM_CURRENT_ROAD -> {
                    currentRoad = utf8(payload, dataOffset, dataLen)
                }
                PARAM_REMAINING_SECONDS -> if (dataLen >= 8) {
                    val value = u64(payload, dataOffset)
                    remainingSeconds = value.takeIf { it >= 0L }
                }
                PARAM_REMAINING_METERS -> if (dataLen >= 4) {
                    remainingMeters = u32(payload, dataOffset)
                }
                PARAM_DISTANCE_TO_MANEUVER -> if (dataLen >= 4) {
                    nextDistance = u32(payload, dataOffset).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                }
                PARAM_MANEUVER_LIST -> {
                    sawManeuverList = true
                    if (dataLen >= 2 && firstManeuverIndex == null) {
                        firstManeuverIndex = u16(payload, dataOffset)
                    }
                }
            }
            offset += length
        }

        if (state == STATE_NO_ROUTE || state == STATE_ARRIVED) {
            return clear()
        }

        if (sawManeuverList && firstManeuverIndex == null) {
            // Transient empty maneuver list while recalculating; keep previous state.
            return null
        }

        if (state != null) {
            routeActive = true
        }
        if (firstManeuverIndex != null) {
            activeIndex = firstManeuverIndex
            routeActive = true
        }
        if (nextDistance != null) {
            distanceMeters = nextDistance.coerceAtLeast(0)
        }
        return emitIfChanged()
    }

    private fun parseManeuverUpdate(payload: ByteArray): CarPlayRouteGuidance? {
        var index: Int? = null
        var type: Int? = null
        var side: Int? = null
        var road: String? = null

        var offset = 0
        while (offset + 4 <= payload.size) {
            val length = u16(payload, offset)
            if (length < 4 || offset + length > payload.size) break
            val paramId = u16(payload, offset + 2)
            val dataOffset = offset + 4
            val dataLen = length - 4

            when (paramId) {
                PARAM_MANEUVER_INDEX -> if (dataLen >= 2) {
                    index = u16(payload, dataOffset)
                }
                PARAM_MANEUVER_TYPE -> if (dataLen >= 1) {
                    type = payload[dataOffset].toInt() and 0xFF
                }
                PARAM_MANEUVER_ROAD -> {
                    road = utf8(payload, dataOffset, dataLen)
                }
                PARAM_DRIVING_SIDE -> if (dataLen >= 1) {
                    side = payload[dataOffset].toInt() and 0xFF
                }
            }
            offset += length
        }

        if (index != null) {
            val existing = maneuvers[index]
            val mergedType = type ?: existing?.type
            if (mergedType != null) {
                maneuvers[index] = Maneuver(
                    type = mergedType,
                    drivingSide = side ?: existing?.drivingSide ?: 0,
                    roadName = road ?: existing?.roadName ?: "",
                )
            }
            if (maneuvers.size > MAX_CACHED_MANEUVERS) {
                val keep = activeIndex
                maneuvers.keys.filter { it != keep && it != index }.take(maneuvers.size - MAX_CACHED_MANEUVERS).forEach {
                    maneuvers.remove(it)
                }
            }
        }
        return emitIfChanged()
    }

    private fun emitIfChanged(): CarPlayRouteGuidance? {
        if (!routeActive) return null
        val maneuver = activeIndex?.let { maneuvers[it] }
        val road = maneuver?.roadName?.takeIf { it.isNotBlank() } ?: currentRoad
        val next = CarPlayRouteGuidance(
            routeActive = true,
            maneuverType = maneuver?.type ?: 0,
            drivingSide = maneuver?.drivingSide ?: 0,
            distanceMeters = distanceMeters,
            remainingMeters = remainingMeters,
            remainingSeconds = remainingSeconds,
            roadName = road.trim(),
        )
        if (next == lastEmitted) return null
        lastEmitted = next
        return next
    }

    private fun resetFields() {
        maneuvers.clear()
        routeActive = false
        activeIndex = null
        distanceMeters = 0
        remainingMeters = null
        remainingSeconds = null
        currentRoad = ""
    }

    private fun u16(buf: ByteArray, offset: Int): Int =
        ((buf[offset].toInt() and 0xFF) shl 8) or (buf[offset + 1].toInt() and 0xFF)

    private fun u32(buf: ByteArray, offset: Int): Long =
        ((buf[offset].toLong() and 0xFFL) shl 24) or
            ((buf[offset + 1].toLong() and 0xFFL) shl 16) or
            ((buf[offset + 2].toLong() and 0xFFL) shl 8) or
            (buf[offset + 3].toLong() and 0xFFL)

    private fun u64(buf: ByteArray, offset: Int): Long =
        (u32(buf, offset) shl 32) or u32(buf, offset + 4)

    private fun utf8(buf: ByteArray, offset: Int, length: Int): String {
        if (length <= 0) return ""
        var end = offset + length
        while (end > offset && buf[end - 1].toInt() == 0) end--
        return String(buf, offset, end - offset, UTF_8)
    }

    companion object {
        const val ROUTE_GUIDANCE_UPDATE = 0x5201
        const val ROUTE_GUIDANCE_MANEUVER_UPDATE = 0x5202

        private const val STATE_NO_ROUTE = 0
        private const val STATE_ARRIVED = 2

        private const val PARAM_ROUTE_STATE = 1
        private const val PARAM_CURRENT_ROAD = 3
        private const val PARAM_REMAINING_SECONDS = 6
        private const val PARAM_REMAINING_METERS = 7
        private const val PARAM_DISTANCE_TO_MANEUVER = 10
        private const val PARAM_MANEUVER_LIST = 13

        private const val PARAM_MANEUVER_INDEX = 1
        private const val PARAM_MANEUVER_TYPE = 3
        private const val PARAM_MANEUVER_ROAD = 4
        private const val PARAM_DRIVING_SIDE = 8

        private const val MAX_CACHED_MANEUVERS = 32
        private val UTF_8: Charset = Charsets.UTF_8

        fun isRouteGuidanceMessage(messageId: Int): Boolean =
            messageId == ROUTE_GUIDANCE_UPDATE || messageId == ROUTE_GUIDANCE_MANEUVER_UPDATE
    }
}

package com.shilapi.xcertplay.instrument.fly

import com.shilapi.xcertplay.navigation.CarPlayRouteGuidance
import kotlin.math.roundToLong

/**
 * Encodes CarPlay route guidance into Xingrui (`FS11`/`E01`) `IPKServer` opcode `1899` payloads.
 *
 * Sub-command layout verified against Xingrui `IPKServer`'s `d.java` and `06Link`'s `E01TbtPackets`:
 * - `7`: maneuver arrow icon id (`0` = none, `1` = vehicle/default marker, `2+` = turn arrows)
 * - `8` + `9`: remaining total distance (unit `1`=m / `0`=km, big-endian uint16 `m*10` or `round(m/100)`)
 * - `10` + `11`: distance to next maneuver (same encoding)
 * - `12`: remaining time in minutes (big-endian uint16)
 * - `13`: road name UTF-16 char count (max 40 chars)
 * - `14`: UTF-16LE road name chunks (`[14, byteLen, (chunks<<4)|(index+1), ...le bytes...]`)
 * - `15`: finish/active status (`0` active, `1` finished/clear)
 */
object XingruiTbtEncoder {
    private const val MAX_ROAD_CHARS = 40
    private const val CHUNK_CHARS = 10

    private const val SUB_ICON = 7
    private const val SUB_TOTAL_UNIT = 8
    private const val SUB_NEXT_UNIT = 10
    private const val SUB_ETA_MINUTES = 12
    private const val SUB_ROAD_LEN = 13
    private const val SUB_ROAD_CHUNK = 14
    private const val SUB_FINISH = 15

    fun encode(guidance: CarPlayRouteGuidance): List<ByteArray> {
        if (!guidance.routeActive) return clearFrames()
        val out = ArrayList<ByteArray>(10)
        out.add(byteArrayOf(SUB_ICON.toByte(), icon(guidance.maneuverType, guidance.drivingSide).toByte()))
        addDistance(out, SUB_TOTAL_UNIT, guidance.remainingMeters)
        addDistance(out, SUB_NEXT_UNIT, guidance.distanceMeters.toLong())
        val seconds = guidance.remainingSeconds
        if (seconds != null && seconds >= 0L) {
            out.add(word(SUB_ETA_MINUTES, (seconds / 60.0).roundToLong()))
        }
        out.add(byteArrayOf(SUB_FINISH.toByte(), 0))
        addRoad(out, guidance.roadName.ifBlank { " " })
        return out
    }

    /** Clears the native top-center navigation overlay with finish flag `[15, 1]` and a space. */
    fun clearFrames(): List<ByteArray> = listOf(
        byteArrayOf(7, 0),
        byteArrayOf(8, 0),
        byteArrayOf(9, 0, 0),
        byteArrayOf(10, 1),
        byteArrayOf(11, 0, 0),
        byteArrayOf(12, 0, 0),
        byteArrayOf(15, 1),
        byteArrayOf(13, 1),
        byteArrayOf(14, 2, 0x11, 0x20, 0x00),
    )

    /**
     * Returns only the changed sub-commands compared to [previous], avoiding unnecessary UTF-16LE
     * road-name reassembly when only distance or ETA ticked. Also emits zeroed clear frames when
     * optional fields (total/next distance or ETA) disappear between updates, and always includes
     * `[15, 0]` when any guidance field changed.
     */
    fun diff(previous: List<ByteArray>?, next: List<ByteArray>): List<ByteArray> {
        if (previous == null) return next
        val textChanged = !sameGroup(previous, next, SUB_ROAD_LEN, SUB_ROAD_CHUNK)
        val removedClears = ArrayList<ByteArray>(5)
        if (hasSub(previous, SUB_TOTAL_UNIT) && !hasSub(next, SUB_TOTAL_UNIT)) {
            removedClears.add(byteArrayOf(SUB_TOTAL_UNIT.toByte(), 0))
            removedClears.add(byteArrayOf((SUB_TOTAL_UNIT + 1).toByte(), 0, 0))
        }
        if (hasSub(previous, SUB_NEXT_UNIT) && !hasSub(next, SUB_NEXT_UNIT)) {
            removedClears.add(byteArrayOf(SUB_NEXT_UNIT.toByte(), 1))
            removedClears.add(byteArrayOf((SUB_NEXT_UNIT + 1).toByte(), 0, 0))
        }
        if (hasSub(previous, SUB_ETA_MINUTES) && !hasSub(next, SUB_ETA_MINUTES)) {
            removedClears.add(byteArrayOf(SUB_ETA_MINUTES.toByte(), 0, 0))
        }
        var anyChanged = textChanged || removedClears.isNotEmpty()
        for (packet in next) {
            val sub = packet[0].toInt() and 0xFF
            if (sub < SUB_ROAD_LEN || sub > SUB_FINISH) {
                anyChanged = anyChanged || !sameGroup(previous, next, sub, sub)
            }
        }
        if (!anyChanged) return emptyList()
        val out = ArrayList<ByteArray>(next.size + removedClears.size)
        out.addAll(removedClears)
        for (packet in next) {
            val sub = packet[0].toInt() and 0xFF
            val include = when (sub) {
                SUB_FINISH -> true
                SUB_ROAD_LEN, SUB_ROAD_CHUNK -> textChanged
                else -> !sameGroup(previous, next, sub, sub)
            }
            if (include) out.add(packet)
        }
        return out
    }

    private fun hasSub(packets: List<ByteArray>, sub: Int): Boolean =
        packets.any { (it[0].toInt() and 0xFF) == sub }

    /** Maps Apple iAP2 maneuver type + driving side to Xingrui E01 `IPKServer` arrow icon ID. */
    fun icon(appleType: Int, drivingSide: Int): Int {
        val code = gaodeCode(appleType, drivingSide)
        if (code in 25..34) return code - 14 // ECarX 121..130 -> 11..20
        if (code in 35..44) return code - 10 // ECarX 131..140 -> 25..34
        return when (code) {
            1 -> 2  // Left
            2 -> 3  // Right
            3 -> 4  // Slight left
            4 -> 5  // Slight right
            7 -> 6  // Sharp left
            8 -> 7  // Sharp right
            9 -> 8  // U-turn left
            10 -> 39 // U-turn right
            11 -> 9 // Straight
            13 -> if (drivingSide == 1) 37 else 35 // Roundabout enter
            24 -> if (drivingSide == 1) 38 else 36 // Roundabout exit
            48 -> 23 // Destination
            else -> 0
        }
    }

    private fun gaodeCode(appleType: Int, drivingSide: Int): Int {
        val leftHand = drivingSide == 1
        if (appleType in 28..46) {
            val exitNumber = appleType - 27
            if (exitNumber > 10) return 13
            return if (leftHand) appleType + 7 else appleType - 3
        }
        return when (appleType) {
            1, 20 -> 1
            2, 21 -> 2
            3, 5, 8, 9, 11, 53 -> 11
            4, 18, 19, 26 -> if (leftHand) 10 else 9
            6 -> 13
            7 -> 24
            10, 12, 24, 25, 27 -> 48
            13, 22, 51, 54 -> 3
            14, 23, 52, 55 -> 4
            47 -> 7
            48 -> 8
            49 -> 3
            50 -> 4
            else -> 0
        }
    }

    private fun addDistance(out: MutableList<ByteArray>, unitSub: Int, meters: Long?) {
        if (meters == null || meters < 0L) return
        val inMeters = meters < 1000L
        out.add(byteArrayOf(unitSub.toByte(), if (inMeters) 1 else 0))
        val scaled = if (inMeters) meters * 10L else (meters / 100.0).roundToLong()
        out.add(word(unitSub + 1, scaled))
    }

    private fun addRoad(out: MutableList<ByteArray>, rawRoad: String) {
        var end = minOf(rawRoad.length, MAX_ROAD_CHARS)
        if (end < rawRoad.length && end > 0 && Character.isHighSurrogate(rawRoad[end - 1])) {
            end--
        }
        val road = rawRoad.substring(0, end)
        out.add(byteArrayOf(SUB_ROAD_LEN.toByte(), end.toByte()))
        val chunks = (end + CHUNK_CHARS - 1) / CHUNK_CHARS
        for (i in 0 until chunks) {
            val len = minOf(CHUNK_CHARS, end - i * CHUNK_CHARS)
            val packet = ByteArray(3 + len * 2)
            packet[0] = SUB_ROAD_CHUNK.toByte()
            packet[1] = (len * 2).toByte()
            packet[2] = ((chunks shl 4) or (i + 1)).toByte()
            for (j in 0 until len) {
                val ch = road[i * CHUNK_CHARS + j].code
                packet[3 + j * 2] = (ch and 0xFF).toByte()
                packet[4 + j * 2] = ((ch ushr 8) and 0xFF).toByte()
            }
            out.add(packet)
        }
    }

    private fun word(sub: Int, value: Long): ByteArray {
        val clamped = value.coerceIn(0L, 65535L).toInt()
        return byteArrayOf(sub.toByte(), (clamped ushr 8).toByte(), (clamped and 0xFF).toByte())
    }

    private fun sameGroup(a: List<ByteArray>, b: List<ByteArray>, first: Int, last: Int): Boolean {
        val ga = a.filter { (it[0].toInt() and 0xFF) in first..last }
        val gb = b.filter { (it[0].toInt() and 0xFF) in first..last }
        if (ga.size != gb.size) return false
        for (i in ga.indices) {
            if (!ga[i].contentEquals(gb[i])) return false
        }
        return true
    }
}

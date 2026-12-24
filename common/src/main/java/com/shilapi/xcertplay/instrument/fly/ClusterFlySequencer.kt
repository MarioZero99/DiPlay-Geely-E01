package com.shilapi.xcertplay.instrument.fly

/** What gets sent to the head unit's extraservice. The order it is sent in is part of the contract. */
enum class FlyCommand {
    NAV_ON,
    FLY_LEFT,
    FLY_RIGHT,
    NAV_OFF,
}

/**
 * One command and the moment it is due, counted on the caller's clock.
 *
 * A [retraction] withdraws what a failed attempt already sent (`NAV_OFF`). It does not restart the
 * one-second interval so the driver is not forced to wait longer before retrying.
 */
data class FlyStep(
    val command: FlyCommand,
    val sendAtMillis: Long,
    val retraction: Boolean = false,
)

/**
 * Turns a gesture into the Xingrui E01 MCU cluster command sequence:
 *
 * - Opening runs `NAV_ON` (opcode `1899 [15, 0]` / `[6, 1]` + `1900 [1, 1]` + `1899` bootstrap TBT
 *   frames + `AlbumShowBroadcast(isShow=false)`), then waits [NAV_TO_FLY_DELAY_MILLIS] before
 *   sending `FLY_LEFT` (`1885 [74, 1]`).
 * - Closing sends `FLY_RIGHT` (`1885 [74, 2]`) first, then `NAV_OFF` (`1899` reset + `[6, 0]` +
 *   `1900 [1, 0]` + `AlbumShowBroadcast(isShow=true)`) after [MCU_GAP_MILLIS].
 */
object ClusterFlySequencer {

    /** Two MCU 1885 writes must be at least this far apart. */
    const val MCU_GAP_MILLIS = 1_000L

    /** Gap after `NAV_ON` (1899/1900 + Album hide) so the cluster MCU enters active nav before `1885 [74, 1]`. */
    const val NAV_TO_FLY_DELAY_MILLIS = 1_000L

    fun open(nowMillis: Long, conditions: FlyConditions): List<FlyStep> =
        if (ClusterFlyGate.decide(conditions) != FlyBlock.NONE) {
            emptyList()
        } else {
            listOf(
                FlyStep(FlyCommand.NAV_ON, nowMillis),
                FlyStep(FlyCommand.FLY_LEFT, nowMillis + NAV_TO_FLY_DELAY_MILLIS),
            )
        }

    fun close(nowMillis: Long, conditions: FlyConditions): List<FlyStep> =
        if (ClusterFlyGate.decide(conditions) != FlyBlock.NONE) {
            emptyList()
        } else {
            listOf(
                FlyStep(FlyCommand.FLY_RIGHT, nowMillis),
                FlyStep(FlyCommand.NAV_OFF, nowMillis + MCU_GAP_MILLIS),
            )
        }

    // Factory package and broadcast names used for Display 1 album-layer control.

    /** IPKServer `AlbumService` Display 1 cover overlay (`type=2026`). */
    const val PACKAGE_IPKSERVER = "com.neusoft.shockwave.instrumentserver"
    const val ACTION_ALBUM_SHOW = "com.neusoft.shockwave.audio.AlbumShowBroadcast"
    const val EXTRA_ALBUM_IS_SHOW = "isShow"
}

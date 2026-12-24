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
 * Turns a gesture into the minimal OEM commands verified from `amap_cluster_20261126.log` and
 * decompiled `Extraservice`:
 *
 * - Opening sets Extra's `isNavigation` flag via `AutoNaviReceiver` (`EXTRA_STATE = 10`, which
 *   arms `ThreeFingerReceiver` without sending `1900`), then after a short broadcast-delivery gap
 *   asks `ThreeFingerReceiver` to write `1885 [74, 1]`.
 * - Closing asks `ThreeFingerReceiver` to write `1885 [74, 2]` first while `isNavigation` is still
 *   true, then clears `isNavigation` (`EXTRA_STATE = 12`) after [MCU_GAP_MILLIS].
 *
 * Neither `1900`, `1887`, nor synthetic `1899` TBT frames are sent — OEM Amap's full-screen HDMI
 * cluster switch only needs live Display 1 video + `1885 [74, 1]`.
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

    // The broadcasts themselves. Names are the factory's.

    const val PACKAGE_EXTRASERVICE = "com.neusoft.extraservice"

    /** Sets `isNavigation` in `Extraservice` on `KEY_TYPE=10019`. */
    const val RECEIVER_NAV_STATE = "com.neusoft.extraservice.receiver.AutoNaviReceiver"

    /** Sends opcode 1885 `[74, 1/2]` when `isNavigation` is true. */
    const val RECEIVER_THREE_FINGER = "com.neusoft.extraservice.receiver.ThreeFingerReceiver"

    const val ACTION_NAV_STATE = "AUTONAVI_STANDARD_BROADCAST_SEND"
    const val EXTRA_KEY_TYPE = "KEY_TYPE"
    const val KEY_TYPE_NAV_STATE = 10019
    const val EXTRA_STATE = "EXTRA_STATE"

    /** Sets `isNavigation=true` in `AutoNaviReceiver` without triggering `1900 [1, 1]`. */
    const val STATE_NAV_ON = 10

    /** Clears `isNavigation=false` in `AutoNaviReceiver` without triggering `1900 [1, 0]`. */
    const val STATE_NAV_OFF = 12

    const val ACTION_THREE_FINGER = "com.neusoft.alfus.three_finger"
    const val EXTRA_DIRECTION = "direction"
    const val DIRECTION_LEFT = "left"
    const val DIRECTION_RIGHT = "right"

    /** IPKServer `AlbumService` Display 1 cover overlay (`type=2026`). */
    const val PACKAGE_IPKSERVER = "com.neusoft.shockwave.instrumentserver"
    const val ACTION_ALBUM_SHOW = "com.neusoft.shockwave.audio.AlbumShowBroadcast"
    const val EXTRA_ALBUM_IS_SHOW = "isShow"
}

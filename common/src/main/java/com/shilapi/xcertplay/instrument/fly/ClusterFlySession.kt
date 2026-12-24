package com.shilapi.xcertplay.instrument.fly

/** The five states of the layer. Only [PUSHING] has the cluster switched to the HDMI layer. */
enum class FlyPhase { IDLE, ARMING, WAITING_FOR_VIDEO, PUSHING, CLOSING }

/** Everything one event produced: the new phase, whether a picture should be flowing, what to say. */
data class FlyEffect(
    val phase: FlyPhase,
    val push: Boolean,
    val warning: FlyBlock?,
    val steps: List<FlyStep>,
)

/**
 * The layer's state machine. It sends nothing, opens nothing and starts no thread; it only decides.
 *
 * Two rules the factory forces:
 *
 *  - Display 1 must be rendering frames before `1885 [74, 1]` asks the cluster to switch to HDMI;
 *  - once the layer is up it must come down even if the first attempt was too early or a radar
 *    warning interrupted it. A close that cannot go out now is owed and sent when it can, so the
 *    cluster is never left on a frozen/blank HDMI layer.
 */
class ClusterFlySession(
    /** Where the lines go. The controller passes `DiagLog`; tests pass a list. */
    private val log: (String) -> Unit = {},
) {

    private var phase = FlyPhase.IDLE
    private var loggedPhase = FlyPhase.IDLE

    /**
     * When `FLY_LEFT` (`1885 [74, 1]`) is actually due. Stays [NO_TIME] while waiting for Display 1
     * to produce its first frame so a slow first frame never advances prematurely to
     * [FlyPhase.WAITING_FOR_VIDEO] and causes a spurious `FLY_RIGHT`.
     */
    private var flyStepAt = NO_TIME

    /** When the last close command is due, after which the layer is back to idle. */
    private var closeNavOffAt = NO_TIME

    /** A close was refused by the car's state and still has to be sent when that state clears. */
    private var closeOwed = false

    /** The most recent complete picture of the car, for events that have no conditions of their own. */
    private var lastConditions: FlyConditions? = null

    /** What the layer is doing right now. Read-only: only the session's own events move it. */
    val currentPhase: FlyPhase
        get() = phase

    fun onLeft(nowMillis: Long, conditions: FlyConditions): FlyEffect {
        advance(nowMillis)
        lastConditions = conditions
        if (phase != FlyPhase.IDLE) return effect()

        val block = ClusterFlyGate.decide(conditions)
        if (block != FlyBlock.NONE) return effect(warning = block)

        val steps = ClusterFlySequencer.open(nowMillis, conditions)
        phase = FlyPhase.ARMING
        // Do not start the FLY_LEFT countdown yet; the controller calls onFlyScheduled() once
        // Display 1 delivers its first frame and NAV_ON/FLY_LEFT are actually scheduled.
        flyStepAt = NO_TIME
        return effect(steps = steps)
    }

    /** Records when the real `FLY_LEFT` (`1885 [74, 1]`) step is scheduled after Display 1 is live. */
    fun onFlyScheduled(flySendAtMillis: Long) {
        if (phase == FlyPhase.ARMING) {
            flyStepAt = flySendAtMillis
        }
    }

    fun onRight(nowMillis: Long, conditions: FlyConditions): FlyEffect {
        advance(nowMillis)
        lastConditions = conditions
        if (phase == FlyPhase.IDLE) return effect()
        return requestClose(nowMillis, conditions)
    }

    /**
     * Display 1 is delivering frames and `1885 [74, 1]` has been accepted: the layer is live.
     */
    fun onDisplayReady(nowMillis: Long): FlyEffect {
        advance(nowMillis)
        if (phase != FlyPhase.WAITING_FOR_VIDEO) return effect()
        val safety = lastConditions?.let { safetyBlock(it) }
        if (safety != null) return effect(warning = safety)
        phase = FlyPhase.PUSHING
        return effect()
    }

    /** Advances time-bounded transitions (`ARMING -> WAITING_FOR_VIDEO`, `CLOSING -> IDLE`). */
    fun onWaitTimeout(nowMillis: Long): FlyEffect {
        advance(nowMillis)
        return effect()
    }

    fun onSafety(conditions: FlyConditions, nowMillis: Long): FlyEffect {
        advance(nowMillis)
        lastConditions = conditions
        val safety = safetyBlock(conditions)

        if (phase == FlyPhase.PUSHING && safety != null) {
            closeOwed = true
            phase = FlyPhase.CLOSING
            closeNavOffAt = nowMillis
            return effect(warning = safety)
        }

        if (phase == FlyPhase.CLOSING && closeOwed && safety == null) {
            return when (val block = closeBlock(conditions)) {
                FlyBlock.NONE -> close(nowMillis, conditions)
                FlyBlock.TOO_SOON -> scheduleClose(nowMillis, conditions)
                else -> effect()
            }
        }
        return effect()
    }

    private fun safetyBlock(conditions: FlyConditions): FlyBlock? = when {
        conditions.reversing -> FlyBlock.REVERSING
        conditions.radar -> FlyBlock.RADAR
        conditions.ecall -> FlyBlock.ECALL
        else -> null
    }

    private fun closeBlock(conditions: FlyConditions): FlyBlock = when {
        conditions.millisSinceLastClusterCommand < ClusterFlyGate.MIN_COMMAND_INTERVAL_MILLIS ->
            FlyBlock.TOO_SOON
        conditions.reversing -> FlyBlock.REVERSING
        conditions.radar -> FlyBlock.RADAR
        conditions.ecall -> FlyBlock.ECALL
        else -> FlyBlock.NONE
    }

    fun onCarPlayEnded(nowMillis: Long, conditions: FlyConditions): FlyEffect {
        advance(nowMillis)
        lastConditions = conditions
        return when (phase) {
            FlyPhase.PUSHING, FlyPhase.WAITING_FOR_VIDEO -> requestClose(nowMillis, conditions)

            FlyPhase.ARMING -> {
                phase = FlyPhase.IDLE
                flyStepAt = NO_TIME
                effect(
                    steps = listOf(FlyStep(FlyCommand.NAV_OFF, nowMillis, retraction = true)),
                )
            }

            FlyPhase.CLOSING -> if (closeOwed) onSafety(conditions, nowMillis) else effect()

            FlyPhase.IDLE -> effect()
        }
    }

    /**
     * Display 1 never produced a frame, `NAV_ON` failed, or `1885 [74, 1]` was refused: return to
     * IDLE and clear `isNavigation` without sending `FLY_RIGHT`.
     */
    fun onAbort(nowMillis: Long): FlyEffect {
        if (phase != FlyPhase.ARMING && phase != FlyPhase.WAITING_FOR_VIDEO) {
            return effect()
        }
        phase = FlyPhase.IDLE
        flyStepAt = NO_TIME
        closeNavOffAt = NO_TIME
        closeOwed = false
        return effect(
            steps = listOf(FlyStep(FlyCommand.NAV_OFF, nowMillis, retraction = true)),
        )
    }

    private fun requestClose(nowMillis: Long, conditions: FlyConditions): FlyEffect =
        when (val block = closeBlock(conditions)) {
            FlyBlock.NONE -> close(nowMillis, conditions)
            FlyBlock.TOO_SOON -> scheduleClose(nowMillis, conditions)
            else -> {
                closeOwed = true
                phase = FlyPhase.CLOSING
                closeNavOffAt = nowMillis
                effect(warning = block)
            }
        }

    private fun scheduleClose(nowMillis: Long, conditions: FlyConditions): FlyEffect {
        val wait = (ClusterFlyGate.MIN_COMMAND_INTERVAL_MILLIS - conditions.millisSinceLastClusterCommand)
            .coerceAtLeast(0L)
        val at = nowMillis + wait
        val steps = ClusterFlySequencer.close(
            at,
            conditions.copy(
                millisSinceLastClusterCommand = ClusterFlyGate.MIN_COMMAND_INTERVAL_MILLIS,
            ),
        )
        phase = FlyPhase.CLOSING
        closeOwed = steps.isEmpty()
        closeNavOffAt = steps.lastOrNull()?.sendAtMillis ?: at
        return effect(steps = steps)
    }

    private fun close(nowMillis: Long, conditions: FlyConditions): FlyEffect {
        val steps = ClusterFlySequencer.close(nowMillis, conditions)
        phase = FlyPhase.CLOSING
        closeOwed = false
        closeNavOffAt = steps.lastOrNull()?.sendAtMillis ?: nowMillis
        return effect(steps = steps)
    }

    private fun advance(nowMillis: Long) {
        if (phase == FlyPhase.ARMING && nowMillis >= flyStepAt) {
            phase = FlyPhase.WAITING_FOR_VIDEO
        }
        if (phase == FlyPhase.CLOSING && !closeOwed && nowMillis >= closeNavOffAt) {
            phase = FlyPhase.IDLE
            closeNavOffAt = NO_TIME
        }
    }

    private fun effect(
        steps: List<FlyStep> = emptyList(),
        warning: FlyBlock? = null,
    ): FlyEffect {
        val effect = FlyEffect(
            phase = phase,
            push = phase == FlyPhase.PUSHING,
            warning = warning,
            steps = steps,
        )
        if (effect.phase != loggedPhase) {
            loggedPhase = effect.phase
            log(ClusterFlyLog.phase(effect.phase))
        }
        if (warning != null) log(ClusterFlyLog.blocked(warning))
        return effect
    }

    private companion object {
        const val NO_TIME = Long.MAX_VALUE
    }
}

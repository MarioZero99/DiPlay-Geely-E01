package com.shilapi.xcertplay.instrument.fly

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.shilapi.xcertplay.ui.ThreeFingerSwipeDetector.Decision

/** Where the factory commands really go. The Activity sends them; tests record them. */
fun interface FlyCommandSink {
    /** False means the command did not get out. */
    fun send(command: FlyCommand): Boolean
}

/**
 * Coordinates the three-finger gesture, the Display 1 `FlyClusterPresentation` mirror, and the
 * Xingrui E01 MCU cluster sequence (`1899` / `1900` / `AlbumShowBroadcast` / `1885 [74, 1/2]`).
 *
 * Flow:
 * 1. Does NOT arm the cluster on CarPlay start so the OEM music widget stays untouched.
 * 2. On three-finger left swipe, opens `FlyClusterPresentation` on Display 1 and waits for the
 *    first real video frame (`onMirrorReady`).
 * 3. Only after Display 1 renders a frame does it dispatch `NAV_ON` (off-thread, without holding
 *    [lock]) followed by `FLY_LEFT` (`1885 [74, 1]`) after [ClusterFlySequencer.NAV_TO_FLY_DELAY_MILLIS].
 *    If `NAV_ON` fails, `FLY_LEFT` is cancelled and the session aborts cleanly.
 * 4. On three-finger right swipe, radar/ECall, or CarPlay end, sends `FLY_RIGHT` (`1885 [74, 2]`),
 *    dismisses Display 1, and sends `NAV_OFF` (`1899` reset + `1900 [1, 0]` + album restore).
 */
class ClusterFlyController(
    private val commands: FlyCommandSink,
    private val showWarning: (String) -> Unit,
    /** Whether the head unit has finished the settings that make the layer usable. */
    private val provisioned: () -> Boolean = { true },
    private val log: (String) -> Unit = {},
    private val clock: () -> Long = { SystemClock.uptimeMillis() },
    private val postDelayed: (Long, () -> Unit) -> Unit = { delay, action ->
        Handler(Looper.getMainLooper()).postDelayed(action, delay)
    },
    /** Opens `FlyClusterPresentation` on Display 1 and starts the texture mirror. */
    private val onLayerOpened: () -> Unit = {},
    /** Posts to the main thread. The decoder runs on the fly thread, the presentation does not. */
    private val onMain: (() -> Unit) -> Unit = { action -> action() },
    /** Takes the Display 1 Presentation down and restores the centre decoder. */
    private val onGiveUp: () -> Unit = {},
    /**
     * Reports picture-chain timeouts (`surface` when Display 1 never yields a surface, `frame`
     * when the mirror never puts a buffer on it).
     */
    private val onPictureFailed: (String) -> Unit = {},
    /**
     * Serial background executor for all Binder IPC (`NAV_ON`, `NAV_OFF`, `FLY_LEFT`, `FLY_RIGHT`).
     * Defaults to inline execution for synchronous unit tests.
     */
    private val executeCommand: (() -> Unit) -> Unit = { action -> action() },
) {

    private val session = ClusterFlySession(log)

    /** The session's phase, for tests and for anything that only reads. */
    val phase: FlyPhase
        get() = session.currentPhase

    /** The one lock. Never held while running Binder IPC in [commands]. */
    private val lock = Any()

    /** Before any command has been sent. Not `0`: uptime can legitimately start there. */
    private var lastCommandAt = NO_TIME

    private var radar = false
    private var ecall = false

    /** CarPlay is the navigation picture the cluster's map page is being pointed at. */
    private var carPlayActive = true

    /** A step scheduled before a session ended belongs to the old session and is dropped. */
    private var generation = 0

    /** Whether Display 1 has already received at least one real video frame for this attempt. */
    private var mirrorReady = false

    /** Waiting for Display 1's first frame before sending `NAV_ON` + `FLY_LEFT`. */
    private var waitingMirrorForLeft = false

    /** Guards the surface (3s) and first-frame (5s) timeouts. */
    private var videoTimeoutGeneration = 0

    fun onGesture(decision: Decision) {
        synchronized(lock) {
            val now = clock()
            when (decision) {
                Decision.FLY_LEFT -> {
                    log(ClusterFlyLog.gesture(FlyDirection.LEFT))
                    if (session.currentPhase == FlyPhase.PUSHING) {
                        val block = ClusterFlyGate.decide(conditions(now))
                        if (block != FlyBlock.NONE) {
                            log(ClusterFlyLog.blocked(block))
                            ClusterFlyWarning.text(block)?.let(::warn)
                            return
                        }
                        // Allow re-sending 1885 [74, 1] if the cluster exited HDMI on its own.
                        dispatchStep(FlyStep(FlyCommand.FLY_LEFT, now), generation, retryInPushing = true)
                        return
                    }
                    val effect = session.onLeft(now, conditions(now))
                    effect.warning?.let { block -> ClusterFlyWarning.text(block)?.let(::warn) }
                    if (effect.steps.isEmpty()) return

                    generation++
                    mirrorReady = false
                    waitingMirrorForLeft = true
                    onLayerOpened()
                    scheduleSurfaceTimeout()
                }

                Decision.FLY_RIGHT -> {
                    log(ClusterFlyLog.gesture(FlyDirection.RIGHT))
                    waitingMirrorForLeft = false
                    mirrorReady = false
                    videoTimeoutGeneration++
                    if (session.currentPhase == FlyPhase.ARMING) {
                        // Display 1 was still starting up and 1885 never went out: cancel cleanly.
                        abortSession("cancelled before 1885")
                        return
                    }
                    val effect = session.onRight(now, conditions(now))
                    handle(effect)
                    if (effect.phase == FlyPhase.CLOSING) {
                        giveUpOnMain()
                    }
                }

                Decision.TRIGGER -> log(ClusterFlyLog.gestureDown())
                else -> Unit
            }
        }
    }

    /**
     * Display 1's surface arrived and the decoder handoff to the texture mirror is under way.
     * Replaces the 3s surface wait with a 5s first-frame wait (keyframe round-trip).
     */
    fun onMirrorStarted() {
        synchronized(lock) {
            val expected = ++videoTimeoutGeneration
            postDelayed(MIRROR_WAIT_TIMEOUT_MILLIS) {
                synchronized(lock) {
                    if (videoTimeoutGeneration != expected) return@synchronized
                    if (!waitingMirrorForLeft && session.currentPhase != FlyPhase.WAITING_FOR_VIDEO) {
                        return@synchronized
                    }
                    onPictureFailed("frame")
                    onMirrorFailedLocked()
                }
            }
        }
    }

    /**
     * The first real video frame reached Display 1 (HDMI is live).
     * Now — and only now — arm `isNavigation` (`NAV_ON`) and ask the cluster to switch (`1885`).
     * Never blocks the GL thread on Binder IPC.
     */
    fun onMirrorReady() {
        synchronized(lock) {
            videoTimeoutGeneration++
            mirrorReady = true
            if (waitingMirrorForLeft) {
                waitingMirrorForLeft = false
                if (session.currentPhase == FlyPhase.ARMING) {
                    val now = clock()
                    val flyAt = now + ClusterFlySequencer.NAV_TO_FLY_DELAY_MILLIS
                    session.onFlyScheduled(flyAt)
                    val steps = listOf(
                        FlyStep(FlyCommand.NAV_ON, now),
                        FlyStep(FlyCommand.FLY_LEFT, flyAt),
                    )
                    scheduleSteps(steps)
                }
                return
            }
            if (session.currentPhase == FlyPhase.PUSHING) return
            val effect = session.onDisplayReady(clock())
            if (effect.phase != FlyPhase.PUSHING) return
            handle(effect)
        }
    }

    /**
     * The mirror could not come up, or no Display 1 frame arrived in time.
     * - If `1885` has not been sent yet (`waitingMirrorForLeft`), just abort & dismiss Display 1.
     * - If `1885` already went out (`WAITING_FOR_VIDEO` / `PUSHING`), send `FLY_RIGHT` to cover
     *   the cluster layer and dismiss Display 1.
     */
    fun onMirrorFailed() {
        synchronized(lock) {
            onMirrorFailedLocked()
        }
    }

    private fun onMirrorFailedLocked() {
        videoTimeoutGeneration++
        mirrorReady = false
        if (waitingMirrorForLeft) {
            waitingMirrorForLeft = false
            abortSession("mirror failed")
            return
        }
        val current = session.currentPhase
        if (current != FlyPhase.WAITING_FOR_VIDEO && current != FlyPhase.PUSHING) return
        val now = clock()
        val effect = session.onRight(now, conditions(now))
        handle(effect)
        giveUpOnMain()
    }

    fun onRadar(active: Boolean) {
        synchronized(lock) {
            if (radar == active) return
            radar = active
            safetyChanged(if (active) FlyBlock.RADAR else null)
        }
    }

    fun onEcall(active: Boolean) {
        synchronized(lock) {
            if (ecall == active) return
            ecall = active
            safetyChanged(if (active) FlyBlock.ECALL else null)
        }
    }

    /** A CarPlay screen stream is active: cluster fly is allowed on three-finger left swipe. */
    fun onCarPlayStarted() {
        synchronized(lock) {
            carPlayActive = true
        }
    }

    /**
     * CarPlay ended: if the cluster layer was opened, cover it (`FLY_RIGHT`) and clear `NAV_OFF`.
     * If `IDLE`, nothing was sent to the cluster, so do nothing.
     */
    fun onCarPlayEnded() {
        synchronized(lock) {
            generation++
            waitingMirrorForLeft = false
            videoTimeoutGeneration++
            mirrorReady = false
            val now = clock()
            val effect = session.onCarPlayEnded(now, conditions(now))
            carPlayActive = false
            handle(effect)
        }
        giveUpOnMain()
    }

    /** The Activity is going away: no warning, no commands, no sockets. */
    fun close() {
        synchronized(lock) {
            generation++
            waitingMirrorForLeft = false
            videoTimeoutGeneration++
        }
    }

    /** The system took Display 1 away while pushing or arming. */
    fun onClusterDisplayLost() {
        endPicture("display gone")
    }

    private fun endPicture(reason: String) {
        onMain {
            synchronized(lock) {
                waitingMirrorForLeft = false
                videoTimeoutGeneration++
                mirrorReady = false
                if (session.currentPhase == FlyPhase.PUSHING) {
                    val now = clock()
                    val effect = session.onRight(now, conditions(now))
                    handle(effect)
                    giveUpOnMain()
                } else {
                    abortSession(reason)
                }
            }
        }
    }

    private fun conditions(now: Long): FlyConditions = FlyConditions(
        navigationArmed = carPlayActive,
        deviceProvisioned = provisioned(),
        reversing = false,
        radar = radar,
        ecall = ecall,
        millisSinceLastClusterCommand = when (lastCommandAt) {
            NO_TIME -> Long.MAX_VALUE
            else -> now - lastCommandAt
        },
    )

    private fun warn(text: String) {
        onMain { showWarning(text) }
    }

    private fun giveUpOnMain() {
        onMain { onGiveUp() }
    }

    private fun handle(effect: FlyEffect) {
        effect.warning?.let { block -> ClusterFlyWarning.text(block)?.let(::warn) }
        if (effect.steps.isNotEmpty()) {
            scheduleSteps(effect.steps)
        }
    }

    private fun scheduleSteps(steps: List<FlyStep>) {
        generation++
        val expected = generation
        for (step in steps) {
            val delay = (step.sendAtMillis - clock()).coerceAtLeast(0L)
            if (delay == 0L) {
                dispatchStep(step, expected, retryInPushing = false)
            } else {
                postDelayed(delay) {
                    synchronized(lock) {
                        if (generation == expected) {
                            dispatchStep(step, expected, retryInPushing = false)
                        }
                    }
                }
            }
        }
    }

    /**
     * Dispatches [step] to [executeCommand] so Binder IPC never blocks the GL thread or holds
     * [lock]. Updates state-machine transitions under [lock] once the send completes.
     */
    private fun dispatchStep(step: FlyStep, expectedGeneration: Int, retryInPushing: Boolean) {
        log(ClusterFlyLog.command(step.command))
        executeCommand {
            val ok = commands.send(step.command)
            val sentAt = clock()
            synchronized(lock) {
                if (ok && !step.retraction && (step.command == FlyCommand.FLY_LEFT || step.command == FlyCommand.FLY_RIGHT)) {
                    lastCommandAt = sentAt
                }
                if (generation != expectedGeneration) return@synchronized
                onStepResultLocked(step, ok, sentAt, retryInPushing)
            }
        }
    }

    private fun onStepResultLocked(step: FlyStep, ok: Boolean, now: Long, retryInPushing: Boolean) {
        when (step.command) {
            FlyCommand.NAV_ON -> {
                if (!ok) {
                    generation++
                    abortSession("nav_on failed")
                }
            }

            FlyCommand.FLY_LEFT -> {
                if (ok) {
                    emitChain(FlyChainLog.OK, null, FlyChainLog.TRUE)
                    handle(session.onWaitTimeout(now))
                    promoteToPushing()
                } else {
                    emitChain(FlyChainLog.FAIL, "1885", FlyChainLog.FALSE)
                    if (retryInPushing || session.currentPhase == FlyPhase.PUSHING) {
                        // A failed resend while PUSHING must leave PUSHING and clean up Display 1.
                        waitingMirrorForLeft = false
                        mirrorReady = false
                        videoTimeoutGeneration++
                        giveUpOnMain()
                        val effect = session.onRight(now, conditions(now))
                        warn(ClusterFlyWarning.pageUnchanged())
                        handle(effect)
                    } else {
                        abortSession("1885 left false")
                    }
                }
            }

            FlyCommand.FLY_RIGHT -> Unit

            FlyCommand.NAV_OFF -> {
                session.onWaitTimeout(now)
            }
        }
    }

    private fun promoteToPushing() {
        if (session.currentPhase != FlyPhase.WAITING_FOR_VIDEO) return
        if (mirrorReady) {
            val effect = session.onDisplayReady(clock())
            if (effect.phase == FlyPhase.PUSHING) {
                handle(effect)
            }
        }
    }

    private fun emitChain(result: String, at: String?, chain1885: String) {
        log(FlyChainLog.commands(result, at, FlyChainLog.SKIP, FlyChainLog.SKIP, chain1885))
    }

    private fun scheduleSurfaceTimeout() {
        val expected = ++videoTimeoutGeneration
        postDelayed(VIDEO_ASK_TIMEOUT_MILLIS) {
            synchronized(lock) {
                if (videoTimeoutGeneration != expected) return@synchronized
                if (!waitingMirrorForLeft) return@synchronized
                onPictureFailed("surface")
                waitingMirrorForLeft = false
                abortSession("cluster silent")
            }
        }
    }

    private fun abortSession(reason: String) {
        waitingMirrorForLeft = false
        mirrorReady = false
        videoTimeoutGeneration++
        giveUpOnMain()
        val effect = session.onAbort(clock())
        if (effect.steps.isEmpty()) return
        log(ClusterFlyLog.abort(reason))
        warn(ClusterFlyWarning.pageUnchanged())
        handle(effect)
    }

    private fun safetyChanged(block: FlyBlock?) {
        if (block != null) log(ClusterFlyLog.safetyOn(block)) else log(ClusterFlyLog.safetyOff())
        val now = clock()
        val effect = session.onSafety(conditions(now), now)
        handle(effect)
        if (effect.phase == FlyPhase.CLOSING) {
            giveUpOnMain()
        }
    }

    private companion object {
        const val NO_TIME = Long.MIN_VALUE

        /** How long Display 1 has to yield a Surface after `presentation.show()`. */
        const val VIDEO_ASK_TIMEOUT_MILLIS = 3_000L

        /** How long the mirror has to put one frame on Display 1 after its surface arrives. */
        const val MIRROR_WAIT_TIMEOUT_MILLIS = 5_000L
    }
}

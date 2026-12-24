package com.shilapi.xcertplay.instrument.fly

import com.shilapi.xcertplay.ui.ThreeFingerSwipeDetector.Decision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClusterFlyControllerTest {

    private class Harness(
        private val sendResult: (FlyCommand) -> Boolean = { true },
        private val confirmPage: (FlyCommand, (PageWitness) -> Unit) -> Unit = { cmd, cb ->
            cb(PageWitness(if (cmd == FlyCommand.FLY_LEFT) PageProof.OPENED else PageProof.CLOSED))
        },
        private val sendDirect1885: (Boolean) -> Boolean = { false },
    ) {
        var now = 10_000L
        val sent = mutableListOf<FlyCommand>()
        val direct1885 = mutableListOf<Boolean>()
        val warnings = mutableListOf<String>()
        val logs = mutableListOf<String>()
        val pictureFailed = mutableListOf<String>()
        var layerOpenedCount = 0
        var giveUpCount = 0

        private data class Scheduled(val runAt: Long, val action: () -> Unit)
        private val queue = mutableListOf<Scheduled>()

        val controller = ClusterFlyController(
            commands = { cmd ->
                sent += cmd
                sendResult(cmd)
            },
            showWarning = { warnings += it },
            log = { logs += it },
            clock = { now },
            postDelayed = { delay, action ->
                queue += Scheduled(now + delay, action)
            },
            onLayerOpened = { layerOpenedCount++ },
            onMain = { it() },
            onGiveUp = { giveUpCount++ },
            onPictureFailed = { pictureFailed += it },
            confirmPage = confirmPage,
            sendDirect1885 = { open ->
                direct1885 += open
                sendDirect1885(open)
            },
        )

        fun advanceBy(millis: Long) {
            val target = now + millis
            while (true) {
                val next = queue.filter { it.runAt <= target }.minByOrNull { it.runAt } ?: break
                queue.remove(next)
                now = next.runAt
                next.action()
            }
            now = target
        }
    }

    @Test
    fun `carPlayStarted sends zero commands so cluster music widget stays untouched`() {
        val h = Harness()
        h.controller.onCarPlayStarted()
        h.advanceBy(5_000L)

        assertTrue(h.sent.isEmpty())
        assertTrue(h.direct1885.isEmpty())
        assertEquals(0, h.layerOpenedCount)
        assertEquals(FlyPhase.IDLE, h.controller.phase)
    }

    @Test
    fun `left swipe opens Display 1 first and sends NAV_ON then FLY_LEFT only after first frame`() {
        val h = Harness()
        h.controller.onCarPlayStarted()

        h.controller.onGesture(Decision.FLY_LEFT)
        assertEquals(1, h.layerOpenedCount)
        assertTrue("No broadcasts before Display 1 has a frame", h.sent.isEmpty())
        assertEquals(FlyPhase.ARMING, h.controller.phase)

        h.controller.onMirrorStarted()
        h.advanceBy(200L)
        assertTrue(h.sent.isEmpty())

        // First real frame arrives on Display 1 -> NAV_ON goes out immediately, FLY_LEFT 100ms later.
        h.controller.onMirrorReady()
        assertEquals(listOf(FlyCommand.NAV_ON), h.sent)

        h.advanceBy(ClusterFlySequencer.NAV_TO_FLY_DELAY_MILLIS)
        assertEquals(listOf(FlyCommand.NAV_ON, FlyCommand.FLY_LEFT), h.sent)
        assertEquals(FlyPhase.PUSHING, h.controller.phase)
        assertEquals(0, h.giveUpCount)
    }

    @Test
    fun `right swipe closes 1885 then clears NAV_OFF after MCU gap and dismisses presentation`() {
        val h = Harness()
        h.controller.onCarPlayStarted()
        h.controller.onGesture(Decision.FLY_LEFT)
        h.controller.onMirrorReady()
        h.advanceBy(ClusterFlySequencer.NAV_TO_FLY_DELAY_MILLIS)
        assertEquals(FlyPhase.PUSHING, h.controller.phase)

        h.advanceBy(1_500L)
        h.controller.onGesture(Decision.FLY_RIGHT)

        assertEquals(1, h.giveUpCount)
        assertEquals(FlyPhase.CLOSING, h.controller.phase)
        assertEquals(listOf(FlyCommand.NAV_ON, FlyCommand.FLY_LEFT, FlyCommand.FLY_RIGHT), h.sent)

        h.advanceBy(ClusterFlySequencer.MCU_GAP_MILLIS)
        assertEquals(
            listOf(FlyCommand.NAV_ON, FlyCommand.FLY_LEFT, FlyCommand.FLY_RIGHT, FlyCommand.NAV_OFF),
            h.sent,
        )
        assertEquals(FlyPhase.IDLE, h.controller.phase)
    }

    @Test
    fun `second left swipe while pushing resends FLY_LEFT after MCU gap`() {
        val h = Harness()
        h.controller.onCarPlayStarted()
        h.controller.onGesture(Decision.FLY_LEFT)
        h.controller.onMirrorReady()
        h.advanceBy(ClusterFlySequencer.NAV_TO_FLY_DELAY_MILLIS)
        assertEquals(FlyPhase.PUSHING, h.controller.phase)

        // Inside 1s MCU gap: ignored.
        h.advanceBy(500L)
        h.controller.onGesture(Decision.FLY_LEFT)
        assertEquals(listOf(FlyCommand.NAV_ON, FlyCommand.FLY_LEFT), h.sent)

        // Past 1s MCU gap: re-sends FLY_LEFT directly.
        h.advanceBy(600L)
        h.controller.onGesture(Decision.FLY_LEFT)
        assertEquals(listOf(FlyCommand.NAV_ON, FlyCommand.FLY_LEFT, FlyCommand.FLY_LEFT), h.sent)
        assertEquals(FlyPhase.PUSHING, h.controller.phase)
    }

    @Test
    fun `failed direct 1885 left aborts and tears down presentation`() {
        val h = Harness(
            sendResult = { cmd -> cmd != FlyCommand.FLY_LEFT },
        )
        h.controller.onCarPlayStarted()
        h.controller.onGesture(Decision.FLY_LEFT)
        h.controller.onMirrorReady()
        h.advanceBy(ClusterFlySequencer.NAV_TO_FLY_DELAY_MILLIS)

        assertEquals(FlyPhase.IDLE, h.controller.phase)
        assertEquals(1, h.giveUpCount)
        assertEquals(listOf(FlyCommand.NAV_ON, FlyCommand.FLY_LEFT, FlyCommand.NAV_OFF), h.sent)
        assertFalse(h.warnings.isEmpty())
    }

    @Test
    fun `surface timeout before first frame aborts without ever sending 1885`() {
        val h = Harness()
        h.controller.onCarPlayStarted()
        h.controller.onGesture(Decision.FLY_LEFT)
        h.advanceBy(3_000L)

        assertEquals(listOf("surface"), h.pictureFailed)
        assertFalse(h.sent.contains(FlyCommand.FLY_LEFT))
        assertEquals(1, h.giveUpCount)
        assertEquals(FlyPhase.IDLE, h.controller.phase)
    }

    @Test
    fun `carPlayEnded while idle sends nothing`() {
        val h = Harness()
        h.controller.onCarPlayStarted()
        h.controller.onCarPlayEnded()

        assertTrue(h.sent.isEmpty())
        assertEquals(FlyPhase.IDLE, h.controller.phase)
    }

    @Test
    fun `carPlayEnded while pushing sends FLY_RIGHT and NAV_OFF`() {
        val h = Harness()
        h.controller.onCarPlayStarted()
        h.controller.onGesture(Decision.FLY_LEFT)
        h.controller.onMirrorReady()
        h.advanceBy(ClusterFlySequencer.NAV_TO_FLY_DELAY_MILLIS)
        h.advanceBy(1_500L)

        h.controller.onCarPlayEnded()
        h.advanceBy(ClusterFlySequencer.MCU_GAP_MILLIS)

        assertEquals(
            listOf(FlyCommand.NAV_ON, FlyCommand.FLY_LEFT, FlyCommand.FLY_RIGHT, FlyCommand.NAV_OFF),
            h.sent,
        )
        assertEquals(FlyPhase.IDLE, h.controller.phase)
    }
}

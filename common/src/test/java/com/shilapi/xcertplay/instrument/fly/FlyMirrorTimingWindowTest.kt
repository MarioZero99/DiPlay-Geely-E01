package com.shilapi.xcertplay.instrument.fly

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FlyMirrorTimingWindowTest {
    @Test fun skippedClusterFramesDoNotDiluteClusterAveragesAndReportsP95() {
        val window = FlyTextureMirror.Companion.MirrorTimingWindow()
        // First flush initializes the 5s window anchor.
        assertNull(window.flushIfDue(1_000L))

        // 20 total frames: only 10 draw the cluster (each 10ms drawK / 20ms swapK).
        // Total frame times: 19 frames at 10ms, 1 spike frame at 50ms.
        for (i in 0 until 20) {
            val isSpike = i == 19
            val clusterDrawn = i % 2 == 0
            window.record(
                texUs = 1_500L,
                centerDrawn = true,
                drawCUs = 2_000L,
                swapCUs = 5_000L,
                clusterDrawn = clusterDrawn,
                drawKUs = if (clusterDrawn) 10_000L else 0L,
                swapKUs = if (clusterDrawn) 20_000L else 0L,
                totalUs = if (isSpike) 50_000L else 10_000L,
            )
        }

        // Not due yet before 5000ms.
        assertNull(window.flushIfDue(5_999L))

        val line = window.flushIfDue(6_000L)
        assertNotNull(line)
        // n=20 total frames, k=10 cluster frames
        assertTrue("expected n=20 k=10 in: $line", line!!.contains("n=20 k=10 "))
        // total: avg=(19*10+50)/20=12.0ms, p95(idx=18)=10.0ms, max=50.0ms
        assertTrue("expected total=12.0/10.0/50.0ms in: $line", line.contains("total=12.0/10.0/50.0ms"))
        // drawK/swapK must reflect only the 10 drawn frames (10.0ms / 20.0ms), not diluted to 5.0/10.0ms
        assertTrue("expected drawK=10.0/10.0/10.0ms in: $line", line.contains("drawK=10.0/10.0/10.0ms"))
        assertTrue("expected swapK=20.0/20.0/20.0ms in: $line", line.contains("swapK=20.0/20.0/20.0ms"))

        // Window resets after flush: no frames -> null even after another 5s.
        assertNull(window.flushIfDue(12_000L))
    }

    @Test fun p95ReflectsUpperTailDistribution() {
        val window = FlyTextureMirror.Companion.MirrorTimingWindow()
        assertNull(window.flushIfDue(0L))
        // 100 samples: 1ms..100ms
        for (ms in 1..100) {
            window.record(
                texUs = ms * 1_000L,
                centerDrawn = true,
                drawCUs = 1_000L,
                swapCUs = 1_000L,
                clusterDrawn = false,
                drawKUs = 0L,
                swapKUs = 0L,
                totalUs = ms * 1_000L,
            )
        }
        val line = window.flushIfDue(5_000L)
        assertNotNull(line)
        // idx = (99 * 95) / 100 = 94 -> 95th element = 95.0ms
        assertTrue("expected tex p95=95.0 in: $line", line!!.contains("tex=50.5/95.0/100.0ms"))
        assertTrue("expected k=0 with 0.0/0.0/0.0ms cluster stats in: $line", line.contains("k=0 ") && line.contains("drawK=0.0/0.0/0.0ms"))
        assertEquals(null, window.flushIfDue(10_000L))
    }
}

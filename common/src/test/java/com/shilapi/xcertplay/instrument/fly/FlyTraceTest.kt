package com.shilapi.xcertplay.instrument.fly

import com.shilapi.xcertplay.DiagSink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

// API 29 only so Robolectric's cached android-all jar can run `android.util.Log`; this class
// exercises no platform behaviour that the product's API 22 would answer differently.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class FlyTraceTest {

    /** Runs [FlyTrace.capture] on a canned dump and returns the lines it wrote. */
    private fun captureLines(which: String, dump: Pair<Int?, String>): List<String> {
        val lines = mutableListOf<String>()
        DiagSink.reset()
        DiagSink.attach { lines.add(it) }
        FlyTrace.dumpOverrideForTest = { dump }
        try {
            FlyTrace.capture(which)
        } finally {
            FlyTrace.dumpOverrideForTest = null
            DiagSink.reset()
        }
        return lines
    }

    @Test fun captureWritesFiveKeyLinesAndTheRawMatches() {
        val body = """
            11-10 13:30:06.400  1000  1234 D Extra:  @neunavi@  导航状态
            11-10 13:30:06.405  1000  1234 D Extra:  @neunavi@  setMMI_NavigationMod_indicator:[1, 1, 0]
            11-10 13:30:06.410  1000  1234 D Extra:  @neunavi@  road name chatter
        """.trimIndent()

        val lines = captureLines("open", 0 to body)

        assertTrue(lines.any { it.endsWith("fly.extra open 11-10 13:30:06.400  1000  1234 D Extra:  @neunavi@  导航状态") })
        assertTrue(lines.contains("xcertplay-fly: fly.extra 导航状态 hit"))
        assertTrue(lines.contains("xcertplay-fly: fly.extra mmi hit"))
        assertTrue(lines.contains("xcertplay-fly: fly.extra navi-front miss"))
        assertTrue(lines.contains("xcertplay-fly: fly.extra navi-back miss"))
        assertTrue(lines.contains("xcertplay-fly: fly.extra threefinger miss"))
    }

    @Test fun anEmptyDumpStillWritesFiveMisses() {
        val lines = captureLines("left", 0 to "")

        assertEquals(
            listOf(
                "xcertplay-fly: fly.extra 导航状态 miss",
                "xcertplay-fly: fly.extra mmi miss",
                "xcertplay-fly: fly.extra navi-front miss",
                "xcertplay-fly: fly.extra navi-back miss",
                "xcertplay-fly: fly.extra threefinger miss",
            ),
            lines,
        )
    }

    @Test fun aNonZeroExitCodeComesBeforeTheFiveMisses() {
        val lines = captureLines("open", 1 to "")

        assertEquals("xcertplay-fly: fly.extra logcat rc=1 body=", lines.first())
        assertEquals(
            listOf(
                "xcertplay-fly: fly.extra 导航状态 miss",
                "xcertplay-fly: fly.extra mmi miss",
                "xcertplay-fly: fly.extra navi-front miss",
                "xcertplay-fly: fly.extra navi-back miss",
                "xcertplay-fly: fly.extra threefinger miss",
            ),
            lines.drop(1),
        )
    }
    @Test fun commandFitsTheRootBridgeLimit() {
        // Same wrapper as RootShellBridge.wrap. The vendor binder rejects anything over 220 bytes.
        val wrapped = "{ ${FlyTrace.COMMAND}; } 2>&1; rc=\$?; echo __RC:\$rc"
        assertTrue(
            "wrapped command is ${wrapped.toByteArray(Charsets.UTF_8).size} bytes",
            wrapped.toByteArray(Charsets.UTF_8).size <= 220,
        )
    }

    @Test fun selectKeepsTheGateAndDropsTheRest() {
        val body = """
            11-10 13:30:06.400  1000  1234 D Extra:  @neunavi@  导航状态
            11-10 13:30:06.405  1000  1234 D Extra:  @neunavi@  setMMI_NavigationMod_indicator:[1, 1, 0]
            11-10 13:30:06.410  1000  1234 D Extra:  @neunavi@  road name chatter
            11-10 13:30:06.690  1000  1234 D Extra:  @ThreeFingerReceiver@  ThreeFingerReceiver isNavigation = true
            11-10 13:30:06.691  1000  1234 D Extra:  @ThreeFingerReceiver@  Settings.Global.getIn 恢复出厂设置值 = 1,isRadar = false, isEcall = false, isReversing = false
            11-10 13:30:06.692  1000  1234 D Extra:  @ThreeFingerReceiver@  ThreeFingerReceiver left
            11-10 13:30:06.693  1000  1234 D Extra:  @ThreeFingerReceiver@  ThreeFingerReceiver setInfo = [74, 1, 0]
            11-10 13:30:06.710  1000  3000 D MCU_UART: flood
        """.trimIndent()
        assertEquals(
            listOf(
                "11-10 13:30:06.400  1000  1234 D Extra:  @neunavi@  导航状态",
                "11-10 13:30:06.405  1000  1234 D Extra:  @neunavi@  setMMI_NavigationMod_indicator:[1, 1, 0]",
                "11-10 13:30:06.690  1000  1234 D Extra:  @ThreeFingerReceiver@  ThreeFingerReceiver isNavigation = true",
                "11-10 13:30:06.691  1000  1234 D Extra:  @ThreeFingerReceiver@  Settings.Global.getIn 恢复出厂设置值 = 1,isRadar = false, isEcall = false, isReversing = false",
                "11-10 13:30:06.692  1000  1234 D Extra:  @ThreeFingerReceiver@  ThreeFingerReceiver left",
                "11-10 13:30:06.693  1000  1234 D Extra:  @ThreeFingerReceiver@  ThreeFingerReceiver setInfo = [74, 1, 0]",
            ),
            FlyTrace.select(body),
        )
    }

    @Test fun anOldSetInfoDoesNotCountAsThisSwipe() {
        val before = """
            D Extra: ThreeFingerReceiver isNavigation = true
            D Extra: ThreeFingerReceiver left
            D Extra: ThreeFingerReceiver setInfo = [74, 1, 0, 0]
        """.trimIndent()
        assertEquals(PageProof.MISSING, FlyTrace.witness(before, before).proof)
    }

    @Test fun aNewLeftAndSetInfoOpens() {
        val before = "D Extra: ThreeFingerReceiver setInfo = [74, 1, 0, 0]"
        val after = before + """

            D Extra: ThreeFingerReceiver isNavigation = true
            D Extra: ThreeFingerReceiver left
            D Extra: ThreeFingerReceiver setInfo = [74, 1, 0, 0, 0]
        """.trimIndent()
        assertEquals(PageProof.OPENED, FlyTrace.witness(before, after).proof)
    }

    @Test fun navigationFalseIsDenied() {
        val after = "D Extra: ThreeFingerReceiver isNavigation = false"
        assertEquals(PageProof.DENIED, FlyTrace.witness("", after).proof)
    }

    @Test fun navigationTrueWithoutLeftIsDropped() {
        val after = """
            D Extra: ThreeFingerReceiver isNavigation = true
            D Extra: Settings.Global.getIn 恢复出厂设置值 = 1,isRadar = false, isEcall = false, isReversing = true
        """.trimIndent()
        assertEquals(PageProof.DROPPED, FlyTrace.witness("", after).proof)
    }

    @Test fun aNewRightAndSetInfoCloses() {
        val after = """
            D Extra: ThreeFingerReceiver isNavigation = true
            D Extra: ThreeFingerReceiver right
            D Extra: ThreeFingerReceiver setInfo = [74, 2, 0, 0]
        """.trimIndent()
        assertEquals(PageProof.CLOSED, FlyTrace.witness("", after).proof)
    }

    @Test fun aNewSwipeStillOpensWhenOldOneScrolledOffTop() {
        val before = """
            11-25 10:19:02.100  2133  2133 D Extra: ThreeFingerReceiver isNavigation = true
            11-25 10:19:02.101  2133  2133 D Extra: ThreeFingerReceiver left
            11-25 10:19:02.102  2133  2133 D Extra: ThreeFingerReceiver setInfo = [74, 1, 0, 0]
            11-25 10:19:03.000  2133  2133 D Extra: other log line
        """.trimIndent()
        val after = """
            11-25 10:19:03.000  2133  2133 D Extra: other log line
            11-25 10:19:09.850  2133  2133 D Extra: ThreeFingerReceiver isNavigation = true
            11-25 10:19:09.851  2133  2133 D Extra: ThreeFingerReceiver left
            11-25 10:19:09.852  2133  2133 D Extra: ThreeFingerReceiver setInfo = [74, 1, 0, 0]
        """.trimIndent()
        assertEquals(PageProof.OPENED, FlyTrace.witness(before, after).proof)
    }

    @Test fun flushedRingBufferFallsBackToUnconfirmedOnDevice() {
        val before = "11-25 10:19:08.000  2133  2133 D Extra:  @neunavi@  导航状态"
        val flushedAfter = 0 to ""
        assertEquals(PageProof.UNCONFIRMED, FlyTrace.resolveDeviceWitness(before, flushedAfter).proof)
    }

    @Test fun intactRingBufferWithNoNewSwipeRemainsMissingOnDevice() {
        val intact = """
            11-25 10:19:02.100  2133  2133 D Extra: ThreeFingerReceiver isNavigation = true
            11-25 10:19:02.101  2133  2133 D Extra: ThreeFingerReceiver left
            11-25 10:19:02.102  2133  2133 D Extra: ThreeFingerReceiver setInfo = [74, 1, 0, 0]
        """.trimIndent()
        assertEquals(PageProof.MISSING, FlyTrace.resolveDeviceWitness(intact, 0 to intact).proof)
    }

    @Test fun protocolCommandFitsTheRootBridgeLimit() {
        val wrapped = "{ ${FlyTrace.PROTOCOL_COMMAND}; } 2>&1; rc=\$?; echo __RC:\$rc"
        assertTrue(
            "wrapped protocol command is ${wrapped.toByteArray(Charsets.UTF_8).size} bytes",
            wrapped.toByteArray(Charsets.UTF_8).size <= 220,
        )
        val wrappedHdmi = "{ ${FlyTrace.HDMI_COMMAND}; } 2>&1; rc=\$?; echo __RC:\$rc"
        assertTrue(
            "wrapped hdmi command is ${wrappedHdmi.toByteArray(Charsets.UTF_8).size} bytes",
            wrappedHdmi.toByteArray(Charsets.UTF_8).size <= 220,
        )
    }

    @Test fun parseProtocolDumpDecodesClusterOpcodesAndFiltersPollingNoise() {
        val body = """
            11-26 10:25:10.213  1323  1508 D MultiGestureMonitor: notifyFlingerRecognizedCompleted , direction is left
            11-26 10:25:10.215   161   161 E RPCUART : uart write=a5,5a,01,01,25,19,00,1a,06,16,00,00,00,00
            11-26 10:25:10.218   161   161 E RPCUART : uart write=a5,5a,01,02,25,19,00,5d,07,4a,01,00,00,00
            11-26 10:25:10.221   161   169 E RPCUART : uart read=a5,5a,01,02,25,1a,00,5d,07,06,00,00,00,00
            11-26 10:25:10.929   242   242 I SurfaceFlinger: [HDMI Screen (type:1)] fps:19.03
            11-26 10:25:11.079  2097  2113 D IPKServer:  @CAN_DataPackage@  sendArray:7 3
        """.trimIndent()

        val parsed = FlyTrace.parseProtocolDump("left-500", body)

        assertEquals("fly.can left-500 summary rawLines=6 uart=2 ipk=1 hdmi=2", parsed.first())
        assertTrue(parsed.any { it == "fly.can left-500 10:25:10.218 WRITE op=0x075d(1885) data=4a,01,00,00,00" })
        assertTrue(parsed.any { it == "fly.can left-500 10:25:10.221 READ op=0x075d(1885) data=06,00,00,00,00" })
        assertTrue(parsed.none { it.contains("0x061a") })
        assertTrue(parsed.any { it.startsWith("fly.ipk left-500 ") && it.contains("CAN_DataPackage") })
        assertTrue(parsed.any { it.startsWith("fly.hdmi left-500 ") && it.contains("HDMI Screen (type:1)") })
        assertTrue(parsed.any { it.startsWith("fly.hdmi left-500 ") && it.contains("MultiGestureMonitor") })
    }
}

package com.shilapi.xcertplay.system

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MtkHpsHoldPolicyTest {
    private val io = FakeHps()
    private val store = MemoryHpsLockStore()
    private val machine = MtkHpsMachine(io, store)

    @Test fun steadyPlaybackAsksForFourCoresAndNoFrequency() {
        hold()
        assertEquals(1, io.registers)
        assertEquals(1, io.enables)
        assertEquals(0, io.writes.size)
        assertEquals(4, io.lastRegisteredCores)
        assertEquals(0, io.lastRegisteredFreq)
        assertEquals("4", io.base)
    }

    @Test fun thermalTripsImmediatelyAndRecoversOnlyAtOrBelow68() {
        hold()
        io.temp = "75000"
        at(1_000)
        assertEquals(1, io.disables)
        assertEquals(0, io.unregisters)
        io.temp = "70000"
        at(1_200)
        at(1_700)
        assertEquals(1, io.enables)
        io.temp = "68000"
        at(1_800)
        at(2_200)
        assertEquals(2, io.enables)
    }

    @Test fun unreadAndOutOfRangeTemperaturesReleaseTheFloor() {
        assertNull(MtkHpsHoldPolicy.parseTempC(null))
        assertNull(MtkHpsHoldPolicy.parseTempC("nope"))
        assertNull(MtkHpsHoldPolicy.parseTempC("-1"))
        assertNull(MtkHpsHoldPolicy.parseTempC("121"))
        assertNull(MtkHpsHoldPolicy.parseTempC("200000"))
        assertEquals(0, MtkHpsHoldPolicy.parseTempC("0"))
        assertEquals(5, MtkHpsHoldPolicy.parseTempC("5"))
        assertEquals(120, MtkHpsHoldPolicy.parseTempC("120"))
        assertEquals(45, MtkHpsHoldPolicy.parseTempC("45000"))
        assertEquals(48, MtkHpsHoldPolicy.parseTempC("48\n"))
        hold()
        io.temp = "unread"
        at(1_000)
        assertEquals(1, io.disables)
        assertTrue(io.logs.any { it == "MtkHps restore ok path=perf" })
        io.temp = "70000"
        at(2_000)
        assertEquals(1, io.enables)
        io.temp = "68000"
        at(2_400)
        at(2_800)
        assertEquals(2, io.enables)
    }

    @Test fun briefFocusLossDoesNotReleaseOrRaiseAgain() {
        hold()
        machine.hasFocus = false
        at(1_000)
        machine.hasFocus = true
        at(1_200)
        at(2_000)
        assertEquals(0, io.disables)
        assertEquals(1, io.enables)
    }

    @Test fun focusLossPauseRadarAndSessionEndRelease() {
        hold()
        machine.hasFocus = false
        at(1_000)
        at(1_399)
        assertEquals(0, io.disables)
        at(1_400)
        assertEquals(1, io.disables)
        assertEquals(0, io.unregisters)
        machine.hasFocus = true
        at(1_400)
        at(1_800)
        assertEquals(2, io.enables)

        machine.resumed = false
        at(2_000)
        assertEquals(2, io.disables)
        assertEquals(0, io.unregisters)
        machine.sessionActive = false
        at(2_100)
        assertEquals(1, io.unregisters)
    }

    @Test fun tier1ReadbackMissReleasesTheHandleBeforeProc() {
        io.perfWritesBase = false
        holdThrough(400)
        at(550)
        assertEquals(1, io.disables)
        assertEquals(1, io.unregisters)
        assertEquals(listOf("4"), io.writes)
        assertTrue(io.logs.any { it.contains("userReg") })
    }

    @Test fun tier2DefersRadarAndSkipsAForeignValue() {
        forceProc()
        machine.radarActive = true
        at(1_000)
        at(2_499)
        assertFalse(io.writes.contains("1"))
        io.base = "3"
        at(2_500)
        assertFalse(io.writes.contains("1"))
        assertFalse(store.lock?.lockActive ?: true)
    }

    @Test fun tier2RefillsWhenTouchBoostDropsTheFloor() {
        forceProc()
        io.base = "1"
        at(1_000)
        assertEquals("4", io.base)
        io.base = "1"
        at(1_100)
        assertEquals("1", io.base)
        at(6_100)
        assertEquals("4", io.base)
    }

    @Test fun unreadTemperatureOnProcRestoresImmediately() {
        forceProc()
        io.temp = "nope"
        at(1_000)
        assertTrue(io.writes.contains("1"))
        assertTrue(io.logs.any { it.startsWith("MtkHps restore ok base=1") })
    }

    @Test fun thermalOnProcDoesNotWait() {
        forceProc()
        io.temp = "76000"
        at(1_000)
        assertTrue(io.writes.contains("1"))
        assertTrue(io.logs.any { it.startsWith("MtkHps restore ok base=1") })
    }

    @Test fun clusterShapesAndColdStartOnlyRewriteOurOwnValue() {
        assertEquals("4", MtkHpsHoldPolicy.raisedBase("1"))
        assertEquals("4 0", MtkHpsHoldPolicy.raisedBase("1 0"))
        assertNull(MtkHpsHoldPolicy.raisedBase("1 0 0"))

        io.base = "1 0"
        io.binding = null
        hold()
        assertEquals(listOf("4 0"), io.writes)

        val coldIo = FakeHps()
        val coldStore = MemoryHpsLockStore()
        coldStore.lock = MtkHpsLock(true, "4", "1", FreqLimits("0", "0"))
        coldIo.base = "4"
        val cold = MtkHpsMachine(coldIo, coldStore)
        cold.nowMs = 0
        cold.pump()
        assertEquals("1", coldIo.base)
        assertEquals(false, coldStore.lock?.lockActive)

        val foreignIo = FakeHps()
        val foreignStore = MemoryHpsLockStore()
        foreignStore.lock = MtkHpsLock(true, "4", "1", null)
        foreignIo.base = "2"
        val foreign = MtkHpsMachine(foreignIo, foreignStore)
        foreign.nowMs = 0
        foreign.pump()
        assertEquals("2", foreignIo.base)
        assertEquals(false, foreignStore.lock?.lockActive)
    }

    @Test fun bothPathsFailAndTheProcessStopsWriting() {
        io.binding = null
        io.failWrite = true
        hold()
        assertTrue(io.logs.any { it == "MtkHps path=off" })
        val writes = io.writes.size
        at(5_000)
        assertEquals(writes, io.writes.size)
    }

    @Test fun freqLimitChangeIsLoggedOnRestore() {
        forceProc()
        io.hevc = "1300000"
        machine.stopped = true
        at(1_000)
        assertTrue(io.logs.any { it == "freq_limit_changed" })
    }

    private fun hold() {
        machine.sessionActive = true
        machine.resumed = true
        machine.hasFocus = true
        at(0)
        at(400)
    }

    private fun holdThrough(ms: Long) {
        machine.sessionActive = true
        machine.resumed = true
        machine.hasFocus = true
        at(0)
        at(ms)
    }

    private fun forceProc() {
        io.perfWritesBase = false
        holdThrough(400)
        at(550)
        io.writes.clear()
    }

    private fun at(ms: Long) {
        machine.nowMs = ms
        machine.pump()
    }
}

private class FakeHps : MtkHpsIo {
    var base = "1"
    var temp = "45000"
    var hevc = "0"
    var maxUser = "0"
    var failWrite = false
    var perfWritesBase = true
    var binding: MtkHpsPerf? = thisPerf()
    val writes = mutableListOf<String>()
    val logs = mutableListOf<String>()
    var enables = 0
    var disables = 0
    var unregisters = 0
    var registers = 0
    var lastRegisteredCores = -1
    var lastRegisteredFreq = -1

    override fun readBase(): String = base
    override fun writeBase(value: String): Boolean {
        if (failWrite) return false
        writes += value
        base = value
        return true
    }
    override fun readTempRaw(): String = temp
    override fun readOnline(): String = "0-3"
    override fun readCurFreq(): String = "598000"
    override fun readFreqLimits(): FreqLimits = FreqLimits(hevc, maxUser)
    override fun perfBinding(): MtkHpsPerf? = binding
    override fun log(line: String) { logs += line }

    private fun thisPerf() = object : MtkHpsPerf {
        override val methods = "userReg,userEnable,userDisable,userUnreg"
        override fun register(cores: Int, freq: Int): Int {
            registers++
            lastRegisteredCores = cores
            lastRegisteredFreq = freq
            return 7
        }
        override fun enable(handle: Int): Boolean {
            enables++
            if (perfWritesBase) base = "4"
            return true
        }
        override fun disable(handle: Int) { disables++ }
        override fun unregister(handle: Int) { unregisters++ }
    }
}

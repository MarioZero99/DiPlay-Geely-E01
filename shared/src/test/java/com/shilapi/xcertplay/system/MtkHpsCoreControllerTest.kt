package com.shilapi.xcertplay.system

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class MtkHpsCoreControllerTest {
    @Test fun flagUpdateDoesNotWaitForPerfIo() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val io = ScriptedIo(entered, release)
        val file = File.createTempFile("hps-lock", ".txt")
        val controller = MtkHpsCoreController(file, io)
        try {
            controller.setSessionActive(true)
            controller.setResumed(true)
            controller.setFocus(true)
            controller.start()
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            val started = System.nanoTime()
            controller.setRadarActive(true)
            val elapsedMs = (System.nanoTime() - started) / 1_000_000
            assertTrue("setRadarActive blocked for ${elapsedMs}ms", elapsedMs < 200)
            release.countDown()
            assertTrue(io.disabled.await(1, TimeUnit.SECONDS))
        } finally {
            release.countDown()
            controller.close()
            file.delete()
        }
    }

    @Test fun closeReturnsWhilePerfIoIsBlocked() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val io = ScriptedIo(entered, release)
        val file = File.createTempFile("hps-lock", ".txt")
        val controller = MtkHpsCoreController(file, io)
        try {
            controller.setSessionActive(true)
            controller.setResumed(true)
            controller.setFocus(true)
            controller.start()
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            val started = System.nanoTime()
            controller.close()
            val elapsedMs = (System.nanoTime() - started) / 1_000_000
            assertTrue("close blocked for ${elapsedMs}ms", elapsedMs < 200)
            release.countDown()
            assertTrue(io.unregistered.await(2, TimeUnit.SECONDS))
        } finally {
            release.countDown()
            controller.close()
            file.delete()
        }
    }
}

private class ScriptedIo(
    private val entered: CountDownLatch,
    private val release: CountDownLatch,
) : MtkHpsIo {
    var base = "1"
    val disabled = CountDownLatch(1)
    val unregistered = CountDownLatch(1)
    private val perf = object : MtkHpsPerf {
        override val methods = "userReg,userEnable,userDisable,userUnreg"
        override fun register(cores: Int, freq: Int) = 7
        override fun enable(handle: Int): Boolean {
            entered.countDown()
            release.await(3, TimeUnit.SECONDS)
            base = "4"
            return true
        }
        override fun disable(handle: Int) {
            disabled.countDown()
        }
        override fun unregister(handle: Int) {
            unregistered.countDown()
        }
    }

    override fun readBase(): String = base
    override fun writeBase(value: String): Boolean {
        base = value
        return true
    }
    override fun readTempRaw(): String = "45000"
    override fun readOnline(): String = "0-3"
    override fun readCurFreq(): String = "598000"
    override fun readFreqLimits(): FreqLimits = FreqLimits("0", "0")
    override fun perfBinding(): MtkHpsPerf = perf
    override fun log(line: String) = Unit
}

package com.shilapi.xcertplay.system

/**
 * Pure core-floor decisions for one CarPlay session.
 *
 * The activity thread only flips the flags. [pump] runs on `mtk-hps-ctrl` and
 * is the only place that touches PerfService or `/proc/hps/num_base_perf_serv`.
 * Calling [pump] again at the same timestamp does not issue a second write.
 */
internal class MtkHpsMachine(
    private val io: MtkHpsIo,
    private val store: MtkHpsLockStore,
) {
    var nowMs: Long = 0L
    @Volatile var sessionActive: Boolean = false
    @Volatile var resumed: Boolean = false
    @Volatile var stopped: Boolean = false
    @Volatile var hasFocus: Boolean = false
    @Volatile var radarActive: Boolean = false
    @Volatile var destroyed: Boolean = false

    private var coldChecked = false
    private var thermalTripped = false
    private var path = Path.NONE
    private var handle = 0
    private var holding = false
    private var oem: String? = null
    private var written: String? = null
    private var focusLostAt: Long? = null
    private var armAt: Long? = null
    private var releaseAt: Long? = null
    private var readbackAt: Long? = null
    private var readbackAttempt = 0
    private var phase = Phase.IDLE
    private var restoreAttempts = 0
    private var nextRestoreAt: Long? = null
    private var lastRefillAt = Long.MIN_VALUE / 4
    private var nextStatusAt = 0L
    private var freqBefore: FreqLimits? = null

    fun pump() {
        if (!coldChecked) {
            coldChecked = true
            coldRestore()
        }
        updateFocusClock()
        updateThermal()
        if (destroyed && (phase == Phase.PERF_READBACK || phase == Phase.PROC_READBACK)) {
            if (phase == Phase.PERF_READBACK) io.perfBinding()?.let(::dropHandle)
            if (phase == Phase.PROC_READBACK && written != null) {
                path = Path.PROC
                holding = true
            }
            phase = Phase.IDLE
            readbackAt = null
        }
        when (phase) {
            Phase.PERF_READBACK -> if (checkRaisedReadback(Path.PERF)) return
            Phase.PROC_READBACK -> if (checkRaisedReadback(Path.PROC)) return
            Phase.RESTORE -> if (continueRestore()) return
            Phase.IDLE, Phase.WAIT_RELEASE -> Unit
        }
        if ((!sessionActive || destroyed) && handle > 0 && !holding && phase == Phase.IDLE) {
            io.perfBinding()?.let {
                it.disable(handle)
                it.unregister(handle)
            }
            handle = 0
            if (path == Path.PERF) path = Path.NONE
        }
        val want = desiredHold()
        if (!want && (holding || phase == Phase.WAIT_RELEASE)) {
            beginRelease()
        } else if (want) {
            releaseAt = null
            if (phase == Phase.WAIT_RELEASE) phase = Phase.IDLE
            if (!holding && phase == Phase.IDLE && path != Path.OFF) {
                beginOrArm()
            }
        }
        if (phase == Phase.IDLE && holding && path == Path.PROC) refillIfStolen()
        logStatusIfDue()
    }

    fun finishedDestroy(): Boolean =
        destroyed && phase == Phase.IDLE && !holding && nextRestoreAt == null

    fun millisUntilNext(): Long {
        val times = ArrayList<Long>(4)
        focusLostAt?.let { if (!hasFocus) times += it + FOCUS_GRACE_MS }
        armAt?.let { if (!holding && desiredHold()) times += it + ARM_MS }
        releaseAt?.let { times += it }
        readbackAt?.let { times += it }
        nextRestoreAt?.let { times += it }
        if (sessionActive) times += nextStatusAt
        val delta = times.filter { it > nowMs }.minOrNull()?.minus(nowMs) ?: STATUS_MS
        return delta.coerceIn(1L, STATUS_MS)
    }

    private fun coldRestore() {
        val saved = store.load() ?: return
        if (!saved.lockActive) return
        val current = io.readBase()?.trim()
        if (current != null && current == saved.written) {
            if (io.writeBase(saved.oem)) {
                io.log("MtkHps restore ok base=${saved.oem}")
                store.save(saved.copy(lockActive = false))
                noteFreqChange(saved.freq)
            } else {
                io.log("MtkHps restore failed")
            }
        } else {
            store.save(saved.copy(lockActive = false))
        }
    }

    private fun updateFocusClock() {
        if (hasFocus) {
            focusLostAt = null
        } else if (focusLostAt == null) {
            focusLostAt = nowMs
        }
    }

    private fun updateThermal() {
        val parsed = MtkHpsHoldPolicy.parseTempC(io.readTempRaw())
        // Unreadable or out of range releases the floor. Keeping the last hold
        // would lock four cores with no temperature protection.
        if (parsed == null) {
            thermalTripped = true
            return
        }
        thermalTripped = when {
            parsed >= TRIP_C -> true
            parsed <= RECOVER_C -> false
            else -> thermalTripped
        }
    }

    private fun focusCountsAsHeld(): Boolean {
        if (hasFocus) return true
        val lost = focusLostAt ?: return false
        return nowMs - lost < FOCUS_GRACE_MS
    }

    private fun desiredHold(): Boolean =
        sessionActive && resumed && !stopped && focusCountsAsHeld() &&
            !radarActive && !thermalTripped && !destroyed && path != Path.OFF

    private fun immediateRelease(): Boolean =
        !sessionActive || stopped || destroyed || thermalTripped

    private fun beginOrArm() {
        val armed = armAt
        if (armed == null) {
            armAt = nowMs
            return
        }
        if (nowMs - armed < ARM_MS) return
        armAt = null
        raise()
    }

    private fun raise() {
        if (path == Path.OFF) return
        oem = oem ?: io.readBase()?.trim()
        val baseline = oem
        val target = baseline?.let(MtkHpsHoldPolicy::raisedBase)
        if (baseline == null || target == null) {
            fuse()
            return
        }
        if (freqBefore == null) freqBefore = io.readFreqLimits()
        if (path != Path.PROC) {
            val binding = io.perfBinding()
            if (binding != null) {
                if (handle <= 0) {
                    handle = binding.register(CORE_FLOOR, FREQ_REQUEST)
                    io.log("MtkHps perf methods=${binding.methods}")
                }
                if (handle > 0 && binding.enable(handle)) {
                    phase = Phase.PERF_READBACK
                    readbackAttempt = 0
                    readbackAt = nowMs
                    written = target
                    checkRaisedReadback(Path.PERF)
                    return
                }
                dropHandle(binding)
            }
        }
        startProc(target)
    }

    private fun startProc(target: String) {
        if (handle > 0) {
            io.perfBinding()?.let(::dropHandle)
        }
        if (!io.writeBase(target)) {
            fuse()
            return
        }
        phase = Phase.PROC_READBACK
        readbackAttempt = 0
        readbackAt = nowMs
        written = target
        checkRaisedReadback(Path.PROC)
    }

    private fun checkRaisedReadback(success: Path): Boolean {
        val target = written ?: return false
        val current = io.readBase()?.trim()
        if (MtkHpsHoldPolicy.firstCore(current) == CORE_FLOOR) {
            path = success
            holding = true
            phase = Phase.IDLE
            readbackAt = null
            if (success == Path.PROC) {
                store.save(MtkHpsLock(true, target, oem ?: target, freqBefore))
            }
            return false
        }
        if (readbackAttempt == 0) {
            readbackAttempt = 1
            readbackAt = nowMs + READBACK_MS
            return true
        }
        if (nowMs < (readbackAt ?: 0L)) return true
        readbackAt = null
        phase = Phase.IDLE
        if (success == Path.PERF) {
            io.perfBinding()?.let(::dropHandle)
            val baseline = oem
            val procTarget = baseline?.let(MtkHpsHoldPolicy::raisedBase)
            if (procTarget == null) {
                fuse()
            } else {
                startProc(procTarget)
            }
        } else {
            fuse()
        }
        return true
    }

    private fun dropHandle(binding: MtkHpsPerf) {
        if (handle <= 0) return
        binding.disable(handle)
        binding.unregister(handle)
        handle = 0
    }

    private fun beginRelease() {
        if (path == Path.PERF && holding) {
            val binding = io.perfBinding()
            if (binding != null && handle > 0) {
                binding.disable(handle)
                if (!sessionActive || destroyed) {
                    binding.unregister(handle)
                    handle = 0
                    path = Path.NONE
                }
            }
            holding = false
            armAt = null
            releaseAt = null
            phase = Phase.IDLE
            io.log("MtkHps restore ok path=perf")
            return
        }
        if (path != Path.PROC || written == null) {
            holding = false
            phase = Phase.IDLE
            return
        }
        if (!immediateRelease()) {
            val due = releaseAt ?: (nowMs + TIER2_RELEASE_MS).also { releaseAt = it }
            phase = Phase.WAIT_RELEASE
            if (nowMs < due) return
        }
        releaseAt = null
        val current = io.readBase()?.trim()
        if (current != written) {
            finishReleaseWithoutWrite()
            return
        }
        phase = Phase.RESTORE
        restoreAttempts = 0
        nextRestoreAt = nowMs
        continueRestore()
    }

    private fun continueRestore(): Boolean {
        if (nextRestoreAt != null && nowMs < nextRestoreAt!!) return true
        val baseline = oem
        if (baseline == null) {
            fuse()
            return true
        }
        restoreAttempts++
        if (io.writeBase(baseline)) {
            io.log("MtkHps restore ok base=$baseline")
            finishReleaseWithoutWrite()
            noteFreqChange(freqBefore)
            return true
        }
        if (restoreAttempts >= RESTORE_TRIES) {
            io.log("MtkHps restore failed")
            holding = false
            phase = Phase.IDLE
            nextRestoreAt = null
            store.save(MtkHpsLock(true, written ?: baseline, baseline, freqBefore))
            return true
        }
        nextRestoreAt = nowMs + RESTORE_GAP_MS
        return true
    }

    private fun finishReleaseWithoutWrite() {
        holding = false
        armAt = null
        phase = Phase.IDLE
        nextRestoreAt = null
        releaseAt = null
        val baseline = oem
        if (baseline != null) store.save(MtkHpsLock(false, written ?: baseline, baseline, freqBefore))
    }

    private fun refillIfStolen() {
        val baseline = oem ?: return
        val target = written ?: return
        if (nowMs - lastRefillAt < REFILL_COOLDOWN_MS) return
        val current = io.readBase()?.trim() ?: return
        if (current != baseline) return
        lastRefillAt = nowMs
        if (io.writeBase(target)) {
            // The touch boost wrote the factory floor back. Put ours down again.
        }
    }

    private fun noteFreqChange(before: FreqLimits?) {
        if (before == null) return
        val after = io.readFreqLimits()
        if (after != before) io.log("freq_limit_changed")
    }

    private fun logStatusIfDue() {
        if (!sessionActive) return
        if (nextStatusAt == 0L) nextStatusAt = nowMs + STATUS_MS
        if (nowMs < nextStatusAt) return
        nextStatusAt = nowMs + STATUS_MS
        val base = io.readBase()?.trim() ?: "?"
        val temp = MtkHpsHoldPolicy.parseTempC(io.readTempRaw())?.toString() ?: "unread"
        val freq = io.readFreqLimits()
        val pathName = when (path) {
            Path.PERF -> "perf"
            Path.PROC -> "proc"
            Path.OFF, Path.NONE -> "off"
        }
        io.log(
            "MtkHps hold=${if (holding) 1 else 0} path=$pathName base=$base " +
                "online=${io.readOnline()} freq=${io.readCurFreq()} " +
                "hevc_lim=${freq.hevc} max_lim=${freq.maxUser} temp=$temp",
        )
    }

    private fun fuse() {
        path = Path.OFF
        holding = false
        phase = Phase.IDLE
        readbackAt = null
        io.log("MtkHps path=off")
    }

    /** PerfService or another unexpected failure. Drop our handle and stop driving HPS. */
    fun failClosed(error: Throwable) {
        if (path == Path.OFF && handle == 0 && phase == Phase.IDLE) return
        if (handle > 0) {
            io.perfBinding()?.let { binding ->
                runCatching { binding.disable(handle) }
                runCatching { binding.unregister(handle) }
            }
            handle = 0
        }
        path = Path.OFF
        holding = false
        phase = Phase.IDLE
        readbackAt = null
        armAt = null
        releaseAt = null
        nextRestoreAt = null
        io.log("MtkHps path=off error=${error.javaClass.simpleName}")
    }

    private enum class Path { NONE, PERF, PROC, OFF }
    private enum class Phase { IDLE, PERF_READBACK, PROC_READBACK, WAIT_RELEASE, RESTORE }

    companion object {
        const val FOCUS_GRACE_MS = 400L
        const val ARM_MS = 400L
        const val TIER2_RELEASE_MS = 1_500L
        const val READBACK_MS = 150L
        const val RESTORE_GAP_MS = 300L
        const val RESTORE_TRIES = 3
        const val REFILL_COOLDOWN_MS = 5_000L
        const val STATUS_MS = 5_000L
        const val TRIP_C = 75
        const val RECOVER_C = 68
        const val CORE_FLOOR = 4
        const val FREQ_REQUEST = 0
    }
}

internal object MtkHpsHoldPolicy {
    fun parseTempC(raw: String?): Int? {
        if (raw.isNullOrBlank()) return null
        val token = raw.trim().lineSequence().firstOrNull { it.any(Char::isDigit) } ?: return null
        val number = token.trim().takeWhile { it.isDigit() || it == '-' }.toLongOrNull() ?: return null
        val celsius = if (number > 1_000L) number / 1_000L else number
        if (celsius !in 0L..120L) return null
        return celsius.toInt()
    }

    fun raisedBase(oem: String): String? {
        val parts = oem.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (parts.size !in 1..2) return null
        if (parts.any { it.toIntOrNull() == null }) return null
        return if (parts.size == 1) "4" else "4 ${parts[1]}"
    }

    fun firstCore(base: String?): Int? =
        base?.trim()?.split(Regex("\\s+"))?.firstOrNull()?.toIntOrNull()
}

internal data class FreqLimits(val hevc: String, val maxUser: String)

internal data class MtkHpsLock(
    val lockActive: Boolean,
    val written: String,
    val oem: String,
    val freq: FreqLimits?,
)

internal interface MtkHpsLockStore {
    fun load(): MtkHpsLock?
    fun save(lock: MtkHpsLock)
}

internal class MemoryHpsLockStore : MtkHpsLockStore {
    var lock: MtkHpsLock? = null
    override fun load(): MtkHpsLock? = lock
    override fun save(lock: MtkHpsLock) { this.lock = lock }
}

internal interface MtkHpsPerf {
    val methods: String
    fun register(cores: Int, freq: Int): Int
    fun enable(handle: Int): Boolean
    fun disable(handle: Int)
    fun unregister(handle: Int)
}

internal interface MtkHpsIo {
    fun readBase(): String?
    fun writeBase(value: String): Boolean
    fun readTempRaw(): String?
    fun readOnline(): String
    fun readCurFreq(): String
    fun readFreqLimits(): FreqLimits
    fun perfBinding(): MtkHpsPerf?
    fun log(line: String)
}

package com.shilapi.xcertplay.system

import com.shilapi.xcertplay.DiagLog
import java.io.Closeable
import java.io.File

/**
 * Keeps four CPU cores online while CarPlay is on screen.
 *
 * Callers only publish the latest flags. The `mtk-hps-ctrl` thread applies them,
 * so a focus flicker never queues more than one proc write.
 * [gate] covers the flag write and the wait together. [MtkHpsMachine.pump] runs
 * outside that lock, so a root or PerfService call cannot stall the main thread.
 */
class MtkHpsCoreController internal constructor(
    lockFile: File,
    private val io: MtkHpsIo,
) : Closeable {
    constructor(lockFile: File) : this(lockFile, AndroidMtkHpsIo)
    private val machine = MtkHpsMachine(io, FileHpsLockStore(lockFile))
    private val gate = Object()
    private var thread: Thread? = null
    private var kicked = false

    fun start() {
        synchronized(gate) {
            if (thread?.isAlive == true) return
            thread = Thread(::loop, "mtk-hps-ctrl").also {
                it.isDaemon = true
                it.start()
            }
        }
    }

    fun setSessionActive(active: Boolean) = update { machine.sessionActive = active }

    fun setResumed(resumed: Boolean) = update { machine.resumed = resumed }

    fun setStopped(stopped: Boolean) = update { machine.stopped = stopped }

    fun setFocus(hasFocus: Boolean) = update { machine.hasFocus = hasFocus }

    fun setRadarActive(active: Boolean) = update { machine.radarActive = active }

    override fun close() {
        update { machine.destroyed = true }
    }

    private fun update(block: () -> Unit) {
        synchronized(gate) {
            block()
            kicked = true
            gate.notifyAll()
        }
    }

    private fun loop() {
        while (true) {
            machine.nowMs = System.currentTimeMillis()
            try {
                machine.pump()
            } catch (error: Throwable) {
                machine.failClosed(error)
            }
            if (machine.finishedDestroy()) return
            val waitMs = machine.millisUntilNext().coerceIn(20L, 1_000L)
            synchronized(gate) {
                try {
                    if (!kicked) gate.wait(waitMs)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
                kicked = false
            }
        }
    }
}

internal class FileHpsLockStore(private val file: File) : MtkHpsLockStore {
    override fun load(): MtkHpsLock? {
        if (!file.isFile) return null
        val lines = runCatching { file.readLines() }.getOrNull() ?: return null
        if (lines.size < 3) return null
        val freq = if (lines.size >= 5) FreqLimits(lines[3], lines[4]) else null
        return MtkHpsLock(lines[0] == "1", lines[1], lines[2], freq)
    }

    override fun save(lock: MtkHpsLock) {
        val text = buildString {
            append(if (lock.lockActive) '1' else '0').append('\n')
            append(lock.written).append('\n')
            append(lock.oem).append('\n')
            val freq = lock.freq
            if (freq != null) {
                append(freq.hevc).append('\n')
                append(freq.maxUser).append('\n')
            }
        }
        runCatching {
            file.parentFile?.mkdirs()
            file.writeText(text)
        }
    }
}

internal object AndroidMtkHpsIo : MtkHpsIo {
    private const val BASE = "/proc/hps/num_base_perf_serv"
    private const val TEMP_MTK = "/proc/mtktz/mtktscpu"
    private const val TEMP_ZONE = "/sys/class/thermal/thermal_zone0/temp"
    private const val ROOT_TEMP_INTERVAL_MS = 15_000L
    private const val ONLINE = "/sys/devices/system/cpu/online"
    private const val CUR_FREQ = "/sys/devices/system/cpu/cpu0/cpufreq/cpuinfo_cur_freq"
    private const val HEVC = "/proc/cpufreq/cpufreq_limited_by_hevc"
    private const val MAX_USER = "/proc/cpufreq/cpufreq_limited_max_freq_by_user"
    private const val WRITE_TIMEOUT_MS = 600L

    @Volatile private var probed = false
    @Volatile private var binding: MtkHpsPerf? = null
    private var rootTempAt = 0L
    private var rootTemp: String? = null

    override fun readBase(): String? = readFile(BASE) ?: rootRead(BASE)

    override fun writeBase(value: String): Boolean {
        if (!value.matches(Regex("[0-9]+( [0-9]+)?"))) return false
        if (readBase()?.trim() == value) return true
        val direct = runCatching {
            File(BASE).writeText(value)
            readBase()?.trim() == value
        }.getOrDefault(false)
        if (direct) return true
        val command = "echo $value > $BASE"
        if (command.toByteArray(Charsets.UTF_8).size >= 45) return false
        if (!RootShellBridge.execute(command, WRITE_TIMEOUT_MS)) return false
        return readBase()?.trim() == value
    }

    override fun readTempRaw(): String? {
        readFile(TEMP_MTK)?.let { return it }
        readFile(TEMP_ZONE)?.let { return it }
        val now = System.currentTimeMillis()
        if (now - rootTempAt < ROOT_TEMP_INTERVAL_MS) return rootTemp
        rootTempAt = now
        rootTemp = rootRead(TEMP_MTK) ?: rootRead(TEMP_ZONE)
        return rootTemp
    }

    override fun readOnline(): String = readFile(ONLINE) ?: "?"

    override fun readCurFreq(): String = readFile(CUR_FREQ) ?: "?"

    override fun readFreqLimits(): FreqLimits =
        FreqLimits(readFile(HEVC) ?: "?", readFile(MAX_USER) ?: "?")

    override fun perfBinding(): MtkHpsPerf? {
        if (probed) return binding
        binding = probePerf()
        probed = true
        return binding
    }

    override fun log(line: String) {
        DiagLog.i("MtkHps", line)
    }

    private fun readFile(path: String): String? = try {
        File(path).readText().trim().ifEmpty { null }
    } catch (_: Exception) {
        null
    }

    private fun rootRead(path: String): String? {
        val (rc, body) = RootShellBridge.executeWithOutput("cat $path", WRITE_TIMEOUT_MS)
        return if (rc == 0) body.trim().ifEmpty { null } else null
    }

    private fun probePerf(): MtkHpsPerf? {
        return try {
            val cls = Class.forName("com.mediatek.perfservice.PerfServiceWrapper")
            val ctor = cls.declaredConstructors.firstOrNull { it.parameterTypes.isEmpty() } ?: return null
            ctor.isAccessible = true
            val instance = ctor.newInstance()
            val methods = cls.methods
            fun find(name: String, arity: Int) =
                methods.firstOrNull { it.name == name && it.parameterTypes.size == arity }
            val userReg = methods.firstOrNull {
                it.name == "userReg" && it.parameterTypes.contentEquals(
                    arrayOf(Integer.TYPE, Integer.TYPE),
                )
            }
            val userEnable = find("userEnable", 1)
            val userDisable = find("userDisable", 1)
            val userUnreg = find("userUnreg", 1)
            if (userReg == null || userUnreg == null || userEnable == null || userDisable == null) {
                null
            } else {
                ReflectPerf(
                    methods = "userReg,userEnable,userDisable,userUnreg",
                    registerFn = { cores, freq -> (userReg.invoke(instance, cores, freq) as Number).toInt() },
                    enableFn = { handle -> userEnable.invoke(instance, handle); true },
                    disableFn = { handle -> userDisable.invoke(instance, handle) },
                    unregisterFn = { handle -> userUnreg.invoke(instance, handle) },
                )
            }
        } catch (_: Throwable) {
            null
        }
    }
}

private class ReflectPerf(
    override val methods: String,
    private val registerFn: (Int, Int) -> Int,
    private val enableFn: (Int) -> Boolean,
    private val disableFn: (Int) -> Unit,
    private val unregisterFn: (Int) -> Unit,
) : MtkHpsPerf {
    override fun register(cores: Int, freq: Int): Int =
        runCatching { registerFn(cores, freq) }.getOrDefault(0)

    override fun enable(handle: Int): Boolean =
        runCatching { enableFn(handle) }.getOrDefault(false)

    override fun disable(handle: Int) {
        runCatching { disableFn(handle) }
    }

    override fun unregister(handle: Int) {
        runCatching { unregisterFn(handle) }
    }
}

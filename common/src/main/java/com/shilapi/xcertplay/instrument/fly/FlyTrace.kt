package com.shilapi.xcertplay.instrument.fly

import com.shilapi.xcertplay.DiagLog
import com.shilapi.xcertplay.system.RootShellBridge

/** What Extra's log says about the page this swipe asked for. */
enum class PageProof { OPENED, CLOSED, DENIED, DROPPED, MISSING, UNCONFIRMED }

data class PageWitness(val proof: PageProof)

/**
 * 1885 出没出去，只有 Extraservice 的 logcat 知道。
 * 车机主缓冲大约 11 秒就被冲掉，诊断报告又只收本进程的行，所以在三指广播发出后马上抽一次。
 * sendBroadcast 先返回，对端 onReceive 还没跑，所以稍等再抽。抽到的行写入会话日志。
 */
internal object FlyTrace {
    private const val TAG = ClusterFlyLog.TAG

    /** 给 Extraservice 主线程跑完接收器。仍远小于主缓冲被冲掉的时间。 */
    internal const val CAPTURE_DELAY_MILLIS = 200L

    /** 首次未抓到新行时再等一次，避免车机主线程调度慢导致的误判。 */
    internal const val RETRY_DELAY_MILLIS = 250L

    /** 必须放进 ExtraUtils 的 220 字节命令上限，含退出码包装。带 threadtime 方便去重对齐。 */
    internal const val COMMAND = "logcat -d -v threadtime -t 200 -s Extra:D '*:S'"

    /**
     * 在 shell 内用 grep 过滤掉高频轮询帧，避免 ExtraUtilsService ~2KB 输出缓冲截断最新帧。
     * 匹配小端 opcode: 5d,07(1885) 5f,07(1887) 6b,07(1899) 6c,07(1900) 1e,07(1822) 2a,07(1834)。
     */
    internal const val PROTOCOL_COMMAND =
        "logcat -d -v time -t 400 -s RPCUART:E '*:S' | grep -E '5d,07|5f,07|6b,07|6c,07|1e,07|2a,07'"

    /** 单独抓取 HDMI 副屏帧率与 Display 1 状态，同样避免被 RPCUART 挤爆 2KB 输出缓冲。 */
    internal const val HDMI_COMMAND =
        "logcat -d -v time -t 60 -s SurfaceFlinger:I DisplayManagerService:D '*:S' | grep -E 'HDMI|Display 1'"

    internal const val PROTOCOL_CAPTURE_DELAY_MILLIS = 500L

    /** 高频轮询噪声 opcode（车况/心跳/温度/电源等），过滤掉以免淹没仪表/导航协议帧。 */
    private val ignoredOpcodes = setOf(
        0x061a, // 1562 periodic device/vehicle info poll
        0x0759, // 1881 periodic sensor poll
        0x0081, // 129 MCULog ack
        0x0670, // 1648 periodic poll
        0x071c, // 1820 periodic power/body callback
    )

    /** 默认关闭高频调试协议抓取，避免每次飞屏在 MT6735 上起 root logcat 进程产生 rc=1 噪声与抖动。 */
    internal var protocolTraceEnabled: Boolean = false

    internal var dumpOverrideForTest: (() -> Pair<Int?, String>)? = null
    internal var protocolDumpOverrideForTest: (() -> Pair<Int?, String>)? = null

    /** Each key: the word in the log and the substring that proves Extra processed it. */
    private val keys = listOf(
        "导航状态" to "导航状态",
        "mmi" to "setMMI_NavigationMod_indicator",
        "navi-front" to "Navi front",
        "navi-back" to "Navi back",
        "threefinger" to "ThreeFingerReceiver",
    )

    /** The page-proof tokens. `setInfo` prints the whole 25-byte array, so only its prefix is fixed. */
    private const val NAVIGATION = "ThreeFingerReceiver isNavigation = "
    private const val LEFT = "ThreeFingerReceiver left"
    private const val RIGHT = "ThreeFingerReceiver right"
    private const val OPEN_INFO = "setInfo = [74, 1,"
    private const val CLOSE_INFO = "setInfo = [74, 2,"

    /**
     * Compares two dumps of the same logcat. Only lines that arrived after [before] count: an old
     * `setInfo` still in the ring buffer belongs to an earlier swipe.
     */
    fun witness(before: String, after: String): PageWitness {
        val delta = newLines(before, after).joinToString("\n")
        val hasNavigation = delta.contains(NAVIGATION)
        val hasLeft = delta.contains(LEFT) && delta.contains(OPEN_INFO)
        val hasRight = delta.contains(RIGHT) && delta.contains(CLOSE_INFO)
        val proof = when {
            hasLeft -> PageProof.OPENED
            hasRight -> PageProof.CLOSED
            hasNavigation && lastNavigation(delta) == false -> PageProof.DENIED
            hasNavigation -> PageProof.DROPPED
            else -> PageProof.MISSING
        }
        return PageWitness(proof)
    }

    /** Returns only the lines in [after] that follow the overlapping suffix of [before]. */
    internal fun newLines(before: String, after: String): List<String> {
        val beforeLines = before.lineSequence().map { it.trimEnd() }.filter { it.isNotEmpty() }.toList()
        val afterLines = after.lineSequence().map { it.trimEnd() }.filter { it.isNotEmpty() }.toList()
        if (beforeLines.isEmpty() || afterLines.isEmpty()) return afterLines
        val maxOverlap = minOf(beforeLines.size, afterLines.size)
        for (overlap in maxOverlap downTo 1) {
            if (beforeLines.subList(beforeLines.size - overlap, beforeLines.size) ==
                afterLines.subList(0, overlap)
            ) {
                return afterLines.subList(overlap, afterLines.size)
            }
        }
        return afterLines
    }

    private fun lastNavigation(body: String): Boolean? {
        val at = body.lastIndexOf(NAVIGATION)
        if (at < 0) return null
        return body.startsWith("true", at + NAVIGATION.length)
    }

    /** One dump on the calling thread. `null` means the dump failed, not that the log was empty. */
    fun snapshot(): String? {
        val override = dumpOverrideForTest
        if (override != null) return override().second
        if (!RootShellBridge.isAvailable()) return null
        val dump = dumpFromDevice()
        return if (dump.first == 0) dump.second else null
    }

    /**
     * Logs the dump as before, then reports what it says about the page.
     *
     * [before] is the dump taken just before the gesture; `null` means that dump failed, and the
     * page is reported `UNCONFIRMED` without comparing an empty string to [after].
     */
    fun capture(which: String, before: String? = "", onWitness: (PageWitness) -> Unit = {}) {
        val override = dumpOverrideForTest
        if (override != null) {
            val dump = override()
            record(which, dump)
            onWitness(if (before == null) PageWitness(PageProof.UNCONFIRMED) else witnessOf(dump, before))
            return
        }
        Thread({
            try {
                Thread.sleep(CAPTURE_DELAY_MILLIS)
            } catch (_: InterruptedException) {
                onWitness(PageWitness(PageProof.UNCONFIRMED))
                return@Thread
            }
            var dump = dumpFromDevice()
            var result = resolveDeviceWitness(before, dump)
            if (result.proof == PageProof.MISSING) {
                try {
                    Thread.sleep(RETRY_DELAY_MILLIS)
                    dump = dumpFromDevice()
                    result = resolveDeviceWitness(before, dump)
                } catch (_: InterruptedException) {
                    onWitness(PageWitness(PageProof.UNCONFIRMED))
                    return@Thread
                }
            }
            record(which, dump)
            onWitness(result)
        }, "fly-trace").apply { isDaemon = true }.start()
    }

    /**
     * When the main logcat ring buffer has been flushed by other processes (no Extra gate lines
     * remain at all), treat a `MISSING` diff as `UNCONFIRMED` so the cluster's own 3s surface
     * timeout decides instead of aborting on a wiped buffer.
     */
    internal fun resolveDeviceWitness(before: String?, dump: Pair<Int?, String>): PageWitness {
        if (before == null) return PageWitness(PageProof.UNCONFIRMED)
        val result = witnessOf(dump, before)
        if (result.proof == PageProof.MISSING && select(dump.second).isEmpty()) {
            return PageWitness(PageProof.UNCONFIRMED)
        }
        return result
    }

    private fun witnessOf(dump: Pair<Int?, String>, before: String): PageWitness {
        val rc = dump.first
        if (rc == null || rc != 0) return PageWitness(PageProof.UNCONFIRMED)
        return witness(before, dump.second)
    }

    internal fun select(body: String): List<String> {
        return body.lineSequence()
            .map { it.trim() }
            .filter { line -> line.isNotEmpty() && keys.any { (_, key) -> line.contains(key) } }
            .toList()
            .takeLast(16)
    }

    private fun record(which: String, dump: Pair<Int?, String>) {
        val rc = dump.first
        val body = dump.second
        if (rc != null && rc != 0) {
            DiagLog.w(TAG, "fly.extra logcat rc=$rc body=${body.take(160)}")
        }
        select(body).forEach { line -> DiagLog.i(TAG, "fly.extra $which $line") }
        // All five are written every time: a miss is the evidence that the line was not there, and
        // only a hit tells us Extra actually ran the receiver.
        keys.forEach { (label, key) ->
            val hit = body.contains(key)
            DiagLog.i(TAG, "fly.extra $label ${if (hit) "hit" else "miss"}")
        }
    }

    private fun dumpFromDevice(): Pair<Int?, String> {
        if (!RootShellBridge.isAvailable()) {
            DiagLog.w(TAG, "fly.extra skipped, ExtraUtilsService missing")
            return null to ""
        }
        return RootShellBridge.executeWithOutput(COMMAND, timeoutMillis = RootShellBridge.ROOT_COMMAND_TIMEOUT_MILLIS)
    }

    /**
     * 延迟抓取一次完整的仪表/CAN/HDMI 通讯协议快照，解码非轮询 UART 帧并写入 DiagLog。
     */
    fun captureProtocol(which: String, delayMillis: Long = PROTOCOL_CAPTURE_DELAY_MILLIS) {
        val override = protocolDumpOverrideForTest
        if (override != null) {
            recordProtocol(which, override())
            return
        }
        if (!protocolTraceEnabled) return
        Thread({
            if (delayMillis > 0L) {
                try {
                    Thread.sleep(delayMillis)
                } catch (_: InterruptedException) {
                    return@Thread
                }
            }
            if (!RootShellBridge.isAvailable()) {
                DiagLog.w(TAG, "fly.can $which skipped, ExtraUtilsService missing")
                return@Thread
            }
            val dump = RootShellBridge.executeWithOutput(
                PROTOCOL_COMMAND,
                timeoutMillis = RootShellBridge.ROOT_COMMAND_TIMEOUT_MILLIS,
            )
            recordProtocol(which, dump)
            val hdmiDump = RootShellBridge.executeWithOutput(
                HDMI_COMMAND,
                timeoutMillis = RootShellBridge.ROOT_COMMAND_TIMEOUT_MILLIS,
            )
            hdmiDump.second.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList().takeLast(8)
                .forEach { line -> DiagLog.i(TAG, "fly.hdmi $which ${line.take(200)}") }
        }, "fly-can-trace-$which").apply { isDaemon = true }.start()
    }

    private fun recordProtocol(which: String, dump: Pair<Int?, String>) {
        val (rc, body) = dump
        if (rc != null && rc != 0) {
            DiagLog.w(TAG, "fly.can $which logcat rc=$rc body=${body.take(160)}")
        }
        parseProtocolDump(which, body).forEach { line -> DiagLog.i(TAG, line) }
    }

    /**
     * 解析 `PROTOCOL_COMMAND` 的 logcat 输出：
     * - `RPCUART` 的 `uart write=`/`uart read=` 帧解出 opcode (hex+dec) 和 payload（过滤高频轮询）
     * - `IPKServer` 的 CAN/AlbumService 行
     * - `DisplayManagerService` (Display 1)、`SurfaceFlinger` (HDMI Screen)、`MultiGestureMonitor`
     */
    internal fun parseProtocolDump(which: String, body: String): List<String> {
        val rawLines = body.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val uartLines = mutableListOf<String>()
        val ipkLines = mutableListOf<String>()
        val hdmiLines = mutableListOf<String>()

        for (line in rawLines) {
            when {
                line.contains("uart write=") || line.contains("uart read=") -> {
                    formatUartLine(which, line)?.let(uartLines::add)
                }
                line.contains("IPKServer:") -> {
                    if (line.contains("CAN_DataPackage") ||
                        line.contains("CAN_SetInfo") ||
                        line.contains("AlbumService") ||
                        line.contains("onCallback")
                    ) {
                        ipkLines += "fly.ipk $which ${line.take(200)}"
                    }
                }
                line.contains("Display 1") ||
                    line.contains("HDMI Screen") ||
                    line.contains("MultiGestureMonitor") -> {
                    hdmiLines += "fly.hdmi $which ${line.take(200)}"
                }
            }
        }

        val out = mutableListOf<String>()
        out += "fly.can $which summary rawLines=${rawLines.size} uart=${uartLines.size} ipk=${ipkLines.size} hdmi=${hdmiLines.size}"
        out += uartLines.takeLast(40)
        out += ipkLines.takeLast(20)
        out += hdmiLines.takeLast(16)
        return out
    }

    private fun formatUartLine(which: String, line: String): String? {
        val isWrite = line.contains("uart write=")
        val marker = if (isWrite) "uart write=" else "uart read="
        val idx = line.indexOf(marker)
        if (idx < 0) return null
        val hexPart = line.substring(idx + marker.length).trim().substringBefore(' ')
        val bytes = hexPart.split(',')
        if (bytes.size < 10) return null
        val opLo = bytes[7].toIntOrNull(16) ?: return null
        val opHi = bytes[8].toIntOrNull(16) ?: return null
        val opcode = (opHi shl 8) or opLo
        if (opcode in ignoredOpcodes) return null
        val ts = if (line.length >= 18) line.substring(6, 18) else ""
        val dir = if (isWrite) "WRITE" else "READ"
        val payload = bytes.drop(9).take(16).joinToString(",")
        val hexOp = opcode.toString(16).padStart(4, '0')
        return "fly.can $which $ts $dir op=0x$hexOp($opcode) data=$payload"
    }
}

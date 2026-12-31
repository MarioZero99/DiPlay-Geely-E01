package com.shilapi.xcertplay.instrument.fly

import android.os.IBinder
import android.os.Parcel

/**
 * The factory's "navigation is in front" message.
 *
 * Extraservice sends opcode 1887 through RpcManager.sendMessage. That method always uses control
 * byte 0; 67 lives in the first byte of the 25-byte body. The class itself is not on this app's
 * classpath, so this talks to the RpcService binder with the same parcel the proxy writes.
 */
object ClusterFlyMcu {
    const val SERVICE = "RpcService"
    const val DESCRIPTOR = "com.neusoft.alfus.os.IRpcService"
    const val TRANSACTION_SEND = 5
    const val CONTROL: Byte = 0
    const val OPCODE = 1887
    const val OPCODE_1885 = 1885

    /** Navigation mode, from `AutoNaviRpc.setMMI_NavigationMod_indicator`. */
    const val OPCODE_1900 = 1900
    /** IPKServer navigation status (`CAN_DataPackage`), `[6, 1]` active / `[6, 0]` inactive. */
    const val OPCODE_1899 = 1899
    const val PAYLOAD_LENGTH = 25
    private const val MARKER: Byte = 67
    private const val MARKER_1885: Byte = 74
    private const val MARKER_1900: Byte = 1

    fun payload(front: Boolean): ByteArray {
        val bytes = ByteArray(PAYLOAD_LENGTH)
        bytes[0] = MARKER
        bytes[1] = if (front) 1 else 0
        return bytes
    }

    /** 74 in the first byte; 1 opens the map layer, 2 covers it. */
    fun payload1885(open: Boolean): ByteArray {
        val bytes = ByteArray(PAYLOAD_LENGTH)
        bytes[0] = MARKER_1885
        bytes[1] = if (open) 1 else 2
        return bytes
    }

    /** 1 in the first byte; 1 turns navigation mode on, 0 turns it off. */
    fun payload1900(on: Boolean): ByteArray {
        val bytes = ByteArray(PAYLOAD_LENGTH)
        bytes[0] = MARKER_1900
        bytes[1] = if (on) 1 else 0
        return bytes
    }

    /** 6 in the first byte (IPKServer NavigationStatus); 1 active, 0 inactive. */
    fun payload1899(active: Boolean): ByteArray = byteArrayOf(6, if (active) 1 else 0)

    /**
     * TBT guidance frames sent by IPKServer on opcode 1899.
     *
     * - Active bootstrap: vehicle marker `{7, 1}`, zeroed distances/ETA, and UTF-16LE source label
     *   `"DiPlay"` (`{13, 6}`, `{14, 12, 0x11, ...}`) matching `IPKServer`'s `CAN_SetInfo.e()`.
     * - Inactive cleanup: zeroed guidance fields, finish flag `{15, 1}`, and UTF-16LE space
     *   `{13, 1}`, `{14, 2, 0x11, 0x20, 0x00}` (5 bytes).
     */
    fun guideFrames1899(active: Boolean): List<ByteArray> = if (active) {
        listOf(
            byteArrayOf(7, 1),
            byteArrayOf(8, 0),
            byteArrayOf(9, 0, 0),
            byteArrayOf(10, 1),
            byteArrayOf(11, 0, 0),
            byteArrayOf(12, 0, 0),
            byteArrayOf(13, 6),
            byteArrayOf(
                14, 12, 0x11,
                0x44, 0x00, 0x69, 0x00, 0x50, 0x00, 0x6c, 0x00, 0x61, 0x00, 0x79, 0x00,
            ),
        )
    } else {
        listOf(
            byteArrayOf(7, 0),
            byteArrayOf(8, 0),
            byteArrayOf(9, 0, 0),
            byteArrayOf(10, 1),
            byteArrayOf(11, 0, 0),
            byteArrayOf(12, 0, 0),
            byteArrayOf(15, 1),
            byteArrayOf(13, 1),
            byteArrayOf(14, 2, 0x11, 0x20, 0x00),
        )
    }

    fun send(front: Boolean, binder: IBinder? = lookup()): Boolean =
        send(OPCODE, payload(front), binder)

    fun send1885(open: Boolean, binder: IBinder? = lookup()): Boolean =
        send(OPCODE_1885, payload1885(open), binder)

    fun send1900(on: Boolean, binder: IBinder? = lookup()): Boolean =
        send(OPCODE_1900, payload1900(on), binder)

    fun send1899(active: Boolean, binder: IBinder? = lookup()): Boolean =
        send(OPCODE_1899, payload1899(active), binder)

    fun send1899Guide(active: Boolean, binder: IBinder? = lookup()): Boolean {
        val resolved = binder ?: return false
        return guideFrames1899(active).all { frame -> send(OPCODE_1899, frame, resolved) }
    }

    /** Sends arbitrary opcode 1899 TBT sub-command frames while reusing one RpcService binder lookup. */
    fun send1899Frames(frames: List<ByteArray>, binder: IBinder? = lookup()): Boolean {
        if (frames.isEmpty()) return true
        val resolved = binder ?: return false
        var ok = true
        for (frame in frames) {
            ok = send(OPCODE_1899, frame, resolved) && ok
        }
        return ok
    }

    /** Sends NavigationStatus and TBT guidance frames while reusing one RpcService binder lookup. */
    fun send1899Batch(active: Boolean, binder: IBinder? = lookup()): Boolean {
        val resolved = binder ?: return false
        return send1899(active, resolved) && send1899Guide(active, resolved)
    }

    /** Separate opcode outcomes for `NAV_ON` / `NAV_OFF` diagnostics. */
    data class NavMcuResult(val ok1899: Boolean, val ok1900: Boolean) {
        val allOk: Boolean get() = ok1899 && ok1900
    }

    /**
     * Full E01 cold-start navigation init verified against Xingrui `IPKServer`/`Extraservice` and
     * `06Link`: `1899 [15, 0]` -> `1899 [6, 1]` -> `1900 [1, 1]` -> `1899` bootstrap TBT frames.
     *
     * Pass `includeTbtBox = false` to test whether the MCU keeps Display 1 open via `1900 [1, 1]`
     * and `1885 [74, 1]` without bringing up the native top-center `1899` TBT overlay.
     */
    fun sendNavInit(includeTbtBox: Boolean = true, binder: IBinder? = lookup()): Boolean =
        sendNavInitDetailed(includeTbtBox, binder).allOk

    fun sendNavInitDetailed(includeTbtBox: Boolean = true, binder: IBinder? = lookup()): NavMcuResult {
        val resolved = binder ?: return NavMcuResult(ok1899 = false, ok1900 = false)
        var ok1899 = true
        if (includeTbtBox) {
            ok1899 = send(OPCODE_1899, byteArrayOf(15, 0), resolved)
            ok1899 = send1899(true, resolved) && ok1899
        }
        val ok1900 = send1900(true, resolved)
        if (includeTbtBox) {
            for (frame in guideFrames1899(true)) {
                ok1899 = send(OPCODE_1899, frame, resolved) && ok1899
            }
        }
        return NavMcuResult(ok1899 = ok1899, ok1900 = ok1900)
    }

    /**
     * Full E01 navigation teardown: `1899` reset frames (with `[15, 1]` finish flag and 5-byte
     * UTF-16LE space) -> `1899 [6, 0]` -> `1900 [1, 0]`.
     *
     * Pass `includeTbtBox = false` when `NAV_ON` skipped `1899` init so teardown does not flash
     * the native top TBT overlay.
     */
    fun sendNavCleanup(includeTbtBox: Boolean = true, binder: IBinder? = lookup()): Boolean =
        sendNavCleanupDetailed(includeTbtBox, binder).allOk

    fun sendNavCleanupDetailed(includeTbtBox: Boolean = true, binder: IBinder? = lookup()): NavMcuResult {
        val resolved = binder ?: return NavMcuResult(ok1899 = false, ok1900 = false)
        var ok1899 = true
        if (includeTbtBox) {
            for (frame in guideFrames1899(false)) {
                ok1899 = send(OPCODE_1899, frame, resolved) && ok1899
            }
            ok1899 = send1899(false, resolved) && ok1899
        }
        val ok1900 = send1900(false, resolved)
        return NavMcuResult(ok1899 = ok1899, ok1900 = ok1900)
    }

    private fun send(opcode: Int, payload: ByteArray, binder: IBinder?): Boolean {
        if (binder == null) return false
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(DESCRIPTOR)
            data.writeByte(CONTROL)
            data.writeInt(opcode)
            data.writeByteArray(payload)
            if (!binder.transact(TRANSACTION_SEND, data, reply, 0)) return false
            reply.readException()
            reply.readInt() != 0
        } catch (_: Throwable) {
            false
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    /** Same lookup E01PrivilegedBridge uses, aimed at RpcService. */
    fun lookup(): IBinder? = try {
        val serviceManager = Class.forName("android.os.ServiceManager")
        val getService = serviceManager.getMethod("getService", String::class.java)
        getService.invoke(null, SERVICE) as? IBinder
    } catch (_: Throwable) {
        null
    }
}

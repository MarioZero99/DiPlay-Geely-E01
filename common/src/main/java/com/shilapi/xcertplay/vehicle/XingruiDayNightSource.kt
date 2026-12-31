package com.shilapi.xcertplay.vehicle

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import com.shilapi.xcertplay.DiagLog
import java.lang.reflect.Method
import java.lang.reflect.Proxy

/**
 * Converts ECarX `IDayNightMode.getDayNight()` readings into a nullable dark-mode flag:
 * - `1` -> `false` (day)
 * - `2` -> `true` (night)
 * - `0` or anything else -> `null` (unavailable, caller falls back to system `uiMode`)
 */
internal fun parseEcarxDayNightValue(value: Int): Boolean? = when (value) {
    1 -> false
    2 -> true
    else -> null
}

/**
 * Reflection-based reader for Geely E01 / GKUI 19 ECarX AdaptAPI day/night mode:
 * `com.ecarx.xui.adaptapi.device.Device.create(context).getDayNightMode().getDayNight()`.
 *
 * Uses the firmware's exact method names (`registerDayNightModeCallBack` /
 * `unregisterDayNigntModeCallBack`, with fallback to `unregisterDayNightModeCallBack` if present)
 * and discovers the callback interface parameter dynamically from the register method signature.
 *
 * Emits `true` (night), `false` (day), or `null` (unavailable / error / `0`) so callers can
 * cleanly fall back to Android `Configuration.uiMode`.
 */
class XingruiDayNightSource private constructor(
    private val appContext: Context,
    private val onUpdate: (Boolean?) -> Unit,
) {
    private val thread = HandlerThread("diplay-daynight").apply { start() }
    private val handler = Handler(thread.looper)

    @Volatile
    private var closed = false

    @Volatile
    var latest: Boolean? = null
        private set

    private var dayNightMode: Any? = null
    private var unregisterMethod: Method? = null
    private var callbackProxy: Any? = null

    private fun start() {
        handler.post { connect() }
    }

    fun close() {
        if (closed) return
        closed = true
        handler.post {
            try {
                val instance = dayNightMode
                val unreg = unregisterMethod
                val cb = callbackProxy
                if (instance != null && unreg != null && cb != null) {
                    runCatching { unreg.invoke(instance, cb) }
                }
            } finally {
                dayNightMode = null
                unregisterMethod = null
                callbackProxy = null
                thread.quitSafely()
            }
        }
    }

    private fun connect() {
        if (closed) return
        try {
            val deviceType = Class.forName(CLS_DEVICE)
            val device = deviceType.getMethod("create", Context::class.java).invoke(null, appContext)
                ?: run {
                    DiagLog.i(TAG, "dayNight: Device.create returned null")
                    return
                }
            val mode = deviceType.getMethod("getDayNightMode").invoke(device)
                ?: run {
                    DiagLog.i(TAG, "dayNight: getDayNightMode returned null")
                    return
                }
            dayNightMode = mode

            val modeMethods = mode.javaClass.methods
            val getMethod = modeMethods.firstOrNull {
                it.name == "getDayNight" && it.parameterTypes.isEmpty()
            }
            if (getMethod != null) {
                val raw = runCatching { (getMethod.invoke(mode) as? Number)?.toInt() }.getOrNull()
                val parsed = raw?.let(::parseEcarxDayNightValue)
                DiagLog.i(TAG, "dayNight: initial getDayNight()=${raw ?: "null"} -> ${label(parsed)}")
                publish(parsed)
            } else {
                DiagLog.i(TAG, "dayNight: getDayNight() method not found on ${mode.javaClass.name}")
            }

            val registerMethod = modeMethods.firstOrNull {
                it.name == METHOD_REGISTER && it.parameterTypes.size == 1 && it.parameterTypes[0].isInterface
            }
            val unregMethod = modeMethods.firstOrNull {
                (it.name == METHOD_UNREGISTER_TYPO || it.name == METHOD_UNREGISTER_STANDARD) &&
                    it.parameterTypes.size == 1 && it.parameterTypes[0].isInterface
            }
            unregisterMethod = unregMethod

            if (registerMethod != null) {
                val cbType = registerMethod.parameterTypes[0]
                val proxy = Proxy.newProxyInstance(
                    cbType.classLoader,
                    arrayOf(cbType),
                ) { self, method, args ->
                    when (method.name) {
                        "equals" -> return@newProxyInstance self === args?.firstOrNull()
                        "hashCode" -> return@newProxyInstance System.identityHashCode(self)
                        "toString" -> return@newProxyInstance "XingruiDayNightCallback"
                    }
                    if (!closed && args != null && args.size == 1 && method.name.startsWith("onDayNight")) {
                        val raw = (args[0] as? Number)?.toInt()
                        if (raw != null) {
                            val parsed = parseEcarxDayNightValue(raw)
                            DiagLog.i(TAG, "dayNight: ${method.name}($raw) -> ${label(parsed)}")
                            publish(parsed)
                        }
                    }
                    null
                }
                callbackProxy = proxy
                registerMethod.invoke(mode, proxy)
                DiagLog.i(
                    TAG,
                    "dayNight: registered ${cbType.name} (unregister=${unregMethod?.name ?: "none"})",
                )
            } else {
                DiagLog.i(TAG, "dayNight: $METHOD_REGISTER not found on ${mode.javaClass.name}")
            }
        } catch (t: Throwable) {
            DiagLog.i(TAG, "dayNight: unavailable (${t.javaClass.simpleName}: ${t.message})")
            publish(null)
        }
    }

    private fun publish(dark: Boolean?) {
        if (closed) return
        if (latest == dark) return
        latest = dark
        onUpdate(dark)
    }

    private fun label(dark: Boolean?): String = when (dark) {
        true -> "night"
        false -> "day"
        null -> "fallback"
    }

    companion object {
        private const val TAG = "XingruiDayNight"
        private const val CLS_DEVICE = "com.ecarx.xui.adaptapi.device.Device"
        // Intentional firmware spellings on GKUI 19 / E01 AdaptAPI:
        // package com.ecarx.xui.adaptapi.device.daynigntmode.IDayNightMode
        private const val METHOD_REGISTER = "registerDayNightModeCallBack"
        private const val METHOD_UNREGISTER_TYPO = "unregisterDayNigntModeCallBack"
        private const val METHOD_UNREGISTER_STANDARD = "unregisterDayNightModeCallBack"

        fun create(context: Context, onUpdate: (Boolean?) -> Unit): XingruiDayNightSource =
            XingruiDayNightSource(context.applicationContext, onUpdate).also { it.start() }
    }
}

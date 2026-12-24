package com.shilapi.xcertplay.vehicle

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import com.shilapi.xcertplay.DiagLog
import java.lang.reflect.Method
import java.lang.reflect.Proxy

/**
 * Snapshot of Xingrui (`FS11`/E01) climate and air-quality state read via ECarX AdaptAPI.
 *
 * Fields remain `null` when the head unit does not expose or support that signal.
 */
data class XingruiClimateSnapshot(
    val driverTempC: Double? = null,
    val passengerTempC: Double? = null,
    val fanLevel: Int? = null,
    val maxFanLevel: Int? = null,
    val acOn: Boolean? = null,
    val hvacOn: Boolean? = null,
    val autoOn: Boolean? = null,
    val recircOn: Boolean? = null,
    val syncOn: Boolean? = null,
    val frontDefrost: Boolean? = null,
    val rearDefrost: Boolean? = null,
    val maxAcOn: Boolean? = null,
    val acEco: Boolean? = null,
    val aqsOn: Boolean? = null,
    val ionOn: Boolean? = null,
    val pmWarningOn: Boolean? = null,
    val indoorPm25: Int? = null,
    val outdoorPm25: Int? = null,
    val supportedCapabilities: Set<String> = emptySet(),
)

/**
 * Reflection-based reader for `com.ecarx.xui.adaptapi.hvac.Hvac` (`IHvacState` / `IAQSState`).
 *
 * Unlike `06Link`, this does not restrict `Build.DEVICE` to `BX11QJ`; instead it probes the
 * Xingrui `FS11` framework dynamically and logs which capabilities are reported `active`.
 */
class XingruiClimateSource private constructor(
    private val appContext: Context,
    private val onUpdate: (XingruiClimateSnapshot) -> Unit,
) {
    private val thread = HandlerThread("diplay-climate").apply { start() }
    private val handler = Handler(thread.looper)

    @Volatile
    private var closed = false

    @Volatile
    var latest: XingruiClimateSnapshot? = null
        private set

    private var hvac: Any? = null
    private var hvacType: Class<*>? = null
    private var callbackType: Class<*>? = null
    private var stateType: Class<*>? = null
    private var airType: Class<*>? = null
    private var callbackProxy: Any? = null
    private var maxFanLevel: Int? = null
    private var supported = emptySet<String>()

    private fun start() {
        handler.post { connect() }
    }

    fun close() {
        if (closed) return
        closed = true
        handler.post {
            try {
                val instance = hvac
                val type = hvacType
                val cbType = callbackType
                if (instance != null && type != null && cbType != null) {
                    runCatching { type.getMethod("setCallback", cbType).invoke(instance, null) }
                }
            } finally {
                hvac = null
                callbackProxy = null
                thread.quitSafely()
            }
        }
    }

    private fun connect() {
        if (closed) return
        try {
            val hType = Class.forName("${SDK}Hvac")
            val cbType = Class.forName("${SDK}IHvacCallback")
            val stType = Class.forName("${SDK}IHvacState")
            val aType = runCatching { Class.forName("${SDK}IAQSState") }.getOrNull()

            hvacType = hType
            callbackType = cbType
            stateType = stType
            airType = aType

            val instance = hType.getMethod("create", Context::class.java).invoke(null, appContext)
                ?: run {
                    DiagLog.i(TAG, "climate: Hvac.create returned null")
                    return
                }
            hvac = instance

            val activeCaps = LinkedHashSet<String>()
            for (name in PROBE_CAPABILITIES) {
                if (isSupported(name)) activeCaps.add(name)
            }
            supported = activeCaps
            maxFanLevel = runCatching {
                hType.getMethod("getMaxBlowingLevel").invoke(instance) as? Int
            }.getOrNull()

            DiagLog.i(
                TAG,
                "climate: connected maxFan=${maxFanLevel ?: "?"} aqs=${aType != null} " +
                    "caps=${activeCaps.joinToString(",")}",
            )

            val proxy = Proxy.newProxyInstance(
                cbType.classLoader,
                arrayOf(cbType),
            ) { _, method, args ->
                if (!closed) {
                    when (method.name) {
                        "equals" -> false
                        "hashCode" -> System.identityHashCode(this)
                        "toString" -> "XingruiClimateCallback"
                        else -> {
                            handler.post { refresh() }
                            null
                        }
                    }
                } else {
                    null
                }
            }
            callbackProxy = proxy
            runCatching { hType.getMethod("setCallback", cbType).invoke(instance, proxy) }
            refresh()
        } catch (t: Throwable) {
            DiagLog.i(TAG, "climate: AdaptAPI unavailable (${t.javaClass.simpleName})")
        }
    }

    private fun refresh() {
        if (closed) return
        val instance = hvac ?: return
        val stateObj = runCatching {
            hvacType?.getMethod("getHvacState")?.invoke(instance)
        }.getOrNull()
        val airObj = runCatching {
            hvacType?.getMethod("getAQSState")?.invoke(instance)
        }.getOrNull()

        val next = XingruiClimateSnapshot(
            driverTempC = readDouble(stateObj, "getLeftAreaTemperature"),
            passengerTempC = readDouble(stateObj, "getRightAreaTemperature"),
            fanLevel = readInt(stateObj, "getBlowingLevel"),
            maxFanLevel = maxFanLevel,
            acOn = readBoolean(stateObj, "isAcOn"),
            hvacOn = readBoolean(stateObj, "isHvacOn"),
            autoOn = readBoolean(stateObj, "isAirConditionerAutoModeOn"),
            recircOn = readLoopAsRecirc(stateObj),
            syncOn = readBoolean(stateObj, "isDualAreaSeparatelyControllOn")?.let { !it },
            frontDefrost = readBoolean(stateObj, "isFrontDefrosting"),
            rearDefrost = readBoolean(stateObj, "isRearDefrosting"),
            maxAcOn = readBoolean(stateObj, "isAcMax"),
            acEco = readBoolean(stateObj, "isAcEco"),
            aqsOn = readBoolean(airObj, "isAqsOn") ?: readBoolean(stateObj, "isAqsOn"),
            ionOn = readInt(stateObj, "getIonsMode")?.let { it != 0 },
            pmWarningOn = readBoolean(airObj, "isPm25Warning") ?: readBoolean(stateObj, "isPm25Warning"),
            indoorPm25 = readPm25(airObj, "getPM2_5AQI") ?: readPm25(stateObj, "getPM2_5AQI"),
            outdoorPm25 = readPm25(airObj, "getAmbientPM2_5AQI") ?: readPm25(stateObj, "getAmbientPM2_5AQI"),
            supportedCapabilities = supported,
        )
        if (next != latest) {
            latest = next
            onUpdate(next)
        }
    }

    private fun isSupported(constantName: String): Boolean = try {
        val stType = stateType ?: return false
        val hType = hvacType ?: return false
        val instance = hvac ?: return false
        val function = stType.getField(constantName).getInt(null)
        val status = hType.getMethod("isFunctionSupported", Int::class.javaPrimitiveType).invoke(instance, function)
        status is Enum<*> && status.name == "active"
    } catch (_: Throwable) {
        false
    }

    private fun readBoolean(target: Any?, methodName: String): Boolean? {
        val value = invokeZeroArg(target, methodName) ?: return null
        return when (value) {
            is Boolean -> value
            is Int -> value != 0
            else -> null
        }
    }

    private fun readInt(target: Any?, methodName: String): Int? =
        invokeZeroArg(target, methodName) as? Int

    private fun readDouble(target: Any?, methodName: String): Double? = when (val value = invokeZeroArg(target, methodName)) {
        is Double -> value.takeIf { it > 0.0 && it < 60.0 }
        is Float -> value.toDouble().takeIf { it > 0.0 && it < 60.0 }
        else -> null
    }

    private fun readLoopAsRecirc(target: Any?): Boolean? = when (val value = invokeZeroArg(target, "getLoopMode")) {
        is Enum<*> -> value.name.contains("INNER", ignoreCase = true) || value.name.contains("RECIRC", ignoreCase = true)
        is Boolean -> value
        is Int -> value == 1
        else -> null
    }

    private fun readPm25(target: Any?, vararg methodNames: String): Int? {
        for (name in methodNames) {
            val value = invokeZeroArg(target, name)
            if (value is Int && value in 0..999) return value
        }
        return null
    }

    private fun invokeZeroArg(target: Any?, methodName: String): Any? {
        if (target == null) return null
        val method: Method = runCatching { target.javaClass.getMethod(methodName) }.getOrNull() ?: return null
        return runCatching { method.invoke(target) }.getOrNull()
    }

    companion object {
        private const val TAG = "DiPlay-Climate"
        private const val SDK = "com.ecarx.xui.adaptapi.hvac."

        private val PROBE_CAPABILITIES = listOf(
            "TYPE_LEFT_TEMPERATURE",
            "TYPE_RIGHT_TEMPERATURE",
            "TYPE_FAN_SPEED",
            "TYPE_AC",
            "TYPE_AIR_CONDITIONER_AUTO",
            "TYPE_DUAL",
            "TYPE_FRONT_DEFROST",
            "TYPE_REAR_DEFROST",
            "TYPE_AC_MAX",
            "TYPE_ECO_SWITCH",
            "TYPE_AQS",
            "TYPE_ION",
            "TYPE_PM25_WARNING",
            "TYPE_INDOOR_PM25",
            "TYPE_AMBIENT_PM25",
            "TYPE_SEAT_HEATER",
        )

        fun open(context: Context, onUpdate: (XingruiClimateSnapshot) -> Unit): XingruiClimateSource {
            val source = XingruiClimateSource(context.applicationContext, onUpdate)
            source.start()
            return source
        }
    }
}

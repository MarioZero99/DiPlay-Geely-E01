package com.shilapi.xcertplay.vehicle

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import com.shilapi.xcertplay.DiagLog
import java.lang.reflect.Modifier
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One-shot reflection probe run once per process on CarPlay launch to discover which Xingrui E01 /
 * ECarX AdaptAPI vehicle telemetry endpoints (`ISensor`, `IDashboard`, `ITcu`, `IEms`) are callable
 * from DiPlay and return live speed / gear / RPM / fuel / mileage values.
 */
object XingruiVehicleTelemetryProbe {
    private const val TAG = "XingruiVehicleProbe"
    private const val CLS_VEHICLE = "com.ecarx.xui.adaptapi.vehicle.Vehicle"

    private val probed = AtomicBoolean(false)

    private data class SensorSpec(val name: String, val id: Int, val isEvent: Boolean)

    private val SENSOR_SPECS = listOf(
        SensorSpec("speed", 1048832, isEvent = false),         // SENSOR_TYPE_CAR_SPEED
        SensorSpec("gear", 2097664, isEvent = true),           // SENSOR_TYPE_GEAR
        SensorSpec("rpm", 1050880, isEvent = false),           // SENSOR_TYPE_RPM
        SensorSpec("fuel", 1050112, isEvent = false),          // SENSOR_TYPE_FUEL_LEVEL
        SensorSpec("odometer", 1050368, isEvent = false),      // SENSOR_TYPE_ODOMETER
        SensorSpec("range", 1050624, isEvent = false),         // SENSOR_TYPE_ENDURANCE_MILEAGE
        SensorSpec("coolant", 1052416, isEvent = false),       // SENSOR_TYPE_ENGINE_COOLANT_TEMPERATURE
        SensorSpec("avgFuel", 4194560, isEvent = false),       // TYPE_AVG_FUEL_CONSUMPTION
        SensorSpec("tripFuel", 4195072, isEvent = false),      // TYPE_AVG_FUEL_CONSUMPTION_ONE_IGNITION
    )

    private val DASHBOARD_METHODS = listOf(
        "getVehicleSpeed",
        "getSpeed",
        "getFuelLevel",
        "getFullFuelLevel",
        "getAverageFuelConsumptionLevel",
        "getInstantaneousFuelConsumptionLevel",
        "getHandBrakeStatus",
        "getAccStatus",
        "getMileageInfo",
    )

    private val EMS_METHODS = listOf(
        "getEngineSpeed",
        "getEngineRunningStatus",
        "getAntifreezeCoolantTemp",
        "getTransmissionTemp",
    )

    /** Runs the probe asynchronously once per process on a Looper-backed background thread. */
    fun probeAsync(context: Context, log: (String) -> Unit = { DiagLog.i(TAG, it) }) {
        if (!probed.compareAndSet(false, true)) return
        val appContext = context.applicationContext ?: context
        val thread = HandlerThread("diplay-vehicle-probe").apply {
            isDaemon = true
            start()
        }
        Handler(thread.looper).post {
            try {
                probeNow(appContext, log)
            } catch (t: Throwable) {
                log("vehicle.probe unexpected error: ${describeError(t)}")
            } finally {
                thread.quitSafely()
            }
        }
    }

    internal fun probeNow(context: Context, log: (String) -> Unit = { DiagLog.i(TAG, it) }) {
        val vehicle = try {
            val vehicleClass = Class.forName(CLS_VEHICLE)
            vehicleClass.getMethod("create", Context::class.java).invoke(null, context)
        } catch (t: Throwable) {
            log("vehicle.probe Vehicle.create failed: ${describeError(t)}")
            return
        }
        if (vehicle == null) {
            log("vehicle.probe Vehicle.create returned null")
            return
        }
        log("vehicle.probe Vehicle.create ok class=${vehicle.javaClass.name}")

        probeSensorManager(vehicle, log)
        probeDashboard(vehicle, log)
        probeTcu(vehicle, log)
        probeEms(vehicle, log)
    }

    private fun probeSensorManager(vehicle: Any, log: (String) -> Unit) {
        val sensor = invokeZeroArg(vehicle, "getSensorManager")
        if (sensor is ProbeError) {
            log("vehicle.probe sensor failed: ${sensor.detail}")
            return
        }
        if (sensor == null) {
            log("vehicle.probe sensor=null")
            return
        }
        val supportMethod = sensor.javaClass.methods.firstOrNull {
            it.name == "isSensorSupported" && it.parameterTypes.size == 1
        }
        val valueMethod = sensor.javaClass.methods.firstOrNull {
            it.name == "getSensorLatestValue" && it.parameterTypes.size == 1
        }
        val eventMethod = sensor.javaClass.methods.firstOrNull {
            it.name == "getSensorEvent" && it.parameterTypes.size == 1
        }
        val entries = SENSOR_SPECS.map { spec ->
            val sup = supportMethod?.let {
                runCatching { it.invoke(sensor, spec.id)?.toString() }.getOrElse { "err:${describeError(it)}" }
            } ?: "noMethod"
            val readMethod = if (spec.isEvent) eventMethod else valueMethod
            val raw = readMethod?.let {
                runCatching { it.invoke(sensor, spec.id)?.toString() }.getOrElse { "err:${describeError(it)}" }
            } ?: "noMethod"
            "${spec.name}(sup=$sup,val=$raw)"
        }
        log("vehicle.probe ISensor[${sensor.javaClass.simpleName}] ${entries.joinToString(" ")}")
    }

    private fun probeDashboard(vehicle: Any, log: (String) -> Unit) {
        val dashboard = invokeZeroArg(vehicle, "getDashboard")
        if (dashboard is ProbeError) {
            log("vehicle.probe dashboard failed: ${dashboard.detail}")
            return
        }
        if (dashboard == null) {
            log("vehicle.probe dashboard=null")
            return
        }
        val results = DASHBOARD_METHODS.mapNotNull { name ->
            val method = dashboard.javaClass.methods.firstOrNull {
                it.name == name && it.parameterTypes.isEmpty()
            } ?: return@mapNotNull null
            val value = runCatching { formatValue(method.invoke(dashboard)) }
                .getOrElse { "err:${describeError(it)}" }
            "$name=$value"
        }
        log("vehicle.probe IDashboard[${dashboard.javaClass.simpleName}] ${results.joinToString(" ")}")
    }

    private fun probeTcu(vehicle: Any, log: (String) -> Unit) {
        val tcu = invokeZeroArg(vehicle, "getTcu")
        if (tcu is ProbeError) {
            log("vehicle.probe tcu failed: ${tcu.detail}")
            return
        }
        if (tcu == null) {
            log("vehicle.probe tcu=null")
            return
        }
        val state = invokeZeroArg(tcu, "getTcuState")
        if (state is ProbeError) {
            log("vehicle.probe ITcu[${tcu.javaClass.simpleName}] getTcuState failed: ${state.detail}")
            return
        }
        if (state == null) {
            log("vehicle.probe ITcu[${tcu.javaClass.simpleName}] state=null")
            return
        }
        val getters = state.javaClass.methods
            .filter {
                it.name.startsWith("get") &&
                    it.name != "getClass" &&
                    it.parameterTypes.isEmpty() &&
                    Modifier.isPublic(it.modifiers)
            }
            .sortedBy { it.name }
            .map { m ->
                val v = runCatching { formatValue(m.invoke(state)) }.getOrElse { "err:${describeError(it)}" }
                "${m.name}=$v"
            }
        log("vehicle.probe ITcu[${state.javaClass.simpleName}] ${getters.joinToString(" ")}")
    }

    private fun probeEms(vehicle: Any, log: (String) -> Unit) {
        val ems = invokeZeroArg(vehicle, "getEngine")
        if (ems is ProbeError) {
            log("vehicle.probe ems failed: ${ems.detail}")
            return
        }
        if (ems == null) {
            log("vehicle.probe ems=null")
            return
        }
        val results = EMS_METHODS.mapNotNull { name ->
            val method = ems.javaClass.methods.firstOrNull {
                it.name == name && it.parameterTypes.isEmpty()
            } ?: return@mapNotNull null
            val value = runCatching { formatValue(method.invoke(ems)) }
                .getOrElse { "err:${describeError(it)}" }
            "$name=$value"
        }
        log("vehicle.probe IEms[${ems.javaClass.simpleName}] ${results.joinToString(" ")}")
    }

    private data class ProbeError(val detail: String)

    private fun invokeZeroArg(target: Any, methodName: String): Any? = try {
        val method = target.javaClass.methods.firstOrNull {
            it.name == methodName && it.parameterTypes.isEmpty()
        } ?: return ProbeError("noMethod:$methodName")
        method.invoke(target)
    } catch (t: Throwable) {
        ProbeError(describeError(t))
    }

    private fun formatValue(value: Any?): String {
        if (value == null) return "null"
        if (value is Number || value is Boolean || value is String || value is Enum<*>) {
            return value.toString()
        }
        // For small value objects like IMileageInfo, dump zero-arg getters concisely.
        val getters = value.javaClass.methods
            .filter {
                it.name.startsWith("get") &&
                    it.name != "getClass" &&
                    it.parameterTypes.isEmpty() &&
                    Modifier.isPublic(it.modifiers)
            }
            .sortedBy { it.name }
            .take(6)
        if (getters.isEmpty()) return value.toString()
        val parts = getters.map { m ->
            val v = runCatching { m.invoke(value)?.toString() ?: "null" }.getOrElse { "err" }
            "${m.name.removePrefix("get")}=$v"
        }
        return "{${parts.joinToString(",")}}"
    }

    private fun describeError(t: Throwable): String {
        val root = (t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t
        return "${root.javaClass.simpleName}:${root.message ?: ""}"
    }
}

package com.shilapi.xcertplay.network

import android.content.Context
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiManager
import android.os.SystemClock
import com.shilapi.xcertplay.DiagLog
import com.shilapi.xcertplay.system.RootShellBridge
import java.lang.reflect.Method
import kotlin.math.min

/** WifiManager hotspot states used by this firmware. Only [WIFI_AP_STATE_DISABLED] is fully off. */
internal const val WIFI_AP_STATE_DISABLING = 10
internal const val WIFI_AP_STATE_DISABLED = 11
internal const val WIFI_AP_STATE_ENABLING = 12
internal const val WIFI_AP_STATE_ENABLED = 13

/** WifiManager station states used by Android. Only [WIFI_STATE_DISABLED] is fully off. */
internal const val WIFI_STATE_DISABLING = 0
internal const val WIFI_STATE_DISABLED = 1
internal const val WIFI_STATE_ENABLING = 2
internal const val WIFI_STATE_ENABLED = 3

/** How long the native station call is polled before root is asked. The rest of the action budget remains. */
internal const val NATIVE_STATION_POLL_MILLIS = 800L

internal enum class ApPhase {
    ON,
    OFF,
    TRANSITION,
    UNKNOWN,
}

internal enum class StationPhase {
    ON,
    OFF,
    TRANSITION,
    UNKNOWN,
}

/**
 * Collapses the firmware's hotspot state into something a single-radio switch can wait on.
 *
 * Enabling and disabling are not done. An unreadable state is not "off": the station side must
 * not start while the access point might still hold the radio.
 */
internal fun classifyApPhase(apState: Int?, legacyEnabled: Boolean?): ApPhase = when {
    apState == WIFI_AP_STATE_ENABLED -> ApPhase.ON
    apState == WIFI_AP_STATE_DISABLED -> ApPhase.OFF
    apState == WIFI_AP_STATE_ENABLING || apState == WIFI_AP_STATE_DISABLING -> ApPhase.TRANSITION
    apState != null -> ApPhase.TRANSITION
    legacyEnabled == true -> ApPhase.ON
    legacyEnabled == false -> ApPhase.OFF
    else -> ApPhase.UNKNOWN
}

/**
 * Collapses the firmware's Wi-Fi client (station) state.
 *
 * When turning Wi-Fi off, disabling (0) is a transition state; only disabled (1) has released the radio.
 */
internal fun classifyStationPhase(state: Int?, isWifiEnabled: Boolean?): StationPhase = when {
    state == WIFI_STATE_ENABLED -> StationPhase.ON
    state == WIFI_STATE_DISABLED -> StationPhase.OFF
    state == WIFI_STATE_ENABLING || state == WIFI_STATE_DISABLING -> StationPhase.TRANSITION
    state != null -> StationPhase.TRANSITION
    isWifiEnabled == true -> StationPhase.ON
    isWifiEnabled == false -> StationPhase.OFF
    else -> StationPhase.UNKNOWN
}

/**
 * Whether an attempt may turn station mode off first.
 *
 * The auto-hotspot switch and an explicit connect may spend it. A switch nobody asked for must
 * not: the driver's Wi-Fi, and on this head unit their ADB over it, would go with it.
 */
internal fun mayReleaseStationMode(spendDriverWifi: Boolean, stationEnabled: Boolean): Boolean =
    spendDriverWifi && stationEnabled

/**
 * Native poll, then whatever is left of [timeoutMillis] for the root command and its confirmation.
 *
 * The native wait must stay shorter than the action budget. Giving it the whole budget leaves the
 * root confirmation with nothing to wait on.
 */
internal fun stationPollSplit(timeoutMillis: Long): Pair<Long, Long> {
    val native = min(NATIVE_STATION_POLL_MILLIS, timeoutMillis.coerceAtLeast(0))
    return native to (timeoutMillis - native).coerceAtLeast(0)
}

/**
 * How an access-point request uses its budget.
 *
 * A native call that returned true keeps the whole budget and is not asked again through root.
 * A refusal goes to root at once, then still waits out the same budget: the native call can
 * finish after the root command has already failed.
 */
internal data class ApWait(val escalateToRoot: Boolean, val waitMillis: Long)

internal fun apWaitPlan(nativeAccepted: Boolean, timeoutMillis: Long): ApWait =
    ApWait(escalateToRoot = !nativeAccepted, waitMillis = timeoutMillis)

/**
 * What [CarHotspotController.releaseForStationMode] tells the connect path.
 *
 * An accepted request that has not been confirmed yet is not a refusal. The attach that follows
 * is what finds out whether the radio was free. A confirmed-off hotspot is success either way.
 */
internal fun sessionReleaseResult(callAccepted: Boolean, confirmedOff: Boolean, timeoutMillis: Long): String? =
    if (confirmedOff) {
        null
    } else {
        "the car did not report hotspot disabled within ${timeoutMillis}ms"
    }

/**
 * Turns the hotspot on only after station mode is confirmed off.
 *
 * [releaseStationMode] returns false when station mode is still on. The access point is not asked
 * in that case: on this radio the two cannot run together.
 *
 * Station mode is intentionally left off even when the hotspot fails to come up, preventing radio
 * oscillation and driver collision on single-PHY chips like MT6735. Switching to EXISTING_WIFI mode
 * explicitly re-enables station mode.
 */
internal fun enableHotspot(
    spendStation: Boolean,
    releaseStationMode: () -> Boolean,
    enable: () -> HotspotStartResult,
): HotspotStartResult {
    if (spendStation) {
        val released = releaseStationMode()
        if (!released) return HotspotStartResult.RADIO_BUSY
    }
    return enable()
}

/**
 * Why the switch did not finish. The driver is shown [reason], so a firmware that gates the
 * permission is reported differently from a car that simply would not start its hotspot.
 */
enum class HotspotStartResult(val reason: String) {
    READY("the hotspot is on"),
    NO_WIFI_SERVICE("there is no Wi-Fi service"),
    UNSUPPORTED("this firmware does not expose the hotspot API"),
    PERMISSION_REQUIRED("the firmware does not give DiPlay permission to switch it on"),
    FAILED("the car refused the request"),
    RADIO_BUSY("the car's Wi-Fi is still on, so the hotspot could not start"),
    TIMED_OUT("the car did not report the hotspot on in time"),
}

/**
 * Switches the head unit's own Wi-Fi hotspot and station radio on and off.
 *
 * Station and access-point changes each get their own budget. Station mode is confirmed off
 * before the access point is asked, because this radio cannot hold both. Native calls go first.
 * Root is only the fallback when that call is refused, and a slow native success is left to
 * finish inside the caller's budget.
 */
class CarHotspotController(context: Context) {
    private val appContext: Context = context.applicationContext ?: context
    private val wifi = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager

    private val setApEnabled: Method? = wifi?.let {
        runCatching {
            WifiManager::class.java.getMethod(
                "setWifiApEnabled",
                WifiConfiguration::class.java,
                Boolean::class.javaPrimitiveType,
            )
        }.getOrNull()
    }

    /** Whether Wi-Fi Station (client) mode is currently active. */
    fun isStationEnabled(): Boolean = isStationFullyOn()

    fun isStationFullyOn(): Boolean = readStationPhase() == StationPhase.ON

    fun isStationFullyOff(): Boolean = readStationPhase() == StationPhase.OFF

    fun isHotspotFullyOn(): Boolean = readApPhase() == ApPhase.ON

    fun isHotspotFullyOff(): Boolean = readApPhase() == ApPhase.OFF

    /**
     * Ensures Wi-Fi station mode is disabled, freeing the shared radio for SoftAP.
     *
     * The native call is polled for at most 800ms. Root `svc wifi disable` then uses the rest of
     * [timeoutMillis]. Returns false when station mode is still on at the deadline.
     */
    fun ensureStationDisabled(
        timeoutMillis: Long = STATION_OP_TIMEOUT_MILLIS,
        stillCurrent: () -> Boolean = { true },
    ): Boolean = ensureStation(enabled = false, timeoutMillis = timeoutMillis, stillCurrent = stillCurrent)

    /**
     * Ensures Wi-Fi station mode is enabled.
     *
     * Same split as [ensureStationDisabled]: a short native poll, then root `svc wifi enable`
     * inside the same deadline.
     */
    fun ensureStationEnabled(
        timeoutMillis: Long = STATION_OP_TIMEOUT_MILLIS,
        stillCurrent: () -> Boolean = { true },
    ): Boolean = ensureStation(enabled = true, timeoutMillis = timeoutMillis, stillCurrent = stillCurrent)

    /**
     * Turns the hotspot on when it is off and waits for the firmware to report it enabled.
     *
     * [timeoutMillis] is the access-point budget only. Turning station mode off, when [spendDriverWifi]
     * allows it, has its own two seconds and is not subtracted from this budget. The driver's Wi-Fi
     * is put back when station mode was spent and the hotspot still did not come on.
     */
    fun ensureEnabled(
        timeoutMillis: Long = DEFAULT_OP_TIMEOUT_MILLIS,
        spendDriverWifi: Boolean = true,
        stillCurrent: () -> Boolean = { true },
        prefer5g: Boolean = true,
    ): HotspotStartResult {
        require(timeoutMillis > 0) { "timeoutMillis must be positive" }
        if (!stillCurrent()) return HotspotStartResult.TIMED_OUT
        wifi ?: return HotspotStartResult.NO_WIFI_SERVICE
        if (setApEnabled == null && !RootShellBridge.isAvailable()) return HotspotStartResult.UNSUPPORTED

        if (isHotspotFullyOn()) {
            if (RootShellBridge.isAvailable()) {
                maybeAlignRunningHotspotBand(prefer5g, timeoutMillis, stillCurrent)
            }
            return if (isHotspotFullyOn()) HotspotStartResult.READY else HotspotStartResult.TIMED_OUT
        }

        if (prefer5g && RootShellBridge.isAvailable()) {
            return enableHotspotWith5g(timeoutMillis, spendDriverWifi, stillCurrent)
        }

        if (!prefer5g && RootShellBridge.isAvailable()) {
            restoreOriginalChannelIfSaved()
        }

        return enableHotspot(
            spendStation = mayReleaseStationMode(spendDriverWifi, !isStationFullyOff()),
            releaseStationMode = {
                ensureStationDisabled(STATION_OP_TIMEOUT_MILLIS, stillCurrent) && isStationFullyOff()
            },
        ) { enableAccessPointUntil(timeoutMillis, stillCurrent) }
    }

    private fun enableHotspotWith5g(
        timeoutMillis: Long,
        spendDriverWifi: Boolean,
        stillCurrent: () -> Boolean,
    ): HotspotStartResult {
        val bootKey = readBootKey()
        val prefs = appContext.getSharedPreferences(PREFS_5G, Context.MODE_PRIVATE)
        val fusedBoot = prefs.getString(KEY_FUSED_BOOT, "").orEmpty()
        if (!Hotspot5gPolicy.mayApply5gBeforeStart(true, bootKey, fusedBoot, switching5g.get()) ||
            (bootKey.isEmpty() && fusedThisProcess)
        ) {
            return enableHotspotDefault(timeoutMillis, spendDriverWifi, stillCurrent)
        }
        if (!switching5g.compareAndSet(false, true)) {
            return enableHotspotDefault(timeoutMillis, spendDriverWifi, stillCurrent)
        }
        publishBandSnapshot(HotspotBandSnapshot(HotspotBandPhase.SWITCHING))
        val apTimeout = maxOf(timeoutMillis, AP_5G_OP_TIMEOUT_MILLIS)
        return try {
            saveOriginalChannelIfUnset()
            val stationOk = if (mayReleaseStationMode(spendDriverWifi, !isStationFullyOff())) {
                ensureStationDisabled(STATION_OP_TIMEOUT_MILLIS, stillCurrent) && isStationFullyOff()
            } else {
                true
            }
            if (!stationOk) return HotspotStartResult.RADIO_BUSY

            var channelModified = false
            for (channel in Hotspot5gPolicy.TARGET_5G_CHANNELS) {
                if (!stillCurrent()) {
                    if (channelModified) restoreOriginalChannelIfSaved()
                    return HotspotStartResult.TIMED_OUT
                }
                DiagLog.i(TAG, "5GHz hotspot attempt channel=$channel timeoutMs=$apTimeout")
                if (!RootShellBridge.execute("/system/bin/setprop ${Hotspot5gPolicy.PROP_TETHERING_CHANNEL} $channel")) {
                    DiagLog.w(TAG, "5GHz setprop failed for channel=$channel; aborting 5GHz attempts")
                    break
                }
                channelModified = true
                val result = enableAccessPointUntil(apTimeout, stillCurrent)
                if (result == HotspotStartResult.READY) {
                    val config = readHostapdConfig()
                    val band = config.band
                    if (band == HostapdBand.BAND_5G) {
                        DiagLog.i(TAG, "5GHz hotspot active per hostapd.conf (channel=${config.channel ?: channel}); iAP2 0x5703 still reports 0")
                        return HotspotStartResult.READY
                    }
                    DiagLog.w(TAG, "5GHz hotspot channel=$channel ended with band=$band hostapdChannel=${config.channel}")
                    if (band == HostapdBand.BAND_UNKNOWN) {
                        // Do not tear down a working hotspot when hostapd.conf cannot be read.
                        return HotspotStartResult.READY
                    }
                    val releaseErr = releaseForStationMode(apTimeout, stillCurrent)
                    if (releaseErr != null && !isHotspotFullyOff()) {
                        DiagLog.w(TAG, "5GHz retry could not disable running AP ($releaseErr); stopping attempts")
                        break
                    }
                } else {
                    val phase = readApPhase()
                    val config = readHostapdConfig()
                    DiagLog.w(
                        TAG,
                        "5GHz hotspot channel=$channel did not reach READY: result=$result apPhase=$phase hostapdBand=${config.band} hostapdChannel=${config.channel}",
                    )
                    if (!isHotspotFullyOff()) {
                        // Clean up any half-up/late-up AP before trying the next channel or falling back.
                        val releaseErr = releaseForStationMode(apTimeout, stillCurrent)
                        if (releaseErr != null && !isHotspotFullyOff()) {
                            DiagLog.w(TAG, "5GHz cleanup could not disable AP ($releaseErr); stopping attempts")
                            break
                        }
                    }
                }
            }

            if (!stillCurrent()) {
                if (channelModified) restoreOriginalChannelIfSaved()
                return HotspotStartResult.TIMED_OUT
            }

            // Both 149 and 161 failed to produce a confirmed 5GHz AP: fuse for this boot and restore 2.4GHz.
            fuse5gForBoot(bootKey)
            restoreOriginalChannelIfSaved()
            DiagLog.w(TAG, "5GHz hotspot fused for this boot; falling back to 2.4GHz")
            if (isHotspotFullyOn()) HotspotStartResult.READY else enableAccessPointUntil(apTimeout, stillCurrent)
        } finally {
            switching5g.set(false)
            refreshBandSnapshot()
        }
    }

    private fun maybeAlignRunningHotspotBand(
        prefer5g: Boolean,
        timeoutMillis: Long,
        stillCurrent: () -> Boolean,
    ) {
        val bootKey = readBootKey()
        val prefs = appContext.getSharedPreferences(PREFS_5G, Context.MODE_PRIVATE)
        val fusedBoot = prefs.getString(KEY_FUSED_BOOT, "").orEmpty()
        val forcedBoot = prefs.getString(KEY_FORCED_SWITCH_BOOT, "").orEmpty()
        val currentBand = readHostapdBand()
        if (!prefer5g) {
            if (currentBand == HostapdBand.BAND_5G && prefs.getBoolean(KEY_ORIG_CHANNEL_SAVED, false)) {
                if (!switching5g.compareAndSet(false, true)) return
                publishBandSnapshot(HotspotBandSnapshot(HotspotBandPhase.SWITCHING))
                try {
                    DiagLog.i(TAG, "5GHz preference disabled; restoring original 2.4GHz hotspot channel")
                    val releaseErr = releaseForStationMode(timeoutMillis, stillCurrent)
                    if (releaseErr != null && !isHotspotFullyOff()) {
                        DiagLog.w(TAG, "Could not disable 5GHz AP for 2.4GHz restore: $releaseErr")
                        return
                    }
                    restoreOriginalChannelIfSaved()
                    enableAccessPointUntil(timeoutMillis, stillCurrent)
                } finally {
                    switching5g.set(false)
                    refreshBandSnapshot()
                }
            }
            return
        }
        if (bootKey.isEmpty() && (fusedThisProcess || forcedSwitchThisProcess)) return
        if (!Hotspot5gPolicy.mayForceSwitchFrom24g(true, currentBand, bootKey, fusedBoot, forcedBoot, switching5g.get())) {
            return
        }
        if (!switching5g.compareAndSet(false, true)) return
        publishBandSnapshot(HotspotBandSnapshot(HotspotBandPhase.SWITCHING))
        val apTimeout = maxOf(timeoutMillis, AP_5G_OP_TIMEOUT_MILLIS)
        try {
            saveOriginalChannelIfUnset()
            forcedSwitchThisProcess = true
            if (bootKey.isNotEmpty()) {
                prefs.edit().putString(KEY_FORCED_SWITCH_BOOT, bootKey).apply()
            }
            DiagLog.i(TAG, "Running hotspot is 2.4GHz; performing one-shot switch to 5GHz (timeoutMs=$apTimeout)")
            val initialReleaseErr = releaseForStationMode(apTimeout, stillCurrent)
            if (initialReleaseErr != null && !isHotspotFullyOff()) {
                DiagLog.w(TAG, "Skipping 5GHz forced switch: could not disable 2.4GHz AP ($initialReleaseErr)")
                return
            }
            if (!stillCurrent()) return
            var channelModified = false
            for (channel in Hotspot5gPolicy.TARGET_5G_CHANNELS) {
                if (!stillCurrent()) {
                    if (channelModified) restoreOriginalChannelIfSaved()
                    return
                }
                DiagLog.i(TAG, "5GHz hotspot forced switch attempt channel=$channel")
                if (!RootShellBridge.execute("/system/bin/setprop ${Hotspot5gPolicy.PROP_TETHERING_CHANNEL} $channel")) {
                    DiagLog.w(TAG, "5GHz forced switch setprop failed for channel=$channel; aborting")
                    break
                }
                channelModified = true
                val result = enableAccessPointUntil(apTimeout, stillCurrent)
                if (result == HotspotStartResult.READY) {
                    val config = readHostapdConfig()
                    val band = config.band
                    if (band == HostapdBand.BAND_5G || band == HostapdBand.BAND_UNKNOWN) {
                        DiagLog.i(TAG, "5GHz forced switch finished with band=$band (channel=${config.channel ?: channel})")
                        return
                    }
                    DiagLog.w(TAG, "5GHz forced switch channel=$channel ended with band=$band hostapdChannel=${config.channel}")
                    val releaseErr = releaseForStationMode(apTimeout, stillCurrent)
                    if (releaseErr != null && !isHotspotFullyOff()) {
                        DiagLog.w(TAG, "5GHz forced switch retry could not disable AP ($releaseErr); stopping")
                        break
                    }
                } else {
                    val phase = readApPhase()
                    val config = readHostapdConfig()
                    DiagLog.w(
                        TAG,
                        "5GHz forced switch channel=$channel did not reach READY: result=$result apPhase=$phase hostapdBand=${config.band} hostapdChannel=${config.channel}",
                    )
                    if (!isHotspotFullyOff()) {
                        val releaseErr = releaseForStationMode(apTimeout, stillCurrent)
                        if (releaseErr != null && !isHotspotFullyOff()) {
                            DiagLog.w(TAG, "5GHz forced switch cleanup could not disable AP ($releaseErr); stopping")
                            break
                        }
                    }
                }
            }
            if (!stillCurrent()) {
                if (channelModified) restoreOriginalChannelIfSaved()
                return
            }
            fuse5gForBoot(bootKey)
            restoreOriginalChannelIfSaved()
            DiagLog.w(TAG, "5GHz forced switch failed; fused for this boot and restoring 2.4GHz")
            if (!isHotspotFullyOn()) {
                enableAccessPointUntil(apTimeout, stillCurrent)
            }
        } finally {
            switching5g.set(false)
            refreshBandSnapshot()
        }
    }

    private fun enableHotspotDefault(
        timeoutMillis: Long,
        spendDriverWifi: Boolean,
        stillCurrent: () -> Boolean,
    ): HotspotStartResult = enableHotspot(
        spendStation = mayReleaseStationMode(spendDriverWifi, !isStationFullyOff()),
        releaseStationMode = {
            ensureStationDisabled(STATION_OP_TIMEOUT_MILLIS, stillCurrent) && isStationFullyOff()
        },
    ) { enableAccessPointUntil(timeoutMillis, stillCurrent) }

    /**
     * Reads current hotspot band configuration off the main thread, caches it in [lastBandSnapshot],
     * and notifies registered UI listeners when changed.
     */
    fun refreshBandSnapshot(): HotspotBandSnapshot {
        val switching = switching5g.get()
        if (switching) {
            return HotspotBandSnapshot(HotspotBandPhase.SWITCHING).also(::publishBandSnapshot)
        }
        val on = isHotspotFullyOn()
        if (!on) {
            return HotspotBandSnapshot(HotspotBandPhase.OFF).also(::publishBandSnapshot)
        }
        val config = if (RootShellBridge.isAvailable()) {
            readHostapdConfig()
        } else {
            HostapdConfig(HostapdBand.BAND_UNKNOWN, null)
        }
        return Hotspot5gPolicy.classifyBandSnapshot(
            hotspotOn = true,
            switching = false,
            fusedForBoot = isFusedForCurrentBoot(),
            config = config,
        ).also(::publishBandSnapshot)
    }

    private fun isFusedForCurrentBoot(): Boolean {
        val bootKey = readBootKey()
        if (bootKey.isEmpty()) return fusedThisProcess
        val fusedBoot = appContext.getSharedPreferences(PREFS_5G, Context.MODE_PRIVATE)
            .getString(KEY_FUSED_BOOT, "").orEmpty()
        return fusedBoot == bootKey
    }

    private fun readHostapdConfig(): HostapdConfig {
        val (rc, body) = RootShellBridge.executeWithOutput("cat ${Hotspot5gPolicy.HOSTAPD_CONF_PATH}")
        if (rc != 0) return HostapdConfig(HostapdBand.BAND_UNKNOWN, null)
        return Hotspot5gPolicy.parseHostapdConfig(body)
    }

    private fun readHostapdBand(): HostapdBand = readHostapdConfig().band

    private fun saveOriginalChannelIfUnset() {
        val prefs = appContext.getSharedPreferences(PREFS_5G, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_ORIG_CHANNEL_SAVED, false)) return
        val (rc, body) = RootShellBridge.executeWithOutput("/system/bin/getprop ${Hotspot5gPolicy.PROP_TETHERING_CHANNEL}")
        val value = if (rc == 0) body.trim() else ""
        prefs.edit()
            .putBoolean(KEY_ORIG_CHANNEL_SAVED, true)
            .putString(KEY_ORIG_CHANNEL, value)
            .apply()
    }

    private fun restoreOriginalChannelIfSaved() {
        val prefs = appContext.getSharedPreferences(PREFS_5G, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_ORIG_CHANNEL_SAVED, false)) return
        val restore = Hotspot5gPolicy.restoreChannelValue(prefs.getString(KEY_ORIG_CHANNEL, ""))
        DiagLog.i(TAG, "Restoring ${Hotspot5gPolicy.PROP_TETHERING_CHANNEL}=$restore")
        val ok = RootShellBridge.execute("/system/bin/setprop ${Hotspot5gPolicy.PROP_TETHERING_CHANNEL} $restore")
        if (ok) {
            prefs.edit().remove(KEY_ORIG_CHANNEL_SAVED).remove(KEY_ORIG_CHANNEL).apply()
        } else {
            DiagLog.w(TAG, "Failed to restore ${Hotspot5gPolicy.PROP_TETHERING_CHANNEL}=$restore; keeping saved original")
        }
    }

    private fun fuse5gForBoot(bootKey: String) {
        fusedThisProcess = true
        if (bootKey.isNotEmpty()) {
            appContext.getSharedPreferences(PREFS_5G, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_FUSED_BOOT, bootKey)
                .apply()
        }
    }

    private fun readBootKey(): String = try {
        java.io.File("/proc/sys/kernel/random/boot_id").readText().trim()
    } catch (_: Throwable) {
        ""
    }

    /**
     * Whether this build can switch the car's own hotspot off.
     *
     * Root counts: a firmware that hides [setWifiApEnabled] on [WifiManager] can still expose it
     * to a uid 0 process. [releaseForStationMode] tries that path.
     */
    fun canReleaseHotspot(): Boolean = wifi != null && (setApEnabled != null || RootShellBridge.isAvailable())

    /**
     * Switches the car's own hotspot off.
     *
     * A call the firmware accepted is not a refusal when the new state has not been confirmed yet:
     * the connect path carries on, and the reconciler checks [isHotspotFullyOff] itself before it
     * turns station mode on. State 10 and 12 are still in progress and are waited out.
     * An unreadable state is left alone.
     *
     * @return why the request was refused, or null when it was not.
     */
    fun releaseForStationMode(
        timeoutMillis: Long = DEFAULT_OP_TIMEOUT_MILLIS,
        stillCurrent: () -> Boolean = { true },
    ): String? {
        if (!stillCurrent()) return null
        when (readApPhase()) {
            ApPhase.OFF, ApPhase.UNKNOWN -> return null
            ApPhase.ON, ApPhase.TRANSITION -> Unit
        }
        val manager = wifi ?: return "there is no Wi-Fi service"
        val deadline = SystemClock.elapsedRealtime() + timeoutMillis

        // 1. Native reflection
        val method = setApEnabled
        if (method != null) {
            val native = try {
                method.invoke(manager, null, false) as Boolean
            } catch (_: Throwable) {
                false
            }
            if (native && awaitPhase(ApPhase.OFF, deadline, stillCurrent)) {
                return null
            }
        }

        // 2. Root service call
        if (stillCurrent() && RootShellBridge.isAvailable()) {
            val code = RootShellBridge.getWifiApTransactionCode()
            if (code != null) {
                DiagLog.i(TAG, "Trying root service call wifi $code to disable hotspot")
                RootShellBridge.execute(RootShellBridge.hotspotServiceCallCommand(code, enable = false))
                if (awaitPhase(ApPhase.OFF, deadline, stillCurrent)) {
                    return null
                }
            } else {
                DiagLog.w(TAG, "Cannot resolve WiFi AP transaction code for service call disable")
            }
        }

        if (!stillCurrent()) return null
        val confirmed = isHotspotFullyOff()
        return if (confirmed) null else "the car did not report hotspot disabled within ${timeoutMillis}ms"
    }

    private fun ensureStation(enabled: Boolean, timeoutMillis: Long, stillCurrent: () -> Boolean): Boolean {
        if (!stillCurrent()) return false
        val already = if (enabled) isStationFullyOn() else isStationFullyOff()
        if (already) return true
        val manager = wifi ?: return false
        val start = SystemClock.elapsedRealtime()
        val deadline = start + timeoutMillis
        val (nativeMillis, _) = stationPollSplit(timeoutMillis)
        manager.isWifiEnabled = enabled
        if (awaitStation(enabled, start + nativeMillis, stillCurrent)) return true
        if (!stillCurrent()) return false
        if (RootShellBridge.isAvailable()) {
            val command = RootShellBridge.wifiServiceCommand(enabled)
            DiagLog.i(TAG, "Native station ${if (enabled) "enable" else "disable"} unconfirmed, trying root")
            RootShellBridge.execute(command)
        }
        if (!stillCurrent()) return false
        return awaitStation(enabled, deadline, stillCurrent)
    }

    private fun enableAccessPointUntil(timeoutMillis: Long, stillCurrent: () -> Boolean): HotspotStartResult {
        val manager = wifi ?: return HotspotStartResult.NO_WIFI_SERVICE
        val start = SystemClock.elapsedRealtime()
        val deadline = start + timeoutMillis

        // 1. Native reflection
        val native = setApEnabled?.let { enableAccessPoint(it, manager) }
        if (native == true && awaitPhase(ApPhase.ON, deadline, stillCurrent)) {
            return HotspotStartResult.READY
        }

        // 2. Root service call
        if (stillCurrent() && RootShellBridge.isAvailable()) {
            val code = RootShellBridge.getWifiApTransactionCode()
            if (code != null) {
                DiagLog.i(TAG, "Trying root service call wifi $code to enable hotspot")
                RootShellBridge.execute(RootShellBridge.hotspotServiceCallCommand(code, enable = true))
                if (awaitPhase(ApPhase.ON, deadline, stillCurrent)) {
                    return HotspotStartResult.READY
                }
            } else {
                DiagLog.w(TAG, "Cannot resolve WiFi AP transaction code for service call enable")
            }
        }

        if (!stillCurrent()) return HotspotStartResult.TIMED_OUT
        return when {
            isHotspotFullyOn() -> HotspotStartResult.READY
            native == null && !RootShellBridge.isAvailable() -> HotspotStartResult.PERMISSION_REQUIRED
            else -> HotspotStartResult.TIMED_OUT
        }
    }

    /**
     * Passes a null configuration on purpose: it keeps whatever the car already has, where building
     * one would rewrite the head unit's own hotspot settings behind the driver's back.
     */
    private fun enableAccessPoint(setAp: Method, wifi: WifiManager): Boolean? = try {
        setAp.invoke(wifi, null, true) as Boolean
    } catch (error: ReflectiveOperationException) {
        deniedOrFailed(error)
    } catch (error: SecurityException) {
        deniedOrFailed(error)
    } catch (error: RuntimeException) {
        deniedOrFailed(error)
    }

    private fun deniedOrFailed(error: Exception): Boolean? {
        val denied = deniedByFirmware(error)
        DiagLog.w(
            TAG,
            if (denied) "the firmware refused the hotspot permission"
            else "the hotspot API rejected the call",
            error,
        )
        return if (denied) null else false
    }

    private fun deniedByFirmware(error: Exception): Boolean =
        error is SecurityException || error.cause is SecurityException

    private fun readApPhase(): ApPhase {
        val manager = wifi ?: return ApPhase.UNKNOWN
        val state = runCatching {
            WifiManager::class.java.getMethod("getWifiApState").invoke(manager) as Int
        }.getOrNull()
        val legacy = if (state != null) {
            null
        } else {
            runCatching {
                WifiManager::class.java.getMethod("isWifiApEnabled").invoke(manager) as Boolean
            }.getOrNull()
        }
        return classifyApPhase(state, legacy)
    }

    private fun readStationPhase(): StationPhase {
        val manager = wifi ?: return StationPhase.UNKNOWN
        val state = runCatching { manager.wifiState }.getOrNull()
        val legacy = if (state != null) null else runCatching { manager.isWifiEnabled }.getOrNull()
        return classifyStationPhase(state, legacy)
    }

    private fun awaitPhase(wanted: ApPhase, deadline: Long, stillCurrent: () -> Boolean): Boolean {
        while (stillCurrent()) {
            if (readApPhase() == wanted) return true
            val now = SystemClock.elapsedRealtime()
            if (now >= deadline) return false
            SystemClock.sleep(min(STATE_POLL_MILLIS, deadline - now))
        }
        return false
    }

    private fun awaitStation(expected: Boolean, deadline: Long, stillCurrent: () -> Boolean): Boolean {
        val wanted = if (expected) StationPhase.ON else StationPhase.OFF
        while (stillCurrent()) {
            if (readStationPhase() == wanted) return true
            val now = SystemClock.elapsedRealtime()
            if (now >= deadline) return false
            SystemClock.sleep(min(STATE_POLL_MILLIS, deadline - now))
        }
        return false
    }

    companion object {
        private const val TAG = "DiPlay-CarHotspot"
        const val DEFAULT_OP_TIMEOUT_MILLIS = 2000L
        const val AP_5G_OP_TIMEOUT_MILLIS = 6000L
        const val STATION_OP_TIMEOUT_MILLIS = 2000L
        const val STATE_POLL_MILLIS = 100L
        private const val PREFS_5G = "diplay_hotspot_5g"
        private const val KEY_ORIG_CHANNEL = "hotspot_orig_channel"
        private const val KEY_ORIG_CHANNEL_SAVED = "hotspot_orig_channel_saved"
        private const val KEY_FUSED_BOOT = "hotspot_5g_fused_boot_id"
        private const val KEY_FORCED_SWITCH_BOOT = "hotspot_5g_forced_switch_boot_id"

        internal val switching5g = java.util.concurrent.atomic.AtomicBoolean(false)
        @Volatile internal var fusedThisProcess = false
        @Volatile internal var forcedSwitchThisProcess = false
        @Volatile var lastBandSnapshot: HotspotBandSnapshot = HotspotBandSnapshot(HotspotBandPhase.UNKNOWN)
            private set
        private val bandListeners = java.util.concurrent.CopyOnWriteArraySet<(HotspotBandSnapshot) -> Unit>()

        fun addBandListener(listener: (HotspotBandSnapshot) -> Unit) {
            bandListeners.add(listener)
        }

        fun removeBandListener(listener: (HotspotBandSnapshot) -> Unit) {
            bandListeners.remove(listener)
        }

        fun isSwitching5g(): Boolean = switching5g.get()

        fun reconcileBandSnapshot(cached: HotspotBandSnapshot?, hotspotOn: Boolean?): HotspotBandSnapshot =
            Hotspot5gPolicy.reconcileCachedSnapshot(cached, hotspotOn, switching5g.get())

        private fun publishBandSnapshot(snapshot: HotspotBandSnapshot) {
            val previous = lastBandSnapshot
            lastBandSnapshot = snapshot
            if (previous != snapshot) {
                bandListeners.forEach { listener -> runCatching { listener(snapshot) } }
            }
        }
    }
}

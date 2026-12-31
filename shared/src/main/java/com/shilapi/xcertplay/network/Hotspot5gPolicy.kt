package com.shilapi.xcertplay.network

/** Tri-state result of parsing `/data/misc/wifi/hostapd.conf`. */
internal enum class HostapdBand {
    BAND_5G,
    BAND_24G,
    BAND_UNKNOWN,
}

/** Parsed band and channel from `/data/misc/wifi/hostapd.conf`. */
internal data class HostapdConfig(
    val band: HostapdBand,
    val channel: Int?,
)

/**
 * UI-safe hotspot band phase for the home screen badge.
 *
 * `BAND_5G` and `BAND_24G*` reflect `/data/misc/wifi/hostapd.conf` as written by `netd`,
 * not a driver-confirmed RF frequency.
 */
enum class HotspotBandPhase {
    OFF,
    SWITCHING,
    BAND_5G,
    BAND_24G,
    BAND_24G_FUSED,
    UNKNOWN,
}

/** Immutable snapshot published by [CarHotspotController] to UI listeners. */
data class HotspotBandSnapshot(
    val phase: HotspotBandPhase,
    val channel: Int? = null,
)

/**
 * Pure policy helpers for experimental 5GHz SoftAP switching on head units where
 * `netd`'s `SoftapController::setSoftap` honors `wifi.tethering.channel`.
 *
 * `hostapd.conf` only reflects what `netd` requested, never what the driver actually chose;
 * callers must keep reporting channel `0` in iAP2 `0x5703` unless driver frequency and config match.
 */
internal object Hotspot5gPolicy {
    val NON_DFS_5G_CHANNELS = setOf(36, 40, 44, 48, 149, 153, 157, 161, 165)
    val TARGET_5G_CHANNELS = listOf(149, 161)
    const val FALLBACK_24G_CHANNEL = "6"
    const val PROP_TETHERING_CHANNEL = "wifi.tethering.channel"
    const val HOSTAPD_CONF_PATH = "/data/misc/wifi/hostapd.conf"

    /**
     * Parses `hw_mode=` and `channel=` from `hostapd.conf`.
     * Returns [HostapdBand.BAND_UNKNOWN] when unreadable or ambiguous so callers never restart a
     * working hotspot based on missing data.
     */
    fun parseHostapdConfig(content: String?): HostapdConfig {
        if (content.isNullOrBlank()) return HostapdConfig(HostapdBand.BAND_UNKNOWN, null)
        var hwMode: String? = null
        var channel: Int? = null
        for (rawLine in content.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith('#')) continue
            val eq = line.indexOf('=')
            if (eq <= 0) continue
            val key = line.substring(0, eq).trim()
            val value = line.substring(eq + 1).trim()
            when (key) {
                "hw_mode" -> hwMode = value.lowercase()
                "channel" -> channel = value.toIntOrNull()
            }
        }
        if (hwMode == null && channel == null) return HostapdConfig(HostapdBand.BAND_UNKNOWN, null)
        if (hwMode == "a" && channel != null && channel in NON_DFS_5G_CHANNELS) {
            return HostapdConfig(HostapdBand.BAND_5G, channel)
        }
        if (hwMode == "g" || (channel != null && channel in 1..14)) {
            return HostapdConfig(HostapdBand.BAND_24G, channel)
        }
        return HostapdConfig(HostapdBand.BAND_UNKNOWN, channel)
    }

    fun parseHostapdBand(content: String?): HostapdBand = parseHostapdConfig(content).band

    /**
     * Resolves a single conflict-free UI snapshot from radio state, switching flag, fuse flag,
     * and the last parsed `hostapd.conf`.
     *
     * Priority: SWITCHING > OFF > BAND_5G > BAND_24G_FUSED > BAND_24G > UNKNOWN.
     */
    fun classifyBandSnapshot(
        hotspotOn: Boolean,
        switching: Boolean,
        fusedForBoot: Boolean,
        config: HostapdConfig,
    ): HotspotBandSnapshot = when {
        switching -> HotspotBandSnapshot(HotspotBandPhase.SWITCHING)
        !hotspotOn -> HotspotBandSnapshot(HotspotBandPhase.OFF)
        config.band == HostapdBand.BAND_5G -> HotspotBandSnapshot(HotspotBandPhase.BAND_5G, config.channel)
        config.band == HostapdBand.BAND_24G && fusedForBoot ->
            HotspotBandSnapshot(HotspotBandPhase.BAND_24G_FUSED, config.channel)
        config.band == HostapdBand.BAND_24G -> HotspotBandSnapshot(HotspotBandPhase.BAND_24G, config.channel)
        else -> HotspotBandSnapshot(HotspotBandPhase.UNKNOWN)
    }

    /**
     * Reconciles a cached background [snapshot] with live non-root radio flags on the UI tick,
     * so turning the hotspot off or starting a switch reflects immediately without running root.
     */
    fun reconcileCachedSnapshot(
        cached: HotspotBandSnapshot?,
        hotspotOn: Boolean?,
        switching: Boolean,
    ): HotspotBandSnapshot = when {
        switching -> HotspotBandSnapshot(HotspotBandPhase.SWITCHING)
        hotspotOn == false -> HotspotBandSnapshot(HotspotBandPhase.OFF)
        cached != null && cached.phase != HotspotBandPhase.OFF && cached.phase != HotspotBandPhase.SWITCHING -> cached
        else -> HotspotBandSnapshot(HotspotBandPhase.UNKNOWN)
    }

    /** Chooses the channel value to write back when disabling 5GHz or fusing after failure. */
    fun restoreChannelValue(originalChannel: String?): String {
        val trimmed = originalChannel?.trim().orEmpty()
        return if (trimmed.isNotEmpty() && trimmed.toIntOrNull()?.let { it in 1..14 } == true) {
            trimmed
        } else {
            FALLBACK_24G_CHANNEL
        }
    }

    /** True only when a forced restart from an already-running 2.4GHz AP is allowed this boot. */
    fun mayForceSwitchFrom24g(
        prefer5g: Boolean,
        currentBand: HostapdBand,
        bootKey: String,
        fusedBootKey: String,
        forcedSwitchBootKey: String,
        switchingInFlight: Boolean,
    ): Boolean {
        if (!prefer5g || switchingInFlight) return false
        if (currentBand != HostapdBand.BAND_24G) return false
        if (bootKey.isNotEmpty() && fusedBootKey == bootKey) return false
        if (bootKey.isNotEmpty() && forcedSwitchBootKey == bootKey) return false
        return true
    }

    /** True when the hotspot is currently off and we may set `wifi.tethering.channel` before start. */
    fun mayApply5gBeforeStart(
        prefer5g: Boolean,
        bootKey: String,
        fusedBootKey: String,
        switchingInFlight: Boolean,
    ): Boolean {
        if (!prefer5g || switchingInFlight) return false
        if (bootKey.isNotEmpty() && fusedBootKey == bootKey) return false
        return true
    }
}

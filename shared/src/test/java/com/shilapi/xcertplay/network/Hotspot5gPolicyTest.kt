package com.shilapi.xcertplay.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Hotspot5gPolicyTest {
    @Test
    fun parseHostapdBandRecognizesNonDfs5g() {
        val conf = """
            interface=ap0
            driver=nl80211
            hw_mode=a
            channel=149
            ieee80211n=1
        """.trimIndent()
        assertEquals(HostapdBand.BAND_5G, Hotspot5gPolicy.parseHostapdBand(conf))
    }

    @Test
    fun parseHostapdBandRecognizes24g() {
        val conf = """
            interface=ap0
            hw_mode=g
            channel=6
        """.trimIndent()
        assertEquals(HostapdBand.BAND_24G, Hotspot5gPolicy.parseHostapdBand(conf))
    }

    @Test
    fun parseHostapdBandReturnsUnknownWhenMissingOrDfs() {
        assertEquals(HostapdBand.BAND_UNKNOWN, Hotspot5gPolicy.parseHostapdBand(null))
        assertEquals(HostapdBand.BAND_UNKNOWN, Hotspot5gPolicy.parseHostapdBand(""))
        assertEquals(HostapdBand.BAND_UNKNOWN, Hotspot5gPolicy.parseHostapdBand("interface=ap0\n"))
        assertEquals(
            HostapdBand.BAND_UNKNOWN,
            Hotspot5gPolicy.parseHostapdBand("hw_mode=a\nchannel=52\n"),
        )
    }

    @Test
    fun forceSwitchRespectsFuseAndSingleShotPerBoot() {
        assertTrue(
            Hotspot5gPolicy.mayForceSwitchFrom24g(
                prefer5g = true,
                currentBand = HostapdBand.BAND_24G,
                bootKey = "boot-1",
                fusedBootKey = "",
                forcedSwitchBootKey = "",
                switchingInFlight = false,
            ),
        )
        assertFalse(
            Hotspot5gPolicy.mayForceSwitchFrom24g(
                prefer5g = true,
                currentBand = HostapdBand.BAND_UNKNOWN,
                bootKey = "boot-1",
                fusedBootKey = "",
                forcedSwitchBootKey = "",
                switchingInFlight = false,
            ),
        )
        assertFalse(
            Hotspot5gPolicy.mayForceSwitchFrom24g(
                prefer5g = true,
                currentBand = HostapdBand.BAND_24G,
                bootKey = "boot-1",
                fusedBootKey = "boot-1",
                forcedSwitchBootKey = "",
                switchingInFlight = false,
            ),
        )
        assertFalse(
            Hotspot5gPolicy.mayForceSwitchFrom24g(
                prefer5g = true,
                currentBand = HostapdBand.BAND_24G,
                bootKey = "boot-1",
                fusedBootKey = "",
                forcedSwitchBootKey = "boot-1",
                switchingInFlight = false,
            ),
        )
    }

    @Test
    fun restoreChannelValueFallsBackTo24gWhenOriginalEmptyOr5g() {
        assertEquals("6", Hotspot5gPolicy.restoreChannelValue(""))
        assertEquals("6", Hotspot5gPolicy.restoreChannelValue("149"))
        assertEquals("11", Hotspot5gPolicy.restoreChannelValue("11"))
    }

    @Test
    fun parseHostapdConfigExtractsBandAndChannel() {
        val cfg5g = Hotspot5gPolicy.parseHostapdConfig("hw_mode=a\nchannel=161\n")
        assertEquals(HostapdBand.BAND_5G, cfg5g.band)
        assertEquals(161, cfg5g.channel)

        val cfg24g = Hotspot5gPolicy.parseHostapdConfig("hw_mode=g\nchannel=6\n")
        assertEquals(HostapdBand.BAND_24G, cfg24g.band)
        assertEquals(6, cfg24g.channel)
    }

    @Test
    fun classifyBandSnapshotRespectsPriorityOrder() {
        val cfg5g = HostapdConfig(HostapdBand.BAND_5G, 149)
        val cfg24g = HostapdConfig(HostapdBand.BAND_24G, 6)
        val cfgUnknown = HostapdConfig(HostapdBand.BAND_UNKNOWN, null)

        assertEquals(
            HotspotBandSnapshot(HotspotBandPhase.SWITCHING),
            Hotspot5gPolicy.classifyBandSnapshot(hotspotOn = false, switching = true, fusedForBoot = true, config = cfg24g),
        )
        assertEquals(
            HotspotBandSnapshot(HotspotBandPhase.OFF),
            Hotspot5gPolicy.classifyBandSnapshot(hotspotOn = false, switching = false, fusedForBoot = false, config = cfg5g),
        )
        assertEquals(
            HotspotBandSnapshot(HotspotBandPhase.BAND_5G, 149),
            Hotspot5gPolicy.classifyBandSnapshot(hotspotOn = true, switching = false, fusedForBoot = false, config = cfg5g),
        )
        assertEquals(
            HotspotBandSnapshot(HotspotBandPhase.BAND_24G_FUSED, 6),
            Hotspot5gPolicy.classifyBandSnapshot(hotspotOn = true, switching = false, fusedForBoot = true, config = cfg24g),
        )
        assertEquals(
            HotspotBandSnapshot(HotspotBandPhase.BAND_24G, 6),
            Hotspot5gPolicy.classifyBandSnapshot(hotspotOn = true, switching = false, fusedForBoot = false, config = cfg24g),
        )
        assertEquals(
            HotspotBandSnapshot(HotspotBandPhase.UNKNOWN),
            Hotspot5gPolicy.classifyBandSnapshot(hotspotOn = true, switching = false, fusedForBoot = false, config = cfgUnknown),
        )
    }

    @Test
    fun reconcileCachedSnapshotReactsWithoutRoot() {
        val cached5g = HotspotBandSnapshot(HotspotBandPhase.BAND_5G, 149)
        val cachedOff = HotspotBandSnapshot(HotspotBandPhase.OFF)

        assertEquals(
            HotspotBandSnapshot(HotspotBandPhase.SWITCHING),
            Hotspot5gPolicy.reconcileCachedSnapshot(cached5g, hotspotOn = false, switching = true),
        )
        assertEquals(
            HotspotBandSnapshot(HotspotBandPhase.OFF),
            Hotspot5gPolicy.reconcileCachedSnapshot(cached5g, hotspotOn = false, switching = false),
        )
        assertEquals(
            cached5g,
            Hotspot5gPolicy.reconcileCachedSnapshot(cached5g, hotspotOn = true, switching = false),
        )
        assertEquals(
            HotspotBandSnapshot(HotspotBandPhase.UNKNOWN),
            Hotspot5gPolicy.reconcileCachedSnapshot(cachedOff, hotspotOn = true, switching = false),
        )
    }
}

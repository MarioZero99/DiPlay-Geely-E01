package com.shilapi.xcertplay.instrument.fly

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FlyClusterCropTest {
    @Test
    fun fullPresetMatchesUnitQuad() {
        val coords = FlyClusterCrop.FULL.toTexCoords()
        assertEquals(8, coords.size)
        assertEquals(0f, coords[0], 1e-6f)
        assertEquals(0f, coords[1], 1e-6f)
        assertEquals(1f, coords[2], 1e-6f)
        assertEquals(0f, coords[3], 1e-6f)
        assertEquals(0f, coords[4], 1e-6f)
        assertEquals(1f, coords[5], 1e-6f)
        assertEquals(1f, coords[6], 1e-6f)
        assertEquals(1f, coords[7], 1e-6f)
    }

    @Test
    fun mapFocusPreservesAspectRatioAndTrimsRightCards() {
        val crop = FlyClusterCrop.MAP_FOCUS
        val width = crop.u1 - crop.u0
        val height = crop.v1 - crop.v0
        assertEquals(width, height, 1e-5f)
        assertTrue(crop.u0 >= 0f && crop.u1 < 0.72f)
        assertTrue(crop.v0 > 0.1f && crop.v1 < 0.9f)
    }

    @Test
    fun fromCenterZoomClampsInsideUnitSquare() {
        val left = FlyClusterCrop.fromCenterZoom(centerU = 0.05f, centerV = 0.99f, zoom = 2f)
        assertEquals(0f, left.u0, 1e-6f)
        assertEquals(0.5f, left.u1, 1e-6f)
        assertEquals(0.5f, left.v0, 1e-6f)
        assertEquals(1f, left.v1, 1e-6f)
    }

    @Test
    fun zoomBelowOneFallsBackToFullFrame() {
        val crop = FlyClusterCrop.fromCenterZoom(centerU = 0.3f, centerV = 0.4f, zoom = 0.5f)
        assertEquals(FlyClusterCrop.FULL, crop)
    }

    @Test
    fun settingsSanitizeOutOfRangeValues() {
        val safe = FlyClusterCropSettings(zoomPercent = 999, centerUPercent = -10, centerVPercent = 150).sanitized()
        assertEquals(FlyClusterCropSettings.MAX_ZOOM_PERCENT, safe.zoomPercent)
        assertEquals(FlyClusterCropSettings.MIN_CENTER_PERCENT, safe.centerUPercent)
        assertEquals(FlyClusterCropSettings.MAX_CENTER_PERCENT, safe.centerVPercent)
    }

    @Test
    fun fullFramePresetProducesUnitQuad() {
        assertEquals(FlyClusterCrop.FULL, FlyClusterCropSettings.FULL_FRAME.toCrop())
    }

    @Test
    fun mapFocusDefaultZoomIs140() {
        assertEquals(140, FlyClusterCropSettings.DEFAULT_ZOOM_PERCENT)
        assertEquals(140, FlyClusterCropSettings.MAP_FOCUS.zoomPercent)
        val crop = FlyClusterCrop.MAP_FOCUS
        assertEquals(crop.u1 - crop.u0, 1f / 1.40f, 1e-4f)
    }

    @Test
    fun explicitWidthAndHeightSupportIndependentRangeAdjustment() {
        val settings = FlyClusterCropSettings(
            centerUPercent = 30,
            centerVPercent = 60,
            widthPercent = 50,
            heightPercent = 80,
        )
        val crop = settings.toCrop()
        assertEquals(0.50f, crop.u1 - crop.u0, 1e-5f)
        assertEquals(0.80f, crop.v1 - crop.v0, 1e-5f)
        assertEquals(0.05f, crop.u0, 1e-5f)
        assertEquals(0.20f, crop.v0, 1e-5f)
    }

    @Test
    fun widthAndHeightSanitizeToValidRange() {
        val safe = FlyClusterCropSettings(widthPercent = 5, heightPercent = 180).sanitized()
        assertEquals(FlyClusterCropSettings.MIN_SPAN_PERCENT, safe.widthPercent)
        assertEquals(FlyClusterCropSettings.MAX_SPAN_PERCENT, safe.heightPercent)
    }
}

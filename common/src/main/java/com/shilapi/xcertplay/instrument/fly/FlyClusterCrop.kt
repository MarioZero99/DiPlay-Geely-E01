package com.shilapi.xcertplay.instrument.fly

/** Process-local bridge so settings controls can hot-update an active Display 1 mirror. */
internal object FlyLiveCrop {
    @Volatile
    private var active: FlyTextureMirror? = null

    @Volatile
    private var editorRequested = false

    fun attach(mirror: FlyTextureMirror) {
        active = mirror
    }

    fun detach(mirror: FlyTextureMirror) {
        if (active === mirror) active = null
    }

    fun apply(crop: FlyClusterCrop) {
        active?.updateCrop(crop)
    }

    fun requestEditor() {
        editorRequested = true
    }

    fun consumeEditorRequest(): Boolean {
        val pending = editorRequested
        editorRequested = false
        return pending
    }
}

/** Integer-percent representation persisted in SharedPreferences for live crop fine-tuning. */
data class FlyClusterCropSettings(
    val zoomPercent: Int = DEFAULT_ZOOM_PERCENT,
    val centerUPercent: Int = DEFAULT_CENTER_U_PERCENT,
    val centerVPercent: Int = DEFAULT_CENTER_V_PERCENT,
) {
    fun sanitized(): FlyClusterCropSettings = FlyClusterCropSettings(
        zoomPercent = zoomPercent.coerceIn(MIN_ZOOM_PERCENT, MAX_ZOOM_PERCENT),
        centerUPercent = centerUPercent.coerceIn(MIN_CENTER_PERCENT, MAX_CENTER_PERCENT),
        centerVPercent = centerVPercent.coerceIn(MIN_CENTER_PERCENT, MAX_CENTER_PERCENT),
    )

    fun toCrop(): FlyClusterCrop {
        val safe = sanitized()
        return FlyClusterCrop.fromCenterZoom(
            centerU = safe.centerUPercent / 100f,
            centerV = safe.centerVPercent / 100f,
            zoom = safe.zoomPercent / 100f,
        )
    }

    companion object {
        const val MIN_ZOOM_PERCENT = 100
        const val MAX_ZOOM_PERCENT = 250
        const val ZOOM_STEP_PERCENT = 5
        const val DEFAULT_ZOOM_PERCENT = 140
        const val LEGACY_DEFAULT_ZOOM_PERCENT = 150

        const val MIN_CENTER_PERCENT = 0
        const val MAX_CENTER_PERCENT = 100
        const val CENTER_STEP_PERCENT = 4
        const val DEFAULT_CENTER_U_PERCENT = 35
        const val DEFAULT_CENTER_V_PERCENT = 50

        val MAP_FOCUS = FlyClusterCropSettings(
            zoomPercent = DEFAULT_ZOOM_PERCENT,
            centerUPercent = DEFAULT_CENTER_U_PERCENT,
            centerVPercent = DEFAULT_CENTER_V_PERCENT,
        )

        val FULL_FRAME = FlyClusterCropSettings(
            zoomPercent = 100,
            centerUPercent = 50,
            centerVPercent = 50,
        )
    }
}

/**
 * Normalized GL texture crop rect used when mirroring the main CarPlay stream onto Display 1.
 *
 * Coordinates are in `[0, 1]` matching `FlyTextureMirror.quadPositions` (`-1,-1` bottom-left to
 * `1,1` top-right) before `SurfaceTexture`'s `uTexMatrix` is applied.
 */
data class FlyClusterCrop(
    val u0: Float,
    val v0: Float,
    val u1: Float,
    val v1: Float,
) {
    init {
        require(u0 in 0f..1f && u1 in 0f..1f && u0 < u1) { "Invalid U bounds: [$u0, $u1]" }
        require(v0 in 0f..1f && v1 in 0f..1f && v0 < v1) { "Invalid V bounds: [$v0, $v1]" }
    }

    /** Triangle-strip texture coordinates matching `(-1,-1), (1,-1), (-1,1), (1,1)`. */
    fun toTexCoords(): FloatArray = floatArrayOf(
        u0, v0,
        u1, v0,
        u0, v1,
        u1, v1,
    )

    companion object {
        val FULL = FlyClusterCrop(0f, 0f, 1f, 1f)

        /**
         * Crops the single CarPlay split-view frame onto the map region (left-hand drive),
         * trimming the right-side TBT/music cards while keeping exact 1:1 aspect ratio.
         */
        val MAP_FOCUS = FlyClusterCropSettings.MAP_FOCUS.toCrop()

        /**
         * Builds an aspect-ratio-preserving crop rect centered at ([centerU], [centerV]) with
         * uniform [zoom] >= 1, clamped cleanly inside `[0, 1]`.
         */
        fun fromCenterZoom(centerU: Float, centerV: Float, zoom: Float): FlyClusterCrop {
            val safeZoom = if (zoom.isFinite()) zoom.coerceAtLeast(1f) else 1f
            val span = 1f / safeZoom
            val half = span * 0.5f
            val u0 = (centerU - half).coerceIn(0f, 1f - span)
            val v0 = (centerV - half).coerceIn(0f, 1f - span)
            return FlyClusterCrop(u0, v0, (u0 + span).coerceAtMost(1f), (v0 + span).coerceAtMost(1f))
        }
    }
}

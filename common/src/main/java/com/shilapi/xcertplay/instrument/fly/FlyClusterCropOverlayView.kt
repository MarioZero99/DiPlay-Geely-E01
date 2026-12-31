package com.shilapi.xcertplay.instrument.fly

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.shilapi.xcertplay.AirPlayPersistence
import com.shilapi.xcertplay.host.R
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * In-CarPlay overlay for fine-tuning single-stream Display 1 crop position and range in real time.
 *
 * Draws a translucent reference frame directly over the CarPlay picture showing the exact region
 * currently mirrored onto the instrument cluster. Supports both direct touch interaction (drag
 * inside the frame to move, drag any corner handle to resize range) and a compact floating control
 * bar at the bottom-right corner for precise width/height/scale/position adjustments.
 */
internal class FlyClusterCropOverlayView(
    context: Context,
    private val onDone: () -> Unit,
) : FrameLayout(context) {
    private var settings: FlyClusterCropSettings = AirPlayPersistence.loadClusterCropSettings(context)
    private val previewView = CropRectPreviewView(
        context = context,
        initial = settings,
        onLiveChange = { next -> apply(next, persist = false) },
        onCommit = { next -> apply(next, persist = true) },
    )
    private val widthLabel: TextView
    private val heightLabel: TextView
    private val statusLabel: TextView
    private val leftBtn: TextView
    private val rightBtn: TextView
    private val upBtn: TextView
    private val downBtn: TextView

    init {
        isClickable = true
        addView(previewView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                setColor(PANEL_BG)
                cornerRadius = dp(14).toFloat()
                setStroke(dp(1), BORDER_COLOR)
            }
        }

        statusLabel = TextView(context).apply {
            setTextColor(MUTED_TEXT)
            textSize = 12f
            setPadding(0, 0, 0, dp(6))
        }
        panel.addView(statusLabel)

        widthLabel = TextView(context).apply {
            setTextColor(Color.WHITE)
            textSize = 14f
            gravity = Gravity.CENTER
            minWidth = dp(58)
        }
        heightLabel = TextView(context).apply {
            setTextColor(Color.WHITE)
            textSize = 14f
            gravity = Gravity.CENTER
            minWidth = dp(58)
        }

        val rangeRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        rangeRow.addView(chipButton("${context.getString(R.string.cluster_crop_width)} −", false) {
            adjustSize(deltaW = -FlyClusterCropSettings.SPAN_STEP_PERCENT, deltaH = 0)
        })
        rangeRow.addView(widthLabel)
        rangeRow.addView(chipButton("+", false) {
            adjustSize(deltaW = FlyClusterCropSettings.SPAN_STEP_PERCENT, deltaH = 0)
        })
        rangeRow.addView(spacer(dp(8)))
        rangeRow.addView(chipButton("${context.getString(R.string.cluster_crop_height)} −", false) {
            adjustSize(deltaW = 0, deltaH = -FlyClusterCropSettings.SPAN_STEP_PERCENT)
        })
        rangeRow.addView(heightLabel)
        rangeRow.addView(chipButton("+", false) {
            adjustSize(deltaW = 0, deltaH = FlyClusterCropSettings.SPAN_STEP_PERCENT)
        })
        rangeRow.addView(spacer(dp(8)))
        rangeRow.addView(chipButton("${context.getString(R.string.cluster_crop_scale)} −", false) {
            adjustSize(deltaW = -FlyClusterCropSettings.SPAN_STEP_PERCENT, deltaH = -FlyClusterCropSettings.SPAN_STEP_PERCENT)
        })
        rangeRow.addView(spacer(dp(4)))
        rangeRow.addView(chipButton("${context.getString(R.string.cluster_crop_scale)} +", false) {
            adjustSize(deltaW = FlyClusterCropSettings.SPAN_STEP_PERCENT, deltaH = FlyClusterCropSettings.SPAN_STEP_PERCENT)
        })
        panel.addView(rangeRow)

        val dpadRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        leftBtn = chipButton("← " + context.getString(R.string.cluster_crop_left), false) {
            nudgeCenter(deltaU = -FlyClusterCropSettings.CENTER_STEP_PERCENT, deltaV = 0)
        }
        upBtn = chipButton("↑ " + context.getString(R.string.cluster_crop_up), false) {
            nudgeCenter(deltaU = 0, deltaV = FlyClusterCropSettings.CENTER_STEP_PERCENT)
        }
        downBtn = chipButton("↓ " + context.getString(R.string.cluster_crop_down), false) {
            nudgeCenter(deltaU = 0, deltaV = -FlyClusterCropSettings.CENTER_STEP_PERCENT)
        }
        rightBtn = chipButton("→ " + context.getString(R.string.cluster_crop_right), false) {
            nudgeCenter(deltaU = FlyClusterCropSettings.CENTER_STEP_PERCENT, deltaV = 0)
        }
        dpadRow.addView(leftBtn)
        dpadRow.addView(spacer(dp(6)))
        dpadRow.addView(upBtn)
        dpadRow.addView(spacer(dp(6)))
        dpadRow.addView(downBtn)
        dpadRow.addView(spacer(dp(6)))
        dpadRow.addView(rightBtn)
        dpadRow.addView(spacer(dp(10)))
        dpadRow.addView(chipButton(context.getString(R.string.cluster_crop_preset_map), false) {
            apply(FlyClusterCropSettings.MAP_FOCUS, persist = true)
        })
        dpadRow.addView(spacer(dp(6)))
        dpadRow.addView(chipButton(context.getString(R.string.cluster_crop_preset_full), false) {
            apply(FlyClusterCropSettings.FULL_FRAME, persist = true)
        })
        dpadRow.addView(spacer(dp(8)))
        dpadRow.addView(chipButton(context.getString(R.string.cluster_crop_done), true) {
            onDone()
        })
        panel.addView(dpadRow)

        addView(
            panel,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.END).apply {
                rightMargin = dp(20)
                bottomMargin = dp(20)
            },
        )
        renderState()
    }

    fun reloadFromPersistence() {
        settings = AirPlayPersistence.loadClusterCropSettings(context)
        previewView.updateSettings(settings)
        renderState()
    }

    private fun nudgeCenter(deltaU: Int, deltaV: Int) {
        val crop = settings.toCrop()
        val halfW = ((crop.u1 - crop.u0) * 50f).roundToInt()
        val halfH = ((crop.v1 - crop.v0) * 50f).roundToInt()
        val curU = ((crop.u0 + crop.u1) * 50f).roundToInt()
        val curV = ((crop.v0 + crop.v1) * 50f).roundToInt()
        val nextU = (curU + deltaU).coerceIn(halfW, 100 - halfW)
        val nextV = (curV + deltaV).coerceIn(halfH, 100 - halfH)
        apply(settings.copy(centerUPercent = nextU, centerVPercent = nextV), persist = true)
    }

    private fun adjustSize(deltaW: Int, deltaH: Int) {
        val nextW = (settings.effectiveWidthPercent() + deltaW)
            .coerceIn(FlyClusterCropSettings.MIN_SPAN_PERCENT, FlyClusterCropSettings.MAX_SPAN_PERCENT)
        val nextH = (settings.effectiveHeightPercent() + deltaH)
            .coerceIn(FlyClusterCropSettings.MIN_SPAN_PERCENT, FlyClusterCropSettings.MAX_SPAN_PERCENT)
        val equivZoom = (10000f / maxOf(nextW, nextH)).roundToInt()
            .coerceIn(FlyClusterCropSettings.MIN_ZOOM_PERCENT, FlyClusterCropSettings.MAX_ZOOM_PERCENT)
        apply(
            settings.copy(
                zoomPercent = equivZoom,
                widthPercent = nextW,
                heightPercent = nextH,
            ),
            persist = true,
        )
    }

    private fun apply(next: FlyClusterCropSettings, persist: Boolean) {
        val safe = next.sanitized()
        settings = safe
        if (persist) {
            AirPlayPersistence.saveClusterCropSettings(context, safe)
        }
        FlyLiveCrop.apply(safe.toCrop())
        previewView.updateSettings(safe)
        renderState()
    }

    private fun renderState() {
        val wPct = settings.effectiveWidthPercent()
        val hPct = settings.effectiveHeightPercent()
        widthLabel.text = "$wPct%"
        heightLabel.text = "$hPct%"
        statusLabel.text = context.getString(
            R.string.cluster_crop_overlay_status_range,
            wPct,
            hPct,
            settings.centerUPercent,
            settings.centerVPercent,
        )
        val canPanX = wPct < FlyClusterCropSettings.MAX_SPAN_PERCENT
        val canPanY = hPct < FlyClusterCropSettings.MAX_SPAN_PERCENT
        listOf(leftBtn, rightBtn).forEach { btn ->
            btn.isEnabled = canPanX
            btn.alpha = if (canPanX) 1f else 0.35f
        }
        listOf(upBtn, downBtn).forEach { btn ->
            btn.isEnabled = canPanY
            btn.alpha = if (canPanY) 1f else 0.35f
        }
    }

    private fun chipButton(text: String, primary: Boolean, onClick: () -> Unit): TextView =
        TextView(context).apply {
            this.text = text
            setTextColor(if (primary) Color.BLACK else Color.WHITE)
            textSize = 14f
            gravity = Gravity.CENTER
            minWidth = dp(44)
            setPadding(dp(11), dp(8), dp(11), dp(8))
            background = GradientDrawable().apply {
                setColor(if (primary) ACCENT_COLOR else CHIP_BG)
                cornerRadius = dp(8).toFloat()
            }
            setOnClickListener { onClick() }
        }

    private fun spacer(widthPx: Int): View =
        View(context).apply {
            layoutParams = LinearLayout.LayoutParams(widthPx, 1)
        }

    private fun dp(value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()

    private enum class DragMode {
        NONE,
        MOVE,
        RESIZE_TL,
        RESIZE_TR,
        RESIZE_BL,
        RESIZE_BR,
    }

    private class CropRectPreviewView(
        context: Context,
        initial: FlyClusterCropSettings,
        private val onLiveChange: (FlyClusterCropSettings) -> Unit,
        private val onCommit: (FlyClusterCropSettings) -> Unit,
    ) : View(context) {
        private var current: FlyClusterCropSettings = initial
        private var dragMode: DragMode = DragMode.NONE
        private var dragStartX = 0f
        private var dragStartY = 0f
        private var dragStartCrop: FlyClusterCrop = initial.toCrop()

        private val density = context.resources.displayMetrics.density
        private val handleRadius = 9f * density
        private val handleHitRadius = 36f * density

        private val dimPaint = Paint().apply {
            color = DIM_MASK
            style = Paint.Style.FILL
        }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = BORDER_COLOR
            style = Paint.Style.STROKE
            strokeWidth = 2.5f * density
        }
        private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = BORDER_COLOR
            style = Paint.Style.FILL
        }
        private val handleStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 1.5f * density
        }
        private val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = BADGE_BG
            style = Paint.Style.FILL
        }
        private val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 13f * context.resources.displayMetrics.scaledDensity
        }

        fun updateSettings(next: FlyClusterCropSettings) {
            current = next
            invalidate()
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return false

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    val crop = current.toCrop()
                    val left = crop.u0 * w
                    val right = crop.u1 * w
                    val top = (1f - crop.v1) * h
                    val bottom = (1f - crop.v0) * h
                    val x = event.x
                    val y = event.y

                    dragMode = when {
                        hypot(x - left, y - top) <= handleHitRadius -> DragMode.RESIZE_TL
                        hypot(x - right, y - top) <= handleHitRadius -> DragMode.RESIZE_TR
                        hypot(x - left, y - bottom) <= handleHitRadius -> DragMode.RESIZE_BL
                        hypot(x - right, y - bottom) <= handleHitRadius -> DragMode.RESIZE_BR
                        x in left..right && y in top..bottom -> DragMode.MOVE
                        else -> DragMode.NONE
                    }
                    if (dragMode != DragMode.NONE) {
                        dragStartX = x
                        dragStartY = y
                        dragStartCrop = crop
                        return true
                    }
                    return true
                }

                MotionEvent.ACTION_MOVE -> {
                    if (dragMode == DragMode.NONE) return true
                    val next = computeDraggedSettings(event.x, event.y, w, h)
                    if (next != current) {
                        onLiveChange(next)
                    }
                    return true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragMode != DragMode.NONE) {
                        val next = computeDraggedSettings(event.x, event.y, w, h)
                        dragMode = DragMode.NONE
                        onCommit(next)
                    }
                    return true
                }
            }
            return true
        }

        private fun computeDraggedSettings(x: Float, y: Float, w: Float, h: Float): FlyClusterCropSettings {
            val dx = (x - dragStartX) / w
            // Screen Y increases downward, GL V increases upward.
            val dyV = -(y - dragStartY) / h
            val minSpan = FlyClusterCropSettings.MIN_SPAN_PERCENT / 100f

            var u0 = dragStartCrop.u0
            var u1 = dragStartCrop.u1
            var v0 = dragStartCrop.v0
            var v1 = dragStartCrop.v1

            when (dragMode) {
                DragMode.MOVE -> {
                    val spanU = u1 - u0
                    val spanV = v1 - v0
                    u0 = (u0 + dx).coerceIn(0f, 1f - spanU)
                    u1 = u0 + spanU
                    v0 = (v0 + dyV).coerceIn(0f, 1f - spanV)
                    v1 = v0 + spanV
                }
                DragMode.RESIZE_TL -> {
                    u0 = (u0 + dx).coerceIn(0f, u1 - minSpan)
                    v1 = (v1 + dyV).coerceIn(v0 + minSpan, 1f)
                }
                DragMode.RESIZE_TR -> {
                    u1 = (u1 + dx).coerceIn(u0 + minSpan, 1f)
                    v1 = (v1 + dyV).coerceIn(v0 + minSpan, 1f)
                }
                DragMode.RESIZE_BL -> {
                    u0 = (u0 + dx).coerceIn(0f, u1 - minSpan)
                    v0 = (v0 + dyV).coerceIn(0f, v1 - minSpan)
                }
                DragMode.RESIZE_BR -> {
                    u1 = (u1 + dx).coerceIn(u0 + minSpan, 1f)
                    v0 = (v0 + dyV).coerceIn(0f, v1 - minSpan)
                }
                DragMode.NONE -> return current
            }

            val widthPct = ((u1 - u0) * 100f).roundToInt()
                .coerceIn(FlyClusterCropSettings.MIN_SPAN_PERCENT, FlyClusterCropSettings.MAX_SPAN_PERCENT)
            val heightPct = ((v1 - v0) * 100f).roundToInt()
                .coerceIn(FlyClusterCropSettings.MIN_SPAN_PERCENT, FlyClusterCropSettings.MAX_SPAN_PERCENT)
            val centerUPct = (((u0 + u1) * 0.5f) * 100f).roundToInt()
                .coerceIn(FlyClusterCropSettings.MIN_CENTER_PERCENT, FlyClusterCropSettings.MAX_CENTER_PERCENT)
            val centerVPct = (((v0 + v1) * 0.5f) * 100f).roundToInt()
                .coerceIn(FlyClusterCropSettings.MIN_CENTER_PERCENT, FlyClusterCropSettings.MAX_CENTER_PERCENT)
            val equivZoom = (10000f / maxOf(widthPct, heightPct)).roundToInt()
                .coerceIn(FlyClusterCropSettings.MIN_ZOOM_PERCENT, FlyClusterCropSettings.MAX_ZOOM_PERCENT)

            return current.copy(
                zoomPercent = equivZoom,
                centerUPercent = centerUPct,
                centerVPercent = centerVPct,
                widthPercent = widthPct,
                heightPercent = heightPct,
            ).sanitized()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val crop = current.toCrop()
            val left = crop.u0 * w
            val right = crop.u1 * w
            // OpenGL SurfaceTexture flips Y via uTexMatrix: v=1 maps to screen top, v=0 to bottom.
            val top = (1f - crop.v1) * h
            val bottom = (1f - crop.v0) * h

            // Four dimmed strips outside the mirrored area.
            if (top > 0f) canvas.drawRect(0f, 0f, w, top, dimPaint)
            if (bottom < h) canvas.drawRect(0f, bottom, w, h, dimPaint)
            if (left > 0f) canvas.drawRect(0f, top, left, bottom, dimPaint)
            if (right < w) canvas.drawRect(right, top, w, bottom, dimPaint)

            canvas.drawRect(left, top, right, bottom, borderPaint)

            // Corner resize handles so the driver can drag any corner directly on screen.
            val corners = arrayOf(
                left to top,
                right to top,
                left to bottom,
                right to bottom,
            )
            for ((cx, cy) in corners) {
                canvas.drawCircle(cx, cy, handleRadius, handlePaint)
                canvas.drawCircle(cx, cy, handleRadius, handleStrokePaint)
            }

            val label = context.getString(
                R.string.cluster_crop_badge_range,
                current.effectiveWidthPercent(),
                current.effectiveHeightPercent(),
            )
            val padX = 10f * density
            val padY = 6f * density
            val textW = badgeTextPaint.measureText(label)
            val boxH = badgeTextPaint.textSize + padY * 2f
            val bx = (left + handleRadius + 6f).coerceAtMost((w - textW - padX * 2f - 6f).coerceAtLeast(0f))
            val by = (top + handleRadius + 6f).coerceAtMost((h - boxH - 6f).coerceAtLeast(0f))
            canvas.drawRect(bx, by, bx + textW + padX * 2f, by + boxH, badgeBgPaint)
            canvas.drawText(label, bx + padX, by + padY + badgeTextPaint.textSize * 0.85f, badgeTextPaint)
        }
    }

    private companion object {
        const val DIM_MASK = 0x55000000
        const val PANEL_BG = 0xE0111827.toInt()
        const val CHIP_BG = 0xFF1F2937.toInt()
        const val BORDER_COLOR = 0xFF38BDF8.toInt()
        const val ACCENT_COLOR = 0xFF38BDF8.toInt()
        const val BADGE_BG = 0xCC0F172A.toInt()
        const val MUTED_TEXT = 0xFFCBD5E1.toInt()
    }
}

package com.shilapi.xcertplay.instrument.fly

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.shilapi.xcertplay.AirPlayPersistence
import com.shilapi.xcertplay.host.R
import java.util.Locale

/**
 * In-CarPlay overlay for fine-tuning single-stream Display 1 crop/zoom in real time.
 *
 * Draws a translucent reference frame directly over the CarPlay picture showing the exact region
 * currently mirrored onto the instrument cluster, paired with a compact floating control bar at
 * the bottom-right corner so the driver never has to leave CarPlay to align the map.
 */
internal class FlyClusterCropOverlayView(
    context: Context,
    private val onDone: () -> Unit,
) : FrameLayout(context) {
    private var settings: FlyClusterCropSettings = AirPlayPersistence.loadClusterCropSettings(context)
    private val previewView = CropRectPreviewView(context, settings)
    private val zoomLabel: TextView
    private val statusLabel: TextView
    private val leftBtn: TextView
    private val rightBtn: TextView
    private val upBtn: TextView
    private val downBtn: TextView

    init {
        isClickable = false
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

        zoomLabel = TextView(context).apply {
            setTextColor(Color.WHITE)
            textSize = 15f
            gravity = Gravity.CENTER
            minWidth = dp(64)
        }

        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        topRow.addView(chipButton("−", false) {
            apply(settings.copy(zoomPercent = settings.zoomPercent - FlyClusterCropSettings.ZOOM_STEP_PERCENT))
        })
        topRow.addView(zoomLabel)
        topRow.addView(chipButton("+", false) {
            apply(settings.copy(zoomPercent = settings.zoomPercent + FlyClusterCropSettings.ZOOM_STEP_PERCENT))
        })
        topRow.addView(spacer(dp(10)))
        topRow.addView(chipButton(context.getString(R.string.cluster_crop_preset_map), false) {
            apply(FlyClusterCropSettings.MAP_FOCUS)
        })
        topRow.addView(spacer(dp(6)))
        topRow.addView(chipButton(context.getString(R.string.cluster_crop_preset_full), false) {
            apply(FlyClusterCropSettings.FULL_FRAME)
        })
        topRow.addView(spacer(dp(8)))
        topRow.addView(chipButton(context.getString(R.string.cluster_crop_done), true) {
            onDone()
        })
        panel.addView(topRow)

        val dpadRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        leftBtn = chipButton("← " + context.getString(R.string.cluster_crop_left), false) {
            apply(settings.copy(centerUPercent = settings.centerUPercent - FlyClusterCropSettings.CENTER_STEP_PERCENT))
        }
        upBtn = chipButton("↑ " + context.getString(R.string.cluster_crop_up), false) {
            apply(settings.copy(centerVPercent = settings.centerVPercent + FlyClusterCropSettings.CENTER_STEP_PERCENT))
        }
        downBtn = chipButton("↓ " + context.getString(R.string.cluster_crop_down), false) {
            apply(settings.copy(centerVPercent = settings.centerVPercent - FlyClusterCropSettings.CENTER_STEP_PERCENT))
        }
        rightBtn = chipButton("→ " + context.getString(R.string.cluster_crop_right), false) {
            apply(settings.copy(centerUPercent = settings.centerUPercent + FlyClusterCropSettings.CENTER_STEP_PERCENT))
        }
        dpadRow.addView(leftBtn)
        dpadRow.addView(spacer(dp(6)))
        dpadRow.addView(upBtn)
        dpadRow.addView(spacer(dp(6)))
        dpadRow.addView(downBtn)
        dpadRow.addView(spacer(dp(6)))
        dpadRow.addView(rightBtn)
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

    private fun apply(next: FlyClusterCropSettings) {
        val safe = next.sanitized()
        settings = safe
        AirPlayPersistence.saveClusterCropSettings(context, safe)
        FlyLiveCrop.apply(safe.toCrop())
        previewView.updateSettings(safe)
        renderState()
    }

    private fun renderState() {
        val zoomText = String.format(Locale.US, "%.2f×", settings.zoomPercent / 100f)
        zoomLabel.text = zoomText
        statusLabel.text = context.getString(
            R.string.cluster_crop_overlay_status,
            zoomText,
            settings.centerUPercent,
            settings.centerVPercent,
        )
        val canPan = settings.zoomPercent > FlyClusterCropSettings.MIN_ZOOM_PERCENT
        val alpha = if (canPan) 1f else 0.35f
        listOf(leftBtn, rightBtn, upBtn, downBtn).forEach { btn ->
            btn.isEnabled = canPan
            btn.alpha = alpha
        }
    }

    private fun chipButton(text: String, primary: Boolean, onClick: () -> Unit): TextView =
        TextView(context).apply {
            this.text = text
            setTextColor(if (primary) Color.BLACK else Color.WHITE)
            textSize = 14f
            gravity = Gravity.CENTER
            minWidth = dp(48)
            setPadding(dp(12), dp(8), dp(12), dp(8))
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

    private class CropRectPreviewView(
        context: Context,
        initial: FlyClusterCropSettings,
    ) : View(context) {
        private var current: FlyClusterCropSettings = initial
        private val dimPaint = Paint().apply {
            color = DIM_MASK
            style = Paint.Style.FILL
        }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = BORDER_COLOR
            style = Paint.Style.STROKE
            strokeWidth = 2.5f * context.resources.displayMetrics.density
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

            val zoomText = String.format(Locale.US, "%.2f×", current.zoomPercent / 100f)
            val label = context.getString(R.string.cluster_crop_badge, zoomText)
            val padX = 10f * resources.displayMetrics.density
            val padY = 6f * resources.displayMetrics.density
            val textW = badgeTextPaint.measureText(label)
            val boxH = badgeTextPaint.textSize + padY * 2f
            val bx = (left + 6f).coerceAtMost((w - textW - padX * 2f - 6f).coerceAtLeast(0f))
            val by = (top + 6f).coerceAtMost((h - boxH - 6f).coerceAtLeast(0f))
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

package com.shilapi.xcertplay.instrument.fly

import android.app.Presentation
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.view.Display
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import android.widget.FrameLayout

/**
 * One Surface on the cluster's own display (Display 1 / HDMI Screen).
 *
 * Matches OEM Navi.apk (`SystemPresentationScreen` + `SurfaceViewPresentation`):
 * - Uses `TYPE_PHONE` (2002) on API <= 25 so the window sits in the system layer on Display 1
 *   and is not tied to the centre Activity's focus stack; falls back gracefully if overlay
 *   permission is absent.
 * - Sets `FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCHABLE` (flags=24) so touch events stay on the centre
 *   screen.
 */
internal class FlyClusterPresentation(
    context: Context,
    display: Display,
    private val useOverlayType: Boolean = true,
    private val onSurface: (Surface?) -> Unit,
) : Presentation(context, display) {
    /** Applied window type (2002 = TYPE_PHONE on API <= 25, or default if fallback is used). */
    var appliedWindowType: Int = -1
        private set

    init {
        @Suppress("DEPRECATION")
        if (useOverlayType && Build.VERSION.SDK_INT <= Build.VERSION_CODES.N_MR1) {
            runCatching {
                window?.setType(WindowManager.LayoutParams.TYPE_PHONE)
            }
        }
        appliedWindowType = window?.attributes?.type ?: -1
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        window?.addFlags(
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
        )
        super.onCreate(savedInstanceState)
        appliedWindowType = window?.attributes?.type ?: appliedWindowType
        val root = FrameLayout(context)
        val surfaceView = SurfaceView(context)
        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) = onSurface(holder.surface)
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
            override fun surfaceDestroyed(holder: SurfaceHolder) = onSurface(null)
        })
        root.addView(surfaceView, FrameLayout.LayoutParams(-1, -1))
        setContentView(root)
    }
}

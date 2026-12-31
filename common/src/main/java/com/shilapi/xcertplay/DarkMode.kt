package com.shilapi.xcertplay

import android.content.res.Configuration

internal fun isDarkMode(uiMode: Int): Boolean =
    uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES

/**
 * Resolves the head-unit day/night state when following the car:
 * prefers the ECarX AdaptAPI light signal when available, otherwise falls back to system [uiMode].
 */
internal fun resolveCarDarkMode(uiMode: Int, vehicleDarkMode: Boolean?): Boolean =
    vehicleDarkMode ?: isDarkMode(uiMode)

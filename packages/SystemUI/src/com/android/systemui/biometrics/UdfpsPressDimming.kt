/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.biometrics

import android.content.Context
import android.hardware.display.DisplayManager
import android.util.Spline
import android.view.Display
import com.android.systemui.res.R

/**
 * Dims what surrounds the illumination dot while a finger is on the sensor.
 *
 * Optical sensors need the panel at its highest brightness, which applies to the whole screen.
 * Darkening everything but the dot by the same ratio keeps the screen looking the way it was.
 */
class UdfpsPressDimming(context: Context) {
    private val displayManager = context.getSystemService(DisplayManager::class.java)!!
    private val maxLevel: Float
    private val levelToAlpha: Spline

    init {
        val table =
            context.resources
                .getStringArray(R.array.config_udfpsDimmingBrightnessAlphaArray)
                .map { entry -> entry.split(",").map { it.trim().toFloat() } }
        maxLevel = table.last()[0]
        levelToAlpha =
            Spline.createLinearSpline(
                table.map { it[0] }.toFloatArray(),
                table.map { it[1] }.toFloatArray(),
            )
    }

    /** Opacity, from 0 to 255, of the black drawn over the screen at the current brightness. */
    fun getAlpha(): Int {
        val brightness = displayManager.getBrightness(Display.DEFAULT_DISPLAY)
        // The brightness is not a number while the display is off.
        val level = if (brightness.isNaN()) 0f else brightness.coerceIn(0f, 1f) * maxLevel
        return Math.round(levelToAlpha.interpolate(level)).coerceIn(0, 255)
    }
}

package com.nothing.procam.camera

import android.graphics.Rect
import android.hardware.camera2.params.MeteringRectangle
import kotlin.math.roundToInt

/**
 * Converts normalized viewfinder tap coordinates (0..1) into exact Camera2 MeteringRectangles
 * respecting sensor orientation, display rotation, center-crop aspect ratio, and active/crop region.
 */
object FocusMeteringHelper {

    fun calculateMeteringRectangle(
        xNorm: Float,
        yNorm: Float,
        viewWidth: Int,
        viewHeight: Int,
        streamWidth: Int,
        streamHeight: Int,
        activeArray: Rect,
        cropRegion: Rect? = null,
        sensorOrientation: Int = 90,
        displayRotationDegrees: Int = 0,
        isFrontFacing: Boolean = false,
        areaFraction: Float = 0.14f
    ): MeteringRectangle {
        val baseRegion = cropRegion ?: activeArray

        // Account for center-crop preview mapping so the tap hits the exact pixel seen by the user
        val relativeRotation = (sensorOrientation - displayRotationDegrees + 360) % 360
        val rotatedStreamW = if (relativeRotation == 90 || relativeRotation == 270) streamHeight else streamWidth
        val rotatedStreamH = if (relativeRotation == 90 || relativeRotation == 270) streamWidth else streamHeight

        var u = xNorm.coerceIn(0f, 1f)
        var v = yNorm.coerceIn(0f, 1f)

        if (viewWidth > 0 && viewHeight > 0 && rotatedStreamW > 0 && rotatedStreamH > 0) {
            val viewAspect = viewWidth.toFloat() / viewHeight.toFloat()
            val streamAspect = rotatedStreamW.toFloat() / rotatedStreamH.toFloat()

            if (streamAspect > viewAspect) {
                // Stream is wider than view: horizontal sides are cropped
                val visibleFrac = viewAspect / streamAspect
                u = (1f - visibleFrac) * 0.5f + u * visibleFrac
            } else if (streamAspect < viewAspect) {
                // Stream is taller than view: top/bottom are cropped
                val visibleFrac = streamAspect / viewAspect
                v = (1f - visibleFrac) * 0.5f + v * visibleFrac
            }
        }

        if (isFrontFacing) {
            u = 1f - u
        }

        // Map screen-normalized (u, v) to sensor-normalized (sx, sy)
        val (sx, sy) = when (relativeRotation) {
            90 -> Pair(v, 1f - u)
            180 -> Pair(1f - u, 1f - v)
            270 -> Pair(1f - v, u)
            else -> Pair(u, v)
        }

        val halfW = (baseRegion.width() * areaFraction * 0.5f).roundToInt().coerceAtLeast(32)
        val halfH = (baseRegion.height() * areaFraction * 0.5f).roundToInt().coerceAtLeast(32)

        val centerX = baseRegion.left + (sx * baseRegion.width()).roundToInt()
        val centerY = baseRegion.top + (sy * baseRegion.height()).roundToInt()

        val left = (centerX - halfW).coerceIn(activeArray.left, activeArray.right - 1)
        val top = (centerY - halfH).coerceIn(activeArray.top, activeArray.bottom - 1)
        val right = (centerX + halfW).coerceIn(left + 1, activeArray.right)
        val bottom = (centerY + halfH).coerceIn(top + 1, activeArray.bottom)

        return MeteringRectangle(
            Rect(left, top, right, bottom),
            MeteringRectangle.METERING_WEIGHT_MAX
        )
    }

    /**
     * Full-frame center reset rectangle used by the 1-tap AF Reset button.
     */
    fun fullFrameCenterRegion(activeArray: Rect): MeteringRectangle {
        return MeteringRectangle(
            Rect(activeArray.left, activeArray.top, activeArray.right, activeArray.bottom),
            0
        )
    }
}

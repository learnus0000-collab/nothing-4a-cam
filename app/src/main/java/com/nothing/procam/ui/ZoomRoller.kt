package com.nothing.procam.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.nothing.procam.ui.theme.NothingPalette
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

private data class ZoomStop(
    val zoom: Float,
    val label: String,
    val mmLabel: String
)

private val NOTHING_ZOOM_STOPS = listOf(
    ZoomStop(0.6f, "0.6", "15mm"),
    ZoomStop(1.0f, "1", "24mm"),
    ZoomStop(2.0f, "2", "48mm"),
    ZoomStop(3.5f, "3.5", "80mm"),
    ZoomStop(7.0f, "7", "160mm"),
    ZoomStop(10.0f, "10", "240mm")
)

private const val STOP_SPACING_DP = 76f
private const val MINOR_TICKS_PER_SEGMENT = 10

/**
 * Nothing Camera-inspired horizontal zoom roller supporting continuous zoom from 0.6x to 10.0x.
 * Features a floating white pill readout, signature red vertical needle, piecewise-uniform
 * optical stop spacing (0.6 / 1 / 2 / 3.5 / 7 / 10), focal length labels, and subtle haptics.
 */
@Composable
fun ZoomRoller(
    currentZoom: Float,
    minZoom: Float = 0.6f,
    maxZoom: Float = 10.0f,
    onZoomChange: (Float) -> Unit,
    onQuickStopSelected: (Float) -> Unit,
    modifier: Modifier = Modifier
) {
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current
    val segmentPx = with(density) { STOP_SPACING_DP.dp.toPx() }
    val stops = remember(minZoom, maxZoom) {
        NOTHING_ZOOM_STOPS.filter { it.zoom >= minZoom - 0.05f && it.zoom <= maxZoom + 0.05f }
            .ifEmpty { listOf(ZoomStop(1.0f, "1", "24mm"), ZoomStop(maxZoom, formatZoomShort(maxZoom), "")) }
    }

    val latestCurrentZoom by rememberUpdatedState(currentZoom)
    val latestMinZoom by rememberUpdatedState(minZoom)
    val latestMaxZoom by rememberUpdatedState(maxZoom)
    val latestOnZoomChange by rememberUpdatedState(onZoomChange)

    var isDragging by remember { mutableStateOf(false) }
    var dragPos by remember { mutableFloatStateOf(zoomToPosition(currentZoom, stops)) }
    var lastHapticStopIndex by remember { mutableStateOf(-1) }
    var lastEmittedZoom by remember { mutableFloatStateOf(currentZoom) }

    val displayPos = if (isDragging) dragPos else zoomToPosition(currentZoom, stops)
    val displayZoom = if (isDragging) positionToZoom(dragPos, stops) else currentZoom.coerceIn(minZoom, maxZoom)

    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // Floating white zoom readout pill (Nothing style)
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(50))
                .background(NothingPalette.White)
                .padding(horizontal = 14.dp, vertical = 4.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = "${formatZoomPill(displayZoom)}×",
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 13.sp,
                color = NothingPalette.Black
            )
        }

        // Ruler strip + center red needle
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(66.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(Color(0x99121215))
                .clipToBounds()
                .pointerInput(stops, segmentPx) {
                    detectHorizontalDragGestures(
                        onDragStart = {
                            isDragging = true
                            val startZoom = latestCurrentZoom.coerceIn(latestMinZoom, latestMaxZoom)
                            dragPos = zoomToPosition(startZoom, stops)
                            lastEmittedZoom = startZoom
                            lastHapticStopIndex = nearestStopIndex(dragPos, stops.size)
                        },
                        onDragEnd = {
                            isDragging = false
                            val snappedZoom = snapZoomNearStop(positionToZoom(dragPos, stops), stops)
                                .coerceIn(latestMinZoom, latestMaxZoom)
                            dragPos = zoomToPosition(snappedZoom, stops)
                            lastEmittedZoom = snappedZoom
                            latestOnZoomChange(snappedZoom)
                        },
                        onDragCancel = {
                            isDragging = false
                        },
                        onHorizontalDrag = { change, dragAmount ->
                            change.consume()
                            val maxPos = (stops.size - 1).toFloat().coerceAtLeast(0f)
                            val deltaPos = -dragAmount / segmentPx
                            val nextPos = (dragPos + deltaPos).coerceIn(0f, maxPos)
                            dragPos = nextPos

                            // Haptic click when passing major stop marks
                            val nearestIdx = nearestStopIndex(nextPos, stops.size)
                            if (abs(nextPos - nearestIdx) < 0.06f && nearestIdx != lastHapticStopIndex) {
                                lastHapticStopIndex = nearestIdx
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            }

                            val nextZoom = positionToZoom(nextPos, stops).coerceIn(latestMinZoom, latestMaxZoom)
                            if (abs(nextZoom - lastEmittedZoom) >= 0.01f) {
                                lastEmittedZoom = nextZoom
                                latestOnZoomChange(nextZoom)
                            }
                        }
                    )
                }
        ) {
            // Tick marks Canvas
            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(34.dp)
                    .align(Alignment.TopCenter)
                    .padding(top = 6.dp)
            ) {
                val centerX = size.width / 2f
                val bottomY = size.height
                val majorColor = Color(0xFFFFFFFF)
                val minorColor = Color(0x66FFFFFF)
                val majorStroke = 2.dp.toPx()
                val minorStroke = 1.dp.toPx()

                for (i in 0 until stops.size) {
                    val x = centerX + (i - displayPos) * segmentPx
                    if (x in -20f..(size.width + 20f)) {
                        drawLine(
                            color = majorColor,
                            start = Offset(x, bottomY - 18.dp.toPx()),
                            end = Offset(x, bottomY),
                            strokeWidth = majorStroke
                        )
                    }
                    if (i < stops.size - 1) {
                        for (m in 1 until MINOR_TICKS_PER_SEGMENT) {
                            val mx = centerX + (i + m.toFloat() / MINOR_TICKS_PER_SEGMENT - displayPos) * segmentPx
                            if (mx in -20f..(size.width + 20f)) {
                                val tickHeight = if (m == MINOR_TICKS_PER_SEGMENT / 2) 11.dp.toPx() else 7.dp.toPx()
                                drawLine(
                                    color = minorColor,
                                    start = Offset(mx, bottomY - tickHeight),
                                    end = Offset(mx, bottomY),
                                    strokeWidth = minorStroke
                                )
                            }
                        }
                    }
                }
            }

            // Major stop labels & focal lengths (tappable to jump straight to that zoom)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 4.dp)
                    .height(28.dp)
            ) {
                stops.forEachIndexed { idx, stop ->
                    val offsetPx = ((idx - displayPos) * segmentPx).roundToInt()
                    val isNearCenter = abs(idx - displayPos) < 0.22f
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier
                            .align(Alignment.Center)
                            .offset { IntOffset(offsetPx, 0) }
                            .clickable {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onQuickStopSelected(stop.zoom)
                            }
                            .padding(horizontal = 4.dp)
                    ) {
                        Text(
                            text = stop.label,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = if (isNearCenter) FontWeight.Bold else FontWeight.Medium,
                            fontSize = 11.sp,
                            color = if (isNearCenter) NothingPalette.White else NothingPalette.TextSecondary
                        )
                        if (stop.mmLabel.isNotEmpty()) {
                            Text(
                                text = stop.mmLabel,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 8.sp,
                                color = NothingPalette.TextSecondary.copy(alpha = 0.72f)
                            )
                        }
                    }
                }
            }

            // Left/Right subtle edge fade masks
            Box(
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .width(36.dp)
                    .height(66.dp)
                    .background(
                        Brush.horizontalGradient(listOf(Color(0xD808080A), Color.Transparent))
                    )
            )
            Box(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .width(36.dp)
                    .height(66.dp)
                    .background(
                        Brush.horizontalGradient(listOf(Color.Transparent, Color(0xD808080A)))
                    )
            )

            // Signature Nothing Red center indicator needle
            Box(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .width(2.dp)
                    .height(32.dp)
                    .background(NothingPalette.NothingRed)
            )
        }
    }
}

private fun zoomToPosition(zoom: Float, stops: List<ZoomStop>): Float {
    if (stops.size <= 1) return 0f
    if (zoom <= stops.first().zoom) return 0f
    if (zoom >= stops.last().zoom) return (stops.size - 1).toFloat()
    for (i in 0 until stops.size - 1) {
        val a = stops[i].zoom
        val b = stops[i + 1].zoom
        if (zoom in a..b) {
            val t = (zoom - a) / (b - a)
            return i + t
        }
    }
    return 0f
}

private fun positionToZoom(pos: Float, stops: List<ZoomStop>): Float {
    if (stops.isEmpty()) return 1.0f
    if (stops.size == 1) return stops.first().zoom
    val clamped = pos.coerceIn(0f, (stops.size - 1).toFloat())
    val i = clamped.toInt().coerceIn(0, stops.size - 2)
    val t = clamped - i
    return stops[i].zoom + (stops[i + 1].zoom - stops[i].zoom) * t
}

private fun nearestStopIndex(pos: Float, count: Int): Int {
    return pos.roundToInt().coerceIn(0, (count - 1).coerceAtLeast(0))
}

private fun snapZoomNearStop(zoom: Float, stops: List<ZoomStop>): Float {
    val nearest = stops.minByOrNull { abs(it.zoom - zoom) } ?: return zoom
    return if (abs(nearest.zoom - zoom) <= 0.06f) nearest.zoom else zoom
}

private fun formatZoomPill(zoom: Float): String {
    return if (zoom >= 9.95f) "10" else String.format(Locale.US, "%.1f", zoom)
}

private fun formatZoomShort(zoom: Float): String {
    return if (abs(zoom - zoom.roundToInt()) < 0.05f) {
        "${zoom.roundToInt()}"
    } else {
        String.format(Locale.US, "%.1f", zoom)
    }
}

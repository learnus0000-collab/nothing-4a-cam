package com.nothing.procam.ui

import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CenterFocusStrong
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeveloperBoard
import androidx.compose.material.icons.rounded.Exposure
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.VideoLibrary
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.nothing.procam.camera.ProCameraController
import com.nothing.procam.data.AfVisualState
import com.nothing.procam.data.CameraUiState
import com.nothing.procam.data.FocusMode
import com.nothing.procam.data.LensRole
import com.nothing.procam.ui.theme.NothingPalette
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun CameraScreen(
    uiState: CameraUiState,
    controller: ProCameraController
) {
    var showProbeSheet by remember { mutableStateOf(false) }
    var showSettingsSheet by remember { mutableStateOf(false) }
    var showPresetMenu by remember { mutableStateOf(false) }
    var showEvSlider by remember { mutableStateOf(false) }

    val statusBarPad = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val navBarPad = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(NothingPalette.Black)
    ) {
        // Persistent OpenGL ES 3.0 preview SurfaceView
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(Unit) {
                    detectTapGestures { offset ->
                        val xNorm = (offset.x / size.width.toFloat()).coerceIn(0f, 1f)
                        val yNorm = (offset.y / size.height.toFloat()).coerceIn(0f, 1f)
                        controller.tapToFocus(xNorm, yNorm)
                    }
                }
        ) {
            val viewWidthPx = with(LocalDensity.current) { maxWidth.toPx() }
            val viewHeightPx = with(LocalDensity.current) { maxHeight.toPx() }

            AndroidView(
                factory = { ctx ->
                    SurfaceView(ctx).apply {
                        holder.addCallback(object : SurfaceHolder.Callback {
                            override fun surfaceCreated(holder: SurfaceHolder) {
                                controller.attachPreviewSurface(holder.surface, width, height)
                            }

                            override fun surfaceChanged(
                                holder: SurfaceHolder,
                                format: Int,
                                width: Int,
                                height: Int
                            ) {
                                controller.updatePreviewSize(width, height)
                            }

                            override fun surfaceDestroyed(holder: SurfaceHolder) {
                                controller.attachPreviewSurface(null, 0, 0)
                            }
                        })
                    }
                },
                modifier = Modifier.fillMaxSize()
            )

            // Optional minimalist Rule-of-Thirds grid
            if (uiState.settings.gridEnabled) {
                RuleOfThirdsGrid(modifier = Modifier.fillMaxSize())
            }

            // Animated Tap-to-Focus Reticle with live AF color coding
            AnimatedVisibility(
                visible = uiState.reticle.visible,
                enter = fadeIn(),
                exit = fadeOut()
            ) {
                val reticleColor = when (uiState.reticle.state) {
                    AfVisualState.LOCKED -> NothingPalette.FocusLocked
                    AfVisualState.SCANNING -> NothingPalette.FocusScanning
                    AfVisualState.UNFOCUSED -> NothingPalette.FocusWarning
                    AfVisualState.MANUAL -> NothingPalette.NothingRed
                    AfVisualState.INACTIVE -> NothingPalette.White
                }
                val reticleSize by animateDpAsState(
                    targetValue = if (uiState.reticle.state == AfVisualState.SCANNING) 76.dp else 64.dp,
                    label = "reticleSize"
                )
                val halfPx = with(LocalDensity.current) { reticleSize.toPx() / 2f }
                val xPx = (uiState.reticle.xNorm * viewWidthPx - halfPx).roundToInt()
                val yPx = (uiState.reticle.yNorm * viewHeightPx - halfPx).roundToInt()

                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.offset { IntOffset(xPx, yPx) }
                ) {
                    Box(
                        modifier = Modifier
                            .size(reticleSize)
                            .border(1.5.dp, reticleColor, RoundedCornerShape(10.dp)),
                        contentAlignment = Alignment.Center
                    ) {
                        Box(
                            modifier = Modifier
                                .size(5.dp)
                                .clip(CircleShape)
                                .background(reticleColor)
                        )
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = uiState.reticle.state.label,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 9.sp,
                        letterSpacing = 0.8.sp,
                        color = reticleColor,
                        modifier = Modifier
                            .background(Color(0xB8000000), RoundedCornerShape(4.dp))
                            .padding(horizontal = 5.dp, vertical = 2.dp)
                    )
                }
            }
        }

        // Top subtle vignette for crisp text readability
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(140.dp)
                .background(
                    Brush.verticalGradient(
                        listOf(Color(0xCC000000), Color.Transparent)
                    )
                )
        )

        // Bottom subtle vignette for controls
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(310.dp)
                .align(Alignment.BottomCenter)
                .background(
                    Brush.verticalGradient(
                        listOf(Color.Transparent, Color(0xE6000000))
                    )
                )
        )

        // ==================== TOP HUD BAR ====================
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.TopCenter)
                .padding(top = statusBarPad + 8.dp, start = 14.dp, end = 14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Preset dropdown chip
                Box {
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .background(NothingPalette.PillBg)
                            .border(1.dp, NothingPalette.Hairline, RoundedCornerShape(50))
                            .clickable(enabled = !uiState.isRecording) { showPresetMenu = true }
                            .padding(horizontal = 12.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = uiState.settings.preset.shortLabel,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            fontSize = 12.sp,
                            color = NothingPalette.White
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = uiState.activeCodecLabel,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.sp,
                            color = NothingPalette.TextSecondary
                        )
                    }

                    DropdownMenu(
                        expanded = showPresetMenu,
                        onDismissRequest = { showPresetMenu = false },
                        modifier = Modifier.background(NothingPalette.SurfaceElevated)
                    ) {
                        uiState.availablePresets.forEach { preset ->
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = preset.label,
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = if (preset == uiState.settings.preset) FontWeight.Bold else FontWeight.Normal,
                                        color = if (preset == uiState.settings.preset) NothingPalette.NothingRed else NothingPalette.White
                                    )
                                },
                                onClick = {
                                    showPresetMenu = false
                                    controller.selectPreset(preset)
                                }
                            )
                        }
                    }
                }

                // Live measured FPS badge
                val fpsColor = when {
                    uiState.liveFps <= 0.1f -> NothingPalette.TextSecondary
                    uiState.targetFps >= 55 && uiState.liveFps < 45f -> NothingPalette.FocusWarning
                    else -> NothingPalette.FocusLocked
                }
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(NothingPalette.PillBg)
                        .border(1.dp, NothingPalette.Hairline, RoundedCornerShape(50))
                        .padding(horizontal = 10.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(fpsColor)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = if (uiState.liveFps > 0f) {
                            "${String.format(Locale.US, "%.1f", uiState.liveFps)} FPS"
                        } else {
                            "-- FPS"
                        },
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 11.sp,
                        color = fpsColor
                    )
                }

                // Right actions: Device Probe & Settings
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    TopIconButton(
                        icon = Icons.Rounded.DeveloperBoard,
                        contentDescription = "Device Probe",
                        onClick = {
                            controller.refreshDeviceProbe()
                            showProbeSheet = true
                        }
                    )
                    TopIconButton(
                        icon = Icons.Rounded.Settings,
                        contentDescription = "Settings",
                        onClick = { showSettingsSheet = true }
                    )
                }
            }

            // Secondary telemetry row: Live AF State + Mode A/B + AE/AF Lock pill
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    // AF State Badge
                    val badgeColor = when (uiState.afVisualState) {
                        AfVisualState.LOCKED -> NothingPalette.FocusLocked
                        AfVisualState.SCANNING -> NothingPalette.FocusScanning
                        AfVisualState.UNFOCUSED -> NothingPalette.FocusWarning
                        AfVisualState.MANUAL -> NothingPalette.NothingRed
                        AfVisualState.INACTIVE -> NothingPalette.TextSecondary
                    }
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .background(NothingPalette.PillBg)
                            .border(1.dp, badgeColor.copy(alpha = 0.6f), RoundedCornerShape(50))
                            .padding(horizontal = 9.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(badgeColor)
                        )
                        Spacer(modifier = Modifier.width(5.dp))
                        Text(
                            text = if (uiState.focusMode == FocusMode.AF_MANUAL) "MF" else uiState.afVisualState.label,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            fontSize = 10.sp,
                            color = badgeColor
                        )
                    }

                    // 1-Tap FORCE REAL 3.5x OPTICAL PERISCOPE button (bypasses HAL digital crop!)
                    val teleLocked = uiState.isOpticalTeleLocked
                    val teleId = uiState.mappedLenses[LensRole.TELEPHOTO_35X]?.cameraId ?: "3"
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .background(
                                if (teleLocked) NothingPalette.NothingRed.copy(alpha = 0.85f)
                                else NothingPalette.PillBg
                            )
                            .border(
                                1.dp,
                                if (teleLocked) NothingPalette.NothingRed else NothingPalette.FocusLocked.copy(alpha = 0.65f),
                                RoundedCornerShape(50)
                            )
                            .clickable { controller.toggleOpticalTeleLock() }
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(if (teleLocked) NothingPalette.White else NothingPalette.FocusLocked)
                        )
                        Spacer(modifier = Modifier.width(5.dp))
                        Text(
                            text = if (teleLocked) "LOCKED: PHY $teleId" else "LOCK 3.5× OPT",
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            fontSize = 10.sp,
                            color = if (teleLocked) NothingPalette.White else NothingPalette.FocusLocked
                        )
                    }
                }

                // AE/AF Lock toggle pill
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(
                            if (uiState.aeAfLocked) NothingPalette.FocusLocked.copy(alpha = 0.24f)
                            else NothingPalette.PillBg
                        )
                        .border(
                            1.dp,
                            if (uiState.aeAfLocked) NothingPalette.FocusLocked else NothingPalette.Hairline,
                            RoundedCornerShape(50)
                        )
                        .clickable { controller.toggleAeAfLock() }
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = if (uiState.aeAfLocked) Icons.Rounded.Lock else Icons.Rounded.LockOpen,
                        contentDescription = "AE/AF Lock",
                        tint = if (uiState.aeAfLocked) NothingPalette.FocusLocked else NothingPalette.White,
                        modifier = Modifier.size(12.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = if (uiState.aeAfLocked) "AE/AF LOCK" else "AE/AF",
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 10.sp,
                        color = if (uiState.aeAfLocked) NothingPalette.FocusLocked else NothingPalette.White
                    )
                }
            }

            // Non-blocking warning / status banner (e.g., 4K 60fps HAL cap notice)
            AnimatedVisibility(visible = uiState.bannerMessage != null) {
                uiState.bannerMessage?.let { msg ->
                    val accent = if (uiState.bannerIsWarning) NothingPalette.FocusWarning else NothingPalette.FocusLocked
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color(0xDD141418))
                            .border(1.dp, accent.copy(alpha = 0.7f), RoundedCornerShape(12.dp))
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = msg,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            color = accent,
                            modifier = Modifier.weight(1f),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        IconButton(
                            onClick = { controller.dismissBanner() },
                            modifier = Modifier.size(22.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = "Dismiss",
                                tint = NothingPalette.TextSecondary,
                                modifier = Modifier.size(14.dp)
                            )
                        }
                    }
                }
            }

            // Lens swap status pill during Mode A physical switch
            AnimatedVisibility(
                visible = uiState.isSwitchingLens,
                modifier = Modifier.align(Alignment.CenterHorizontally)
            ) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(NothingPalette.NothingRed.copy(alpha = 0.85f))
                        .padding(horizontal = 12.dp, vertical = 4.dp)
                ) {
                    Text(
                        text = if (uiState.isRecording) "HOLDING FRAME • SWAPPING ${uiState.activeLens.label}"
                        else "SWITCHING TO ${uiState.activeLens.label}",
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 10.sp,
                        letterSpacing = 0.8.sp,
                        color = NothingPalette.White
                    )
                }
            }
        }

        // ==================== BOTTOM CONTROL DECK ====================
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.BottomCenter)
                .padding(bottom = navBarPad + 16.dp, start = 16.dp, end = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Contextual Manual Focus Slider + Infinity (∞) shortcut
            AnimatedVisibility(visible = uiState.focusMode == FocusMode.AF_MANUAL) {
                val distLabel = if (uiState.manualFocusNormalized <= 0.02f) {
                    "∞"
                } else {
                    val d = uiState.currentFocusDistanceDiopters
                    if (d > 0.05f) {
                        val meters = 1f / d
                        if (meters >= 1f) String.format(Locale.US, "%.2fm", meters)
                        else String.format(Locale.US, "%.0fcm", meters * 100f)
                    } else "∞"
                }

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(NothingPalette.PillBg)
                        .border(1.dp, NothingPalette.NothingRed.copy(alpha = 0.6f), RoundedCornerShape(16.dp))
                        .padding(horizontal = 14.dp, vertical = 8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "MANUAL FOCUS  $distLabel",
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            fontSize = 11.sp,
                            color = NothingPalette.White
                        )
                        // One-tap ∞ Infinity shortcut button
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(50))
                                .background(
                                    if (uiState.manualFocusNormalized <= 0.02f) NothingPalette.NothingRed
                                    else NothingPalette.SurfaceElevated
                                )
                                .border(1.dp, NothingPalette.Hairline, RoundedCornerShape(50))
                                .clickable { controller.setFocusInfinity() }
                                .padding(horizontal = 14.dp, vertical = 5.dp)
                        ) {
                            Text(
                                text = "∞ INF",
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                fontSize = 11.sp,
                                color = NothingPalette.White
                            )
                        }
                    }
                    Slider(
                        value = uiState.manualFocusNormalized,
                        onValueChange = { controller.setManualFocusNormalized(it) },
                        valueRange = 0f..1f,
                        colors = SliderDefaults.colors(
                            thumbColor = NothingPalette.NothingRed,
                            activeTrackColor = NothingPalette.NothingRed,
                            inactiveTrackColor = NothingPalette.Hairline
                        )
                    )
                }
            }

            // Contextual Exposure Compensation (EV) Slider
            AnimatedVisibility(visible = showEvSlider && uiState.evRange.upper > uiState.evRange.lower) {
                val evDisplay = uiState.evIndex * uiState.evStep
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(NothingPalette.PillBg)
                        .border(1.dp, NothingPalette.Hairline, RoundedCornerShape(16.dp))
                        .padding(horizontal = 14.dp, vertical = 8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "EXPOSURE  ${String.format(Locale.US, "%+.1f EV", evDisplay)}",
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            fontSize = 11.sp,
                            color = NothingPalette.White
                        )
                        Text(
                            text = "RESET 0",
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            fontSize = 10.sp,
                            color = NothingPalette.AccentCyan,
                            modifier = Modifier
                                .clickable { controller.setExposureCompensation(0) }
                                .padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                    Slider(
                        value = uiState.evIndex.toFloat(),
                        onValueChange = { controller.setExposureCompensation(it.roundToInt()) },
                        valueRange = uiState.evRange.lower.toFloat()..uiState.evRange.upper.toFloat(),
                        colors = SliderDefaults.colors(
                            thumbColor = NothingPalette.White,
                            activeTrackColor = NothingPalette.White,
                            inactiveTrackColor = NothingPalette.Hairline
                        )
                    )
                }
            }

            // Focus & Exposure Quick Row (ALWAYS visible, including while recording!)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Dedicated 1-Tap AF Reset Button
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(NothingPalette.PillBg)
                        .border(1.dp, NothingPalette.FocusLocked.copy(alpha = 0.7f), RoundedCornerShape(50))
                        .clickable { controller.resetAutofocus() }
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Rounded.CenterFocusStrong,
                        contentDescription = "AF Reset",
                        tint = NothingPalette.FocusLocked,
                        modifier = Modifier.size(15.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "AF RESET",
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 11.sp,
                        color = NothingPalette.White
                    )
                }

                Spacer(modifier = Modifier.width(8.dp))

                // AF / MF Toggle Button
                val isMf = uiState.focusMode == FocusMode.AF_MANUAL
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(if (isMf) NothingPalette.NothingRed else NothingPalette.PillBg)
                        .border(
                            1.dp,
                            if (isMf) NothingPalette.NothingRed else NothingPalette.Hairline,
                            RoundedCornerShape(50)
                        )
                        .clickable { controller.toggleManualFocus() }
                        .padding(horizontal = 14.dp, vertical = 8.dp)
                ) {
                    Text(
                        text = if (isMf) "MF" else "AF / MF",
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 11.sp,
                        color = NothingPalette.White
                    )
                }

                Spacer(modifier = Modifier.width(8.dp))

                // EV Slider Toggle Button
                val evDisplay = uiState.evIndex * uiState.evStep
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(if (showEvSlider) NothingPalette.White.copy(alpha = 0.2f) else NothingPalette.PillBg)
                        .border(1.dp, NothingPalette.Hairline, RoundedCornerShape(50))
                        .clickable { showEvSlider = !showEvSlider }
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Exposure,
                        contentDescription = "Exposure",
                        tint = NothingPalette.White,
                        modifier = Modifier.size(15.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = String.format(Locale.US, "%+.1f", evDisplay),
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 11.sp,
                        color = NothingPalette.White
                    )
                }
            }

            // Nothing Camera-inspired horizontal zoom roller (0.6x – 10.0x, active before & during recording!)
            val logicalCam = uiState.probeReport?.cameras?.firstOrNull {
                it.cameraId == uiState.probeReport?.logicalMultiCameraId
            }
            ZoomRoller(
                currentZoom = uiState.activeZoomRatio,
                minZoom = logicalCam?.minZoomRatio ?: 0.6f,
                maxZoom = logicalCam?.maxZoomRatio ?: 10.0f,
                onZoomChange = { ratio -> controller.setZoomRatio(ratio) },
                onQuickStopSelected = { stopZoom ->
                    when {
                        stopZoom < 0.75f -> controller.switchLens(LensRole.ULTRAWIDE_06X)
                        stopZoom in 0.9f..1.1f -> controller.switchLens(LensRole.MAIN_1X)
                        stopZoom in 3.4f..3.6f -> controller.switchLens(LensRole.TELEPHOTO_35X)
                        else -> controller.setZoomRatio(stopZoom)
                    }
                }
            )

            // Large 0.6x / 1x / 3.5x Lens Selector Buttons — ACTIVE BEFORE & DURING RECORDING!
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .background(NothingPalette.PillBg)
                    .border(1.dp, NothingPalette.Hairline, RoundedCornerShape(50))
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                LensRole.entries.forEach { role ->
                    val selected = uiState.activeLens == role
                    val lensInfo = uiState.mappedLenses[role]
                    Box(
                        modifier = Modifier
                            .size(width = 72.dp, height = 48.dp)
                            .clip(RoundedCornerShape(50))
                            .background(
                                if (selected) NothingPalette.White else Color.Transparent
                            )
                            .clickable { controller.switchLens(role) },
                        contentAlignment = Alignment.Center
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(
                                text = role.label,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                fontSize = 15.sp,
                                color = if (selected) NothingPalette.Black else NothingPalette.White
                            )
                            if (lensInfo != null) {
                                Text(
                                    text = "${lensInfo.focalLength35mmEq.roundToInt()}mm",
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 9.sp,
                                    color = if (selected) NothingPalette.Black.copy(alpha = 0.7f)
                                    else NothingPalette.TextSecondary
                                )
                            }
                        }
                    }
                }
            }

            // Recording Timer & Record/Stop Shutter Row
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(82.dp),
                contentAlignment = Alignment.Center
            ) {
                // Left: Timer (when recording) or codec/res micro-label
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .padding(start = 6.dp)
                ) {
                    if (uiState.isRecording) {
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(50))
                                .background(NothingPalette.NothingRed.copy(alpha = 0.22f))
                                .border(1.dp, NothingPalette.NothingRed, RoundedCornerShape(50))
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(NothingPalette.NothingRed)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = formatTimer(uiState.recordingDurationMs),
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                fontSize = 13.sp,
                                color = NothingPalette.White
                            )
                        }
                    } else {
                        Column {
                            Text(
                                text = "${uiState.activeResolution.width}×${uiState.activeResolution.height}",
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.sp,
                                color = NothingPalette.TextSecondary
                            )
                            val liveId = uiState.livePhysicalCameraId ?: uiState.activeLensInfo?.cameraId
                            val expectedId = uiState.mappedLenses[uiState.activeLens]?.cameraId
                            val isOpticalMatch = liveId != null && expectedId != null && liveId == expectedId
                            val idColor = when {
                                liveId == null -> NothingPalette.TextSecondary
                                isOpticalMatch -> NothingPalette.FocusLocked
                                uiState.activeLens == LensRole.TELEPHOTO_35X -> NothingPalette.FocusWarning
                                else -> NothingPalette.TextSecondary
                            }
                            Text(
                                text = when {
                                    liveId == null -> "PHY --"
                                    isOpticalMatch -> "PHY $liveId • OPT"
                                    uiState.activeLens == LensRole.TELEPHOTO_35X -> "PHY $liveId • CROP"
                                    else -> "PHY $liveId"
                                },
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                fontSize = 10.sp,
                                color = idColor
                            )
                        }
                    }
                }

                // Center: Iconic Nothing Circular Record/Stop Button
                val innerCorner by animateDpAsState(
                    targetValue = if (uiState.isRecording) 10.dp else 30.dp,
                    label = "shutterCorner"
                )
                val innerScale by animateFloatAsState(
                    targetValue = if (uiState.isRecording) 0.56f else 0.82f,
                    label = "shutterScale"
                )
                Box(
                    modifier = Modifier
                        .size(76.dp)
                        .clip(CircleShape)
                        .border(3.dp, NothingPalette.White, CircleShape)
                        .clickable { controller.toggleRecording() },
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        modifier = Modifier
                            .size((66 * innerScale).dp)
                            .clip(RoundedCornerShape(innerCorner))
                            .background(NothingPalette.NothingRed)
                    )
                }

                // Right: Last saved clip hint
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .padding(end = 6.dp)
                ) {
                    Column(horizontalAlignment = Alignment.End) {
                        Icon(
                            imageVector = Icons.Rounded.VideoLibrary,
                            contentDescription = "Saved to Gallery",
                            tint = if (uiState.lastSavedFileName != null) NothingPalette.White else NothingPalette.TextSecondary,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = if (uiState.lastSavedFileName != null) "SAVED" else "MP4",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 9.sp,
                            color = if (uiState.lastSavedFileName != null) NothingPalette.FocusLocked else NothingPalette.TextSecondary
                        )
                    }
                }
            }
        }
    }

    if (showProbeSheet) {
        DeviceProbeSheet(
            report = uiState.probeReport,
            manualOverrides = uiState.settings.manualLensIds,
            onRefresh = { controller.refreshDeviceProbe() },
            onDismiss = { showProbeSheet = false }
        )
    }

    if (showSettingsSheet) {
        SettingsSheet(
            settings = uiState.settings,
            availablePresets = uiState.availablePresets,
            probeReport = uiState.probeReport,
            isRecording = uiState.isRecording,
            onUpdateSettings = { updated, reopen ->
                controller.updateSettings(updated, reopenCamera = reopen)
            },
            onDismiss = { showSettingsSheet = false }
        )
    }
}

@Composable
private fun TopIconButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .size(38.dp)
            .clip(CircleShape)
            .background(NothingPalette.PillBg)
            .border(1.dp, NothingPalette.Hairline, CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = NothingPalette.White,
            modifier = Modifier.size(19.dp)
        )
    }
}

@Composable
private fun RuleOfThirdsGrid(modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val lineColor = Color(0x36FFFFFF)
        val stroke = 1.dp.toPx()
        drawLine(lineColor, Offset(size.width / 3f, 0f), Offset(size.width / 3f, size.height), stroke)
        drawLine(lineColor, Offset(size.width * 2f / 3f, 0f), Offset(size.width * 2f / 3f, size.height), stroke)
        drawLine(lineColor, Offset(0f, size.height / 3f), Offset(size.width, size.height / 3f), stroke)
        drawLine(lineColor, Offset(0f, size.height * 2f / 3f), Offset(size.width, size.height * 2f / 3f), stroke)
    }
}

private fun formatTimer(durationMs: Long): String {
    val totalSeconds = (durationMs / 1000L).coerceAtLeast(0L)
    val mins = totalSeconds / 60L
    val secs = totalSeconds % 60L
    val hours = mins / 60L
    return if (hours > 0) {
        String.format(Locale.US, "%d:%02d:%02d", hours, mins % 60L, secs)
    } else {
        String.format(Locale.US, "%02d:%02d", mins, secs)
    }
}

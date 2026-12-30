package com.nothing.procam.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDropDown
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.nothing.procam.data.CameraSettings
import com.nothing.procam.data.DeviceProbeReport
import com.nothing.procam.data.LensRole
import com.nothing.procam.data.LensSwitchMode
import com.nothing.procam.data.VideoCodecType
import com.nothing.procam.data.VideoOrientationMode
import com.nothing.procam.data.VideoPreset
import com.nothing.procam.ui.theme.NothingPalette

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsSheet(
    settings: CameraSettings,
    availablePresets: List<VideoPreset>,
    probeReport: DeviceProbeReport?,
    isRecording: Boolean,
    onUpdateSettings: (CameraSettings, Boolean) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val bitrateOptions = listOf(25, 45, 60, 80, 100)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = NothingPalette.Surface,
        contentColor = NothingPalette.White,
        dragHandle = null
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.90f)
                .padding(horizontal = 18.dp, vertical = 16.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column {
                    Text(
                        text = "SETTINGS",
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 18.sp,
                        letterSpacing = 1.8.sp,
                        color = NothingPalette.White
                    )
                    Text(
                        text = if (isRecording) "Stop recording to change resolution/codec" else "Pipeline, codec & lens overrides",
                        fontSize = 12.sp,
                        color = NothingPalette.TextSecondary
                    )
                }
                IconButton(onClick = onDismiss) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "Close",
                        tint = NothingPalette.White
                    )
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(14.dp),
                modifier = Modifier.weight(1f)
            ) {
                // Lens Switching Mode (Mode A vs Mode B)
                item {
                    SettingSection(title = "MID-RECORDING LENS SWITCH MODE") {
                        LensSwitchMode.entries.forEach { mode ->
                            val selected = settings.lensSwitchMode == mode
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .border(
                                        1.dp,
                                        if (selected) NothingPalette.NothingRed else NothingPalette.Hairline,
                                        RoundedCornerShape(12.dp)
                                    )
                                    .background(
                                        if (selected) NothingPalette.NothingRed.copy(alpha = 0.14f)
                                        else NothingPalette.SurfaceElevated
                                    )
                                    .clickable {
                                        onUpdateSettings(settings.copy(lensSwitchMode = mode), !isRecording)
                                    }
                                    .padding(12.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = mode.title,
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 12.sp,
                                        color = NothingPalette.White
                                    )
                                    if (selected) {
                                        Text(
                                            text = "ACTIVE",
                                            fontFamily = FontFamily.Monospace,
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 10.sp,
                                            color = NothingPalette.NothingRed
                                        )
                                    }
                                }
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = mode.description,
                                    fontSize = 11.sp,
                                    lineHeight = 15.sp,
                                    color = NothingPalette.TextSecondary
                                )
                            }
                        }
                    }
                }

                // Video Codec
                item {
                    SettingSection(title = "VIDEO CODEC (PERSISTENT MEDIACODEC)") {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            VideoCodecType.entries.forEach { codec ->
                                val selected = settings.videoCodec == codec
                                SelectableChip(
                                    label = codec.displayName,
                                    selected = selected,
                                    enabled = !isRecording,
                                    modifier = Modifier.weight(1f),
                                    onClick = {
                                        onUpdateSettings(settings.copy(videoCodec = codec), false)
                                    }
                                )
                            }
                        }
                    }
                }

                // Video Presets
                item {
                    SettingSection(title = "RESOLUTION & FPS PRESET") {
                        val rows = availablePresets.chunked(2)
                        rows.forEach { rowPresets ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                rowPresets.forEach { preset ->
                                    SelectableChip(
                                        label = preset.label,
                                        selected = settings.preset == preset,
                                        enabled = !isRecording,
                                        modifier = Modifier.weight(1f),
                                        onClick = {
                                            onUpdateSettings(
                                                settings.copy(
                                                    preset = preset,
                                                    bitrateMbps = preset.defaultBitrateMbps
                                                ),
                                                true
                                            )
                                        }
                                    )
                                }
                                if (rowPresets.size == 1) {
                                    Spacer(modifier = Modifier.weight(1f))
                                }
                            }
                        }
                    }
                }

                // Bitrate
                item {
                    SettingSection(title = "VIDEO BITRATE (MBPS)") {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            bitrateOptions.forEach { mbps ->
                                SelectableChip(
                                    label = "${mbps}M",
                                    selected = settings.bitrateMbps == mbps,
                                    enabled = !isRecording,
                                    modifier = Modifier.weight(1f),
                                    onClick = {
                                        onUpdateSettings(settings.copy(bitrateMbps = mbps), false)
                                    }
                                )
                            }
                        }
                    }
                }

                // Video Orientation
                item {
                    SettingSection(title = "VIDEO ORIENTATION") {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            VideoOrientationMode.entries.forEach { mode ->
                                SelectableChip(
                                    label = mode.label,
                                    selected = settings.orientationMode == mode,
                                    enabled = !isRecording,
                                    modifier = Modifier.weight(1f),
                                    onClick = {
                                        onUpdateSettings(settings.copy(orientationMode = mode), false)
                                    }
                                )
                            }
                        }
                    }
                }

                // Telephoto optical switch trigger (Mode B)
                item {
                    val teleOptions = listOf(3.50f, 3.55f, 3.70f, 4.00f)
                    SettingSection(title = "3.5x OPTICAL TRIGGER (MODE B)") {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            teleOptions.forEach { ratio ->
                                SelectableChip(
                                    label = String.format("%.2fx", ratio),
                                    selected = kotlin.math.abs(settings.teleZoomRatio - ratio) < 0.02f,
                                    enabled = !isRecording,
                                    modifier = Modifier.weight(1f),
                                    onClick = {
                                        onUpdateSettings(settings.copy(teleZoomRatio = ratio), false)
                                    }
                                )
                            }
                        }
                    }
                }

                // Toggles
                item {
                    SettingSection(title = "STABILIZATION & OVERLAYS") {
                        ToggleRow(
                            title = "Electronic Stabilization (EIS)",
                            subtitle = "Works alongside hardware OIS when available",
                            checked = settings.eisEnabled,
                            onCheckedChange = {
                                onUpdateSettings(settings.copy(eisEnabled = it), false)
                            }
                        )
                        ToggleRow(
                            title = "Rule-of-Thirds Grid",
                            subtitle = "Minimal hairline composition overlay",
                            checked = settings.gridEnabled,
                            onCheckedChange = {
                                onUpdateSettings(settings.copy(gridEnabled = it), false)
                            }
                        )
                    }
                }

                // Manual Lens Camera ID Overrides
                item {
                    SettingSection(title = "MANUAL CAMERA ID OVERRIDES") {
                        Text(
                            text = "Default is AUTO (sorted by focal length from Device Probe). Override here if a physical lens ID maps differently.",
                            fontSize = 11.sp,
                            lineHeight = 15.sp,
                            color = NothingPalette.TextSecondary
                        )
                        val rearOptions = probeReport?.rearSelectableCameras.orEmpty()
                        LensRole.entries.forEach { role ->
                            LensOverrideDropdownRow(
                                role = role,
                                currentOverride = settings.manualLensIds[role],
                                mappedId = probeReport?.mappedLenses?.get(role)?.displayId(),
                                options = rearOptions.map {
                                    it.cameraId to "ID ${it.displayId()} • ${"%.1f".format(it.focalLength35mmEq)}mm • 4K ${it.max4kFps}fps"
                                },
                                enabled = !isRecording,
                                onSelect = { selectedId ->
                                    val newMap = settings.manualLensIds.toMutableMap()
                                    if (selectedId == null) newMap.remove(role) else newMap[role] = selectedId
                                    onUpdateSettings(settings.copy(manualLensIds = newMap), true)
                                }
                            )
                        }
                    }
                }

                item { Spacer(modifier = Modifier.height(18.dp)) }
            }
        }
    }
}

@Composable
private fun SettingSection(title: String, content: @Composable () -> Unit) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = title,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            fontSize = 11.sp,
            letterSpacing = 1.2.sp,
            color = NothingPalette.TextSecondary
        )
        content()
    }
}

@Composable
private fun SelectableChip(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Box(
        modifier = modifier
            .height(42.dp)
            .clip(RoundedCornerShape(10.dp))
            .border(
                1.dp,
                if (selected) NothingPalette.NothingRed else NothingPalette.Hairline,
                RoundedCornerShape(10.dp)
            )
            .background(
                if (selected) NothingPalette.NothingRed.copy(alpha = 0.2f)
                else NothingPalette.SurfaceElevated
            )
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            fontFamily = FontFamily.Monospace,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
            fontSize = 12.sp,
            color = if (!enabled) NothingPalette.TextSecondary.copy(alpha = 0.5f)
            else if (selected) NothingPalette.White else NothingPalette.TextSecondary
        )
    }
}

@Composable
private fun ToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .border(1.dp, NothingPalette.Hairline, RoundedCornerShape(12.dp))
            .background(NothingPalette.SurfaceElevated)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                color = NothingPalette.White
            )
            Text(
                text = subtitle,
                fontSize = 11.sp,
                color = NothingPalette.TextSecondary
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = NothingPalette.White,
                checkedTrackColor = NothingPalette.NothingRed,
                uncheckedThumbColor = NothingPalette.TextSecondary,
                uncheckedTrackColor = NothingPalette.Surface
            )
        )
    }
}

@Composable
private fun LensOverrideDropdownRow(
    role: LensRole,
    currentOverride: String?,
    mappedId: String?,
    options: List<Pair<String, String>>,
    enabled: Boolean,
    onSelect: (String?) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }

    Box(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .border(1.dp, NothingPalette.Hairline, RoundedCornerShape(12.dp))
                .background(NothingPalette.SurfaceElevated)
                .clickable(enabled = enabled) { expanded = true }
                .padding(horizontal = 14.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text(
                    text = "${role.label} (${role.shortTag})",
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 12.sp,
                    color = NothingPalette.White
                )
                Text(
                    text = if (currentOverride.isNullOrBlank()) {
                        "AUTO → ID ${mappedId ?: "N/A"}"
                    } else {
                        "MANUAL → ID $currentOverride"
                    },
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    color = if (currentOverride.isNullOrBlank()) NothingPalette.TextSecondary else NothingPalette.NothingRed
                )
            }
            Icon(
                imageVector = Icons.Rounded.ArrowDropDown,
                contentDescription = null,
                tint = NothingPalette.White
            )
        }

        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            modifier = Modifier.background(NothingPalette.SurfaceElevated)
        ) {
            DropdownMenuItem(
                text = {
                    Text(
                        text = "AUTO (Sort by focal length)",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                        color = NothingPalette.White
                    )
                },
                onClick = {
                    expanded = false
                    onSelect(null)
                }
            )
            options.forEach { (id, desc) ->
                DropdownMenuItem(
                    text = {
                        Text(
                            text = desc,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            color = if (currentOverride == id) NothingPalette.NothingRed else NothingPalette.White
                        )
                    },
                    onClick = {
                        expanded = false
                        onSelect(id)
                    }
                )
            }
        }
    }
}

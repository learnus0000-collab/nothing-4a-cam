package com.nothing.procam.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.nothing.procam.data.CameraLensInfo
import com.nothing.procam.data.DeviceProbeReport
import com.nothing.procam.data.LensRole
import com.nothing.procam.ui.theme.NothingPalette

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DeviceProbeSheet(
    report: DeviceProbeReport?,
    manualOverrides: Map<LensRole, String>,
    onRefresh: () -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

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
                .fillMaxHeight(0.92f)
                .padding(horizontal = 18.dp, vertical = 16.dp)
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column {
                    Text(
                        text = "DEVICE PROBE",
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 18.sp,
                        letterSpacing = 1.8.sp,
                        color = NothingPalette.White
                    )
                    Text(
                        text = "Camera2 HAL & Lens Capabilities",
                        fontSize = 12.sp,
                        color = NothingPalette.TextSecondary
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onRefresh) {
                        Icon(
                            imageVector = Icons.Rounded.Refresh,
                            contentDescription = "Refresh",
                            tint = NothingPalette.White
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
            }

            Spacer(modifier = Modifier.height(10.dp))

            // Prominent Copy Diagnostics Button
            Button(
                onClick = {
                    val text = report?.formatForClipboard(manualOverrides) ?: "No diagnostic report available"
                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(ClipData.newPlainText("Nothing ProCam Diagnostics", text))
                    Toast.makeText(context, "Diagnostics copied to clipboard!", Toast.LENGTH_SHORT).show()
                },
                colors = ButtonDefaults.buttonColors(
                    containerColor = NothingPalette.NothingRed,
                    contentColor = NothingPalette.White
                ),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.ContentCopy,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "COPY DIAGNOSTICS",
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.sp
                )
            }

            Spacer(modifier = Modifier.height(14.dp))

            if (report == null) {
                Text(
                    text = "Scanning Camera2 devices...",
                    color = NothingPalette.TextSecondary,
                    fontFamily = FontFamily.Monospace
                )
            } else {
                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    item {
                        SectionCard(title = "HARDWARE") {
                            ProbeLine("Device", "${report.manufacturer} ${report.model} (${report.device})")
                            ProbeLine("SoC / HW", "${report.socModel} / ${report.hardware}")
                            ProbeLine("Android", "${report.androidVersion} (API ${report.sdkInt})")
                            ProbeLine("Logical Multi-Cam", report.logicalMultiCameraId ?: "None detected")
                        }
                    }

                    item {
                        SectionCard(title = "AUTO-MAPPED LENS BUTTONS") {
                            LensRole.entries.forEach { role ->
                                val info = report.mappedLenses[role]
                                val isManual = !manualOverrides[role].isNullOrBlank()
                                val tag = if (isManual) "MANUAL" else "AUTO"
                                ProbeLine(
                                    label = "${role.label} [$tag]",
                                    value = if (info != null) {
                                        "ID ${info.displayId()} • ${"%.1f".format(info.focalLength35mmEq)}mm eq • 4K ${info.max4kFps}fps"
                                    } else {
                                        "UNMAPPED"
                                    }
                                )
                            }
                        }
                    }

                    item {
                        SectionCard(title = "CONCURRENT CAMERA PAIRS") {
                            if (report.concurrentPairs.isEmpty()) {
                                Text(
                                    text = "None reported by HAL (Mode A Recommended)",
                                    color = NothingPalette.TextSecondary,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 12.sp
                                )
                            } else {
                                report.concurrentPairs.forEach { pair ->
                                    Text(
                                        text = "• [${pair.joinToString(" + ")}]",
                                        color = NothingPalette.FocusLocked,
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 12.sp
                                    )
                                }
                            }
                        }
                    }

                    item {
                        Text(
                            text = "DETECTED CAMERAS (${report.cameras.size})",
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            fontSize = 12.sp,
                            letterSpacing = 1.2.sp,
                            color = NothingPalette.TextSecondary,
                            modifier = Modifier.padding(top = 4.dp)
                        )
                    }

                    items(report.cameras) { cam ->
                        CameraInfoCard(cam)
                    }

                    item { Spacer(modifier = Modifier.height(16.dp)) }
                }
            }
        }
    }
}

@Composable
private fun SectionCard(title: String, content: @Composable () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, NothingPalette.Hairline, RoundedCornerShape(14.dp))
            .background(NothingPalette.SurfaceElevated, RoundedCornerShape(14.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Text(
            text = title,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            fontSize = 11.sp,
            letterSpacing = 1.2.sp,
            color = NothingPalette.NothingRed
        )
        Spacer(modifier = Modifier.height(2.dp))
        content()
    }
}

@Composable
private fun CameraInfoCard(cam: CameraLensInfo) {
    val typeLabel = when {
        cam.isLogicalMultiCamera -> "LOGICAL MULTI"
        cam.isPhysicalSubCamera -> "PHYSICAL SUB"
        else -> "STANDARD"
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, NothingPalette.Hairline, RoundedCornerShape(14.dp))
            .background(NothingPalette.SurfaceElevated, RoundedCornerShape(14.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "ID ${cam.displayId()}",
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 14.sp,
                color = NothingPalette.White
            )
            Text(
                text = "${cam.facing} • $typeLabel",
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                color = if (cam.facing == "BACK") NothingPalette.FocusLocked else NothingPalette.TextSecondary
            )
        }
        ProbeLine("Focal Length", "${"%.2f".format(cam.focalLengthMm)}mm (~${"%.0f".format(cam.focalLength35mmEq)}mm eq) • f/${"%.2f".format(cam.aperture)}")
        ProbeLine("Min Focus", if (cam.supportsManualFocus) "${"%.2f".format(cam.minFocusDistanceDiopters)} D (~${"%.1f".format(cam.nearestFocusCm ?: 0f)}cm)" else "Fixed Focus")
        ProbeLine("Stabilization", "OIS: ${if (cam.hasOis) "YES" else "NO"}  |  EIS: ${if (cam.hasEis) "YES" else "NO"}")
        ProbeLine("Max FPS", "4K: ${cam.max4kFps}  |  2K: ${cam.max1440pFps}  |  1080p: ${cam.max1080pFps}")
        ProbeLine("Level / Ori", "${cam.hardwareLevel} • ${cam.sensorOrientation}° • Zoom ${"%.1f".format(cam.minZoomRatio)}–${"%.1f".format(cam.maxZoomRatio)}x")
        if (cam.physicalChildIds.isNotEmpty()) {
            ProbeLine("Physical IDs", cam.physicalChildIds.joinToString(", "))
        }
        Text(
            text = "AE Ranges: ${cam.supportedAeFpsRanges.joinToString(", ")}",
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp,
            color = NothingPalette.TextSecondary
        )
    }
}

@Composable
private fun ProbeLine(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = label,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            color = NothingPalette.TextSecondary
        )
        Text(
            text = value,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            color = NothingPalette.White
        )
    }
}

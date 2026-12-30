package com.nothing.procam.data

import android.graphics.Rect
import android.util.Range
import android.util.Size

enum class LensRole(val label: String, val nominalZoom: Float, val shortTag: String) {
    ULTRAWIDE_06X("0.6x", 0.6f, "UW"),
    MAIN_1X("1x", 1.0f, "WIDE"),
    TELEPHOTO_35X("3.5x", 3.5f, "TELE")
}

enum class VideoCodecType(val displayName: String, val shortLabel: String, val mimeType: String) {
    HEVC("H.265 / HEVC", "HEVC", "video/hevc"),
    AVC("H.264 / AVC", "H.264", "video/avc")
}

enum class LensSwitchMode(val title: String, val shortLabel: String, val description: String) {
    CONCURRENT_LOGICAL(
        title = "Mode B — Instant Logical Multi-Cam (Recommended)",
        shortLabel = "INSTANT",
        description = "Default for Nothing Phone (4a). Keeps CameraDevice ID 0 open and switches 0.6x / 1x / 3.5x via CONTROL_ZOOM_RATIO in <50ms with ZERO frame freeze or lag."
    ),
    PERSISTENT_EGL_SWAP(
        title = "Mode A — Persistent EGL Physical Swap",
        shortLabel = "EGL SWAP",
        description = "Fallback for phones without logical multi-cam. Holds the last EGL frame while closing and reopening physical CameraDevice IDs. Slower (~1-2s), keeps recording continuous."
    )
}

enum class VideoPreset(
    val id: String,
    val label: String,
    val shortLabel: String,
    val width: Int,
    val height: Int,
    val targetFps: Int,
    val defaultBitrateMbps: Int
) {
    UHD_4K_60("4k60", "4K 60fps", "4K 60", 3840, 2160, 60, 80),
    UHD_4K_30("4k30", "4K 30fps", "4K 30", 3840, 2160, 30, 50),
    QHD_1440_60("1440p60", "2K 60fps", "2K 60", 2560, 1440, 60, 45),
    FHD_1080_60("1080p60", "1080p 60fps", "FHD 60", 1920, 1080, 60, 28),
    FHD_1080_30("1080p30", "1080p 30fps", "FHD 30", 1920, 1080, 30, 18)
}

enum class FocusMode(val badge: String) {
    AF_CONTINUOUS("AF-C"),
    AF_TAP_LOCKED("AF LOCKED"),
    AF_MANUAL("MF")
}

enum class AfVisualState(val label: String) {
    INACTIVE("AF READY"),
    SCANNING("SCANNING"),
    LOCKED("AF LOCKED"),
    UNFOCUSED("UNFOCUSED"),
    MANUAL("MF")
}

data class CameraLensInfo(
    val cameraId: String,
    val isPhysicalSubCamera: Boolean,
    val isDirectOpenable: Boolean,
    val parentLogicalId: String?,
    val facing: String,
    val hardwareLevel: String,
    val isLogicalMultiCamera: Boolean,
    val physicalChildIds: List<String>,
    val focalLengthMm: Float,
    val focalLength35mmEq: Float,
    val aperture: Float,
    val minFocusDistanceDiopters: Float,
    val sensorOrientation: Int,
    val activeArraySize: Rect?,
    val hasOis: Boolean,
    val hasEis: Boolean,
    val supportedAfModes: List<String>,
    val supportedAeFpsRanges: List<Range<Int>>,
    val max4kFps: Int,
    val max1440pFps: Int,
    val max1080pFps: Int,
    val highSpeed4kRanges: List<Range<Int>>,
    val highSpeed1080pRanges: List<Range<Int>>,
    val supports4k: Boolean,
    val supports1440p: Boolean,
    val supports1080p: Boolean,
    val maxZoomRatio: Float,
    val minZoomRatio: Float,
    val capabilities: List<String>
) {
    val supportsManualFocus: Boolean
        get() = minFocusDistanceDiopters > 0.01f

    val nearestFocusCm: Float?
        get() = if (minFocusDistanceDiopters > 0.01f) 100f / minFocusDistanceDiopters else null

    fun displayId(): String {
        return if (isPhysicalSubCamera && !isDirectOpenable && parentLogicalId != null) {
            "$cameraId (via $parentLogicalId)"
        } else {
            cameraId
        }
    }
}

data class DeviceProbeReport(
    val timestamp: String,
    val manufacturer: String,
    val model: String,
    val device: String,
    val hardware: String,
    val socModel: String,
    val androidVersion: String,
    val sdkInt: Int,
    val cameras: List<CameraLensInfo>,
    val concurrentPairs: List<Set<String>>,
    val mappedLenses: Map<LensRole, CameraLensInfo>,
    val logicalMultiCameraId: String?
) {
    val rearSelectableCameras: List<CameraLensInfo>
        get() = cameras.filter { it.facing == "BACK" }.distinctBy { it.cameraId }

    val supports1440p60Anywhere: Boolean
        get() = rearSelectableCameras.any { it.supports1440p && it.max1440pFps >= 55 }

    fun formatForClipboard(manualOverrides: Map<LensRole, String> = emptyMap()): String {
        val sb = StringBuilder()
        sb.appendLine("=== Nothing ProCam — Device Probe ===")
        sb.appendLine("Generated: $timestamp")
        sb.appendLine("Device: $manufacturer $model ($device)")
        sb.appendLine("Hardware: $hardware | SoC: $socModel")
        sb.appendLine("Android: $androidVersion (API $sdkInt)")
        sb.appendLine("Logical Multi-Cam ID: ${logicalMultiCameraId ?: "None"}")
        sb.appendLine()
        sb.appendLine("--- Mapped Lens Buttons ---")
        LensRole.entries.forEach { role ->
            val overrideId = manualOverrides[role]
            val info = mappedLenses[role]
            val overrideNote = if (!overrideId.isNullOrBlank()) " [MANUAL: $overrideId]" else " [AUTO]"
            if (info != null) {
                sb.appendLine(
                    "${role.label}: ID ${info.displayId()} | ${"%.2f".format(info.focalLengthMm)}mm " +
                        "(~${"%.0f".format(info.focalLength35mmEq)}mm eq) | " +
                        "MFD=${"%.2f".format(info.minFocusDistanceDiopters)}D | " +
                        "4K=${info.max4kFps}fps, 1080p=${info.max1080pFps}fps$overrideNote"
                )
            } else {
                sb.appendLine("${role.label}: UNMAPPED$overrideNote")
            }
        }
        sb.appendLine()
        sb.appendLine("--- Concurrent Camera Pairs ---")
        if (concurrentPairs.isEmpty()) {
            sb.appendLine("None reported by HAL")
        } else {
            concurrentPairs.forEach { pair ->
                sb.appendLine("  [${pair.joinToString(", ")}]")
            }
        }
        sb.appendLine()
        sb.appendLine("--- All Detected Cameras (${cameras.size}) ---")
        cameras.forEach { c ->
            sb.appendLine("ID: ${c.displayId()} | Facing: ${c.facing} | Level: ${c.hardwareLevel}")
            sb.appendLine(
                "  Type: ${if (c.isPhysicalSubCamera) "PHYSICAL_SUB" else if (c.isLogicalMultiCamera) "LOGICAL_MULTI" else "STANDARD"} " +
                    "| DirectOpen: ${c.isDirectOpenable}" +
                    if (c.physicalChildIds.isNotEmpty()) " | Children: [${c.physicalChildIds.joinToString(",")}]" else ""
            )
            sb.appendLine(
                "  Optics: ${"%.2f".format(c.focalLengthMm)}mm (~${"%.0f".format(c.focalLength35mmEq)}mm eq), " +
                    "f/${"%.2f".format(c.aperture)}, Ori=${c.sensorOrientation}°, " +
                    "Zoom=[${"%.2f".format(c.minZoomRatio)}..${"%.2f".format(c.maxZoomRatio)}]"
            )
            sb.appendLine(
                "  Focus: MFD=${"%.2f".format(c.minFocusDistanceDiopters)}D " +
                    "(${c.nearestFocusCm?.let { "${"%.1f".format(it)}cm min" } ?: "Fixed"}) | " +
                    "AF Modes: [${c.supportedAfModes.joinToString(",")}]"
            )
            sb.appendLine(
                "  Stabilization: OIS=${c.hasOis}, EIS=${c.hasEis} | ActiveArray: ${c.activeArraySize?.toShortString() ?: "N/A"}"
            )
            sb.appendLine(
                "  Max FPS: 4K=${c.max4kFps}fps (sup=${c.supports4k}), " +
                    "1440p=${c.max1440pFps}fps (sup=${c.supports1440p}), " +
                    "1080p=${c.max1080pFps}fps (sup=${c.supports1080p})"
            )
            sb.appendLine("  AE FPS Ranges: ${c.supportedAeFpsRanges.joinToString(", ")}")
            if (c.highSpeed4kRanges.isNotEmpty()) {
                sb.appendLine("  HS 4K Ranges: ${c.highSpeed4kRanges.joinToString(", ")}")
            }
            if (c.highSpeed1080pRanges.isNotEmpty()) {
                sb.appendLine("  HS 1080p Ranges: ${c.highSpeed1080pRanges.joinToString(", ")}")
            }
            sb.appendLine("  Caps: [${c.capabilities.joinToString(",")}]")
            sb.appendLine()
        }
        return sb.toString().trimEnd()
    }
}

enum class VideoOrientationMode(val label: String) {
    AUTO("AUTO"),
    PORTRAIT("PORTRAIT"),
    LANDSCAPE("LANDSCAPE")
}

data class CameraSettings(
    val videoCodec: VideoCodecType = VideoCodecType.HEVC,
    val lensSwitchMode: LensSwitchMode = LensSwitchMode.CONCURRENT_LOGICAL,
    val preset: VideoPreset = VideoPreset.UHD_4K_30,
    val orientationMode: VideoOrientationMode = VideoOrientationMode.PORTRAIT,
    val teleZoomRatio: Float = 3.55f,
    val bitrateMbps: Int = 50,
    val eisEnabled: Boolean = true,
    val gridEnabled: Boolean = true,
    val manualLensIds: Map<LensRole, String> = emptyMap()
)

data class FocusReticleState(
    val xNorm: Float = 0.5f,
    val yNorm: Float = 0.5f,
    val state: AfVisualState = AfVisualState.INACTIVE,
    val visible: Boolean = false,
    val eventId: Long = 0L
)

data class CameraUiState(
    val permissionsGranted: Boolean = false,
    val activeLens: LensRole = LensRole.MAIN_1X,
    val mappedLenses: Map<LensRole, CameraLensInfo> = emptyMap(),
    val activeLensInfo: CameraLensInfo? = null,
    val livePhysicalCameraId: String? = null,
    val activeZoomRatio: Float = 1.0f,
    val isCameraOpen: Boolean = false,
    val isSwitchingLens: Boolean = false,
    val isRecording: Boolean = false,
    val recordingDurationMs: Long = 0L,
    val liveFps: Float = 0f,
    val targetFps: Int = 30,
    val activeResolution: Size = Size(3840, 2160),
    val activeCodecLabel: String = "HEVC",
    val concurrentModeActive: Boolean = false,
    val isOpticalTeleLocked: Boolean = false,
    val focusMode: FocusMode = FocusMode.AF_CONTINUOUS,
    val afVisualState: AfVisualState = AfVisualState.INACTIVE,
    val manualFocusNormalized: Float = 0f, // 0.0 = infinity, 1.0 = minFocusDistance
    val currentFocusDistanceDiopters: Float = 0f,
    val minFocusDistanceDiopters: Float = 0f,
    val aeAfLocked: Boolean = false,
    val evIndex: Int = 0,
    val evRange: Range<Int> = Range(0, 0),
    val evStep: Float = 0f,
    val reticle: FocusReticleState = FocusReticleState(),
    val bannerMessage: String? = null,
    val bannerIsWarning: Boolean = true,
    val lastSavedFileName: String? = null,
    val probeReport: DeviceProbeReport? = null,
    val settings: CameraSettings = CameraSettings(),
    val availablePresets: List<VideoPreset> = VideoPreset.entries
)

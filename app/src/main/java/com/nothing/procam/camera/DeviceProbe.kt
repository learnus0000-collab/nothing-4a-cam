package com.nothing.procam.camera

import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.params.StreamConfigurationMap
import android.os.Build
import android.util.Range
import android.util.Size
import com.nothing.procam.data.CameraLensInfo
import com.nothing.procam.data.DeviceProbeReport
import com.nothing.procam.data.LensRole
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.hypot
import kotlin.math.roundToInt

object DeviceProbe {

    private val SIZE_4K = Size(3840, 2160)
    private val SIZE_1440P = Size(2560, 1440)
    private val SIZE_1080P = Size(1920, 1080)

    fun probe(
        cameraManager: CameraManager,
        manualOverrides: Map<LensRole, String> = emptyMap()
    ): DeviceProbeReport {
        val topLevelIds = runCatching { cameraManager.cameraIdList.toList() }.getOrDefault(emptyList())
        val topLevelSet = topLevelIds.toSet()

        val allInfos = mutableListOf<CameraLensInfo>()
        val seenSubKeys = mutableSetOf<String>()

        for (id in topLevelIds) {
            val chars = runCatching { cameraManager.getCameraCharacteristics(id) }.getOrNull() ?: continue
            val logicalInfo = inspectCamera(
                cameraId = id,
                chars = chars,
                isPhysicalSubCamera = false,
                isDirectOpenable = true,
                parentLogicalId = null
            )
            allInfos.add(logicalInfo)

            if (logicalInfo.isLogicalMultiCamera && logicalInfo.physicalChildIds.isNotEmpty()) {
                for (physId in logicalInfo.physicalChildIds) {
                    val directOpen = topLevelSet.contains(physId)
                    // Avoid duplicate entries if the same physical ID appears directly later
                    val key = if (directOpen) "direct:$physId" else "sub:$id:$physId"
                    if (!seenSubKeys.add(key)) continue
                    if (directOpen) continue

                    val physChars = runCatching { cameraManager.getCameraCharacteristics(physId) }.getOrNull()
                        ?: continue
                    allInfos.add(
                        inspectCamera(
                            cameraId = physId,
                            chars = physChars,
                            isPhysicalSubCamera = true,
                            isDirectOpenable = false,
                            parentLogicalId = id
                        )
                    )
                }
            }
        }

        // Also mark top-level IDs that are referenced as physical children so the report is crystal clear
        val childIdsByParent = mutableMapOf<String, String>()
        allInfos.forEach { info ->
            if (info.isLogicalMultiCamera) {
                info.physicalChildIds.forEach { childId ->
                    childIdsByParent.putIfAbsent(childId, info.cameraId)
                }
            }
        }

        val normalizedInfos = allInfos.map { info ->
            if (!info.isPhysicalSubCamera && childIdsByParent.containsKey(info.cameraId) && !info.isLogicalMultiCamera) {
                info.copy(
                    isPhysicalSubCamera = true,
                    parentLogicalId = childIdsByParent[info.cameraId]
                )
            } else {
                info
            }
        }

        val concurrentPairs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { cameraManager.concurrentCameraIds.toList() }.getOrDefault(emptyList())
        } else {
            emptyList()
        }

        val mapped = mapRearLenses(normalizedInfos, manualOverrides)
        val logicalRear = normalizedInfos.firstOrNull {
            it.facing == "BACK" && it.isLogicalMultiCamera && it.physicalChildIds.size >= 2
        }?.cameraId

        val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        val socModel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Build.SOC_MODEL.ifBlank { Build.HARDWARE }
        } else {
            Build.HARDWARE
        }

        return DeviceProbeReport(
            timestamp = timestamp,
            manufacturer = Build.MANUFACTURER,
            model = Build.MODEL,
            device = Build.DEVICE,
            hardware = Build.HARDWARE,
            socModel = socModel,
            androidVersion = Build.VERSION.RELEASE ?: "Unknown",
            sdkInt = Build.VERSION.SDK_INT,
            cameras = normalizedInfos,
            concurrentPairs = concurrentPairs,
            mappedLenses = mapped,
            logicalMultiCameraId = logicalRear
        )
    }

    fun mapRearLenses(
        cameras: List<CameraLensInfo>,
        manualOverrides: Map<LensRole, String>
    ): Map<LensRole, CameraLensInfo> {
        val rearAll = cameras.filter { it.facing == "BACK" }
        val result = mutableMapOf<LensRole, CameraLensInfo>()

        // Candidate pool: prefer physical lenses (including sub-cameras inside logical multi-cam)
        // deduplicated by cameraId; if fewer than 3 physical lenses exist, include standard non-logical cameras.
        val physicalRear = rearAll
            .filter { it.isPhysicalSubCamera || !it.isLogicalMultiCamera }
            .distinctBy { it.cameraId }

        val candidatePool = if (physicalRear.size >= 3) {
            physicalRear
        } else {
            rearAll.distinctBy { it.cameraId }
        }

        // Deduplicate nearly identical focal lengths while preferring direct-openable lenses first
        val uniqueByFocal = candidatePool
            .sortedWith(
                compareBy<CameraLensInfo> { it.focalLength35mmEq }
                    .thenByDescending { it.isDirectOpenable }
            )
            .fold(mutableListOf<CameraLensInfo>()) { acc, cam ->
                val last = acc.lastOrNull()
                if (last == null || kotlin.math.abs(last.focalLength35mmEq - cam.focalLength35mmEq) > 3.5f) {
                    acc.add(cam)
                } else if (!last.isDirectOpenable && cam.isDirectOpenable) {
                    acc[acc.lastIndex] = cam
                }
                acc
            }

        // Sort strictly by focal length (shortest = ultrawide, middle = main, longest = tele)
        val sortedByFocal = uniqueByFocal.sortedBy { it.focalLength35mmEq }
        val fallback = rearAll.firstOrNull { it.isDirectOpenable } ?: rearAll.firstOrNull()

        when {
            sortedByFocal.size >= 3 -> {
                result[LensRole.ULTRAWIDE_06X] = sortedByFocal.first()
                // Choose the lens closest to ~24-28mm eq for 1x main
                val mainCandidates = sortedByFocal.subList(1, sortedByFocal.size - 1)
                result[LensRole.MAIN_1X] = mainCandidates.minByOrNull {
                    kotlin.math.abs(it.focalLength35mmEq - 24f)
                } ?: sortedByFocal[1]
                result[LensRole.TELEPHOTO_35X] = sortedByFocal.last()
            }
            sortedByFocal.size == 2 -> {
                result[LensRole.ULTRAWIDE_06X] = sortedByFocal[0]
                result[LensRole.MAIN_1X] = sortedByFocal[1]
                result[LensRole.TELEPHOTO_35X] = sortedByFocal[1]
            }
            sortedByFocal.size == 1 -> {
                LensRole.entries.forEach { result[it] = sortedByFocal[0] }
            }
            fallback != null -> {
                LensRole.entries.forEach { result[it] = fallback }
            }
        }

        // Apply manual overrides from Settings if the user picked specific camera IDs
        LensRole.entries.forEach { role ->
            val overrideId = manualOverrides[role]?.trim()
            if (!overrideId.isNullOrEmpty()) {
                val matched = cameras.firstOrNull { it.cameraId == overrideId }
                if (matched != null) {
                    result[role] = matched
                }
            }
        }

        return result
    }

    private fun inspectCamera(
        cameraId: String,
        chars: CameraCharacteristics,
        isPhysicalSubCamera: Boolean,
        isDirectOpenable: Boolean,
        parentLogicalId: String?
    ): CameraLensInfo {
        val facing = when (chars.get(CameraCharacteristics.LENS_FACING)) {
            CameraCharacteristics.LENS_FACING_BACK -> "BACK"
            CameraCharacteristics.LENS_FACING_FRONT -> "FRONT"
            CameraCharacteristics.LENS_FACING_EXTERNAL -> "EXTERNAL"
            else -> "UNKNOWN"
        }

        val hardwareLevel = when (chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)) {
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
            else -> "UNKNOWN"
        }

        val capsRaw = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
        val capNames = capsRaw.map { capabilityName(it) }
        val isLogicalMulti = capsRaw.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA)
        val physicalChildIds = runCatching {
            if (isLogicalMulti) chars.physicalCameraIds.toList().sorted() else emptyList()
        }.getOrDefault(emptyList())

        val focalLengths = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
        val focalLengthMm = focalLengths?.firstOrNull() ?: 0f

        val sensorSize = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val focalLength35mmEq = if (sensorSize != null && sensorSize.width > 0f && sensorSize.height > 0f && focalLengthMm > 0f) {
            val diag = hypot(sensorSize.width.toDouble(), sensorSize.height.toDouble()).toFloat()
            val fullFrameDiag = 43.2666f
            focalLengthMm * (fullFrameDiag / diag)
        } else {
            focalLengthMm * 7.2f // Fallback rough phone crop factor
        }

        val aperture = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull() ?: 0f
        val minFocusDistance = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        val sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val activeArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)

        val oisModes = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION) ?: IntArray(0)
        val hasOis = oisModes.contains(CameraCharacteristics.LENS_OPTICAL_STABILIZATION_MODE_ON)

        val eisModes = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES) ?: IntArray(0)
        val hasEis = eisModes.contains(CameraCharacteristics.CONTROL_VIDEO_STABILIZATION_MODE_ON)

        val afModesRaw = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: IntArray(0)
        val afModes = afModesRaw.map { afModeName(it) }

        val aeFpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.toList() ?: emptyList()

        val zoomRange = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
        } else null
        val minZoom = zoomRange?.lower ?: 1.0f
        val maxZoom = zoomRange?.upper ?: (chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1.0f)

        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val (sup4k, max4kFps, hs4k) = inspectResolutionFps(map, SIZE_4K, aeFpsRanges)
        val (sup1440, max1440Fps, _) = inspectResolutionFps(map, SIZE_1440P, aeFpsRanges)
        val (sup1080, max1080Fps, hs1080) = inspectResolutionFps(map, SIZE_1080P, aeFpsRanges)

        return CameraLensInfo(
            cameraId = cameraId,
            isPhysicalSubCamera = isPhysicalSubCamera,
            isDirectOpenable = isDirectOpenable,
            parentLogicalId = parentLogicalId,
            facing = facing,
            hardwareLevel = hardwareLevel,
            isLogicalMultiCamera = isLogicalMulti,
            physicalChildIds = physicalChildIds,
            focalLengthMm = focalLengthMm,
            focalLength35mmEq = focalLength35mmEq,
            aperture = aperture,
            minFocusDistanceDiopters = minFocusDistance,
            sensorOrientation = sensorOrientation,
            activeArraySize = activeArray,
            hasOis = hasOis,
            hasEis = hasEis,
            supportedAfModes = afModes,
            supportedAeFpsRanges = aeFpsRanges,
            max4kFps = max4kFps,
            max1440pFps = max1440Fps,
            max1080pFps = max1080Fps,
            highSpeed4kRanges = hs4k,
            highSpeed1080pRanges = hs1080,
            supports4k = sup4k,
            supports1440p = sup1440,
            supports1080p = sup1080,
            maxZoomRatio = maxZoom,
            minZoomRatio = minZoom,
            capabilities = capNames
        )
    }

    private data class ResFpsResult(
        val supported: Boolean,
        val maxFps: Int,
        val highSpeedRanges: List<Range<Int>>
    )

    private fun inspectResolutionFps(
        map: StreamConfigurationMap?,
        targetSize: Size,
        aeFpsRanges: List<Range<Int>>
    ): ResFpsResult {
        if (map == null) return ResFpsResult(false, 0, emptyList())

        val standardSizes = runCatching {
            map.getOutputSizes(SurfaceTexture::class.java)?.toList()
        }.getOrNull().orEmpty()

        val supportedStandard = standardSizes.any { it.width == targetSize.width && it.height == targetSize.height }

        val minDurationNs = if (supportedStandard) {
            runCatching { map.getOutputMinFrameDuration(SurfaceTexture::class.java, targetSize) }
                .getOrDefault(0L)
        } else 0L

        val durationFps = if (minDurationNs > 0L) {
            (1_000_000_000.0 / minDurationNs.toDouble()).roundToInt()
        } else 0

        val hsRanges = runCatching {
            val hsSizes = map.highSpeedVideoSizes?.toList().orEmpty()
            if (hsSizes.any { it.width == targetSize.width && it.height == targetSize.height }) {
                map.getHighSpeedVideoFpsRangesFor(targetSize)?.toList().orEmpty()
            } else {
                emptyList()
            }
        }.getOrDefault(emptyList())

        val hsMax = hsRanges.maxOfOrNull { it.upper } ?: 0
        val aeMax = aeFpsRanges.maxOfOrNull { it.upper } ?: 30

        val effectiveMax = when {
            durationFps > 0 -> durationFps.coerceAtMost(maxOf(aeMax, hsMax))
            supportedStandard -> minOf(30, aeMax)
            hsMax > 0 -> hsMax
            else -> 0
        }

        return ResFpsResult(
            supported = supportedStandard || hsRanges.isNotEmpty(),
            maxFps = effectiveMax,
            highSpeedRanges = hsRanges
        )
    }

    private fun afModeName(mode: Int): String = when (mode) {
        CameraCharacteristics.CONTROL_AF_MODE_OFF -> "OFF"
        CameraCharacteristics.CONTROL_AF_MODE_AUTO -> "AUTO"
        CameraCharacteristics.CONTROL_AF_MODE_MACRO -> "MACRO"
        CameraCharacteristics.CONTROL_AF_MODE_CONTINUOUS_VIDEO -> "CONT_VIDEO"
        CameraCharacteristics.CONTROL_AF_MODE_CONTINUOUS_PICTURE -> "CONT_PIC"
        CameraCharacteristics.CONTROL_AF_MODE_EDOF -> "EDOF"
        else -> "MODE_$mode"
    }

    private fun capabilityName(cap: Int): String = when (cap) {
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE -> "BACKWARD_COMPAT"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR -> "MANUAL_SENSOR"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING -> "MANUAL_PP"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW -> "RAW"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_READ_SENSOR_SETTINGS -> "READ_SETTINGS"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BURST_CAPTURE -> "BURST"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_CONSTRAINED_HIGH_SPEED_VIDEO -> "HIGH_SPEED"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA -> "LOGICAL_MULTI"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_DYNAMIC_RANGE_TEN_BIT -> "10BIT_HDR"
        else -> "CAP_$cap"
    }
}

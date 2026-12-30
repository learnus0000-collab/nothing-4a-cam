package com.nothing.procam.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Rect
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraConstrainedHighSpeedCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.OrientationEventListener
import android.view.Surface
import com.nothing.procam.data.AfVisualState
import com.nothing.procam.data.CameraLensInfo
import com.nothing.procam.data.CameraSettings
import com.nothing.procam.data.CameraUiState
import com.nothing.procam.data.DeviceProbeReport
import com.nothing.procam.data.FocusMode
import com.nothing.procam.data.FocusReticleState
import com.nothing.procam.data.LensRole
import com.nothing.procam.data.LensSwitchMode
import com.nothing.procam.data.SettingsStore
import com.nothing.procam.data.VideoOrientationMode
import com.nothing.procam.data.VideoPreset
import com.nothing.procam.encoder.MediaCodecRecorder
import com.nothing.procam.gl.EglVideoPipeline
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Low-level Camera2 controller engineered for the Nothing Phone (4a):
 * - Mode A (Default): Persistent EGL Physical Swap (closes old CameraDevice, opens target lens ID,
 *   keeps MediaCodec + AudioRecord + MediaMuxer running continuously with held EGL frame & monotonic PTS).
 * - Mode B: Concurrent / Logical Multi-Camera switching using CONTROL_ZOOM_RATIO when supported,
 *   falling back transparently to Mode A if unavailable.
 * - Bulletproof AF: tap-to-focus with 2s timeout recovery, 1-tap AF Reset mid-recording,
 *   and MF mode (0.0f Infinity to LENS_INFO_MINIMUM_FOCUS_DISTANCE) + ∞ shortcut.
 * - 4K 60fps negotiation with live measured FPS HUD and zero-crash HAL cap fallback.
 */
class ProCameraController(private val context: Context) {

    private val tag = "ProCameraController"
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val settingsStore = SettingsStore(context)
    private val recorder = MediaCodecRecorder(context)

    private val _uiState = MutableStateFlow(CameraUiState(settings = settingsStore.load()))
    val uiState: StateFlow<CameraUiState> = _uiState.asStateFlow()

    private val eglPipeline = EglVideoPipeline(
        onLiveFpsUpdated = { fps -> handleLiveFpsUpdate(fps) },
        onFirstFrameAfterSwap = { handleFirstFrameAfterSwap() }
    )

    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var cameraExecutor: Executor = Executor { it.run() }

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var openedCameraId: String? = null
    private var activePhysicalOutputId: String? = null
    private var activeCharacteristics: CameraCharacteristics? = null
    private var activeArraySize: Rect = Rect(0, 0, 4000, 3000)
    private var isUsingLogicalZoomMode: Boolean = false
    private var currentZoomRatio: Float = 1.0f

    private var previewWidth: Int = 1080
    private var previewHeight: Int = 2400
    private var deviceOrientationDeg: Int = 0
    private var recordingOrientationHint: Int = 90
    private var orientationListener: OrientationEventListener? = null

    private var probeReport: DeviceProbeReport? = null
    private var currentRequestBuilder: CaptureRequest.Builder? = null
    private var activeStreamSize: Size = Size(3840, 2160)
    private var activeTargetFpsRange: Range<Int> = Range(30, 30)
    private var activeEffectiveFps: Int = 30
    private var currentAfRegions: Array<MeteringRectangle>? = null
    private var currentAeRegions: Array<MeteringRectangle>? = null

    private var recordingStartRealtimeMs: Long = 0L
    private var lastAfUiEmitMs: Long = 0L
    private var lastTapCheckMs: Long = 0L
    private var reticleEventSeq = AtomicLong(0L)
    private var tapFocusTimeoutRunnable: Runnable? = null
    private var afResetPulseRunnable: Runnable? = null
    private var hideReticleRunnable: Runnable? = null
    private var fpsCheckRunnable: Runnable? = null
    private var timerRunnable: Runnable? = null
    private var bannerClearRunnable: Runnable? = null

    private val isSwitching = AtomicBoolean(false)
    private val isOpeningCamera = AtomicBoolean(false)
    private val isReleased = AtomicBoolean(false)

    // For keeping track of 4K60 cap detection
    private var requestedFpsAtOpen: Int = 30
    private var streamStartedAtMs: Long = 0L
    private var capBannerShownForSession: Boolean = false

    private val captureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult
        ) {
            val afState = result.get(CaptureResult.CONTROL_AF_STATE)
            val focusDist = result.get(CaptureResult.LENS_FOCUS_DISTANCE)
            val now = SystemClock.elapsedRealtime()

            val state = _uiState.value
            val visual = mapAfState(afState, state.focusMode)

            // If we are in tap-to-focus scan, unlock cleanly once locked or not-focused-locked
            if (state.focusMode == FocusMode.AF_TAP_LOCKED &&
                now - lastTapCheckMs > 200L &&
                (afState == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                    afState == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED)
            ) {
                cancelTapTimeout()
                if (state.aeAfLocked) {
                    _uiState.update {
                        it.copy(
                            afVisualState = if (afState == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED) {
                                AfVisualState.LOCKED
                            } else {
                                AfVisualState.UNFOCUSED
                            },
                            reticle = it.reticle.copy(
                                state = if (afState == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED) {
                                    AfVisualState.LOCKED
                                } else {
                                    AfVisualState.UNFOCUSED
                                }
                            )
                        )
                    }
                } else {
                    // Brief lock feedback, then return smoothly to CONTINUOUS_VIDEO
                    val lockedVisual = if (afState == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED) {
                        AfVisualState.LOCKED
                    } else {
                        AfVisualState.UNFOCUSED
                    }
                    _uiState.update {
                        it.copy(
                            afVisualState = lockedVisual,
                            reticle = it.reticle.copy(state = lockedVisual)
                        )
                    }
                    cameraHandler?.postDelayed({
                        if (!_uiState.value.aeAfLocked && _uiState.value.focusMode == FocusMode.AF_TAP_LOCKED) {
                            returnToContinuousAf(clearRegions = (afState == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED))
                        }
                    }, 450L)
                }
                lastTapCheckMs = now
            }

            // Throttle UI updates (~10Hz) to keep Compose buttery smooth
            if (now - lastAfUiEmitMs >= 100L) {
                lastAfUiEmitMs = now
                val activePhysId = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    runCatching { result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID) }.getOrNull()
                } else null
                _uiState.update { curr ->
                    curr.copy(
                        livePhysicalCameraId = activePhysId ?: curr.livePhysicalCameraId,
                        afVisualState = if (curr.focusMode == FocusMode.AF_MANUAL) {
                            AfVisualState.MANUAL
                        } else if (curr.focusMode == FocusMode.AF_TAP_LOCKED && curr.aeAfLocked &&
                            curr.afVisualState == AfVisualState.LOCKED
                        ) {
                            AfVisualState.LOCKED
                        } else {
                            visual
                        },
                        currentFocusDistanceDiopters = focusDist ?: curr.currentFocusDistanceDiopters
                    )
                }
            }
        }
    }

    fun initialize(permissionsGranted: Boolean) {
        if (cameraThread == null) {
            val thread = HandlerThread("Camera2Thread", android.os.Process.THREAD_PRIORITY_MORE_FAVORABLE)
            thread.start()
            val handler = Handler(thread.looper)
            cameraThread = thread
            cameraHandler = handler
            cameraExecutor = Executor { runnable -> handler.post(runnable) }
        }

        val settings = settingsStore.load()
        val report = DeviceProbe.probe(cameraManager, settings.manualLensIds)
        probeReport = report

        val presets = buildAvailablePresets(report)
        val initialPreset = if (presets.contains(settings.preset)) settings.preset else VideoPreset.UHD_4K_30

        _uiState.update {
            it.copy(
                permissionsGranted = permissionsGranted,
                probeReport = report,
                mappedLenses = report.mappedLenses,
                settings = settings.copy(preset = initialPreset),
                targetFps = initialPreset.targetFps,
                activeResolution = Size(initialPreset.width, initialPreset.height),
                activeCodecLabel = settings.videoCodec.shortLabel,
                availablePresets = presets
            )
        }

        startOrientationListener()

        if (permissionsGranted) {
            eglPipeline.start(initialPreset.width, initialPreset.height)
            openActiveLens()
        }
    }

    fun onPermissionsGranted() {
        val alreadyStarted = _uiState.value.permissionsGranted
        _uiState.update { it.copy(permissionsGranted = true) }
        if (!alreadyStarted) {
            val report = DeviceProbe.probe(cameraManager, _uiState.value.settings.manualLensIds)
            probeReport = report
            _uiState.update {
                it.copy(
                    probeReport = report,
                    mappedLenses = report.mappedLenses,
                    availablePresets = buildAvailablePresets(report)
                )
            }
            val preset = _uiState.value.settings.preset
            eglPipeline.start(preset.width, preset.height)
            openActiveLens()
        }
    }

    fun attachPreviewSurface(surface: Surface?, width: Int, height: Int) {
        previewWidth = width.coerceAtLeast(1)
        previewHeight = height.coerceAtLeast(1)
        eglPipeline.setPreviewSurface(surface, previewWidth, previewHeight)
    }

    fun updatePreviewSize(width: Int, height: Int) {
        previewWidth = width.coerceAtLeast(1)
        previewHeight = height.coerceAtLeast(1)
        eglPipeline.updatePreviewSize(previewWidth, previewHeight)
    }

    fun onResume() {
        if (_uiState.value.permissionsGranted && cameraDevice == null && !isOpeningCamera.get() && !isReleased.get()) {
            val preset = _uiState.value.settings.preset
            eglPipeline.start(preset.width, preset.height)
            openActiveLens()
        }
    }

    fun onPause() {
        if (_uiState.value.isRecording) {
            stopRecording()
        }
        closeCameraSync()
    }

    fun release() {
        isReleased.set(true)
        orientationListener?.disable()
        orientationListener = null
        if (_uiState.value.isRecording) {
            stopRecording()
        }
        cameraHandler?.removeCallbacksAndMessages(null)
        closeCameraSync()
        eglPipeline.release()
        cameraThread?.quitSafely()
        cameraThread = null
        cameraHandler = null
    }

    fun switchLens(role: LensRole) {
        val currentState = _uiState.value
        val targetInfo = currentState.mappedLenses[role]
        if (targetInfo == null) {
            showBanner("No camera lens mapped to ${role.label}", isWarning = true)
            return
        }
        if (role == currentState.activeLens && cameraDevice != null && !isSwitching.get()) {
            return
        }
        if (isSwitching.getAndSet(true)) return

        val wasTeleLocked = currentState.isOpticalTeleLocked
        _uiState.update {
            it.copy(
                activeLens = role,
                isSwitchingLens = true,
                isOpticalTeleLocked = if (role == LensRole.TELEPHOTO_35X) it.isOpticalTeleLocked else false
            )
        }

        cameraHandler?.post {
            try {
                val useModeB = _uiState.value.settings.lensSwitchMode == LensSwitchMode.CONCURRENT_LOGICAL
                val logicalId = probeReport?.logicalMultiCameraId

                // If leaving LOCK 3.5x (hard physical ID 3) back to 0.6x/1x, swap session in-place without closing CameraDevice 0!
                if (wasTeleLocked && role != LensRole.TELEPHOTO_35X && logicalId != null && cameraDevice != null && openedCameraId == logicalId) {
                    if (_uiState.value.isRecording) {
                        eglPipeline.beginLensHold()
                    }
                    runCatching { captureSession?.stopRepeating() }
                    runCatching { captureSession?.close() }
                    captureSession = null
                    currentRequestBuilder = null
                    val ratio = computeLogicalZoomRatio(role, targetInfo, probeReport)
                    isUsingLogicalZoomMode = true
                    activePhysicalOutputId = null
                    currentZoomRatio = ratio
                    _uiState.update {
                        it.copy(
                            activeLensInfo = targetInfo,
                            minFocusDistanceDiopters = targetInfo.minFocusDistanceDiopters,
                            concurrentModeActive = true,
                            activeZoomRatio = ratio
                        )
                    }
                    createCaptureSession(
                        camera = cameraDevice!!,
                        physicalOutputId = null,
                        lensInfo = targetInfo,
                        zoomRatio = ratio,
                        fallbackTo30Fps = false
                    )
                    return@post
                }

                // Mode B: Seamless logical multi-camera zoom ratio switch (no camera close/reopen!)
                if (useModeB && logicalId != null && cameraDevice != null && openedCameraId == logicalId && isUsingLogicalZoomMode) {
                    val ratio = computeLogicalZoomRatio(role, targetInfo, probeReport)
                    applyLogicalZoomRatio(ratio, targetInfo)
                    _uiState.update {
                        it.copy(
                            activeLensInfo = targetInfo,
                            minFocusDistanceDiopters = targetInfo.minFocusDistanceDiopters,
                            concurrentModeActive = true,
                            isSwitchingLens = false
                        )
                    }
                    isSwitching.set(false)
                    return@post
                }

                // If Mode B was selected and we aren't on the logical multi-cam yet, check if we should open it
                if (useModeB && logicalId != null && supportsLogicalMultiCamZoom(logicalId, targetInfo)) {
                    if (currentState.isRecording) {
                        eglPipeline.beginLensHold()
                    }
                    closeCameraInternal()
                    val ratio = computeLogicalZoomRatio(role, targetInfo, probeReport)
                    openCameraInternal(
                        openId = logicalId,
                        physicalOutputId = null,
                        lensInfo = targetInfo,
                        useLogicalZoom = true,
                        initialZoomRatio = ratio
                    )
                    _uiState.update { it.copy(concurrentModeActive = true) }
                    return@post
                } else if (useModeB) {
                    showBanner("Mode B unavailable on this pair — using Mode A EGL Swap", isWarning = false, durationMs = 2800L)
                }

                // Mode A (Default): Persistent EGL Physical Swap
                // Hold last sharp RGBA frame in EGL and keep pumping MediaCodec at target FPS!
                if (_uiState.value.isRecording) {
                    eglPipeline.beginLensHold()
                }
                closeCameraInternal()
                val openId = if (targetInfo.isDirectOpenable) {
                    targetInfo.cameraId
                } else {
                    targetInfo.parentLogicalId ?: targetInfo.cameraId
                }
                val physOut = if (!targetInfo.isDirectOpenable && targetInfo.parentLogicalId != null) {
                    targetInfo.cameraId
                } else null

                _uiState.update { it.copy(concurrentModeActive = false) }
                openCameraInternal(
                    openId = openId,
                    physicalOutputId = physOut,
                    lensInfo = targetInfo,
                    useLogicalZoom = false,
                    initialZoomRatio = 1.0f
                )
            } catch (t: Throwable) {
                Log.e(tag, "Lens switch failed", t)
                eglPipeline.endLensHold()
                _uiState.update { it.copy(isSwitchingLens = false) }
                isSwitching.set(false)
                showBanner("Lens switch failed: ${t.message}", isWarning = true)
            }
        }
    }

    /**
     * Hard-locks the capture stream directly to the REAL physical 3.5x periscope sensor (ID 3)
     * via OutputConfiguration.setPhysicalCameraId("3") on the already-open CameraDevice 0 —
     * bypassing Qualcomm/Nothing HAL's refusal to switch to telephoto in dim light, close focus,
     * or high-speed sessions. Keeps CameraDevice 0 open so switching is fast (~250ms) and
     * recording never stops!
     */
    fun toggleOpticalTeleLock() {
        val currentState = _uiState.value
        val teleInfo = currentState.mappedLenses[LensRole.TELEPHOTO_35X]
        if (teleInfo == null) {
            showBanner("No 3.5x telephoto lens detected", isWarning = true)
            return
        }
        val logicalId = probeReport?.logicalMultiCameraId
        if (logicalId == null) {
            showBanner("Logical multi-camera not available", isWarning = true)
            return
        }

        val lockOn = !currentState.isOpticalTeleLocked
        if (isSwitching.getAndSet(true)) return

        _uiState.update {
            it.copy(
                isOpticalTeleLocked = lockOn,
                isSwitchingLens = true,
                activeLens = if (lockOn) LensRole.TELEPHOTO_35X else it.activeLens,
                activeZoomRatio = if (lockOn) 3.5f else 1.0f
            )
        }

        cameraHandler?.post {
            try {
                if (_uiState.value.isRecording) {
                    eglPipeline.beginLensHold()
                }
                val cam = cameraDevice
                if (cam != null && openedCameraId == logicalId) {
                    // Fast in-place session swap: DO NOT close/reopen CameraDevice 0!
                    runCatching { captureSession?.stopRepeating() }
                    runCatching { captureSession?.close() }
                    captureSession = null
                    currentRequestBuilder = null

                    if (lockOn) {
                        isUsingLogicalZoomMode = false
                        activePhysicalOutputId = teleInfo.cameraId
                        currentZoomRatio = 1.0f
                        _uiState.update {
                            it.copy(
                                activeLens = LensRole.TELEPHOTO_35X,
                                activeLensInfo = teleInfo,
                                minFocusDistanceDiopters = teleInfo.minFocusDistanceDiopters,
                                concurrentModeActive = false,
                                livePhysicalCameraId = teleInfo.cameraId
                            )
                        }
                        createCaptureSession(
                            camera = cam,
                            physicalOutputId = teleInfo.cameraId,
                            lensInfo = teleInfo,
                            zoomRatio = 1.0f,
                            fallbackTo30Fps = false
                        )
                        showBanner(
                            "FORCED real 3.5x optical lens (ID ${teleInfo.cameraId})",
                            isWarning = false,
                            durationMs = 2600L
                        )
                    } else {
                        val targetRole = _uiState.value.activeLens
                        val targetInfo = _uiState.value.mappedLenses[targetRole] ?: teleInfo
                        val ratio = computeLogicalZoomRatio(targetRole, targetInfo, probeReport)
                        isUsingLogicalZoomMode = true
                        activePhysicalOutputId = null
                        currentZoomRatio = ratio
                        _uiState.update {
                            it.copy(
                                activeLensInfo = targetInfo,
                                minFocusDistanceDiopters = targetInfo.minFocusDistanceDiopters,
                                concurrentModeActive = true,
                                activeZoomRatio = ratio
                            )
                        }
                        createCaptureSession(
                            camera = cam,
                            physicalOutputId = null,
                            lensInfo = targetInfo,
                            zoomRatio = ratio,
                            fallbackTo30Fps = false
                        )
                    }
                } else {
                    // Cold fallback if CameraDevice 0 isn't open yet
                    closeCameraInternal()
                    if (lockOn) {
                        _uiState.update { it.copy(concurrentModeActive = false) }
                        openCameraInternal(
                            openId = logicalId,
                            physicalOutputId = teleInfo.cameraId,
                            lensInfo = teleInfo,
                            useLogicalZoom = false,
                            initialZoomRatio = 1.0f
                        )
                    } else {
                        val targetInfo = _uiState.value.mappedLenses[LensRole.MAIN_1X] ?: teleInfo
                        _uiState.update { it.copy(concurrentModeActive = true) }
                        openCameraInternal(
                            openId = logicalId,
                            physicalOutputId = null,
                            lensInfo = targetInfo,
                            useLogicalZoom = true,
                            initialZoomRatio = 1.0f
                        )
                    }
                }
            } catch (t: Throwable) {
                Log.e(tag, "toggleOpticalTeleLock failed", t)
                eglPipeline.endLensHold()
                isSwitching.set(false)
                _uiState.update { it.copy(isSwitchingLens = false, isOpticalTeleLocked = false) }
                showBanner("Could not lock 3.5x lens: ${t.message}", isWarning = true)
            }
        }
    }

    /**
     * Smooth continuous zoom (0.6x .. 10.0x) used by the Nothing-style Zoom Roller.
     * - In Mode B: applies CONTROL_ZOOM_RATIO directly on Logical Multi-Cam ID 0 (<50ms).
     * - When LOCK 3.5x (physical ID 3) is active: maps 3.5x..10x directly onto ID 3's own
     *   optical zoom range (1.0x..2.86x), keeping the REAL periscope lens locked!
     */
    fun setZoomRatio(ratio: Float) {
        val logicalId = probeReport?.logicalMultiCameraId
        val logicalCam = probeReport?.cameras?.firstOrNull { it.cameraId == logicalId }
        val minZoom = logicalCam?.minZoomRatio ?: 0.6f
        val maxZoom = logicalCam?.maxZoomRatio ?: 10.0f
        val targetRatio = ratio.coerceIn(minZoom, maxZoom)

        if (_uiState.value.isOpticalTeleLocked) {
            // Stay locked on REAL physical ID 3! Map 3.5x..10x onto ID 3 zoom [1.0..2.86]
            val clampedDisplay = targetRatio.coerceIn(3.5f, maxZoom)
            val physZoom = (clampedDisplay / 3.5f).coerceIn(1.0f, 8.0f)
            _uiState.update { it.copy(activeZoomRatio = clampedDisplay) }
            cameraHandler?.post {
                val builder = currentRequestBuilder ?: return@post
                val session = captureSession ?: return@post
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    runCatching {
                        builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, physZoom)
                        submitRepeating(session, builder)
                    }.onFailure { Log.w(tag, "setZoomRatio (locked tele) failed", it) }
                }
            }
            return
        }

        // Infer matching LensRole pill highlight
        val inferredRole = when {
            targetRatio < 0.85f -> LensRole.ULTRAWIDE_06X
            targetRatio >= _uiState.value.settings.teleZoomRatio - 0.10f -> LensRole.TELEPHOTO_35X
            else -> LensRole.MAIN_1X
        }
        val inferredInfo = _uiState.value.mappedLenses[inferredRole]

        _uiState.update {
            it.copy(
                activeZoomRatio = targetRatio,
                activeLens = inferredRole,
                activeLensInfo = inferredInfo ?: it.activeLensInfo,
                minFocusDistanceDiopters = inferredInfo?.minFocusDistanceDiopters ?: it.minFocusDistanceDiopters
            )
        }

        cameraHandler?.post {
            val builder = currentRequestBuilder ?: return@post
            val session = captureSession ?: return@post
            if (isUsingLogicalZoomMode && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                try {
                    val range = activeCharacteristics?.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
                    val clamped = if (range != null) targetRatio.coerceIn(range.lower, range.upper) else targetRatio
                    currentZoomRatio = clamped
                    builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, clamped)
                    submitRepeating(session, builder)
                } catch (t: Throwable) {
                    Log.w(tag, "setZoomRatio failed", t)
                }
            } else if (logicalId != null) {
                switchLens(inferredRole)
            }
        }
    }

    fun selectPreset(preset: VideoPreset) {
        if (_uiState.value.isRecording) {
            showBanner("Stop recording before changing resolution/FPS", isWarning = true)
            return
        }
        val updated = _uiState.value.settings.copy(
            preset = preset,
            bitrateMbps = preset.defaultBitrateMbps
        )
        settingsStore.save(updated)
        _uiState.update {
            it.copy(
                settings = updated,
                targetFps = preset.targetFps,
                activeResolution = Size(preset.width, preset.height),
                bannerMessage = null
            )
        }
        capBannerShownForSession = false
        openActiveLens()
    }

    fun updateSettings(newSettings: CameraSettings, reopenCamera: Boolean = false) {
        settingsStore.save(newSettings)
        val report = DeviceProbe.probe(cameraManager, newSettings.manualLensIds)
        probeReport = report
        _uiState.update {
            it.copy(
                settings = newSettings,
                mappedLenses = report.mappedLenses,
                probeReport = report,
                targetFps = newSettings.preset.targetFps,
                activeCodecLabel = newSettings.videoCodec.shortLabel,
                availablePresets = buildAvailablePresets(report)
            )
        }
        if (reopenCamera && !_uiState.value.isRecording && _uiState.value.permissionsGranted) {
            openActiveLens()
        } else {
            cameraHandler?.post {
                applyEisSetting()
            }
        }
    }

    fun refreshDeviceProbe() {
        val report = DeviceProbe.probe(cameraManager, _uiState.value.settings.manualLensIds)
        probeReport = report
        _uiState.update {
            it.copy(
                probeReport = report,
                mappedLenses = report.mappedLenses,
                availablePresets = buildAvailablePresets(report)
            )
        }
    }

    fun toggleRecording() {
        if (_uiState.value.isRecording) {
            stopRecording()
        } else {
            startRecording()
        }
    }

    private fun startRecording() {
        if (_uiState.value.isRecording || cameraDevice == null) return
        val settings = _uiState.value.settings
        val streamSize = activeStreamSize
        val encodeFps = activeEffectiveFps.coerceAtLeast(24)

        val sensorOri = _uiState.value.activeLensInfo?.sensorOrientation ?: 90
        val hintDeg = when (settings.orientationMode) {
            VideoOrientationMode.PORTRAIT -> sensorOri % 360
            VideoOrientationMode.LANDSCAPE -> 0
            VideoOrientationMode.AUTO -> (sensorOri + deviceOrientationDeg) % 360
        }
        recordingOrientationHint = hintDeg

        try {
            val session = recorder.start(
                width = streamSize.width,
                height = streamSize.height,
                fps = encodeFps,
                bitrateMbps = settings.bitrateMbps,
                requestedCodec = settings.videoCodec,
                orientationHintDegrees = hintDeg,
                includeAudio = true
            )

            eglPipeline.startEncoding(
                inputSurface = session.inputSurface,
                width = streamSize.width,
                height = streamSize.height,
                fps = encodeFps,
                startTimeNs = session.startTimeNs
            )

            recordingStartRealtimeMs = SystemClock.elapsedRealtime()
            _uiState.update {
                it.copy(
                    isRecording = true,
                    recordingDurationMs = 0L,
                    activeCodecLabel = session.activeCodec.shortLabel,
                    bannerMessage = if (session.activeCodec != settings.videoCodec) {
                        "HEVC unavailable at ${streamSize.width}x${streamSize.height} — fell back to H.264"
                    } else null
                )
            }
            startTimerLoop()
        } catch (t: Throwable) {
            Log.e(tag, "Failed to start recording", t)
            showBanner("Could not start recording: ${t.message}", isWarning = true)
        }
    }

    private fun stopRecording() {
        if (!_uiState.value.isRecording) return
        stopTimerLoop()
        eglPipeline.stopEncoding()
        _uiState.update { it.copy(isRecording = false) }

        Thread {
            val result = recorder.stop()
            if (result.error == null && result.fileName != null) {
                _uiState.update { it.copy(lastSavedFileName = result.fileName) }
                showBanner("Saved to Movies/NothingProCam/${result.fileName}", isWarning = false, durationMs = 3500L)
            } else {
                showBanner(result.error ?: "Failed to save video", isWarning = true, durationMs = 3500L)
            }
        }.start()
    }

    /**
     * Smart Tap-to-Focus with 2-second timeout recovery so AF never stalls in PASSIVE_UNFOCUSED.
     */
    fun tapToFocus(xNorm: Float, yNorm: Float) {
        val builder = currentRequestBuilder ?: return
        val session = captureSession ?: return
        val lensInfo = _uiState.value.activeLensInfo ?: return

        val cropRegion = runCatching { builder.get(CaptureRequest.SCALER_CROP_REGION) }.getOrNull()
        val rect = FocusMeteringHelper.calculateMeteringRectangle(
            xNorm = xNorm,
            yNorm = yNorm,
            viewWidth = previewWidth,
            viewHeight = previewHeight,
            streamWidth = activeStreamSize.width,
            streamHeight = activeStreamSize.height,
            activeArray = activeArraySize,
            cropRegion = cropRegion,
            sensorOrientation = lensInfo.sensorOrientation,
            displayRotationDegrees = 0,
            isFrontFacing = false
        )

        val eventId = reticleEventSeq.incrementAndGet()
        cancelHideReticle()
        cancelTapTimeout()

        _uiState.update {
            it.copy(
                focusMode = FocusMode.AF_TAP_LOCKED,
                afVisualState = AfVisualState.SCANNING,
                reticle = FocusReticleState(
                    xNorm = xNorm.coerceIn(0.05f, 0.95f),
                    yNorm = yNorm.coerceIn(0.05f, 0.95f),
                    state = AfVisualState.SCANNING,
                    visible = true,
                    eventId = eventId
                )
            )
        }

        cameraHandler?.post {
            try {
                currentAfRegions = arrayOf(rect)
                currentAeRegions = arrayOf(rect)

                builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                builder.set(CaptureRequest.CONTROL_AF_REGIONS, currentAfRegions)
                builder.set(CaptureRequest.CONTROL_AE_REGIONS, currentAeRegions)
                builder.set(CaptureRequest.CONTROL_AE_LOCK, _uiState.value.aeAfLocked)

                // First update repeating request with AUTO + custom regions
                builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
                submitRepeating(session, builder)

                // Trigger a clean one-shot AF scan
                lastTapCheckMs = SystemClock.elapsedRealtime()
                val triggerBuilder = cloneCurrentTriggerRequest(builder, CaptureRequest.CONTROL_AF_TRIGGER_START)
                session.capture(triggerBuilder, captureCallback, cameraHandler)

                // Safety timeout: never hang in PASSIVE_UNFOCUSED or ACTIVE_SCAN
                val timeout = Runnable {
                    if (_uiState.value.focusMode == FocusMode.AF_TAP_LOCKED) {
                        if (_uiState.value.aeAfLocked) {
                            _uiState.update {
                                it.copy(
                                    afVisualState = AfVisualState.LOCKED,
                                    reticle = it.reticle.copy(state = AfVisualState.LOCKED)
                                )
                            }
                        } else {
                            returnToContinuousAf(clearRegions = false)
                        }
                    }
                }
                tapFocusTimeoutRunnable = timeout
                cameraHandler?.postDelayed(timeout, 2000L)
            } catch (t: Throwable) {
                Log.w(tag, "tapToFocus failed", t)
            }
        }
    }

    /**
     * 1-Tap "AF Reset / Refocus" button — ALWAYS active even while recording!
     * Sends AF_TRIGGER_CANCEL, resets AF/AE regions to full-frame center,
     * unlocks AE/AF, pulses AUTO -> CONTINUOUS_VIDEO cleanly.
     */
    fun resetAutofocus() {
        val builder = currentRequestBuilder ?: return
        val session = captureSession ?: return

        cancelTapTimeout()
        afResetPulseRunnable?.let { cameraHandler?.removeCallbacks(it) }

        val eventId = reticleEventSeq.incrementAndGet()
        _uiState.update {
            it.copy(
                focusMode = FocusMode.AF_CONTINUOUS,
                afVisualState = AfVisualState.SCANNING,
                aeAfLocked = false,
                manualFocusNormalized = 0f,
                reticle = FocusReticleState(
                    xNorm = 0.5f,
                    yNorm = 0.5f,
                    state = AfVisualState.SCANNING,
                    visible = true,
                    eventId = eventId
                )
            )
        }

        cameraHandler?.post {
            try {
                // Step 1: Cancel any stuck AF trigger & clear custom regions back to center full-frame
                val resetRect = arrayOf(FocusMeteringHelper.fullFrameCenterRegion(activeArraySize))
                currentAfRegions = resetRect
                currentAeRegions = resetRect

                builder.set(CaptureRequest.CONTROL_AE_LOCK, false)
                builder.set(CaptureRequest.CONTROL_AF_REGIONS, resetRect)
                builder.set(CaptureRequest.CONTROL_AE_REGIONS, resetRect)

                val cancelReq = cloneCurrentTriggerRequest(builder, CaptureRequest.CONTROL_AF_TRIGGER_CANCEL)
                session.capture(cancelReq, captureCallback, cameraHandler)

                // Step 2: Briefly pulse AUTO to force the VCM lens motor to re-acquire crisp focus
                builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
                submitRepeating(session, builder)

                val pulseTrigger = cloneCurrentTriggerRequest(builder, CaptureRequest.CONTROL_AF_TRIGGER_START)
                session.capture(pulseTrigger, captureCallback, cameraHandler)

                // Step 3: Transition seamlessly back to CONTINUOUS_VIDEO after 250ms
                val finishPulse = Runnable {
                    if (_uiState.value.focusMode == FocusMode.AF_MANUAL) return@Runnable
                    try {
                        builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                        builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
                        builder.set(CaptureRequest.CONTROL_AE_LOCK, false)
                        submitRepeating(session, builder)
                        scheduleHideReticle(900L)
                    } catch (t: Throwable) {
                        Log.w(tag, "AF reset resume continuous failed", t)
                    }
                }
                afResetPulseRunnable = finishPulse
                cameraHandler?.postDelayed(finishPulse, 250L)
                showBanner("AF Reset triggered", isWarning = false, durationMs = 1500L)
            } catch (t: Throwable) {
                Log.w(tag, "resetAutofocus failed", t)
            }
        }
    }

    fun toggleAeAfLock() {
        val nextLocked = !_uiState.value.aeAfLocked
        _uiState.update { it.copy(aeAfLocked = nextLocked) }
        cameraHandler?.post {
            val builder = currentRequestBuilder ?: return@post
            val session = captureSession ?: return@post
            try {
                builder.set(CaptureRequest.CONTROL_AE_LOCK, nextLocked)
                if (nextLocked) {
                    if (_uiState.value.focusMode != FocusMode.AF_MANUAL) {
                        builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                        _uiState.update {
                            it.copy(
                                focusMode = FocusMode.AF_TAP_LOCKED,
                                afVisualState = AfVisualState.LOCKED
                            )
                        }
                    }
                } else if (_uiState.value.focusMode == FocusMode.AF_TAP_LOCKED) {
                    returnToContinuousAf(clearRegions = false)
                    return@post
                }
                submitRepeating(session, builder)
            } catch (t: Throwable) {
                Log.w(tag, "toggleAeAfLock failed", t)
            }
        }
    }

    fun toggleManualFocus() {
        val curr = _uiState.value
        if (curr.focusMode == FocusMode.AF_MANUAL) {
            // Switch back to continuous AF
            _uiState.update {
                it.copy(
                    focusMode = FocusMode.AF_CONTINUOUS,
                    afVisualState = AfVisualState.SCANNING,
                    reticle = it.reticle.copy(visible = false)
                )
            }
            returnToContinuousAf(clearRegions = true)
        } else {
            val minDist = curr.minFocusDistanceDiopters
            if (minDist <= 0.01f) {
                showBanner("Active lens is fixed-focus (no manual focus motor)", isWarning = true)
                return
            }
            cancelTapTimeout()
            val initialNorm = (curr.currentFocusDistanceDiopters / minDist).coerceIn(0f, 1f)
            setManualFocusNormalized(initialNorm)
        }
    }

    fun setManualFocusNormalized(normalized: Float) {
        val clamped = normalized.coerceIn(0f, 1f)
        val minDist = _uiState.value.minFocusDistanceDiopters
        val diopters = clamped * minDist
        _uiState.update {
            it.copy(
                focusMode = FocusMode.AF_MANUAL,
                afVisualState = AfVisualState.MANUAL,
                manualFocusNormalized = clamped,
                currentFocusDistanceDiopters = diopters,
                reticle = it.reticle.copy(state = AfVisualState.MANUAL)
            )
        }
        cameraHandler?.post {
            val builder = currentRequestBuilder ?: return@post
            val session = captureSession ?: return@post
            try {
                builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
                builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, diopters)
                submitRepeating(session, builder)
            } catch (t: Throwable) {
                Log.w(tag, "setManualFocus failed", t)
            }
        }
    }

    fun setFocusInfinity() {
        val minDist = _uiState.value.minFocusDistanceDiopters
        if (minDist <= 0.01f) {
            showBanner("Active lens is already fixed near infinity", isWarning = false)
            return
        }
        setManualFocusNormalized(0f)
        showBanner("Focus locked at ∞ (Infinity)", isWarning = false, durationMs = 1500L)
    }

    fun setExposureCompensation(evIndex: Int) {
        val range = _uiState.value.evRange
        val clamped = evIndex.coerceIn(range.lower, range.upper)
        _uiState.update { it.copy(evIndex = clamped) }
        cameraHandler?.post {
            val builder = currentRequestBuilder ?: return@post
            val session = captureSession ?: return@post
            try {
                builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, clamped)
                submitRepeating(session, builder)
            } catch (t: Throwable) {
                Log.w(tag, "setEV failed", t)
            }
        }
    }

    fun dismissBanner() {
        bannerClearRunnable?.let { cameraHandler?.removeCallbacks(it) }
        _uiState.update { it.copy(bannerMessage = null) }
    }

    private fun openActiveLens() {
        val state = _uiState.value
        val lensInfo = state.mappedLenses[state.activeLens]
            ?: state.mappedLenses[LensRole.MAIN_1X]
            ?: state.probeReport?.rearSelectableCameras?.firstOrNull()

        if (lensInfo == null) {
            showBanner("No rear camera found on this device", isWarning = true)
            return
        }

        cameraHandler?.post {
            closeCameraInternal()
            val useModeB = _uiState.value.settings.lensSwitchMode == LensSwitchMode.CONCURRENT_LOGICAL
            val logicalId = probeReport?.logicalMultiCameraId

            if (useModeB && logicalId != null && supportsLogicalMultiCamZoom(logicalId, lensInfo)) {
                val ratio = computeLogicalZoomRatio(state.activeLens, lensInfo, probeReport)
                _uiState.update { it.copy(concurrentModeActive = true) }
                openCameraInternal(
                    openId = logicalId,
                    physicalOutputId = null,
                    lensInfo = lensInfo,
                    useLogicalZoom = true,
                    initialZoomRatio = ratio
                )
            } else {
                val openId = if (lensInfo.isDirectOpenable) lensInfo.cameraId else (lensInfo.parentLogicalId ?: lensInfo.cameraId)
                val physOut = if (!lensInfo.isDirectOpenable && lensInfo.parentLogicalId != null) lensInfo.cameraId else null
                _uiState.update { it.copy(concurrentModeActive = false) }
                openCameraInternal(
                    openId = openId,
                    physicalOutputId = physOut,
                    lensInfo = lensInfo,
                    useLogicalZoom = false,
                    initialZoomRatio = 1.0f
                )
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun openCameraInternal(
        openId: String,
        physicalOutputId: String?,
        lensInfo: CameraLensInfo,
        useLogicalZoom: Boolean,
        initialZoomRatio: Float
    ) {
        val handler = cameraHandler ?: return
        try {
            val chars = cameraManager.getCameraCharacteristics(openId)
            activeCharacteristics = chars
            activeArraySize = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
                ?: Rect(0, 0, 4000, 3000)

            val evRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: Range(0, 0)
            val evStep = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 0f

            val preset = _uiState.value.settings.preset
            val streamSize = if (_uiState.value.isRecording) {
                // Keep active encoder size consistent during mid-recording swap!
                activeStreamSize
            } else {
                chooseBestStreamSize(chars, preset)
            }
            activeStreamSize = streamSize
            requestedFpsAtOpen = preset.targetFps

            val fpsChoice = chooseTargetFpsRange(chars, preset.targetFps, streamSize)
            activeTargetFpsRange = fpsChoice.range
            activeEffectiveFps = fpsChoice.effectiveFps

            if (fpsChoice.cappedMessage != null && !capBannerShownForSession) {
                showBanner(fpsChoice.cappedMessage, isWarning = true, durationMs = 5500L)
                capBannerShownForSession = true
            }

            // Update EGL pipeline buffer orientation for this sensor
            val sensorOri = lensInfo.sensorOrientation
            eglPipeline.updateStreamConfig(
                width = streamSize.width,
                height = streamSize.height,
                sensorOrientationDeg = sensorOri,
                displayRotationDeg = 0
            )
            eglPipeline.resetFpsCounter()

            openedCameraId = openId
            activePhysicalOutputId = physicalOutputId
            isUsingLogicalZoomMode = useLogicalZoom
            currentZoomRatio = initialZoomRatio

            _uiState.update {
                it.copy(
                    activeLensInfo = lensInfo,
                    activeResolution = streamSize,
                    minFocusDistanceDiopters = lensInfo.minFocusDistanceDiopters,
                    evRange = evRange,
                    evStep = evStep,
                    evIndex = it.evIndex.coerceIn(evRange.lower, evRange.upper),
                    targetFps = preset.targetFps
                )
            }

            isOpeningCamera.set(true)
            cameraManager.openCamera(openId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    isOpeningCamera.set(false)
                    if (isReleased.get()) {
                        camera.close()
                        return
                    }
                    cameraDevice = camera
                    createCaptureSession(camera, physicalOutputId, lensInfo, initialZoomRatio)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    isOpeningCamera.set(false)
                    camera.close()
                    if (cameraDevice == camera) cameraDevice = null
                    eglPipeline.endLensHold()
                    isSwitching.set(false)
                    _uiState.update { it.copy(isCameraOpen = false, isSwitchingLens = false) }
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    isOpeningCamera.set(false)
                    Log.e(tag, "CameraDevice onError($error) for ID $openId")
                    camera.close()
                    if (cameraDevice == camera) cameraDevice = null
                    eglPipeline.endLensHold()
                    isSwitching.set(false)
                    _uiState.update { it.copy(isCameraOpen = false, isSwitchingLens = false) }
                    showBanner("Camera error ($error) on ID $openId", isWarning = true)
                }
            }, handler)
        } catch (e: CameraAccessException) {
            isOpeningCamera.set(false)
            Log.e(tag, "CameraAccessException opening $openId", e)
            eglPipeline.endLensHold()
            isSwitching.set(false)
            _uiState.update { it.copy(isSwitchingLens = false) }
            showBanner("Cannot open Camera $openId: ${e.message}", isWarning = true)
        } catch (t: Throwable) {
            isOpeningCamera.set(false)
            Log.e(tag, "Error opening camera $openId", t)
            eglPipeline.endLensHold()
            isSwitching.set(false)
            _uiState.update { it.copy(isSwitchingLens = false) }
            showBanner("Camera error: ${t.message}", isWarning = true)
        }
    }

    private var isHighSpeedSession: Boolean = false

    private fun resolveHighSpeedRange(streamSize: Size): Range<Int>? {
        val chars = activeCharacteristics ?: return null
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return null
        val hsSizes = runCatching { map.highSpeedVideoSizes?.toList().orEmpty() }.getOrDefault(emptyList())
        if (hsSizes.none { it.width == streamSize.width && it.height == streamSize.height }) return null
        val hsRanges = runCatching { map.getHighSpeedVideoFpsRangesFor(streamSize)?.toList().orEmpty() }.getOrDefault(emptyList())
        if (hsRanges.isEmpty()) return null
        // Prefer fixed 60, then [60,120] (guaranteed >=60fps), then [120,120], then [30,120]
        return hsRanges.firstOrNull { it.lower == 60 && it.upper == 60 }
            ?: hsRanges.firstOrNull { it.lower == 60 && it.upper == 120 }
            ?: hsRanges.firstOrNull { it.lower == 120 && it.upper == 120 }
            ?: hsRanges.firstOrNull { it.upper >= 60 }
    }

    private fun submitRepeating(session: CameraCaptureSession, builder: CaptureRequest.Builder) {
        if (isHighSpeedSession && session is CameraConstrainedHighSpeedCaptureSession) {
            val burst = session.createHighSpeedRequestList(builder.build())
            session.setRepeatingBurst(burst, captureCallback, cameraHandler)
        } else {
            session.setRepeatingRequest(builder.build(), captureCallback, cameraHandler)
        }
    }

    private fun createCaptureSession(
        camera: CameraDevice,
        physicalOutputId: String?,
        lensInfo: CameraLensInfo,
        zoomRatio: Float,
        fallbackTo30Fps: Boolean = false
    ) {
        val targetSurface = eglPipeline.cameraInputSurface
        if (targetSurface == null || !targetSurface.isValid) {
            eglPipeline.endLensHold()
            isSwitching.set(false)
            _uiState.update { it.copy(isSwitchingLens = false) }
            return
        }

        val hsRange = if (!fallbackTo30Fps && requestedFpsAtOpen >= 55 && activeStreamSize.width <= 1920) {
            resolveHighSpeedRange(activeStreamSize)
        } else null
        val tryHighSpeed = hsRange != null

        if (tryHighSpeed) {
            activeTargetFpsRange = hsRange!!
            activeEffectiveFps = 60
            isHighSpeedSession = true
        } else {
            isHighSpeedSession = false
        }

        try {
            val outConfig = OutputConfiguration(targetSurface).apply {
                if (!physicalOutputId.isNullOrBlank()) {
                    setPhysicalCameraId(physicalOutputId)
                }
            }

            val sessionCallback = object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    if (cameraDevice != camera) {
                        session.close()
                        return
                    }
                    captureSession = session
                    startRepeatingRequest(camera, session, targetSurface, lensInfo, zoomRatio, fallbackTo30Fps)
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    Log.w(tag, "Session configure failed (tryHighSpeed=$tryHighSpeed, phys=$physicalOutputId, fallbackTo30Fps=$fallbackTo30Fps)")
                    if (tryHighSpeed) {
                        isHighSpeedSession = false
                        activeTargetFpsRange = Range(30, 30)
                        activeEffectiveFps = 30
                        val msg = if (!physicalOutputId.isNullOrBlank()) {
                            "HAL rejected 60fps on physical ID $physicalOutputId — fell back to 30fps (real lens kept)"
                        } else {
                            "HAL rejected 1080p high-speed on EGL surface — fell back to 30fps"
                        }
                        showBanner(msg, isWarning = true, durationMs = 5500L)
                        createCaptureSession(camera, physicalOutputId, lensInfo, zoomRatio, fallbackTo30Fps = true)
                    } else if (!fallbackTo30Fps && requestedFpsAtOpen > 30) {
                        activeTargetFpsRange = Range(30, 30)
                        activeEffectiveFps = 30
                        showBanner(
                            "HAL rejected ${activeStreamSize.width}x${activeStreamSize.height} @ ${requestedFpsAtOpen}fps — fell back to 30fps",
                            isWarning = true,
                            durationMs = 5500L
                        )
                        createCaptureSession(camera, physicalOutputId, lensInfo, zoomRatio, fallbackTo30Fps = true)
                    } else if (physicalOutputId != null) {
                        // Retry logical camera without forcing physical output ID
                        showBanner("Physical ID $physicalOutputId rejected by HAL — using logical stream", isWarning = true)
                        createCaptureSession(camera, null, lensInfo, zoomRatio, fallbackTo30Fps = true)
                    } else {
                        eglPipeline.endLensHold()
                        isSwitching.set(false)
                        _uiState.update { it.copy(isSwitchingLens = false) }
                        showBanner("Camera session failed to configure on ID ${lensInfo.cameraId}", isWarning = true)
                    }
                }
            }

            val sessionType = if (tryHighSpeed) {
                SessionConfiguration.SESSION_HIGH_SPEED
            } else {
                SessionConfiguration.SESSION_REGULAR
            }
            val sessionConfig = SessionConfiguration(
                sessionType,
                listOf(outConfig),
                cameraExecutor,
                sessionCallback
            )
            camera.createCaptureSession(sessionConfig)
        } catch (t: Throwable) {
            Log.e(tag, "createCaptureSession failed (tryHighSpeed=$tryHighSpeed)", t)
            if (tryHighSpeed || (!fallbackTo30Fps && requestedFpsAtOpen > 30)) {
                isHighSpeedSession = false
                activeTargetFpsRange = Range(30, 30)
                activeEffectiveFps = 30
                createCaptureSession(camera, physicalOutputId, lensInfo, zoomRatio, fallbackTo30Fps = true)
            } else {
                eglPipeline.endLensHold()
                isSwitching.set(false)
                _uiState.update { it.copy(isSwitchingLens = false) }
            }
        }
    }

    private fun startRepeatingRequest(
        camera: CameraDevice,
        session: CameraCaptureSession,
        targetSurface: Surface,
        lensInfo: CameraLensInfo,
        zoomRatio: Float,
        fallbackTo30Fps: Boolean
    ) {
        try {
            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                addTarget(targetSurface)
                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, if (fallbackTo30Fps) Range(30, 30) else activeTargetFpsRange)
                set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, _uiState.value.evIndex)
                set(CaptureRequest.CONTROL_AE_LOCK, false)

                // Reset AF cleanly on every lens swap so new lens locks fast and sharp
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
                currentAfRegions = null
                currentAeRegions = null

                // Stabilization
                if (_uiState.value.settings.eisEnabled && lensInfo.hasEis && !isHighSpeedSession) {
                    set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON)
                } else {
                    set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
                }
                if (lensInfo.hasOis) {
                    set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
                }

                // Logical zoom ratio when Mode B is active
                if (isUsingLogicalZoomMode && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    set(CaptureRequest.CONTROL_ZOOM_RATIO, zoomRatio)
                }
            }

            currentRequestBuilder = builder
            submitRepeating(session, builder)

            streamStartedAtMs = SystemClock.elapsedRealtime()
            scheduleFpsCapCheck()

            _uiState.update {
                it.copy(
                    isCameraOpen = true,
                    focusMode = FocusMode.AF_CONTINUOUS,
                    aeAfLocked = false,
                    manualFocusNormalized = 0f,
                    afVisualState = AfVisualState.SCANNING
                )
            }

            if (isHighSpeedSession) {
                showBanner(
                    "High-Speed 1080p active (${activeTargetFpsRange.lower}–${activeTargetFpsRange.upper}fps)",
                    isWarning = false,
                    durationMs = 3000L
                )
            }

            // Unfreeze EGL frame hold so live frames from the new lens resume smoothly
            eglPipeline.endLensHold()
            // Safety fallback in case onFirstFrameAfterSwap delays
            cameraHandler?.postDelayed({
                if (isSwitching.getAndSet(false)) {
                    _uiState.update { it.copy(isSwitchingLens = false) }
                }
            }, 350L)
        } catch (t: Throwable) {
            Log.e(tag, "startRepeatingRequest failed", t)
            if (isHighSpeedSession) {
                isHighSpeedSession = false
                activeTargetFpsRange = Range(30, 30)
                activeEffectiveFps = 30
                createCaptureSession(camera, null, lensInfo, zoomRatio, fallbackTo30Fps = true)
            } else {
                eglPipeline.endLensHold()
                isSwitching.set(false)
                _uiState.update { it.copy(isSwitchingLens = false) }
            }
        }
    }

    private fun applyLogicalZoomRatio(ratio: Float, targetInfo: CameraLensInfo) {
        val builder = currentRequestBuilder ?: return
        val session = captureSession ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val range = activeCharacteristics?.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
            val clamped = if (range != null) ratio.coerceIn(range.lower, range.upper) else ratio
            currentZoomRatio = clamped
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, clamped)
            // Reset custom regions so the newly selected physical lens focuses cleanly right away
            val resetRect = arrayOf(FocusMeteringHelper.fullFrameCenterRegion(activeArraySize))
            currentAfRegions = resetRect
            currentAeRegions = resetRect
            builder.set(CaptureRequest.CONTROL_AF_REGIONS, resetRect)
            builder.set(CaptureRequest.CONTROL_AE_REGIONS, resetRect)
            builder.set(CaptureRequest.CONTROL_AE_LOCK, false)
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
            runCatching { submitRepeating(session, builder) }
                .onFailure { Log.w(tag, "applyLogicalZoomRatio failed", it) }
            _uiState.update {
                it.copy(
                    activeZoomRatio = clamped,
                    focusMode = FocusMode.AF_CONTINUOUS,
                    aeAfLocked = false,
                    manualFocusNormalized = 0f,
                    afVisualState = if (targetInfo.supportsManualFocus) AfVisualState.SCANNING else AfVisualState.INACTIVE
                )
            }
        }
    }

    private fun applyEisSetting() {
        val builder = currentRequestBuilder ?: return
        val session = captureSession ?: return
        val info = _uiState.value.activeLensInfo ?: return
        runCatching {
            val mode = if (_uiState.value.settings.eisEnabled && info.hasEis) {
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
            } else {
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF
            }
            builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, mode)
            submitRepeating(session, builder)
        }
    }

    private fun returnToContinuousAf(clearRegions: Boolean) {
        cameraHandler?.post {
            val builder = currentRequestBuilder ?: return@post
            val session = captureSession ?: return@post
            try {
                if (clearRegions) {
                    val resetRect = arrayOf(FocusMeteringHelper.fullFrameCenterRegion(activeArraySize))
                    currentAfRegions = resetRect
                    currentAeRegions = resetRect
                    builder.set(CaptureRequest.CONTROL_AF_REGIONS, resetRect)
                    builder.set(CaptureRequest.CONTROL_AE_REGIONS, resetRect)
                }
                builder.set(CaptureRequest.CONTROL_AE_LOCK, false)
                builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
                submitRepeating(session, builder)

                _uiState.update {
                    it.copy(
                        focusMode = FocusMode.AF_CONTINUOUS,
                        aeAfLocked = false
                    )
                }
                scheduleHideReticle(850L)
            } catch (t: Throwable) {
                Log.w(tag, "returnToContinuousAf failed", t)
            }
        }
    }

    private fun cloneCurrentTriggerRequest(base: CaptureRequest.Builder, trigger: Int): CaptureRequest {
        val prev = base.get(CaptureRequest.CONTROL_AF_TRIGGER)
        base.set(CaptureRequest.CONTROL_AF_TRIGGER, trigger)
        val built = base.build()
        base.set(CaptureRequest.CONTROL_AF_TRIGGER, prev ?: CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
        return built
    }

    private fun closeCameraSync() {
        val handler = cameraHandler ?: return
        val latch = CountDownLatch(1)
        handler.post {
            closeCameraInternal()
            latch.countDown()
        }
        latch.await(2, TimeUnit.SECONDS)
    }

    private fun closeCameraInternal() {
        cancelTapTimeout()
        fpsCheckRunnable?.let { cameraHandler?.removeCallbacks(it) }
        runCatching { captureSession?.stopRepeating() }
        runCatching { captureSession?.close() }
        captureSession = null
        runCatching { cameraDevice?.close() }
        cameraDevice = null
        currentRequestBuilder = null
        openedCameraId = null
        isUsingLogicalZoomMode = false
        isOpeningCamera.set(false)
        _uiState.update { it.copy(isCameraOpen = false, livePhysicalCameraId = null) }
    }

    private fun handleFirstFrameAfterSwap() {
        if (isSwitching.getAndSet(false)) {
            _uiState.update { it.copy(isSwitchingLens = false) }
        }
    }

    private fun handleLiveFpsUpdate(fps: Float) {
        _uiState.update { it.copy(liveFps = fps) }
    }

    private fun scheduleFpsCapCheck() {
        fpsCheckRunnable?.let { cameraHandler?.removeCallbacks(it) }
        val check = Runnable {
            val state = _uiState.value
            if (!state.isCameraOpen || state.isSwitchingLens) return@Runnable
            if (requestedFpsAtOpen >= 55 && state.liveFps in 5f..40f && !capBannerShownForSession) {
                capBannerShownForSession = true
                showBanner(
                    "HAL capped ${state.activeResolution.width}x${state.activeResolution.height} at ${"%.1f".format(state.liveFps)} fps (requested ${requestedFpsAtOpen}fps)",
                    isWarning = true,
                    durationMs = 6000L
                )
            }
        }
        fpsCheckRunnable = check
        cameraHandler?.postDelayed(check, 2600L)
    }

    private fun chooseBestStreamSize(chars: CameraCharacteristics, preset: VideoPreset): Size {
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?: return Size(1920, 1080)
        val sizes = map.getOutputSizes(android.graphics.SurfaceTexture::class.java)?.toList().orEmpty()
        if (sizes.isEmpty()) return Size(1920, 1080)

        // Exact match first
        sizes.firstOrNull { it.width == preset.width && it.height == preset.height }?.let { return it }

        // Otherwise pick closest 16:9 size <= requested width
        return sizes
            .filter { it.width <= preset.width }
            .sortedWith(
                compareBy<Size> { kotlin.math.abs((it.width.toFloat() / it.height.toFloat()) - (16f / 9f)) }
                    .thenByDescending { it.width * it.height }
            )
            .firstOrNull()
            ?: Size(1920, 1080)
    }

    private data class FpsChoice(val range: Range<Int>, val effectiveFps: Int, val cappedMessage: String?)

    private fun chooseTargetFpsRange(
        chars: CameraCharacteristics,
        requestedFps: Int,
        streamSize: Size
    ): FpsChoice {
        val aeRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.toList().orEmpty()
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val minDurationNs = runCatching {
            map?.getOutputMinFrameDuration(android.graphics.SurfaceTexture::class.java, streamSize) ?: 0L
        }.getOrDefault(0L)

        val maxStandardFps = if (minDurationNs > 0L) {
            kotlin.math.round(1_000_000_000.0 / minDurationNs.toDouble()).toInt()
        } else 30

        val hsRanges = runCatching {
            val hsSizes = map?.highSpeedVideoSizes?.toList().orEmpty()
            if (hsSizes.any { it.width == streamSize.width && it.height == streamSize.height }) {
                map?.getHighSpeedVideoFpsRangesFor(streamSize)?.toList().orEmpty()
            } else emptyList()
        }.getOrDefault(emptyList())

        val resLabel = when (streamSize.height) {
            2160 -> "4K"
            1440 -> "2K"
            else -> "1080p"
        }

        if (requestedFps >= 55) {
            // Try exact [60, 60] first as required
            val exact60 = aeRanges.firstOrNull { it.lower == 60 && it.upper == 60 }
            if (exact60 != null && (maxStandardFps >= 55 || hsRanges.any { it.upper >= 55 })) {
                return FpsChoice(exact60, 60, null)
            }
            if (exact60 != null) {
                return FpsChoice(
                    exact60,
                    60,
                    "Attempting $resLabel 60fps — HAL reports ~${maxStandardFps}fps max"
                )
            }
            val var60 = aeRanges.filter { it.upper >= 55 }.maxByOrNull { it.lower }
            if (var60 != null) {
                return FpsChoice(
                    var60,
                    var60.upper.coerceAtMost(maxOf(maxStandardFps, 30)),
                    "$resLabel fixed [60,60] unavailable — using [${var60.lower},${var60.upper}]"
                )
            }
            val fallback30 = aeRanges.firstOrNull { it.lower == 30 && it.upper == 30 }
                ?: aeRanges.maxByOrNull { it.upper }
                ?: Range(30, 30)
            return FpsChoice(
                fallback30,
                fallback30.upper,
                "HAL capped $resLabel at ${fallback30.upper}fps (requested 60fps)"
            )
        }

        val fixed30 = aeRanges.firstOrNull { it.lower == 30 && it.upper == 30 }
            ?: aeRanges.firstOrNull { it.upper == 30 }
            ?: aeRanges.maxByOrNull { it.upper }
            ?: Range(30, 30)
        return FpsChoice(fixed30, fixed30.upper, null)
    }

    private fun supportsLogicalMultiCamZoom(logicalId: String, targetInfo: CameraLensInfo): Boolean {
        val logical = probeReport?.cameras?.firstOrNull { it.cameraId == logicalId } ?: return false
        return logical.isLogicalMultiCamera &&
            (targetInfo.cameraId == logicalId || logical.physicalChildIds.contains(targetInfo.cameraId)) &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
    }

    private fun computeLogicalZoomRatio(
        role: LensRole,
        targetInfo: CameraLensInfo,
        report: DeviceProbeReport?
    ): Float {
        val logical = report?.cameras?.firstOrNull { it.cameraId == report.logicalMultiCameraId }
        val minZoom = logical?.minZoomRatio ?: 0.6f
        val maxZoom = logical?.maxZoomRatio ?: 10.0f
        val raw = when (role) {
            // Exact hardware stops for Nothing Phone (4a): 0.60x (ID 2), 1.00x (ID 4), >=3.50x (ID 3)
            LensRole.ULTRAWIDE_06X -> minZoom.coerceAtLeast(0.5f)
            LensRole.MAIN_1X -> 1.0f
            LensRole.TELEPHOTO_35X -> _uiState.value.settings.teleZoomRatio.coerceAtLeast(3.50f)
        }
        return raw.coerceIn(minZoom, maxZoom)
    }

    private fun buildAvailablePresets(report: DeviceProbeReport): List<VideoPreset> {
        return VideoPreset.entries.filter { preset ->
            if (preset == VideoPreset.QHD_1440_60) {
                report.supports1440p60Anywhere
            } else {
                true
            }
        }
    }

    private fun mapAfState(afState: Int?, mode: FocusMode): AfVisualState {
        if (mode == FocusMode.AF_MANUAL) return AfVisualState.MANUAL
        return when (afState) {
            CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED,
            CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED -> AfVisualState.LOCKED
            CaptureResult.CONTROL_AF_STATE_ACTIVE_SCAN,
            CaptureResult.CONTROL_AF_STATE_PASSIVE_SCAN -> AfVisualState.SCANNING
            CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED,
            CaptureResult.CONTROL_AF_STATE_PASSIVE_UNFOCUSED -> AfVisualState.UNFOCUSED
            else -> AfVisualState.INACTIVE
        }
    }

    private fun startOrientationListener() {
        orientationListener = object : OrientationEventListener(context) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation == ORIENTATION_UNKNOWN) return
                // Wider hysteresis deadzone so small hand tilts in portrait never flip video sideways
                deviceOrientationDeg = when (orientation) {
                    in 60..120 -> 90
                    in 150..210 -> 180
                    in 240..300 -> 270
                    in 330..359, in 0..30 -> 0
                    else -> deviceOrientationDeg
                }
            }
        }.apply { enable() }
    }

    private fun startTimerLoop() {
        stopTimerLoop()
        val runnable = object : Runnable {
            override fun run() {
                if (!_uiState.value.isRecording) return
                val elapsed = SystemClock.elapsedRealtime() - recordingStartRealtimeMs
                _uiState.update { it.copy(recordingDurationMs = elapsed) }
                cameraHandler?.postDelayed(this, 200L)
            }
        }
        timerRunnable = runnable
        cameraHandler?.post(runnable)
    }

    private fun stopTimerLoop() {
        timerRunnable?.let { cameraHandler?.removeCallbacks(it) }
        timerRunnable = null
    }

    private fun scheduleHideReticle(delayMs: Long) {
        cancelHideReticle()
        val r = Runnable {
            _uiState.update {
                if (it.aeAfLocked || it.focusMode == FocusMode.AF_MANUAL) it
                else it.copy(reticle = it.reticle.copy(visible = false))
            }
        }
        hideReticleRunnable = r
        cameraHandler?.postDelayed(r, delayMs)
    }

    private fun cancelHideReticle() {
        hideReticleRunnable?.let { cameraHandler?.removeCallbacks(it) }
        hideReticleRunnable = null
    }

    private fun cancelTapTimeout() {
        tapFocusTimeoutRunnable?.let { cameraHandler?.removeCallbacks(it) }
        tapFocusTimeoutRunnable = null
    }

    private fun showBanner(message: String, isWarning: Boolean, durationMs: Long = 3500L) {
        bannerClearRunnable?.let { cameraHandler?.removeCallbacks(it) }
        _uiState.update { it.copy(bannerMessage = message, bannerIsWarning = isWarning) }
        val clear = Runnable {
            _uiState.update {
                if (it.bannerMessage == message) it.copy(bannerMessage = null) else it
            }
        }
        bannerClearRunnable = clear
        cameraHandler?.postDelayed(clear, durationMs)
    }
}

package com.nothing.procam.gl

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * Persistent OpenGL ES 3.0 / EGL rendering pipeline.
 *
 * Camera2 always renders into ONE persistent SurfaceTexture (GL_TEXTURE_EXTERNAL_OES).
 * Each arriving camera frame is copied into an offscreen RGBA FBO ("lastFrameTexture"),
 * which is then blitted to both the preview SurfaceView and (while recording) the
 * persistent MediaCodec input Surface.
 *
 * During a Mode A mid-recording physical lens swap, [beginLensHold] freezes updates from
 * the OES texture and pumps [lastFrameTexture] at the target frame rate with strictly
 * monotonic presentation timestamps so MediaCodec, AudioRecord, and MediaMuxer never stall.
 */
class EglVideoPipeline(
    private val onLiveFpsUpdated: (Float) -> Unit,
    private val onFirstFrameAfterSwap: () -> Unit
) {
    private val tag = "EglVideoPipeline"

    private var glThread: HandlerThread? = null
    private var glHandler: Handler? = null

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglConfig: EGLConfig? = null
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var offscreenEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var previewSurface: Surface? = null
    private var previewEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var previewWidth: Int = 0
    private var previewHeight: Int = 0

    private var encoderSurface: Surface? = null
    private var encoderEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var encoderWidth: Int = 1920
    private var encoderHeight: Int = 1080
    private var targetFps: Int = 30

    private var streamWidth: Int = 1920
    private var streamHeight: Int = 1080
    private var sensorOrientation: Int = 90
    private var displayRotationDegrees: Int = 0

    private var oesTextureId: Int = 0
    private var cameraSurfaceTexture: SurfaceTexture? = null
    @Volatile
    var cameraInputSurface: Surface? = null
        private set

    // Offscreen FBO holding the most recent valid camera frame in landscape/sensor orientation
    private var lastFrameFbo: Int = 0
    private var lastFrameTexture: Int = 0
    private var fboWidth: Int = 0
    private var fboHeight: Int = 0
    private var hasValidFrame: Boolean = false

    // GL programs
    private var oesProgram: Int = 0
    private var oesPosLoc: Int = 0
    private var oesTexLoc: Int = 0
    private var oesMvpLoc: Int = 0
    private var oesStMatrixLoc: Int = 0

    private var blitProgram: Int = 0
    private var blitPosLoc: Int = 0
    private var blitTexLoc: Int = 0
    private var blitMvpLoc: Int = 0

    private val stMatrix = FloatArray(16)
    private val identityMatrix = FloatArray(16)
    private val mvpMatrix = FloatArray(16)

    // Recording & frame-hold state
    @Volatile
    private var isRecording: Boolean = false
    @Volatile
    private var isHoldingFrame: Boolean = false
    @Volatile
    private var waitingFirstFrameAfterSwap: Boolean = false
    private var skipWarmupFrames: Int = 0
    private var recordingStartNs: Long = 0L
    private var lastSubmittedPtsNs: Long = -1L

    // Real FPS measurement (camera arrivals in a rolling 1s window)
    private val frameTimestampsNs = ArrayDeque<Long>(128)
    private var lastFpsEmitNs: Long = 0L

    private val quadVertices: FloatBuffer = createFloatBuffer(
        floatArrayOf(
            -1f, -1f,
            1f, -1f,
            -1f, 1f,
            1f, 1f
        )
    )
    private val quadTexCoords: FloatBuffer = createFloatBuffer(
        floatArrayOf(
            0f, 0f,
            1f, 0f,
            0f, 1f,
            1f, 1f
        )
    )

    private val repeatFrameRunnable = object : Runnable {
        override fun run() {
            if (!isHoldingFrame || !isRecording || encoderEglSurface == EGL14.EGL_NO_SURFACE || !hasValidFrame) {
                return
            }
            val nowNs = SystemClock.elapsedRealtimeNanos()
            submitFrameToEncoder(nowNs)
            val intervalMs = (1000L / targetFps.coerceAtLeast(15)).coerceIn(16L, 67L)
            glHandler?.postDelayed(this, intervalMs)
        }
    }

    fun start(initialStreamWidth: Int, initialStreamHeight: Int) {
        if (glThread != null) return
        streamWidth = initialStreamWidth
        streamHeight = initialStreamHeight
        Matrix.setIdentityM(identityMatrix, 0)
        Matrix.setIdentityM(stMatrix, 0)

        val thread = HandlerThread("GlRenderThread", android.os.Process.THREAD_PRIORITY_DISPLAY)
        thread.start()
        val handler = Handler(thread.looper)
        glThread = thread
        glHandler = handler

        val readyLatch = CountDownLatch(1)
        handler.post {
            try {
                initEgl()
                initShaders()
                initCameraSurfaceTexture(streamWidth, streamHeight)
                ensureLastFrameFbo(streamWidth, streamHeight)
            } catch (t: Throwable) {
                Log.e(tag, "Failed to initialize EGL pipeline", t)
            } finally {
                readyLatch.countDown()
            }
        }
        readyLatch.await(3, TimeUnit.SECONDS)
    }

    fun updateStreamConfig(
        width: Int,
        height: Int,
        sensorOrientationDeg: Int,
        displayRotationDeg: Int
    ) {
        glHandler?.post {
            streamWidth = width.coerceAtLeast(16)
            streamHeight = height.coerceAtLeast(16)
            sensorOrientation = sensorOrientationDeg
            displayRotationDegrees = displayRotationDeg
            cameraSurfaceTexture?.setDefaultBufferSize(streamWidth, streamHeight)
            if (eglDisplay != EGL14.EGL_NO_DISPLAY && offscreenEglSurface != EGL14.EGL_NO_SURFACE) {
                makeCurrent(offscreenEglSurface)
                ensureLastFrameFbo(streamWidth, streamHeight)
            }
        }
    }

    fun setPreviewSurface(surface: Surface?, width: Int, height: Int) {
        val latch = CountDownLatch(1)
        glHandler?.post {
            try {
                destroyPreviewSurface()
                previewSurface = surface
                previewWidth = width
                previewHeight = height
                if (surface != null && surface.isValid && eglDisplay != EGL14.EGL_NO_DISPLAY && eglConfig != null) {
                    val attribs = intArrayOf(EGL14.EGL_NONE)
                    previewEglSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, surface, attribs, 0)
                    if (hasValidFrame && previewEglSurface != EGL14.EGL_NO_SURFACE) {
                        renderLastFrameToPreview()
                    }
                }
            } catch (t: Throwable) {
                Log.e(tag, "Error setting preview surface", t)
            } finally {
                latch.countDown()
            }
        }
        latch.await(1, TimeUnit.SECONDS)
    }

    fun updatePreviewSize(width: Int, height: Int) {
        glHandler?.post {
            previewWidth = width
            previewHeight = height
            if (hasValidFrame && previewEglSurface != EGL14.EGL_NO_SURFACE) {
                renderLastFrameToPreview()
            }
        }
    }

    fun startEncoding(
        inputSurface: Surface,
        width: Int,
        height: Int,
        fps: Int,
        startTimeNs: Long
    ) {
        val latch = CountDownLatch(1)
        glHandler?.post {
            try {
                destroyEncoderSurface()
                encoderSurface = inputSurface
                encoderWidth = width
                encoderHeight = height
                targetFps = fps.coerceAtLeast(15)
                recordingStartNs = startTimeNs
                lastSubmittedPtsNs = -1L

                val attribs = intArrayOf(EGL14.EGL_NONE)
                encoderEglSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, inputSurface, attribs, 0)
                isRecording = encoderEglSurface != EGL14.EGL_NO_SURFACE

                if (isRecording && hasValidFrame) {
                    submitFrameToEncoder(SystemClock.elapsedRealtimeNanos())
                }
            } catch (t: Throwable) {
                Log.e(tag, "Failed to attach encoder EGL surface", t)
                isRecording = false
            } finally {
                latch.countDown()
            }
        }
        latch.await(2, TimeUnit.SECONDS)
    }

    fun stopEncoding() {
        val latch = CountDownLatch(1)
        glHandler?.post {
            isRecording = false
            glHandler?.removeCallbacks(repeatFrameRunnable)
            destroyEncoderSurface()
            latch.countDown()
        }
        latch.await(2, TimeUnit.SECONDS)
    }

    /**
     * Freezes incoming OES updates and keeps feeding the last valid frame into MediaCodec
     * at the target framerate while Camera2 closes the old lens and opens the new lens.
     */
    fun beginLensHold() {
        glHandler?.post {
            isHoldingFrame = true
            waitingFirstFrameAfterSwap = true
            skipWarmupFrames = 1
            if (isRecording) {
                glHandler?.removeCallbacks(repeatFrameRunnable)
                val intervalMs = (1000L / targetFps.coerceAtLeast(15)).coerceIn(16L, 67L)
                glHandler?.postDelayed(repeatFrameRunnable, intervalMs)
            }
        }
    }

    /**
     * Called once the new Camera2 lens capture session starts streaming.
     * Unfreezes on the first clean frame delivered by the new camera.
     */
    fun endLensHold() {
        glHandler?.post {
            // Allow incoming onFrameAvailable to clear hold cleanly
            skipWarmupFrames = 0
            waitingFirstFrameAfterSwap = true
            isHoldingFrame = false
            glHandler?.removeCallbacks(repeatFrameRunnable)
        }
    }

    fun resetFpsCounter() {
        glHandler?.post {
            frameTimestampsNs.clear()
            lastFpsEmitNs = 0L
        }
    }

    fun release() {
        val handler = glHandler ?: return
        val latch = CountDownLatch(1)
        handler.post {
            try {
                isRecording = false
                isHoldingFrame = false
                handler.removeCallbacksAndMessages(null)
                destroyEncoderSurface()
                destroyPreviewSurface()
                if (lastFrameFbo != 0) {
                    GLES30.glDeleteFramebuffers(1, intArrayOf(lastFrameFbo), 0)
                    lastFrameFbo = 0
                }
                if (lastFrameTexture != 0) {
                    GLES30.glDeleteTextures(1, intArrayOf(lastFrameTexture), 0)
                    lastFrameTexture = 0
                }
                cameraSurfaceTexture?.setOnFrameAvailableListener(null)
                cameraInputSurface?.release()
                cameraInputSurface = null
                cameraSurfaceTexture?.release()
                cameraSurfaceTexture = null
                if (oesTextureId != 0) {
                    GLES30.glDeleteTextures(1, intArrayOf(oesTextureId), 0)
                    oesTextureId = 0
                }
                if (oesProgram != 0) {
                    GLES30.glDeleteProgram(oesProgram)
                    oesProgram = 0
                }
                if (blitProgram != 0) {
                    GLES30.glDeleteProgram(blitProgram)
                    blitProgram = 0
                }
                if (offscreenEglSurface != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglDestroySurface(eglDisplay, offscreenEglSurface)
                    offscreenEglSurface = EGL14.EGL_NO_SURFACE
                }
                if (eglContext != EGL14.EGL_NO_CONTEXT) {
                    EGL14.eglDestroyContext(eglDisplay, eglContext)
                    eglContext = EGL14.EGL_NO_CONTEXT
                }
                if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglTerminate(eglDisplay)
                    eglDisplay = EGL14.EGL_NO_DISPLAY
                }
            } catch (t: Throwable) {
                Log.w(tag, "Error releasing EGL pipeline", t)
            } finally {
                latch.countDown()
            }
        }
        latch.await(2, TimeUnit.SECONDS)
        glThread?.quitSafely()
        glThread = null
        glHandler = null
    }

    private fun initEgl() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(eglDisplay != EGL14.EGL_NO_DISPLAY) { "Unable to get EGL14 display" }

        val version = IntArray(2)
        check(EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
            "Unable to initialize EGL14"
        }

        val configAttribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE
        )

        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        val chosen = EGL14.eglChooseConfig(eglDisplay, configAttribs, 0, configs, 0, 1, numConfigs, 0)
        if (!chosen || numConfigs[0] <= 0) {
            // Fallback to ES2 renderable bit if ES3 config flag isn't exposed
            configAttribs[9] = EGL14.EGL_OPENGL_ES2_BIT
            check(EGL14.eglChooseConfig(eglDisplay, configAttribs, 0, configs, 0, 1, numConfigs, 0) && numConfigs[0] > 0) {
                "Unable to choose EGLConfig"
            }
        }
        eglConfig = configs[0]

        val contextAttribs = intArrayOf(
            EGL14.EGL_CONTEXT_CLIENT_VERSION, 3,
            EGL14.EGL_NONE
        )
        eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, contextAttribs, 0)
        if (eglContext == EGL14.EGL_NO_CONTEXT) {
            contextAttribs[1] = 2
            eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, contextAttribs, 0)
        }
        check(eglContext != EGL14.EGL_NO_CONTEXT) { "Failed to create EGL context" }

        val pbufferAttribs = intArrayOf(
            EGL14.EGL_WIDTH, 1,
            EGL14.EGL_HEIGHT, 1,
            EGL14.EGL_NONE
        )
        offscreenEglSurface = EGL14.eglCreatePbufferSurface(eglDisplay, eglConfig, pbufferAttribs, 0)
        check(offscreenEglSurface != EGL14.EGL_NO_SURFACE) { "Failed to create offscreen pbuffer surface" }
        makeCurrent(offscreenEglSurface)
    }

    private fun initShaders() {
        val oesVert = """
            attribute vec4 aPosition;
            attribute vec4 aTextureCoord;
            uniform mat4 uMvpMatrix;
            uniform mat4 uStMatrix;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = uMvpMatrix * aPosition;
                vTexCoord = (uStMatrix * aTextureCoord).xy;
            }
        """.trimIndent()

        val oesFrag = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTexCoord;
            uniform samplerExternalOES sTexture;
            void main() {
                gl_FragColor = texture2D(sTexture, vTexCoord);
            }
        """.trimIndent()

        oesProgram = createProgram(oesVert, oesFrag)
        oesPosLoc = GLES30.glGetAttribLocation(oesProgram, "aPosition")
        oesTexLoc = GLES30.glGetAttribLocation(oesProgram, "aTextureCoord")
        oesMvpLoc = GLES30.glGetUniformLocation(oesProgram, "uMvpMatrix")
        oesStMatrixLoc = GLES30.glGetUniformLocation(oesProgram, "uStMatrix")

        val blitVert = """
            attribute vec4 aPosition;
            attribute vec4 aTextureCoord;
            uniform mat4 uMvpMatrix;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = uMvpMatrix * aPosition;
                vTexCoord = aTextureCoord.xy;
            }
        """.trimIndent()

        val blitFrag = """
            precision mediump float;
            varying vec2 vTexCoord;
            uniform sampler2D sTexture;
            void main() {
                gl_FragColor = texture2D(sTexture, vTexCoord);
            }
        """.trimIndent()

        blitProgram = createProgram(blitVert, blitFrag)
        blitPosLoc = GLES30.glGetAttribLocation(blitProgram, "aPosition")
        blitTexLoc = GLES30.glGetAttribLocation(blitProgram, "aTextureCoord")
        blitMvpLoc = GLES30.glGetUniformLocation(blitProgram, "uMvpMatrix")
    }

    private fun initCameraSurfaceTexture(width: Int, height: Int) {
        val tex = IntArray(1)
        GLES30.glGenTextures(1, tex, 0)
        oesTextureId = tex[0]

        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        val st = SurfaceTexture(oesTextureId)
        st.setDefaultBufferSize(width, height)
        st.setOnFrameAvailableListener({ onCameraFrameAvailable(it) }, glHandler)
        cameraSurfaceTexture = st
        cameraInputSurface = Surface(st)
    }

    private fun ensureLastFrameFbo(width: Int, height: Int) {
        if (lastFrameFbo != 0 && fboWidth == width && fboHeight == height) return

        if (lastFrameFbo != 0) {
            GLES30.glDeleteFramebuffers(1, intArrayOf(lastFrameFbo), 0)
            lastFrameFbo = 0
        }
        if (lastFrameTexture != 0) {
            GLES30.glDeleteTextures(1, intArrayOf(lastFrameTexture), 0)
            lastFrameTexture = 0
        }

        val tex = IntArray(1)
        GLES30.glGenTextures(1, tex, 0)
        lastFrameTexture = tex[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, lastFrameTexture)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA,
            width, height, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null
        )
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        val fbo = IntArray(1)
        GLES30.glGenFramebuffers(1, fbo, 0)
        lastFrameFbo = fbo[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, lastFrameFbo)
        GLES30.glFramebufferTexture2D(
            GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
            GLES30.GL_TEXTURE_2D, lastFrameTexture, 0
        )
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)

        fboWidth = width
        fboHeight = height
    }

    private fun onCameraFrameAvailable(st: SurfaceTexture) {
        val nowNs = SystemClock.elapsedRealtimeNanos()
        makeCurrent(offscreenEglSurface)

        try {
            st.updateTexImage()
            st.getTransformMatrix(stMatrix)
        } catch (t: Throwable) {
            Log.w(tag, "updateTexImage skipped", t)
            return
        }

        // If holding last frame during camera teardown/reopen, discard transitional buffer
        if (isHoldingFrame) {
            return
        }
        if (skipWarmupFrames > 0) {
            skipWarmupFrames--
            return
        }

        if (waitingFirstFrameAfterSwap) {
            waitingFirstFrameAfterSwap = false
            onFirstFrameAfterSwap()
        }

        // Measure genuine arriving camera FPS
        recordFpsSample(nowNs)

        // Step 1: Render incoming OES camera frame into persistent offscreen RGBA FBO
        ensureLastFrameFbo(streamWidth, streamHeight)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, lastFrameFbo)
        GLES30.glViewport(0, 0, fboWidth, fboHeight)
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)

        GLES30.glUseProgram(oesProgram)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES30.glUniformMatrix4fv(oesMvpLoc, 1, false, identityMatrix, 0)
        GLES30.glUniformMatrix4fv(oesStMatrixLoc, 1, false, stMatrix, 0)

        quadVertices.position(0)
        GLES30.glEnableVertexAttribArray(oesPosLoc)
        GLES30.glVertexAttribPointer(oesPosLoc, 2, GLES30.GL_FLOAT, false, 0, quadVertices)

        quadTexCoords.position(0)
        GLES30.glEnableVertexAttribArray(oesTexLoc)
        GLES30.glVertexAttribPointer(oesTexLoc, 2, GLES30.GL_FLOAT, false, 0, quadTexCoords)

        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glDisableVertexAttribArray(oesPosLoc)
        GLES30.glDisableVertexAttribArray(oesTexLoc)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)

        hasValidFrame = true

        // Step 2: Blit persistent frame to live preview SurfaceView
        if (previewEglSurface != EGL14.EGL_NO_SURFACE) {
            renderLastFrameToPreview()
        }

        // Step 3: Blit persistent frame to MediaCodec encoder surface if recording
        if (isRecording && encoderEglSurface != EGL14.EGL_NO_SURFACE) {
            submitFrameToEncoder(nowNs)
        }
    }

    private fun renderLastFrameToPreview() {
        if (previewEglSurface == EGL14.EGL_NO_SURFACE || previewWidth <= 0 || previewHeight <= 0) return
        if (!makeCurrent(previewEglSurface)) return

        GLES30.glViewport(0, 0, previewWidth, previewHeight)
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)

        // Check if SurfaceTexture.getTransformMatrix already rotated 90/270 deg
        val stAlreadyRotated = abs(stMatrix[1]) > 0.5f || abs(stMatrix[4]) > 0.5f
        val extraRotationDeg = if (stAlreadyRotated) {
            0f
        } else {
            // Rotate rear sensor output upright on the display
            -((sensorOrientation - displayRotationDegrees + 360) % 360).toFloat()
        }

        val isQuarterTurn = abs(extraRotationDeg % 180f) > 45f
        val srcW = if (stAlreadyRotated) fboHeight.toFloat() else fboWidth.toFloat()
        val srcH = if (stAlreadyRotated) fboWidth.toFloat() else fboHeight.toFloat()
        val effStreamW = if (isQuarterTurn) srcH else srcW
        val effStreamH = if (isQuarterTurn) srcW else srcH

        val scale = maxOf(
            previewWidth.toFloat() / effStreamW.coerceAtLeast(1f),
            previewHeight.toFloat() / effStreamH.coerceAtLeast(1f)
        )

        Matrix.setIdentityM(mvpMatrix, 0)
        // Right-to-left: buffer pixel size -> rotate upright -> uniform center-crop scale -> NDC
        Matrix.scaleM(mvpMatrix, 0, scale / previewWidth.toFloat(), scale / previewHeight.toFloat(), 1f)
        if (extraRotationDeg != 0f) {
            Matrix.rotateM(mvpMatrix, 0, extraRotationDeg, 0f, 0f, 1f)
        }
        Matrix.scaleM(mvpMatrix, 0, srcW, srcH, 1f)

        drawBlitQuad(mvpMatrix)
        EGL14.eglSwapBuffers(eglDisplay, previewEglSurface)
    }

    private fun submitFrameToEncoder(nowNs: Long) {
        if (!isRecording || encoderEglSurface == EGL14.EGL_NO_SURFACE) return
        if (!makeCurrent(encoderEglSurface)) return

        GLES30.glViewport(0, 0, encoderWidth, encoderHeight)
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)

        // Encoder always expects landscape buffer matching sensor orientation;
        // MediaMuxer orientationHint marks portrait/landscape playback cleanly.
        Matrix.setIdentityM(mvpMatrix, 0)
        drawBlitQuad(mvpMatrix)

        val relPtsNs = (nowNs - recordingStartNs).coerceAtLeast(0L)
        val monotonicPtsNs = if (relPtsNs <= lastSubmittedPtsNs) {
            lastSubmittedPtsNs + 1_000_000L // +1ms guaranteed monotonic guard
        } else {
            relPtsNs
        }
        lastSubmittedPtsNs = monotonicPtsNs

        EGLExt.eglPresentationTimeANDROID(eglDisplay, encoderEglSurface, monotonicPtsNs)
        EGL14.eglSwapBuffers(eglDisplay, encoderEglSurface)
    }

    private fun drawBlitQuad(mvp: FloatArray) {
        GLES30.glUseProgram(blitProgram)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, lastFrameTexture)
        GLES30.glUniformMatrix4fv(blitMvpLoc, 1, false, mvp, 0)

        quadVertices.position(0)
        GLES30.glEnableVertexAttribArray(blitPosLoc)
        GLES30.glVertexAttribPointer(blitPosLoc, 2, GLES30.GL_FLOAT, false, 0, quadVertices)

        quadTexCoords.position(0)
        GLES30.glEnableVertexAttribArray(blitTexLoc)
        GLES30.glVertexAttribPointer(blitTexLoc, 2, GLES30.GL_FLOAT, false, 0, quadTexCoords)

        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glDisableVertexAttribArray(blitPosLoc)
        GLES30.glDisableVertexAttribArray(blitTexLoc)
    }

    private fun recordFpsSample(nowNs: Long) {
        frameTimestampsNs.addLast(nowNs)
        val windowNs = 1_000_000_000L
        while (frameTimestampsNs.isNotEmpty() && nowNs - frameTimestampsNs.first() > windowNs) {
            frameTimestampsNs.removeFirst()
        }
        if (nowNs - lastFpsEmitNs >= 250_000_000L) {
            lastFpsEmitNs = nowNs
            val fps = if (frameTimestampsNs.size >= 2) {
                val spanSec = (frameTimestampsNs.last() - frameTimestampsNs.first()) / 1_000_000_000.0
                if (spanSec > 0.05) ((frameTimestampsNs.size - 1) / spanSec).toFloat() else 0f
            } else 0f
            onLiveFpsUpdated(fps)
        }
    }

    private fun makeCurrent(surface: EGLSurface): Boolean {
        if (eglDisplay == EGL14.EGL_NO_DISPLAY || eglContext == EGL14.EGL_NO_CONTEXT || surface == EGL14.EGL_NO_SURFACE) {
            return false
        }
        return EGL14.eglMakeCurrent(eglDisplay, surface, surface, eglContext)
    }

    private fun destroyPreviewSurface() {
        if (previewEglSurface != EGL14.EGL_NO_SURFACE && eglDisplay != EGL14.EGL_NO_DISPLAY) {
            makeCurrent(offscreenEglSurface)
            EGL14.eglDestroySurface(eglDisplay, previewEglSurface)
            previewEglSurface = EGL14.EGL_NO_SURFACE
        }
        previewSurface = null
    }

    private fun destroyEncoderSurface() {
        if (encoderEglSurface != EGL14.EGL_NO_SURFACE && eglDisplay != EGL14.EGL_NO_DISPLAY) {
            makeCurrent(offscreenEglSurface)
            EGL14.eglDestroySurface(eglDisplay, encoderEglSurface)
            encoderEglSurface = EGL14.EGL_NO_SURFACE
        }
        encoderSurface = null
    }

    private fun createProgram(vertexSrc: String, fragmentSrc: String): Int {
        val vert = compileShader(GLES30.GL_VERTEX_SHADER, vertexSrc)
        val frag = compileShader(GLES30.GL_FRAGMENT_SHADER, fragmentSrc)
        val prog = GLES30.glCreateProgram()
        GLES30.glAttachShader(prog, vert)
        GLES30.glAttachShader(prog, frag)
        GLES30.glLinkProgram(prog)
        val status = IntArray(1)
        GLES30.glGetProgramiv(prog, GLES30.GL_LINK_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES30.glGetProgramInfoLog(prog)
            GLES30.glDeleteProgram(prog)
            throw RuntimeException("GL program link failed: $log")
        }
        GLES30.glDeleteShader(vert)
        GLES30.glDeleteShader(frag)
        return prog
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, src)
        GLES30.glCompileShader(shader)
        val status = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES30.glGetShaderInfoLog(shader)
            GLES30.glDeleteShader(shader)
            throw RuntimeException("GL shader compile failed: $log")
        }
        return shader
    }

    private fun createFloatBuffer(data: FloatArray): FloatBuffer {
        return ByteBuffer.allocateDirect(data.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(data)
                position(0)
            }
    }

    companion object {
        private const val EGL_RECORDABLE_ANDROID = 0x3142
    }
}

package com.nothing.procam.encoder

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.view.Surface
import com.nothing.procam.data.VideoCodecType
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

data class RecordingSessionInfo(
    val inputSurface: Surface,
    val startTimeNs: Long,
    val activeCodec: VideoCodecType,
    val fileName: String,
    val outputUri: Uri
)

data class RecordingResult(
    val fileName: String?,
    val uri: Uri?,
    val savedFrames: Long,
    val error: String? = null
)

/**
 * Single persistent MediaCodec video encoder (H.265/HEVC or H.264) muxed with
 * AudioRecord (48kHz AAC-LC) via MediaMuxer directly into Movies/NothingProCam/
 * using MediaStore scoped storage.
 *
 * Strictly enforces monotonic presentation timestamps on both video and audio tracks
 * so mid-recording physical lens swaps never break A/V sync or crash MediaMuxer.
 */
class MediaCodecRecorder(private val context: Context) {
    private val tag = "MediaCodecRecorder"

    private var videoEncoder: MediaCodec? = null
    private var audioEncoder: MediaCodec? = null
    private var audioRecord: AudioRecord? = null
    private var muxer: MediaMuxer? = null
    private var pfd: ParcelFileDescriptor? = null
    private var outputUri: Uri? = null
    private var outputFileName: String? = null

    private var inputSurface: Surface? = null
    private var videoTrackIndex: Int = -1
    private var audioTrackIndex: Int = -1
    private var hasAudioTrack: Boolean = false
    private var muxerStarted: Boolean = false
    private val muxerLock = Any()

    private val isRecording = AtomicBoolean(false)
    private val stopRequested = AtomicBoolean(false)
    private var recordingStartNs: Long = 0L
    private var lastVideoPtsUs: Long = -1L
    private var lastAudioPtsUs: Long = -1L
    private var writtenVideoFrames: Long = 0L

    private var videoDrainThread: Thread? = null
    private var audioThread: Thread? = null

    @SuppressLint("MissingPermission")
    fun start(
        width: Int,
        height: Int,
        fps: Int,
        bitrateMbps: Int,
        requestedCodec: VideoCodecType,
        orientationHintDegrees: Int,
        includeAudio: Boolean
    ): RecordingSessionInfo {
        check(!isRecording.get()) { "Recorder is already running" }

        val activeCodec = resolveSupportedCodec(requestedCodec, width, height, fps)
        val fileName = "NPC_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())}.mp4"
        val (uri, fileDescriptor) = createMediaStoreVideoEntry(fileName)
        outputUri = uri
        outputFileName = fileName
        pfd = fileDescriptor

        try {
            val videoFormat = MediaFormat.createVideoFormat(activeCodec.mimeType, width, height).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                )
                setInteger(MediaFormat.KEY_BIT_RATE, (bitrateMbps.coerceIn(10, 150)) * 1_000_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps.coerceAtLeast(24))
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                setInteger(MediaFormat.KEY_PRIORITY, 0) // Real-time
            }

            val vCodec = MediaCodec.createEncoderByType(activeCodec.mimeType)
            vCodec.configure(videoFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = vCodec.createInputSurface()
            vCodec.start()
            videoEncoder = vCodec
            inputSurface = surface

            // Configure AAC 48kHz audio encoder + AudioRecord
            hasAudioTrack = false
            if (includeAudio) {
                try {
                    val sampleRate = 48_000
                    val channelConfig = AudioFormat.CHANNEL_IN_STEREO
                    val channelCount = 2
                    val minBuf = AudioRecord.getMinBufferSize(
                        sampleRate,
                        channelConfig,
                        AudioFormat.ENCODING_PCM_16BIT
                    )
                    val record = if (minBuf > 0) {
                        AudioRecord(
                            MediaRecorder.AudioSource.CAMCORDER,
                            sampleRate,
                            channelConfig,
                            AudioFormat.ENCODING_PCM_16BIT,
                            (minBuf * 4).coerceAtLeast(8192)
                        )
                    } else null

                    if (record != null && record.state == AudioRecord.STATE_INITIALIZED) {
                        val audioFormat = MediaFormat.createAudioFormat(
                            MediaFormat.MIMETYPE_AUDIO_AAC,
                            sampleRate,
                            channelCount
                        ).apply {
                            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                            setInteger(MediaFormat.KEY_BIT_RATE, 192_000)
                            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
                        }
                        val aCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
                        aCodec.configure(audioFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                        aCodec.start()
                        audioRecord = record
                        audioEncoder = aCodec
                        hasAudioTrack = true
                    } else {
                        record?.release()
                    }
                } catch (t: Throwable) {
                    Log.w(tag, "Audio setup failed; continuing with video-only recording", t)
                    audioRecord?.release()
                    audioRecord = null
                    audioEncoder?.release()
                    audioEncoder = null
                    hasAudioTrack = false
                }
            }

            val m = MediaMuxer(fileDescriptor.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            m.setOrientationHint((orientationHintDegrees % 360 + 360) % 360)
            muxer = m

            videoTrackIndex = -1
            audioTrackIndex = -1
            muxerStarted = false
            lastVideoPtsUs = -1L
            lastAudioPtsUs = -1L
            writtenVideoFrames = 0L
            stopRequested.set(false)
            isRecording.set(true)
            recordingStartNs = SystemClock.elapsedRealtimeNanos()

            audioRecord?.startRecording()

            videoDrainThread = Thread({ drainVideoLoop() }, "VideoDrainThread").apply { start() }
            if (hasAudioTrack) {
                audioThread = Thread({ pumpAndDrainAudioLoop() }, "AudioRecordThread").apply { start() }
            }

            return RecordingSessionInfo(
                inputSurface = surface,
                startTimeNs = recordingStartNs,
                activeCodec = activeCodec,
                fileName = fileName,
                outputUri = uri
            )
        } catch (t: Throwable) {
            cleanupOnFailure()
            throw t
        }
    }

    fun stop(): RecordingResult {
        if (!isRecording.getAndSet(false)) {
            return RecordingResult(null, null, 0L)
        }
        stopRequested.set(true)

        // Tell video encoder no more frames are coming from EGL
        runCatching { videoEncoder?.signalEndOfInputStream() }

        // Join drain threads with generous bounded timeouts
        runCatching { audioThread?.join(2500) }
        runCatching { videoDrainThread?.join(3500) }
        audioThread = null
        videoDrainThread = null

        var errorMsg: String? = null
        synchronized(muxerLock) {
            if (muxerStarted) {
                try {
                    muxer?.stop()
                } catch (t: Throwable) {
                    Log.w(tag, "MediaMuxer.stop() warning", t)
                    if (writtenVideoFrames == 0L) {
                        errorMsg = "Recording was too short to save"
                    }
                }
            } else {
                errorMsg = "No video frames were encoded"
            }
            runCatching { muxer?.release() }
            muxer = null
            muxerStarted = false
        }

        runCatching {
            audioRecord?.stop()
            audioRecord?.release()
        }
        audioRecord = null

        runCatching {
            audioEncoder?.stop()
            audioEncoder?.release()
        }
        audioEncoder = null

        runCatching {
            videoEncoder?.stop()
            videoEncoder?.release()
        }
        videoEncoder = null

        runCatching { inputSurface?.release() }
        inputSurface = null

        runCatching { pfd?.close() }
        pfd = null

        val savedUri = outputUri
        val savedName = outputFileName
        val frames = writtenVideoFrames
        outputUri = null
        outputFileName = null

        return if (savedUri != null && frames > 0 && errorMsg == null) {
            finalizeMediaStoreVideo(savedUri)
            RecordingResult(savedName, savedUri, frames, null)
        } else {
            if (savedUri != null) {
                runCatching { context.contentResolver.delete(savedUri, null, null) }
            }
            RecordingResult(null, null, frames, errorMsg ?: "Recording cancelled")
        }
    }

    private fun drainVideoLoop() {
        val codec = videoEncoder ?: return
        val bufferInfo = MediaCodec.BufferInfo()
        val deadlineAfterStopMs = 3000L
        var stopDeadlineMs = Long.MAX_VALUE

        while (true) {
            if (stopRequested.get() && stopDeadlineMs == Long.MAX_VALUE) {
                stopDeadlineMs = SystemClock.elapsedRealtime() + deadlineAfterStopMs
            }
            if (SystemClock.elapsedRealtime() > stopDeadlineMs) {
                break
            }

            val index = try {
                codec.dequeueOutputBuffer(bufferInfo, 10_000L)
            } catch (t: Throwable) {
                Log.w(tag, "Video dequeue error", t)
                break
            }

            when {
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (stopRequested.get() && !muxerStarted) break
                }
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    synchronized(muxerLock) {
                        val m = muxer ?: return
                        if (!muxerStarted) {
                            videoTrackIndex = m.addTrack(codec.outputFormat)
                            maybeStartMuxerLocked()
                        }
                    }
                }
                index >= 0 -> {
                    val outBuf = codec.getOutputBuffer(index)
                    if (outBuf != null && bufferInfo.size > 0 &&
                        (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                    ) {
                        synchronized(muxerLock) {
                            if (muxerStarted && videoTrackIndex >= 0) {
                                outBuf.position(bufferInfo.offset)
                                outBuf.limit(bufferInfo.offset + bufferInfo.size)
                                val pts = if (bufferInfo.presentationTimeUs <= lastVideoPtsUs) {
                                    lastVideoPtsUs + 1L
                                } else {
                                    bufferInfo.presentationTimeUs
                                }
                                bufferInfo.presentationTimeUs = pts
                                lastVideoPtsUs = pts
                                runCatching {
                                    muxer?.writeSampleData(videoTrackIndex, outBuf, bufferInfo)
                                    writtenVideoFrames++
                                }.onFailure { Log.w(tag, "writeSampleData(video) failed", it) }
                            }
                        }
                    }
                    codec.releaseOutputBuffer(index, false)
                    if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        break
                    }
                }
            }
        }
    }

    private fun pumpAndDrainAudioLoop() {
        val record = audioRecord ?: return
        val codec = audioEncoder ?: return
        val pcmChunk = ByteArray(4096)
        val bufferInfo = MediaCodec.BufferInfo()
        var inputEosSent = false
        var outputEosSeen = false
        val startNs = recordingStartNs

        while (!outputEosSeen) {
            if (!inputEosSent) {
                val inIndex = runCatching { codec.dequeueInputBuffer(5_000L) }.getOrDefault(-1)
                if (inIndex >= 0) {
                    val inBuf = codec.getInputBuffer(inIndex)
                    if (inBuf != null) {
                        inBuf.clear()
                        if (stopRequested.get()) {
                            val eosPtsUs = ((SystemClock.elapsedRealtimeNanos() - startNs) / 1000L).coerceAtLeast(0L)
                            codec.queueInputBuffer(
                                inIndex, 0, 0, eosPtsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            )
                            inputEosSent = true
                        } else {
                            val readBytes = record.read(pcmChunk, 0, minOf(pcmChunk.size, inBuf.remaining()))
                            val ptsUs = ((SystemClock.elapsedRealtimeNanos() - startNs) / 1000L).coerceAtLeast(0L)
                            if (readBytes > 0) {
                                inBuf.put(pcmChunk, 0, readBytes)
                                codec.queueInputBuffer(inIndex, 0, readBytes, ptsUs, 0)
                            } else {
                                codec.queueInputBuffer(inIndex, 0, 0, ptsUs, 0)
                            }
                        }
                    }
                }
            }

            while (true) {
                val outIndex = runCatching { codec.dequeueOutputBuffer(bufferInfo, 5_000L) }.getOrDefault(-1)
                when {
                    outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> break
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        synchronized(muxerLock) {
                            val m = muxer
                            if (m != null && !muxerStarted) {
                                audioTrackIndex = m.addTrack(codec.outputFormat)
                                maybeStartMuxerLocked()
                            }
                        }
                    }
                    outIndex >= 0 -> {
                        val outBuf = codec.getOutputBuffer(outIndex)
                        if (outBuf != null && bufferInfo.size > 0 &&
                            (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                        ) {
                            synchronized(muxerLock) {
                                if (muxerStarted && audioTrackIndex >= 0) {
                                    outBuf.position(bufferInfo.offset)
                                    outBuf.limit(bufferInfo.offset + bufferInfo.size)
                                    val pts = if (bufferInfo.presentationTimeUs <= lastAudioPtsUs) {
                                        lastAudioPtsUs + 1L
                                    } else {
                                        bufferInfo.presentationTimeUs
                                    }
                                    bufferInfo.presentationTimeUs = pts
                                    lastAudioPtsUs = pts
                                    runCatching {
                                        muxer?.writeSampleData(audioTrackIndex, outBuf, bufferInfo)
                                    }.onFailure { Log.w(tag, "writeSampleData(audio) failed", it) }
                                }
                            }
                        }
                        codec.releaseOutputBuffer(outIndex, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputEosSeen = true
                            break
                        }
                    }
                }
            }
        }
    }

    private fun maybeStartMuxerLocked() {
        if (muxerStarted) return
        val readyVideo = videoTrackIndex >= 0
        val readyAudio = !hasAudioTrack || audioTrackIndex >= 0
        if (readyVideo && readyAudio) {
            runCatching {
                muxer?.start()
                muxerStarted = true
            }.onFailure {
                Log.e(tag, "Failed to start MediaMuxer", it)
            }
        }
    }

    private fun resolveSupportedCodec(
        requested: VideoCodecType,
        width: Int,
        height: Int,
        fps: Int
    ): VideoCodecType {
        if (requested == VideoCodecType.AVC) return VideoCodecType.AVC
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        val supportsHevc = list.codecInfos.any { info ->
            info.isEncoder && info.supportedTypes.any { it.equals(VideoCodecType.HEVC.mimeType, ignoreCase = true) } &&
                runCatching {
                    info.getCapabilitiesForType(VideoCodecType.HEVC.mimeType)
                        .videoCapabilities
                        ?.areSizeAndRateSupported(width, height, fps.toDouble()) ?: false
                }.getOrDefault(false)
        }
        return if (supportsHevc) VideoCodecType.HEVC else VideoCodecType.AVC
    }

    private fun createMediaStoreVideoEntry(fileName: String): Pair<Uri, ParcelFileDescriptor> {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(
                MediaStore.Video.Media.RELATIVE_PATH,
                "${Environment.DIRECTORY_MOVIES}/NothingProCam"
            )
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Failed to create MediaStore entry for $fileName")
        val fd = resolver.openFileDescriptor(uri, "rw")
            ?: throw IllegalStateException("Failed to open output file descriptor for $fileName")
        return Pair(uri, fd)
    }

    private fun finalizeMediaStoreVideo(uri: Uri) {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.IS_PENDING, 0)
        }
        runCatching {
            context.contentResolver.update(uri, values, null, null)
        }.onFailure {
            Log.w(tag, "Failed to clear IS_PENDING on $uri", it)
        }
    }

    private fun cleanupOnFailure() {
        isRecording.set(false)
        runCatching { audioRecord?.release() }
        audioRecord = null
        runCatching { audioEncoder?.release() }
        audioEncoder = null
        runCatching { videoEncoder?.release() }
        videoEncoder = null
        runCatching { inputSurface?.release() }
        inputSurface = null
        runCatching { muxer?.release() }
        muxer = null
        runCatching { pfd?.close() }
        pfd = null
        outputUri?.let { runCatching { context.contentResolver.delete(it, null, null) } }
        outputUri = null
    }
}

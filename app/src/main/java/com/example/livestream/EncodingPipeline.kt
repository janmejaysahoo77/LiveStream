package com.example.livestream

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Handler
import android.os.Looper
import com.pedro.common.TimeUtils
import com.pedro.encoder.CodecErrorCallback
import com.pedro.encoder.Frame
import com.pedro.encoder.audio.AudioEncoder
import com.pedro.encoder.audio.GetAudioData
import com.pedro.encoder.utils.CodecUtil
import com.pedro.encoder.video.FormatVideoEncoder
import com.pedro.encoder.video.GetVideoData
import com.pedro.encoder.video.VideoEncoder
import java.nio.ByteBuffer

internal enum class VideoEncodingResolution(
    val label: String,
    val width: Int,
    val height: Int,
    val targetBitrate: Int
) {
    HD_720("720p", 1280, 720, 3_000_000),
    FULL_HD_1080("1080p", 1920, 1080, 6_000_000)
}

internal data class AudioCaptureFormat(val sampleRate: Int, val stereo: Boolean)

internal data class EncodingCapabilities(
    val videoBitrates: Map<VideoEncodingResolution, Int>,
    val audioFormat: AudioCaptureFormat,
    val audioBitrate: Int
) {
    fun supports(resolution: VideoEncodingResolution): Boolean = videoBitrates.containsKey(resolution)
}

/** Receives the already encoded buffers for the active RTMP/RTMPS session. */
internal interface EncodedStreamSink {
    fun onVideoInfo(sps: ByteBuffer, pps: ByteBuffer?, vps: ByteBuffer?)
    fun onVideoData(buffer: ByteBuffer, info: MediaCodec.BufferInfo)
    fun onAudioData(buffer: ByteBuffer, info: MediaCodec.BufferInfo)
}

/** Queries the same preferred encoder ordering RootEncoder uses before offering a size. */
internal object EncodingCapabilityDiscovery {
    private const val TARGET_FPS = 30

    fun discover(): EncodingCapabilities {
        val videoEncoder = CodecUtil.getAllEncoders(MediaFormat.MIMETYPE_VIDEO_AVC, true, true)
            .firstOrNull { info ->
                val caps = CodecUtil.getCapabilities(info, MediaFormat.MIMETYPE_VIDEO_AVC)
                caps?.colorFormats?.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface) == true
            } ?: throw IllegalStateException("No H.264 surface encoder is available on this device.")

        val videoCaps = CodecUtil.getCapabilities(videoEncoder, MediaFormat.MIMETYPE_VIDEO_AVC)
            ?.videoCapabilities
            ?: throw IllegalStateException("The H.264 encoder did not report video capabilities.")
        val videoBitrates = VideoEncodingResolution.entries.mapNotNull { resolution ->
            val supported = runCatching {
                videoCaps.areSizeAndRateSupported(resolution.width, resolution.height, TARGET_FPS.toDouble())
            }.getOrDefault(false)
            if (!supported) return@mapNotNull null
            val range = videoCaps.bitrateRange
            resolution to resolution.targetBitrate.coerceIn(range.lower, range.upper)
        }.toMap()
        if (videoBitrates.isEmpty()) {
            throw IllegalStateException("The available H.264 encoder does not support 720p or 1080p at 30 FPS.")
        }

        val audioEncoder = CodecUtil.getAllEncoders(MediaFormat.MIMETYPE_AUDIO_AAC, true)
            .firstOrNull() ?: throw IllegalStateException("No AAC audio encoder is available on this device.")
        val audioCaps = CodecUtil.getCapabilities(audioEncoder, MediaFormat.MIMETYPE_AUDIO_AAC)
            ?.audioCapabilities
            ?: throw IllegalStateException("The AAC encoder did not report audio capabilities.")
        if (audioCaps.maxInputChannelCount < 1) {
            throw IllegalStateException("The AAC encoder does not support microphone input channels.")
        }
        val preferredRates = intArrayOf(48_000, 44_100, 32_000, 24_000, 22_050, 16_000, 12_000, 11_025, 8_000)
        val supportedRates = preferredRates.filter { rate ->
            runCatching { audioCaps.isSampleRateSupported(rate) }.getOrDefault(false)
        }
        val sampleRate = supportedRates.firstOrNull()
            ?: audioCaps.supportedSampleRates?.firstOrNull()
            ?: throw IllegalStateException("The AAC encoder does not report a supported microphone sample rate.")
        val audioFormat = AudioCaptureFormat(
            sampleRate = sampleRate,
            stereo = audioCaps.maxInputChannelCount >= 2
        )
        val audioRange = audioCaps.bitrateRange
        val audioBitrate = 128_000.coerceIn(audioRange.lower, audioRange.upper)
        return EncodingCapabilities(videoBitrates, audioFormat, audioBitrate)
    }
}

/** Encodes the existing camera and microphone sessions and forwards output to an optional stream sink. */
internal class RootEncoderEncodingPipeline(
    private val cameraPreview: RootEncoderCameraPreview,
    private val microphoneInput: RootEncoderMicrophoneInput
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var videoEncoder: VideoEncoder? = null
    private var audioEncoder: AudioEncoder? = null
    @Volatile private var streamSink: EncodedStreamSink? = null
    @Volatile private var errorListener: (String) -> Unit = {}

    private val encoderErrorCallback = object : CodecErrorCallback {
        override fun onCodecError(type: CodecUtil.CodecTypeError, error: MediaCodec.CodecException) {
            reportError("${type.name}: ${error.message ?: "codec failure"}")
        }

        override fun onEncodeError(type: CodecUtil.CodecTypeError, error: IllegalStateException): Boolean {
            reportError("${type.name}: ${error.message ?: "encoding failure"}")
            return false
        }
    }

    fun setErrorListener(listener: (String) -> Unit) {
        errorListener = listener
    }

    fun setStreamSink(sink: EncodedStreamSink?) {
        streamSink = sink
    }

    @Synchronized
    fun start(resolution: VideoEncodingResolution, capabilities: EncodingCapabilities) {
        if (isEncoding()) return
        check(microphoneInput.isRunning()) { "Enable the microphone before starting audio and video encoding." }
        val videoBitrate = capabilities.videoBitrates[resolution]
            ?: throw IllegalArgumentException("${resolution.label} at 30 FPS is not supported by the selected H.264 encoder.")

        try {
            microphoneInput.configure(capabilities.audioFormat)
            val startTimestamp = TimeUtils.getCurrentTimeMicro()
            val video = VideoEncoder(object : GetVideoData {
                override fun onVideoInfo(sps: ByteBuffer, pps: ByteBuffer?, vps: ByteBuffer?) {
                    streamSink?.onVideoInfo(sps, pps, vps)
                }
                override fun getVideoData(videoBuffer: ByteBuffer, info: MediaCodec.BufferInfo) {
                    streamSink?.onVideoData(videoBuffer, info)
                }
                override fun onVideoFormat(mediaFormat: MediaFormat) = Unit
            })
            video.setEncoderErrorCallback(encoderErrorCallback)
            check(
                video.prepareVideoEncoder(
                    resolution.width,
                    resolution.height,
                    TARGET_FPS,
                    videoBitrate,
                    0,
                    I_FRAME_INTERVAL_SECONDS,
                    FormatVideoEncoder.SURFACE
                )
            ) { "H.264 encoder initialization failed for ${resolution.label}." }
            videoEncoder = video

            val audio = createAudioEncoder(capabilities)
            audioEncoder = audio

            cameraPreview.setEncodingResolution(resolution.width, resolution.height)
            video.start(startTimestamp)
            audio.start(startTimestamp)
            val inputSurface = video.inputSurface
                ?: throw IllegalStateException("The H.264 encoder did not provide an input surface.")
            cameraPreview.attachEncoderSurface(inputSurface)
            microphoneInput.setPcmDataListener { frame -> audio.inputPCMData(frame) }
        } catch (error: Exception) {
            stop()
            throw error
        }
    }

    @Synchronized
    fun stop() {
        microphoneInput.setPcmDataListener { }
        runCatching { cameraPreview.detachEncoderSurface() }
        audioEncoder?.let { runCatching { it.stop() } }
        audioEncoder = null
        videoEncoder?.let { runCatching { it.stop() } }
        videoEncoder = null
        cameraPreview.resetEncodingResolution()
    }

    @Synchronized
    fun isEncoding(): Boolean = videoEncoder?.isRunning == true && audioEncoder?.isRunning == true

    fun release() = stop()

    private fun createAudioEncoder(capabilities: EncodingCapabilities): AudioEncoder {
        val audio = AudioEncoder(object : GetAudioData {
            override fun getAudioData(audioBuffer: ByteBuffer, info: MediaCodec.BufferInfo) {
                streamSink?.onAudioData(audioBuffer, info)
            }
            override fun onAudioFormat(mediaFormat: MediaFormat) = Unit
        })
        audio.setEncoderErrorCallback(encoderErrorCallback)
        check(
            audio.prepareAudioEncoder(
                capabilities.audioBitrate,
                capabilities.audioFormat.sampleRate,
                capabilities.audioFormat.stereo
            )
        ) { "AAC encoder initialization failed for ${capabilities.audioFormat.sampleRate} Hz." }
        return audio
    }

    private fun reportError(message: String) {
        mainHandler.post { errorListener(message) }
    }

    private companion object {
        const val TARGET_FPS = 30
        const val I_FRAME_INTERVAL_SECONDS = 2
    }
}

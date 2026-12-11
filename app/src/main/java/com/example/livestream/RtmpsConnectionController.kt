package com.example.livestream

import android.net.Uri
import android.os.Handler
import android.os.Looper
import com.pedro.common.AudioCodec
import com.pedro.common.ConnectChecker
import com.pedro.common.VideoCodec
import com.pedro.rtmp.rtmp.RtmpClient
import java.net.URI
import java.nio.ByteBuffer
import android.media.MediaCodec

internal sealed interface RtmpsConnectionState {
    data object Idle : RtmpsConnectionState
    data object Connecting : RtmpsConnectionState
    data object Connected : RtmpsConnectionState
    data class Retrying(val attempt: Int, val maximum: Int) : RtmpsConnectionState
    data object Disconnecting : RtmpsConnectionState
    data class Failed(val message: String) : RtmpsConnectionState
}

/** Owns the RTMPS client and routes the active encoder output to it. */
internal class RtmpsConnectionController(
    private val encodingPipeline: RootEncoderEncodingPipeline
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile
    var state: RtmpsConnectionState = RtmpsConnectionState.Idle
        private set

    @Volatile private var stateListener: (RtmpsConnectionState) -> Unit = {}
    @Volatile private var client: RtmpClient? = null
    @Volatile private var disconnectRequested = false
    @Volatile private var terminalFailure = false
    @Volatile private var terminalFailureMessage: String? = null
    private var retryAttempt = 0

    private val connectChecker = object : ConnectChecker {
        override fun onConnectionStarted(url: String) {
            // RootEncoder includes the full publish URL here. Deliberately discard it.
        }

        override fun onConnectionSuccess() {
            onMain {
                if (!disconnectRequested && !terminalFailure) publish(RtmpsConnectionState.Connected)
            }
        }

        override fun onConnectionFailed(reason: String) {
            onMain { handleConnectionFailure(reason) }
        }

        override fun onDisconnect() {
            onMain {
                client = null
                if (terminalFailure) {
                    encodingPipeline.stop()
                    terminalFailure = false
                    val failureMessage = terminalFailureMessage ?: CONNECTION_FAILURE_MESSAGE
                    terminalFailureMessage = null
                    publish(RtmpsConnectionState.Failed(failureMessage))
                    return@onMain
                }
                if (disconnectRequested) {
                    encodingPipeline.stop()
                    disconnectRequested = false
                    retryAttempt = 0
                    publish(RtmpsConnectionState.Idle)
                } else {
                    encodingPipeline.setStreamSink(null)
                    encodingPipeline.stop()
                    publish(RtmpsConnectionState.Failed(DISCONNECTED_MESSAGE))
                }
            }
        }

        override fun onAuthError() {
            onMain { handleConnectionFailure(AUTH_FAILURE_REASON) }
        }

        override fun onAuthSuccess() = Unit

        override fun onNewBitrate(bitrate: Long) = Unit
    }

    fun setStateListener(listener: (RtmpsConnectionState) -> Unit) {
        stateListener = listener
        listener(state)
    }

    @Synchronized
    fun connect(
        serverUrl: String,
        streamKey: String,
        resolution: VideoEncodingResolution,
        capabilities: EncodingCapabilities
    ) {
        if (state != RtmpsConnectionState.Idle && state !is RtmpsConnectionState.Failed) return

        val endpoint = try {
            RtmpsEndpointBuilder.build(serverUrl, streamKey)
        } catch (error: IllegalArgumentException) {
            publish(RtmpsConnectionState.Failed(error.message ?: INVALID_INPUT_MESSAGE))
            return
        }

        val rtmpClient = RtmpClient(connectChecker).apply {
            setVideoCodec(VideoCodec.H264)
            setAudioCodec(AudioCodec.AAC)
            setReTries(MAX_RETRIES)
            setLogs(false)
            setVideoResolution(resolution.width, resolution.height)
            setFps(TARGET_FPS)
            setAudioInfo(capabilities.audioFormat.sampleRate, capabilities.audioFormat.stereo)
        }
        client = rtmpClient
        disconnectRequested = false
        terminalFailure = false
        retryAttempt = 0
        encodingPipeline.setStreamSink(object : EncodedStreamSink {
            override fun onVideoInfo(sps: ByteBuffer, pps: ByteBuffer?, vps: ByteBuffer?) {
                rtmpClient.setVideoInfo(sps, pps, vps)
            }

            override fun onVideoData(buffer: ByteBuffer, info: MediaCodec.BufferInfo) {
                rtmpClient.sendVideo(buffer, info)
            }

            override fun onAudioData(buffer: ByteBuffer, info: MediaCodec.BufferInfo) {
                rtmpClient.sendAudio(buffer, info)
            }
        })

        try {
            encodingPipeline.start(resolution, capabilities)
            publish(RtmpsConnectionState.Connecting)
            rtmpClient.connect(endpoint)
        } catch (_: Exception) {
            terminalFailure = true
            terminalFailureMessage = START_FAILURE_MESSAGE
            encodingPipeline.setStreamSink(null)
            publish(RtmpsConnectionState.Disconnecting)
            runCatching { rtmpClient.disconnect() }
        }
    }

    @Synchronized
    fun disconnect() {
        if (state == RtmpsConnectionState.Disconnecting) return
        val activeClient = client
        encodingPipeline.setStreamSink(null)
        terminalFailure = false
        terminalFailureMessage = null
        retryAttempt = 0
        if (activeClient == null) {
            encodingPipeline.stop()
            disconnectRequested = false
            publish(RtmpsConnectionState.Idle)
            return
        }
        disconnectRequested = true
        publish(RtmpsConnectionState.Disconnecting)
        activeClient.disconnect()
    }

    @Synchronized
    fun fail(message: String) {
        if (state == RtmpsConnectionState.Disconnecting) return
        terminalFailure = true
        terminalFailureMessage = message
        disconnectRequested = false
        encodingPipeline.setStreamSink(null)
        val activeClient = client
        if (activeClient == null) {
            encodingPipeline.stop()
            terminalFailure = false
            terminalFailureMessage = null
            publish(RtmpsConnectionState.Failed(message))
        } else {
            publish(RtmpsConnectionState.Disconnecting)
            activeClient.disconnect()
        }
    }

    fun release() = disconnect()

    private fun handleConnectionFailure(reason: String) {
        val activeClient = client ?: return
        if (disconnectRequested || terminalFailure) return
        if (activeClient.shouldRetry(reason)) {
            retryAttempt += 1
            publish(RtmpsConnectionState.Retrying(retryAttempt, MAX_RETRIES))
            activeClient.reConnect(RETRY_DELAY_MS)
        } else {
            terminalFailure = true
            terminalFailureMessage = CONNECTION_FAILURE_MESSAGE
            encodingPipeline.setStreamSink(null)
            publish(RtmpsConnectionState.Disconnecting)
            activeClient.disconnect()
        }
    }

    private fun publish(newState: RtmpsConnectionState) {
        state = newState
        onMain { stateListener(newState) }
    }

    private fun onMain(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action()
        } else {
            mainHandler.post(action)
        }
    }

    private companion object {
        const val MAX_RETRIES = 3
        const val RETRY_DELAY_MS = 2_000L
        const val TARGET_FPS = 30
        const val INVALID_INPUT_MESSAGE = "Enter a valid RTMPS server URL and stream key."
        const val START_FAILURE_MESSAGE = "Could not start the encoder or RTMPS connection."
        const val CONNECTION_FAILURE_MESSAGE =
            "Connection failed. Check the RTMPS server URL, stream key, and network."
        const val DISCONNECTED_MESSAGE = "The RTMPS connection was interrupted."
        const val AUTH_FAILURE_REASON = "Authentication failed"
    }
}

/** Builds a publish URL from a base service URL and a separately supplied key. */
internal object RtmpsEndpointBuilder {
    fun build(serverUrl: String, streamKey: String): String {
        val trimmedUrl = serverUrl.trim()
        val trimmedKey = streamKey.trim()
        require(trimmedUrl.isNotEmpty() && trimmedKey.isNotEmpty()) {
            "Enter both the RTMPS server URL and stream key."
        }
        require(trimmedKey.none(Char::isISOControl)) {
            "The stream key contains unsupported control characters."
        }

        val parsed = try {
            URI(trimmedUrl)
        } catch (_: Exception) {
            throw IllegalArgumentException("Enter a valid RTMPS server URL.")
        }
        require(parsed.scheme.equals("rtmps", ignoreCase = true) &&
            !parsed.isOpaque &&
            !parsed.host.isNullOrBlank() &&
            parsed.rawUserInfo == null &&
            parsed.rawQuery == null &&
            parsed.rawFragment == null
        ) {
            "Use an RTMPS server URL with a host and application path, without credentials or query parameters."
        }
        require(parsed.rawPath.orEmpty().split('/').any { it.isNotBlank() }) {
            "Include the RTMPS application path in the server URL."
        }

        return try {
            Uri.parse(trimmedUrl)
                .buildUpon()
                .scheme("rtmps")
                .appendPath(trimmedKey)
                .build()
                .toString()
        } catch (_: Exception) {
            throw IllegalArgumentException("Enter a valid RTMPS server URL and stream key.")
        }
    }
}

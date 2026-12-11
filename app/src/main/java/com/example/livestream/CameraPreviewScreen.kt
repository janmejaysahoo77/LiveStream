package com.example.livestream

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Surface
import android.view.TextureView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.pedro.encoder.input.sources.video.Camera2Source
import com.pedro.encoder.Frame
import com.pedro.encoder.input.audio.GetMicrophoneData
import com.pedro.encoder.input.sources.audio.MicrophoneSource
import com.pedro.encoder.input.video.CameraCallbacks
import com.pedro.encoder.input.video.CameraHelper
import com.pedro.library.view.GlStreamInterface

private enum class CameraPermissionState {
    GRANTED,
    DENIED,
    PERMANENTLY_DENIED
}

private enum class MicrophonePermissionState {
    GRANTED,
    DENIED,
    PERMANENTLY_DENIED
}

private enum class BroadcastUiState {
    IDLE,
    PREPARING,
    CONNECTING,
    LIVE,
    RECONNECTING,
    STOPPING,
    FAILED
}

private data class PreviewSurface(
    val surface: Surface,
    val width: Int,
    val height: Int
)

@Composable
fun CameraPreviewScreen() {
    val context = LocalContext.current
    val activity = context as? Activity
    val lifecycleOwner = LocalLifecycleOwner.current
    var permissionState by remember {
        mutableStateOf(
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                CameraPermissionState.GRANTED
            } else {
                CameraPermissionState.DENIED
            }
        )
    }
    var requestCount by rememberSaveable { mutableIntStateOf(0) }
    var cameraRequestPending by remember { mutableStateOf(false) }
    var previewSurface by remember { mutableStateOf<PreviewSurface?>(null) }
    var previewError by remember { mutableStateOf<String?>(null) }
    var hasMultipleCameras by remember { mutableStateOf(false) }
    var previewStarted by remember { mutableStateOf(false) }
    var isSwitchingCamera by remember { mutableStateOf(false) }
    var microphonePermissionState by remember {
        mutableStateOf(
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                MicrophonePermissionState.GRANTED
            } else {
                MicrophonePermissionState.DENIED
            }
        )
    }
    var microphoneRequestCount by rememberSaveable { mutableIntStateOf(0) }
    var microphoneRequested by rememberSaveable { mutableStateOf(false) }
    var microphoneRequestPending by remember { mutableStateOf(false) }
    var microphoneSettingsPending by remember { mutableStateOf(false) }
    var microphoneCaptureActive by remember { mutableStateOf(false) }
    var microphoneMessage by remember { mutableStateOf<String?>(null) }
    var rtmpsServerUrl by remember { mutableStateOf("") }
    var streamKey by remember { mutableStateOf("") }
    var broadcastState by remember { mutableStateOf(BroadcastUiState.IDLE) }
    var broadcastMessage by remember { mutableStateOf<String?>(null) }
    var liveStartRequested by remember { mutableStateOf(false) }
    var selectedEncodingResolution by rememberSaveable { mutableStateOf(VideoEncodingResolution.HD_720) }
    var encodingCapabilityError by remember { mutableStateOf<String?>(null) }
    var encodingCapabilities by remember { mutableStateOf<EncodingCapabilities?>(null) }
    var isResumed by remember {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
    }
    val cameraPreview = remember(context) { RootEncoderCameraPreview(context.applicationContext) }
    val microphoneInput = remember(context) { RootEncoderMicrophoneInput() }
    val encodingPipeline = remember(cameraPreview, microphoneInput) {
        RootEncoderEncodingPipeline(cameraPreview, microphoneInput)
    }
    val rtmpsController = remember(encodingPipeline) {
        RtmpsConnectionController(encodingPipeline)
    }

    LaunchedEffect(cameraPreview) {
        cameraPreview.setCameraErrorListener { error -> previewError = error }
    }

    LaunchedEffect(encodingPipeline) {
        encodingPipeline.setErrorListener { error ->
            liveStartRequested = false
            rtmpsController.fail("Encoding failed: $error")
        }
    }

    LaunchedEffect(rtmpsController) {
        rtmpsController.setStateListener { state ->
            when (state) {
                RtmpsConnectionState.Idle -> {
                    broadcastState = BroadcastUiState.IDLE
                    broadcastMessage = null
                    liveStartRequested = false
                    microphoneRequested = false
                    microphoneInput.stop()
                    microphoneCaptureActive = false
                }
                RtmpsConnectionState.Connecting -> {
                    broadcastState = BroadcastUiState.CONNECTING
                    broadcastMessage = null
                }
                RtmpsConnectionState.Connected -> {
                    broadcastState = BroadcastUiState.LIVE
                    broadcastMessage = null
                }
                is RtmpsConnectionState.Retrying -> {
                    broadcastState = BroadcastUiState.RECONNECTING
                    broadcastMessage = null
                }
                RtmpsConnectionState.Disconnecting -> broadcastState = BroadcastUiState.STOPPING
                is RtmpsConnectionState.Failed -> {
                    broadcastState = BroadcastUiState.FAILED
                    broadcastMessage = state.message
                    liveStartRequested = false
                    microphoneRequested = false
                    microphoneInput.stop()
                    microphoneCaptureActive = false
                }
            }
        }
    }

    LaunchedEffect(Unit) {
        runCatching {
            withContext(Dispatchers.Default) { EncodingCapabilityDiscovery.discover() }
        }.onSuccess {
            encodingCapabilities = it
            encodingCapabilityError = null
        }.onFailure { error ->
            encodingCapabilityError = error.message ?: "No compatible encoders are available."
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        cameraRequestPending = false
        permissionState = when {
            granted -> CameraPermissionState.GRANTED
            activity != null && !ActivityCompat.shouldShowRequestPermissionRationale(activity, Manifest.permission.CAMERA) && requestCount > 1 ->
                CameraPermissionState.PERMANENTLY_DENIED
            else -> CameraPermissionState.DENIED
        }
        if (!granted && liveStartRequested) {
            liveStartRequested = false
            broadcastState = BroadcastUiState.FAILED
            broadcastMessage = "Camera permission is required to go live."
        }
    }

    val microphonePermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        microphoneRequestPending = false
        if (granted) {
            microphonePermissionState = MicrophonePermissionState.GRANTED
            microphoneMessage = null
        } else {
            val permanentlyDenied = activity != null &&
                !ActivityCompat.shouldShowRequestPermissionRationale(activity, Manifest.permission.RECORD_AUDIO) &&
                microphoneRequestCount > 1
            microphonePermissionState = if (permanentlyDenied) {
                MicrophonePermissionState.PERMANENTLY_DENIED
            } else {
                MicrophonePermissionState.DENIED
            }
            microphoneRequested = false
            if (liveStartRequested) {
                liveStartRequested = false
                broadcastState = BroadcastUiState.FAILED
            }
            microphoneMessage = if (permanentlyDenied) {
                "Microphone permission is disabled. Open Settings to enable it."
            } else {
                "Microphone permission was denied. Camera preview is still available."
            }
            if (broadcastState == BroadcastUiState.FAILED) {
                broadcastMessage = microphoneMessage
            }
        }
    }

    fun requestCameraPermission() {
        cameraRequestPending = true
        requestCount += 1
        permissionLauncher.launch(Manifest.permission.CAMERA)
    }

    fun requestMicrophonePermission() {
        microphoneRequestPending = true
        microphoneRequestCount += 1
        microphonePermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
    }

    fun failLiveStart(message: String) {
        liveStartRequested = false
        microphoneRequested = false
        broadcastState = BroadcastUiState.FAILED
        broadcastMessage = message
    }

    fun requestLiveStart() {
        if (liveStartRequested ||
            broadcastState !in setOf(BroadcastUiState.IDLE, BroadcastUiState.FAILED)
        ) return

        try {
            RtmpsEndpointBuilder.build(rtmpsServerUrl, streamKey)
        } catch (error: IllegalArgumentException) {
            failLiveStart(error.message ?: "Enter a valid RTMPS server URL and stream key.")
            return
        }

        broadcastMessage = null
        broadcastState = BroadcastUiState.PREPARING
        liveStartRequested = true

        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestCameraPermission()
            return
        }
        permissionState = CameraPermissionState.GRANTED

        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            microphoneRequested = true
            if (microphonePermissionState == MicrophonePermissionState.PERMANENTLY_DENIED) {
                microphoneSettingsPending = true
                broadcastMessage = "Enable microphone permission in Settings to continue."
                openAppSettings(context)
            } else {
                requestMicrophonePermission()
            }
            return
        }

        microphonePermissionState = MicrophonePermissionState.GRANTED
        microphoneRequested = true
    }

    fun stopLive() {
        if (broadcastState == BroadcastUiState.IDLE || broadcastState == BroadcastUiState.FAILED) return
        broadcastState = BroadcastUiState.STOPPING
        broadcastMessage = null
        liveStartRequested = false
        rtmpsController.disconnect()
    }

    LaunchedEffect(Unit) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            permissionState = CameraPermissionState.GRANTED
        } else {
            requestCameraPermission()
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    isResumed = true
                    permissionState = if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                        CameraPermissionState.GRANTED
                    } else {
                        permissionState
                    }
                    val hasMicrophonePermission = ContextCompat.checkSelfPermission(
                        context,
                        Manifest.permission.RECORD_AUDIO
                    ) == PackageManager.PERMISSION_GRANTED
                    microphonePermissionState = when {
                        hasMicrophonePermission -> MicrophonePermissionState.GRANTED
                        microphonePermissionState == MicrophonePermissionState.GRANTED -> MicrophonePermissionState.DENIED
                        microphoneSettingsPending -> MicrophonePermissionState.PERMANENTLY_DENIED
                        else -> microphonePermissionState
                    }
                    if (microphoneSettingsPending) {
                        microphoneSettingsPending = false
                        if (!hasMicrophonePermission) {
                            microphoneRequested = false
                            if (liveStartRequested) {
                                failLiveStart("Microphone permission is required to go live.")
                            }
                        }
                    }
                }
                Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP -> {
                    if (!cameraRequestPending && !microphoneRequestPending && !microphoneSettingsPending) {
                        stopLive()
                    }
                    isResumed = false
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val currentPreviewSurface by rememberUpdatedState(previewSurface)
    val textureListener = remember {
        object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
                previewSurface?.surface?.release()
                previewSurface = PreviewSurface(Surface(surfaceTexture), width, height)
            }

            override fun onSurfaceTextureSizeChanged(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
                currentPreviewSurface?.let { previewSurface = it.copy(width = width, height = height) }
            }

            override fun onSurfaceTextureDestroyed(surfaceTexture: SurfaceTexture): Boolean {
                stopLive()
                cameraPreview.stop()
                previewSurface?.surface?.release()
                previewSurface = null
                return true
            }

            override fun onSurfaceTextureUpdated(surfaceTexture: SurfaceTexture) = Unit
        }
    }

    LaunchedEffect(permissionState, isResumed, previewSurface) {
        val surface = previewSurface
        if (permissionState == CameraPermissionState.GRANTED && isResumed && surface != null) {
            try {
                previewError = null
                cameraPreview.start(surface.surface, surface.width, surface.height)
                hasMultipleCameras = cameraPreview.hasMultipleCameras()
                previewStarted = true
            } catch (error: Exception) {
                cameraPreview.stop()
                previewStarted = false
                hasMultipleCameras = false
                previewError = error.message ?: "The camera preview could not be started."
            }
        } else {
            cameraPreview.stop()
            previewStarted = false
            hasMultipleCameras = false
        }
    }

    LaunchedEffect(microphoneRequested, microphonePermissionState, isResumed) {
        if (microphoneRequested && microphonePermissionState == MicrophonePermissionState.GRANTED && isResumed) {
            try {
                microphoneInput.start()
                microphoneCaptureActive = true
                microphoneMessage = null
            } catch (error: Exception) {
                microphoneInput.stop()
                microphoneCaptureActive = false
                microphoneRequested = false
                microphoneMessage = "Could not start microphone: ${error.message ?: "audio input unavailable"}"
                if (liveStartRequested) {
                    failLiveStart("Microphone initialization failed. Check microphone permission and try again.")
                }
            }
        } else {
            microphoneInput.stop()
            microphoneCaptureActive = false
        }
    }

    LaunchedEffect(
        liveStartRequested,
        permissionState,
        microphonePermissionState,
        previewStarted,
        previewError,
        microphoneCaptureActive,
        isResumed,
        encodingCapabilities,
        encodingCapabilityError,
        selectedEncodingResolution
    ) {
        if (!liveStartRequested || !isResumed) return@LaunchedEffect
        if (permissionState != CameraPermissionState.GRANTED ||
            microphonePermissionState != MicrophonePermissionState.GRANTED
        ) return@LaunchedEffect
        if (previewError != null) {
            failLiveStart("Camera initialization failed. Check camera permission and try again.")
            return@LaunchedEffect
        }
        if (!previewStarted || !microphoneCaptureActive) return@LaunchedEffect
        val capabilities = encodingCapabilities
        if (capabilities == null) {
            if (encodingCapabilityError != null) {
                failLiveStart(encodingCapabilityError ?: "No compatible encoders are available.")
            }
            return@LaunchedEffect
        }
        if (!capabilities.supports(selectedEncodingResolution)) {
            failLiveStart("${selectedEncodingResolution.label} encoding is not supported on this device.")
            return@LaunchedEffect
        }

        try {
            rtmpsController.connect(
                rtmpsServerUrl,
                streamKey,
                selectedEncodingResolution,
                capabilities
            )
            streamKey = ""
        } catch (_: Exception) {
            failLiveStart("Could not prepare the live stream. Please try again.")
            rtmpsController.disconnect()
        }
    }

    DisposableEffect(cameraPreview, microphoneInput, encodingPipeline, rtmpsController) {
        onDispose {
            rtmpsController.release()
            encodingPipeline.release()
            cameraPreview.release()
            microphoneInput.release()
            previewSurface?.surface?.release()
        }
    }

    Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(
            factory = { viewContext ->
                TextureView(viewContext).apply {
                    surfaceTextureListener = textureListener
                }
            },
            modifier = Modifier.fillMaxSize()
        )

        if (permissionState == CameraPermissionState.GRANTED && isResumed) {
            val connectionBusy = liveStartRequested ||
                broadcastState in setOf(
                    BroadcastUiState.PREPARING,
                    BroadcastUiState.CONNECTING,
                    BroadcastUiState.LIVE,
                    BroadcastUiState.RECONNECTING,
                    BroadcastUiState.STOPPING
                )
            Column(
                modifier = Modifier.align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(top = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = rtmpsServerUrl,
                    onValueChange = { rtmpsServerUrl = it },
                    enabled = !connectionBusy,
                    label = { Text("RTMPS server URL") },
                    placeholder = { Text("rtmps://server/app") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)
                )
                OutlinedTextField(
                    value = streamKey,
                    onValueChange = { streamKey = it },
                    enabled = !connectionBusy,
                    label = { Text("Stream key") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (previewStarted) {
                        if (hasMultipleCameras) {
                            Button(
                                enabled = !isSwitchingCamera,
                                onClick = {
                                    if (!isSwitchingCamera) {
                                        isSwitchingCamera = true
                                        previewError = cameraPreview.switchCamera()
                                        isSwitchingCamera = false
                                    }
                                }
                            ) {
                                Text(if (isSwitchingCamera) "Switching…" else "Switch camera")
                            }
                        } else {
                            Text("Only one camera available", color = Color.White)
                        }
                    }

                    Button(
                        enabled = !microphoneRequestPending && !connectionBusy,
                        onClick = {
                            when {
                                microphoneRequested -> {
                                    microphoneRequested = false
                                    microphoneMessage = null
                                }
                                microphonePermissionState == MicrophonePermissionState.GRANTED -> {
                                    microphoneRequested = true
                                    microphoneMessage = null
                                }
                                microphonePermissionState == MicrophonePermissionState.PERMANENTLY_DENIED -> {
                                    microphoneRequested = true
                                    microphoneSettingsPending = true
                                    openAppSettings(context)
                                }
                                else -> {
                                    microphoneRequested = true
                                    microphoneMessage = null
                                    requestMicrophonePermission()
                                }
                            }
                        }
                    ) {
                        Text(
                            text = when {
                                microphoneRequestPending -> "Requesting permission…"
                                microphoneCaptureActive -> "Disable microphone"
                                microphonePermissionState == MicrophonePermissionState.PERMANENTLY_DENIED -> "Microphone settings"
                                else -> "Enable microphone"
                            }
                        )
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (connectionBusy) {
                        Button(
                            enabled = broadcastState != BroadcastUiState.STOPPING,
                            onClick = ::stopLive
                        ) {
                            Text(if (broadcastState == BroadcastUiState.STOPPING) "Stopping…" else "Stop Live")
                        }
                    } else {
                        Button(
                            enabled = !cameraRequestPending && !microphoneRequestPending,
                            onClick = ::requestLiveStart
                        ) {
                            Text(if (broadcastState == BroadcastUiState.FAILED) "Start Live Again" else "Start Live")
                        }
                    }
                }
                Text(
                    text = when (broadcastState) {
                        BroadcastUiState.IDLE -> "Idle"
                        BroadcastUiState.PREPARING -> "Preparing"
                        BroadcastUiState.CONNECTING -> "Connecting"
                        BroadcastUiState.LIVE -> "Live"
                        BroadcastUiState.RECONNECTING -> "Reconnecting"
                        BroadcastUiState.STOPPING -> "Stopping"
                        BroadcastUiState.FAILED -> "Failed: ${broadcastMessage ?: "Could not start live stream."}"
                    },
                    color = Color.White,
                    modifier = Modifier.padding(horizontal = 16.dp)
                )

                encodingCapabilities?.let { capabilities ->
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        VideoEncodingResolution.entries.forEach { resolution ->
                            Button(
                                enabled = !connectionBusy && capabilities.supports(resolution),
                                onClick = { selectedEncodingResolution = resolution }
                            ) {
                                Text(
                                    if (selectedEncodingResolution == resolution) "${resolution.label} ✓"
                                    else resolution.label
                                )
                            }
                        }
                    }
                }

                encodingCapabilityError?.let { error ->
                    Text(error, color = Color.White, modifier = Modifier.padding(horizontal = 16.dp))
                }
                broadcastMessage?.let { message ->
                    if (broadcastState != BroadcastUiState.FAILED) {
                        Text(message, color = Color.White, modifier = Modifier.padding(horizontal = 16.dp))
                    }
                }
            }
        }

        if (permissionState != CameraPermissionState.GRANTED) {
            Column(
                modifier = Modifier.align(Alignment.Center).padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = if (permissionState == CameraPermissionState.PERMANENTLY_DENIED) {
                        "Camera access is disabled for this app. Enable it in Settings to use the preview."
                    } else {
                        "Allow camera access to show a live preview."
                    },
                    color = Color.White,
                    style = MaterialTheme.typography.bodyLarge
                )
                if (permissionState == CameraPermissionState.PERMANENTLY_DENIED) {
                    Button(onClick = { openAppSettings(context) }) {
                        Text("Open settings")
                    }
                } else {
                    Button(onClick = ::requestCameraPermission) {
                        Text("Allow camera")
                    }
                }
            }
        } else if (!isResumed || previewSurface == null) {
            Column(
                modifier = Modifier.align(Alignment.Center),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                CircularProgressIndicator(color = Color.White)
                Text("Starting camera preview…", color = Color.White)
            }
        }

        if (previewError != null || microphoneMessage != null) {
            Column(
                modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                    .background(Color(0xCC202124)).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                previewError?.let { message ->
                    Text("Camera preview unavailable: $message", color = Color.White)
                }
                microphoneMessage?.let { message ->
                    Text(message, color = Color.White)
                }
            }
        }
    }
}

private fun openAppSettings(context: Context) {
    val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
        data = Uri.fromParts("package", context.packageName, null)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    context.startActivity(intent)
}

/** Owns the RootEncoder camera source and shared GL renderer for preview and encoding. */
internal class RootEncoderCameraPreview(context: Context) {
    private val cameraSource = Camera2Source(context)
    private val glRenderer = GlStreamInterface(context)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var cameraStarted = false
    private var rendererStarted = false
    private var previewAttached = false
    private var encoderSurface: Surface? = null
    private var switchInProgress = false
    private var cameraErrorListener: (String) -> Unit = {}

    init {
        cameraSource.setCameraCallback(object : CameraCallbacks {
            override fun onCameraChanged(facing: CameraHelper.Facing) = Unit

            override fun onCameraError(error: String) {
                mainHandler.post { cameraErrorListener(error) }
            }

            override fun onCameraOpened() = Unit

            override fun onCameraDisconnected() {
                mainHandler.post { cameraErrorListener("The camera disconnected.") }
            }
        })
    }

    fun setCameraErrorListener(listener: (String) -> Unit) {
        cameraErrorListener = listener
    }

    fun hasMultipleCameras(): Boolean = runCatching { cameraSource.camerasAvailable().size > 1 }.getOrDefault(false)

    fun start(surface: Surface, width: Int, height: Int) {
        if (!surface.isValid || width <= 0 || height <= 0) return
        if (rendererStarted) {
            glRenderer.setPreviewResolution(width, height)
            return
        }

        try {
            check(cameraSource.init(PREVIEW_WIDTH, PREVIEW_HEIGHT, PREVIEW_FPS, 0)) {
                "The camera does not support the selected preview size."
            }
            // GlStreamInterface uses these dimensions for its render surface; no encoder is created or started here.
            glRenderer.setEncoderSize(PREVIEW_WIDTH, PREVIEW_HEIGHT)
            glRenderer.setOrientationConfig(cameraSource.getOrientationConfig())
            glRenderer.start()
            rendererStarted = true
            cameraSource.start(glRenderer.surfaceTexture)
            cameraStarted = true
            glRenderer.attachPreview(surface)
            previewAttached = true
            glRenderer.setPreviewResolution(width, height)
        } catch (error: Exception) {
            stop()
            throw error
        }
    }

    fun stop() {
        switchInProgress = false
        detachEncoderSurface()
        if (cameraStarted) runCatching { cameraSource.stop() }
        cameraStarted = false
        if (previewAttached) runCatching { glRenderer.deAttachPreview() }
        previewAttached = false
        if (rendererStarted) runCatching { glRenderer.stop() }
        rendererStarted = false
    }

    fun setEncodingResolution(width: Int, height: Int) {
        check(rendererStarted) { "Camera preview renderer is not running." }
        glRenderer.setEncoderSize(width, height)
    }

    fun attachEncoderSurface(surface: Surface) {
        check(rendererStarted) { "Camera preview renderer is not running." }
        check(surface.isValid) { "The H.264 encoder input surface is invalid." }
        detachEncoderSurface()
        glRenderer.addMediaCodecSurface(surface)
        encoderSurface = surface
    }

    fun detachEncoderSurface() {
        if (encoderSurface == null) return
        if (rendererStarted) runCatching { glRenderer.removeMediaCodecSurface() }
        encoderSurface = null
    }

    fun resetEncodingResolution() {
        if (rendererStarted) runCatching { glRenderer.setEncoderSize(PREVIEW_WIDTH, PREVIEW_HEIGHT) }
    }

    @Synchronized
    fun switchCamera(): String? {
        if (switchInProgress) return "Camera switch is already in progress."
        if (!cameraStarted || !rendererStarted || !previewAttached) return "The camera preview is not ready."
        if (!hasMultipleCameras()) return "Only one camera is available on this device."

        switchInProgress = true
        val previousFacing = cameraSource.getCameraFacing()
        return try {
            // RootEncoder stops the active Camera2 session before opening the other facing.
            cameraSource.switchCamera()
            null
        } catch (error: Exception) {
            // Restore the prior facing and preview if opening the requested camera failed.
            runCatching {
                if (cameraSource.getCameraFacing() != previousFacing) cameraSource.switchCamera()
                if (!cameraSource.isRunning()) cameraSource.start(glRenderer.surfaceTexture)
            }
            "Could not switch camera: ${error.message ?: "camera unavailable"}"
        } finally {
            switchInProgress = false
        }
    }

    fun release() {
        stop()
        runCatching { cameraSource.release() }
    }

    private companion object {
        const val PREVIEW_WIDTH = 1280
        const val PREVIEW_HEIGHT = 720
        const val PREVIEW_FPS = 30
    }
}

/** Captures PCM through RootEncoder without forwarding it to an encoder or stream. */
internal class RootEncoderMicrophoneInput {
    private var microphoneSource: MicrophoneSource? = null
    @Volatile private var pcmDataListener: (Frame) -> Unit = {}
    private var captureFormat = AudioCaptureFormat(sampleRate = DEFAULT_SAMPLE_RATE, stereo = true)

    fun isRunning(): Boolean = microphoneSource?.isRunning() == true

    fun setPcmDataListener(listener: (Frame) -> Unit) {
        pcmDataListener = listener
    }

    @Synchronized
    fun configure(format: AudioCaptureFormat) {
        if (captureFormat == format) return
        val restart = isRunning()
        stop()
        captureFormat = format
        if (restart) start()
    }

    @Synchronized
    fun start() {
        if (microphoneSource?.isRunning() == true) return

        val source = MicrophoneSource()
        try {
            check(source.init(captureFormat.sampleRate, captureFormat.stereo, false, false)) {
                "Microphone input initialization failed."
            }
            source.start(object : GetMicrophoneData {
                override fun inputPCMData(frame: Frame) {
                    pcmDataListener(frame)
                }
            })
            microphoneSource = source
        } catch (error: Exception) {
            runCatching { source.stop() }
            runCatching { source.release() }
            throw error
        }
    }

    @Synchronized
    fun stop() {
        microphoneSource?.let { source ->
            runCatching { source.stop() }
            runCatching { source.release() }
        }
        microphoneSource = null
    }

    fun release() = stop()

    private companion object {
        const val DEFAULT_SAMPLE_RATE = 32_000
    }
}

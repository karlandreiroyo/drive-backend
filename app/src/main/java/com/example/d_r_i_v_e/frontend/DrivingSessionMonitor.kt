package com.example.d_r_i_v_e.frontend

import android.Manifest
import android.content.pm.PackageManager
import android.os.SystemClock
import android.util.Log
import android.util.Size
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraState
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.Observer
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.d_r_i_v_e.alerts.LocalAlertManager
import com.example.d_r_i_v_e.alerts.rememberLocalAlertManager
import com.example.d_r_i_v_e.backend.Esp32AlertController
import com.example.d_r_i_v_e.backend.routes.DetectionViewModel
import com.example.d_r_i_v_e.backend.routes.DrivingSessionState
import com.example.d_r_i_v_e.ml.DetectionAnalyzer
import com.example.d_r_i_v_e.ml.DetectionResult
import com.example.d_r_i_v_e.ml.DriverMonitorFrame
import com.example.d_r_i_v_e.ml.HeuristicDriverMonitor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

private const val TAG = "DrivingSessionMonitor"
private const val ANALYSIS_INTERVAL_MS = 140L // ~7 FPS para hindi mag-overheat/lag kahit matagal ang biyahe
private const val HARDWARE_PING_INTERVAL_MS = 250L
private const val FRAME_FRESH_MS = 1_000L // kapag mas luma pa rito ang huling frame, hindi na ituturing na drowsy
private const val CAMERA_STARTUP_GRACE_MS = 2_500L

@Composable
fun DrivingSessionMonitor(
    detectionViewModel: DetectionViewModel,
    alertController: Esp32AlertController,
    previewSurface: Preview.SurfaceProvider?,
    // Pinapasa mula sa AppNavigation para iisa lang ang TextToSpeech engine sa
    // buong session (kailangan din ng LiveFeedScreen para sa Pi/relay voice).
    sharedAlertManager: LocalAlertManager? = null
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val sessionState by detectionViewModel.sessionState.collectAsState()
    val isActive = sessionState == DrivingSessionState.Active

    val localAlertManager = sharedAlertManager ?: if (isActive) rememberLocalAlertManager() else null
    val alertScope = remember { CoroutineScope(SupervisorJob() + Dispatchers.Default) }
    val sessionReadyAt = remember { AtomicLong(0L) }

    // Huling estado mula sa camera frames; binabasa ng heartbeat sa ibaba.
    val latestDrowsy = remember { AtomicBoolean(false) }
    val lastFrameAt = remember { AtomicLong(0L) }

    DisposableEffect(isActive, alertController) {
        if (isActive) {
            sessionReadyAt.set(SystemClock.elapsedRealtime() + CAMERA_STARTUP_GRACE_MS)
            latestDrowsy.set(false)
            lastFrameAt.set(0L)
            alertController.reset()
            onDispose {
                sessionReadyAt.set(0L)
                alertController.forceStop(alertScope)
            }
        } else {
            sessionReadyAt.set(0L)
            onDispose { }
        }
    }

    // Heartbeat papunta sa ESP32: tuloy-tuloy ang ping kahit walang mukha/frame,
    // para hindi mag-FAILSAFE_TIMEOUT ang hardware habang aktibo ang session.
    LaunchedEffect(isActive, alertController) {
        if (!isActive) return@LaunchedEffect
        while (true) {
            delay(HARDWARE_PING_INTERVAL_MS)
            val now = SystemClock.elapsedRealtime()
            val frameIsFresh = now - lastFrameAt.get() < FRAME_FRESH_MS
            val gracePassed = now >= sessionReadyAt.get()
            val shouldAlert = frameIsFresh && gracePassed && latestDrowsy.get()
            runCatching { alertController.onReading(shouldAlert, alertScope) }
                .onFailure { Log.w(TAG, "Hardware ping failed: ${it.message}") }
        }
    }

    val handleEvent: (DetectionResult) -> Unit = { result ->
        Log.d(TAG, "handleEvent ${result.label}, session=${detectionViewModel.sessionState.value}")
        if (detectionViewModel.sessionState.value == DrivingSessionState.Active) {
            val gracePassed = SystemClock.elapsedRealtime() >= sessionReadyAt.get()
            if (gracePassed) {
                runCatching {
                    localAlertManager?.triggerDetectionAlert(result.label, result.confidence)
                }.onFailure { Log.w(TAG, "Local audio alert failed: ${it.message}") }
            }
            detectionViewModel.onDetection(result)
        }
    }
    val onEvent by rememberUpdatedState(handleEvent)

    val handleFrame: (DriverMonitorFrame) -> Unit = { frame ->
        detectionViewModel.onMonitorFrame(frame)
        latestDrowsy.set(frame.drowsy)
        lastFrameAt.set(SystemClock.elapsedRealtime())
    }
    val onFrame by rememberUpdatedState(handleFrame)

    var provider by remember { mutableStateOf<ProcessCameraProvider?>(null) }

    DisposableEffect(context) {
        val disposed = AtomicBoolean(false)
        try {
            val future = ProcessCameraProvider.getInstance(context)
            future.addListener({
                if (disposed.get()) return@addListener
                try {
                    provider = future.get()
                } catch (e: Exception) {
                    Log.e(TAG, "Camera provider initialization failed", e)
                    detectionViewModel.onCameraError("Camera unavailable (${e.javaClass.simpleName}). Check Logcat: $TAG.")
                }
            }, ContextCompat.getMainExecutor(context))
        } catch (e: Exception) {
            Log.e(TAG, "Camera provider initialization failed", e)
            detectionViewModel.onCameraError("Camera unavailable (${e.javaClass.simpleName}). Check Logcat: $TAG.")
        }
        onDispose { disposed.set(true) }
    }

    // Unified CameraX Lifecycle: Pinapanatiling active ang ImageAnalysis kahit mag-switch ng tabs
    DisposableEffect(provider, isActive, lifecycleOwner) {
        val cameraProvider = provider
        if (!isActive || cameraProvider == null) return@DisposableEffect onDispose { }

        val disposed = AtomicBoolean(false)
        val analysisExecutor = Executors.newSingleThreadExecutor()
        val lastAnalyzedAt = AtomicLong(0L)

        val analyzer = DetectionAnalyzer(
            monitor = HeuristicDriverMonitor(),
            onEvent = { result -> if (!disposed.get()) onEvent(result) },
            onFrame = { frame -> if (!disposed.get()) onFrame(frame) }
        )

        val resolutionSelector = ResolutionSelector.Builder()
            .setResolutionStrategy(
                ResolutionStrategy(
                    Size(640, 480),
                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                )
            )
            .build()

        val analysis = ImageAnalysis.Builder()
            .setResolutionSelector(resolutionSelector)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()
            .also { imageAnalysis ->
                imageAnalysis.setAnalyzer(analysisExecutor) { imageProxy ->
                    val now = SystemClock.elapsedRealtime()
                    if (disposed.get() || now - lastAnalyzedAt.get() < ANALYSIS_INTERVAL_MS) {
                        imageProxy.close()
                        return@setAnalyzer
                    }
                    lastAnalyzedAt.set(now)
                    analyzer.analyze(imageProxy)
                }
            }

        var camera: Camera? = null
        val cameraObserver = Observer<CameraState> { state ->
            val error = state.error
            if (!disposed.get() && error != null) {
                Log.e(TAG, "Camera state error ${error.code}", error.cause)
                detectionViewModel.onCameraError("Camera unavailable (code ${error.code}). Close other camera apps and retry.")
            }
        }

        try {
            check(hasCameraPermission(context)) { "Camera permission is not granted" }
            cameraProvider.unbindAll()
            val boundCamera = cameraProvider.bindToLifecycle(
                lifecycleOwner, selectCamera(cameraProvider), analysis
            )
            camera = boundCamera
            boundCamera.cameraInfo.cameraState.observe(lifecycleOwner, cameraObserver)
            Log.d(TAG, "Camera analyzer bound (640x480 throttled)")
        } catch (e: Exception) {
            Log.e(TAG, "Camera analyzer binding failed", e)
            detectionViewModel.onCameraError("Camera failed to start (${e.javaClass.simpleName}). Check Logcat: $TAG.")
        }

        onDispose {
            disposed.set(true)
            camera?.cameraInfo?.cameraState?.removeObserver(cameraObserver)
            analysis.clearAnalyzer()
            cameraProvider.unbind(analysis)
            analysisExecutor.execute { analyzer.close() }
            analysisExecutor.shutdown()
        }
    }

    // Preview use case: naka-bind lang kapag nasa Live Feed screen, hindi nakaka-interrupt sa ImageAnalysis
    DisposableEffect(provider, isActive, previewSurface, lifecycleOwner) {
        val cameraProvider = provider
        if (!isActive || cameraProvider == null || previewSurface == null) {
            return@DisposableEffect onDispose { }
        }
        val preview = Preview.Builder().build().also { it.surfaceProvider = previewSurface }
        try {
            check(hasCameraPermission(context)) { "Camera permission is not granted" }
            cameraProvider.bindToLifecycle(lifecycleOwner, selectCamera(cameraProvider), preview)
        } catch (e: Exception) {
            Log.e(TAG, "Camera preview binding failed", e)
        }
        onDispose { cameraProvider.unbind(preview) }
    }
}

private fun hasCameraPermission(context: android.content.Context): Boolean =
    ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

private fun selectCamera(provider: ProcessCameraProvider): CameraSelector = when {
    provider.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA) -> CameraSelector.DEFAULT_FRONT_CAMERA
    provider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA) -> CameraSelector.DEFAULT_BACK_CAMERA
    else -> error("No camera is available on this device")
}
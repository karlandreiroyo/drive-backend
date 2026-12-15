package com.example.d_r_i_v_e.frontend

import android.Manifest
import android.content.pm.PackageManager
import android.util.Log
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Preview
import androidx.camera.view.PreviewView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.d_r_i_v_e.alerts.LocalAlertManager
import com.example.d_r_i_v_e.alerts.rememberLocalAlertManager
import com.example.d_r_i_v_e.backend.Esp32Service
import com.example.d_r_i_v_e.backend.routes.DetectionEvent
import com.example.d_r_i_v_e.backend.routes.DetectionViewModel
import com.example.d_r_i_v_e.backend.routes.DrivingSessionState
import com.example.d_r_i_v_e.backend.routes.HardwareStatus
import com.example.d_r_i_v_e.backend.routes.LocalLogStatus
import com.example.d_r_i_v_e.ml.DetectionResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

private const val TAG = "LiveFeedScreen"
private const val CAMERA_STARTUP_GRACE_MS = 3_500L

/**
 * Pinakamababang gap sa pagitan ng dalawang Pi-detected incident na ise-save
 * sa trip history (at magti-trigger ng email/SMS). Pinipigilan nito ang spam
 * kapag tuloy-tuloy ang pag-post ng Pi habang nakapikit ang driver.
 */
private const val PI_INCIDENT_COOLDOWN_MS = 8_000L

/**
 * Pinakamababang gap sa pagitan ng dalawang sinasabing boses para sa iisang
 * tuloy-tuloy na drowsy state. Mas maikli sa incident cooldown dahil ang
 * pagbigkas ay hindi sumusulat sa database.
 */
private const val VOICE_ALERT_COOLDOWN_MS = 3_000L

/** Resulta ng isang poll sa Cloudflare relay kasama ang verbose diagnostic status. */
private data class RelayPollResult(
    val detected: Boolean,
    val label: String,
    val timestamp: Long,
    val confidence: Float,
    val detail: String
)

private suspend fun clearRemoteAndLocalAlertState(reasonLabel: String) {
    withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        try {
            val clearConn = (URL("https://drive-app-relay.webcam-cloud-server.workers.dev/update")
                .openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Cache-Control", "no-store")
                doOutput = true
                connectTimeout = 2000
                readTimeout = 2000
            }
            val clearPayload = """{"drowsy":false,"label":"$reasonLabel","confidence":0,"smsSentOnline":false,"timestamp":$now}"""
            clearConn.outputStream.use { it.write(clearPayload.toByteArray(Charsets.UTF_8)) }
            val code = clearConn.responseCode
            Log.d(TAG, "Relay clear response ($reasonLabel): HTTP $code")
            clearConn.disconnect()
        } catch (e: Exception) {
            Log.w(TAG, "Relay clear failed ($reasonLabel): ${e.message}")
        }

        // Local mode lang kailangan ng direct ESP32 /clear. Sa cloud relay, ang
        // POST sa /update sa itaas na ang nagse-set ng drowsy=false, kaya ang
        // hardcoded LAN IP ay basta timeout lang sa bawat transition.
        val baseUrl = runCatching { Esp32Service.getBaseUrl() }.getOrNull().orEmpty()
        if (baseUrl.startsWith("http://", ignoreCase = true)) {
            try {
                val localClear = (URL("$baseUrl/clear")
                    .openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    setRequestProperty("Cache-Control", "no-store")
                    connectTimeout = 1200
                    readTimeout = 1200
                }
                val localCode = localClear.responseCode
                Log.d(TAG, "Local ESP32 /clear response: HTTP $localCode")
                localClear.disconnect()
            } catch (e: Exception) {
                Log.w(TAG, "Local ESP32 /clear skipped/failed ($baseUrl): ${e.message}")
            }
        }
    }
}

/** Ginagawang pare-pareho ang label ng Pi sa mga label ng on-device detector. */
private fun normalizePiLabel(raw: String): String {
    val t = raw.trim().lowercase()
    return if (t.contains("yawn")) "Yawn" else "Drowsiness"
}

@Composable
fun LiveFeedScreen(
    hardwareStatus: HardwareStatus = HardwareStatus(),
    isHardwareAlertActive: Boolean = false,
    onPreviewSurfaceChanged: (Preview.SurfaceProvider?) -> Unit = {},
    onTabDashboardClick: () -> Unit = {},
    onTabCameraClick: () -> Unit = {},
    onTabMapClick: () -> Unit = {},
    onTabSettingsClick: () -> Unit = {},
    // Iisa lang ang gamitin na TextToSpeech engine kasama ng DrivingSessionMonitor.
    sharedAlertManager: LocalAlertManager? = null
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val activityOwner = context as? ViewModelStoreOwner
    val detectionViewModel: DetectionViewModel = if (activityOwner != null) {
        viewModel(viewModelStoreOwner = activityOwner)
    } else {
        viewModel()
    }

    val sessionState by detectionViewModel.sessionState.collectAsState()
    val sessionStartedAt by detectionViewModel.sessionStartedAt.collectAsState()
    val isDrivingActive = sessionState == DrivingSessionState.Active || sessionStartedAt != null
    val isSessionBusy = sessionState == DrivingSessionState.Starting ||
            sessionState == DrivingSessionState.Stopping
    val detectionCount by detectionViewModel.sessionDetectionCount.collectAsState()
    val lastEvent by detectionViewModel.lastEvent.collectAsState()
    val logStatus by detectionViewModel.logStatus.collectAsState()
    val statusMessage by detectionViewModel.statusMessage.collectAsState()

    val isEsp32Online = hardwareStatus.esp32Connected

    var cloudflareDrowsyActive by remember { mutableStateOf(false) }
    var cloudflareAlertLabel by remember { mutableStateOf("Eyes Closed") }
    var cloudflareAlertConfidence by remember { mutableFloatStateOf(0.90f) }
    var cloudflareAlertTriggerKey by remember { mutableLongStateOf(0L) }
    var relayVerboseStatus by remember { mutableStateOf("Relay idle (waiting for active Pi session)") }
    var isSessionPausedByHardware by remember { mutableStateOf(false) }

    val pi = rememberPiCamera(isDrivingActive && isEsp32Online)

    // Fallback lang kung hindi nag-pass ng shared engine ang AppNavigation; sa
    // normal na daloy iisa lang ang TextToSpeech na nabubuo sa buong session.
    val alertManager = sharedAlertManager ?: if (isDrivingActive) rememberLocalAlertManager() else null

    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.CAMERA
            ) == PackageManager.PERMISSION_GRANTED
        )
    }
    var permissionDenied by remember { mutableStateOf(false) }
    var permissionRequestInFlight by remember { mutableStateOf(false) }

    val isAnyCameraSourceActive = isDrivingActive &&
            isEsp32Online &&
            !isSessionPausedByHardware &&
            (pi.enabled.value || hasCameraPermission)

    // Startup grace guard so opening PiCam or webcam never triggers an immediate false vibration/alert
    var cameraStartupGraceReady by remember { mutableStateOf(false) }
    LaunchedEffect(isAnyCameraSourceActive, pi.enabled.value) {
        cameraStartupGraceReady = false
        cloudflareDrowsyActive = false
        if (isAnyCameraSourceActive) {
            relayVerboseStatus = "Startup grace active (${CAMERA_STARTUP_GRACE_MS / 1000.0}s warm-up before alerts)…"
            Log.d(TAG, "Camera startup grace started (${CAMERA_STARTUP_GRACE_MS}ms), piEnabled=${pi.enabled.value}")
            delay(CAMERA_STARTUP_GRACE_MS)
            cameraStartupGraceReady = true
            relayVerboseStatus = if (pi.enabled.value) {
                "Grace complete — polling Cloudflare relay for Pi detections…"
            } else {
                "Grace complete — local phone camera analyzer ready."
            }
            Log.d(TAG, "Camera startup grace ready=true")
        } else {
            relayVerboseStatus = when {
                !isDrivingActive -> "Session inactive — start driving session to monitor."
                !isEsp32Online -> "ESP32 offline — reconnect hardware controller."
                isSessionPausedByHardware -> "Session paused — ESP32 connection lost."
                !pi.enabled.value && !hasCameraPermission -> "Camera permission required for phone cam."
                else -> "Camera source standby."
            }
        }
    }

    LaunchedEffect(isEsp32Online, isDrivingActive) {
        if (!isEsp32Online) {
            cloudflareDrowsyActive = false
            if (isDrivingActive && !isSessionPausedByHardware) {
                isSessionPausedByHardware = true
                Log.w(TAG, "ESP32 went OFFLINE during active session; pausing monitoring.")
                Toast.makeText(
                    context,
                    "Warning: ESP32 went OFFLINE. Driving session paused.",
                    Toast.LENGTH_LONG
                ).show()
            }
        } else if (isSessionPausedByHardware) {
            isSessionPausedByHardware = false
            Log.d(TAG, "ESP32 reconnected; resuming active session.")
        }
    }

    LaunchedEffect(pi.enabled.value, isDrivingActive) {
        if (!pi.enabled.value || !isDrivingActive) {
            cloudflareDrowsyActive = false
            clearRemoteAndLocalAlertState(if (!isDrivingActive) "Session Idle" else "Camera Off")
        }
    }

    LaunchedEffect(isDrivingActive, pi.enabled.value, isEsp32Online) {
        if (!isDrivingActive || !pi.enabled.value || !isEsp32Online) {
            cloudflareDrowsyActive = false
            return@LaunchedEffect
        }

        relayVerboseStatus = "Clearing stale relay state & waiting for ${CAMERA_STARTUP_GRACE_MS / 1000.0}s startup grace…"
        clearRemoteAndLocalAlertState("Alert")
        delay(CAMERA_STARTUP_GRACE_MS)
        val freshWindowStart = System.currentTimeMillis()
        Log.d(TAG, "Started Cloudflare relay polling at freshWindowStart=$freshWindowStart")

        val relayEndpoints = listOf(
            "https://drive-app-relay.webcam-cloud-server.workers.dev/status",
            "https://drive-app-relay.webcam-cloud-server.workers.dev/"
        )
        var lastSeenTimestamp = 0L
        var lastRejectedTimestamp = -1L
        while (true) {
            val result = withContext(Dispatchers.IO) {
                var detected = false
                var labelText = "Eyes Closed"
                var ts = 0L
                var conf = 0.90f
                var diagnostic = "No reachable relay endpoint returned valid JSON"
                for (endpoint in relayEndpoints) {
                    try {
                        val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                            requestMethod = "GET"
                            useCaches = false
                            setRequestProperty("Cache-Control", "no-store, no-cache, must-revalidate")
                            connectTimeout = 2000
                            readTimeout = 2000
                        }
                        val code = conn.responseCode
                        if (code in 200..299) {
                            val body = conn.inputStream.bufferedReader().use { it.readText() }
                            if (body.trim().startsWith("{")) {
                                val json = JSONObject(body)
                                val alertTimestamp = json.optLong("timestamp", 0L)
                                val isFreshAlert = alertTimestamp > 0L && alertTimestamp >= freshWindowStart
                                val rawDrowsy = json.optBoolean("drowsy", false) ||
                                        json.optBoolean("drowsyActive", false)
                                if (rawDrowsy && !isFreshAlert && alertTimestamp != lastRejectedTimestamp) {
                                    // Kung lumalabas ito habang nagde-detect ang Pi, ang orasan ng Pi
                                    // (o ang unit ng timestamp) ang hindi tugma sa phone.
                                    lastRejectedTimestamp = alertTimestamp
                                    Log.w(
                                        TAG,
                                        "Relay drowsy=true ignored as stale: relayTs=$alertTimestamp phoneWindowStart=$freshWindowStart"
                                    )
                                }
                                detected = rawDrowsy && isFreshAlert
                                ts = if (alertTimestamp > 0L) alertTimestamp else 0L
                                val lbl = json.optString("label", "")
                                if (lbl.isNotBlank() && !lbl.equals("Alert", ignoreCase = true)) {
                                    labelText = lbl
                                }
                                val c = json.optDouble("confidence", 0.0)
                                if (c.isFinite() && c > 0.0) {
                                    conf = c.toFloat().coerceIn(0f, 1f)
                                }
                                diagnostic = when {
                                    detected -> "Relay ACTIVE detection: label=$labelText, conf=${String.format(Locale.US, "%.2f", conf)}, ts=$ts"
                                    rawDrowsy && !isFreshAlert -> "Relay drowsy=true ignored (stale ts=$alertTimestamp < window=$freshWindowStart)"
                                    else -> "Relay healthy (HTTP $code) — no active drowsiness (ts=$ts)"
                                }
                                break
                            } else {
                                diagnostic = "Relay HTTP $code returned non-JSON payload"
                            }
                        } else {
                            diagnostic = "Relay endpoint returned HTTP $code"
                        }
                    } catch (e: Exception) {
                        diagnostic = "Relay poll error (${e.javaClass.simpleName}): ${e.message}"
                    }
                }
                RelayPollResult(detected, labelText, ts, conf, diagnostic)
            }
            cloudflareDrowsyActive = result.detected
            cloudflareAlertLabel = result.label
            cloudflareAlertConfidence = result.confidence
            relayVerboseStatus = result.detail
            if (result.detected && result.timestamp > 0L && result.timestamp != lastSeenTimestamp) {
                lastSeenTimestamp = result.timestamp
                cloudflareAlertTriggerKey = System.currentTimeMillis()
                Log.d(TAG, "New relay detection triggerKey=$cloudflareAlertTriggerKey (${result.detail})")
            } else if (!result.detected) {
                lastSeenTimestamp = 0L
            }
            delay(500L)
        }
    }

    val isExternalDrowsyActive = isAnyCameraSourceActive &&
            cameraStartupGraceReady &&
            (hardwareStatus.alertActive || isHardwareAlertActive || cloudflareDrowsyActive)

    var showAlert by remember { mutableStateOf(false) }
    var alertEvent by remember { mutableStateOf<DetectionEvent?>(null) }
    var yawnCount by remember { mutableIntStateOf(0) }
    var showFatigueWarning by remember { mutableStateOf(false) }
    var lastPiIncidentAt by remember { mutableLongStateOf(0L) }
    var lastVoiceAlertAt by remember { mutableLongStateOf(0L) }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        permissionRequestInFlight = false
        hasCameraPermission = granted
        permissionDenied = !granted
        Log.d(TAG, "Camera permission granted=$granted")
        if (granted && isEsp32Online) detectionViewModel.startSession()
    }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        hasCameraPermission = ContextCompat.checkSelfPermission(
            context, Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasCameraPermission && isDrivingActive && !pi.enabled.value) {
            permissionDenied = true
            detectionViewModel.onCameraError("Camera permission was revoked. Grant permission to restart.")
        }
    }

    LaunchedEffect(isDrivingActive, isEsp32Online, isAnyCameraSourceActive) {
        if (!isDrivingActive || !isEsp32Online || !isAnyCameraSourceActive) {
            yawnCount = 0
            showFatigueWarning = false
            showAlert = false
            alertEvent = null
            if (!isDrivingActive) {
                isSessionPausedByHardware = false
            }
        }
    }

    LaunchedEffect(lastEvent, isAnyCameraSourceActive, cameraStartupGraceReady) {
        if (!isAnyCameraSourceActive || !cameraStartupGraceReady || lastEvent == null) {
            if (!isExternalDrowsyActive) {
                showAlert = false
                alertEvent = null
            }
        } else {
            val rawLabel = lastEvent!!.label.trim().lowercase()
            val isYawnOrMotion = rawLabel.contains("yawn") || rawLabel.contains("motion") || rawLabel.contains("head")
            val normalizedEvent = if (isYawnOrMotion) {
                lastEvent!!.copy(label = "Yawn")
            } else {
                lastEvent!!
            }

            if (isYawnOrMotion) {
                yawnCount += 1
                if (yawnCount >= 2) {
                    showFatigueWarning = true
                }
            }

            alertEvent = normalizedEvent
            showAlert = false
            delay(60L)
            showAlert = true
            delay(3_000L)
            showAlert = false
        }
    }

    LaunchedEffect(isExternalDrowsyActive, isAnyCameraSourceActive, cloudflareAlertTriggerKey) {
        if (isAnyCameraSourceActive && isExternalDrowsyActive) {
            val relayLabel = if (cloudflareDrowsyActive) {
                cloudflareAlertLabel
            } else {
                hardwareStatus.message?.takeIf { it.isNotBlank() } ?: "Eyes Closed"
            }
            val now = System.currentTimeMillis()

            // AYOS: dati, ang detection ng Pi ay nagpapakita lang ng banner at walang tawag sa
            // recordIncident, kaya hindi ito napupunta sa Trip History, email, o SMS.
            // Ginagawa ito BAGO ang mga delay para hindi ma-cancel kapag may bagong trigger.
            // Para lang sa Pi/relay detection (hindi sa phone camera na may sariling recorder).
            if (pi.enabled.value && cloudflareDrowsyActive &&
                now - lastPiIncidentAt >= PI_INCIDENT_COOLDOWN_MS
            ) {
                lastPiIncidentAt = now
                Log.d(TAG, "Recording Pi detection: label=$relayLabel, conf=$cloudflareAlertConfidence")
                detectionViewModel.onDetection(
                    DetectionResult(
                        label = normalizePiLabel(relayLabel),
                        confidence = cloudflareAlertConfidence
                    ),
                    fromRelay = true
                )
            } else if (pi.enabled.value && cloudflareDrowsyActive) {
                val remainingSec = ((PI_INCIDENT_COOLDOWN_MS - (now - lastPiIncidentAt)) / 1000.0)
                Log.d(TAG, "Pi incident cooldown active (${String.format(Locale.US, "%.1f", remainingSec)}s left); skipping duplicate log.")
            }

            alertEvent = DetectionEvent(
                label = relayLabel,
                confidence = 0.90f,
                timestamp = now
            )
            // AYOS: dati, ang boses (TextToSpeech) ay tumatawag lang sa
            // DrivingSessionMonitor na camera-frame path, kaya tahimik ang
            // Pi/Cloudflare detection kahit may banner at naka-record na incident.
            // Ang grace window ay iniiwasan ang maagang boses habang nagbo-boost
            // ang camera; ang cooldown ay hindi pinapaulit ang iisang detection.
            if (cameraStartupGraceReady && now - lastVoiceAlertAt >= VOICE_ALERT_COOLDOWN_MS) {
                lastVoiceAlertAt = now
                Log.d(TAG, "Triggering AI voice alert: label=$relayLabel, conf=$cloudflareAlertConfidence")
                runCatching {
                    alertManager?.triggerDetectionAlert(relayLabel, cloudflareAlertConfidence)
                }.onFailure { Log.w(TAG, "Relay voice alert failed: ${it.message}") }
            }
            showAlert = false
            delay(60L)
            showAlert = true
        } else if (!isExternalDrowsyActive) {
            showAlert = false
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.systemBars)
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 4.dp)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color(0xFF141414))
                        .padding(10.dp),
                    verticalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Live Feed",
                            color = Color.White,
                            fontSize = 17.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }

                    PiCameraBar(handle = pi, isDrivingActive = isDrivingActive && isEsp32Online)

                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f)
                            .clip(RoundedCornerShape(14.dp))
                            .background(Color(0xFF2C2C2E)),
                        contentAlignment = Alignment.Center
                    ) {
                        if (pi.enabled.value) {
                            PiCameraMainPreview(
                                handle = pi,
                                modifier = Modifier.fillMaxSize()
                            )
                            if (pi.state.isPlaying && isEsp32Online) {
                                LiveBadge(
                                    modifier = Modifier
                                        .align(Alignment.TopStart)
                                        .padding(8.dp)
                                )
                            }
                        } else if (isDrivingActive && isEsp32Online && !isSessionPausedByHardware && hasCameraPermission) {
                            CameraPreview(
                                onSurfaceChanged = onPreviewSurfaceChanged,
                                modifier = Modifier.fillMaxSize()
                            )
                            LiveBadge(
                                modifier = Modifier
                                    .align(Alignment.TopStart)
                                    .padding(8.dp)
                            )
                        } else {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                modifier = Modifier.padding(horizontal = 16.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.PhotoCamera,
                                    contentDescription = "Camera Stream",
                                    tint = Color.White.copy(alpha = 0.3f),
                                    modifier = Modifier.size(64.dp)
                                )
                                Spacer(modifier = Modifier.height(6.dp))
                                Text(
                                    text = when {
                                        permissionDenied -> "Camera permission is required to use the phone camera stream."
                                        !isEsp32Online -> "Waiting for ESP32 alert controller connection before starting camera stream."
                                        !isDrivingActive -> "Camera preview standing by — tap Start Driving Session to begin."
                                        else -> "Camera feed inactive."
                                    },
                                    color = if (permissionDenied) Color(0xFFFF4C4C) else Color.White.copy(alpha = 0.6f),
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Medium
                                )
                            }
                        }

                        Row(
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .padding(8.dp)
                                .clip(RoundedCornerShape(6.dp))
                                .background(Color(0xCC000000))
                                .padding(horizontal = 6.dp, vertical = 3.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(6.dp)
                                    .clip(CircleShape)
                                    .background(
                                        if (isEsp32Online) Color(0xFF4CD964)
                                        else Color(0xFFFF6B6B)
                                    )
                            )
                            Spacer(modifier = Modifier.width(5.dp))
                            Text(
                                text = if (isEsp32Online) "ESP32: CONNECTED" else "ESP32: OFFLINE",
                                color = if (isEsp32Online) Color(0xFF4CD964)
                                else Color(0xFFFF6B6B),
                                fontSize = 9.sp,
                                fontWeight = FontWeight.Medium
                            )
                        }

                        LiveMetricsOverlay(
                            detectionViewModel = detectionViewModel,
                            isDrivingActive = isDrivingActive,
                            isEsp32Online = isEsp32Online,
                            isPaused = isSessionPausedByHardware,
                            isPiCameraMode = pi.enabled.value,
                            isExternalDrowsyActive = isExternalDrowsyActive,
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .fillMaxWidth()
                                .padding(8.dp)
                        )
                    }

                    if (isDrivingActive && !isEsp32Online) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(Color(0xFF5C1A1A))
                                .border(1.dp, Color(0xFFFF6B6B), RoundedCornerShape(10.dp))
                                .padding(vertical = 7.dp, horizontal = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Center
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Warning,
                                contentDescription = null,
                                tint = Color(0xFFFF6B6B),
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = "ESP32 Offline — Session paused. Reconnect hardware controller to resume.",
                                color = Color.White,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }

                    if (isAnyCameraSourceActive && showFatigueWarning) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(Color(0xFF5C1A1A))
                                .border(1.dp, Color(0xFFFF6B6B), RoundedCornerShape(10.dp))
                                .padding(vertical = 7.dp, horizontal = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Center
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Warning,
                                contentDescription = null,
                                tint = Color(0xFFFFB74D),
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = "You are fatigued, you need to rest soon ($yawnCount yawns detected)",
                                color = Color.White,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }

                    LiveStatusBanner(
                        detectionViewModel = detectionViewModel,
                        sessionState = sessionState,
                        isDrivingActive = isDrivingActive,
                        isEsp32Online = isEsp32Online,
                        isPaused = isSessionPausedByHardware,
                        isExternalDrowsyActive = isExternalDrowsyActive,
                        isPiCameraMode = pi.enabled.value,
                        graceReady = cameraStartupGraceReady,
                        relayDetail = relayVerboseStatus,
                        permissionDenied = permissionDenied,
                        logStatus = logStatus,
                        statusMessage = statusMessage
                    )

                    val hardwareNote = when {
                        isExternalDrowsyActive ->
                            "Drowsy alert active ($cloudflareAlertLabel · ${String.format(Locale.US, "%.0f%%", cloudflareAlertConfidence * 100)} confidence) — buzzer, vibration, voice & SMS/email dispatched"
                        !isEsp32Online ->
                            "ESP32 hardware controller is offline — connect to hotspot/Wi-Fi to enable live monitoring"
                        isDrivingActive && pi.enabled.value ->
                            relayVerboseStatus
                        else -> null
                    }
                    if (hardwareNote != null) {
                        Text(
                            text = hardwareNote,
                            color = if (isExternalDrowsyActive) Color(0xFFFF6B6B)
                            else Color.White.copy(alpha = 0.65f),
                            fontSize = 10.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.align(Alignment.CenterHorizontally)
                        )
                    }

                    if (isDrivingActive && isEsp32Online && detectionCount > 0) {
                        Text(
                            text = buildString {
                                append(detectionCount)
                                append(if (detectionCount == 1) " incident logged in trip" else " incidents logged in trip")
                                append(" · ")
                                append(logLabel(logStatus))
                                if (logStatus == LocalLogStatus.SavedOffline) append(" · Queued for sync")
                            },
                            color = if (logStatus == LocalLogStatus.Failed) {
                                Color(0xFFFF6B6B)
                            } else {
                                Color.White.copy(alpha = 0.55f)
                            },
                            fontSize = 10.sp,
                            modifier = Modifier.align(Alignment.CenterHorizontally)
                        )
                    }

                    Button(
                        onClick = {
                            if (isDrivingActive) {
                                showAlert = false
                                showFatigueWarning = false
                                cloudflareDrowsyActive = false
                                isSessionPausedByHardware = false
                                Log.d(TAG, "Stopping driving session and clearing remote/local alert state.")
                                scope.launch {
                                    clearRemoteAndLocalAlertState("Session Stopped")
                                }
                                detectionViewModel.finishSession { message ->
                                    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                                }
                            } else {
                                if (!isEsp32Online) {
                                    Toast.makeText(
                                        context,
                                        "ESP32 is OFFLINE. Connect device first.",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                    return@Button
                                }
                                if (pi.enabled.value) {
                                    Log.d(TAG, "Starting driving session in Pi Camera / Cloudflare mode.")
                                    detectionViewModel.startSession()
                                } else {
                                    hasCameraPermission = ContextCompat.checkSelfPermission(
                                        context, Manifest.permission.CAMERA
                                    ) == PackageManager.PERMISSION_GRANTED
                                    permissionDenied = false
                                    if (hasCameraPermission) {
                                        Log.d(TAG, "Starting driving session in local phone camera mode.")
                                        detectionViewModel.startSession()
                                    } else {
                                        permissionRequestInFlight = true
                                        permissionLauncher.launch(Manifest.permission.CAMERA)
                                    }
                                }
                            }
                        },
                        enabled = !isSessionBusy && !permissionRequestInFlight && (isDrivingActive || isEsp32Online),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(44.dp),
                        shape = RoundedCornerShape(22.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (isDrivingActive) Color(0xFFD32F2F) else Color(0xFF0F0B94),
                            disabledContainerColor = Color(0xFF2C2C2E),
                            disabledContentColor = Color.Gray
                        )
                    ) {
                        Icon(
                            imageVector = if (isDrivingActive) Icons.Filled.Stop else Icons.Filled.PlayArrow,
                            contentDescription = null,
                            tint = if (!isDrivingActive && !isEsp32Online) Color.Gray else Color.White,
                            modifier = Modifier.size(18.dp)
                        )

                        Spacer(modifier = Modifier.width(6.dp))

                        Text(
                            text = when {
                                permissionRequestInFlight -> "Waiting for camera permission…"
                                sessionState == DrivingSessionState.Starting -> "Starting Driving Session…"
                                sessionState == DrivingSessionState.Stopping -> "Saving Trip & Incidents…"
                                isDrivingActive -> "Stop Driving Session"
                                !isEsp32Online -> "Start Driving Session (ESP32 Offline)"
                                else -> "Start Driving Session"
                            },
                            color = if (!isDrivingActive && !isEsp32Online) Color.Gray else Color.White,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }

                    LiveTripDurationFooter(
                        isDrivingActive = isDrivingActive,
                        isPaused = isSessionPausedByHardware,
                        sessionStartedAt = sessionStartedAt,
                        modifier = Modifier.align(Alignment.CenterHorizontally)
                    )
                }
            }

            SharedBottomNav(
                selectedTab = "camera",
                onTabDashboardClick = onTabDashboardClick,
                onTabCameraClick = onTabCameraClick,
                onTabMapClick = onTabMapClick,
                onTabSettingsClick = onTabSettingsClick
            )
        }

        AnimatedVisibility(
            visible = showAlert && isAnyCameraSourceActive,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .statusBarsPadding()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            enter = slideInVertically(initialOffsetY = { -it }) + fadeIn(),
            exit = slideOutVertically(targetOffsetY = { -it }) + fadeOut()
        ) {
            alertEvent?.let { event ->
                DetectionAlertBanner(
                    event = event,
                    yawnCount = yawnCount,
                    logStatus = logStatus
                )
            }
        }
    }
}

@Composable
private fun LiveMetricsOverlay(
    detectionViewModel: DetectionViewModel,
    isDrivingActive: Boolean,
    isEsp32Online: Boolean,
    isPaused: Boolean,
    isPiCameraMode: Boolean,
    isExternalDrowsyActive: Boolean,
    modifier: Modifier = Modifier
) {
    val metrics by detectionViewModel.monitorFrame.collectAsState()

    val canShowReadings = isDrivingActive && isEsp32Online && !isPaused
    val isDrowsyNow = canShowReadings && (isExternalDrowsyActive || (metrics?.drowsy == true))

    val blinkText = remember(metrics?.blinkRatePerMinute, canShowReadings, isPiCameraMode) {
        when {
            !canShowReadings -> "--"
            isPiCameraMode -> "YOLO AI"
            metrics?.blinkRatePerMinute != null -> "${metrics?.blinkRatePerMinute} bpm"
            else -> "Calibrating…"
        }
    }

    val eyesText = remember(metrics, canShowReadings, isPiCameraMode, isDrowsyNow) {
        when {
            !canShowReadings -> "--"
            isDrowsyNow -> "Drowsy"
            isPiCameraMode -> "Alert"
            metrics == null -> "Calibrating…"
            else -> "Alert"
        }
    }

    val eyesColor = remember(metrics, canShowReadings, isPiCameraMode, isDrowsyNow) {
        when {
            !canShowReadings -> Color.White
            isDrowsyNow -> Color(0xFFFF6B6B)
            isPiCameraMode || metrics != null -> Color(0xFF4CD964)
            else -> Color.White
        }
    }

    val headText = remember(metrics, canShowReadings, isPiCameraMode, isDrowsyNow) {
        when {
            !canShowReadings -> "--"
            isPiCameraMode -> if (isDrowsyNow) "Fatigue" else "Forward"
            metrics?.headPoseLabel != null -> metrics!!.headPoseLabel
            else -> "Calibrating…"
        }
    }

    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        CompactMetricChip(
            label = "Blink",
            value = blinkText,
            modifier = Modifier.weight(1f)
        )
        CompactMetricChip(
            label = "Eyes",
            value = eyesText,
            valueColor = eyesColor,
            modifier = Modifier.weight(1f)
        )
        CompactMetricChip(
            label = "Head",
            value = headText,
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
private fun CompactMetricChip(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    valueColor: Color = Color.White
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(Color(0xE61C1C1E))
            .border(1.dp, Color(0x33FFFFFF), RoundedCornerShape(10.dp))
            .padding(vertical = 5.dp, horizontal = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = label,
            color = Color.White.copy(alpha = 0.6f),
            fontSize = 9.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Spacer(modifier = Modifier.height(1.dp))
        Text(
            text = value,
            color = valueColor,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun LiveStatusBanner(
    detectionViewModel: DetectionViewModel,
    sessionState: DrivingSessionState,
    isDrivingActive: Boolean,
    isEsp32Online: Boolean,
    isPaused: Boolean,
    isExternalDrowsyActive: Boolean,
    isPiCameraMode: Boolean,
    graceReady: Boolean,
    relayDetail: String,
    permissionDenied: Boolean,
    logStatus: LocalLogStatus,
    statusMessage: String?
) {
    val monitorFrame by detectionViewModel.monitorFrame.collectAsState()
    val isDrowsyNow = isDrivingActive && isEsp32Online && !isPaused &&
            (isExternalDrowsyActive || (monitorFrame?.drowsy == true))

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(Color(0xFF4A4A4C))
            .padding(vertical = 6.dp, horizontal = 12.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = when {
                sessionState == DrivingSessionState.Starting ->
                    "Starting session — initializing trip record and alert controller…"
                sessionState == DrivingSessionState.Stopping ->
                    "Stopping session — finalizing trip summary and syncing incidents…"
                permissionDenied ->
                    "Camera permission denied — grant permission to start phone camera monitoring."
                logStatus == LocalLogStatus.Failed ->
                    statusMessage ?: "Session log error — check local storage or network connection."
                isDrivingActive && (!isEsp32Online || isPaused) ->
                    "Session Paused — ESP32 controller offline; live sensor readings suspended."
                !isEsp32Online ->
                    "Readings Unavailable — ESP32 controller is disconnected."
                isDrivingActive && !graceReady ->
                    "Session Active — Camera startup grace period in progress (preventing false triggers)…"
                isDrivingActive && isDrowsyNow ->
                    "Session Active — Drowsiness Alert Triggered (${if (isPiCameraMode) "Pi/Relay" else "Local Cam"})"
                isDrivingActive && isPiCameraMode ->
                    "Session Active — Monitoring via Pi Camera & Cloudflare Relay ($relayDetail)"
                isDrivingActive ->
                    "Session Active — Monitoring driver via local phone camera…"
                else ->
                    "Readings Unavailable — Tap Start Driving Session to begin monitoring."
            },
            color = when {
                logStatus == LocalLogStatus.Failed || permissionDenied -> Color(0xFFFF6B6B)
                isDrivingActive && (!isEsp32Online || isPaused) -> Color(0xFFFF6B6B)
                isDrivingActive && isDrowsyNow -> Color(0xFFFF6B6B)
                isDrivingActive -> Color(0xFF4CD964)
                else -> Color.White.copy(alpha = 0.7f)
            },
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun LiveTripDurationFooter(
    isDrivingActive: Boolean,
    isPaused: Boolean,
    sessionStartedAt: Long?,
    modifier: Modifier = Modifier
) {
    var elapsedSeconds by remember { mutableLongStateOf(0L) }

    LaunchedEffect(isDrivingActive, isPaused, sessionStartedAt) {
        if (isDrivingActive && sessionStartedAt != null) {
            while (true) {
                if (!isPaused) {
                    elapsedSeconds = ((System.currentTimeMillis() - sessionStartedAt) / 1_000).coerceAtLeast(0L)
                }
                delay(1_000)
            }
        } else {
            elapsedSeconds = 0L
        }
    }

    Text(
        text = when {
            isDrivingActive && isPaused -> "Trip Duration: ${formatTripDuration(elapsedSeconds)} (Paused — ESP32 Offline)"
            isDrivingActive -> "Trip Duration: ${formatTripDuration(elapsedSeconds)} (Active)"
            else -> "Trip Duration: --:--:-- (Idle)"
        },
        color = Color.White.copy(alpha = 0.55f),
        fontSize = 11.sp,
        modifier = modifier
    )
}

@Composable
private fun DetectionAlertBanner(
    event: DetectionEvent,
    yawnCount: Int,
    logStatus: LocalLogStatus
) {
    val isYawn = event.label.trim().lowercase().contains("yawn")
    val subtext = if (isYawn && yawnCount >= 2) {
        "You are fatigued, you need to rest soon"
    } else {
        getFriendlyAlertLabel(event.label, event.confidence, yawnCount)
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .shadow(14.dp, RoundedCornerShape(18.dp))
            .clip(RoundedCornerShape(18.dp))
            .background(Color(0xFF2B1212))
            .border(1.dp, Color(0x66FF4C4C), RoundedCornerShape(18.dp))
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(36.dp)
                .clip(CircleShape)
                .background(Color(0x33FF4C4C)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Filled.Warning,
                contentDescription = null,
                tint = Color(0xFFFF6B6B),
                modifier = Modifier.size(20.dp)
            )
        }
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = if (isYawn) "Yawn detected" else "${event.label} detected",
                color = Color(0xFFFF8A8A),
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = subtext,
                color = if (isYawn && yawnCount >= 2) Color(0xFFFFD54F) else Color.White.copy(alpha = 0.65f),
                fontSize = 11.sp,
                fontWeight = if (isYawn && yawnCount >= 2) FontWeight.SemiBold else FontWeight.Normal
            )
        }
        Text(
            text = logLabel(logStatus),
            color = when (logStatus) {
                LocalLogStatus.SavedOnline, LocalLogStatus.SavedOffline -> Color(0xFF4CD964)
                LocalLogStatus.Failed -> Color(0xFFFF6B6B)
                else -> Color.White.copy(alpha = 0.6f)
            },
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium
        )
    }
}

private fun logLabel(status: LocalLogStatus): String = when (status) {
    LocalLogStatus.Idle -> ""
    LocalLogStatus.Saving -> "Saving incident…"
    LocalLogStatus.SavedOnline -> "Saved online"
    LocalLogStatus.SavedOffline -> "Saved locally"
    LocalLogStatus.Failed -> "Save failed"
}

@Composable
private fun CameraPreview(
    onSurfaceChanged: (Preview.SurfaceProvider?) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val previewView = remember {
        PreviewView(context).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
            implementationMode = PreviewView.ImplementationMode.PERFORMANCE
        }
    }
    val latestOnSurfaceChanged by rememberUpdatedState(onSurfaceChanged)

    DisposableEffect(previewView) {
        latestOnSurfaceChanged(previewView.surfaceProvider)
        onDispose { latestOnSurfaceChanged(null) }
    }

    AndroidView(
        factory = { previewView },
        modifier = modifier
    )
}

@Composable
private fun LiveBadge(modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(6.dp))
            .background(Color(0xCC000000))
            .padding(horizontal = 6.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(Color(0xFFFF3B30))
        )
        Spacer(modifier = Modifier.width(4.dp))
        Text(
            text = "LIVE",
            color = Color.White,
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold
        )
    }
}

internal fun formatTripDuration(totalSeconds: Long): String {
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val seconds = totalSeconds % 60
    return if (hours > 0) {
        String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.US, "%02d:%02d", minutes, seconds)
    }
}

private fun getFriendlyAlertLabel(incidentType: String, confidence: Float, yawnCount: Int = 0): String {
    val type = incidentType.trim().lowercase()

    return when {
        type.contains("yawn") -> {
            if (yawnCount >= 2) "You are fatigued, you need to rest soon"
            else "Frequent yawning observed (Yawn #$yawnCount)"
        }
        type.contains("drowsiness") || type.contains("eyes") -> {
            if (confidence >= 0.7f) "Microsleep detected"
            else if (confidence >= 0.4f) "Signs of fatigue observed"
            else "Driver attention low"
        }
        type.contains("motion") -> {
            if (confidence >= 0.7f) "Sudden harsh movement detected"
            else "Unusual motion noticed"
        }
        else -> {
            if (confidence >= 0.7f) "High-priority safety alert"
            else "Driver check-in recommended"
        }
    }
}
package com.example.d_r_i_v_e.backend

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.SystemClock
import android.telephony.SmsManager
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.rtsp.RtspMediaSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

internal data class PiCameraState(
    val piIp: String,
    val message: String = "Enable Pi camera to use the driving-session Start/Stop button.",
    val isBusy: Boolean = false,
    val isRequested: Boolean = false,
    val isPlaying: Boolean = false,
    val ipError: Boolean = false,
    val player: ExoPlayer? = null,
    val cloudFrame: Bitmap? = null,
    /** Buong detalye ng huling kabiguan ng stream: endpoint, handshake, bytes, frames, attempt. */
    val errorDetail: String? = null
)

@UnstableApi
internal class PiCameraController(context: Context) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _state = MutableStateFlow(
        PiCameraState(
            piIp = loadSavedTarget().ifBlank { DEFAULT_CLOUD_WS_URL }
        )
    )
    val state = _state.asStateFlow()

    private val wsClient = OkHttpClient.Builder()
        .pingInterval(15, TimeUnit.SECONDS)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private var activeWebSocket: WebSocket? = null
    private val mjpegBuffer = ByteArrayOutputStream()

    private var generation = 0L
    private var closed = false
    private var piToStop: PiAddress? = null
    private var playbackJob: Job? = null
    private var watchdogJob: Job? = null
    private var stopJob: Job? = null
    private var alertMonitorJob: Job? = null
    private var retryCount = 0
    private var lastLocalSmsSentAt = 0L

    // BAGO: diagnostiko ng bawat cloud WebSocket attempt para makita sa Live Feed
    // ang eksaktong dahilan kung bakit walang frames, hindi lang "Pi Camera Offline".
    private var cloudWsUrl: String? = null
    private var cloudHandshakeStartedAt = 0L
    private var cloudHandshakeMs = 0L
    private var cloudOpenAt = 0L
    private var cloudBytesReceived = 0L
    private var cloudFramesReceived = 0L
    private var cloudHttpCode = 0
    private var cloudBufferedBytes = 0
    private var cloudFramesExtracted = 0
    private var cloudDecodeFailed = 0
    private var cloudLiveLogged = false

    private fun isCloudTarget(raw: String): Boolean {
        val trimmed = raw.trim()
        return trimmed.startsWith("wss://", ignoreCase = true) ||
                trimmed.startsWith("ws://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true)
    }

    private fun loadSavedTarget(): String {
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val cloudUrl = prefs.getString(KEY_CLOUD_URL, null)
        if (!cloudUrl.isNullOrBlank()) {
            // Auto-migrate legacy room=drivecam URL to room=drivecam-ml
            if (cloudUrl.contains("webcam-cloud-server") &&
                cloudUrl.contains("room=drivecam") &&
                !cloudUrl.contains("room=drivecam-ml")
            ) {
                val upgraded = cloudUrl.replace("room=drivecam", "room=drivecam-ml")
                saveCloudTarget(upgraded)
                return upgraded
            }
            return cloudUrl
        }
        return PiCameraService.getPiIp(appContext)
    }

    private fun saveCloudTarget(url: String) {
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_CLOUD_URL, url.trim())
            .apply()
    }

    private fun clearCloudTarget() {
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_CLOUD_URL)
            .apply()
    }

    private fun collectActiveAccountPhones(): Pair<String, List<String>> {
        val user = AuthSession.user
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        val driverName = user?.fullName?.trim()?.takeIf { it.isNotBlank() }
            ?: prefs.getString(KEY_CACHED_DRIVER_NAME, "Driver")
            ?: "Driver"

        val livePhones = listOfNotNull(user?.phoneNumber, user?.emergencyPhone)
            .flatMap { it.split(",") }
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()

        if (livePhones.isNotEmpty()) {
            prefs.edit()
                .putString(KEY_CACHED_DRIVER_NAME, driverName)
                .putString(KEY_CACHED_PHONES, livePhones.joinToString(","))
                .apply()
            return driverName to livePhones
        }

        val cachedPhones = prefs.getString(KEY_CACHED_PHONES, "")
            .orEmpty()
            .split(",")
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()

        return driverName to cachedPhones
    }

    private fun syncSessionContactsToRelay(active: Boolean) {
        val (driverName, phones) = collectActiveAccountPhones()
        val userId = AuthSession.user?.id

        scope.launch(Dispatchers.IO) {
            runCatching {
                val json = JSONObject().apply {
                    put("active", active)
                    put("driverName", driverName)
                    put("driverId", userId ?: JSONObject.NULL)
                    put("phones", JSONArray(phones))
                }
                val body = json.toString().toRequestBody("application/json; charset=utf-8".toMediaType())
                val req = Request.Builder()
                    .url(SESSION_RELAY_URL)
                    .post(body)
                    .build()
                wsClient.newCall(req).execute().close()
            }.onFailure {
                Log.w(TAG, "Offline or relay unreachable when syncing session contacts: ${it.message}")
            }
        }
    }

    private fun startDrowsinessFallbackMonitor(
        isCloudMode: Boolean,
        localAddress: PiAddress?,
        requestGeneration: Long
    ) {
        alertMonitorJob?.cancel()
        alertMonitorJob = scope.launch(Dispatchers.IO) {
            var lastProcessedTimestamp = 0L
            while (isCurrent(requestGeneration)) {
                delay(2_000)
                val statusUrl = if (isCloudMode) {
                    ALERT_STATUS_URL
                } else {
                    "http://${localAddress?.ip ?: "10.42.0.1"}:5000/status"
                }

                runCatching {
                    val req = Request.Builder().url(statusUrl).get().build()
                    wsClient.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) return@use
                        val rawBody = resp.body?.string().orEmpty()
                        val json = JSONObject(rawBody)
                        val drowsy = json.optBoolean("drowsy", false)
                        val label = json.optString("label", "Drowsiness Detected")
                        val ts = json.optLong("timestamp", 0L)
                        val smsSentOnline = json.optBoolean("smsSentOnline", false)

                        // Trigger Android cellular SMS fallback if offline (local mode) or online SMS did not send
                        if (drowsy && ts > lastProcessedTimestamp && (!isCloudMode || !smsSentOnline)) {
                            lastProcessedTimestamp = ts
                            triggerOfflineCellularSms(label)
                        }
                    }
                }
            }
        }
    }

    private fun triggerOfflineCellularSms(label: String) {
        val now = System.currentTimeMillis()
        if (now - lastLocalSmsSentAt < SMS_COOLDOWN_MS) return

        val hasPermission = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.SEND_SMS
        ) == PackageManager.PERMISSION_GRANTED

        if (!hasPermission) {
            Log.w(TAG, "SEND_SMS permission not granted; skipping offline cellular SMS fallback.")
            return
        }

        val (driverName, phones) = collectActiveAccountPhones()
        if (phones.isEmpty()) return

        lastLocalSmsSentAt = now
        val message =
            "[D.R.I.V.E. OFFLINE ALERT] Drowsiness detected for $driverName ($label). Please check on the driver immediately."

        runCatching {
            val smsManager = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                appContext.getSystemService(SmsManager::class.java)
            } else {
                @Suppress("DEPRECATION")
                SmsManager.getDefault()
            }
            for (phone in phones) {
                val parts = smsManager.divideMessage(message)
                smsManager.sendMultipartTextMessage(phone, null, parts, null, null)
                Log.i(TAG, "Offline cellular SMS sent to $phone for $driverName")
            }
        }.onFailure {
            Log.e(TAG, "Offline cellular SMS failed: ${it.message}")
        }
    }

    fun useCloudflarePreset() {
        if (closed || _state.value.isBusy || _state.value.isRequested) return
        saveCloudTarget(DEFAULT_CLOUD_WS_URL)
        _state.update {
            it.copy(
                piIp = DEFAULT_CLOUD_WS_URL,
                ipError = false,
                message = "Cloudflare online relay selected."
            )
        }
    }

    fun setPiIp(value: String) {
        if (closed || _state.value.isBusy || _state.value.isRequested) return
        _state.update { it.copy(piIp = value, ipError = false) }
        if (isCloudTarget(value)) {
            saveCloudTarget(value)
        } else {
            PiAddress.parse(value)?.let {
                clearCloudTarget()
                PiCameraService.savePiIp(appContext, it)
            }
        }
    }

    private fun configuredAddress(): PiAddress? {
        val address = PiAddress.parse(_state.value.piIp)
        if (address == null) {
            _state.update {
                it.copy(
                    ipError = true,
                    message = "Enter a valid Pi IPv4 address or Cloudflare wss:// URL."
                )
            }
        } else {
            clearCloudTarget()
            PiCameraService.savePiIp(appContext, address)
            _state.update { it.copy(piIp = address.ip, ipError = false) }
        }
        return address
    }

    fun connectToPi() {
        if (closed || _state.value.isBusy || _state.value.isRequested) return
        val raw = _state.value.piIp.trim()
        if (isCloudTarget(raw)) {
            val requestGeneration = ++generation
            _state.update { it.copy(isBusy = true, ipError = false, message = "Testing Cloudflare relay…") }
            val healthUrl = raw
                .replaceFirst("wss://", "https://", ignoreCase = true)
                .replaceFirst("ws://", "http://", ignoreCase = true)
                .substringBefore("/ws") + "/health"

            scope.launch(Dispatchers.IO) {
                val result = runCatching {
                    val req = Request.Builder().url(healthUrl).get().build()
                    wsClient.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) error("HTTP ${resp.code}")
                        resp.body?.string().orEmpty()
                    }
                }
                val failure = result.exceptionOrNull()
                    ?.let { "${it.javaClass.simpleName}: ${it.message ?: "no message"}" }
                Log.i(
                    TAG,
                    if (result.isSuccess) "CLOUDFLARE: CONNECTED (health probe $healthUrl OK)"
                    else "CLOUDFLARE: NOT CONNECTED (health probe $healthUrl failed: $failure)"
                )
                scope.launch(Dispatchers.Main.immediate) {
                    if (closed || requestGeneration != generation) return@launch
                    _state.update {
                        it.copy(
                            isBusy = false,
                            errorDetail = if (result.isSuccess) {
                                null
                            } else {
                                "Cloudflare relay: NOT CONNECTED\nGET $healthUrl\n$failure"
                            },
                            message = if (result.isSuccess) "Pi connected" else "Cannot reach Cloudflare: ${result.exceptionOrNull()?.message}"
                        )
                    }
                }
            }
            return
        }

        val address = configuredAddress() ?: return
        val requestGeneration = ++generation
        _state.update { it.copy(isBusy = true, message = "Connecting to Pi…") }
        scope.launch {
            val result = PiCameraService.connectToPi(address)
            if (closed || requestGeneration != generation) return@launch
            _state.update {
                it.copy(
                    isBusy = false,
                    message = if (result.isSuccess) "Pi connected" else "Cannot reach Pi: ${result.exceptionOrNull()?.message}"
                )
            }
        }
    }

    fun startML() {
        if (closed || _state.value.isRequested) return
        val raw = _state.value.piIp.trim()
        val requestGeneration = ++generation
        retryCount = 0

        // Sync active account's phone numbers to Cloudflare relay & cache locally for offline fallback
        syncSessionContactsToRelay(active = true)

        if (isCloudTarget(raw)) {
            piToStop = null
            saveCloudTarget(raw)
            _state.update {
                it.copy(
                    isRequested = true,
                    isBusy = false,
                    ipError = false,
                    errorDetail = null,
                    message = "Connecting to Cloudflare camera…"
                )
            }
            startCloudWebSocket(raw, requestGeneration)
            startDrowsinessFallbackMonitor(
                isCloudMode = true,
                localAddress = null,
                requestGeneration = requestGeneration
            )
            return
        }

        val address = configuredAddress() ?: return
        piToStop = address
        _state.update { it.copy(isRequested = true, isBusy = true, message = "Starting Pi camera/ML…") }
        startDrowsinessFallbackMonitor(
            isCloudMode = false,
            localAddress = address,
            requestGeneration = requestGeneration
        )
        scope.launch {
            val result = PiCameraService.startML(address)
            if (!isCurrent(requestGeneration)) return@launch
            if (result.isFailure) {
                _state.update {
                    it.copy(
                        isRequested = false,
                        isBusy = false,
                        message = "Cannot start Pi: ${result.exceptionOrNull()?.message}"
                    )
                }
                return@launch
            }
            _state.update { it.copy(isBusy = false, message = "Pi started; waiting 3 seconds for video…") }
            playbackJob = scope.launch {
                delay(3_000)
                if (isCurrent(requestGeneration)) preparePlayer(address, requestGeneration)
            }
        }
    }

    fun stopML(): Job? {
        if (closed) return null
        if (!_state.value.isRequested && stopJob?.isActive == true) return stopJob
        val requestGeneration = ++generation
        alertMonitorJob?.cancel()
        playbackJob?.cancel()
        releaseCloudWebSocket()
        releasePlayer()
        syncSessionContactsToRelay(active = false)
        val address = piToStop
        _state.update { it.copy(isRequested = false, isBusy = address != null, errorDetail = null) }
        if (address == null) {
            if (cloudWsUrl != null) {
                Log.i(TAG, "CLOUDFLARE: DISCONNECTED — receiver stopped by the app ($cloudWsUrl)")
            }
            _state.update { it.copy(message = "Cloudflare camera disconnected") }
            return null
        }
        _state.update { it.copy(message = "Stopping Pi camera/ML…") }
        return scope.launch {
            val result = PiCameraService.stopML(address)
            if (result.isSuccess && piToStop == address && !_state.value.isRequested) piToStop = null
            if (closed || requestGeneration != generation) return@launch
            _state.update {
                it.copy(
                    isBusy = false,
                    message = if (result.isSuccess) "Pi camera stopped" else "Cannot reach Pi; stop not confirmed. ${result.exceptionOrNull()?.message}"
                )
            }
        }.also { stopJob = it }
    }

    fun close() {
        if (closed) return
        val cleanup = stopML()
        closed = true
        scope.launch {
            cleanup?.join()
            wsClient.dispatcher.executorService.shutdown()
            scope.cancel()
        }
    }

    private fun isCurrent(requestGeneration: Long): Boolean =
        !closed && generation == requestGeneration && _state.value.isRequested

    // --- CLOUDFLARE WEBSOCKET MJPEG RECEIVER ---

    private fun startCloudWebSocket(wsUrl: String, requestGeneration: Long) {
        if (!isCurrent(requestGeneration)) return
        releaseCloudWebSocket()
        mjpegBuffer.reset()

        val normalizedUrl = wsUrl
            .replaceFirst("https://", "wss://", ignoreCase = true)
            .replaceFirst("http://", "ws://", ignoreCase = true)

        cloudWsUrl = normalizedUrl
        cloudHandshakeStartedAt = SystemClock.elapsedRealtime()
        cloudHandshakeMs = 0L
        cloudOpenAt = 0L
        cloudBytesReceived = 0L
        cloudFramesReceived = 0L
        cloudHttpCode = 0
        cloudBufferedBytes = 0
        cloudFramesExtracted = 0
        cloudDecodeFailed = 0
        cloudLiveLogged = false
        Log.i(TAG, "CLOUDFLARE: dialing relay (attempt ${retryCount + 1}/${MAX_RETRIES + 1}) -> $normalizedUrl")

        val request = Request.Builder().url(normalizedUrl).build()
        watchForCloudVideo(normalizedUrl, requestGeneration)

        activeWebSocket = wsClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                cloudHttpCode = response.code
                cloudHandshakeMs = SystemClock.elapsedRealtime() - cloudHandshakeStartedAt
                cloudOpenAt = SystemClock.elapsedRealtime()
                Log.i(
                    TAG,
                    "CLOUDFLARE: CONNECTED — $normalizedUrl (HTTP ${response.code}, ${response.protocol}, " +
                            "handshake ${cloudHandshakeMs}ms, attempt ${retryCount + 1}/${MAX_RETRIES + 1})"
                )
                scope.launch {
                    if (!isCurrent(requestGeneration) || activeWebSocket !== webSocket) return@launch
                    _state.update {
                        it.copy(
                            message = "Connected to Cloudflare · waiting for Pi 5 frames…",
                            errorDetail = cloudAttemptSummary(
                                failure = "connected; no JPEG frame from the Pi publisher yet",
                                waiting = true
                            )
                        )
                    }
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (!isCurrent(requestGeneration) || activeWebSocket !== webSocket) return
                handleIncomingCloudBytes(bytes.toByteArray(), normalizedUrl, requestGeneration)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (response != null) cloudHttpCode = response.code
                val exact = "${t.javaClass.simpleName}: ${t.message ?: "no message"}" +
                        (response?.let { " (HTTP ${it.code} ${it.message.trim()})" } ?: "")
                scope.launch {
                    if (!isCurrent(requestGeneration) || activeWebSocket !== webSocket) return@launch
                    retryCloudWebSocket(normalizedUrl, requestGeneration, exact)
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                val exact = "WebSocket closed by relay: code=$code" +
                        if (reason.isNotBlank()) " reason=\"$reason\"" else " (no close reason)"
                scope.launch {
                    if (!isCurrent(requestGeneration) || activeWebSocket !== webSocket) return@launch
                    retryCloudWebSocket(normalizedUrl, requestGeneration, exact)
                }
            }
        })
    }

    private fun handleIncomingCloudBytes(chunk: ByteArray, wsUrl: String, requestGeneration: Long) {
        cloudBytesReceived += chunk.size
        // Direct single-frame JPEG check (FF D8 ... FF D9)
        if (chunk.size >= 4 &&
            chunk[0] == 0xFF.toByte() && chunk[1] == 0xD8.toByte() &&
            chunk[chunk.size - 2] == 0xFF.toByte() && chunk[chunk.size - 1] == 0xD9.toByte()
        ) {
            decodeAndPublishFrame(chunk, wsUrl, requestGeneration)
            return
        }

        // FFmpeg image2pipe chunked MJPEG stream extraction (SOI FF D8 -> EOI FF D9)
        synchronized(mjpegBuffer) {
            mjpegBuffer.write(chunk)
            val data = mjpegBuffer.toByteArray()
            var startIndex = -1
            var i = 0
            while (i < data.size - 1) {
                if (data[i] == 0xFF.toByte() && data[i + 1] == 0xD8.toByte()) {
                    startIndex = i
                } else if (startIndex != -1 && data[i] == 0xFF.toByte() && data[i + 1] == 0xD9.toByte()) {
                    val frameBytes = data.copyOfRange(startIndex, i + 2)
                    decodeAndPublishFrame(frameBytes, wsUrl, requestGeneration)
                    val remaining = data.copyOfRange(i + 2, data.size)
                    mjpegBuffer.reset()
                    if (remaining.isNotEmpty()) mjpegBuffer.write(remaining)
                    return
                }
                i++
            }
            if (mjpegBuffer.size() > 1_000_000) {
                mjpegBuffer.reset()
            }
        }
    }

    private fun decodeAndPublishFrame(jpegBytes: ByteArray, wsUrl: String, requestGeneration: Long) {
        cloudFramesExtracted++
        val bitmap = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size)
        if (bitmap == null) {
            cloudDecodeFailed++
            return
        }
        cloudBufferedBytes = 0
        if (!cloudLiveLogged) {
            cloudLiveLogged = true
            val sinceOpen = if (cloudOpenAt > 0L) SystemClock.elapsedRealtime() - cloudOpenAt else 0L
            Log.i(
                TAG,
                "CLOUDFLARE: CONNECTED AND STREAMING — first decodable JPEG (${jpegBytes.size}B) " +
                        "${sinceOpen}ms after handshake · $wsUrl"
            )
        }
        scope.launch {
            if (!isCurrent(requestGeneration)) return@launch
            retryCount = 0
            watchForCloudVideo(wsUrl, requestGeneration)
            _state.update {
                it.copy(
                    cloudFrame = bitmap,
                    isPlaying = true,
                    message = "Pi camera live (Cloudflare)",
                    errorDetail = null
                )
            }
        }
    }

    private fun watchForCloudVideo(wsUrl: String, requestGeneration: Long) {
        watchdogJob?.cancel()
        watchdogJob = scope.launch {
            delay(CLOUD_FRAME_WATCHDOG_MS)
            val partial = if (cloudBufferedBytes > 0) " ($cloudBufferedBytes B ng di-kumpletong JPEG sa buffer)" else ""
            retryCloudWebSocket(
                wsUrl,
                requestGeneration,
                "No complete JPEG frame from the Pi in ${CLOUD_FRAME_WATCHDOG_MS / 1000}s$partial " +
                        "(bytes so far: $cloudBytesReceived)"
            )
        }
    }

    private fun retryCloudWebSocket(wsUrl: String, requestGeneration: Long, error: String) {
        if (!isCurrent(requestGeneration)) return
        cloudBufferedBytes = synchronized(mjpegBuffer) { mjpegBuffer.size() }
        val detail = cloudAttemptSummary(error)
        if (cloudOpenAt > 0L) {
            val heldSec = (SystemClock.elapsedRealtime() - cloudOpenAt) / 1000
            Log.w(
                TAG,
                "CLOUDFLARE: DISCONNECTED after ${heldSec}s · $error · $wsUrl · " +
                        "$cloudBytesReceived B / $cloudFramesExtracted JPEGs received"
            )
        } else {
            Log.w(TAG, "CLOUDFLARE: NOT CONNECTED, handshake never completed · $error · $wsUrl")
        }
        releaseCloudWebSocket()
        playbackJob?.cancel()
        if (retryCount >= MAX_RETRIES) {
            Log.e(TAG, "CLOUDFLARE: NOT CONNECTED — giving up after $MAX_RETRIES retries · $error · $wsUrl")
            _state.update {
                it.copy(
                    message = "Cloudflare stream failed after $MAX_RETRIES retries: $error",
                    errorDetail = detail + "\nToggle the Pi camera off and on again to retry."
                )
            }
            return
        }
        retryCount++
        _state.update {
            it.copy(
                message = "Cloudflare disconnected · retry $retryCount/$MAX_RETRIES in 2 seconds: $error",
                errorDetail = detail
            )
        }
        playbackJob = scope.launch {
            delay(2_000)
            if (isCurrent(requestGeneration)) startCloudWebSocket(wsUrl, requestGeneration)
        }
    }

    /** Buong larawan ng kasalukuyang cloud attempt: handshake, daloy ng bytes, endpoint. */
    private fun cloudAttemptSummary(failure: String, waiting: Boolean = false): String {
        val opened = cloudOpenAt > 0L
        val heldSec = if (opened) (SystemClock.elapsedRealtime() - cloudOpenAt) / 1000 else 0L
        val handshake = when {
            opened -> "Cloudflare relay: CONNECTED (HTTP ${if (cloudHttpCode > 0) cloudHttpCode else 101} handshake in ${cloudHandshakeMs}ms)"
            cloudHttpCode > 0 -> "Cloudflare relay: NOT CONNECTED — handshake rejected with HTTP $cloudHttpCode"
            else -> "Cloudflare relay: NOT CONNECTED — handshake never completed (DNS / TLS / 10s connect timeout)"
        }
        val flow = when {
            cloudBytesReceived == 0L && opened -> "relay accepted the socket but forwarded 0 bytes"
            cloudBytesReceived == 0L -> "no data at all from the relay"
            cloudFramesExtracted == 0 -> "$cloudBytesReceived B received, 0 JPEG boundaries (FFD8/FFD9) found"
            else -> "$cloudBytesReceived B received · $cloudFramesExtracted JPEGs · $cloudDecodeFailed undecodable"
        }
        return buildString {
            appendLine(failure)
            appendLine(handshake)
            if (opened && !waiting) appendLine("held ${heldSec}s before this failure")
            appendLine(flow)
            append("attempt ${retryCount + 1}/${MAX_RETRIES + 1} · ${cloudWsUrl ?: "no endpoint"}")
        }
    }

    private fun releaseCloudWebSocket() {
        watchdogJob?.cancel()
        activeWebSocket?.close(1000, "Stopped")
        activeWebSocket = null
        synchronized(mjpegBuffer) {
            mjpegBuffer.reset()
        }
        _state.update { it.copy(cloudFrame = null, isPlaying = false) }
    }

    // --- LOCAL HOTSPOT RTSP PLAYER ---

    private fun preparePlayer(address: PiAddress, requestGeneration: Long) {
        if (!isCurrent(requestGeneration)) return
        releasePlayer()
        try {
            val loadControl = DefaultLoadControl.Builder()
                .setBufferDurationsMs(200, 1500, 200, 200)
                .build()

            val player = ExoPlayer.Builder(appContext)
                .setLoadControl(loadControl)
                .build()

            _state.update { it.copy(player = player, message = "Connecting to Pi video…") }
            player.addListener(object : Player.Listener {
                override fun onPlayerError(error: PlaybackException) {
                    if (_state.value.player !== player) return
                    retryPlayback(address, requestGeneration, "${error.errorCodeName}: ${error.message}")
                }

                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    if (_state.value.player !== player) return
                    _state.update {
                        it.copy(isPlaying = isPlaying, message = if (isPlaying) "Pi camera live" else it.message)
                    }
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (_state.value.player !== player) return
                    when (playbackState) {
                        Player.STATE_READY -> watchdogJob?.cancel()
                        Player.STATE_BUFFERING -> watchForVideo(address, requestGeneration)
                        Player.STATE_ENDED -> retryPlayback(address, requestGeneration, "Pi stream ended")
                    }
                }
            })
            val mediaSource = RtspMediaSource.Factory()
                .setForceUseRtpTcp(true)
                .setTimeoutMs(3_000)
                .createMediaSource(MediaItem.fromUri(address.streamUrl))
            Log.d(TAG, "RTSP ${address.streamUrl} prepare retry=$retryCount/$MAX_RETRIES TCP=true")
            player.setMediaSource(mediaSource)
            player.playWhenReady = true
            watchForVideo(address, requestGeneration)
            player.prepare()
        } catch (e: Exception) {
            retryPlayback(address, requestGeneration, "${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun watchForVideo(address: PiAddress, requestGeneration: Long) {
        watchdogJob?.cancel()
        watchdogJob = scope.launch {
            delay(10_000)
            retryPlayback(address, requestGeneration, "Timed out waiting for Pi video")
        }
    }

    private fun retryPlayback(address: PiAddress, requestGeneration: Long, error: String) {
        if (!isCurrent(requestGeneration)) return
        Log.w(TAG, "RTSP ${address.streamUrl} error=$error")
        releasePlayer()
        playbackJob?.cancel()
        if (retryCount >= MAX_RETRIES) {
            _state.update { it.copy(message = "Pi video failed after 5 retries. $error. Toggle Pi camera off/on to retry.") }
            return
        }
        retryCount++
        _state.update { it.copy(message = "Pi video retry $retryCount/$MAX_RETRIES in 2 seconds…") }
        playbackJob = scope.launch {
            delay(2_000)
            if (isCurrent(requestGeneration)) preparePlayer(address, requestGeneration)
        }
    }

    private fun releasePlayer() {
        watchdogJob?.cancel()
        val player = _state.value.player
        _state.update { it.copy(player = null, isPlaying = false) }
        player?.release()
    }

    private companion object {
        const val TAG = "PiCameraController"
        const val MAX_RETRIES = 5
        const val CLOUD_FRAME_WATCHDOG_MS = 10_000L
        const val PREFS_NAME = "drive_pi_camera_prefs"
        const val KEY_CLOUD_URL = "cloud_ws_url"
        const val KEY_CACHED_DRIVER_NAME = "cached_driver_name"
        const val KEY_CACHED_PHONES = "cached_driver_phones"
        const val SMS_COOLDOWN_MS = 60_000L
        const val SESSION_RELAY_URL = "https://drive-app-relay.webcam-cloud-server.workers.dev/session"
        const val ALERT_STATUS_URL = "https://drive-app-relay.webcam-cloud-server.workers.dev/status"
        const val DEFAULT_CLOUD_WS_URL =
            "wss://webcam-cloud-server.webcam-cloud-server.workers.dev/ws?role=receiver&token=12345678&room=drivecam-ml"
    }
}
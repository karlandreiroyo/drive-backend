package com.example.d_r_i_v_e.backend

import android.util.Log
import com.example.d_r_i_v_e.DriveApplication
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class Esp32AlertController(
    private val baseUrlProvider: () -> String
) {

    private enum class AlertState { IDLE, ALERTING, COOLDOWN }

    private val TAG = "Esp32AlertController"

    // Timing thresholds:
    private val DROWSY_THRESHOLD_MS = 100L
    private val ALERT_DURATION_MS = 3_000L
    private val COOLDOWN_DURATION_MS = 2_000L

    // Network tuning
    private val REQUEST_TIMEOUT_MS = 2_500L
    private val MAX_RETRIES = 3

    @Volatile private var state = AlertState.IDLE
    @Volatile private var drowsyStartMs = -1L
    @Volatile private var alertStartMs = -1L
    @Volatile private var cooldownStartMs = -1L

    private val alertInFlight = AtomicBoolean(false)
    private val clearInFlight = AtomicBoolean(false)
    private val generation = AtomicLong(0)
    private val requestMutex = Mutex()
    @Volatile private var monitoringEnabled = false

    private val _alertActive = MutableStateFlow(false)
    val alertActive: StateFlow<Boolean> = _alertActive

    private val localClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .socketFactory(WifiSocketFactory(DriveApplication.instance))
            .connectTimeout(REQUEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(REQUEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .writeTimeout(REQUEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .callTimeout(REQUEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }

    private val cloudClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(REQUEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(REQUEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .writeTimeout(REQUEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .callTimeout(REQUEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }

    fun onReading(isDrowsy: Boolean, scope: CoroutineScope) {
        val requestGeneration = generation.get()
        if (!monitoringEnabled) return
        val now = System.currentTimeMillis()

        when (state) {
            AlertState.IDLE -> {
                if (isDrowsy) {
                    if (drowsyStartMs < 0) drowsyStartMs = now
                    val elapsed = now - drowsyStartMs
                    if (elapsed >= DROWSY_THRESHOLD_MS && alertInFlight.compareAndSet(false, true)) {
                        Log.d(TAG, "Drowsy for ${elapsed}ms -> sending ALERT to hardware")
                        scope.launch { tryAlert(requestGeneration) }
                    }
                } else {
                    drowsyStartMs = -1L
                }
            }

            AlertState.ALERTING -> {
                if (alertStartMs > 0 && (now - alertStartMs) >= ALERT_DURATION_MS) {
                    if (clearInFlight.compareAndSet(false, true)) {
                        Log.d(TAG, "Alert duration reached -> sending CLEAR to hardware")
                        scope.launch { tryClear(requestGeneration, enteringCooldown = true) }
                    }
                }
            }

            AlertState.COOLDOWN -> {
                if (cooldownStartMs > 0 && (now - cooldownStartMs) >= COOLDOWN_DURATION_MS) {
                    state = AlertState.IDLE
                    drowsyStartMs = -1L
                    alertStartMs = -1L
                    cooldownStartMs = -1L
                    Log.i(TAG, "Cooldown tapos na -> Handa na uli para sa susunod na detection.")
                }
            }
        }
    }

    fun forceStop(scope: CoroutineScope) {
        Log.i(TAG, "forceStop() - sending clear and resetting state")
        monitoringEnabled = false
        val requestGeneration = generation.incrementAndGet()
        state = AlertState.IDLE
        drowsyStartMs = -1L
        alertStartMs = -1L
        cooldownStartMs = -1L
        clearInFlight.set(true)
        scope.launch { tryClear(requestGeneration, forced = true) }
    }

    fun reset() {
        Log.i(TAG, "reset() - clearing state without network call")
        generation.incrementAndGet()
        state = AlertState.IDLE
        drowsyStartMs = -1L
        alertStartMs = -1L
        cooldownStartMs = -1L
        _alertActive.value = false
        monitoringEnabled = true
    }

    private suspend fun tryAlert(requestGeneration: Long) {
        try {
            requestMutex.withLock {
                if (requestGeneration != generation.get() || !monitoringEnabled) return@withLock
                val baseUrl = safeBaseUrl()
                if (baseUrl == null) {
                    Log.w(TAG, "tryAlert() skipped - no valid base URL")
                    return@withLock
                }
                val success = sendTriggerWithRetry(baseUrl, turnOn = true)
                if (requestGeneration != generation.get() || !monitoringEnabled) return@withLock
                if (success) {
                    _alertActive.value = true
                    state = AlertState.ALERTING
                    alertStartMs = System.currentTimeMillis()
                    Log.i(TAG, "State -> ALERTING (Nag-aalarm ang hardware nang sapat ang haba)")
                } else {
                    Log.w(TAG, "tryAlert() exhausted retries - staying IDLE")
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "tryAlert() crashed unexpectedly", e)
        } finally {
            alertInFlight.set(false)
        }
    }

    private suspend fun tryClear(requestGeneration: Long, forced: Boolean = false, enteringCooldown: Boolean = false) {
        try {
            requestMutex.withLock {
                if (!forced && requestGeneration != generation.get()) return@withLock
                val baseUrl = safeBaseUrl()
                if (baseUrl == null) {
                    Log.w(TAG, "tryClear() skipped - no valid base URL")
                    return@withLock
                }
                val success = sendTriggerWithRetry(baseUrl, turnOn = false)
                if (!forced && requestGeneration != generation.get()) return@withLock
                if (success) {
                    _alertActive.value = false
                    if (enteringCooldown) {
                        state = AlertState.COOLDOWN
                        cooldownStartMs = System.currentTimeMillis()
                        Log.i(TAG, "State -> COOLDOWN (Tapos na ang 3s alarm, nagpapahinga ng 2 segundo)")
                    } else {
                        state = AlertState.IDLE
                        drowsyStartMs = -1L
                        alertStartMs = -1L
                        cooldownStartMs = -1L
                        Log.i(TAG, "State -> IDLE${if (forced) " [forced]" else ""}")
                    }
                } else {
                    Log.w(TAG, "tryClear() exhausted retries - alertActive stays true")
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "tryClear() crashed unexpectedly", e)
        } finally {
            clearInFlight.set(false)
        }
    }

    /** Hindi dapat mag-crash ang app kung pumalya ang URL provider. */
    private fun safeBaseUrl(): String? =
        runCatching { baseUrlProvider().trim().trimEnd('/') }
            .onFailure { Log.e(TAG, "baseUrlProvider failed: ${it.message}") }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }

    private suspend fun sendTriggerWithRetry(baseUrl: String, turnOn: Boolean): Boolean =
        withContext(Dispatchers.IO) {
            val isCloud = baseUrl.startsWith("https://", ignoreCase = true)
            val activeClient = try {
                if (isCloud) cloudClient else localClient
            } catch (e: Exception) {
                // hal. walang Wi-Fi network para sa WifiSocketFactory
                Log.e(TAG, "HTTP client init failed: ${e.javaClass.simpleName}: ${e.message}")
                return@withContext false
            }
            val targetUrl = if (isCloud) "$baseUrl/update" else "$baseUrl/${if (turnOn) "alert" else "clear"}"

            repeat(MAX_RETRIES) { attempt ->
                val n = attempt + 1
                val request = try {
                    if (isCloud) {
                        val json = """{"drowsy":$turnOn,"label":"${if (turnOn) "Drowsiness Detected" else "Alert"}","confidence":1.0,"timestamp":${System.currentTimeMillis()}}"""
                        val body = json.toRequestBody("application/json; charset=utf-8".toMediaType())
                        Request.Builder().url(targetUrl).post(body).build()
                    } else {
                        Request.Builder().url(targetUrl).get().build()
                    }
                } catch (e: IllegalArgumentException) {
                    Log.e(TAG, "[$n/$MAX_RETRIES] Invalid URL [$targetUrl]: ${e.message}")
                    return@withContext false
                }

                try {
                    activeClient.newCall(request).execute().use { response ->
                        Log.d(TAG, "[$n/$MAX_RETRIES] ${if (isCloud) "POST" else "GET"} $targetUrl -> HTTP ${response.code}")
                        if (response.isSuccessful) return@withContext true
                    }
                } catch (e: CancellationException) {
                    Log.w(TAG, "[$n/$MAX_RETRIES] Request to $targetUrl cancelled")
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "[$n/$MAX_RETRIES] Request to $targetUrl failed: ${e.javaClass.simpleName}: ${e.message}")
                }
            }
            false
        }
}
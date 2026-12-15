package com.example.d_r_i_v_e.backend

import android.content.Context
import android.util.Log
import com.example.d_r_i_v_e.DriveApplication
import com.example.d_r_i_v_e.backend.routes.HardwareConnection
import com.example.d_r_i_v_e.backend.routes.HardwareStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

object Esp32Service {
    private const val TAG = "Esp32Service"
    private const val PREFS_NAME = "esp32_preferences"
    private const val KEY_BASE_URL = "esp32_base_url"
    const val CLOUD_RELAY_URL = "https://drive-app-relay.webcam-cloud-server.workers.dev"
    const val DEFAULT_BASE_URL = CLOUD_RELAY_URL

    // Kapag lumampas ng 20 segundo mula sa huling heartbeat ng ESP32 -> OFFLINE.
    // Dati 8s: ang board ay nagsi-poll ng relay every 2-4s (at may 11-30s na
    // agwat kapag TLS handshake), kaya paulit-ulit na "ESP32 Offline" kahit
    // buhay pa rin ang board — at hindi makapagsimula ng session ang Live Feed.
    private const val HEARTBEAT_TIMEOUT_MS = 20_000L

    // Ilang segundo ang patuloy na POST sa /test-alert, at gaano kapalit.
    private const val CLOUD_TEST_HOLD_MS = 7_000L
    private const val CLOUD_TEST_REPOST_MS = 900L

    val isAlertActive = AtomicBoolean(false)

    data class AlertStrengthConfig(
        val motorIntensity: Int = 200,
        val buzzerVolume: Int = 128,
        val buzzerTone: Int = 2500
    )

    // Strict 2-second timeout client for local Wi-Fi ESP32
    private val localClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .socketFactory(WifiSocketFactory(DriveApplication.instance))
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(2, TimeUnit.SECONDS)
            .writeTimeout(2, TimeUnit.SECONDS)
            .callTimeout(2, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }

    // 5-second timeout client for Cloud relay (handles HTTPS handshake + Cloudflare latency)
    private val cloudClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .writeTimeout(5, TimeUnit.SECONDS)
            .callTimeout(5, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }

    private val localAlertClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .socketFactory(WifiSocketFactory(DriveApplication.instance))
            .connectTimeout(800, TimeUnit.MILLISECONDS)
            .readTimeout(800, TimeUnit.MILLISECONDS)
            .writeTimeout(800, TimeUnit.MILLISECONDS)
            .callTimeout(800, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }

    fun isCloudRelay(url: String = getBaseUrl()): Boolean =
        url.trim().startsWith("https://", ignoreCase = true)

    fun getBaseUrl(context: Context = DriveApplication.instance): String {
        return try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.getString(KEY_BASE_URL, DEFAULT_BASE_URL)?.ifBlank { DEFAULT_BASE_URL }
                ?: DEFAULT_BASE_URL
        } catch (e: Exception) {
            Log.w(TAG, "Error reading base URL pref, falling back to default", e)
            DEFAULT_BASE_URL
        }
    }

    fun setBaseUrl(context: Context = DriveApplication.instance, url: String) {
        val cleaned = normalizeUrl(url)
        try {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_BASE_URL, cleaned)
                .apply()
            Log.i(TAG, "Configured ESP32 base URL to: $cleaned")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save base URL pref", e)
        }
    }

    fun normalizeUrl(url: String): String {
        var trimmed = url.trim()
        if (trimmed.isBlank()) return DEFAULT_BASE_URL
        if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://")) {
            trimmed = "http://$trimmed"
        }
        return trimmed.trimEnd('/')
    }

    /**
     * Ginagawang malinaw na error ang sagot ng Worker.
     * Kung JSON na may "error" field (hal. {"ok":false,"error":"KV put() limit exceeded..."}),
     * iyon ang ipapakita. Kung hindi, ang unang bahagi ng body.
     */
    private fun httpError(code: Int, body: String): IOException {
        val detail = try {
            val j = JSONObject(body.trim())
            j.optString("error").ifBlank { body.trim() }
        } catch (e: Exception) {
            body.trim()
        }.take(160)
        Log.w(TAG, "HTTP $code body=$body")
        return IOException(if (detail.isBlank()) "HTTP $code" else "HTTP $code: $detail")
    }

    /**
     * Sinusuri kung buhay pa ang ESP32.
     *
     * Cloud mode: binabasa ang /status ng Worker at ikinukumpara ang lastSeen
     * sa ORAS NG SERVER (serverTime o Date header), hindi sa oras ng phone,
     * para hindi maapektuhan ng clock skew.
     */
    suspend fun checkStatus(): HardwareStatus = withContext(Dispatchers.IO) {
        val baseUrl = getBaseUrl()
        val isCloud = isCloudRelay(baseUrl)
        val targetUrl = if (isCloud) "$baseUrl/status" else "$baseUrl/"
        val activeClient = if (isCloud) cloudClient else localClient

        val request = try {
            Request.Builder()
                .url(targetUrl)
                .cacheControl(CacheControl.FORCE_NETWORK)
                .header("Cache-Control", "no-store, no-cache, must-revalidate")
                .header("Pragma", "no-cache")
                .get()
                .build()
        } catch (e: Exception) {
            return@withContext disconnected("Invalid URL: ${e.message}")
        }

        try {
            activeClient.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty().trim()
                Log.d(TAG, "GET $targetUrl -> HTTP ${response.code} body=$body")

                if (!response.isSuccessful) {
                    val reason = "HTTP ${response.code}: ${response.message.ifBlank { "Error" }}"
                    Log.w(TAG, "ESP32 health check HTTP error: $reason")
                    return@withContext disconnected(reason)
                }

                // Local mode: kung nakasagot ang ESP32 mismo, buhay siya
                if (!isCloud) {
                    return@withContext HardwareStatus(
                        online = true,
                        esp32Connected = true,
                        alertActive = isAlertActive.get(),
                        connection = HardwareConnection.Connected,
                        message = null
                    )
                }

                if (!body.startsWith("{")) {
                    return@withContext disconnected("ESP32: OFFLINE (No heartbeat data)")
                }

                val json = JSONObject(body)
                val deviceObj = json.optJSONObject("device")

                val reportedConnected = json.optBoolean("esp32Connected", false) ||
                        (deviceObj?.optBoolean("esp32Connected", false) == true)

                // lastSeen: gawing milliseconds kung nasa segundo ang galing sa Worker
                var lastSeen = maxOf(
                    json.optLong("esp32LastSeen", 0L),
                    json.optLong("lastSeen", 0L),
                    deviceObj?.optLong("lastSeen", 0L) ?: 0L
                )
                if (lastSeen in 1 until 10_000_000_000L) lastSeen *= 1000L

                // Oras ng SERVER ang gamitin, hindi ng phone (iwas clock skew)
                var serverNow = json.optLong("serverTime", 0L)
                if (serverNow in 1 until 10_000_000_000L) serverNow *= 1000L
                if (serverNow <= 0L) {
                    serverNow = response.headers.getDate("Date")?.time
                        ?: System.currentTimeMillis()
                }

                // Kung ang Worker mismo ang nag-compute ng age, iyon ang pagkatiwalaan
                val ageMs: Long? = when {
                    json.has("esp32AgeMs") && !json.isNull("esp32AgeMs") -> json.optLong("esp32AgeMs")
                    lastSeen > 0L -> serverNow - lastSeen
                    else -> null
                }

                val connected = when {
                    ageMs != null -> ageMs in -5_000L..HEARTBEAT_TIMEOUT_MS
                    json.has("esp32Online") -> json.optBoolean("esp32Online", false)
                    else -> reportedConnected
                }

                Log.d(
                    TAG,
                    "parsed: reportedConnected=$reportedConnected lastSeen=$lastSeen " +
                            "serverNow=$serverNow ageMs=$ageMs -> connected=$connected"
                )

                if (connected) {
                    HardwareStatus(
                        online = true,
                        esp32Connected = true,
                        alertActive = isAlertActive.get() || json.optBoolean("alertActive", false),
                        connection = HardwareConnection.Connected,
                        message = null
                    )
                } else {
                    disconnected("ESP32 heartbeat timeout (age=${ageMs}ms)")
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val reason = formatError(e, baseUrl)
            Log.w(TAG, "ESP32 health check failed: $reason", e)
            disconnected(reason)
        }
    }

    suspend fun sendAlert(): Result<String> = sendCommand("alert", turnOn = true)

    suspend fun sendClear(): Result<String> = sendCommand("clear", turnOn = false)

    suspend fun getAlertStrength(): Result<AlertStrengthConfig> = withContext(Dispatchers.IO) {
        val baseUrl = getBaseUrl()
        val isCloud = isCloudRelay(baseUrl)
        val activeClient = if (isCloud) cloudClient else localClient

        try {
            val request = Request.Builder()
                .url("$baseUrl/status")
                .cacheControl(CacheControl.FORCE_NETWORK)
                .header("Cache-Control", "no-store")
                .get()
                .build()

            activeClient.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (response.isSuccessful && body.trim().startsWith("{")) {
                    val json = JSONObject(body)
                    Result.success(
                        AlertStrengthConfig(
                            motorIntensity = json.optInt("motorIntensity", 200).coerceIn(0, 255),
                            buzzerVolume = json.optInt("buzzerVolume", 128).coerceIn(0, 255),
                            buzzerTone = json.optInt("buzzerTone", 2500).coerceIn(500, 5000)
                        )
                    )
                } else {
                    Result.failure(httpError(response.code, body))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun saveAlertStrength(
        motorIntensity: Int,
        buzzerVolume: Int,
        buzzerTone: Int
    ): Result<AlertStrengthConfig> = withContext(Dispatchers.IO) {
        val safeMotor = motorIntensity.coerceIn(0, 255)
        val safeVol = buzzerVolume.coerceIn(0, 255)
        val safeTone = buzzerTone.coerceIn(500, 5000)

        val baseUrl = getBaseUrl()
        val isCloud = isCloudRelay(baseUrl)
        val activeClient = if (isCloud) cloudClient else localClient

        try {
            val json = """{"motorIntensity":$safeMotor,"buzzerVolume":$safeVol,"buzzerTone":$safeTone}"""
            val body = json.toRequestBody("application/json; charset=utf-8".toMediaType())
            val request = Request.Builder()
                .url("$baseUrl/config")
                .post(body)
                .build()

            activeClient.newCall(request).execute().use { response ->
                val respBody = response.body?.string().orEmpty()
                if (response.isSuccessful) {
                    Result.success(AlertStrengthConfig(safeMotor, safeVol, safeTone))
                } else {
                    Result.failure(httpError(response.code, respBody))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun triggerTestAlert(): Result<String> = withContext(Dispatchers.IO) {
        val baseUrl = getBaseUrl()
        val isCloud = isCloudRelay(baseUrl)
        val activeClient = if (isCloud) cloudClient else localClient

        if (!isCloud) {
            return@withContext runCatching {
                val request = Request.Builder().url("$baseUrl/test").get().build()
                activeClient.newCall(request).execute().use { response ->
                    val respBody = response.body?.string().orEmpty()
                    if (!response.isSuccessful) throw httpError(response.code, respBody)
                    respBody
                }
            }
        }

        // Ang relay flag ay nag expire pagkatapos ng ~2.5s at ang ESP32 ay
        // nagsi-scan ng hanggang ilang segundo bawat poll, kaya ang isang POST
        // ay madaling hindi makita. Padalhan ng ~7s na re-POST para makasiguro
        // na may rising edge na nahuli; sa board, isang nakitang "true" ay
        // sapat na para sa buong 2.5s na test.
        var lastError: Throwable? = null
        val deadline = System.currentTimeMillis() + CLOUD_TEST_HOLD_MS
        var posted = false
        while (System.currentTimeMillis() < deadline) {
            try {
                val emptyBody = "{}".toRequestBody("application/json; charset=utf-8".toMediaType())
                val request = Request.Builder().url("$baseUrl/test-alert").post(emptyBody).build()
                activeClient.newCall(request).execute().use { response ->
                    val respBody = response.body?.string().orEmpty()
                    if (response.isSuccessful) posted = true
                    else lastError = httpError(response.code, respBody)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e
            }
            delay(CLOUD_TEST_REPOST_MS)
        }

        if (posted) Result.success("test-alert held for ${CLOUD_TEST_HOLD_MS}ms")
        else Result.failure(lastError ?: IOException("ESP32 test-alert unreachable via relay"))
    }

    private suspend fun sendCommand(path: String, turnOn: Boolean): Result<String> =
        withContext(Dispatchers.IO) {
            val baseUrl = getBaseUrl()
            val isCloud = isCloudRelay(baseUrl)
            val activeClient = if (isCloud) cloudClient else localAlertClient

            val request = try {
                if (isCloud) {
                    val json = """{"drowsy":$turnOn,"label":"${if (turnOn) "Drowsiness Detected" else "Alert"}","confidence":1.0,"timestamp":${System.currentTimeMillis()}}"""
                    val body = json.toRequestBody("application/json; charset=utf-8".toMediaType())
                    Request.Builder().url("$baseUrl/update").post(body).build()
                } else {
                    Request.Builder().url("$baseUrl/$path").get().build()
                }
            } catch (e: Exception) {
                Log.e(TAG, "ESP32 /$path invalid URL [$baseUrl]: ${e.message}")
                return@withContext Result.failure(e)
            }

            try {
                activeClient.newCall(request).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    if (response.isSuccessful) {
                        isAlertActive.set(turnOn)
                        Log.i(TAG, "ESP32 command ($path, cloud=$isCloud) OK (HTTP ${response.code})")
                        Result.success(body)
                    } else {
                        val err = httpError(response.code, body)
                        Log.w(TAG, "ESP32 command ($path) failed: ${err.message}")
                        Result.failure(err)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "ESP32 command ($path) failed: ${formatError(e, baseUrl)}", e)
                Result.failure(e)
            }
        }

    private fun disconnected(reason: String): HardwareStatus {
        isAlertActive.set(false)
        return HardwareStatus(
            online = false,
            esp32Connected = false,
            alertActive = false,
            lastDetectionType = null,
            lastConfidence = 0f,
            connection = HardwareConnection.Disconnected,
            message = reason
        )
    }

    private fun formatError(e: Throwable, baseUrl: String): String = when (e) {
        is SocketTimeoutException -> "Connection timed out. Check ESP32 Wi-Fi & URL."
        is ConnectException -> "Connection refused at $baseUrl (${e.message ?: "host unreachable"})."
        is UnknownHostException -> "Host unreachable ($baseUrl). Check internet/IP."
        is IOException -> {
            val msg = e.message.orEmpty()
            if (msg.contains("Cleartext", ignoreCase = true)) {
                "Cleartext HTTP blocked by Android network security policy."
            } else {
                e.localizedMessage ?: "I/O error connecting to ESP32"
            }
        }
        else -> "${e.javaClass.simpleName}: ${e.localizedMessage ?: "Network error"}"
    }
}
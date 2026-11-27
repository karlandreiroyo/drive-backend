package com.example.d_r_i_v_e.backend

import android.content.Context
import android.util.Log
import com.example.d_r_i_v_e.DriveApplication
import com.example.d_r_i_v_e.backend.routes.HardwareConnection
import com.example.d_r_i_v_e.backend.routes.HardwareStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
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

    val isAlertActive = AtomicBoolean(false)

    // Local Wi-Fi bound client (used only when URL is http:// local IP)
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

    // Standard Internet client (used for https:// Cloudflare relay over mobile data or Wi-Fi)
    private val cloudClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(3, TimeUnit.SECONDS)
            .writeTimeout(3, TimeUnit.SECONDS)
            .callTimeout(3, TimeUnit.SECONDS)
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

    suspend fun checkStatus(): HardwareStatus = withContext(Dispatchers.IO) {
        val baseUrl = getBaseUrl()
        val isCloud = isCloudRelay(baseUrl)
        val targetUrl = if (isCloud) "$baseUrl/status" else "$baseUrl/"
        val activeClient = if (isCloud) cloudClient else localClient

        val request = try {
            Request.Builder().url(targetUrl).get().build()
        } catch (e: Exception) {
            return@withContext disconnected("Invalid URL: ${e.message}")
        }

        try {
            activeClient.newCall(request).execute().use { response ->
                if (response.isSuccessful) {
                    val body = response.body?.string().orEmpty()
                    Log.d(TAG, "ESP32 health check OK ($targetUrl): $body")
                    HardwareStatus(
                        online = true,
                        esp32Connected = true,
                        alertActive = isAlertActive.get(),
                        connection = HardwareConnection.Connected,
                        message = null
                    )
                } else {
                    val reason = "HTTP ${response.code}: ${response.message.ifBlank { "Error" }}"
                    Log.w(TAG, "ESP32 health check HTTP error: $reason")
                    disconnected(reason)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val reason = formatError(e, baseUrl)
            Log.w(TAG, "ESP32 health check failed: $reason")
            disconnected(reason)
        }
    }

    suspend fun sendAlert(): Result<String> = sendCommand("alert", turnOn = true)

    suspend fun sendClear(): Result<String> = sendCommand("clear", turnOn = false)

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
                        val err = "HTTP ${response.code}: ${response.message}"
                        Log.w(TAG, "ESP32 command ($path) failed: $err")
                        Result.failure(IOException(err))
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "ESP32 command ($path) failed: ${formatError(e, baseUrl)}", e)
                Result.failure(e)
            }
        }

    private fun disconnected(reason: String) = HardwareStatus(
        online = false,
        esp32Connected = false,
        alertActive = false,
        connection = HardwareConnection.Disconnected,
        message = reason
    )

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
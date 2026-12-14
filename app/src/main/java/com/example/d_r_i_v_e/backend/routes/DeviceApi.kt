package com.example.d_r_i_v_e.backend.routes

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.d_r_i_v_e.backend.Esp32Service
import com.google.gson.annotations.SerializedName
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive

/**
 * Hardware connection states shown to the user.
 */
enum class HardwareConnection {
    Checking,
    Connected,
    Disconnected,          // Host unreachable, timeout, or no recent heartbeat
    BridgeOffline,         // Pi/PC bridge not sending heartbeats
    SerialDisconnected,    // Bridge online but ESP32 not responding over serial
    Unavailable,           // Backend returned unexpected response
    Unauthorized           // JWT expired / 401
}

/** Live snapshot of the ESP32 alert peripheral. */
data class HardwareStatus(
    val online: Boolean = false,
    val esp32Connected: Boolean = false,
    val alertActive: Boolean = false,
    val lastDetectionType: String? = null,
    val lastConfidence: Float = 0f,
    val connection: HardwareConnection = HardwareConnection.Disconnected,
    val message: String? = null
)

// ── DTOs kept for Pi/PC bridge compatibility ─────────────────────────────────

data class DeviceStatusDto(
    @SerializedName("esp32Connected") val esp32Connected: Boolean = false,
    @SerializedName("alertActive") val alertActive: Boolean = false,
    @SerializedName("lastDetectionType") val lastDetectionType: String? = null,
    @SerializedName("lastConfidence") val lastConfidence: Double = 0.0,
    @SerializedName("firmware") val firmware: String? = null,
    @SerializedName("lastSeen") val lastSeen: Long = 0
)

data class DeviceStatusResponseDto(
    @SerializedName("success") val success: Boolean = false,
    @SerializedName("online") val online: Boolean = false,
    @SerializedName("device") val device: DeviceStatusDto? = null
) {
    fun toHardwareStatus(): HardwareStatus {
        if (!success || (online && device == null)) {
            return HardwareStatus(
                connection = HardwareConnection.Unavailable,
                message = "The server returned an invalid device status."
            )
        }
        val isFresh = device != null && (System.currentTimeMillis() - device.lastSeen) < 5_000L
        if (!online || !isFresh) {
            return HardwareStatus(
                connection = HardwareConnection.BridgeOffline,
                message = "ESP32: OFFLINE"
            )
        }
        val connected = device?.esp32Connected == true
        return HardwareStatus(
            online = true,
            esp32Connected = connected,
            alertActive = connected && device?.alertActive == true,
            lastDetectionType = device?.lastDetectionType,
            lastConfidence = device?.lastConfidence?.takeIf { it.isFinite() }?.toFloat()?.coerceIn(0f, 1f) ?: 0f,
            connection = if (connected) HardwareConnection.Connected else HardwareConnection.SerialDisconnected,
            message = if (connected) null else "ESP32: OFFLINE"
        )
    }
}

// ── ViewModel ────────────────────────────────────────────────────────────────

/**
 * Polls the ESP32 every 2 seconds with a 2-check debounce before declaring OFFLINE.
 * Initial state is always OFFLINE until verified data/heartbeat arrives.
 */
class HardwareStatusViewModel : ViewModel() {
    val status = flow {
        var wasConnected = false
        var consecutiveFailures = 0

        while (currentCoroutineContext().isActive) {
            val latest = Esp32Service.checkStatus()
            if (latest.esp32Connected) {
                wasConnected = true
                consecutiveFailures = 0
                emit(latest)
            } else {
                consecutiveFailures += 1
                // Require 2 consecutive failed checks before switching to OFFLINE to prevent flicker
                if (!wasConnected || consecutiveFailures >= 2) {
                    wasConnected = false
                    emit(
                        HardwareStatus(
                            online = false,
                            esp32Connected = false,
                            alertActive = false,
                            lastDetectionType = null,
                            lastConfidence = 0f,
                            connection = HardwareConnection.Disconnected,
                            message = latest.message ?: "ESP32: OFFLINE"
                        )
                    )
                }
            }
            delay(2_000)
        }
    }.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(stopTimeoutMillis = 0, replayExpirationMillis = 0),
        HardwareStatus(
            online = false,
            esp32Connected = false,
            alertActive = false,
            lastDetectionType = null,
            lastConfidence = 0f,
            connection = HardwareConnection.Disconnected,
            message = "ESP32: OFFLINE"
        )
    )
}
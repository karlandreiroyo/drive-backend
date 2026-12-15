package com.example.d_r_i_v_e.backend.routes

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.d_r_i_v_e.backend.AuthSession
import com.example.d_r_i_v_e.database.TripEntity
import com.example.d_r_i_v_e.ml.DetectionResult
import com.example.d_r_i_v_e.ml.DriverMonitorFrame
import com.example.d_r_i_v_e.repository.DriveRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger

data class DetectionEvent(
    val label: String,
    val confidence: Float,
    val timestamp: Long
)

/** State of the repository write: online acknowledgement or offline queue. */
enum class LocalLogStatus { Idle, Saving, SavedOnline, SavedOffline, Failed }
enum class DrivingSessionState { Idle, Starting, Active, Stopping }

/** Owns the driving session while the repository routes writes online or offline. */
class DetectionViewModel(application: Application) : AndroidViewModel(application) {
    private val repository = DriveRepository.getInstance(application)

    private val _sessionState = MutableStateFlow(DrivingSessionState.Idle)
    val sessionState: StateFlow<DrivingSessionState> = _sessionState.asStateFlow()
    private var sessionGeneration = 0

    // BAGO: ipinapalitan ng generation ang bawat detection so kapag may mas bagong
    // onset sa loob ng confirmation window, ang pinakabago lang ang ire-rekord.
    private val confirmGeneration = AtomicInteger(0)

    private val _sessionDetectionCount = MutableStateFlow(0)
    val sessionDetectionCount: StateFlow<Int> = _sessionDetectionCount.asStateFlow()

    private val _sessionIncidents = MutableStateFlow<List<DetectionEvent>>(emptyList())
    val sessionIncidents: StateFlow<List<DetectionEvent>> = _sessionIncidents.asStateFlow()

    private val _sessionStartedAt = MutableStateFlow<Long?>(null)
    val sessionStartedAt: StateFlow<Long?> = _sessionStartedAt.asStateFlow()

    /**
     * The most recent detection. Clears itself [LAST_EVENT_TTL_MS] after the
     * last detection, so anything keyed on "lastEvent != null" (alert banners,
     * the ESP32 alert in DrivingSessionMonitor) turns off once detection stops
     * instead of staying on until the session ends.
     */
    private val _lastEvent = MutableStateFlow<DetectionEvent?>(null)
    val lastEvent: StateFlow<DetectionEvent?> = _lastEvent.asStateFlow()
    private var lastEventClearJob: Job? = null

    // Latest per-frame metrics from the monitor; drives the Live Feed cards.
    private val _monitorFrame = MutableStateFlow<DriverMonitorFrame?>(null)
    val monitorFrame: StateFlow<DriverMonitorFrame?> = _monitorFrame.asStateFlow()

    private val _logStatus = MutableStateFlow(LocalLogStatus.Idle)
    val logStatus: StateFlow<LocalLogStatus> = _logStatus.asStateFlow()

    private val _statusMessage = MutableStateFlow<String?>(null)
    val statusMessage: StateFlow<String?> = _statusMessage.asStateFlow()

    @Volatile
    private var activeTrip: TripEntity? = null

    /**
     * Sets lastEvent and schedules it to clear if no newer detection arrives.
     * [relayClearOnExpire] = false for events that came FROM the relay (Pi camera),
     * so we never overwrite the relay's state that the Pi owns.
     */
    private fun publishLastEvent(event: DetectionEvent, relayClearOnExpire: Boolean = true) {
        _lastEvent.value = event
        lastEventClearJob?.cancel()
        lastEventClearJob = viewModelScope.launch {
            delay(LAST_EVENT_TTL_MS)
            if (_lastEvent.value === event) {
                _lastEvent.value = null
                if (relayClearOnExpire) {
                    relayToCloudflare(
                        drowsy = false,
                        label = "Active Monitoring",
                        confidence = 0f,
                        timestamp = System.currentTimeMillis()
                    )
                }
            }
        }
    }

    private fun clearLastEvent() {
        lastEventClearJob?.cancel()
        lastEventClearJob = null
        _lastEvent.value = null
    }

    fun startSession() {
        if (_sessionState.value != DrivingSessionState.Idle) return

        val userId = AuthSession.user?.id?.takeIf { it.isNotBlank() }
        if (userId == null || AuthSession.token.isNullOrBlank()) {
            _logStatus.value = LocalLogStatus.Failed
            _statusMessage.value = "Log in again to start a driving session."
            return
        }

        val generation = ++sessionGeneration
        val startedAt = System.currentTimeMillis()
        _sessionState.value = DrivingSessionState.Starting
        _sessionStartedAt.value = null
        _sessionDetectionCount.value = 0
        _sessionIncidents.value = emptyList()
        clearLastEvent()
        _monitorFrame.value = null
        _logStatus.value = LocalLogStatus.Idle
        _statusMessage.value = null
        Log.d(TAG, "Session startup: opening trip")

        viewModelScope.launch {
            try {
                val trip = repository.startTrip(userId, startedAt)
                // A completed request must not reactivate a session after logout.
                if (generation != sessionGeneration || AuthSession.user?.id != userId ||
                    AuthSession.token.isNullOrBlank()
                ) {
                    repository.closeTripOffline(trip.id)
                    if (generation == sessionGeneration) resetSession()
                    return@launch
                }
                activeTrip = trip
                _sessionStartedAt.value = trip.startTime
                _sessionState.value = DrivingSessionState.Active
                relayToCloudflare(
                    drowsy = false,
                    label = "Active Monitoring",
                    confidence = 0f,
                    timestamp = startedAt
                )
                Log.d(TAG, "Session startup: trip ready, synced=${trip.isSynced}")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val realError = e.localizedMessage ?: e.message ?: e.javaClass.simpleName
                Log.e(TAG, "Session startup failed while opening trip: $realError", e)
                if (generation != sessionGeneration) return@launch
                activeTrip = null
                _sessionState.value = DrivingSessionState.Idle
                _sessionStartedAt.value = null
                _logStatus.value = LocalLogStatus.Failed
                _statusMessage.value = "Couldn't start driving session: $realError"
            }
        }
    }

    fun onCameraError(message: String) {
        if (_sessionState.value != DrivingSessionState.Active) return
        resetSession()
        _logStatus.value = LocalLogStatus.Failed
        _statusMessage.value = message
    }

    /** Called on the analyzer thread for every analyzed frame. */
    fun onMonitorFrame(frame: DriverMonitorFrame) {
        val trip = activeTrip ?: return
        viewModelScope.launch {
            if (activeTrip?.id == trip.id) _monitorFrame.value = frame
        }
    }

    /**
     * @param fromRelay true kapag ang detection ay galing sa Pi camera sa pamamagitan ng
     * Cloudflare relay. Hindi na ito ibabalik sa relay (iwas infinite loop) at hindi
     * ire-reset ng TTL ang relay state na pag-aari ng Pi.
     */
    fun onDetection(result: DetectionResult, fromRelay: Boolean = false) {
        val trip = activeTrip
        if (trip == null) {
            Log.w(TAG, "Cannot save incident: activeTrip is null (sessionState=${_sessionState.value}). Ensure a driving session was started.")
            return
        }
        Log.d(TAG, "onDetection ${result.label} conf=${result.confidence} fromRelay=$fromRelay")
        val event = DetectionEvent(
            label = result.label,
            confidence = result.confidence,
            timestamp = System.currentTimeMillis()
        )

        val confirmToken = confirmGeneration.incrementAndGet()

        viewModelScope.launch {
            // BAGO (confirmation window): ang BAWAT detection source (phone camera at
            // Pi/Cloudflare relay) ay dumaan muna sa DETECTION_CONFIRM_DELAY_MS bago
            // ituring kumpirmado — para ang isang maikling frame noise ay hindi agad
            // nagpapakita ng banner at hindi agad nagre-record ng insidente. Ang
            // vibration/buzzer ng ESP32 ay hindi dito nakadepende: nagmumula iyon sa
            // Esp32AlertController heartbeat, kaya mabilis pa rin ang hardware.
            delay(DETECTION_CONFIRM_DELAY_MS)
            if (confirmToken != confirmGeneration.get()) {
                Log.d(TAG, "Detection ${event.label} superseded by a newer onset before confirmation")
                return@launch
            }
            if (activeTrip?.id != trip.id || _sessionState.value != DrivingSessionState.Active) return@launch
            _sessionDetectionCount.update { it + 1 }
            publishLastEvent(event, relayClearOnExpire = !fromRelay)
            if (!fromRelay) {
                relayToCloudflare(
                    drowsy = true,
                    label = event.label,
                    confidence = event.confidence,
                    timestamp = event.timestamp
                )
            }
            _sessionIncidents.update { (it + event).takeLast(500) }
            _logStatus.value = LocalLogStatus.Saving
            try {
                val incident = repository.recordIncident(
                    trip = trip,
                    label = result.label,
                    confidence = result.confidence,
                    deviceTimestamp = event.timestamp
                )
                if (activeTrip?.id != trip.id) return@launch
                _logStatus.value = if (incident.isSynced) {
                    LocalLogStatus.SavedOnline
                } else {
                    LocalLogStatus.SavedOffline
                }
                _statusMessage.value = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val realError = e.localizedMessage ?: e.message ?: e.javaClass.simpleName
                Log.e(TAG, "Couldn't save incident [label=${result.label}, tripId=${trip.id}, userId=${trip.userId}]: $realError", e)
                if (activeTrip?.id != trip.id) return@launch
                _logStatus.value = LocalLogStatus.Failed
                _statusMessage.value = "Couldn't save incident: $realError"
            }
        }
    }

    fun finishSession(onResult: (String) -> Unit = {}) {
        if (_sessionState.value != DrivingSessionState.Active) return
        val trip = activeTrip ?: return
        val wasInitiallySynced = trip.isSynced
        val hadOnlineWrites = _logStatus.value == LocalLogStatus.SavedOnline
        val generation = ++sessionGeneration
        val finishedAt = System.currentTimeMillis()

        _sessionState.value = DrivingSessionState.Stopping
        activeTrip = null
        _sessionStartedAt.value = null
        _sessionDetectionCount.value = 0
        _sessionIncidents.value = emptyList()
        clearLastEvent()
        _monitorFrame.value = null
        _logStatus.value = LocalLogStatus.Idle
        _statusMessage.value = null
        relayToCloudflare(
            drowsy = false,
            label = "Session Ended",
            confidence = 0f,
            timestamp = finishedAt
        )

        viewModelScope.launch {
            var syncedOnline = false
            val saved = try {
                val result = repository.finishTrip(trip.id, finishedAt)
                when (result) {
                    is Boolean -> {
                        syncedOnline = result && (wasInitiallySynced || hadOnlineWrites)
                        result
                    }
                    is TripEntity -> {
                        syncedOnline = result.isSynced
                        true
                    }
                    else -> {
                        syncedOnline = result != null && (wasInitiallySynced || hadOnlineWrites)
                        result != null
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Couldn't close trip remotely; trying local storage", e)
                try {
                    repository.closeTripOffline(trip.id, finishedAt)
                    syncedOnline = false
                    true
                } catch (localError: CancellationException) {
                    throw localError
                } catch (localError: Exception) {
                    Log.e(TAG, "Couldn't close trip locally", localError)
                    false
                }
            }
            if (generation != sessionGeneration) return@launch
            _sessionState.value = DrivingSessionState.Idle
            if (!saved) {
                _logStatus.value = LocalLogStatus.Failed
                _statusMessage.value = "Couldn't save this trip. Check Logcat: $TAG."
            }
            onResult(
                when {
                    !saved -> "Couldn't save this trip."
                    syncedOnline -> "Trip saved online."
                    else -> "Trip saved locally. Will sync automatically when online."
                }
            )
        }
    }

    fun resetSession() {
        ++sessionGeneration
        val trip = activeTrip
        activeTrip = null
        _sessionState.value = DrivingSessionState.Idle
        _sessionStartedAt.value = null
        _sessionDetectionCount.value = 0
        _sessionIncidents.value = emptyList()
        clearLastEvent()
        _monitorFrame.value = null
        _logStatus.value = LocalLogStatus.Idle
        _statusMessage.value = null
        relayToCloudflare(
            drowsy = false,
            label = "Waiting",
            confidence = 0f,
            timestamp = System.currentTimeMillis()
        )
        if (trip != null) {
            viewModelScope.launch {
                try {
                    repository.closeTripOffline(trip.id)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "Couldn't close trip on reset", e)
                }
            }
        }
    }

    /** Non-blocking background POST to Cloudflare Worker for Web Dashboard sync. */
    private fun relayToCloudflare(
        drowsy: Boolean,
        label: String,
        confidence: Float,
        timestamp: Long
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            var connection: HttpURLConnection? = null
            try {
                val url = URL(CLOUDFLARE_UPDATE_URL)
                connection = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                    connectTimeout = 3000
                    readTimeout = 3000
                    doOutput = true
                }

                val jsonPayload = JSONObject().apply {
                    put("drowsy", drowsy)
                    put("label", label)
                    put("confidence", confidence.toDouble())
                    put("timestamp", timestamp)
                }.toString()

                connection.outputStream.use { os ->
                    os.write(jsonPayload.toByteArray(Charsets.UTF_8))
                }

                val responseCode = connection.responseCode
                Log.d(TAG, "Cloudflare relay status: $responseCode ($label)")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Cloudflare relay skipped (offline or timeout): ${e.message}")
            } finally {
                connection?.disconnect()
            }
        }
    }

    private companion object {
        const val TAG = "DetectionViewModel"

        /** Gaano katagal mananatili ang lastEvent pagkatapos ng huling detection. */
        const val LAST_EVENT_TTL_MS = 5_000L

        /**
         * BAGO: gaano kakahaba ang isang onset (drowsy / yawn / head-pose) bago
         * ituring kumpirmadong detection — iwinawas ang 1-2 frame na ingay ng
         * ML Kit habang nagde-demo.
         */
        const val DETECTION_CONFIRM_DELAY_MS = 1_200L

        const val CLOUDFLARE_UPDATE_URL = "https://drive-app-relay.webcam-cloud-server.workers.dev/update"
    }
}
package com.example.d_r_i_v_e.ml

import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageProxy
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.face.FaceLandmark
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/** Thresholded emergency event; persisted locally and alerted on-device. */
data class DetectionResult(val label: String, val confidence: Float)

/** Per-frame driver metrics shown on the Live Feed monitoring cards. */
data class DriverMonitorFrame(
    val blinkRatePerMinute: Int?,
    val eyeClosureRatio: Float,
    val drowsy: Boolean,
    val drowsinessConfidence: Float,
    val headPoseLabel: String,
    val headPoseConfidence: Float
)

/**
 * What one analyzed frame produced: current metrics plus at most one
 * threshold-crossing event.
 */
data class MonitorUpdate(
    val frame: DriverMonitorFrame? = null,
    val event: DetectionResult? = null
)

interface DriverMonitor : AutoCloseable {
    /** Called on the analyzer thread; must be cheap enough for ~10 fps. */
    fun analyze(image: ImageProxy): MonitorUpdate

    override fun close() = Unit
}

class HeuristicDriverMonitor : DriverMonitor {

    private val detector = FaceDetection.getClient(
        FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
            .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_ALL)
            .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_ALL)
            .setMinFaceSize(0.25f)
            .build()
    )

    private var trackingStartedAtMs = -1L
    private var eyesClosedSinceMs = -1L
    private var yawnStartedAtMs = -1L
    private var wasEyeClosed = false
    private var lastDrowsyEventAtMs = 0L
    private var lastYawnEventAtMs = 0L

    private val blinkTimes = ArrayDeque<Long>()

    @OptIn(ExperimentalGetImage::class)
    override fun analyze(image: ImageProxy): MonitorUpdate {
        val mediaImage = image.image
        if (mediaImage == null) {
            image.close()
            return MonitorUpdate()
        }

        return try {
            val inputImage = InputImage.fromMediaImage(
                mediaImage,
                image.imageInfo.rotationDegrees
            )
            val faces = Tasks.await(detector.process(inputImage))
            val now = SystemClock.elapsedRealtime()
            val face = faces.maxByOrNull { it.boundingBox.width() * it.boundingBox.height() }
                ?: return MonitorUpdate()

            processFace(face, now)
        } finally {
            image.close()
        }
    }

    private fun processFace(face: Face, now: Long): MonitorUpdate {
        if (trackingStartedAtMs < 0L) trackingStartedAtMs = now

        val leftOpen = face.leftEyeOpenProbability ?: 1f
        val rightOpen = face.rightEyeOpenProbability ?: 1f
        // Gamitin ang minimum openness para kahit isang mata lang ang nakapikit ay ma-detect agad
        val minEyeOpen = minOf(leftOpen, rightOpen)
        val eyeClosureRatio = (1f - minEyeOpen).coerceIn(0f, 1f)

        // Blink detection (mabilis na pikit-mulat 80ms - 650ms)
        val isEyeClosedNow = minEyeOpen < EYE_CLOSED_PROB_THRESHOLD
        if (isEyeClosedNow && !wasEyeClosed) {
            eyesClosedSinceMs = now
        } else if (!isEyeClosedNow && wasEyeClosed) {
            val closedDuration = now - eyesClosedSinceMs
            if (closedDuration in 80L..650L) {
                blinkTimes.addLast(now)
            }
            eyesClosedSinceMs = -1L
        }
        wasEyeClosed = isEyeClosedNow

        while (blinkTimes.isNotEmpty() && now - blinkTimes.first() > WINDOW_MS) {
            blinkTimes.removeFirst()
        }

        val trackedForMs = (now - trackingStartedAtMs).coerceAtLeast(1L)
        val blinkRatePerMinute = if (trackedForMs >= MIN_TRACK_MS) {
            val spanMs = minOf(trackedForMs, WINDOW_MS)
            (blinkTimes.size * 60_000f / spanMs).roundToInt()
        } else {
            null
        }

        // 1. Drowsiness / Microsleep: kahit 1 mata lang ay nakapikit nang >= 1.5 seconds
        val closedForMs = if (isEyeClosedNow && eyesClosedSinceMs > 0L) now - eyesClosedSinceMs else 0L
        val drowsy = closedForMs >= DROWSY_HOLD_MS
        val drowsinessConfidence = if (drowsy) {
            (0.75f + (closedForMs / 4_000f) * 0.22f).coerceAtMost(0.98f)
        } else {
            (eyeClosureRatio * 0.6f).coerceAtMost(0.55f)
        }

        // 2. Yawn Detection (MAR proxy gamit ang Nose Base, Mouth Bottom, at Mouth Corners)
        val mar = computeMouthAspectRatio(face)
        val isMouthWideOpen = mar >= YAWN_MAR_THRESHOLD
        if (isMouthWideOpen) {
            if (yawnStartedAtMs < 0L) yawnStartedAtMs = now
        } else {
            yawnStartedAtMs = -1L
        }
        val yawnHoldMs = if (yawnStartedAtMs > 0L) now - yawnStartedAtMs else 0L
        val isYawning = yawnHoldMs >= YAWN_HOLD_MS

        var event: DetectionResult? = null
        if (drowsy && now - lastDrowsyEventAtMs >= DROWSY_COOLDOWN_MS) {
            lastDrowsyEventAtMs = now
            event = DetectionResult("Drowsiness", drowsinessConfidence)
        } else if (isYawning && now - lastYawnEventAtMs >= YAWN_COOLDOWN_MS) {
            lastYawnEventAtMs = now
            yawnStartedAtMs = -1L
            val yawnConf = (0.70f + (mar - YAWN_MAR_THRESHOLD)).coerceIn(0.70f, 0.96f)
            event = DetectionResult("Yawn", yawnConf)
        }

        val headLabel = when {
            face.headEulerAngleX < -15f -> "Looking Down"
            abs(face.headEulerAngleY) > 22f -> "Looking Away"
            else -> "Forward"
        }

        return MonitorUpdate(
            frame = DriverMonitorFrame(
                blinkRatePerMinute = blinkRatePerMinute,
                eyeClosureRatio = eyeClosureRatio,
                drowsy = drowsy,
                drowsinessConfidence = drowsinessConfidence,
                headPoseLabel = headLabel,
                headPoseConfidence = 0.92f
            ),
            event = event
        )
    }

    private fun computeMouthAspectRatio(face: Face): Float {
        val leftCorner = face.getLandmark(FaceLandmark.MOUTH_LEFT)?.position ?: return 0f
        val rightCorner = face.getLandmark(FaceLandmark.MOUTH_RIGHT)?.position ?: return 0f
        val bottomLip = face.getLandmark(FaceLandmark.MOUTH_BOTTOM)?.position ?: return 0f
        val noseBase = face.getLandmark(FaceLandmark.NOSE_BASE)?.position ?: return 0f

        val mouthWidth = hypot(
            (rightCorner.x - leftCorner.x).toDouble(),
            (rightCorner.y - leftCorner.y).toDouble()
        ).toFloat().coerceAtLeast(1f)

        val midMouthX = (leftCorner.x + rightCorner.x) / 2f
        val midMouthY = (leftCorner.y + rightCorner.y) / 2f
        val verticalOpen = hypot(
            (bottomLip.x - midMouthX).toDouble(),
            (bottomLip.y - midMouthY).toDouble()
        ).toFloat()

        val noseToMouth = hypot(
            (midMouthX - noseBase.x).toDouble(),
            (midMouthY - noseBase.y).toDouble()
        ).toFloat().coerceAtLeast(1f)

        return (verticalOpen / mouthWidth) * (verticalOpen / noseToMouth).coerceIn(0.5f, 1.5f)
    }

    override fun close() {
        eyesClosedSinceMs = -1L
        yawnStartedAtMs = -1L
        wasEyeClosed = false
        blinkTimes.clear()
        detector.close()
    }

    private companion object {
        const val WINDOW_MS = 60_000L
        const val MIN_TRACK_MS = 8_000L

        const val EYE_CLOSED_PROB_THRESHOLD = 0.35f
        const val DROWSY_HOLD_MS = 1_500L
        const val DROWSY_COOLDOWN_MS = 3_000L

        const val YAWN_MAR_THRESHOLD = 0.38f
        const val YAWN_HOLD_MS = 1_200L
        const val YAWN_COOLDOWN_MS = 3_500L
    }
}
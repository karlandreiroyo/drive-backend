package com.example.d_r_i_v_e.ml

import android.os.SystemClock
import androidx.camera.core.ImageProxy
import kotlin.math.abs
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
- What one analyzed frame produced: current metrics plus at most one
- threshold-crossing event.
 */
data class MonitorUpdate(
    val frame: DriverMonitorFrame? = null,
    val event: DetectionResult? = null
)

interface DriverMonitor : AutoCloseable {
    /** Called on the analyzer thread; must be cheap enough for ~4 fps. */
    fun analyze(image: ImageProxy): MonitorUpdate

    override fun close() = Unit
}

class HeuristicDriverMonitor(
    private val gridSize: Int = 24
) : DriverMonitor {

    private var previousLuma: FloatArray? = null
    private var trackingStartedAtMs = -1L
    private var lastEventAtMs = 0L
    private var lastBlinkAtMs = 0L
    private var stillSinceMs = -1L
    private var yawnCount = 0

    private val samples = ArrayDeque<Sample>()
    private val blinkTimes = ArrayDeque<Long>()

    override fun analyze(image: ImageProxy): MonitorUpdate {
        val luma = sampleLuma(image) ?: return MonitorUpdate()
        val now = SystemClock.elapsedRealtime()
        val previous = previousLuma
        previousLuma = luma
        if (previous == null || previous.size != luma.size) return MonitorUpdate()

        var delta = 0f
        for (i in luma.indices) delta += abs(luma[i] - previous[i])
        val motion = (delta / luma.size) / 255f

        if (samples.isEmpty()) trackingStartedAtMs = now
        samples.addLast(Sample(now, motion))
        while (samples.isNotEmpty() && now - samples.first().at > WINDOW_MS) {
            samples.removeFirst()
        }

        // A blink is a short motion spike well above the recent baseline.
        val baseline = recentBaseline(now)
        if (baseline >= 0f &&
            motion > baseline * 2f + 0.01f &&
            motion > BLINK_MIN_MOTION &&
            now - lastBlinkAtMs > BLINK_MIN_GAP_MS
        ) {
            lastBlinkAtMs = now
            blinkTimes.addLast(now)
        }
        while (blinkTimes.isNotEmpty() && now - blinkTimes.first() > WINDOW_MS) {
            blinkTimes.removeFirst()
        }

        // Blinks per minute over the window actually observed (max 60 s).
        val trackedForMs = (now - trackingStartedAtMs).coerceAtLeast(1L)
        val blinkRatePerMinute = if (trackedForMs >= MIN_TRACK_MS) {
            val spanMs = minOf(trackedForMs, WINDOW_MS)
            (blinkTimes.size * 60_000f / spanMs).roundToInt()
        } else {
            null
        }

        // Eye closure proxy: how still the frame has been recently.
        val closed = motion < CLOSED_MOTION
        stillSinceMs = if (closed) {
            if (stillSinceMs < 0L) now else stillSinceMs
        } else {
            -1L
        }
        val stillForMs = if (stillSinceMs >= 0L) now - stillSinceMs else 0L

        // Share of "still" samples in the last CLOSURE_WINDOW_MS (time-based).
        var windowCount = 0
        var windowClosed = 0
        var oldestInWindow = now
        for (i in samples.indices.reversed()) {
            val s = samples[i]
            if (now - s.at > CLOSURE_WINDOW_MS) break
            windowCount++
            if (s.motion < CLOSED_MOTION) windowClosed++
            oldestInWindow = s.at
        }
        val eyeClosureRatio = if (windowCount == 0) 0f else windowClosed / windowCount.toFloat()
        val windowSpanMs = now - oldestInWindow

        // Drowsy trigger sa 20% threshold (0.20f)
        val drowsy = stillForMs >= DROWSY_STILL_MS ||
                (eyeClosureRatio >= 0.20f && windowSpanMs >= DROWSY_STILL_MS)

        val drowsinessConfidence = if (drowsy) {
            (0.20f + eyeClosureRatio * 0.75f).coerceAtMost(0.97f)
        } else {
            (eyeClosureRatio * 1.25f).coerceAtMost(0.40f)
        }

        var event: DetectionResult? = null
        if (drowsy && now - lastEventAtMs >= DROWSY_EVENT_COOLDOWN_MS) {
            lastEventAtMs = now
            event = DetectionResult("Drowsiness", drowsinessConfidence)
        } else if (motion >= YAWN_EVENT_THRESHOLD &&
            now - lastEventAtMs >= YAWN_EVENT_COOLDOWN_MS
        ) {
            lastEventAtMs = now
            yawnCount += 1
            val yawnConfidence = (motion / 0.25f).coerceIn(0.55f, 0.96f)
            event = DetectionResult("Yawn", yawnConfidence)
        }

        val pose = headPose(luma)

        return MonitorUpdate(
            frame = DriverMonitorFrame(
                blinkRatePerMinute = blinkRatePerMinute,
                eyeClosureRatio = eyeClosureRatio,
                drowsy = drowsy,
                drowsinessConfidence = drowsinessConfidence,
                headPoseLabel = pose.label,
                headPoseConfidence = pose.confidence
            ),
            event = event
        )
    }

    override fun close() {
        yawnCount = 0
        previousLuma = null
        samples.clear()
        blinkTimes.clear()
    }

    private fun recentBaseline(now: Long): Float {
        val recent = samples.filter { now - it.at <= BASELINE_WINDOW_MS }.map { it.motion }
        if (recent.isEmpty()) return -1f
        return recent.sorted()[recent.size / 2]
    }

    private data class HeadPose(val label: String, val confidence: Float)

    // Head pose proxy from the brightest-region centroid of the frame.
    private fun headPose(luma: FloatArray): HeadPose {
        var weightSum = 0f
        var xSum = 0f
        var ySum = 0f
        var index = 0
        for (gy in 0 until gridSize) {
            for (gx in 0 until gridSize) {
                val w = luma[index++]
                weightSum += w
                xSum += gx * w
                ySum += gy * w
            }
        }
        if (weightSum <= 0f) return HeadPose("Forward", 0.5f)

        val cx = (xSum / weightSum) / (gridSize - 1)
        val cy = (ySum / weightSum) / (gridSize - 1)
        return when {
            cy > DOWN_BAND -> HeadPose(
                "Looking Down",
                (0.6f + (cy - DOWN_BAND) * 2f).coerceAtMost(0.95f)
            )

            abs(cx - 0.5f) > AWAY_BAND -> HeadPose(
                "Looking Away",
                (0.6f + (abs(cx - 0.5f) - AWAY_BAND) * 1.5f).coerceAtMost(0.95f)
            )

            else -> HeadPose("Forward", (0.9f - abs(cy - 0.5f)).coerceAtLeast(0.75f))
        }
    }

    // Samples the Y (luma) plane on a coarse grid - cheap enough per frame.
    private fun sampleLuma(image: ImageProxy): FloatArray? {
        val plane = image.planes.firstOrNull() ?: return null
        val width = image.width
        val height = image.height
        if (width <= 0 || height <= 0) return null

        val buffer = plane.buffer
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val sampled = FloatArray(gridSize * gridSize)

        var index = 0
        for (gy in 0 until gridSize) {
            val y = (gy * (height - 1) / (gridSize - 1)).coerceIn(0, height - 1)
            val rowStart = y * rowStride
            for (gx in 0 until gridSize) {
                val x = (gx * (width - 1) / (gridSize - 1)).coerceIn(0, width - 1)
                val offset = rowStart + x * pixelStride
                sampled[index++] = if (offset < buffer.limit()) {
                    (buffer.get(offset).toInt() and 0xFF).toFloat()
                } else {
                    0f
                }
            }
        }
        return sampled
    }

    private data class Sample(val at: Long, val motion: Float)

    private companion object {
        const val WINDOW_MS = 60_000L
        const val BASELINE_WINDOW_MS = 5_000L
        const val MIN_TRACK_MS = 15_000L
        const val BLINK_MIN_GAP_MS = 250L
        const val BLINK_MIN_MOTION = 0.03f
        const val CLOSED_MOTION = 0.020f

        // 5 segundo na detection hold bago mag-trigger
        const val DROWSY_STILL_MS = 5_000L
        const val CLOSURE_WINDOW_MS = 1_500L

        const val YAWN_EVENT_THRESHOLD = 0.10f
        const val YAWN_EVENT_COOLDOWN_MS = 5_000L

        // 3 segundo na cooldown bago muling mag-detect
        const val DROWSY_EVENT_COOLDOWN_MS = 3_000L

        const val DOWN_BAND = 0.60f
        const val AWAY_BAND = 0.20f
    }
}
package com.antigravity.eyemouse.tracking

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import java.util.concurrent.CopyOnWriteArraySet

enum class ClickAction {
    SINGLE_TAP,
    DOUBLE_TAP,
    LONG_PRESS
}

data class EyeFrameState(
    val faceDetected: Boolean,
    /** Normalized smoothed screen target [0f..1f] */
    val normX: Float,
    val normY: Float,
    /** Full multi-sensor gaze features for 9-point polynomial calibration & diagnostics */
    val features: GazeFeatures?,
    /** Eye closure scores [0f..1f] */
    val leftBlinkScore: Float,
    val rightBlinkScore: Float,
    /** Dynamic transient blink spike above baseline [0f..1f] */
    val netBlinkSpike: Float,
    /** Progress [0f..1f] toward triggering a click (blink hold / dwell / wake) */
    val clickProgress: Float,
    /** Real-time analyzer FPS */
    val fps: Float = 0f,
    /** Head yaw/pitch/roll in degrees for live Pro HUD */
    val headYawDeg: Float = 0f,
    val headPitchDeg: Float = 0f,
    val headRollDeg: Float = 0f,
    /** Pupil preview coordinates in [0f..1f] of upright mirrored selfie frame */
    val pupil1X: Float = 0f,
    val pupil1Y: Float = 0f,
    val pupil2X: Float = 0f,
    val pupil2Y: Float = 0f
)

/**
 * In-process reactive event bus connecting the Camera Foreground Service,
 * the Accessibility Smart-Snap Overlay/Gesture Service, and the MainActivity Pro UI / 9-Point Calibration.
 */
object EyeControlBus {
    interface Listener {
        fun onEyeFrame(state: EyeFrameState) {}
        fun onPreviewFrame(bitmap: Bitmap, state: EyeFrameState) {}
        fun onClickTriggered(normX: Float, normY: Float, action: ClickAction) {}
        fun onServiceStatusChanged(cameraRunning: Boolean, paused: Boolean) {}
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<Listener>()

    /** Shared live CalibrationSolver instance used by GazeAnalyzer and CalibrationActivity */
    val calibrationSolver = CalibrationSolver()

    @Volatile
    var isCameraTrackingRunning: Boolean = false
        private set

    @Volatile
    var isAccessibilityConnected: Boolean = false

    @Volatile
    var isPaused: Boolean = false
        private set

    @Volatile
    var shouldStreamPreviewBitmap: Boolean = false

    @Volatile
    var recenterRequested: Boolean = false

    @Volatile
    var reloadCalibrationRequested: Boolean = false

    @Volatile
    var stopRequested: Boolean = false

    fun register(listener: Listener) {
        listeners.add(listener)
        listener.onServiceStatusChanged(isCameraTrackingRunning, isPaused)
    }

    fun unregister(listener: Listener) {
        listeners.remove(listener)
    }

    fun setCameraRunning(running: Boolean) {
        isCameraTrackingRunning = running
        if (!running) isPaused = false
        notifyStatus()
    }

    fun togglePause(): Boolean {
        isPaused = !isPaused
        notifyStatus()
        return isPaused
    }

    fun setPausedState(paused: Boolean) {
        isPaused = paused
        notifyStatus()
    }

    fun requestRecenter() {
        recenterRequested = true
    }

    fun requestReloadCalibration() {
        reloadCalibrationRequested = true
    }

    fun requestStopTracking() {
        stopRequested = true
    }

    fun notifyConfirmedTargetAdaptation(
        predictedNormX: Float,
        predictedNormY: Float,
        actualTargetNormX: Float,
        actualTargetNormY: Float
    ) {
        calibrationSolver.adaptOnConfirmedTarget(
            predictedNormX,
            predictedNormY,
            actualTargetNormX,
            actualTargetNormY
        )
    }

    private fun notifyStatus() {
        val running = isCameraTrackingRunning
        val paused = isPaused
        mainHandler.post {
            for (l in listeners) {
                l.onServiceStatusChanged(running, paused)
            }
        }
    }

    fun emitFrame(state: EyeFrameState, previewBitmap: Bitmap? = null) {
        mainHandler.post {
            for (l in listeners) {
                l.onEyeFrame(state)
                if (previewBitmap != null) {
                    l.onPreviewFrame(previewBitmap, state)
                }
            }
        }
    }

    fun emitClick(normX: Float, normY: Float, action: ClickAction) {
        if (isPaused) return
        mainHandler.post {
            for (l in listeners) {
                l.onClickTriggered(normX, normY, action)
            }
        }
    }
}

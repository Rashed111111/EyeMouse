package com.antigravity.eyemouse.tracking

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import java.util.concurrent.CopyOnWriteArraySet

enum class ClickAction {
    SINGLE_TAP,
    LONG_PRESS
}

data class EyeFrameState(
    val faceDetected: Boolean,
    /** Normalized screen target [0f..1f] */
    val normX: Float,
    val normY: Float,
    /** Raw uncalibrated gaze vector for live calibration sampling */
    val rawGazeX: Float,
    val rawGazeY: Float,
    /** Eye closure scores [0f..1f] */
    val leftBlinkScore: Float,
    val rightBlinkScore: Float,
    /** Progress [0f..1f] toward triggering a click (blink hold or dwell) */
    val clickProgress: Float,
    /** Optional pupil preview coordinates in [0f..1f] of upright mirrored selfie frame */
    val pupil1X: Float = 0f,
    val pupil1Y: Float = 0f,
    val pupil2X: Float = 0f,
    val pupil2Y: Float = 0f
)

/**
 * In-process reactive event bus connecting the Camera Foreground Service,
 * the Accessibility Overlay/Gesture Service, and the MainActivity UI/Calibration screen.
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

    fun requestStopTracking() {
        stopRequested = true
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

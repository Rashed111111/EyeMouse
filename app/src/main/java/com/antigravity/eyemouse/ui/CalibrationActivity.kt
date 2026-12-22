package com.antigravity.eyemouse.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.antigravity.eyemouse.service.EyeTrackingForegroundService
import com.antigravity.eyemouse.tracking.EyeControlBus
import com.antigravity.eyemouse.tracking.EyeControlSettings
import com.antigravity.eyemouse.tracking.EyeFrameState
import kotlin.math.abs

/**
 * Hands-free 5-Point Pupil Gaze Calibration screen.
 * The user simply looks at each glowing target dot for ~1.4 seconds;
 * the activity samples steady pupil coordinates and fits personal gaze bounds.
 */
class CalibrationActivity : AppCompatActivity(), EyeControlBus.Listener {

    private data class TargetPoint(val label: String, val normX: Float, val normY: Float)

    private val targets = listOf(
        TargetPoint("انظر إلى النقطة في المنتصف", 0.50f, 0.50f),
        TargetPoint("انظر إلى أعلى اليسار", 0.14f, 0.14f),
        TargetPoint("انظر إلى أعلى اليمين", 0.86f, 0.14f),
        TargetPoint("انظر إلى أسفل اليسار", 0.14f, 0.86f),
        TargetPoint("انظر إلى أسفل اليمين", 0.86f, 0.86f)
    )

    private lateinit var settings: EyeControlSettings
    private lateinit var calibrationView: CalibrationCanvasView

    private var currentIndex = 0
    private var pointStartMs = 0L
    private val samplesX = mutableListOf<Float>()
    private val samplesY = mutableListOf<Float>()

    private val capturedGazeX = FloatArray(5)
    private val capturedGazeY = FloatArray(5)
    private var wasPausedBefore = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = EyeControlSettings(this)
        calibrationView = CalibrationCanvasView(this)
        setContentView(calibrationView)

        // Pause click gestures during calibration so blinks don't tap random things
        wasPausedBefore = EyeControlBus.isPaused
        EyeControlBus.setPausedState(true)

        if (!EyeControlBus.isCameraTrackingRunning) {
            EyeTrackingForegroundService.start(this)
        }

        resetPointTimer()
    }

    override fun onResume() {
        super.onResume()
        EyeControlBus.register(this)
    }

    override fun onPause() {
        EyeControlBus.unregister(this)
        EyeControlBus.setPausedState(wasPausedBefore)
        super.onPause()
    }

    private fun resetPointTimer() {
        pointStartMs = SystemClock.uptimeMillis()
        samplesX.clear()
        samplesY.clear()
    }

    override fun onEyeFrame(state: EyeFrameState) {
        if (currentIndex >= targets.size) return

        val now = SystemClock.uptimeMillis()
        if (!state.faceDetected) {
            pointStartMs = now
            samplesX.clear()
            samplesY.clear()
            calibrationView.updateState(
                target = targets[currentIndex],
                stepText = "الخطوة ${currentIndex + 1} من ${targets.size}",
                subText = "وجّه وجهك نحو الكاميرا الأمامية...",
                progress = 0f
            )
            return
        }

        val elapsed = now - pointStartMs
        // Settle for first 450ms while eyes shift to the new corner, then collect samples up to 1550ms
        if (elapsed >= 450L) {
            samplesX.add(state.rawGazeX)
            samplesY.add(state.rawGazeY)
        }

        val progress = (elapsed / 1550f).coerceIn(0f, 1f)
        calibrationView.updateState(
            target = targets[currentIndex],
            stepText = "معايرة العين (${currentIndex + 1} / ${targets.size})",
            subText = targets[currentIndex].label,
            progress = progress
        )

        if (elapsed >= 1550L && samplesX.size >= 6) {
            capturedGazeX[currentIndex] = median(samplesX)
            capturedGazeY[currentIndex] = median(samplesY)
            currentIndex++
            if (currentIndex >= targets.size) {
                finishCalibration()
            } else {
                resetPointTimer()
            }
        }
    }

    private fun median(values: List<Float>): Float {
        val sorted = values.sorted()
        return sorted[sorted.size / 2]
    }

    private fun finishCalibration() {
        // Index 0: Center; 1: TL, 2: TR, 3: BL, 4: BR
        val leftMean = (capturedGazeX[1] + capturedGazeX[3]) * 0.5f
        val rightMean = (capturedGazeX[2] + capturedGazeX[4]) * 0.5f
        val topMean = (capturedGazeY[1] + capturedGazeY[2]) * 0.5f
        val bottomMean = (capturedGazeY[3] + capturedGazeY[4]) * 0.5f

        val cx = (capturedGazeX[0] * 0.5f) + ((leftMean + rightMean) * 0.25f)
        val cy = (capturedGazeY[0] * 0.5f) + ((topMean + bottomMean) * 0.25f)

        // Targets were placed at 0.14 and 0.86 (72% of full screen span -> divide half-range by 0.72)
        val halfSpanX = (abs(rightMean - leftMean) * 0.5f / 0.72f).coerceAtLeast(0.05f)
        val halfSpanY = (abs(bottomMean - topMean) * 0.5f / 0.72f).coerceAtLeast(0.04f)

        settings.saveCalibration(cx, cy, halfSpanX, halfSpanY)
        EyeControlBus.setPausedState(false)

        Toast.makeText(
            this,
            "تمت معايرة حركة البؤبؤ بنجاح!",
            Toast.LENGTH_SHORT
        ).show()
        finish()
    }

    private class CalibrationCanvasView(context: Context) : View(context) {
        private var currentTarget = TargetPoint("", 0.5f, 0.5f)
        private var stepLabel = "معايرة العين"
        private var instruction = "انظر إلى النقطة المضيئة"
        private var progress = 0f

        private val dp = resources.displayMetrics.density
        private val arcRect = RectF()

        private val bgPaint = Paint().apply { color = Color.parseColor("#020617") }
        private val outerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3f * dp
            color = Color.parseColor("#38BDF8")
        }
        private val progPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeWidth = 5f * dp
            color = Color.parseColor("#00E676")
        }
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#FFEA00")
        }
        private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 18f * dp
            textAlign = Paint.Align.CENTER
            isFakeBoldText = true
        }
        private val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#94A3B8")
            textSize = 14f * dp
            textAlign = Paint.Align.CENTER
        }

        fun updateState(target: TargetPoint, stepText: String, subText: String, progress: Float) {
            this.currentTarget = target
            this.stepLabel = stepText
            this.instruction = subText
            this.progress = progress
            postInvalidateOnAnimation()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            canvas.drawRect(0f, 0f, w, h, bgPaint)

            // Instructions in middle-upper or middle-lower away from center dot
            val textY = if (currentTarget.normY > 0.4f && currentTarget.normY < 0.6f) h * 0.24f else h * 0.48f
            canvas.drawText(stepLabel, w * 0.5f, textY, titlePaint)
            canvas.drawText(instruction, w * 0.5f, textY + 28f * dp, subPaint)

            val tx = currentTarget.normX * w
            val ty = currentTarget.normY * h
            val r = 24f * dp

            canvas.drawCircle(tx, ty, r, outerPaint)
            arcRect.set(tx - r, ty - r, tx + r, ty + r)
            canvas.drawArc(arcRect, -90f, 360f * progress, false, progPaint)
            canvas.drawCircle(tx, ty, 7f * dp, dotPaint)
        }
    }
}

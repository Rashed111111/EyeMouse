package com.antigravity.eyemouse.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.antigravity.eyemouse.service.EyeTrackingForegroundService
import com.antigravity.eyemouse.tracking.CalibrationSolver
import com.antigravity.eyemouse.tracking.EyeControlBus
import com.antigravity.eyemouse.tracking.EyeControlSettings
import com.antigravity.eyemouse.tracking.EyeFrameState

/**
 * Hands-free 9-Point Ridge-Polynomial Gaze Calibration Activity (EyeMouse Pro v2.0).
 *
 * Guides the user's eyes along a smooth 3x3 perimeter + center trajectory, sampling
 * roll-invariant pupil vectors and 3D head pose angles to fit an 8-term non-linear screen model.
 */
class CalibrationActivity : AppCompatActivity(), EyeControlBus.Listener {

    private data class TargetPoint(val label: String, val normX: Float, val normY: Float)

    private val targets = listOf(
        TargetPoint("1/9 • انظر إلى النقطة في المنتصف", 0.50f, 0.50f),
        TargetPoint("2/9 • انظر إلى أعلى اليسار", 0.12f, 0.11f),
        TargetPoint("3/9 • انظر إلى أعلى المنتصف", 0.50f, 0.11f),
        TargetPoint("4/9 • انظر إلى أعلى اليمين", 0.88f, 0.11f),
        TargetPoint("5/9 • انظر إلى يمين المنتصف", 0.88f, 0.50f),
        TargetPoint("6/9 • انظر إلى أسفل اليمين", 0.88f, 0.89f),
        TargetPoint("7/9 • انظر إلى أسفل المنتصف", 0.50f, 0.89f),
        TargetPoint("8/9 • انظر إلى أسفل اليسار", 0.12f, 0.89f),
        TargetPoint("9/9 • انظر إلى يسار المنتصف", 0.12f, 0.50f)
    )

    private lateinit var settings: EyeControlSettings
    private lateinit var calibrationView: CalibrationCanvasView

    private var currentIndex = 0
    private var pointStartMs = 0L

    private val bufGx = mutableListOf<Float>()
    private val bufGy = mutableListOf<Float>()
    private val bufHx = mutableListOf<Float>()
    private val bufHy = mutableListOf<Float>()

    private val collectedSamples = mutableListOf<CalibrationSolver.CalibrationSample>()
    private var wasPausedBefore = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        settings = EyeControlSettings(this)
        calibrationView = CalibrationCanvasView(this)
        setContentView(calibrationView)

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
        bufGx.clear()
        bufGy.clear()
        bufHx.clear()
        bufHy.clear()
    }

    override fun onEyeFrame(state: EyeFrameState) {
        if (currentIndex >= targets.size) return

        val now = SystemClock.uptimeMillis()
        val feat = state.features
        if (!state.faceDetected || feat == null) {
            pointStartMs = now
            bufGx.clear()
            bufGy.clear()
            bufHx.clear()
            bufHy.clear()
            calibrationView.updateState(
                target = targets[currentIndex],
                allTargets = targets,
                completedCount = currentIndex,
                title = "معايرة البؤبؤ الذكية (9 نقاط)",
                subtitle = "وجّه وجهك بوضوح نحو الكاميرا الأمامية...",
                progress = 0f
            )
            return
        }

        val elapsed = now - pointStartMs
        // Allow 420ms for eye saccade to settle on the new target, then sample up to 1420ms
        if (elapsed >= 420L) {
            bufGx.add(feat.fusedX)
            bufGy.add(feat.fusedY)
            bufHx.add(feat.headYaw)
            bufHy.add(feat.headPitch)
        }

        val progress = (elapsed / 1420f).coerceIn(0f, 1f)
        calibrationView.updateState(
            target = targets[currentIndex],
            allTargets = targets,
            completedCount = currentIndex,
            title = "المعايرة الاحترافية ثلاثية الأبعاد",
            subtitle = targets[currentIndex].label,
            progress = progress
        )

        if (elapsed >= 1420L && bufGx.size >= 6) {
            val t = targets[currentIndex]
            collectedSamples.add(
                CalibrationSolver.CalibrationSample(
                    gx = trimmedMedian(bufGx),
                    gy = trimmedMedian(bufGy),
                    hx = trimmedMedian(bufHx),
                    hy = trimmedMedian(bufHy),
                    targetScreenX = t.normX,
                    targetScreenY = t.normY
                )
            )
            currentIndex++
            if (currentIndex >= targets.size) {
                finishCalibration()
            } else {
                resetPointTimer()
            }
        }
    }

    private fun trimmedMedian(values: List<Float>): Float {
        if (values.isEmpty()) return 0f
        val sorted = values.sorted()
        if (sorted.size < 5) return sorted[sorted.size / 2]
        // Average middle 50% (interquartile mean) for ultra-clean noise rejection!
        val start = sorted.size / 4
        val end = sorted.size - start
        var sum = 0f
        for (i in start until end) sum += sorted[i]
        return sum / (end - start).toFloat()
    }

    private fun finishCalibration() {
        val ok = EyeControlBus.calibrationSolver.fitFromSamples(collectedSamples)
        if (ok) {
            settings.serializedCalibration = EyeControlBus.calibrationSolver.serialize()
            EyeControlBus.requestReloadCalibration()
            Toast.makeText(
                this,
                "✅ اكتملت المعايرة التساعية فائقة الدقة بنجاح!",
                Toast.LENGTH_LONG
            ).show()
        } else {
            Toast.makeText(
                this,
                "تعذر إتمام الحساب — حاول مجدداً في إضاءة جيدة",
                Toast.LENGTH_SHORT
            ).show()
        }
        EyeControlBus.setPausedState(false)
        finish()
    }

    private class CalibrationCanvasView(context: Context) : View(context) {
        private var currentTarget = TargetPoint("", 0.5f, 0.5f)
        private var allTargets: List<TargetPoint> = emptyList()
        private var completedCount = 0
        private var title = "معايرة العين"
        private var subtitle = "انظر إلى النقطة المضيئة"
        private var progress = 0f

        private val dp = resources.displayMetrics.density
        private val arcRect = RectF()

        private val bgPaint = Paint().apply { color = Color.parseColor("#020617") }
        private val ghostDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.argb(55, 148, 163, 184)
        }
        private val doneDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.argb(130, 0, 230, 118)
        }
        private val outerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.8f * dp
            color = Color.parseColor("#38BDF8")
        }
        private val progPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeWidth = 5.5f * dp
            color = Color.parseColor("#00E676")
        }
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#FFEA00")
        }
        private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 17f * dp
            textAlign = Paint.Align.CENTER
            isFakeBoldText = true
        }
        private val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#38BDF8")
            textSize = 13.5f * dp
            textAlign = Paint.Align.CENTER
        }

        fun updateState(
            target: TargetPoint,
            allTargets: List<TargetPoint>,
            completedCount: Int,
            title: String,
            subtitle: String,
            progress: Float
        ) {
            this.currentTarget = target
            this.allTargets = allTargets
            this.completedCount = completedCount
            this.title = title
            this.subtitle = subtitle
            this.progress = progress
            postInvalidateOnAnimation()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            canvas.drawRect(0f, 0f, w, h, bgPaint)

            // Draw faint preview of all 9 grid points and green check dots for finished ones
            for (i in allTargets.indices) {
                if (i == completedCount) continue
                val pt = allTargets[i]
                val p = if (i < completedCount) doneDotPaint else ghostDotPaint
                canvas.drawCircle(pt.normX * w, pt.normY * h, 5f * dp, p)
            }

            // Place instruction text away from whichever row is currently active
            val textY = if (currentTarget.normY in 0.32f..0.68f) h * 0.27f else h * 0.48f
            canvas.drawText(title, w * 0.5f, textY, titlePaint)
            canvas.drawText(subtitle, w * 0.5f, textY + 25f * dp, subPaint)

            val tx = currentTarget.normX * w
            val ty = currentTarget.normY * h
            // Shrink target ring slightly as progress completes to pull user's fovea dead-center!
            val dynamicRadius = (26f - 8f * progress) * dp

            canvas.drawCircle(tx, ty, dynamicRadius, outerPaint)
            arcRect.set(tx - dynamicRadius, ty - dynamicRadius, tx + dynamicRadius, ty + dynamicRadius)
            canvas.drawArc(arcRect, -90f, 360f * progress, false, progPaint)
            canvas.drawCircle(tx, ty, 6.5f * dp, dotPaint)
        }
    }
}

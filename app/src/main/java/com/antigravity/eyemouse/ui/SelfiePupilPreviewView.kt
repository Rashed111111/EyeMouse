package com.antigravity.eyemouse.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import com.antigravity.eyemouse.tracking.EyeFrameState
import kotlin.math.min

/**
 * Live selfie preview widget inside MainActivity that renders the mirrored front-camera feed
 * and draws real-time neon targeting reticles locked onto both detected pupils.
 */
class SelfiePupilPreviewView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private var frameBitmap: Bitmap? = null
    private var lastState: EyeFrameState? = null
    private val destRect = RectF()
    private val density = resources.displayMetrics.density

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#0F172A")
        style = Paint.Style.FILL
    }

    private val pupilRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#00E676")
        style = Paint.Style.STROKE
        strokeWidth = 2.2f * density
    }

    private val pupilDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#00E5FF")
        style = Paint.Style.FILL
    }

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#94A3B8")
        textSize = 13f * density
        textAlign = Paint.Align.CENTER
    }

    fun updateFrame(bitmap: Bitmap?, state: EyeFrameState?) {
        if (bitmap != null) {
            frameBitmap = bitmap
        }
        lastState = state
        postInvalidateOnAnimation()
    }

    fun clearPreview() {
        frameBitmap = null
        lastState = null
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        canvas.drawRoundRect(0f, 0f, w, h, 16f * density, 16f * density, bgPaint)

        val bmp = frameBitmap
        if (bmp == null || bmp.isRecycled) {
            canvas.drawText(
                "اضغط «تشغيل ماوس العين» لفتح الكاميرا وتتبع البؤبؤ",
                w * 0.5f,
                h * 0.52f,
                textPaint
            )
            return
        }

        // Center-crop / fit scaling preserving aspect ratio
        val scale = min(w / bmp.width.toFloat(), h / bmp.height.toFloat())
        val drawW = bmp.width * scale
        val drawH = bmp.height * scale
        val left = (w - drawW) * 0.5f
        val top = (h - drawH) * 0.5f
        destRect.set(left, top, left + drawW, top + drawH)

        canvas.drawBitmap(bmp, null, destRect, null)

        val st = lastState
        if (st != null && st.faceDetected) {
            drawPupilReticle(canvas, left + st.pupil1X * drawW, top + st.pupil1Y * drawH)
            drawPupilReticle(canvas, left + st.pupil2X * drawW, top + st.pupil2Y * drawH)
        }
    }

    private fun drawPupilReticle(canvas: Canvas, x: Float, y: Float) {
        val r = 9f * density
        canvas.drawCircle(x, y, r, pupilRingPaint)
        canvas.drawCircle(x, y, 2.5f * density, pupilDotPaint)
        canvas.drawLine(x - r * 1.4f, y, x - r * 0.6f, y, pupilRingPaint)
        canvas.drawLine(x + r * 0.6f, y, x + r * 1.4f, y, pupilRingPaint)
        canvas.drawLine(x, y - r * 1.4f, x, y - r * 0.6f, pupilRingPaint)
        canvas.drawLine(x, y + r * 0.6f, x, y + r * 1.4f, pupilRingPaint)
    }
}

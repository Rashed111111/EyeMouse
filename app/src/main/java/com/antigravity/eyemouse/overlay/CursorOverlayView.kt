package com.antigravity.eyemouse.overlay

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View
import android.view.animation.DecelerateInterpolator

/**
 * Full-screen transparent overlay view that renders the eye-controlled mouse pointer,
 * live blink/click progress ring, and click ripple feedback at exact physical screen coordinates.
 */
class CursorOverlayView(context: Context) : View(context) {

    private var absScreenX: Float = 540f
    private var absScreenY: Float = 1230f
    private var faceDetected: Boolean = false
    private var paused: Boolean = false
    private var clickProgress: Float = 0f

    // Click ripple animation state
    private var rippleX: Float = 0f
    private var rippleY: Float = 0f
    private var rippleFraction: Float = 1f
    private var rippleIsLongPress: Boolean = false
    private var rippleAnimator: ValueAnimator? = null

    private val viewLoc = IntArray(2)
    private val density = resources.displayMetrics.density

    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4.5f * density
        color = Color.argb(190, 0, 0, 0)
    }

    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.6f * density
        color = Color.parseColor("#00E5FF")
    }

    private val pointerFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }

    private val pointerStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.8f * density
        color = Color.parseColor("#0F172A")
    }

    private val centerDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#00E676")
    }

    private val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 4f * density
        color = Color.parseColor("#FFEA00")
    }

    private val ripplePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3.5f * density
    }

    private val arcRect = RectF()
    private val arrowPath = Path()

    fun updateCursor(
        screenX: Float,
        screenY: Float,
        isFaceDetected: Boolean,
        isPaused: Boolean,
        progress: Float
    ) {
        absScreenX = screenX
        absScreenY = screenY
        faceDetected = isFaceDetected
        paused = isPaused
        clickProgress = progress.coerceIn(0f, 1f)
        postInvalidateOnAnimation()
    }

    fun triggerClickRipple(screenX: Float, screenY: Float, isLongPress: Boolean) {
        rippleX = screenX
        rippleY = screenY
        rippleIsLongPress = isLongPress
        rippleAnimator?.cancel()
        rippleAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = if (isLongPress) 520L else 360L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                rippleFraction = anim.animatedValue as Float
                postInvalidateOnAnimation()
            }
            start()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        getLocationOnScreen(viewLoc)

        val cx = absScreenX - viewLoc[0]
        val cy = absScreenY - viewLoc[1]

        // 1. Draw click ripple if active
        if (rippleFraction < 1f) {
            val rx = rippleX - viewLoc[0]
            val ry = rippleY - viewLoc[1]
            val maxR = (if (rippleIsLongPress) 48f else 34f) * density
            val radius = (8f * density) + maxR * rippleFraction
            val alpha = ((1f - rippleFraction) * 240).toInt().coerceIn(0, 255)
            ripplePaint.color = if (rippleIsLongPress) {
                Color.argb(alpha, 255, 145, 0)
            } else {
                Color.argb(alpha, 0, 230, 118)
            }
            canvas.drawCircle(rx, ry, radius, ripplePaint)
        }

        // 2. Color coding based on tracking status
        val activeColor = when {
            paused -> Color.parseColor("#FFB300")       // Amber when paused
            !faceDetected -> Color.parseColor("#FF5252") // Red when face out of view
            else -> Color.parseColor("#00E5FF")          // Cyan when actively tracking pupil
        }
        ringPaint.color = activeColor
        centerDotPaint.color = if (faceDetected && !paused) {
            Color.parseColor("#00E676")
        } else {
            activeColor
        }

        val ringRadius = 15f * density

        // Outer target halo + dark contrast shadow
        canvas.drawCircle(cx, cy, ringRadius, shadowPaint)
        canvas.drawCircle(cx, cy, ringRadius, ringPaint)

        // Blink / Dwell progress arc
        if (clickProgress > 0.05f && !paused) {
            val progR = ringRadius + 5f * density
            arcRect.set(cx - progR, cy - progR, cx + progR, cy + progR)
            canvas.drawArc(arcRect, -90f, 360f * clickProgress, false, progressPaint)
        }

        // Crisp mouse pointer arrow whose tip sits exactly at (cx, cy)
        val s = density
        arrowPath.reset()
        arrowPath.moveTo(cx, cy)
        arrowPath.lineTo(cx, cy + 20f * s)
        arrowPath.lineTo(cx + 5.5f * s, cy + 15.2f * s)
        arrowPath.lineTo(cx + 9.5f * s, cy + 23f * s)
        arrowPath.lineTo(cx + 12.8f * s, cy + 21.3f * s)
        arrowPath.lineTo(cx + 8.8f * s, cy + 13.8f * s)
        arrowPath.lineTo(cx + 15f * s, cy + 13.8f * s)
        arrowPath.close()

        canvas.drawPath(arrowPath, pointerFillPaint)
        canvas.drawPath(arrowPath, pointerStrokePaint)

        // Exact hotspot dot at tip
        canvas.drawCircle(cx, cy, 3.2f * density, centerDotPaint)
    }
}

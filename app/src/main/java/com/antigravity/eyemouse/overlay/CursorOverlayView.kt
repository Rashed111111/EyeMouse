package com.antigravity.eyemouse.overlay

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.view.Choreographer
import android.view.View
import android.view.animation.DecelerateInterpolator
import kotlin.math.hypot

/**
 * 120Hz Choreographer-interpolated Eye Mouse Overlay View:
 * - Renders silky-smooth spring-interpolated pointer arrow + precision hotspot
 * - Renders animated glowing Smart-Snap target highlight around magnetically captured UI buttons
 * - Renders 2-Stage Precision Fine-Aim Reticle (2.8x fine movement zone) when Precision Mode is active
 * - Renders blink/dwell/wake progress arc and click ripple animations
 */
class CursorOverlayView(context: Context) : View(context), Choreographer.FrameCallback {

    private var targetScreenX: Float = 540f
    private var targetScreenY: Float = 1230f
    private var displayScreenX: Float = 540f
    private var displayScreenY: Float = 1230f
    private var cursorInitialized = false
    private var animLoopRunning = false

    private var faceDetected: Boolean = false
    private var paused: Boolean = false
    private var clickProgress: Float = 0f

    // Smart Snap button highlight interpolation
    private var targetSnapRect: RectF? = null
    private val displaySnapRect = RectF()
    private var hasDisplaySnap = false

    // 2-Stage Precision Fine-Aim Zone
    private var fineAimActive = false
    private var fineAimAnchorX = 0f
    private var fineAimAnchorY = 0f

    // Edge auto-scroll visual indicator (-1 = top, 0 = none, +1 = bottom)
    private var edgeScrollZone = 0
    private var edgeScrollProgress = 0f

    // Click ripple animation state
    private var rippleX: Float = 0f
    private var rippleY: Float = 0f
    private var rippleFraction: Float = 1f
    private var rippleColor: Int = Color.parseColor("#00E676")
    private var rippleAnimator: ValueAnimator? = null

    private val viewLoc = IntArray(2)
    private val density = resources.displayMetrics.density

    private val snapGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 5.5f * density
        color = Color.argb(85, 0, 229, 255)
    }

    private val snapBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.2f * density
        color = Color.parseColor("#00E676")
    }

    private val snapFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(26, 0, 230, 118)
    }

    private val fineZonePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
        color = Color.argb(200, 250, 204, 21)
        pathEffect = DashPathEffect(floatArrayOf(8f * density, 6f * density), 0f)
    }

    private val fineZoneFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(28, 15, 23, 42)
    }

    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4.5f * density
        color = Color.argb(190, 0, 0, 0)
    }

    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * density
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
        strokeWidth = 4.2f * density
        color = Color.parseColor("#FFEA00")
    }

    private val ripplePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3.5f * density
    }

    private val edgeZonePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(70, 56, 189, 248)
    }

    private val arcRect = RectF()
    private val localSnapRect = RectF()
    private val arrowPath = Path()

    fun updateCursor(
        screenX: Float,
        screenY: Float,
        snappedBounds: Rect?,
        isFaceDetected: Boolean,
        isPaused: Boolean,
        progress: Float,
        isFineAim: Boolean = false,
        fineAnchorX: Float = 0f,
        fineAnchorY: Float = 0f,
        edgeZone: Int = 0,
        edgeProgress: Float = 0f
    ) {
        targetScreenX = screenX
        targetScreenY = screenY
        if (!cursorInitialized) {
            displayScreenX = screenX
            displayScreenY = screenY
            cursorInitialized = true
        }

        targetSnapRect = if (snappedBounds != null) {
            RectF(
                snappedBounds.left.toFloat(),
                snappedBounds.top.toFloat(),
                snappedBounds.right.toFloat(),
                snappedBounds.bottom.toFloat()
            )
        } else {
            hasDisplaySnap = false
            null
        }

        faceDetected = isFaceDetected
        paused = isPaused
        clickProgress = progress.coerceIn(0f, 1f)
        fineAimActive = isFineAim
        fineAimAnchorX = fineAnchorX
        fineAimAnchorY = fineAnchorY
        edgeScrollZone = edgeZone
        edgeScrollProgress = edgeProgress.coerceIn(0f, 1f)

        ensureAnimLoop()
    }

    private fun ensureAnimLoop() {
        if (!animLoopRunning && isAttachedToWindow) {
            animLoopRunning = true
            Choreographer.getInstance().postFrameCallback(this)
        } else {
            postInvalidateOnAnimation()
        }
    }

    override fun onDetachedFromWindow() {
        animLoopRunning = false
        Choreographer.getInstance().removeFrameCallback(this)
        super.onDetachedFromWindow()
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (!isAttachedToWindow) {
            animLoopRunning = false
            return
        }

        // 120Hz smooth spring follow toward 30fps camera target
        val lerp = 0.42f
        displayScreenX += (targetScreenX - displayScreenX) * lerp
        displayScreenY += (targetScreenY - displayScreenY) * lerp

        val snapTarget = targetSnapRect
        if (snapTarget != null) {
            if (!hasDisplaySnap) {
                displaySnapRect.set(snapTarget)
                hasDisplaySnap = true
            } else {
                val sl = 0.45f
                displaySnapRect.left += (snapTarget.left - displaySnapRect.left) * sl
                displaySnapRect.top += (snapTarget.top - displaySnapRect.top) * sl
                displaySnapRect.right += (snapTarget.right - displaySnapRect.right) * sl
                displaySnapRect.bottom += (snapTarget.bottom - displaySnapRect.bottom) * sl
            }
        }

        invalidate()

        val dist = hypot(targetScreenX - displayScreenX, targetScreenY - displayScreenY)
        if (dist > 0.35f || snapTarget != null || clickProgress > 0.01f) {
            Choreographer.getInstance().postFrameCallback(this)
        } else {
            displayScreenX = targetScreenX
            displayScreenY = targetScreenY
            animLoopRunning = false
        }
    }

    fun triggerClickRipple(screenX: Float, screenY: Float, colorHex: String = "#00E676") {
        rippleX = screenX
        rippleY = screenY
        rippleColor = Color.parseColor(colorHex)
        rippleAnimator?.cancel()
        rippleAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 400L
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
        val ox = viewLoc[0].toFloat()
        val oy = viewLoc[1].toFloat()

        // 0. Draw Auto Edge-Scroll Zone Progress Bar if active
        if (edgeScrollZone != 0 && edgeScrollProgress > 0.05f) {
            val barH = 10f * density
            val barW = width * edgeScrollProgress
            val left = (width - barW) * 0.5f
            if (edgeScrollZone < 0) {
                canvas.drawRoundRect(left, 6f * density, left + barW, 6f * density + barH, barH, barH, edgeZonePaint)
            } else {
                canvas.drawRoundRect(left, height - 16f * density, left + barW, height - 16f * density + barH, barH, barH, edgeZonePaint)
            }
        }

        // 1. Draw Smart-Snap UI Button Magnetic Focus Frame
        if (hasDisplaySnap && targetSnapRect != null && !paused) {
            val pad = 3f * density
            localSnapRect.set(
                displaySnapRect.left - ox - pad,
                displaySnapRect.top - oy - pad,
                displaySnapRect.right - ox + pad,
                displaySnapRect.bottom - oy + pad
            )
            val corner = 10f * density
            canvas.drawRoundRect(localSnapRect, corner, corner, snapFillPaint)
            canvas.drawRoundRect(localSnapRect, corner, corner, snapGlowPaint)
            canvas.drawRoundRect(localSnapRect, corner, corner, snapBorderPaint)
        }

        // 2. Draw 2-Stage Precision Fine-Aim Zone if active
        if (fineAimActive && !paused) {
            val ax = fineAimAnchorX - ox
            val ay = fineAimAnchorY - oy
            val zoneR = 88f * density
            canvas.drawCircle(ax, ay, zoneR, fineZoneFillPaint)
            canvas.drawCircle(ax, ay, zoneR, fineZonePaint)
        }

        val cx = displayScreenX - ox
        val cy = displayScreenY - oy

        // 3. Draw Click Ripple
        if (rippleFraction < 1f) {
            val rx = rippleX - ox
            val ry = rippleY - oy
            val radius = (8f * density) + (38f * density) * rippleFraction
            val alpha = ((1f - rippleFraction) * 245).toInt().coerceIn(0, 255)
            ripplePaint.color = Color.argb(
                alpha,
                Color.red(rippleColor),
                Color.green(rippleColor),
                Color.blue(rippleColor)
            )
            canvas.drawCircle(rx, ry, radius, ripplePaint)
        }

        // 4. Cursor Ring & Pointer Arrow
        val activeColor = when {
            paused -> Color.parseColor("#FFB300")
            !faceDetected -> Color.parseColor("#FF5252")
            fineAimActive -> Color.parseColor("#FACC15")
            hasDisplaySnap -> Color.parseColor("#00E676")
            else -> Color.parseColor("#00E5FF")
        }
        ringPaint.color = activeColor
        centerDotPaint.color = activeColor

        val ringRadius = if (fineAimActive) 12f * density else 14.5f * density
        canvas.drawCircle(cx, cy, ringRadius, shadowPaint)
        canvas.drawCircle(cx, cy, ringRadius, ringPaint)

        // Progress arc (yellow when clicking, cyan when waking from pause)
        if (clickProgress > 0.04f) {
            progressPaint.color = if (paused) Color.parseColor("#38BDF8") else Color.parseColor("#FFEA00")
            val progR = ringRadius + 5f * density
            arcRect.set(cx - progR, cy - progR, cx + progR, cy + progR)
            canvas.drawArc(arcRect, -90f, 360f * clickProgress, false, progressPaint)
        }

        // High-contrast Mouse Pointer Arrow with exact tip at (cx, cy)
        val s = density
        arrowPath.reset()
        arrowPath.moveTo(cx, cy)
        arrowPath.lineTo(cx, cy + 19.5f * s)
        arrowPath.lineTo(cx + 5.4f * s, cy + 14.8f * s)
        arrowPath.lineTo(cx + 9.2f * s, cy + 22.5f * s)
        arrowPath.lineTo(cx + 12.5f * s, cy + 20.8f * s)
        arrowPath.lineTo(cx + 8.6f * s, cy + 13.4f * s)
        arrowPath.lineTo(cx + 14.6f * s, cy + 13.4f * s)
        arrowPath.close()

        canvas.drawPath(arrowPath, pointerFillPaint)
        canvas.drawPath(arrowPath, pointerStrokePaint)
        canvas.drawCircle(cx, cy, 3.0f * density, centerDotPaint)
    }
}

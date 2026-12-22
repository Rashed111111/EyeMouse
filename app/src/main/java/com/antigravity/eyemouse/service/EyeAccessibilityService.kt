package com.antigravity.eyemouse.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.LinearLayout
import android.widget.TextView
import com.antigravity.eyemouse.overlay.CursorOverlayView
import com.antigravity.eyemouse.tracking.ClickAction
import com.antigravity.eyemouse.tracking.EyeControlBus
import com.antigravity.eyemouse.tracking.EyeFrameState
import kotlin.math.abs

/**
 * Trusted Android AccessibilityService that:
 * 1) Renders the system-wide Eye Mouse cursor using TYPE_ACCESSIBILITY_OVERLAY (exempt from Android 12-14 touch occlusion blocking)
 * 2) Renders a compact draggable floating control bar (Recenter, Scroll Up/Down, Back, Pause, Stop) that responds to both eye-blinks and touch
 * 3) Dispatches real screen taps, long-presses, and scroll swipes via dispatchGesture().
 */
class EyeAccessibilityService : AccessibilityService(), EyeControlBus.Listener {

    private var windowManager: WindowManager? = null
    private var cursorView: CursorOverlayView? = null
    private var controlPill: LinearLayout? = null
    private var pauseBtnView: TextView? = null

    private data class PillActionButton(val view: View, val action: () -> Unit)
    private val pillButtons = mutableListOf<PillActionButton>()

    private var screenWidthPx: Int = 1080
    private var screenHeightPx: Int = 2460
    private var lastCursorX: Float = 540f
    private var lastCursorY: Float = 1230f

    override fun onServiceConnected() {
        super.onServiceConnected()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        refreshScreenDimensions()
        EyeControlBus.isAccessibilityConnected = true
        EyeControlBus.register(this)

        if (EyeControlBus.isCameraTrackingRunning) {
            showOverlays()
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Not inspecting screen text for privacy; only providing eye cursor & gesture dispatch.
    }

    override fun onInterrupt() {
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        refreshScreenDimensions()
    }

    override fun onDestroy() {
        EyeControlBus.isAccessibilityConnected = false
        EyeControlBus.unregister(this)
        hideOverlays()
        super.onDestroy()
    }

    override fun onServiceStatusChanged(cameraRunning: Boolean, paused: Boolean) {
        if (cameraRunning) {
            showOverlays()
            updatePauseLabel(paused)
        } else {
            hideOverlays()
        }
    }

    override fun onEyeFrame(state: EyeFrameState) {
        val cv = cursorView ?: return
        refreshScreenDimensions()

        val sx = (state.normX * screenWidthPx).coerceIn(4f, (screenWidthPx - 4).toFloat())
        val sy = (state.normY * screenHeightPx).coerceIn(4f, (screenHeightPx - 4).toFloat())
        lastCursorX = sx
        lastCursorY = sy

        cv.updateCursor(
            screenX = sx,
            screenY = sy,
            isFaceDetected = state.faceDetected,
            isPaused = EyeControlBus.isPaused,
            progress = state.clickProgress
        )
    }

    override fun onClickTriggered(normX: Float, normY: Float, action: ClickAction) {
        refreshScreenDimensions()
        val sx = (normX * screenWidthPx).coerceIn(6f, (screenWidthPx - 6).toFloat())
        val sy = (normY * screenHeightPx).coerceIn(6f, (screenHeightPx - 6).toFloat())

        cursorView?.triggerClickRipple(sx, sy, action == ClickAction.LONG_PRESS)

        // Check if user looked at one of our floating quick-action buttons and blinked!
        val hitRect = Rect()
        val loc = IntArray(2)
        for (btn in pillButtons) {
            if (btn.view.isShown) {
                btn.view.getLocationOnScreen(loc)
                hitRect.set(loc[0], loc[1], loc[0] + btn.view.width, loc[1] + btn.view.height)
                if (hitRect.contains(sx.toInt(), sy.toInt())) {
                    btn.action.invoke()
                    return
                }
            }
        }

        // Dispatch real OS touch / long-press at exact pupil cursor hotspot
        val durationMs = if (action == ClickAction.LONG_PRESS) 620L else 55L
        dispatchTapAt(sx, sy, durationMs)
    }

    private fun dispatchTapAt(x: Float, y: Float, durationMs: Long) {
        val path = Path().apply {
            moveTo(x, y)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        val gesture = GestureDescription.Builder()
            .addStroke(stroke)
            .build()
        dispatchGesture(gesture, null, null)
    }

    private fun dispatchVerticalScroll(scrollDownContent: Boolean) {
        refreshScreenDimensions()
        val centerX = screenWidthPx * 0.5f
        val startY = if (scrollDownContent) screenHeightPx * 0.72f else screenHeightPx * 0.30f
        val endY = if (scrollDownContent) screenHeightPx * 0.28f else screenHeightPx * 0.74f

        val path = Path().apply {
            moveTo(centerX, startY)
            lineTo(centerX, endY)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 280L)
        val gesture = GestureDescription.Builder()
            .addStroke(stroke)
            .build()
        dispatchGesture(gesture, null, null)
    }

    private fun showOverlays() {
        val wm = windowManager ?: return
        if (cursorView == null) {
            val cv = CursorOverlayView(this)
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
            try {
                wm.addView(cv, lp)
                cursorView = cv
            } catch (_: Exception) {
            }
        }

        if (controlPill == null) {
            createFloatingControlPill(wm)
        }
    }

    private fun createFloatingControlPill(wm: WindowManager) {
        pillButtons.clear()
        val dp = resources.displayMetrics.density

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            val pad = (6 * dp).toInt()
            setPadding(pad, pad, pad, pad)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 18f * dp
                setColor(Color.argb(215, 15, 23, 42))
                setStroke((1.2f * dp).toInt(), Color.argb(140, 56, 189, 248))
            }
        }

        val pillLp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = (8 * dp).toInt()
            y = (screenHeightPx * 0.28f).toInt()
        }

        // Drag handle at top of floating pill
        val dragHandle = TextView(this).apply {
            text = "⠿"
            setTextColor(Color.argb(180, 148, 163, 184))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            gravity = Gravity.CENTER
            setPadding(0, (2 * dp).toInt(), 0, (4 * dp).toInt())
        }
        enableDrag(dragHandle, container, pillLp, wm)
        container.addView(dragHandle)

        fun addPillButton(label: String, textColorHex: String = "#F8FAFC", onClick: () -> Unit): TextView {
            val btn = TextView(this).apply {
                text = label
                setTextColor(Color.parseColor(textColorHex))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                gravity = Gravity.CENTER
                val hPad = (8 * dp).toInt()
                val vPad = (7 * dp).toInt()
                setPadding(hPad, vPad, hPad, vPad)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 10f * dp
                    setColor(Color.argb(160, 30, 41, 59))
                }
                setOnClickListener { onClick() }
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (4 * dp).toInt()
            }
            container.addView(btn, lp)
            pillButtons.add(PillActionButton(btn, onClick))
            return btn
        }

        addPillButton("توسيط", "#38BDF8") {
            EyeControlBus.requestRecenter()
        }
        addPillButton("▲ أعلى") {
            dispatchVerticalScroll(scrollDownContent = false)
        }
        addPillButton("▼ أسفل") {
            dispatchVerticalScroll(scrollDownContent = true)
        }
        addPillButton("رجوع") {
            performGlobalAction(GLOBAL_ACTION_BACK)
        }
        pauseBtnView = addPillButton(
            if (EyeControlBus.isPaused) "تشغيل" else "مؤقت",
            "#FBBF24"
        ) {
            val nowPaused = EyeControlBus.togglePause()
            updatePauseLabel(nowPaused)
        }
        addPillButton("إيقاف ✕", "#F87171") {
            EyeTrackingForegroundService.stop(this)
        }

        try {
            wm.addView(container, pillLp)
            controlPill = container
        } catch (_: Exception) {
        }
    }

    private fun enableDrag(
        handle: View,
        container: View,
        lp: WindowManager.LayoutParams,
        wm: WindowManager
    ) {
        var initialX = 0
        var initialY = 0
        var touchX = 0f
        var touchY = 0f
        var dragging = false

        handle.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = lp.x
                    initialY = lp.y
                    touchX = event.rawX
                    touchY = event.rawY
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchX).toInt()
                    val dy = (event.rawY - touchY).toInt()
                    if (abs(dx) > 6 || abs(dy) > 6) dragging = true
                    if (dragging) {
                        // Gravity.END inverts X direction
                        lp.x = (initialX - dx).coerceAtLeast(0)
                        lp.y = (initialY + dy).coerceIn(40, screenHeightPx - 200)
                        try {
                            wm.updateViewLayout(container, lp)
                        } catch (_: Exception) {
                        }
                    }
                    true
                }
                else -> dragging
            }
        }
    }

    private fun updatePauseLabel(paused: Boolean) {
        pauseBtnView?.text = if (paused) "تشغيل" else "مؤقت"
    }

    private fun hideOverlays() {
        val wm = windowManager
        cursorView?.let {
            try {
                wm?.removeView(it)
            } catch (_: Exception) {
            }
        }
        cursorView = null

        controlPill?.let {
            try {
                wm?.removeView(it)
            } catch (_: Exception) {
            }
        }
        controlPill = null
        pauseBtnView = null
        pillButtons.clear()
    }

    @Suppress("DEPRECATION")
    private fun refreshScreenDimensions() {
        val wm = windowManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.maximumWindowMetrics.bounds
            screenWidthPx = bounds.width().coerceAtLeast(360)
            screenHeightPx = bounds.height().coerceAtLeast(640)
        } else {
            val dm = DisplayMetrics()
            wm.defaultDisplay.getRealMetrics(dm)
            screenWidthPx = dm.widthPixels.coerceAtLeast(360)
            screenHeightPx = dm.heightPixels.coerceAtLeast(640)
        }
    }
}

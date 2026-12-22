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
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.antigravity.eyemouse.overlay.CursorOverlayView
import com.antigravity.eyemouse.overlay.SmartSnapEngine
import com.antigravity.eyemouse.tracking.ClickAction
import com.antigravity.eyemouse.tracking.EyeControlBus
import com.antigravity.eyemouse.tracking.EyeControlSettings
import com.antigravity.eyemouse.tracking.EyeFrameState
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Pro Assistive AccessibilityService (EyeMouse Pro v2.0):
 * - Integrates SmartSnapEngine (iOS 18-style UI button magnetism with glowing focus frame)
 * - Integrates 2-Stage Precision Fine-Aim Mode (2.8x fine zoom targeting for tiny web links/keys)
 * - Integrates Auto Edge-Scroll Zones (hands-free scrolling when looking at top/bottom edge)
 * - Integrates Online Drift Self-Correction on confirmed UI button clicks
 * - Expandable Assistive Command Dock: Single Tap, Double Tap, Long Press, 4-Way Swipes,
 *   Home, Back, Recents, Notifications, Smart-Snap toggle, Precision Aim toggle, Read/Sleep Mode.
 */
class EyeAccessibilityService : AccessibilityService(), EyeControlBus.Listener {

    private var windowManager: WindowManager? = null
    private var cursorView: CursorOverlayView? = null
    private var controlDock: LinearLayout? = null
    private var expandedPanel: GridLayout? = null
    private var isDockExpanded = false

    private var pauseBtnView: TextView? = null
    private var snapBtnView: TextView? = null
    private var fineAimBtnView: TextView? = null
    private var nextActionBtnView: TextView? = null

    private lateinit var settings: EyeControlSettings
    private val smartSnapEngine = SmartSnapEngine()

    private data class DockActionButton(val view: View, val action: () -> Unit)
    private val dockButtons = mutableListOf<DockActionButton>()

    private var screenWidthPx: Int = 1080
    private var screenHeightPx: Int = 2460

    // Effective cursor position (after Smart-Snap or 2-Stage Precision Fine-Aim)
    private var effectiveScreenX: Float = 540f
    private var effectiveScreenY: Float = 1230f
    private var rawPredictedNormX: Float = 0.5f
    private var rawPredictedNormY: Float = 0.5f
    private var currentSnappedRect: Rect? = null
    private var currentIsConfirmedButtonCenter: Boolean = false

    // 2-Stage Precision Fine-Aim state
    private var fineAimStageActive = false
    private var fineAnchorScreenX = 0f
    private var fineAnchorScreenY = 0f
    private var fineOriginRawX = 0f
    private var fineOriginRawY = 0f

    // Auto Edge-Scroll state
    private var edgeZoneEnterMs = 0L
    private var activeEdgeZone = 0
    private var lastAutoScrollMs = 0L

    // Armed one-shot special click override (e.g. Double Tap or Long Press selected from Dock)
    private var armedOneShotAction: ClickAction? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        settings = EyeControlSettings(this)
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        refreshScreenDimensions()
        EyeControlBus.isAccessibilityConnected = true
        EyeControlBus.register(this)

        if (EyeControlBus.isCameraTrackingRunning) {
            showOverlays()
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Invalidate Smart-Snap geometry cache whenever window state/content changes or scrolls
        if (event != null) {
            smartSnapEngine.invalidateCache()
        }
    }

    override fun onInterrupt() {
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        refreshScreenDimensions()
        smartSnapEngine.invalidateCache()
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
            updateDockBadges()
        } else {
            hideOverlays()
        }
    }

    override fun onEyeFrame(state: EyeFrameState) {
        val cv = cursorView ?: return
        refreshScreenDimensions()

        val density = resources.displayMetrics.density
        rawPredictedNormX = state.normX
        rawPredictedNormY = state.normY

        val rawSx = (state.normX * screenWidthPx).coerceIn(4f, (screenWidthPx - 4).toFloat())
        val rawSy = (state.normY * screenHeightPx).coerceIn(4f, (screenHeightPx - 4).toFloat())

        // First check if gaze is hovering near our own Assistive Dock buttons (give them magnetic priority!)
        val dockHit = findMagneticDockButton(rawSx, rawSy, 28f * density)

        var snappedBounds: Rect? = null
        var confirmedButtonCenter = false
        val finalX: Float
        val finalY: Float

        if (dockHit != null && !EyeControlBus.isPaused) {
            snappedBounds = dockHit
            finalX = dockHit.exactCenterX()
            finalY = dockHit.exactCenterY()
            confirmedButtonCenter = false
        } else if (fineAimStageActive && !EyeControlBus.isPaused) {
            // Stage 2 of Precision Fine-Aim: 2.8x finer precision around anchor!
            val dx = (rawSx - fineOriginRawX) * 0.35f
            val dy = (rawSy - fineOriginRawY) * 0.35f
            val maxR = 115f * density
            if (hypot(dx, dy) > maxR * 1.45f) {
                // Looked far away -> cancel fine-aim lock naturally
                fineAimStageActive = false
                finalX = rawSx
                finalY = rawSy
            } else {
                finalX = (fineAnchorScreenX + dx).coerceIn(4f, (screenWidthPx - 4).toFloat())
                finalY = (fineAnchorScreenY + dy).coerceIn(4f, (screenHeightPx - 4).toFloat())
            }
        } else if (settings.smartSnapEnabled && !EyeControlBus.isPaused) {
            smartSnapEngine.maybeRefreshTargets(rootInActiveWindow, screenWidthPx, screenHeightPx)
            val radiusPx = settings.smartSnapRadiusDp * density
            val eval = smartSnapEngine.evaluate(rawSx, rawSy, radiusPx, density)
            finalX = eval.effectiveX
            finalY = eval.effectiveY
            snappedBounds = eval.snappedRect
            confirmedButtonCenter = eval.isConfirmedButtonCenter
        } else {
            finalX = rawSx
            finalY = rawSy
        }

        effectiveScreenX = finalX
        effectiveScreenY = finalY
        currentSnappedRect = snappedBounds
        currentIsConfirmedButtonCenter = confirmedButtonCenter

        // Auto Edge-Scroll Evaluation
        var edgeProgress = 0f
        if (settings.autoEdgeScrollEnabled && state.faceDetected && !EyeControlBus.isPaused && dockHit == null) {
            edgeProgress = evaluateAutoEdgeScroll(rawSy)
        } else {
            activeEdgeZone = 0
        }

        cv.updateCursor(
            screenX = finalX,
            screenY = finalY,
            snappedBounds = snappedBounds,
            isFaceDetected = state.faceDetected,
            isPaused = EyeControlBus.isPaused,
            progress = state.clickProgress,
            isFineAim = fineAimStageActive,
            fineAnchorX = fineAnchorScreenX,
            fineAnchorY = fineAnchorScreenY,
            edgeZone = activeEdgeZone,
            edgeProgress = edgeProgress
        )
    }

    private fun evaluateAutoEdgeScroll(rawSy: Float): Float {
        val now = SystemClock.uptimeMillis()
        val zone = when {
            rawSy < screenHeightPx * 0.085f -> -1 // Top edge -> scroll up
            rawSy > screenHeightPx * 0.915f -> 1  // Bottom edge -> scroll down
            else -> 0
        }
        if (zone == 0) {
            activeEdgeZone = 0
            return 0f
        }
        if (zone != activeEdgeZone) {
            activeEdgeZone = zone
            edgeZoneEnterMs = now
            return 0f
        }
        val dwell = now - edgeZoneEnterMs
        val triggerMs = 850L
        if (dwell >= triggerMs && now - lastAutoScrollMs >= 950L) {
            lastAutoScrollMs = now
            edgeZoneEnterMs = now
            dispatchVerticalScroll(scrollDownContent = (zone > 0))
            return 1f
        }
        return (dwell.toFloat() / triggerMs.toFloat()).coerceIn(0f, 1f)
    }

    override fun onClickTriggered(normX: Float, normY: Float, action: ClickAction) {
        val sx = effectiveScreenX.coerceIn(5f, (screenWidthPx - 5).toFloat())
        val sy = effectiveScreenY.coerceIn(5f, (screenHeightPx - 5).toFloat())

        // 1. Check if cursor clicked one of our Assistive Command Dock buttons
        val hitRect = Rect()
        val loc = IntArray(2)
        for (btn in dockButtons) {
            if (btn.view.isShown) {
                btn.view.getLocationOnScreen(loc)
                hitRect.set(loc[0] - 8, loc[1] - 8, loc[0] + btn.view.width + 8, loc[1] + btn.view.height + 8)
                if (hitRect.contains(sx.toInt(), sy.toInt())) {
                    cursorView?.triggerClickRipple(sx, sy, "#38BDF8")
                    btn.action.invoke()
                    return
                }
            }
        }

        // 2. If 2-Stage Precision Fine-Aim Mode is enabled and no UI button was magnetically snapped:
        if (settings.precisionZoomEnabled && !fineAimStageActive && currentSnappedRect == null &&
            action == ClickAction.SINGLE_TAP && armedOneShotAction == null
        ) {
            fineAimStageActive = true
            fineAnchorScreenX = sx
            fineAnchorScreenY = sy
            fineOriginRawX = rawPredictedNormX * screenWidthPx
            fineOriginRawY = rawPredictedNormY * screenHeightPx
            cursorView?.triggerClickRipple(sx, sy, "#FACC15")
            return
        }
        fineAimStageActive = false

        // 3. Online Drift Self-Correction when user intentionally clicks a Smart-Snapped compact button!
        val snapped = currentSnappedRect
        if (settings.autoDriftCorrection && currentIsConfirmedButtonCenter && snapped != null) {
            EyeControlBus.notifyConfirmedTargetAdaptation(
                predictedNormX = rawPredictedNormX,
                predictedNormY = rawPredictedNormY,
                actualTargetNormX = snapped.exactCenterX() / screenWidthPx.toFloat(),
                actualTargetNormY = snapped.exactCenterY() / screenHeightPx.toFloat()
            )
        }

        // 4. Resolve effective action (check one-shot armed action from Dock first)
        val effectiveAction = armedOneShotAction ?: action
        if (armedOneShotAction != null) {
            armedOneShotAction = null
            updateDockBadges()
        }

        when (effectiveAction) {
            ClickAction.SINGLE_TAP -> {
                cursorView?.triggerClickRipple(sx, sy, "#00E676")
                dispatchTapAt(sx, sy, 55L)
            }
            ClickAction.DOUBLE_TAP -> {
                cursorView?.triggerClickRipple(sx, sy, "#38BDF8")
                dispatchDoubleTapAt(sx, sy)
            }
            ClickAction.LONG_PRESS -> {
                cursorView?.triggerClickRipple(sx, sy, "#FB923C")
                dispatchTapAt(sx, sy, 640L)
            }
        }

        // Refresh UI targets shortly after click since screen likely changed
        smartSnapEngine.invalidateCache()
    }

    private fun findMagneticDockButton(rawX: Float, rawY: Float, padPx: Float): Rect? {
        val loc = IntArray(2)
        var best: Rect? = null
        var bestDist = Float.MAX_VALUE
        for (btn in dockButtons) {
            if (!btn.view.isShown || btn.view.width <= 0) continue
            btn.view.getLocationOnScreen(loc)
            val r = Rect(loc[0], loc[1], loc[0] + btn.view.width, loc[1] + btn.view.height)
            val cx = r.exactCenterX()
            val cy = r.exactCenterY()
            if (rawX >= r.left - padPx && rawX <= r.right + padPx &&
                rawY >= r.top - padPx && rawY <= r.bottom + padPx
            ) {
                val d = hypot(rawX - cx, rawY - cy)
                if (d < bestDist) {
                    bestDist = d
                    best = r
                }
            }
        }
        return best
    }

    private fun dispatchTapAt(x: Float, y: Float, durationMs: Long) {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    private fun dispatchDoubleTapAt(x: Float, y: Float) {
        val p1 = Path().apply { moveTo(x, y) }
        val p2 = Path().apply { moveTo(x, y) }
        val s1 = GestureDescription.StrokeDescription(p1, 0L, 45L)
        val s2 = GestureDescription.StrokeDescription(p2, 135L, 45L)
        val gesture = GestureDescription.Builder()
            .addStroke(s1)
            .addStroke(s2)
            .build()
        dispatchGesture(gesture, null, null)
    }

    private fun dispatchVerticalScroll(scrollDownContent: Boolean) {
        refreshScreenDimensions()
        val centerX = screenWidthPx * 0.5f
        val startY = if (scrollDownContent) screenHeightPx * 0.74f else screenHeightPx * 0.28f
        val endY = if (scrollDownContent) screenHeightPx * 0.26f else screenHeightPx * 0.76f
        val path = Path().apply {
            moveTo(centerX, startY)
            lineTo(centerX, endY)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 290L)
        dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
        smartSnapEngine.invalidateCache()
    }

    private fun dispatchHorizontalSwipe(swipeNextLeft: Boolean) {
        refreshScreenDimensions()
        val centerY = screenHeightPx * 0.5f
        val startX = if (swipeNextLeft) screenWidthPx * 0.82f else screenWidthPx * 0.18f
        val endX = if (swipeNextLeft) screenWidthPx * 0.18f else screenWidthPx * 0.82f
        val path = Path().apply {
            moveTo(startX, centerY)
            lineTo(endX, centerY)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 260L)
        dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
        smartSnapEngine.invalidateCache()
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

        if (controlDock == null) {
            createAssistiveCommandDock(wm)
        }
    }

    private fun createAssistiveCommandDock(wm: WindowManager) {
        dockButtons.clear()
        val dp = resources.displayMetrics.density

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            val pad = (7 * dp).toInt()
            setPadding(pad, pad, pad, pad)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 18f * dp
                setColor(Color.argb(228, 15, 23, 42))
                setStroke((1.3f * dp).toInt(), Color.argb(165, 56, 189, 248))
            }
        }

        val dockLp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = (6 * dp).toInt()
            y = (screenHeightPx * 0.24f).toInt()
        }

        val dragHandle = TextView(this).apply {
            text = "⠿ اسحب"
            setTextColor(Color.argb(185, 148, 163, 184))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            gravity = Gravity.CENTER
            setPadding((6 * dp).toInt(), (2 * dp).toInt(), (6 * dp).toInt(), (4 * dp).toInt())
        }
        enableDrag(dragHandle, root, dockLp, wm)
        root.addView(dragHandle)

        fun makeDockBtn(
            label: String,
            colorHex: String = "#F8FAFC",
            minWdp: Int = 62,
            onClick: () -> Unit
        ): TextView {
            val btn = TextView(this).apply {
                text = label
                setTextColor(Color.parseColor(colorHex))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                gravity = Gravity.CENTER
                minWidth = (minWdp * dp).toInt()
                val hPad = (9 * dp).toInt()
                val vPad = (8 * dp).toInt()
                setPadding(hPad, vPad, hPad, vPad)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 11f * dp
                    setColor(Color.argb(185, 30, 41, 59))
                }
                setOnClickListener { onClick() }
            }
            dockButtons.add(DockActionButton(btn, onClick))
            return btn
        }

        // Primary compact buttons (always visible)
        val menuToggleBtn = makeDockBtn("✦ أدوات", "#38BDF8") {
            isDockExpanded = !isDockExpanded
            expandedPanel?.visibility = if (isDockExpanded) View.VISIBLE else View.GONE
        }
        val mLp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = (3 * dp).toInt() }
        root.addView(menuToggleBtn, mLp)

        fun addCompact(btn: View) {
            root.addView(
                btn,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = (4 * dp).toInt() }
            )
        }

        addCompact(makeDockBtn("توسيط", "#00E676") { EyeControlBus.requestRecenter() })
        addCompact(makeDockBtn("▲ أعلى") { dispatchVerticalScroll(scrollDownContent = false) })
        addCompact(makeDockBtn("▼ أسفل") { dispatchVerticalScroll(scrollDownContent = true) })
        addCompact(makeDockBtn("رجوع") { performGlobalAction(GLOBAL_ACTION_BACK) })

        // Expandable Pro Command Grid (2 columns of large assistive buttons!)
        val grid = GridLayout(this).apply {
            columnCount = 2
            visibility = if (isDockExpanded) View.VISIBLE else View.GONE
        }
        expandedPanel = grid

        fun addGridBtn(btn: View) {
            val glp = GridLayout.LayoutParams().apply {
                width = GridLayout.LayoutParams.WRAP_CONTENT
                height = GridLayout.LayoutParams.WRAP_CONTENT
                val m = (3 * dp).toInt()
                setMargins(m, m, m, m)
            }
            grid.addView(btn, glp)
        }

        nextActionBtnView = makeDockBtn("نقرة ×2", "#38BDF8", 74) {
            armedOneShotAction = when (armedOneShotAction) {
                null -> ClickAction.DOUBLE_TAP
                ClickAction.DOUBLE_TAP -> ClickAction.LONG_PRESS
                else -> null
            }
            updateDockBadges()
        }.also { addGridBtn(it) }

        snapBtnView = makeDockBtn("مغناطيس ✓", "#00E676", 74) {
            settings.smartSnapEnabled = !settings.smartSnapEnabled
            updateDockBadges()
        }.also { addGridBtn(it) }

        fineAimBtnView = makeDockBtn("عدسة ×3", "#FACC15", 74) {
            settings.precisionZoomEnabled = !settings.precisionZoomEnabled
            fineAimStageActive = false
            updateDockBadges()
        }.also { addGridBtn(it) }

        addGridBtn(makeDockBtn("الرئيسية", "#F8FAFC", 74) {
            performGlobalAction(GLOBAL_ACTION_HOME)
        })

        addGridBtn(makeDockBtn("الأخيرة", "#F8FAFC", 74) {
            performGlobalAction(GLOBAL_ACTION_RECENTS)
        })

        addGridBtn(makeDockBtn("الإشعارات", "#F8FAFC", 74) {
            performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
        })

        addGridBtn(makeDockBtn("سحب ◄", "#F8FAFC", 74) {
            dispatchHorizontalSwipe(swipeNextLeft = true)
        })

        addGridBtn(makeDockBtn("سحب ►", "#F8FAFC", 74) {
            dispatchHorizontalSwipe(swipeNextLeft = false)
        })

        root.addView(
            grid,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (4 * dp).toInt() }
        )

        pauseBtnView = makeDockBtn("قراءة ⏸", "#FBBF24") {
            EyeControlBus.togglePause()
            updateDockBadges()
        }.also { addCompact(it) }

        addCompact(makeDockBtn("إيقاف ✕", "#F87171") {
            EyeTrackingForegroundService.stop(this)
        })

        updateDockBadges()

        try {
            wm.addView(root, dockLp)
            controlDock = root
        } catch (_: Exception) {
        }
    }

    private fun updateDockBadges() {
        pauseBtnView?.text = if (EyeControlBus.isPaused) "تشغيل ▶" else "قراءة ⏸"
        snapBtnView?.text = if (settings.smartSnapEnabled) "مغناطيس ✓" else "مغناطيس ✕"
        fineAimBtnView?.text = if (settings.precisionZoomEnabled) "عدسة ✓" else "عدسة ✕"
        nextActionBtnView?.text = when (armedOneShotAction) {
            ClickAction.DOUBLE_TAP -> "جاهز: ×2"
            ClickAction.LONG_PRESS -> "جاهز: مطول"
            else -> "نقرة ×2"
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
                        lp.x = (initialX - dx).coerceAtLeast(0)
                        lp.y = (initialY + dy).coerceIn(36, screenHeightPx - 220)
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

    private fun hideOverlays() {
        val wm = windowManager
        cursorView?.let {
            try {
                wm?.removeView(it)
            } catch (_: Exception) {
            }
        }
        cursorView = null

        controlDock?.let {
            try {
                wm?.removeView(it)
            } catch (_: Exception) {
            }
        }
        controlDock = null
        expandedPanel = null
        pauseBtnView = null
        snapBtnView = null
        fineAimBtnView = null
        nextActionBtnView = null
        dockButtons.clear()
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

package com.antigravity.eyemouse.overlay

import android.graphics.Rect
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Assistive UI Magnetism Engine ("Smart Snap" — inspired by Apple iOS 18 Eye Tracking).
 *
 * Scans visible interactive UI elements from AccessibilityNodeInfo locally in memory
 * (never reading/storing text or passwords), and magnetically pulls the eye cursor toward
 * nearby clickable buttons/icons with hysteresis so clicking small targets becomes effortless.
 */
class SmartSnapEngine {

    data class SnapTarget(
        val bounds: Rect,
        val clickX: Float,
        val clickY: Float
    )

    data class MagneticEvaluation(
        val effectiveX: Float,
        val effectiveY: Float,
        val snappedRect: Rect?,
        val isConfirmedButtonCenter: Boolean
    )

    @Volatile
    private var cachedTargets: List<Rect> = emptyList()
    private var lastHarvestMs: Long = 0L
    private var activeSnappedRect: Rect? = null

    fun invalidateCache() {
        lastHarvestMs = 0L
    }

    fun maybeRefreshTargets(
        rootNode: AccessibilityNodeInfo?,
        screenW: Int,
        screenH: Int,
        force: Boolean = false
    ) {
        val now = SystemClock.uptimeMillis()
        if (!force && now - lastHarvestMs < 240L) return
        lastHarvestMs = now

        if (rootNode == null) {
            cachedTargets = emptyList()
            return
        }

        val collected = ArrayList<Rect>(96)
        try {
            collectInteractiveNodes(rootNode, collected, screenW, screenH, depth = 0)
        } catch (_: Exception) {
        }
        cachedTargets = collected
    }

    private fun collectInteractiveNodes(
        node: AccessibilityNodeInfo,
        out: MutableList<Rect>,
        screenW: Int,
        screenH: Int,
        depth: Int
    ) {
        if (depth > 18 || out.size >= 220) return
        if (!node.isVisibleToUser) return

        val interactive = node.isClickable || node.isLongClickable || node.isCheckable || node.isEditable
        if (interactive) {
            val r = Rect()
            node.getBoundsInScreen(r)
            val w = r.width()
            val h = r.height()
            val isFullScreenBackdrop = (w > screenW * 0.92f && h > screenH * 0.50f)
            if (w >= 16 && h >= 16 && !isFullScreenBackdrop &&
                r.right > 0 && r.bottom > 0 && r.left < screenW && r.top < screenH
            ) {
                // Clamp to visible screen bounds
                r.left = r.left.coerceIn(0, screenW)
                r.top = r.top.coerceIn(0, screenH)
                r.right = r.right.coerceIn(0, screenW)
                r.bottom = r.bottom.coerceIn(0, screenH)
                if (r.width() >= 14 && r.height() >= 14) {
                    out.add(r)
                }
            }
        }

        val childCount = node.childCount
        for (i in 0 until childCount) {
            if (out.size >= 220) break
            val child = try {
                node.getChild(i)
            } catch (_: Exception) {
                null
            } ?: continue
            collectInteractiveNodes(child, out, screenW, screenH, depth + 1)
        }
    }

    fun evaluate(
        rawX: Float,
        rawY: Float,
        captureRadiusPx: Float,
        density: Float
    ): MagneticEvaluation {
        val targets = cachedTargets
        if (targets.isEmpty() || captureRadiusPx <= 1f) {
            activeSnappedRect = null
            return MagneticEvaluation(rawX, rawY, null, false)
        }

        var bestRect: Rect? = null
        var bestScore = Float.MAX_VALUE
        val prev = activeSnappedRect

        for (r in targets) {
            val distToEdge = distanceToRectEdge(rawX, rawY, r)
            val hysteresisAllowance = if (prev != null && rectsClose(prev, r)) 1.24f else 1.0f
            if (distToEdge > captureRadiusPx * hysteresisAllowance) continue

            val cx = r.exactCenterX()
            val cy = r.exactCenterY()
            val distToCenter = hypot(rawX - cx, rawY - cy)

            // Prefer tighter specific buttons over giant list containers when overlapping
            val areaPenalty = sqrt((r.width() * r.height()).toFloat()) * 0.16f
            var score = distToEdge * 1.65f + distToCenter * 0.35f + areaPenalty

            if (prev != null && rectsClose(prev, r)) {
                score *= 0.78f // Smooth hysteresis lock prevents flickering between adjacent icons
            }

            if (score < bestScore) {
                bestScore = score
                bestRect = r
            }
        }

        activeSnappedRect = bestRect
        if (bestRect == null) {
            return MagneticEvaluation(rawX, rawY, null, false)
        }

        // For compact buttons/icons/tabs, magnetize strongly onto center;
        // for very large cards/canvases (> 300dp x 160dp), highlight card but allow free interior aiming
        val maxCompactW = 310f * density
        val maxCompactH = 130f * density
        val isCompactButton = bestRect.width() <= maxCompactW && bestRect.height() <= maxCompactH

        return if (isCompactButton) {
            val cx = bestRect.exactCenterX()
            val cy = bestRect.exactCenterY()
            val pullStrength = 0.86f
            val snappedX = rawX * (1f - pullStrength) + cx * pullStrength
            val snappedY = rawY * (1f - pullStrength) + cy * pullStrength
            MagneticEvaluation(snappedX, snappedY, bestRect, isConfirmedButtonCenter = true)
        } else {
            // Keep gaze inside the large container while showing focus border
            val clampedX = rawX.coerceIn(bestRect.left + 8f, bestRect.right - 8f)
            val clampedY = rawY.coerceIn(bestRect.top + 8f, bestRect.bottom - 8f)
            MagneticEvaluation(clampedX, clampedY, bestRect, isConfirmedButtonCenter = false)
        }
    }

    private fun distanceToRectEdge(px: Float, py: Float, r: Rect): Float {
        val dx = max(max(r.left - px, 0f), px - r.right)
        val dy = max(max(r.top - py, 0f), py - r.bottom)
        return hypot(dx, dy)
    }

    private fun rectsClose(a: Rect, b: Rect): Boolean {
        return kotlin.math.abs(a.left - b.left) < 16 &&
            kotlin.math.abs(a.top - b.top) < 16 &&
            kotlin.math.abs(a.right - b.right) < 16 &&
            kotlin.math.abs(a.bottom - b.bottom) < 16
    }
}

package com.antigravity.eyemouse.tracking

import kotlin.math.PI
import kotlin.math.abs

/**
 * 1€ Filter (One-Euro Filter) for human gaze/pupil tracking:
 * Eliminates micro-jitter when fixating on small UI buttons while staying fast when shifting gaze.
 */
class OneEuroFilter(
    var minCutoff: Float = 0.85f,
    var beta: Float = 4.5f,
    private val dCutoff: Float = 1.0f
) {
    private var xPrev: Float = Float.NaN
    private var dxPrev: Float = 0f
    private var tPrevNs: Long = -1L

    fun reset() {
        xPrev = Float.NaN
        dxPrev = 0f
        tPrevNs = -1L
    }

    fun filter(x: Float, timestampNs: Long): Float {
        if (xPrev.isNaN() || tPrevNs < 0L) {
            xPrev = x
            dxPrev = 0f
            tPrevNs = timestampNs
            return x
        }

        val dt = ((timestampNs - tPrevNs).coerceAtLeast(1_000_000L)) / 1_000_000_000f
        tPrevNs = timestampNs

        val dx = (x - xPrev) / dt
        val edx = lowPass(dx, dxPrev, alpha(dt, dCutoff))
        dxPrev = edx

        val cutoff = minCutoff + beta * abs(edx)
        val filtered = lowPass(x, xPrev, alpha(dt, cutoff))
        xPrev = filtered
        return filtered
    }

    private fun alpha(dt: Float, cutoff: Float): Float {
        val tau = (1.0 / (2.0 * PI * cutoff)).toFloat()
        return 1f / (1f + tau / dt)
    }

    private fun lowPass(x: Float, prev: Float, a: Float): Float {
        return a * x + (1f - a) * prev
    }
}

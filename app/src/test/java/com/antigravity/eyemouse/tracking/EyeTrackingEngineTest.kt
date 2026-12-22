package com.antigravity.eyemouse.tracking

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class EyeTrackingEngineTest {

    @Test
    fun `9-point polynomial calibration solver fits perspective keystone distortion accurately`() {
        val solver = CalibrationSolver()

        // Simulate realistic top-camera keystone distortion + slight head-assist coupling across 9 screen points
        val grid = listOf(
            0.50f to 0.50f,
            0.12f to 0.11f,
            0.50f to 0.11f,
            0.88f to 0.11f,
            0.88f to 0.50f,
            0.88f to 0.89f,
            0.50f to 0.89f,
            0.12f to 0.89f,
            0.12f to 0.50f
        )

        val samples = grid.map { (sx, sy) ->
            // Inverse synthetic physical eye model with cross-axis keystone (sx-0.5)*(sy-0.5)
            val ux = sx - 0.5f
            val uy = sy - 0.5f
            val gx = ux * 0.36f + ux * uy * 0.06f + 0.03f
            val gy = uy * 0.28f + uy * uy * 0.04f - 0.02f
            val hx = ux * 0.15f
            val hy = uy * 0.18f
            CalibrationSolver.CalibrationSample(gx, gy, hx, hy, sx, sy)
        }

        assertTrue(solver.fitFromSamples(samples))
        assertTrue(solver.isFitted)

        // Verify round-trip serialization
        val encoded = solver.serialize()
        val restored = CalibrationSolver()
        restored.deserialize(encoded)
        assertTrue(restored.isFitted)

        // Check accuracy across all 9 calibration targets (< 3.5% max error)
        for (s in samples) {
            val feat = GazeFeatures(
                irisU = s.gx,
                irisV = s.gy,
                bsX = 0f,
                bsY = 0f,
                headYaw = s.hx,
                headPitch = s.hy,
                headRollRad = 0f,
                faceDistanceNorm = 0.16f,
                fusedX = s.gx,
                fusedY = s.gy
            )
            val (px, py) = restored.project(feat, sensitivityX = 2.2f, sensitivityY = 2.5f)
            assertTrue("X error too large: expected ${s.targetScreenX}, got $px", abs(px - s.targetScreenX) < 0.04f)
            assertTrue("Y error too large: expected ${s.targetScreenY}, got $py", abs(py - s.targetScreenY) < 0.04f)
        }
    }

    @Test
    fun `OneEuroFilter damps static tremor while tracking fast saccades`() {
        val filter = OneEuroFilter(minCutoff = 0.7f, beta = 5.0f)
        var tNs = 0L

        // Feed noisy fixation around 0.50 (+/- 0.015 jitter)
        var lastOut = 0.5f
        for (i in 0 until 20) {
            tNs += 33_333_333L
            val jitter = if (i % 2 == 0) 0.015f else -0.015f
            lastOut = filter.filter(0.50f + jitter, tNs)
        }
        assertEquals(0.50f, lastOut, 0.012f)

        // Fast saccade jump to 0.85 -> should converge rapidly within 5 frames
        for (i in 0 until 5) {
            tNs += 33_333_333L
            lastOut = filter.filter(0.85f, tNs)
        }
        assertTrue("Expected fast saccade convergence > 0.80, got $lastOut", lastOut > 0.80f)
    }
}

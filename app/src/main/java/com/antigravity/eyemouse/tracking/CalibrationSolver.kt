package com.antigravity.eyemouse.tracking

import kotlin.math.abs

/**
 * Rich multi-sensor gaze feature vector extracted per frame:
 * - Roll-invariant orthonormal pupil coordinates (irisU, irisV)
 * - CNN eye-look blendshape vectors (bsX, bsY)
 * - 3D Head Pose angles & perspective offset (headYaw, headPitch)
 * - Combined primary gaze signals (fusedX, fusedY)
 */
data class GazeFeatures(
    val irisU: Float,
    val irisV: Float,
    val bsX: Float,
    val bsY: Float,
    val headYaw: Float,
    val headPitch: Float,
    val headRollRad: Float,
    val faceDistanceNorm: Float,
    val fusedX: Float,
    val fusedY: Float
)

/**
 * 9-Point Ridge-Regularized Polynomial & Cross-Axis Interaction Gaze Mapper.
 *
 * Maps 2D/3D gaze features -> normalized screen coordinates [0..1, 0..1] using an 8-term basis:
 *   phi(g) = [1, gx, gy, hx, hy, gx * gy, gx^2, gy^2]
 *
 * Why this dramatically outperforms simple linear scaling:
 * 1. Front selfie cameras sit at the TOP edge of a tall phone held at a pitch angle, causing
 *    strong perspective keystone coupling (gx * gy) and non-linear vertical foreshortening (gy^2).
 * 2. Simultaneously fits personal pupil range AND natural head micro-movement contribution (hx, hy)
 *    with Tikhonov/Ridge regularization so it never overfits even if one calibration point is noisy.
 * 3. Supports bounded online drift self-correction whenever the user confirms a click on a snapped UI button.
 */
class CalibrationSolver {

    companion object {
        private const val DIM = 8
    }

    data class CalibrationSample(
        val gx: Float,
        val gy: Float,
        val hx: Float,
        val hy: Float,
        val targetScreenX: Float,
        val targetScreenY: Float
    )

    // Learned weights for screenX and screenY (length 8 each)
    var weightsX: FloatArray = defaultWeightsX()
        private set
    var weightsY: FloatArray = defaultWeightsY()
        private set

    // Bounded online drift correction offsets in normalized screen space [-0.12 .. +0.12]
    var driftOffsetX: Float = 0f
        private set
    var driftOffsetY: Float = 0f
        private set

    var isFitted: Boolean = false
        private set

    private fun defaultWeightsX(): FloatArray =
        // [bias=0.5, gx=2.4, gy=0, hx=0.55, hy=0, gx*gy=0, gx^2=0, gy^2=0]
        floatArrayOf(0.5f, 2.45f, 0f, 0.55f, 0f, 0f, 0f, 0f)

    private fun defaultWeightsY(): FloatArray =
        // [bias=0.5, gx=0, gy=2.9, hx=0, hy=0.65, gx*gy=0, gx^2=0, gy^2=0]
        floatArrayOf(0.5f, 0f, 2.95f, 0f, 0.65f, 0f, 0f, 0f)

    fun resetToDefault() {
        weightsX = defaultWeightsX()
        weightsY = defaultWeightsY()
        driftOffsetX = 0f
        driftOffsetY = 0f
        isFitted = false
    }

    fun recenterAt(features: GazeFeatures, sensitivityX: Float, sensitivityY: Float) {
        // Adjust bias shift so current gaze maps directly to screen center (0.5, 0.5)
        driftOffsetX = 0f
        driftOffsetY = 0f
        val current = projectRaw(features, sensitivityX, sensitivityY)
        val errX = 0.5f - current.first
        val errY = 0.5f - current.second
        weightsX[0] = (weightsX[0] + errX).coerceIn(-0.5f, 1.5f)
        weightsY[0] = (weightsY[0] + errY).coerceIn(-0.5f, 1.5f)
    }

    /**
     * Gentle online drift adaptation when user intentionally clicks a known UI element center.
     */
    fun adaptOnConfirmedTarget(
        predictedNormX: Float,
        predictedNormY: Float,
        actualTargetNormX: Float,
        actualTargetNormY: Float
    ) {
        val errX = actualTargetNormX - predictedNormX
        val errY = actualTargetNormY - predictedNormY
        // Only adapt small plausible posture drifts (< 10% of screen), ignore large jumps
        if (abs(errX) < 0.10f && abs(errY) < 0.10f) {
            driftOffsetX = (driftOffsetX + errX * 0.08f).coerceIn(-0.12f, 0.12f)
            driftOffsetY = (driftOffsetY + errY * 0.08f).coerceIn(-0.12f, 0.12f)
        }
    }

    fun project(
        features: GazeFeatures,
        sensitivityX: Float,
        sensitivityY: Float
    ): Pair<Float, Float> {
        val (rx, ry) = projectRaw(features, sensitivityX, sensitivityY)
        val finalX = (rx + driftOffsetX).coerceIn(0.005f, 0.995f)
        val finalY = (ry + driftOffsetY).coerceIn(0.005f, 0.995f)
        return Pair(finalX, finalY)
    }

    private fun projectRaw(
        features: GazeFeatures,
        sensitivityX: Float,
        sensitivityY: Float
    ): Pair<Float, Float> {
        val phi = buildBasis(features.fusedX, features.fusedY, features.headYaw, features.headPitch)
        var rawX = dot(weightsX, phi)
        var rawY = dot(weightsY, phi)

        // Apply user sensitivity gain relative to screen center (0.5, 0.5)
        val gainX = sensitivityX / 2.2f
        val gainY = sensitivityY / 2.5f
        rawX = 0.5f + (rawX - 0.5f) * gainX
        rawY = 0.5f + (rawY - 0.5f) * gainY
        return Pair(rawX, rawY)
    }

    /**
     * Fits the 8-parameter Ridge Regression model around a prior baseline so that even 5 or 9 points
     * yield a well-conditioned, smooth, monotonic screen mapping.
     *
     * Solves: (Phi^T Phi + Lambda) w = Phi^T y + Lambda w_prior
     */
    fun fitFromSamples(samples: List<CalibrationSample>): Boolean {
        if (samples.size < 5) return false

        // Estimate robust center & linear scale first as our Bayesian ridge prior!
        val minGx = samples.minOf { it.gx }
        val maxGx = samples.maxOf { it.gx }
        val minGy = samples.minOf { it.gy }
        val maxGy = samples.maxOf { it.gy }
        val midGx = (minGx + maxGx) * 0.5f
        val midGy = (minGy + maxGy) * 0.5f

        val spanTx = (samples.maxOf { it.targetScreenX } - samples.minOf { it.targetScreenX }).coerceAtLeast(0.4f)
        val spanTy = (samples.maxOf { it.targetScreenY } - samples.minOf { it.targetScreenY }).coerceAtLeast(0.4f)

        val estSlopeX = (spanTx / (maxGx - minGx).coerceAtLeast(0.08f)).coerceIn(0.8f, 8.5f)
        val estSlopeY = (spanTy / (maxGy - minGy).coerceAtLeast(0.06f)).coerceIn(0.8f, 9.5f)

        val priorX = floatArrayOf(0.5f - estSlopeX * midGx, estSlopeX, 0f, 0.45f, 0f, 0f, 0f, 0f)
        val priorY = floatArrayOf(0.5f - estSlopeY * midGy, 0f, estSlopeY, 0f, 0.55f, 0f, 0f, 0f)

        // Regularization penalties per basis term: light on bias & linear gaze, stronger on quadratic terms
        val lambdas = doubleArrayOf(0.002, 0.015, 0.015, 0.08, 0.08, 0.12, 0.18, 0.18)

        val aMatX = Array(DIM) { DoubleArray(DIM) }
        val aMatY = Array(DIM) { DoubleArray(DIM) }
        val bVecX = DoubleArray(DIM)
        val bVecY = DoubleArray(DIM)

        for (s in samples) {
            val phi = buildBasis(s.gx, s.gy, s.hx, s.hy)
            for (i in 0 until DIM) {
                val pi = phi[i].toDouble()
                bVecX[i] += pi * s.targetScreenX.toDouble()
                bVecY[i] += pi * s.targetScreenY.toDouble()
                for (j in 0 until DIM) {
                    val prod = pi * phi[j].toDouble()
                    aMatX[i][j] += prod
                    aMatY[i][j] += prod
                }
            }
        }

        for (i in 0 until DIM) {
            aMatX[i][i] += lambdas[i]
            aMatY[i][i] += lambdas[i]
            bVecX[i] += lambdas[i] * priorX[i].toDouble()
            bVecY[i] += lambdas[i] * priorY[i].toDouble()
        }

        val solvedX = solveLinearSystem(aMatX, bVecX) ?: return false
        val solvedY = solveLinearSystem(aMatY, bVecY) ?: return false

        weightsX = FloatArray(DIM) { solvedX[it].toFloat() }
        weightsY = FloatArray(DIM) { solvedY[it].toFloat() }
        driftOffsetX = 0f
        driftOffsetY = 0f
        isFitted = true
        return true
    }

    private fun buildBasis(gx: Float, gy: Float, hx: Float, hy: Float): FloatArray {
        return floatArrayOf(
            1f,
            gx,
            gy,
            hx,
            hy,
            gx * gy,
            gx * gx,
            gy * gy
        )
    }

    private fun dot(w: FloatArray, phi: FloatArray): Float {
        var sum = 0f
        for (i in 0 until DIM) {
            sum += w[i] * phi[i]
        }
        return sum
    }

    /** Gaussian elimination with partial pivoting for DIM x DIM matrix */
    private fun solveLinearSystem(a: Array<DoubleArray>, b: DoubleArray): DoubleArray? {
        val n = b.size
        val aug = Array(n) { i -> DoubleArray(n + 1) { j -> if (j < n) a[i][j] else b[i] } }

        for (col in 0 until n) {
            var pivotRow = col
            var maxVal = abs(aug[col][col])
            for (row in col + 1 until n) {
                val v = abs(aug[row][col])
                if (v > maxVal) {
                    maxVal = v
                    pivotRow = row
                }
            }
            if (maxVal < 1e-10) return null
            if (pivotRow != col) {
                val tmp = aug[col]
                aug[col] = aug[pivotRow]
                aug[pivotRow] = tmp
            }

            val pivot = aug[col][col]
            for (j in col..n) {
                aug[col][j] /= pivot
            }
            for (row in 0 until n) {
                if (row != col) {
                    val factor = aug[row][col]
                    if (abs(factor) > 1e-12) {
                        for (j in col..n) {
                            aug[row][j] -= factor * aug[col][j]
                        }
                    }
                }
            }
        }

        return DoubleArray(n) { i -> aug[i][n] }
    }

    fun serialize(): String {
        val wx = weightsX.joinToString(",")
        val wy = weightsY.joinToString(",")
        return "$isFitted|$wx|$wy"
    }

    fun deserialize(encoded: String?) {
        if (encoded.isNullOrBlank()) return
        try {
            val parts = encoded.split("|")
            if (parts.size != 3) return
            val fitted = parts[0].toBoolean()
            val wx = parts[1].split(",").map { it.toFloat() }.toFloatArray()
            val wy = parts[2].split(",").map { it.toFloat() }.toFloatArray()
            if (wx.size == DIM && wy.size == DIM) {
                weightsX = wx
                weightsY = wy
                isFitted = fitted
                driftOffsetX = 0f
                driftOffsetY = 0f
            }
        } catch (_: Exception) {
        }
    }
}

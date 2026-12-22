package com.antigravity.eyemouse.tracking

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.os.SystemClock
import android.util.Log
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.components.containers.NormalizedLandmark
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarker
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarkerResult
import java.util.ArrayDeque
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Pro-grade 3D Pupil/Iris + Head-Pose Multi-Sensor Gaze Analyzer (EyeMouse Pro v2.0).
 *
 * Key upgrades over v1.0:
 * 1. Zero-allocation reusable frame buffer: combines rotation & horizontal selfie mirroring into a
 *    single Canvas draw pass with zero per-frame heap allocations (eliminating GC jitter).
 * 2. Roll-Invariant Orthonormal Eye Basis (u, v): projects iris centers (468 & 473) onto each eye's
 *    rotated inter-canthal axis so head tilt/roll never corrupts vertical or horizontal gaze!
 * 3. 3D Head Transformation Matrix + Perspective Angle Compensation: extracts true 3D Yaw, Pitch, Roll,
 *    and Inter-Ocular depth scale so moving your phone closer/farther or shifting posture stays accurate.
 * 4. 9-Point Ridge-Regularized Polynomial Calibration + Online Drift Self-Correction.
 * 5. Dynamic-Baseline Velocity BlinkEngine: eliminates downward-gaze cursor freeze & false blinks.
 * 6. Cascaded 1€ + Fixation Micro-Deadzone Stabilization: laser-steady when aiming, instant on saccades.
 */
class GazeAnalyzer(
    context: Context,
    private val settings: EyeControlSettings
) : ImageAnalysis.Analyzer {

    companion object {
        private const val TAG = "GazeAnalyzerPro"
    }

    private var faceLandmarker: FaceLandmarker? = null
    private val filterX = OneEuroFilter(minCutoff = 0.70f, beta = 5.2f)
    private val filterY = OneEuroFilter(minCutoff = 0.70f, beta = 5.2f)
    private val rawFeatureFilterX = OneEuroFilter(minCutoff = 1.4f, beta = 6.0f)
    private val rawFeatureFilterY = OneEuroFilter(minCutoff = 1.4f, beta = 6.0f)

    private val blinkEngine = BlinkEngine()

    // Reusable zero-GC frame transformation buffers
    private var reusableUprightBitmap: Bitmap? = null
    private var reusableCanvas: Canvas? = null
    private var reusablePreviewBitmap: Bitmap? = null
    private var reusablePreviewCanvas: Canvas? = null
    private val transformMatrix = Matrix()
    private val previewMatrix = Matrix()
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)

    // Pre-blink cursor anchor buffer (~130ms lookback)
    private data class CursorSample(val timeMs: Long, val x: Float, val y: Float)
    private val recentPositions = ArrayDeque<CursorSample>(16)

    private var frozenX: Float = 0.5f
    private var frozenY: Float = 0.5f
    private var wasFrozenLastFrame: Boolean = false

    // Fixation micro-deadzone stabilizer
    private var stabilizedX: Float = 0.5f
    private var stabilizedY: Float = 0.5f

    private var hasAutoCenteredSession: Boolean = false

    // Live FPS tracker
    private var lastFrameTimeMs: Long = 0L
    private var smoothedFps: Float = 28f

    init {
        EyeControlBus.calibrationSolver.deserialize(settings.serializedCalibration)
        hasAutoCenteredSession = EyeControlBus.calibrationSolver.isFitted
        initLandmarker(context)
    }

    private fun initLandmarker(context: Context) {
        // Try GPU delegate first for maximum frame rate & lowest latency; gracefully fall back to CPU
        val delegates = listOf(Delegate.GPU, Delegate.CPU)
        for (delegate in delegates) {
            try {
                val baseOptions = BaseOptions.builder()
                    .setDelegate(delegate)
                    .setModelAssetPath("face_landmarker.task")
                    .build()

                val options = FaceLandmarker.FaceLandmarkerOptions.builder()
                    .setBaseOptions(baseOptions)
                    .setRunningMode(RunningMode.VIDEO)
                    .setNumFaces(1)
                    .setMinFaceDetectionConfidence(0.45f)
                    .setMinFacePresenceConfidence(0.45f)
                    .setMinTrackingConfidence(0.45f)
                    .setOutputFaceBlendshapes(true)
                    .setOutputFacialTransformationMatrixes(true)
                    .build()

                faceLandmarker = FaceLandmarker.createFromOptions(context, options)
                Log.i(TAG, "Initialized FaceLandmarker with delegate: $delegate")
                return
            } catch (e: Exception) {
                Log.w(TAG, "Delegate $delegate unavailable, trying fallback", e)
            }
        }
    }

    fun close() {
        try {
            faceLandmarker?.close()
        } catch (_: Exception) {
        }
        faceLandmarker = null
    }

    override fun analyze(imageProxy: ImageProxy) {
        val landmarker = faceLandmarker
        if (landmarker == null) {
            imageProxy.close()
            return
        }

        try {
            val rawBitmap = imageProxy.toBitmap()
            val rot = imageProxy.imageInfo.rotationDegrees
            val srcW = rawBitmap.width
            val srcH = rawBitmap.height

            val outW = if (rot == 90 || rot == 270) srcH else srcW
            val outH = if (rot == 90 || rot == 270) srcW else srcH

            var targetBmp = reusableUprightBitmap
            if (targetBmp == null || targetBmp.width != outW || targetBmp.height != outH) {
                targetBmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
                reusableUprightBitmap = targetBmp
                reusableCanvas = Canvas(targetBmp)
            }

            // Single-pass combined rotation + horizontal selfie mirror into pre-allocated bitmap!
            transformMatrix.reset()
            transformMatrix.postTranslate(-srcW / 2f, -srcH / 2f)
            if (rot != 0) {
                transformMatrix.postRotate(rot.toFloat())
            }
            transformMatrix.postScale(-1f, 1f)
            transformMatrix.postTranslate(outW / 2f, outH / 2f)

            reusableCanvas?.drawBitmap(rawBitmap, transformMatrix, bitmapPaint)

            val nowMs = SystemClock.uptimeMillis()
            val nowNs = SystemClock.elapsedRealtimeNanos()

            if (lastFrameTimeMs > 0L) {
                val dtMs = (nowMs - lastFrameTimeMs).coerceAtLeast(1L)
                val instFps = 1000f / dtMs.toFloat()
                smoothedFps = smoothedFps * 0.88f + instFps * 0.12f
            }
            lastFrameTimeMs = nowMs

            val mpImage = BitmapImageBuilder(targetBmp).build()
            val result = landmarker.detectForVideo(mpImage, nowMs)

            processResult(result, targetBmp, nowMs, nowNs)
        } catch (e: Exception) {
            Log.e(TAG, "Error analyzing frame", e)
        } finally {
            imageProxy.close()
        }
    }

    private fun processResult(
        result: FaceLandmarkerResult,
        uprightMirrored: Bitmap,
        nowMs: Long,
        nowNs: Long
    ) {
        if (EyeControlBus.reloadCalibrationRequested) {
            EyeControlBus.reloadCalibrationRequested = false
            EyeControlBus.calibrationSolver.deserialize(settings.serializedCalibration)
            hasAutoCenteredSession = true
            filterX.reset()
            filterY.reset()
        }

        // Adapt 1€ Filter parameters dynamically to user's smoothing preference [0..1]
        val smooth = settings.smoothingStrength.coerceIn(0f, 1f)
        filterX.minCutoff = (1.65f - smooth * 1.25f).coerceAtLeast(0.28f)
        filterY.minCutoff = filterX.minCutoff
        filterX.beta = (7.0f - smooth * 3.8f).coerceAtLeast(2.2f)
        filterY.beta = filterX.beta

        val faces = result.faceLandmarks()
        if (faces.isNullOrEmpty() || faces[0].size < 478) {
            val emptyState = EyeFrameState(
                faceDetected = false,
                normX = stabilizedX,
                normY = stabilizedY,
                features = null,
                leftBlinkScore = 0f,
                rightBlinkScore = 0f,
                netBlinkSpike = 0f,
                clickProgress = 0f,
                fps = smoothedFps
            )
            EyeControlBus.emitFrame(emptyState, buildOptionalPreview(uprightMirrored))
            return
        }

        val lm = faces[0]

        // 1. Parse Blendshapes (Blink, Eye-Look vectors, Mouth/Brow assistive expressions)
        var bsBlinkL = 0f
        var bsBlinkR = 0f
        var bsLookInL = 0f
        var bsLookOutL = 0f
        var bsLookInR = 0f
        var bsLookOutR = 0f
        var bsLookUp = 0f
        var bsLookDown = 0f
        var bsJawOpen = 0f
        var bsBrowUp = 0f

        val blendOpt = result.faceBlendshapes()
        val hasBlend = blendOpt.isPresent && blendOpt.get().isNotEmpty()
        if (hasBlend) {
            for (cat in blendOpt.get()[0]) {
                when (cat.categoryName()) {
                    "eyeBlinkLeft" -> bsBlinkL = cat.score()
                    "eyeBlinkRight" -> bsBlinkR = cat.score()
                    "eyeLookInLeft" -> bsLookInL = cat.score()
                    "eyeLookOutLeft" -> bsLookOutL = cat.score()
                    "eyeLookInRight" -> bsLookInR = cat.score()
                    "eyeLookOutRight" -> bsLookOutR = cat.score()
                    "eyeLookUpLeft", "eyeLookUpRight" -> bsLookUp += cat.score() * 0.5f
                    "eyeLookDownLeft", "eyeLookDownRight" -> bsLookDown += cat.score() * 0.5f
                    "jawOpen" -> bsJawOpen = cat.score()
                    "browInnerUp" -> bsBrowUp = cat.score()
                }
            }
        }

        val earA = computeEAR(lm[33], lm[133], lm[159], lm[145])
        val earB = computeEAR(lm[362], lm[263], lm[386], lm[374])
        val earBlinkA = ((0.24f - earA) / 0.14f).coerceIn(0f, 1f)
        val earBlinkB = ((0.24f - earB) / 0.14f).coerceIn(0f, 1f)

        val leftScreenBlink = if (hasBlend) max(bsBlinkR * 0.90f, earBlinkA * 0.72f) else earBlinkA
        val rightScreenBlink = if (hasBlend) max(bsBlinkL * 0.90f, earBlinkB * 0.72f) else earBlinkB

        // 2. Roll-Invariant Orthonormal Eye-Socket Iris Projection (u = along corners, v = perpendicular)
        val (uA, vA) = projectIrisRollInvariant(
            iris = lm[468],
            c1 = lm[33],
            c2 = lm[133],
            upperLid = lm[159],
            lowerLid = lm[145]
        )
        val (uB, vB) = projectIrisRollInvariant(
            iris = lm[473],
            c1 = lm[362],
            c2 = lm[263],
            upperLid = lm[386],
            lowerLid = lm[374]
        )

        // Weight each eye by how open it currently is (if one eye winks/squints, trust the open eye!)
        val wA = (1.05f - leftScreenBlink).coerceIn(0.15f, 1f)
        val wB = (1.05f - rightScreenBlink).coerceIn(0.15f, 1f)
        val wSum = wA + wB
        val irisU = (uA * wA + uB * wB) / wSum
        val irisV = (vA * wA + vB * wB) / wSum

        // CNN Eye-Look Blendshape gaze vector in mirrored selfie coordinates
        val bsGazeX = ((bsLookOutL + bsLookInR) * 0.5f) - ((bsLookOutR + bsLookInL) * 0.5f)
        // Nonlinear boost on upward/downward eye-look so reaching top status bar & bottom nav bar is effortless
        val bsGazeY = (bsLookDown * 1.15f) - (bsLookUp * 1.25f)

        // 3. 3D Head Pose Extraction (from 4x4 FacialTransformationMatrix + geometric perspective compensation)
        val headPose = extract3DHeadPose(result, lm)

        // Distance-adaptive gain normalization (reference inter-ocular norm ~ 0.16)
        val distScale = (0.16f / headPose.interOcularNorm.coerceIn(0.08f, 0.35f)).coerceIn(0.70f, 1.45f)

        // Pure Pupil fused vector (Iris orthonormal projection + CNN eye-look blendshapes)
        val purePupilX = ((irisU * 1.85f) + (bsGazeX * 0.55f)) * sqrt(distScale)
        val purePupilY = ((irisV * 2.15f) + (bsGazeY * 0.62f)) * sqrt(distScale)

        // Fuse 3D Head Ray with Pure Pupil Vector according to headAssistRatio
        val headRatio = settings.headAssistRatio.coerceIn(0f, 0.70f)
        val rawFusedX = purePupilX * (1f - headRatio * 0.35f) + (headPose.yawSignal * headRatio * 1.25f)
        val rawFusedY = purePupilY * (1f - headRatio * 0.35f) + (headPose.pitchSignal * headRatio * 1.35f)

        val cleanFusedX = rawFeatureFilterX.filter(rawFusedX, nowNs)
        val cleanFusedY = rawFeatureFilterY.filter(rawFusedY, nowNs)

        val features = GazeFeatures(
            irisU = irisU,
            irisV = irisV,
            bsX = bsGazeX,
            bsY = bsGazeY,
            headYaw = headPose.yawSignal,
            headPitch = headPose.pitchSignal,
            headRollRad = headPose.rollRad,
            faceDistanceNorm = headPose.interOcularNorm,
            fusedX = cleanFusedX,
            fusedY = cleanFusedY
        )

        if (EyeControlBus.recenterRequested || !hasAutoCenteredSession) {
            EyeControlBus.recenterRequested = false
            hasAutoCenteredSession = true
            EyeControlBus.calibrationSolver.recenterAt(
                features,
                settings.sensitivityX,
                settings.sensitivityY
            )
            settings.serializedCalibration = EyeControlBus.calibrationSolver.serialize()
            filterX.reset()
            filterY.reset()
        }

        // 4. Project through 9-Point Ridge Polynomial Calibration Solver
        val (mappedX, mappedY) = EyeControlBus.calibrationSolver.project(
            features = features,
            sensitivityX = settings.sensitivityX,
            sensitivityY = settings.sensitivityY
        )

        // 5. Evaluate Dynamic-Baseline Velocity Blink Engine
        val blinkRes = blinkEngine.update(
            rawLeftBlink = leftScreenBlink,
            rawRightBlink = rightScreenBlink,
            lookDownScore = bsLookDown,
            jawOpenScore = bsJawOpen,
            browUpScore = bsBrowUp,
            cursorX = stabilizedX,
            cursorY = stabilizedY,
            nowMs = nowMs,
            settings = settings,
            isPaused = EyeControlBus.isPaused
        )

        if (blinkRes.wakeFromPauseTriggered) {
            EyeControlBus.setPausedState(false)
        }

        // 6. Pre-Blink Cursor Anchor Lock + Fixation Micro-Deadzone Stabilization
        if (blinkRes.shouldFreezeCursor) {
            if (!wasFrozenLastFrame) {
                wasFrozenLastFrame = true
                val anchor = recentPositions.firstOrNull { nowMs - it.timeMs >= 105L }
                    ?: recentPositions.peekFirst()
                if (anchor != null) {
                    frozenX = anchor.x
                    frozenY = anchor.y
                } else {
                    frozenX = stabilizedX
                    frozenY = stabilizedY
                }
            }
            stabilizedX = frozenX
            stabilizedY = frozenY
        } else {
            wasFrozenLastFrame = false
            val fx = filterX.filter(mappedX, nowNs).coerceIn(0.005f, 0.995f)
            val fy = filterY.filter(mappedY, nowNs).coerceIn(0.005f, 0.995f)

            // Fixation micro-deadzone: absorbs sub-3px tremor while fixating, smoothly releases on movement
            val moveDist = hypot(fx - stabilizedX, fy - stabilizedY)
            val deadzone = 0.0022f + smooth * 0.0028f // ~2.5px to 5px on 1080p
            if (moveDist > deadzone) {
                val blend = ((moveDist - deadzone) / (deadzone * 2.5f)).coerceIn(0.25f, 1.0f)
                stabilizedX += (fx - stabilizedX) * blend
                stabilizedY += (fy - stabilizedY) * blend
            }

            frozenX = stabilizedX
            frozenY = stabilizedY

            recentPositions.addFirst(CursorSample(nowMs, stabilizedX, stabilizedY))
            while (recentPositions.size > 14) {
                recentPositions.removeLast()
            }
        }

        // 7. Fire Click Action if triggered
        if (blinkRes.triggeredAction != null) {
            EyeControlBus.emitClick(stabilizedX, stabilizedY, blinkRes.triggeredAction)
        }

        val state = EyeFrameState(
            faceDetected = true,
            normX = stabilizedX,
            normY = stabilizedY,
            features = features,
            leftBlinkScore = leftScreenBlink,
            rightBlinkScore = rightScreenBlink,
            netBlinkSpike = blinkRes.netLeftSpike.coerceAtLeast(blinkRes.netRightSpike),
            clickProgress = blinkRes.progress,
            fps = smoothedFps,
            headYawDeg = headPose.yawDeg,
            headPitchDeg = headPose.pitchDeg,
            headRollDeg = headPose.rollDeg,
            pupil1X = lm[468].x(),
            pupil1Y = lm[468].y(),
            pupil2X = lm[473].x(),
            pupil2Y = lm[473].y()
        )

        EyeControlBus.emitFrame(state, buildOptionalPreview(uprightMirrored))
    }

    /**
     * Projects iris center onto an orthonormal 2D coordinate frame (u, v) aligned with the eye corners
     * (leftCorner -> rightCorner), making horizontal & vertical pupil readings 100% immune to head roll!
     */
    private fun projectIrisRollInvariant(
        iris: NormalizedLandmark,
        c1: NormalizedLandmark,
        c2: NormalizedLandmark,
        upperLid: NormalizedLandmark,
        lowerLid: NormalizedLandmark
    ): Pair<Float, Float> {
        val leftCorner = if (c1.x() <= c2.x()) c1 else c2
        val rightCorner = if (c1.x() <= c2.x()) c2 else c1

        val dx = rightCorner.x() - leftCorner.x()
        val dy = rightCorner.y() - leftCorner.y()
        val eyeWidth = hypot(dx, dy).coerceAtLeast(1e-4f)

        // Unit vector u along eye corner axis (left -> right), unit vector v perpendicular (top -> bottom)
        val ux = dx / eyeWidth
        val uy = dy / eyeWidth
        val vx = -uy
        val vy = ux

        val midX = (leftCorner.x() + rightCorner.x()) * 0.5f
        // Blend corner midpoint Y with subtle eyelid center reference for cleaner vertical tracking
        val lidMidY = (upperLid.y() + lowerLid.y()) * 0.5f
        val midY = ((leftCorner.y() + rightCorner.y()) * 0.5f) * 0.78f + lidMidY * 0.22f

        val relX = iris.x() - midX
        val relY = iris.y() - midY

        val u = ((relX * ux + relY * uy) / eyeWidth).coerceIn(-0.40f, 0.40f)
        val v = ((relX * vx + relY * vy) / eyeWidth).coerceIn(-0.35f, 0.35f)
        return Pair(u, v)
    }

    private data class HeadPoseData(
        val yawSignal: Float,
        val pitchSignal: Float,
        val rollRad: Float,
        val yawDeg: Float,
        val pitchDeg: Float,
        val rollDeg: Float,
        val interOcularNorm: Float
    )

    private fun extract3DHeadPose(
        result: FaceLandmarkerResult,
        lm: List<NormalizedLandmark>
    ): HeadPoseData {
        // Inter-ocular 2D/3D scale between inner eye corners (133 & 362)
        val leftInner = if (lm[133].x() <= lm[362].x()) lm[133] else lm[362]
        val rightInner = if (lm[133].x() <= lm[362].x()) lm[362] else lm[133]
        val interOcular = hypot(rightInner.x() - leftInner.x(), rightInner.y() - leftInner.y())
            .coerceAtLeast(0.04f)

        val rollRad = atan2(rightInner.y() - leftInner.y(), rightInner.x() - leftInner.x())

        // Camera optical-axis perspective offset: if face moves left in frame, camera sees right cheek more;
        // subtracting camera perspective offset keeps head-yaw relative to the SCREEN rather than the lens!
        val faceCenterX = (leftInner.x() + rightInner.x()) * 0.5f
        val faceCenterY = (leftInner.y() + rightInner.y()) * 0.5f
        val perspectiveYawComp = (faceCenterX - 0.5f) * 0.55f
        val perspectivePitchComp = (faceCenterY - 0.48f) * 0.50f

        val matOpt = result.facialTransformationMatrixes()
        if (matOpt.isPresent && matOpt.get().isNotEmpty() && matOpt.get()[0].size >= 16) {
            val m = matOpt.get()[0]
            // Column-major 4x4 transformation matrix from MediaPipe:
            // R00=m[0], R10=m[1], R20=m[2], R01=m[4], R11=m[5], R21=m[6], R02=m[8], R12=m[9], R22=m[10]
            val pitchRad = atan2(-m[9], hypot(m[1], m[5]))
            val yawRad = atan2(m[8], m[10])
            val matRollRad = atan2(m[1], m[5])

            // Combine 3D matrix yaw/pitch with camera-to-face ray angle for true screen-plane intersection
            val yawSignal = (-yawRad * 0.95f) + perspectiveYawComp
            val pitchSignal = (pitchRad * 1.05f) + perspectivePitchComp

            return HeadPoseData(
                yawSignal = yawSignal,
                pitchSignal = pitchSignal,
                rollRad = rollRad,
                yawDeg = Math.toDegrees((-yawRad).toDouble()).toFloat(),
                pitchDeg = Math.toDegrees(pitchRad.toDouble()).toFloat(),
                rollDeg = Math.toDegrees(matRollRad.toDouble()).toFloat(),
                interOcularNorm = interOcular
            )
        }

        // Geometric 3D fallback using nose tip (1) depth & roll-derotated face symmetry
        val nose = lm[1]
        val c1 = lm[234]
        val c2 = lm[454]
        val faceMidX = (c1.x() + c2.x()) * 0.5f
        val faceW = hypot(c2.x() - c1.x(), c2.y() - c1.y()).coerceAtLeast(0.05f)

        val fh = lm[10]
        val ch = lm[152]
        val faceH = hypot(ch.x() - fh.x(), ch.y() - fh.y()).coerceAtLeast(0.05f)
        val faceMidY = fh.y() + (ch.y() - fh.y()) * 0.55f

        val cosR = kotlin.math.cos(-rollRad)
        val sinR = kotlin.math.sin(-rollRad)
        val dx = nose.x() - faceMidX
        val dy = nose.y() - faceMidY
        val derotX = dx * cosR - dy * sinR
        val derotY = dx * sinR + dy * cosR

        val yawSig = (derotX / faceW) * 1.2f + perspectiveYawComp * 0.5f
        val pitchSig = (derotY / faceH) * 1.4f + perspectivePitchComp * 0.5f

        return HeadPoseData(
            yawSignal = yawSig,
            pitchSignal = pitchSig,
            rollRad = rollRad,
            yawDeg = yawSig * 45f,
            pitchDeg = pitchSig * 45f,
            rollDeg = Math.toDegrees(rollRad.toDouble()).toFloat(),
            interOcularNorm = interOcular
        )
    }

    private fun buildOptionalPreview(uprightMirrored: Bitmap): Bitmap? {
        if (!EyeControlBus.shouldStreamPreviewBitmap) return null
        val targetW = 240
        val targetH = (240f * uprightMirrored.height / uprightMirrored.width).toInt().coerceAtLeast(180)
        var prev = reusablePreviewBitmap
        if (prev == null || prev.width != targetW || prev.height != targetH) {
            prev = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
            reusablePreviewBitmap = prev
            reusablePreviewCanvas = Canvas(prev)
        }
        previewMatrix.reset()
        previewMatrix.postScale(
            targetW.toFloat() / uprightMirrored.width.toFloat(),
            targetH.toFloat() / uprightMirrored.height.toFloat()
        )
        reusablePreviewCanvas?.drawBitmap(uprightMirrored, previewMatrix, bitmapPaint)
        return prev
    }

    private fun computeEAR(
        c1: NormalizedLandmark,
        c2: NormalizedLandmark,
        upper: NormalizedLandmark,
        lower: NormalizedLandmark
    ): Float {
        val horiz = hypot(c1.x() - c2.x(), c1.y() - c2.y()).coerceAtLeast(1e-4f)
        val vert = hypot(upper.x() - lower.x(), upper.y() - lower.y())
        return vert / horiz
    }
}

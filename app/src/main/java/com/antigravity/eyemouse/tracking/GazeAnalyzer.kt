package com.antigravity.eyemouse.tracking

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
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
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Real-time Pupil/Iris Gaze & Blink Analyzer powered by MediaPipe FaceLandmarker (478 3D Landmarks + 52 Blendshapes).
 *
 * Key landmarks used:
 * - Eye A: corners (33, 133), eyelids (159, 145), iris/pupil center (468)
 * - Eye B: corners (362, 263), eyelids (386, 374), iris/pupil center (473)
 * - Head reference: nose tip (1), cheek edges (234, 454), forehead/chin (10, 152)
 */
class GazeAnalyzer(
    context: Context,
    private val settings: EyeControlSettings
) : ImageAnalysis.Analyzer {

    companion object {
        private const val TAG = "GazeAnalyzer"
        private const val PRE_BLINK_FREEZE_THRESHOLD = 0.24f
        private const val LONG_BLINK_MS = 950L
        private const val CLICK_COOLDOWN_MS = 550L
        private const val DWELL_RADIUS_NORM = 0.035f
        private const val DWELL_TRIGGER_MS = 1250L
    }

    private var faceLandmarker: FaceLandmarker? = null
    private val filterX = OneEuroFilter(minCutoff = 0.85f, beta = 4.5f)
    private val filterY = OneEuroFilter(minCutoff = 0.85f, beta = 4.5f)

    // Ring buffer of recent pre-blink cursor positions so eyelid closure doesn't nudge the cursor
    private data class CursorSample(val timeMs: Long, val x: Float, val y: Float)
    private val recentPositions = ArrayDeque<CursorSample>(12)

    private var frozenX: Float = 0.5f
    private var frozenY: Float = 0.5f
    private var isCursorFrozenForBlink: Boolean = false

    // Blink state machine
    private var blinkStartMs: Long = 0L
    private var longPressFiredInCurrentBlink: Boolean = false
    private var lastClickMs: Long = 0L

    // Wink state machine
    private var winkStartMs: Long = 0L
    private var winkTriggeredInCurrentClosure: Boolean = false

    // Dwell click state machine
    private var dwellAnchorX: Float = 0.5f
    private var dwellAnchorY: Float = 0.5f
    private var dwellStartMs: Long = 0L
    private var dwellClickedAtAnchor: Boolean = false

    // Auto-initialization of neutral center on first face detection if uncalibrated
    private var hasInitializedCenter: Boolean = settings.isCalibrated

    init {
        initLandmarker(context)
    }

    private fun initLandmarker(context: Context) {
        try {
            val baseOptions = BaseOptions.builder()
                .setDelegate(Delegate.CPU)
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
                .build()

            faceLandmarker = FaceLandmarker.createFromOptions(context, options)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to initialize FaceLandmarker", e)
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
            val rotation = imageProxy.imageInfo.rotationDegrees

            // Transform to upright, selfie-mirrored bitmap so X:[0..1] matches screen Left..Right
            // and Y:[0..1] matches screen Top..Bottom regardless of sensor mount orientation.
            val matrix = Matrix().apply {
                if (rotation != 0) {
                    postRotate(rotation.toFloat())
                }
            }
            val rotated = if (rotation != 0) {
                Bitmap.createBitmap(rawBitmap, 0, 0, rawBitmap.width, rawBitmap.height, matrix, true)
            } else {
                rawBitmap
            }

            val mirrorMatrix = Matrix().apply {
                postScale(-1f, 1f, rotated.width / 2f, rotated.height / 2f)
            }
            val uprightMirrored = Bitmap.createBitmap(
                rotated, 0, 0, rotated.width, rotated.height, mirrorMatrix, true
            )

            val nowMs = SystemClock.uptimeMillis()
            val nowNs = SystemClock.elapsedRealtimeNanos()
            val mpImage = BitmapImageBuilder(uprightMirrored).build()
            val result = landmarker.detectForVideo(mpImage, nowMs)

            processResult(result, uprightMirrored, nowMs, nowNs)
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
        val faces = result.faceLandmarks()
        if (faces.isNullOrEmpty() || faces[0].size < 478) {
            val emptyState = EyeFrameState(
                faceDetected = false,
                normX = frozenX,
                normY = frozenY,
                rawGazeX = 0f,
                rawGazeY = 0f,
                leftBlinkScore = 0f,
                rightBlinkScore = 0f,
                clickProgress = 0f
            )
            val preview = if (EyeControlBus.shouldStreamPreviewBitmap) {
                Bitmap.createScaledBitmap(
                    uprightMirrored,
                    240,
                    (240f * uprightMirrored.height / uprightMirrored.width).toInt().coerceAtLeast(180),
                    true
                )
            } else null
            EyeControlBus.emitFrame(emptyState, preview)
            return
        }

        val lm = faces[0]

        // 1. Extract Blendshapes (accurate CNN eye-blink & eye-look scores)
        var bsBlinkL = 0f
        var bsBlinkR = 0f
        var bsLookInL = 0f
        var bsLookOutL = 0f
        var bsLookInR = 0f
        var bsLookOutR = 0f
        var bsLookUp = 0f
        var bsLookDown = 0f

        val blendshapesOpt = result.faceBlendshapes()
        val hasBlendshapes = blendshapesOpt.isPresent && blendshapesOpt.get().isNotEmpty()
        if (hasBlendshapes) {
            for (cat in blendshapesOpt.get()[0]) {
                when (cat.categoryName()) {
                    "eyeBlinkLeft" -> bsBlinkL = cat.score()
                    "eyeBlinkRight" -> bsBlinkR = cat.score()
                    "eyeLookInLeft" -> bsLookInL = cat.score()
                    "eyeLookOutLeft" -> bsLookOutL = cat.score()
                    "eyeLookInRight" -> bsLookInR = cat.score()
                    "eyeLookOutRight" -> bsLookOutR = cat.score()
                    "eyeLookUpLeft", "eyeLookUpRight" -> bsLookUp += cat.score() * 0.5f
                    "eyeLookDownLeft", "eyeLookDownRight" -> bsLookDown += cat.score() * 0.5f
                }
            }
        }

        // Geometric Eye Aspect Ratio fallback/reinforcement
        val earA = computeEAR(lm[33], lm[133], lm[159], lm[145])
        val earB = computeEAR(lm[362], lm[263], lm[386], lm[374])
        val earBlinkA = ((0.24f - earA) / 0.14f).coerceIn(0f, 1f)
        val earBlinkB = ((0.24f - earB) / 0.14f).coerceIn(0f, 1f)

        val leftScreenBlink = if (hasBlendshapes) max(bsBlinkR * 0.85f, earBlinkA * 0.75f) else earBlinkA
        val rightScreenBlink = if (hasBlendshapes) max(bsBlinkL * 0.85f, earBlinkB * 0.75f) else earBlinkB
        val avgBlink = (leftScreenBlink + rightScreenBlink) * 0.5f

        // 2. Compute Pupil / Iris Position inside both eye sockets (landmarks 468 & 473)
        val irisA = lm[468]
        val irisB = lm[473]

        val pupilHorizA = horizontalPupilRatio(irisA, lm[33], lm[133]) // ~0.5 center, <0.5 left, >0.5 right
        val pupilHorizB = horizontalPupilRatio(irisB, lm[362], lm[263])
        val irisRatioX = ((pupilHorizA + pupilHorizB) * 0.5f) - 0.5f // centered around 0

        val pupilVertA = verticalPupilOffset(irisA, lm[33], lm[133])
        val pupilVertB = verticalPupilOffset(irisB, lm[362], lm[263])
        val irisRatioY = (pupilVertA + pupilVertB) * 0.5f

        // Blendshape gaze vector in mirrored selfie space:
        // Looking left on screen -> eye on left looks OUT (bsLookOutR) + eye on right looks IN (bsLookInL)
        // Looking right on screen -> eye on right looks OUT (bsLookOutL) + eye on left looks IN (bsLookInR)
        val bsGazeX = ((bsLookOutL + bsLookInR) * 0.5f) - ((bsLookOutR + bsLookInL) * 0.5f)
        val bsGazeY = bsLookDown - bsLookUp

        // Combine sub-pixel iris landmark ratio with CNN eye-look blendshapes for responsive pupil vector
        val purePupilX = (irisRatioX * 2.1f) + (bsGazeX * 0.48f)
        val purePupilY = (irisRatioY * 2.4f) + (bsGazeY * 0.52f)

        // Optional subtle head pose vector (0% = 100% pure pupil; default 25% = pupil + natural head tilt)
        val nose = lm[1]
        val leftCheek = min(lm[234].x(), lm[454].x())
        val rightCheek = max(lm[234].x(), lm[454].x())
        val faceWidth = (rightCheek - leftCheek).coerceAtLeast(0.05f)
        val headX = ((nose.x() - (leftCheek + rightCheek) * 0.5f) / faceWidth) * 1.1f

        val foreheadY = lm[10].y()
        val chinY = lm[152].y()
        val faceHeight = (chinY - foreheadY).coerceAtLeast(0.05f)
        val headY = (((nose.y() - foreheadY) / faceHeight) - 0.56f) * 1.35f

        val headAssist = settings.headAssistRatio.coerceIn(0f, 0.75f)
        val rawGazeX = purePupilX * (1f - headAssist * 0.45f) + headX * headAssist
        val rawGazeY = purePupilY * (1f - headAssist * 0.45f) + headY * headAssist

        // Auto-recenter on user request or very first uncalibrated frame
        if (EyeControlBus.recenterRequested || !hasInitializedCenter) {
            EyeControlBus.recenterRequested = false
            hasInitializedCenter = true
            settings.centerGazeX = rawGazeX
            settings.centerGazeY = rawGazeY
            filterX.reset()
            filterY.reset()
        }

        // Map raw gaze to [0..1] screen coordinates using calibration & sensitivity
        val spanX = (settings.spanGazeX / (settings.sensitivityX / 2.2f)).coerceAtLeast(0.035f)
        val spanY = (settings.spanGazeY / (settings.sensitivityY / 2.5f)).coerceAtLeast(0.03f)

        val targetX = (0.5f + (rawGazeX - settings.centerGazeX) / (2f * spanX)).coerceIn(0.01f, 0.99f)
        val targetY = (0.5f + (rawGazeY - settings.centerGazeY) / (2f * spanY)).coerceIn(0.01f, 0.99f)

        // 3. Pre-Blink Cursor Lock: freeze cursor before eyelids cover the pupil!
        val anyEyeClosing = max(leftScreenBlink, rightScreenBlink) > PRE_BLINK_FREEZE_THRESHOLD
        val outX: Float
        val outY: Float

        if (anyEyeClosing) {
            if (!isCursorFrozenForBlink) {
                isCursorFrozenForBlink = true
                // Pick cursor position from ~110ms ago before eyelid movement began
                val anchor = recentPositions.firstOrNull { nowMs - it.timeMs >= 90L }
                    ?: recentPositions.peekFirst()
                if (anchor != null) {
                    frozenX = anchor.x
                    frozenY = anchor.y
                }
            }
            outX = frozenX
            outY = frozenY
        } else {
            isCursorFrozenForBlink = false
            outX = filterX.filter(targetX, nowNs).coerceIn(0.01f, 0.99f)
            outY = filterY.filter(targetY, nowNs).coerceIn(0.01f, 0.99f)
            frozenX = outX
            frozenY = outY

            recentPositions.addFirst(CursorSample(nowMs, outX, outY))
            while (recentPositions.size > 10) {
                recentPositions.removeLast()
            }
        }

        // 4. Blink / Wink / Dwell Click Detection
        val clickProgress = evaluateClickTrigger(
            mode = settings.clickMode,
            avgBlink = avgBlink,
            leftBlink = leftScreenBlink,
            rightBlink = rightScreenBlink,
            cursorX = outX,
            cursorY = outY,
            nowMs = nowMs
        )

        val frameState = EyeFrameState(
            faceDetected = true,
            normX = outX,
            normY = outY,
            rawGazeX = rawGazeX,
            rawGazeY = rawGazeY,
            leftBlinkScore = leftScreenBlink,
            rightBlinkScore = rightScreenBlink,
            clickProgress = clickProgress,
            pupil1X = irisA.x(),
            pupil1Y = irisA.y(),
            pupil2X = irisB.x(),
            pupil2Y = irisB.y()
        )

        val preview = if (EyeControlBus.shouldStreamPreviewBitmap) {
            Bitmap.createScaledBitmap(
                uprightMirrored,
                240,
                (240f * uprightMirrored.height / uprightMirrored.width).toInt().coerceAtLeast(180),
                true
            )
        } else null

        EyeControlBus.emitFrame(frameState, preview)
    }

    private fun evaluateClickTrigger(
        mode: BlinkClickMode,
        avgBlink: Float,
        leftBlink: Float,
        rightBlink: Float,
        cursorX: Float,
        cursorY: Float,
        nowMs: Long
    ): Float {
        val threshold = settings.blinkThreshold
        val minDuration = settings.blinkMinDurationMs

        return when (mode) {
            BlinkClickMode.BOTH_EYES_BLINK -> {
                val bothClosed = avgBlink >= threshold &&
                    min(leftBlink, rightBlink) >= (threshold * 0.72f)

                if (bothClosed) {
                    if (blinkStartMs == 0L) {
                        blinkStartMs = nowMs
                        longPressFiredInCurrentBlink = false
                    }
                    val heldMs = nowMs - blinkStartMs
                    if (heldMs >= LONG_BLINK_MS && !longPressFiredInCurrentBlink &&
                        nowMs - lastClickMs >= CLICK_COOLDOWN_MS
                    ) {
                        longPressFiredInCurrentBlink = true
                        lastClickMs = nowMs
                        EyeControlBus.emitClick(cursorX, cursorY, ClickAction.LONG_PRESS)
                    }
                    (heldMs.toFloat() / minDuration.toFloat()).coerceIn(0f, 1f)
                } else {
                    if (blinkStartMs != 0L) {
                        val heldMs = nowMs - blinkStartMs
                        blinkStartMs = 0L
                        if (!longPressFiredInCurrentBlink &&
                            heldMs in minDuration until LONG_BLINK_MS &&
                            nowMs - lastClickMs >= CLICK_COOLDOWN_MS
                        ) {
                            lastClickMs = nowMs
                            EyeControlBus.emitClick(cursorX, cursorY, ClickAction.SINGLE_TAP)
                        }
                        longPressFiredInCurrentBlink = false
                    }
                    0f
                }
            }

            BlinkClickMode.SINGLE_EYE_WINK -> {
                val maxEye = max(leftBlink, rightBlink)
                val minEye = min(leftBlink, rightBlink)
                // One eye clearly closed while the other stays open
                val isWinking = maxEye >= threshold && (maxEye - minEye) >= 0.24f

                if (isWinking) {
                    if (winkStartMs == 0L) {
                        winkStartMs = nowMs
                        winkTriggeredInCurrentClosure = false
                    }
                    val heldMs = nowMs - winkStartMs
                    if (heldMs >= minDuration && !winkTriggeredInCurrentClosure &&
                        nowMs - lastClickMs >= CLICK_COOLDOWN_MS
                    ) {
                        winkTriggeredInCurrentClosure = true
                        lastClickMs = nowMs
                        EyeControlBus.emitClick(cursorX, cursorY, ClickAction.SINGLE_TAP)
                    }
                    (heldMs.toFloat() / minDuration.toFloat()).coerceIn(0f, 1f)
                } else {
                    winkStartMs = 0L
                    winkTriggeredInCurrentClosure = false
                    0f
                }
            }

            BlinkClickMode.DWELL_GAZE -> {
                val dist = hypot(cursorX - dwellAnchorX, cursorY - dwellAnchorY)
                if (dist > DWELL_RADIUS_NORM) {
                    dwellAnchorX = cursorX
                    dwellAnchorY = cursorY
                    dwellStartMs = nowMs
                    dwellClickedAtAnchor = false
                    0f
                } else {
                    val elapsed = nowMs - dwellStartMs
                    if (!dwellClickedAtAnchor && elapsed >= DWELL_TRIGGER_MS &&
                        nowMs - lastClickMs >= CLICK_COOLDOWN_MS
                    ) {
                        dwellClickedAtAnchor = true
                        lastClickMs = nowMs
                        EyeControlBus.emitClick(dwellAnchorX, dwellAnchorY, ClickAction.SINGLE_TAP)
                    }
                    if (dwellClickedAtAnchor) 0f else (elapsed.toFloat() / DWELL_TRIGGER_MS).coerceIn(0f, 1f)
                }
            }
        }
    }

    private fun horizontalPupilRatio(
        iris: NormalizedLandmark,
        corner1: NormalizedLandmark,
        corner2: NormalizedLandmark
    ): Float {
        val leftX = min(corner1.x(), corner2.x())
        val rightX = max(corner1.x(), corner2.x())
        val width = (rightX - leftX).coerceAtLeast(1e-4f)
        return ((iris.x() - leftX) / width).coerceIn(0.15f, 0.85f)
    }

    private fun verticalPupilOffset(
        iris: NormalizedLandmark,
        corner1: NormalizedLandmark,
        corner2: NormalizedLandmark
    ): Float {
        val leftX = min(corner1.x(), corner2.x())
        val rightX = max(corner1.x(), corner2.x())
        val width = (rightX - leftX).coerceAtLeast(1e-4f)
        val midY = (corner1.y() + corner2.y()) * 0.5f
        return ((iris.y() - midY) / width).coerceIn(-0.35f, 0.35f)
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

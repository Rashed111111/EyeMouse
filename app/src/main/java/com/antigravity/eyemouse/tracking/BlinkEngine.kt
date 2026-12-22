package com.antigravity.eyemouse.tracking

import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Dynamic-Baseline & Velocity-Transient Blink/Wink/Expression Detector.
 *
 * Solves the #1 failure mode of mobile eye trackers (Eyelid-Gaze Synkinesis):
 * When a user looks DOWN at the bottom half of a phone screen, upper eyelids naturally droop,
 * raising static eyeBlink scores to 0.35-0.55. Static thresholds either freeze the cursor
 * or fire false clicks whenever looking down.
 *
 * BlinkEngine tracks a rolling resting eyelid baseline compensated for downward gaze (lookDown),
 * and triggers cursor-freeze & clicks ONLY on rapid transient eyelid closure spikes.
 */
class BlinkEngine {

    data class BlinkResult(
        val shouldFreezeCursor: Boolean,
        val progress: Float,
        val triggeredAction: ClickAction?,
        val netLeftSpike: Float,
        val netRightSpike: Float,
        val wakeFromPauseTriggered: Boolean = false
    )

    companion object {
        private const val LONG_PRESS_HOLD_MS = 850L
        private const val WAKE_FROM_PAUSE_HOLD_MS = 1450L
        private const val COOLDOWN_MS = 480L
        private const val DWELL_RADIUS_NORM = 0.028f
    }

    private var baseLeft: Float = 0.08f
    private var baseRight: Float = 0.08f
    private var prevRawLeft: Float = 0.08f
    private var prevRawRight: Float = 0.08f
    private var initialized = false

    private var blinkStartMs: Long = 0L
    private var longActionFired = false
    private var wakeActionFired = false
    private var lastClickMs: Long = 0L

    private var winkStartMs: Long = 0L
    private var winkFired = false

    private var exprStartMs: Long = 0L
    private var exprFired = false

    private var dwellAnchorX = 0.5f
    private var dwellAnchorY = 0.5f
    private var dwellStartMs = 0L
    private var dwellFired = false

    fun reset() {
        initialized = false
        blinkStartMs = 0L
        winkStartMs = 0L
        exprStartMs = 0L
        dwellStartMs = 0L
    }

    fun update(
        rawLeftBlink: Float,
        rawRightBlink: Float,
        lookDownScore: Float,
        jawOpenScore: Float,
        browUpScore: Float,
        cursorX: Float,
        cursorY: Float,
        nowMs: Long,
        settings: EyeControlSettings,
        isPaused: Boolean
    ): BlinkResult {
        // Subtract expected anatomical lid droop from downward gaze
        val droopCompensation = (lookDownScore * 0.28f).coerceIn(0f, 0.24f)
        val adjLeft = (rawLeftBlink - droopCompensation).coerceIn(0f, 1f)
        val adjRight = (rawRightBlink - droopCompensation).coerceIn(0f, 1f)

        if (!initialized) {
            baseLeft = adjLeft.coerceAtMost(0.25f)
            baseRight = adjRight.coerceAtMost(0.25f)
            prevRawLeft = adjLeft
            prevRawRight = adjRight
            initialized = true
        }

        val velLeft = adjLeft - prevRawLeft
        val velRight = adjRight - prevRawRight
        prevRawLeft = adjLeft
        prevRawRight = adjRight

        val netLeft = (adjLeft - baseLeft).coerceAtLeast(0f)
        val netRight = (adjRight - baseRight).coerceAtLeast(0f)
        val maxNet = max(netLeft, netRight)
        val maxVel = max(velLeft, velRight)

        // Update resting baseline ONLY when eyelids are calm (not actively spiking or held shut)
        val inActiveClosure = blinkStartMs != 0L || winkStartMs != 0L || maxNet > 0.20f || maxVel > 0.08f
        if (!inActiveClosure) {
            val alpha = 0.07f
            baseLeft = (baseLeft * (1f - alpha) + adjLeft * alpha).coerceIn(0.02f, 0.42f)
            baseRight = (baseRight * (1f - alpha) + adjRight * alpha).coerceIn(0.02f, 0.42f)
        } else if (adjLeft < baseLeft) {
            baseLeft = adjLeft
        } else if (adjRight < baseRight) {
            baseRight = adjRight
        }

        // Hands-free Wake from Pause: hold both eyes closed for 1.45s!
        if (isPaused) {
            val bothFirmlyClosed = min(rawLeftBlink, rawRightBlink) >= 0.55f
            if (bothFirmlyClosed) {
                if (blinkStartMs == 0L) {
                    blinkStartMs = nowMs
                    wakeActionFired = false
                }
                val held = nowMs - blinkStartMs
                val prog = (held.toFloat() / WAKE_FROM_PAUSE_HOLD_MS).coerceIn(0f, 1f)
                if (held >= WAKE_FROM_PAUSE_HOLD_MS && !wakeActionFired) {
                    wakeActionFired = true
                    lastClickMs = nowMs
                    return BlinkResult(true, 1f, null, netLeft, netRight, wakeFromPauseTriggered = true)
                }
                return BlinkResult(false, prog, null, netLeft, netRight)
            } else {
                blinkStartMs = 0L
                wakeActionFired = false
                return BlinkResult(false, 0f, null, netLeft, netRight)
            }
        }

        // Freeze cursor ONLY on a genuine transient closure spike — never on steady downward gaze!
        val spikeThreshold = (settings.blinkThreshold * 0.52f).coerceIn(0.18f, 0.34f)
        val shouldFreeze = maxNet >= spikeThreshold || maxVel >= 0.11f || blinkStartMs != 0L || winkStartMs != 0L

        val minBlinkMs = settings.blinkMinDurationMs
        val triggerNet = (settings.blinkThreshold * 0.68f).coerceIn(0.22f, 0.48f)
        val triggerAbs = settings.blinkThreshold.coerceIn(0.35f, 0.78f)

        when (settings.clickMode) {
            BlinkClickMode.BOTH_EYES_BLINK -> {
                val avgNet = (netLeft + netRight) * 0.5f
                val avgRaw = (rawLeftBlink + rawRightBlink) * 0.5f
                val bothClosed = (avgNet >= triggerNet || avgRaw >= (triggerAbs + 0.12f)) &&
                    min(rawLeftBlink, rawRightBlink) >= (triggerAbs * 0.75f)

                if (bothClosed) {
                    if (blinkStartMs == 0L) {
                        blinkStartMs = nowMs
                        longActionFired = false
                    }
                    val held = nowMs - blinkStartMs
                    if (held >= LONG_PRESS_HOLD_MS && !longActionFired && nowMs - lastClickMs >= COOLDOWN_MS) {
                        longActionFired = true
                        lastClickMs = nowMs
                        return BlinkResult(true, 1f, ClickAction.LONG_PRESS, netLeft, netRight)
                    }
                    val prog = (held.toFloat() / minBlinkMs.toFloat()).coerceIn(0f, 1f)
                    return BlinkResult(true, prog, null, netLeft, netRight)
                } else {
                    var action: ClickAction? = null
                    if (blinkStartMs != 0L) {
                        val held = nowMs - blinkStartMs
                        blinkStartMs = 0L
                        if (!longActionFired && held in minBlinkMs until LONG_PRESS_HOLD_MS &&
                            nowMs - lastClickMs >= COOLDOWN_MS
                        ) {
                            lastClickMs = nowMs
                            action = settings.primaryClickAction
                        }
                        longActionFired = false
                    }
                    return BlinkResult(shouldFreeze, 0f, action, netLeft, netRight)
                }
            }

            BlinkClickMode.SINGLE_EYE_WINK -> {
                val asymmetry = kotlin.math.abs(netLeft - netRight)
                val rawAsym = kotlin.math.abs(rawLeftBlink - rawRightBlink)
                val isWinking = (maxNet >= triggerNet || max(rawLeftBlink, rawRightBlink) >= triggerAbs + 0.08f) &&
                    (asymmetry >= 0.18f || rawAsym >= 0.24f)

                if (isWinking) {
                    if (winkStartMs == 0L) {
                        winkStartMs = nowMs
                        winkFired = false
                    }
                    val held = nowMs - winkStartMs
                    val prog = (held.toFloat() / minBlinkMs.toFloat()).coerceIn(0f, 1f)
                    if (held >= minBlinkMs && !winkFired && nowMs - lastClickMs >= COOLDOWN_MS) {
                        winkFired = true
                        lastClickMs = nowMs
                        // Left wink = primary click, Right wink = secondary action (or tap)
                        val action = if (netRight > netLeft && settings.rightWinkSecondaryAction) {
                            ClickAction.DOUBLE_TAP
                        } else {
                            settings.primaryClickAction
                        }
                        return BlinkResult(true, 1f, action, netLeft, netRight)
                    }
                    return BlinkResult(true, prog, null, netLeft, netRight)
                } else {
                    winkStartMs = 0L
                    winkFired = false
                    return BlinkResult(shouldFreeze, 0f, null, netLeft, netRight)
                }
            }

            BlinkClickMode.DWELL_GAZE -> {
                val dist = hypot(cursorX - dwellAnchorX, cursorY - dwellAnchorY)
                val dwellMs = settings.dwellTimeMs
                if (dist > DWELL_RADIUS_NORM) {
                    dwellAnchorX = cursorX
                    dwellAnchorY = cursorY
                    dwellStartMs = nowMs
                    dwellFired = false
                    return BlinkResult(false, 0f, null, netLeft, netRight)
                } else {
                    val elapsed = nowMs - dwellStartMs
                    if (!dwellFired && elapsed >= dwellMs && nowMs - lastClickMs >= COOLDOWN_MS) {
                        dwellFired = true
                        lastClickMs = nowMs
                        return BlinkResult(false, 1f, settings.primaryClickAction, netLeft, netRight)
                    }
                    val prog = if (dwellFired) 0f else (elapsed.toFloat() / dwellMs.toFloat()).coerceIn(0f, 1f)
                    return BlinkResult(false, prog, null, netLeft, netRight)
                }
            }

            BlinkClickMode.FACIAL_GESTURE -> {
                // Google Project Gameface style: Mouth open OR raised eyebrows triggers click
                // with zero interference from eye blinking!
                val gestureScore = max(jawOpenScore, browUpScore * 0.9f)
                if (gestureScore >= 0.42f) {
                    if (exprStartMs == 0L) {
                        exprStartMs = nowMs
                        exprFired = false
                    }
                    val held = nowMs - exprStartMs
                    val prog = (held.toFloat() / 140f).coerceIn(0f, 1f)
                    if (held >= 140L && !exprFired && nowMs - lastClickMs >= COOLDOWN_MS) {
                        exprFired = true
                        lastClickMs = nowMs
                        return BlinkResult(false, 1f, settings.primaryClickAction, netLeft, netRight)
                    }
                    return BlinkResult(false, prog, null, netLeft, netRight)
                } else {
                    exprStartMs = 0L
                    exprFired = false
                    return BlinkResult(false, 0f, null, netLeft, netRight)
                }
            }
        }
    }
}

package com.antigravity.eyemouse.tracking

import android.content.Context
import android.content.SharedPreferences

enum class BlinkClickMode(val id: Int) {
    BOTH_EYES_BLINK(0),
    SINGLE_EYE_WINK(1),
    DWELL_GAZE(2);

    companion object {
        fun fromId(id: Int): BlinkClickMode = entries.firstOrNull { it.id == id } ?: BOTH_EYES_BLINK
    }
}

class EyeControlSettings(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("eye_mouse_prefs", Context.MODE_PRIVATE)

    /** Horizontal sensitivity multiplier (1.0 .. 4.0) */
    var sensitivityX: Float
        get() = prefs.getFloat("sensitivity_x", 2.2f)
        set(value) = prefs.edit().putFloat("sensitivity_x", value).apply()

    /** Vertical sensitivity multiplier (1.0 .. 4.5) */
    var sensitivityY: Float
        get() = prefs.getFloat("sensitivity_y", 2.5f)
        set(value) = prefs.edit().putFloat("sensitivity_y", value).apply()

    /** 0.0 = 100% pure pupil/iris movement, 0.35 = pupil + subtle head-tilt assist */
    var headAssistRatio: Float
        get() = prefs.getFloat("head_assist_ratio", 0.25f)
        set(value) = prefs.edit().putFloat("head_assist_ratio", value).apply()

    /** Minimum eye closure duration in ms to trigger a click (100ms instant .. 400ms deliberate) */
    var blinkMinDurationMs: Long
        get() = prefs.getLong("blink_min_ms", 170L)
        set(value) = prefs.edit().putLong("blink_min_ms", value).apply()

    /** Blink score threshold (0.35 .. 0.75) */
    var blinkThreshold: Float
        get() = prefs.getFloat("blink_threshold", 0.48f)
        set(value) = prefs.edit().putFloat("blink_threshold", value).apply()

    /** Click trigger mode */
    var clickMode: BlinkClickMode
        get() = BlinkClickMode.fromId(prefs.getInt("click_mode", 0))
        set(value) = prefs.edit().putInt("click_mode", value.id).apply()

    /** Calibration center & span in raw gaze feature space */
    var centerGazeX: Float
        get() = prefs.getFloat("cal_cx", 0f)
        set(value) = prefs.edit().putFloat("cal_cx", value).apply()

    var centerGazeY: Float
        get() = prefs.getFloat("cal_cy", 0f)
        set(value) = prefs.edit().putFloat("cal_cy", value).apply()

    var spanGazeX: Float
        get() = prefs.getFloat("cal_sx", 0.22f)
        set(value) = prefs.edit().putFloat("cal_sx", value.coerceAtLeast(0.05f)).apply()

    var spanGazeY: Float
        get() = prefs.getFloat("cal_sy", 0.18f)
        set(value) = prefs.edit().putFloat("cal_sy", value.coerceAtLeast(0.04f)).apply()

    var isCalibrated: Boolean
        get() = prefs.getBoolean("is_calibrated", false)
        set(value) = prefs.edit().putBoolean("is_calibrated", value).apply()

    fun saveCalibration(cx: Float, cy: Float, sx: Float, sy: Float) {
        prefs.edit()
            .putFloat("cal_cx", cx)
            .putFloat("cal_cy", cy)
            .putFloat("cal_sx", sx.coerceAtLeast(0.05f))
            .putFloat("cal_sy", sy.coerceAtLeast(0.04f))
            .putBoolean("is_calibrated", true)
            .apply()
    }

    fun resetCalibration() {
        prefs.edit()
            .putFloat("cal_cx", 0f)
            .putFloat("cal_cy", 0f)
            .putFloat("cal_sx", 0.22f)
            .putFloat("cal_sy", 0.18f)
            .putBoolean("is_calibrated", false)
            .apply()
    }
}

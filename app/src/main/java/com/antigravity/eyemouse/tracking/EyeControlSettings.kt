package com.antigravity.eyemouse.tracking

import android.content.Context
import android.content.SharedPreferences

enum class BlinkClickMode(val id: Int) {
    BOTH_EYES_BLINK(0),
    SINGLE_EYE_WINK(1),
    DWELL_GAZE(2),
    FACIAL_GESTURE(3);

    companion object {
        fun fromId(id: Int): BlinkClickMode = entries.firstOrNull { it.id == id } ?: BOTH_EYES_BLINK
    }
}

enum class TrackingPreset(val id: Int) {
    PRO_SMART_ASSIST(0),     // High accuracy + Smart UI Magnetism + Hybrid 3D Eye/Head
    SOCIAL_REELS_BROWSE(1),  // Smooth browsing + Auto Edge Scroll + Smart Snap
    PURE_PUPIL_LASER(2),     // Pure iris/pupil dominance with minimal head movement
    FREE_GAMING_CANVAS(3);   // Fast raw pointer without UI node snapping

    companion object {
        fun fromId(id: Int): TrackingPreset = entries.firstOrNull { it.id == id } ?: PRO_SMART_ASSIST
    }
}

class EyeControlSettings(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("eye_mouse_pro_prefs", Context.MODE_PRIVATE)

    /** Horizontal sensitivity multiplier (0.8 .. 4.5) */
    var sensitivityX: Float
        get() = prefs.getFloat("sensitivity_x", 2.2f)
        set(value) = prefs.edit().putFloat("sensitivity_x", value).apply()

    /** Vertical sensitivity multiplier (0.8 .. 5.0) */
    var sensitivityY: Float
        get() = prefs.getFloat("sensitivity_y", 2.6f)
        set(value) = prefs.edit().putFloat("sensitivity_y", value).apply()

    /** 0.0 = 100% pure pupil/iris, 0.30 = 3D pupil + natural head pose fusion */
    var headAssistRatio: Float
        get() = prefs.getFloat("head_assist_ratio", 0.28f)
        set(value) = prefs.edit().putFloat("head_assist_ratio", value).apply()

    /** Cursor smoothing strength (0.0 = ultra fast, 1.0 = maximum anti-tremor stabilization) */
    var smoothingStrength: Float
        get() = prefs.getFloat("smoothing_strength", 0.55f)
        set(value) = prefs.edit().putFloat("smoothing_strength", value).apply()

    /** Smart UI Magnetism (iOS 18 style Accessibility button snapping) */
    var smartSnapEnabled: Boolean
        get() = prefs.getBoolean("smart_snap_enabled", true)
        set(value) = prefs.edit().putBoolean("smart_snap_enabled", value).apply()

    /** Snap capture radius in dp (24..80 dp) */
    var smartSnapRadiusDp: Float
        get() = prefs.getFloat("smart_snap_radius_dp", 46f)
        set(value) = prefs.edit().putFloat("smart_snap_radius_dp", value).apply()

    /** Precision 2-stage zoom loupe click mode for tiny non-accessibility targets */
    var precisionZoomEnabled: Boolean
        get() = prefs.getBoolean("precision_zoom_enabled", false)
        set(value) = prefs.edit().putBoolean("precision_zoom_enabled", value).apply()

    /** Hands-free auto scroll when gazing at top/bottom edge zones */
    var autoEdgeScrollEnabled: Boolean
        get() = prefs.getBoolean("auto_edge_scroll", false)
        set(value) = prefs.edit().putBoolean("auto_edge_scroll", value).apply()

    /** Online drift self-correction on confirmed UI button clicks */
    var autoDriftCorrection: Boolean
        get() = prefs.getBoolean("auto_drift_correction", true)
        set(value) = prefs.edit().putBoolean("auto_drift_correction", value).apply()

    /** Minimum eye closure duration in ms to trigger a click (90ms .. 380ms) */
    var blinkMinDurationMs: Long
        get() = prefs.getLong("blink_min_ms", 155L)
        set(value) = prefs.edit().putLong("blink_min_ms", value).apply()

    /** Blink score threshold (0.35 .. 0.75) */
    var blinkThreshold: Float
        get() = prefs.getFloat("blink_threshold", 0.45f)
        set(value) = prefs.edit().putFloat("blink_threshold", value).apply()

    /** Dwell click time in ms (700 .. 2200ms) */
    var dwellTimeMs: Long
        get() = prefs.getLong("dwell_time_ms", 1150L)
        set(value) = prefs.edit().putLong("dwell_time_ms", value).apply()

    /** Click trigger mode */
    var clickMode: BlinkClickMode
        get() = BlinkClickMode.fromId(prefs.getInt("click_mode", 0))
        set(value) = prefs.edit().putInt("click_mode", value.id).apply()

    /** Next/default primary click type (can be switched from floating HUD: Single Tap / Double Tap / Long Press) */
    @Volatile
    var primaryClickAction: ClickAction = ClickAction.SINGLE_TAP

    var rightWinkSecondaryAction: Boolean
        get() = prefs.getBoolean("right_wink_double", true)
        set(value) = prefs.edit().putBoolean("right_wink_double", value).apply()

    /** Serialized 9-point polynomial CalibrationSolver weights */
    var serializedCalibration: String?
        get() = prefs.getString("poly_calibration_v2", null)
        set(value) = prefs.edit().putString("poly_calibration_v2", value).apply()

    var activePreset: TrackingPreset
        get() = TrackingPreset.fromId(prefs.getInt("active_preset", 0))
        set(value) = prefs.edit().putInt("active_preset", value.id).apply()

    fun applyPreset(preset: TrackingPreset) {
        activePreset = preset
        when (preset) {
            TrackingPreset.PRO_SMART_ASSIST -> {
                smartSnapEnabled = true
                smartSnapRadiusDp = 48f
                headAssistRatio = 0.28f
                smoothingStrength = 0.58f
                sensitivityX = 2.2f
                sensitivityY = 2.6f
                autoEdgeScrollEnabled = false
                precisionZoomEnabled = false
            }
            TrackingPreset.SOCIAL_REELS_BROWSE -> {
                smartSnapEnabled = true
                smartSnapRadiusDp = 52f
                headAssistRatio = 0.32f
                smoothingStrength = 0.62f
                sensitivityX = 2.1f
                sensitivityY = 2.5f
                autoEdgeScrollEnabled = true
                precisionZoomEnabled = false
            }
            TrackingPreset.PURE_PUPIL_LASER -> {
                smartSnapEnabled = true
                smartSnapRadiusDp = 42f
                headAssistRatio = 0.05f
                smoothingStrength = 0.65f
                sensitivityX = 2.8f
                sensitivityY = 3.2f
                autoEdgeScrollEnabled = false
            }
            TrackingPreset.FREE_GAMING_CANVAS -> {
                smartSnapEnabled = false
                headAssistRatio = 0.34f
                smoothingStrength = 0.30f
                sensitivityX = 2.5f
                sensitivityY = 2.8f
                autoEdgeScrollEnabled = false
            }
        }
    }
}

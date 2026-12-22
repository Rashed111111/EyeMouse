package com.antigravity.eyemouse

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import android.widget.Button
import android.widget.ProgressBar
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import com.antigravity.eyemouse.service.EyeAccessibilityService
import com.antigravity.eyemouse.service.EyeTrackingForegroundService
import com.antigravity.eyemouse.tracking.BlinkClickMode
import com.antigravity.eyemouse.tracking.EyeControlBus
import com.antigravity.eyemouse.tracking.EyeControlSettings
import com.antigravity.eyemouse.tracking.EyeFrameState
import com.antigravity.eyemouse.tracking.TrackingPreset
import com.antigravity.eyemouse.ui.CalibrationActivity
import com.antigravity.eyemouse.ui.SelfiePupilPreviewView

class MainActivity : AppCompatActivity(), EyeControlBus.Listener {

    private lateinit var settings: EyeControlSettings

    private lateinit var previewView: SelfiePupilPreviewView
    private lateinit var tvFaceStatus: TextView
    private lateinit var tvDiagnostics: TextView
    private lateinit var pbLeftBlink: ProgressBar
    private lateinit var pbRightBlink: ProgressBar
    private lateinit var pbNetSpike: ProgressBar

    private lateinit var tvCameraPermStatus: TextView
    private lateinit var btnGrantCamera: Button
    private lateinit var tvAccessibilityStatus: TextView
    private lateinit var btnOpenAccessibility: Button
    private lateinit var btnUnlockRestricted: Button

    private lateinit var btnToggleTracking: Button
    private lateinit var btnCalibrate: Button
    private lateinit var btnRecenter: Button

    // Presets
    private lateinit var btnPresetPro: Button
    private lateinit var btnPresetSocial: Button
    private lateinit var btnPresetPupil: Button
    private lateinit var btnPresetGaming: Button

    // 2x2 Smart-Snap Test Lab Buttons
    private lateinit var btnLab1: Button
    private lateinit var btnLab2: Button
    private lateinit var btnLab3: Button
    private lateinit var btnLab4: Button
    private lateinit var tvLabScore: TextView
    private var labHits = 0

    // Pro Feature Switches
    private lateinit var swSmartSnap: SwitchCompat
    private lateinit var swPrecisionZoom: SwitchCompat
    private lateinit var swAutoEdgeScroll: SwitchCompat
    private lateinit var swAutoDrift: SwitchCompat

    private lateinit var rgClickMode: RadioGroup
    private lateinit var sbSpeedX: SeekBar
    private lateinit var tvSpeedXVal: TextView
    private lateinit var sbSpeedY: SeekBar
    private lateinit var tvSpeedYVal: TextView
    private lateinit var sbSmoothing: SeekBar
    private lateinit var tvSmoothingVal: TextView
    private lateinit var sbHeadAssist: SeekBar
    private lateinit var tvHeadAssistVal: TextView
    private lateinit var sbBlinkDuration: SeekBar
    private lateinit var tvBlinkDurationVal: TextView

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        refreshPermissionBadges()
        if (hasCameraPermission()) {
            EyeTrackingForegroundService.start(this)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        settings = EyeControlSettings(this)

        bindViews()
        setupControls()
        syncUiFromSettings()
    }

    override fun onResume() {
        super.onResume()
        EyeControlBus.shouldStreamPreviewBitmap = true
        EyeControlBus.register(this)
        refreshPermissionBadges()
        syncUiFromSettings()
        updateTrackingButtonState(EyeControlBus.isCameraTrackingRunning)
    }

    override fun onPause() {
        EyeControlBus.shouldStreamPreviewBitmap = false
        EyeControlBus.unregister(this)
        super.onPause()
    }

    private fun bindViews() {
        previewView = findViewById(R.id.selfiePreviewView)
        tvFaceStatus = findViewById(R.id.tvFaceStatus)
        tvDiagnostics = findViewById(R.id.tvDiagnostics)
        pbLeftBlink = findViewById(R.id.pbLeftBlink)
        pbRightBlink = findViewById(R.id.pbRightBlink)
        pbNetSpike = findViewById(R.id.pbNetSpike)

        tvCameraPermStatus = findViewById(R.id.tvCameraPermStatus)
        btnGrantCamera = findViewById(R.id.btnGrantCamera)
        tvAccessibilityStatus = findViewById(R.id.tvAccessibilityStatus)
        btnOpenAccessibility = findViewById(R.id.btnOpenAccessibility)
        btnUnlockRestricted = findViewById(R.id.btnUnlockRestricted)

        btnToggleTracking = findViewById(R.id.btnToggleTracking)
        btnCalibrate = findViewById(R.id.btnCalibrate)
        btnRecenter = findViewById(R.id.btnRecenter)

        btnPresetPro = findViewById(R.id.btnPresetPro)
        btnPresetSocial = findViewById(R.id.btnPresetSocial)
        btnPresetPupil = findViewById(R.id.btnPresetPupil)
        btnPresetGaming = findViewById(R.id.btnPresetGaming)

        btnLab1 = findViewById(R.id.btnLab1)
        btnLab2 = findViewById(R.id.btnLab2)
        btnLab3 = findViewById(R.id.btnLab3)
        btnLab4 = findViewById(R.id.btnLab4)
        tvLabScore = findViewById(R.id.tvLabScore)

        swSmartSnap = findViewById(R.id.swSmartSnap)
        swPrecisionZoom = findViewById(R.id.swPrecisionZoom)
        swAutoEdgeScroll = findViewById(R.id.swAutoEdgeScroll)
        swAutoDrift = findViewById(R.id.swAutoDrift)

        rgClickMode = findViewById(R.id.rgClickMode)
        sbSpeedX = findViewById(R.id.sbSpeedX)
        tvSpeedXVal = findViewById(R.id.tvSpeedXVal)
        sbSpeedY = findViewById(R.id.sbSpeedY)
        tvSpeedYVal = findViewById(R.id.tvSpeedYVal)
        sbSmoothing = findViewById(R.id.sbSmoothing)
        tvSmoothingVal = findViewById(R.id.tvSmoothingVal)
        sbHeadAssist = findViewById(R.id.sbHeadAssist)
        tvHeadAssistVal = findViewById(R.id.tvHeadAssistVal)
        sbBlinkDuration = findViewById(R.id.sbBlinkDuration)
        tvBlinkDurationVal = findViewById(R.id.tvBlinkDurationVal)
    }

    private fun setupControls() {
        btnGrantCamera.setOnClickListener { requestRequiredPermissions() }

        btnOpenAccessibility.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            Toast.makeText(this, "فعّل «ماوس العين Pro» من القائمة", Toast.LENGTH_LONG).show()
        }

        btnUnlockRestricted.setOnClickListener {
            val intent = Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
            Toast.makeText(
                this,
                "اضغط (⋮) أعلى اليسار/اليمين واختر «السماح بالإعدادات المقيدة»",
                Toast.LENGTH_LONG
            ).show()
        }

        btnToggleTracking.setOnClickListener {
            if (EyeControlBus.isCameraTrackingRunning) {
                EyeTrackingForegroundService.stop(this)
                previewView.clearPreview()
            } else {
                if (!hasCameraPermission()) {
                    requestRequiredPermissions()
                    return@setOnClickListener
                }
                if (!isAccessibilityServiceEnabled()) {
                    Toast.makeText(
                        this,
                        "الكاميرا تعمل — فعّل خدمة «إمكانية الوصول» بالأسفل ليظهر المؤشر والمغناطيس الذكي",
                        Toast.LENGTH_LONG
                    ).show()
                }
                EyeTrackingForegroundService.start(this)
            }
        }

        btnCalibrate.setOnClickListener {
            if (!hasCameraPermission()) {
                requestRequiredPermissions()
                return@setOnClickListener
            }
            startActivity(Intent(this, CalibrationActivity::class.java))
        }

        btnRecenter.setOnClickListener {
            EyeControlBus.requestRecenter()
            Toast.makeText(this, "✅ تم توسيط المؤشر على اتجاه نظرك الحالي", Toast.LENGTH_SHORT).show()
        }

        // Presets
        btnPresetPro.setOnClickListener {
            settings.applyPreset(TrackingPreset.PRO_SMART_ASSIST)
            syncUiFromSettings()
            Toast.makeText(this, "تم تفعيل وضع: الدقة الفائقة + المغناطيس الذكي", Toast.LENGTH_SHORT).show()
        }
        btnPresetSocial.setOnClickListener {
            settings.applyPreset(TrackingPreset.SOCIAL_REELS_BROWSE)
            syncUiFromSettings()
            Toast.makeText(this, "تم تفعيل وضع: التصفح وتيك توك مع تمرير الحواف", Toast.LENGTH_SHORT).show()
        }
        btnPresetPupil.setOnClickListener {
            settings.applyPreset(TrackingPreset.PURE_PUPIL_LASER)
            syncUiFromSettings()
            Toast.makeText(this, "تم تفعيل وضع: تتبع البؤبؤ الخالص", Toast.LENGTH_SHORT).show()
        }
        btnPresetGaming.setOnClickListener {
            settings.applyPreset(TrackingPreset.FREE_GAMING_CANVAS)
            syncUiFromSettings()
            Toast.makeText(this, "تم تفعيل وضع: المؤشر الحر السريع للألعاب", Toast.LENGTH_SHORT).show()
        }

        // 2x2 Smart-Snap Test Playground
        fun registerLabHit(name: String) {
            labHits++
            tvLabScore.text = "✅ إصابة ناجحة على ($name)! إجمالي الضغطات بالعين: $labHits"
        }
        btnLab1.setOnClickListener { registerLabHit("هدف 1 🟢") }
        btnLab2.setOnClickListener { registerLabHit("هدف 2 🔵") }
        btnLab3.setOnClickListener { registerLabHit("هدف 3 🟣") }
        btnLab4.setOnClickListener { registerLabHit("هدف 4 🟠") }

        // Switches
        swSmartSnap.setOnCheckedChangeListener { _, checked -> settings.smartSnapEnabled = checked }
        swPrecisionZoom.setOnCheckedChangeListener { _, checked -> settings.precisionZoomEnabled = checked }
        swAutoEdgeScroll.setOnCheckedChangeListener { _, checked -> settings.autoEdgeScrollEnabled = checked }
        swAutoDrift.setOnCheckedChangeListener { _, checked -> settings.autoDriftCorrection = checked }

        rgClickMode.setOnCheckedChangeListener { _, checkedId ->
            settings.clickMode = when (checkedId) {
                R.id.rbSingleWink -> BlinkClickMode.SINGLE_EYE_WINK
                R.id.rbDwellGaze -> BlinkClickMode.DWELL_GAZE
                R.id.rbFacialGesture -> BlinkClickMode.FACIAL_GESTURE
                else -> BlinkClickMode.BOTH_EYES_BLINK
            }
        }

        sbSpeedX.max = 37 // 0.8x .. 4.5x
        sbSpeedX.setOnSeekBarChangeListener(simpleSeek { p ->
            val v = 0.8f + p / 10f
            settings.sensitivityX = v
            tvSpeedXVal.text = String.format("%.1fx", v)
        })

        sbSpeedY.max = 42 // 0.8x .. 5.0x
        sbSpeedY.setOnSeekBarChangeListener(simpleSeek { p ->
            val v = 0.8f + p / 10f
            settings.sensitivityY = v
            tvSpeedYVal.text = String.format("%.1fx", v)
        })

        sbSmoothing.max = 100
        sbSmoothing.setOnSeekBarChangeListener(simpleSeek { p ->
            settings.smoothingStrength = p / 100f
            tvSmoothingVal.text = "$p%"
        })

        sbHeadAssist.max = 65
        sbHeadAssist.setOnSeekBarChangeListener(simpleSeek { p ->
            settings.headAssistRatio = p / 100f
            updateHeadAssistLabel(p)
        })

        sbBlinkDuration.max = 29 // 90ms .. 380ms
        sbBlinkDuration.setOnSeekBarChangeListener(simpleSeek { p ->
            val ms = 90L + p * 10L
            settings.blinkMinDurationMs = ms
            tvBlinkDurationVal.text = "$ms ms"
        })
    }

    private fun syncUiFromSettings() {
        swSmartSnap.isChecked = settings.smartSnapEnabled
        swPrecisionZoom.isChecked = settings.precisionZoomEnabled
        swAutoEdgeScroll.isChecked = settings.autoEdgeScrollEnabled
        swAutoDrift.isChecked = settings.autoDriftCorrection

        when (settings.clickMode) {
            BlinkClickMode.BOTH_EYES_BLINK -> rgClickMode.check(R.id.rbBothBlink)
            BlinkClickMode.SINGLE_EYE_WINK -> rgClickMode.check(R.id.rbSingleWink)
            BlinkClickMode.DWELL_GAZE -> rgClickMode.check(R.id.rbDwellGaze)
            BlinkClickMode.FACIAL_GESTURE -> rgClickMode.check(R.id.rbFacialGesture)
        }

        sbSpeedX.progress = ((settings.sensitivityX - 0.8f) * 10f).toInt().coerceIn(0, 37)
        tvSpeedXVal.text = String.format("%.1fx", settings.sensitivityX)

        sbSpeedY.progress = ((settings.sensitivityY - 0.8f) * 10f).toInt().coerceIn(0, 42)
        tvSpeedYVal.text = String.format("%.1fx", settings.sensitivityY)

        val sm = (settings.smoothingStrength * 100f).toInt().coerceIn(0, 100)
        sbSmoothing.progress = sm
        tvSmoothingVal.text = "$sm%"

        val ha = (settings.headAssistRatio * 100f).toInt().coerceIn(0, 65)
        sbHeadAssist.progress = ha
        updateHeadAssistLabel(ha)

        sbBlinkDuration.progress = ((settings.blinkMinDurationMs - 90L) / 10L).toInt().coerceIn(0, 29)
        tvBlinkDurationVal.text = "${settings.blinkMinDurationMs} ms"
    }

    private fun updateHeadAssistLabel(percent: Int) {
        tvHeadAssistVal.text = if (percent <= 5) {
            "بؤبؤ خالص"
        } else {
            "بؤبؤ + $percent% رأس 3D"
        }
    }

    private fun simpleSeek(onChanged: (Int) -> Unit) = object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
            if (fromUser) onChanged(progress)
        }
        override fun onStartTrackingTouch(seekBar: SeekBar?) {}
        override fun onStopTrackingTouch(seekBar: SeekBar?) {}
    }

    private fun requestRequiredPermissions() {
        val perms = mutableListOf(Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        permissionLauncher.launch(perms.toTypedArray())
    }

    private fun hasCameraPermission(): Boolean {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun isAccessibilityServiceEnabled(): Boolean {
        if (EyeControlBus.isAccessibilityConnected) return true
        val am = getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
        val enabled = am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
        val expectedClass = EyeAccessibilityService::class.java.name
        return enabled.any { info ->
            val si = info.resolveInfo?.serviceInfo
            si != null && si.packageName == packageName && si.name == expectedClass
        }
    }

    private fun refreshPermissionBadges() {
        val camOk = hasCameraPermission()
        tvCameraPermStatus.text = if (camOk) "✅ الكاميرا الأمامية: جاهزة" else "⚠️ الكاميرا الأمامية: تحتاج موافقة"
        btnGrantCamera.isEnabled = !camOk

        val accOk = isAccessibilityServiceEnabled()
        tvAccessibilityStatus.text = if (accOk) {
            "✅ خدمة المؤشر والمغناطيس الذكي: مفعّلة"
        } else {
            "⚠️ خدمة المؤشر والمغناطيس الذكي: غير مفعّلة بعد"
        }
    }

    private fun updateTrackingButtonState(running: Boolean) {
        if (running) {
            btnToggleTracking.text = "إيقاف ماوس العين Pro"
            btnToggleTracking.setBackgroundColor(ContextCompat.getColor(this, R.color.danger_red))
        } else {
            btnToggleTracking.text = "تشغيل ماوس العين Pro الآن"
            btnToggleTracking.setBackgroundColor(ContextCompat.getColor(this, R.color.accent_emerald))
            tvFaceStatus.text = "الحالة: متوقف"
            tvDiagnostics.text = "FPS: -- | زاوية الرأس 3D: --"
            pbLeftBlink.progress = 0
            pbRightBlink.progress = 0
            pbNetSpike.progress = 0
        }
    }

    override fun onServiceStatusChanged(cameraRunning: Boolean, paused: Boolean) {
        updateTrackingButtonState(cameraRunning)
        refreshPermissionBadges()
    }

    override fun onEyeFrame(state: EyeFrameState) {
        pbLeftBlink.progress = (state.leftBlinkScore * 100).toInt().coerceIn(0, 100)
        pbRightBlink.progress = (state.rightBlinkScore * 100).toInt().coerceIn(0, 100)
        pbNetSpike.progress = (state.netBlinkSpike * 160).toInt().coerceIn(0, 100)

        tvFaceStatus.text = when {
            !state.faceDetected -> "الحالة: وجّه وجهك نحو الكاميرا الأمامية"
            EyeControlBus.isPaused -> "الحالة: وضع القراءة ⏸ (أغمض عينيك 1.5 ثانية للاستئناف)"
            else -> "الحالة: تتبع ثلاثي الأبعاد نشط (${(state.normX * 100).toInt()}%, ${(state.normY * 100).toInt()}%)"
        }

        if (state.faceDetected) {
            val calTag = if (EyeControlBus.calibrationSolver.isFitted) "معايَر 9-نقاط ✓" else "تلقائي"
            tvDiagnostics.text = String.format(
                "%.0f FPS • 3D Yaw %.0f° Pitch %.0f° Roll %.0f° • %s",
                state.fps,
                state.headYawDeg,
                state.headPitchDeg,
                state.headRollDeg,
                calTag
            )
        }
    }

    override fun onPreviewFrame(bitmap: Bitmap, state: EyeFrameState) {
        previewView.updateFrame(bitmap, state)
    }
}

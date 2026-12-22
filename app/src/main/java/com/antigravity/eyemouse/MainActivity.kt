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
import androidx.core.content.ContextCompat
import com.antigravity.eyemouse.service.EyeAccessibilityService
import com.antigravity.eyemouse.service.EyeTrackingForegroundService
import com.antigravity.eyemouse.tracking.BlinkClickMode
import com.antigravity.eyemouse.tracking.EyeControlBus
import com.antigravity.eyemouse.tracking.EyeControlSettings
import com.antigravity.eyemouse.tracking.EyeFrameState
import com.antigravity.eyemouse.ui.CalibrationActivity
import com.antigravity.eyemouse.ui.SelfiePupilPreviewView

class MainActivity : AppCompatActivity(), EyeControlBus.Listener {

    private lateinit var settings: EyeControlSettings

    private lateinit var previewView: SelfiePupilPreviewView
    private lateinit var tvFaceStatus: TextView
    private lateinit var pbLeftBlink: ProgressBar
    private lateinit var pbRightBlink: ProgressBar

    private lateinit var tvCameraPermStatus: TextView
    private lateinit var btnGrantCamera: Button
    private lateinit var tvAccessibilityStatus: TextView
    private lateinit var btnOpenAccessibility: Button
    private lateinit var btnUnlockRestricted: Button

    private lateinit var btnToggleTracking: Button
    private lateinit var btnCalibrate: Button
    private lateinit var btnRecenter: Button
    private lateinit var btnPracticeTarget: Button

    private lateinit var rgClickMode: RadioGroup
    private lateinit var sbSpeedX: SeekBar
    private lateinit var tvSpeedXVal: TextView
    private lateinit var sbSpeedY: SeekBar
    private lateinit var tvSpeedYVal: TextView
    private lateinit var sbHeadAssist: SeekBar
    private lateinit var tvHeadAssistVal: TextView
    private lateinit var sbBlinkDuration: SeekBar
    private lateinit var tvBlinkDurationVal: TextView

    private var practiceClicksCount = 0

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
    }

    override fun onResume() {
        super.onResume()
        EyeControlBus.shouldStreamPreviewBitmap = true
        EyeControlBus.register(this)
        refreshPermissionBadges()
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
        pbLeftBlink = findViewById(R.id.pbLeftBlink)
        pbRightBlink = findViewById(R.id.pbRightBlink)

        tvCameraPermStatus = findViewById(R.id.tvCameraPermStatus)
        btnGrantCamera = findViewById(R.id.btnGrantCamera)
        tvAccessibilityStatus = findViewById(R.id.tvAccessibilityStatus)
        btnOpenAccessibility = findViewById(R.id.btnOpenAccessibility)
        btnUnlockRestricted = findViewById(R.id.btnUnlockRestricted)

        btnToggleTracking = findViewById(R.id.btnToggleTracking)
        btnCalibrate = findViewById(R.id.btnCalibrate)
        btnRecenter = findViewById(R.id.btnRecenter)
        btnPracticeTarget = findViewById(R.id.btnPracticeTarget)

        rgClickMode = findViewById(R.id.rgClickMode)
        sbSpeedX = findViewById(R.id.sbSpeedX)
        tvSpeedXVal = findViewById(R.id.tvSpeedXVal)
        sbSpeedY = findViewById(R.id.sbSpeedY)
        tvSpeedYVal = findViewById(R.id.tvSpeedYVal)
        sbHeadAssist = findViewById(R.id.sbHeadAssist)
        tvHeadAssistVal = findViewById(R.id.tvHeadAssistVal)
        sbBlinkDuration = findViewById(R.id.sbBlinkDuration)
        tvBlinkDurationVal = findViewById(R.id.tvBlinkDurationVal)
    }

    private fun setupControls() {
        btnGrantCamera.setOnClickListener {
            requestRequiredPermissions()
        }

        btnOpenAccessibility.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            Toast.makeText(
                this,
                "ابحث عن «ماوس العين» وقم بتفعيله",
                Toast.LENGTH_LONG
            ).show()
        }

        btnUnlockRestricted.setOnClickListener {
            val intent = Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
            Toast.makeText(
                this,
                "اضغط (⋮) أعلى الشاشة ثم اختر «السماح بالإعدادات المقيدة»",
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
                        "تم فتح الكاميرا للتجربة — فعّل «إمكانية الوصول» بالأسفل ليظهر المؤشر فوق كل التطبيقات",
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
            Toast.makeText(this, "تم توسيط المؤشر على اتجاه نظرك الحالي", Toast.LENGTH_SHORT).show()
        }

        btnPracticeTarget.setOnClickListener {
            practiceClicksCount++
            btnPracticeTarget.text = "نجحت الضغطة بالرمش! (عدد الضغطات: $practiceClicksCount)"
        }

        // Click Mode RadioGroup
        when (settings.clickMode) {
            BlinkClickMode.BOTH_EYES_BLINK -> rgClickMode.check(R.id.rbBothBlink)
            BlinkClickMode.SINGLE_EYE_WINK -> rgClickMode.check(R.id.rbSingleWink)
            BlinkClickMode.DWELL_GAZE -> rgClickMode.check(R.id.rbDwellGaze)
        }
        rgClickMode.setOnCheckedChangeListener { _, checkedId ->
            settings.clickMode = when (checkedId) {
                R.id.rbSingleWink -> BlinkClickMode.SINGLE_EYE_WINK
                R.id.rbDwellGaze -> BlinkClickMode.DWELL_GAZE
                else -> BlinkClickMode.BOTH_EYES_BLINK
            }
        }

        // Horizontal Speed: 1.0x .. 4.0x (progress 0..30)
        sbSpeedX.max = 30
        sbSpeedX.progress = ((settings.sensitivityX - 1.0f) * 10f).toInt().coerceIn(0, 30)
        tvSpeedXVal.text = String.format("%.1fx", settings.sensitivityX)
        sbSpeedX.setOnSeekBarChangeListener(simpleSeek { p ->
            val v = 1.0f + p / 10f
            settings.sensitivityX = v
            tvSpeedXVal.text = String.format("%.1fx", v)
        })

        // Vertical Speed: 1.0x .. 4.5x (progress 0..35)
        sbSpeedY.max = 35
        sbSpeedY.progress = ((settings.sensitivityY - 1.0f) * 10f).toInt().coerceIn(0, 35)
        tvSpeedYVal.text = String.format("%.1fx", settings.sensitivityY)
        sbSpeedY.setOnSeekBarChangeListener(simpleSeek { p ->
            val v = 1.0f + p / 10f
            settings.sensitivityY = v
            tvSpeedYVal.text = String.format("%.1fx", v)
        })

        // Head Assist Ratio: 0% (pure pupil) .. 60% (pupil + head)
        sbHeadAssist.max = 60
        sbHeadAssist.progress = (settings.headAssistRatio * 100f).toInt().coerceIn(0, 60)
        updateHeadAssistLabel(sbHeadAssist.progress)
        sbHeadAssist.setOnSeekBarChangeListener(simpleSeek { p ->
            settings.headAssistRatio = p / 100f
            updateHeadAssistLabel(p)
        })

        // Blink Duration: 100ms .. 380ms (progress 0..28 -> 100 + p*10)
        sbBlinkDuration.max = 28
        sbBlinkDuration.progress = ((settings.blinkMinDurationMs - 100L) / 10L).toInt().coerceIn(0, 28)
        tvBlinkDurationVal.text = "${settings.blinkMinDurationMs} ms"
        sbBlinkDuration.setOnSeekBarChangeListener(simpleSeek { p ->
            val ms = 100L + p * 10L
            settings.blinkMinDurationMs = ms
            tvBlinkDurationVal.text = "$ms ms"
        })
    }

    private fun updateHeadAssistLabel(percent: Int) {
        tvHeadAssistVal.text = if (percent == 0) {
            "البؤبؤ فقط 100%"
        } else {
            "البؤبؤ + $percent% رأس"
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
        tvCameraPermStatus.text = if (camOk) "✅ الكاميرا الأمامية: مفعّلة" else "⚠️ الكاميرا الأمامية: تحتاج موافقة"
        btnGrantCamera.isEnabled = !camOk

        val accOk = isAccessibilityServiceEnabled()
        tvAccessibilityStatus.text = if (accOk) {
            "✅ خدمة المؤشر والضغط (Accessibility): مفعّلة"
        } else {
            "⚠️ خدمة المؤشر والضغط: غير مفعّلة بعد"
        }
    }

    private fun updateTrackingButtonState(running: Boolean) {
        if (running) {
            btnToggleTracking.text = "إيقاف ماوس العين"
            btnToggleTracking.setBackgroundColor(ContextCompat.getColor(this, R.color.danger_red))
        } else {
            btnToggleTracking.text = "تشغيل ماوس العين الآن"
            btnToggleTracking.setBackgroundColor(ContextCompat.getColor(this, R.color.accent_emerald))
            tvFaceStatus.text = "الحالة: متوقف"
            pbLeftBlink.progress = 0
            pbRightBlink.progress = 0
        }
    }

    override fun onServiceStatusChanged(cameraRunning: Boolean, paused: Boolean) {
        updateTrackingButtonState(cameraRunning)
        refreshPermissionBadges()
    }

    override fun onEyeFrame(state: EyeFrameState) {
        pbLeftBlink.progress = (state.leftBlinkScore * 100).toInt().coerceIn(0, 100)
        pbRightBlink.progress = (state.rightBlinkScore * 100).toInt().coerceIn(0, 100)

        tvFaceStatus.text = when {
            !state.faceDetected -> "الحالة: لا يوجد وجه أمام الكاميرا"
            EyeControlBus.isPaused -> "الحالة: متوقف مؤقتاً"
            else -> "الحالة: يتتبع البؤبؤ بنجاح (${(state.normX * 100).toInt()}%, ${(state.normY * 100).toInt()}%)"
        }
    }

    override fun onPreviewFrame(bitmap: Bitmap, state: EyeFrameState) {
        previewView.updateFrame(bitmap, state)
    }
}

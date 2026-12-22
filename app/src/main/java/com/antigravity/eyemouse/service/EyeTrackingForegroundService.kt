package com.antigravity.eyemouse.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.util.Log
import android.util.Size
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import com.antigravity.eyemouse.MainActivity
import com.antigravity.eyemouse.R
import com.antigravity.eyemouse.tracking.EyeControlBus
import com.antigravity.eyemouse.tracking.EyeControlSettings
import com.antigravity.eyemouse.tracking.GazeAnalyzer
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Foreground camera service (Android 14+ foregroundServiceType="camera" compliant)
 * that keeps front selfie camera pupil/blink tracking running smoothly across all apps.
 */
class EyeTrackingForegroundService : LifecycleService() {

    companion object {
        private const val TAG = "EyeTrackingService"
        private const val CHANNEL_ID = "eye_mouse_tracking_channel"
        private const val NOTIFICATION_ID = 4101

        const val ACTION_START = "com.antigravity.eyemouse.action.START"
        const val ACTION_STOP = "com.antigravity.eyemouse.action.STOP"
        const val ACTION_TOGGLE_PAUSE = "com.antigravity.eyemouse.action.TOGGLE_PAUSE"
        const val ACTION_RECENTER = "com.antigravity.eyemouse.action.RECENTER"

        fun start(context: Context) {
            val intent = Intent(context, EyeTrackingForegroundService::class.java).apply {
                action = ACTION_START
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, EyeTrackingForegroundService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }

    private var cameraExecutor: ExecutorService? = null
    private var gazeAnalyzer: GazeAnalyzer? = null
    private var cameraProvider: ProcessCameraProvider? = null
    private var isStarted = false

    private val busListener = object : EyeControlBus.Listener {
        override fun onEyeFrame(state: com.antigravity.eyemouse.tracking.EyeFrameState) {
            if (EyeControlBus.stopRequested) {
                EyeControlBus.stopRequested = false
                stopTrackingAndSelf()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        EyeControlBus.register(busListener)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_STOP -> {
                stopTrackingAndSelf()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_PAUSE -> {
                EyeControlBus.togglePause()
                updateNotification()
                return START_STICKY
            }
            ACTION_RECENTER -> {
                EyeControlBus.requestRecenter()
                return START_STICKY
            }
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "Camera permission missing; stopping service")
            stopTrackingAndSelf()
            return START_NOT_STICKY
        }

        val notification = buildNotification()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                ServiceCompat.startForeground(
                    this,
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to promote camera foreground service", e)
            stopTrackingAndSelf()
            return START_NOT_STICKY
        }

        if (!isStarted) {
            isStarted = true
            EyeControlBus.stopRequested = false
            EyeControlBus.setCameraRunning(true)
            startCameraPipeline()
        }

        return START_STICKY
    }

    private fun startCameraPipeline() {
        val executor = Executors.newSingleThreadExecutor()
        cameraExecutor = executor
        val settings = EyeControlSettings(this)
        val analyzer = GazeAnalyzer(this, settings)
        gazeAnalyzer = analyzer

        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                val provider = future.get()
                cameraProvider = provider

                val resolutionSelector = ResolutionSelector.Builder()
                    .setResolutionStrategy(
                        ResolutionStrategy(
                            Size(480, 640),
                            ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                        )
                    )
                    .build()

                val imageAnalysis = ImageAnalysis.Builder()
                    .setResolutionSelector(resolutionSelector)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                    .build()

                imageAnalysis.setAnalyzer(executor, analyzer)

                provider.unbindAll()
                provider.bindToLifecycle(
                    this,
                    CameraSelector.DEFAULT_FRONT_CAMERA,
                    imageAnalysis
                )
            } catch (e: Exception) {
                Log.e(TAG, "Failed to bind front camera", e)
                stopTrackingAndSelf()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun stopTrackingAndSelf() {
        isStarted = false
        EyeControlBus.setCameraRunning(false)
        try {
            cameraProvider?.unbindAll()
        } catch (_: Exception) {
        }
        gazeAnalyzer?.close()
        gazeAnalyzer = null
        cameraExecutor?.shutdownNow()
        cameraExecutor = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        EyeControlBus.unregister(busListener)
        if (isStarted) {
            EyeControlBus.setCameraRunning(false)
        }
        try {
            cameraProvider?.unbindAll()
        } catch (_: Exception) {
        }
        gazeAnalyzer?.close()
        cameraExecutor?.shutdownNow()
        super.onDestroy()
    }

    private fun updateNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this, 0, openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val recenterPending = PendingIntent.getService(
            this, 1,
            Intent(this, EyeTrackingForegroundService::class.java).apply { action = ACTION_RECENTER },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val pausePending = PendingIntent.getService(
            this, 2,
            Intent(this, EyeTrackingForegroundService::class.java).apply { action = ACTION_TOGGLE_PAUSE },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopPending = PendingIntent.getService(
            this, 3,
            Intent(this, EyeTrackingForegroundService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val paused = EyeControlBus.isPaused
        val statusText = if (paused) {
            "متوقف مؤقتاً — اضغط استئناف لتفعيل الضغط بالرمش"
        } else {
            "نشط الآن — حرّك البؤبؤ لتحريك المؤشر وارمش للضغط"
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_eye_notify)
            .setContentTitle("ماوس العين (EyeMouse)")
            .setContentText(statusText)
            .setContentIntent(openPending)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(0, "توسيط", recenterPending)
            .addAction(0, if (paused) "استئناف" else "إيقاف مؤقت", pausePending)
            .addAction(0, "إيقاف", stopPending)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "تتبع العين والمؤشر",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "إبقاء الكاميرا الأمامية نشطة للتحكم بالمؤشر عبر حركة العين"
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }
}

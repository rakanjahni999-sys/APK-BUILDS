package com.pslive.phone

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min

class CaptureService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val isRunning = AtomicBoolean(false)

    private lateinit var prefs: Prefs
    private lateinit var tcpSender: TcpSender
    private lateinit var translator: TranslatorEngine
    private lateinit var pipeline: TextPipeline

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureJob: Job? = null
    private var consecutiveBlackFrames = 0

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            AppState.setStage(
                DiagnosticStage.CAPTURE,
                StageLevel.WARNING,
                "توقفت جلسة التقاط الشاشة من النظام"
            )
            stopCaptureInternal()
            stopSelf()
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        tcpSender = TcpSender(prefs)
        translator = TranslatorEngine(prefs)
        pipeline = TextPipeline(translator, tcpSender)
        createNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopCaptureInternal()
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_START -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }

                startForegroundCompat()

                if (resultCode != Activity.RESULT_OK || resultData == null) {
                    AppState.setStage(
                        DiagnosticStage.CAPTURE,
                        StageLevel.ERROR,
                        "لم تُمنح صلاحية التقاط الشاشة — حاول مرة أخرى"
                    )
                    stopSelf()
                    return START_NOT_STICKY
                }

                startCapture(resultCode, resultData)
            }

            else -> {
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun startForegroundCompat() {
        val notification = buildNotification("جارٍ التقاط وترجمة شاشة اللعبة إلى الشاشة...")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun startCapture(resultCode: Int, data: Intent) {
        stopCaptureInternal()
        try {
            val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val projection = manager.getMediaProjection(resultCode, data)
            if (projection == null) {
                AppState.setStage(
                    DiagnosticStage.CAPTURE,
                    StageLevel.ERROR,
                    "تعذر إنشاء جلسة MediaProjection"
                )
                stopSelf()
                return
            }

            mediaProjection = projection
            projection.registerCallback(projectionCallback, mainHandler)

            val (rawW, rawH, densityDpi) = getRealDisplaySize()
            val maxDim = 1280
            val scale = if (rawW > maxDim || rawH > maxDim) {
                min(maxDim.toFloat() / rawW.toFloat(), maxDim.toFloat() / rawH.toFloat())
            } else {
                1f
            }
            val capW = max(2, (rawW * scale).toInt() and 1.inv())
            val capH = max(2, (rawH * scale).toInt() and 1.inv())

            val reader = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 2)
            imageReader = reader

            virtualDisplay = projection.createVirtualDisplay(
                "PSLiveCaptureDisplay",
                capW,
                capH,
                densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                mainHandler
            )

            consecutiveBlackFrames = 0
            pipeline.resetTracking()
            isRunning.set(true)
            AppState.setCapturing(true)
            AppState.setStage(
                DiagnosticStage.CAPTURE,
                StageLevel.OK,
                "يعمل الالتقاط الحي (${capW}×${capH}) بمعدل ${prefs.targetFps} إطار/ثانية"
            )

            captureJob = serviceScope.launch {
                if (prefs.translationMode == TranslationMode.ML_KIT || prefs.fallbackToLocal) {
                    translator.ensureLocalModelReady()
                }
                while (isActive && isRunning.get()) {
                    val loopStart = System.currentTimeMillis()
                    val frameBitmap = acquireBitmapFromReader(reader, capW, capH)
                    if (frameBitmap != null) {
                        try {
                            if (isFrameCompletelyBlack(frameBitmap)) {
                                consecutiveBlackFrames++
                                if (consecutiveBlackFrames >= 4) {
                                    AppState.setStage(
                                        DiagnosticStage.CAPTURE,
                                        StageLevel.ERROR,
                                        "تم رصد إطارات سوداء بالكامل! غالباً بسبب حماية FLAG_SECURE (تطبيق PS Remote Play الرسمي يمنع الالتقاط). استخدم PXPlay أو Chiaki للبث المفتوح."
                                    )
                                }
                            } else {
                                if (consecutiveBlackFrames >= 4) {
                                    AppState.setStage(
                                        DiagnosticStage.CAPTURE,
                                        StageLevel.OK,
                                        "تمت استعادة صورة طبيعية — يعمل الالتقاط الحي بنجاح"
                                    )
                                }
                                consecutiveBlackFrames = 0
                                pipeline.processFrame(frameBitmap)
                            }
                        } finally {
                            frameBitmap.recycle()
                        }
                    }

                    val targetIntervalMs = (1000f / prefs.targetFps.coerceIn(1.5f, 3.0f)).toLong()
                    val elapsed = System.currentTimeMillis() - loopStart
                    val waitMs = max(60L, targetIntervalMs - elapsed)
                    delay(waitMs)
                }
            }
        } catch (e: Exception) {
            AppState.setStage(
                DiagnosticStage.CAPTURE,
                StageLevel.ERROR,
                "فشل بدء الالتقاط: ${e.message ?: "خطأ غير معروف"}"
            )
            stopCaptureInternal()
            stopSelf()
        }
    }

    private fun acquireBitmapFromReader(reader: ImageReader, width: Int, height: Int): Bitmap? {
        val image = try {
            reader.acquireLatestImage()
        } catch (_: Exception) {
            null
        } ?: return null

        return try {
            val plane = image.planes.firstOrNull() ?: return null
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * width
            val paddedWidth = width + max(0, rowPadding / pixelStride)

            buffer.rewind()
            val fullBitmap = Bitmap.createBitmap(paddedWidth, height, Bitmap.Config.ARGB_8888)
            fullBitmap.copyPixelsFromBuffer(buffer)

            if (paddedWidth == width) {
                fullBitmap
            } else {
                val cropped = Bitmap.createBitmap(fullBitmap, 0, 0, width, height)
                fullBitmap.recycle()
                cropped
            }
        } catch (_: Exception) {
            null
        } finally {
            image.close()
        }
    }

    private fun isFrameCompletelyBlack(bitmap: Bitmap): Boolean {
        val cols = 20
        val rows = 16
        val stepX = max(1, bitmap.width / cols)
        val stepY = max(1, bitmap.height / rows)
        var maxBrightness = 0
        var sumBrightness = 0L
        var count = 0

        var y = stepY / 2
        while (y < bitmap.height) {
            var x = stepX / 2
            while (x < bitmap.width) {
                val pixel = bitmap.getPixel(x, y)
                val r = Color.red(pixel)
                val g = Color.green(pixel)
                val b = Color.blue(pixel)
                val lum = max(r, max(g, b))
                if (lum > maxBrightness) maxBrightness = lum
                sumBrightness += lum
                count++
                x += stepX
            }
            y += stepY
        }

        if (count == 0) return false
        val avg = sumBrightness.toFloat() / count.toFloat()
        return maxBrightness <= 8 && avg <= 2.0f
    }

    private fun getRealDisplaySize(): Triple<Int, Int, Int> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val densityDpi = resources.displayMetrics.densityDpi
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            Triple(max(1, bounds.width()), max(1, bounds.height()), densityDpi)
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(metrics)
            Triple(max(1, metrics.widthPixels), max(1, metrics.heightPixels), metrics.densityDpi)
        }
    }

    private fun stopCaptureInternal() {
        isRunning.set(false)
        AppState.setCapturing(false)
        captureJob?.cancel()
        captureJob = null

        try {
            virtualDisplay?.release()
        } catch (_: Exception) {
        }
        virtualDisplay = null

        try {
            imageReader?.close()
        } catch (_: Exception) {
        }
        imageReader = null

        try {
            mediaProjection?.unregisterCallback(projectionCallback)
        } catch (_: Exception) {
        }
        try {
            mediaProjection?.stop()
        } catch (_: Exception) {
        }
        mediaProjection = null

        serviceScope.launch {
            tcpSender.sendClear()
        }

        if (AppState.state.value.reports[DiagnosticStage.CAPTURE]?.level != StageLevel.ERROR) {
            AppState.setStage(DiagnosticStage.CAPTURE, StageLevel.IDLE, "تم إيقاف الالتقاط الحي")
        }
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "خدمة الالتقاط والترجمة",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "إشعار مستمر أثناء التقاط شاشة اللعبة وترجمتها"
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val pendingOpen = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = Intent(this, CaptureService::class.java).apply { action = ACTION_STOP }
        val pendingStop = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("مترجم PS Live يعمل")
            .setContentText(text)
            .setContentIntent(pendingOpen)
            .setOngoing(true)
            .addAction(0, "إيقاف", pendingStop)
            .build()
    }

    override fun onDestroy() {
        stopCaptureInternal()
        pipeline.close()
        translator.close()
        serviceScope.launch {
            tcpSender.close()
        }
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "com.pslive.phone.ACTION_START"
        const val ACTION_STOP = "com.pslive.phone.ACTION_STOP"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"
        private const val CHANNEL_ID = "pslive_capture_channel"
        private const val NOTIFICATION_ID = 1001
    }
}

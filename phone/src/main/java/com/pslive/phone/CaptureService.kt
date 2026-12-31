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
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

class CaptureService : Service() {

    private sealed class FrameReadResult {
        data class Ok(val bitmap: Bitmap) : FrameReadResult()
        data object Empty : FrameReadResult()
        data class Error(val reason: String) : FrameReadResult()
    }

    private data class FrameBrightness(
        val maxBrightness: Int,
        val avgBrightness: Float,
        val nonZeroAlphaCount: Int,
        val isCompletelyBlack: Boolean
    )

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val isRunning = AtomicBoolean(false)
    private val isPaused = AtomicBoolean(false)
    private val readerLock = Any()

    private lateinit var prefs: Prefs
    private lateinit var tcpSender: TcpSender
    private lateinit var translator: TranslatorEngine
    private lateinit var pipeline: TextPipeline
    private lateinit var floatingOverlay: FloatingControlOverlay
    private var displayManager: DisplayManager? = null

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureJob: Job? = null
    @Volatile
    private var isSingleAppSession: Boolean = false
    @Volatile
    private var lastContentResizeAtMs: Long = 0L
    @Volatile
    private var pendingResizeW: Int = 0
    @Volatile
    private var pendingResizeH: Int = 0
    private var stopJob: Job? = null
    private val clearSentForStop = AtomicBoolean(false)

    @Volatile
    private var captureWidth: Int = 0

    @Volatile
    private var captureHeight: Int = 0

    @Volatile
    private var captureDensityDpi: Int = 0

    private var rowScratchBuffer: ByteArray? = null
    private var tightPixelBuffer: ByteBuffer? = null

    private var consecutiveBlackFrames = 0
    private var validFramesCount = 0
    private var readErrorsCount = 0
    private var consecutiveNullPolls = 0
    private var lastFrameWidth = 0
    private var lastFrameHeight = 0
    private var lastMaxBrightness = 0
    private var contentVisible = true

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            AppState.setStage(
                DiagnosticStage.CAPTURE,
                StageLevel.WARNING,
                "توقفت جلسة التقاط الشاشة من النظام"
            )
            AppState.updateFrameDiagnostic(
                FrameDiagnostic(
                    health = FrameHealth.IDLE,
                    detail = "انتهت جلسة التقاط الشاشة من النظام — أعد التشغيل عند الحاجة.",
                    frameWidth = lastFrameWidth,
                    frameHeight = lastFrameHeight,
                    maxBrightness = lastMaxBrightness,
                    blackFramesStreak = consecutiveBlackFrames,
                    validFramesCount = validFramesCount,
                    readErrorsCount = readErrorsCount,
                    updatedAtMs = System.currentTimeMillis()
                )
            )
            stopCaptureAndClearThenStopSelf()
        }

        override fun onCapturedContentResize(width: Int, height: Int) {
            if (width <= 0 || height <= 0) return
            isSingleAppSession = true
            lastContentResizeAtMs = System.currentTimeMillis()
            pendingResizeW = width
            pendingResizeH = height
            mainHandler.post {
                if (virtualDisplay != null) {
                    resizeCaptureSurface(width, height)
                }
            }
        }

        override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
            isSingleAppSession = true
            contentVisible = isVisible
            if (!isRunning.get()) return
            if (!isVisible) {
                AppState.updateFrameDiagnostic(
                    FrameDiagnostic(
                        health = FrameHealth.NO_FRAMES,
                        detail = "تطبيق البث في الخلفية مؤقتاً — ارجع إلى Momiji أو Asobi لاستئناف القراءة تلقائياً.",
                        frameWidth = lastFrameWidth,
                        frameHeight = lastFrameHeight,
                        maxBrightness = lastMaxBrightness,
                        blackFramesStreak = consecutiveBlackFrames,
                        validFramesCount = validFramesCount,
                        readErrorsCount = readErrorsCount,
                        updatedAtMs = System.currentTimeMillis()
                    )
                )
            }
        }
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            if (!isRunning.get()) return
            mainHandler.postDelayed({
                if (!isRunning.get()) return@postDelayed
                // If onCapturedContentResize did not already handle this orientation change, sync VirtualDisplay
                if (System.currentTimeMillis() - lastContentResizeAtMs < 350L) return@postDelayed
                val (rawW, rawH, _) = getRealDisplaySize()
                val curLandscape = captureWidth > captureHeight
                val newLandscape = rawW > rawH
                if (curLandscape != newLandscape || abs(rawW - lastFrameWidth) > 250) {
                    resizeCaptureSurface(rawW, rawH)
                }
            }, 260L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        tcpSender = TcpSender(prefs)
        translator = TranslatorEngine(this, prefs)
        pipeline = TextPipeline(translator, tcpSender, prefs)
        displayManager = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        floatingOverlay = FloatingControlOverlay(
            context = this,
            prefs = prefs,
            onTogglePause = {
                if (isPaused.get()) resumeCapture() else pauseCapture()
            },
            onStopSession = {
                stopCaptureAndClearThenStopSelf()
            }
        )
        createNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopCaptureAndClearThenStopSelf()
                return START_NOT_STICKY
            }

            ACTION_PAUSE -> {
                if (isRunning.get()) {
                    pauseCapture()
                }
                return START_NOT_STICKY
            }

            ACTION_RESUME -> {
                if (isRunning.get()) {
                    resumeCapture()
                }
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
                    AppState.updateFrameDiagnostic(
                        FrameDiagnostic(
                            health = FrameHealth.STALLED,
                            detail = "فشل بدء الالتقاط لأن النظام لم يمنح إذن MediaProjection.",
                            updatedAtMs = System.currentTimeMillis()
                        )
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
                AppState.updateFrameDiagnostic(
                    FrameDiagnostic(
                        health = FrameHealth.STALLED,
                        detail = "أعاد النظام جلسة MediaProjection فارغة — أعد المحاولة.",
                        updatedAtMs = System.currentTimeMillis()
                    )
                )
                stopSelf()
                return
            }

            mediaProjection = projection
            projection.registerCallback(projectionCallback, mainHandler)

            val (rawW, rawH, densityDpi) = getRealDisplaySize()
            val (capW, capH) = computeScaledEvenSize(rawW, rawH)
            captureWidth = capW
            captureHeight = capH
            captureDensityDpi = densityDpi

            val reader = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, IMAGE_READER_MAX_IMAGES)
            synchronized(readerLock) {
                imageReader = reader
            }

            // Use VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR only (never VIRTUAL_DISPLAY_FLAG_SECURE)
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
            validFramesCount = 0
            readErrorsCount = 0
            consecutiveNullPolls = 0
            lastFrameWidth = capW
            lastFrameHeight = capH
            lastMaxBrightness = 0
            contentVisible = true
            isSingleAppSession = false
            lastContentResizeAtMs = 0L

            pipeline.resetTracking()
            stopJob?.cancel()
            stopJob = null
            clearSentForStop.set(false)
            isPaused.set(false)
            isRunning.set(true)
            try {
                displayManager?.registerDisplayListener(displayListener, mainHandler)
            } catch (_: Exception) {
            }
            if (pendingResizeW > 0 && pendingResizeH > 0) {
                val pw = pendingResizeW
                val ph = pendingResizeH
                pendingResizeW = 0
                pendingResizeH = 0
                mainHandler.post { resizeCaptureSurface(pw, ph) }
            }
            AppState.setCapturing(true)
            AppState.setPaused(false)
            updateNotification(paused = false)
            floatingOverlay.show(paused = false)
            AppState.setStage(
                DiagnosticStage.CAPTURE,
                StageLevel.OK,
                "يعمل الالتقاط الحي (${capW}×${capH}) بمعدل ${prefs.targetFps} إطار/ثانية"
            )
            AppState.updateFrameDiagnostic(
                FrameDiagnostic(
                    health = FrameHealth.WAITING,
                    detail = "بدأت الجلسة بدقة ${capW}×${capH} — بانتظار وصول أول إطار من الشاشة...",
                    frameWidth = capW,
                    frameHeight = capH,
                    updatedAtMs = System.currentTimeMillis()
                )
            )

            captureJob = serviceScope.launch {
                if (prefs.translationMode == TranslationMode.ML_KIT || prefs.fallbackToLocal) {
                    translator.ensureLocalModelReady()
                }
                while (isActive && isRunning.get()) {
                    val loopStart = System.currentTimeMillis()
                    if (isPaused.get()) {
                        delay(180L)
                        continue
                    }
                    // In full-screen mode only, pause OCR while our own MainActivity UI is on top
                    // In single-app mode (Momiji / Asobi), Android captures ONLY the chosen app, so never skip!
                    if (AppState.isMainUiVisible && !isSingleAppSession) {
                        delay(180L)
                        continue
                    }
                    when (val result = acquireLatestFrameSafe()) {
                        is FrameReadResult.Ok -> {
                            consecutiveNullPolls = 0
                            val frameBitmap = result.bitmap
                            try {
                                lastFrameWidth = frameBitmap.width
                                lastFrameHeight = frameBitmap.height
                                val stats = analyzeFrameBrightness(frameBitmap)
                                lastMaxBrightness = stats.maxBrightness

                                if (stats.isCompletelyBlack) {
                                    consecutiveBlackFrames++
                                    pipeline.onBlackFrame()
                                    if (consecutiveBlackFrames >= BLACK_FRAME_THRESHOLD) {
                                        val reason = if (stats.nonZeroAlphaCount == 0) {
                                            "وصلت إطارات فارغة تماماً (RGBA=0). قد يكون مصدر العرض محجوباً أو لم يُختر مشاركة الشاشة الكاملة."
                                        } else {
                                            "وصلت $consecutiveBlackFrames إطارات سوداء بالكامل (أقصى إضاءة ${stats.maxBrightness}/255). إذا كنت تستخدم تطبيق PS Remote Play الرسمي فإنه يحجب التصوير — استخدم Momiji أو Asobi."
                                        }
                                        AppState.setStage(
                                            DiagnosticStage.CAPTURE,
                                            StageLevel.ERROR,
                                            reason
                                        )
                                        AppState.updateFrameDiagnostic(
                                            FrameDiagnostic(
                                                health = FrameHealth.BLACK_SECURE,
                                                detail = reason,
                                                frameWidth = frameBitmap.width,
                                                frameHeight = frameBitmap.height,
                                                maxBrightness = stats.maxBrightness,
                                                blackFramesStreak = consecutiveBlackFrames,
                                                validFramesCount = validFramesCount,
                                                readErrorsCount = readErrorsCount,
                                                updatedAtMs = System.currentTimeMillis()
                                            )
                                        )
                                    }
                                } else {
                                    val recovered = consecutiveBlackFrames >= BLACK_FRAME_THRESHOLD
                                    consecutiveBlackFrames = 0
                                    validFramesCount++
                                    if (recovered || validFramesCount == 1) {
                                        AppState.setStage(
                                            DiagnosticStage.CAPTURE,
                                            StageLevel.OK,
                                            "تصل الإطارات السليمة (${frameBitmap.width}×${frameBitmap.height}) — يعمل الالتقاط الحي بنجاح"
                                        )
                                    }
                                    AppState.updateFrameDiagnostic(
                                        FrameDiagnostic(
                                            health = FrameHealth.OK,
                                            detail = "إطارات سليمة (${frameBitmap.width}×${frameBitmap.height}) — أقصى إضاءة ${stats.maxBrightness}/255",
                                            frameWidth = frameBitmap.width,
                                            frameHeight = frameBitmap.height,
                                            maxBrightness = stats.maxBrightness,
                                            blackFramesStreak = 0,
                                            validFramesCount = validFramesCount,
                                            readErrorsCount = readErrorsCount,
                                            updatedAtMs = System.currentTimeMillis()
                                        )
                                    )
                                    pipeline.processFrame(frameBitmap)
                                }
                            } finally {
                                frameBitmap.recycle()
                            }
                        }

                        is FrameReadResult.Empty -> {
                            consecutiveNullPolls++
                            // Gentle Samsung One UI / Android 14 single-app recovery: if no frames arrived yet
                            // after 6 polls while content is visible, re-attach the VirtualDisplay surface once
                            if (validFramesCount == 0 && contentVisible && consecutiveNullPolls == 6) {
                                mainHandler.post { rebindVirtualDisplaySurface() }
                            }
                            if (validFramesCount == 0 && consecutiveBlackFrames == 0 && consecutiveNullPolls >= NO_FRAME_WARN_POLLS) {
                                val reason = if (!contentVisible) {
                                    "لم يصل أي إطار لأن محتوى الالتقاط مخفي حالياً — اختر مشاركة الشاشة الكاملة عند منح الإذن."
                                } else {
                                    "لم يصل أي إطار جديد من ImageReader بعد الانتظار — حرّك الشاشة أو أعد تشغيل الالتقاط مع اختيار الشاشة الكاملة."
                                }
                                AppState.setStage(DiagnosticStage.CAPTURE, StageLevel.WARNING, reason)
                                AppState.updateFrameDiagnostic(
                                    FrameDiagnostic(
                                        health = FrameHealth.NO_FRAMES,
                                        detail = reason,
                                        frameWidth = captureWidth,
                                        frameHeight = captureHeight,
                                        maxBrightness = lastMaxBrightness,
                                        blackFramesStreak = consecutiveBlackFrames,
                                        validFramesCount = validFramesCount,
                                        readErrorsCount = readErrorsCount,
                                        updatedAtMs = System.currentTimeMillis()
                                    )
                                )
                            }
                        }

                        is FrameReadResult.Error -> {
                            readErrorsCount++
                            AppState.setStage(
                                DiagnosticStage.CAPTURE,
                                StageLevel.ERROR,
                                "خطأ قراءة إطار من ImageReader: ${result.reason}"
                            )
                            AppState.updateFrameDiagnostic(
                                FrameDiagnostic(
                                    health = FrameHealth.STALLED,
                                    detail = "تعذرت قراءة الإطار (${result.reason}) — تم رصد $readErrorsCount خطأ.",
                                    frameWidth = captureWidth,
                                    frameHeight = captureHeight,
                                    maxBrightness = lastMaxBrightness,
                                    blackFramesStreak = consecutiveBlackFrames,
                                    validFramesCount = validFramesCount,
                                    readErrorsCount = readErrorsCount,
                                    updatedAtMs = System.currentTimeMillis()
                                )
                            )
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
            AppState.updateFrameDiagnostic(
                FrameDiagnostic(
                    health = FrameHealth.STALLED,
                    detail = "فشل تهيئة MediaProjection/VirtualDisplay: ${e.message ?: "خطأ غير معروف"}",
                    updatedAtMs = System.currentTimeMillis()
                )
            )
            stopCaptureInternal()
            stopSelf()
        }
    }

    private fun rebindVirtualDisplaySurface() {
        val vd = virtualDisplay ?: return
        synchronized(readerLock) {
            val reader = imageReader ?: return
            try {
                vd.surface = null
                vd.surface = reader.surface
            } catch (_: Exception) {
            }
        }
    }

    private fun resizeCaptureSurface(newRawWidth: Int, newRawHeight: Int) {
        val vd = virtualDisplay ?: return
        val (newW, newH) = computeScaledEvenSize(newRawWidth, newRawHeight)
        if (newW == captureWidth && newH == captureHeight) return

        try {
            val newReader = ImageReader.newInstance(newW, newH, PixelFormat.RGBA_8888, IMAGE_READER_MAX_IMAGES)
            val oldReader: ImageReader?
            synchronized(readerLock) {
                oldReader = imageReader
                // Safe Samsung One UI / Android 14 sequence: detach surface -> resize -> attach new surface -> close old
                try {
                    vd.surface = null
                } catch (_: Exception) {
                }
                vd.resize(newW, newH, captureDensityDpi)
                vd.surface = newReader.surface
                imageReader = newReader
                captureWidth = newW
                captureHeight = newH
                rowScratchBuffer = null
                tightPixelBuffer = null
            }
            mainHandler.postDelayed({
                try {
                    oldReader?.close()
                } catch (_: Exception) {
                }
            }, 150L)
            lastFrameWidth = newW
            lastFrameHeight = newH
            consecutiveBlackFrames = 0
            consecutiveNullPolls = 0
            pipeline.onSurfaceResized()
            AppState.setStage(
                DiagnosticStage.CAPTURE,
                StageLevel.OK,
                "تم تحديث أبعاد الالتقاط تلقائياً (${newW}×${newH})"
            )
        } catch (e: Exception) {
            readErrorsCount++
            AppState.updateFrameDiagnostic(
                FrameDiagnostic(
                    health = FrameHealth.STALLED,
                    detail = "فشل تغيير أبعاد سطح الالتقاط عند تدوير الشاشة: ${e.message ?: "خطأ"}",
                    frameWidth = captureWidth,
                    frameHeight = captureHeight,
                    validFramesCount = validFramesCount,
                    readErrorsCount = readErrorsCount,
                    updatedAtMs = System.currentTimeMillis()
                )
            )
        }
    }

    private fun acquireLatestFrameSafe(): FrameReadResult {
        synchronized(readerLock) {
            val reader = imageReader ?: return FrameReadResult.Empty
            val image = try {
                reader.acquireLatestImage()
            } catch (e: IllegalStateException) {
                return FrameReadResult.Error(e.message ?: "ImageReader مغلق أو مشغول")
            } catch (e: Exception) {
                return FrameReadResult.Error(e.message ?: "فشل acquireLatestImage")
            } ?: return FrameReadResult.Empty

            return try {
                val plane = image.planes.firstOrNull()
                    ?: return FrameReadResult.Error("لا توجد قناة بيانات RGBA")
                val imgW = image.width
                val imgH = image.height
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride

                if (imgW <= 0 || imgH <= 0 || pixelStride <= 0 || rowStride <= 0) {
                    return FrameReadResult.Error("أبعاد أو stride غير صالحة (${imgW}×${imgH})")
                }

                val buffer = plane.buffer
                buffer.rewind()
                val rowBytes = imgW * pixelStride
                val rowPadding = rowStride - rowBytes

                if (rowPadding == 0) {
                    val bitmap = Bitmap.createBitmap(imgW, imgH, Bitmap.Config.ARGB_8888)
                    bitmap.copyPixelsFromBuffer(buffer)
                    FrameReadResult.Ok(bitmap)
                } else if (rowPadding > 0 && rowPadding % pixelStride == 0) {
                    val paddedWidth = imgW + (rowPadding / pixelStride)
                    val requiredBytes = paddedWidth.toLong() * imgH.toLong() * pixelStride.toLong()
                    if (buffer.remaining().toLong() >= requiredBytes) {
                        val fullBitmap = Bitmap.createBitmap(paddedWidth, imgH, Bitmap.Config.ARGB_8888)
                        fullBitmap.copyPixelsFromBuffer(buffer)
                        val cropped = Bitmap.createBitmap(fullBitmap, 0, 0, imgW, imgH)
                        fullBitmap.recycle()
                        FrameReadResult.Ok(cropped)
                    } else {
                        copyRowsTightly(buffer, imgW, imgH, rowBytes, rowStride)
                    }
                } else if (rowPadding > 0) {
                    copyRowsTightly(buffer, imgW, imgH, rowBytes, rowStride)
                } else {
                    FrameReadResult.Error("rowStride أصغر من عرض الصف ($rowStride < $rowBytes)")
                }
            } catch (e: Exception) {
                FrameReadResult.Error(e.message ?: "خطأ تحويل الإطار إلى Bitmap")
            } finally {
                try {
                    image.close()
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun copyRowsTightly(
        src: ByteBuffer,
        width: Int,
        height: Int,
        rowBytes: Int,
        rowStride: Int
    ): FrameReadResult {
        val totalBytes = rowBytes * height
        val scratch = rowScratchBuffer?.takeIf { it.size >= rowBytes }
            ?: ByteArray(rowBytes).also { rowScratchBuffer = it }
        val dst = tightPixelBuffer?.takeIf { it.capacity() >= totalBytes }
            ?: ByteBuffer.allocateDirect(totalBytes).also { tightPixelBuffer = it }

        dst.clear()
        val limit = src.limit()
        for (row in 0 until height) {
            val offset = row * rowStride
            if (offset + rowBytes > limit) {
                return FrameReadResult.Error("بيانات الصورة غير مكتملة عند الصف $row")
            }
            src.position(offset)
            src.get(scratch, 0, rowBytes)
            dst.put(scratch, 0, rowBytes)
        }
        dst.flip()

        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.copyPixelsFromBuffer(dst)
        return FrameReadResult.Ok(bitmap)
    }

    private fun analyzeFrameBrightness(bitmap: Bitmap): FrameBrightness {
        val cols = 20
        val rows = 16
        val stepX = max(1, bitmap.width / cols)
        val stepY = max(1, bitmap.height / rows)
        var maxBrightness = 0
        var sumBrightness = 0L
        var nonZeroAlpha = 0
        var count = 0

        var y = stepY / 2
        while (y < bitmap.height) {
            var x = stepX / 2
            while (x < bitmap.width) {
                val pixel = bitmap.getPixel(x, y)
                val a = Color.alpha(pixel)
                val r = Color.red(pixel)
                val g = Color.green(pixel)
                val b = Color.blue(pixel)
                if (a > 0) nonZeroAlpha++
                val lum = max(r, max(g, b))
                if (lum > maxBrightness) maxBrightness = lum
                sumBrightness += lum
                count++
                x += stepX
            }
            y += stepY
        }

        if (count == 0) {
            return FrameBrightness(0, 0f, 0, false)
        }
        val avg = sumBrightness.toFloat() / count.toFloat()
        val isBlack = nonZeroAlpha == 0 || (maxBrightness <= 8 && avg <= 2.0f)
        return FrameBrightness(maxBrightness, avg, nonZeroAlpha, isBlack)
    }

    private fun computeScaledEvenSize(rawW: Int, rawH: Int): Pair<Int, Int> {
        val safeW = max(2, rawW)
        val safeH = max(2, rawH)
        val maxDim = if (safeH > safeW) 1600 else 1280
        val scale = if (safeW > maxDim || safeH > maxDim) {
            min(maxDim.toFloat() / safeW.toFloat(), maxDim.toFloat() / safeH.toFloat())
        } else {
            1f
        }
        val capW = max(2, (safeW * scale).toInt() and 1.inv())
        val capH = max(2, (safeH * scale).toInt() and 1.inv())
        return capW to capH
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
        isPaused.set(false)
        isSingleAppSession = false
        pendingResizeW = 0
        pendingResizeH = 0
        RemotePlayAutoClickerService.disarm()
        try {
            displayManager?.unregisterDisplayListener(displayListener)
        } catch (_: Exception) {
        }
        floatingOverlay.hide()
        AppState.setCapturing(false)
        AppState.setPaused(false)
        captureJob?.cancel()
        captureJob = null
        pipeline.resetTracking()
        translator.flushGameMemory()

        try {
            virtualDisplay?.release()
        } catch (_: Exception) {
        }
        virtualDisplay = null

        synchronized(readerLock) {
            try {
                imageReader?.close()
            } catch (_: Exception) {
            }
            imageReader = null
            rowScratchBuffer = null
            tightPixelBuffer = null
        }

        try {
            mediaProjection?.unregisterCallback(projectionCallback)
        } catch (_: Exception) {
        }
        try {
            mediaProjection?.stop()
        } catch (_: Exception) {
        }
        mediaProjection = null

        if (AppState.state.value.reports[DiagnosticStage.CAPTURE]?.level != StageLevel.ERROR) {
            AppState.setStage(DiagnosticStage.CAPTURE, StageLevel.IDLE, "تم إيقاف الالتقاط الحي")
        }
        if (AppState.state.value.frameDiagnostic.health != FrameHealth.BLACK_SECURE &&
            AppState.state.value.frameDiagnostic.health != FrameHealth.STALLED
        ) {
            AppState.updateFrameDiagnostic(
                FrameDiagnostic(
                    health = FrameHealth.IDLE,
                    detail = "الالتقاط متوقف حالياً.",
                    frameWidth = lastFrameWidth,
                    frameHeight = lastFrameHeight,
                    maxBrightness = lastMaxBrightness,
                    blackFramesStreak = consecutiveBlackFrames,
                    validFramesCount = validFramesCount,
                    readErrorsCount = readErrorsCount,
                    updatedAtMs = System.currentTimeMillis()
                )
            )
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

    private fun pauseCapture() {
        if (!isRunning.get() || isPaused.getAndSet(true)) return
        AppState.setPaused(true)
        updateNotification(paused = true)
        floatingOverlay.updatePaused(true)
        AppState.setStage(
            DiagnosticStage.CAPTURE,
            StageLevel.WARNING,
            "الترجمة متوقفة مؤقتاً — اضغط «تشغيل» من الإشعار أو التطبيق للمتابعة"
        )
        serviceScope.launch(Dispatchers.IO) {
            pipeline.pauseAndClear()
        }
    }

    private fun resumeCapture() {
        if (!isRunning.get() || !isPaused.getAndSet(false)) return
        AppState.setPaused(false)
        pipeline.resumeFromPause()
        updateNotification(paused = false)
        floatingOverlay.updatePaused(false)
        AppState.setStage(
            DiagnosticStage.CAPTURE,
            StageLevel.OK,
            "تم استئناف الترجمة الحية بنجاح"
        )
    }

    private fun updateNotification(paused: Boolean) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val text = if (paused) {
            "الترجمة متوقفة مؤقتاً — اضغط تشغيل للمتابعة فوراً"
        } else {
            "جارٍ التقاط وترجمة شاشة اللعبة إلى الشاشة..."
        }
        manager.notify(NOTIFICATION_ID, buildNotification(text, paused))
    }

    private fun buildNotification(text: String, paused: Boolean = false): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val pendingOpen = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val toggleActionIntent = Intent(this, CaptureService::class.java).apply {
            action = if (paused) ACTION_RESUME else ACTION_PAUSE
        }
        val pendingToggle = PendingIntent.getService(
            this,
            if (paused) 2 else 3,
            toggleActionIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = Intent(this, CaptureService::class.java).apply { action = ACTION_STOP }
        val pendingStop = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title = if (paused) "مترجم PS Live (متوقف مؤقتاً)" else "مترجم PS Live يعمل"
        val toggleLabel = if (paused) "▶ تشغيل" else "⏸ إيقاف مؤقت"

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(pendingOpen)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(0, toggleLabel, pendingToggle)
            .addAction(0, "إنهاء", pendingStop)
            .build()
    }

    private fun stopCaptureAndClearThenStopSelf() {
        stopCaptureInternal()
        stopJob?.cancel()
        stopJob = serviceScope.launch(Dispatchers.IO) {
            try {
                // Brief pause lets any cancelling OCR/TCP send finish cleanly before sending final clear
                delay(40L)
                val first = withTimeoutOrNull(900L) { tcpSender.sendClear() }
                if (first?.ok != true) {
                    delay(100L)
                    withTimeoutOrNull(900L) { tcpSender.sendClear() }
                }
                clearSentForStop.set(true)
            } catch (_: Exception) {
            } finally {
                mainHandler.post {
                    stopSelf()
                }
            }
        }
    }

    override fun onDestroy() {
        stopCaptureInternal()
        pipeline.close()
        translator.close()
        if (!clearSentForStop.get()) {
            try {
                runBlocking(Dispatchers.IO) {
                    withTimeoutOrNull(750L) {
                        tcpSender.sendClear()
                    }
                }
            } catch (_: Exception) {
            }
        }
        try {
            runBlocking(Dispatchers.IO) {
                withTimeoutOrNull(300L) {
                    tcpSender.close()
                }
            }
        } catch (_: Exception) {
        }
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "com.pslive.phone.ACTION_START"
        const val ACTION_STOP = "com.pslive.phone.ACTION_STOP"
        const val ACTION_PAUSE = "com.pslive.phone.ACTION_PAUSE"
        const val ACTION_RESUME = "com.pslive.phone.ACTION_RESUME"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"
        private const val IMAGE_READER_MAX_IMAGES = 4
        private const val BLACK_FRAME_THRESHOLD = 8
        private const val NO_FRAME_WARN_POLLS = 12
        private const val CHANNEL_ID = "pslive_capture_channel"
        private const val NOTIFICATION_ID = 1001
    }
}

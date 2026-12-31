package com.pslive.tv

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max

class OverlayServerService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val isServerRunning = AtomicBoolean(false)
    private val activeBlocksCount = AtomicInteger(0)
    private val currentBgOpacity = AtomicInteger(100)
    private val pendingBlocks = AtomicReference<List<TvSubtitleBlock>>(emptyList())

    private var windowManager: WindowManager? = null
    private var overlayContainer: FrameLayout? = null
    private var overlayView: OverlayView? = null
    private var isOverlayAttached = false

    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val sp = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        currentBgOpacity.set(sp.getInt(KEY_BG_OPACITY, 100).coerceIn(0, 100))
        createNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundCompat()

        when (intent?.action) {
            ACTION_STOP -> {
                stopServerAndOverlay()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_TEST_SUBTITLE -> {
                ensureOverlayAttached()
                startServerIfNeeded()
                showBuiltInTestSubtitle()
            }

            ACTION_CLEAR -> {
                clearOverlayBlocks()
            }

            ACTION_ENSURE_OVERLAY -> {
                ensureOverlayAttached()
                startServerIfNeeded()
            }

            else -> {
                ensureOverlayAttached()
                startServerIfNeeded()
            }
        }
        return START_STICKY
    }

    private fun startForegroundCompat() {
        val notification = buildNotification("خادم الترجمة يعمل على المنفذ $PORT")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun ensureOverlayAttached() {
        val granted = Settings.canDrawOverlays(this)
        TvState.updateOverlayPermission(granted)

        if (!granted) {
            TvState.setStage(
                DiagnosticStage.DISPLAY,
                StageLevel.ERROR,
                "صلاحية الظهور فوق التطبيقات غير مفعلة — افتح الصلاحية أو نفّذ أمر ADB المعروض"
            )
            refreshServerState()
            return
        }

        mainHandler.post {
            if (isOverlayAttached && overlayView != null) {
                overlayView?.setBgOpacity(currentBgOpacity.get())
                refreshServerState()
                return@post
            }
            try {
                val initialOpacity = currentBgOpacity.get().coerceIn(0, 100)
                val view = OverlayView(applicationContext).apply {
                    layoutDirection = View.LAYOUT_DIRECTION_LTR
                    alpha = 1.0f
                    clipToOutline = false
                    setLayerType(View.LAYER_TYPE_NONE, null)
                    setBackgroundColor(android.graphics.Color.TRANSPARENT)
                    setBgOpacity(initialOpacity)
                }
                val container = FrameLayout(applicationContext).apply {
                    layoutDirection = View.LAYOUT_DIRECTION_LTR
                    alpha = 1.0f
                    setLayerType(View.LAYER_TYPE_NONE, null)
                    clipChildren = false
                    clipToPadding = false
                    setBackgroundColor(android.graphics.Color.TRANSPARENT)
                    addView(
                        view,
                        FrameLayout.LayoutParams(
                            FrameLayout.LayoutParams.MATCH_PARENT,
                            FrameLayout.LayoutParams.MATCH_PARENT
                        )
                    )
                }
                val params = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.LEFT
                    alpha = 1.0f
                    dimAmount = 0f
                }
                windowManager?.addView(container, params)
                overlayContainer = container
                overlayView = view
                isOverlayAttached = true
                val queued = pendingBlocks.get()
                if (queued.isNotEmpty()) {
                    view.updateBlocks(queued)
                }
                TvState.setStage(
                    DiagnosticStage.DISPLAY,
                    StageLevel.OK,
                    "طبقة الترجمة جاهزة فوق الشاشة ومدخل HDMI (v3.8 شعارات PS + تغطية دقيقة)"
                )
            } catch (e: Exception) {
                isOverlayAttached = false
                overlayView = null
                overlayContainer = null
                TvState.setStage(
                    DiagnosticStage.DISPLAY,
                    StageLevel.ERROR,
                    "فشل إنشاء طبقة العرض: ${e.message ?: "تحقق من صلاحية SYSTEM_ALERT_WINDOW"}"
                )
            }
            refreshServerState()
        }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    private fun removeOverlay() {
        runOnMain {
            val container = overlayContainer
            val view = overlayView
            if (isOverlayAttached) {
                try {
                    if (container != null) {
                        windowManager?.removeView(container)
                    } else if (view != null) {
                        windowManager?.removeView(view)
                    }
                } catch (_: Exception) {
                }
            }
            overlayContainer = null
            overlayView = null
            isOverlayAttached = false
            activeBlocksCount.set(0)
            refreshServerState()
        }
    }

    private fun showBuiltInTestSubtitle() {
        if (!Settings.canDrawOverlays(this)) {
            TvState.setStage(
                DiagnosticStage.DISPLAY,
                StageLevel.ERROR,
                "لا يمكن عرض الاختبار: صلاحية الظهور فوق التطبيقات مفقودة"
            )
            return
        }
        val samples = listOf(
            TvSubtitleBlock(
                id = 9001,
                x = 0.14f,
                y = 0.78f,
                w = 0.72f,
                h = 0.12f,
                lineCount = 2,
                avgLineHeightNorm = 0.042f,
                src = "Test HDMI Overlay",
                ar = "اختبار شعارات PlayStation: اضغط [PS_SQUARE] للصد أو [PS_DOWN] + [PS_CROSS] للهجوم الخاص و [PS_L1] للتصويب"
            ),
            TvSubtitleBlock(
                id = 9002,
                x = 0.04f,
                y = 0.05f,
                w = 0.28f,
                h = 0.07f,
                lineCount = 1,
                avgLineHeightNorm = 0.036f,
                src = "HUD Badge",
                ar = "الطبقة نشطة الآن"
            )
        )
        applyBlocks(samples, "local-test")
    }

    private fun applyBgOpacity(opacity: Int) {
        val clamped = opacity.coerceIn(0, 100)
        val prev = currentBgOpacity.getAndSet(clamped)
        if (prev != clamped) {
            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putInt(KEY_BG_OPACITY, clamped)
                .apply()
        }
        mainHandler.post {
            overlayView?.setBgOpacity(clamped)
        }
    }

    private fun applyBlocks(blocks: List<TvSubtitleBlock>, sourceLabel: String) {
        pendingBlocks.set(blocks)
        if (!isOverlayAttached || overlayView == null) {
            ensureOverlayAttached()
        } else {
            val opacity = currentBgOpacity.get().coerceIn(0, 100)
            mainHandler.post {
                overlayView?.setBgOpacity(opacity)
                overlayView?.updateBlocks(blocks)
            }
        }
        activeBlocksCount.set(blocks.size)
        TvState.recordPacket(sourceLabel, blocks.size)
        if (Settings.canDrawOverlays(this)) {
            TvState.setStage(
                DiagnosticStage.DISPLAY,
                StageLevel.OK,
                "يتم الآن عرض ${blocks.size} مربع ترجمة فوق الشاشة (v3.8 شعارات PS + تغطية دقيقة)"
            )
        }
    }

    private fun clearOverlayBlocks() {
        pendingBlocks.set(emptyList())
        mainHandler.post {
            overlayView?.clear()
        }
        activeBlocksCount.set(0)
        TvState.recordPacket("clear", 0)
        if (Settings.canDrawOverlays(this) && isOverlayAttached) {
            TvState.setStage(
                DiagnosticStage.DISPLAY,
                StageLevel.OK,
                "تم إخفاء الترجمة — الطبقة جاهزة"
            )
        }
    }

    private fun startServerIfNeeded() {
        if (isServerRunning.get() && acceptJob?.isActive == true) {
            refreshServerState()
            return
        }

        val ips = NetworkUtils.getLocalIpv4Addresses()
        val mainIp = ips.firstOrNull().orEmpty()

        acceptJob?.cancel()
        acceptJob = serviceScope.launch {
            try {
                val ss = ServerSocket()
                ss.reuseAddress = true
                ss.bind(InetSocketAddress(InetAddress.getByName("0.0.0.0"), PORT))
                serverSocket = ss
                isServerRunning.set(true)

                val statusText = if (mainIp.isNotBlank()) {
                    "الخادم يستمع على $mainIp:$PORT — بانتظار الجوال"
                } else {
                    "الخادم يستمع على المنفذ $PORT (تعذر قراءة IP الشبكة المحلية — تأكد من الواي فاي)"
                }
                TvState.setStage(
                    DiagnosticStage.CONNECTION,
                    if (mainIp.isNotBlank()) StageLevel.OK else StageLevel.WARNING,
                    statusText
                )
                refreshServerState()

                while (isActive && isServerRunning.get()) {
                    val client = try {
                        ss.accept()
                    } catch (_: Exception) {
                        if (!isServerRunning.get()) break
                        continue
                    }
                    launch { handleClient(client) }
                }
            } catch (e: Exception) {
                isServerRunning.set(false)
                TvState.setStage(
                    DiagnosticStage.CONNECTION,
                    StageLevel.ERROR,
                    "فشل تشغيل خادم TCP على المنفذ $PORT: ${e.message ?: "خطأ"}"
                )
                refreshServerState()
            }
        }
    }

    private fun handleClient(socket: Socket) {
        val clientIp = socket.inetAddress?.hostAddress ?: "phone"
        try {
            socket.tcpNoDelay = true
            socket.soTimeout = 15000

            BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8)).use { reader ->
                BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8)).use { writer ->
                    while (isServerRunning.get()) {
                        val line = reader.readLine() ?: break
                        if (line.length > MAX_LINE_LENGTH) continue
                        val reply = processJsonLine(line, clientIp)
                        writer.write(reply)
                        writer.write("\n")
                        writer.flush()
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun processJsonLine(line: String, clientIp: String): String {
        return try {
            val obj = JSONObject(line)
            val type = obj.optString("type", "")
            val hasPerm = Settings.canDrawOverlays(this)
            val (screenW, screenH) = getScreenSize()

            // Read and persist bgOpacity from any incoming JSON packet that carries it
            if (obj.has("bgOpacity")) {
                applyBgOpacity(obj.optInt("bgOpacity", currentBgOpacity.get()))
            }

            when (type) {
                "ping" -> {
                    TvState.setStage(
                        DiagnosticStage.CONNECTION,
                        StageLevel.OK,
                        "متصل بالجوال ($clientIp) — اختبار Ping ناجح"
                    )
                    JSONObject()
                        .put("type", "pong")
                        .put("overlayReady", isOverlayAttached && hasPerm)
                        .put("overlayPermission", hasPerm)
                        .put("screenW", screenW)
                        .put("screenH", screenH)
                        .put("bgOpacity", currentBgOpacity.get())
                        .put("activeBlocks", activeBlocksCount.get())
                        .put("timestamp", System.currentTimeMillis())
                        .toString()
                }

                "style" -> {
                    val opacity = obj.optInt("bgOpacity", currentBgOpacity.get()).coerceIn(0, 100)
                    applyBgOpacity(opacity)
                    JSONObject()
                        .put("type", "ack")
                        .put("bgOpacity", opacity)
                        .put("overlayReady", isOverlayAttached && hasPerm)
                        .put("overlayPermission", hasPerm)
                        .toString()
                }

                "blocks" -> {
                    val frameId = obj.optLong("frameId", 0L)
                    val arr = obj.optJSONArray("blocks") ?: JSONArray()
                    val parsed = mutableListOf<TvSubtitleBlock>()
                    val limit = minOf(arr.length(), 24)
                    for (i in 0 until limit) {
                        val item = arr.optJSONObject(i) ?: continue
                        val ar = item.optString("ar", "").trim()
                        if (ar.isEmpty()) continue
                        val id = item.optInt("id", i + 1)
                        val x = item.optDouble("x", 0.1).toFloat().coerceIn(0f, 1f)
                        val y = item.optDouble("y", 0.75).toFloat().coerceIn(0f, 1f)
                        val w = item.optDouble("w", 0.5).toFloat().coerceIn(0.01f, 1f - x)
                        val h = item.optDouble("h", 0.08).toFloat().coerceIn(0.01f, 1f - y)
                        val lineCount = item.optInt("lineCount", 1).coerceIn(1, 10)
                        val avgLineHeightNorm = item.optDouble("avgLineHeightNorm", 0.0).toFloat().coerceIn(0f, 0.25f)
                        val src = item.optString("src", "")
                        parsed.add(TvSubtitleBlock(id, x, y, w, h, lineCount, avgLineHeightNorm, src, ar))
                    }

                    if (parsed.isEmpty()) {
                        clearOverlayBlocks()
                    } else {
                        applyBlocks(parsed, clientIp)
                    }

                    TvState.setStage(
                        DiagnosticStage.CONNECTION,
                        StageLevel.OK,
                        "متصل بالجوال ($clientIp) — استقبل ${parsed.size} مربع"
                    )

                    JSONObject()
                        .put("type", "ack")
                        .put("frameId", frameId)
                        .put("rendered", parsed.size)
                        .put("overlayReady", isOverlayAttached && hasPerm)
                        .put("overlayPermission", hasPerm)
                        .toString()
                }

                "clear" -> {
                    clearOverlayBlocks()
                    JSONObject()
                        .put("type", "ack")
                        .put("cleared", true)
                        .put("overlayReady", isOverlayAttached && hasPerm)
                        .put("overlayPermission", hasPerm)
                        .toString()
                }

                else -> {
                    JSONObject()
                        .put("type", "error")
                        .put("message", "Unknown command")
                        .toString()
                }
            }
        } catch (e: Exception) {
            JSONObject()
                .put("type", "error")
                .put("message", e.message ?: "parse error")
                .toString()
        }
    }

    private fun stopServerAndOverlay() {
        isServerRunning.set(false)
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        acceptJob?.cancel()
        acceptJob = null
        removeOverlay()
        TvState.setStage(DiagnosticStage.CONNECTION, StageLevel.IDLE, "تم إيقاف الخادم")
        refreshServerState()
    }

    private fun refreshServerState() {
        val ips = NetworkUtils.getLocalIpv4Addresses()
        TvState.updateServer(
            running = isServerRunning.get(),
            overlayReady = isOverlayAttached,
            hasPermission = Settings.canDrawOverlays(this),
            ip = ips.firstOrNull().orEmpty(),
            allIps = ips
        )
    }

    private fun getScreenSize(): Pair<Int, Int> {
        val wm = windowManager ?: return 1920 to 1080
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            max(1, bounds.width()) to max(1, bounds.height())
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(metrics)
            max(1, metrics.widthPixels) to max(1, metrics.heightPixels)
        }
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "خادم الترجمة وطبقة العرض",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "إشعار دائم لإبقاء خادم Wi-Fi وطبقة الترجمة نشطة فوق HDMI"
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
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("مترجم PS Live TV")
            .setContentText(text)
            .setContentIntent(pendingOpen)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        stopServerAndOverlay()
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        const val PORT = 8765
        const val ACTION_START = "com.pslive.tv.ACTION_START"
        const val ACTION_STOP = "com.pslive.tv.ACTION_STOP"
        const val ACTION_ENSURE_OVERLAY = "com.pslive.tv.ACTION_ENSURE_OVERLAY"
        const val ACTION_TEST_SUBTITLE = "com.pslive.tv.ACTION_TEST_SUBTITLE"
        const val ACTION_CLEAR = "com.pslive.tv.ACTION_CLEAR"

        private const val MAX_LINE_LENGTH = 65536
        private const val PREFS_NAME = "pslive_tv_prefs"
        private const val KEY_BG_OPACITY = "bg_opacity"
        private const val CHANNEL_ID = "pslive_tv_overlay_channel"
        private const val NOTIFICATION_ID = 2001
    }
}

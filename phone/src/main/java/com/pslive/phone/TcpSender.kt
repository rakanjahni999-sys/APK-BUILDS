package com.pslive.phone

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.Socket

class TcpSender(private val prefs: Prefs) {

    private val mutex = Mutex()
    private var socket: Socket? = null
    private var writer: BufferedWriter? = null
    private var reader: BufferedReader? = null
    private var connectedHost: String = ""
    private var connectedPort: Int = 0

    suspend fun ping(): TvResponse = withContext(Dispatchers.IO) {
        val payload = JSONObject()
            .put("type", "ping")
            .put("bgOpacity", prefs.bgOpacity)
            .toString()
        val resp = sendLineAndRead(payload)
        if (resp.ok) {
            AppState.setStage(
                DiagnosticStage.CONNECTION,
                StageLevel.OK,
                "متصل بالشاشة ${prefs.tvHost}:${prefs.tvPort}"
            )
            if (resp.overlayReady && resp.overlayPermission) {
                val resText = if (resp.screenW > 0 && resp.screenH > 0) " (${resp.screenW}×${resp.screenH})" else ""
                AppState.setStage(
                    DiagnosticStage.DISPLAY,
                    StageLevel.OK,
                    "طبقة العرض جاهزة فوق الشاشة$resText"
                )
            } else if (!resp.overlayPermission) {
                AppState.setStage(
                    DiagnosticStage.DISPLAY,
                    StageLevel.ERROR,
                    "صلاحية الظهور فوق التطبيقات مفقودة على الشاشة — فعّلها أو نفّذ أمر ADB"
                )
            } else {
                AppState.setStage(
                    DiagnosticStage.DISPLAY,
                    StageLevel.WARNING,
                    "الشاشة متصلة لكن طبقة العرض غير مهيأة بعد — اضغط تشغيل الخادم في الشاشة"
                )
            }
        }
        resp
    }

    suspend fun sendBlocks(frameId: Long, blocks: List<SubtitleBlock>): TvResponse = withContext(Dispatchers.IO) {
        val arr = JSONArray()
        for (b in blocks) {
            val obj = JSONObject()
                .put("id", b.id)
                .put("x", round4(b.x))
                .put("y", round4(b.y))
                .put("w", round4(b.w))
                .put("h", round4(b.h))
                .put("lineCount", b.lineCount.coerceAtLeast(1))
                .put("avgLineHeightNorm", round4(b.avgLineHeightNorm))
                .put("src", b.src)
                .put("ar", b.ar)
            arr.put(obj)
        }
        val payload = JSONObject()
            .put("type", "blocks")
            .put("frameId", frameId)
            .put("bgOpacity", prefs.bgOpacity)
            .put("blocks", arr)
            .toString()

        val resp = sendLineAndRead(payload)
        if (resp.ok) {
            AppState.setStage(
                DiagnosticStage.CONNECTION,
                StageLevel.OK,
                "متصل — تم إرسال ${blocks.size} مربع ترجمة"
            )
            if (!resp.overlayPermission) {
                AppState.setStage(
                    DiagnosticStage.DISPLAY,
                    StageLevel.ERROR,
                    "الشاشة لا تملك صلاحية الظهور فوق التطبيقات"
                )
            } else if (!resp.overlayReady) {
                AppState.setStage(
                    DiagnosticStage.DISPLAY,
                    StageLevel.WARNING,
                    "تم الاستلام لكن طبقة العرض متوقفة على الشاشة"
                )
            } else {
                AppState.setStage(
                    DiagnosticStage.DISPLAY,
                    StageLevel.OK,
                    "تم رسم ${blocks.size} مربع عربي على الشاشة"
                )
            }
        }
        resp
    }

    suspend fun sendClear(): TvResponse = withContext(Dispatchers.IO) {
        val payload = JSONObject()
            .put("type", "clear")
            .put("bgOpacity", prefs.bgOpacity)
            .put("blocks", JSONArray())
            .toString()
        val resp = sendLineAndRead(payload)
        if (resp.ok) {
            AppState.setStage(
                DiagnosticStage.DISPLAY,
                StageLevel.OK,
                "تم مسح الترجمة من الشاشة"
            )
        }
        resp
    }

    suspend fun sendStyleUpdate(bgOpacity: Int = prefs.bgOpacity): TvResponse = withContext(Dispatchers.IO) {
        val host = prefs.tvHost
        if (host.isBlank()) {
            return@withContext TvResponse(false, "skipped", false, false, 0, 0, "no host")
        }
        val clamped = bgOpacity.coerceIn(0, 100)
        val payload = JSONObject()
            .put("type", "style")
            .put("bgOpacity", clamped)
            .toString()
        sendLineAndRead(payload)
    }

    private suspend fun sendLineAndRead(jsonLine: String): TvResponse = mutex.withLock {
        val host = prefs.tvHost
        val port = prefs.tvPort
        if (host.isBlank()) {
            val msg = "لم يتم تحديد عنوان IP للشاشة بعد"
            AppState.setStage(DiagnosticStage.CONNECTION, StageLevel.ERROR, msg)
            return@withLock TvResponse(false, "error", false, false, 0, 0, msg)
        }

        repeat(2) { attempt ->
            try {
                ensureConnectedLocked(host, port)
                val w = writer ?: throw IllegalStateException("فشل إنشاء قناة الإرسال")
                val r = reader ?: throw IllegalStateException("فشل إنشاء قناة الاستقبال")

                w.write(jsonLine)
                w.write("\n")
                w.flush()

                val line = r.readLine()
                    ?: throw IllegalStateException("انقطع الاتصال من طرف الشاشة")

                val obj = JSONObject(line)
                return@withLock TvResponse(
                    ok = true,
                    type = obj.optString("type", "ack"),
                    overlayReady = obj.optBoolean("overlayReady", false),
                    overlayPermission = obj.optBoolean("overlayPermission", false),
                    screenW = obj.optInt("screenW", 0),
                    screenH = obj.optInt("screenH", 0),
                    rawMessage = line
                )
            } catch (e: Exception) {
                closeLocked()
                if (attempt == 1) {
                    val err = "تعذر الاتصال بـ $host:$port (${e.message ?: "خطأ شبكة"})"
                    AppState.setStage(DiagnosticStage.CONNECTION, StageLevel.ERROR, err)
                    return@withLock TvResponse(false, "error", false, false, 0, 0, err)
                }
            }
        }

        TvResponse(false, "error", false, false, 0, 0, "فشل غير متوقع في الاتصال")
    }

    private fun ensureConnectedLocked(host: String, port: Int) {
        val s = socket
        val sameTarget = connectedHost == host && connectedPort == port
        if (s != null && s.isConnected && !s.isClosed && sameTarget) {
            return
        }
        closeLocked()
        val newSocket = Socket()
        newSocket.tcpNoDelay = true
        newSocket.soTimeout = 3000
        newSocket.connect(InetSocketAddress(host, port), 2500)
        socket = newSocket
        writer = BufferedWriter(OutputStreamWriter(newSocket.getOutputStream(), Charsets.UTF_8))
        reader = BufferedReader(InputStreamReader(newSocket.getInputStream(), Charsets.UTF_8))
        connectedHost = host
        connectedPort = port
    }

    suspend fun close() = withContext(Dispatchers.IO) {
        mutex.withLock {
            closeLocked()
        }
    }

    private fun closeLocked() {
        try {
            writer?.close()
        } catch (_: Exception) {
        }
        try {
            reader?.close()
        } catch (_: Exception) {
        }
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        writer = null
        reader = null
        socket = null
        connectedHost = ""
        connectedPort = 0
    }

    private fun round4(v: Float): Double {
        return kotlin.math.round(v.coerceIn(0f, 1f) * 10000.0) / 10000.0
    }
}

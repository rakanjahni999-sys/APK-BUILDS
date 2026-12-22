package com.pslive.tv

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class TvUiSnapshot(
    val serverRunning: Boolean = false,
    val overlayReady: Boolean = false,
    val hasOverlayPermission: Boolean = false,
    val ipAddress: String = "",
    val allIps: List<String> = emptyList(),
    val port: Int = 8765,
    val activeBlocksCount: Int = 0,
    val lastClientIp: String = "",
    val receivedPackets: Int = 0,
    val reports: Map<DiagnosticStage, StageReport> = mapOf(
        DiagnosticStage.CAPTURE to StageReport(
            DiagnosticStage.CAPTURE,
            StageLevel.IDLE,
            "يتم الالتقاط على تطبيق الجوال عبر MediaProjection"
        ),
        DiagnosticStage.OCR to StageReport(
            DiagnosticStage.OCR,
            StageLevel.IDLE,
            "تتم قراءة النصوص الإنجليزية على الجوال"
        ),
        DiagnosticStage.TRANSLATION to StageReport(
            DiagnosticStage.TRANSLATION,
            StageLevel.IDLE,
            "تتم الترجمة (ML Kit أو Gemini) على الجوال"
        ),
        DiagnosticStage.CONNECTION to StageReport(
            DiagnosticStage.CONNECTION,
            StageLevel.IDLE,
            "الخادم متوقف — اضغط تشغيل الخادم والطبقة"
        ),
        DiagnosticStage.DISPLAY to StageReport(
            DiagnosticStage.DISPLAY,
            StageLevel.IDLE,
            "تحقق من صلاحية الظهور فوق التطبيقات ثم اضغط عرض ترجمة اختبارية"
        )
    )
)

object TvState {
    private val _state = MutableStateFlow(TvUiSnapshot())
    val state: StateFlow<TvUiSnapshot> = _state.asStateFlow()

    fun setStage(stage: DiagnosticStage, level: StageLevel, message: String) {
        _state.update { current ->
            val updated = current.reports.toMutableMap()
            updated[stage] = StageReport(stage, level, message)
            current.copy(reports = updated)
        }
    }

    fun updateServer(
        running: Boolean,
        overlayReady: Boolean,
        hasPermission: Boolean,
        ip: String = _state.value.ipAddress,
        allIps: List<String> = _state.value.allIps
    ) {
        _state.update {
            it.copy(
                serverRunning = running,
                overlayReady = overlayReady,
                hasOverlayPermission = hasPermission,
                ipAddress = ip,
                allIps = allIps
            )
        }
    }

    fun updateOverlayPermission(granted: Boolean) {
        _state.update { it.copy(hasOverlayPermission = granted) }
    }

    fun recordPacket(clientIp: String, blocksCount: Int) {
        _state.update {
            it.copy(
                lastClientIp = clientIp,
                activeBlocksCount = blocksCount,
                receivedPackets = it.receivedPackets + 1
            )
        }
    }
}

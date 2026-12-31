package com.pslive.phone

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class PhoneUiSnapshot(
    val isCapturing: Boolean = false,
    val isPaused: Boolean = false,
    val isConnected: Boolean = false,
    val activeBlocksCount: Int = 0,
    val lastOcrMs: Long = 0L,
    val lastTranslateMs: Long = 0L,
    val cacheHits: Int = 0,
    val framesProcessed: Int = 0,
    val mlModelReady: Boolean = false,
    val activeTranslationSource: String = "جاهز",
    val frameDiagnostic: FrameDiagnostic = FrameDiagnostic(),
    val reports: Map<DiagnosticStage, StageReport> = mapOf(
        DiagnosticStage.CAPTURE to StageReport(
            DiagnosticStage.CAPTURE,
            StageLevel.IDLE,
            "متوقف — اختر Momiji أو Asobi واضغط بدء الترجمة"
        ),
        DiagnosticStage.OCR to StageReport(
            DiagnosticStage.OCR,
            StageLevel.IDLE,
            "بانتظار بدء الالتقاط لقراءة النصوص الإنجليزية"
        ),
        DiagnosticStage.TRANSLATION to StageReport(
            DiagnosticStage.TRANSLATION,
            StageLevel.IDLE,
            "جاهز — الوضع المحلي يعمل دون إنترنت بعد تنزيل النموذج"
        ),
        DiagnosticStage.CONNECTION to StageReport(
            DiagnosticStage.CONNECTION,
            StageLevel.IDLE,
            "غير متصل بعد — امسح باركود الشاشة أو أدخل IP"
        ),
        DiagnosticStage.DISPLAY to StageReport(
            DiagnosticStage.DISPLAY,
            StageLevel.IDLE,
            "اضغط (اختبار الاتصال Ping) للتحقق من جاهزية طبقة العرض على الشاشة"
        )
    )
)

object AppState {
    @Volatile
    var isMainUiVisible: Boolean = false

    private val _state = MutableStateFlow(PhoneUiSnapshot())
    val state: StateFlow<PhoneUiSnapshot> = _state.asStateFlow()

    fun setStage(stage: DiagnosticStage, level: StageLevel, message: String) {
        _state.update { current ->
            val updated = current.reports.toMutableMap()
            updated[stage] = StageReport(stage, level, message)
            val connectedFlag = when (stage) {
                DiagnosticStage.CONNECTION -> level == StageLevel.OK
                else -> current.isConnected
            }
            current.copy(reports = updated, isConnected = connectedFlag)
        }
    }

    fun setCapturing(running: Boolean) {
        _state.update { it.copy(isCapturing = running, isPaused = if (!running) false else it.isPaused) }
    }

    fun setPaused(paused: Boolean) {
        _state.update { it.copy(isPaused = paused) }
    }

    fun setMlModelReady(ready: Boolean) {
        _state.update { it.copy(mlModelReady = ready) }
    }

    fun setTranslationSource(source: String) {
        _state.update { it.copy(activeTranslationSource = source) }
    }

    fun updateFrameDiagnostic(diagnostic: FrameDiagnostic) {
        _state.update { it.copy(frameDiagnostic = diagnostic) }
    }

    fun updateMetrics(
        activeBlocksCount: Int? = null,
        lastOcrMs: Long? = null,
        lastTranslateMs: Long? = null,
        incrementFrames: Boolean = false,
        addCacheHits: Int = 0
    ) {
        _state.update { current ->
            current.copy(
                activeBlocksCount = activeBlocksCount ?: current.activeBlocksCount,
                lastOcrMs = lastOcrMs ?: current.lastOcrMs,
                lastTranslateMs = lastTranslateMs ?: current.lastTranslateMs,
                framesProcessed = if (incrementFrames) current.framesProcessed + 1 else current.framesProcessed,
                cacheHits = current.cacheHits + addCacheHits
            )
        }
    }
}

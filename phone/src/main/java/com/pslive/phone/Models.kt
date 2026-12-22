package com.pslive.phone

enum class DiagnosticStage(val label: String) {
    CAPTURE("[الالتقاط]"),
    OCR("[القراءة OCR]"),
    TRANSLATION("[الترجمة]"),
    CONNECTION("[الاتصال]"),
    DISPLAY("[العرض]")
}

enum class StageLevel {
    IDLE,
    WORKING,
    OK,
    WARNING,
    ERROR
}

data class StageReport(
    val stage: DiagnosticStage,
    val level: StageLevel,
    val message: String,
    val timestampMs: Long = System.currentTimeMillis()
)

enum class TranslationMode(val code: String, val label: String) {
    ML_KIT("ml_kit", "محلي سريع (ML Kit EN→AR)"),
    GEMINI("gemini", "ذكي سياقي (Gemini API)");

    companion object {
        fun fromCode(code: String?): TranslationMode {
            return entries.firstOrNull { it.code == code } ?: ML_KIT
        }
    }
}

data class NormalizedBlock(
    val x: Float,
    val y: Float,
    val w: Float,
    val h: Float,
    val sourceText: String,
    val normalizedKey: String
)

data class SubtitleBlock(
    val x: Float,
    val y: Float,
    val w: Float,
    val h: Float,
    val src: String,
    val ar: String
)

data class TvResponse(
    val ok: Boolean,
    val type: String,
    val overlayReady: Boolean,
    val overlayPermission: Boolean,
    val screenW: Int,
    val screenH: Int,
    val rawMessage: String
)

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

enum class TranslationScope(val code: String, val label: String) {
    SMART("smart", "تغطية ذكية (حوارات + قوائم ومهام ووصف)"),
    SUBTITLES_ONLY("subtitles_only", "حوارات فقط (أسفل الشاشة)");

    companion object {
        fun fromCode(code: String?): TranslationScope {
            return entries.firstOrNull { it.code == code } ?: SMART
        }
    }
}

data class GeminiModelOption(
    val id: String,
    val label: String
)

data class TranslationCandidate(
    val text: String,
    val regionHint: String = "panel_or_menu",
    val imageBase64: String? = null,
    val allowPsIcons: Boolean = false
)

data class NormalizedBlock(
    val x: Float,
    val y: Float,
    val w: Float,
    val h: Float,
    val rawX: Float,
    val rawY: Float,
    val rawW: Float,
    val rawH: Float,
    val lineCount: Int = 1,
    val avgLineHeightNorm: Float = 0f,
    val regionHint: String = "panel_or_menu",
    val sourceText: String,
    val normalizedKey: String,
    val hasEmbeddedButtonPrompt: Boolean = false,
    val imageBase64: String? = null
)

data class SubtitleBlock(
    val id: Int = 0,
    val x: Float,
    val y: Float,
    val w: Float,
    val h: Float,
    val lineCount: Int = 1,
    val avgLineHeightNorm: Float = 0f,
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

enum class FrameHealth(val label: String) {
    IDLE("بانتظار بدء الالتقاط"),
    WAITING("جارٍ انتظار وصول أول إطار..."),
    OK("الإطارات سليمة وتصل بوضوح"),
    BLACK_SECURE("شاشة سوداء بالكامل (حجب تصوير / FLAG_SECURE)"),
    NO_FRAMES("لم تصل إطارات جديدة من النظام"),
    STALLED("توقف أو خطأ في قراءة مخزن الإطارات")
}

data class FrameDiagnostic(
    val health: FrameHealth = FrameHealth.IDLE,
    val detail: String = "ابدأ الالتقاط الحي لفحص سلامة الإطارات الملتقطة.",
    val frameWidth: Int = 0,
    val frameHeight: Int = 0,
    val maxBrightness: Int = 0,
    val blackFramesStreak: Int = 0,
    val validFramesCount: Int = 0,
    val readErrorsCount: Int = 0,
    val updatedAtMs: Long = 0L
)

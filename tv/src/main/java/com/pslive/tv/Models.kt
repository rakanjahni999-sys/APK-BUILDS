package com.pslive.tv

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

data class TvSubtitleBlock(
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

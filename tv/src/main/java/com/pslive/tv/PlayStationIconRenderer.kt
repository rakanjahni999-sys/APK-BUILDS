package com.pslive.tv

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.style.ReplacementSpan
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Renders crisp high-DPI vector PlayStation (PS5 / PS4 DualSense) button & D-Pad icons
 * directly inline inside RTL Arabic StaticLayout text on Google TV.
 */
object PlayStationIconRenderer {

    private val TOKEN_REGEX = Regex(
        "\\[PS_(CROSS|CIRCLE|SQUARE|TRIANGLE|UP|DOWN|LEFT|RIGHT|DPAD|L1|L2|L3|R1|R2|R3|L|R|OPTIONS|TOUCHPAD)\\]",
        RegexOption.IGNORE_CASE
    )

    fun containsPsToken(text: String): Boolean {
        return text.contains("[PS_", ignoreCase = true)
    }

    fun buildStyledText(
        rawText: String,
        fontSizePx: Float,
        strokeOnly: Boolean = false
    ): CharSequence {
        if (!containsPsToken(rawText)) return rawText

        val matches = TOKEN_REGEX.findAll(rawText).toList()
        if (matches.isEmpty()) return rawText

        val ssb = SpannableStringBuilder()
        var cursor = 0
        for (m in matches) {
            if (m.range.first > cursor) {
                ssb.append(rawText.substring(cursor, m.range.first))
            }
            val tokenName = m.groupValues[1].uppercase()
            val spanStart = ssb.length
            ssb.append("\uFFFC")
            ssb.setSpan(
                PsIconSpan(
                    token = tokenName,
                    fontSizePx = fontSizePx,
                    drawIcon = !strokeOnly
                ),
                spanStart,
                spanStart + 1,
                Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            cursor = m.range.last + 1
        }
        if (cursor < rawText.length) {
            ssb.append(rawText.substring(cursor))
        }
        return ssb
    }

    private class PsIconSpan(
        private val token: String,
        private val fontSizePx: Float,
        private val drawIcon: Boolean
    ) : ReplacementSpan() {

        private val isWidePill: Boolean = token == "L1" || token == "L2" || token == "R1" || token == "R2" ||
            token == "OPTIONS" || token == "TOUCHPAD"

        private val iconHeight: Float = max(16f, fontSizePx * 1.12f)
        private val iconWidth: Float = if (isWidePill) iconHeight * 1.48f else iconHeight
        private val sideMargin: Float = max(3f, fontSizePx * 0.16f)

        override fun getSize(
            paint: Paint,
            text: CharSequence?,
            start: Int,
            end: Int,
            fm: Paint.FontMetricsInt?
        ): Int {
            return (iconWidth + sideMargin * 2f).roundToInt()
        }

        override fun draw(
            canvas: Canvas,
            text: CharSequence?,
            start: Int,
            end: Int,
            x: Float,
            top: Int,
            y: Int,
            bottom: Int,
            paint: Paint
        ) {
            if (!drawIcon) return

            val fm = paint.fontMetrics
            val textMidY = y + (fm.ascent + fm.descent) * 0.5f
            val cx = x + sideMargin + iconWidth * 0.5f
            val cy = textMidY
            val halfW = iconWidth * 0.5f
            val halfH = iconHeight * 0.5f

            val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = Color.parseColor("#18202C")
            }
            val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = max(1.5f, iconHeight * 0.085f)
                color = Color.parseColor("#E5E7EB")
            }
            val symbolPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = max(2.2f, iconHeight * 0.115f)
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
            }
            val fillSymbolPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
            }
            val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                typeface = Typeface.DEFAULT_BOLD
                textAlign = Paint.Align.CENTER
            }

            when (token) {
                "CROSS" -> {
                    canvas.drawCircle(cx, cy, halfH, bgPaint)
                    canvas.drawCircle(cx, cy, halfH - borderPaint.strokeWidth * 0.5f, borderPaint)
                    symbolPaint.color = Color.parseColor("#60A5FA")
                    val r = halfH * 0.45f
                    canvas.drawLine(cx - r, cy - r, cx + r, cy + r, symbolPaint)
                    canvas.drawLine(cx + r, cy - r, cx - r, cy + r, symbolPaint)
                }

                "CIRCLE" -> {
                    canvas.drawCircle(cx, cy, halfH, bgPaint)
                    canvas.drawCircle(cx, cy, halfH - borderPaint.strokeWidth * 0.5f, borderPaint)
                    symbolPaint.color = Color.parseColor("#F87171")
                    canvas.drawCircle(cx, cy, halfH * 0.48f, symbolPaint)
                }

                "SQUARE" -> {
                    canvas.drawCircle(cx, cy, halfH, bgPaint)
                    canvas.drawCircle(cx, cy, halfH - borderPaint.strokeWidth * 0.5f, borderPaint)
                    symbolPaint.color = Color.parseColor("#F472B6")
                    val r = halfH * 0.44f
                    canvas.drawRect(cx - r, cy - r, cx + r, cy + r, symbolPaint)
                }

                "TRIANGLE" -> {
                    canvas.drawCircle(cx, cy, halfH, bgPaint)
                    canvas.drawCircle(cx, cy, halfH - borderPaint.strokeWidth * 0.5f, borderPaint)
                    symbolPaint.color = Color.parseColor("#4ADE80")
                    val r = halfH * 0.50f
                    val path = Path().apply {
                        moveTo(cx, cy - r * 0.92f)
                        lineTo(cx + r * 0.95f, cy + r * 0.78f)
                        lineTo(cx - r * 0.95f, cy + r * 0.78f)
                        close()
                    }
                    canvas.drawPath(path, symbolPaint)
                }

                "UP", "DOWN", "LEFT", "RIGHT" -> {
                    val rect = RectF(cx - halfW, cy - halfH, cx + halfW, cy + halfH)
                    val corner = iconHeight * 0.24f
                    canvas.drawRoundRect(rect, corner, corner, bgPaint)
                    canvas.drawRoundRect(rect, corner, corner, borderPaint)
                    fillSymbolPaint.color = Color.parseColor("#38BDF8")
                    val r = halfH * 0.52f
                    val path = Path()
                    when (token) {
                        "UP" -> {
                            path.moveTo(cx, cy - r)
                            path.lineTo(cx + r * 0.92f, cy + r * 0.25f)
                            path.lineTo(cx + r * 0.36f, cy + r * 0.25f)
                            path.lineTo(cx + r * 0.36f, cy + r * 0.92f)
                            path.lineTo(cx - r * 0.36f, cy + r * 0.92f)
                            path.lineTo(cx - r * 0.36f, cy + r * 0.25f)
                            path.lineTo(cx - r * 0.92f, cy + r * 0.25f)
                            path.close()
                        }
                        "DOWN" -> {
                            path.moveTo(cx, cy + r)
                            path.lineTo(cx + r * 0.92f, cy - r * 0.25f)
                            path.lineTo(cx + r * 0.36f, cy - r * 0.25f)
                            path.lineTo(cx + r * 0.36f, cy - r * 0.92f)
                            path.lineTo(cx - r * 0.36f, cy - r * 0.92f)
                            path.lineTo(cx - r * 0.36f, cy - r * 0.25f)
                            path.lineTo(cx - r * 0.92f, cy - r * 0.25f)
                            path.close()
                        }
                        "LEFT" -> {
                            path.moveTo(cx - r, cy)
                            path.lineTo(cx + r * 0.25f, cy - r * 0.92f)
                            path.lineTo(cx + r * 0.25f, cy - r * 0.36f)
                            path.lineTo(cx + r * 0.92f, cy - r * 0.36f)
                            path.lineTo(cx + r * 0.92f, cy + r * 0.36f)
                            path.lineTo(cx + r * 0.25f, cy + r * 0.36f)
                            path.lineTo(cx + r * 0.25f, cy + r * 0.92f)
                            path.close()
                        }
                        "RIGHT" -> {
                            path.moveTo(cx + r, cy)
                            path.lineTo(cx - r * 0.25f, cy - r * 0.92f)
                            path.lineTo(cx - r * 0.25f, cy - r * 0.36f)
                            path.lineTo(cx - r * 0.92f, cy - r * 0.36f)
                            path.lineTo(cx - r * 0.92f, cy + r * 0.36f)
                            path.lineTo(cx - r * 0.25f, cy + r * 0.36f)
                            path.lineTo(cx - r * 0.25f, cy + r * 0.92f)
                            path.close()
                        }
                    }
                    canvas.drawPath(path, fillSymbolPaint)
                }

                "DPAD" -> {
                    val rect = RectF(cx - halfW, cy - halfH, cx + halfW, cy + halfH)
                    val corner = iconHeight * 0.24f
                    canvas.drawRoundRect(rect, corner, corner, bgPaint)
                    canvas.drawRoundRect(rect, corner, corner, borderPaint)
                    fillSymbolPaint.color = Color.WHITE
                    val armW = halfH * 0.28f
                    val armL = halfH * 0.68f
                    canvas.drawRect(cx - armW, cy - armL, cx + armW, cy + armL, fillSymbolPaint)
                    canvas.drawRect(cx - armL, cy - armW, cx + armL, cy + armW, fillSymbolPaint)
                }

                "L1", "L2", "R1", "R2" -> {
                    val rect = RectF(cx - halfW, cy - halfH * 0.88f, cx + halfW, cy + halfH * 0.88f)
                    val corner = iconHeight * 0.36f
                    canvas.drawRoundRect(rect, corner, corner, bgPaint)
                    canvas.drawRoundRect(rect, corner, corner, borderPaint)
                    labelPaint.textSize = iconHeight * 0.56f
                    val lfm = labelPaint.fontMetrics
                    val textY = cy - (lfm.ascent + lfm.descent) * 0.5f
                    canvas.drawText(token, cx, textY, labelPaint)
                }

                "L3", "R3", "L", "R" -> {
                    canvas.drawCircle(cx, cy, halfH, bgPaint)
                    canvas.drawCircle(cx, cy, halfH - borderPaint.strokeWidth * 0.5f, borderPaint)
                    labelPaint.textSize = iconHeight * (if (token.length == 2) 0.50f else 0.58f)
                    val lfm = labelPaint.fontMetrics
                    val textY = cy - (lfm.ascent + lfm.descent) * 0.5f
                    canvas.drawText(token, cx, textY, labelPaint)
                }

                "OPTIONS" -> {
                    val rect = RectF(cx - halfW, cy - halfH * 0.82f, cx + halfW, cy + halfH * 0.82f)
                    val corner = iconHeight * 0.35f
                    canvas.drawRoundRect(rect, corner, corner, bgPaint)
                    canvas.drawRoundRect(rect, corner, corner, borderPaint)
                    symbolPaint.color = Color.WHITE
                    symbolPaint.strokeWidth = max(1.6f, iconHeight * 0.09f)
                    val lx = halfW * 0.45f
                    val dy = halfH * 0.34f
                    canvas.drawLine(cx - lx, cy - dy, cx + lx, cy - dy, symbolPaint)
                    canvas.drawLine(cx - lx, cy, cx + lx, cy, symbolPaint)
                    canvas.drawLine(cx - lx, cy + dy, cx + lx, cy + dy, symbolPaint)
                }

                "TOUCHPAD" -> {
                    val rect = RectF(cx - halfW, cy - halfH * 0.78f, cx + halfW, cy + halfH * 0.78f)
                    val corner = iconHeight * 0.22f
                    canvas.drawRoundRect(rect, corner, corner, bgPaint)
                    canvas.drawRoundRect(rect, corner, corner, borderPaint)
                    fillSymbolPaint.color = Color.parseColor("#94A3B8")
                    val inner = RectF(cx - halfW * 0.65f, cy - halfH * 0.42f, cx + halfW * 0.65f, cy + halfH * 0.42f)
                    canvas.drawRoundRect(inner, corner * 0.5f, corner * 0.5f, fillSymbolPaint)
                }
            }
        }
    }
}

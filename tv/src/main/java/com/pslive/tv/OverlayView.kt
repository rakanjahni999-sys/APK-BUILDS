package com.pslive.tv

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import android.view.View
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max
import kotlin.math.min

class OverlayView(context: Context) : View(context) {

    private val blocksRef = AtomicReference<List<TvSubtitleBlock>>(emptyList())

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(245, 6, 6, 8)
        style = Paint.Style.FILL
    }

    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(110, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = 1.5f
    }

    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.DEFAULT_BOLD
    }

    private val rect = RectF()

    init {
        setBackgroundColor(Color.TRANSPARENT)
        isClickable = false
        isFocusable = false
    }

    fun updateBlocks(newBlocks: List<TvSubtitleBlock>) {
        blocksRef.set(newBlocks)
        postInvalidate()
    }

    fun clear() {
        blocksRef.set(emptyList())
        postInvalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val blocks = blocksRef.get()
        if (blocks.isEmpty()) return

        val vw = width.toFloat()
        val vh = height.toFloat()
        if (vw <= 1f || vh <= 1f) return

        val density = resources.displayMetrics.density
        val cornerRadius = 8f * density
        val minTextPx = 12f * density
        val maxTextPx = min(46f * density, vh * 0.055f)

        for (block in blocks) {
            val text = block.ar.trim()
            if (text.isEmpty()) continue

            val rawW = block.w.coerceIn(0.02f, 1f) * vw
            val rawH = block.h.coerceIn(0.02f, 1f) * vh

            val padX = max(10f * density, rawW * 0.05f)
            val padY = max(6f * density, rawH * 0.12f)

            val left = (block.x.coerceIn(0f, 1f) * vw - padX).coerceIn(4f, vw - 24f)
            val top = (block.y.coerceIn(0f, 1f) * vh - padY).coerceIn(4f, vh - 24f)
            val right = (block.x.coerceIn(0f, 1f) * vw + rawW + padX).coerceIn(left + 20f, vw - 4f)
            val bottom = (block.y.coerceIn(0f, 1f) * vh + rawH + padY).coerceIn(top + 20f, vh - 4f)

            val innerPadX = 8f * density
            val innerPadY = 4f * density
            val targetTextW = max(16, (right - left - innerPadX * 2f).toInt())
            val maxTextH = max(16f, (bottom - top - innerPadY * 2f))

            val layout = fitStaticLayout(text, targetTextW, maxTextH, maxTextPx, minTextPx)

            val neededH = layout.height + innerPadY * 2f
            val finalBottom = if (neededH > (bottom - top)) {
                (top + neededH).coerceAtMost(vh - 4f)
            } else {
                bottom
            }

            rect.set(left, top, right, finalBottom)
            canvas.drawRoundRect(rect, cornerRadius, cornerRadius, bgPaint)
            canvas.drawRoundRect(rect, cornerRadius, cornerRadius, borderPaint)

            val drawY = top + max(0f, (finalBottom - top - layout.height) / 2f)
            canvas.save()
            canvas.translate(left + innerPadX, drawY)
            layout.draw(canvas)
            canvas.restore()
        }
    }

    private fun fitStaticLayout(
        text: String,
        targetWidth: Int,
        maxHeight: Float,
        maxSizePx: Float,
        minSizePx: Float
    ): StaticLayout {
        var size = max(minSizePx, min(maxSizePx, maxHeight * 0.72f))
        var layout = buildLayout(text, targetWidth, size)

        while (layout.height > maxHeight && size > minSizePx) {
            size = max(minSizePx, size - 2f)
            layout = buildLayout(text, targetWidth, size)
        }
        return layout
    }

    private fun buildLayout(text: String, width: Int, textSizePx: Float): StaticLayout {
        textPaint.textSize = textSizePx
        return StaticLayout.Builder
            .obtain(text, 0, text.length, textPaint, width)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setTextDirection(TextDirectionHeuristics.RTL)
            .setLineSpacing(0f, 1.05f)
            .setIncludePad(false)
            .build()
    }
}

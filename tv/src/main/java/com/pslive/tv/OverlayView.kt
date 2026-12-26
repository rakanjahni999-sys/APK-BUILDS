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
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Single full-screen overlay View rendering all translation opacity levels (0..100).
 * - At 100%: pure pitch black Color.BLACK (0xFF000000 / Color.argb(255, 0, 0, 0)).
 * - At 1..99%: smooth black transparency Color.argb(alphaByte, 0, 0, 0).
 * - At 0%: no background rectangle (white Arabic text only with crisp outline + shadow).
 * Every slot owns its own dedicated TextPaint instances so font sizes never collide across boxes.
 */
class OverlayView(context: Context) : View(context) {

    private class RenderSlot(
        val id: Int,
        var block: TvSubtitleBlock,
        val textPaint: TextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            alpha = 255
            typeface = Typeface.DEFAULT_BOLD
        },
        val strokePaint: TextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            alpha = 255
            style = Paint.Style.STROKE
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
            typeface = Typeface.DEFAULT_BOLD
        },
        var cachedViewW: Int = -1,
        var cachedViewH: Int = -1,
        var cachedText: String = "",
        var cachedRect: RectF = RectF(),
        var drawRect: RectF = RectF(),
        var cachedLayout: StaticLayout? = null,
        var cachedStrokeLayout: StaticLayout? = null,
        var cachedLowOpacity: Boolean = false
    ) {
        fun invalidateLayout() {
            cachedLayout = null
            cachedStrokeLayout = null
            cachedViewW = -1
            cachedViewH = -1
        }
    }

    private val slotsLock = Any()
    private val slotsById = LinkedHashMap<Int, RenderSlot>()

    @Volatile
    private var bgOpacity: Int = 100

    private val bgPaint = Paint().apply {
        color = Color.BLACK
        alpha = 255
        style = Paint.Style.FILL
        isAntiAlias = false
        isDither = false
        xfermode = null
    }

    init {
        // Force LTR coordinate space so Arabic system locale never mirrors X/left coordinates
        layoutDirection = LAYOUT_DIRECTION_LTR
        alpha = 1.0f
        clipToOutline = false
        setBackgroundColor(Color.TRANSPARENT)
        isClickable = false
        isFocusable = false
    }

    fun setBgOpacity(opacity: Int) {
        val clamped = opacity.coerceIn(0, 100)
        if (bgOpacity != clamped) {
            bgOpacity = clamped
            postInvalidate()
        }
    }

    fun updateBlocks(newBlocks: List<TvSubtitleBlock>) {
        var changed = false
        synchronized(slotsLock) {
            val incomingIds = HashSet<Int>(newBlocks.size * 2)
            for (b in newBlocks) {
                incomingIds.add(b.id)
                val existing = slotsById[b.id]
                if (existing == null) {
                    slotsById[b.id] = RenderSlot(id = b.id, block = b)
                    changed = true
                } else {
                    val prev = existing.block
                    val sameCoords = abs(prev.x - b.x) < 0.0005f &&
                        abs(prev.y - b.y) < 0.0005f &&
                        abs(prev.w - b.w) < 0.0005f &&
                        abs(prev.h - b.h) < 0.0005f &&
                        prev.lineCount == b.lineCount &&
                        abs(prev.avgLineHeightNorm - b.avgLineHeightNorm) < 0.0005f
                    val sameText = prev.ar == b.ar
                    if (!sameCoords || !sameText) {
                        existing.block = b
                        existing.invalidateLayout()
                        changed = true
                    }
                }
            }

            val iter = slotsById.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                if (!incomingIds.contains(entry.key)) {
                    iter.remove()
                    changed = true
                }
            }
        }
        if (changed) {
            postInvalidate()
        }
    }

    fun clear() {
        val hadItems: Boolean
        synchronized(slotsLock) {
            hadItems = slotsById.isNotEmpty()
            slotsById.clear()
        }
        if (hadItems) {
            postInvalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        val vw = width.toFloat()
        val vh = height.toFloat()
        if (vw <= 1f || vh <= 1f) return

        val snapshot = synchronized(slotsLock) {
            if (slotsById.isEmpty()) return
            ArrayList(slotsById.values)
        }

        val density = resources.displayMetrics.density
        val clampedOpacity = bgOpacity.coerceIn(0, 100)
        val alphaByte = (clampedOpacity * 255) / 100
        val bgColor = if (clampedOpacity == 100) Color.BLACK else Color.argb(alphaByte, 0, 0, 0)
        val isLowOpacity = clampedOpacity < 40

        val activeSlots = ArrayList<RenderSlot>(snapshot.size)

        for (slot in snapshot) {
            val block = slot.block
            val text = block.ar.trim()
            if (text.isEmpty()) continue

            val needsRebuild = slot.cachedLayout == null ||
                slot.cachedViewW != width ||
                slot.cachedViewH != height ||
                slot.cachedText != text ||
                slot.cachedLowOpacity != isLowOpacity

            if (needsRebuild) {
                val measured = measureBlockBox(
                    block = block,
                    screenW = vw,
                    screenH = vh,
                    density = density,
                    paint = slot.textPaint
                ) ?: continue

                val strokeLayout = if (isLowOpacity) {
                    slot.strokePaint.textSize = measured.fontSizePx
                    slot.strokePaint.strokeWidth = max(3f, 2.8f * density)
                    buildStaticLayoutWithPaint(text, measured.layout.width, measured.fontSizePx, slot.strokePaint)
                } else {
                    null
                }

                slot.cachedRect.set(measured.boxRect)
                slot.cachedText = text
                slot.cachedViewW = width
                slot.cachedViewH = height
                slot.cachedLayout = measured.layout
                slot.cachedStrokeLayout = strokeLayout
                slot.cachedLowOpacity = isLowOpacity
            }

            slot.drawRect.set(slot.cachedRect)
            activeSlots.add(slot)
        }

        resolveVerticalOverlaps(activeSlots.map { it.drawRect }, vh, gapPx = max(2f, 2f * density))

        for (slot in activeSlots) {
            val rect = slot.drawRect
            val layout = slot.cachedLayout ?: continue

            if (alphaByte > 0) {
                bgPaint.style = Paint.Style.FILL
                bgPaint.isAntiAlias = false
                bgPaint.isDither = false
                bgPaint.xfermode = null
                bgPaint.color = bgColor
                bgPaint.alpha = alphaByte
                canvas.drawRect(
                    floor(rect.left),
                    floor(rect.top),
                    ceil(rect.right),
                    ceil(rect.bottom),
                    bgPaint
                )
            }

            if (isLowOpacity) {
                slot.textPaint.setShadowLayer(4f * density, 0f, 1.5f * density, Color.BLACK)
            } else {
                slot.textPaint.clearShadowLayer()
            }

            val drawX = rect.left + (rect.width() - layout.width) * 0.5f
            val drawY = rect.top + (rect.height() - layout.height) * 0.5f

            canvas.save()
            canvas.translate(drawX, drawY)
            if (isLowOpacity) {
                slot.cachedStrokeLayout?.draw(canvas)
            }
            layout.draw(canvas)
            canvas.restore()
        }
    }

    private class MeasuredBox(
        val boxRect: RectF,
        val layout: StaticLayout,
        val fontSizePx: Float
    )

    companion object {
        private const val LINE_SPACING_MULTIPLIER = 1.10f

        private fun measureBlockBox(
            block: TvSubtitleBlock,
            screenW: Float,
            screenH: Float,
            density: Float,
            paint: TextPaint
        ): MeasuredBox? {
            val text = block.ar.trim()
            if (text.isEmpty()) return null

            val hPad = 18f * density
            val vPad = 10f * density
            val glyphOverhangPx = 2f * density
            val maxBoxW = screenW
            val maxWrapW = max(24f, screenW * 0.92f - hPad * 2f)

            // Clamp Arabic font size strictly in raw pixels (1.6%..3.2% of TV height; 18px..34px on 1080p)
            val minTextPx = max(18f, screenH * 0.016f)
            val maxTextPx = (screenH * 0.032f).coerceIn(minTextPx, max(minTextPx, 34f))

            val mappedLeft = block.x.coerceIn(0f, 1f) * screenW
            val mappedTop = block.y.coerceIn(0f, 1f) * screenH
            val mappedW = block.w.coerceIn(0.01f, 1f) * screenW
            val mappedH = block.h.coerceIn(0.01f, 1f) * screenH
            val mappedRight = mappedLeft + mappedW
            val mappedBottom = mappedTop + mappedH

            // Rect 1: mapped English box + safety margin (18dp H, 10dp V)
            val engLeft = mappedLeft - hPad
            val engTop = mappedTop - vPad
            val engRight = mappedRight + hPad
            val engBottom = mappedBottom + vPad

            val rawLineHeightPx = if (block.avgLineHeightNorm > 0.001f) {
                block.avgLineHeightNorm * screenH
            } else {
                mappedH / max(1, block.lineCount).toFloat()
            }
            val targetFontSizePx = (rawLineHeightPx * 0.95f).coerceIn(minTextPx, maxTextPx)

            val (layout, finalFontSizePx) = buildAdaptiveMultiLineLayout(
                text = text,
                mappedW = mappedW,
                mappedH = mappedH,
                lineCount = max(1, block.lineCount),
                targetFontSizePx = targetFontSizePx,
                minTextPx = minTextPx,
                maxWrapW = maxWrapW,
                maxBoxH = max(24f, screenH - vPad * 2f),
                paint = paint
            )

            // Rect 2: measured Arabic RTL StaticLayout bounds + overhang + inner padding
            val measuredTextW = max(maxLineWidth(layout), 1f) + glyphOverhangPx * 2f
            val measuredTextH = max(layout.height.toFloat(), 1f) + glyphOverhangPx
            val centerX = mappedLeft + mappedW * 0.5f
            val centerY = mappedTop + mappedH * 0.5f

            val textBoxW = (measuredTextW + hPad * 2f).coerceAtMost(maxBoxW)
            val textBoxH = (measuredTextH + vPad * 2f).coerceAtMost(screenH)
            val textLeft = centerX - textBoxW * 0.5f
            val textTop = centerY - textBoxH * 0.5f
            val textRight = centerX + textBoxW * 0.5f
            val textBottom = centerY + textBoxH * 0.5f

            var unionLeft = min(engLeft, textLeft)
            var unionTop = min(engTop, textTop)
            var unionRight = max(engRight, textRight)
            var unionBottom = max(engBottom, textBottom)

            val unionW = (unionRight - unionLeft).coerceAtMost(screenW)
            val unionH = (unionBottom - unionTop).coerceAtMost(screenH)

            unionLeft = unionLeft.coerceIn(0f, max(0f, screenW - unionW))
            unionTop = unionTop.coerceIn(0f, max(0f, screenH - unionH))
            unionRight = (unionLeft + unionW).coerceAtMost(screenW)
            unionBottom = (unionTop + unionH).coerceAtMost(screenH)

            return MeasuredBox(
                boxRect = RectF(unionLeft, unionTop, unionRight, unionBottom),
                layout = layout,
                fontSizePx = finalFontSizePx
            )
        }

        private fun resolveVerticalOverlaps(rects: List<RectF>, screenH: Float, gapPx: Float) {
            if (rects.size <= 1) return
            val sorted = rects.sortedBy { it.top }

            for (i in 1 until sorted.size) {
                val curr = sorted[i]
                for (j in 0 until i) {
                    val prev = sorted[j]
                    val horizOverlap = prev.left < curr.right && prev.right > curr.left
                    if (horizOverlap && curr.top < prev.bottom + gapPx) {
                        val boxH = curr.height()
                        val newTop = prev.bottom + gapPx
                        curr.top = newTop
                        curr.bottom = newTop + boxH
                    }
                }
            }

            val last = sorted.last()
            if (last.bottom > screenH) {
                val shiftUp = last.bottom - screenH
                last.top = max(0f, last.top - shiftUp)
                last.bottom = screenH
                for (i in sorted.size - 2 downTo 0) {
                    val curr = sorted[i]
                    for (j in i + 1 until sorted.size) {
                        val next = sorted[j]
                        val horizOverlap = curr.left < next.right && curr.right > next.left
                        if (horizOverlap && curr.bottom + gapPx > next.top) {
                            val boxH = curr.height()
                            val newBottom = max(boxH, next.top - gapPx)
                            curr.bottom = newBottom
                            curr.top = max(0f, newBottom - boxH)
                        }
                    }
                }
            }
        }

        private fun buildAdaptiveMultiLineLayout(
            text: String,
            mappedW: Float,
            mappedH: Float,
            lineCount: Int,
            targetFontSizePx: Float,
            minTextPx: Float,
            maxWrapW: Float,
            maxBoxH: Float,
            paint: TextPaint
        ): Pair<StaticLayout, Float> {
            var fontSizePx = targetFontSizePx
            paint.textSize = fontSizePx

            val naturalSingleLineW = ceil(StaticLayout.getDesiredWidth(text, paint).toDouble()).toFloat()
            val isShortUiLabel = lineCount == 1 && naturalSingleLineW <= maxWrapW * 0.45f

            val wrapW = if (isShortUiLabel) {
                max(mappedW, naturalSingleLineW).coerceAtMost(maxWrapW)
            } else {
                val balancedTarget = naturalSingleLineW / max(1, lineCount).toFloat() * 1.15f
                max(mappedW, balancedTarget).coerceAtMost(maxWrapW)
            }

            var layout = buildStaticLayoutWithPaint(text, max(16, ceil(wrapW.toDouble()).toInt()), fontSizePx, paint)

            if (!isShortUiLabel && layout.height > mappedH * 1.45f && wrapW < maxWrapW) {
                val widerW = min(maxWrapW, max(wrapW * 1.30f, mappedW * 1.40f))
                val widerLayout = buildStaticLayoutWithPaint(text, max(16, ceil(widerW.toDouble()).toInt()), fontSizePx, paint)
                if (widerLayout.height < layout.height) {
                    layout = widerLayout
                }
            }

            while (layout.height > maxBoxH && fontSizePx > minTextPx) {
                fontSizePx = max(minTextPx, fontSizePx * 0.90f)
                layout = buildStaticLayoutWithPaint(text, max(16, ceil(maxWrapW.toDouble()).toInt()), fontSizePx, paint)
            }

            return layout to fontSizePx
        }

        private fun maxLineWidth(layout: StaticLayout): Float {
            var maxW = 0f
            for (i in 0 until layout.lineCount) {
                val w = layout.getLineWidth(i)
                if (w > maxW) maxW = w
            }
            return maxW
        }

        private fun buildStaticLayoutWithPaint(
            text: String,
            widthPx: Int,
            textSizePx: Float,
            paint: TextPaint
        ): StaticLayout {
            paint.textSize = textSizePx
            return StaticLayout.Builder
                .obtain(text, 0, text.length, paint, max(16, widthPx))
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setTextDirection(TextDirectionHeuristics.RTL)
                .setLineSpacing(0f, LINE_SPACING_MULTIPLIER)
                .setIncludePad(false)
                .build()
        }
    }
}

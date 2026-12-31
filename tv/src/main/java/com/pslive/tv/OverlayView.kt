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
                    buildStaticLayoutWithPaint(
                        text = text,
                        widthPx = measured.layout.width,
                        textSizePx = measured.fontSizePx,
                        paint = slot.strokePaint,
                        strokeOnly = true
                    )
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

            // Center Arabic text strictly inside the union box (which is anchored to srcRect center)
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
        private const val LINE_SPACING_MULTIPLIER = 1.06f

        private fun measureBlockBox(
            block: TvSubtitleBlock,
            screenW: Float,
            screenH: Float,
            density: Float,
            paint: TextPaint
        ): MeasuredBox? {
            val text = block.ar.trim()
            if (text.isEmpty()) return null

            // Tight full-coverage safety margin around exact source English bounds (8dp H, 4dp V)
            val maskPadX = 8f * density
            val maskPadY = 4f * density
            val glyphOverhangPx = 2f * density

            // 1. Exact TV pixel bounds of original English box (srcRect)
            val srcLeft = block.x.coerceIn(0f, 1f) * screenW
            val srcTop = block.y.coerceIn(0f, 1f) * screenH
            val srcW = block.w.coerceIn(0.01f, 1f) * screenW
            val srcH = block.h.coerceIn(0.01f, 1f) * screenH
            val srcRect = RectF(srcLeft, srcTop, srcLeft + srcW, srcTop + srcH)

            // 2. Expanded maskRect so every English glyph, outline, and drop shadow is 100% covered
            val maskRect = RectF(
                srcRect.left - maskPadX,
                srcRect.top - maskPadY,
                srcRect.right + maskPadX,
                srcRect.bottom + maskPadY
            )

            // 3. Auto-fit Arabic RTL StaticLayout strictly inside maskRect without drifting or colliding
            val minTextPx = max(12f, screenH * 0.0115f)
            val maxTextPx = max(minTextPx, min(screenH * 0.036f, 40f))

            val rawLineHeightPx = if (block.avgLineHeightNorm > 0.001f) {
                block.avgLineHeightNorm * screenH
            } else {
                srcRect.height() / max(1, block.lineCount).toFloat()
            }
            val startFontSizePx = (rawLineHeightPx * 0.92f).coerceIn(minTextPx, maxTextPx)

            val minTextWidth = min(screenW, 48f * density)
            val layoutWidthPx = max(maskRect.width(), minTextWidth)
                .coerceAtMost(screenW)
                .let { max(16, ceil(it.toDouble()).toInt()) }

            val (layout, finalFontSizePx) = buildAutoFitRtlLayout(
                text = text,
                layoutWidthPx = layoutWidthPx,
                targetHeightPx = max(16f, maskRect.height()),
                startFontSizePx = startFontSizePx,
                minTextPx = minTextPx,
                paint = paint
            )

            // 4. Final solid black box = union(maskRect, rendered Arabic bounds centered strictly on srcRect center)
            val measuredTextW = max(maxLineWidth(layout), 1f) + glyphOverhangPx * 2f
            val measuredTextH = max(layout.height.toFloat(), 1f) + glyphOverhangPx
            val centerX = srcRect.centerX()
            val centerY = srcRect.centerY()

            val textBoxW = (measuredTextW + maskPadX).coerceAtMost(screenW)
            val textBoxH = (measuredTextH + maskPadY).coerceAtMost(screenH)
            val textRect = RectF(
                centerX - textBoxW * 0.5f,
                centerY - textBoxH * 0.5f,
                centerX + textBoxW * 0.5f,
                centerY + textBoxH * 0.5f
            )

            var unionLeft = min(maskRect.left, textRect.left)
            var unionTop = min(maskRect.top, textRect.top)
            var unionRight = max(maskRect.right, textRect.right)
            var unionBottom = max(maskRect.bottom, textRect.bottom)

            val unionW = (unionRight - unionLeft).coerceAtMost(screenW)
            val unionH = (unionBottom - unionTop).coerceAtMost(screenH)

            // Clamp only to TV screen edges (never push vertically relative to other boxes)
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

        private fun buildAutoFitRtlLayout(
            text: String,
            layoutWidthPx: Int,
            targetHeightPx: Float,
            startFontSizePx: Float,
            minTextPx: Float,
            paint: TextPaint
        ): Pair<StaticLayout, Float> {
            var fontSizePx = startFontSizePx
            var layout = buildStaticLayoutWithPaint(text, layoutWidthPx, fontSizePx, paint)

            while (layout.height.toFloat() > targetHeightPx && fontSizePx > minTextPx) {
                val stepDown = max(0.75f, fontSizePx * 0.08f)
                val nextSize = max(minTextPx, fontSizePx - stepDown)
                if (nextSize >= fontSizePx) break
                fontSizePx = nextSize
                layout = buildStaticLayoutWithPaint(text, layoutWidthPx, fontSizePx, paint)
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
            paint: TextPaint,
            strokeOnly: Boolean = false
        ): StaticLayout {
            paint.textSize = textSizePx
            val styled: CharSequence = PlayStationIconRenderer.buildStyledText(text, textSizePx, strokeOnly)
            return StaticLayout.Builder
                .obtain(styled, 0, styled.length, paint, max(16, widthPx))
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setTextDirection(TextDirectionHeuristics.RTL)
                .setLineSpacing(0f, LINE_SPACING_MULTIPLIER)
                .setIncludePad(false)
                .build()
        }
    }
}

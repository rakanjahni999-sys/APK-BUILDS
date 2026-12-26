package com.pslive.phone

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import android.util.TypedValue
import android.view.View
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Miniature programmatic 16:9 Mars colony game-screen preview demonstrating the exact
 * live background darkness/opacity (100% solid pure black down to 0% fully transparent)
 * directly over English in-game text.
 */
class OpacityPreviewView(context: Context) : View(context) {

    private var opacityPercent: Int = 100

    private val clipPath = Path()
    private val frameRect = RectF()
    private val boxRect = RectF()

    private val skyPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val planetPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val terrainPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val starPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }
    private val colonyLightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#FDE68A")
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#3F3F46")
    }
    private val boxPaint = Paint().apply {
        style = Paint.Style.FILL
        isAntiAlias = false
        isDither = false
    }
    private val hudBadgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(170, 20, 12, 12)
    }
    private val hudTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FDBA74")
        typeface = Typeface.DEFAULT_BOLD
    }
    private val englishPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFF7ED")
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    }
    private val arabicPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        alpha = 255
        typeface = Typeface.DEFAULT_BOLD
    }
    private val arabicStrokePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        alpha = 255
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
        typeface = Typeface.DEFAULT_BOLD
    }

    private var cachedW = -1
    private var cachedH = -1

    // Fixed deterministic star field (normalized x, y, radiusPxFactor, alpha)
    private val stars = floatArrayOf(
        0.07f, 0.14f, 1.3f, 220f,
        0.14f, 0.28f, 1.0f, 165f,
        0.22f, 0.10f, 1.5f, 240f,
        0.31f, 0.22f, 0.9f, 150f,
        0.41f, 0.09f, 1.1f, 195f,
        0.53f, 0.16f, 1.4f, 230f,
        0.66f, 0.11f, 1.0f, 185f,
        0.79f, 0.20f, 1.6f, 245f,
        0.88f, 0.13f, 1.1f, 190f,
        0.93f, 0.30f, 1.2f, 210f,
        0.60f, 0.29f, 0.9f, 155f,
        0.47f, 0.25f, 1.0f, 160f,
        0.26f, 0.37f, 0.8f, 130f,
        0.73f, 0.36f, 1.0f, 145f,
        0.04f, 0.40f, 1.1f, 175f
    )

    init {
        layoutDirection = LAYOUT_DIRECTION_LTR
    }

    fun setOpacityPercent(value: Int) {
        val clamped = value.coerceIn(0, 100)
        if (opacityPercent != clamped) {
            opacityPercent = clamped
            invalidate()
        }
    }

    fun getOpacityPercent(): Int = opacityPercent

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val desiredH = max(dp(168f).toInt(), (w * 9f / 16f).toInt())
        val finalW = resolveSize(w, widthMeasureSpec)
        val finalH = resolveSize(desiredH, heightMeasureSpec)
        setMeasuredDimension(finalW, finalH)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 4f || h <= 4f) return

        val density = resources.displayMetrics.density
        val cornerRadius = dp(12f)
        val borderW = max(1f, dp(1.2f))

        frameRect.set(borderW * 0.5f, borderW * 0.5f, w - borderW * 0.5f, h - borderW * 0.5f)
        clipPath.reset()
        clipPath.addRoundRect(frameRect, cornerRadius, cornerRadius, Path.Direction.CW)

        if (cachedW != width || cachedH != height) {
            rebuildShaders(w, h)
            cachedW = width
            cachedH = height
        }

        val saved = canvas.save()
        canvas.clipPath(clipPath)

        // 1. Deep space -> fiery Mars horizon gradient
        canvas.drawRect(0f, 0f, w, h, skyPaint)

        // 2. Crisp star field
        var si = 0
        while (si + 3 < stars.size) {
            starPaint.alpha = stars[si + 3].toInt().coerceIn(0, 255)
            canvas.drawCircle(stars[si] * w, stars[si + 1] * h, stars[si + 2] * density * 0.9f, starPaint)
            si += 4
        }

        // 3. Large glowing Mars planet rising above the horizon
        val planetCx = w * 0.72f
        val planetCy = h * 0.36f
        val planetR = min(w, h) * 0.27f
        canvas.drawCircle(planetCx, planetCy, planetR * 1.48f, haloPaint)
        canvas.drawCircle(planetCx, planetCy, planetR, planetPaint)

        // 4. Layered Martian mountain ridges and rocky ground
        val farRidge = Path().apply {
            moveTo(0f, h * 0.62f)
            lineTo(w * 0.12f, h * 0.52f)
            lineTo(w * 0.27f, h * 0.59f)
            lineTo(w * 0.42f, h * 0.49f)
            lineTo(w * 0.58f, h * 0.58f)
            lineTo(w * 0.76f, h * 0.53f)
            lineTo(w * 0.91f, h * 0.59f)
            lineTo(w, h * 0.54f)
            lineTo(w, h)
            lineTo(0f, h)
            close()
        }
        terrainPaint.color = Color.parseColor("#5C1D0C")
        canvas.drawPath(farRidge, terrainPaint)

        val midRidge = Path().apply {
            moveTo(0f, h * 0.70f)
            lineTo(w * 0.18f, h * 0.62f)
            lineTo(w * 0.36f, h * 0.68f)
            lineTo(w * 0.52f, h * 0.61f)
            lineTo(w * 0.69f, h * 0.69f)
            lineTo(w * 0.87f, h * 0.64f)
            lineTo(w, h * 0.68f)
            lineTo(w, h)
            lineTo(0f, h)
            close()
        }
        terrainPaint.color = Color.parseColor("#3B1209")
        canvas.drawPath(midRidge, terrainPaint)

        // Colony dome silhouette & warm amber windows on the horizon
        val domeCx = w * 0.24f
        val domeCy = h * 0.64f
        val domeR = min(w, h) * 0.085f
        terrainPaint.color = Color.parseColor("#1F0B07")
        canvas.drawArc(
            RectF(domeCx - domeR, domeCy - domeR * 0.7f, domeCx + domeR, domeCy + domeR * 0.7f),
            180f,
            180f,
            true,
            terrainPaint
        )
        canvas.drawCircle(domeCx - domeR * 0.35f, domeCy - domeR * 0.16f, dp(1.8f), colonyLightPaint)
        canvas.drawCircle(domeCx, domeCy - domeR * 0.22f, dp(2.0f), colonyLightPaint)
        canvas.drawCircle(domeCx + domeR * 0.35f, domeCy - domeR * 0.14f, dp(1.8f), colonyLightPaint)

        val foreGround = Path().apply {
            moveTo(0f, h * 0.82f)
            lineTo(w * 0.22f, h * 0.77f)
            lineTo(w * 0.50f, h * 0.80f)
            lineTo(w * 0.78f, h * 0.75f)
            lineTo(w, h * 0.80f)
            lineTo(w, h)
            lineTo(0f, h)
            close()
        }
        terrainPaint.color = Color.parseColor("#240A06")
        canvas.drawPath(foreGround, terrainPaint)

        // 5. Small top-left game HUD pill for authentic console look
        hudTextPaint.textSize = sp(9.5f)
        val hudLabel = "SOL 14  •  COLONY SHIP"
        val hudW = hudTextPaint.measureText(hudLabel) + dp(14f)
        val hudH = dp(18f)
        val hudRect = RectF(dp(10f), dp(10f), dp(10f) + hudW, dp(10f) + hudH)
        canvas.drawRoundRect(hudRect, dp(4f), dp(4f), hudBadgePaint)
        val hudBaseY = hudRect.centerY() - (hudTextPaint.descent() + hudTextPaint.ascent()) * 0.5f
        canvas.drawText(hudLabel, hudRect.left + dp(7f), hudBaseY, hudTextPaint)

        // 6. Underlying English game dialogue text
        val engWidthPx = max(60, (w * 0.80f).toInt())
        englishPaint.textSize = sp(12.5f)
        englishPaint.setShadowLayer(dp(3f), 0f, dp(1f), Color.BLACK)
        val engLayout = StaticLayout.Builder
            .obtain(SAMPLE_ENGLISH, 0, SAMPLE_ENGLISH.length, englishPaint, engWidthPx)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setTextDirection(TextDirectionHeuristics.LTR)
            .setLineSpacing(0f, 1.15f)
            .setIncludePad(false)
            .build()

        val textCenterY = h * 0.68f
        val engX = (w - engLayout.width) * 0.5f
        val engY = textCenterY - engLayout.height * 0.5f
        canvas.save()
        canvas.translate(engX, engY)
        engLayout.draw(canvas)
        canvas.restore()

        // 7. Live Arabic translation box centered directly OVER the English text
        val hPad = dp(14f)
        val vPad = dp(9f)
        val maxArW = max(60, (w * 0.86f - hPad * 2f).toInt())
        arabicPaint.textSize = sp(13.5f)
        val arLayout = StaticLayout.Builder
            .obtain(SAMPLE_ARABIC, 0, SAMPLE_ARABIC.length, arabicPaint, maxArW)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setTextDirection(TextDirectionHeuristics.RTL)
            .setLineSpacing(0f, 1.12f)
            .setIncludePad(false)
            .build()

        val engBoxW = engLayout.width + hPad * 2f
        val engBoxH = engLayout.height + vPad * 2f
        val arBoxW = maxLineWidth(arLayout) + hPad * 2f
        val arBoxH = arLayout.height + vPad * 2f
        val finalBoxW = min(w - dp(12f), max(engBoxW, arBoxW))
        val finalBoxH = min(h - dp(16f), max(engBoxH, arBoxH))

        val boxLeft = (w - finalBoxW) * 0.5f
        val boxTop = (textCenterY - finalBoxH * 0.5f).coerceIn(dp(8f), h - finalBoxH - dp(8f))
        boxRect.set(boxLeft, boxTop, boxLeft + finalBoxW, boxTop + finalBoxH)

        val clampedOpacity = opacityPercent.coerceIn(0, 100)
        val alphaByte = (clampedOpacity * 255) / 100
        if (alphaByte > 0) {
            boxPaint.style = Paint.Style.FILL
            boxPaint.isAntiAlias = false
            boxPaint.isDither = false
            boxPaint.xfermode = null
            boxPaint.color = Color.argb(alphaByte, 0, 0, 0)
            boxPaint.alpha = alphaByte
            canvas.drawRect(
                floor(boxRect.left),
                floor(boxRect.top),
                ceil(boxRect.right),
                ceil(boxRect.bottom),
                boxPaint
            )
        }

        // Crisp white Modern Standard Arabic text (with black stroke/shadow below 40%)
        val isLowOpacity = clampedOpacity < 40
        if (isLowOpacity) {
            arabicPaint.setShadowLayer(dp(3.5f), 0f, dp(1.2f), Color.BLACK)
        } else {
            arabicPaint.clearShadowLayer()
        }

        val arDrawX = boxRect.left + (boxRect.width() - arLayout.width) * 0.5f
        val arDrawY = boxRect.top + (boxRect.height() - arLayout.height) * 0.5f
        canvas.save()
        canvas.translate(arDrawX, arDrawY)
        if (isLowOpacity) {
            arabicStrokePaint.textSize = arabicPaint.textSize
            arabicStrokePaint.strokeWidth = max(2.8f, dp(2.4f))
            val strokeLayout = StaticLayout.Builder
                .obtain(SAMPLE_ARABIC, 0, SAMPLE_ARABIC.length, arabicStrokePaint, maxArW)
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setTextDirection(TextDirectionHeuristics.RTL)
                .setLineSpacing(0f, 1.12f)
                .setIncludePad(false)
                .build()
            strokeLayout.draw(canvas)
        }
        arLayout.draw(canvas)
        canvas.restore()

        canvas.restoreToCount(saved)

        // Subtle outer border
        borderPaint.strokeWidth = borderW
        canvas.drawRoundRect(frameRect, cornerRadius, cornerRadius, borderPaint)
    }

    private fun rebuildShaders(w: Float, h: Float) {
        skyPaint.shader = LinearGradient(
            0f,
            0f,
            0f,
            h,
            intArrayOf(
                Color.parseColor("#050714"),
                Color.parseColor("#1D1028"),
                Color.parseColor("#7C2D12"),
                Color.parseColor("#C2410C"),
                Color.parseColor("#431407")
            ),
            floatArrayOf(0f, 0.30f, 0.56f, 0.72f, 1f),
            Shader.TileMode.CLAMP
        )

        val planetCx = w * 0.72f
        val planetCy = h * 0.36f
        val planetR = min(w, h) * 0.27f

        haloPaint.shader = RadialGradient(
            planetCx,
            planetCy,
            planetR * 1.48f,
            intArrayOf(
                Color.argb(120, 251, 146, 60),
                Color.argb(0, 251, 146, 60)
            ),
            floatArrayOf(0.55f, 1f),
            Shader.TileMode.CLAMP
        )

        planetPaint.shader = RadialGradient(
            planetCx - planetR * 0.32f,
            planetCy - planetR * 0.28f,
            planetR * 1.35f,
            intArrayOf(
                Color.parseColor("#FDBA74"),
                Color.parseColor("#EA580C"),
                Color.parseColor("#9A3412"),
                Color.parseColor("#431407")
            ),
            floatArrayOf(0f, 0.42f, 0.78f, 1f),
            Shader.TileMode.CLAMP
        )
    }

    private fun maxLineWidth(layout: StaticLayout): Float {
        var maxW = 0f
        for (i in 0 until layout.lineCount) {
            val lw = layout.getLineWidth(i)
            if (lw > maxW) maxW = lw
        }
        return maxW
    }

    private fun dp(value: Float): Float {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, resources.displayMetrics)
    }

    private fun sp(value: Float): Float {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, value, resources.displayMetrics)
    }

    companion object {
        private const val SAMPLE_ENGLISH = "Your Colony Ship contains some food and water for the crew."
        private const val SAMPLE_ARABIC = "تحتوي سفينة المستعمرة على مؤن من الطعام والماء لتلبية احتياجات الطاقم."
    }
}

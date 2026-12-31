package com.pslive.phone

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import java.io.File
import java.io.FileOutputStream
import kotlin.math.max

/**
 * Generates, caches, and previews the local PlayStation (PS5/PS4) controller icon pack
 * (Face buttons: Cross/Circle/Square/Triangle, D-Pad Arrows, L1-R3, Options, Touchpad).
 */
object PlayStationIconPack {

    data class IconSpec(
        val token: String,
        val fileName: String,
        val arLabel: String
    )

    val ALL_ICONS: List<IconSpec> = listOf(
        IconSpec("CROSS", "ps_cross.png", "إكس"),
        IconSpec("CIRCLE", "ps_circle.png", "دائرة"),
        IconSpec("SQUARE", "ps_square.png", "مربع"),
        IconSpec("TRIANGLE", "ps_triangle.png", "مثلث"),
        IconSpec("UP", "ps_up.png", "أعلى"),
        IconSpec("DOWN", "ps_down.png", "أسفل"),
        IconSpec("LEFT", "ps_left.png", "يسار"),
        IconSpec("RIGHT", "ps_right.png", "يمين"),
        IconSpec("DPAD", "ps_dpad.png", "الأسهم"),
        IconSpec("L1", "ps_l1.png", "L1"),
        IconSpec("L2", "ps_l2.png", "L2"),
        IconSpec("L3", "ps_l3.png", "L3"),
        IconSpec("R1", "ps_r1.png", "R1"),
        IconSpec("R2", "ps_r2.png", "R2"),
        IconSpec("R3", "ps_r3.png", "R3"),
        IconSpec("L", "ps_l.png", "L"),
        IconSpec("R", "ps_r.png", "R"),
        IconSpec("OPTIONS", "ps_options.png", "خيارات"),
        IconSpec("TOUCHPAD", "ps_touchpad.png", "اللمس")
    )

    val PREVIEW_TOKENS: List<String> = listOf(
        "CROSS", "CIRCLE", "SQUARE", "TRIANGLE",
        "UP", "DOWN", "LEFT", "RIGHT",
        "L1", "L2", "R1", "R2", "L3", "R3"
    )

    private fun packDir(context: Context): File {
        val dir = File(context.applicationContext.filesDir, "ps_icon_pack")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun installedCount(context: Context): Int {
        val dir = File(context.applicationContext.filesDir, "ps_icon_pack")
        if (!dir.exists()) return 0
        return ALL_ICONS.count { File(dir, it.fileName).exists() }
    }

    fun isPackInstalled(context: Context): Boolean {
        return installedCount(context) >= ALL_ICONS.size
    }

    fun installPack(context: Context): Int {
        val dir = packDir(context)
        var written = 0
        for (spec in ALL_ICONS) {
            val bmp = renderIconBitmap(spec.token, sizePx = 72)
            try {
                val outFile = File(dir, spec.fileName)
                FileOutputStream(outFile).use { fos ->
                    bmp.compress(Bitmap.CompressFormat.PNG, 100, fos)
                }
                written++
            } catch (_: Exception) {
            } finally {
                bmp.recycle()
            }
        }
        return written
    }

    fun renderIconBitmap(token: String, sizePx: Int = 56): Bitmap {
        val isWide = token == "L1" || token == "L2" || token == "R1" || token == "R2" ||
            token == "OPTIONS" || token == "TOUCHPAD"
        val h = max(24, sizePx)
        val w = if (isWide) (h * 1.45f).toInt() else h

        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val pad = max(2f, h * 0.06f)
        val cx = w * 0.5f
        val cy = h * 0.5f
        val halfW = (w * 0.5f) - pad
        val halfH = (h * 0.5f) - pad

        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#18202C")
        }
        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = max(2f, h * 0.07f)
            color = Color.parseColor("#E5E7EB")
        }
        val symbolPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = max(2.8f, h * 0.105f)
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
        }

        when (token.uppercase()) {
            "CROSS" -> {
                canvas.drawCircle(cx, cy, halfH, bgPaint)
                canvas.drawCircle(cx, cy, halfH, borderPaint)
                symbolPaint.color = Color.parseColor("#60A5FA")
                val r = halfH * 0.45f
                canvas.drawLine(cx - r, cy - r, cx + r, cy + r, symbolPaint)
                canvas.drawLine(cx + r, cy - r, cx - r, cy + r, symbolPaint)
            }
            "CIRCLE" -> {
                canvas.drawCircle(cx, cy, halfH, bgPaint)
                canvas.drawCircle(cx, cy, halfH, borderPaint)
                symbolPaint.color = Color.parseColor("#F87171")
                canvas.drawCircle(cx, cy, halfH * 0.48f, symbolPaint)
            }
            "SQUARE" -> {
                canvas.drawCircle(cx, cy, halfH, bgPaint)
                canvas.drawCircle(cx, cy, halfH, borderPaint)
                symbolPaint.color = Color.parseColor("#F472B6")
                val r = halfH * 0.44f
                canvas.drawRect(cx - r, cy - r, cx + r, cy + r, symbolPaint)
            }
            "TRIANGLE" -> {
                canvas.drawCircle(cx, cy, halfH, bgPaint)
                canvas.drawCircle(cx, cy, halfH, borderPaint)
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
                val corner = h * 0.22f
                canvas.drawRoundRect(rect, corner, corner, bgPaint)
                canvas.drawRoundRect(rect, corner, corner, borderPaint)
                fillPaint.color = Color.parseColor("#38BDF8")
                val r = halfH * 0.54f
                val path = Path()
                when (token.uppercase()) {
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
                canvas.drawPath(path, fillPaint)
            }
            "DPAD" -> {
                val rect = RectF(cx - halfW, cy - halfH, cx + halfW, cy + halfH)
                val corner = h * 0.22f
                canvas.drawRoundRect(rect, corner, corner, bgPaint)
                canvas.drawRoundRect(rect, corner, corner, borderPaint)
                fillPaint.color = Color.WHITE
                val armW = halfH * 0.28f
                val armL = halfH * 0.68f
                canvas.drawRect(cx - armW, cy - armL, cx + armW, cy + armL, fillPaint)
                canvas.drawRect(cx - armL, cy - armW, cx + armL, cy + armW, fillPaint)
            }
            "L1", "L2", "R1", "R2" -> {
                val rect = RectF(cx - halfW, cy - halfH * 0.86f, cx + halfW, cy + halfH * 0.86f)
                val corner = h * 0.34f
                canvas.drawRoundRect(rect, corner, corner, bgPaint)
                canvas.drawRoundRect(rect, corner, corner, borderPaint)
                labelPaint.textSize = h * 0.48f
                val lfm = labelPaint.fontMetrics
                canvas.drawText(token.uppercase(), cx, cy - (lfm.ascent + lfm.descent) * 0.5f, labelPaint)
            }
            "L3", "R3", "L", "R" -> {
                canvas.drawCircle(cx, cy, halfH, bgPaint)
                canvas.drawCircle(cx, cy, halfH, borderPaint)
                labelPaint.textSize = h * (if (token.length == 2) 0.42f else 0.50f)
                val lfm = labelPaint.fontMetrics
                canvas.drawText(token.uppercase(), cx, cy - (lfm.ascent + lfm.descent) * 0.5f, labelPaint)
            }
            "OPTIONS" -> {
                val rect = RectF(cx - halfW, cy - halfH * 0.82f, cx + halfW, cy + halfH * 0.82f)
                val corner = h * 0.34f
                canvas.drawRoundRect(rect, corner, corner, bgPaint)
                canvas.drawRoundRect(rect, corner, corner, borderPaint)
                symbolPaint.color = Color.WHITE
                symbolPaint.strokeWidth = max(2f, h * 0.08f)
                val lx = halfW * 0.45f
                val dy = halfH * 0.32f
                canvas.drawLine(cx - lx, cy - dy, cx + lx, cy - dy, symbolPaint)
                canvas.drawLine(cx - lx, cy, cx + lx, cy, symbolPaint)
                canvas.drawLine(cx - lx, cy + dy, cx + lx, cy + dy, symbolPaint)
            }
            "TOUCHPAD" -> {
                val rect = RectF(cx - halfW, cy - halfH * 0.78f, cx + halfW, cy + halfH * 0.78f)
                val corner = h * 0.22f
                canvas.drawRoundRect(rect, corner, corner, bgPaint)
                canvas.drawRoundRect(rect, corner, corner, borderPaint)
                fillPaint.color = Color.parseColor("#94A3B8")
                val inner = RectF(cx - halfW * 0.65f, cy - halfH * 0.42f, cx + halfW * 0.65f, cy + halfH * 0.42f)
                canvas.drawRoundRect(inner, corner * 0.5f, corner * 0.5f, fillPaint)
            }
        }
        return bmp
    }
}

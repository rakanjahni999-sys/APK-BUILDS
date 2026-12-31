package com.pslive.phone

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Compact 36dp draggable circular floating button on the edge of the phone screen.
 * - Uses pure geometric Canvas icons (ZERO English letters so OCR never picks it up).
 * - Tapping opens a tiny menu right next to it: [إيقاف مؤقت / تشغيل] and [إنهاء].
 * - Pausing keeps the circular button visible (amber Play state).
 * - Stopping ("إنهاء") removes the floating button completely.
 */
class FloatingControlOverlay(
    private val context: Context,
    private val prefs: Prefs,
    private val onTogglePause: () -> Unit,
    private val onStopSession: () -> Unit
) {
    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var bubbleView: FloatingCircleView? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    private var menuView: LinearLayout? = null
    private var menuParams: WindowManager.LayoutParams? = null
    private var pauseActionView: TextView? = null

    private var isShown = false
    private var isPausedState = false
    private var isMenuOpen = false

    private val autoDismissMenuRunnable = Runnable {
        hideMenuLocked()
    }

    fun show(paused: Boolean = false) {
        mainHandler.post {
            isPausedState = paused
            if (!prefs.floatingButtonEnabled || !Settings.canDrawOverlays(context)) {
                hideLocked()
                return@post
            }
            if (isShown && bubbleView != null) {
                bubbleView?.setPaused(isPausedState)
                refreshMenuLabelLocked()
                return@post
            }

            try {
                val (screenW, screenH) = getScreenSize()
                val sizePx = dp(BUBBLE_SIZE_DP)

                val savedX = prefs.floatingX
                val savedY = prefs.floatingY
                val initX = if (savedX >= 0) {
                    savedX.coerceIn(0, max(0, screenW - sizePx))
                } else {
                    max(0, screenW - sizePx - dp(6))
                }
                val initY = if (savedY >= 0) {
                    savedY.coerceIn(dp(40), max(dp(40), screenH - sizePx - dp(40)))
                } else {
                    (screenH * 0.56f).roundToInt().coerceIn(dp(40), max(dp(40), screenH - sizePx - dp(40)))
                }

                val circle = FloatingCircleView(context).apply {
                    setPaused(isPausedState)
                }

                val params = WindowManager.LayoutParams(
                    sizePx,
                    sizePx,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.LEFT
                    x = initX
                    y = initY
                }

                attachTouchHandler(circle, params)
                wm.addView(circle, params)

                bubbleView = circle
                bubbleParams = params
                isShown = true
            } catch (_: Exception) {
                isShown = false
                bubbleView = null
                bubbleParams = null
            }
        }
    }

    fun updatePaused(paused: Boolean) {
        mainHandler.post {
            isPausedState = paused
            bubbleView?.setPaused(paused)
            refreshMenuLabelLocked()
        }
    }

    fun hide() {
        mainHandler.post {
            hideLocked()
        }
    }

    private fun hideLocked() {
        hideMenuLocked()
        val bv = bubbleView
        if (bv != null) {
            try {
                wm.removeView(bv)
            } catch (_: Exception) {
            }
        }
        bubbleView = null
        bubbleParams = null
        isShown = false
    }

    private fun attachTouchHandler(view: FloatingCircleView, params: WindowManager.LayoutParams) {
        val touchSlop = dp(8)
        var startRawX = 0f
        var startRawY = 0f
        var startParamX = 0
        var startParamY = 0
        var moved = false

        view.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startRawX = event.rawX
                    startRawY = event.rawY
                    startParamX = params.x
                    startParamY = params.y
                    moved = false
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - startRawX).roundToInt()
                    val dy = (event.rawY - startRawY).roundToInt()
                    if (abs(dx) > touchSlop || abs(dy) > touchSlop) {
                        moved = true
                        if (isMenuOpen) hideMenuLocked()
                    }
                    if (moved) {
                        val (screenW, screenH) = getScreenSize()
                        val sizePx = dp(BUBBLE_SIZE_DP)
                        params.x = (startParamX + dx).coerceIn(0, max(0, screenW - sizePx))
                        params.y = (startParamY + dy).coerceIn(dp(24), max(dp(24), screenH - sizePx - dp(24)))
                        try {
                            wm.updateViewLayout(view, params)
                        } catch (_: Exception) {
                        }
                    }
                    true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (!moved) {
                        toggleMenuLocked()
                    } else {
                        // Snap cleanly to the nearest left or right screen edge
                        val (screenW, screenH) = getScreenSize()
                        val sizePx = dp(BUBBLE_SIZE_DP)
                        val center = params.x + sizePx / 2
                        val margin = dp(6)
                        params.x = if (center < screenW / 2) margin else max(margin, screenW - sizePx - margin)
                        params.y = params.y.coerceIn(dp(24), max(dp(24), screenH - sizePx - dp(24)))
                        prefs.floatingX = params.x
                        prefs.floatingY = params.y
                        try {
                            wm.updateViewLayout(view, params)
                        } catch (_: Exception) {
                        }
                    }
                    true
                }

                else -> false
            }
        }
    }

    private fun toggleMenuLocked() {
        if (isMenuOpen) {
            hideMenuLocked()
        } else {
            showMenuLocked()
        }
    }

    private fun showMenuLocked() {
        hideMenuLocked()
        val bp = bubbleParams ?: return
        if (!Settings.canDrawOverlays(context)) return

        try {
            val container = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutDirection = View.LAYOUT_DIRECTION_RTL
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(12).toFloat()
                    setColor(Color.argb(242, 10, 12, 18))
                    setStroke(dp(1), Color.parseColor("#38BDF8"))
                }
                setPadding(dp(8), dp(6), dp(8), dp(6))
            }

            val pauseItem = createMenuItem(
                label = if (isPausedState) "▶ تشغيل" else "⏸ إيقاف مؤقت",
                textColor = if (isPausedState) Color.parseColor("#4ADE80") else Color.parseColor("#FACC15")
            ) {
                hideMenuLocked()
                onTogglePause()
            }
            pauseActionView = pauseItem
            container.addView(pauseItem)

            val divider = View(context).apply {
                setBackgroundColor(Color.parseColor("#27272A"))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    max(1, dp(1))
                ).apply {
                    topMargin = dp(4)
                    bottomMargin = dp(4)
                }
            }
            container.addView(divider)

            val stopItem = createMenuItem(
                label = "✕ إنهاء",
                textColor = Color.parseColor("#F87171")
            ) {
                hideLocked()
                onStopSession()
            }
            container.addView(stopItem)

            container.measure(
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            )
            val menuW = max(dp(116), container.measuredWidth)
            val menuH = max(dp(76), container.measuredHeight)
            val (screenW, screenH) = getScreenSize()
            val bubbleSize = dp(BUBBLE_SIZE_DP)
            val gap = dp(8)

            val onRightHalf = (bp.x + bubbleSize / 2) >= (screenW / 2)
            val menuX = if (onRightHalf) {
                (bp.x - menuW - gap).coerceAtLeast(dp(8))
            } else {
                (bp.x + bubbleSize + gap).coerceAtMost(max(dp(8), screenW - menuW - dp(8)))
            }
            val menuY = (bp.y + bubbleSize / 2 - menuH / 2)
                .coerceIn(dp(24), max(dp(24), screenH - menuH - dp(24)))

            val mParams = WindowManager.LayoutParams(
                menuW,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.LEFT
                x = menuX
                y = menuY
            }

            wm.addView(container, mParams)
            menuView = container
            menuParams = mParams
            isMenuOpen = true

            mainHandler.removeCallbacks(autoDismissMenuRunnable)
            mainHandler.postDelayed(autoDismissMenuRunnable, 6000L)
        } catch (_: Exception) {
            hideMenuLocked()
        }
    }

    private fun refreshMenuLabelLocked() {
        val pv = pauseActionView ?: return
        pv.text = if (isPausedState) "▶ تشغيل" else "⏸ إيقاف مؤقت"
        pv.setTextColor(if (isPausedState) Color.parseColor("#4ADE80") else Color.parseColor("#FACC15"))
    }

    private fun hideMenuLocked() {
        mainHandler.removeCallbacks(autoDismissMenuRunnable)
        val mv = menuView
        if (mv != null) {
            try {
                wm.removeView(mv)
            } catch (_: Exception) {
            }
        }
        menuView = null
        menuParams = null
        pauseActionView = null
        isMenuOpen = false
    }

    private fun createMenuItem(label: String, textColor: Int, onClick: () -> Unit): TextView {
        return TextView(context).apply {
            text = label
            setTextColor(textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(8), dp(10), dp(8))
            setOnClickListener { onClick() }
        }
    }

    private fun getScreenSize(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            max(1, bounds.width()) to max(1, bounds.height())
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(metrics)
            max(1, metrics.widthPixels) to max(1, metrics.heightPixels)
        }
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            context.resources.displayMetrics
        ).roundToInt()
    }

    private class FloatingCircleView(context: Context) : View(context) {
        private var paused = false

        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.argb(230, 8, 10, 16)
        }
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = max(2f, resources.displayMetrics.density * 2.0f)
        }
        private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }

        fun setPaused(isPaused: Boolean) {
            if (paused != isPaused) {
                paused = isPaused
                invalidate()
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width * 0.5f
            val cy = height * 0.5f
            val radius = min(cx, cy) - ringPaint.strokeWidth
            if (radius <= 2f) return

            canvas.drawCircle(cx, cy, radius, bgPaint)
            ringPaint.color = if (paused) Color.parseColor("#FACC15") else Color.parseColor("#38BDF8")
            canvas.drawCircle(cx, cy, radius, ringPaint)

            if (paused) {
                // Draw crisp Play triangle (amber/green) to indicate paused — tap to resume
                iconPaint.color = Color.parseColor("#4ADE80")
                val r = radius * 0.44f
                val path = Path().apply {
                    moveTo(cx - r * 0.55f, cy - r * 0.85f)
                    lineTo(cx + r * 0.95f, cy)
                    lineTo(cx - r * 0.55f, cy + r * 0.85f)
                    close()
                }
                canvas.drawPath(path, iconPaint)
            } else {
                // Draw crisp dual pause bars (white/cyan) to indicate live active translation
                iconPaint.color = Color.WHITE
                val barW = radius * 0.24f
                val barH = radius * 0.72f
                val gap = radius * 0.16f
                canvas.drawRoundRect(
                    cx - gap - barW, cy - barH * 0.5f,
                    cx - gap, cy + barH * 0.5f,
                    barW * 0.4f, barW * 0.4f,
                    iconPaint
                )
                canvas.drawRoundRect(
                    cx + gap, cy - barH * 0.5f,
                    cx + gap + barW, cy + barH * 0.5f,
                    barW * 0.4f, barW * 0.4f,
                    iconPaint
                )
            }
        }
    }

    companion object {
        // Compact 36dp circle — noticeably smaller than the drawn reference circle on screen
        private const val BUBBLE_SIZE_DP = 36
    }
}

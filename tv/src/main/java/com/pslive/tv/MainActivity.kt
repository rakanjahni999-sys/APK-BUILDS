package com.pslive.tv

import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var stateJob: Job? = null

    private lateinit var qrImageView: ImageView
    private lateinit var ipTextView: TextView
    private lateinit var extraIpsTextView: TextView
    private lateinit var statsTextView: TextView
    private lateinit var serverToggleBtn: Button
    private lateinit var testShowBtn: Button
    private lateinit var testHideBtn: Button
    private lateinit var overlayPermBtn: Button
    private lateinit var refreshIpBtn: Button

    private val stageViews = mutableMapOf<DiagnosticStage, Pair<TextView, TextView>>()
    private var lastQrContent: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        window.decorView.layoutDirection = View.LAYOUT_DIRECTION_RTL

        setContentView(buildTvUi())
        refreshNetworkQr()

        sendServiceAction(OverlayServerService.ACTION_START)
        serverToggleBtn.requestFocus()
    }

    override fun onStart() {
        super.onStart()
        observeTvState()
    }

    override fun onResume() {
        super.onResume()
        val hasPerm = Settings.canDrawOverlays(this)
        TvState.updateOverlayPermission(hasPerm)
        if (TvState.state.value.serverRunning) {
            sendServiceAction(OverlayServerService.ACTION_ENSURE_OVERLAY)
        }
        refreshNetworkQr()
    }

    override fun onStop() {
        stateJob?.cancel()
        stateJob = null
        super.onStop()
    }

    override fun onDestroy() {
        uiScope.cancel()
        super.onDestroy()
    }

    private fun buildTvUi(): View {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.BLACK)
            isFillViewport = true
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            setPadding(dp(28), dp(20), dp(28), dp(20))
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }
        scroll.addView(root)

        root.addView(createText("مترجم PS Live — شاشة Google TV (v3.8 شعارات PS + تغطية دقيقة)", 26f, Color.WHITE, true))
        root.addView(
            createText(
                "وجّه كاميرا الجوال لمسح الباركود للربط عبر الواي فاي. يدعم الريموت (D-Pad) والظهور فوق مدخل HDMI.",
                14f,
                Color.parseColor("#B3B3B3"),
                false
            ).apply { setPadding(0, dp(4), 0, dp(14)) }
        )

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        }

        val qrCard = createCard("الربط بالواي فاي (QR / IP)").apply {
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(14)
            }
        }

        val qrFrame = LinearLayout(this).apply {
            background = roundedBox(Color.WHITE, Color.parseColor("#38BDF8"), 10, 2)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(196), dp(196)).apply {
                topMargin = dp(4)
                bottomMargin = dp(10)
            }
        }
        qrImageView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        qrFrame.addView(qrImageView)
        qrCard.addView(qrFrame)

        ipTextView = createText("IP: جارٍ البحث...", 20f, Color.parseColor("#38BDF8"), true).apply {
            textDirection = View.TEXT_DIRECTION_LTR
            gravity = Gravity.CENTER
        }
        qrCard.addView(ipTextView)

        extraIpsTextView = createText("", 12f, Color.parseColor("#9CA3AF"), false).apply {
            textDirection = View.TEXT_DIRECTION_LTR
            gravity = Gravity.CENTER
            setPadding(0, dp(2), 0, dp(8))
        }
        qrCard.addView(extraIpsTextView)

        val adbBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBox(Color.parseColor("#0B0B0B"), Color.parseColor("#3F3F46"), 8, 1)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        adbBox.addView(
            createText("أمر ADB الاحتياطي إذا أخفى Google TV قائمة الصلاحية:", 11.5f, Color.parseColor("#D4D4D4"), false)
        )
        adbBox.addView(
            createText(
                "adb shell appops set com.pslive.tv SYSTEM_ALERT_WINDOW allow",
                12f,
                Color.parseColor("#FACC15"),
                true
            ).apply {
                textDirection = View.TEXT_DIRECTION_LTR
                setPadding(0, dp(4), 0, 0)
            }
        )
        qrCard.addView(adbBox)
        topRow.addView(qrCard)

        val ctrlCard = createCard("التحكم بالريموت (D-Pad)").apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.15f)
        }

        serverToggleBtn = createFocusableButton("إيقاف الخادم والطبقة", isPrimary = true) {
            if (TvState.state.value.serverRunning) {
                sendServiceAction(OverlayServerService.ACTION_STOP)
            } else {
                sendServiceAction(OverlayServerService.ACTION_START)
            }
        }
        testShowBtn = createFocusableButton("عرض ترجمة اختبارية الآن") {
            sendServiceAction(OverlayServerService.ACTION_TEST_SUBTITLE)
        }
        testHideBtn = createFocusableButton("إخفاء") {
            sendServiceAction(OverlayServerService.ACTION_CLEAR)
        }
        overlayPermBtn = createFocusableButton("فتح صلاحية الظهور فوق التطبيقات") {
            openOverlayPermissionScreen()
        }
        refreshIpBtn = createFocusableButton("تحديث عنوان IP والباركود") {
            refreshNetworkQr()
            sendServiceAction(OverlayServerService.ACTION_ENSURE_OVERLAY)
        }

        serverToggleBtn.id = View.generateViewId()
        testShowBtn.id = View.generateViewId()
        testHideBtn.id = View.generateViewId()
        overlayPermBtn.id = View.generateViewId()
        refreshIpBtn.id = View.generateViewId()

        serverToggleBtn.nextFocusDownId = testShowBtn.id
        testShowBtn.nextFocusUpId = serverToggleBtn.id
        testShowBtn.nextFocusDownId = testHideBtn.id
        testHideBtn.nextFocusUpId = testShowBtn.id
        testHideBtn.nextFocusDownId = overlayPermBtn.id
        overlayPermBtn.nextFocusUpId = testHideBtn.id
        overlayPermBtn.nextFocusDownId = refreshIpBtn.id
        refreshIpBtn.nextFocusUpId = overlayPermBtn.id

        ctrlCard.addView(serverToggleBtn)
        ctrlCard.addView(testShowBtn)
        ctrlCard.addView(testHideBtn)
        ctrlCard.addView(overlayPermBtn)
        ctrlCard.addView(refreshIpBtn)

        statsTextView = createText(
            "الحزم المستلمة: 0  |  المربعات النشطة: 0",
            12.5f,
            Color.parseColor("#B3B3B3"),
            false
        ).apply { setPadding(0, dp(6), 0, 0) }
        ctrlCard.addView(statsTextView)

        topRow.addView(ctrlCard)
        root.addView(topRow)

        val diagCard = createCard("لوحة التشخيص والحالة (المراحل الخمس)")
        val diagRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        DiagnosticStage.entries.forEachIndexed { idx, stage ->
            val cell = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = roundedBox(Color.parseColor("#0D0D0D"), Color.parseColor("#2A2A2A"), 8, 1)
                setPadding(dp(8), dp(8), dp(8), dp(8))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                    if (idx < DiagnosticStage.entries.size - 1) marginEnd = dp(6)
                }
            }
            val title = createText(stage.label, 12.5f, Color.WHITE, true)
            val msg = createText("...", 11.5f, Color.parseColor("#B3B3B3"), false).apply {
                setPadding(0, dp(3), 0, 0)
            }
            cell.addView(title)
            cell.addView(msg)
            stageViews[stage] = title to msg
            diagRow.addView(cell)
        }
        diagCard.addView(diagRow)
        root.addView(diagCard)

        return scroll
    }

    private fun observeTvState() {
        stateJob?.cancel()
        stateJob = uiScope.launch {
            TvState.state.collect { snap ->
                serverToggleBtn.text = if (snap.serverRunning) {
                    "إيقاف الخادم والطبقة"
                } else {
                    "تشغيل الخادم والطبقة"
                }

                overlayPermBtn.text = if (snap.hasOverlayPermission) {
                    "صلاحية الظهور فوق التطبيقات مفعّلة ✓"
                } else {
                    "فتح صلاحية الظهور فوق التطبيقات (مطلوب)"
                }

                statsTextView.text =
                    "الحزم المستلمة: ${snap.receivedPackets}  |  المربعات النشطة: ${snap.activeBlocksCount}" +
                        if (snap.lastClientIp.isNotBlank()) "  |  آخر مصدر: ${snap.lastClientIp}" else ""

                if (snap.ipAddress.isNotBlank()) {
                    renderQrForIp(snap.ipAddress, snap.allIps)
                }

                DiagnosticStage.entries.forEach { stage ->
                    val report = snap.reports[stage] ?: return@forEach
                    val (titleView, msgView) = stageViews[stage] ?: return@forEach
                    val color = when (report.level) {
                        StageLevel.OK -> Color.parseColor("#4ADE80")
                        StageLevel.WORKING -> Color.parseColor("#38BDF8")
                        StageLevel.WARNING -> Color.parseColor("#FACC15")
                        StageLevel.ERROR -> Color.parseColor("#F87171")
                        StageLevel.IDLE -> Color.parseColor("#9CA3AF")
                    }
                    titleView.text = stage.label
                    titleView.setTextColor(color)
                    msgView.text = report.message
                    msgView.setTextColor(
                        if (report.level == StageLevel.ERROR) Color.parseColor("#FECACA")
                        else Color.parseColor("#E5E7EB")
                    )
                }
            }
        }
    }

    private fun refreshNetworkQr() {
        val ips = NetworkUtils.getLocalIpv4Addresses()
        val mainIp = ips.firstOrNull().orEmpty()
        if (mainIp.isBlank()) {
            ipTextView.text = "IP غير متوفر — تحقق من Wi-Fi"
            extraIpsTextView.text = ""
            TvState.setStage(
                DiagnosticStage.CONNECTION,
                StageLevel.WARNING,
                "لم يُعثر على عنوان IP محلي — تأكد من اتصال الشاشة بنفس شبكة الواي فاي"
            )
            return
        }
        renderQrForIp(mainIp, ips)
    }

    private fun renderQrForIp(mainIp: String, allIps: List<String>) {
        ipTextView.text = "$mainIp:${OverlayServerService.PORT}"
        val extras = allIps.drop(1)
        extraIpsTextView.text = if (extras.isNotEmpty()) {
            "عناوين إضافية: ${extras.joinToString(", ")}"
        } else {
            "المنفذ: ${OverlayServerService.PORT}"
        }

        val payload = JSONObject()
            .put("ip", mainIp)
            .put("port", OverlayServerService.PORT)
            .put("app", "pslive")
            .toString()

        if (payload != lastQrContent) {
            lastQrContent = payload
            try {
                val bmp = QrUtils.generateQrBitmap(payload, dp(180))
                qrImageView.setImageBitmap(bmp)
            } catch (_: Exception) {
            }
        }
    }

    private fun openOverlayPermissionScreen() {
        try {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        } catch (_: Exception) {
            TvState.setStage(
                DiagnosticStage.DISPLAY,
                StageLevel.WARNING,
                "نظام Google TV أخفى قائمة الصلاحية — استخدم أمر ADB الظاهر أسفل الباركود"
            )
        }
    }

    private fun sendServiceAction(action: String) {
        val intent = Intent(this, OverlayServerService::class.java).apply {
            this.action = action
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun createCard(title: String): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBox(Color.parseColor("#080808"), Color.parseColor("#2A2A2A"), 12, 1)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            addView(createText(title, 15.5f, Color.WHITE, true).apply {
                setPadding(0, 0, 0, dp(8))
            })
        }
    }

    private fun createText(text: String, sizeSp: Float, color: Int, bold: Boolean): TextView {
        return TextView(this).apply {
            this.text = text
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
            setTextColor(color)
            typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        }
    }

    private fun createFocusableButton(
        label: String,
        isPrimary: Boolean = false,
        onClick: () -> Unit
    ): Button {
        val normalFill = if (isPrimary) Color.parseColor("#0369A1") else Color.parseColor("#141414")
        val normalStroke = if (isPrimary) Color.parseColor("#38BDF8") else Color.parseColor("#52525B")
        val focusedFill = Color.parseColor("#1E293B")
        val focusedStroke = Color.parseColor("#38BDF8")

        val selector = StateListDrawable().apply {
            addState(
                intArrayOf(android.R.attr.state_focused),
                roundedBox(focusedFill, focusedStroke, 10, 3)
            )
            addState(
                intArrayOf(android.R.attr.state_pressed),
                roundedBox(focusedFill, Color.WHITE, 10, 3)
            )
            addState(
                intArrayOf(),
                roundedBox(normalFill, normalStroke, 10, 1)
            )
        }

        return Button(this).apply {
            text = label
            isAllCaps = false
            isFocusable = true
            isFocusableInTouchMode = true
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            background = selector
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(11), dp(12), dp(11))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
            setOnClickListener { onClick() }
        }
    }

    private fun roundedBox(
        fillColor: Int,
        strokeColor: Int,
        radiusDp: Int,
        strokeDp: Int
    ): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(fillColor)
            setStroke(dp(strokeDp), strokeColor)
        }
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()
    }
}

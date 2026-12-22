package com.pslive.phone

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import kotlinx.coroutines.launch
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private lateinit var prefs: Prefs
    private lateinit var tcpSender: TcpSender
    private lateinit var translator: TranslatorEngine

    private lateinit var ipInput: EditText
    private lateinit var portInput: EditText
    private lateinit var apiKeyInput: EditText
    private lateinit var modelInput: EditText
    private lateinit var fallbackCheckbox: CheckBox
    private lateinit var modeMlRadio: RadioButton
    private lateinit var modeGeminiRadio: RadioButton
    private lateinit var fps20Radio: RadioButton
    private lateinit var fps25Radio: RadioButton
    private lateinit var fps30Radio: RadioButton
    private lateinit var captureToggleBtn: Button
    private lateinit var metricsText: TextView

    private val stageViews = mutableMapOf<DiagnosticStage, Pair<TextView, TextView>>()

    private val mediaProjectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val serviceIntent = Intent(this, CaptureService::class.java).apply {
                action = CaptureService.ACTION_START
                putExtra(CaptureService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(CaptureService.EXTRA_RESULT_DATA, result.data)
            }
            ContextCompat.startForegroundService(this, serviceIntent)
        } else {
            AppState.setStage(
                DiagnosticStage.CAPTURE,
                StageLevel.WARNING,
                "تم إلغاء إذن التقاط الشاشة من المستخدم"
            )
        }
    }

    private val qrScanLauncher = registerForActivityResult(ScanContract()) { result ->
        val raw = result.contents ?: return@registerForActivityResult
        parseAndSaveQrPayload(raw)
    }

    private val notificationPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        launchScreenCaptureConsent()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.decorView.layoutDirection = View.LAYOUT_DIRECTION_RTL

        prefs = Prefs(this)
        tcpSender = TcpSender(prefs)
        translator = TranslatorEngine(prefs)

        setContentView(buildContentView())
        loadPrefsIntoViews()
        observeAppState()
    }

    private fun buildContentView(): View {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.BLACK)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(18), dp(16), dp(32))
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }
        scroll.addView(root)

        root.addView(createText("مترجم PS Live — الجوال", 22f, Color.WHITE, true))
        root.addView(
            createText(
                "التقاط محلي عبر MediaProjection وإرسال الترجمة الفورية لشاشة Google TV.\nملاحظة: لا نطلب بريد أو كلمة مرور PlayStation. استخدم PXPlay أو Chiaki لتجنب حماية FLAG_SECURE.",
                12.5f,
                Color.parseColor("#B3B3B3"),
                false
            ).apply {
                setPadding(0, dp(4), 0, dp(14))
            }
        )

        val connCard = createCard("1. الربط مع شاشة Google TV")
        val scanQrBtn = createButton("مسح باركود QR من الشاشة", accent = true) {
            val options = ScanOptions().apply {
                setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                setPrompt("وجّه الكاميرا نحو باركود QR في شاشة التلفاز")
                setBeepEnabled(false)
                setOrientationLocked(false)
                setCaptureActivity(QrCaptureActivity::class.java)
            }
            qrScanLauncher.launch(options)
        }
        connCard.addView(scanQrBtn)

        val ipPortRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, dp(8))
        }
        ipInput = createInput("عنوان IP للشاشة (مثال: 192.168.1.25)", InputType.TYPE_CLASS_TEXT).apply {
            textDirection = View.TEXT_DIRECTION_LTR
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 2.2f).apply {
                marginEnd = dp(8)
            }
        }
        portInput = createInput("المنفذ", InputType.TYPE_CLASS_NUMBER).apply {
            textDirection = View.TEXT_DIRECTION_LTR
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        ipPortRow.addView(ipInput)
        ipPortRow.addView(portInput)
        connCard.addView(ipPortRow)

        connCard.addView(createButton("حفظ واختبار الاتصال (Ping)") {
            saveConnectionInputs()
            lifecycleScope.launch {
                val res = tcpSender.ping()
                if (res.ok) {
                    toast("الاتصال ممتاز بالشاشة")
                } else {
                    toast("تعذر الاتصال: ${res.rawMessage}")
                }
            }
        })
        root.addView(connCard)

        val testCard = createCard("2. اختبار الترجمة فوق HDMI قبل اللعب")
        val testRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        testRow.addView(
            createButton("حوار سفلي") {
                saveConnectionInputs()
                sendTestDialogue()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(6)
                }
            }
        )
        testRow.addView(
            createButton("عدة مربعات") {
                saveConnectionInputs()
                sendTestMultiBlocks()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(6)
                }
            }
        )
        testRow.addView(
            createButton("إخفاء فوري") {
                saveConnectionInputs()
                lifecycleScope.launch { tcpSender.sendClear() }
            }.apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
        )
        testCard.addView(testRow)
        root.addView(testCard)

        val captureCard = createCard("3. الالتقاط الحي والترجمة")
        captureToggleBtn = createButton("بدء الالتقاط الحي الآن", accent = true) {
            if (AppState.state.value.isCapturing) {
                val stopIntent = Intent(this, CaptureService::class.java).apply {
                    action = CaptureService.ACTION_STOP
                }
                startService(stopIntent)
            } else {
                saveAllSettings()
                requestNotificationAndStartCapture()
            }
        }
        captureCard.addView(captureToggleBtn)

        metricsText = createText(
            "الإطارات: 0  |  المربعات: 0  |  OCR: 0ms  |  الذاكرة المؤقتة: 0",
            12f,
            Color.parseColor("#B3B3B3"),
            false
        ).apply {
            setPadding(0, dp(8), 0, 0)
        }
        captureCard.addView(metricsText)
        root.addView(captureCard)

        val settingsCard = createCard("4. محرك الترجمة والإعدادات")
        val modeGroup = RadioGroup(this).apply {
            orientation = RadioGroup.VERTICAL
        }
        modeMlRadio = createRadio(TranslationMode.ML_KIT.label)
        modeGeminiRadio = createRadio(TranslationMode.GEMINI.label)
        modeGroup.addView(modeMlRadio)
        modeGroup.addView(modeGeminiRadio)
        settingsCard.addView(modeGroup)

        settingsCard.addView(
            createText("مفتاح Gemini API (اختياري — يُحفظ محلياً على جهازك فقط):", 12f, Color.parseColor("#D4D4D4"), false)
                .apply { setPadding(0, dp(10), 0, dp(4)) }
        )
        apiKeyInput = createInput(
            "اتركه فارغاً لاستخدام ML Kit المحلي",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        ).apply {
            textDirection = View.TEXT_DIRECTION_LTR
        }
        settingsCard.addView(apiKeyInput)

        settingsCard.addView(
            createText("نموذج Gemini (افتراضي: gemini-2.5-flash):", 12f, Color.parseColor("#D4D4D4"), false)
                .apply { setPadding(0, dp(8), 0, dp(4)) }
        )
        modelInput = createInput(Prefs.DEFAULT_GEMINI_MODEL, InputType.TYPE_CLASS_TEXT).apply {
            textDirection = View.TEXT_DIRECTION_LTR
        }
        settingsCard.addView(modelInput)

        fallbackCheckbox = CheckBox(this).apply {
            text = "استخدام ML Kit المحلي تلقائياً إذا تعثر Gemini"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setPadding(0, dp(6), 0, dp(6))
        }
        settingsCard.addView(fallbackCheckbox)

        settingsCard.addView(
            createText("معدل الالتقاط (إطار/ثانية):", 12f, Color.parseColor("#D4D4D4"), false)
                .apply { setPadding(0, dp(6), 0, dp(2)) }
        )
        val fpsGroup = RadioGroup(this).apply {
            orientation = RadioGroup.HORIZONTAL
        }
        fps20Radio = createRadio("2.0")
        fps25Radio = createRadio("2.5")
        fps30Radio = createRadio("3.0")
        fpsGroup.addView(fps20Radio)
        fpsGroup.addView(fps25Radio)
        fpsGroup.addView(fps30Radio)
        settingsCard.addView(fpsGroup)

        settingsCard.addView(createButton("حفظ الإعدادات") {
            saveAllSettings()
            toast("تم حفظ الإعدادات")
        })

        val extraRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        extraRow.addView(
            createButton("تجهيز نموذج ML Kit") {
                lifecycleScope.launch {
                    val res = translator.ensureLocalModelReady()
                    toast(if (res.isSuccess) "نموذج ML Kit جاهز" else "فشل تجهيز النموذج")
                }
            }.apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(6)
                }
            }
        )
        extraRow.addView(
            createButton("مسح ذاكرة الترجمة") {
                translator.clearCache()
                toast("تم مسح الذاكرة المؤقتة")
            }.apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
        )
        settingsCard.addView(extraRow)
        root.addView(settingsCard)

        val diagCard = createCard("5. لوحة التشخيص والحالة")
        DiagnosticStage.entries.forEach { stage ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = roundedBox(Color.parseColor("#0D0D0D"), Color.parseColor("#2A2A2A"), 8)
                setPadding(dp(10), dp(8), dp(10), dp(8))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(6) }
            }
            val titleView = createText(stage.label, 13f, Color.WHITE, true)
            val msgView = createText("...", 12f, Color.parseColor("#B3B3B3"), false).apply {
                setPadding(0, dp(2), 0, 0)
            }
            row.addView(titleView)
            row.addView(msgView)
            stageViews[stage] = titleView to msgView
            diagCard.addView(row)
        }
        root.addView(diagCard)

        return scroll
    }

    private fun loadPrefsIntoViews() {
        ipInput.setText(prefs.tvHost)
        portInput.setText(prefs.tvPort.toString())
        apiKeyInput.setText(prefs.geminiApiKey)
        modelInput.setText(prefs.geminiModel)
        fallbackCheckbox.isChecked = prefs.fallbackToLocal

        if (prefs.translationMode == TranslationMode.GEMINI) {
            modeGeminiRadio.isChecked = true
        } else {
            modeMlRadio.isChecked = true
        }

        when {
            prefs.targetFps <= 2.2f -> fps20Radio.isChecked = true
            prefs.targetFps >= 2.8f -> fps30Radio.isChecked = true
            else -> fps25Radio.isChecked = true
        }
    }

    private fun saveConnectionInputs() {
        prefs.tvHost = ipInput.text.toString().trim()
        prefs.tvPort = portInput.text.toString().trim().toIntOrNull() ?: Prefs.DEFAULT_PORT
    }

    private fun saveAllSettings() {
        saveConnectionInputs()
        prefs.translationMode = if (modeGeminiRadio.isChecked) TranslationMode.GEMINI else TranslationMode.ML_KIT
        prefs.geminiApiKey = apiKeyInput.text.toString().trim()
        prefs.geminiModel = modelInput.text.toString().trim().ifBlank { Prefs.DEFAULT_GEMINI_MODEL }
        prefs.fallbackToLocal = fallbackCheckbox.isChecked
        prefs.targetFps = when {
            fps20Radio.isChecked -> 2.0f
            fps30Radio.isChecked -> 3.0f
            else -> 2.5f
        }
    }

    private fun parseAndSaveQrPayload(raw: String) {
        try {
            val trimmed = raw.trim()
            if (trimmed.startsWith("{")) {
                val json = JSONObject(trimmed)
                val ip = json.optString("ip", "")
                val port = json.optInt("port", Prefs.DEFAULT_PORT)
                if (ip.isNotBlank()) {
                    ipInput.setText(ip)
                    portInput.setText(port.toString())
                    saveConnectionInputs()
                    lifecycleScope.launch { tcpSender.ping() }
                    toast("تم قراءة عنوان الشاشة: $ip:$port")
                    return
                }
            }
            val parts = trimmed.split(":")
            val ip = parts.firstOrNull()?.trim().orEmpty()
            val port = parts.getOrNull(1)?.trim()?.toIntOrNull() ?: Prefs.DEFAULT_PORT
            if (ip.isNotBlank()) {
                ipInput.setText(ip)
                portInput.setText(port.toString())
                saveConnectionInputs()
                lifecycleScope.launch { tcpSender.ping() }
                toast("تم قراءة عنوان الشاشة: $ip:$port")
            } else {
                AppState.setStage(DiagnosticStage.CONNECTION, StageLevel.ERROR, "صيغة QR غير صالحة")
            }
        } catch (e: Exception) {
            AppState.setStage(DiagnosticStage.CONNECTION, StageLevel.ERROR, "تعذر قراءة بيانات QR: ${e.message}")
        }
    }

    private fun sendTestDialogue() {
        val sample = listOf(
            SubtitleBlock(
                x = 0.14f,
                y = 0.78f,
                w = 0.72f,
                h = 0.11f,
                src = "Hold tight! The gate is opening ahead.",
                ar = "تماسك! البوابة تفتح أمامنا الآن."
            )
        )
        lifecycleScope.launch {
            tcpSender.sendBlocks(System.currentTimeMillis(), sample)
        }
    }

    private fun sendTestMultiBlocks() {
        val samples = listOf(
            SubtitleBlock(0.06f, 0.08f, 0.30f, 0.08f, "OBJECTIVE: Find the key", "الهدف: اعثر على المفتاح"),
            SubtitleBlock(0.68f, 0.10f, 0.26f, 0.07f, "Press X to Interact", "اضغط X للتفاعل"),
            SubtitleBlock(0.15f, 0.80f, 0.70f, 0.10f, "Be careful, enemies are nearby.", "احذر، هناك أعداء بالقرب منك.")
        )
        lifecycleScope.launch {
            tcpSender.sendBlocks(System.currentTimeMillis(), samples)
        }
    }

    private fun requestNotificationAndStartCapture() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }
        launchScreenCaptureConsent()
    }

    private fun launchScreenCaptureConsent() {
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjectionLauncher.launch(manager.createScreenCaptureIntent())
    }

    private fun observeAppState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                AppState.state.collect { snap ->
                    captureToggleBtn.text = if (snap.isCapturing) "إيقاف الالتقاط الحي" else "بدء الالتقاط الحي الآن"
                    captureToggleBtn.background = roundedBox(
                        if (snap.isCapturing) Color.parseColor("#7F1D1D") else Color.parseColor("#0284C7"),
                        if (snap.isCapturing) Color.parseColor("#F87171") else Color.parseColor("#38BDF8"),
                        10
                    )

                    metricsText.text =
                        "الإطارات: ${snap.framesProcessed}  |  المربعات: ${snap.activeBlocksCount}  |  OCR: ${snap.lastOcrMs}ms  |  Cache: ${snap.cacheHits}"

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
    }

    private fun createCard(title: String): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBox(Color.parseColor("#080808"), Color.parseColor("#2A2A2A"), 12)
            setPadding(dp(14), dp(12), dp(14), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
            addView(createText(title, 15f, Color.WHITE, true).apply {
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

    private fun createInput(hintText: String, inputTypeFlags: Int): EditText {
        return EditText(this).apply {
            hint = hintText
            inputType = inputTypeFlags
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#6B7280"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            background = roundedBox(Color.parseColor("#111111"), Color.parseColor("#3F3F46"), 8)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
    }

    private fun createButton(label: String, accent: Boolean = false, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            isAllCaps = false
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.DEFAULT_BOLD
            background = if (accent) {
                roundedBox(Color.parseColor("#0284C7"), Color.parseColor("#38BDF8"), 10)
            } else {
                roundedBox(Color.parseColor("#18181B"), Color.parseColor("#52525B"), 10)
            }
            setPadding(dp(10), dp(10), dp(10), dp(10))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener { onClick() }
        }
    }

    private fun createRadio(label: String): RadioButton {
        return RadioButton(this).apply {
            text = label
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(4), dp(4), dp(12), dp(4))
        }
    }

    private fun roundedBox(fillColor: Int, strokeColor: Int, radiusDp: Int): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(fillColor)
            setStroke(dp(1), strokeColor)
        }
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    override fun onDestroy() {
        translator.close()
        lifecycleScope.launch {
            tcpSender.close()
        }
        super.onDestroy()
    }
}

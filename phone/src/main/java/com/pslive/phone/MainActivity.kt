package com.pslive.phone

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import kotlin.math.roundToInt
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.text.NumberFormat
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var prefs: Prefs
    private lateinit var tcpSender: TcpSender
    private lateinit var translator: TranslatorEngine
    private lateinit var customDictionary: CustomDictionary
    private lateinit var gameMemory: GameMemoryManager

    private lateinit var ipInput: EditText
    private lateinit var portInput: EditText
    private lateinit var apiKeyInput: EditText
    private lateinit var modelSpinner: Spinner
    private lateinit var refreshModelsBtn: Button
    private lateinit var modelInput: EditText
    private val modelOptions = mutableListOf<GeminiModelOption>()
    private var suppressModelSelection = false
    private var suppressModeSelection = false
    private var suppressScopeSelection = false
    private var suppressDictToggle = false
    private var suppressAutoLearnToggle = false
    private lateinit var fallbackCheckbox: CheckBox
    private lateinit var typewriterWaitCheckbox: CheckBox
    private lateinit var psIconsCheckbox: CheckBox
    private lateinit var psIconsStatusText: TextView
    private lateinit var installPsIconsBtn: Button
    private lateinit var psIconsPreviewRow: LinearLayout
    private lateinit var modeMlRadio: RadioButton
    private lateinit var modeGeminiRadio: RadioButton
    private lateinit var scopeSmartRadio: RadioButton
    private lateinit var scopeSubtitlesRadio: RadioButton
    private lateinit var gameNameInput: EditText
    private lateinit var recentGamesContainer: LinearLayout
    private lateinit var pregenGlossaryBtn: Button
    private lateinit var pregenStatusText: TextView
    private lateinit var autoLearnSwitch: Switch
    private lateinit var gameMemoryStatsText: TextView
    private lateinit var customDictStatusText: TextView
    private lateinit var customDictEnabledCheckbox: CheckBox
    private lateinit var customDictDeleteBtn: Button
    private lateinit var fps20Radio: RadioButton
    private lateinit var fps25Radio: RadioButton
    private lateinit var fps30Radio: RadioButton
    private lateinit var autoViewportCheckbox: CheckBox
    private lateinit var opacityPreviewView: OpacityPreviewView
    private lateinit var opacityStatusLabel: TextView
    private lateinit var opacitySeek: SeekBar
    private val opacityChipButtons = LinkedHashMap<Int, Button>()
    private var suppressOpacityEvents = false
    private var lastStyleSyncMs = 0L
    private lateinit var offsetXSeek: SeekBar
    private lateinit var offsetYSeek: SeekBar
    private lateinit var offsetXLabel: TextView
    private lateinit var offsetYLabel: TextView
    private lateinit var captureToggleBtn: Button
    private lateinit var pauseToggleBtn: Button
    private lateinit var appMomijiRadio: RadioButton
    private lateinit var appAsobiRadio: RadioButton
    private lateinit var remotePlayStatusText: TextView
    private lateinit var autoLaunchCheckbox: CheckBox
    private lateinit var autoConnectCheckbox: CheckBox
    private lateinit var autoConnectPermBtn: Button
    private lateinit var floatingBtnCheckbox: CheckBox
    private lateinit var floatingPermBtn: Button
    private var suppressRemoteAppSelection = false
    private lateinit var metricsText: TextView
    private lateinit var frameHealthBox: LinearLayout
    private lateinit var frameHealthTitle: TextView
    private lateinit var frameHealthDetail: TextView
    private lateinit var frameHealthMeta: TextView

    private val stageViews = mutableMapOf<DiagnosticStage, Pair<TextView, TextView>>()

    private val mediaProjectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val selectedApp = prefs.selectedRemotePlayApp
            if (prefs.autoConnectRemotePlay && RemotePlayAutoClickerService.isEnabledInSettings(this)) {
                RemotePlayAutoClickerService.armForAutoConnect(selectedApp, durationMs = 15_000L)
            }
            val serviceIntent = Intent(this, CaptureService::class.java).apply {
                action = CaptureService.ACTION_START
                putExtra(CaptureService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(CaptureService.EXTRA_RESULT_DATA, result.data)
            }
            ContextCompat.startForegroundService(this, serviceIntent)

            if (prefs.autoLaunchRemotePlay) {
                lifecycleScope.launch {
                    // Wait briefly: in single-app share mode Android automatically switches straight to Momiji/Asobi.
                    // In full-screen share mode MainActivity stays in front, so we open the chosen app automatically.
                    delay(420L)
                    if (AppState.isMainUiVisible) {
                        val launched = RemotePlayLauncher.launchSelectedApp(this@MainActivity, selectedApp)
                        if (!launched) {
                            toast("تطبيق ${selectedApp.displayName} غير مثبت على الجوال")
                        }
                    }
                }
            }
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

    private val importDictLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        importCustomDictionaryUri(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        window.decorView.layoutDirection = View.LAYOUT_DIRECTION_RTL

        prefs = Prefs(this)
        tcpSender = TcpSender(prefs)
        translator = TranslatorEngine(this, prefs)
        customDictionary = CustomDictionary.getInstance(this, prefs)
        gameMemory = GameMemoryManager.getInstance(this, prefs)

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

        root.addView(createText("مترجم PS Live — الجوال (v4.0 Momiji/Asobi + أيقونة عائمة)", 22f, Color.WHITE, true))
        root.addView(
            createText(
                "التقاط محلي عبر MediaProjection وإرسال الترجمة الفورية لشاشة Google TV.\nاختر Momiji أو Asobi للعب عن بعد بضغطة واحدة مع الأيقونة الدائرية العائمة.",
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

        val opacityCard = createCard("3. درجة سواد وشفافية خلفية الترجمة")
        opacityCard.addView(
            createText("معاينة حية", 12.5f, Color.parseColor("#38BDF8"), true).apply {
                setPadding(0, 0, 0, dp(6))
            }
        )
        opacityPreviewView = OpacityPreviewView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(10)
            }
        }
        opacityCard.addView(opacityPreviewView)

        opacityStatusLabel = createText(
            formatOpacityLabel(100),
            12.5f,
            Color.WHITE,
            true
        ).apply {
            setPadding(0, 0, 0, dp(4))
        }
        opacityCard.addView(opacityStatusLabel)

        opacitySeek = SeekBar(this).apply {
            max = 100
            progress = 100
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    val clamped = progress.coerceIn(0, 100)
                    opacityPreviewView.setOpacityPercent(clamped)
                    opacityStatusLabel.text = formatOpacityLabel(clamped)
                    updateOpacityChipHighlights(clamped)
                    if (fromUser && !suppressOpacityEvents) {
                        prefs.bgOpacity = clamped
                        val now = System.currentTimeMillis()
                        if (now - lastStyleSyncMs >= 120L) {
                            lastStyleSyncMs = now
                            syncOpacityToTv(clamped)
                        }
                    }
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) {}

                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    if (!suppressOpacityEvents) {
                        val value = (seekBar?.progress ?: prefs.bgOpacity).coerceIn(0, 100)
                        prefs.bgOpacity = value
                        lastStyleSyncMs = System.currentTimeMillis()
                        syncOpacityToTv(value)
                    }
                }
            })
        }
        opacityCard.addView(opacitySeek)

        val presetRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, 0)
        }
        val presets = listOf(
            100 to "100% صلب",
            75 to "75%",
            50 to "50%",
            25 to "25%",
            0 to "0% شفاف"
        )
        opacityChipButtons.clear()
        presets.forEachIndexed { idx, (value, label) ->
            val chip = Button(this).apply {
                text = label
                isAllCaps = false
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(2), dp(8), dp(2), dp(8))
                minimumHeight = 0
                minHeight = 0
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    if (value == 100 || value == 0) 1.2f else 0.85f
                ).apply {
                    if (idx < presets.lastIndex) marginEnd = dp(4)
                }
                setOnClickListener {
                    applyOpacityFromUi(value, syncToTv = true)
                }
            }
            opacityChipButtons[value] = chip
            presetRow.addView(chip)
        }
        opacityCard.addView(presetRow)
        root.addView(opacityCard)

        val captureCard = createCard("4. تطبيق البلايستيشن والالتقاط الحي")

        captureCard.addView(
            createText("اختر تطبيق اللعب عن بعد (يُحفظ آخر اختيار تلقائياً):", 12f, Color.parseColor("#D4D4D4"), false)
                .apply { setPadding(0, 0, 0, dp(4)) }
        )

        val remoteAppGroup = RadioGroup(this).apply {
            orientation = RadioGroup.HORIZONTAL
            background = roundedBox(Color.parseColor("#111111"), Color.parseColor("#2A2A2A"), 8)
            setPadding(dp(8), dp(4), dp(8), dp(4))
        }
        appMomijiRadio = createRadio("Momiji").apply {
            id = View.generateViewId()
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        appAsobiRadio = createRadio("Asobi").apply {
            id = View.generateViewId()
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        remoteAppGroup.addView(appMomijiRadio)
        remoteAppGroup.addView(appAsobiRadio)
        remoteAppGroup.setOnCheckedChangeListener { _, checkedId ->
            if (suppressRemoteAppSelection) return@setOnCheckedChangeListener
            val chosen = if (checkedId == appAsobiRadio.id) RemotePlayApp.ASOBI else RemotePlayApp.MOMIJI
            prefs.selectedRemotePlayApp = chosen
            refreshRemotePlayAndOverlayUi()
        }
        captureCard.addView(remoteAppGroup)

        remotePlayStatusText = createText(
            "جارٍ فحص التطبيق المختار...",
            11.5f,
            Color.parseColor("#93C5FD"),
            false
        ).apply {
            setPadding(0, dp(5), 0, dp(6))
        }
        captureCard.addView(remotePlayStatusText)

        autoLaunchCheckbox = CheckBox(this).apply {
            text = "فتح التطبيق المختار (Momiji / Asobi) تلقائياً عند بدء الترجمة"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.2f)
            setOnCheckedChangeListener { _, isChecked ->
                prefs.autoLaunchRemotePlay = isChecked
            }
        }
        captureCard.addView(autoLaunchCheckbox)

        val autoConnectBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBox(Color.parseColor("#0D0D12"), Color.parseColor("#27272A"), 8)
            setPadding(dp(8), dp(6), dp(8), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(4)
                bottomMargin = dp(6)
            }
        }
        autoConnectCheckbox = CheckBox(this).apply {
            text = "الضغط تلقائياً على «العب» والدخول للعب عن بعد"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.2f)
            setOnCheckedChangeListener { _, isChecked ->
                prefs.autoConnectRemotePlay = isChecked
                refreshRemotePlayAndOverlayUi()
            }
        }
        autoConnectBox.addView(autoConnectCheckbox)

        autoConnectPermBtn = createButton("تفعيل صلاحية الدخول التلقائي (إمكانية الوصول)") {
            openAccessibilitySettings()
        }.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(4)
            }
        }
        autoConnectBox.addView(autoConnectPermBtn)
        captureCard.addView(autoConnectBox)

        val floatingBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBox(Color.parseColor("#0D0D12"), Color.parseColor("#27272A"), 8)
            setPadding(dp(8), dp(6), dp(8), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(10)
            }
        }
        floatingBtnCheckbox = CheckBox(this).apply {
            text = "إظهار أيقونة دائرية صغيرة على جنب الشاشة (إيقاف مؤقت / إنهاء)"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.2f)
            setOnCheckedChangeListener { _, isChecked ->
                prefs.floatingButtonEnabled = isChecked
                refreshRemotePlayAndOverlayUi()
            }
        }
        floatingBox.addView(floatingBtnCheckbox)

        floatingPermBtn = createButton("تفعيل صلاحية الظهور فوق التطبيقات للأيقونة") {
            openOverlayPermissionSettings()
        }.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(4)
            }
        }
        floatingBox.addView(floatingPermBtn)
        captureCard.addView(floatingBox)

        captureToggleBtn = createButton("بدء الترجمة وتشغيل Momiji", accent = true) {
            if (AppState.state.value.isCapturing) {
                val stopIntent = Intent(this, CaptureService::class.java).apply {
                    action = CaptureService.ACTION_STOP
                }
                startService(stopIntent)
                lifecycleScope.launch {
                    delay(250L)
                    if (!AppState.state.value.isCapturing) {
                        tcpSender.sendClear()
                    }
                }
            } else {
                saveAllSettings()
                requestNotificationAndStartCapture()
            }
        }
        captureCard.addView(captureToggleBtn)

        pauseToggleBtn = createButton("⏸ إيقاف مؤقت للترجمة") {
            if (AppState.state.value.isCapturing) {
                val actionToSend = if (AppState.state.value.isPaused) {
                    CaptureService.ACTION_RESUME
                } else {
                    CaptureService.ACTION_PAUSE
                }
                startService(Intent(this, CaptureService::class.java).apply {
                    action = actionToSend
                })
            }
        }.apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(8)
            }
        }
        captureCard.addView(pauseToggleBtn)

        val quickLaunchBtn = createButton("فتح تطبيق البث المختار فقط") {
            val selected = prefs.selectedRemotePlayApp
            if (prefs.autoConnectRemotePlay && RemotePlayAutoClickerService.isEnabledInSettings(this)) {
                RemotePlayAutoClickerService.armForAutoConnect(selected, durationMs = 14_000L)
            }
            if (!RemotePlayLauncher.launchSelectedApp(this, selected)) {
                toast("تطبيق ${selected.displayName} غير مثبت على الجوال")
            }
        }.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(8)
            }
        }
        captureCard.addView(quickLaunchBtn)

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

        val settingsCard = createCard("5. محرك الترجمة والإعدادات")
        val modeGroup = RadioGroup(this).apply {
            orientation = RadioGroup.VERTICAL
        }
        modeMlRadio = createRadio(TranslationMode.ML_KIT.label).apply { id = View.generateViewId() }
        modeGeminiRadio = createRadio(TranslationMode.GEMINI.label).apply { id = View.generateViewId() }
        modeGroup.addView(modeMlRadio)
        modeGroup.addView(modeGeminiRadio)
        modeGroup.setOnCheckedChangeListener { _, checkedId ->
            if (suppressModeSelection) return@setOnCheckedChangeListener
            val mode = when (checkedId) {
                modeGeminiRadio.id -> TranslationMode.GEMINI
                modeMlRadio.id -> TranslationMode.ML_KIT
                else -> return@setOnCheckedChangeListener
            }
            prefs.translationMode = mode
        }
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
            createText("نموذج Gemini (اختر بضغطة واحدة):", 12f, Color.parseColor("#D4D4D4"), false)
                .apply { setPadding(0, dp(8), 0, dp(4)) }
        )

        val modelRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        modelSpinner = Spinner(this).apply {
            background = roundedBox(Color.parseColor("#111111"), Color.parseColor("#3F3F46"), 8)
            setPopupBackgroundDrawable(roundedBox(Color.parseColor("#18181B"), Color.parseColor("#52525B"), 8))
            setPadding(dp(8), dp(4), dp(8), dp(4))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    val selected = modelOptions.getOrNull(position) ?: return
                    if (selected.id == Prefs.CUSTOM_MODEL_SENTINEL) {
                        modelInput.visibility = View.VISIBLE
                    } else {
                        modelInput.visibility = View.GONE
                        if (!suppressModelSelection) {
                            prefs.geminiModel = selected.id
                        }
                    }
                }

                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
        }
        modelRow.addView(modelSpinner)

        refreshModelsBtn = createButton("تحديث النماذج المتاحة") {
            refreshAvailableGeminiModels()
        }.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        modelRow.addView(refreshModelsBtn)
        settingsCard.addView(modelRow)

        modelInput = createInput("أدخل اسم النموذج المخصص (مثال: gemini-3.5-flash-lite)", InputType.TYPE_CLASS_TEXT).apply {
            textDirection = View.TEXT_DIRECTION_LTR
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(6)
            }
        }
        settingsCard.addView(modelInput)

        settingsCard.addView(
            createText("نطاق الترجمة (يعمل مباشرة دون إعادة تشغيل الالتقاط):", 12f, Color.parseColor("#D4D4D4"), false)
                .apply { setPadding(0, dp(10), 0, dp(2)) }
        )
        val scopeGroup = RadioGroup(this).apply {
            orientation = RadioGroup.VERTICAL
            background = roundedBox(Color.parseColor("#111111"), Color.parseColor("#2A2A2A"), 8)
            setPadding(dp(8), dp(4), dp(8), dp(4))
        }
        scopeSmartRadio = createRadio(TranslationScope.SMART.label).apply { id = View.generateViewId() }
        scopeSubtitlesRadio = createRadio(TranslationScope.SUBTITLES_ONLY.label).apply { id = View.generateViewId() }
        scopeGroup.addView(scopeSmartRadio)
        scopeGroup.addView(scopeSubtitlesRadio)
        scopeGroup.setOnCheckedChangeListener { _, checkedId ->
            if (suppressScopeSelection) return@setOnCheckedChangeListener
            val scope = when (checkedId) {
                scopeSubtitlesRadio.id -> TranslationScope.SUBTITLES_ONLY
                scopeSmartRadio.id -> TranslationScope.SMART
                else -> return@setOnCheckedChangeListener
            }
            prefs.translationScope = scope
        }
        settingsCard.addView(scopeGroup)

        fallbackCheckbox = CheckBox(this).apply {
            text = "استخدام ML Kit المحلي تلقائياً إذا تعثر Gemini"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setPadding(0, dp(8), 0, dp(6))
        }
        settingsCard.addView(fallbackCheckbox)

        typewriterWaitCheckbox = CheckBox(this).apply {
            text = "انتظار اكتمال الكتابة التدريجية قبل الترجمة (مثل Avatar Legends)"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setPadding(0, dp(4), 0, dp(6))
            setOnCheckedChangeListener { _, isChecked ->
                prefs.typewriterWaitEnabled = isChecked
            }
        }
        settingsCard.addView(typewriterWaitCheckbox)

        val psIconsBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBox(Color.parseColor("#0B0F17"), Color.parseColor("#1E3A5F"), 10)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(6)
                bottomMargin = dp(6)
            }
        }

        psIconsCheckbox = CheckBox(this).apply {
            text = "إظهار شعارات أزرار وأسهم PlayStation داخل الترجمة (✕ ○ □ △ ⬆⬇⬅➡ L1–R3)"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setOnCheckedChangeListener { _, isChecked ->
                prefs.psIconsEnabled = isChecked
                translator.clearCache()
            }
        }
        psIconsBox.addView(psIconsCheckbox)

        psIconsStatusText = createText(
            "حالة حزمة الشعارات: جارٍ الفحص...",
            11.5f,
            Color.parseColor("#93C5FD"),
            false
        ).apply {
            setPadding(0, dp(4), 0, dp(6))
        }
        psIconsBox.addView(psIconsStatusText)

        val previewScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(8)
            }
        }
        psIconsPreviewRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_LTR
        }
        previewScroll.addView(psIconsPreviewRow)
        psIconsBox.addView(previewScroll)

        val psIconsBtnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        installPsIconsBtn = createButton("تحميل شعارات PlayStation", accent = true) {
            installPsIconsBtn.isEnabled = false
            installPsIconsBtn.text = "جارٍ التحميل والتجهيز..."
            lifecycleScope.launch {
                val count = withContext(Dispatchers.IO) {
                    PlayStationIconPack.installPack(this@MainActivity)
                }
                prefs.psIconsEnabled = true
                psIconsCheckbox.isChecked = true
                refreshPsIconsPackUi()
                toast("تم تحميل وتجهيز $count شعار PlayStation بنجاح")
            }
        }.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
        }
        psIconsBtnRow.addView(installPsIconsBtn)

        psIconsBtnRow.addView(
            createButton("اختبار الشعارات على الشاشة") {
                saveConnectionInputs()
                sendTestPsIcons()
            }.apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
        )
        psIconsBox.addView(psIconsBtnRow)
        settingsCard.addView(psIconsBox)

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

        val gameMemoryCard = createCard("6. ملف اللعبة والتعلّم التلقائي الذكي")
        val gameInputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        gameNameInput = createInput("اكتب اسم اللعبة (مثال: GTA 6 أو Red Dead 2)", InputType.TYPE_CLASS_TEXT).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.55f).apply {
                marginEnd = dp(6)
            }
        }
        val saveGameBtn = createButton("حفظ وتفعيل اللعبة", accent = true) {
            activateGameProfile(gameNameInput.text.toString())
        }.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(dp(8), dp(10), dp(8), dp(10))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f)
        }
        gameInputRow.addView(gameNameInput)
        gameInputRow.addView(saveGameBtn)
        gameMemoryCard.addView(gameInputRow)

        val recentScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(0, dp(8), 0, dp(6))
        }
        recentGamesContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        recentScroll.addView(recentGamesContainer)
        gameMemoryCard.addView(recentScroll)

        pregenGlossaryBtn = createButton("تجهيز قاموس اللعبة بالـ AI (أكثر الكلمات تكراراً)") {
            triggerAiGlossaryPregen()
        }.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            background = roundedBox(Color.parseColor("#0F766E"), Color.parseColor("#2DD4BF"), 10)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(2)
            }
        }
        gameMemoryCard.addView(pregenGlossaryBtn)

        pregenStatusText = createText(
            "",
            11.5f,
            Color.parseColor("#93C5FD"),
            false
        ).apply {
            visibility = View.GONE
            setPadding(dp(2), dp(6), dp(2), 0)
        }
        gameMemoryCard.addView(pregenStatusText)

        autoLearnSwitch = Switch(this).apply {
            text = "تعلّم وحفظ الكلمات المتكررة تلقائياً"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            isChecked = true
            setPadding(0, dp(10), 0, dp(6))
            setOnCheckedChangeListener { _, isChecked ->
                if (suppressAutoLearnToggle) return@setOnCheckedChangeListener
                prefs.autoLearnEnabled = isChecked
            }
        }
        gameMemoryCard.addView(autoLearnSwitch)

        gameMemoryStatsText = createText(
            "اللعبة: عام | محفوظ للعبة: 0 | ذاكرة عامة: 0 | ترجمة فورية: 0",
            12f,
            Color.parseColor("#E5E7EB"),
            true
        ).apply {
            background = roundedBox(Color.parseColor("#111111"), Color.parseColor("#2A2A2A"), 8)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(8)
            }
        }
        gameMemoryCard.addView(gameMemoryStatsText)

        gameMemoryCard.addView(
            createButton("مسح ذاكرة هذه اللعبة") {
                confirmClearActiveGameMemory()
            }.apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                background = roundedBox(Color.parseColor("#3F1D1D"), Color.parseColor("#B91C1C"), 10)
            }
        )
        root.addView(gameMemoryCard)

        val dictCard = createCard("7. ملف ترجمة اللعبة (اختياري)")
        dictCard.addView(
            createText(
                "استورد ملف ترجمة (JSON / CSV / TSV / XML / TXT بترميز UTF-8) لاستخدامه محلياً بأولوية قبل Gemini و ML Kit.",
                12f,
                Color.parseColor("#B3B3B3"),
                false
            ).apply { setPadding(0, 0, 0, dp(6)) }
        )

        customDictStatusText = createText(
            "لا يوجد ملف ترجمة مستورد حالياً",
            12.5f,
            Color.parseColor("#D4D4D4"),
            false
        ).apply {
            background = roundedBox(Color.parseColor("#111111"), Color.parseColor("#2A2A2A"), 8)
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        dictCard.addView(customDictStatusText)

        customDictEnabledCheckbox = CheckBox(this).apply {
            text = "تفعيل ملف الترجمة المستورد"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setPadding(0, dp(8), 0, dp(6))
            setOnCheckedChangeListener { _, isChecked ->
                if (suppressDictToggle) return@setOnCheckedChangeListener
                prefs.customDictEnabled = isChecked
                translator.clearCache()
            }
        }
        dictCard.addView(customDictEnabledCheckbox)

        val dictBtnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(4), 0, 0)
        }
        dictBtnRow.addView(
            createButton("استيراد ملف ترجمة", accent = true) {
                importDictLauncher.launch(arrayOf("*/*"))
            }.apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.35f).apply {
                    marginEnd = dp(6)
                }
            }
        )
        customDictDeleteBtn = createButton("حذف الملف") {
            customDictionary.deleteDictionary()
            translator.clearCache()
            updateCustomDictUi()
            toast("تم حذف ملف الترجمة المستورد")
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        dictBtnRow.addView(customDictDeleteBtn)
        dictCard.addView(dictBtnRow)
        root.addView(dictCard)

        val calCard = createCard("8. معايرة دقيقة للموضع (اختياري)")
        autoViewportCheckbox = CheckBox(this).apply {
            text = "اكتشاف إطار اللعبة 16:9 تلقائياً (قص الحواف السوداء)"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setPadding(0, dp(2), 0, dp(6))
            setOnCheckedChangeListener { _, isChecked ->
                prefs.autoDetectViewport = isChecked
            }
        }
        calCard.addView(autoViewportCheckbox)

        offsetXLabel = createText("إزاحة أفقية (X): 0.0%", 12f, Color.parseColor("#D4D4D4"), false)
        calCard.addView(offsetXLabel)
        offsetXSeek = SeekBar(this).apply {
            max = 60 // -15.0% to +15.0% in 0.5% steps
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            progress = 30
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    val offset = (progress - 30) * 0.005f
                    offsetXLabel.text = formatOffsetLabel("إزاحة أفقية (X)", offset)
                    if (fromUser) prefs.calibrationOffsetX = offset
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        calCard.addView(offsetXSeek)

        offsetYLabel = createText("إزاحة رأسية (Y): 0.0%", 12f, Color.parseColor("#D4D4D4"), false).apply {
            setPadding(0, dp(6), 0, 0)
        }
        calCard.addView(offsetYLabel)
        offsetYSeek = SeekBar(this).apply {
            max = 60 // -15.0% to +15.0% in 0.5% steps
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            progress = 30
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    val offset = (progress - 30) * 0.005f
                    offsetYLabel.text = formatOffsetLabel("إزاحة رأسية (Y)", offset)
                    if (fromUser) prefs.calibrationOffsetY = offset
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        calCard.addView(offsetYSeek)

        calCard.addView(createButton("إعادة تصفير المعايرة (0%)") {
            prefs.calibrationOffsetX = 0f
            prefs.calibrationOffsetY = 0f
            prefs.autoDetectViewport = true
            autoViewportCheckbox.isChecked = true
            offsetXSeek.progress = 30
            offsetYSeek.progress = 30
            toast("تمت إعادة المعايرة إلى الوضع الافتراضي")
        }.apply {
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            lp.topMargin = dp(8)
            layoutParams = lp
        })
        root.addView(calCard)

        val diagCard = createCard("9. لوحة التشخيص والحالة")
        frameHealthBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBox(Color.parseColor("#0D0D0D"), Color.parseColor("#3F3F46"), 10)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        frameHealthTitle = createText("حالة الإطارات الملتقطة: بانتظار بدء الالتقاط", 13.5f, Color.WHITE, true)
        frameHealthDetail = createText("ابدأ الالتقاط الحي لفحص هل الإطارات تصل سليمة أم شاشة سوداء.", 12f, Color.parseColor("#D1D5DB"), false).apply {
            setPadding(0, dp(3), 0, dp(3))
        }
        frameHealthMeta = createText("الدقة: —  |  سليمة: 0  |  سوداء متتالية: 0  |  أخطاء: 0", 11.5f, Color.parseColor("#9CA3AF"), false)
        frameHealthBox.addView(frameHealthTitle)
        frameHealthBox.addView(frameHealthDetail)
        frameHealthBox.addView(frameHealthMeta)
        diagCard.addView(frameHealthBox)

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
        rebuildModelSpinner(selectedModelId = prefs.geminiModel)
        fallbackCheckbox.isChecked = prefs.fallbackToLocal
        typewriterWaitCheckbox.isChecked = prefs.typewriterWaitEnabled
        psIconsCheckbox.isChecked = prefs.psIconsEnabled
        refreshPsIconsPackUi()

        suppressRemoteAppSelection = true
        if (prefs.selectedRemotePlayApp == RemotePlayApp.ASOBI) {
            appAsobiRadio.isChecked = true
        } else {
            appMomijiRadio.isChecked = true
        }
        suppressRemoteAppSelection = false
        autoLaunchCheckbox.isChecked = prefs.autoLaunchRemotePlay
        autoConnectCheckbox.isChecked = prefs.autoConnectRemotePlay
        floatingBtnCheckbox.isChecked = prefs.floatingButtonEnabled
        refreshRemotePlayAndOverlayUi()

        suppressModeSelection = true
        if (prefs.translationMode == TranslationMode.GEMINI) {
            modeGeminiRadio.isChecked = true
        } else {
            modeMlRadio.isChecked = true
        }
        suppressModeSelection = false

        suppressScopeSelection = true
        if (prefs.translationScope == TranslationScope.SUBTITLES_ONLY) {
            scopeSubtitlesRadio.isChecked = true
        } else {
            scopeSmartRadio.isChecked = true
        }
        suppressScopeSelection = false

        gameNameInput.setText(prefs.activeGameName)
        suppressAutoLearnToggle = true
        autoLearnSwitch.isChecked = prefs.autoLearnEnabled
        suppressAutoLearnToggle = false
        rebuildRecentGamesChips()
        updateGameMemoryStatsUi(gameMemory.getStats())

        updateCustomDictUi()

        when {
            prefs.targetFps <= 2.2f -> fps20Radio.isChecked = true
            prefs.targetFps >= 2.8f -> fps30Radio.isChecked = true
            else -> fps25Radio.isChecked = true
        }

        autoViewportCheckbox.isChecked = prefs.autoDetectViewport
        val px = (prefs.calibrationOffsetX / 0.005f).roundToInt() + 30
        val py = (prefs.calibrationOffsetY / 0.005f).roundToInt() + 30
        offsetXSeek.progress = px.coerceIn(0, 60)
        offsetYSeek.progress = py.coerceIn(0, 60)
        offsetXLabel.text = formatOffsetLabel("إزاحة أفقية (X)", prefs.calibrationOffsetX)
        offsetYLabel.text = formatOffsetLabel("إزاحة رأسية (Y)", prefs.calibrationOffsetY)
        applyOpacityFromUi(prefs.bgOpacity, syncToTv = false)
    }

    private fun applyOpacityFromUi(opacity: Int, syncToTv: Boolean) {
        val clamped = opacity.coerceIn(0, 100)
        suppressOpacityEvents = true
        opacitySeek.progress = clamped
        opacityPreviewView.setOpacityPercent(clamped)
        opacityStatusLabel.text = formatOpacityLabel(clamped)
        updateOpacityChipHighlights(clamped)
        suppressOpacityEvents = false
        if (syncToTv) {
            prefs.bgOpacity = clamped
            syncOpacityToTv(clamped)
        }
    }

    private fun updateOpacityChipHighlights(activeValue: Int) {
        for ((value, btn) in opacityChipButtons) {
            val isSelected = value == activeValue
            btn.background = if (isSelected) {
                roundedBox(Color.parseColor("#0284C7"), Color.parseColor("#38BDF8"), 8)
            } else {
                roundedBox(Color.parseColor("#18181B"), Color.parseColor("#3F3F46"), 8)
            }
            btn.setTextColor(if (isSelected) Color.WHITE else Color.parseColor("#D4D4D8"))
        }
    }

    private fun formatOpacityLabel(opacity: Int): String {
        val v = opacity.coerceIn(0, 100)
        return when (v) {
            100 -> "درجة السواد: 100% (أسود فاحم صلب)"
            0 -> "درجة السواد: 0% (شفاف تماماً — بدون خلفية)"
            else -> "درجة السواد: $v% (شفافية جزئية)"
        }
    }

    private fun syncOpacityToTv(opacity: Int) {
        val typedHost = ipInput.text.toString().trim()
        if (typedHost.isNotEmpty()) {
            saveConnectionInputs()
        }
        if (prefs.tvHost.isBlank()) return
        lifecycleScope.launch {
            tcpSender.sendStyleUpdate(opacity)
        }
    }

    private fun activateGameProfile(rawName: String) {
        val clean = rawName.trim()
        gameNameInput.setText(clean)
        gameMemory.setActiveGame(clean)
        translator.clearCache()
        rebuildRecentGamesChips()
        updateGameMemoryStatsUi(gameMemory.getStats())
        val display = gameMemory.displayGameName(clean)
        pregenStatusText.visibility = View.GONE
        toast("تم تفعيل ملف اللعبة: $display")
    }

    private fun rebuildRecentGamesChips() {
        recentGamesContainer.removeAllViews()
        val activeName = prefs.activeGameName.trim()
        val recent = gameMemory.getRecentGames()

        val chips = mutableListOf("" to "عام")
        for (name in recent) {
            chips.add(name to name)
        }

        chips.forEachIndexed { idx, (value, label) ->
            val isSelected = if (value.isEmpty()) {
                activeName.isEmpty()
            } else {
                activeName.equals(value, ignoreCase = true)
            }
            val chipBtn = Button(this).apply {
                text = label
                isAllCaps = false
                setTextColor(if (isSelected) Color.WHITE else Color.parseColor("#D4D4D8"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                typeface = if (isSelected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                minimumHeight = 0
                minHeight = 0
                minimumWidth = 0
                minWidth = 0
                setPadding(dp(10), dp(6), dp(10), dp(6))
                background = if (isSelected) {
                    roundedBox(Color.parseColor("#0284C7"), Color.parseColor("#38BDF8"), 8)
                } else {
                    roundedBox(Color.parseColor("#18181B"), Color.parseColor("#3F3F46"), 8)
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    if (idx < chips.lastIndex) marginEnd = dp(6)
                }
                setOnClickListener {
                    activateGameProfile(value)
                }
            }
            recentGamesContainer.addView(chipBtn)
        }
    }

    private fun triggerAiGlossaryPregen() {
        val typedGame = gameNameInput.text.toString().trim()
        val activeGame = if (typedGame.isNotEmpty()) {
            if (!typedGame.equals(prefs.activeGameName, ignoreCase = true)) {
                gameMemory.setActiveGame(typedGame)
                translator.clearCache()
                rebuildRecentGamesChips()
            }
            typedGame
        } else {
            prefs.activeGameName.trim()
        }

        if (activeGame.isBlank()) {
            val msg = "اكتب اسم اللعبة واضغط \"حفظ وتفعيل اللعبة\" أولاً"
            pregenStatusText.text = msg
            pregenStatusText.setTextColor(Color.parseColor("#FACC15"))
            pregenStatusText.visibility = View.VISIBLE
            toast(msg)
            return
        }

        val typedKey = apiKeyInput.text.toString().trim()
        if (typedKey.isNotEmpty()) {
            prefs.geminiApiKey = typedKey
        }
        prefs.geminiModel = getSelectedModelId()

        if (prefs.geminiApiKey.isBlank()) {
            val msg = "يرجى إدخال مفتاح Gemini API في قسم إعدادات الترجمة أولاً"
            pregenStatusText.text = msg
            pregenStatusText.setTextColor(Color.parseColor("#F87171"))
            pregenStatusText.visibility = View.VISIBLE
            toast(msg)
            return
        }

        pregenGlossaryBtn.isEnabled = false
        pregenGlossaryBtn.text = "جارٍ تجهيز القاموس بالـ AI..."
        pregenStatusText.text = "جارٍ توليد أهم مصطلحات \"$activeGame\"..."
        pregenStatusText.setTextColor(Color.parseColor("#38BDF8"))
        pregenStatusText.visibility = View.VISIBLE

        lifecycleScope.launch {
            val res = translator.generateGameGlossaryWithGemini(activeGame)
            pregenGlossaryBtn.isEnabled = true
            pregenGlossaryBtn.text = "تجهيز قاموس اللعبة بالـ AI (أكثر الكلمات تكراراً)"
            if (res.isSuccess) {
                val count = res.getOrThrow()
                val msg = "تم حفظ $count مصطلح فوري للعبة \"$activeGame\" بنجاح"
                pregenStatusText.text = msg
                pregenStatusText.setTextColor(Color.parseColor("#4ADE80"))
                pregenStatusText.visibility = View.VISIBLE
                updateGameMemoryStatsUi(gameMemory.getStats())
                toast(msg)
            } else {
                val err = res.exceptionOrNull()?.message ?: "تعذر تجهيز القاموس"
                pregenStatusText.text = err
                pregenStatusText.setTextColor(Color.parseColor("#F87171"))
                pregenStatusText.visibility = View.VISIBLE
                toast(err)
            }
        }
    }

    private fun confirmClearActiveGameMemory() {
        val display = gameMemory.displayGameName()
        AlertDialog.Builder(this)
            .setTitle("مسح ذاكرة اللعبة")
            .setMessage("هل تريد مسح جميع الكلمات المحفوظة للعبة \"$display\" فقط؟\nلن تتأثر الذاكرة العامة أو الألعاب الأخرى.")
            .setPositiveButton("مسح") { _, _ ->
                gameMemory.clearActiveGameMemory()
                translator.clearCache()
                updateGameMemoryStatsUi(gameMemory.getStats())
                pregenStatusText.visibility = View.GONE
                toast("تم مسح ذاكرة اللعبة \"$display\"")
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun updateGameMemoryStatsUi(stats: GameMemoryManager.MemoryStats) {
        gameMemoryStatsText.text =
            "اللعبة: ${stats.gameName} | محفوظ للعبة: ${stats.gameCount} | ذاكرة عامة: ${stats.globalCount} | ترجمة فورية: ${stats.sessionHits}"
    }

    private fun updateCustomDictUi() {
        val count = customDictionary.count()
        val name = customDictionary.fileName()
        suppressDictToggle = true
        if (count > 0) {
            val formattedCount = NumberFormat.getIntegerInstance(Locale.US).format(count)
            val safeName = name.ifBlank { "ملف ترجمة" }
            customDictStatusText.text = "الملف: $safeName\nتم تحميل $formattedCount جملة"
            customDictStatusText.setTextColor(Color.parseColor("#4ADE80"))
            customDictEnabledCheckbox.isEnabled = true
            customDictEnabledCheckbox.isChecked = prefs.customDictEnabled
            customDictDeleteBtn.isEnabled = true
        } else {
            customDictStatusText.text = "لا يوجد ملف ترجمة مستورد حالياً"
            customDictStatusText.setTextColor(Color.parseColor("#9CA3AF"))
            customDictEnabledCheckbox.isEnabled = false
            customDictEnabledCheckbox.isChecked = false
            customDictDeleteBtn.isEnabled = false
        }
        suppressDictToggle = false
    }

    private fun importCustomDictionaryUri(uri: Uri) {
        customDictStatusText.text = "جارٍ استيراد وقراءة الملف..."
        customDictStatusText.setTextColor(Color.parseColor("#38BDF8"))
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                customDictionary.importFromUri(uri)
            }
            if (result.isSuccess) {
                val (fileName, loadedCount) = result.getOrThrow()
                translator.clearCache()
                updateCustomDictUi()
                val formatted = NumberFormat.getIntegerInstance(Locale.US).format(loadedCount)
                toast("تم استيراد $fileName ($formatted جملة)")
            } else {
                updateCustomDictUi()
                val err = result.exceptionOrNull()?.message ?: "تعذر قراءة الملف"
                toast("فشل الاستيراد: $err")
            }
        }
    }

    private fun loadPersistedFetchedModels(): List<GeminiModelOption> {
        val raw = prefs.fetchedGeminiModelsJson
        if (raw.isBlank()) return emptyList()
        return try {
            val arr = JSONArray(raw)
            val list = mutableListOf<GeminiModelOption>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("id", "").trim()
                val label = obj.optString("label", id).trim()
                if (id.isNotBlank() && !id.lowercase().startsWith("gemini-2.5-")) {
                    list.add(GeminiModelOption(id = id, label = label.ifBlank { id }))
                }
            }
            list
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun persistFetchedModels(models: List<GeminiModelOption>) {
        val arr = JSONArray()
        for (m in models) {
            arr.put(JSONObject().put("id", m.id).put("label", m.label))
        }
        prefs.fetchedGeminiModelsJson = arr.toString()
    }

    private fun rebuildModelSpinner(selectedModelId: String, extraFetched: List<GeminiModelOption>? = null) {
        val combined = LinkedHashMap<String, GeminiModelOption>()
        for (preset in Prefs.BUILTIN_GEMINI_MODELS) {
            combined[preset.id] = preset
        }
        val fetched = extraFetched ?: loadPersistedFetchedModels()
        for (m in fetched) {
            if (!combined.containsKey(m.id)) {
                combined[m.id] = m
            }
        }
        modelOptions.clear()
        modelOptions.addAll(combined.values)
        modelOptions.add(GeminiModelOption(id = Prefs.CUSTOM_MODEL_SENTINEL, label = "مخصص (إدخال اسم النموذج يدوياً)"))

        val labels = modelOptions.map { it.label }
        val adapter = object : ArrayAdapter<String>(this, android.R.layout.simple_spinner_item, labels) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val tv = (convertView as? TextView) ?: TextView(this@MainActivity)
                tv.text = getItem(position) ?: ""
                tv.setTextColor(Color.WHITE)
                tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                tv.setPadding(dp(8), dp(10), dp(8), dp(10))
                tv.maxLines = 2
                return tv
            }

            override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
                val tv = (convertView as? TextView) ?: TextView(this@MainActivity)
                tv.text = getItem(position) ?: ""
                tv.setTextColor(Color.WHITE)
                tv.setBackgroundColor(
                    if (position == modelSpinner.selectedItemPosition) Color.parseColor("#0369A1")
                    else Color.parseColor("#18181B")
                )
                tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                tv.setPadding(dp(12), dp(12), dp(12), dp(12))
                return tv
            }
        }

        suppressModelSelection = true
        modelSpinner.adapter = adapter
        val matchIdx = modelOptions.indexOfFirst { it.id == selectedModelId }
        if (matchIdx >= 0 && selectedModelId != Prefs.CUSTOM_MODEL_SENTINEL) {
            modelSpinner.setSelection(matchIdx, false)
            modelInput.visibility = View.GONE
        } else {
            val customIdx = modelOptions.indexOfFirst { it.id == Prefs.CUSTOM_MODEL_SENTINEL }
            if (customIdx >= 0) {
                modelSpinner.setSelection(customIdx, false)
            }
            modelInput.setText(selectedModelId.takeIf { it != Prefs.CUSTOM_MODEL_SENTINEL }.orEmpty())
            modelInput.visibility = View.VISIBLE
        }
        suppressModelSelection = false
    }

    private fun refreshAvailableGeminiModels() {
        val apiKey = apiKeyInput.text.toString().trim()
        if (apiKey.isBlank()) {
            toast("أدخل مفتاح Gemini API أولاً لتحديث النماذج")
            return
        }
        prefs.geminiApiKey = apiKey
        val previousSelected = getSelectedModelId()

        refreshModelsBtn.isEnabled = false
        refreshModelsBtn.text = "جارٍ..."
        lifecycleScope.launch {
            val result = translator.fetchAvailableGeminiModels(apiKey)
            refreshModelsBtn.isEnabled = true
            refreshModelsBtn.text = "تحديث النماذج المتاحة"
            if (result.isSuccess) {
                val discovered = result.getOrThrow()
                val builtinIds = Prefs.BUILTIN_GEMINI_MODELS.map { it.id }.toSet()
                val newerOnly = discovered.filterNot { builtinIds.contains(it.id) }
                persistFetchedModels(newerOnly)
                rebuildModelSpinner(selectedModelId = previousSelected, extraFetched = newerOnly)
                toast("تم تحديث القائمة (${discovered.size} نموذج متاح)")
            } else {
                val err = result.exceptionOrNull()?.message ?: "خطأ اتصال"
                toast("تعذر جلب النماذج: $err")
            }
        }
    }

    private fun getSelectedModelId(): String {
        val pos = modelSpinner.selectedItemPosition
        val selected = modelOptions.getOrNull(pos)
        return if (selected == null || selected.id == Prefs.CUSTOM_MODEL_SENTINEL) {
            modelInput.text.toString().trim().ifBlank { Prefs.DEFAULT_GEMINI_MODEL }
        } else {
            selected.id
        }
    }

    private fun formatOffsetLabel(prefix: String, offset: Float): String {
        val pct = offset * 100f
        val sign = if (pct > 0.05f) "+" else ""
        return "$prefix: $sign${String.format(java.util.Locale.US, "%.1f", pct)}%"
    }

    private fun saveConnectionInputs() {
        prefs.tvHost = ipInput.text.toString().trim()
        prefs.tvPort = portInput.text.toString().trim().toIntOrNull() ?: Prefs.DEFAULT_PORT
    }

    private fun saveAllSettings() {
        saveConnectionInputs()
        prefs.translationMode = if (modeGeminiRadio.isChecked) TranslationMode.GEMINI else TranslationMode.ML_KIT
        prefs.translationScope = if (scopeSubtitlesRadio.isChecked) TranslationScope.SUBTITLES_ONLY else TranslationScope.SMART
        prefs.geminiApiKey = apiKeyInput.text.toString().trim()
        prefs.geminiModel = getSelectedModelId()
        prefs.fallbackToLocal = fallbackCheckbox.isChecked
        prefs.typewriterWaitEnabled = typewriterWaitCheckbox.isChecked
        prefs.psIconsEnabled = psIconsCheckbox.isChecked
        prefs.selectedRemotePlayApp = if (appAsobiRadio.isChecked) RemotePlayApp.ASOBI else RemotePlayApp.MOMIJI
        prefs.autoLaunchRemotePlay = autoLaunchCheckbox.isChecked
        prefs.autoConnectRemotePlay = autoConnectCheckbox.isChecked
        prefs.floatingButtonEnabled = floatingBtnCheckbox.isChecked
        prefs.targetFps = when {
            fps20Radio.isChecked -> 2.0f
            fps30Radio.isChecked -> 3.0f
            else -> 2.5f
        }
        prefs.autoDetectViewport = autoViewportCheckbox.isChecked
        prefs.calibrationOffsetX = (offsetXSeek.progress - 30) * 0.005f
        prefs.calibrationOffsetY = (offsetYSeek.progress - 30) * 0.005f
        prefs.bgOpacity = opacitySeek.progress.coerceIn(0, 100)
        prefs.autoLearnEnabled = autoLearnSwitch.isChecked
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
                id = 1001,
                x = 0.14f,
                y = 0.78f,
                w = 0.72f,
                h = 0.11f,
                lineCount = 2,
                avgLineHeightNorm = 0.042f,
                src = "Hold tight! The gate is opening ahead.",
                ar = "تماسك! البوابة تفتح أمامنا الآن — استعد للمضي قدماً."
            )
        )
        lifecycleScope.launch {
            tcpSender.sendBlocks(System.currentTimeMillis(), sample)
        }
    }

    private fun sendTestMultiBlocks() {
        val samples = listOf(
            SubtitleBlock(id = 1002, x = 0.06f, y = 0.08f, w = 0.30f, h = 0.08f, lineCount = 1, avgLineHeightNorm = 0.036f, src = "OBJECTIVE: Find the key", ar = "الهدف: اعثر على المفتاح"),
            SubtitleBlock(id = 1003, x = 0.68f, y = 0.10f, w = 0.26f, h = 0.07f, lineCount = 1, avgLineHeightNorm = 0.034f, src = "Start", ar = "بدء"),
            SubtitleBlock(id = 1004, x = 0.15f, y = 0.80f, w = 0.70f, h = 0.10f, lineCount = 2, avgLineHeightNorm = 0.040f, src = "Be careful, enemies are nearby.", ar = "احذر، هناك الكثير من الأعداء بالقرب منك الآن.")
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
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForUserChoice())
        } else {
            manager.createScreenCaptureIntent()
        }
        mediaProjectionLauncher.launch(intent)
    }

    private fun observeAppState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    gameMemory.statsFlow.collect { stats ->
                        updateGameMemoryStatsUi(stats)
                    }
                }
                launch {
                    AppState.state.collect { snap ->
                        captureToggleBtn.text = if (snap.isCapturing) "إنهاء الترجمة" else "بدء الترجمة وتشغيل ${prefs.selectedRemotePlayApp.displayName}"
                        captureToggleBtn.background = roundedBox(
                            if (snap.isCapturing) Color.parseColor("#7F1D1D") else Color.parseColor("#0284C7"),
                            if (snap.isCapturing) Color.parseColor("#F87171") else Color.parseColor("#38BDF8"),
                            10
                        )
                        pauseToggleBtn.visibility = if (snap.isCapturing) View.VISIBLE else View.GONE
                        if (snap.isCapturing) {
                            pauseToggleBtn.text = if (snap.isPaused) "▶ تشغيل (استئناف الترجمة)" else "⏸ إيقاف مؤقت للترجمة"
                            pauseToggleBtn.background = roundedBox(
                                if (snap.isPaused) Color.parseColor("#14532D") else Color.parseColor("#713F12"),
                                if (snap.isPaused) Color.parseColor("#4ADE80") else Color.parseColor("#FACC15"),
                                10
                            )
                        }

                        metricsText.text =
                            "المصدر: ${snap.activeTranslationSource}  |  الإطارات: ${snap.framesProcessed}  |  المربعات: ${snap.activeBlocksCount}  |  OCR: ${snap.lastOcrMs}ms  |  Cache: ${snap.cacheHits}"

                        val fd = snap.frameDiagnostic
                        val (fhColor, fhBg, fhBorder) = when (fd.health) {
                            FrameHealth.OK -> Triple(Color.parseColor("#4ADE80"), Color.parseColor("#052E16"), Color.parseColor("#22C55E"))
                            FrameHealth.WAITING -> Triple(Color.parseColor("#38BDF8"), Color.parseColor("#082F49"), Color.parseColor("#0EA5E9"))
                            FrameHealth.NO_FRAMES -> Triple(Color.parseColor("#FACC15"), Color.parseColor("#422006"), Color.parseColor("#EAB308"))
                            FrameHealth.BLACK_SECURE,
                            FrameHealth.STALLED -> Triple(Color.parseColor("#F87171"), Color.parseColor("#450A0A"), Color.parseColor("#EF4444"))
                            FrameHealth.IDLE -> Triple(Color.parseColor("#9CA3AF"), Color.parseColor("#0D0D0D"), Color.parseColor("#3F3F46"))
                        }
                        frameHealthBox.background = roundedBox(fhBg, fhBorder, 10)
                        frameHealthTitle.text = "حالة الإطارات الملتقطة: ${fd.health.label}"
                        frameHealthTitle.setTextColor(fhColor)
                        frameHealthDetail.text = fd.detail
                        frameHealthDetail.setTextColor(
                            if (fd.health == FrameHealth.BLACK_SECURE || fd.health == FrameHealth.STALLED) {
                                Color.parseColor("#FECACA")
                            } else {
                                Color.parseColor("#E5E7EB")
                            }
                        )
                        val resText = if (fd.frameWidth > 0 && fd.frameHeight > 0) "${fd.frameWidth}×${fd.frameHeight}" else "—"
                        frameHealthMeta.text =
                            "الدقة: $resText  |  أقصى إضاءة: ${fd.maxBrightness}/255  |  سليمة: ${fd.validFramesCount}  |  سوداء: ${fd.blackFramesStreak}  |  أخطاء: ${fd.readErrorsCount}"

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

    private fun refreshPsIconsPackUi() {
        val count = PlayStationIconPack.installedCount(this)
        val total = PlayStationIconPack.ALL_ICONS.size
        installPsIconsBtn.isEnabled = true
        if (count >= total) {
            psIconsStatusText.text = "حزمة شعارات PlayStation مثبتة وجاهزة ($count/$total شعار محلي)"
            psIconsStatusText.setTextColor(Color.parseColor("#4ADE80"))
            installPsIconsBtn.text = "تحديث شعارات PlayStation"
        } else {
            psIconsStatusText.text = "الحزمة غير محمّلة بعد ($count/$total) — اضغط «تحميل شعارات PlayStation» لتجهيز الأزرار والأسهم"
            psIconsStatusText.setTextColor(Color.parseColor("#FACC15"))
            installPsIconsBtn.text = "تحميل شعارات PlayStation"
        }

        psIconsPreviewRow.removeAllViews()
        val iconSizePx = dp(28)
        for (token in PlayStationIconPack.PREVIEW_TOKENS) {
            val bmp = PlayStationIconPack.renderIconBitmap(token, iconSizePx)
            val iv = ImageView(this).apply {
                setImageBitmap(bmp)
                adjustViewBounds = true
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    iconSizePx
                ).apply {
                    marginEnd = dp(6)
                }
            }
            psIconsPreviewRow.addView(iv)
        }
    }

    private fun sendTestPsIcons() {
        lifecycleScope.launch {
            val blocks = listOf(
                SubtitleBlock(
                    id = 9101,
                    x = 0.14f,
                    y = 0.78f,
                    w = 0.72f,
                    h = 0.12f,
                    lineCount = 2,
                    avgLineHeightNorm = 0.040f,
                    src = "Press Square to block or Down + Cross for Special Move",
                    ar = "اضغط [PS_SQUARE] للصد أو [PS_DOWN] + [PS_CROSS] للهجوم الخاص ثم [PS_L1] للتصويب"
                )
            )
            val resp = tcpSender.sendBlocks(System.currentTimeMillis(), blocks)
            toast(if (resp.ok) "تم إرسال اختبار شعارات PlayStation للشاشة" else "فشل الإرسال: ${resp.rawMessage}")
        }
    }

    private fun refreshRemotePlayAndOverlayUi() {
        val selected = prefs.selectedRemotePlayApp
        val installed = RemotePlayLauncher.isInstalled(this, selected)
        if (installed) {
            remotePlayStatusText.text = "التطبيق المختار: ${selected.displayName} (مثبّت وجاهز للتشغيل التلقائي)"
            remotePlayStatusText.setTextColor(Color.parseColor("#4ADE80"))
        } else {
            remotePlayStatusText.text = "تنبيه: تطبيق ${selected.displayName} غير مثبت حالياً على هذا الجوال"
            remotePlayStatusText.setTextColor(Color.parseColor("#FACC15"))
        }

        if (!AppState.state.value.isCapturing) {
            captureToggleBtn.text = "بدء الترجمة وتشغيل ${selected.displayName}"
        }

        val accEnabled = RemotePlayAutoClickerService.isEnabledInSettings(this)
        if (accEnabled) {
            autoConnectPermBtn.text = "✓ صلاحية الدخول التلقائي مفعّلة"
            autoConnectPermBtn.background = roundedBox(Color.parseColor("#052E16"), Color.parseColor("#22C55E"), 8)
        } else {
            autoConnectPermBtn.text = "تفعيل صلاحية الدخول التلقائي (إمكانية الوصول)"
            autoConnectPermBtn.background = roundedBox(Color.parseColor("#1E293B"), Color.parseColor("#38BDF8"), 8)
        }

        val overlayGranted = Settings.canDrawOverlays(this)
        if (overlayGranted) {
            floatingPermBtn.text = "✓ صلاحية الأيقونة العائمة مفعّلة"
            floatingPermBtn.background = roundedBox(Color.parseColor("#052E16"), Color.parseColor("#22C55E"), 8)
        } else {
            floatingPermBtn.text = "تفعيل صلاحية الظهور فوق التطبيقات للأيقونة"
            floatingPermBtn.background = roundedBox(Color.parseColor("#1E293B"), Color.parseColor("#38BDF8"), 8)
        }
    }

    private fun openAccessibilitySettings() {
        try {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            toast("فعّل خيار «دخول تلقائي Momiji / Asobi» من التطبيقات المثبتة")
        } catch (_: Exception) {
            toast("تعذر فتح إعدادات إمكانية الوصول")
        }
    }

    private fun openOverlayPermissionSettings() {
        try {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        } catch (_: Exception) {
            toast("تعذر فتح إعدادات الظهور فوق التطبيقات")
        }
    }

    override fun onResume() {
        super.onResume()
        AppState.isMainUiVisible = true
        refreshRemotePlayAndOverlayUi()
    }

    override fun onPause() {
        AppState.isMainUiVisible = false
        super.onPause()
    }

    override fun onDestroy() {
        translator.close()
        lifecycleScope.launch {
            tcpSender.close()
        }
        super.onDestroy()
    }
}

package com.example

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.res.ResourcesCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.databinding.ActivityMainBinding
import com.example.databinding.DialogSettingsBinding
import com.example.databinding.ItemBuildStepBinding
import com.example.installer.ApkInstaller
import com.example.model.ApkResult
import com.example.model.BuildStepState
import com.example.model.BuildUiState
import com.example.model.GitHubSettings
import com.example.model.ProjectType
import com.example.model.StepStatus
import com.example.ui.InAppZipPickerDialog
import com.example.zip.WebProjectTemplate
import com.example.zip.ZipProcessor
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val viewModel: MainViewModel by viewModels()
    private var suppressTextWatcher = false
    private var lastHandledIntentSignature: String? = null
    private var pendingBuildWebAppName: String = ""
    private var pendingBuildWebPackageName: String = ""

    private val zipPickerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            val uri: Uri? = result.data?.data ?: result.data?.clipData?.let { clip ->
                if (clip.itemCount > 0) clip.getItemAt(0)?.uri else null
            }
            if (uri != null) {
                try {
                    contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                } catch (_: SecurityException) {
                    // Temporary read permission is still valid for immediate copy-to-cache
                }
                viewModel.inspectZipUri(uri)
            }
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        // Proceed with the build whether notifications are granted or denied
        viewModel.startCloudBuild(pendingBuildWebAppName, pendingBuildWebPackageName)
    }

    private val manageAllFilesLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()) {
            showInAppZipPicker()
        } else {
            showSnackbar("لم يتم منح إذن الوصول للملفات — يمكنك استخدام متصفح النظام")
        }
    }

    private val readStoragePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            showInAppZipPicker()
        } else {
            openSystemZipPicker()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        lastHandledIntentSignature = savedInstanceState?.getString(KEY_LAST_INTENT_SIGNATURE)

        applyWindowInsets()
        setupStepTitles()
        setupClickListeners()
        observeState()

        if (savedInstanceState == null) {
            handleIncomingIntent(intent)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_LAST_INTENT_SIGNATURE, lastHandledIntentSignature)
    }

    private fun handleIncomingIntent(incomingIntent: Intent?) {
        if (incomingIntent == null) return
        val action = incomingIntent.action ?: return
        if (action != Intent.ACTION_SEND && action != Intent.ACTION_VIEW) return

        val uri = when (action) {
            Intent.ACTION_SEND -> extractSendUri(incomingIntent)
            Intent.ACTION_VIEW -> incomingIntent.data
            else -> null
        } ?: return

        val signature = buildIntentSignature(action, uri, incomingIntent.type)
        if (signature == lastHandledIntentSignature) return
        lastHandledIntentSignature = signature

        viewModel.inspectZipUri(uri)

        if (!viewModel.uiState.value.settings.isConfigured) {
            Snackbar.make(
                binding.rootCoordinator,
                R.string.settings_incomplete,
                Snackbar.LENGTH_LONG
            )
                .setAction(R.string.btn_open_settings) {
                    showSettingsDialog()
                }
                .show()
        }
    }

    private fun extractSendUri(sendIntent: Intent): Uri? {
        val streamUri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            sendIntent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            sendIntent.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri
        }
        return streamUri ?: sendIntent.clipData?.let { clip ->
            if (clip.itemCount > 0) clip.getItemAt(0)?.uri else null
        }
    }

    private fun buildIntentSignature(action: String, uri: Uri, mimeType: String?): String {
        return "$action|$uri|${mimeType.orEmpty()}"
    }

    private fun applyWindowInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootCoordinator) { _, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val imeInsets = insets.getInsets(WindowInsetsCompat.Type.ime())
            binding.topHeader.updatePadding(top = systemBars.top + dpToPx(12))
            val bottomPad = maxOf(systemBars.bottom, imeInsets.bottom) + dpToPx(24)
            binding.scrollView.updatePadding(bottom = bottomPad)
            insets
        }
    }

    private fun setupStepTitles() {
        configureStaticStep(binding.step1, "1", R.string.step_1_title, showConnector = true)
        configureStaticStep(binding.step2, "2", R.string.step_2_title, showConnector = true)
        configureStaticStep(binding.step3, "3", R.string.step_3_title, showConnector = true)
        configureStaticStep(binding.step4, "4", R.string.step_4_title, showConnector = true)
        configureStaticStep(binding.step5, "5", R.string.step_5_title, showConnector = false)
    }

    private fun configureStaticStep(
        stepBinding: ItemBuildStepBinding,
        number: String,
        titleRes: Int,
        showConnector: Boolean
    ) {
        stepBinding.tvStepNumber.text = number
        stepBinding.tvStepTitle.setText(titleRes)
        stepBinding.stepConnector.visibility = if (showConnector) View.VISIBLE else View.GONE
    }

    private fun setupClickListeners() {
        binding.btnSettings.setOnClickListener { showSettingsDialog() }
        binding.pillRepoStatus.setOnClickListener { showSettingsDialog() }

        binding.btnPickZip.setOnClickListener {
            onPickZipClicked()
        }

        binding.btnStartBuild.setOnClickListener {
            val state = viewModel.uiState.value
            if (!state.settings.isConfigured) {
                showSnackbar(getString(R.string.settings_incomplete))
                showSettingsDialog()
                return@setOnClickListener
            }
            if (state.settings.hasInvalidTokenChars()) {
                showSnackbar("رمز GitHub PAT يحتوي على أحرف غير صالحة أو غير ASCII.")
                showSettingsDialog()
                return@setOnClickListener
            }
            val selected = state.selectedZip ?: run {
                showSnackbar(getString(R.string.msg_zip_not_selected))
                return@setOnClickListener
            }
            if (selected.projectType == ProjectType.WEB_HTML) {
                val appName = binding.etAppName.text?.toString().orEmpty().trim()
                val pkgName = binding.etPackageName.text?.toString().orEmpty().trim()
                var valid = true
                if (appName.isEmpty()) {
                    binding.tilAppName.error = getString(R.string.error_empty_app_name)
                    valid = false
                } else {
                    binding.tilAppName.error = null
                }
                if (!WebProjectTemplate.isValidPackageName(pkgName)) {
                    binding.tilPackageName.error = getString(R.string.error_invalid_package)
                    valid = false
                } else {
                    binding.tilPackageName.error = null
                }
                if (!valid) return@setOnClickListener
                requestNotificationsThenStartBuild(appName, pkgName)
            } else {
                requestNotificationsThenStartBuild("", "")
            }
        }

        binding.btnCancelBuild.setOnClickListener {
            viewModel.cancelBuild()
        }

        binding.btnOpenGithub.setOnClickListener {
            val url = viewModel.uiState.value.githubRunUrl ?: return@setOnClickListener
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            } catch (_: Exception) {
                showSnackbar(getString(R.string.msg_no_browser))
            }
        }

        binding.btnInstallApk.setOnClickListener {
            val apk = viewModel.uiState.value.apkResults.firstOrNull()
                ?: viewModel.uiState.value.apkResult
                ?: return@setOnClickListener
            installApk(apk)
        }

        binding.btnCopyLogs.setOnClickListener {
            val logsText = binding.tvLogs.text?.toString().orEmpty()
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("Zip2APK Logs", logsText))
            Toast.makeText(this, R.string.logs_copied, Toast.LENGTH_SHORT).show()
        }

        binding.btnClearLogs.setOnClickListener {
            viewModel.clearLogs()
            Toast.makeText(this, R.string.logs_cleared, Toast.LENGTH_SHORT).show()
        }

        binding.etAppName.doAfterTextChanged {
            if (suppressTextWatcher) return@doAfterTextChanged
            binding.tilAppName.error = null
            viewModel.updateWebConfig(
                it?.toString().orEmpty(),
                binding.etPackageName.text?.toString().orEmpty()
            )
        }

        binding.etPackageName.doAfterTextChanged {
            if (suppressTextWatcher) return@doAfterTextChanged
            binding.tilPackageName.error = null
            viewModel.updateWebConfig(
                binding.etAppName.text?.toString().orEmpty(),
                it?.toString().orEmpty()
            )
        }
    }

    private fun onPickZipClicked() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (Environment.isExternalStorageManager()) {
                showInAppZipPicker()
            } else {
                showStorageAccessDialog()
            }
        } else {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.READ_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
            if (granted) {
                showInAppZipPicker()
            } else {
                readStoragePermissionLauncher.launch(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
        }
    }

    private fun showStorageAccessDialog() {
        MaterialAlertDialogBuilder(this, R.style.ThemeOverlay_Zip2APK_Dialog)
            .setTitle("اختيار ملفات ZIP مباشرة")
            .setMessage(
                "منح إذن الوصول إلى الملفات مرة واحدة يتيح لك تصفح واختيار ملفات .zip مباشرة داخل التطبيق دون أن يفتحها مدير الملفات كمجلدات."
            )
            .setPositiveButton("منح الإذن") { _, _ ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val appSettingsIntent = Intent(
                        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                    try {
                        manageAllFilesLauncher.launch(appSettingsIntent)
                    } catch (_: Exception) {
                        val fallbackIntent = Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
                        manageAllFilesLauncher.launch(fallbackIntent)
                    }
                }
            }
            .setNegativeButton("متصفح النظام") { _, _ ->
                openSystemZipPicker()
            }
            .setCancelable(true)
            .show()
    }

    private fun showInAppZipPicker() {
        InAppZipPickerDialog(
            context = this,
            onZipSelected = { file ->
                viewModel.inspectZipUri(Uri.fromFile(file))
            },
            onOpenSystemPicker = {
                openSystemZipPicker()
            }
        ).show()
    }

    private fun openSystemZipPicker() {
        val pickIntent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(
                Intent.EXTRA_MIME_TYPES,
                arrayOf(
                    "application/zip",
                    "application/x-zip-compressed",
                    "application/octet-stream"
                )
            )
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        zipPickerLauncher.launch(pickIntent)
    }

    private fun requestNotificationsThenStartBuild(webAppName: String, webPackageName: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                pendingBuildWebAppName = webAppName
                pendingBuildWebPackageName = webPackageName
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }
        viewModel.startCloudBuild(webAppName, webPackageName)
    }

    private fun installApk(apk: ApkResult) {
        if (apk.sizeBytes <= 0L) {
            showSnackbar(getString(R.string.msg_apk_missing))
            return
        }
        val hasValidFile = apk.installFile.exists() && apk.installFile.length() > 0L
        if (!hasValidFile && apk.contentUri == null) {
            showSnackbar(getString(R.string.msg_apk_missing))
            return
        }
        if (!ApkInstaller.canInstallPackages(this)) {
            MaterialAlertDialogBuilder(this, R.style.ThemeOverlay_Zip2APK_Dialog)
                .setTitle(R.string.permission_install_title)
                .setMessage(R.string.permission_install_message)
                .setPositiveButton(R.string.btn_open_settings) { _, _ ->
                    startActivity(ApkInstaller.createUnknownSourcesIntent(this))
                }
                .setNegativeButton(R.string.btn_cancel, null)
                .show()
            return
        }
        try {
            startActivity(ApkInstaller.createInstallIntent(this, apk))
        } catch (e: Exception) {
            showSnackbar(e.message ?: getString(R.string.msg_install_failed))
        }
    }

    private fun observeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.uiState.collect { render(it) }
            }
        }
    }

    private fun render(state: BuildUiState) {
        // GitHub connection badge
        if (state.settings.isConfigured) {
            binding.dotRepoStatus.setBackgroundResource(R.drawable.bg_step_done)
            binding.tvRepoStatus.text = getString(R.string.repo_connected_fmt, state.settings.fullRepo)
            binding.tvRepoStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_emerald))
        } else {
            binding.dotRepoStatus.setBackgroundResource(R.drawable.bg_step_error)
            binding.tvRepoStatus.text = getString(R.string.repo_not_configured)
            binding.tvRepoStatus.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
        }

        // Selected ZIP summary
        val zip = state.selectedZip
        binding.panelSelectedZip.isVisible = zip != null
        binding.btnPickZip.isEnabled = !state.isBuilding
        binding.btnPickZip.setText(if (zip == null) R.string.btn_pick_zip else R.string.btn_change_zip)

        if (zip != null) {
            binding.tvSelectedFileName.text = zip.displayName
            binding.tvSelectedFileMeta.text = getString(
                R.string.file_summary_fmt,
                zip.fileCount,
                ZipProcessor.formatBytes(zip.totalSizeBytes)
            )
            when (zip.projectType) {
                ProjectType.ANDROID_GRADLE -> {
                    binding.ivProjectTypeIcon.setImageResource(R.drawable.ic_android_badge)
                    binding.tvProjectTypeBadge.setText(R.string.type_android_project)
                    binding.tvProjectTypeBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_emerald))
                    binding.tvDetectionNote.setText(
                        if (zip.hasExistingWorkflow) R.string.workflow_existing else R.string.workflow_auto_inject
                    )
                    binding.tvDetectionNote.setTextColor(ContextCompat.getColor(this, R.color.accent_emerald))
                }
                ProjectType.WEB_HTML -> {
                    binding.ivProjectTypeIcon.setImageResource(R.drawable.ic_web_badge)
                    binding.tvProjectTypeBadge.setText(R.string.type_web_project)
                    binding.tvProjectTypeBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_sky))
                    binding.tvDetectionNote.setText(R.string.web_wrap_notice)
                    binding.tvDetectionNote.setTextColor(ContextCompat.getColor(this, R.color.accent_sky))
                }
                ProjectType.UNKNOWN -> {
                    binding.ivProjectTypeIcon.setImageResource(R.drawable.ic_close_error)
                    binding.tvProjectTypeBadge.setText(R.string.type_unknown)
                    binding.tvProjectTypeBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_error))
                    binding.tvDetectionNote.setText(R.string.type_unknown)
                    binding.tvDetectionNote.setTextColor(ContextCompat.getColor(this, R.color.accent_error))
                }
            }
        }

        // Web App config card
        val showWebConfig = zip?.projectType == ProjectType.WEB_HTML
        binding.cardWebConfig.isVisible = showWebConfig
        binding.etAppName.isEnabled = !state.isBuilding
        binding.etPackageName.isEnabled = !state.isBuilding
        if (showWebConfig) {
            suppressTextWatcher = true
            if (binding.etAppName.text?.toString() != state.webAppName) {
                binding.etAppName.setText(state.webAppName)
            }
            if (binding.etPackageName.text?.toString() != state.webPackageName) {
                binding.etPackageName.setText(state.webPackageName)
            }
            suppressTextWatcher = false
        }

        // Build / Cancel controls
        val canStart = zip != null && zip.projectType != ProjectType.UNKNOWN && !state.isBuilding
        binding.btnStartBuild.isVisible = canStart
        binding.btnCancelBuild.isVisible = state.isBuilding

        // GitHub link
        binding.btnOpenGithub.isVisible = !state.githubRunUrl.isNullOrBlank()

        // Progress bar & 5 steps
        binding.pipelineProgress.setProgressCompat(state.overallProgress, true)
        renderStep(binding.step1, state.step1, "1")
        renderStep(binding.step2, state.step2, "2")
        renderStep(binding.step3, state.step3, "3")
        renderStep(binding.step4, state.step4, "4")
        renderStep(binding.step5, state.step5, "5")

        // Install Ready Card (supports 1 or multiple validated non-empty APK artifacts)
        val apks = (if (state.apkResults.isNotEmpty()) {
            state.apkResults
        } else {
            listOfNotNull(state.apkResult)
        }).filter { it.sizeBytes > 0L }
        binding.cardInstallReady.isVisible = apks.isNotEmpty()
        renderExtraApkRows(apks)

        // Terminal logs
        binding.tvLogs.text = if (state.logs.isEmpty()) {
            getString(R.string.logs_empty)
        } else {
            state.logs.joinToString("\n")
        }
    }

    private fun renderExtraApkRows(apks: List<ApkResult>) {
        if (apks.isEmpty()) return
        val first = apks.first()
        binding.tvApkDetails.text = getString(
            R.string.install_card_subtitle_fmt,
            first.fileName,
            ZipProcessor.formatBytes(first.sizeBytes)
        )
        binding.tvApkSavedPath.text = getString(R.string.install_path_fmt, first.fileName)
        binding.btnInstallApk.text = if (apks.size == 1) {
            getString(R.string.btn_install_apk)
        } else {
            "${getString(R.string.btn_install_apk)} (1/${apks.size})"
        }

        val container = binding.cardInstallReady.getChildAt(0) as? LinearLayout ?: return
        // Remove previously inflated extra APK rows before re-rendering
        val toRemove = mutableListOf<View>()
        for (i in 0 until container.childCount) {
            val child = container.getChildAt(i)
            if (child.tag == TAG_EXTRA_APK_ROW) {
                toRemove.add(child)
            }
        }
        toRemove.forEach { container.removeView(it) }

        if (apks.size <= 1) return

        val monoFont = ResourcesCompat.getFont(this, R.font.jetbrains_mono)
        apks.drop(1).forEachIndexed { idx, apk ->
            val row = LinearLayout(this).apply {
                tag = TAG_EXTRA_APK_ROW
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dpToPx(14) }
            }

            val divider = View(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dpToPx(1)
                ).apply { bottomMargin = dpToPx(12) }
                setBackgroundColor(ContextCompat.getColor(this@MainActivity, R.color.accent_emerald_stroke))
            }

            val detailView = TextView(this).apply {
                text = getString(
                    R.string.install_card_subtitle_fmt,
                    apk.fileName,
                    ZipProcessor.formatBytes(apk.sizeBytes)
                )
                typeface = monoFont
                textDirection = View.TEXT_DIRECTION_LTR
                textAlignment = View.TEXT_ALIGNMENT_VIEW_START
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            }

            val pathView = TextView(this).apply {
                text = getString(R.string.install_path_fmt, apk.fileName)
                typeface = monoFont
                textDirection = View.TEXT_DIRECTION_LTR
                textAlignment = View.TEXT_ALIGNMENT_VIEW_START
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dpToPx(4) }
            }

            val installBtn = MaterialButton(this).apply {
                text = "${getString(R.string.btn_install_apk)} (${idx + 2}/${apks.size})"
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_on_accent))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                backgroundTintList = ContextCompat.getColorStateList(this@MainActivity, R.color.accent_emerald)
                cornerRadius = dpToPx(14)
                icon = ContextCompat.getDrawable(this@MainActivity, R.drawable.ic_install)
                iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
                iconPadding = dpToPx(10)
                iconTint = ContextCompat.getColorStateList(this@MainActivity, R.color.text_on_accent)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dpToPx(50)
                ).apply { topMargin = dpToPx(10) }
                setOnClickListener { installApk(apk) }
            }

            row.addView(divider)
            row.addView(detailView)
            row.addView(pathView)
            row.addView(installBtn)
            container.addView(row)
        }
    }

    private fun renderStep(stepBinding: ItemBuildStepBinding, state: BuildStepState, number: String) {
        stepBinding.tvStepDetail.text = state.detail
        when (state.status) {
            StepStatus.PENDING -> {
                stepBinding.stepCircle.setBackgroundResource(R.drawable.bg_step_pending)
                stepBinding.tvStepNumber.text = number
                stepBinding.tvStepNumber.isVisible = true
                stepBinding.ivStepIcon.isVisible = false
                stepBinding.pbStepActive.isVisible = false
                stepBinding.tvStepTitle.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
                stepBinding.stepConnector.setBackgroundColor(ContextCompat.getColor(this, R.color.stroke_subtle))
            }
            StepStatus.ACTIVE -> {
                stepBinding.stepCircle.setBackgroundResource(R.drawable.bg_step_active)
                stepBinding.tvStepNumber.isVisible = false
                stepBinding.ivStepIcon.isVisible = false
                stepBinding.pbStepActive.isVisible = true
                stepBinding.tvStepTitle.setTextColor(ContextCompat.getColor(this, R.color.accent_sky))
                stepBinding.stepConnector.setBackgroundColor(ContextCompat.getColor(this, R.color.accent_sky_stroke))
            }
            StepStatus.DONE -> {
                stepBinding.stepCircle.setBackgroundResource(R.drawable.bg_step_done)
                stepBinding.tvStepNumber.isVisible = false
                stepBinding.ivStepIcon.setImageResource(R.drawable.ic_check)
                stepBinding.ivStepIcon.isVisible = true
                stepBinding.pbStepActive.isVisible = false
                stepBinding.tvStepTitle.setTextColor(ContextCompat.getColor(this, R.color.accent_emerald))
                stepBinding.stepConnector.setBackgroundColor(ContextCompat.getColor(this, R.color.accent_emerald))
            }
            StepStatus.ERROR -> {
                stepBinding.stepCircle.setBackgroundResource(R.drawable.bg_step_error)
                stepBinding.tvStepNumber.isVisible = false
                stepBinding.ivStepIcon.setImageResource(R.drawable.ic_close_error)
                stepBinding.ivStepIcon.isVisible = true
                stepBinding.pbStepActive.isVisible = false
                stepBinding.tvStepTitle.setTextColor(ContextCompat.getColor(this, R.color.accent_error))
                stepBinding.stepConnector.setBackgroundColor(ContextCompat.getColor(this, R.color.accent_error_stroke))
            }
        }
    }

    private fun showSettingsDialog() {
        val current = viewModel.uiState.value.settings
        val dialogBinding = DialogSettingsBinding.inflate(LayoutInflater.from(this))
        dialogBinding.etPat.setText(current.token)
        dialogBinding.etUsername.setText(current.username)
        dialogBinding.etRepo.setText(current.repoName)

        val dialog = MaterialAlertDialogBuilder(this, R.style.ThemeOverlay_Zip2APK_Dialog)
            .setView(dialogBinding.root)
            .setCancelable(true)
            .create()

        dialogBinding.btnCopyPat.setOnClickListener {
            val patValue = dialogBinding.etPat.text?.toString().orEmpty().trim()
            if (patValue.isEmpty()) {
                Toast.makeText(this, "لا يوجد رمز لنسخه", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = ClipData.newPlainText("GitHub PAT", patValue)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                clip.description.extras = android.os.PersistableBundle().apply {
                    putBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE, true)
                }
            }
            clipboard.setPrimaryClip(clip)
            Toast.makeText(this, "تم نسخ رمز PAT", Toast.LENGTH_SHORT).show()
        }

        dialogBinding.btnTestConnection.setOnClickListener {
            val rawCandidate = GitHubSettings(
                token = dialogBinding.etPat.text?.toString().orEmpty(),
                username = dialogBinding.etUsername.text?.toString().orEmpty(),
                repoName = dialogBinding.etRepo.text?.toString().orEmpty()
            )
            val candidate = rawCandidate.sanitized()
            if (!candidate.isConfigured) {
                dialogBinding.tvConnectionResult.isVisible = true
                dialogBinding.tvConnectionResult.setText(R.string.settings_incomplete)
                dialogBinding.tvConnectionResult.setTextColor(ContextCompat.getColor(this, R.color.accent_error))
                return@setOnClickListener
            }
            if (rawCandidate.hasInvalidTokenChars() || candidate.hasInvalidTokenChars()) {
                dialogBinding.tvConnectionResult.isVisible = true
                dialogBinding.tvConnectionResult.text = "رمز GitHub PAT يحتوي على أحرف غير صالحة أو غير ASCII."
                dialogBinding.tvConnectionResult.setTextColor(ContextCompat.getColor(this, R.color.accent_error))
                return@setOnClickListener
            }

            // Show sanitized values back to the user
            dialogBinding.etUsername.setText(candidate.username)
            dialogBinding.etRepo.setText(candidate.repoName)

            dialogBinding.btnTestConnection.isEnabled = false
            dialogBinding.tvConnectionResult.isVisible = true
            dialogBinding.tvConnectionResult.setText(R.string.connection_testing)
            dialogBinding.tvConnectionResult.setTextColor(ContextCompat.getColor(this, R.color.accent_sky))

            lifecycleScope.launch {
                val result = viewModel.testConnection(candidate)
                dialogBinding.btnTestConnection.isEnabled = true
                result.onSuccess { info ->
                    dialogBinding.tvConnectionResult.text = getString(
                        R.string.connection_ok_fmt,
                        info.fullName,
                        info.defaultBranch
                    )
                    dialogBinding.tvConnectionResult.setTextColor(
                        ContextCompat.getColor(this@MainActivity, R.color.accent_emerald)
                    )
                }.onFailure { err ->
                    dialogBinding.tvConnectionResult.text = getString(
                        R.string.connection_failed_fmt,
                        err.message ?: "Error"
                    )
                    dialogBinding.tvConnectionResult.setTextColor(
                        ContextCompat.getColor(this@MainActivity, R.color.accent_error)
                    )
                }
            }
        }

        dialogBinding.btnDialogCancel.setOnClickListener {
            dialog.dismiss()
        }

        dialogBinding.btnDialogSave.setOnClickListener {
            val rawUpdated = GitHubSettings(
                token = dialogBinding.etPat.text?.toString().orEmpty(),
                username = dialogBinding.etUsername.text?.toString().orEmpty(),
                repoName = dialogBinding.etRepo.text?.toString().orEmpty()
            )
            val updated = rawUpdated.sanitized()
            if (!updated.isConfigured) {
                dialogBinding.tvConnectionResult.isVisible = true
                dialogBinding.tvConnectionResult.setText(R.string.settings_incomplete)
                dialogBinding.tvConnectionResult.setTextColor(ContextCompat.getColor(this, R.color.accent_error))
                return@setOnClickListener
            }
            if (rawUpdated.hasInvalidTokenChars() || updated.hasInvalidTokenChars()) {
                dialogBinding.tvConnectionResult.isVisible = true
                dialogBinding.tvConnectionResult.text = "رمز GitHub PAT يحتوي على أحرف غير صالحة أو غير ASCII."
                dialogBinding.tvConnectionResult.setTextColor(ContextCompat.getColor(this, R.color.accent_error))
                return@setOnClickListener
            }
            viewModel.saveSettings(updated)
            dialog.dismiss()
            showSnackbar(getString(R.string.settings_saved))
        }

        dialog.show()
    }

    private fun showSnackbar(message: String) {
        Snackbar.make(binding.rootCoordinator, message, Snackbar.LENGTH_LONG).show()
    }

    private fun dpToPx(dp: Int): Int = (dp * resources.displayMetrics.density).toInt()

    companion object {
        private const val KEY_LAST_INTENT_SIGNATURE = "key_last_intent_signature"
        private const val TAG_EXTRA_APK_ROW = "extra_apk_row"
    }
}

package com.example.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.RingtoneManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.example.github.GitHubBuildEngine
import com.example.installer.ApkInstaller
import com.example.model.ApkResult
import com.example.model.BuildStepState
import com.example.model.ProjectType
import com.example.model.StepStatus
import com.example.state.BuildSessionManager
import com.example.zip.WebProjectTemplate
import com.example.zip.ZipProcessor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

class BuildForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val buildEngine = GitHubBuildEngine()
    private var activeBuildJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        BuildSessionManager.ensureInitialized(applicationContext)
        createNotificationChannels()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL_BUILD -> {
                BuildSessionManager.appendLog("Cancellation requested by user.")
                activeBuildJob?.cancel()
                if (activeBuildJob == null) {
                    stopForegroundAndSelf()
                }
                return START_NOT_STICKY
            }

            ACTION_START_BUILD -> {
                val webAppName = intent.getStringExtra(EXTRA_WEB_APP_NAME).orEmpty()
                val webPackageName = intent.getStringExtra(EXTRA_WEB_PACKAGE_NAME).orEmpty()

                val initialNotification = buildProgressNotification(
                    title = getString(R.string.app_name),
                    text = getString(R.string.step_1_running),
                    progress = 5,
                    indeterminate = true
                )
                startAsForeground(initialNotification)

                if (activeBuildJob?.isActive == true) {
                    BuildSessionManager.appendLog("Build already running; ignoring duplicate start request.")
                    return START_NOT_STICKY
                }

                activeBuildJob = serviceScope.launch {
                    runBuildPipeline(webAppName, webPackageName)
                }
            }

            else -> {
                stopForegroundAndSelf()
            }
        }
        return START_NOT_STICKY
    }

    private suspend fun runBuildPipeline(webAppName: String, webPackageName: String) {
        val state = BuildSessionManager.uiState.value
        val inspection = state.selectedZip
        if (inspection == null) {
            val msg = getString(R.string.msg_zip_not_selected)
            BuildSessionManager.appendLog("ERROR: $msg")
            postResultNotification(
                projectName = getString(R.string.app_name),
                success = false,
                reason = msg
            )
            stopForegroundAndSelf()
            return
        }

        val projectName = when (inspection.projectType) {
            ProjectType.WEB_HTML -> webAppName.ifBlank { inspection.suggestedAppName }
            else -> inspection.displayName.substringBeforeLast('.').ifBlank { inspection.displayName }
        }

        val settings = state.settings.sanitized()
        if (!settings.isConfigured) {
            val msg = getString(R.string.settings_incomplete)
            BuildSessionManager.appendLog("ERROR: $msg")
            BuildSessionManager.markStepFailed(2, msg)
            postResultNotification(projectName, success = false, reason = msg)
            stopForegroundAndSelf()
            return
        }
        if (state.settings.hasInvalidTokenChars()) {
            val msg = "رمز GitHub PAT يحتوي على أحرف غير صالحة أو غير ASCII."
            BuildSessionManager.appendLog("ERROR: $msg")
            BuildSessionManager.markStepFailed(2, msg)
            postResultNotification(projectName, success = false, reason = msg)
            stopForegroundAndSelf()
            return
        }
        if (!isNetworkAvailable()) {
            val msg = getString(R.string.msg_no_network)
            BuildSessionManager.appendLog("ERROR: $msg")
            BuildSessionManager.markStepFailed(2, msg)
            postResultNotification(projectName, success = false, reason = msg)
            stopForegroundAndSelf()
            return
        }

        var currentStepIndex = 1
        val workDir = File(cacheDir, "zip2apk_work_${System.currentTimeMillis()}").apply { mkdirs() }

        try {
            BuildSessionManager.updateState {
                it.copy(
                    settings = settings,
                    isBuilding = true,
                    apkResult = null,
                    apkResults = emptyList(),
                    githubRunUrl = null,
                    overallProgress = 12,
                    step1 = BuildStepState(StepStatus.ACTIVE, getString(R.string.step_1_running)),
                    step2 = BuildStepState(StepStatus.PENDING, getString(R.string.step_pending)),
                    step3 = BuildStepState(StepStatus.PENDING, getString(R.string.step_pending)),
                    step4 = BuildStepState(StepStatus.PENDING, getString(R.string.step_pending)),
                    step5 = BuildStepState(StepStatus.PENDING, getString(R.string.step_pending))
                )
            }
            updateProgressNotification(projectName, getString(R.string.step_1_running), 12)

            // Step 1: Prepare files (auto-patch existing workflows or wrap WebView template)
            val (preparedFiles, patchedOrInjected) = withContext(Dispatchers.IO) {
                ZipProcessor.prepareFilesForUpload(
                    inspection = inspection,
                    webAppName = webAppName,
                    webPackageName = webPackageName,
                    onLog = { logLine -> BuildSessionManager.appendLog(logLine) }
                )
            }

            val step1Note = when {
                inspection.projectType == ProjectType.WEB_HTML ->
                    "تم تغليف الويب في قالب WebView (${preparedFiles.size} ملف)"
                inspection.hasExistingWorkflow && patchedOrInjected ->
                    "تم فحص المشروع وتعديل Workflow تلقائياً (${preparedFiles.size} ملف)"
                inspection.hasExistingWorkflow ->
                    "تم تجهيز ${preparedFiles.size} ملف مع workflow جاهز"
                else ->
                    "تم تجهيز المشروع وحقن ${WebProjectTemplate.WORKFLOW_PATH}"
            }
            BuildSessionManager.appendLog(step1Note)

            BuildSessionManager.updateState {
                it.copy(
                    overallProgress = 25,
                    step1 = BuildStepState(StepStatus.DONE, step1Note),
                    step2 = BuildStepState(StepStatus.ACTIVE, getString(R.string.step_2_running))
                )
            }
            updateProgressNotification(projectName, getString(R.string.step_2_running), 25)

            // Step 2: Push prepared project in parallel to reusable branch zip2apk/build
            currentStepIndex = 2
            BuildSessionManager.appendLog("Uploading ${preparedFiles.size} files in parallel to ${settings.fullRepo}@zip2apk/build…")
            val pushResult = buildEngine.pushProjectToReusableBranch(
                settings = settings,
                files = preparedFiles,
                onProgress = { uploaded, total ->
                    val ratio = if (total > 0) uploaded.toFloat() / total else 1f
                    val overall = 25 + (ratio * 25).toInt()
                    val text = getString(R.string.step_2_progress_fmt, uploaded, total)
                    BuildSessionManager.updateState {
                        it.copy(
                            overallProgress = overall,
                            step2 = BuildStepState(StepStatus.ACTIVE, text)
                        )
                    }
                    updateProgressNotification(projectName, text, overall)
                },
                onLog = { msg -> BuildSessionManager.appendLog(msg) }
            )

            BuildSessionManager.updateState {
                it.copy(
                    overallProgress = 50,
                    step2 = BuildStepState(StepStatus.DONE, "الفرع: ${pushResult.branchName}"),
                    step3 = BuildStepState(StepStatus.ACTIVE, getString(R.string.step_3_running))
                )
            }
            updateProgressNotification(projectName, getString(R.string.step_3_running), 50)

            // Step 3: Poll GitHub Actions every 5 seconds (180s start timeout)
            currentStepIndex = 3
            val completedRun = buildEngine.pollWorkflowRun(
                settings = settings,
                branchName = pushResult.branchName,
                commitSha = pushResult.commitSha,
                onUpdate = { poll ->
                    val statusAr = when (poll.status) {
                        "queued", "waiting" -> getString(R.string.status_queued)
                        "in_progress" -> getString(R.string.status_in_progress)
                        "completed" -> {
                            if (poll.conclusion == "success") {
                                getString(R.string.status_completed)
                            } else {
                                getString(R.string.status_failed)
                            }
                        }
                        else -> poll.status
                    }
                    val detail = buildString {
                        append(getString(R.string.step_3_status_fmt, statusAr, poll.elapsedSeconds))
                        if (!poll.currentStep.isNullOrBlank()) {
                            append("\n")
                            append(poll.currentStep)
                        }
                    }
                    val bumpedProgress = minOf(82, 50 + (poll.elapsedSeconds / 4))
                    BuildSessionManager.updateState {
                        it.copy(
                            githubRunUrl = poll.htmlUrl,
                            overallProgress = bumpedProgress,
                            step3 = BuildStepState(StepStatus.ACTIVE, detail)
                        )
                    }
                    updateProgressNotification(
                        projectName,
                        getString(R.string.step_3_status_fmt, statusAr, poll.elapsedSeconds),
                        bumpedProgress
                    )
                },
                onLog = { msg -> BuildSessionManager.appendLog(msg) }
            )

            if (completedRun.conclusion != "success") {
                BuildSessionManager.appendLog("Build failed with conclusion: ${completedRun.conclusion}")
                val failureLog = buildEngine.fetchFailureLogs(settings, completedRun.runId)
                BuildSessionManager.appendLog(failureLog)
                val shortReason = "فشل البناء (${completedRun.conclusion})"
                BuildSessionManager.updateState {
                    it.copy(
                        isBuilding = false,
                        githubRunUrl = completedRun.htmlUrl,
                        step3 = BuildStepState(
                            StepStatus.ERROR,
                            "$shortReason — راجع سجل الأخطاء أدناه"
                        )
                    )
                }
                postResultNotification(projectName, success = false, reason = shortReason)
                stopForegroundAndSelf()
                return
            }

            BuildSessionManager.updateState {
                it.copy(
                    githubRunUrl = completedRun.htmlUrl,
                    overallProgress = 85,
                    step3 = BuildStepState(StepStatus.DONE, "اكتمل البناء بنجاح"),
                    step4 = BuildStepState(StepStatus.ACTIVE, getString(R.string.step_4_running))
                )
            }
            updateProgressNotification(projectName, getString(R.string.step_4_running), 85)

            // Step 4: Download ALL uploaded artifacts and extract ALL APKs
            currentStepIndex = 4
            val artifacts = buildEngine.listArtifacts(settings, completedRun.runId)
            if (artifacts.isEmpty()) {
                throw IllegalStateException("انتهى البناء لكن لم يتم رفع أي Artifact في GitHub Actions.")
            }

            BuildSessionManager.appendLog("Found ${artifacts.size} artifact(s): ${artifacts.joinToString { it.name }}")

            val savedApks = mutableListOf<ApkResult>()
            val usedSavedFileNames = mutableSetOf<String>()

            artifacts.forEachIndexed { index, artifact ->
                val artifactProgress = 85 + (((index + 1).toFloat() / artifacts.size) * 13).toInt()
                val dlText = "تحميل الحزمة ${index + 1}/${artifacts.size}: ${artifact.name}"
                BuildSessionManager.updateState {
                    it.copy(
                        overallProgress = artifactProgress,
                        step4 = BuildStepState(StepStatus.ACTIVE, dlText)
                    )
                }
                updateProgressNotification(projectName, dlText, artifactProgress)

                val zipFile = File(workDir, "artifact_${artifact.id}.zip")
                buildEngine.downloadArtifact(
                    settings = settings,
                    artifact = artifact,
                    outputZipFile = zipFile,
                    onLog = { msg -> BuildSessionManager.appendLog(msg) }
                )

                val extractDir = File(workDir, "extracted_${artifact.id}")
                val extractedFiles = try {
                    withContext(Dispatchers.IO) {
                        ZipProcessor.extractAllApksFromZip(
                            artifactZip = zipFile,
                            targetDir = extractDir,
                            onLog = { msg -> BuildSessionManager.appendLog(msg) }
                        )
                    }
                } catch (e: Exception) {
                    BuildSessionManager.appendLog("Artifact '${artifact.name}' extraction error: ${e.message}")
                    if (artifacts.size == 1) {
                        throw e
                    }
                    emptyList()
                }

                for (apkFile in extractedFiles) {
                    val baseSaveName = buildUniqueApkFileName(
                        projectName = projectName,
                        artifactName = artifact.name,
                        rawApkName = apkFile.name,
                        multiArtifact = artifacts.size > 1 || extractedFiles.size > 1,
                        usedLowerNames = usedSavedFileNames
                    )
                    usedSavedFileNames.add(baseSaveName.lowercase(Locale.ROOT))

                    val saved = withContext(Dispatchers.IO) {
                        ApkInstaller.saveApkToDownloads(
                            context = applicationContext,
                            extractedApk = apkFile,
                            preferredBaseName = projectName,
                            artifactName = artifact.name,
                            customFileName = baseSaveName
                        )
                    }
                    if (saved.sizeBytes <= 0L) {
                        throw IllegalStateException("تم رفض حفظ ${saved.fileName} لأن حجمه 0 بايت.")
                    }
                    savedApks.add(saved)
                    BuildSessionManager.appendLog(
                        "APK saved: ${saved.displayPath} (${ZipProcessor.formatBytes(saved.sizeBytes)})"
                    )
                }

                zipFile.delete()
            }

            if (savedApks.isEmpty()) {
                throw IllegalStateException("تم تحميل الحزم ولكن لم يُعثر على أي ملف .apk بداخلها.")
            }

            val firstApk = savedApks.first()
            val step4Summary = if (savedApks.size == 1) {
                "تم استخراج ${firstApk.fileName} (${ZipProcessor.formatBytes(firstApk.sizeBytes)})"
            } else {
                "تم استخراج ${savedApks.size} ملفات APK بنجاح"
            }
            val step5Summary = if (savedApks.size == 1) {
                getString(R.string.step_5_done_fmt, firstApk.fileName)
            } else {
                "جاهز للتثبيت: ${savedApks.size} تطبيقات في Downloads/Zip2APK/"
            }

            BuildSessionManager.updateState {
                it.copy(
                    isBuilding = false,
                    overallProgress = 100,
                    apkResult = firstApk,
                    apkResults = savedApks,
                    step4 = BuildStepState(StepStatus.DONE, step4Summary),
                    step5 = BuildStepState(StepStatus.DONE, step5Summary)
                )
            }

            val doneText = if (savedApks.size == 1) {
                "اكتمل بناء $projectName — جاهز للتثبيت"
            } else {
                "اكتمل بناء $projectName (${savedApks.size} APK) — جاهز للتثبيت"
            }
            postResultNotification(projectName, success = true, reason = doneText)
        } catch (e: CancellationException) {
            val cancelMsg = getString(R.string.msg_build_cancelled)
            BuildSessionManager.appendLog(cancelMsg)
            BuildSessionManager.markStepFailed(currentStepIndex, cancelMsg)
            throw e
        } catch (e: Exception) {
            val msg = e.message ?: "حدث خطأ غير متوقع"
            BuildSessionManager.appendLog("ERROR: $msg")
            BuildSessionManager.markStepFailed(currentStepIndex, msg)
            postResultNotification(
                projectName = projectName,
                success = false,
                reason = msg.lineSequence().firstOrNull()?.take(140) ?: msg
            )
        } finally {
            withContext(Dispatchers.IO) {
                workDir.deleteRecursively()
            }
            activeBuildJob = null
            stopForegroundAndSelf()
        }
    }

    private fun buildUniqueApkFileName(
        projectName: String,
        artifactName: String,
        rawApkName: String,
        multiArtifact: Boolean,
        usedLowerNames: Set<String>
    ): String {
        val cleanRaw = rawApkName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val baseCandidate = if (multiArtifact) {
            val cleanArt = artifactName.replace(Regex("[^a-zA-Z0-9_-]"), "_").trim('_')
            if (cleanArt.isNotBlank() && !cleanRaw.contains(cleanArt, ignoreCase = true)) {
                "${cleanArt}_${cleanRaw}"
            } else {
                cleanRaw
            }
        } else {
            val safeProject = projectName.replace(Regex("[^a-zA-Z0-9_-]"), "_").trim('_').ifBlank { "app" }
            "${safeProject}-debug.apk"
        }

        val withExt = if (baseCandidate.lowercase(Locale.ROOT).endsWith(".apk")) {
            baseCandidate
        } else {
            "$baseCandidate.apk"
        }

        if (withExt.lowercase(Locale.ROOT) !in usedLowerNames) return withExt
        val stem = withExt.substringBeforeLast('.')
        var index = 2
        while (true) {
            val next = "${stem}_$index.apk"
            if (next.lowercase(Locale.ROOT) !in usedLowerNames) return next
            index++
        }
    }

    private fun startAsForeground(notification: Notification) {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            0
        }
        ServiceCompat.startForeground(this, PROGRESS_NOTIF_ID, notification, type)
    }

    private fun stopForegroundAndSelf() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun createNotificationChannels() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return

        val progressChannel = NotificationChannel(
            CHANNEL_PROGRESS,
            "تقدم البناء السحابي",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "إشعار صامت يتابع مراحل بناء APK في الخلفية"
            setSound(null, null)
            enableVibration(false)
        }

        val resultChannel = NotificationChannel(
            CHANNEL_RESULT,
            "نتائج البناء السحابي",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "تنبيهات فورية عند اكتمال أو فشل بناء APK"
            enableVibration(true)
            setSound(
                RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION),
                Notification.AUDIO_ATTRIBUTES_DEFAULT
            )
        }

        manager.createNotificationChannel(progressChannel)
        manager.createNotificationChannel(resultChannel)
    }

    private fun buildProgressNotification(
        title: String,
        text: String,
        progress: Int,
        indeterminate: Boolean
    ): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val cancelIntent = Intent(this, BuildForegroundService::class.java).apply {
            action = ACTION_CANCEL_BUILD
        }
        val cancelPendingIntent = PendingIntent.getService(
            this,
            1,
            cancelIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_PROGRESS)
            .setSmallIcon(R.drawable.ic_cloud_upload)
            .setContentTitle("Zip2APK • $title")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setProgress(100, progress.coerceIn(0, 100), indeterminate)
            .setContentIntent(contentPendingIntent)
            .addAction(
                R.drawable.ic_close_error,
                getString(R.string.btn_cancel_build),
                cancelPendingIntent
            )
            .build()
    }

    private fun updateProgressNotification(projectName: String, text: String, progress: Int) {
        if (!canPostNotifications()) return
        val notif = buildProgressNotification(projectName, text, progress, indeterminate = false)
        try {
            NotificationManagerCompat.from(this).notify(PROGRESS_NOTIF_ID, notif)
        } catch (_: SecurityException) {
            // Permission may have been revoked while running
        }
    }

    private fun postResultNotification(projectName: String, success: Boolean, reason: String) {
        if (!canPostNotifications()) return
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            this,
            2,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title = if (success) {
            "اكتمل بناء $projectName — جاهز للتثبيت"
        } else {
            "فشل بناء $projectName"
        }
        val body = if (success) {
            "اضغط لفتح التطبيق وتثبيت ملف APK"
        } else {
            reason
        }

        val notif = NotificationCompat.Builder(this, CHANNEL_RESULT)
            .setSmallIcon(if (success) R.drawable.ic_check else R.drawable.ic_close_error)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setContentIntent(contentPendingIntent)
            .build()

        try {
            NotificationManagerCompat.from(this).notify(RESULT_NOTIF_ID, notif)
        } catch (_: SecurityException) {
            // Do not crash if user denied POST_NOTIFICATIONS
        }
    }

    private fun canPostNotifications(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return false
        }
        return NotificationManagerCompat.from(this).areNotificationsEnabled()
    }

    private fun isNetworkAvailable(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        const val ACTION_START_BUILD = "com.example.action.START_BUILD"
        const val ACTION_CANCEL_BUILD = "com.example.action.CANCEL_BUILD"
        const val EXTRA_WEB_APP_NAME = "extra_web_app_name"
        const val EXTRA_WEB_PACKAGE_NAME = "extra_web_package_name"

        const val CHANNEL_PROGRESS = "zip2apk_build_progress"
        const val CHANNEL_RESULT = "zip2apk_build_result"
        const val PROGRESS_NOTIF_ID = 4101
        const val RESULT_NOTIF_ID = 4102

        fun startBuild(context: Context, webAppName: String, webPackageName: String) {
            val intent = Intent(context, BuildForegroundService::class.java).apply {
                action = ACTION_START_BUILD
                putExtra(EXTRA_WEB_APP_NAME, webAppName)
                putExtra(EXTRA_WEB_PACKAGE_NAME, webPackageName)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun cancelBuild(context: Context) {
            val intent = Intent(context, BuildForegroundService::class.java).apply {
                action = ACTION_CANCEL_BUILD
            }
            context.startService(intent)
        }
    }
}

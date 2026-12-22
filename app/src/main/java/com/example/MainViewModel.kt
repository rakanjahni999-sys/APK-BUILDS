package com.example

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.github.GitHubBuildEngine
import com.example.github.RepoInfo
import com.example.model.BuildStepState
import com.example.model.BuildUiState
import com.example.model.GitHubSettings
import com.example.model.ProjectType
import com.example.model.StepStatus
import com.example.service.BuildForegroundService
import com.example.state.BuildSessionManager
import com.example.zip.ZipProcessor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val buildEngine = GitHubBuildEngine()

    init {
        BuildSessionManager.ensureInitialized(application)
    }

    val uiState: StateFlow<BuildUiState> = BuildSessionManager.uiState

    fun saveSettings(settings: GitHubSettings) {
        BuildSessionManager.saveSettings(getApplication(), settings)
    }

    suspend fun testConnection(settings: GitHubSettings): Result<RepoInfo> {
        return try {
            if (!isNetworkAvailable()) {
                return Result.failure(
                    IllegalStateException(getApplication<Application>().getString(R.string.msg_no_network))
                )
            }
            val clean = settings.sanitized()
            if (settings.hasInvalidTokenChars() || clean.hasInvalidTokenChars()) {
                return Result.failure(
                    IllegalStateException(
                        "رمز GitHub PAT يحتوي على أحرف غير صالحة أو غير ASCII. تأكد من لصق الرمز الإنجليزي فقط بدون فراغات."
                    )
                )
            }
            val info = buildEngine.verifyRepository(clean)
            Result.success(info)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun updateWebConfig(appName: String, packageName: String) {
        BuildSessionManager.updateWebConfigInMemory(appName, packageName)
    }

    fun clearLogs() {
        BuildSessionManager.clearLogs()
    }

    fun inspectZipUri(uri: Uri) {
        if (uiState.value.isBuilding) return

        val app = getApplication<Application>()
        BuildSessionManager.updateState {
            it.copy(
                selectedZip = null,
                apkResult = null,
                apkResults = emptyList(),
                githubRunUrl = null,
                overallProgress = 8,
                step1 = BuildStepState(StepStatus.ACTIVE, app.getString(R.string.step_1_running)),
                step2 = BuildStepState(StepStatus.PENDING, app.getString(R.string.step_pending)),
                step3 = BuildStepState(StepStatus.PENDING, app.getString(R.string.step_pending)),
                step4 = BuildStepState(StepStatus.PENDING, app.getString(R.string.step_pending)),
                step5 = BuildStepState(StepStatus.PENDING, app.getString(R.string.step_pending))
            )
        }

        viewModelScope.launch {
            try {
                BuildSessionManager.appendLog("Inspecting selected ZIP archive…")
                val inspection = withContext(Dispatchers.IO) {
                    ZipProcessor.inspectAndExtract(app, uri)
                }

                val typeLabel = when (inspection.projectType) {
                    ProjectType.ANDROID_GRADLE -> "Android Gradle"
                    ProjectType.WEB_HTML -> "Web HTML/CSS/JS"
                    ProjectType.UNKNOWN -> "Unknown"
                }
                BuildSessionManager.appendLog(
                    "Detected: $typeLabel | ${inspection.fileCount} files | ${ZipProcessor.formatBytes(inspection.totalSizeBytes)}"
                )
                if (inspection.rootPrefix.isNotEmpty()) {
                    BuildSessionManager.appendLog("Stripped root folder: ${inspection.rootPrefix}")
                }

                if (inspection.projectType == ProjectType.UNKNOWN) {
                    val errMsg = "لم يتم العثور على settings.gradle / build.gradle أو index.html"
                    BuildSessionManager.appendLog("ERROR: $errMsg")
                    BuildSessionManager.updateState {
                        it.copy(
                            selectedZip = inspection,
                            overallProgress = 0,
                            step1 = BuildStepState(StepStatus.ERROR, errMsg)
                        )
                    }
                    return@launch
                }

                val currentState = uiState.value
                val finalAppName = if (currentState.webAppName.isBlank()) {
                    inspection.suggestedAppName
                } else {
                    currentState.webAppName
                }
                val finalPkgName = if (currentState.webPackageName.isBlank()) {
                    inspection.suggestedPackageName
                } else {
                    currentState.webPackageName
                }

                val step1Detail = buildString {
                    append(typeLabel)
                    append(" • ")
                    append(inspection.fileCount)
                    append(" ملف")
                    if (inspection.projectType == ProjectType.ANDROID_GRADLE && !inspection.hasExistingWorkflow) {
                        append(" • حقن workflow تلقائي")
                    } else if (inspection.hasExistingWorkflow) {
                        append(" • فحص/تحديث workflow تلقائياً")
                    }
                }

                BuildSessionManager.updateState {
                    it.copy(
                        selectedZip = inspection,
                        webAppName = finalAppName,
                        webPackageName = finalPkgName,
                        overallProgress = 20,
                        step1 = BuildStepState(StepStatus.DONE, step1Detail)
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val msg = e.message ?: "خطأ غير متوقع أثناء فحص ملف ZIP"
                BuildSessionManager.appendLog("ERROR: $msg")
                BuildSessionManager.updateState {
                    it.copy(
                        overallProgress = 0,
                        step1 = BuildStepState(StepStatus.ERROR, msg)
                    )
                }
            }
        }
    }

    fun startCloudBuild(webAppName: String, webPackageName: String) {
        val state = uiState.value
        val app = getApplication<Application>()
        val inspection = state.selectedZip ?: run {
            BuildSessionManager.appendLog("ERROR: ${app.getString(R.string.msg_zip_not_selected)}")
            return
        }
        val cleanSettings = state.settings.sanitized()
        if (!cleanSettings.isConfigured) {
            BuildSessionManager.appendLog("ERROR: ${app.getString(R.string.settings_incomplete)}")
            return
        }
        if (state.settings.hasInvalidTokenChars() || cleanSettings.hasInvalidTokenChars()) {
            val msg = "رمز GitHub PAT يحتوي على أحرف غير صالحة أو غير ASCII."
            BuildSessionManager.appendLog("ERROR: $msg")
            BuildSessionManager.markStepFailed(2, msg)
            return
        }
        if (inspection.projectType == ProjectType.WEB_HTML) {
            BuildSessionManager.saveWebConfig(app, webAppName, webPackageName)
        }
        BuildSessionManager.saveSettings(app, cleanSettings)
        BuildForegroundService.startBuild(app, webAppName, webPackageName)
    }

    fun cancelBuild() {
        BuildForegroundService.cancelBuild(getApplication())
    }

    private fun isNetworkAvailable(): Boolean {
        val cm = getApplication<Application>().getSystemService(Context.CONNECTIVITY_SERVICE)
            as? ConnectivityManager ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }
}

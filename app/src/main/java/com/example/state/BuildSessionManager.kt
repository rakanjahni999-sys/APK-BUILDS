package com.example.state

import android.content.Context
import com.example.R
import com.example.data.SettingsRepository
import com.example.model.BuildStepState
import com.example.model.BuildUiState
import com.example.model.GitHubSettings
import com.example.model.StepStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object BuildSessionManager {

    private var initialized = false
    private lateinit var settingsRepository: SettingsRepository

    private val _uiState = MutableStateFlow(BuildUiState())
    val uiState: StateFlow<BuildUiState> = _uiState.asStateFlow()

    @Synchronized
    fun ensureInitialized(context: Context) {
        if (initialized) return
        val appContext = context.applicationContext
        settingsRepository = SettingsRepository(appContext)
        _uiState.value = BuildUiState(
            settings = settingsRepository.loadSettings(),
            webAppName = settingsRepository.loadLastAppName(),
            webPackageName = settingsRepository.loadLastPackageName(),
            step1 = BuildStepState(StepStatus.PENDING, appContext.getString(R.string.step_1_idle)),
            step2 = BuildStepState(StepStatus.PENDING, appContext.getString(R.string.step_pending)),
            step3 = BuildStepState(StepStatus.PENDING, appContext.getString(R.string.step_pending)),
            step4 = BuildStepState(StepStatus.PENDING, appContext.getString(R.string.step_pending)),
            step5 = BuildStepState(StepStatus.PENDING, appContext.getString(R.string.step_pending))
        )
        initialized = true
    }

    fun updateState(transform: (BuildUiState) -> BuildUiState) {
        _uiState.update(transform)
    }

    fun saveSettings(context: Context, settings: GitHubSettings) {
        ensureInitialized(context)
        val clean = settings.sanitized()
        settingsRepository.saveSettings(clean)
        _uiState.update { it.copy(settings = clean) }
        appendLog("Settings saved for ${clean.fullRepo}")
    }

    fun saveWebConfig(context: Context, appName: String, packageName: String) {
        ensureInitialized(context)
        settingsRepository.saveWebConfig(appName, packageName)
        _uiState.update {
            it.copy(webAppName = appName.trim(), webPackageName = packageName.trim())
        }
    }

    fun updateWebConfigInMemory(appName: String, packageName: String) {
        _uiState.update {
            it.copy(webAppName = appName, webPackageName = packageName)
        }
    }

    fun clearLogs() {
        _uiState.update { it.copy(logs = emptyList()) }
    }

    fun appendLog(message: String) {
        val time = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val line = "[$time] $message"
        _uiState.update { state ->
            val updated = (state.logs + line).takeLast(220)
            state.copy(logs = updated)
        }
    }

    fun markStepFailed(stepIndex: Int, message: String) {
        val err = BuildStepState(StepStatus.ERROR, message)
        _uiState.update { current ->
            val updated = when (stepIndex) {
                1 -> current.copy(step1 = err)
                2 -> current.copy(step2 = err)
                3 -> current.copy(step3 = err)
                4 -> current.copy(step4 = err)
                else -> current.copy(step5 = err)
            }
            updated.copy(isBuilding = false)
        }
    }
}

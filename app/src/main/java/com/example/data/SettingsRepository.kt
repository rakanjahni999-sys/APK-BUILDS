package com.example.data

import android.content.Context
import com.example.model.GitHubSettings

class SettingsRepository(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun loadSettings(): GitHubSettings = GitHubSettings(
        token = prefs.getString(KEY_PAT, "").orEmpty(),
        username = prefs.getString(KEY_USERNAME, "").orEmpty(),
        repoName = prefs.getString(KEY_REPO, "").orEmpty()
    ).sanitized()

    fun saveSettings(settings: GitHubSettings) {
        val clean = settings.sanitized()
        prefs.edit()
            .putString(KEY_PAT, clean.token)
            .putString(KEY_USERNAME, clean.username)
            .putString(KEY_REPO, clean.repoName)
            .apply()
    }

    fun loadLastAppName(): String = prefs.getString(KEY_LAST_APP_NAME, "").orEmpty()

    fun loadLastPackageName(): String = prefs.getString(KEY_LAST_PACKAGE_NAME, "").orEmpty()

    fun saveWebConfig(appName: String, packageName: String) {
        prefs.edit()
            .putString(KEY_LAST_APP_NAME, appName.trim())
            .putString(KEY_LAST_PACKAGE_NAME, packageName.trim())
            .apply()
    }

    companion object {
        const val PREFS_NAME = "zip2apk_prefs"
        private const val KEY_PAT = "github_pat"
        private const val KEY_USERNAME = "github_username"
        private const val KEY_REPO = "github_repo"
        private const val KEY_LAST_APP_NAME = "last_web_app_name"
        private const val KEY_LAST_PACKAGE_NAME = "last_web_package_name"
    }
}

package com.pslive.phone

import android.content.Context

class Prefs(context: Context) {
    private val sp = context.applicationContext.getSharedPreferences("pslive_phone_prefs", Context.MODE_PRIVATE)

    init {
        val savedModel = (sp.getString(KEY_GEMINI_MODEL, "") ?: "").trim()
        if (savedModel.isBlank() || savedModel.lowercase().startsWith("gemini-2.5-")) {
            sp.edit().putString(KEY_GEMINI_MODEL, DEFAULT_GEMINI_MODEL).apply()
        }
    }

    var tvHost: String
        get() = sp.getString(KEY_HOST, "") ?: ""
        set(value) = sp.edit().putString(KEY_HOST, value.trim()).apply()

    var tvPort: Int
        get() = sp.getInt(KEY_PORT, DEFAULT_PORT)
        set(value) = sp.edit().putInt(KEY_PORT, value.coerceIn(1024, 65535)).apply()

    var translationMode: TranslationMode
        get() = TranslationMode.fromCode(sp.getString(KEY_MODE, TranslationMode.ML_KIT.code))
        set(value) = sp.edit().putString(KEY_MODE, value.code).apply()

    var translationScope: TranslationScope
        get() = TranslationScope.fromCode(sp.getString(KEY_TRANSLATION_SCOPE, TranslationScope.SMART.code))
        set(value) = sp.edit().putString(KEY_TRANSLATION_SCOPE, value.code).apply()

    var geminiApiKey: String
        get() = sp.getString(KEY_GEMINI_KEY, "") ?: ""
        set(value) = sp.edit().putString(KEY_GEMINI_KEY, value.trim()).apply()

    var geminiModel: String
        get() {
            val saved = (sp.getString(KEY_GEMINI_MODEL, DEFAULT_GEMINI_MODEL) ?: DEFAULT_GEMINI_MODEL).trim()
            return if (saved.isBlank() || saved.lowercase().startsWith("gemini-2.5-")) {
                DEFAULT_GEMINI_MODEL
            } else {
                saved
            }
        }
        set(value) {
            val trimmed = value.trim()
            val normalized = if (trimmed.isBlank() || trimmed.lowercase().startsWith("gemini-2.5-")) {
                DEFAULT_GEMINI_MODEL
            } else {
                trimmed
            }
            sp.edit().putString(KEY_GEMINI_MODEL, normalized).apply()
        }

    var fetchedGeminiModelsJson: String
        get() = sp.getString(KEY_FETCHED_GEMINI_MODELS, "") ?: ""
        set(value) = sp.edit().putString(KEY_FETCHED_GEMINI_MODELS, value).apply()

    var fallbackToLocal: Boolean
        get() = sp.getBoolean(KEY_FALLBACK_LOCAL, true)
        set(value) = sp.edit().putBoolean(KEY_FALLBACK_LOCAL, value).apply()

    var targetFps: Float
        get() = sp.getFloat(KEY_FPS, 2.5f).coerceIn(1.5f, 3.0f)
        set(value) = sp.edit().putFloat(KEY_FPS, value.coerceIn(1.5f, 3.0f)).apply()

    var autoDetectViewport: Boolean
        get() = sp.getBoolean(KEY_AUTO_VIEWPORT, true)
        set(value) = sp.edit().putBoolean(KEY_AUTO_VIEWPORT, value).apply()

    var calibrationOffsetX: Float
        get() = sp.getFloat(KEY_OFFSET_X, 0f).coerceIn(-MAX_OFFSET, MAX_OFFSET)
        set(value) = sp.edit().putFloat(KEY_OFFSET_X, value.coerceIn(-MAX_OFFSET, MAX_OFFSET)).apply()

    var calibrationOffsetY: Float
        get() = sp.getFloat(KEY_OFFSET_Y, 0f).coerceIn(-MAX_OFFSET, MAX_OFFSET)
        set(value) = sp.edit().putFloat(KEY_OFFSET_Y, value.coerceIn(-MAX_OFFSET, MAX_OFFSET)).apply()

    var customDictName: String
        get() = sp.getString(KEY_CUSTOM_DICT_NAME, "") ?: ""
        set(value) = sp.edit().putString(KEY_CUSTOM_DICT_NAME, value).apply()

    var customDictCount: Int
        get() = sp.getInt(KEY_CUSTOM_DICT_COUNT, 0)
        set(value) = sp.edit().putInt(KEY_CUSTOM_DICT_COUNT, value.coerceAtLeast(0)).apply()

    var customDictEnabled: Boolean
        get() = sp.getBoolean(KEY_CUSTOM_DICT_ENABLED, true)
        set(value) = sp.edit().putBoolean(KEY_CUSTOM_DICT_ENABLED, value).apply()

    var bgOpacity: Int
        get() = sp.getInt(KEY_BG_OPACITY, 100).coerceIn(0, 100)
        set(value) = sp.edit().putInt(KEY_BG_OPACITY, value.coerceIn(0, 100)).apply()

    var activeGameName: String
        get() = (sp.getString(KEY_ACTIVE_GAME_NAME, "") ?: "").trim()
        set(value) = sp.edit().putString(KEY_ACTIVE_GAME_NAME, value.trim()).apply()

    var autoLearnEnabled: Boolean
        get() = sp.getBoolean(KEY_AUTO_LEARN_ENABLED, true)
        set(value) = sp.edit().putBoolean(KEY_AUTO_LEARN_ENABLED, value).apply()

    var typewriterWaitEnabled: Boolean
        get() = sp.getBoolean(KEY_TYPEWRITER_WAIT, true)
        set(value) = sp.edit().putBoolean(KEY_TYPEWRITER_WAIT, value).apply()

    var psIconsEnabled: Boolean
        get() = sp.getBoolean(KEY_PS_ICONS_ENABLED, true)
        set(value) = sp.edit().putBoolean(KEY_PS_ICONS_ENABLED, value).apply()

    var selectedRemotePlayApp: RemotePlayApp
        get() = RemotePlayApp.fromCode(sp.getString(KEY_REMOTE_PLAY_APP, RemotePlayApp.MOMIJI.code))
        set(value) = sp.edit().putString(KEY_REMOTE_PLAY_APP, value.code).apply()

    var autoLaunchRemotePlay: Boolean
        get() = sp.getBoolean(KEY_AUTO_LAUNCH_REMOTE_PLAY, true)
        set(value) = sp.edit().putBoolean(KEY_AUTO_LAUNCH_REMOTE_PLAY, value).apply()

    var autoConnectRemotePlay: Boolean
        get() = sp.getBoolean(KEY_AUTO_CONNECT_REMOTE_PLAY, true)
        set(value) = sp.edit().putBoolean(KEY_AUTO_CONNECT_REMOTE_PLAY, value).apply()

    var floatingButtonEnabled: Boolean
        get() = sp.getBoolean(KEY_FLOATING_BUTTON_ENABLED, true)
        set(value) = sp.edit().putBoolean(KEY_FLOATING_BUTTON_ENABLED, value).apply()

    var floatingX: Int
        get() = sp.getInt(KEY_FLOATING_X, -1)
        set(value) = sp.edit().putInt(KEY_FLOATING_X, value).apply()

    var floatingY: Int
        get() = sp.getInt(KEY_FLOATING_Y, -1)
        set(value) = sp.edit().putInt(KEY_FLOATING_Y, value).apply()

    var recentGamesJson: String
        get() = sp.getString(KEY_RECENT_GAMES_JSON, "[]") ?: "[]"
        set(value) = sp.edit().putString(KEY_RECENT_GAMES_JSON, value).apply()

    fun getRecentGames(): List<String> {
        val raw = recentGamesJson
        if (raw.isBlank()) return emptyList()
        return try {
            val arr = org.json.JSONArray(raw)
            val list = ArrayList<String>(arr.length())
            for (i in 0 until arr.length()) {
                val item = arr.optString(i, "").trim()
                if (item.isNotEmpty() && list.none { it.equals(item, ignoreCase = true) }) {
                    list.add(item)
                }
            }
            list
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun addRecentGame(name: String) {
        val clean = name.trim()
        if (clean.isEmpty()) return
        val updated = mutableListOf(clean)
        for (existing in getRecentGames()) {
            if (!existing.equals(clean, ignoreCase = true)) {
                updated.add(existing)
            }
            if (updated.size >= MAX_RECENT_GAMES) break
        }
        val arr = org.json.JSONArray()
        updated.forEach { arr.put(it) }
        recentGamesJson = arr.toString()
    }

    companion object {
        const val DEFAULT_PORT = 8765
        const val DEFAULT_GEMINI_MODEL = "gemini-3.5-flash-lite"
        const val CUSTOM_MODEL_SENTINEL = "__custom__"
        const val MAX_OFFSET = 0.15f
        private const val MAX_RECENT_GAMES = 12

        val BUILTIN_GEMINI_MODELS: List<GeminiModelOption> = listOf(
            GeminiModelOption(
                id = "gemini-3.5-flash-lite",
                label = "Gemini 3.5 Flash-Lite (الافتراضي والأسرع — موصى به)"
            ),
            GeminiModelOption(
                id = "gemini-3.5-flash",
                label = "Gemini 3.5 Flash (متوازن ودقيق)"
            ),
            GeminiModelOption(
                id = "gemini-3.8-flash",
                label = "Gemini 3.8 Flash (الأذكى والأحدث)"
            )
        )

        private const val KEY_HOST = "tv_host"
        private const val KEY_PORT = "tv_port"
        private const val KEY_MODE = "translation_mode"
        private const val KEY_TRANSLATION_SCOPE = "translation_scope"
        private const val KEY_GEMINI_KEY = "gemini_api_key"
        private const val KEY_GEMINI_MODEL = "gemini_model"
        private const val KEY_FETCHED_GEMINI_MODELS = "fetched_gemini_models_json"
        private const val KEY_FALLBACK_LOCAL = "fallback_local"
        private const val KEY_FPS = "target_fps"
        private const val KEY_AUTO_VIEWPORT = "auto_detect_viewport"
        private const val KEY_OFFSET_X = "calibration_offset_x"
        private const val KEY_OFFSET_Y = "calibration_offset_y"
        private const val KEY_CUSTOM_DICT_NAME = "custom_dict_name"
        private const val KEY_CUSTOM_DICT_COUNT = "custom_dict_count"
        private const val KEY_CUSTOM_DICT_ENABLED = "custom_dict_enabled"
        private const val KEY_BG_OPACITY = "bg_opacity"
        private const val KEY_ACTIVE_GAME_NAME = "active_game_name"
        private const val KEY_AUTO_LEARN_ENABLED = "auto_learn_enabled"
        private const val KEY_TYPEWRITER_WAIT = "typewriter_wait_enabled"
        private const val KEY_PS_ICONS_ENABLED = "ps_icons_enabled"
        private const val KEY_REMOTE_PLAY_APP = "selected_remote_play_app"
        private const val KEY_AUTO_LAUNCH_REMOTE_PLAY = "auto_launch_remote_play"
        private const val KEY_AUTO_CONNECT_REMOTE_PLAY = "auto_connect_remote_play"
        private const val KEY_FLOATING_BUTTON_ENABLED = "floating_button_enabled"
        private const val KEY_FLOATING_X = "floating_x"
        private const val KEY_FLOATING_Y = "floating_y"
        private const val KEY_RECENT_GAMES_JSON = "recent_games_json"
    }
}

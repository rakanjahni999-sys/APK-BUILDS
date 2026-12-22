package com.pslive.phone

import android.content.Context

class Prefs(context: Context) {
    private val sp = context.applicationContext.getSharedPreferences("pslive_phone_prefs", Context.MODE_PRIVATE)

    var tvHost: String
        get() = sp.getString(KEY_HOST, "") ?: ""
        set(value) = sp.edit().putString(KEY_HOST, value.trim()).apply()

    var tvPort: Int
        get() = sp.getInt(KEY_PORT, DEFAULT_PORT)
        set(value) = sp.edit().putInt(KEY_PORT, value.coerceIn(1024, 65535)).apply()

    var translationMode: TranslationMode
        get() = TranslationMode.fromCode(sp.getString(KEY_MODE, TranslationMode.ML_KIT.code))
        set(value) = sp.edit().putString(KEY_MODE, value.code).apply()

    var geminiApiKey: String
        get() = sp.getString(KEY_GEMINI_KEY, "") ?: ""
        set(value) = sp.edit().putString(KEY_GEMINI_KEY, value.trim()).apply()

    var geminiModel: String
        get() = (sp.getString(KEY_GEMINI_MODEL, DEFAULT_GEMINI_MODEL) ?: DEFAULT_GEMINI_MODEL)
            .ifBlank { DEFAULT_GEMINI_MODEL }
        set(value) = sp.edit().putString(KEY_GEMINI_MODEL, value.trim().ifBlank { DEFAULT_GEMINI_MODEL }).apply()

    var fallbackToLocal: Boolean
        get() = sp.getBoolean(KEY_FALLBACK_LOCAL, true)
        set(value) = sp.edit().putBoolean(KEY_FALLBACK_LOCAL, value).apply()

    var targetFps: Float
        get() = sp.getFloat(KEY_FPS, 2.5f).coerceIn(1.5f, 3.0f)
        set(value) = sp.edit().putFloat(KEY_FPS, value.coerceIn(1.5f, 3.0f)).apply()

    companion object {
        const val DEFAULT_PORT = 8765
        const val DEFAULT_GEMINI_MODEL = "gemini-2.5-flash"

        private const val KEY_HOST = "tv_host"
        private const val KEY_PORT = "tv_port"
        private const val KEY_MODE = "translation_mode"
        private const val KEY_GEMINI_KEY = "gemini_api_key"
        private const val KEY_GEMINI_MODEL = "gemini_model"
        private const val KEY_FALLBACK_LOCAL = "fallback_local"
        private const val KEY_FPS = "target_fps"
    }
}

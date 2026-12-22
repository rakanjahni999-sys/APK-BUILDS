package com.pslive.phone

import android.util.LruCache
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

class TranslatorEngine(private val prefs: Prefs) {

    private val cache = LruCache<String, String>(350)
    private val mlMutex = Mutex()
    private var mlTranslator: Translator? = null
    private var mlReady = false

    private fun getOrCreateMlTranslator(): Translator {
        val existing = mlTranslator
        if (existing != null) return existing
        val options = TranslatorOptions.Builder()
            .setSourceLanguage(TranslateLanguage.ENGLISH)
            .setTargetLanguage(TranslateLanguage.ARABIC)
            .build()
        return Translation.getClient(options).also { mlTranslator = it }
    }

    suspend fun ensureLocalModelReady(): Result<Unit> = withContext(Dispatchers.IO) {
        mlMutex.withLock {
            try {
                AppState.setStage(
                    DiagnosticStage.TRANSLATION,
                    StageLevel.WORKING,
                    "جارٍ تجهيز/تنزيل نموذج الترجمة المحلي (EN→AR)..."
                )
                val translator = getOrCreateMlTranslator()
                val conditions = DownloadConditions.Builder().build()
                translator.downloadModelIfNeeded(conditions).await()
                mlReady = true
                AppState.setMlModelReady(true)
                AppState.setStage(
                    DiagnosticStage.TRANSLATION,
                    StageLevel.OK,
                    "نموذج الترجمة المحلي جاهز للعمل بدون إنترنت"
                )
                Result.success(Unit)
            } catch (e: Exception) {
                mlReady = false
                AppState.setMlModelReady(false)
                AppState.setStage(
                    DiagnosticStage.TRANSLATION,
                    StageLevel.ERROR,
                    "فشل تنزيل نموذج ML Kit المحلي: ${e.message ?: "تحقق من الإنترنت لأول مرة"}"
                )
                Result.failure(e)
            }
        }
    }

    suspend fun translateBatch(
        texts: List<String>
    ): Pair<List<String>, Int> = withContext(Dispatchers.IO) {
        if (texts.isEmpty()) return@withContext emptyList<String>() to 0

        val mode = prefs.translationMode
        val modePrefix = if (mode == TranslationMode.GEMINI && prefs.geminiApiKey.isNotBlank()) "gm:" else "ml:"

        val results = MutableList(texts.size) { "" }
        val pendingIndices = mutableListOf<Int>()
        val pendingTexts = mutableListOf<String>()
        var cacheHits = 0

        for (i in texts.indices) {
            val clean = texts[i].trim()
            val key = modePrefix + clean.lowercase().replace(Regex("\\s+"), " ")
            val cached = cache.get(key)
            if (cached != null) {
                results[i] = cached
                cacheHits++
            } else {
                pendingIndices.add(i)
                pendingTexts.add(clean)
            }
        }

        if (pendingTexts.isEmpty()) {
            return@withContext results to cacheHits
        }

        val translatedPending = if (mode == TranslationMode.GEMINI && prefs.geminiApiKey.isNotBlank()) {
            val geminiResult = translateWithGemini(pendingTexts, prefs.geminiApiKey, prefs.geminiModel)
            if (geminiResult.isSuccess) {
                geminiResult.getOrThrow()
            } else {
                val errMsg = geminiResult.exceptionOrNull()?.message ?: "خطأ في Gemini API"
                if (prefs.fallbackToLocal) {
                    AppState.setStage(
                        DiagnosticStage.TRANSLATION,
                        StageLevel.WARNING,
                        "تعثر Gemini ($errMsg) — التبديل التلقائي إلى ML Kit المحلي"
                    )
                    translateWithMlKit(pendingTexts)
                } else {
                    AppState.setStage(
                        DiagnosticStage.TRANSLATION,
                        StageLevel.ERROR,
                        "فشل Gemini API: $errMsg"
                    )
                    pendingTexts
                }
            }
        } else {
            if (mode == TranslationMode.GEMINI && prefs.geminiApiKey.isBlank()) {
                AppState.setStage(
                    DiagnosticStage.TRANSLATION,
                    StageLevel.WARNING,
                    "لم يُدخل مفتاح Gemini — يتم استخدام ML Kit المحلي تلقائياً"
                )
            }
            translateWithMlKit(pendingTexts)
        }

        for (k in pendingIndices.indices) {
            val originalIndex = pendingIndices[k]
            val src = pendingTexts[k]
            val ar = translatedPending.getOrElse(k) { src }.trim().ifEmpty { src }
            results[originalIndex] = ar
            if (ar != src || !src.any { it in 'A'..'Z' || it in 'a'..'z' }) {
                val key = modePrefix + src.lowercase().replace(Regex("\\s+"), " ")
                cache.put(key, ar)
            }
        }

        results to cacheHits
    }

    private suspend fun translateWithMlKit(texts: List<String>): List<String> {
        if (!mlReady) {
            val ready = ensureLocalModelReady()
            if (ready.isFailure) return texts
        }
        return mlMutex.withLock {
            val translator = getOrCreateMlTranslator()
            val out = ArrayList<String>(texts.size)
            try {
                for (t in texts) {
                    val ar = translator.translate(t).await()
                    out.add(ar.trim().ifEmpty { t })
                }
                AppState.setStage(
                    DiagnosticStage.TRANSLATION,
                    StageLevel.OK,
                    "ترجمة محلية سريعة (${texts.size} نص) — ML Kit"
                )
            } catch (e: Exception) {
                AppState.setStage(
                    DiagnosticStage.TRANSLATION,
                    StageLevel.ERROR,
                    "خطأ في الترجمة المحلية: ${e.message ?: "غير معروف"}"
                )
                return@withLock texts
            }
            out
        }
    }

    private fun translateWithGemini(
        texts: List<String>,
        apiKey: String,
        model: String
    ): Result<List<String>> {
        var connection: HttpURLConnection? = null
        return try {
            val safeModel = model.trim().ifBlank { Prefs.DEFAULT_GEMINI_MODEL }
            val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$safeModel:generateContent")
            connection = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 5000
                readTimeout = 8000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("x-goog-api-key", apiKey)
            }

            val inputArray = JSONArray()
            texts.forEachIndexed { idx, s ->
                inputArray.put(JSONObject().put("i", idx).put("t", s))
            }

            val systemPrompt = "أنت مترجم ألعاب فيديو محترف من الإنجليزية إلى العربية الفصحى السلسة والطبيعية المناسبة لسياق اللعب والحوارات والقوائم. " +
                "أعد النتيجة كمصفوفة JSON فقط بنفس الترتيب والطول، بحيث يحتوي كل عنصر على نص عربي قصير وواضح بدون أي شرح أو أقواس إضافية أو تنسيق Markdown."

            val body = JSONObject().apply {
                put(
                    "systemInstruction",
                    JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt)))
                )
                put(
                    "contents",
                    JSONArray().put(
                        JSONObject()
                            .put("role", "user")
                            .put(
                                "parts",
                                JSONArray().put(
                                    JSONObject().put("text", "ترجم هذه النصوص وأعد JSON Array من السلاسل النصية فقط:\n$inputArray")
                                )
                            )
                    )
                )
                put(
                    "generationConfig",
                    JSONObject()
                        .put("temperature", 0.2)
                        .put("maxOutputTokens", 1024)
                )
            }

            OutputStreamWriter(connection.outputStream, Charsets.UTF_8).use { writer ->
                writer.write(body.toString())
                writer.flush()
            }

            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val rawResponse = BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() }

            if (code !in 200..299) {
                val apiMessage = try {
                    JSONObject(rawResponse).optJSONObject("error")?.optString("message")
                } catch (_: Exception) {
                    null
                }
                return Result.failure(IllegalStateException("HTTP $code ${apiMessage ?: ""}".trim()))
            }

            val root = JSONObject(rawResponse)
            val text = root.optJSONArray("candidates")
                ?.optJSONObject(0)
                ?.optJSONObject("content")
                ?.optJSONArray("parts")
                ?.optJSONObject(0)
                ?.optString("text")
                ?.trim()
                ?: return Result.failure(IllegalStateException("رد فارغ من Gemini"))

            val cleaned = text
                .removePrefix("```json")
                .removePrefix("```")
                .removeSuffix("```")
                .trim()

            val parsed = parseGeminiArray(cleaned, texts.size)
            if (parsed.size != texts.size) {
                return Result.failure(IllegalStateException("تنسيق الرد لا يطابق عدد النصوص"))
            }

            AppState.setStage(
                DiagnosticStage.TRANSLATION,
                StageLevel.OK,
                "ترجمة سياقية عبر Gemini ($safeModel)"
            )
            Result.success(parsed)
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            connection?.disconnect()
        }
    }

    private fun parseGeminiArray(cleaned: String, expectedSize: Int): List<String> {
        val start = cleaned.indexOf('[')
        val end = cleaned.lastIndexOf(']')
        if (start >= 0 && end > start) {
            val arr = JSONArray(cleaned.substring(start, end + 1))
            val out = ArrayList<String>(arr.length())
            for (i in 0 until arr.length()) {
                val item = arr.opt(i)
                when (item) {
                    is JSONObject -> out.add(item.optString("ar", item.optString("t", item.toString())))
                    else -> out.add(item?.toString() ?: "")
                }
            }
            return out
        }
        if (expectedSize == 1 && cleaned.isNotBlank()) {
            return listOf(cleaned)
        }
        return emptyList()
    }

    fun clearCache() {
        cache.evictAll()
    }

    fun close() {
        try {
            mlTranslator?.close()
        } catch (_: Exception) {
        }
        mlTranslator = null
        mlReady = false
    }
}

package com.pslive.phone

import android.content.Context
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
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder

class TranslatorEngine(
    context: Context,
    private val prefs: Prefs
) {
    private data class GeminiCallFailure(
        val httpCode: Int?,
        val isTimeout: Boolean,
        override val message: String
    ) : Exception(message)

    private data class CachedTranslation(
        val ar: String,
        val sourceLabel: String
    )

    private val customDictionary = CustomDictionary.getInstance(context.applicationContext, prefs)
    val gameMemory = GameMemoryManager.getInstance(context.applicationContext, prefs)
    private val cache = LruCache<String, CachedTranslation>(400)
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

    /**
     * Exact v3.2 translation lookup priority:
     * 1. Imported Custom Game Translation File (exact + fuzzy >= 78%) -> "ملف الترجمة (فوري)"
     * 2. GameMemoryManager Active Game Dictionary -> "ذاكرة اللعبة (فوري)"
     * 3. GameMemoryManager Global Frequent Games Dictionary -> "التعلّم التلقائي (فوري)"
     * 4. Expanded Built-in Game UI Glossary -> "القاموس المدمج (فوري)"
     * 5. Live Translation Engine (Gemini AI with activeGameName context, or ML Kit + prefix shortcut)
     * 6. Post-translation Latin sanitizer + auto-save into GameMemoryManager
     */
    suspend fun translateBatch(
        texts: List<String>
    ): Pair<List<String>, Int> = withContext(Dispatchers.IO) {
        if (texts.isEmpty()) return@withContext emptyList<String>() to 0

        val mode = prefs.translationMode
        val apiKey = prefs.geminiApiKey.trim()
        val hasGeminiKey = apiKey.isNotBlank()
        val isAiMode = mode == TranslationMode.GEMINI && hasGeminiKey
        val modePrefix = if (isAiMode) "gm:" else "ml:"
        val gameSlug = gameMemory.currentGameSlug()

        val results = MutableList(texts.size) { "" }
        val pendingIndices = mutableListOf<Int>()
        val pendingTexts = mutableListOf<String>()
        var cacheHits = 0
        var dictHits = 0
        var gameMemHits = 0
        var globalMemHits = 0
        var glossaryHits = 0
        var latestSource: String? = null

        for (i in texts.indices) {
            val clean = texts[i].trim()
            if (clean.isEmpty()) continue

            // 1. Imported Custom Game Translation File FIRST (exact + fuzzy >= 78%)
            val dictHit = customDictionary.lookup(clean)
            if (dictHit != null) {
                results[i] = dictHit
                cacheHits++
                dictHits++
                latestSource = SOURCE_CUSTOM_DICT
                continue
            }

            // 2. GameMemoryManager Active Game Dictionary SECOND
            val activeGameHit = gameMemory.lookupActiveGame(clean, isAiMode)
            if (activeGameHit != null) {
                results[i] = activeGameHit.ar
                cacheHits++
                gameMemHits++
                if (latestSource == null) latestSource = SOURCE_GAME_MEMORY
                continue
            }

            // 3. GameMemoryManager Global Frequent Games Dictionary THIRD
            val globalHit = gameMemory.lookupGlobal(clean, isAiMode)
            if (globalHit != null) {
                results[i] = globalHit.ar
                cacheHits++
                globalMemHits++
                if (latestSource == null) latestSource = SOURCE_GLOBAL_MEMORY
                continue
            }

            // 4. Expanded Built-in Game UI Glossary FOURTH
            val glossaryHit = lookupGlossary(clean)
            if (glossaryHit != null) {
                results[i] = glossaryHit
                cacheHits++
                glossaryHits++
                if (latestSource == null) latestSource = SOURCE_GLOSSARY
                continue
            }

            // Short button-prefixed UI label shortcut against game/global memory in offline mode
            if (!isAiMode && clean.length <= 48) {
                val prefixHit = lookupStrippedPrefixMemory(clean, isAiMode = false)
                if (prefixHit != null) {
                    results[i] = prefixHit.first
                    cacheHits++
                    if (latestSource == null) latestSource = prefixHit.second
                    continue
                }
            }

            // Per-game, per-mode in-memory LRU (only speeds up session when autoLearn is off or transient)
            val normKey = modePrefix + gameSlug + ":" + clean.lowercase().replace(MULTI_SPACE_REGEX, " ")
            val cached = cache.get(normKey)
            if (cached != null) {
                results[i] = cached.ar
                cacheHits++
                if (latestSource == null) latestSource = cached.sourceLabel
            } else {
                pendingIndices.add(i)
                pendingTexts.add(clean)
            }
        }

        if (pendingTexts.isEmpty()) {
            val sourceToShow = latestSource ?: SOURCE_CUSTOM_DICT
            AppState.setTranslationSource(sourceToShow)
            when {
                dictHits > 0 -> AppState.setStage(
                    DiagnosticStage.TRANSLATION,
                    StageLevel.OK,
                    "المصدر: $SOURCE_CUSTOM_DICT (مطابقة فورية لـ $dictHits نص)"
                )
                gameMemHits > 0 -> AppState.setStage(
                    DiagnosticStage.TRANSLATION,
                    StageLevel.OK,
                    "المصدر: $SOURCE_GAME_MEMORY (مطابقة فورية لـ $gameMemHits نص)"
                )
                globalMemHits > 0 -> AppState.setStage(
                    DiagnosticStage.TRANSLATION,
                    StageLevel.OK,
                    "المصدر: $SOURCE_GLOBAL_MEMORY (مطابقة فورية لـ $globalMemHits نص)"
                )
                glossaryHits > 0 -> AppState.setStage(
                    DiagnosticStage.TRANSLATION,
                    StageLevel.OK,
                    "المصدر: $SOURCE_GLOSSARY (مطابقة فورية لـ $glossaryHits نص)"
                )
            }
            return@withContext results to cacheHits
        }

        val usedSourceLabel: String
        val rawTranslatedPending: List<String>
        val learnedSourceCodes = MutableList(pendingTexts.size) { GameMemoryManager.SOURCE_MLKIT }

        if (isAiMode) {
            val (geminiList, sourceLabel, errorDetail) = translateWithGeminiWithSmartFallback(
                pendingTexts,
                apiKey,
                prefs.geminiModel
            )
            if (geminiList != null) {
                rawTranslatedPending = geminiList
                usedSourceLabel = sourceLabel
                for (k in learnedSourceCodes.indices) {
                    learnedSourceCodes[k] = GameMemoryManager.SOURCE_AI
                }
                AppState.setTranslationSource(usedSourceLabel)
                AppState.setStage(
                    DiagnosticStage.TRANSLATION,
                    if (sourceLabel == SOURCE_GEMINI_FLASH && prefs.geminiModel.lowercase().contains("pro")) {
                        StageLevel.WARNING
                    } else {
                        StageLevel.OK
                    },
                    if (errorDetail != null) {
                        "المصدر: $usedSourceLabel — ($errorDetail)"
                    } else {
                        "المصدر: $usedSourceLabel (${pendingTexts.size} نص)"
                    }
                )
            } else {
                val errText = errorDetail ?: "تعذر الاتصال بـ Gemini"
                if (prefs.fallbackToLocal) {
                    usedSourceLabel = SOURCE_ML_FALLBACK
                    AppState.setTranslationSource(usedSourceLabel)
                    AppState.setStage(
                        DiagnosticStage.TRANSLATION,
                        StageLevel.WARNING,
                        "المصدر: $SOURCE_ML_FALLBACK — تعثر Gemini ($errText)"
                    )
                    rawTranslatedPending = translateWithMlKit(pendingTexts, isFallback = true, fallbackReason = errText)
                } else {
                    usedSourceLabel = "خطأ Gemini"
                    AppState.setTranslationSource(usedSourceLabel)
                    AppState.setStage(
                        DiagnosticStage.TRANSLATION,
                        StageLevel.ERROR,
                        "فشل Gemini ($errText) — الإحتياطي المحلي معطل"
                    )
                    rawTranslatedPending = List(pendingTexts.size) { "" }
                }
            }
        } else {
            val isMissingKeyFallback = mode == TranslationMode.GEMINI && !hasGeminiKey
            usedSourceLabel = if (isMissingKeyFallback) SOURCE_ML_FALLBACK else SOURCE_ML_LOCAL
            if (isMissingKeyFallback) {
                AppState.setTranslationSource(usedSourceLabel)
                AppState.setStage(
                    DiagnosticStage.TRANSLATION,
                    StageLevel.WARNING,
                    "المصدر: $SOURCE_ML_FALLBACK — لا يوجد مفتاح Gemini API"
                )
            }
            val (mlList, repairedSet) = translateWithMlKitAndGeminiRepair(pendingTexts, usedSourceLabel)
            rawTranslatedPending = mlList
            for (idx in repairedSet) {
                if (idx in learnedSourceCodes.indices) {
                    learnedSourceCodes[idx] = GameMemoryManager.SOURCE_AI
                }
            }
        }

        // 6. Post-translation Latin sanitizer + persistent auto-learning save
        for (k in pendingIndices.indices) {
            val originalIndex = pendingIndices[k]
            val src = pendingTexts[k]
            val rawAr = rawTranslatedPending.getOrElse(k) { "" }.trim()
            val sanitized = sanitizeArabicOutput(src, rawAr)
            results[originalIndex] = sanitized

            if (sanitized.isNotEmpty() && containsArabic(sanitized)) {
                val learnSource = learnedSourceCodes.getOrElse(k) { GameMemoryManager.SOURCE_MLKIT }
                gameMemory.record(src, sanitized, learnSource)
                if (!prefs.autoLearnEnabled) {
                    val normKey = modePrefix + gameSlug + ":" + src.lowercase().replace(MULTI_SPACE_REGEX, " ")
                    cache.put(normKey, CachedTranslation(sanitized, usedSourceLabel))
                }
            }
        }

        val instantHitLabel = when {
            dictHits > 0 -> SOURCE_CUSTOM_DICT
            gameMemHits > 0 -> SOURCE_GAME_MEMORY
            globalMemHits > 0 -> SOURCE_GLOBAL_MEMORY
            glossaryHits > 0 -> SOURCE_GLOSSARY
            else -> null
        }
        if (instantHitLabel != null && pendingTexts.isNotEmpty()) {
            AppState.setTranslationSource("$usedSourceLabel + $instantHitLabel")
        }

        results to cacheHits
    }

    private suspend fun translateWithGeminiWithSmartFallback(
        texts: List<String>,
        apiKey: String,
        configuredModel: String
    ): Triple<List<String>?, String, String?> {
        val primaryModel = configuredModel.trim().ifBlank { Prefs.DEFAULT_GEMINI_MODEL }
        val primaryLabel = labelForGeminiModel(primaryModel)

        val primaryResult = translateWithGemini(texts, apiKey, primaryModel)
        if (primaryResult.isSuccess) {
            return Triple(primaryResult.getOrThrow(), primaryLabel, null)
        }

        val err = primaryResult.exceptionOrNull()
        val failure = err as? GeminiCallFailure
        val httpCode = failure?.httpCode
        val isTimeout = failure?.isTimeout == true || err is SocketTimeoutException
        val errDesc = when {
            httpCode != null -> "HTTP $httpCode"
            isTimeout -> "Timeout"
            else -> err?.message ?: "خطأ شبكة"
        }

        // Smart Pro -> Flash AI fallback once on HTTP 429 or timeout BEFORE local ML Kit
        val isPro = primaryModel.lowercase().contains("pro")
        if (isPro && (httpCode == 429 || isTimeout)) {
            val flashResult = translateWithGemini(texts, apiKey, FALLBACK_FLASH_MODEL)
            if (flashResult.isSuccess) {
                return Triple(
                    flashResult.getOrThrow(),
                    SOURCE_GEMINI_FLASH,
                    "تحويل تلقائي من $primaryLabel بسبب $errDesc"
                )
            }
            val flashErr = flashResult.exceptionOrNull()
            val flashFailure = flashErr as? GeminiCallFailure
            val flashDesc = when {
                flashFailure?.httpCode != null -> "HTTP ${flashFailure.httpCode}"
                flashFailure?.isTimeout == true || flashErr is SocketTimeoutException -> "Timeout"
                else -> flashErr?.message ?: "خطأ"
            }
            return Triple(null, primaryLabel, "$primaryLabel: $errDesc | $SOURCE_GEMINI_FLASH: $flashDesc")
        }

        return Triple(null, primaryLabel, "$primaryLabel: $errDesc")
    }

    private fun lookupStrippedPrefixMemory(rawText: String, isAiMode: Boolean): Pair<String, String>? {
        val (prefixAr, core) = extractButtonActionPrefix(rawText) ?: return null
        if (core.isBlank()) return null

        gameMemory.lookupActiveGame(core, isAiMode)?.let {
            val text = if (prefixAr.isNotEmpty()) "$prefixAr ${it.ar}" else it.ar
            return text to SOURCE_GAME_MEMORY
        }
        gameMemory.lookupGlobal(core, isAiMode)?.let {
            val text = if (prefixAr.isNotEmpty()) "$prefixAr ${it.ar}" else it.ar
            return text to SOURCE_GLOBAL_MEMORY
        }
        lookupGlossary(core)?.let {
            val text = if (prefixAr.isNotEmpty()) "$prefixAr $it" else it
            return text to SOURCE_GLOSSARY
        }
        return null
    }

    private suspend fun translateWithMlKitAndGeminiRepair(
        texts: List<String>,
        sourceLabel: String
    ): Pair<List<String>, Set<Int>> {
        val mlResults = translateWithMlKit(texts, isFallback = (sourceLabel == SOURCE_ML_FALLBACK), fallbackReason = null).toMutableList()
        val repairedIndices = mutableSetOf<Int>()
        val apiKey = prefs.geminiApiKey.trim()
        if (apiKey.isBlank()) {
            AppState.setTranslationSource(sourceLabel)
            return mlResults to repairedIndices
        }

        val retryIndices = mutableListOf<Int>()
        val retryTexts = mutableListOf<String>()
        for (i in mlResults.indices) {
            val src = texts[i]
            val out = mlResults[i]
            if (isMostlyLatinGibberish(src, out)) {
                retryIndices.add(i)
                retryTexts.add(src)
            }
        }

        if (retryTexts.isNotEmpty()) {
            val (fixedList, fixedSource, _) = translateWithGeminiWithSmartFallback(retryTexts, apiKey, prefs.geminiModel)
            if (fixedList != null) {
                for (k in retryIndices.indices) {
                    val idx = retryIndices[k]
                    val ar = fixedList.getOrElse(k) { mlResults[idx] }.trim()
                    if (ar.isNotEmpty()) {
                        mlResults[idx] = ar
                        repairedIndices.add(idx)
                    }
                }
                AppState.setTranslationSource(fixedSource)
                AppState.setStage(
                    DiagnosticStage.TRANSLATION,
                    StageLevel.OK,
                    "المصدر: $fixedSource (تصحيح تلقائي لنص غير واضح من ML Kit)"
                )
            }
        } else {
            AppState.setTranslationSource(sourceLabel)
        }
        return mlResults to repairedIndices
    }

    private suspend fun translateWithMlKit(
        texts: List<String>,
        isFallback: Boolean,
        fallbackReason: String?
    ): List<String> {
        if (!mlReady) {
            val ready = ensureLocalModelReady()
            if (ready.isFailure) return List(texts.size) { "" }
        }
        return mlMutex.withLock {
            val translator = getOrCreateMlTranslator()
            val out = ArrayList<String>(texts.size)
            try {
                for (t in texts) {
                    val cleanedForMl = cleanStrayOcrNoise(t)
                    val ar = translator.translate(cleanedForMl).await()
                    out.add(ar.trim())
                }
                val label = if (isFallback) SOURCE_ML_FALLBACK else SOURCE_ML_LOCAL
                AppState.setTranslationSource(label)
                if (isFallback) {
                    val reasonPart = if (!fallbackReason.isNullOrBlank()) " — سبب التحويل: $fallbackReason" else ""
                    AppState.setStage(
                        DiagnosticStage.TRANSLATION,
                        StageLevel.WARNING,
                        "المصدر: $SOURCE_ML_FALLBACK (${texts.size} نص)$reasonPart"
                    )
                } else {
                    AppState.setStage(
                        DiagnosticStage.TRANSLATION,
                        StageLevel.OK,
                        "المصدر: $SOURCE_ML_LOCAL (${texts.size} نص)"
                    )
                }
            } catch (e: Exception) {
                AppState.setStage(
                    DiagnosticStage.TRANSLATION,
                    StageLevel.ERROR,
                    "خطأ في الترجمة المحلية (ML Kit): ${e.message ?: "غير معروف"}"
                )
                return@withLock List(texts.size) { "" }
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
                connectTimeout = 6000
                readTimeout = 15000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("x-goog-api-key", apiKey)
            }

            val inputArray = JSONArray()
            texts.forEachIndexed { idx, s ->
                inputArray.put(JSONObject().put("i", idx).put("t", s))
            }

            val activeGameName = prefs.activeGameName.trim()
            val gameContextPrompt = if (activeGameName.isNotBlank()) {
                "The player is currently playing the video game \"$activeGameName\". Use accurate, natural Modern Standard Arabic gaming terminology, proper nouns, character/location names, and UI wording authentic to \"$activeGameName\". Auto-correct minor OCR typos using the game context. Output ONLY clean Arabic with ZERO English words. "
            } else {
                ""
            }

            val systemPrompt =
                gameContextPrompt +
                "You are a professional Arabic video-game localizer. " +
                "Automatically fix obvious OCR typos from context (e.g., 'Peopte Nhappy' -> 'people unhappy', 'Arotund' -> 'around', 'Cante' -> 'Can\\'t'), " +
                "translate idioms naturally into smooth Modern Standard Arabic (e.g., 'a ton of Carrier Bots' -> 'الكثير من روبوتات النقل'), " +
                "use proper game UI terms ('Start' -> 'بدء', 'Loading...' -> 'جارٍ التحميل...', 'Load' -> 'تحميل', 'Load Game' -> 'تحميل اللعبة', 'Continue' -> 'متابعة', 'New Game' -> 'لعبة جديدة', 'Save' -> 'حفظ', 'Resume' -> 'استئناف', 'Play' -> 'لعب', 'Settings' -> 'الإعدادات', 'Options' -> 'الخيارات', 'Back' -> 'رجوع', 'Exit'/'Quit' -> 'خروج', 'Confirm' -> 'تأكيد', 'Cancel' -> 'إلغاء', 'Default' -> 'افتراضي'), " +
                "and output ONLY pure, complete Arabic text with ZERO English/Latin words unless strictly a brand or controller button code (e.g. PS5, L1, R2). " +
                "Return ONLY a valid JSON Array of Arabic strings matching the exact input order and length, with no explanations, markdown, or extra text."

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
                                    JSONObject().put("text", "Localize all items completely into pure Arabic (JSON Array of strings only):\n$inputArray")
                                )
                            )
                    )
                )
                put(
                    "generationConfig",
                    JSONObject()
                        .put("temperature", 0.1)
                        .put("maxOutputTokens", 2048)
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
                return Result.failure(
                    GeminiCallFailure(
                        httpCode = code,
                        isTimeout = false,
                        message = "HTTP $code ${apiMessage ?: ""}".trim()
                    )
                )
            }

            val root = JSONObject(rawResponse)
            val text = root.optJSONArray("candidates")
                ?.optJSONObject(0)
                ?.optJSONObject("content")
                ?.optJSONArray("parts")
                ?.optJSONObject(0)
                ?.optString("text")
                ?.trim()
                ?: return Result.failure(GeminiCallFailure(null, false, "رد فارغ من Gemini"))

            val cleaned = text
                .removePrefix("```json")
                .removePrefix("```")
                .removeSuffix("```")
                .trim()

            val parsed = parseGeminiArray(cleaned, texts.size)
            if (parsed.size != texts.size) {
                return Result.failure(GeminiCallFailure(null, false, "تنسيق الرد لا يطابق عدد النصوص"))
            }

            Result.success(parsed)
        } catch (e: SocketTimeoutException) {
            Result.failure(GeminiCallFailure(null, true, "انتهت مهلة الاتصال (Timeout)"))
        } catch (e: Exception) {
            Result.failure(GeminiCallFailure(null, false, e.message ?: "خطأ شبكة"))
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

    suspend fun fetchAvailableGeminiModels(apiKey: String): Result<List<GeminiModelOption>> = withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim()
        if (cleanKey.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("مفتاح Gemini API فارغ"))
        }
        var connection: HttpURLConnection? = null
        try {
            val encodedKey = URLEncoder.encode(cleanKey, "UTF-8")
            val url = URL("https://generativelanguage.googleapis.com/v1beta/models?key=$encodedKey")
            connection = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 6000
                readTimeout = 10000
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
                return@withContext Result.failure(IllegalStateException("HTTP $code ${apiMessage ?: ""}".trim()))
            }

            val root = JSONObject(rawResponse)
            val arr = root.optJSONArray("models") ?: JSONArray()
            val discovered = LinkedHashMap<String, GeminiModelOption>()

            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val methods = item.optJSONArray("supportedGenerationMethods") ?: continue
                var supportsGenerate = false
                for (m in 0 until methods.length()) {
                    if (methods.optString(m) == "generateContent") {
                        supportsGenerate = true
                        break
                    }
                }
                if (!supportsGenerate) continue

                val rawName = item.optString("name", "").trim()
                val id = rawName.removePrefix("models/").trim()
                if (!id.startsWith("gemini-")) continue
                val lowerId = id.lowercase()
                if (lowerId.contains("embedding") ||
                    lowerId.contains("imagen") ||
                    lowerId.contains("veo") ||
                    lowerId.contains("tts") ||
                    lowerId.contains("lyria") ||
                    lowerId.contains("audio") ||
                    lowerId.contains("vision-only")
                ) {
                    continue
                }

                val isProOrFlash = lowerId.contains("pro") || lowerId.contains("flash")
                if (!isProOrFlash) continue

                val displayName = item.optString("displayName", id).ifBlank { id }
                val roleHint = when {
                    lowerId.contains("flash-lite") -> "سريع وخفيف"
                    lowerId.contains("flash") -> "متوازن وسريع"
                    lowerId.contains("pro") -> "دقة عالية"
                    else -> "متاح"
                }
                discovered[id] = GeminiModelOption(id = id, label = "$displayName ($roleHint — $id)")
            }

            val sorted = discovered.values.sortedWith(
                compareBy<GeminiModelOption> {
                    val l = it.id.lowercase()
                    when {
                        l.contains("pro") -> 0
                        l.contains("flash-lite") -> 2
                        l.contains("flash") -> 1
                        else -> 3
                    }
                }.thenByDescending { it.id }
            )

            Result.success(sorted)
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            connection?.disconnect()
        }
    }

    /**
     * One-tap AI Game Glossary Pre-Learning:
     * Generates 80–120 most frequent in-game terms, menus, HUD alerts, combat/inventory/map terms,
     * and key character/location names for [gameName], then stores them as "pregen" entries.
     */
    suspend fun generateGameGlossaryWithGemini(gameName: String): Result<Int> = withContext(Dispatchers.IO) {
        val cleanGame = gameName.trim()
        if (cleanGame.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("يرجى كتابة وحفظ اسم اللعبة أولاً"))
        }
        val apiKey = prefs.geminiApiKey.trim()
        if (apiKey.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("يرجى إدخال مفتاح Gemini API أولاً لتجهيز القاموس"))
        }

        val primaryModel = prefs.geminiModel.trim().ifBlank { Prefs.DEFAULT_GEMINI_MODEL }
        var result = requestGameGlossaryJson(cleanGame, apiKey, primaryModel)

        if (result.isFailure) {
            val err = result.exceptionOrNull() as? GeminiCallFailure
            val isPro = primaryModel.lowercase().contains("pro")
            if (isPro && (err?.httpCode == 429 || err?.isTimeout == true)) {
                result = requestGameGlossaryJson(cleanGame, apiKey, FALLBACK_FLASH_MODEL)
            }
        }

        if (result.isFailure) {
            val msg = result.exceptionOrNull()?.message ?: "تعذر الاتصال بـ Gemini"
            return@withContext Result.failure(IllegalStateException("فشل تجهيز القاموس: $msg"))
        }

        val entries = result.getOrThrow()
        if (entries.isEmpty()) {
            return@withContext Result.failure(IllegalStateException("لم يُرجع Gemini مصطلحات صالحة، حاول مرة أخرى"))
        }

        val savedCount = gameMemory.bulkSavePregen(entries)
        clearCache()
        AppState.setStage(
            DiagnosticStage.TRANSLATION,
            StageLevel.OK,
            "تم تجهيز قاموس \"$cleanGame\" وحفظ $savedCount مصطلح فوري"
        )
        Result.success(savedCount)
    }

    private fun requestGameGlossaryJson(
        gameName: String,
        apiKey: String,
        model: String
    ): Result<Map<String, String>> {
        var connection: HttpURLConnection? = null
        return try {
            val safeModel = model.trim().ifBlank { Prefs.DEFAULT_GEMINI_MODEL }
            val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$safeModel:generateContent")
            connection = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 8000
                readTimeout = 35000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("x-goog-api-key", apiKey)
            }

            val prompt =
                "Generate a comprehensive flat JSON object dictionary of 80 to 120 of the most frequent " +
                "in-game English words, UI menus, HUD alerts, combat/inventory/map terms, controls, and key " +
                "character/location names specific to the video game \"$gameName\". " +
                "Use accurate, concise Modern Standard Arabic gaming terminology. " +
                "Return ONLY a valid flat JSON object in the exact format " +
                "{\"English term\": \"الترجمة العربية الفصحى المختصرة\"} with NO markdown fences, NO arrays, and NO extra explanation."

            val body = JSONObject().apply {
                put(
                    "contents",
                    JSONArray().put(
                        JSONObject()
                            .put("role", "user")
                            .put("parts", JSONArray().put(JSONObject().put("text", prompt)))
                    )
                )
                put(
                    "generationConfig",
                    JSONObject()
                        .put("temperature", 0.2)
                        .put("maxOutputTokens", 4096)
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
                return Result.failure(
                    GeminiCallFailure(
                        httpCode = code,
                        isTimeout = false,
                        message = "HTTP $code ${apiMessage ?: ""}".trim()
                    )
                )
            }

            val root = JSONObject(rawResponse)
            val text = root.optJSONArray("candidates")
                ?.optJSONObject(0)
                ?.optJSONObject("content")
                ?.optJSONArray("parts")
                ?.optJSONObject(0)
                ?.optString("text")
                ?.trim()
                ?: return Result.failure(GeminiCallFailure(null, false, "رد فارغ من Gemini"))

            val cleaned = stripCodeFences(text)
            val start = cleaned.indexOf('{')
            val end = cleaned.lastIndexOf('}')
            if (start < 0 || end <= start) {
                return Result.failure(GeminiCallFailure(null, false, "تعذر قراءة صيغة JSON من الرد"))
            }

            val jsonObj = JSONObject(cleaned.substring(start, end + 1))
            val parsed = LinkedHashMap<String, String>()
            val keys = jsonObj.keys()
            while (keys.hasNext()) {
                val enKey = keys.next().trim()
                val rawAr = jsonObj.optString(enKey, "").trim()
                val cleanAr = sanitizeArabicOutput(enKey, rawAr)
                if (enKey.isNotEmpty() && cleanAr.isNotEmpty() && containsArabic(cleanAr)) {
                    parsed[enKey] = cleanAr
                }
            }
            Result.success(parsed)
        } catch (e: SocketTimeoutException) {
            Result.failure(GeminiCallFailure(null, true, "انتهت مهلة الاتصال (Timeout)"))
        } catch (e: Exception) {
            Result.failure(GeminiCallFailure(null, false, e.message ?: "خطأ شبكة"))
        } finally {
            connection?.disconnect()
        }
    }

    private fun stripCodeFences(text: String): String {
        var s = text.trim()
        if (s.startsWith("```json", ignoreCase = true)) {
            s = s.substring(7).trim()
        } else if (s.startsWith("```")) {
            s = s.substring(3).trim()
        }
        if (s.endsWith("```")) {
            s = s.substring(0, s.length - 3).trim()
        }
        return s
    }

    fun flushGameMemory() {
        gameMemory.flushNow()
    }

    fun clearCache() {
        cache.evictAll()
    }

    fun close() {
        gameMemory.flushNow()
        try {
            mlTranslator?.close()
        } catch (_: Exception) {
        }
        mlTranslator = null
        mlReady = false
    }

    companion object {
        private const val FALLBACK_FLASH_MODEL = "gemini-2.5-flash"

        private const val SOURCE_CUSTOM_DICT = "ملف الترجمة (فوري)"
        private const val SOURCE_GAME_MEMORY = GameMemoryManager.LABEL_GAME_MEMORY
        private const val SOURCE_GLOBAL_MEMORY = GameMemoryManager.LABEL_GLOBAL_MEMORY
        private const val SOURCE_GLOSSARY = "القاموس المدمج (فوري)"
        private const val SOURCE_GEMINI_PRO = "Gemini Pro"
        private const val SOURCE_GEMINI_FLASH = "Gemini Flash"
        private const val SOURCE_GEMINI_CUSTOM = "Gemini"
        private const val SOURCE_ML_LOCAL = "ML Kit محلي"
        private const val SOURCE_ML_FALLBACK = "ML Kit احتياطي"

        private val LEADING_ARTIFACT_REGEX = Regex("^[\\(\\[\\{]?[△□○×✕✖◎●■▲▼◄►▸▹•·—–\\-:|+*][\\)\\]\\}]?\\s*")
        private val LEADING_BUTTON_TAG_REGEX = Regex("^\\s*[\\(\\[]\\s*(?:X|O|A|B|Y|L1|L2|L3|R1|R2|R3|LS|RS|START|SELECT|OPTIONS|SHARE|TAB|ESC|SPACE|△|□|○|×)\\s*[\\)\\]]\\s*", RegexOption.IGNORE_CASE)
        private val LEADING_BUTTON_LETTER_REGEX = Regex("^[XxOo0]\\s+(?=[A-Za-z]{2,})")
        private val LEADING_ACTION_VERB_REGEX = Regex("^(press|hold|tap)\\s+(?:(?:the\\s+)?[\\[\\(]?(?:X|O|A|B|Y|L1|L2|L3|R1|R2|R3|△|□|○|×)[\\]\\)]?\\s+(?:to\\s+)?)?", RegexOption.IGNORE_CASE)
        private val TRAILING_NOISE_REGEX = Regex("[\\s.…,!?:;\\-—–|•·]+$")
        private val LEADING_NOISE_REGEX = Regex("^[\\s.…,!?:;\\-—–|•·]+")
        private val MULTI_SPACE_REGEX = Regex("\\s+")
        private val STRAY_OCR_SYMBOL_REGEX = Regex("[|~`^_\\\\<>]+")
        private val LATIN_WORD_REGEX = Regex("[A-Za-z][A-Za-z0-9'\\-]*")

        private val ALLOWED_LATIN_TOKENS = setOf(
            "PS", "PS4", "PS5", "HDMI", "TV", "HDR", "FPS", "VRR",
            "L1", "L2", "L3", "R1", "R2", "R3", "X", "O",
            "XP", "HP", "MP", "AI", "UI", "HUD", "USB", "IP", "QR", "WiFi", "OK"
        )

        private val GAME_UI_GLOSSARY: Map<String, String> = mapOf(
            // Core Menus & Flow
            "start" to "بدء",
            "press start" to "اضغط بدء",
            "loading" to "جارٍ التحميل...",
            "load" to "تحميل",
            "load game" to "تحميل اللعبة",
            "continue" to "متابعة",
            "new game" to "لعبة جديدة",
            "save" to "حفظ",
            "save game" to "حفظ اللعبة",
            "quick save" to "حفظ سريع",
            "quick load" to "تحميل سريع",
            "autosave" to "حفظ تلقائي",
            "auto save" to "حفظ تلقائي",
            "checkpoint" to "نقطة حفظ",
            "resume" to "استئناف",
            "pause" to "إيقاف مؤقت",
            "paused" to "متوقف مؤقتاً",
            "main menu" to "القائمة الرئيسية",
            "play" to "لعب",
            "settings" to "الإعدادات",
            "options" to "الخيارات",
            "controls" to "التحكم",
            "audio" to "الصوت",
            "sound" to "الصوت",
            "music" to "الموسيقى",
            "video" to "الفيديو",
            "graphics" to "الرسومات",
            "display" to "العرض",
            "brightness" to "السطوع",
            "subtitles" to "الترجمة",
            "accessibility" to "سهولة الوصول",
            "language" to "اللغة",
            "difficulty" to "الصعوبة",
            "easy" to "سهل",
            "normal" to "عادي",
            "hard" to "صعب",
            "back" to "رجوع",
            "close" to "إغلاق",
            "open" to "فتح",
            "exit" to "خروج",
            "quit" to "خروج",
            "quit game" to "إنهاء اللعبة",
            "confirm" to "تأكيد",
            "cancel" to "إلغاء",
            "apply" to "تطبيق",
            "reset" to "إعادة تعيين",
            "default" to "افتراضي",
            "yes" to "نعم",
            "no" to "لا",
            "accept" to "قبول",
            "decline" to "رفض",
            "skip" to "تخطي",
            "next" to "التالي",
            "previous" to "السابق",
            "retry" to "إعادة المحاولة",
            "restart" to "إعادة التشغيل",
            "respawn" to "إعادة الظهور",
            "select" to "اختيار",
            // Inventory, HUD & Progression
            "inventory" to "المخزون",
            "map" to "الخريطة",
            "world map" to "خريطة العالم",
            "fast travel" to "سفر سريع",
            "quests" to "المهام",
            "quest" to "مهمة",
            "side quest" to "مهمة جانبية",
            "mission" to "مهمة",
            "missions" to "المهام",
            "objective" to "الهدف",
            "objectives" to "الأهداف",
            "journal" to "اليوميات",
            "codex" to "الموسوعة",
            "skills" to "المهارات",
            "skill tree" to "شجرة المهارات",
            "abilities" to "القدرات",
            "upgrades" to "الترقيات",
            "upgrade" to "ترقية",
            "crafting" to "التصنيع",
            "craft" to "صناعة",
            "equipment" to "المعدات",
            "equip" to "تجهيز",
            "unequip" to "إزالة التجهيز",
            "weapons" to "الأسلحة",
            "weapon" to "سلاح",
            "armor" to "الدرع",
            "ammo" to "الذخيرة",
            "health" to "الصحة",
            "stamina" to "التحمل",
            "mana" to "الطاقة السحرية",
            "shield" to "الدرع",
            "energy" to "الطاقة",
            "level" to "المستوى",
            "level up" to "ارتقاء بالمستوى",
            "stats" to "الإحصائيات",
            "shop" to "المتجر",
            "store" to "المتجر",
            "buy" to "شراء",
            "sell" to "بيع",
            "trade" to "مبادلة",
            "loot" to "غنائم",
            "items" to "العناصر",
            "use" to "استخدام",
            "drop" to "إسقاط",
            "take" to "أخذ",
            "take all" to "أخذ الكل",
            // Actions & Combat
            "interact" to "تفاعل",
            "talk" to "تحدث",
            "speak" to "تحدث",
            "examine" to "فحص",
            "inspect" to "معاينة",
            "search" to "بحث",
            "unlock" to "فتح القفل",
            "locked" to "مقفل",
            "attack" to "هجوم",
            "heavy attack" to "هجوم قوي",
            "light attack" to "هجوم خفيف",
            "defend" to "دفاع",
            "block" to "صد",
            "parry" to "تفادٍ مرتد",
            "dodge" to "تفادٍ",
            "evade" to "مراوغة",
            "jump" to "قفز",
            "crouch" to "انحناء",
            "sprint" to "ركض سريع",
            "climb" to "تسلق",
            "swim" to "سباحة",
            "aim" to "تصويب",
            "fire" to "إطلاق النار",
            "shoot" to "إطلاق",
            "reload" to "إعادة التلقيم",
            "heal" to "شفاء",
            "revive" to "إنعاش",
            "stealth" to "تسلل",
            "hidden" to "مختبئ",
            "detected" to "مكشوف",
            // Alerts & Outcomes
            "completed" to "مكتملة",
            "mission complete" to "اكتملت المهمة",
            "quest completed" to "اكتملت المهمة",
            "failed" to "فشلت",
            "mission failed" to "فشلت المهمة",
            "victory" to "نصر",
            "defeat" to "هزيمة",
            "game over" to "انتهت اللعبة",
            "you died" to "لقد متّ",
            "warning" to "تحذير",
            "danger" to "خطر",
            "reward" to "مكافأة",
            "rewards" to "المكافآت",
            "new objective" to "هدف جديد",
            "objective updated" to "تم تحديث الهدف"
        )

        private fun labelForGeminiModel(modelId: String): String {
            val l = modelId.lowercase()
            return when {
                l.contains("pro") -> SOURCE_GEMINI_PRO
                l.contains("flash") -> SOURCE_GEMINI_FLASH
                else -> SOURCE_GEMINI_CUSTOM
            }
        }

        fun containsArabic(text: String): Boolean {
            return text.any { it in '\u0600'..'\u06FF' || it in '\u0750'..'\u077F' }
        }

        /**
         * Post-translation Latin sanitizer:
         * - If output contains Arabic, strip stray OCR English fragments (leaving only real brand/button codes).
         * - If output contains NO Arabic at all (untranslated English sentence or OCR gibberish),
         *   return "" so raw English is never rendered onto the TV as if it were Arabic.
         */
        fun sanitizeArabicOutput(source: String, translated: String): String {
            val trimmed = translated.trim()
            if (trimmed.isEmpty()) return ""

            if (!containsArabic(trimmed)) {
                // Allow only pure short button/code tokens like "PS5", "L1", "R2"
                val upper = trimmed.uppercase()
                if (upper in ALLOWED_LATIN_TOKENS) return trimmed
                return ""
            }

            // Output has Arabic: strip accidental stray English words / OCR fragments
            val cleaned = LATIN_WORD_REGEX.replace(trimmed) { match ->
                val word = match.value
                val upper = word.uppercase()
                if (upper in ALLOWED_LATIN_TOKENS) word else ""
            }
            return cleaned
                .replace(Regex("\\(\\s*\\)"), "")
                .replace(Regex("\\[\\s*]"), "")
                .replace(MULTI_SPACE_REGEX, " ")
                .trim()
                .trim(',', '،', ';', '؛', ':', '-', '|')
                .trim()
        }

        fun cleanStrayOcrNoise(rawText: String): String {
            var s = rawText.replace(STRAY_OCR_SYMBOL_REGEX, " ")
                .replace(Regex("\\.{4,}"), "...")
                .replace(MULTI_SPACE_REGEX, " ")
                .trim()
            repeat(2) {
                s = s.replace(LEADING_ARTIFACT_REGEX, "").trim()
            }
            return s.ifBlank { rawText.trim() }
        }

        fun isMostlyLatinGibberish(source: String, translated: String): Boolean {
            val out = translated.trim()
            if (out.isEmpty()) return true
            val latinCount = out.count { it in 'A'..'Z' || it in 'a'..'z' }
            val arabicCount = out.count { it in '\u0600'..'\u06FF' || it in '\u0750'..'\u077F' }
            val totalLetters = latinCount + arabicCount
            if (totalLetters == 0) return false
            val srcLatin = source.count { it in 'A'..'Z' || it in 'a'..'z' }
            if (srcLatin < 3) return false
            return latinCount.toFloat() / totalLetters.toFloat() >= 0.50f
        }

        private fun extractButtonActionPrefix(rawText: String): Pair<String, String>? {
            var s = rawText.trim()
            if (s.isEmpty()) return null
            repeat(2) {
                s = s.replace(LEADING_ARTIFACT_REGEX, "")
                s = s.replace(LEADING_BUTTON_TAG_REGEX, "")
                s = s.replace(LEADING_NOISE_REGEX, "")
            }
            val verbMatch = LEADING_ACTION_VERB_REGEX.find(s)
            if (verbMatch != null) {
                val verb = verbMatch.groupValues.getOrNull(1)?.lowercase() ?: ""
                val remainder = s.substring(verbMatch.range.last + 1).trim()
                if (remainder.isNotEmpty()) {
                    val arPrefix = when (verb) {
                        "hold" -> "اضغط مطولاً"
                        "tap" -> "انقر"
                        else -> "اضغط"
                    }
                    return arPrefix to remainder
                }
            }
            val withoutBtn = s.replace(LEADING_BUTTON_LETTER_REGEX, "").trim()
            if (withoutBtn != rawText.trim() && withoutBtn.isNotEmpty()) {
                return "" to withoutBtn
            }
            return null
        }

        fun lookupGlossary(rawText: String): String? {
            var s = rawText.trim()
            if (s.isEmpty()) return null
            repeat(2) {
                s = s.replace(LEADING_ARTIFACT_REGEX, "")
                s = s.replace(LEADING_BUTTON_TAG_REGEX, "")
                s = s.replace(LEADING_NOISE_REGEX, "")
            }
            val candidate1 = normalizeGlossaryKey(s)
            GAME_UI_GLOSSARY[candidate1]?.let { return it }

            val withoutBtn = s.replace(LEADING_BUTTON_LETTER_REGEX, "")
            if (withoutBtn != s) {
                val candidate2 = normalizeGlossaryKey(withoutBtn)
                GAME_UI_GLOSSARY[candidate2]?.let { return it }
            }

            val stripped = extractButtonActionPrefix(rawText)
            if (stripped != null) {
                val (arPrefix, core) = stripped
                val candidate3 = normalizeGlossaryKey(core)
                GAME_UI_GLOSSARY[candidate3]?.let {
                    return if (arPrefix.isNotEmpty()) "$arPrefix $it" else it
                }
            }
            return null
        }

        private fun normalizeGlossaryKey(input: String): String {
            return input
                .replace(TRAILING_NOISE_REGEX, "")
                .replace(LEADING_NOISE_REGEX, "")
                .replace(MULTI_SPACE_REGEX, " ")
                .trim()
                .lowercase()
        }
    }
}

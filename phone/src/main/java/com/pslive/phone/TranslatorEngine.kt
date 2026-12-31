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
    sealed class InstantLookup {
        data class Hit(val ar: String, val sourceLabel: String) : InstantLookup()
        data object Skip : InstantLookup()
        data object Miss : InstantLookup()
    }

    data class BatchTranslationOutcome(
        val results: List<String>,
        val skippedIndices: Set<Int>,
        val cacheHits: Int,
        val hadApiFailure: Boolean
    )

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
    private val cache = LruCache<String, CachedTranslation>(500)
    private val skipCacheLock = Any()
    private val sessionSkipCache = object : LinkedHashMap<String, Boolean>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?): Boolean {
            return size > MAX_SKIP_CACHE_SIZE
        }
    }
    @Volatile
    private var lastObservedGameSlug: String = gameMemory.currentGameSlug()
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
     * Ultra-fast (< 1ms) synchronous local lookup so TextPipeline can render cached/dictionary/memory
     * translations and clear vanished boxes immediately BEFORE waiting on Gemini or ML Kit.
     */
    fun lookupInstant(
        rawText: String,
        regionHint: String = "panel_or_menu",
        hasVisionImage: Boolean = false
    ): InstantLookup {
        val clean = rawText.trim()
        if (clean.isEmpty()) return InstantLookup.Miss
        if (hasVisionImage && prefs.psIconsEnabled && clean.contains(BTN_PLACEHOLDER)) {
            return InstantLookup.Miss
        }

        val gameSlug = gameMemory.currentGameSlug()
        if (gameSlug != lastObservedGameSlug) {
            lastObservedGameSlug = gameSlug
            clearCache()
        }

        val mode = prefs.translationMode
        val apiKey = prefs.geminiApiKey.trim()
        val isAiMode = mode == TranslationMode.GEMINI && apiKey.isNotBlank()
        val modePrefix = if (isAiMode) "gm:" else "ml:"

        // 1. Imported Custom Game Translation File FIRST
        customDictionary.lookup(clean)?.let {
            return InstantLookup.Hit(it, SOURCE_CUSTOM_DICT)
        }

        // 2. Exact built-in Avatar / Fighting-game / UI glossary hit FIRST for domain-critical terms
        //    (guarantees terms like "Bending" -> "تسخير", "Avatar Out of Sync" -> "الأفاتار خارج التزامن",
        //    and "Katara Story" -> "قصص كاتارا" immediately override any old wrong saved cache!)
        val activeGameIsAvatar = isAvatarGameContext(prefs.activeGameName, clean)
        lookupDomainGlossary(clean, activeGameIsAvatar)?.let {
            return InstantLookup.Hit(it, SOURCE_GLOSSARY)
        }

        // 3. GameMemoryManager Active Game Dictionary (auto-bypass stale bad literal cached entries)
        gameMemory.lookupActiveGame(clean, isAiMode)?.let { hit ->
            if (!isKnownStaleMistranslation(clean, hit.ar, activeGameIsAvatar)) {
                val fixed = applyDomainTerminologyFixes(clean, hit.ar, activeGameIsAvatar)
                return InstantLookup.Hit(fixed, SOURCE_GAME_MEMORY)
            }
        }

        // 4. GameMemoryManager Global Frequent Games Dictionary (auto-bypass stale bad literal cached entries)
        gameMemory.lookupGlobal(clean, isAiMode)?.let { hit ->
            if (!isKnownStaleMistranslation(clean, hit.ar, activeGameIsAvatar)) {
                val fixed = applyDomainTerminologyFixes(clean, hit.ar, activeGameIsAvatar)
                return InstantLookup.Hit(fixed, SOURCE_GLOBAL_MEMORY)
            }
        }

        // 5. Expanded Built-in General Game UI Glossary
        lookupGlossary(clean)?.let {
            return InstantLookup.Hit(it, SOURCE_GLOSSARY)
        }

        // 5. Button-prefixed UI label shortcut in offline mode
        if (!isAiMode && clean.length <= 48) {
            lookupStrippedPrefixMemory(clean, isAiMode = false)?.let { (ar, srcLabel) ->
                return InstantLookup.Hit(ar, srcLabel)
            }
        }

        // 6. Session in-memory LRU cache
        val normKey = modePrefix + gameSlug + ":" + clean.lowercase().replace(MULTI_SPACE_REGEX, " ")
        cache.get(normKey)?.let {
            return InstantLookup.Hit(it.ar, it.sourceLabel)
        }

        // 7. Conservative SKIP cache (only applies to isolated world candidates, never subtitles/menus)
        if (regionHint == "world_candidate" && isInSkipCache(clean)) {
            return InstantLookup.Skip
        }

        return InstantLookup.Miss
    }

    suspend fun translateBatch(texts: List<String>): Pair<List<String>, Int> {
        return translateCandidates(texts.map { TranslationCandidate(it, "panel_or_menu") })
    }

    suspend fun translateCandidates(
        candidates: List<TranslationCandidate>
    ): Pair<List<String>, Int> {
        val outcome = translateCandidatesDetailed(candidates)
        return outcome.results to outcome.cacheHits
    }

    /**
     * Exact v3.5 fast & resilient translation pipeline:
     * 1. Imported Custom Game Translation File -> "ملف الترجمة (فوري)"
     * 2. GameMemoryManager Active Game Dictionary -> "ذاكرة اللعبة (فوري)"
     * 3. GameMemoryManager Global Frequent Games Dictionary -> "التعلّم التلقائي (فوري)"
     * 4. Expanded Built-in Game UI Glossary -> "القاموس المدمج (فوري)"
     * 5. Conservative sessionSkipCache (world_candidate noise only)
     * 6. Live Translation Engine (fast Gemini API with flexible JSON object/array parser, OR 100% local ML Kit)
     * 7. Post-translation sanitizer + persistent auto-learning save
     */
    suspend fun translateCandidatesDetailed(
        candidates: List<TranslationCandidate>
    ): BatchTranslationOutcome = withContext(Dispatchers.IO) {
        if (candidates.isEmpty()) {
            return@withContext BatchTranslationOutcome(emptyList(), emptySet(), 0, false)
        }

        val gameSlug = gameMemory.currentGameSlug()
        if (gameSlug != lastObservedGameSlug) {
            lastObservedGameSlug = gameSlug
            clearCache()
        }

        val mode = prefs.translationMode
        val apiKey = prefs.geminiApiKey.trim()
        val hasGeminiKey = apiKey.isNotBlank()
        val isAiMode = mode == TranslationMode.GEMINI && hasGeminiKey
        val modePrefix = if (isAiMode) "gm:" else "ml:"

        val results = MutableList(candidates.size) { "" }
        val skippedIndices = mutableSetOf<Int>()
        val pendingIndices = mutableListOf<Int>()
        val pendingCandidates = mutableListOf<TranslationCandidate>()
        var cacheHits = 0
        var skipHits = 0
        var dictHits = 0
        var gameMemHits = 0
        var globalMemHits = 0
        var glossaryHits = 0
        var latestSource: String? = null

        for (i in candidates.indices) {
            val candidate = candidates[i]
            val clean = candidate.text.trim()
            if (clean.isEmpty()) continue

            val useVision = prefs.psIconsEnabled && candidate.allowPsIcons && !candidate.imageBase64.isNullOrBlank()
            when (val instant = lookupInstant(clean, candidate.regionHint, hasVisionImage = useVision)) {
                is InstantLookup.Hit -> {
                    results[i] = if (prefs.psIconsEnabled) instant.ar else stripPsIconTokens(instant.ar)
                    cacheHits++
                    when (instant.sourceLabel) {
                        SOURCE_CUSTOM_DICT -> dictHits++
                        SOURCE_GAME_MEMORY -> gameMemHits++
                        SOURCE_GLOBAL_MEMORY -> globalMemHits++
                        SOURCE_GLOSSARY -> glossaryHits++
                    }
                    if (latestSource == null) latestSource = instant.sourceLabel
                }
                is InstantLookup.Skip -> {
                    results[i] = ""
                    skippedIndices.add(i)
                    cacheHits++
                    skipHits++
                }
                is InstantLookup.Miss -> {
                    pendingIndices.add(i)
                    pendingCandidates.add(
                        TranslationCandidate(
                            text = clean,
                            regionHint = candidate.regionHint,
                            imageBase64 = if (useVision) candidate.imageBase64 else null,
                            allowPsIcons = candidate.allowPsIcons && prefs.psIconsEnabled
                        )
                    )
                }
            }
        }

        if (pendingCandidates.isEmpty()) {
            val sourceToShow = latestSource ?: if (skipHits > 0) "تصفية ذكية (تجاهل)" else SOURCE_CUSTOM_DICT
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
            return@withContext BatchTranslationOutcome(results, skippedIndices, cacheHits, hadApiFailure = false)
        }

        val pendingTexts = pendingCandidates.map { it.text }
        val usedSourceLabel: String
        val rawTranslatedPending: List<String>
        val learnedSourceCodes = MutableList(pendingCandidates.size) { GameMemoryManager.SOURCE_MLKIT }
        var allowSkipCaching = false
        var hadApiFailure = false

        if (isAiMode) {
            val (geminiList, sourceLabel, errorDetail) = translateWithGeminiWithSmartFallback(
                pendingCandidates,
                apiKey,
                prefs.geminiModel
            )
            if (geminiList != null) {
                rawTranslatedPending = geminiList
                usedSourceLabel = sourceLabel
                allowSkipCaching = true
                for (k in learnedSourceCodes.indices) {
                    learnedSourceCodes[k] = GameMemoryManager.SOURCE_AI
                }
                AppState.setTranslationSource(usedSourceLabel)
                AppState.setStage(
                    DiagnosticStage.TRANSLATION,
                    if (errorDetail != null) StageLevel.WARNING else StageLevel.OK,
                    if (errorDetail != null) {
                        "المصدر: $usedSourceLabel — ($errorDetail)"
                    } else {
                        "المصدر: $usedSourceLabel (${pendingCandidates.size} نص)"
                    }
                )
            } else {
                hadApiFailure = true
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
                        "فشل Gemini ($errText) — الاحتياطي المحلي معطل"
                    )
                    rawTranslatedPending = List(pendingCandidates.size) { "" }
                }
            }
        } else {
            // Offline / ML Kit mode: keep 100% local & instant without blocking on Gemini network calls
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
            rawTranslatedPending = translateWithMlKit(
                pendingTexts,
                isFallback = isMissingKeyFallback,
                fallbackReason = if (isMissingKeyFallback) "لا يوجد مفتاح API" else null
            )
        }

        // Post-translation SKIP & Latin sanitizer + persistent auto-learning save
        for (k in pendingIndices.indices) {
            val originalIndex = pendingIndices[k]
            val candidate = pendingCandidates[k]
            val src = candidate.text
            val rawAr = rawTranslatedPending.getOrElse(k) { "" }.trim()

            if (isSkipResponse(rawAr)) {
                results[originalIndex] = ""
                skippedIndices.add(originalIndex)
                // Only cache SKIP for short isolated world signs, NEVER for menus/subtitles/known UI terms
                if (allowSkipCaching &&
                    candidate.regionHint == "world_candidate" &&
                    src.length <= 22 &&
                    !isKnownUiTerm(src)
                ) {
                    addToSkipCache(src)
                }
                continue
            }

            val sanitizedRaw = sanitizeArabicOutput(src, rawAr, keepPsIcons = prefs.psIconsEnabled)
            val isAvatarCtx = isAvatarGameContext(prefs.activeGameName, src)
            val sanitized = applyDomainTerminologyFixes(src, sanitizedRaw, isAvatarCtx)
            results[originalIndex] = sanitized

            if (sanitized.isNotEmpty() && containsArabic(sanitized) && !src.contains(BTN_PLACEHOLDER)) {
                val learnSource = learnedSourceCodes.getOrElse(k) { GameMemoryManager.SOURCE_MLKIT }
                gameMemory.record(src, sanitized, learnSource)
                val normKey = modePrefix + gameSlug + ":" + src.lowercase().replace(MULTI_SPACE_REGEX, " ")
                cache.put(normKey, CachedTranslation(sanitized, usedSourceLabel))
            }
        }

        val instantHitLabel = when {
            dictHits > 0 -> SOURCE_CUSTOM_DICT
            gameMemHits > 0 -> SOURCE_GAME_MEMORY
            globalMemHits > 0 -> SOURCE_GLOBAL_MEMORY
            glossaryHits > 0 -> SOURCE_GLOSSARY
            else -> null
        }
        if (instantHitLabel != null && pendingCandidates.isNotEmpty()) {
            AppState.setTranslationSource("$usedSourceLabel + $instantHitLabel")
        }

        BatchTranslationOutcome(results, skippedIndices, cacheHits, hadApiFailure)
    }

    private fun normalizeSkipKey(raw: String): String {
        return raw.trim().lowercase().replace(MULTI_SPACE_REGEX, " ")
    }

    private fun isInSkipCache(raw: String): Boolean {
        val key = normalizeSkipKey(raw)
        if (key.isEmpty()) return false
        return synchronized(skipCacheLock) {
            sessionSkipCache.containsKey(key)
        }
    }

    private fun addToSkipCache(raw: String) {
        val key = normalizeSkipKey(raw)
        if (key.isEmpty()) return
        synchronized(skipCacheLock) {
            sessionSkipCache[key] = true
        }
    }

    private suspend fun translateWithGeminiWithSmartFallback(
        candidates: List<TranslationCandidate>,
        apiKey: String,
        configuredModel: String
    ): Triple<List<String>?, String, String?> {
        val primaryModel = configuredModel.trim().ifBlank { Prefs.DEFAULT_GEMINI_MODEL }
        val primaryLabel = labelForGeminiModel(primaryModel)

        val primaryResult = translateWithGemini(
            candidates = candidates,
            apiKey = apiKey,
            model = primaryModel,
            connectTimeoutMs = LIVE_CONNECT_TIMEOUT_MS,
            readTimeoutMs = LIVE_READ_TIMEOUT_MS
        )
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

        // Fast fallback to gemini-3.5-flash-lite once on HTTP 429 / 503 / 404 or timeout
        val retryable = httpCode == 429 || httpCode == 503 || httpCode == 404 || isTimeout
        if (retryable && !primaryModel.equals(FALLBACK_FLASH_MODEL, ignoreCase = true)) {
            val flashResult = translateWithGemini(
                candidates = candidates,
                apiKey = apiKey,
                model = FALLBACK_FLASH_MODEL,
                connectTimeoutMs = FALLBACK_CONNECT_TIMEOUT_MS,
                readTimeoutMs = FALLBACK_READ_TIMEOUT_MS
            )
            if (flashResult.isSuccess) {
                return Triple(
                    flashResult.getOrThrow(),
                    labelForGeminiModel(FALLBACK_FLASH_MODEL),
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
            return Triple(null, primaryLabel, "$primaryLabel: $errDesc | $FALLBACK_FLASH_MODEL: $flashDesc")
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
                    val cleanedForMl = cleanStrayOcrNoise(t.replace(BTN_PLACEHOLDER, " "))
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
        candidates: List<TranslationCandidate>,
        apiKey: String,
        model: String,
        connectTimeoutMs: Int,
        readTimeoutMs: Int
    ): Result<List<String>> {
        var connection: HttpURLConnection? = null
        return try {
            val safeModel = model.trim().ifBlank { Prefs.DEFAULT_GEMINI_MODEL }
            val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$safeModel:generateContent")
            val hasAnyImage = prefs.psIconsEnabled && candidates.any { it.allowPsIcons && !it.imageBase64.isNullOrBlank() }
            connection = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = connectTimeoutMs
                readTimeout = if (hasAnyImage) readTimeoutMs + 2500 else readTimeoutMs
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("x-goog-api-key", apiKey)
            }

            val psIconsOn = prefs.psIconsEnabled
            val inputObj = JSONObject()
            val visionItems = mutableListOf<Pair<Int, String>>()

            candidates.forEachIndexed { idx, c ->
                val b64Img = c.imageBase64
                val hasImg = psIconsOn && c.allowPsIcons && !b64Img.isNullOrBlank()
                val tag = when {
                    hasImg -> "[PROMPT+IMG#$idx]"
                    c.regionHint == "subtitle" -> "[SUB]"
                    c.regionHint == "world_candidate" -> "[SIGN?]"
                    else -> "[UI]"
                }
                inputObj.put(idx.toString(), "$tag ${c.text}")
                if (hasImg && !b64Img.isNullOrBlank()) {
                    visionItems.add(idx to b64Img)
                }
            }

            val activeGameName = prefs.activeGameName.trim()
            val gameHint = if (activeGameName.isNotBlank()) "Game: \"$activeGameName\". " else ""

            val psIconRules = if (psIconsOn && (visionItems.isNotEmpty() || candidates.any { it.allowPsIcons })) {
                "PLAYSTATION BUTTON & ARROW ICONS: For any [PROMPT+IMG#k] item, inspect its attached cropped game image carefully to identify every PlayStation controller button or directional arrow shown (Cross/X, Circle/O, Square, Triangle, Up/Down/Left/Right arrows, D-Pad, L1, L2, L3, R1, R2, R3, L, R, Options, Touchpad). " +
                "Insert the EXACT token(s) in the natural place inside the Arabic sentence: [PS_CROSS], [PS_CIRCLE], [PS_SQUARE], [PS_TRIANGLE], [PS_UP], [PS_DOWN], [PS_LEFT], [PS_RIGHT], [PS_DPAD], [PS_L1], [PS_L2], [PS_L3], [PS_R1], [PS_R2], [PS_R3], [PS_L], [PS_R], [PS_OPTIONS], [PS_TOUCHPAD]. " +
                "Example: \"Press [BTN] to block\" with a square icon -> \"اضغط [PS_SQUARE] للصد\"; directional combo -> \"اضغط [PS_DOWN] + [PS_CROSS]\". " +
                "If a text already contains [PS_*] tokens, preserve them accurately. Do NOT invent button tokens for normal dialogue or menu items without buttons. "
            } else {
                "Never output PlayStation button letters/codes (L1, L2, L3, R1, R2, R3, X, O, Q) in the Arabic output. "
            }

            val anyAvatarContext = isAvatarGameContext(activeGameName, candidates.joinToString(" ") { it.text })
            val avatarLoreRules = if (anyAvatarContext) {
                "AVATAR UNIVERSE TERMINOLOGY (MANDATORY): " +
                "NEVER translate 'bending' literally as 'انحناء' or 'ثني'! ALWAYS translate: " +
                "'bending' -> 'تسخير', 'waterbending' -> 'تسخير الماء', 'earthbending' -> 'تسخير الأرض', 'firebending' -> 'تسخير النار', 'airbending' -> 'تسخير الهواء', 'metalbending' -> 'تسخير المعدن', 'bloodbending' -> 'تسخير الدم', 'lavabending' -> 'تسخير الحمم', 'energybending' -> 'تسخير الطاقة', 'bender' -> 'مسخّر', 'Avatar State' -> 'حالة الأفاتار', 'Spirit World' -> 'عالم الأرواح', 'Fire Nation' -> 'أمة النار', 'Water Tribe' -> 'قبيلة الماء', 'Earth Kingdom' -> 'مملكة الأرض', 'Air Nomads' -> 'بدو الهواء'. " +
                "Transliterate character names consistently: Aang -> آنغ, Katara -> كاتارا, Sokka -> سوكا, Toph -> توف, Zuko -> زوكو, Azula -> أزولا, Iroh -> أيرو, Suki -> سوكي, Korra -> كورا, Ozai -> أوزاي, Appa -> آبا, Momo -> مومو. "
            } else {
                ""
            }

            val systemPrompt =
                "${gameHint}You are an expert Arabic video-game localizer. Translate OCR strings into natural, idiomatic Modern Standard Arabic — NEVER translate word-for-word literally. " +
                "GRAMMAR & MULTI-LINE TITLES: Always use proper Arabic grammar and construct state (الإضافة). Examples: 'KATARA STORY' / 'Katara's Story' -> 'قصص كاتارا' or 'قصة كاتارا' (NEVER 'كاتارا قصص'); 'CHARACTER SELECT' -> 'اختيار الشخصية'; 'SPECIAL MOVE' -> 'حركة خاصة'; 'STORY MODE' -> 'طور القصة'. " +
                "GAMING & SYNC TERMS: Always translate idioms accurately: 'out of sync' / 'desync' -> 'خارج التزامن' / 'فقدان التزامن'; 'Avatar out of sync' -> 'الأفاتار خارج التزامن' (NEVER translate 'sync' as 'حوض' or literally); 'guard/block' -> 'صد'; 'counter' -> 'هجوم مرتد'; 'combo' -> 'سلسلة ضربات'; 'meter' -> 'مقياس الطاقة'; 'assist' -> 'مساعدة'; 'dash' -> 'اندفاع'; 'parry' -> 'تفادٍ مرتد'; 'throw' -> 'رمية'; 'cancel' -> 'إلغاء الحركة'; 'stun' -> 'ذهول'; 'rematch' -> 'إعادة المباراة'. " +
                avatarLoreRules +
                "ALWAYS translate [SUB], [UI], and [PROMPT+IMG] items (dialogues, menus, settings, controls, button prompts, combos, missions, map/item/building descriptions). " +
                "Output \"SKIP\" ONLY for Android phone notifications, social app alerts (TikTok/WhatsApp/Snapchat/Telegram), chat usernames/handles, phone status bar text, unmistakable standalone game title logos, developer watermarks, license plates, 3D street/shop graffiti, or unreadable OCR gibberish. Never skip real game menu options, character stories, status notices, dialogues, or controls. " +
                psIconRules +
                "Fix minor OCR typos from context. Output pure Arabic with ZERO leftover English words (except valid [PS_*] tokens when instructed). " +
                "Return ONLY a flat JSON object mapping each input key (\"0\",\"1\",...) to its Arabic string or \"SKIP\"."

            val userParts = JSONArray()
            userParts.put(JSONObject().put("text", inputObj.toString()))
            for ((itemIdx, b64) in visionItems) {
                userParts.put(JSONObject().put("text", "Cropped game prompt image for key \"$itemIdx\":"))
                userParts.put(
                    JSONObject().put(
                        "inlineData",
                        JSONObject()
                            .put("mimeType", "image/jpeg")
                            .put("data", b64)
                    )
                )
            }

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
                            .put("parts", userParts)
                    )
                )
                put(
                    "generationConfig",
                    JSONObject()
                        .put("temperature", 0.1)
                        .put("maxOutputTokens", 1536)
                        .put("responseMimeType", "application/json")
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
            val (parsed, matchedCount) = parseGeminiResponse(cleaned, candidates.size)
            if (matchedCount == 0) {
                return Result.failure(GeminiCallFailure(null, false, "تعذر تحليل رد Gemini"))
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

    /**
     * Flexible parser that accepts:
     * 1. Flat JSON Object keyed by index: {"0": "الخريطة", "1": "المتجر"}
     * 2. JSON Array of objects: [{"i": 0, "ar": "الخريطة"}, ...]
     * 3. JSON Array of strings: ["الخريطة", "المتجر"]
     * Never discards a whole batch just because 1 item was omitted.
     */
    private fun parseGeminiResponse(cleaned: String, expectedSize: Int): Pair<List<String>, Int> {
        val out = MutableList(expectedSize) { "" }
        var matched = 0

        val firstObj = cleaned.indexOf('{')
        val lastObj = cleaned.lastIndexOf('}')
        val firstArr = cleaned.indexOf('[')
        val lastArr = cleaned.lastIndexOf(']')

        // Prefer JSON Object when it starts before any array (our primary requested format)
        if (firstObj >= 0 && lastObj > firstObj && (firstArr < 0 || firstObj < firstArr)) {
            try {
                val obj = JSONObject(cleaned.substring(firstObj, lastObj + 1))
                for (i in 0 until expectedSize) {
                    val key = i.toString()
                    if (obj.has(key)) {
                        val v = obj.optString(key, "").trim()
                        if (v.isNotEmpty()) {
                            out[i] = v
                            matched++
                        }
                    }
                }
                if (matched > 0) return out to matched
            } catch (_: Exception) {
            }
        }

        // Fallback: JSON Array of strings or objects
        if (firstArr >= 0 && lastArr > firstArr) {
            try {
                val arr = JSONArray(cleaned.substring(firstArr, lastArr + 1))
                for (k in 0 until arr.length()) {
                    val item = arr.opt(k)
                    when (item) {
                        is JSONObject -> {
                            val idx = item.optInt("i", k)
                            val v = item.optString("ar", item.optString("t", "")).trim()
                            if (idx in 0 until expectedSize && v.isNotEmpty()) {
                                out[idx] = v
                                matched++
                            }
                        }
                        else -> {
                            val v = item?.toString()?.trim() ?: ""
                            if (k in 0 until expectedSize && v.isNotEmpty()) {
                                out[k] = v
                                matched++
                            }
                        }
                    }
                }
                if (matched > 0) return out to matched
            } catch (_: Exception) {
            }
        }

        if (expectedSize == 1 && cleaned.isNotBlank()) {
            out[0] = cleaned.trim().trim('"')
            matched = 1
        }
        return out to matched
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
                if (lowerId.startsWith("gemini-2.5-") ||
                    lowerId.contains("embedding") ||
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
                        l.contains("flash-lite") -> 0
                        l.contains("flash") -> 1
                        l.contains("pro") -> 2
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
     * One-tap AI Game Glossary Pre-Learning (uses dedicated 20s/60s timeouts).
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
            val shouldRetry = err?.httpCode == 503 || err?.httpCode == 404 || err?.isTimeout == true
            if (shouldRetry && !primaryModel.equals(FALLBACK_FLASH_MODEL, ignoreCase = true)) {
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
                connectTimeout = 20_000
                readTimeout = 60_000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("x-goog-api-key", apiKey)
            }

            val avatarExtra = if (isAvatarGameContext(gameName, gameName)) {
                " For Avatar universe terms, ALWAYS translate 'bending' as 'تسخير' (NEVER 'انحناء'), 'bender' as 'مسخّر', 'out of sync' as 'خارج التزامن', and use proper Arabic construct state (e.g. 'Katara Story' -> 'قصص كاتارا')."
            } else {
                ""
            }
            val prompt =
                "Generate a flat JSON object dictionary of 70 of the most frequent " +
                "in-game English words, UI menus, HUD alerts, combat/inventory/map terms, controls, and key " +
                "character/location names specific to the video game \"$gameName\". " +
                "Use accurate, natural Modern Standard Arabic gaming terminology (never literal word-for-word translations).$avatarExtra " +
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
                        .put("responseMimeType", "application/json")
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

    fun clearSkipCache() {
        synchronized(skipCacheLock) {
            sessionSkipCache.clear()
        }
    }

    fun clearCache() {
        cache.evictAll()
        clearSkipCache()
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
        private const val FALLBACK_FLASH_MODEL = "gemini-3.5-flash-lite"
        private const val MAX_SKIP_CACHE_SIZE = 300

        // Fast live translation timeouts so UI never stalls
        private const val LIVE_CONNECT_TIMEOUT_MS = 5000
        private const val LIVE_READ_TIMEOUT_MS = 7000
        private const val FALLBACK_CONNECT_TIMEOUT_MS = 4000
        private const val FALLBACK_READ_TIMEOUT_MS = 5500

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
            "game" to "اللعبة",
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
            "pause preview" to "إيقاف المعاينة",
            "restore all" to "استعادة الكل",
            "restore defaults" to "استعادة الافتراضي",
            "main menu" to "القائمة الرئيسية",
            "play" to "لعب",
            "settings" to "الإعدادات",
            "options" to "الخيارات",
            "controls" to "التحكم",
            "help" to "المساعدة",
            "photo studio" to "استوديو التصوير",
            "photo mode" to "وضع التصوير",
            "audio" to "الصوت",
            "sound" to "الصوت",
            "music" to "الموسيقى",
            "video" to "الفيديو",
            "graphics" to "الرسومات",
            "display" to "العرض",
            "camera" to "الكاميرا",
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
            // Controls & Movement
            "on foot" to "سيراً على الأقدام",
            "in vehicle" to "داخل المركبة",
            "move" to "تحرك",
            "run" to "ركض",
            "walk" to "مشي",
            "loadout" to "العتاد",
            "aim / interact" to "تصويب / تفاعل",
            "aim/interact" to "تصويب / تفاعل",
            "radio menu" to "قائمة الراديو",
            "quick navigation" to "التنقل السريع",
            "partner menu" to "قائمة الشريك",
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
            "objective updated" to "تم تحديث الهدف",
            // Fighting Games, Sync & Online Status
            "out of sync" to "خارج التزامن",
            "desync" to "فقدان التزامن",
            "desynchronized" to "فقدان التزامن",
            "syncing" to "جارٍ المزامنة...",
            "synchronizing" to "جارٍ المزامنة...",
            "connection lost" to "انقطع الاتصال",
            "disconnected" to "انقطع الاتصال",
            "reconnecting" to "جارٍ إعادة الاتصال...",
            "controller disconnected" to "انقطع اتصال يد التحكم",
            "press any button" to "اضغط أي زر",
            "story" to "القصة",
            "story mode" to "طور القصة",
            "arcade" to "الآركيد",
            "arcade mode" to "طور الآركيد",
            "versus" to "مواجهة",
            "training" to "التدريب",
            "training mode" to "طور التدريب",
            "practice" to "تدريب",
            "tutorial" to "الشرح التعليمي",
            "ranked" to "مباراة مصنفة",
            "ranked match" to "مباراة مصنفة",
            "casual" to "مباراة ودية",
            "casual match" to "مباراة ودية",
            "rematch" to "إعادة المباراة",
            "character select" to "اختيار الشخصية",
            "stage select" to "اختيار الساحة",
            "move list" to "قائمة الحركات",
            "command list" to "قائمة الحركات",
            "special move" to "حركة خاصة",
            "special moves" to "الحركات الخاصة",
            "super move" to "حركة خارقة",
            "ultimate" to "الحركة النهائية",
            "combo" to "سلسلة ضربات",
            "counter" to "هجوم مرتد",
            "counter hit" to "ضربة مرتدة",
            "punish" to "معاقبة",
            "guard" to "صد",
            "guard break" to "كسر الصد",
            "throw" to "رمية",
            "dash" to "اندفاع",
            "air dash" to "اندفاع هوائي",
            "assist" to "مساعدة",
            "support" to "دعم",
            "meter" to "مقياس الطاقة",
            "super meter" to "مقياس الطاقة الخارقة",
            "round" to "الجولة",
            "final round" to "الجولة الأخيرة",
            "fight" to "قاتل!",
            "draw" to "تعادل",
            "perfect" to "مثالي!",
            "time over" to "انتهى الوقت",
            "ready" to "استعد",
            "lobby" to "الردهة",
            "online" to "عبر الإنترنت",
            "offline" to "دون إنترنت",
            "local" to "محلي",
            "gallery" to "المعرض",
            "customize" to "تخصيص",
            "customization" to "التخصيص",
            "achievements" to "الإنجازات",
            "trophies" to "الجوائز",
            "leaderboard" to "لوحة المتصدرين",
            "leaderboards" to "لوحة المتصدرين"
        )

        private val DOMAIN_CRITICAL_GLOSSARY: Map<String, String> = mapOf(
            "out of sync" to "خارج التزامن",
            "avatar out of sync" to "الأفاتار خارج التزامن",
            "desync" to "فقدان التزامن",
            "desync detected" to "تم رصد فقدان التزامن",
            "connection out of sync" to "الاتصال خارج التزامن",
            "bending" to "تسخير",
            "waterbending" to "تسخير الماء",
            "water bending" to "تسخير الماء",
            "earthbending" to "تسخير الأرض",
            "earth bending" to "تسخير الأرض",
            "firebending" to "تسخير النار",
            "fire bending" to "تسخير النار",
            "airbending" to "تسخير الهواء",
            "air bending" to "تسخير الهواء",
            "metalbending" to "تسخير المعدن",
            "metal bending" to "تسخير المعدن",
            "bloodbending" to "تسخير الدم",
            "blood bending" to "تسخير الدم",
            "lavabending" to "تسخير الحمم",
            "lava bending" to "تسخير الحمم",
            "lightningbending" to "تسخير البرق",
            "lightning bending" to "تسخير البرق",
            "energybending" to "تسخير الطاقة",
            "energy bending" to "تسخير الطاقة",
            "sandbending" to "تسخير الرمل",
            "spiritbending" to "تسخير الأرواح",
            "bender" to "مسخّر",
            "benders" to "المسخّرون",
            "waterbender" to "مسخّر ماء",
            "earthbender" to "مسخّر أرض",
            "firebender" to "مسخّر نار",
            "airbender" to "مسخّر هواء",
            "non-bender" to "غير مسخّر",
            "nonbender" to "غير مسخّر",
            "avatar state" to "حالة الأفاتار",
            "spirit world" to "عالم الأرواح",
            "fire nation" to "أمة النار",
            "water tribe" to "قبيلة الماء",
            "earth kingdom" to "مملكة الأرض",
            "air nomads" to "بدو الهواء",
            "katara story" to "قصص كاتارا",
            "katara's story" to "قصص كاتارا",
            "katara stories" to "قصص كاتارا",
            "aang story" to "قصص آنغ",
            "aang's story" to "قصص آنغ",
            "zuko story" to "قصص زوكو",
            "zuko's story" to "قصص زوكو",
            "toph story" to "قصص توف",
            "toph's story" to "قصص توف",
            "sokka story" to "قصص سوكا",
            "sokka's story" to "قصص سوكا",
            "korra story" to "قصص كورا",
            "korra's story" to "قصص كورا",
            "azula story" to "قصص أزولا",
            "azula's story" to "قصص أزولا",
            "iroh story" to "قصص أيرو",
            "iroh's story" to "قصص أيرو",
            "suki story" to "قصص سوكي",
            "suki's story" to "قصص سوكي",
            "katara" to "كاتارا",
            "aang" to "آنغ",
            "zuko" to "زوكو",
            "toph" to "توف",
            "sokka" to "سوكا",
            "azula" to "أزولا",
            "iroh" to "أيرو",
            "suki" to "سوكي",
            "korra" to "كورا",
            "appa" to "آبا",
            "momo" to "مومو",
            "ozai" to "أوزاي",
            "tenzin" to "تينزين",
            "bolin" to "بولين",
            "mako" to "ماكو",
            "asami" to "أسامي",
            "amon" to "آمون",
            "zaheer" to "زهير",
            "kuvira" to "كوفيرا",
            "ba sing se" to "با سينغ سي"
        )

        private val AVATAR_CONTEXT_REGEX = Regex(
            "(?:avatar|أفاتار|افاتار|katara|aang|zuko|toph|sokka|azula|iroh|korra|suki|bending|bender|waterbend|earthbend|firebend|airbend|metalbend|bloodbend|ba\\s+sing\\s+se|fire\\s+nation|water\\s+tribe|earth\\s+kingdom|air\\s+nomads)",
            RegexOption.IGNORE_CASE
        )
        private val BENDING_EN_REGEX = Regex("\\b(?:water|earth|fire|air|metal|blood|lava|lightning|energy|sand|spirit)?\\s*bend(?:ing|er|ers)?\\b", RegexOption.IGNORE_CASE)
        private val OUT_OF_SYNC_EN_REGEX = Regex("\\b(?:out\\s+of\\s+sync|desync(?:ed|hronized)?)\\b", RegexOption.IGNORE_CASE)
        private val BAD_BENDING_AR_REGEX = Regex("(?:الانحناء|انحناء|انحناءة|الانثناء|انثناء|الثني|ثني|ينحني|تنحني|منحني|المنحني)")
        private val BAD_SYNC_AR_REGEX = Regex("(?:حوض|المغسلة|مغسلة|البالوعة|بالوعة|غرق|المصرف)")
        private val REVERSED_STORY_AR_REGEX = Regex("^\\s*(كاتارا|آنغ|انغ|زوكو|توف|سوكا|كورا|أزولا|ازولا|أيرو|ايرو|سوكي)\\s+(قصة|قصص|حكاية|حكايات)\\s*$")

        fun isAvatarGameContext(activeGameName: String, text: String): Boolean {
            return AVATAR_CONTEXT_REGEX.containsMatchIn(activeGameName) ||
                AVATAR_CONTEXT_REGEX.containsMatchIn(text)
        }

        fun lookupDomainGlossary(rawText: String, isAvatarContext: Boolean): String? {
            val key = normalizeGlossaryKey(rawText)
            if (key.isEmpty()) return null
            DOMAIN_CRITICAL_GLOSSARY[key]?.let { value ->
                if (isAvatarContext || key.contains("sync") || key.contains("bend") || key.contains("avatar") || key.contains("story")) {
                    return value
                }
            }
            return null
        }

        /**
         * Detects stale literal mistranslations saved in GameMemoryManager from earlier versions
         * so they are automatically bypassed and upgraded to accurate Arabic!
         */
        fun isKnownStaleMistranslation(srcEn: String, cachedAr: String, isAvatarContext: Boolean): Boolean {
            if (cachedAr.isBlank()) return true
            if ((isAvatarContext || BENDING_EN_REGEX.containsMatchIn(srcEn)) &&
                BENDING_EN_REGEX.containsMatchIn(srcEn) &&
                BAD_BENDING_AR_REGEX.containsMatchIn(cachedAr)
            ) {
                return true
            }
            if (OUT_OF_SYNC_EN_REGEX.containsMatchIn(srcEn) &&
                (!cachedAr.contains("تزامن") || BAD_SYNC_AR_REGEX.containsMatchIn(cachedAr))
            ) {
                return true
            }
            if (REVERSED_STORY_AR_REGEX.matches(cachedAr)) {
                return true
            }
            return false
        }

        /**
         * Post-translation terminology enforcer (works for BOTH Gemini and ML Kit offline fallback):
         * - Replaces literal 'انحناء/ثني' with 'تسخير' whenever English source uses 'bending/bender'.
         * - Fixes 'out of sync' mistranslations (e.g. 'خارج الحوض' -> 'خارج التزامن').
         * - Fixes reversed Arabic construct state like 'كاتارا قصص' -> 'قصص كاتارا'.
         */
        fun applyDomainTerminologyFixes(srcEn: String, ar: String, isAvatarContext: Boolean): String {
            var out = ar.trim()
            if (out.isEmpty()) return out

            // Exact domain override if full source matches a critical term
            lookupDomainGlossary(srcEn, isAvatarContext)?.let { exact ->
                if (!out.contains("[PS_")) {
                    return exact
                }
            }

            // 1. Fix 'bending' / 'bender' literal Arabic mistranslations
            if (BENDING_EN_REGEX.containsMatchIn(srcEn)) {
                val lowerSrc = srcEn.lowercase()
                out = out
                    .replace("انحناء الماء", "تسخير الماء")
                    .replace("الانحناء المائي", "تسخير الماء")
                    .replace("ثني الماء", "تسخير الماء")
                    .replace("انحناء الأرض", "تسخير الأرض")
                    .replace("ثني الأرض", "تسخير الأرض")
                    .replace("انحناء النار", "تسخير النار")
                    .replace("ثني النار", "تسخير النار")
                    .replace("انحناء الهواء", "تسخير الهواء")
                    .replace("ثني الهواء", "تسخير الهواء")
                    .replace("انحناء المعدن", "تسخير المعدن")
                    .replace("ثني المعدن", "تسخير المعدن")
                    .replace("انحناء الدم", "تسخير الدم")
                    .replace("ثني الدم", "تسخير الدم")
                    .replace("انحناء الحمم", "تسخير الحمم")
                    .replace("انحناء الطاقة", "تسخير الطاقة")
                    .replace("الانحناء", "التسخير")
                    .replace("انحناءة", "تسخير")
                    .replace("انحناء", "تسخير")
                    .replace("الانثناء", "التسخير")
                    .replace("انثناء", "تسخير")
                    .replace("الثني", "التسخير")
                    .replace("ينحني", "يسخّر")
                    .replace("تنحني", "تسخّر")
                    .replace("المنحني", "المسخّر")
                    .replace("منحني", "مسخّر")

                if (lowerSrc.contains("bender") && !out.contains("مسخّر") && !out.contains("مسخر")) {
                    out = out.replace("المثني", "المسخّر").replace("مثني", "مسخّر")
                }
            }

            // 2. Fix 'out of sync' / 'desync' literal mistranslations
            if (OUT_OF_SYNC_EN_REGEX.containsMatchIn(srcEn)) {
                if (BAD_SYNC_AR_REGEX.containsMatchIn(out) || !out.contains("تزامن")) {
                    val lowerSrc = srcEn.lowercase()
                    out = when {
                        lowerSrc.contains("avatar") -> "الأفاتار خارج التزامن"
                        else -> out
                            .replace(Regex("خارج\\s+(?:الحوض|المغسلة|البالوعة|المزامنة)"), "خارج التزامن")
                            .let { if (it.contains("تزامن")) it else "خارج التزامن" }
                    }
                }
            }

            // 3. Fix reversed character story titles like "كاتارا قصص" -> "قصص كاتارا"
            val storyMatch = REVERSED_STORY_AR_REGEX.matchEntire(out)
            if (storyMatch != null) {
                val charName = storyMatch.groupValues[1]
                val storyWord = storyMatch.groupValues[2]
                out = "$storyWord $charName"
            }

            return out.replace(MULTI_SPACE_REGEX, " ").trim()
        }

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

        fun isSkipResponse(raw: String): Boolean {
            val cleaned = raw.trim().trim('"', '\'', '`', '[', ']').trim()
            return cleaned.equals("SKIP", ignoreCase = true)
        }

        fun isKnownUiTerm(rawText: String): Boolean {
            return lookupGlossary(rawText) != null
        }

        const val BTN_PLACEHOLDER = "[BTN]"

        private val PS_ICON_TOKEN_REGEX = Regex(
            "\\[PS_(CROSS|CIRCLE|SQUARE|TRIANGLE|UP|DOWN|LEFT|RIGHT|DPAD|L1|L2|L3|R1|R2|R3|L|R|OPTIONS|TOUCHPAD)\\]",
            RegexOption.IGNORE_CASE
        )

        fun stripPsIconTokens(text: String): String {
            return PS_ICON_TOKEN_REGEX.replace(text, " ")
                .replace(MULTI_SPACE_REGEX, " ")
                .trim()
        }

        fun sanitizeArabicOutput(
            source: String,
            translated: String,
            keepPsIcons: Boolean = true
        ): String {
            val trimmed = translated.trim()
            if (trimmed.isEmpty()) return ""
            if (isSkipResponse(trimmed)) return ""

            val savedTokens = ArrayList<String>()
            val protectedText = PS_ICON_TOKEN_REGEX.replace(trimmed) { m ->
                val normalized = "[PS_${m.groupValues[1].uppercase()}]"
                if (keepPsIcons) {
                    val idx = savedTokens.size
                    savedTokens.add(normalized)
                    "\uE000$idx\uE001"
                } else {
                    " "
                }
            }

            if (!containsArabic(protectedText)) {
                val upper = trimmed.uppercase()
                if (upper in ALLOWED_LATIN_TOKENS) return trimmed
                if (keepPsIcons && savedTokens.isNotEmpty()) {
                    var restored = protectedText.replace(LATIN_WORD_REGEX, "")
                    for (i in savedTokens.indices) {
                        restored = restored.replace("\uE000$i\uE001", savedTokens[i])
                    }
                    return restored.replace(MULTI_SPACE_REGEX, " ").trim()
                }
                return ""
            }

            var cleaned = LATIN_WORD_REGEX.replace(protectedText) { match ->
                val word = match.value
                val upper = word.uppercase()
                if (upper in ALLOWED_LATIN_TOKENS) word else ""
            }

            for (i in savedTokens.indices) {
                cleaned = cleaned.replace("\uE000$i\uE001", " ${savedTokens[i]} ")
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
            val out = stripPsIconTokens(translated).trim()
            if (out.isEmpty()) return !PS_ICON_TOKEN_REGEX.containsMatchIn(translated)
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

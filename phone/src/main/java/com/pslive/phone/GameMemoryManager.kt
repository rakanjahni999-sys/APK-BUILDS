package com.pslive.phone

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

class GameMemoryManager private constructor(
    context: Context,
    private val prefs: Prefs
) {
    data class MemoryEntry(
        val en: String,
        val norm: String,
        val ar: String,
        val source: String,
        val hits: Int,
        val updatedAt: Long
    )

    data class MemoryLookupResult(
        val ar: String,
        val sourceLabel: String,
        val entrySource: String,
        val isGlobal: Boolean
    )

    data class MemoryStats(
        val gameName: String = "",
        val gameCount: Int = 0,
        val globalCount: Int = 0,
        val sessionHits: Int = 0
    )

    private val appContext = context.applicationContext
    private val memoryDir = File(appContext.filesDir, MEMORY_DIR_NAME).apply {
        if (!exists()) mkdirs()
    }

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val fileLock = Any()
    private var flushJob: Job? = null

    private val activeGameMap = ConcurrentHashMap<String, MemoryEntry>()
    private val globalMap = ConcurrentHashMap<String, MemoryEntry>()

    private val gameDirty = AtomicBoolean(false)
    private val globalDirty = AtomicBoolean(false)
    private val sessionCacheHits = AtomicInteger(0)

    @Volatile
    private var activeSlug: String = slugifyGameName(prefs.activeGameName)

    private val _statsFlow = MutableStateFlow(
        MemoryStats(
            gameName = displayGameName(prefs.activeGameName),
            gameCount = 0,
            globalCount = 0,
            sessionHits = 0
        )
    )
    val statsFlow: StateFlow<MemoryStats> = _statsFlow.asStateFlow()

    init {
        loadAllFromDisk()
    }

    private fun loadAllFromDisk() {
        synchronized(fileLock) {
            if (!memoryDir.exists()) memoryDir.mkdirs()
            activeSlug = slugifyGameName(prefs.activeGameName)
            loadMapFromFile(globalFile(), globalMap, MAX_GLOBAL_ENTRIES)
            loadMapFromFile(gameFile(activeSlug), activeGameMap, MAX_GAME_ENTRIES)
            gameDirty.set(false)
            globalDirty.set(false)
        }
        emitStats()
    }

    private fun loadMapFromFile(
        file: File,
        target: ConcurrentHashMap<String, MemoryEntry>,
        maxEntries: Int
    ) {
        target.clear()
        if (!file.exists() || !file.isFile) return
        try {
            val raw = file.readText(Charsets.UTF_8).trim()
            if (raw.isEmpty()) return
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val en = obj.optString("en", "").trim()
                val rawNorm = obj.optString("norm", "").trim()
                val norm = if (rawNorm.isNotEmpty()) rawNorm else normalizeKey(en)
                val ar = obj.optString("ar", "").trim()
                val source = obj.optString("source", SOURCE_MLKIT).trim().ifBlank { SOURCE_MLKIT }
                val hits = obj.optInt("hits", 1).coerceAtLeast(1)
                val updatedAt = obj.optLong("updatedAt", System.currentTimeMillis())
                if (norm.isNotEmpty() && ar.isNotEmpty() && isCleanArabicForMemory(en, ar)) {
                    target[norm] = MemoryEntry(
                        en = en.ifBlank { norm },
                        norm = norm,
                        ar = ar,
                        source = normalizeSourceCode(source),
                        hits = hits,
                        updatedAt = updatedAt
                    )
                }
            }
            enforceCapLocked(target, maxEntries)
        } catch (_: Exception) {
            // Leave target empty/partial if JSON file was corrupted
        }
    }

    fun activeGameName(): String = prefs.activeGameName

    fun currentGameSlug(): String = activeSlug

    fun displayGameName(raw: String = prefs.activeGameName): String {
        val clean = raw.trim()
        return if (clean.isEmpty()) "عام" else clean
    }

    fun getRecentGames(): List<String> = prefs.getRecentGames()

    fun getStats(): MemoryStats = _statsFlow.value

    fun setActiveGame(rawName: String) {
        val clean = rawName.trim()
        val newSlug = slugifyGameName(clean)
        synchronized(fileLock) {
            flushLocked()
            prefs.activeGameName = clean
            if (clean.isNotEmpty()) {
                prefs.addRecentGame(clean)
            }
            activeSlug = newSlug
            loadMapFromFile(gameFile(activeSlug), activeGameMap, MAX_GAME_ENTRIES)
            gameDirty.set(false)
        }
        emitStats()
    }

    fun clearActiveGameMemory() {
        synchronized(fileLock) {
            activeGameMap.clear()
            gameDirty.set(false)
            val file = gameFile(activeSlug)
            try {
                if (file.exists()) file.delete()
            } catch (_: Exception) {
            }
            val tmp = File(memoryDir, "${file.name}.tmp")
            try {
                if (tmp.exists()) tmp.delete()
            } catch (_: Exception) {
            }
        }
        emitStats()
    }

    fun lookup(rawText: String, isAiMode: Boolean): MemoryLookupResult? {
        return lookupActiveGame(rawText, isAiMode) ?: lookupGlobal(rawText, isAiMode)
    }

    fun lookupActiveGame(rawText: String, isAiMode: Boolean): MemoryLookupResult? {
        val norm = normalizeKey(rawText)
        if (norm.isEmpty()) return null
        val entry = findEntry(activeGameMap, norm, GAME_FUZZY_THRESHOLD) ?: return null
        // Self-healing rule: in AI mode, upgrade old ML Kit entries once via Gemini
        if (isAiMode && entry.source == SOURCE_MLKIT) {
            return null
        }
        bumpHit(activeGameMap, entry, isGlobal = false)
        sessionCacheHits.incrementAndGet()
        emitStats()
        return MemoryLookupResult(
            ar = entry.ar,
            sourceLabel = LABEL_GAME_MEMORY,
            entrySource = entry.source,
            isGlobal = false
        )
    }

    fun lookupGlobal(rawText: String, isAiMode: Boolean): MemoryLookupResult? {
        val norm = normalizeKey(rawText)
        if (norm.isEmpty()) return null
        val entry = findEntry(globalMap, norm, GLOBAL_FUZZY_THRESHOLD) ?: return null
        // Self-healing rule: in AI mode, upgrade old ML Kit entries once via Gemini
        if (isAiMode && entry.source == SOURCE_MLKIT) {
            return null
        }
        bumpHit(globalMap, entry, isGlobal = true)
        sessionCacheHits.incrementAndGet()
        emitStats()
        return MemoryLookupResult(
            ar = entry.ar,
            sourceLabel = LABEL_GLOBAL_MEMORY,
            entrySource = entry.source,
            isGlobal = true
        )
    }

    private fun findEntry(
        map: ConcurrentHashMap<String, MemoryEntry>,
        norm: String,
        fuzzyThreshold: Float
    ): MemoryEntry? {
        if (map.isEmpty()) return null
        // 1. O(1) exact normalized hit
        map[norm]?.let { return it }

        // 2. Fuzzy Levenshtein hit (guarded for short strings and performance)
        if (norm.length < MIN_FUZZY_LENGTH) return null
        val maxLenDiff = max(2, (norm.length * (1f - fuzzyThreshold) + 1f).toInt())

        var bestEntry: MemoryEntry? = null
        var bestScore = fuzzyThreshold

        for (candidate in map.values) {
            val cNorm = candidate.norm
            if (cNorm.length < MIN_FUZZY_LENGTH) continue
            if (abs(cNorm.length - norm.length) > maxLenDiff) continue
            val score = similarity(norm, cNorm)
            if (score >= bestScore) {
                if (bestEntry == null || score > bestScore ||
                    (score == bestScore && sourceRank(candidate.source) > sourceRank(bestEntry.source))
                ) {
                    bestScore = score
                    bestEntry = candidate
                }
            }
        }
        return bestEntry
    }

    private fun bumpHit(
        map: ConcurrentHashMap<String, MemoryEntry>,
        entry: MemoryEntry,
        isGlobal: Boolean
    ) {
        val now = System.currentTimeMillis()
        val updated = entry.copy(
            hits = entry.hits + 1,
            updatedAt = now
        )
        map[entry.norm] = updated
        if (isGlobal) {
            globalDirty.set(true)
        } else {
            gameDirty.set(true)
            // Promote frequently repeated short gaming UI phrases to global dictionary
            if (updated.en.length <= MAX_GLOBAL_PHRASE_LEN && updated.hits >= 2) {
                promoteToGlobal(updated)
            }
        }
        scheduleDebouncedFlush()
    }

    fun record(
        en: String,
        ar: String,
        source: String,
        forceSave: Boolean = false
    ) {
        if (!forceSave && !prefs.autoLearnEnabled) return

        val cleanEn = en.trim().replace(MULTI_SPACE_REGEX, " ")
        val cleanAr = ar.trim().replace(MULTI_SPACE_REGEX, " ")
        val norm = normalizeKey(cleanEn)
        if (norm.isEmpty() || cleanEn.length > MAX_SOURCE_TEXT_LEN) return
        if (!isCleanArabicForMemory(cleanEn, cleanAr)) return

        val cleanSource = normalizeSourceCode(source)
        val now = System.currentTimeMillis()
        val existing = activeGameMap[norm]

        // Never overwrite "ai" or "pregen" with "mlkit"
        if (existing != null &&
            cleanSource == SOURCE_MLKIT &&
            (existing.source == SOURCE_AI || existing.source == SOURCE_PREGEN)
        ) {
            return
        }

        // Preserve "pregen" only if incoming is the same or lower unless upgrading from mlkit
        val nextSource = if (existing != null && sourceRank(existing.source) > sourceRank(cleanSource)) {
            existing.source
        } else {
            cleanSource
        }

        val nextEntry = MemoryEntry(
            en = cleanEn,
            norm = norm,
            ar = cleanAr,
            source = nextSource,
            hits = (existing?.hits ?: 0) + 1,
            updatedAt = now
        )
        activeGameMap[norm] = nextEntry
        if (activeGameMap.size > MAX_GAME_ENTRIES) {
            enforceCapLocked(activeGameMap, MAX_GAME_ENTRIES)
        }
        gameDirty.set(true)

        // Promote short repeated UI terms (or crisp short AI UI labels) into global memory
        if (cleanEn.length <= MAX_GLOBAL_PHRASE_LEN &&
            (nextEntry.hits >= 2 || (cleanSource == SOURCE_AI && cleanEn.length <= SHORT_AI_GLOBAL_LEN))
        ) {
            promoteToGlobal(nextEntry)
        }

        scheduleDebouncedFlush()
        emitStats()
    }

    private fun promoteToGlobal(entry: MemoryEntry) {
        if (entry.en.length > MAX_GLOBAL_PHRASE_LEN) return
        if (!isCleanArabicForMemory(entry.en, entry.ar)) return

        val existing = globalMap[entry.norm]
        // Never overwrite "ai" or "pregen" with "mlkit"
        if (existing != null &&
            entry.source == SOURCE_MLKIT &&
            (existing.source == SOURCE_AI || existing.source == SOURCE_PREGEN)
        ) {
            return
        }

        val updated = MemoryEntry(
            en = entry.en,
            norm = entry.norm,
            ar = entry.ar,
            source = if (existing != null && sourceRank(existing.source) > sourceRank(entry.source)) {
                existing.source
            } else {
                entry.source
            },
            hits = max(existing?.hits ?: 1, entry.hits),
            updatedAt = System.currentTimeMillis()
        )
        globalMap[entry.norm] = updated
        if (globalMap.size > MAX_GLOBAL_ENTRIES) {
            enforceCapLocked(globalMap, MAX_GLOBAL_ENTRIES)
        }
        globalDirty.set(true)
    }

    fun bulkSavePregen(entries: Map<String, String>): Int {
        if (entries.isEmpty()) return 0
        val now = System.currentTimeMillis()
        var saved = 0

        synchronized(fileLock) {
            for ((rawEn, rawAr) in entries) {
                val cleanEn = rawEn.trim().replace(MULTI_SPACE_REGEX, " ")
                val cleanAr = rawAr.trim().replace(MULTI_SPACE_REGEX, " ")
                val norm = normalizeKey(cleanEn)
                if (norm.isEmpty() || cleanEn.length > MAX_SOURCE_TEXT_LEN) continue
                if (!isCleanArabicForMemory(cleanEn, cleanAr)) continue

                val existing = activeGameMap[norm]
                val nextEntry = MemoryEntry(
                    en = cleanEn,
                    norm = norm,
                    ar = cleanAr,
                    source = SOURCE_PREGEN,
                    hits = max(existing?.hits ?: 1, 1),
                    updatedAt = now
                )
                activeGameMap[norm] = nextEntry
                saved++
            }
            if (activeGameMap.size > MAX_GAME_ENTRIES) {
                enforceCapLocked(activeGameMap, MAX_GAME_ENTRIES)
            }
            if (saved > 0) {
                gameDirty.set(true)
                flushLocked()
            }
        }
        emitStats()
        return saved
    }

    private fun enforceCapLocked(
        map: ConcurrentHashMap<String, MemoryEntry>,
        maxEntries: Int
    ) {
        if (map.size <= maxEntries) return
        val overflow = map.size - maxEntries
        val victims = map.values
            .sortedWith(compareBy<MemoryEntry> { it.hits }.thenBy { it.updatedAt })
            .take(overflow)
        for (v in victims) {
            map.remove(v.norm)
        }
    }

    private fun scheduleDebouncedFlush() {
        synchronized(fileLock) {
            flushJob?.cancel()
            flushJob = ioScope.launch {
                delay(FLUSH_DEBOUNCE_MS)
                synchronized(fileLock) {
                    flushLocked()
                }
            }
        }
    }

    fun flushAsync() {
        ioScope.launch {
            flushNow()
        }
    }

    fun flushNow() {
        synchronized(fileLock) {
            flushJob?.cancel()
            flushJob = null
            flushLocked()
        }
    }

    private fun flushLocked() {
        if (!memoryDir.exists()) memoryDir.mkdirs()
        if (gameDirty.compareAndSet(true, false)) {
            enforceCapLocked(activeGameMap, MAX_GAME_ENTRIES)
            val ok = writeMapAtomic(gameFile(activeSlug), activeGameMap)
            if (!ok) gameDirty.set(true)
        }
        if (globalDirty.compareAndSet(true, false)) {
            enforceCapLocked(globalMap, MAX_GLOBAL_ENTRIES)
            val ok = writeMapAtomic(globalFile(), globalMap)
            if (!ok) globalDirty.set(true)
        }
    }

    private fun writeMapAtomic(
        targetFile: File,
        map: ConcurrentHashMap<String, MemoryEntry>
    ): Boolean {
        return try {
            val arr = JSONArray()
            for (entry in map.values) {
                val obj = JSONObject()
                obj.put("en", entry.en)
                obj.put("norm", entry.norm)
                obj.put("ar", entry.ar)
                obj.put("source", entry.source)
                obj.put("hits", entry.hits)
                obj.put("updatedAt", entry.updatedAt)
                arr.put(obj)
            }
            val tmpFile = File(memoryDir, "${targetFile.name}.tmp")
            tmpFile.writeText(arr.toString(), Charsets.UTF_8)
            if (targetFile.exists()) {
                if (!tmpFile.renameTo(targetFile)) {
                    targetFile.writeText(arr.toString(), Charsets.UTF_8)
                    tmpFile.delete()
                }
            } else {
                if (!tmpFile.renameTo(targetFile)) {
                    targetFile.writeText(arr.toString(), Charsets.UTF_8)
                    tmpFile.delete()
                }
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun emitStats() {
        _statsFlow.value = MemoryStats(
            gameName = displayGameName(prefs.activeGameName),
            gameCount = activeGameMap.size,
            globalCount = globalMap.size,
            sessionHits = sessionCacheHits.get()
        )
    }

    private fun gameFile(slug: String): File = File(memoryDir, "game_${slug}.json")

    private fun globalFile(): File = File(memoryDir, GLOBAL_FILE_NAME)

    private fun normalizeSourceCode(raw: String): String {
        return when (raw.lowercase(Locale.US).trim()) {
            SOURCE_PREGEN -> SOURCE_PREGEN
            SOURCE_AI -> SOURCE_AI
            else -> SOURCE_MLKIT
        }
    }

    private fun sourceRank(source: String): Int {
        return when (source) {
            SOURCE_PREGEN -> 3
            SOURCE_AI -> 2
            else -> 1
        }
    }

    companion object {
        const val SOURCE_PREGEN = "pregen"
        const val SOURCE_AI = "ai"
        const val SOURCE_MLKIT = "mlkit"

        const val LABEL_GAME_MEMORY = "ذاكرة اللعبة (فوري)"
        const val LABEL_GLOBAL_MEMORY = "التعلّم التلقائي (فوري)"

        private const val MEMORY_DIR_NAME = "game_memory"
        private const val GLOBAL_FILE_NAME = "_global_games.json"
        private const val MAX_GAME_ENTRIES = 2500
        private const val MAX_GLOBAL_ENTRIES = 3000
        private const val MAX_GLOBAL_PHRASE_LEN = 45
        private const val SHORT_AI_GLOBAL_LEN = 28
        private const val MAX_SOURCE_TEXT_LEN = 260
        private const val GAME_FUZZY_THRESHOLD = 0.84f
        private const val GLOBAL_FUZZY_THRESHOLD = 0.88f
        private const val MIN_FUZZY_LENGTH = 4
        private const val FLUSH_DEBOUNCE_MS = 3000L

        private val MULTI_SPACE_REGEX = Regex("\\s+")
        private val NON_ALNUM_REGEX = Regex("[^a-z0-9\\s]+")
        private val UNSAFE_SLUG_REGEX = Regex("[^a-z0-9]+")
        private val LEADING_ARTIFACT_REGEX = Regex("^[\\(\\[\\{]?[△□○×✕✖◎●■▲▼◄►▸▹•·—–\\-:|+*][\\)\\]\\}]?\\s*")

        @Volatile
        private var instance: GameMemoryManager? = null

        fun getInstance(context: Context, prefs: Prefs): GameMemoryManager {
            return instance ?: synchronized(this) {
                instance ?: GameMemoryManager(context.applicationContext, prefs).also { instance = it }
            }
        }

        fun slugifyGameName(name: String): String {
            val cleaned = name.trim().lowercase(Locale.US)
            if (cleaned.isEmpty()) return "general"
            val slug = cleaned
                .replace(UNSAFE_SLUG_REGEX, "_")
                .trim('_')
                .take(48)
            return if (slug.isNotEmpty()) {
                slug
            } else {
                // Fallback deterministic hash for non-ASCII game titles
                "game_${abs(cleaned.hashCode())}"
            }
        }

        fun normalizeKey(raw: String): String {
            var s = raw.trim()
            if (s.isEmpty()) return ""
            repeat(2) {
                s = s.replace(LEADING_ARTIFACT_REGEX, "").trim()
            }
            return s.lowercase(Locale.US)
                .replace(NON_ALNUM_REGEX, " ")
                .replace(MULTI_SPACE_REGEX, " ")
                .trim()
        }

        fun isCleanArabicForMemory(en: String, ar: String): Boolean {
            val trimmedAr = ar.trim()
            if (trimmedAr.isEmpty()) return false
            if (!TranslatorEngine.containsArabic(trimmedAr)) return false
            val srcLatin = en.count { it in 'A'..'Z' || it in 'a'..'z' }
            if (srcLatin < 2) return false
            if (TranslatorEngine.isMostlyLatinGibberish(en, trimmedAr)) return false
            return true
        }

        fun similarity(a: String, b: String): Float {
            if (a == b) return 1f
            val maxLen = max(a.length, b.length)
            if (maxLen == 0) return 1f
            val dist = levenshtein(a, b)
            return (1f - dist.toFloat() / maxLen.toFloat()).coerceIn(0f, 1f)
        }

        private fun levenshtein(a: String, b: String): Int {
            val m = a.length
            val n = b.length
            if (m == 0) return n
            if (n == 0) return m
            var prev = IntArray(n + 1) { it }
            var curr = IntArray(n + 1)
            for (i in 1..m) {
                curr[0] = i
                val ca = a[i - 1]
                for (j in 1..n) {
                    val cost = if (ca == b[j - 1]) 0 else 1
                    curr[j] = min(
                        min(curr[j - 1] + 1, prev[j] + 1),
                        prev[j - 1] + cost
                    )
                }
                val tmp = prev
                prev = curr
                curr = tmp
            }
            return prev[n]
        }
    }
}

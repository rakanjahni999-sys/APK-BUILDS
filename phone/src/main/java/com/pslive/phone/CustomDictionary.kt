package com.pslive.phone

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.StringReader
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Lightweight offline custom game translation dictionary backed by internal filesDir storage.
 * Supports UTF-8 .json, .csv, .tsv, .xml, and .txt ("en = ar" or "en | ar") using only Android SDK APIs.
 */
class CustomDictionary private constructor(context: Context, private val prefs: Prefs) {

    private class DictEntry(
        val normKey: String,
        val tokens: Set<String>,
        val arabic: String
    )

    private val appContext = context.applicationContext
    private val storageFile = File(appContext.filesDir, INTERNAL_FILE_NAME)
    private val lock = Any()

    @Volatile
    private var exactMap: Map<String, String> = emptyMap()

    @Volatile
    private var entriesByWordCount: Map<Int, List<DictEntry>> = emptyMap()

    @Volatile
    private var entryCount: Int = 0

    init {
        reloadFromInternalStorage()
    }

    fun count(): Int = entryCount

    fun fileName(): String = prefs.customDictName

    fun isEnabled(): Boolean = prefs.customDictEnabled && entryCount > 0

    fun lookup(rawOcrText: String): String? {
        if (!prefs.customDictEnabled) return null
        val norm = normalizeText(rawOcrText)
        if (norm.length < 2) return null

        val map = exactMap
        if (map.isEmpty()) return null

        // 1. Exact normalized match (O(1), 0ms)
        map[norm]?.let { return it }

        // 2. Fuzzy match (normalized Levenshtein or token overlap >= 78%)
        val queryTokens = tokenize(norm)
        val qWordCount = queryTokens.size
        if (qWordCount == 0) return null

        val buckets = entriesByWordCount
        var bestScore = FUZZY_MATCH_THRESHOLD - 0.0001f
        var bestArabic: String? = null

        val minWc = max(1, qWordCount - 2)
        val maxWc = qWordCount + 2
        val qLen = norm.length

        for (wc in minWc..maxWc) {
            val bucket = buckets[wc] ?: continue
            for (entry in bucket) {
                val lenRatio = min(qLen, entry.normKey.length).toFloat() /
                    max(1, max(qLen, entry.normKey.length)).toFloat()
                if (lenRatio < 0.60f) continue

                val tokenOverlap = computeTokenOverlap(queryTokens, entry.tokens)
                val quickPass = tokenOverlap >= 0.50f ||
                    abs(qLen - entry.normKey.length) <= max(2, (qLen * 0.25f).toInt())
                if (!quickPass) continue

                val levSim = if (lenRatio >= 0.72f) {
                    levenshteinSimilarity(norm, entry.normKey)
                } else {
                    0f
                }

                // Require high similarity on either full Levenshtein OR strong token overlap (with close length)
                val combinedScore = max(levSim, if (lenRatio >= 0.72f) tokenOverlap else 0f)
                if (combinedScore >= FUZZY_MATCH_THRESHOLD && combinedScore > bestScore) {
                    bestScore = combinedScore
                    bestArabic = entry.arabic
                    if (combinedScore >= 0.98f) return bestArabic
                }
            }
        }
        return bestArabic
    }

    fun importFromUri(uri: Uri): Result<Pair<String, Int>> {
        return try {
            val displayName = resolveDisplayName(uri).ifBlank { "translation_dict" }
            val ext = displayName.substringAfterLast('.', "").lowercase()
            val rawText = appContext.contentResolver.openInputStream(uri)?.use { stream ->
                BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() }
            } ?: return Result.failure(IllegalStateException("تعذر فتح الملف المحدد"))

            val cleanedContent = rawText.removePrefix("\uFEFF")
            val parsed = parseDictionaryContent(cleanedContent, ext)
            if (parsed.isEmpty()) {
                return Result.failure(IllegalStateException("لم يُعثر على أزواج (إنجليزي ← عربي) صالحة داخل الملف"))
            }

            saveInternalAndSwap(parsed, displayName)
            Result.success(displayName to parsed.size)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun deleteDictionary() {
        synchronized(lock) {
            try {
                if (storageFile.exists()) storageFile.delete()
            } catch (_: Exception) {
            }
            exactMap = emptyMap()
            entriesByWordCount = emptyMap()
            entryCount = 0
            prefs.customDictName = ""
            prefs.customDictCount = 0
            prefs.customDictEnabled = false
        }
    }

    private fun saveInternalAndSwap(entries: Map<String, String>, displayName: String) {
        synchronized(lock) {
            val tmpFile = File(appContext.filesDir, "$INTERNAL_FILE_NAME.tmp")
            tmpFile.bufferedWriter(Charsets.UTF_8).use { writer ->
                for ((normKey, ar) in entries) {
                    val safeKey = normKey.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ').trim()
                    val safeAr = ar.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ').trim()
                    if (safeKey.isNotEmpty() && safeAr.isNotEmpty()) {
                        writer.write(safeKey)
                        writer.write("\t")
                        writer.write(safeAr)
                        writer.newLine()
                    }
                }
            }
            if (storageFile.exists()) storageFile.delete()
            if (!tmpFile.renameTo(storageFile)) {
                tmpFile.copyTo(storageFile, overwrite = true)
                tmpFile.delete()
            }
            indexEntriesLocked(entries)
            prefs.customDictName = displayName
            prefs.customDictCount = entryCount
            prefs.customDictEnabled = true
        }
    }

    private fun reloadFromInternalStorage() {
        synchronized(lock) {
            if (!storageFile.exists()) {
                exactMap = emptyMap()
                entriesByWordCount = emptyMap()
                entryCount = 0
                return
            }
            try {
                val loaded = LinkedHashMap<String, String>()
                storageFile.bufferedReader(Charsets.UTF_8).use { reader ->
                    var line = reader.readLine()
                    while (line != null) {
                        val tabIdx = line.indexOf('\t')
                        if (tabIdx > 0 && tabIdx + 1 < line.length) {
                            val k = line.substring(0, tabIdx).trim()
                            val v = line.substring(tabIdx + 1).trim()
                            if (k.isNotEmpty() && v.isNotEmpty()) {
                                loaded[k] = v
                            }
                        }
                        line = reader.readLine()
                    }
                }
                indexEntriesLocked(loaded)
                prefs.customDictCount = entryCount
            } catch (_: Exception) {
                exactMap = emptyMap()
                entriesByWordCount = emptyMap()
                entryCount = 0
            }
        }
    }

    private fun indexEntriesLocked(loaded: Map<String, String>) {
        val buckets = HashMap<Int, MutableList<DictEntry>>()
        for ((k, ar) in loaded) {
            val tokens = tokenize(k)
            if (tokens.isEmpty()) continue
            val entry = DictEntry(normKey = k, tokens = tokens, arabic = ar)
            val list = buckets.getOrPut(tokens.size) { mutableListOf() }
            list.add(entry)
        }
        exactMap = loaded
        entriesByWordCount = buckets
        entryCount = loaded.size
    }

    private fun parseDictionaryContent(content: String, ext: String): Map<String, String> {
        val trimmed = content.trim()
        if (trimmed.isEmpty()) return emptyMap()
        return when {
            ext == "json" || trimmed.startsWith("{") || trimmed.startsWith("[") -> parseJson(trimmed)
            ext == "xml" || trimmed.startsWith("<") -> parseXml(trimmed)
            ext == "tsv" -> parseDelimitedLines(trimmed, '\t')
            ext == "csv" -> parseCsv(trimmed)
            else -> parseTxtOrAuto(trimmed)
        }
    }

    private fun parseJson(text: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        if (text.startsWith("{")) {
            val obj = JSONObject(text)
            val keys = obj.keys()
            while (keys.hasNext()) {
                val rawKey = keys.next()
                val v = obj.opt(rawKey)
                when (v) {
                    is String -> putPair(out, rawKey, v)
                    is JSONObject -> {
                        val en = v.optString("en", v.optString("source", v.optString("english", rawKey)))
                        val ar = v.optString("ar", v.optString("target", v.optString("arabic", "")))
                        putPair(out, en, ar)
                    }
                    is JSONArray -> {
                        // Support wrapper objects like { "entries": [ ... ] }
                        parseJsonArray(v, out)
                    }
                }
            }
        } else if (text.startsWith("[")) {
            parseJsonArray(JSONArray(text), out)
        }
        return out
    }

    private fun parseJsonArray(arr: JSONArray, out: MutableMap<String, String>) {
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val en = obj.optString(
                "en",
                obj.optString("source", obj.optString("english", obj.optString("src", obj.optString("key", ""))))
            )
            val ar = obj.optString(
                "ar",
                obj.optString("target", obj.optString("arabic", obj.optString("translation", obj.optString("value", ""))))
            )
            putPair(out, en, ar)
        }
    }

    private fun parseXml(text: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        val factory = XmlPullParserFactory.newInstance().apply { isNamespaceAware = false }
        val parser = factory.newPullParser()
        parser.setInput(StringReader(text))

        var currentTag = ""
        var attrEn = ""
        var attrAr = ""
        var pendingSource = ""
        var pendingTarget = ""
        var insideStringTag = false
        var stringAttrName = ""

        var eventType = parser.eventType
        while (eventType != XmlPullParser.END_DOCUMENT) {
            when (eventType) {
                XmlPullParser.START_TAG -> {
                    currentTag = parser.name.lowercase()
                    attrEn = ""
                    attrAr = ""
                    for (i in 0 until parser.attributeCount) {
                        val aName = parser.getAttributeName(i).lowercase()
                        val aVal = parser.getAttributeValue(i)
                        when (aName) {
                            "en", "source", "english", "src", "orig", "original" -> attrEn = aVal
                            "ar", "target", "arabic", "translation", "trans", "value" -> attrAr = aVal
                            "name", "id", "key" -> if (currentTag == "string") stringAttrName = aVal
                        }
                    }
                    if (attrEn.isNotBlank() && attrAr.isNotBlank()) {
                        putPair(out, attrEn, attrAr)
                    }
                    if (currentTag == "string") {
                        insideStringTag = true
                    }
                    if (currentTag in CONTAINER_TAGS) {
                        pendingSource = ""
                        pendingTarget = ""
                    }
                }

                XmlPullParser.TEXT -> {
                    val t = parser.text?.trim().orEmpty()
                    if (t.isNotEmpty()) {
                        when {
                            currentTag in SOURCE_TAGS -> pendingSource = t
                            currentTag in TARGET_TAGS -> pendingTarget = t
                            insideStringTag && stringAttrName.isNotBlank() -> {
                                putPair(out, stringAttrName, t)
                                stringAttrName = ""
                            }
                        }
                    }
                }

                XmlPullParser.END_TAG -> {
                    val endTag = parser.name.lowercase()
                    if (endTag == "string") {
                        insideStringTag = false
                        stringAttrName = ""
                    }
                    if (endTag in CONTAINER_TAGS || (pendingSource.isNotBlank() && pendingTarget.isNotBlank())) {
                        if (pendingSource.isNotBlank() && pendingTarget.isNotBlank()) {
                            putPair(out, pendingSource, pendingTarget)
                            pendingSource = ""
                            pendingTarget = ""
                        }
                    }
                    currentTag = ""
                }
            }
            eventType = parser.next()
        }
        return out
    }

    private fun parseDelimitedLines(text: String, delimiter: Char): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        val lines = text.lineSequence()
        var first = true
        for (rawLine in lines) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val idx = line.indexOf(delimiter)
            if (idx <= 0 || idx + 1 >= line.length) continue
            val en = line.substring(0, idx).trim().trim('"')
            val ar = line.substring(idx + 1).trim().trim('"')
            if (first && isHeaderPair(en, ar)) {
                first = false
                continue
            }
            first = false
            putPair(out, en, ar)
        }
        return out
    }

    private fun parseCsv(text: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        var first = true
        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val fields = splitCsvLine(line)
            if (fields.size < 2) continue
            val en = fields[0].trim()
            val ar = fields[1].trim()
            if (first && isHeaderPair(en, ar)) {
                first = false
                continue
            }
            first = false
            putPair(out, en, ar)
        }
        return out
    }

    private fun splitCsvLine(line: String): List<String> {
        val result = ArrayList<String>(4)
        val sb = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < line.length) {
            val c = line[i]
            when {
                c == '"' -> {
                    if (inQuotes && i + 1 < line.length && line[i + 1] == '"') {
                        sb.append('"')
                        i++
                    } else {
                        inQuotes = !inQuotes
                    }
                }
                c == ',' && !inQuotes -> {
                    result.add(sb.toString())
                    sb.setLength(0)
                }
                else -> sb.append(c)
            }
            i++
        }
        result.add(sb.toString())
        return result
    }

    private fun parseTxtOrAuto(text: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#") || line.startsWith("//")) continue
            val sepIdx = when {
                line.contains('\t') -> line.indexOf('\t')
                line.contains('|') -> line.indexOf('|')
                line.contains('=') -> line.indexOf('=')
                else -> -1
            }
            if (sepIdx <= 0 || sepIdx + 1 >= line.length) continue
            val en = line.substring(0, sepIdx).trim()
            val ar = line.substring(sepIdx + 1).trim()
            putPair(out, en, ar)
        }
        return out
    }

    private fun isHeaderPair(en: String, ar: String): Boolean {
        val e = en.lowercase()
        val a = ar.lowercase()
        return (e in setOf("en", "english", "source", "src", "original", "key")) &&
            (a in setOf("ar", "arabic", "target", "translation", "trans", "value"))
    }

    private fun putPair(out: MutableMap<String, String>, rawEn: String, rawAr: String) {
        val normEn = normalizeText(rawEn)
        val cleanAr = rawAr.replace("\\n", " ").replace('\n', ' ').replace(MULTI_SPACE_REGEX, " ").trim()
        if (normEn.length < 2 || cleanAr.isEmpty()) return
        // Require at least some Latin characters in key and Arabic characters in value
        if (normEn.none { it in 'a'..'z' }) return
        if (cleanAr.none { it in '\u0600'..'\u06FF' || it in '\u0750'..'\u077F' }) return
        out[normEn] = cleanAr
    }

    private fun resolveDisplayName(uri: Uri): String {
        return try {
            appContext.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            } ?: uri.lastPathSegment.orEmpty()
        } catch (_: Exception) {
            uri.lastPathSegment.orEmpty()
        }
    }

    companion object {
        private const val INTERNAL_FILE_NAME = "custom_game_dict.tsv"
        private const val FUZZY_MATCH_THRESHOLD = 0.78f

        private val HTML_TAG_REGEX = Regex("<[^>]+>")
        private val PLACEHOLDER_REGEX = Regex("\\{[^}]+\\}|%[0-9]*\\$?[sdif]")
        private val LEADING_ICON_REGEX = Regex("^[\\(\\[\\{]?[△□○×✕✖◎●■▲▼◄►▸▹•·—–\\-:|+*][\\)\\]\\}]?\\s*")
        private val LEADING_BTN_LETTER_REGEX = Regex("^[xo0]\\s+(?=[a-z]{2,})")
        private val EDGE_PUNCT_REGEX = Regex("^[\\s.…,!?:;\"'\\-—–|•·]+|[\\s.…,!?:;\"'\\-—–|•·]+$")
        private val MULTI_SPACE_REGEX = Regex("\\s+")

        private val CONTAINER_TAGS = setOf("entry", "item", "row", "unit", "trans-unit", "string-pair", "pair", "text")
        private val SOURCE_TAGS = setOf("en", "source", "english", "src", "orig", "original")
        private val TARGET_TAGS = setOf("ar", "target", "arabic", "translation", "trans")

        @Volatile
        private var instance: CustomDictionary? = null

        fun getInstance(context: Context, prefs: Prefs): CustomDictionary {
            return instance ?: synchronized(this) {
                instance ?: CustomDictionary(context.applicationContext, prefs).also { instance = it }
            }
        }

        fun normalizeText(raw: String): String {
            var s = raw
                .replace("\\n", " ")
                .replace('\n', ' ')
                .replace('\r', ' ')
                .replace(HTML_TAG_REGEX, " ")
                .replace(PLACEHOLDER_REGEX, " ")
                .replace(MULTI_SPACE_REGEX, " ")
                .trim()
                .lowercase()
            repeat(2) {
                s = s.replace(LEADING_ICON_REGEX, "").trim()
            }
            val withoutBtn = s.replace(LEADING_BTN_LETTER_REGEX, "").trim()
            if (withoutBtn.count { it in 'a'..'z' } >= 2) {
                s = withoutBtn
            }
            return s.replace(EDGE_PUNCT_REGEX, "")
                .replace(MULTI_SPACE_REGEX, " ")
                .trim()
        }

        private fun tokenize(norm: String): Set<String> {
            return norm.split(' ').filter { it.isNotEmpty() }.toSet()
        }

        private fun computeTokenOverlap(a: Set<String>, b: Set<String>): Float {
            if (a.isEmpty() || b.isEmpty()) return 0f
            var inter = 0
            for (t in a) {
                if (b.contains(t)) inter++
            }
            val union = a.size + b.size - inter
            return if (union <= 0) 0f else inter.toFloat() / union.toFloat()
        }

        private fun levenshteinSimilarity(a: String, b: String): Float {
            if (a == b) return 1f
            val maxLen = max(a.length, b.length)
            if (maxLen == 0) return 1f
            val m = a.length
            val n = b.length
            val prev = IntArray(n + 1) { it }
            val curr = IntArray(n + 1)
            for (i in 1..m) {
                curr[0] = i
                val ca = a[i - 1]
                for (j in 1..n) {
                    val cost = if (ca == b[j - 1]) 0 else 1
                    curr[j] = min(min(curr[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost)
                }
                System.arraycopy(curr, 0, prev, 0, n + 1)
            }
            return (1f - prev[n].toFloat() / maxLen.toFloat()).coerceIn(0f, 1f)
        }
    }
}

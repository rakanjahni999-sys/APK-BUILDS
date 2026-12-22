package com.pslive.phone

import android.graphics.Bitmap
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.tasks.await
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

class TextPipeline(
    private val translator: TranslatorEngine,
    private val tcpSender: TcpSender
) {
    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private val frameCounter = AtomicLong(1L)

    private var previousBlocks: List<NormalizedBlock> = emptyList()
    private var previousTranslated: List<SubtitleBlock> = emptyList()
    private var lastCleared = true

    suspend fun processFrame(sourceBitmap: Bitmap) {
        val ocrStart = System.currentTimeMillis()
        val maxWidth = 1280
        val workingBitmap = if (sourceBitmap.width > maxWidth) {
            val ratio = maxWidth.toFloat() / sourceBitmap.width.toFloat()
            val newH = max(1, (sourceBitmap.height * ratio).toInt())
            Bitmap.createScaledBitmap(sourceBitmap, maxWidth, newH, true)
        } else {
            sourceBitmap
        }

        val currentBlocks: List<NormalizedBlock> = try {
            val image = InputImage.fromBitmap(workingBitmap, 0)
            val result = recognizer.process(image).await()
            extractNormalizedBlocks(result.textBlocks, workingBitmap.width, workingBitmap.height)
        } catch (e: Exception) {
            AppState.setStage(
                DiagnosticStage.OCR,
                StageLevel.ERROR,
                "خطأ أثناء قراءة النصوص: ${e.message ?: "غير معروف"}"
            )
            return
        } finally {
            if (workingBitmap !== sourceBitmap) {
                workingBitmap.recycle()
            }
        }

        val ocrElapsed = System.currentTimeMillis() - ocrStart
        AppState.updateMetrics(lastOcrMs = ocrElapsed, incrementFrames = true)

        if (currentBlocks.isEmpty()) {
            AppState.setStage(DiagnosticStage.OCR, StageLevel.OK, "لا توجد نصوص إنجليزية حالياً (${ocrElapsed}ms)")
            if (!lastCleared || previousBlocks.isNotEmpty()) {
                previousBlocks = emptyList()
                previousTranslated = emptyList()
                lastCleared = true
                AppState.updateMetrics(activeBlocksCount = 0)
                tcpSender.sendClear()
            }
            return
        }

        AppState.setStage(
            DiagnosticStage.OCR,
            StageLevel.OK,
            "تم التقاط ${currentBlocks.size} مربع نص (${ocrElapsed}ms)"
        )

        if (areFramesEquivalent(previousBlocks, currentBlocks)) {
            return
        }

        val trStart = System.currentTimeMillis()
        val finalBlocks = MutableList<SubtitleBlock?>(currentBlocks.size) { null }
        val toTranslateIdx = mutableListOf<Int>()
        val toTranslateText = mutableListOf<String>()
        var reusedCount = 0

        for (i in currentBlocks.indices) {
            val cur = currentBlocks[i]
            val match = findSimilarPrevious(cur, previousTranslated)
            if (match != null) {
                finalBlocks[i] = SubtitleBlock(
                    x = cur.x,
                    y = cur.y,
                    w = cur.w,
                    h = cur.h,
                    src = cur.sourceText,
                    ar = match.ar
                )
                reusedCount++
            } else {
                toTranslateIdx.add(i)
                toTranslateText.add(cur.sourceText)
            }
        }

        var cacheHits = reusedCount
        if (toTranslateText.isNotEmpty()) {
            val (translatedList, engineCacheHits) = translator.translateBatch(toTranslateText)
            cacheHits += engineCacheHits
            for (k in toTranslateIdx.indices) {
                val idx = toTranslateIdx[k]
                val cur = currentBlocks[idx]
                val ar = translatedList.getOrElse(k) { cur.sourceText }
                finalBlocks[idx] = SubtitleBlock(
                    x = cur.x,
                    y = cur.y,
                    w = cur.w,
                    h = cur.h,
                    src = cur.sourceText,
                    ar = ar
                )
            }
        }

        val trElapsed = System.currentTimeMillis() - trStart
        val readyBlocks = finalBlocks.filterNotNull()

        previousBlocks = currentBlocks
        previousTranslated = readyBlocks
        lastCleared = false

        AppState.updateMetrics(
            activeBlocksCount = readyBlocks.size,
            lastTranslateMs = trElapsed,
            addCacheHits = cacheHits
        )

        val frameId = frameCounter.getAndIncrement()
        tcpSender.sendBlocks(frameId, readyBlocks)
    }

    private fun extractNormalizedBlocks(
        textBlocks: List<com.google.mlkit.vision.text.Text.TextBlock>,
        imgW: Int,
        imgH: Int
    ): List<NormalizedBlock> {
        if (imgW <= 0 || imgH <= 0) return emptyList()
        val out = mutableListOf<NormalizedBlock>()
        val wF = imgW.toFloat()
        val hF = imgH.toFloat()

        for (block in textBlocks) {
            val box = block.boundingBox ?: continue
            val cleaned = block.text
                .replace('\n', ' ')
                .replace(Regex("\\s+"), " ")
                .trim()

            if (!isMeaningfulEnglishText(cleaned)) continue

            val x = (box.left.toFloat() / wF).coerceIn(0f, 1f)
            val y = (box.top.toFloat() / hF).coerceIn(0f, 1f)
            val w = (box.width().toFloat() / wF).coerceIn(0.01f, 1f - x)
            val h = (box.height().toFloat() / hF).coerceIn(0.01f, 1f - y)

            if (h < 0.014f || h > 0.50f || w < 0.02f) continue

            out.add(
                NormalizedBlock(
                    x = x,
                    y = y,
                    w = w,
                    h = h,
                    sourceText = cleaned,
                    normalizedKey = cleaned.lowercase()
                )
            )
        }

        return out.sortedBy { it.y }.take(16)
    }

    private fun isMeaningfulEnglishText(text: String): Boolean {
        if (text.length < 2) return false
        val latinCount = text.count { it in 'A'..'Z' || it in 'a'..'z' }
        if (latinCount < 2) return false
        val digitOrLetter = text.count { it.isLetterOrDigit() }
        return digitOrLetter >= 2
    }

    private fun areFramesEquivalent(
        prev: List<NormalizedBlock>,
        curr: List<NormalizedBlock>
    ): Boolean {
        if (prev.size != curr.size) return false
        val used = BooleanArray(curr.size)
        for (p in prev) {
            var matched = false
            for (j in curr.indices) {
                if (used[j]) continue
                val c = curr[j]
                val posClose = abs(p.x - c.x) < 0.035f &&
                    abs(p.y - c.y) < 0.035f &&
                    abs(p.w - c.w) < 0.06f
                if (posClose && similarity(p.normalizedKey, c.normalizedKey) >= 0.85f) {
                    used[j] = true
                    matched = true
                    break
                }
            }
            if (!matched) return false
        }
        return true
    }

    private fun findSimilarPrevious(
        cur: NormalizedBlock,
        prevList: List<SubtitleBlock>
    ): SubtitleBlock? {
        for (p in prevList) {
            val prevKey = p.src.lowercase()
            if (similarity(prevKey, cur.normalizedKey) >= 0.88f) {
                return p
            }
        }
        return null
    }

    private fun similarity(a: String, b: String): Float {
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
        val prev = IntArray(n + 1) { it }
        val curr = IntArray(n + 1)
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
            System.arraycopy(curr, 0, prev, 0, n + 1)
        }
        return prev[n]
    }

    fun resetTracking() {
        previousBlocks = emptyList()
        previousTranslated = emptyList()
        lastCleared = true
    }

    fun close() {
        try {
            recognizer.close()
        } catch (_: Exception) {
        }
    }
}

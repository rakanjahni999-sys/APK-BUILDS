package com.pslive.phone

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.tasks.await
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class TextPipeline(
    private val translator: TranslatorEngine,
    private val tcpSender: TcpSender,
    private val prefs: Prefs
) {
    private class GrayFrame(
        val width: Int,
        val height: Int,
        val pixels: ByteArray
    )

    private class DiffStats(
        val meanAbsDiff: Float,
        val changedRatio: Float
    )

    private class TrackedBox(
        val id: Int,
        var rawX: Float,
        var rawY: Float,
        var rawW: Float,
        var rawH: Float,
        var x: Float,
        var y: Float,
        var w: Float,
        var h: Float,
        var lineCount: Int = 1,
        var avgLineHeightNorm: Float = 0f,
        var src: String,
        var normalizedKey: String,
        var ar: String,
        var missedChangedFrames: Int = 0
    )

    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private val frameCounter = AtomicLong(1L)
    private val nextBoxId = AtomicInteger(1)

    private val trackedBoxes = mutableListOf<TrackedBox>()
    private var previousGray: GrayFrame? = null
    private var previousContentRect: Rect? = null
    private var lastGrayWidth = 0
    private var lastGrayHeight = 0
    private var lastWorkingWidth = 0
    private var lastWorkingHeight = 0

    private var grayPixelScratch: IntArray? = null
    private var lastCleared = true
    private var lastSentSignature = ""
    private var pendingResend = false
    private var hasProcessedFirstFrame = false

    private var lastAutoDetect: Boolean = prefs.autoDetectViewport
    private var lastOffsetX: Float = prefs.calibrationOffsetX
    private var lastOffsetY: Float = prefs.calibrationOffsetY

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

        try {
            val autoDetect = prefs.autoDetectViewport
            val offsetX = prefs.calibrationOffsetX
            val offsetY = prefs.calibrationOffsetY

            val autoDetectChanged = autoDetect != lastAutoDetect
            val offsetsChanged = abs(offsetX - lastOffsetX) > 0.0001f ||
                abs(offsetY - lastOffsetY) > 0.0001f

            lastAutoDetect = autoDetect
            lastOffsetX = offsetX
            lastOffsetY = offsetY

            if (autoDetectChanged) {
                previousGray = null
                previousContentRect = null
                hasProcessedFirstFrame = false
                trackedBoxes.clear()
                lastSentSignature = ""
            } else if (offsetsChanged && trackedBoxes.isNotEmpty()) {
                reapplyCalibrationToTrackedBoxes(offsetX, offsetY)
                pendingResend = true
            }

            val workW = workingBitmap.width
            val workH = workingBitmap.height
            val currentGray = toGrayFrame(workingBitmap)

            val contentRect = detectContentRect(
                gray = currentGray,
                workW = workW,
                workH = workH,
                autoDetect = autoDetect
            )

            val sameFrameDims = previousGray != null &&
                lastGrayWidth == currentGray.width &&
                lastGrayHeight == currentGray.height &&
                lastWorkingWidth == workW &&
                lastWorkingHeight == workH

            val sameContentRect = previousContentRect != null &&
                isRectClose(previousContentRect!!, contentRect, workW, workH)

            val effectiveRect = if (sameFrameDims && sameContentRect && previousContentRect != null) {
                // Keep exact locked viewport rect to eliminate sub-pixel jitter
                previousContentRect!!
            } else {
                contentRect
            }

            val grayContentRect = mapRectToGray(effectiveRect, workW, workH, currentGray.width, currentGray.height)
            val prevGrayForRoi = if (sameFrameDims && sameContentRect) previousGray else null

            // Check each tracked box's OWN ROI sensitively BEFORE allowing a static-viewport skip.
            // This ensures tiny localized transitions (e.g. "Loading..." -> "Start") always re-OCR immediately.
            val roiChangedById = HashMap<Int, Boolean>(trackedBoxes.size * 2)
            var anyBoxRoiChanged = false
            if (prevGrayForRoi != null) {
                for (tb in trackedBoxes) {
                    val changed = if (tb.missedChangedFrames > 0) {
                        true
                    } else {
                        isBoxRoiChanged(prevGrayForRoi, currentGray, grayContentRect, tb)
                    }
                    roiChangedById[tb.id] = changed
                    if (changed) anyBoxRoiChanged = true
                }
            } else {
                anyBoxRoiChanged = trackedBoxes.isNotEmpty()
            }

            // Overall viewport visual change detection (skipped whenever ANY box ROI changed)
            val hasPendingTtl = trackedBoxes.any { it.missedChangedFrames > 0 }
            if (hasProcessedFirstFrame && sameFrameDims && sameContentRect && !hasPendingTtl && !anyBoxRoiChanged) {
                val prevGray = previousGray!!
                val viewportDiff = computeRegionDiff(prevGray, currentGray, grayContentRect, pixelDiffThreshold = 18)

                val viewportUnchanged = viewportDiff.changedRatio < VIEWPORT_CHANGED_RATIO_THRESHOLD &&
                    viewportDiff.meanAbsDiff < VIEWPORT_MEAN_DIFF_THRESHOLD

                if (viewportUnchanged) {
                    if (pendingResend) {
                        if (trackedBoxes.isNotEmpty()) {
                            sendCurrentTrackedBlocks(0L, 0)
                        } else if (!lastCleared) {
                            val resp = tcpSender.sendClear()
                            if (resp.ok) {
                                lastCleared = true
                                lastSentSignature = ""
                                pendingResend = false
                            }
                        }
                    }
                    return
                }
            }

            // Viewport or at least one tracked box ROI changed (or first frame): run OCR
            val currentBlocks: List<NormalizedBlock> = try {
                val image = InputImage.fromBitmap(workingBitmap, 0)
                val result = recognizer.process(image).await()
                extractNormalizedBlocks(
                    textBlocks = result.textBlocks,
                    contentRect = effectiveRect,
                    offsetX = offsetX,
                    offsetY = offsetY
                )
            } catch (e: Exception) {
                AppState.setStage(
                    DiagnosticStage.OCR,
                    StageLevel.ERROR,
                    "خطأ أثناء قراءة النصوص: ${e.message ?: "غير معروف"}"
                )
                return
            }

            val ocrElapsed = System.currentTimeMillis() - ocrStart
            AppState.updateMetrics(lastOcrMs = ocrElapsed, incrementFrames = true)

            val trStart = System.currentTimeMillis()

            // 1. Identify which existing tracked boxes have unchanged underlying ROI pixels (LOCK them)
            val lockedBoxes = mutableListOf<TrackedBox>()
            val unlockedExisting = mutableListOf<TrackedBox>()

            for (tb in trackedBoxes) {
                val roiChanged = if (prevGrayForRoi == null || tb.missedChangedFrames > 0) {
                    true
                } else {
                    roiChangedById[tb.id] ?: isBoxRoiChanged(prevGrayForRoi, currentGray, grayContentRect, tb)
                }

                if (!roiChanged) {
                    tb.missedChangedFrames = 0
                    lockedBoxes.add(tb)
                } else {
                    unlockedExisting.add(tb)
                }
            }

            // 2. Absorb OCR detections that overlap locked boxes so noisy re-reads never overwrite/duplicate them
            val detectionUsed = BooleanArray(currentBlocks.size)
            for (lb in lockedBoxes) {
                for (i in currentBlocks.indices) {
                    if (detectionUsed[i]) continue
                    val det = currentBlocks[i]
                    val iou = computeIoU(lb.rawX, lb.rawY, lb.rawW, lb.rawH, det.rawX, det.rawY, det.rawW, det.rawH)
                    val dist = centerDistance(lb.rawX, lb.rawY, lb.rawW, lb.rawH, det.rawX, det.rawY, det.rawW, det.rawH)
                    val insideLocked = containmentRatio(det.rawX, det.rawY, det.rawW, det.rawH, lb.rawX, lb.rawY, lb.rawW, lb.rawH)
                    if (iou >= 0.40f || dist < CENTER_DIST_THRESHOLD || insideLocked >= 0.70f) {
                        detectionUsed[i] = true
                    }
                }
            }

            // 3. Match remaining OCR detections against unlocked existing boxes using spatial + fuzzy matching
            val updatedUnlocked = mutableListOf<TrackedBox>()
            val existingMatched = BooleanArray(unlockedExisting.size)
            val boxesNeedingTranslation = mutableListOf<TrackedBox>()
            val textsToTranslate = mutableListOf<String>()
            var reusedCount = lockedBoxes.size

            for (i in currentBlocks.indices) {
                if (detectionUsed[i]) continue
                val det = currentBlocks[i]

                var bestIdx = -1
                var bestScore = -1f

                for (j in unlockedExisting.indices) {
                    if (existingMatched[j]) continue
                    val ex = unlockedExisting[j]
                    val iou = computeIoU(ex.rawX, ex.rawY, ex.rawW, ex.rawH, det.rawX, det.rawY, det.rawW, det.rawH)
                    val dist = centerDistance(ex.rawX, ex.rawY, ex.rawW, ex.rawH, det.rawX, det.rawY, det.rawW, det.rawH)
                    if (iou >= MATCH_IOU_THRESHOLD || dist < CENTER_DIST_THRESHOLD) {
                        val score = iou * 2f + (1f - dist.coerceIn(0f, 1f))
                        if (score > bestScore) {
                            bestScore = score
                            bestIdx = j
                        }
                    }
                }

                if (bestIdx >= 0) {
                    existingMatched[bestIdx] = true
                    val ex = unlockedExisting[bestIdx]
                    ex.missedChangedFrames = 0

                    // Fuzzy-text deduplication (>= 75% normalized Levenshtein keeps locked EN + AR)
                    val sim = similarity(ex.normalizedKey, det.normalizedKey)
                    val textChanged = sim < FUZZY_SIMILARITY_THRESHOLD

                    // Position & size deadzone (< 2% keeps exact locked box coordinates when text didn't change)
                    val withinDeadzone = !textChanged &&
                        abs(det.rawX - ex.rawX) < DEADZONE_THRESHOLD &&
                        abs(det.rawY - ex.rawY) < DEADZONE_THRESHOLD &&
                        abs(det.rawW - ex.rawW) < DEADZONE_THRESHOLD &&
                        abs(det.rawH - ex.rawH) < DEADZONE_THRESHOLD

                    if (!withinDeadzone) {
                        ex.rawX = det.rawX
                        ex.rawY = det.rawY
                        ex.rawW = det.rawW
                        ex.rawH = det.rawH
                        ex.lineCount = det.lineCount
                        ex.avgLineHeightNorm = det.avgLineHeightNorm
                        applyCalibration(ex, offsetX, offsetY)
                    }

                    if (!textChanged) {
                        reusedCount++
                    } else {
                        ex.src = det.sourceText
                        ex.normalizedKey = det.normalizedKey
                        ex.lineCount = det.lineCount
                        ex.avgLineHeightNorm = det.avgLineHeightNorm
                        boxesNeedingTranslation.add(ex)
                        textsToTranslate.add(det.sourceText)
                    }
                    updatedUnlocked.add(ex)
                } else {
                    // Brand-new box at a new screen location
                    val newBox = TrackedBox(
                        id = nextBoxId.getAndIncrement(),
                        rawX = det.rawX,
                        rawY = det.rawY,
                        rawW = det.rawW,
                        rawH = det.rawH,
                        x = det.x,
                        y = det.y,
                        w = det.w,
                        h = det.h,
                        lineCount = det.lineCount,
                        avgLineHeightNorm = det.avgLineHeightNorm,
                        src = det.sourceText,
                        normalizedKey = det.normalizedKey,
                        ar = "",
                        missedChangedFrames = 0
                    )
                    boxesNeedingTranslation.add(newBox)
                    textsToTranslate.add(det.sourceText)
                    updatedUnlocked.add(newBox)
                }
            }

            // 4. Grace period (TTL): only remove unmatched unlocked boxes after 3 consecutive changed frames
            for (j in unlockedExisting.indices) {
                if (existingMatched[j]) continue
                val ex = unlockedExisting[j]
                ex.missedChangedFrames++
                if (ex.missedChangedFrames < MISSING_TTL_CHANGED_FRAMES) {
                    updatedUnlocked.add(ex)
                    reusedCount++
                }
            }

            // 5. Translate only genuinely new or changed text slots
            var cacheHits = reusedCount
            if (textsToTranslate.isNotEmpty()) {
                val (translatedList, engineCacheHits) = translator.translateBatch(textsToTranslate)
                cacheHits += engineCacheHits
                for (k in boxesNeedingTranslation.indices) {
                    val tb = boxesNeedingTranslation[k]
                    // Never fall back to raw untranslated English source text
                    tb.ar = translatedList.getOrElse(k) { "" }.trim()
                }
            }

            val trElapsed = System.currentTimeMillis() - trStart

            // Update tracked state (dropping any boxes that failed sanitization/translation)
            trackedBoxes.clear()
            trackedBoxes.addAll(lockedBoxes.filter { it.ar.isNotBlank() })
            trackedBoxes.addAll(updatedUnlocked.filter { it.ar.isNotBlank() })
            trackedBoxes.sortBy { it.y }

            previousGray = currentGray
            previousContentRect = Rect(effectiveRect)
            lastGrayWidth = currentGray.width
            lastGrayHeight = currentGray.height
            lastWorkingWidth = workW
            lastWorkingHeight = workH
            hasProcessedFirstFrame = true

            val vpLabel = "${effectiveRect.width()}×${effectiveRect.height()}"
            if (trackedBoxes.isEmpty()) {
                AppState.setStage(
                    DiagnosticStage.OCR,
                    StageLevel.OK,
                    "لا توجد نصوص داخل إطار اللعبة ($vpLabel — ${ocrElapsed}ms)"
                )
                AppState.updateMetrics(activeBlocksCount = 0, lastTranslateMs = trElapsed, addCacheHits = cacheHits)
                if (!lastCleared || pendingResend) {
                    lastCleared = true
                    lastSentSignature = ""
                    val resp = tcpSender.sendClear()
                    pendingResend = !resp.ok
                }
                return
            }

            AppState.setStage(
                DiagnosticStage.OCR,
                StageLevel.OK,
                "تم تتبع ${trackedBoxes.size} مربع (إطار $vpLabel — ${ocrElapsed}ms)"
            )
            sendCurrentTrackedBlocks(trElapsed, cacheHits)
        } finally {
            if (workingBitmap !== sourceBitmap) {
                workingBitmap.recycle()
            }
        }
    }

    private suspend fun sendCurrentTrackedBlocks(trElapsed: Long, cacheHits: Int) {
        val readyBlocks = trackedBoxes
            .filter { it.ar.isNotBlank() }
            .map { tb ->
                SubtitleBlock(
                    id = tb.id,
                    x = tb.x,
                    y = tb.y,
                    w = tb.w,
                    h = tb.h,
                    lineCount = tb.lineCount,
                    avgLineHeightNorm = tb.avgLineHeightNorm,
                    src = tb.src,
                    ar = tb.ar
                )
            }

        AppState.updateMetrics(
            activeBlocksCount = readyBlocks.size,
            lastTranslateMs = trElapsed,
            addCacheHits = cacheHits
        )

        val signature = buildSignature(readyBlocks)
        if (!pendingResend && !lastCleared && signature == lastSentSignature) {
            return
        }

        val frameId = frameCounter.getAndIncrement()
        val resp = tcpSender.sendBlocks(frameId, readyBlocks)
        if (resp.ok) {
            lastSentSignature = signature
            lastCleared = false
            pendingResend = false
        } else {
            pendingResend = true
        }
    }

    private fun buildSignature(blocks: List<SubtitleBlock>): String {
        val sb = StringBuilder(blocks.size * 56)
        for (b in blocks) {
            sb.append(b.id).append(':')
                .append((b.x * 10000f).roundToInt()).append(',')
                .append((b.y * 10000f).roundToInt()).append(',')
                .append((b.w * 10000f).roundToInt()).append(',')
                .append((b.h * 10000f).roundToInt()).append(',')
                .append(b.lineCount).append(',')
                .append((b.avgLineHeightNorm * 10000f).roundToInt()).append(':')
                .append(b.ar).append('|')
        }
        return sb.toString()
    }

    private fun reapplyCalibrationToTrackedBoxes(offsetX: Float, offsetY: Float) {
        for (tb in trackedBoxes) {
            applyCalibration(tb, offsetX, offsetY)
        }
    }

    private fun applyCalibration(tb: TrackedBox, offsetX: Float, offsetY: Float) {
        tb.w = tb.rawW.coerceIn(0.01f, 1f)
        tb.h = tb.rawH.coerceIn(0.01f, 1f)
        tb.x = (tb.rawX + offsetX).coerceIn(0f, 1f - tb.w)
        tb.y = (tb.rawY + offsetY).coerceIn(0f, 1f - tb.h)
    }

    private fun toGrayFrame(bitmap: Bitmap): GrayFrame {
        val targetW = min(GRAY_MAX_WIDTH, bitmap.width)
        val scale = targetW.toFloat() / bitmap.width.toFloat()
        val targetH = max(1, (bitmap.height * scale).roundToInt())

        val scaled = if (targetW == bitmap.width && targetH == bitmap.height) {
            bitmap
        } else {
            Bitmap.createScaledBitmap(bitmap, targetW, targetH, false)
        }

        val count = targetW * targetH
        val pixels = grayPixelScratch?.takeIf { it.size == count }
            ?: IntArray(count).also { grayPixelScratch = it }

        scaled.getPixels(pixels, 0, targetW, 0, 0, targetW, targetH)
        if (scaled !== bitmap) {
            scaled.recycle()
        }

        val gray = ByteArray(count)
        for (i in 0 until count) {
            val c = pixels[i]
            val r = Color.red(c)
            val g = Color.green(c)
            val b = Color.blue(c)
            val luma = (r * 77 + g * 150 + b * 29) shr 8
            gray[i] = luma.coerceIn(0, 255).toByte()
        }
        return GrayFrame(targetW, targetH, gray)
    }

    /**
     * Detects the active non-black 16:9 game viewport inside the captured phone bitmap.
     * Trims left/right pillarbox and top/bottom letterbox bars, and in landscape snaps
     * to a centered 16:9 area if the remaining region is still noticeably wider than 16:9
     * (handles subtle dark-gray Remote Play borders).
     */
    private fun detectContentRect(
        gray: GrayFrame,
        workW: Int,
        workH: Int,
        autoDetect: Boolean
    ): Rect {
        if (!autoDetect || workW <= 0 || workH <= 0 || gray.width < 16 || gray.height < 16) {
            return Rect(0, 0, workW, workH)
        }

        val gw = gray.width
        val gh = gray.height
        val px = gray.pixels

        // Scan top/bottom letterbox bars (skip very thin edge noise only if needed)
        var topG = 0
        while (topG < gh / 3 && isGrayRowBlack(px, gw, topG)) {
            topG++
        }
        var bottomG = gh - 1
        while (bottomG > (gh * 2) / 3 && isGrayRowBlack(px, gw, bottomG)) {
            bottomG--
        }

        // Scan left/right pillarbox bars within the active vertical span
        val activeTopG = topG
        val activeBottomG = max(activeTopG + 1, bottomG)
        var leftG = 0
        while (leftG < gw / 3 && isGrayColBlack(px, gw, leftG, activeTopG, activeBottomG)) {
            leftG++
        }
        var rightG = gw - 1
        while (rightG > (gw * 2) / 3 && isGrayColBlack(px, gw, rightG, activeTopG, activeBottomG)) {
            rightG--
        }

        // Convert back to workingBitmap pixel coordinates
        val scaleX = workW.toFloat() / gw.toFloat()
        val scaleY = workH.toFloat() / gh.toFloat()

        var left = (leftG * scaleX).roundToInt().coerceIn(0, workW - 1)
        var top = (topG * scaleY).roundToInt().coerceIn(0, workH - 1)
        var right = ((rightG + 1) * scaleX).roundToInt().coerceIn(left + 1, workW)
        var bottom = ((bottomG + 1) * scaleY).roundToInt().coerceIn(top + 1, workH)

        // Detect whether meaningful black pillarbox/letterbox bars were actually present
        val foundBlackBars = topG > 0 || bottomG < gh - 1 || leftG > 0 || rightG < gw - 1

        // Safety fallback: if black-bar trimming collapsed too aggressively (dark scene/loading screen),
        // fall back to full frame bounds before 16:9 snapping
        if ((right - left) < workW * 0.45f || (bottom - top) < workH * 0.45f) {
            left = 0
            top = 0
            right = workW
            bottom = workH
        }

        // In landscape on wide phones (e.g. 20:9, 19.5:9, 21:9), snap to centered 16:9 inside
        // the trimmed area if needed. In single-app capture mode (already tightly cropped without
        // black bars), avoid aggressive cropping unless the frame is clearly ultra-wide.
        val isLandscape = workW > workH * 1.35f
        if (isLandscape) {
            val trimmedW = (right - left).toFloat()
            val trimmedH = (bottom - top).toFloat()
            val trimmedAspect = trimmedW / max(1f, trimmedH)
            if (trimmedAspect > TARGET_ASPECT_16_9 + 0.08f && (foundBlackBars || trimmedAspect > 1.92f)) {
                val targetW = (trimmedH * TARGET_ASPECT_16_9).roundToInt().coerceIn(1, right - left)
                val extraW = (right - left) - targetW
                left += extraW / 2
                right = left + targetW
            } else if (foundBlackBars && trimmedAspect < TARGET_ASPECT_16_9 - 0.14f && (right - left) >= workW * 0.90f) {
                // Tall-ish landscape with detected black bars: snap vertically to centered 16:9
                val targetH = (trimmedW / TARGET_ASPECT_16_9).roundToInt().coerceIn(1, bottom - top)
                val extraH = (bottom - top) - targetH
                top += extraH / 2
                bottom = top + targetH
            }
        }

        return Rect(left, top, right, bottom)
    }

    private fun isGrayRowBlack(pixels: ByteArray, width: Int, row: Int): Boolean {
        val offset = row * width
        var nonBlack = 0
        var maxLum = 0
        for (x in 0 until width) {
            val lum = pixels[offset + x].toInt() and 0xFF
            if (lum > maxLum) maxLum = lum
            if (lum > BLACK_BAR_LUMA_THRESHOLD) {
                nonBlack++
            }
        }
        val nonBlackRatio = nonBlack.toFloat() / width.toFloat()
        return nonBlackRatio <= 0.02f && maxLum <= BLACK_BAR_PEAK_THRESHOLD
    }

    private fun isGrayColBlack(
        pixels: ByteArray,
        width: Int,
        col: Int,
        topRow: Int,
        bottomRow: Int
    ): Boolean {
        val totalRows = max(1, bottomRow - topRow + 1)
        var nonBlack = 0
        var maxLum = 0
        for (y in topRow..bottomRow) {
            val lum = pixels[y * width + col].toInt() and 0xFF
            if (lum > maxLum) maxLum = lum
            if (lum > BLACK_BAR_LUMA_THRESHOLD) {
                nonBlack++
            }
        }
        val nonBlackRatio = nonBlack.toFloat() / totalRows.toFloat()
        return nonBlackRatio <= 0.02f && maxLum <= BLACK_BAR_PEAK_THRESHOLD
    }

    private fun isRectClose(a: Rect, b: Rect, workW: Int, workH: Int): Boolean {
        val tolX = max(4, (workW * 0.02f).toInt())
        val tolY = max(4, (workH * 0.02f).toInt())
        return abs(a.left - b.left) <= tolX &&
            abs(a.top - b.top) <= tolY &&
            abs(a.right - b.right) <= tolX &&
            abs(a.bottom - b.bottom) <= tolY
    }

    private fun mapRectToGray(
        rect: Rect,
        workW: Int,
        workH: Int,
        grayW: Int,
        grayH: Int
    ): Rect {
        val sx = grayW.toFloat() / max(1, workW).toFloat()
        val sy = grayH.toFloat() / max(1, workH).toFloat()
        val l = (rect.left * sx).toInt().coerceIn(0, grayW - 1)
        val t = (rect.top * sy).toInt().coerceIn(0, grayH - 1)
        val r = (rect.right * sx).roundToInt().coerceIn(l + 1, grayW)
        val b = (rect.bottom * sy).roundToInt().coerceIn(t + 1, grayH)
        return Rect(l, t, r, b)
    }

    private fun mapNormalizedToGray(
        rawX: Float,
        rawY: Float,
        rawW: Float,
        rawH: Float,
        grayContentRect: Rect,
        marginFraction: Float
    ): Rect {
        val cw = max(1, grayContentRect.width()).toFloat()
        val ch = max(1, grayContentRect.height()).toFloat()
        val l = (grayContentRect.left + (rawX - marginFraction) * cw).toInt()
            .coerceIn(grayContentRect.left, max(grayContentRect.left, grayContentRect.right - 1))
        val t = (grayContentRect.top + (rawY - marginFraction) * ch).toInt()
            .coerceIn(grayContentRect.top, max(grayContentRect.top, grayContentRect.bottom - 1))
        val r = (grayContentRect.left + (rawX + rawW + marginFraction) * cw).roundToInt()
            .coerceIn(l + 1, grayContentRect.right)
        val b = (grayContentRect.top + (rawY + rawH + marginFraction) * ch).roundToInt()
            .coerceIn(t + 1, grayContentRect.bottom)
        return Rect(l, t, r, b)
    }

    private fun computeRegionDiff(
        prev: GrayFrame,
        curr: GrayFrame,
        region: Rect,
        pixelDiffThreshold: Int
    ): DiffStats {
        val w = curr.width
        val p1 = prev.pixels
        val p2 = curr.pixels
        val left = region.left.coerceIn(0, w - 1)
        val right = region.right.coerceIn(left + 1, w)
        val top = region.top.coerceIn(0, curr.height - 1)
        val bottom = region.bottom.coerceIn(top + 1, curr.height)

        val stepX = if (right - left > 120) 2 else 1
        val stepY = if (bottom - top > 120) 2 else 1

        var sumDiff = 0L
        var changed = 0
        var total = 0

        var y = top
        while (y < bottom) {
            val rowOffset = y * w
            var x = left
            while (x < right) {
                val idx = rowOffset + x
                val d = abs((p1[idx].toInt() and 0xFF) - (p2[idx].toInt() and 0xFF))
                sumDiff += d
                if (d > pixelDiffThreshold) changed++
                total++
                x += stepX
            }
            y += stepY
        }

        if (total == 0) return DiffStats(0f, 0f)
        return DiffStats(
            meanAbsDiff = sumDiff.toFloat() / total.toFloat(),
            changedRatio = changed.toFloat() / total.toFloat()
        )
    }

    private fun isBoxRoiChanged(
        prevGray: GrayFrame,
        currGray: GrayFrame,
        grayContentRect: Rect,
        tb: TrackedBox
    ): Boolean {
        val roiRect = mapNormalizedToGray(
            tb.rawX, tb.rawY, tb.rawW, tb.rawH,
            grayContentRect,
            marginFraction = ROI_MARGIN_FRACTION
        )
        val diff = computeRegionDiff(prevGray, currGray, roiRect, pixelDiffThreshold = ROI_PIXEL_DIFF_THRESHOLD)
        return diff.changedRatio >= ROI_CHANGED_RATIO_THRESHOLD || diff.meanAbsDiff >= ROI_MEAN_DIFF_THRESHOLD
    }

    private fun extractNormalizedBlocks(
        textBlocks: List<Text.TextBlock>,
        contentRect: Rect,
        offsetX: Float,
        offsetY: Float
    ): List<NormalizedBlock> {
        val crW = contentRect.width().toFloat()
        val crH = contentRect.height().toFloat()
        if (crW <= 1f || crH <= 1f) return emptyList()

        val out = mutableListOf<NormalizedBlock>()

        for (block in textBlocks) {
            val box = block.boundingBox ?: continue
            val cleaned = cleanOcrBlockText(block)

            if (!isMeaningfulEnglishText(cleaned)) continue

            // Ignore OCR detections outside the active game viewport (status bars, Remote Play chrome)
            val boxArea = max(1, box.width()) * max(1, box.height())
            val interLeft = max(box.left, contentRect.left)
            val interTop = max(box.top, contentRect.top)
            val interRight = min(box.right, contentRect.right)
            val interBottom = min(box.bottom, contentRect.bottom)
            if (interRight <= interLeft || interBottom <= interTop) continue

            val centerX = (box.left + box.right) * 0.5f
            val centerY = (box.top + box.bottom) * 0.5f
            val centerInside = centerX >= contentRect.left && centerX <= contentRect.right &&
                centerY >= contentRect.top && centerY <= contentRect.bottom
            val interArea = (interRight - interLeft) * (interBottom - interTop)
            if (!centerInside || interArea.toFloat() / boxArea.toFloat() < 0.55f) continue

            // Strictly normalize relative to contentRect
            val rawX = ((interLeft - contentRect.left).toFloat() / crW).coerceIn(0f, 1f)
            val rawY = ((interTop - contentRect.top).toFloat() / crH).coerceIn(0f, 1f)
            val rawW = ((interRight - interLeft).toFloat() / crW).coerceIn(0.01f, 1f - rawX)
            val rawH = ((interBottom - interTop).toFloat() / crH).coerceIn(0.01f, 1f - rawY)

            if (rawH < 0.012f || rawH > 0.50f || rawW < 0.018f) continue

            // Line metrics so TV matches English visual font size and wraps multi-line tips cleanly
            val lineCount = block.lines.size.coerceAtLeast(1)
            val validLineHeights = block.lines.mapNotNull { line ->
                line.boundingBox?.height()?.takeIf { it > 0 }?.toFloat()
            }
            val avgLineHeightNorm = if (validLineHeights.isNotEmpty()) {
                (validLineHeights.average().toFloat() / crH).coerceIn(0.008f, 0.25f)
            } else {
                (rawH / lineCount.toFloat()).coerceIn(0.008f, 0.25f)
            }

            val calW = rawW.coerceIn(0.01f, 1f)
            val calH = rawH.coerceIn(0.01f, 1f)
            val calX = (rawX + offsetX).coerceIn(0f, 1f - calW)
            val calY = (rawY + offsetY).coerceIn(0f, 1f - calH)

            out.add(
                NormalizedBlock(
                    x = calX,
                    y = calY,
                    w = calW,
                    h = calH,
                    rawX = rawX,
                    rawY = rawY,
                    rawW = rawW,
                    rawH = rawH,
                    lineCount = lineCount,
                    avgLineHeightNorm = avgLineHeightNorm,
                    sourceText = cleaned,
                    normalizedKey = cleaned.lowercase()
                )
            )
        }

        return out.sortedBy { it.y }.take(18)
    }

    private fun cleanOcrBlockText(block: Text.TextBlock): String {
        val joined = if (block.lines.isNotEmpty()) {
            block.lines.joinToString(" ") { it.text.trim() }
        } else {
            block.text.replace('\n', ' ')
        }
        var cleaned = joined.replace(MULTI_SPACE_REGEX, " ").trim()
        // Strip leading PlayStation button icon glyphs/artifacts (e.g. "△ ", "□ ", "○ ", "(X) ", "[O] ")
        repeat(2) {
            cleaned = cleaned.replace(LEADING_GLYPH_ARTIFACT_REGEX, "").trim()
        }
        // Strip stray leading X/O/0 button letter OCR artifact before a word (e.g. "X Start" -> "Start", "O Back" -> "Back")
        val withoutBtnLetter = cleaned.replace(LEADING_PS_BUTTON_LETTER_REGEX, "").trim()
        if (isMeaningfulEnglishText(withoutBtnLetter)) {
            cleaned = withoutBtnLetter
        }
        return cleaned
    }

    private fun isMeaningfulEnglishText(text: String): Boolean {
        if (text.length < 2) return false
        val latinCount = text.count { it in 'A'..'Z' || it in 'a'..'z' }
        if (latinCount < 2) return false
        val digitOrLetter = text.count { it.isLetterOrDigit() }
        return digitOrLetter >= 2
    }

    private fun computeIoU(
        ax: Float, ay: Float, aw: Float, ah: Float,
        bx: Float, by: Float, bw: Float, bh: Float
    ): Float {
        val ix1 = max(ax, bx)
        val iy1 = max(ay, by)
        val ix2 = min(ax + aw, bx + bw)
        val iy2 = min(ay + ah, by + bh)
        if (ix2 <= ix1 || iy2 <= iy1) return 0f
        val inter = (ix2 - ix1) * (iy2 - iy1)
        val union = aw * ah + bw * bh - inter
        return if (union <= 0f) 0f else (inter / union).coerceIn(0f, 1f)
    }

    private fun containmentRatio(
        innerX: Float, innerY: Float, innerW: Float, innerH: Float,
        outerX: Float, outerY: Float, outerW: Float, outerH: Float
    ): Float {
        val ix1 = max(innerX, outerX)
        val iy1 = max(innerY, outerY)
        val ix2 = min(innerX + innerW, outerX + outerW)
        val iy2 = min(innerY + innerH, outerY + outerH)
        if (ix2 <= ix1 || iy2 <= iy1) return 0f
        val inter = (ix2 - ix1) * (iy2 - iy1)
        val innerArea = max(0.00001f, innerW * innerH)
        return (inter / innerArea).coerceIn(0f, 1f)
    }

    private fun centerDistance(
        ax: Float, ay: Float, aw: Float, ah: Float,
        bx: Float, by: Float, bw: Float, bh: Float
    ): Float {
        val acx = ax + aw * 0.5f
        val acy = ay + ah * 0.5f
        val bcx = bx + bw * 0.5f
        val bcy = by + bh * 0.5f
        return hypot(acx - bcx, acy - bcy)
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

    fun onSurfaceResized() {
        previousGray = null
        previousContentRect = null
        lastGrayWidth = 0
        lastGrayHeight = 0
        lastWorkingWidth = 0
        lastWorkingHeight = 0
        hasProcessedFirstFrame = false
        lastSentSignature = ""
        pendingResend = true
    }

    fun resetTracking() {
        trackedBoxes.clear()
        previousGray = null
        previousContentRect = null
        lastGrayWidth = 0
        lastGrayHeight = 0
        lastWorkingWidth = 0
        lastWorkingHeight = 0
        lastCleared = true
        lastSentSignature = ""
        pendingResend = false
        hasProcessedFirstFrame = false
        lastAutoDetect = prefs.autoDetectViewport
        lastOffsetX = prefs.calibrationOffsetX
        lastOffsetY = prefs.calibrationOffsetY
    }

    fun close() {
        try {
            recognizer.close()
        } catch (_: Exception) {
        }
    }

    companion object {
        private const val GRAY_MAX_WIDTH = 320
        private const val TARGET_ASPECT_16_9 = 16f / 9f
        private const val BLACK_BAR_LUMA_THRESHOLD = 18
        private const val BLACK_BAR_PEAK_THRESHOLD = 32

        private const val VIEWPORT_CHANGED_RATIO_THRESHOLD = 0.006f
        private const val VIEWPORT_MEAN_DIFF_THRESHOLD = 2.2f

        // Sensitive per-box ROI thresholds so tiny transitions like "Loading..." -> "Start" trigger immediately
        private const val ROI_PIXEL_DIFF_THRESHOLD = 14
        private const val ROI_CHANGED_RATIO_THRESHOLD = 0.008f
        private const val ROI_MEAN_DIFF_THRESHOLD = 2.8f
        private const val ROI_MARGIN_FRACTION = 0.015f

        private const val MATCH_IOU_THRESHOLD = 0.45f
        private const val CENTER_DIST_THRESHOLD = 0.03f
        private const val FUZZY_SIMILARITY_THRESHOLD = 0.75f
        private const val DEADZONE_THRESHOLD = 0.02f
        private const val MISSING_TTL_CHANGED_FRAMES = 3

        private val MULTI_SPACE_REGEX = Regex("\\s+")
        private val LEADING_GLYPH_ARTIFACT_REGEX = Regex("^[\\(\\[\\{]?[△□○×✕✖◎●■▲▼◄►▸▹•·—–\\-:|+*][\\)\\]\\}]?\\s*")
        private val LEADING_PS_BUTTON_LETTER_REGEX = Regex("^[XxOo0]\\s+(?=[A-Za-z]{2,})")
    }
}

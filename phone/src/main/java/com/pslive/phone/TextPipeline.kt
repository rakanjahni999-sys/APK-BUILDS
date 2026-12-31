package com.pslive.phone

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.util.Base64
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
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

    private class AnchorPatch(
        val rectLeft: Int,
        val rectTop: Int,
        val width: Int,
        val height: Int,
        val pixels: ByteArray,
        val strokeIndices: IntArray,
        val capturedAtMs: Long
    )

    private class OcrToken(
        val text: String,
        val box: Rect
    )

    private class LineSegment(
        val text: String,
        val rect: Rect,
        val lineHeights: MutableList<Float>,
        var hadLeadingIcon: Boolean,
        var hadTrailingIcon: Boolean,
        var hasEmbeddedButtonPrompt: Boolean = false,
        val blockIndex: Int = -1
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
        var regionHint: String = "panel_or_menu",
        var src: String,
        var normalizedKey: String,
        var ar: String,
        var skipped: Boolean = false,
        var anchorPatch: AnchorPatch? = null,
        var dynamicMissCount: Int = 0,
        var firstSeenAtMs: Long = 0L,
        var lastTextChangedAtMs: Long = 0L,
        var isTypingInProgress: Boolean = false,
        var hasEmbeddedButtonPrompt: Boolean = false,
        var imageBase64: String? = null
    )

    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private val pipelineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val stateMutex = Mutex()

    private val frameCounter = AtomicLong(1L)
    private val captureEpoch = AtomicLong(0L)
    private val stopped = AtomicBoolean(false)
    private val nextBoxId = AtomicInteger(1)

    // Protected by stateMutex
    private val trackedBoxes = mutableListOf<TrackedBox>()
    private val failedBackoffUntil = HashMap<String, Long>()
    private var inFlightKeys: Set<String> = emptySet()
    @Volatile
    private var translationJob: Job? = null

    private var previousGray: GrayFrame? = null
    private var previousContentRect: Rect? = null
    private var lastGrayWidth = 0
    private var lastGrayHeight = 0
    private var lastWorkingWidth = 0
    private var lastWorkingHeight = 0
    private var lastOcrRunMs = 0L

    private var grayPixelScratch: IntArray? = null
    private var lastCleared = true
    private var lastSentSignature = ""
    private var pendingResend = false
    private var hasProcessedFirstFrame = false

    @Volatile
    private var pendingResetFlag = false
    @Volatile
    private var pendingResizeFlag = false

    private var lastAutoDetect: Boolean = prefs.autoDetectViewport
    private var lastOffsetX: Float = prefs.calibrationOffsetX
    private var lastOffsetY: Float = prefs.calibrationOffsetY
    private var lastScope: TranslationScope = prefs.translationScope

    /**
     * Called when user taps "إيقاف مؤقت" in the phone notification or UI.
     * Immediately stops pending work and clears TV overlay while keeping MediaProjection alive.
     */
    suspend fun pauseAndClear() {
        stopped.set(true)
        val epoch = captureEpoch.incrementAndGet()
        translationJob?.cancel()
        translationJob = null

        stateMutex.withLock {
            if (epoch != captureEpoch.get()) return
            trackedBoxes.clear()
            inFlightKeys = emptySet()
            previousGray = null
            hasProcessedFirstFrame = false
            lastSentSignature = ""
            AppState.updateMetrics(activeBlocksCount = 0, lastTranslateMs = 0L, addCacheHits = 0)
            val resp = tcpSender.sendClear()
            lastCleared = resp.ok
            pendingResend = !resp.ok
        }
    }

    /**
     * Called when user taps "تشغيل" in the phone notification or UI to resume immediately.
     */
    fun resumeFromPause() {
        stopped.set(false)
        captureEpoch.incrementAndGet()
        pendingResetFlag = false
        pendingResizeFlag = true
    }

    /**
     * Called immediately when CaptureService detects a black transition / loading frame.
     * Cancels any in-flight translation and clears the TV overlay right away so text never lingers.
     */
    suspend fun onBlackFrame() {
        val epoch = captureEpoch.incrementAndGet()
        translationJob?.cancel()
        translationJob = null

        stateMutex.withLock {
            if (epoch != captureEpoch.get()) return
            val hadContent = trackedBoxes.isNotEmpty() || !lastCleared
            trackedBoxes.clear()
            inFlightKeys = emptySet()
            previousGray = null
            hasProcessedFirstFrame = false
            lastSentSignature = ""
            if (hadContent) {
                AppState.updateMetrics(activeBlocksCount = 0, lastTranslateMs = 0L, addCacheHits = 0)
                val resp = tcpSender.sendClear()
                lastCleared = resp.ok
                pendingResend = !resp.ok
            }
        }
    }

    suspend fun processFrame(sourceBitmap: Bitmap) {
        stopped.set(false)
        val ocrStart = System.currentTimeMillis()
        val frameEpoch = captureEpoch.incrementAndGet()
        val maxWidth = if (sourceBitmap.height > sourceBitmap.width) 1080 else 1280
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
            val scope = prefs.translationScope
            val activeGameName = prefs.activeGameName
            val typewriterWait = prefs.typewriterWaitEnabled
            val psIconsOn = prefs.psIconsEnabled

            val workW = workingBitmap.width
            val workH = workingBitmap.height
            val currentGray = toGrayFrame(workingBitmap)

            val contentRect = detectContentRect(
                gray = currentGray,
                workW = workW,
                workH = workH,
                autoDetect = autoDetect
            )

            var shouldSkipOcr = false
            var effectiveRect = contentRect
            stateMutex.withLock {
                applyPendingFlagsLocked()

                val autoDetectChanged = autoDetect != lastAutoDetect
                val scopeChanged = scope != lastScope
                val offsetsChanged = abs(offsetX - lastOffsetX) > 0.0001f ||
                    abs(offsetY - lastOffsetY) > 0.0001f

                lastAutoDetect = autoDetect
                lastScope = scope
                lastOffsetX = offsetX
                lastOffsetY = offsetY

                if (autoDetectChanged) {
                    previousGray = null
                    previousContentRect = null
                    hasProcessedFirstFrame = false
                    trackedBoxes.clear()
                    inFlightKeys = emptySet()
                    translationJob?.cancel()
                    translationJob = null
                    lastSentSignature = ""
                } else if (scopeChanged) {
                    previousGray = null
                    hasProcessedFirstFrame = false
                    lastSentSignature = ""
                    pendingResend = true
                    if (scope == TranslationScope.SUBTITLES_ONLY) {
                        trackedBoxes.removeAll { tb ->
                            val cy = tb.rawY + tb.rawH * 0.5f
                            cy < SUBTITLE_BAND_TOP || cy > SUBTITLE_BAND_BOTTOM
                        }
                    }
                } else if (offsetsChanged && trackedBoxes.isNotEmpty()) {
                    reapplyCalibrationToTrackedBoxes(offsetX, offsetY)
                    pendingResend = true
                }

                val sameFrameDims = previousGray != null &&
                    lastGrayWidth == currentGray.width &&
                    lastGrayHeight == currentGray.height &&
                    lastWorkingWidth == workW &&
                    lastWorkingHeight == workH

                val prevRectSnap = previousContentRect
                val sameContentRect = prevRectSnap != null &&
                    isRectClose(prevRectSnap, contentRect, workW, workH)

                effectiveRect = if (sameFrameDims && sameContentRect && prevRectSnap != null) {
                    prevRectSnap
                } else {
                    contentRect
                }

                val now = System.currentTimeMillis()
                val hasReadyBoxToTranslate = trackedBoxes.any { tb ->
                    tb.ar.isEmpty() && !tb.skipped &&
                        isBoxReadyToTranslate(tb, now, typewriterWait) &&
                        now >= (failedBackoffUntil[tb.normalizedKey] ?: 0L) &&
                        (translationJob?.isActive != true)
                }

                val prevGray = previousGray
                if (hasProcessedFirstFrame && sameFrameDims && sameContentRect && prevGray != null) {
                    val grayContentRect = mapRectToGray(effectiveRect, workW, workH, currentGray.width, currentGray.height)

                    var anyBoxChanged = false
                    for (tb in trackedBoxes) {
                        val anchor = tb.anchorPatch
                        if (anchor != null) {
                            if (!isAnchorStillIntact(anchor, currentGray, now)) {
                                anyBoxChanged = true
                                break
                            }
                        } else if (isBoxRoiChanged(prevGray, currentGray, grayContentRect, tb)) {
                            anyBoxChanged = true
                            break
                        }
                    }

                    if (!anyBoxChanged) {
                        val viewportDiff = computeRegionDiff(prevGray, currentGray, grayContentRect, pixelDiffThreshold = 14)
                        val viewportUnchanged = viewportDiff.changedRatio < VIEWPORT_CHANGED_RATIO_THRESHOLD &&
                            viewportDiff.meanAbsDiff < VIEWPORT_MEAN_DIFF_THRESHOLD

                        val heartbeatDue = (now - lastOcrRunMs) >= STATIC_SCREEN_HEARTBEAT_MS

                        if (viewportUnchanged && !heartbeatDue) {
                            if (pendingResend) {
                                if (trackedBoxes.any { it.ar.isNotBlank() }) {
                                    sendCurrentTrackedBlocksLocked(0L, 0)
                                } else if (!lastCleared) {
                                    val resp = tcpSender.sendClear()
                                    if (resp.ok) {
                                        lastCleared = true
                                        lastSentSignature = ""
                                        pendingResend = false
                                    }
                                }
                            }
                            // Critical for Typewriter Mode (Avatar Legends):
                            // Once typing finishes, the screen becomes static — dispatch translation immediately
                            // the moment the settle timer expires without waiting for another OCR pass!
                            if (hasReadyBoxToTranslate) {
                                scheduleMissingTranslationsLocked(typewriterWait)
                            }
                            shouldSkipOcr = true
                        }
                    }
                }
            }

            if (shouldSkipOcr) {
                return
            }

            // Run ML Kit OCR off the mutex (typically 25-60ms on device)
            val currentBlocks: List<NormalizedBlock> = try {
                val image = InputImage.fromBitmap(workingBitmap, 0)
                val result = recognizer.process(image).await()
                extractNormalizedBlocks(
                    textBlocks = result.textBlocks,
                    contentRect = effectiveRect,
                    workingBitmap = workingBitmap,
                    offsetX = offsetX,
                    offsetY = offsetY,
                    scope = scope,
                    activeGameName = activeGameName,
                    psIconsEnabled = psIconsOn
                )
            } catch (e: Exception) {
                AppState.setStage(
                    DiagnosticStage.OCR,
                    StageLevel.ERROR,
                    "خطأ أثناء قراءة النصوص: ${e.message ?: "غير معروف"}"
                )
                return
            }

            if (frameEpoch != captureEpoch.get()) {
                return
            }

            val ocrElapsed = System.currentTimeMillis() - ocrStart
            AppState.updateMetrics(lastOcrMs = ocrElapsed, incrementFrames = true)

            stateMutex.withLock {
                applyPendingFlagsLocked()
                if (frameEpoch != captureEpoch.get()) {
                    return
                }

                val now = System.currentTimeMillis()
                val prevRectForLock = previousContentRect
                val sameGrayGrid = previousGray != null &&
                    lastGrayWidth == currentGray.width &&
                    lastGrayHeight == currentGray.height &&
                    prevRectForLock != null &&
                    isRectClose(prevRectForLock, effectiveRect, workW, workH)
                val grayContentRect = mapRectToGray(effectiveRect, workW, workH, currentGray.width, currentGray.height)

                lastOcrRunMs = now
                previousGray = currentGray
                previousContentRect = Rect(effectiveRect)
                lastGrayWidth = currentGray.width
                lastGrayHeight = currentGray.height
                lastWorkingWidth = workW
                lastWorkingHeight = workH
                hasProcessedFirstFrame = true

                val hadTrackedBoxes = trackedBoxes.isNotEmpty()
                val vpLabel = "${effectiveRect.width()}×${effectiveRect.height()}"

                // PIXEL-ANCHOR LOCK:
                // Any already-translated box whose exact underlying screen pixels (including its letter strokes)
                // have NOT changed stays LOCKED in place.
                val lockedBoxes = mutableListOf<TrackedBox>()
                val unlockedBoxes = mutableListOf<TrackedBox>()
                for (tb in trackedBoxes) {
                    val anchor = tb.anchorPatch
                    if (sameGrayGrid && tb.ar.isNotBlank() && anchor != null && isAnchorStillIntact(anchor, currentGray, now)) {
                        tb.dynamicMissCount = 0
                        lockedBoxes.add(tb)
                    } else {
                        unlockedBoxes.add(tb)
                    }
                }

                // CASE 1: Zero valid text from OCR AND no pixel-locked boxes remain -> clear TV IMMEDIATELY (0ms)
                if (currentBlocks.isEmpty() && lockedBoxes.isEmpty()) {
                    translationJob?.cancel()
                    translationJob = null
                    inFlightKeys = emptySet()
                    trackedBoxes.clear()

                    AppState.setStage(
                        DiagnosticStage.OCR,
                        StageLevel.OK,
                        "لا توجد نصوص داخل إطار اللعبة ($vpLabel — ${ocrElapsed}ms)"
                    )
                    AppState.updateMetrics(activeBlocksCount = 0, lastTranslateMs = 0L, addCacheHits = 0)
                    if (hadTrackedBoxes || !lastCleared || pendingResend) {
                        val resp = tcpSender.sendClear()
                        lastCleared = resp.ok
                        lastSentSignature = ""
                        pendingResend = !resp.ok
                    }
                    return
                }

                // Filter out OCR detections that overlap an already pixel-locked box
                // (UNLESS the new detection is significantly wider/taller, e.g. typewriter text still growing!)
                val freeDetections = mutableListOf<NormalizedBlock>()
                for (det in currentBlocks) {
                    val overlapsLocked = lockedBoxes.any { lb ->
                        val detGrew = det.normalizedKey.length > lb.normalizedKey.length + 3 &&
                            isTypewriterContinuation(lb.normalizedKey, det.normalizedKey)
                        if (detGrew) return@any false
                        val iou = computeIoU(lb.rawX, lb.rawY, lb.rawW, lb.rawH, det.rawX, det.rawY, det.rawW, det.rawH)
                        if (iou >= 0.22f) return@any true
                        val detInLocked = containmentRatio(det.rawX, det.rawY, det.rawW, det.rawH, lb.rawX, lb.rawY, lb.rawW, lb.rawH)
                        val lockedInDet = containmentRatio(lb.rawX, lb.rawY, lb.rawW, lb.rawH, det.rawX, det.rawY, det.rawW, det.rawH)
                        val cyDiff = abs((lb.rawY + lb.rawH * 0.5f) - (det.rawY + det.rawH * 0.5f))
                        (detInLocked >= 0.50f || lockedInDet >= 0.50f) && cyDiff <= 0.03f
                    }
                    if (!overlapsLocked) {
                        freeDetections.add(det)
                    }
                }

                // Match remaining OCR detections against unlockedBoxes (including growing typewriter boxes!)
                val existingMatched = BooleanArray(unlockedBoxes.size)
                val nextTracked = mutableListOf<TrackedBox>()
                nextTracked.addAll(lockedBoxes)
                var instantHits = lockedBoxes.size
                var latestInstantSource: String? = null
                var typingBoxesCount = 0

                for (det in freeDetections) {
                    var bestIdx = -1
                    var bestScore = -1f

                    for (j in unlockedBoxes.indices) {
                        if (existingMatched[j]) continue
                        val ex = unlockedBoxes[j]
                        val iou = computeIoU(ex.rawX, ex.rawY, ex.rawW, ex.rawH, det.rawX, det.rawY, det.rawW, det.rawH)
                        val dist = centerDistance(ex.rawX, ex.rawY, ex.rawW, ex.rawH, det.rawX, det.rawY, det.rawW, det.rawH)
                        val sim = similarity(ex.normalizedKey, det.normalizedKey)
                        val sameRegion = iou >= MATCH_IOU_THRESHOLD || dist < CENTER_DIST_THRESHOLD

                        // Typewriter growth match: same top-left anchor or same subtitle row while text extends rightward/downward
                        val sameTopLeftAnchor = abs(ex.rawX - det.rawX) <= 0.055f && abs(ex.rawY - det.rawY) <= 0.045f
                        val sameSubtitleRow = abs(ex.rawY - det.rawY) <= 0.05f &&
                            (ex.rawY + ex.rawH * 0.5f >= 0.55f) &&
                            horizontalOverlapRatio(ex.rawX, ex.rawW, det.rawX, det.rawW) >= 0.25f
                        val typewriterMatch = (sameTopLeftAnchor || sameSubtitleRow) &&
                            (isTypewriterContinuation(ex.normalizedKey, det.normalizedKey) ||
                                isTypewriterContinuation(det.normalizedKey, ex.normalizedKey))

                        if (sameRegion || typewriterMatch || (sim >= 0.85f && dist < 0.08f)) {
                            val score = iou * 2f + (1f - dist.coerceIn(0f, 1f)) + sim * 0.5f +
                                (if (typewriterMatch) 1.5f else 0f)
                            if (score > bestScore) {
                                bestScore = score
                                bestIdx = j
                            }
                        }
                    }

                    val box: TrackedBox = if (bestIdx >= 0) {
                        existingMatched[bestIdx] = true
                        val ex = unlockedBoxes[bestIdx]
                        val sim = similarity(ex.normalizedKey, det.normalizedKey)
                        val wOverlap = wordOverlapRatio(ex.normalizedKey, det.normalizedKey)
                        val isGrowing = typewriterWait && isTypewriterContinuation(ex.normalizedKey, det.normalizedKey)

                        // If typing grew, treat it as changed and mark typing-in-progress so we wait until it finishes!
                        val textChanged = isGrowing ||
                            (sim < FUZZY_SIMILARITY_THRESHOLD && wOverlap < WORD_OVERLAP_KEEP_THRESHOLD)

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
                            ex.regionHint = det.regionHint
                            applyCalibration(ex, offsetX, offsetY)
                        }

                        ex.dynamicMissCount = 0
                        if (det.hasEmbeddedButtonPrompt && !det.imageBase64.isNullOrBlank()) {
                            ex.hasEmbeddedButtonPrompt = true
                            ex.imageBase64 = det.imageBase64
                        }

                        if (!textChanged && (ex.ar.isNotBlank() || ex.skipped)) {
                            if (ex.ar.isNotBlank()) instantHits++
                            ex.isTypingInProgress = false
                        } else if (textChanged) {
                            ex.src = det.sourceText
                            ex.normalizedKey = det.normalizedKey
                            ex.lineCount = det.lineCount
                            ex.avgLineHeightNorm = det.avgLineHeightNorm
                            ex.regionHint = det.regionHint
                            ex.hasEmbeddedButtonPrompt = det.hasEmbeddedButtonPrompt
                            ex.imageBase64 = det.imageBase64
                            ex.ar = ""
                            ex.skipped = false
                            ex.lastTextChangedAtMs = now
                            ex.isTypingInProgress = isGrowing || shouldTreatAsTypewriterCandidate(det, typewriterWait)
                        }
                        ex.anchorPatch = captureAnchorPatch(currentGray, grayContentRect, ex, now)
                        ex
                    } else {
                        val created = TrackedBox(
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
                            regionHint = det.regionHint,
                            src = det.sourceText,
                            normalizedKey = det.normalizedKey,
                            ar = "",
                            skipped = false,
                            firstSeenAtMs = now,
                            lastTextChangedAtMs = now,
                            isTypingInProgress = shouldTreatAsTypewriterCandidate(det, typewriterWait),
                            hasEmbeddedButtonPrompt = det.hasEmbeddedButtonPrompt,
                            imageBase64 = det.imageBase64
                        )
                        created.anchorPatch = captureAnchorPatch(currentGray, grayContentRect, created, now)
                        created
                    }

                    // Instant local hits (< 1ms) resolve immediately ONLY when not actively growing mid-sentence
                    if (box.ar.isEmpty() && !box.skipped && !box.isTypingInProgress) {
                        val hasVision = psIconsOn && box.hasEmbeddedButtonPrompt && !box.imageBase64.isNullOrBlank()
                        when (val hit = translator.lookupInstant(box.src, box.regionHint, hasVisionImage = hasVision)) {
                            is TranslatorEngine.InstantLookup.Hit -> {
                                box.ar = hit.ar
                                instantHits++
                                if (latestInstantSource == null) latestInstantSource = hit.sourceLabel
                            }
                            is TranslatorEngine.InstantLookup.Skip -> {
                                box.skipped = true
                            }
                            is TranslatorEngine.InstantLookup.Miss -> {
                                // Will be translated asynchronously once ready
                            }
                        }
                    }

                    if (box.ar.isEmpty() && !box.skipped && !isBoxReadyToTranslate(box, now, typewriterWait)) {
                        typingBoxesCount++
                    }

                    nextTracked.add(box)
                }

                // Dynamic-background 1-frame subtitle grace for moving 3D backgrounds
                for (j in unlockedBoxes.indices) {
                    if (existingMatched[j]) continue
                    val ex = unlockedBoxes[j]
                    if (ex.ar.isBlank() || ex.dynamicMissCount >= 1) continue
                    val overlapsNew = nextTracked.any { nb ->
                        computeIoU(ex.rawX, ex.rawY, ex.rawW, ex.rawH, nb.rawX, nb.rawY, nb.rawW, nb.rawH) > 0.25f
                    }
                    if (!overlapsNew && hasTextLikeContrast(currentGray, grayContentRect, ex)) {
                        ex.dynamicMissCount++
                        nextTracked.add(ex)
                    }
                }

                trackedBoxes.clear()
                trackedBoxes.addAll(nextTracked)
                trackedBoxes.sortBy { it.y }

                latestInstantSource?.let { AppState.setTranslationSource(it) }

                val readyCount = trackedBoxes.count { it.ar.isNotBlank() }
                val typingNote = if (typingBoxesCount > 0) " — بانتظار اكتمال الكتابة ($typingBoxesCount)" else ""
                AppState.setStage(
                    DiagnosticStage.OCR,
                    StageLevel.OK,
                    "تم رصد ${trackedBoxes.size} نص — معروض: $readyCount (مثبّت: ${lockedBoxes.size})$typingNote ($vpLabel — ${ocrElapsed}ms)"
                )

                if (readyCount > 0) {
                    sendCurrentTrackedBlocksLocked(0L, instantHits)
                } else if (hadTrackedBoxes || !lastCleared || pendingResend) {
                    val resp = tcpSender.sendClear()
                    lastCleared = resp.ok
                    lastSentSignature = ""
                    pendingResend = !resp.ok
                    AppState.updateMetrics(activeBlocksCount = 0, lastTranslateMs = 0L, addCacheHits = instantHits)
                }

                // Schedule NON-BLOCKING live translation ONLY for boxes that finished typing
                scheduleMissingTranslationsLocked(typewriterWait)
            }
        } finally {
            if (workingBitmap !== sourceBitmap) {
                workingBitmap.recycle()
            }
        }
    }

    private fun shouldTreatAsTypewriterCandidate(det: NormalizedBlock, typewriterWait: Boolean): Boolean {
        if (!typewriterWait) return false
        // Instant UI labels / short menu buttons don't need to wait
        if (TranslatorEngine.isKnownUiTerm(det.sourceText)) return false
        val words = det.sourceText.split(MULTI_SPACE_REGEX).count { it.isNotBlank() }
        // Dialogue band or multi-word narrative text: briefly verify text isn't still typing
        return det.regionHint == "subtitle" || words >= 3 || det.sourceText.length >= 18
    }

    private fun isBoxReadyToTranslate(tb: TrackedBox, nowMs: Long, typewriterWait: Boolean): Boolean {
        if (!typewriterWait) return true
        val elapsedSinceChange = nowMs - tb.lastTextChangedAtMs
        val requiredDelay = if (tb.isTypingInProgress) {
            TYPEWRITER_DONE_DELAY_MS
        } else {
            // Fast 0ms path for static short UI terms
            val words = tb.src.split(MULTI_SPACE_REGEX).count { it.isNotBlank() }
            if (tb.regionHint != "subtitle" && words <= 2 && tb.src.length < 18) 0L else INITIAL_TYPEWRITER_SETTLE_MS
        }
        return elapsedSinceChange >= requiredDelay
    }

    private fun isTypewriterContinuation(shorter: String, longer: String): Boolean {
        val a = shorter.trim()
        val b = longer.trim()
        if (a.length < 3 || b.length <= a.length + 1) return false
        if (b.startsWith(a)) return true

        val prefixLen = min(a.length, b.length)
        val bPrefix = b.substring(0, prefixLen)
        if (similarity(a, bPrefix) >= 0.78f) return true

        val wa = normalizeFilterText(a).split(' ').filter { it.length >= 2 }
        val wb = normalizeFilterText(b).split(' ').filter { it.length >= 2 }.toSet()
        if (wa.isNotEmpty() && wb.size > wa.size) {
            val matched = wa.count { it in wb }
            if (matched.toFloat() / wa.size.toFloat() >= 0.75f) return true
        }
        return false
    }

    private fun horizontalOverlapRatio(ax: Float, aw: Float, bx: Float, bw: Float): Float {
        val l = max(ax, bx)
        val r = min(ax + aw, bx + bw)
        if (r <= l) return 0f
        val minW = max(0.001f, min(aw, bw))
        return ((r - l) / minW).coerceIn(0f, 1f)
    }

    private fun captureAnchorPatch(
        gray: GrayFrame,
        grayContentRect: Rect,
        tb: TrackedBox,
        nowMs: Long
    ): AnchorPatch? {
        val r = mapNormalizedToGray(
            tb.rawX, tb.rawY, tb.rawW, tb.rawH,
            grayContentRect,
            marginFraction = 0.004f
        )
        val left = r.left.coerceIn(0, max(0, gray.width - 1))
        val top = r.top.coerceIn(0, max(0, gray.height - 1))
        val right = r.right.coerceIn(left + 1, gray.width)
        val bottom = r.bottom.coerceIn(top + 1, gray.height)
        val pw = right - left
        val ph = bottom - top
        val count = pw * ph
        if (count < 4 || count > 24000) return null

        val patch = ByteArray(count)
        val hist = IntArray(16)
        val gw = gray.width
        val src = gray.pixels
        var idx = 0
        for (y in top until bottom) {
            val rowOff = y * gw
            for (x in left until right) {
                val b = src[rowOff + x]
                patch[idx++] = b
                val lum = b.toInt() and 0xFF
                hist[lum shr 4]++
            }
        }

        var acc = 0
        val half = count / 2
        var medianLuma = 128
        for (bin in 0 until 16) {
            acc += hist[bin]
            if (acc >= half) {
                medianLuma = bin * 16 + 8
                break
            }
        }

        var strokeCount = 0
        for (i in 0 until count) {
            val lum = patch[i].toInt() and 0xFF
            if (abs(lum - medianLuma) >= ANCHOR_STROKE_CONTRAST) {
                strokeCount++
            }
        }
        val strokeIndices = IntArray(strokeCount)
        var sIdx = 0
        if (strokeCount > 0) {
            for (i in 0 until count) {
                val lum = patch[i].toInt() and 0xFF
                if (abs(lum - medianLuma) >= ANCHOR_STROKE_CONTRAST) {
                    strokeIndices[sIdx++] = i
                }
            }
        }

        return AnchorPatch(
            rectLeft = left,
            rectTop = top,
            width = pw,
            height = ph,
            pixels = patch,
            strokeIndices = strokeIndices,
            capturedAtMs = nowMs
        )
    }

    private fun isAnchorStillIntact(
        anchor: AnchorPatch,
        currentGray: GrayFrame,
        nowMs: Long
    ): Boolean {
        val left = anchor.rectLeft
        val top = anchor.rectTop
        val pw = anchor.width
        val ph = anchor.height
        if (left < 0 || top < 0 || left + pw > currentGray.width || top + ph > currentGray.height) {
            return false
        }

        val gw = currentGray.width
        val curr = currentGray.pixels
        val ref = anchor.pixels
        val total = pw * ph
        if (total <= 0 || total != ref.size) return false

        var sumDiff = 0L
        var changed = 0
        var idx = 0
        for (y in top until (top + ph)) {
            val rowOff = y * gw
            for (x in left until (left + pw)) {
                val d = abs((curr[rowOff + x].toInt() and 0xFF) - (ref[idx].toInt() and 0xFF))
                sumDiff += d
                if (d > ANCHOR_PIXEL_DIFF_THRESHOLD) changed++
                idx++
            }
        }

        val overallMean = sumDiff.toFloat() / total.toFloat()
        val overallRatio = changed.toFloat() / total.toFloat()

        val strokes = anchor.strokeIndices
        if (strokes.size >= 4) {
            if (overallMean >= ANCHOR_OVERALL_MEAN_LIMIT || overallRatio >= ANCHOR_OVERALL_RATIO_LIMIT) {
                return false
            }
            var strokeSum = 0L
            var strokeChanged = 0
            for (s in strokes) {
                val sy = s / pw
                val sx = s - sy * pw
                val currLum = curr[(top + sy) * gw + (left + sx)].toInt() and 0xFF
                val refLum = ref[s].toInt() and 0xFF
                val d = abs(currLum - refLum)
                strokeSum += d
                if (d > ANCHOR_STROKE_PIXEL_DIFF) strokeChanged++
            }
            val strokeMean = strokeSum.toFloat() / strokes.size.toFloat()
            val strokeRatio = strokeChanged.toFloat() / strokes.size.toFloat()
            return strokeMean < ANCHOR_STROKE_MEAN_LIMIT && strokeRatio < ANCHOR_STROKE_RATIO_LIMIT
        }

        if (nowMs - anchor.capturedAtMs > 1200L) return false
        return overallMean < 5.5f && overallRatio < 0.03f
    }

    private fun hasTextLikeContrast(
        gray: GrayFrame,
        grayContentRect: Rect,
        tb: TrackedBox
    ): Boolean {
        val r = mapNormalizedToGray(
            tb.rawX, tb.rawY, tb.rawW, tb.rawH,
            grayContentRect,
            marginFraction = 0.004f
        )
        val left = r.left.coerceIn(0, max(0, gray.width - 1))
        val top = r.top.coerceIn(0, max(0, gray.height - 1))
        val right = r.right.coerceIn(left + 1, gray.width)
        val bottom = r.bottom.coerceIn(top + 1, gray.height)
        val gw = gray.width
        val px = gray.pixels
        var minLum = 255
        var maxLum = 0
        for (y in top until bottom) {
            val rowOff = y * gw
            for (x in left until right) {
                val l = px[rowOff + x].toInt() and 0xFF
                if (l < minLum) minLum = l
                if (l > maxLum) maxLum = l
            }
        }
        return (maxLum - minLum) >= 42
    }

    private fun scheduleMissingTranslationsLocked(typewriterWait: Boolean = prefs.typewriterWaitEnabled) {
        val now = System.currentTimeMillis()
        if (failedBackoffUntil.size > 64) {
            failedBackoffUntil.entries.removeAll { it.value <= now }
        }

        // Only translate boxes that have settled (finished typing) and are not backed off
        val missingBoxes = trackedBoxes.filter { tb ->
            tb.ar.isEmpty() && !tb.skipped &&
                isBoxReadyToTranslate(tb, now, typewriterWait) &&
                now >= (failedBackoffUntil[tb.normalizedKey] ?: 0L)
        }

        if (missingBoxes.isEmpty()) {
            if (translationJob?.isActive == true && inFlightKeys.none { k -> trackedBoxes.any { it.normalizedKey == k && it.ar.isEmpty() && !it.skipped } }) {
                translationJob?.cancel()
                translationJob = null
                inFlightKeys = emptySet()
            }
            return
        }

        val missingKeySet = missingBoxes.mapTo(HashSet()) { it.normalizedKey }
        val activeJob = translationJob
        if (activeJob?.isActive == true) {
            val hasOverlap = inFlightKeys.any { it in missingKeySet }
            if (hasOverlap) {
                return
            }
            activeJob.cancel()
        }

        val orderedMissing = missingBoxes.sortedBy {
            when {
                it.hasEmbeddedButtonPrompt -> 0
                it.regionHint == "subtitle" -> 1
                it.regionHint == "panel_or_menu" -> 2
                else -> 3
            }
        }

        val psIconsOn = prefs.psIconsEnabled
        val uniqueKeys = ArrayList<String>(min(MAX_GEMINI_BATCH_ITEMS, orderedMissing.size))
        val uniqueCandidates = ArrayList<TranslationCandidate>(min(MAX_GEMINI_BATCH_ITEMS, orderedMissing.size))
        val seen = HashSet<String>()
        var visionCropsUsed = 0

        for (tb in orderedMissing) {
            if (seen.add(tb.normalizedKey)) {
                val attachVision = psIconsOn && tb.hasEmbeddedButtonPrompt &&
                    !tb.imageBase64.isNullOrBlank() && visionCropsUsed < MAX_VISION_CROPS_PER_BATCH
                if (attachVision) visionCropsUsed++

                uniqueKeys.add(tb.normalizedKey)
                uniqueCandidates.add(
                    TranslationCandidate(
                        text = tb.src,
                        regionHint = tb.regionHint,
                        imageBase64 = if (attachVision) tb.imageBase64 else null,
                        allowPsIcons = psIconsOn && tb.hasEmbeddedButtonPrompt
                    )
                )
                if (uniqueCandidates.size >= MAX_GEMINI_BATCH_ITEMS) break
            }
        }

        if (uniqueCandidates.isEmpty()) return

        inFlightKeys = uniqueKeys.toSet()
        val startMs = System.currentTimeMillis()

        translationJob = pipelineScope.launch {
            val outcome = try {
                translator.translateCandidatesDetailed(uniqueCandidates)
            } catch (_: Exception) {
                return@launch
            }

            if (!isActive) return@launch
            val elapsedMs = System.currentTimeMillis() - startMs

            stateMutex.withLock {
                if (!isActive || stopped.get() || pendingResetFlag) return@withLock
                inFlightKeys = emptySet()

                val finishNow = System.currentTimeMillis()
                var anyUpdated = false

                for (k in uniqueKeys.indices) {
                    val key = uniqueKeys[k]
                    val ar = outcome.results.getOrElse(k) { "" }.trim()
                    val wasSkipped = outcome.skippedIndices.contains(k)

                    if (ar.isNotBlank()) {
                        failedBackoffUntil.remove(key)
                        for (tb in trackedBoxes) {
                            if (tb.ar.isEmpty() && (tb.normalizedKey == key || similarity(tb.normalizedKey, key) >= 0.85f)) {
                                tb.ar = ar
                                tb.skipped = false
                                tb.isTypingInProgress = false
                                anyUpdated = true
                            }
                        }
                    } else if (wasSkipped) {
                        for (tb in trackedBoxes) {
                            if (tb.normalizedKey == key) {
                                tb.skipped = true
                            }
                        }
                    } else {
                        val backoffMs = if (outcome.hadApiFailure) API_RETRY_BACKOFF_MS else EMPTY_RETRY_BACKOFF_MS
                        failedBackoffUntil[key] = finishNow + backoffMs
                    }
                }

                if (anyUpdated && trackedBoxes.any { it.ar.isNotBlank() }) {
                    sendCurrentTrackedBlocksLocked(elapsedMs, outcome.cacheHits)
                }

                val twWait = prefs.typewriterWaitEnabled
                val stillMissing = trackedBoxes.any { tb ->
                    tb.ar.isEmpty() && !tb.skipped &&
                        isBoxReadyToTranslate(tb, finishNow, twWait) &&
                        finishNow >= (failedBackoffUntil[tb.normalizedKey] ?: 0L)
                }
                if (stillMissing && trackedBoxes.isNotEmpty()) {
                    scheduleMissingTranslationsLocked(twWait)
                }
            }
        }
    }

    private fun applyPendingFlagsLocked() {
        if (pendingResetFlag) {
            pendingResetFlag = false
            pendingResizeFlag = false
            trackedBoxes.clear()
            failedBackoffUntil.clear()
            inFlightKeys = emptySet()
            previousGray = null
            previousContentRect = null
            lastGrayWidth = 0
            lastGrayHeight = 0
            lastWorkingWidth = 0
            lastWorkingHeight = 0
            lastOcrRunMs = 0L
            lastCleared = true
            lastSentSignature = ""
            pendingResend = false
            hasProcessedFirstFrame = false
            lastAutoDetect = prefs.autoDetectViewport
            lastScope = prefs.translationScope
            lastOffsetX = prefs.calibrationOffsetX
            lastOffsetY = prefs.calibrationOffsetY
        } else if (pendingResizeFlag) {
            pendingResizeFlag = false
            previousGray = null
            previousContentRect = null
            lastGrayWidth = 0
            lastGrayHeight = 0
            lastWorkingWidth = 0
            lastWorkingHeight = 0
            lastOcrRunMs = 0L
            hasProcessedFirstFrame = false
            lastSentSignature = ""
            pendingResend = true
            for (tb in trackedBoxes) {
                tb.anchorPatch = null
            }
        }
    }

    private suspend fun sendCurrentTrackedBlocksLocked(trElapsed: Long, cacheHits: Int) {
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

        val isPortraitFrame = workH > workW * 1.15f
        val maxTopScan = if (isPortraitFrame) (gh * 44) / 100 else gh / 3
        val minBottomScan = if (isPortraitFrame) (gh * 56) / 100 else (gh * 2) / 3
        var topG = 0
        while (topG < maxTopScan && isGrayRowBlack(px, gw, topG)) {
            topG++
        }
        var bottomG = gh - 1
        while (bottomG > minBottomScan && isGrayRowBlack(px, gw, bottomG)) {
            bottomG--
        }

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

        val scaleX = workW.toFloat() / gw.toFloat()
        val scaleY = workH.toFloat() / gh.toFloat()

        var left = (leftG * scaleX).roundToInt().coerceIn(0, workW - 1)
        var top = (topG * scaleY).roundToInt().coerceIn(0, workH - 1)
        var right = ((rightG + 1) * scaleX).roundToInt().coerceIn(left + 1, workW)
        var bottom = ((bottomG + 1) * scaleY).roundToInt().coerceIn(top + 1, workH)

        val foundBlackBars = topG > 0 || bottomG < gh - 1 || leftG > 0 || rightG < gw - 1

        val minHeightKeepRatio = if (isPortraitFrame) 0.20f else 0.45f
        if ((right - left) < workW * 0.45f || (bottom - top) < workH * minHeightKeepRatio) {
            left = 0
            top = 0
            right = workW
            bottom = workH
        }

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
        workingBitmap: Bitmap,
        offsetX: Float,
        offsetY: Float,
        scope: TranslationScope,
        activeGameName: String,
        psIconsEnabled: Boolean
    ): List<NormalizedBlock> {
        val crW = contentRect.width().toFloat()
        val crH = contentRect.height().toFloat()
        if (crW <= 1f || crH <= 1f) return emptyList()

        val rawSegments = extractLineSegments(textBlocks, contentRect, psIconsEnabled)
        if (rawSegments.isEmpty()) return emptyList()

        val mergedSegments = mergeVerticalSegments(rawSegments, contentRect)
        val totalSegments = mergedSegments.size

        val out = mutableListOf<NormalizedBlock>()
        var cropsEncoded = 0

        for (seg in mergedSegments) {
            val cleaned = seg.text.trim()
            if (!isMeaningfulEnglishText(cleaned)) continue

            val box = seg.rect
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

            val rawX = ((interLeft - contentRect.left).toFloat() / crW).coerceIn(0f, 1f)
            val rawY = ((interTop - contentRect.top).toFloat() / crH).coerceIn(0f, 1f)
            val rawW = ((interRight - interLeft).toFloat() / crW).coerceIn(0.01f, 1f - rawX)
            val rawH = ((interBottom - interTop).toFloat() / crH).coerceIn(0.01f, 1f - rawY)

            val centerYNorm = rawY + rawH * 0.5f

            if (scope == TranslationScope.SUBTITLES_ONLY &&
                (centerYNorm < SUBTITLE_BAND_TOP || centerYNorm > SUBTITLE_BAND_BOTTOM)
            ) {
                continue
            }

            if (rawW < 0.015f || rawH > 0.50f) continue

            val lineCount = seg.lineHeights.size.coerceAtLeast(1)

            if (isPhoneNotificationOrSystemBar(cleaned, box, workingBitmap)) {
                continue
            }

            if (shouldSkipByFastPreFilter(cleaned, rawH, lineCount, activeGameName)) {
                continue
            }

            val avgLineHeightNorm = if (seg.lineHeights.isNotEmpty()) {
                (seg.lineHeights.average().toFloat() / crH).coerceIn(0.008f, 0.25f)
            } else {
                (rawH / lineCount.toFloat()).coerceIn(0.008f, 0.25f)
            }

            val hadIcon = seg.hadLeadingIcon || seg.hadTrailingIcon
            val regionHint = classifyRegionHint(cleaned, centerYNorm, lineCount, totalSegments, hadIcon)

            // Attach a compact JPEG crop for Gemini Vision ONLY on action/button/combo prompts
            val isPrompt = psIconsEnabled && (seg.hasEmbeddedButtonPrompt || isActionButtonPromptText(cleaned))
            val cropB64 = if (isPrompt && cropsEncoded < MAX_VISION_CROPS_PER_BATCH) {
                cropsEncoded++
                encodePromptCropBase64(workingBitmap, box, contentRect)
            } else {
                null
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
                    regionHint = regionHint,
                    sourceText = cleaned,
                    normalizedKey = cleaned.lowercase(),
                    hasEmbeddedButtonPrompt = isPrompt,
                    imageBase64 = cropB64
                )
            )
        }

        return out.sortedWith(compareBy<NormalizedBlock> { it.y }.thenBy { it.x }).take(24)
    }

    private fun encodePromptCropBase64(
        workingBitmap: Bitmap,
        segRect: Rect,
        contentRect: Rect
    ): String? {
        return try {
            val h = max(12, segRect.height())
            // Generous horizontal padding so leading/trailing D-Pad arrows or PS icons right next to the text are visible!
            val padX = max(24, (h * 2.2f).roundToInt())
            val padY = max(10, (h * 0.55f).roundToInt())

            val left = (segRect.left - padX).coerceIn(contentRect.left, max(contentRect.left, workingBitmap.width - 2))
            val top = (segRect.top - padY).coerceIn(contentRect.top, max(contentRect.top, workingBitmap.height - 2))
            val right = (segRect.right + padX).coerceIn(left + 2, min(contentRect.right, workingBitmap.width))
            val bottom = (segRect.bottom + padY).coerceIn(top + 2, min(contentRect.bottom, workingBitmap.height))

            val cw = right - left
            val ch = bottom - top
            if (cw < 8 || ch < 8) return null

            val cropped = Bitmap.createBitmap(workingBitmap, left, top, cw, ch)
            val scaled = if (cw > VISION_CROP_MAX_WIDTH) {
                val ratio = VISION_CROP_MAX_WIDTH.toFloat() / cw.toFloat()
                val newH = max(8, (ch * ratio).roundToInt())
                Bitmap.createScaledBitmap(cropped, VISION_CROP_MAX_WIDTH, newH, true).also {
                    cropped.recycle()
                }
            } else {
                cropped
            }

            val baos = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, 76, baos)
            scaled.recycle()
            Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
        } catch (_: Exception) {
            null
        }
    }

    private fun extractLineSegments(
        textBlocks: List<Text.TextBlock>,
        contentRect: Rect,
        psIconsEnabled: Boolean
    ): List<LineSegment> {
        val segments = mutableListOf<LineSegment>()

        for ((blockIdx, block) in textBlocks.withIndex()) {
            for (line in block.lines) {
                val lineBox = line.boundingBox
                val rawElements = line.elements
                val tokens = rawElements.mapNotNull { el ->
                    val elBox = el.boundingBox ?: return@mapNotNull null
                    val elText = el.text
                        .replace("®", "")
                        .replace("™", "")
                        .replace("©", "")
                        .trim()
                    if (elText.isEmpty() || elBox.width() <= 0 || elBox.height() <= 0) return@mapNotNull null
                    OcrToken(elText, elBox)
                }.sortedBy { it.box.left }

                if (tokens.isEmpty()) continue

                val firstLeft = tokens.first().box.left
                val lastRight = tokens.last().box.right
                val top = tokens.minOf { it.box.top }
                val bottom = tokens.maxOf { it.box.bottom }
                if (lastRight <= contentRect.left || firstLeft >= contentRect.right ||
                    bottom <= contentRect.top || top >= contentRect.bottom
                ) {
                    continue
                }

                val avgCharHeight = computeMedianHeight(tokens, lineBox?.height()?.toFloat() ?: 20f)
                val fullLineRawText = tokens.joinToString(" ") { it.text }

                // Check if this entire line is an instructional action/combo prompt (e.g. "Press [□] to block",
                // "Hold [L1] + [✕] to dodge", "Use [⬇] + [△] for Special Move") when PS Icons mode is ON.
                // Keep it unified as ONE prompt segment with [BTN] / [PS_*] placeholders instead of splitting it!
                if (psIconsEnabled && isActionButtonPromptLine(fullLineRawText, tokens, avgCharHeight)) {
                    val promptParts = mutableListOf<String>()
                    var unionL = tokens[0].box.left
                    var unionT = tokens[0].box.top
                    var unionR = tokens[0].box.right
                    var unionB = tokens[0].box.bottom
                    var prevRight = tokens[0].box.right

                    for (i in tokens.indices) {
                        val tok = tokens[i]
                        val b = tok.box
                        if (b.left < unionL) unionL = b.left
                        if (b.top < unionT) unionT = b.top
                        if (b.right > unionR) unionR = b.right
                        if (b.bottom > unionB) unionB = b.bottom

                        // Detect an un-OCRed button/arrow graphic gap inside the prompt (e.g., "Press   to block")
                        if (i > 0) {
                            val gap = b.left - prevRight
                            if (gap >= PROMPT_ICON_GAP_MIN_FACTOR * avgCharHeight &&
                                gap <= PROMPT_ICON_GAP_MAX_FACTOR * avgCharHeight &&
                                promptParts.lastOrNull() != TranslatorEngine.BTN_PLACEHOLDER
                            ) {
                                promptParts.add(TranslatorEngine.BTN_PLACEHOLDER)
                            }
                        }

                        val explicitPsToken = mapExplicitControllerToken(tok.text)
                        if (explicitPsToken != null) {
                            promptParts.add(explicitPsToken)
                        } else if (isControllerOrSymbolIcon(tok.text, i == 0 || i == tokens.lastIndex)) {
                            if (promptParts.lastOrNull() != TranslatorEngine.BTN_PLACEHOLDER) {
                                promptParts.add(TranslatorEngine.BTN_PLACEHOLDER)
                            }
                        } else {
                            promptParts.add(tok.text)
                        }
                        prevRight = b.right
                    }

                    val assembled = promptParts.joinToString(" ")
                        .replace(MULTI_SPACE_REGEX, " ")
                        .trim()

                    if (isMeaningfulEnglishText(assembled)) {
                        val segHeight = max(1, unionB - unionT).toFloat()
                        segments.add(
                            LineSegment(
                                text = assembled,
                                rect = Rect(unionL, unionT, unionR, unionB),
                                lineHeights = mutableListOf(segHeight),
                                hadLeadingIcon = false,
                                hadTrailingIcon = false,
                                hasEmbeddedButtonPrompt = true,
                                blockIndex = blockIdx
                            )
                        )
                        continue
                    }
                }

                // Standard element-level parsing for menus, dialogues, HUD labels, and bottom navigation bars
                val tokenAction = IntArray(tokens.size)

                for (i in tokens.indices) {
                    val isLineEdge = (i == 0 || i == tokens.lastIndex)
                    val tok = tokens[i]
                    val prevTok = if (i > 0) tokens[i - 1] else null
                    val nextTok = if (i + 1 < tokens.size) tokens[i + 1] else null

                    val insideLowercaseSentence = !isLineEdge &&
                        prevTok != null && nextTok != null &&
                        prevTok.text.any { it.isLowerCase() } &&
                        nextTok.text.firstOrNull()?.isLowerCase() == true

                    if (insideLowercaseSentence && isLikelyInlineTrademarkMisread(tok.text)) {
                        tokenAction[i] = ACTION_SKIP_NO_SPLIT
                        continue
                    }

                    if (isControllerOrSymbolIcon(tok.text, isLineEdge)) {
                        tokenAction[i] = if (insideLowercaseSentence) ACTION_SKIP_NO_SPLIT else ACTION_STRIP_AND_SPLIT
                    }
                }

                var atSegmentStart = true
                for (i in tokens.indices) {
                    if (tokenAction[i] == ACTION_STRIP_AND_SPLIT) {
                        atSegmentStart = true
                        continue
                    }
                    if (tokenAction[i] == ACTION_SKIP_NO_SPLIT) {
                        continue
                    }
                    val token = tokens[i]
                    val nextKept = findNextKept(tokens, tokenAction, i + 1)
                    val prevKept = findPrevKept(tokens, tokenAction, i - 1)
                    val isSegStart = atSegmentStart || prevKept == null ||
                        (token.box.left - prevKept.box.right) > HORIZONTAL_SPLIT_GAP_FACTOR * avgCharHeight

                    if (isSegStart && isLeadingSingleCharIcon(token, nextKept, tokens.size, avgCharHeight)) {
                        tokenAction[i] = ACTION_STRIP_AND_SPLIT
                        atSegmentStart = true
                        continue
                    }

                    if (isStandaloneSymbol(token.text) && (nextKept == null || isSegStart)) {
                        tokenAction[i] = ACTION_STRIP_AND_SPLIT
                        atSegmentStart = true
                        continue
                    }

                    atSegmentStart = false
                }

                val currentTokens = mutableListOf<OcrToken>()
                var currentHadLeadingIcon = false
                var pendingLeadingIcon = false
                var strippedSinceLastKept = false

                fun flushSegment(hadTrailingIcon: Boolean) {
                    if (currentTokens.isEmpty()) return
                    var startIdx = 0
                    var endIdx = currentTokens.lastIndex
                    var leadIcon = currentHadLeadingIcon
                    var trailIcon = hadTrailingIcon
                    while (startIdx <= endIdx && isStandaloneSymbol(currentTokens[startIdx].text)) {
                        startIdx++
                        leadIcon = true
                    }
                    while (endIdx >= startIdx && isStandaloneSymbol(currentTokens[endIdx].text)) {
                        endIdx--
                        trailIcon = true
                    }
                    if (startIdx > endIdx) {
                        currentTokens.clear()
                        return
                    }

                    val kept = currentTokens.subList(startIdx, endIdx + 1)
                    val text = kept.joinToString(" ") { it.text }
                        .replace(MULTI_SPACE_REGEX, " ")
                        .trim()

                    if (isMeaningfulEnglishText(text)) {
                        var unionL = kept[0].box.left
                        var unionT = kept[0].box.top
                        var unionR = kept[0].box.right
                        var unionB = kept[0].box.bottom
                        for (k in 1 until kept.size) {
                            val b = kept[k].box
                            if (b.left < unionL) unionL = b.left
                            if (b.top < unionT) unionT = b.top
                            if (b.right > unionR) unionR = b.right
                            if (b.bottom > unionB) unionB = b.bottom
                        }
                        val segHeight = max(1, unionB - unionT).toFloat()
                        segments.add(
                            LineSegment(
                                text = text,
                                rect = Rect(unionL, unionT, unionR, unionB),
                                lineHeights = mutableListOf(segHeight),
                                hadLeadingIcon = leadIcon,
                                hadTrailingIcon = trailIcon,
                                hasEmbeddedButtonPrompt = false,
                                blockIndex = blockIdx
                            )
                        )
                    }
                    currentTokens.clear()
                }

                for (i in tokens.indices) {
                    when (tokenAction[i]) {
                        ACTION_SKIP_NO_SPLIT -> continue
                        ACTION_STRIP_AND_SPLIT -> {
                            if (currentTokens.isNotEmpty()) {
                                flushSegment(hadTrailingIcon = true)
                            }
                            pendingLeadingIcon = true
                            strippedSinceLastKept = true
                            continue
                        }
                    }

                    val token = tokens[i]
                    if (currentTokens.isNotEmpty()) {
                        val gap = token.box.left - currentTokens.last().box.right
                        val splitForGap = gap > HORIZONTAL_SPLIT_GAP_FACTOR * avgCharHeight
                        if (strippedSinceLastKept || splitForGap) {
                            flushSegment(hadTrailingIcon = strippedSinceLastKept)
                            currentHadLeadingIcon = strippedSinceLastKept
                            currentTokens.add(token)
                        } else {
                            currentTokens.add(token)
                        }
                    } else {
                        currentHadLeadingIcon = pendingLeadingIcon
                        currentTokens.add(token)
                    }
                    strippedSinceLastKept = false
                    pendingLeadingIcon = false
                }
                flushSegment(hadTrailingIcon = false)
            }
        }

        return segments
    }

    private fun isActionButtonPromptText(text: String): Boolean {
        return ACTION_PROMPT_VERB_REGEX.containsMatchIn(text) ||
            text.contains(TranslatorEngine.BTN_PLACEHOLDER) ||
            text.contains("[PS_", ignoreCase = true)
    }

    /**
     * Identifies instructional gameplay prompts / fighting-game move prompts like:
     * - "Press [□] to block"
     * - "Hold [L1] + [✕] to counter"
     * - "Tap   rapidly to break free" (where ML Kit left a gap for the button icon!)
     * Deliberately excludes ALL-CAPS bottom menu bars like "PHOTO STUDIO [□] SELECT [X] BACK [O]".
     */
    private fun isActionButtonPromptLine(
        fullLineText: String,
        tokens: List<OcrToken>,
        avgCharHeight: Float
    ): Boolean {
        if (tokens.size < 2) return false
        if (!ACTION_PROMPT_VERB_REGEX.containsMatchIn(fullLineText)) return false

        // Must have either a recognized controller token, a `+` combo separator, OR an internal icon gap
        val hasControllerTok = tokens.any { mapExplicitControllerToken(it.text) != null || it.text.trim() == "+" }
        if (hasControllerTok) return true

        for (i in 1 until tokens.size) {
            val gap = tokens[i].box.left - tokens[i - 1].box.right
            if (gap >= PROMPT_ICON_GAP_MIN_FACTOR * avgCharHeight &&
                gap <= PROMPT_ICON_GAP_MAX_FACTOR * avgCharHeight
            ) {
                return true
            }
        }
        // Or a short tutorial sentence starting with Press / Hold / Tap / Mash / Push / Use
        return LEADING_PROMPT_VERB_REGEX.containsMatchIn(fullLineText)
    }

    private fun mapExplicitControllerToken(raw: String): String? {
        val core = raw.trim().trim('(', ')', '[', ']', '{', '}', '<', '>').trim()
        return when (core.uppercase()) {
            "L1" -> "[PS_L1]"
            "L2" -> "[PS_L2]"
            "L3" -> "[PS_L3]"
            "R1" -> "[PS_R1]"
            "R2" -> "[PS_R2]"
            "R3" -> "[PS_R3]"
            "D-PAD", "DPAD" -> "[PS_DPAD]"
            "OPTIONS" -> "[PS_OPTIONS]"
            "TOUCHPAD" -> "[PS_TOUCHPAD]"
            "△", "Δ" -> "[PS_TRIANGLE]"
            "□" -> "[PS_SQUARE]"
            "○" -> "[PS_CIRCLE]"
            "✕", "×" -> "[PS_CROSS]"
            else -> null
        }
    }

    private fun isLikelyInlineTrademarkMisread(raw: String): Boolean {
        val t = raw.trim()
        if (t.isEmpty()) return true
        return t == "O" || t == "0" || t == "o" || t == "@" || t == "R" || t == "(R)" || t == "(r)" || t == "TM"
    }

    private fun mergeVerticalSegments(
        segments: List<LineSegment>,
        contentRect: Rect
    ): List<LineSegment> {
        if (segments.size <= 1) return segments
        val crW = max(1f, contentRect.width().toFloat())
        val crH = max(1f, contentRect.height().toFloat())

        val sorted = segments.sortedWith(compareBy<LineSegment> { it.rect.top }.thenBy { it.rect.left })

        // Pre-pass: detect stacked vertical menu columns (3+ short menu labels stacked in the same column,
        // e.g. Map / Game / Store / Help / Photo Studio / Settings) so they remain strictly separate rows
        // while 2-line titles/cards (e.g. KATARA / STORY, AVATAR / OUT OF SYNC) merge cleanly!
        val isMenuColumnItem = detectVerticalMenuColumnItems(sorted, contentRect.left, crW)

        val merged = mutableListOf<LineSegment>()
        val mergedIsMenuColumn = mutableListOf<Boolean>()

        for (idx in sorted.indices) {
            val candidate = sorted[idx]
            val candidateIsMenuCol = isMenuColumnItem[idx]
            var targetIdx = -1

            if (!candidateIsMenuCol) {
                for (j in merged.lastIndex downTo 0) {
                    if (mergedIsMenuColumn[j]) continue
                    val upper = merged[j]
                    if (canMergeVertically(upper, candidate, contentRect.left, contentRect.top, crW, crH)) {
                        targetIdx = j
                        break
                    }
                }
            }

            if (targetIdx >= 0) {
                val upper = merged[targetIdx]
                val combinedText = (upper.text + " " + candidate.text)
                    .replace(MULTI_SPACE_REGEX, " ")
                    .trim()
                val unionRect = Rect(
                    min(upper.rect.left, candidate.rect.left),
                    min(upper.rect.top, candidate.rect.top),
                    max(upper.rect.right, candidate.rect.right),
                    max(upper.rect.bottom, candidate.rect.bottom)
                )
                val combinedHeights = ArrayList<Float>(upper.lineHeights.size + candidate.lineHeights.size)
                combinedHeights.addAll(upper.lineHeights)
                combinedHeights.addAll(candidate.lineHeights)
                merged[targetIdx] = LineSegment(
                    text = combinedText,
                    rect = unionRect,
                    lineHeights = combinedHeights,
                    hadLeadingIcon = upper.hadLeadingIcon || candidate.hadLeadingIcon,
                    hadTrailingIcon = upper.hadTrailingIcon || candidate.hadTrailingIcon,
                    hasEmbeddedButtonPrompt = upper.hasEmbeddedButtonPrompt || candidate.hasEmbeddedButtonPrompt,
                    blockIndex = if (upper.blockIndex == candidate.blockIndex) upper.blockIndex else -1
                )
            } else {
                merged.add(candidate)
                mergedIsMenuColumn.add(candidateIsMenuCol)
            }
        }

        return merged
    }

    /**
     * Identifies genuine vertical menu lists (3+ short aligned items with menu-list spacing or icons/UI commands)
     * so we never merge independent settings/pause rows, while allowing 2-line wrapped titles, banners,
     * card headers (e.g. "KATARA\nSTORY"), and descriptions to merge into a single coherent Arabic phrase.
     */
    private fun detectVerticalMenuColumnItems(
        sorted: List<LineSegment>,
        contentLeft: Int,
        crW: Float
    ): BooleanArray {
        val flags = BooleanArray(sorted.size)
        if (sorted.size < 3) return flags

        val visited = BooleanArray(sorted.size)
        for (i in sorted.indices) {
            if (visited[i]) continue
            val seed = sorted[i]
            if (!isShortMenuCandidate(seed.text)) continue

            val chain = mutableListOf(i)
            var prev = seed
            for (j in (i + 1) until sorted.size) {
                if (visited[j]) continue
                val cur = sorted[j]
                if (!isShortMenuCandidate(cur.text)) continue

                val prevH = prev.lineHeights.lastOrNull()?.coerceAtLeast(8f) ?: prev.rect.height().toFloat().coerceAtLeast(8f)
                val curH = cur.lineHeights.firstOrNull()?.coerceAtLeast(8f) ?: cur.rect.height().toFloat().coerceAtLeast(8f)
                val avgH = (prevH + curH) * 0.5f
                val gap = (cur.rect.top - prev.rect.bottom).toFloat()

                // Menu rows have positive vertical spacing (typically 0.40x..3.2x line height) and matching font size
                if (gap < 0.35f * avgH || gap > 3.2f * avgH) continue
                val hRatio = min(prevH, curH) / max(prevH, curH)
                if (hRatio < 0.72f) continue

                val prevLeft = (prev.rect.left - contentLeft).toFloat() / crW
                val curLeft = (cur.rect.left - contentLeft).toFloat() / crW
                val prevRight = (prev.rect.right - contentLeft).toFloat() / crW
                val curRight = (cur.rect.right - contentLeft).toFloat() / crW
                val prevCx = (prevLeft + prevRight) * 0.5f
                val curCx = (curLeft + curRight) * 0.5f

                val aligned = abs(prevLeft - curLeft) <= 0.04f ||
                    abs(prevRight - curRight) <= 0.04f ||
                    abs(prevCx - curCx) <= 0.04f
                if (!aligned) continue

                chain.add(j)
                prev = cur
            }

            if (chain.size >= 3) {
                var iconOrCommandHits = 0
                var menuGapCount = 0
                for (k in chain.indices) {
                    val seg = sorted[chain[k]]
                    if (seg.hadLeadingIcon || seg.hadTrailingIcon || isStandaloneMenuCommand(seg.text)) {
                        iconOrCommandHits++
                    }
                    if (k > 0) {
                        val p = sorted[chain[k - 1]]
                        val avgH = ((p.rect.height() + seg.rect.height()) * 0.5f).coerceAtLeast(8f)
                        val g = (seg.rect.top - p.rect.bottom).toFloat()
                        if (g >= 0.48f * avgH) menuGapCount++
                    }
                }
                if (iconOrCommandHits >= 2 || menuGapCount >= chain.size - 1) {
                    for (idx in chain) {
                        flags[idx] = true
                        visited[idx] = true
                    }
                }
            }
        }
        return flags
    }

    private fun isShortMenuCandidate(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty() || t.length > 26) return false
        if (t.endsWith('.') || t.endsWith('!') || t.endsWith('?') || t.endsWith(',')) return false
        val words = t.split(MULTI_SPACE_REGEX).count { it.isNotBlank() }
        return words in 1..4 && looksLikeMenuItem(t)
    }

    private fun isStandaloneMenuCommand(text: String): Boolean {
        val norm = normalizeFilterText(text)
        return norm in STANDALONE_MENU_COMMANDS
    }

    private fun canMergeVertically(
        upper: LineSegment,
        lower: LineSegment,
        contentLeft: Int,
        contentTop: Int,
        crW: Float,
        crH: Float
    ): Boolean {
        // Never merge lines that had stripped menu or controller icons
        if (upper.hadLeadingIcon || upper.hadTrailingIcon || lower.hadLeadingIcon || lower.hadTrailingIcon) {
            return false
        }

        // Never merge two independent standalone menu commands (e.g. "Photo Studio" + "Settings", "Audio" + "Video")
        if (upper.lineHeights.size == 1 && lower.lineHeights.size == 1 &&
            isStandaloneMenuCommand(upper.text) && isStandaloneMenuCommand(lower.text)
        ) {
            return false
        }

        val upperH = upper.lineHeights.lastOrNull()?.coerceAtLeast(1f) ?: upper.rect.height().toFloat().coerceAtLeast(1f)
        val lowerH = lower.lineHeights.firstOrNull()?.coerceAtLeast(1f) ?: lower.rect.height().toFloat().coerceAtLeast(1f)
        val avgLineH = (upperH + lowerH) * 0.5f

        val sameOcrBlock = upper.blockIndex >= 0 && upper.blockIndex == lower.blockIndex
        val upperCenterYNorm = ((upper.rect.top + upper.rect.bottom) * 0.5f - contentTop) / crH
        val lowerCenterYNorm = ((lower.rect.top + lower.rect.bottom) * 0.5f - contentTop) / crH
        val inBottomSubtitleZone = upperCenterYNorm >= SUBTITLE_HINT_TOP && lowerCenterYNorm >= SUBTITLE_HINT_TOP

        val verticalGap = (lower.rect.top - upper.rect.bottom).toFloat()
        val maxGapFactor = when {
            inBottomSubtitleZone || sameOcrBlock -> VERTICAL_MERGE_SAME_BLOCK_GAP_FACTOR
            else -> VERTICAL_MERGE_GAP_FACTOR
        }
        if (verticalGap < -0.25f * avgLineH || verticalGap > maxGapFactor * avgLineH) {
            return false
        }

        // Tight 2-line title/card headers (e.g. larger "KATARA" with slightly smaller "STORY" right under it)
        // can differ moderately in font size, whereas normal wrapped paragraphs match more closely.
        val isTightTitlePair = upper.lineHeights.size == 1 && lower.lineHeights.size == 1 &&
            verticalGap <= 0.52f * avgLineH &&
            upper.text.length <= 28 && lower.text.length <= 28
        val minHeightRatio = if (isTightTitlePair) 0.52f else VERTICAL_MERGE_HEIGHT_RATIO_MIN
        val heightRatio = min(upperH, lowerH) / max(upperH, lowerH)
        if (heightRatio < minHeightRatio) {
            return false
        }

        val upperLeftNorm = (upper.rect.left - contentLeft).toFloat() / crW
        val lowerLeftNorm = (lower.rect.left - contentLeft).toFloat() / crW
        val upperRightNorm = (upper.rect.right - contentLeft).toFloat() / crW
        val lowerRightNorm = (lower.rect.right - contentLeft).toFloat() / crW
        val upperCenterXNorm = (upperLeftNorm + upperRightNorm) * 0.5f
        val lowerCenterXNorm = (lowerLeftNorm + lowerRightNorm) * 0.5f

        val hOverlap = horizontalOverlapRatio(
            upperLeftNorm, (upperRightNorm - upperLeftNorm).coerceAtLeast(0.001f),
            lowerLeftNorm, (lowerRightNorm - lowerLeftNorm).coerceAtLeast(0.001f)
        )
        if (hOverlap < 0.22f) {
            return false
        }

        // Support left-aligned, centered, and right-aligned multi-line blocks EVERYWHERE on screen
        val leftAligned = abs(upperLeftNorm - lowerLeftNorm) <= VERTICAL_MERGE_LEFT_TOLERANCE
        val centeredAligned = abs(upperCenterXNorm - lowerCenterXNorm) <= VERTICAL_MERGE_CENTER_TOLERANCE
        val rightAligned = abs(upperRightNorm - lowerRightNorm) <= VERTICAL_MERGE_LEFT_TOLERANCE
        if (!leftAligned && !centeredAligned && !rightAligned) {
            return false
        }

        // Avoid runaway merging of unrelated short titles beyond 3 lines
        if (!inBottomSubtitleZone && upper.lineHeights.size >= 3 && looksLikeMenuItem(lower.text)) {
            return false
        }

        return true
    }

    private fun looksLikeMenuItem(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return true
        val words = trimmed.split(MULTI_SPACE_REGEX).filter { it.isNotBlank() }
        if (words.isEmpty()) return true
        val letters = trimmed.filter { it.isLetter() }
        if (letters.isEmpty()) return true
        if (letters.all { it.isUpperCase() }) return true

        val contentWords = words.filter { w -> w.any { it.isLetter() } }
        val allTitleCase = contentWords.isNotEmpty() && contentWords.all { w ->
            val firstLetter = w.firstOrNull { it.isLetter() } ?: return@all true
            firstLetter.isUpperCase() || w.lowercase() in TITLE_CASE_STOP_WORDS
        }
        return allTitleCase && words.size <= 6
    }

    private fun computeMedianHeight(tokens: List<OcrToken>, fallback: Float): Float {
        if (tokens.isEmpty()) return max(8f, fallback)
        val heights = tokens.map { it.box.height().toFloat() }.sorted()
        return max(8f, heights[heights.size / 2])
    }

    private fun findNextKept(tokens: List<OcrToken>, actions: IntArray, startIdx: Int): OcrToken? {
        for (i in startIdx until tokens.size) {
            if (actions[i] == ACTION_KEEP) return tokens[i]
        }
        return null
    }

    private fun findPrevKept(tokens: List<OcrToken>, actions: IntArray, startIdx: Int): OcrToken? {
        for (i in startIdx downTo 0) {
            if (actions[i] == ACTION_KEEP) return tokens[i]
        }
        return null
    }

    private fun isStandaloneSymbol(raw: String): Boolean {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return true
        return trimmed.none { it.isLetterOrDigit() }
    }

    private fun isControllerOrSymbolIcon(raw: String, isLineEdge: Boolean): Boolean {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return true
        val hasOuterBrackets = trimmed.length >= 2 &&
            ((trimmed.startsWith('(') && trimmed.endsWith(')')) ||
                (trimmed.startsWith('[') && trimmed.endsWith(']')) ||
                (trimmed.startsWith('{') && trimmed.endsWith('}')) ||
                (trimmed.startsWith('<') && trimmed.endsWith('>')))
        val core = trimmed.trim('(', ')', '[', ']', '{', '}', '<', '>').trim()

        if (core.isEmpty() || core.none { it.isLetterOrDigit() }) {
            return if (isLineEdge || hasOuterBrackets) {
                true
            } else {
                PS_SYMBOL_GLYPHS.any { core.contains(it) } ||
                    core.all { !it.isLetterOrDigit() && it != ',' && it != '.' && it != ':' && it != '\'' && it != '-' && it != '/' }
            }
        }

        val upper = core.uppercase()
        if (upper in PS_CONTROLLER_TOKENS) return true
        if (core in PS_EXACT_SINGLE_PROMPT_TOKENS) return true
        if (hasOuterBrackets && upper in PS_SINGLE_PROMPT_TOKENS) return true
        return false
    }

    private fun isLeadingSingleCharIcon(
        token: OcrToken,
        nextToken: OcrToken?,
        totalLineTokens: Int,
        avgCharHeight: Float
    ): Boolean {
        val raw = token.text.trim()
        if (raw.length != 1) return false
        val ch = raw[0]
        if (!ch.isLetterOrDigit()) return true
        if (nextToken == null) return false

        val gap = (nextToken.box.left - token.box.right).toFloat()
        val isRealSingleLetterWord = ch == 'I' || ch == 'i' || ch == 'A' || ch == 'a'
        if (isRealSingleLetterWord) {
            return totalLineTokens <= 3 && gap >= WIDE_ICON_GAP_FACTOR * avgCharHeight
        }

        val nextHasLetters = nextToken.text.any { it.isLetter() }
        return nextHasLetters && (totalLineTokens <= 6 || gap >= ICON_GAP_FACTOR * avgCharHeight)
    }

    private fun isPhoneNotificationOrSystemBar(
        cleaned: String,
        box: Rect,
        bitmap: Bitmap
    ): Boolean {
        val bw = max(1, bitmap.width).toFloat()
        val bh = max(1, bitmap.height).toFloat()
        val rawCenterX = (box.left + box.right) * 0.5f / bw
        val rawCenterY = (box.top + box.bottom) * 0.5f / bh

        if (rawCenterY > PHONE_NOTIF_MAX_Y) return false

        if (isKnownInGameBanner(cleaned) || TranslatorEngine.isKnownUiTerm(cleaned)) {
            return false
        }

        if (rawCenterY < PHONE_STATUS_BAR_MAX_Y) {
            return true
        }

        val lower = cleaned.lowercase()
        if (PHONE_NOTIFICATION_KEYWORDS_REGEX.containsMatchIn(lower)) {
            return true
        }
        if (PHONE_HANDLE_OR_PIPE_REGEX.containsMatchIn(cleaned)) {
            return true
        }

        if (rawCenterY <= PHONE_PILL_MAX_Y && rawCenterX in 0.12f..0.88f) {
            if (isInsideFloatingNotificationPill(box, bitmap)) {
                return true
            }
        }

        return false
    }

    private fun isInsideFloatingNotificationPill(box: Rect, bitmap: Bitmap): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        if (w < 64 || h < 64) return false

        val padY = max(4, (box.height() * 0.45f).toInt())
        val padX = max(8, (box.width() * 0.15f).toInt())
        val sampleTopY = (box.top - padY).coerceIn(1, h - 2)
        val sampleBotY = (box.bottom + padY).coerceIn(1, h - 2)
        val midY = ((box.top + box.bottom) / 2).coerceIn(1, h - 2)
        val sampleLeftX = (box.left - padX).coerceIn(1, w - 2)
        val sampleRightX = (box.right + padX).coerceIn(1, w - 2)
        val midX = ((box.left + box.right) / 2).coerceIn(1, w - 2)

        val interiorPts = intArrayOf(
            bitmap.getPixel(midX, sampleTopY),
            bitmap.getPixel(midX, sampleBotY),
            bitmap.getPixel(sampleLeftX, midY),
            bitmap.getPixel(sampleRightX, midY),
            bitmap.getPixel(sampleLeftX, sampleTopY),
            bitmap.getPixel(sampleRightX, sampleBotY)
        )

        var minLum = 255
        var maxLum = 0
        var sumLum = 0
        var maxSat = 0
        for (px in interiorPts) {
            val r = Color.red(px)
            val g = Color.green(px)
            val b = Color.blue(px)
            val sat = max(r, max(g, b)) - min(r, min(g, b))
            val lum = (r * 77 + g * 150 + b * 29) shr 8
            if (sat > maxSat) maxSat = sat
            if (lum < minLum) minLum = lum
            if (lum > maxLum) maxLum = lum
            sumLum += lum
        }

        val avgLum = sumLum / interiorPts.size
        val isNeutralSurface = maxSat <= 18 && (maxLum - minLum) <= 24
        val isPillTone = (avgLum in 14..76) || (avgLum in 215..255)
        if (!isNeutralSurface || !isPillTone) return false

        val outerLeftPx = bitmap.getPixel((w * 0.03f).toInt().coerceIn(0, w - 1), midY)
        val outerRightPx = bitmap.getPixel((w * 0.97f).toInt().coerceIn(0, w - 1), midY)
        val belowY = (box.bottom + (h * 0.14f).toInt()).coerceIn(0, h - 1)
        val belowPx = bitmap.getPixel(midX, belowY)

        fun colorDistFromCard(px: Int): Int {
            val r = Color.red(px)
            val g = Color.green(px)
            val b = Color.blue(px)
            val lum = (r * 77 + g * 150 + b * 29) shr 8
            val sat = max(r, max(g, b)) - min(r, min(g, b))
            return abs(lum - avgLum) + sat
        }

        val outerDiffCount = listOf(outerLeftPx, outerRightPx, belowPx)
            .count { colorDistFromCard(it) >= 34 }
        return outerDiffCount >= 2
    }

    private fun shouldSkipByFastPreFilter(
        cleaned: String,
        rawH: Float,
        lineCount: Int,
        activeGameName: String
    ): Boolean {
        val isBanner = isKnownInGameBanner(cleaned)

        if (rawH < MIN_TEXT_HEIGHT_NORM) return true
        if (rawH > MAX_NON_BANNER_HEIGHT_NORM && !isBanner) return true

        if (isBanner) return false

        if (isHudOrWatermarkNoise(cleaned)) return true

        if (activeGameName.isNotBlank() && lineCount <= 2 && matchesActiveGameTitle(cleaned, activeGameName)) {
            return true
        }

        return false
    }

    private fun classifyRegionHint(
        cleaned: String,
        centerYNorm: Float,
        lineCount: Int,
        totalSegmentsOnScreen: Int,
        hadIcon: Boolean
    ): String {
        if (centerYNorm >= SUBTITLE_HINT_TOP) return "subtitle"
        if (hadIcon) return "panel_or_menu"
        val wordCount = cleaned.split(MULTI_SPACE_REGEX).count { it.isNotBlank() }
        val looksLikePanelOrMenu = lineCount >= 2 ||
            totalSegmentsOnScreen >= 3 ||
            wordCount >= 3 ||
            cleaned.length >= 18 ||
            cleaned.contains(':') ||
            cleaned.contains('/') ||
            TranslatorEngine.isKnownUiTerm(cleaned)
        return if (looksLikePanelOrMenu) "panel_or_menu" else "world_candidate"
    }

    private fun isKnownInGameBanner(text: String): Boolean {
        val norm = normalizeFilterText(text)
        if (norm.isEmpty()) return false
        return KNOWN_IN_GAME_BANNERS.contains(norm)
    }

    private fun isHudOrWatermarkNoise(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return true
        if (NOISE_SYMBOL_ONLY_REGEX.matches(trimmed)) return true
        if (TIMESTAMP_REGEX.matches(trimmed)) return true
        if (RATIO_COUNTER_REGEX.matches(trimmed)) return true
        if (HUD_STAT_COUNTER_REGEX.matches(trimmed)) return true
        if (CURRENCY_REGEX.matches(trimmed)) return true
        if (FPS_VERSION_PING_REGEX.matches(trimmed)) return true
        if (COPYRIGHT_TM_REGEX.containsMatchIn(trimmed)) return true
        return false
    }

    private fun matchesActiveGameTitle(text: String, activeGameName: String): Boolean {
        val cleanNorm = normalizeFilterText(text)
        val activeNorm = normalizeFilterText(activeGameName)
        if (cleanNorm.isEmpty() || activeNorm.length < 3) return false

        if (cleanNorm == activeNorm) return true
        if (cleanNorm.length > max(activeNorm.length + 8, 28)) return false

        if (cleanNorm.contains(activeNorm)) return true
        if (activeNorm.contains(cleanNorm) && cleanNorm.length.toFloat() / activeNorm.length.toFloat() >= 0.72f) {
            return true
        }

        val cleanTokens = cleanNorm.split(' ').filter { it.isNotBlank() }.toSet()
        val activeTokens = activeNorm.split(' ').filter { it.isNotBlank() }.toSet()
        if (cleanTokens.isNotEmpty() && activeTokens.size >= 2 && cleanTokens.size <= activeTokens.size + 1) {
            val shared = cleanTokens.count { it in activeTokens }
            val ratio = shared.toFloat() / min(cleanTokens.size, activeTokens.size).toFloat()
            if (ratio >= 0.75f && shared >= 2) return true
        }

        return false
    }

    private fun normalizeFilterText(input: String): String {
        return input.lowercase()
            .replace(NON_ALNUM_SPACE_REGEX, " ")
            .replace(MULTI_SPACE_REGEX, " ")
            .trim()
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

    private fun wordOverlapRatio(a: String, b: String): Float {
        val wa = normalizeFilterText(a).split(' ').filter { it.length >= 2 }.toSet()
        val wb = normalizeFilterText(b).split(' ').filter { it.length >= 2 }.toSet()
        if (wa.isEmpty() || wb.isEmpty()) return 0f
        val shared = wa.count { it in wb }
        return shared.toFloat() / max(wa.size, wb.size).toFloat()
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
        captureEpoch.incrementAndGet()
        translationJob?.cancel()
        translationJob = null
        pendingResizeFlag = true
    }

    fun resetTracking() {
        stopped.set(true)
        captureEpoch.incrementAndGet()
        translationJob?.cancel()
        translationJob = null
        pendingResetFlag = true
    }

    fun close() {
        stopped.set(true)
        captureEpoch.incrementAndGet()
        translationJob?.cancel()
        translationJob = null
        pipelineScope.cancel()
        try {
            recognizer.close()
        } catch (_: Exception) {
        }
    }

    companion object {
        private const val ACTION_KEEP = 0
        private const val ACTION_STRIP_AND_SPLIT = 1
        private const val ACTION_SKIP_NO_SPLIT = 2

        private const val GRAY_MAX_WIDTH = 320
        private const val TARGET_ASPECT_16_9 = 16f / 9f
        private const val BLACK_BAR_LUMA_THRESHOLD = 18
        private const val BLACK_BAR_PEAK_THRESHOLD = 32

        private const val VIEWPORT_CHANGED_RATIO_THRESHOLD = 0.004f
        private const val VIEWPORT_MEAN_DIFF_THRESHOLD = 2.0f

        private const val ROI_PIXEL_DIFF_THRESHOLD = 12
        private const val ROI_CHANGED_RATIO_THRESHOLD = 0.008f
        private const val ROI_MEAN_DIFF_THRESHOLD = 2.4f
        private const val ROI_MARGIN_FRACTION = 0.015f

        // Pixel-Anchor Lock thresholds
        private const val ANCHOR_STROKE_CONTRAST = 18
        private const val ANCHOR_PIXEL_DIFF_THRESHOLD = 20
        private const val ANCHOR_OVERALL_MEAN_LIMIT = 11.5f
        private const val ANCHOR_OVERALL_RATIO_LIMIT = 0.09f
        private const val ANCHOR_STROKE_PIXEL_DIFF = 22
        private const val ANCHOR_STROKE_MEAN_LIMIT = 18.0f
        private const val ANCHOR_STROKE_RATIO_LIMIT = 0.28f

        // Typewriter wait timers (Avatar Legends & progressive dialogue)
        private const val INITIAL_TYPEWRITER_SETTLE_MS = 420L
        private const val TYPEWRITER_DONE_DELAY_MS = 560L

        // Gemini Vision crop limits for PlayStation button/arrow prompts
        private const val MAX_VISION_CROPS_PER_BATCH = 4
        private const val VISION_CROP_MAX_WIDTH = 384
        private const val PROMPT_ICON_GAP_MIN_FACTOR = 0.85f
        private const val PROMPT_ICON_GAP_MAX_FACTOR = 3.80f

        private const val STATIC_SCREEN_HEARTBEAT_MS = 2000L
        private const val API_RETRY_BACKOFF_MS = 3500L
        private const val EMPTY_RETRY_BACKOFF_MS = 5000L
        private const val MAX_GEMINI_BATCH_ITEMS = 16

        private const val MATCH_IOU_THRESHOLD = 0.40f
        private const val CENTER_DIST_THRESHOLD = 0.035f
        private const val FUZZY_SIMILARITY_THRESHOLD = 0.68f
        private const val WORD_OVERLAP_KEEP_THRESHOLD = 0.65f
        private const val DEADZONE_THRESHOLD = 0.02f

        private const val PHONE_STATUS_BAR_MAX_Y = 0.042f
        private const val PHONE_PILL_MAX_Y = 0.19f
        private const val PHONE_NOTIF_MAX_Y = 0.23f

        private const val ICON_GAP_FACTOR = 0.35f
        private const val WIDE_ICON_GAP_FACTOR = 0.65f
        private const val HORIZONTAL_SPLIT_GAP_FACTOR = 1.45f
        private const val VERTICAL_MERGE_GAP_FACTOR = 0.60f
        private const val VERTICAL_MERGE_SAME_BLOCK_GAP_FACTOR = 0.78f
        private const val VERTICAL_MERGE_HEIGHT_RATIO_MIN = 0.72f
        private const val VERTICAL_MERGE_LEFT_TOLERANCE = 0.035f
        private const val VERTICAL_MERGE_CENTER_TOLERANCE = 0.048f

        private val STANDALONE_MENU_COMMANDS = setOf(
            "map", "game", "store", "shop", "help", "settings", "options", "controls",
            "audio", "sound", "video", "graphics", "display", "camera", "accessibility",
            "language", "subtitles", "difficulty", "back", "close", "exit", "quit",
            "quit game", "resume", "continue", "new game", "load game", "save", "save game",
            "photo studio", "photo mode", "inventory", "skills", "upgrades", "equipment",
            "main menu", "online", "offline", "local", "arcade", "versus", "training",
            "practice", "tutorial", "ranked", "casual", "lobby", "gallery", "credits",
            "achievements", "trophies", "leaderboards", "loadout", "move", "run",
            "radio menu", "quick navigation", "partner menu"
        )

        private val PS_CONTROLLER_TOKENS = setOf(
            "L1", "L2", "L3", "R1", "R2", "R3", "LS", "RS", "PS", "D-PAD", "DPAD"
        )
        private val PS_EXACT_SINGLE_PROMPT_TOKENS = setOf(
            "L", "R", "X", "O", "Δ", "△", "□", "○", "✕", "×", "⊕", "⊗", "⊞", "⊠"
        )
        private val PS_SINGLE_PROMPT_TOKENS = setOf(
            "L", "R", "X", "O", "0", "Δ", "△", "□", "○", "✕", "×", "⊕", "⊗", "⊞", "⊠"
        )
        private val PS_SYMBOL_GLYPHS = charArrayOf(
            'Δ', '△', '□', '○', '✕', '×', '⊕', '⊗', '⊞', '⊠', '•', '◆', '◇', '◎', '●', '■', '▲', '▼', '◄', '►', '▸', '▹'
        )
        private val TITLE_CASE_STOP_WORDS = setOf(
            "a", "an", "the", "of", "to", "in", "on", "for", "and", "or", "with"
        )

        private const val MIN_TEXT_HEIGHT_NORM = 0.011f
        private const val MAX_NON_BANNER_HEIGHT_NORM = 0.13f
        private const val SUBTITLE_BAND_TOP = 0.65f
        private const val SUBTITLE_BAND_BOTTOM = 0.98f
        private const val SUBTITLE_HINT_TOP = 0.68f

        private val KNOWN_IN_GAME_BANNERS = setOf(
            "wasted",
            "busted",
            "mission passed",
            "mission failed",
            "game over",
            "you died",
            "victory",
            "defeat",
            "paused",
            "checkpoint",
            "loading",
            "respawn"
        )

        private val MULTI_SPACE_REGEX = Regex("\\s+")
        private val NON_ALNUM_SPACE_REGEX = Regex("[^a-z0-9\\s]+")

        private val ACTION_PROMPT_VERB_REGEX = Regex(
            "(?:\\b(?:press|hold|tap|mash|push|release|use|combine|input|perform|execute|trigger|button|stick|d-pad|dpad|combo|guard|block|parry|dodge|counter|dash|throw|special|super|ultimate)\\b|\\+)",
            RegexOption.IGNORE_CASE
        )
        private val LEADING_PROMPT_VERB_REGEX = Regex(
            "^\\s*(?:press|hold|tap|mash|push|use|quickly\\s+press|rapidly\\s+tap)\\b",
            RegexOption.IGNORE_CASE
        )

        private val NOISE_SYMBOL_ONLY_REGEX = Regex("^[\\d\\s.,:+\\-/%$€£¥₹#*•·|()\\[\\]]+$")
        private val TIMESTAMP_REGEX = Regex("^\\d{1,2}:\\d{2}(?::\\d{2})?(?:\\s*(?:AM|PM))?$", RegexOption.IGNORE_CASE)
        private val RATIO_COUNTER_REGEX = Regex("^\\d{1,4}\\s*[/|]\\s*\\d{1,4}$")
        private val HUD_STAT_COUNTER_REGEX = Regex("^(?:HP|MP|AP|XP|AMMO|LVL|LV|LVL\\.)\\s*[:\\-]?\\s*\\d+(?:\\s*/\\s*\\d+)?$", RegexOption.IGNORE_CASE)
        private val CURRENCY_REGEX = Regex("^(?:[\\$€£¥₹]\\s*[\\d,]+(?:\\.\\d{1,2})?|[\\d,]+(?:\\.\\d{1,2})?\\s*[\\$€£¥₹]|[\\d,]+\\s*(?:CR|USD|EUR|GBP|XP|PTS))$", RegexOption.IGNORE_CASE)
        private val FPS_VERSION_PING_REGEX = Regex("^(?:\\d+\\s*FPS|FPS\\s*[:\\-]?\\s*\\d+|v\\d+(?:\\.\\d+){1,3}|ver\\.?\\s*\\d+(?:\\.\\d+)+|build\\s*\\d+|ping\\s*[:\\-]?\\s*\\d+\\s*ms|\\d+\\s*ms)$", RegexOption.IGNORE_CASE)
        private val COPYRIGHT_TM_REGEX = Regex("(?:all rights reserved|trademark|^\\s*(?:TM|®|™|©)\\s*$)", RegexOption.IGNORE_CASE)
        private val PHONE_NOTIFICATION_KEYWORDS_REGEX = Regex(
            "(?:\\b(?:whatsapp|tiktok|snapchat|telegram|instagram|youtube|gmail|messenger|discord|facebook|twitter|chrome|android\\s+system|system\\s+ui|google\\s+play|zip2apk|momiji|asobi|ps\\s+live|remote\\s+play|media\\s*projection|screen\\s+recording|casting|charging|battery|usb\\s+debugging|screenshot|missed\\s+call|incoming\\s+call|reply|mark\\s+as\\s+read|dismiss|snooze|clear\\s+all|just\\s+now|min\\s+ago|mins\\s+ago|hr\\s+ago|hrs\\s+ago|5g|4g|lte|volte|wi-fi|wifi|stc|mobily|zain|jawwy)\\b)",
            RegexOption.IGNORE_CASE
        )
        private val PHONE_HANDLE_OR_PIPE_REGEX = Regex("(?:@[A-Za-z0-9_.-]{2,}|\\s\\|\\s)")
    }
}

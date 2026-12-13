package com.example.vision

import android.graphics.Bitmap
import android.graphics.Rect
import android.util.Log
import com.example.model.ClickRule
import com.googlecode.tesseract.android.TessBaseAPI
import java.io.Closeable
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Lightweight OCR or Accessibility text region with screen/bitmap bounding coordinates.
 */
data class RecognizedTextRegion(
    val text: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val isLine: Boolean,
) {
    val centerX: Float
        get() = (left + right) * 0.5f

    val centerY: Float
        get() = (top + bottom) * 0.5f
}

/**
 * Axis-aligned bounding rectangle in integer coordinates (pure Kotlin for JVM testability).
 */
data class PixelBounds(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
) {
    fun contains(x: Float, y: Float): Boolean =
        x >= left && x <= right && y >= top && y <= bottom
}

/**
 * Candidate word/button detected on screen for the interactive "Crosshair" picker.
 */
data class DetectedScreenText(
    val text: String,
    val centerX: Float,
    val centerY: Float,
)

/**
 * Result of a successful rule match (either Tesseract OCR text or PNG template match) in bitmap
 * coordinates.
 */
data class VisionMatch(
    val rule: ClickRule,
    val centerX: Float,
    val centerY: Float,
    val cooldownMs: Long,
    val matchedActionText: String,
)

/**
 * Hybrid offline screen recognition engine combining:
 * 1) Tesseract4Android ([TessBaseAPI]) initialized with `filesDir` and language `"rus"`, running on
 *    a fast ~800 px downscaled high-contrast grayscale bitmap with `ResultIterator` word/line
 *    bounding boxes (confidence > 55) mapped back to source bitmap pixels,
 * 2) Pure-Kotlin RGB Template Matching ([TemplateMatcher]) for PNG button templates,
 * 3) Native Accessibility UI text regions when available.
 *
 * All [TessBaseAPI] calls are serialized under [tessLock] because Tesseract is not thread-safe.
 */
class VisionEngine(
    private val dataPath: String,
    private val language: String = TessDataManager.RUSSIAN_LANG_CODE,
    private val templateMatcher: TemplateMatcher = TemplateMatcher(),
) : Closeable {

    private val tessLock = Any()
    private var tessBaseApi: TessBaseAPI? = null
    private var isClosed: Boolean = false

    /**
     * Evaluates ALL enabled [activeRules] strictly top-to-bottom against [bitmap] (and optional
     * [extraRegions] from Accessibility):
     * - Never aborts on the first non-matching rule; every enabled rule is checked independently.
     * - If a rule has `templatePath`, runs RGB [TemplateMatcher] (respecting optional `triggerText`).
     * - If a rule has `actionText` (or `triggerText` + `actionText`), runs text matching against
     *   Accessibility regions and offline Tesseract OCR words/lines.
     * - Returns immediately as soon as ANY enabled rule matches.
     *
     * Note: Caller remains responsible for recycling [bitmap] after this method returns.
     */
    suspend fun analyze(
        bitmap: Bitmap,
        activeRules: List<ClickRule>,
        ignoredBitmapBounds: PixelBounds? = null,
        extraRegions: List<RecognizedTextRegion> = emptyList(),
        ruleLastTriggeredAt: Map<String, Long> = emptyMap(),
        nowMs: Long = System.currentTimeMillis(),
    ): VisionMatch? {
        val enabledRules =
            activeRules.filter { it.isEnabled && (it.isTemplateRule || it.actionText.isNotBlank()) }
        if (enabledRules.isEmpty() || bitmap.isRecycled) {
            return null
        }

        var coarseFrameComputed = false
        var cachedCoarseFrame: TemplateMatcher.CoarseScreenFrame? = null

        var ocrComputed = false
        var cachedOcrRegions: List<RecognizedTextRegion> = emptyList()

        fun getCoarseFrame(): TemplateMatcher.CoarseScreenFrame? {
            if (!coarseFrameComputed) {
                coarseFrameComputed = true
                cachedCoarseFrame = templateMatcher.createCoarseFrame(bitmap)
            }
            return cachedCoarseFrame
        }

        suspend fun getCombinedTextRegions(): List<RecognizedTextRegion> {
            if (!ocrComputed) {
                ocrComputed = true
                cachedOcrRegions =
                    try {
                        recognizeBitmapRegions(bitmap)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (ex: Exception) {
                        Log.e(TAG, "Tesseract OCR frame scan failed", ex)
                        emptyList()
                    }
            }
            return if (extraRegions.isEmpty()) cachedOcrRegions else extraRegions + cachedOcrRegions
        }

        return evaluateRulesInOrder(
            rules = enabledRules,
            ignoredBounds = ignoredBitmapBounds,
            fastTextRegions = extraRegions,
            ruleLastTriggeredAt = ruleLastTriggeredAt,
            nowMs = nowMs,
            loadFullTextRegions = { getCombinedTextRegions() },
            findTemplateMatch = { rule ->
                val path = rule.templatePath ?: return@evaluateRulesInOrder null
                templateMatcher.findMatch(
                    screenBitmap = bitmap,
                    coarseFrameProvider = { getCoarseFrame() },
                    templatePath = path,
                    threshold = rule.matchThreshold,
                    originRect = rule.originRect,
                    ignoredBitmapBounds = ignoredBitmapBounds,
                )
            },
        )
    }

    /**
     * Runs offline Tesseract OCR on [bitmap], merges any [extraRegions], filters short tokens,
     * deduplicates, and sorts top-to-bottom for the interactive "Crosshair" picker.
     */
    suspend fun detectScreenTexts(
        bitmap: Bitmap,
        ignoredBitmapBounds: PixelBounds? = null,
        extraRegions: List<RecognizedTextRegion> = emptyList(),
    ): List<DetectedScreenText> {
        if (bitmap.isRecycled) return emptyList()

        val ocrRegions = recognizeBitmapRegions(bitmap)
        val combined =
            if (extraRegions.isEmpty()) ocrRegions else extraRegions + ocrRegions
        return extractSelectableTexts(regions = combined, ignoredBounds = ignoredBitmapBounds)
    }

    private suspend fun recognizeBitmapRegions(sourceBitmap: Bitmap): List<RecognizedTextRegion> =
        withContext(Dispatchers.Default) {
            if (sourceBitmap.isRecycled || sourceBitmap.width <= 0 || sourceBitmap.height <= 0) {
                return@withContext emptyList()
            }

            val prepared = prepareForTesseract(sourceBitmap)
            val invScaleX = sourceBitmap.width.toFloat() / prepared.width.toFloat()
            val invScaleY = sourceBitmap.height.toFloat() / prepared.height.toFloat()

            try {
                synchronized(tessLock) {
                    val api = ensureInitializedLocked() ?: return@synchronized emptyList()
                    try {
                        api.setImage(prepared)
                        // Trigger native recognition pass so ResultIterator is populated.
                        api.utF8Text
                        extractRegionsFromIterator(
                            api = api,
                            invScaleX = invScaleX,
                            invScaleY = invScaleY,
                            sourceWidth = sourceBitmap.width,
                            sourceHeight = sourceBitmap.height,
                        )
                    } finally {
                        runCatching { api.clear() }
                    }
                }
            } finally {
                if (prepared !== sourceBitmap && !prepared.isRecycled) {
                    prepared.recycle()
                }
            }
        }

    private fun ensureInitializedLocked(): TessBaseAPI? {
        if (isClosed) return null
        tessBaseApi?.let { return it }

        val modelFile = File(File(dataPath, TessDataManager.TESSDATA_DIR_NAME), "$language.traineddata")
        if (!modelFile.exists() || modelFile.length() == 0L) {
            Log.w(TAG, "Tesseract model not ready yet: ${modelFile.absolutePath}")
            return null
        }

        val api = TessBaseAPI()
        val initialized =
            try {
                api.init(dataPath, language)
            } catch (ex: Exception) {
                Log.e(TAG, "TessBaseAPI.init failed for lang=$language", ex)
                false
            }

        if (!initialized) {
            runCatching { api.recycle() }
            return null
        }

        // Sparse-text mode detects scattered game HUD labels & buttons much more reliably than
        // full document-column segmentation.
        api.pageSegMode = TessBaseAPI.PageSegMode.PSM_SPARSE_TEXT
        tessBaseApi = api
        Log.i(TAG, "TessBaseAPI initialized (lang=$language, dataPath=$dataPath)")
        return api
    }

    private fun extractRegionsFromIterator(
        api: TessBaseAPI,
        invScaleX: Float,
        invScaleY: Float,
        sourceWidth: Int,
        sourceHeight: Int,
    ): List<RecognizedTextRegion> {
        val iterator = api.resultIterator ?: return emptyList()
        val regions = ArrayList<RecognizedTextRegion>()
        try {
            // 1) Individual words (tight bounding boxes for single-word game buttons like «Повтор»).
            collectIteratorLevel(
                iterator = iterator,
                level = TessBaseAPI.PageIteratorLevel.RIL_WORD,
                isTightLine = true,
                invScaleX = invScaleX,
                invScaleY = invScaleY,
                sourceWidth = sourceWidth,
                sourceHeight = sourceHeight,
                out = regions,
            )

            // 2) Full text lines (covers multi-word phrases like «Попробовать снова»).
            collectIteratorLevel(
                iterator = iterator,
                level = TessBaseAPI.PageIteratorLevel.RIL_TEXTLINE,
                isTightLine = false,
                invScaleX = invScaleX,
                invScaleY = invScaleY,
                sourceWidth = sourceWidth,
                sourceHeight = sourceHeight,
                out = regions,
            )
        } finally {
            runCatching { iterator.delete() }
        }
        return regions
    }

    private fun collectIteratorLevel(
        iterator: com.googlecode.tesseract.android.ResultIterator,
        level: Int,
        isTightLine: Boolean,
        invScaleX: Float,
        invScaleY: Float,
        sourceWidth: Int,
        sourceHeight: Int,
        out: MutableList<RecognizedTextRegion>,
    ) {
        iterator.begin()
        do {
            val confidence = iterator.confidence(level)
            if (confidence < MIN_OCR_CONFIDENCE) continue

            val rawText = iterator.getUTF8Text(level) ?: continue
            val cleaned = rawText.replace('\n', ' ').replace(Regex("\\s+"), " ").trim()
            if (cleaned.isBlank()) continue

            val rect: Rect = iterator.getBoundingRect(level) ?: continue
            if (rect.width() <= 0 || rect.height() <= 0) continue

            val left = (rect.left * invScaleX).roundToInt().coerceIn(0, sourceWidth - 1)
            val top = (rect.top * invScaleY).roundToInt().coerceIn(0, sourceHeight - 1)
            val right = (rect.right * invScaleX).roundToInt().coerceIn(left + 1, sourceWidth)
            val bottom = (rect.bottom * invScaleY).roundToInt().coerceIn(top + 1, sourceHeight)

            out.add(
                RecognizedTextRegion(
                    text = cleaned,
                    left = left,
                    top = top,
                    right = right,
                    bottom = bottom,
                    isLine = isTightLine,
                )
            )
        } while (iterator.next(level))
    }

    /**
     * Scales the screen frame down to ~[OCR_TARGET_WIDTH_PX] (preserving aspect ratio), converts
     * it to grayscale with adaptive luminance contrast stretching (darkening dark backgrounds and
     * boosting bright outlined game letters), and applies a gentle 3x3 unsharp mask for crisp
     * Russian Tesseract recognition.
     */
    private fun prepareForTesseract(source: Bitmap): Bitmap {
        val (targetW, targetH) = computeOcrDimensions(source.width, source.height)
        val scaled =
            if (targetW == source.width && targetH == source.height) {
                source
            } else {
                Bitmap.createScaledBitmap(source, targetW, targetH, true)
            }

        val processed = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
        try {
            val pixels = IntArray(targetW * targetH)
            scaled.getPixels(pixels, 0, targetW, 0, 0, targetW, targetH)
            stretchContrastLuminance(pixels)
            applyGentleSharpenInPlace(pixels, targetW, targetH)
            processed.setPixels(pixels, 0, targetW, 0, 0, targetW, targetH)
            return processed
        } catch (ex: Exception) {
            if (!processed.isRecycled) processed.recycle()
            throw ex
        } finally {
            if (scaled !== source && !scaled.isRecycled) {
                scaled.recycle()
            }
        }
    }

    /**
     * Lightweight 3x3 unsharp-mask pass on grayscale [pixels] so stylized outlined game buttons
     * (e.g. «Испытание», «Повтор») retain crisp glyph edges for Tesseract OCR.
     */
    private fun applyGentleSharpenInPlace(pixels: IntArray, w: Int, h: Int) {
        if (w < 3 || h < 3) return
        val src = pixels.copyOf()
        for (y in 1 until h - 1) {
            val rowOffset = y * w
            val upOffset = (y - 1) * w
            val downOffset = (y + 1) * w
            for (x in 1 until w - 1) {
                val idx = rowOffset + x
                val c = src[idx] and 0xFF
                val neighbors =
                    (src[idx - 1] and 0xFF) +
                        (src[idx + 1] and 0xFF) +
                        (src[upOffset + x] and 0xFF) +
                        (src[downOffset + x] and 0xFF)
                val sharpened = (c + ((4 * c - neighbors) shr 1)).coerceIn(0, 255)
                pixels[idx] =
                    (0xFF shl 24) or (sharpened shl 16) or (sharpened shl 8) or sharpened
            }
        }
    }

    override fun close() {
        synchronized(tessLock) {
            isClosed = true
            runCatching { tessBaseApi?.recycle() }
            tessBaseApi = null
        }
        templateMatcher.clearCache()
    }

    companion object {
        private const val TAG = "VisionEngine"
        const val OCR_TARGET_WIDTH_PX = 800
        const val MIN_OCR_CONFIDENCE = 30f
        private const val OCR_CONTRAST_FACTOR = 1.45f
        private const val MIN_CROSSHAIR_TEXT_LENGTH = 2
        private const val MAX_CROSSHAIR_CANDIDATES = 40

        /**
         * Computes aspect-preserving OCR bitmap dimensions targeting [targetWidth] (~720–900 px)
         * without upscaling smaller frames.
         */
        fun computeOcrDimensions(
            sourceWidth: Int,
            sourceHeight: Int,
            targetWidth: Int = OCR_TARGET_WIDTH_PX,
        ): Pair<Int, Int> {
            val safeW = sourceWidth.coerceAtLeast(1)
            val safeH = sourceHeight.coerceAtLeast(1)
            if (safeW <= targetWidth) return safeW to safeH
            val ratio = targetWidth.toFloat() / safeW.toFloat()
            val scaledH = (safeH * ratio).roundToInt().coerceAtLeast(1)
            return targetWidth to scaledH
        }

        /**
         * Converts ARGB [pixels] to grayscale in-place and applies adaptive 5th–95th percentile
         * contrast stretching plus mid-point gain so dark game backgrounds deepen toward black
         * while bright outlined Russian letters pop toward crisp white.
         */
        fun stretchContrastLuminance(pixels: IntArray) {
            val count = pixels.size
            if (count == 0) return

            val hist = IntArray(256)
            for (i in 0 until count) {
                val p = pixels[i]
                val r = (p ushr 16) and 0xFF
                val g = (p ushr 8) and 0xFF
                val b = p and 0xFF
                val lum = (77 * r + 150 * g + 29 * b) shr 8
                hist[lum]++
                pixels[i] = lum
            }

            val lowTarget = (count * 0.05f).toInt()
            val highTarget = (count * 0.95f).toInt().coerceAtLeast(lowTarget)
            var cumulative = 0
            var low = 0
            var high = 255
            var foundLow = false
            for (v in 0..255) {
                cumulative += hist[v]
                if (!foundLow && cumulative >= lowTarget) {
                    low = v
                    foundLow = true
                }
                if (cumulative >= highTarget) {
                    high = v
                    break
                }
            }

            val lut = IntArray(256)
            val span = high - low
            if (span >= 16) {
                val invSpan = 1f / span.toFloat()
                for (v in 0..255) {
                    val norm = ((v - low) * invSpan).coerceIn(0f, 1f)
                    val boosted = ((norm - 0.45f) * OCR_CONTRAST_FACTOR + 0.45f).coerceIn(0f, 1f)
                    val g = (boosted * 255f).roundToInt().coerceIn(0, 255)
                    lut[v] = (0xFF shl 24) or (g shl 16) or (g shl 8) or g
                }
            } else {
                for (v in 0..255) {
                    val g =
                        (((v - 128f) * OCR_CONTRAST_FACTOR) + 128f)
                            .roundToInt()
                            .coerceIn(0, 255)
                    lut[v] = (0xFF shl 24) or (g shl 16) or (g shl 8) or g
                }
            }

            for (i in 0 until count) {
                pixels[i] = lut[pixels[i]]
            }
        }

        /**
         * Pure two-stage rule evaluator:
         * - Stage 1 (Fast Templates): Evaluates EVERY enabled template rule top-to-bottom first,
         *   returning immediately on a match WITHOUT invoking slow [loadFullTextRegions] (Tesseract)
         *   unless a template rule explicitly requires a non-blank `triggerText`.
         * - Stage 2 (Text / OCR): Evaluates EVERY enabled text rule top-to-bottom only if no
         *   template rule matched. If no enabled text rules exist, [loadFullTextRegions] is NEVER
         *   invoked.
         */
        suspend fun evaluateRulesInOrder(
            rules: List<ClickRule>,
            ignoredBounds: PixelBounds? = null,
            fastTextRegions: List<RecognizedTextRegion> = emptyList(),
            ruleLastTriggeredAt: Map<String, Long> = emptyMap(),
            nowMs: Long = System.currentTimeMillis(),
            loadFullTextRegions: suspend () -> List<RecognizedTextRegion>,
            findTemplateMatch: (ClickRule) -> TemplateMatchResult?,
        ): VisionMatch? {
            if (rules.isEmpty()) return null

            val visibleFastRegions = filterVisibleRegions(fastTextRegions, ignoredBounds)
            var fullRegionsLoaded = false
            var visibleFullRegions: List<RecognizedTextRegion> = emptyList()

            suspend fun getVisibleFullRegions(): List<RecognizedTextRegion> {
                if (!fullRegionsLoaded) {
                    fullRegionsLoaded = true
                    visibleFullRegions = filterVisibleRegions(loadFullTextRegions(), ignoredBounds)
                }
                return visibleFullRegions
            }

            // Pass 1: Template rules (fast RGB / local ±150px ROI) before any Tesseract OCR.
            for (rule in rules) {
                if (!rule.isEnabled || !rule.isTemplateRule) continue
                if (rule.isOnCooldown(nowMs, ruleLastTriggeredAt[rule.id] ?: 0L)) continue

                val triggerQuery = rule.triggerText.trim()
                val triggerSatisfied =
                    if (triggerQuery.isEmpty()) {
                        true
                    } else {
                        visibleFastRegions.any { matchesQuery(it.text, triggerQuery) } ||
                            getVisibleFullRegions().any { matchesQuery(it.text, triggerQuery) }
                    }

                if (triggerSatisfied) {
                    val templateMatch = findTemplateMatch(rule)
                    if (templateMatch != null) {
                        return VisionMatch(
                            rule = rule,
                            centerX = templateMatch.centerX,
                            centerY = templateMatch.centerY,
                            cooldownMs = rule.cooldownMs,
                            matchedActionText = rule.name,
                        )
                    }
                }
            }

            // Pass 2: Text rules (Accessibility fast regions -> lazy offline Tesseract OCR).
            for (rule in rules) {
                if (!rule.isEnabled || rule.actionText.isBlank()) continue
                if (rule.isOnCooldown(nowMs, ruleLastTriggeredAt[rule.id] ?: 0L)) continue

                val fastHit = matchSingleTextRule(visibleFastRegions, rule)
                if (fastHit != null) {
                    return fastHit
                }
                val fullHit = matchSingleTextRule(getVisibleFullRegions(), rule)
                if (fullHit != null) {
                    return fullHit
                }
            }
            return null
        }

        private fun filterVisibleRegions(
            regions: List<RecognizedTextRegion>,
            ignoredBounds: PixelBounds?,
        ): List<RecognizedTextRegion> {
            if (regions.isEmpty()) return emptyList()
            return if (ignoredBounds == null) {
                regions
            } else {
                regions.filterNot { ignoredBounds.contains(it.centerX, it.centerY) }
            }
        }

        private fun matchSingleTextRule(
            visibleRegions: List<RecognizedTextRegion>,
            rule: ClickRule,
        ): VisionMatch? {
            if (visibleRegions.isEmpty()) return null
            val actionQuery = rule.actionText.trim()
            if (actionQuery.isEmpty()) return null

            val triggerQuery = rule.triggerText.trim()
            val triggerSatisfied =
                if (triggerQuery.isEmpty()) {
                    true
                } else {
                    visibleRegions.any { region ->
                        matchesQuery(candidate = region.text, query = triggerQuery)
                    }
                }
            if (!triggerSatisfied) return null

            val actionTarget =
                visibleRegions.firstOrNull {
                    it.isLine && matchesQuery(candidate = it.text, query = actionQuery)
                }
                    ?: visibleRegions.firstOrNull {
                        !it.isLine && matchesQuery(candidate = it.text, query = actionQuery)
                    }
                    ?: return null

            return VisionMatch(
                rule = rule,
                centerX = actionTarget.centerX,
                centerY = actionTarget.centerY,
                cooldownMs = rule.cooldownMs,
                matchedActionText = actionTarget.text,
            )
        }

        /**
         * Pure text rule-matching logic operating on extracted [RecognizedTextRegion] entries:
         * - Iterates through ALL enabled text rules top-to-bottom without stopping on mismatches.
         * - Excludes regions whose center lies inside [ignoredBounds] (e.g., floating overlay).
         * - If `triggerText` is non-blank, verifies that some screen text matches it.
         * - If `triggerText` is blank, skips directly to searching `actionText`.
         * - Prefers tighter word/line hits for `actionText` before falling back to wider lines.
         * - Returns null if no rule matches (never produces blind clicks).
         */
        fun matchRules(
            regions: List<RecognizedTextRegion>,
            rules: List<ClickRule>,
            ignoredBounds: PixelBounds? = null,
        ): VisionMatch? {
            if (regions.isEmpty() || rules.isEmpty()) return null
            val visibleRegions = filterVisibleRegions(regions, ignoredBounds)
            if (visibleRegions.isEmpty()) return null

            for (rule in rules) {
                if (!rule.isEnabled || rule.isTemplateRule) continue
                val hit = matchSingleTextRule(visibleRegions, rule)
                if (hit != null) return hit
            }
            return null
        }

        /**
         * Checks whether [candidate] matches [query] case-insensitively, with tolerant fuzzy
         * matching for minor OCR character noise on stylized game fonts.
         */
        fun matchesQuery(candidate: String, query: String): Boolean {
            val trimmedQuery = query.trim()
            if (trimmedQuery.isEmpty()) return true
            if (candidate.contains(trimmedQuery, ignoreCase = true)) return true

            val querySkeleton = toVisualSkeleton(trimmedQuery)
            if (querySkeleton.length < 3) return false

            val candidateSkeleton = toVisualSkeleton(candidate)
            if (candidateSkeleton.contains(querySkeleton)) return true

            val maxEdits =
                when {
                    querySkeleton.length >= 7 -> 2
                    querySkeleton.length >= 4 -> 1
                    else -> 0
                }
            if (maxEdits == 0) return false

            val tokens = candidateSkeleton.split(' ').filter { it.length >= querySkeleton.length - maxEdits }
            return tokens.any { token ->
                kotlin.math.abs(token.length - querySkeleton.length) <= maxEdits &&
                    levenshteinDistance(token, querySkeleton) <= maxEdits
            }
        }

        private fun toVisualSkeleton(input: String): String {
            val sb = StringBuilder(input.length)
            var lastWasSpace = false
            for (ch in input.uppercase(Locale.ROOT)) {
                val mapped =
                    when (ch) {
                        'А', 'A' -> 'A'
                        'В', 'Б', 'B', '6', '8' -> 'B'
                        'Е', 'Ё', 'E' -> 'E'
                        'К', 'K' -> 'K'
                        'М', 'M' -> 'M'
                        'Н', 'П', 'И', 'Й', 'H', 'N' -> 'H'
                        'О', 'Ф', '0', 'O', 'Q' -> 'O'
                        'Р', 'P' -> 'P'
                        'С', 'C' -> 'C'
                        'Т', 'Г', 'T' -> 'T'
                        'У', 'Y' -> 'Y'
                        'Х', 'Ж', 'X' -> 'X'
                        'З', '3' -> '3'
                        'Ч', '4' -> '4'
                        'Д', 'D' -> 'D'
                        'Л', 'L' -> 'A'
                        'Я', 'R' -> 'R'
                        'Ш', 'Щ', 'W' -> 'W'
                        'Ь', 'Ъ', 'Ы' -> 'B'
                        'Ю', 'U' -> 'U'
                        'Ц', 'S', '5' -> 'S'
                        'I', '1', '|' -> 'I'
                        in 'A'..'Z', in '0'..'9' -> ch
                        else -> if (ch.isWhitespace()) ' ' else null
                    }
                if (mapped == ' ') {
                    if (!lastWasSpace && sb.isNotEmpty()) {
                        sb.append(' ')
                        lastWasSpace = true
                    }
                } else if (mapped != null) {
                    sb.append(mapped)
                    lastWasSpace = false
                }
            }
            return sb.toString().trim()
        }

        private fun levenshteinDistance(a: String, b: String): Int {
            if (a == b) return 0
            if (a.isEmpty()) return b.length
            if (b.isEmpty()) return a.length
            var prev = IntArray(b.length + 1) { it }
            var curr = IntArray(b.length + 1)
            for (i in 1..a.length) {
                curr[0] = i
                for (j in 1..b.length) {
                    val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                    curr[j] = minOf(prev[j] + 1, curr[j - 1] + 1, prev[j - 1] + cost)
                }
                val tmp = prev
                prev = curr
                curr = tmp
            }
            return prev[b.length]
        }

        /**
         * Extracts clean, deduplicated text labels from recognized words/lines, filters out
         * strings shorter than 2 characters, and sorts strictly top-to-bottom.
         */
        fun extractSelectableTexts(
            regions: List<RecognizedTextRegion>,
            ignoredBounds: PixelBounds? = null,
        ): List<DetectedScreenText> {
            val filtered = filterVisibleRegions(regions, ignoredBounds)
            val preferred = filtered.filter { it.isLine }.ifEmpty { filtered }
            val seenKeys = LinkedHashSet<String>()
            val result = ArrayList<DetectedScreenText>()

            val sorted =
                preferred.sortedWith(
                    compareBy<RecognizedTextRegion> { it.top }.thenBy { it.left }
                )

            for (region in sorted) {
                val cleaned = region.text.replace('\n', ' ').replace(Regex("\\s+"), " ").trim()
                if (cleaned.length < MIN_CROSSHAIR_TEXT_LENGTH) continue
                val key = cleaned.lowercase(Locale.getDefault())
                if (seenKeys.add(key)) {
                    result.add(
                        DetectedScreenText(
                            text = cleaned,
                            centerX = region.centerX,
                            centerY = region.centerY,
                        )
                    )
                    if (result.size >= MAX_CROSSHAIR_CANDIDATES) break
                }
            }
            return result
        }

        /**
         * Converts coordinates from a capture bitmap back to real display pixels.
         */
        fun mapToScreenCoordinates(
            bitmapX: Float,
            bitmapY: Float,
            captureWidth: Int,
            captureHeight: Int,
            screenWidth: Int,
            screenHeight: Int,
        ): Pair<Float, Float> {
            val scaleX = screenWidth.toFloat() / captureWidth.coerceAtLeast(1).toFloat()
            val scaleY = screenHeight.toFloat() / captureHeight.coerceAtLeast(1).toFloat()
            val realX = (bitmapX * scaleX).coerceIn(1f, (screenWidth - 1).coerceAtLeast(1).toFloat())
            val realY = (bitmapY * scaleY).coerceIn(1f, (screenHeight - 1).coerceAtLeast(1).toFloat())
            return realX to realY
        }

        /**
         * Scales a screen-space rectangle (such as the floating overlay bounds) into
         * capture-bitmap coordinates with an optional safety padding margin.
         */
        fun mapScreenRectToBitmapBounds(
            screenLeft: Int,
            screenTop: Int,
            screenRight: Int,
            screenBottom: Int,
            captureWidth: Int,
            captureHeight: Int,
            screenWidth: Int,
            screenHeight: Int,
            paddingPx: Int = 4,
        ): PixelBounds {
            val scaleX = captureWidth.toFloat() / screenWidth.coerceAtLeast(1).toFloat()
            val scaleY = captureHeight.toFloat() / screenHeight.coerceAtLeast(1).toFloat()
            return PixelBounds(
                left = ((screenLeft * scaleX).toInt() - paddingPx).coerceAtLeast(0),
                top = ((screenTop * scaleY).toInt() - paddingPx).coerceAtLeast(0),
                right = ((screenRight * scaleX).toInt() + paddingPx).coerceAtMost(captureWidth),
                bottom = ((screenBottom * scaleY).toInt() + paddingPx).coerceAtMost(captureHeight),
            )
        }
    }
}

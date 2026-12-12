package com.example.vision

import android.graphics.Bitmap
import android.graphics.Rect
import com.example.model.ClickRule
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.io.Closeable
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine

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
 * Result of a successful rule match (either OCR text or PNG template match) in bitmap coordinates.
 */
data class VisionMatch(
    val rule: ClickRule,
    val centerX: Float,
    val centerY: Float,
    val cooldownMs: Long,
    val matchedActionText: String,
)

/**
 * Hybrid screen recognition engine combining:
 * 1) Pure-Kotlin RGB Template Matching ([TemplateMatcher]) for PNG button templates (works with
 *    any Russian/decorative game font or icon regardless of OCR script limitations),
 * 2) Native Accessibility UI text regions (exact Cyrillic/Latin UI labels),
 * 3) Google ML Kit Text Recognition on crisp 1:1 native Bitmaps (without destructive contrast
 *    filtering) plus Cyrillic↔Latin visual-homoglyph matching.
 */
class VisionEngine(
    private val textRecognizer: TextRecognizer =
        TextRecognition.getClient(TextRecognizerOptions.Builder().build()),
    private val templateMatcher: TemplateMatcher = TemplateMatcher(),
) : Closeable {

    /**
     * Evaluates ALL enabled [activeRules] strictly top-to-bottom against the crisp native 1:1
     * [bitmap] (and optional [extraRegions] from Accessibility):
     * - Never aborts on the first non-matching rule; every enabled rule is checked independently.
     * - If a rule has `templatePath`, runs RGB [TemplateMatcher] (respecting optional `triggerText`).
     * - If a rule has `actionText` (or `triggerText` + `actionText`), runs text matching against
     *   Accessibility regions and ML Kit OCR text blocks/lines.
     * - Returns immediately as soon as ANY enabled rule matches.
     *
     * Note: Caller remains responsible for recycling [bitmap] after this method returns.
     */
    suspend fun analyze(
        bitmap: Bitmap,
        activeRules: List<ClickRule>,
        ignoredBitmapBounds: PixelBounds? = null,
        extraRegions: List<RecognizedTextRegion> = emptyList(),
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
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        emptyList()
                    }
            }
            return if (extraRegions.isEmpty()) cachedOcrRegions else extraRegions + cachedOcrRegions
        }

        return evaluateRulesInOrder(
            rules = enabledRules,
            ignoredBounds = ignoredBitmapBounds,
            fastTextRegions = extraRegions,
            loadFullTextRegions = { getCombinedTextRegions() },
            findTemplateMatch = { rule ->
                val path = rule.templatePath ?: return@evaluateRulesInOrder null
                val coarseFrame = getCoarseFrame() ?: return@evaluateRulesInOrder null
                templateMatcher.findMatch(
                    screenBitmap = bitmap,
                    coarseFrame = coarseFrame,
                    templatePath = path,
                    threshold = rule.matchThreshold,
                    ignoredBitmapBounds = ignoredBitmapBounds,
                )
            },
        )
    }

    /**
     * Runs ML Kit text recognition on the original sharp 1:1 [bitmap], merges any [extraRegions],
     * filters strings shorter than 2 characters, deduplicates, and sorts strictly top-to-bottom.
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

    private suspend fun recognizeBitmapRegions(sourceBitmap: Bitmap): List<RecognizedTextRegion> {
        val inputImage = InputImage.fromBitmap(sourceBitmap, 0)
        val visionText = recognizeText(inputImage)
        return extractRegions(visionText)
    }

    private suspend fun recognizeText(image: InputImage): Text =
        suspendCancellableCoroutine { continuation ->
            textRecognizer
                .process(image)
                .addOnSuccessListener { result ->
                    if (continuation.isActive) {
                        continuation.resume(result)
                    }
                }
                .addOnFailureListener { exception ->
                    if (continuation.isActive) {
                        continuation.resumeWithException(exception)
                    }
                }
                .addOnCanceledListener {
                    if (continuation.isActive) {
                        continuation.cancel()
                    }
                }
        }

    private fun extractRegions(visionText: Text): List<RecognizedTextRegion> {
        val regions = ArrayList<RecognizedTextRegion>()
        for (block in visionText.textBlocks) {
            block.boundingBox?.let { rect ->
                if (block.text.isNotBlank() && isValidRect(rect)) {
                    regions.add(
                        RecognizedTextRegion(
                            text = block.text,
                            left = rect.left,
                            top = rect.top,
                            right = rect.right,
                            bottom = rect.bottom,
                            isLine = false,
                        )
                    )
                }
            }
            for (line in block.lines) {
                line.boundingBox?.let { rect ->
                    if (line.text.isNotBlank() && isValidRect(rect)) {
                        regions.add(
                            RecognizedTextRegion(
                                text = line.text,
                                left = rect.left,
                                top = rect.top,
                                right = rect.right,
                                bottom = rect.bottom,
                                isLine = true,
                            )
                        )
                    }
                }
            }
        }
        return regions
    }

    private fun isValidRect(rect: Rect): Boolean = rect.width() > 0 && rect.height() > 0

    override fun close() {
        templateMatcher.clearCache()
        textRecognizer.close()
    }

    companion object {
        private const val MIN_CROSSHAIR_TEXT_LENGTH = 2
        private const val MAX_CROSSHAIR_CANDIDATES = 40

        /**
         * Pure top-to-bottom rule evaluator that iterates through EVERY enabled rule independently:
         * - Skips disabled rules without stopping.
         * - Evaluates template rules via [findTemplateMatch] (respecting optional `triggerText`).
         * - Evaluates text rules via [fastTextRegions] and lazily loaded [loadFullTextRegions].
         * - Returns immediately as soon as ANY rule matches; returns null only after all rules fail.
         */
        suspend fun evaluateRulesInOrder(
            rules: List<ClickRule>,
            ignoredBounds: PixelBounds? = null,
            fastTextRegions: List<RecognizedTextRegion> = emptyList(),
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

            for (rule in rules) {
                if (!rule.isEnabled) continue

                if (rule.isTemplateRule) {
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

                if (rule.actionText.isNotBlank()) {
                    val fastHit = matchSingleTextRule(visibleFastRegions, rule)
                    if (fastHit != null) {
                        return fastHit
                    }
                    val fullHit = matchSingleTextRule(getVisibleFullRegions(), rule)
                    if (fullHit != null) {
                        return fullHit
                    }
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
         * - Prefers tighter [RecognizedTextRegion.isLine] hits for `actionText` before falling back to blocks.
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
         * Checks whether [candidate] matches [query]:
         * 1) Direct case-insensitive substring check (covers exact Cyrillic & Latin matches).
         * 2) Visual Cyrillic↔Latin homoglyph skeleton check (handles rendered Cyrillic game fonts
         *    read as Latin lookalikes by ML Kit Latin OCR, e.g. "ПОВТОР" ↔ "NOBTOP").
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
         * Extracts clean, deduplicated text labels from recognized lines (falling back to blocks),
         * filters out strings shorter than 2 characters, and sorts strictly top-to-bottom.
         */
        fun extractSelectableTexts(
            regions: List<RecognizedTextRegion>,
            ignoredBounds: PixelBounds? = null,
        ): List<DetectedScreenText> {
            val filtered =
                if (ignoredBounds == null) {
                    regions
                } else {
                    regions.filterNot { ignoredBounds.contains(it.centerX, it.centerY) }
                }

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
         * Converts coordinates from a capture bitmap back to real display pixels (1:1 at native res).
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

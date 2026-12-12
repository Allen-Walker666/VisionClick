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
     * Evaluates enabled [activeRules] against the crisp native 1:1 [bitmap] (and optional
     * [extraRegions] from Accessibility):
     * - Template rules are checked directly via RGB [TemplateMatcher] (respecting optional
     *   `triggerText` if present).
     * - Text rules are checked against Accessibility regions and ML Kit OCR text blocks/lines.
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
            activeRules.filter { it.isEnabled && (it.actionText.isNotBlank() || it.isTemplateRule) }
        if (enabledRules.isEmpty() || bitmap.isRecycled) {
            return null
        }

        val templateRules = enabledRules.filter { it.isTemplateRule }
        val textRules = enabledRules.filterNot { it.isTemplateRule }

        // 1) Fast template rules without a text trigger (pure pixel match — instant & font-agnostic).
        val directTemplateRules = templateRules.filter { it.triggerText.isBlank() }
        if (directTemplateRules.isNotEmpty()) {
            val coarseFrame = templateMatcher.createCoarseFrame(bitmap)
            if (coarseFrame != null) {
                for (rule in directTemplateRules) {
                    val path = rule.templatePath ?: continue
                    val match =
                        templateMatcher.findMatch(
                            screenBitmap = bitmap,
                            coarseFrame = coarseFrame,
                            templatePath = path,
                            threshold = rule.matchThreshold,
                            ignoredBitmapBounds = ignoredBitmapBounds,
                        )
                    if (match != null) {
                        return VisionMatch(
                            rule = rule,
                            centerX = match.centerX,
                            centerY = match.centerY,
                            cooldownMs = rule.cooldownMs,
                            matchedActionText = rule.name,
                        )
                    }
                }
            }
        }

        // 2) Fast path for text rules using exact Accessibility text regions when available.
        if (textRules.isNotEmpty() && extraRegions.isNotEmpty()) {
            val accessibilityMatch =
                matchRules(
                    regions = extraRegions,
                    rules = textRules,
                    ignoredBounds = ignoredBitmapBounds,
                )
            if (accessibilityMatch != null) {
                return accessibilityMatch
            }
        }

        // 3) Run ML Kit OCR directly on the original sharp 1:1 native bitmap if text rules or
        //    text-triggered template rules exist.
        val triggeredTemplateRules = templateRules.filter { it.triggerText.isNotBlank() }
        if (textRules.isEmpty() && triggeredTemplateRules.isEmpty()) {
            return null
        }

        val ocrRegions = recognizeBitmapRegions(bitmap)
        val combined =
            if (extraRegions.isEmpty()) ocrRegions else extraRegions + ocrRegions

        if (textRules.isNotEmpty() && combined.isNotEmpty()) {
            val textMatch =
                matchRules(
                    regions = combined,
                    rules = textRules,
                    ignoredBounds = ignoredBitmapBounds,
                )
            if (textMatch != null) {
                return textMatch
            }
        }

        if (triggeredTemplateRules.isNotEmpty() && combined.isNotEmpty()) {
            val visibleRegions =
                if (ignoredBitmapBounds == null) {
                    combined
                } else {
                    combined.filterNot { ignoredBitmapBounds.contains(it.centerX, it.centerY) }
                }
            val coarseFrame = templateMatcher.createCoarseFrame(bitmap)
            if (coarseFrame != null) {
                for (rule in triggeredTemplateRules) {
                    val triggerMatched =
                        visibleRegions.any { matchesQuery(it.text, rule.triggerText) }
                    if (!triggerMatched) continue
                    val path = rule.templatePath ?: continue
                    val match =
                        templateMatcher.findMatch(
                            screenBitmap = bitmap,
                            coarseFrame = coarseFrame,
                            templatePath = path,
                            threshold = rule.matchThreshold,
                            ignoredBitmapBounds = ignoredBitmapBounds,
                        )
                    if (match != null) {
                        return VisionMatch(
                            rule = rule,
                            centerX = match.centerX,
                            centerY = match.centerY,
                            cooldownMs = rule.cooldownMs,
                            matchedActionText = rule.name,
                        )
                    }
                }
            }
        }

        return null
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
         * Pure rule-matching logic operating on extracted [RecognizedTextRegion] entries:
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

            val visibleRegions =
                if (ignoredBounds == null) {
                    regions
                } else {
                    regions.filterNot { ignoredBounds.contains(it.centerX, it.centerY) }
                }
            if (visibleRegions.isEmpty()) return null

            val lines = visibleRegions.filter { it.isLine }
            val blocks = visibleRegions.filterNot { it.isLine }

            for (rule in rules) {
                if (!rule.isEnabled || rule.isTemplateRule) continue
                val actionQuery = rule.actionText.trim()
                if (actionQuery.isEmpty()) continue

                val triggerQuery = rule.triggerText.trim()
                val triggerSatisfied =
                    if (triggerQuery.isEmpty()) {
                        true
                    } else {
                        visibleRegions.any { region ->
                            matchesQuery(candidate = region.text, query = triggerQuery)
                        }
                    }

                if (!triggerSatisfied) continue

                val actionTarget =
                    lines.firstOrNull { matchesQuery(candidate = it.text, query = actionQuery) }
                        ?: blocks.firstOrNull { matchesQuery(candidate = it.text, query = actionQuery) }

                if (actionTarget != null) {
                    return VisionMatch(
                        rule = rule,
                        centerX = actionTarget.centerX,
                        centerY = actionTarget.centerY,
                        cooldownMs = rule.cooldownMs,
                        matchedActionText = actionTarget.text,
                    )
                }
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

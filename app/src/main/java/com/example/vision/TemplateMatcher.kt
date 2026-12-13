package com.example.vision

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.RectF
import com.example.model.ClickRule
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.roundToInt

data class TemplateMatchResult(
    val centerX: Float,
    val centerY: Float,
    val similarity: Float,
)

private data class SamplePoint(
    val dx: Int,
    val dy: Int,
    val r: Int,
    val g: Int,
    val b: Int,
)

private data class CachedTemplate(
    val filePath: String,
    val lastModified: Long,
    val nativeWidth: Int,
    val nativeHeight: Int,
    val coarseWidth: Int,
    val coarseHeight: Int,
    val coarseSamples: List<SamplePoint>,
    val fineSamples: List<SamplePoint>,
)

/**
 * Pure-Kotlin RGB template matcher (no OpenCV/NDK required).
 *
 * - When a template rule provides [originRect], searches ONLY within a local ±[LOCAL_SEARCH_MARGIN_PX]
 *   zone around its original capture region directly on the native bitmap patch (30x faster and
 *   prevents false clicks elsewhere in menus).
 * - When [originRect] is null (legacy rules), falls back to a 0.25x full-screen coarse pass
 *   followed by 1:1 native patch verification around top candidates.
 */
class TemplateMatcher {

    private val cache = ConcurrentHashMap<String, CachedTemplate>()

    /**
     * Reusable coarse screen buffer built lazily per frame only when a legacy rule lacks originRect.
     */
    class CoarseScreenFrame(
        val width: Int,
        val height: Int,
        val pixels: IntArray,
        val scaleX: Float,
        val scaleY: Float,
    )

    fun createCoarseFrame(screenBitmap: Bitmap): CoarseScreenFrame? {
        if (screenBitmap.isRecycled || screenBitmap.width < 16 || screenBitmap.height < 16) {
            return null
        }
        val coarseW = (screenBitmap.width * COARSE_SCALE).toInt().coerceAtLeast(16)
        val coarseH = (screenBitmap.height * COARSE_SCALE).toInt().coerceAtLeast(16)
        val scaled = Bitmap.createScaledBitmap(screenBitmap, coarseW, coarseH, true)
        return try {
            val pixels = IntArray(coarseW * coarseH)
            scaled.getPixels(pixels, 0, coarseW, 0, 0, coarseW, coarseH)
            CoarseScreenFrame(
                width = coarseW,
                height = coarseH,
                pixels = pixels,
                scaleX = screenBitmap.width.toFloat() / coarseW.toFloat(),
                scaleY = screenBitmap.height.toFloat() / coarseH.toFloat(),
            )
        } finally {
            if (scaled !== screenBitmap && !scaled.isRecycled) {
                scaled.recycle()
            }
        }
    }

    /**
     * Matches [templatePath] inside [screenBitmap]. If [originRect] is provided, searches strictly
     * within ±[LOCAL_SEARCH_MARGIN_PX] around [originRect] without invoking [coarseFrameProvider].
     */
    fun findMatch(
        screenBitmap: Bitmap,
        coarseFrameProvider: () -> CoarseScreenFrame?,
        templatePath: String,
        threshold: Float,
        originRect: RectF? = null,
        ignoredBitmapBounds: PixelBounds? = null,
    ): TemplateMatchResult? {
        if (screenBitmap.isRecycled) return null
        val template = loadTemplate(templatePath) ?: return null
        if (
            template.nativeWidth > screenBitmap.width ||
                template.nativeHeight > screenBitmap.height
        ) {
            return null
        }

        if (originRect != null) {
            val localBounds =
                computeLocalSearchBounds(
                    originRect = originRect,
                    screenWidth = screenBitmap.width,
                    screenHeight = screenBitmap.height,
                    templateWidth = template.nativeWidth,
                    templateHeight = template.nativeHeight,
                    marginPx = LOCAL_SEARCH_MARGIN_PX,
                )
            return searchLocalRoi(
                screenBitmap = screenBitmap,
                template = template,
                searchBounds = localBounds,
                threshold = threshold,
                ignoredBitmapBounds = ignoredBitmapBounds,
            )
        }

        val coarseFrame = coarseFrameProvider() ?: return null
        if (
            template.coarseWidth > coarseFrame.width ||
                template.coarseHeight > coarseFrame.height
        ) {
            return null
        }

        val coarseThreshold = (threshold - COARSE_MARGIN).coerceAtLeast(0.40f)
        val topCandidates =
            findTopCoarseCandidates(
                coarseFrame = coarseFrame,
                template = template,
                minSimilarity = coarseThreshold,
                ignoredBitmapBounds = ignoredBitmapBounds,
            )
        if (topCandidates.isEmpty()) return null

        var bestMatch: TemplateMatchResult? = null
        for ((candX, candY) in topCandidates) {
            val refined =
                refineOnNativeBitmap(
                    screenBitmap = screenBitmap,
                    template = template,
                    approxX = candX,
                    approxY = candY,
                    threshold = threshold,
                    ignoredBitmapBounds = ignoredBitmapBounds,
                )
            if (refined != null && (bestMatch == null || refined.similarity > bestMatch.similarity)) {
                bestMatch = refined
            }
        }
        return bestMatch
    }

    /**
     * Legacy overload performing full-screen coarse-to-fine search using an existing [coarseFrame].
     */
    fun findMatch(
        screenBitmap: Bitmap,
        coarseFrame: CoarseScreenFrame,
        templatePath: String,
        threshold: Float,
        ignoredBitmapBounds: PixelBounds? = null,
    ): TemplateMatchResult? =
        findMatch(
            screenBitmap = screenBitmap,
            coarseFrameProvider = { coarseFrame },
            templatePath = templatePath,
            threshold = threshold,
            originRect = null,
            ignoredBitmapBounds = ignoredBitmapBounds,
        )

    fun clearCache() {
        cache.clear()
    }

    /**
     * Ultra-fast two-stage native search confined exclusively to [searchBounds] (±150 px around the
     * template's original capture coordinates). Copies only the compact ROI patch once from
     * [screenBitmap], scans with stride [LOCAL_COARSE_STEP_PX], then refines top candidates ±4 px
     * inside the same pixel buffer.
     */
    private fun searchLocalRoi(
        screenBitmap: Bitmap,
        template: CachedTemplate,
        searchBounds: PixelBounds,
        threshold: Float,
        ignoredBitmapBounds: PixelBounds?,
    ): TemplateMatchResult? {
        val patchX = searchBounds.left.coerceIn(0, (screenBitmap.width - 1).coerceAtLeast(0))
        val patchY = searchBounds.top.coerceIn(0, (screenBitmap.height - 1).coerceAtLeast(0))
        val patchRight = searchBounds.right.coerceIn(patchX, screenBitmap.width)
        val patchBottom = searchBounds.bottom.coerceIn(patchY, screenBitmap.height)
        val patchW = patchRight - patchX
        val patchH = patchBottom - patchY
        if (patchW < template.nativeWidth || patchH < template.nativeHeight) {
            return null
        }

        val patchPixels = IntArray(patchW * patchH)
        screenBitmap.getPixels(patchPixels, 0, patchW, patchX, patchY, patchW, patchH)

        val maxLocalX = patchW - template.nativeWidth
        val maxLocalY = patchH - template.nativeHeight
        val samples = template.fineSamples

        // Pass 1: Stride-4 coarse scan inside the compact ROI patch.
        val coarseThreshold = (threshold - COARSE_MARGIN).coerceAtLeast(0.42f)
        val coarseMaxMismatches = ((1f - coarseThreshold) * samples.size).toInt()
        val topCandidates = ArrayList<Triple<Int, Int, Float>>(TOP_CANDIDATES_LIMIT + 1)

        var localY = 0
        while (localY <= maxLocalY) {
            var localX = 0
            while (localX <= maxLocalX) {
                val score =
                    evaluateSamples(
                        pixels = patchPixels,
                        stride = patchW,
                        originX = localX,
                        originY = localY,
                        samples = samples,
                        maxAllowedMismatches = coarseMaxMismatches,
                    )
                if (score >= coarseThreshold) {
                    val absCenterX = patchX + localX + template.nativeWidth * 0.5f
                    val absCenterY = patchY + localY + template.nativeHeight * 0.5f
                    if (
                        ignoredBitmapBounds == null ||
                            !ignoredBitmapBounds.contains(absCenterX, absCenterY)
                    ) {
                        insertCandidate(topCandidates, localX, localY, score)
                    }
                }
                localX += LOCAL_COARSE_STEP_PX
            }
            localY += LOCAL_COARSE_STEP_PX
        }

        if (topCandidates.isEmpty()) return null

        // Pass 2: 1-px/2-px fine refinement around each top candidate within the same buffer.
        val fineMaxMismatches = ((1f - threshold) * samples.size).toInt()
        var bestScore = threshold - 0.0001f
        var bestAbsX = -1
        var bestAbsY = -1

        for ((candLocalX, candLocalY, _) in topCandidates) {
            val minRefineX = (candLocalX - LOCAL_FINE_RADIUS_PX).coerceAtLeast(0)
            val maxRefineX = (candLocalX + LOCAL_FINE_RADIUS_PX).coerceAtMost(maxLocalX)
            val minRefineY = (candLocalY - LOCAL_FINE_RADIUS_PX).coerceAtLeast(0)
            val maxRefineY = (candLocalY + LOCAL_FINE_RADIUS_PX).coerceAtMost(maxLocalY)

            var ry = minRefineY
            while (ry <= maxRefineY) {
                var rx = minRefineX
                while (rx <= maxRefineX) {
                    val score =
                        evaluateSamples(
                            pixels = patchPixels,
                            stride = patchW,
                            originX = rx,
                            originY = ry,
                            samples = samples,
                            maxAllowedMismatches = fineMaxMismatches,
                        )
                    if (score > bestScore) {
                        val absX = patchX + rx
                        val absY = patchY + ry
                        val centerX = absX + template.nativeWidth * 0.5f
                        val centerY = absY + template.nativeHeight * 0.5f
                        if (
                            ignoredBitmapBounds == null ||
                                !ignoredBitmapBounds.contains(centerX, centerY)
                        ) {
                            bestScore = score
                            bestAbsX = absX
                            bestAbsY = absY
                        }
                    }
                    rx += LOCAL_FINE_STEP_PX
                }
                ry += LOCAL_FINE_STEP_PX
            }
        }

        return if (bestAbsX >= 0 && bestScore >= threshold) {
            TemplateMatchResult(
                centerX = bestAbsX + template.nativeWidth * 0.5f,
                centerY = bestAbsY + template.nativeHeight * 0.5f,
                similarity = bestScore,
            )
        } else {
            null
        }
    }

    private fun loadTemplate(path: String): CachedTemplate? {
        val file = File(path)
        if (!file.exists() || !file.isFile) {
            cache.remove(path)
            return null
        }
        val modified = file.lastModified()
        cache[path]?.let { existing ->
            if (existing.lastModified == modified) return existing
        }

        val nativeBmp = BitmapFactory.decodeFile(path) ?: return null
        return try {
            val nativeW = nativeBmp.width
            val nativeH = nativeBmp.height
            if (nativeW < 8 || nativeH < 8) return null

            val coarseW = (nativeW * COARSE_SCALE).toInt().coerceAtLeast(4)
            val coarseH = (nativeH * COARSE_SCALE).toInt().coerceAtLeast(4)
            val coarseBmp = Bitmap.createScaledBitmap(nativeBmp, coarseW, coarseH, true)
            val coarseSamples =
                try {
                    val coarsePixels = IntArray(coarseW * coarseH)
                    coarseBmp.getPixels(coarsePixels, 0, coarseW, 0, 0, coarseW, coarseH)
                    buildSampleGrid(coarsePixels, coarseW, coarseH, maxSamples = MAX_COARSE_SAMPLES)
                } finally {
                    if (coarseBmp !== nativeBmp && !coarseBmp.isRecycled) {
                        coarseBmp.recycle()
                    }
                }

            val nativePixels = IntArray(nativeW * nativeH)
            nativeBmp.getPixels(nativePixels, 0, nativeW, 0, 0, nativeW, nativeH)
            val fineSamples =
                buildSampleGrid(nativePixels, nativeW, nativeH, maxSamples = MAX_FINE_SAMPLES)

            if (coarseSamples.isEmpty() || fineSamples.isEmpty()) return null

            CachedTemplate(
                filePath = path,
                lastModified = modified,
                nativeWidth = nativeW,
                nativeHeight = nativeH,
                coarseWidth = coarseW,
                coarseHeight = coarseH,
                coarseSamples = coarseSamples,
                fineSamples = fineSamples,
            ).also { cache[path] = it }
        } finally {
            if (!nativeBmp.isRecycled) {
                nativeBmp.recycle()
            }
        }
    }

    private fun findTopCoarseCandidates(
        coarseFrame: CoarseScreenFrame,
        template: CachedTemplate,
        minSimilarity: Float,
        ignoredBitmapBounds: PixelBounds?,
    ): List<Pair<Int, Int>> {
        val maxX = coarseFrame.width - template.coarseWidth
        val maxY = coarseFrame.height - template.coarseHeight
        if (maxX < 0 || maxY < 0) return emptyList()

        val samples = template.coarseSamples
        val maxAllowedMismatches = ((1f - minSimilarity) * samples.size).toInt()
        val bestScores = ArrayList<Triple<Int, Int, Float>>(TOP_CANDIDATES_LIMIT + 1)

        var y = 0
        while (y <= maxY) {
            var x = 0
            while (x <= maxX) {
                val similarity =
                    evaluateSamples(
                        pixels = coarseFrame.pixels,
                        stride = coarseFrame.width,
                        originX = x,
                        originY = y,
                        samples = samples,
                        maxAllowedMismatches = maxAllowedMismatches,
                    )
                if (similarity >= minSimilarity) {
                    val nativeX = (x * coarseFrame.scaleX).toInt()
                    val nativeY = (y * coarseFrame.scaleY).toInt()
                    val centerX = nativeX + template.nativeWidth * 0.5f
                    val centerY = nativeY + template.nativeHeight * 0.5f
                    if (ignoredBitmapBounds == null || !ignoredBitmapBounds.contains(centerX, centerY)) {
                        insertCandidate(bestScores, nativeX, nativeY, similarity)
                    }
                }
                x += COARSE_STEP_PX
            }
            y += COARSE_STEP_PX
        }

        return bestScores.map { it.first to it.second }
    }

    private fun insertCandidate(
        list: MutableList<Triple<Int, Int, Float>>,
        nativeX: Int,
        nativeY: Int,
        score: Float,
    ) {
        val nearbyIndex =
            list.indexOfFirst { (ox, oy, _) -> abs(ox - nativeX) < 16 && abs(oy - nativeY) < 16 }
        if (nearbyIndex >= 0) {
            if (score > list[nearbyIndex].third) {
                list[nearbyIndex] = Triple(nativeX, nativeY, score)
                list.sortByDescending { it.third }
            }
            return
        }
        list.add(Triple(nativeX, nativeY, score))
        list.sortByDescending { it.third }
        if (list.size > TOP_CANDIDATES_LIMIT) {
            list.removeAt(list.lastIndex)
        }
    }

    private fun refineOnNativeBitmap(
        screenBitmap: Bitmap,
        template: CachedTemplate,
        approxX: Int,
        approxY: Int,
        threshold: Float,
        ignoredBitmapBounds: PixelBounds?,
    ): TemplateMatchResult? {
        val searchMinX = (approxX - FINE_WINDOW_RADIUS_PX).coerceAtLeast(0)
        val searchMinY = (approxY - FINE_WINDOW_RADIUS_PX).coerceAtLeast(0)
        val searchMaxX =
            (approxX + FINE_WINDOW_RADIUS_PX).coerceAtMost(screenBitmap.width - template.nativeWidth)
        val searchMaxY =
            (approxY + FINE_WINDOW_RADIUS_PX).coerceAtMost(screenBitmap.height - template.nativeHeight)
        if (searchMaxX < searchMinX || searchMaxY < searchMinY) return null

        val patchW = (searchMaxX - searchMinX) + template.nativeWidth
        val patchH = (searchMaxY - searchMinY) + template.nativeHeight
        if (patchW <= 0 || patchH <= 0) return null

        val patchPixels = IntArray(patchW * patchH)
        screenBitmap.getPixels(patchPixels, 0, patchW, searchMinX, searchMinY, patchW, patchH)

        val samples = template.fineSamples
        val maxAllowedMismatches = ((1f - threshold) * samples.size).toInt()
        var bestScore = threshold - 0.0001f
        var bestX = -1
        var bestY = -1

        var localY = 0
        val maxLocalY = searchMaxY - searchMinY
        val maxLocalX = searchMaxX - searchMinX
        while (localY <= maxLocalY) {
            var localX = 0
            while (localX <= maxLocalX) {
                val score =
                    evaluateSamples(
                        pixels = patchPixels,
                        stride = patchW,
                        originX = localX,
                        originY = localY,
                        samples = samples,
                        maxAllowedMismatches = maxAllowedMismatches,
                    )
                if (score > bestScore) {
                    val absX = searchMinX + localX
                    val absY = searchMinY + localY
                    val centerX = absX + template.nativeWidth * 0.5f
                    val centerY = absY + template.nativeHeight * 0.5f
                    if (ignoredBitmapBounds == null || !ignoredBitmapBounds.contains(centerX, centerY)) {
                        bestScore = score
                        bestX = absX
                        bestY = absY
                    }
                }
                localX += FINE_STEP_PX
            }
            localY += FINE_STEP_PX
        }

        return if (bestX >= 0 && bestScore >= threshold) {
            TemplateMatchResult(
                centerX = bestX + template.nativeWidth * 0.5f,
                centerY = bestY + template.nativeHeight * 0.5f,
                similarity = bestScore,
            )
        } else {
            null
        }
    }

    companion object {
        private const val COARSE_SCALE = 0.25f
        private const val COARSE_STEP_PX = 2
        private const val COARSE_MARGIN = 0.08f
        private const val FINE_WINDOW_RADIUS_PX = 8
        private const val FINE_STEP_PX = 2
        private const val LOCAL_COARSE_STEP_PX = 4
        private const val LOCAL_FINE_RADIUS_PX = 4
        private const val LOCAL_FINE_STEP_PX = 1
        private const val TOP_CANDIDATES_LIMIT = 3
        private const val MAX_COARSE_SAMPLES = 64
        private const val MAX_FINE_SAMPLES = 120
        const val LOCAL_SEARCH_MARGIN_PX = 150
        const val RGB_CHANNEL_TOLERANCE = 30

        /**
         * Computes the clamped pixel ROI around a normalized [originRect] expanded by ±[marginPx]
         * on all four sides, guaranteed to be at least [templateWidth] x [templateHeight] when the
         * screen fits the template.
         */
        fun computeLocalSearchBounds(
            originRect: RectF,
            screenWidth: Int,
            screenHeight: Int,
            templateWidth: Int,
            templateHeight: Int,
            marginPx: Int = LOCAL_SEARCH_MARGIN_PX,
        ): PixelBounds {
            val safeW = screenWidth.coerceAtLeast(1)
            val safeH = screenHeight.coerceAtLeast(1)
            val origLeft = (originRect.left.coerceIn(0f, 1f) * safeW).roundToInt()
            val origTop = (originRect.top.coerceIn(0f, 1f) * safeH).roundToInt()
            val origRight = (originRect.right.coerceIn(0f, 1f) * safeW).roundToInt()
            val origBottom = (originRect.bottom.coerceIn(0f, 1f) * safeH).roundToInt()

            var left = (origLeft - marginPx).coerceIn(0, safeW)
            var top = (origTop - marginPx).coerceIn(0, safeH)
            var right = (origRight + marginPx).coerceIn(left, safeW)
            var bottom = (origBottom + marginPx).coerceIn(top, safeH)

            if (right - left < templateWidth && templateWidth <= safeW) {
                right = (left + templateWidth).coerceAtMost(safeW)
                left = (right - templateWidth).coerceAtLeast(0)
            }
            if (bottom - top < templateHeight && templateHeight <= safeH) {
                bottom = (top + templateHeight).coerceAtMost(safeH)
                top = (bottom - templateHeight).coerceAtLeast(0)
            }

            return PixelBounds(left = left, top = top, right = right, bottom = bottom)
        }

        private fun buildSampleGrid(
            pixels: IntArray,
            width: Int,
            height: Int,
            maxSamples: Int,
        ): List<SamplePoint> {
            val insetX = (width * 0.1f).toInt().coerceAtMost((width - 2) / 2).coerceAtLeast(0)
            val insetY = (height * 0.1f).toInt().coerceAtMost((height - 2) / 2).coerceAtLeast(0)
            val innerW = (width - insetX * 2).coerceAtLeast(1)
            val innerH = (height - insetY * 2).coerceAtLeast(1)

            val area = innerW * innerH
            val stride =
                if (area <= maxSamples) {
                    1
                } else {
                    kotlin.math.ceil(kotlin.math.sqrt(area.toDouble() / maxSamples.toDouble()))
                        .toInt()
                        .coerceAtLeast(1)
                }

            val samples = ArrayList<SamplePoint>(maxSamples)
            var y = insetY
            while (y < height - insetY) {
                var x = insetX
                while (x < width - insetX) {
                    val color = pixels[y * width + x]
                    samples.add(
                        SamplePoint(
                            dx = x,
                            dy = y,
                            r = (color ushr 16) and 0xFF,
                            g = (color ushr 8) and 0xFF,
                            b = color and 0xFF,
                        )
                    )
                    x += stride
                }
                y += stride
            }
            return samples
        }

        /**
         * Evaluates pixel similarity by counting sampled pixels whose R, G, and B channels
         * each stay within [RGB_CHANNEL_TOLERANCE] (<= 30) of the template pixel.
         */
        private fun evaluateSamples(
            pixels: IntArray,
            stride: Int,
            originX: Int,
            originY: Int,
            samples: List<SamplePoint>,
            maxAllowedMismatches: Int,
        ): Float {
            var matched = 0
            var mismatched = 0
            for (i in samples.indices) {
                val sample = samples[i]
                val pixel = pixels[(originY + sample.dy) * stride + (originX + sample.dx)]
                val r = (pixel ushr 16) and 0xFF
                val g = (pixel ushr 8) and 0xFF
                val b = pixel and 0xFF
                if (
                    abs(r - sample.r) <= RGB_CHANNEL_TOLERANCE &&
                        abs(g - sample.g) <= RGB_CHANNEL_TOLERANCE &&
                        abs(b - sample.b) <= RGB_CHANNEL_TOLERANCE
                ) {
                    matched++
                } else {
                    mismatched++
                    if (mismatched > maxAllowedMismatches) {
                        return 0f
                    }
                }
            }
            return (matched.toFloat() / samples.size.toFloat()).coerceIn(0f, 1f)
        }

        /**
         * Pure-Kotlin pixel-buffer matcher used for deterministic JVM unit tests.
         * When [searchBounds] is provided, restricts matching strictly to that ROI.
         */
        fun matchInPixelBuffer(
            screenPixels: IntArray,
            screenWidth: Int,
            screenHeight: Int,
            templatePixels: IntArray,
            templateWidth: Int,
            templateHeight: Int,
            stepPx: Int = 4,
            threshold: Float = ClickRule.DEFAULT_MATCH_THRESHOLD,
            ignoredBounds: PixelBounds? = null,
            searchBounds: PixelBounds? = null,
        ): TemplateMatchResult? {
            if (templateWidth > screenWidth || templateHeight > screenHeight) return null
            val samples = buildSampleGrid(templatePixels, templateWidth, templateHeight, MAX_FINE_SAMPLES)
            if (samples.isEmpty()) return null

            val maxAllowedMismatches = ((1f - threshold) * samples.size).toInt()
            val fullMaxX = screenWidth - templateWidth
            val fullMaxY = screenHeight - templateHeight

            val startX = searchBounds?.left?.coerceIn(0, fullMaxX) ?: 0
            val startY = searchBounds?.top?.coerceIn(0, fullMaxY) ?: 0
            val maxX =
                if (searchBounds != null) {
                    (searchBounds.right - templateWidth).coerceAtMost(fullMaxX)
                } else {
                    fullMaxX
                }
            val maxY =
                if (searchBounds != null) {
                    (searchBounds.bottom - templateHeight).coerceAtMost(fullMaxY)
                } else {
                    fullMaxY
                }
            if (maxX < startX || maxY < startY) return null

            val safeStep = stepPx.coerceAtLeast(1)

            var bestScore = threshold - 0.0001f
            var bestX = -1
            var bestY = -1

            var y = startY
            while (y <= maxY) {
                var x = startX
                while (x <= maxX) {
                    val score =
                        evaluateSamples(
                            pixels = screenPixels,
                            stride = screenWidth,
                            originX = x,
                            originY = y,
                            samples = samples,
                            maxAllowedMismatches = maxAllowedMismatches,
                        )
                    if (score > bestScore) {
                        val centerX = x + templateWidth * 0.5f
                        val centerY = y + templateHeight * 0.5f
                        if (ignoredBounds == null || !ignoredBounds.contains(centerX, centerY)) {
                            bestScore = score
                            bestX = x
                            bestY = y
                        }
                    }
                    x += safeStep
                }
                y += safeStep
            }

            return if (bestX >= 0 && bestScore >= threshold) {
                TemplateMatchResult(
                    centerX = bestX + templateWidth * 0.5f,
                    centerY = bestY + templateHeight * 0.5f,
                    similarity = bestScore,
                )
            } else {
                null
            }
        }
    }
}

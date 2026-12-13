package com.example.vision

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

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
 * Pure-Kotlin coarse-to-fine RGB template matcher (no OpenCV/NDK required).
 * Uses a 0.25x downscaled pass followed by a 1:1 native patch verification around top candidates
 * to keep per-frame CPU time low and avoid large full-screen IntArray allocations.
 */
class TemplateMatcher {

    private val cache = ConcurrentHashMap<String, CachedTemplate>()

    /**
     * Reusable coarse screen buffer built once per frame across all template rules.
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

    fun findMatch(
        screenBitmap: Bitmap,
        coarseFrame: CoarseScreenFrame,
        templatePath: String,
        threshold: Float,
        ignoredBitmapBounds: PixelBounds? = null,
    ): TemplateMatchResult? {
        val template = loadTemplate(templatePath) ?: return null
        if (
            template.nativeWidth > screenBitmap.width ||
                template.nativeHeight > screenBitmap.height ||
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

    fun clearCache() {
        cache.clear()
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
        private const val TOP_CANDIDATES_LIMIT = 3
        private const val MAX_COARSE_SAMPLES = 64
        private const val MAX_FINE_SAMPLES = 120
        const val RGB_CHANNEL_TOLERANCE = 22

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
         * each stay within [RGB_CHANNEL_TOLERANCE] (<= 22) of the template pixel.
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
         */
        fun matchInPixelBuffer(
            screenPixels: IntArray,
            screenWidth: Int,
            screenHeight: Int,
            templatePixels: IntArray,
            templateWidth: Int,
            templateHeight: Int,
            stepPx: Int = 4,
            threshold: Float = 0.82f,
            ignoredBounds: PixelBounds? = null,
        ): TemplateMatchResult? {
            if (templateWidth > screenWidth || templateHeight > screenHeight) return null
            val samples = buildSampleGrid(templatePixels, templateWidth, templateHeight, MAX_FINE_SAMPLES)
            if (samples.isEmpty()) return null

            val maxAllowedMismatches = ((1f - threshold) * samples.size).toInt()
            val maxX = screenWidth - templateWidth
            val maxY = screenHeight - templateHeight
            val safeStep = stepPx.coerceAtLeast(1)

            var bestScore = threshold - 0.0001f
            var bestX = -1
            var bestY = -1

            var y = 0
            while (y <= maxY) {
                var x = 0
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

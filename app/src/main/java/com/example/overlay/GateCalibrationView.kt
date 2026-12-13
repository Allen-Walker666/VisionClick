package com.example.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View
import com.example.R
import com.example.vision.GateConfig
import kotlin.math.hypot

/**
 * Full-screen interactive Canvas overlay displaying two simultaneous translucent, draggable, and
 * resizable frames ("Левые врата" and "Правые врата") so the user can align dual-gate detection
 * directly over the live game.
 */
class GateCalibrationView(
    context: Context,
    initialLeftNormalized: RectF,
    initialRightNormalized: RectF,
) : View(context) {

    private enum class GateTarget {
        NONE,
        LEFT,
        RIGHT,
    }

    private enum class DragMode {
        NONE,
        MOVE,
        RESIZE_TOP_LEFT,
        RESIZE_TOP_RIGHT,
        RESIZE_BOTTOM_LEFT,
        RESIZE_BOTTOM_RIGHT,
    }

    private val density = context.resources.displayMetrics.density
    private val minWidthPx = 56f * density
    private val minHeightPx = 56f * density
    private val cornerHitRadiusPx = 28f * density
    private val handleArmPx = 18f * density
    private val labelPaddingH = 10f * density
    private val labelPaddingV = 5f * density

    private val initialLeftRel =
        GateConfig.sanitizeNormalizedRect(initialLeftNormalized, GateConfig.defaultLeftGateRect())
    private val initialRightRel =
        GateConfig.sanitizeNormalizedRect(initialRightNormalized, GateConfig.defaultRightGateRect())

    private val leftRect = RectF()
    private val rightRect = RectF()
    private var initializedBounds = false

    private var activeTarget = GateTarget.NONE
    private var lastSelectedTarget = GateTarget.RIGHT
    private var dragMode = DragMode.NONE
    private var lastTouchX = 0f
    private var lastTouchY = 0f

    private val leftLabel = context.getString(R.string.gate_calibration_left_label)
    private val rightLabel = context.getString(R.string.gate_calibration_right_label)

    private val scrimPaint =
        Paint().apply {
            color = Color.parseColor("#59080E16")
            style = Paint.Style.FILL
        }

    private val leftFillPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#3318FFFF")
            style = Paint.Style.FILL
        }

    private val leftBorderPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#18FFFF")
            style = Paint.Style.STROKE
            strokeWidth = 2.5f * density
        }

    private val leftHandlePaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#00E676")
            style = Paint.Style.STROKE
            strokeWidth = 4f * density
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }

    private val rightFillPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#33FFB74D")
            style = Paint.Style.FILL
        }

    private val rightBorderPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#FFB74D")
            style = Paint.Style.STROKE
            strokeWidth = 2.5f * density
        }

    private val rightHandlePaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#FFD54F")
            style = Paint.Style.STROKE
            strokeWidth = 4f * density
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }

    private val starBandLinePaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#AAFFD54F")
            style = Paint.Style.STROKE
            strokeWidth = 1.5f * density
            pathEffect = DashPathEffect(floatArrayOf(6f * density, 5f * density), 0f)
        }

    private val centerDotPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#EBF3FF")
            style = Paint.Style.FILL
        }

    private val labelBgPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#E60D1520")
            style = Paint.Style.FILL
        }

    private val labelTextPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 12f * density
            typeface = Typeface.DEFAULT_BOLD
        }

    private val starHintPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#CCFFD54F")
            textSize = 10f * density
            typeface = Typeface.DEFAULT_BOLD
        }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        if (!initializedBounds) {
            leftRect.set(
                initialLeftRel.left * w,
                initialLeftRel.top * h,
                initialLeftRel.right * w,
                initialLeftRel.bottom * h,
            )
            rightRect.set(
                initialRightRel.left * w,
                initialRightRel.top * h,
                initialRightRel.right * w,
                initialRightRel.bottom * h,
            )
            clampRectToBounds(leftRect)
            clampRectToBounds(rightRect)
            initializedBounds = true
        } else {
            clampRectToBounds(leftRect)
            clampRectToBounds(rightRect)
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!initializedBounds) return

        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), scrimPaint)

        // Draw inactive frame first, active/last-touched frame on top for crisp overlap feedback.
        if (lastSelectedTarget == GateTarget.LEFT) {
            drawGateFrame(
                canvas = canvas,
                rect = rightRect,
                label = rightLabel,
                fillPaint = rightFillPaint,
                borderPaint = rightBorderPaint,
                handlePaint = rightHandlePaint,
                labelAccentColor = Color.parseColor("#FFB74D"),
            )
            drawGateFrame(
                canvas = canvas,
                rect = leftRect,
                label = leftLabel,
                fillPaint = leftFillPaint,
                borderPaint = leftBorderPaint,
                handlePaint = leftHandlePaint,
                labelAccentColor = Color.parseColor("#18FFFF"),
            )
        } else {
            drawGateFrame(
                canvas = canvas,
                rect = leftRect,
                label = leftLabel,
                fillPaint = leftFillPaint,
                borderPaint = leftBorderPaint,
                handlePaint = leftHandlePaint,
                labelAccentColor = Color.parseColor("#18FFFF"),
            )
            drawGateFrame(
                canvas = canvas,
                rect = rightRect,
                label = rightLabel,
                fillPaint = rightFillPaint,
                borderPaint = rightBorderPaint,
                handlePaint = rightHandlePaint,
                labelAccentColor = Color.parseColor("#FFB74D"),
            )
        }
    }

    private fun drawGateFrame(
        canvas: Canvas,
        rect: RectF,
        label: String,
        fillPaint: Paint,
        borderPaint: Paint,
        handlePaint: Paint,
        labelAccentColor: Int,
    ) {
        val cornerRadius = 10f * density
        canvas.drawRoundRect(rect, cornerRadius, cornerRadius, fillPaint)
        canvas.drawRoundRect(rect, cornerRadius, cornerRadius, borderPaint)

        // Subtle dashed horizontal indicator showing top-third star tie-breaker band.
        val starBandY = rect.top + rect.height() * com.example.vision.GateDetector.TOP_STAR_BAND_FRACTION
        canvas.drawLine(rect.left + 6f * density, starBandY, rect.right - 6f * density, starBandY, starBandLinePaint)
        canvas.drawText("★ 1/3", rect.left + 8f * density, starBandY - 4f * density, starHintPaint)

        // Center click target dot.
        canvas.drawCircle(rect.centerX(), rect.centerY(), 4f * density, centerDotPaint)

        // Corner L-shaped resize handles.
        drawCornerHandle(canvas, rect, rect.left, rect.top, +1f, +1f, handlePaint)
        drawCornerHandle(canvas, rect, rect.right, rect.top, -1f, +1f, handlePaint)
        drawCornerHandle(canvas, rect, rect.left, rect.bottom, +1f, -1f, handlePaint)
        drawCornerHandle(canvas, rect, rect.right, rect.bottom, -1f, -1f, handlePaint)

        // Pill title above the frame (or inside top if near top edge).
        labelTextPaint.color = labelAccentColor
        val textW = labelTextPaint.measureText(label)
        val textH = labelTextPaint.textSize
        val pillW = textW + labelPaddingH * 2f
        val pillH = textH + labelPaddingV * 2f
        val vw = width.toFloat()
        val pillLeft =
            (rect.centerX() - pillW * 0.5f)
                .coerceIn(8f * density, (vw - pillW - 8f * density).coerceAtLeast(8f * density))
        val pillTop =
            if (rect.top > pillH + 10f * density) {
                rect.top - pillH - 8f * density
            } else {
                rect.top + 8f * density
            }
        val pillRect = RectF(pillLeft, pillTop, pillLeft + pillW, pillTop + pillH)
        canvas.drawRoundRect(pillRect, 9f * density, 9f * density, labelBgPaint)
        canvas.drawText(
            label,
            pillLeft + labelPaddingH,
            pillTop + labelPaddingV + textH * 0.85f,
            labelTextPaint,
        )
    }

    private fun drawCornerHandle(
        canvas: Canvas,
        rect: RectF,
        cornerX: Float,
        cornerY: Float,
        dirX: Float,
        dirY: Float,
        paint: Paint,
    ) {
        val armX = handleArmPx.coerceAtMost(rect.width() * 0.35f)
        val armY = handleArmPx.coerceAtMost(rect.height() * 0.35f)
        canvas.drawLine(cornerX, cornerY, cornerX + dirX * armX, cornerY, paint)
        canvas.drawLine(cornerX, cornerY, cornerX, cornerY + dirY * armY, paint)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val x = event.x
        val y = event.y
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val (target, mode) = resolveTouchTargetAndMode(x, y)
                activeTarget = target
                dragMode = mode
                if (target != GateTarget.NONE) {
                    lastSelectedTarget = target
                    invalidate()
                }
                lastTouchX = x
                lastTouchY = y
                return target != GateTarget.NONE
            }
            MotionEvent.ACTION_MOVE -> {
                if (activeTarget == GateTarget.NONE || dragMode == DragMode.NONE) return false
                val dx = x - lastTouchX
                val dy = y - lastTouchY
                val rect = if (activeTarget == GateTarget.LEFT) leftRect else rightRect
                applyDrag(rect, dragMode, dx, dy)
                lastTouchX = x
                lastTouchY = y
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                activeTarget = GateTarget.NONE
                dragMode = DragMode.NONE
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun resolveTouchTargetAndMode(x: Float, y: Float): Pair<GateTarget, DragMode> {
        val checkOrder =
            if (lastSelectedTarget == GateTarget.LEFT) {
                listOf(GateTarget.LEFT to leftRect, GateTarget.RIGHT to rightRect)
            } else {
                listOf(GateTarget.RIGHT to rightRect, GateTarget.LEFT to leftRect)
            }

        // First prioritize corner resize handles on either frame.
        for ((target, rect) in checkOrder) {
            val cornerMode = resolveCornerMode(rect, x, y)
            if (cornerMode != DragMode.NONE) {
                return target to cornerMode
            }
        }

        // Next check interior drag move.
        for ((target, rect) in checkOrder) {
            if (rect.contains(x, y)) {
                return target to DragMode.MOVE
            }
        }

        return GateTarget.NONE to DragMode.NONE
    }

    private fun resolveCornerMode(rect: RectF, x: Float, y: Float): DragMode {
        return when {
            hypot(x - rect.left, y - rect.top) <= cornerHitRadiusPx -> DragMode.RESIZE_TOP_LEFT
            hypot(x - rect.right, y - rect.top) <= cornerHitRadiusPx -> DragMode.RESIZE_TOP_RIGHT
            hypot(x - rect.left, y - rect.bottom) <= cornerHitRadiusPx ->
                DragMode.RESIZE_BOTTOM_LEFT
            hypot(x - rect.right, y - rect.bottom) <= cornerHitRadiusPx ->
                DragMode.RESIZE_BOTTOM_RIGHT
            else -> DragMode.NONE
        }
    }

    private fun applyDrag(rect: RectF, mode: DragMode, dx: Float, dy: Float) {
        val vw = width.toFloat().coerceAtLeast(minWidthPx)
        val vh = height.toFloat().coerceAtLeast(minHeightPx)
        when (mode) {
            DragMode.MOVE -> {
                val rectW = rect.width()
                val rectH = rect.height()
                val newLeft = (rect.left + dx).coerceIn(0f, vw - rectW)
                val newTop = (rect.top + dy).coerceIn(0f, vh - rectH)
                rect.set(newLeft, newTop, newLeft + rectW, newTop + rectH)
            }
            DragMode.RESIZE_TOP_LEFT -> {
                rect.left = (rect.left + dx).coerceIn(0f, rect.right - minWidthPx)
                rect.top = (rect.top + dy).coerceIn(0f, rect.bottom - minHeightPx)
            }
            DragMode.RESIZE_TOP_RIGHT -> {
                rect.right = (rect.right + dx).coerceIn(rect.left + minWidthPx, vw)
                rect.top = (rect.top + dy).coerceIn(0f, rect.bottom - minHeightPx)
            }
            DragMode.RESIZE_BOTTOM_LEFT -> {
                rect.left = (rect.left + dx).coerceIn(0f, rect.right - minWidthPx)
                rect.bottom = (rect.bottom + dy).coerceIn(rect.top + minHeightPx, vh)
            }
            DragMode.RESIZE_BOTTOM_RIGHT -> {
                rect.right = (rect.right + dx).coerceIn(rect.left + minWidthPx, vw)
                rect.bottom = (rect.bottom + dy).coerceIn(rect.top + minHeightPx, vh)
            }
            DragMode.NONE -> Unit
        }
    }

    private fun clampRectToBounds(rect: RectF) {
        val vw = width.toFloat().coerceAtLeast(minWidthPx)
        val vh = height.toFloat().coerceAtLeast(minHeightPx)
        val rectW = rect.width().coerceIn(minWidthPx, vw)
        val rectH = rect.height().coerceIn(minHeightPx, vh)
        val left = rect.left.coerceIn(0f, vw - rectW)
        val top = rect.top.coerceIn(0f, vh - rectH)
        rect.set(left, top, left + rectW, top + rectH)
    }

    /**
     * Converts both calibrated frames into normalized (0.0f..1.0f) screen coordinates.
     */
    fun getNormalizedGateRects(screenWidth: Int, screenHeight: Int): Pair<RectF, RectF> {
        val safeW = screenWidth.coerceAtLeast(1).toFloat()
        val safeH = screenHeight.coerceAtLeast(1).toFloat()
        val loc = IntArray(2)
        getLocationOnScreen(loc)
        val offsetX = loc[0].toFloat()
        val offsetY = loc[1].toFloat()

        fun toNormalized(rect: RectF, fallback: RectF): RectF {
            val normalized =
                RectF(
                    (rect.left + offsetX) / safeW,
                    (rect.top + offsetY) / safeH,
                    (rect.right + offsetX) / safeW,
                    (rect.bottom + offsetY) / safeH,
                )
            return GateConfig.sanitizeNormalizedRect(normalized, fallback)
        }

        return toNormalized(leftRect, GateConfig.defaultLeftGateRect()) to
            toNormalized(rightRect, GateConfig.defaultRightGateRect())
    }
}

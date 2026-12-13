package com.example.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Full-screen interactive Canvas view allowing the user to drag and resize a selection frame
 * directly over a running game to capture a PNG button template.
 */
class RegionSelectorView(context: Context) : View(context) {

    private enum class DragMode {
        NONE,
        MOVE,
        RESIZE_TOP_LEFT,
        RESIZE_TOP_RIGHT,
        RESIZE_BOTTOM_LEFT,
        RESIZE_BOTTOM_RIGHT,
    }

    private val density = context.resources.displayMetrics.density
    private val minWidthPx = 42f * density
    private val minHeightPx = 32f * density
    private val cornerHitRadiusPx = 30f * density
    private val handleArmPx = 18f * density
    private val labelPaddingH = 8f * density
    private val labelPaddingV = 4f * density

    private val selectionRect = RectF()
    private var initializedBounds = false
    private var dragMode = DragMode.NONE
    private var lastTouchX = 0f
    private var lastTouchY = 0f

    private val scrimPaint =
        Paint().apply {
            color = Color.parseColor("#94080E16")
            style = Paint.Style.FILL
        }

    private val borderPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#18FFFF")
            style = Paint.Style.STROKE
            strokeWidth = 2f * density
        }

    private val cornerHandlePaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#00E676")
            style = Paint.Style.STROKE
            strokeWidth = 4f * density
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }

    private val crosshairPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#6618FFFF")
            style = Paint.Style.STROKE
            strokeWidth = 1f * density
            pathEffect = DashPathEffect(floatArrayOf(6f * density, 6f * density), 0f)
        }

    private val labelBgPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#DD0D1520")
            style = Paint.Style.FILL
        }

    private val labelTextPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#00E676")
            textSize = 11f * density
            typeface = Typeface.MONOSPACE
        }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (!initializedBounds && w > 0 && h > 0) {
            val defaultW = (w * 0.44f).coerceIn(minWidthPx, 240f * density)
            val defaultH = (h * 0.11f).coerceIn(minHeightPx, 96f * density)
            val cx = w * 0.5f
            val cy = h * 0.5f
            selectionRect.set(
                cx - defaultW * 0.5f,
                cy - defaultH * 0.5f,
                cx + defaultW * 0.5f,
                cy + defaultH * 0.5f,
            )
            initializedBounds = true
        } else if (w > 0 && h > 0) {
            clampSelectionToBounds()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!initializedBounds) return

        val vw = width.toFloat()
        val vh = height.toFloat()

        // Draw 4 surrounding scrim panels so the cutout remains 100% transparent & hardware-accelerated.
        canvas.drawRect(0f, 0f, vw, selectionRect.top, scrimPaint)
        canvas.drawRect(0f, selectionRect.bottom, vw, vh, scrimPaint)
        canvas.drawRect(0f, selectionRect.top, selectionRect.left, selectionRect.bottom, scrimPaint)
        canvas.drawRect(selectionRect.right, selectionRect.top, vw, selectionRect.bottom, scrimPaint)

        // Subtle center guide crosshair inside the selection box.
        val cx = selectionRect.centerX()
        val cy = selectionRect.centerY()
        canvas.drawLine(selectionRect.left, cy, selectionRect.right, cy, crosshairPaint)
        canvas.drawLine(cx, selectionRect.top, cx, selectionRect.bottom, crosshairPaint)

        // Selection outline.
        canvas.drawRect(selectionRect, borderPaint)

        // L-shaped corner handles.
        drawCornerHandle(canvas, selectionRect.left, selectionRect.top, +1f, +1f)
        drawCornerHandle(canvas, selectionRect.right, selectionRect.top, -1f, +1f)
        drawCornerHandle(canvas, selectionRect.left, selectionRect.bottom, +1f, -1f)
        drawCornerHandle(canvas, selectionRect.right, selectionRect.bottom, -1f, -1f)

        // Dimension pill directly above (or below if near top edge) the selection rectangle.
        val dimText = "${selectionRect.width().roundToInt()}×${selectionRect.height().roundToInt()} px"
        val textW = labelTextPaint.measureText(dimText)
        val textH = labelTextPaint.textSize
        val pillW = textW + labelPaddingH * 2f
        val pillH = textH + labelPaddingV * 2f
        val pillLeft = (cx - pillW * 0.5f).coerceIn(8f * density, (vw - pillW - 8f * density).coerceAtLeast(8f * density))
        val pillTop =
            if (selectionRect.top > pillH + 14f * density) {
                selectionRect.top - pillH - 8f * density
            } else {
                (selectionRect.bottom + 8f * density).coerceAtMost(vh - pillH - 8f * density)
            }
        val pillRect = RectF(pillLeft, pillTop, pillLeft + pillW, pillTop + pillH)
        canvas.drawRoundRect(pillRect, 8f * density, 8f * density, labelBgPaint)
        canvas.drawText(
            dimText,
            pillLeft + labelPaddingH,
            pillTop + labelPaddingV + textH * 0.85f,
            labelTextPaint,
        )
    }

    private fun drawCornerHandle(
        canvas: Canvas,
        cornerX: Float,
        cornerY: Float,
        dirX: Float,
        dirY: Float,
    ) {
        val armX = handleArmPx.coerceAtMost(selectionRect.width() * 0.4f)
        val armY = handleArmPx.coerceAtMost(selectionRect.height() * 0.4f)
        canvas.drawLine(cornerX, cornerY, cornerX + dirX * armX, cornerY, cornerHandlePaint)
        canvas.drawLine(cornerX, cornerY, cornerX, cornerY + dirY * armY, cornerHandlePaint)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val x = event.x
        val y = event.y
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragMode = resolveDragMode(x, y)
                lastTouchX = x
                lastTouchY = y
                return dragMode != DragMode.NONE
            }
            MotionEvent.ACTION_MOVE -> {
                if (dragMode == DragMode.NONE) return false
                val dx = x - lastTouchX
                val dy = y - lastTouchY
                applyDrag(dx, dy)
                lastTouchX = x
                lastTouchY = y
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragMode = DragMode.NONE
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun resolveDragMode(x: Float, y: Float): DragMode {
        return when {
            hypot(x - selectionRect.left, y - selectionRect.top) <= cornerHitRadiusPx ->
                DragMode.RESIZE_TOP_LEFT
            hypot(x - selectionRect.right, y - selectionRect.top) <= cornerHitRadiusPx ->
                DragMode.RESIZE_TOP_RIGHT
            hypot(x - selectionRect.left, y - selectionRect.bottom) <= cornerHitRadiusPx ->
                DragMode.RESIZE_BOTTOM_LEFT
            hypot(x - selectionRect.right, y - selectionRect.bottom) <= cornerHitRadiusPx ->
                DragMode.RESIZE_BOTTOM_RIGHT
            selectionRect.contains(x, y) -> DragMode.MOVE
            else -> DragMode.NONE
        }
    }

    private fun applyDrag(dx: Float, dy: Float) {
        val vw = width.toFloat().coerceAtLeast(minWidthPx)
        val vh = height.toFloat().coerceAtLeast(minHeightPx)
        when (dragMode) {
            DragMode.MOVE -> {
                val rectW = selectionRect.width()
                val rectH = selectionRect.height()
                val newLeft = (selectionRect.left + dx).coerceIn(0f, vw - rectW)
                val newTop = (selectionRect.top + dy).coerceIn(0f, vh - rectH)
                selectionRect.set(newLeft, newTop, newLeft + rectW, newTop + rectH)
            }
            DragMode.RESIZE_TOP_LEFT -> {
                selectionRect.left =
                    (selectionRect.left + dx).coerceIn(0f, selectionRect.right - minWidthPx)
                selectionRect.top =
                    (selectionRect.top + dy).coerceIn(0f, selectionRect.bottom - minHeightPx)
            }
            DragMode.RESIZE_TOP_RIGHT -> {
                selectionRect.right =
                    (selectionRect.right + dx).coerceIn(selectionRect.left + minWidthPx, vw)
                selectionRect.top =
                    (selectionRect.top + dy).coerceIn(0f, selectionRect.bottom - minHeightPx)
            }
            DragMode.RESIZE_BOTTOM_LEFT -> {
                selectionRect.left =
                    (selectionRect.left + dx).coerceIn(0f, selectionRect.right - minWidthPx)
                selectionRect.bottom =
                    (selectionRect.bottom + dy).coerceIn(selectionRect.top + minHeightPx, vh)
            }
            DragMode.RESIZE_BOTTOM_RIGHT -> {
                selectionRect.right =
                    (selectionRect.right + dx).coerceIn(selectionRect.left + minWidthPx, vw)
                selectionRect.bottom =
                    (selectionRect.bottom + dy).coerceIn(selectionRect.top + minHeightPx, vh)
            }
            DragMode.NONE -> Unit
        }
    }

    private fun clampSelectionToBounds() {
        val vw = width.toFloat().coerceAtLeast(minWidthPx)
        val vh = height.toFloat().coerceAtLeast(minHeightPx)
        val rectW = selectionRect.width().coerceIn(minWidthPx, vw)
        val rectH = selectionRect.height().coerceIn(minHeightPx, vh)
        val left = selectionRect.left.coerceIn(0f, vw - rectW)
        val top = selectionRect.top.coerceIn(0f, vh - rectH)
        selectionRect.set(left, top, left + rectW, top + rectH)
    }

    /**
     * Returns a defensive copy of the green selection rectangle in this view's local coordinates.
     */
    fun getLocalSelectionRect(): RectF = RectF(selectionRect)

    /**
     * Returns the selected frame converted into absolute screen pixel coordinates matching
     * the 1:1 native MediaProjection capture.
     */
    fun getSelectedScreenRect(): Rect {
        val loc = IntArray(2)
        getLocationOnScreen(loc)
        val offsetX = loc[0]
        val offsetY = loc[1]
        return Rect(
            (selectionRect.left + offsetX).roundToInt().coerceAtLeast(0),
            (selectionRect.top + offsetY).roundToInt().coerceAtLeast(0),
            (selectionRect.right + offsetX).roundToInt().coerceAtLeast(1),
            (selectionRect.bottom + offsetY).roundToInt().coerceAtLeast(1),
        )
    }
}

package com.example.overlay

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.provider.Settings
import android.text.TextUtils
import android.util.DisplayMetrics
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.example.R
import com.example.service.MonitorState
import com.example.service.MonitorStatusInfo
import com.example.vision.DetectedScreenText
import com.example.vision.GateConfig
import com.example.vlm.LogEntry
import com.example.vlm.VlmLogLevel
import com.example.vlm.VlmLogger
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Manages the floating control bar and interactive "Crosshair" (Прицел) word picker
 * drawn over other applications via [WindowManager] with [WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY].
 *
 * Built completely programmatically without XML layouts.
 */
class OverlayManager(
    private val context: Context,
    private val stateFlow: StateFlow<MonitorState>,
    private val statusInfoFlow: StateFlow<MonitorStatusInfo>,
    private val isPausedFlow: StateFlow<Boolean>,
    private val onTogglePause: () -> Unit,
    private val onRequestCrosshairScan: () -> Unit,
    private val onWordSelected: (DetectedScreenText) -> Unit,
    private val onRegionSelected: (Rect) -> Unit,
    private val getGateConfig: () -> GateConfig,
    private val onGateZonesSaved: (leftRect: RectF, rightRect: RectF) -> Unit,
    private val onCloseService: () -> Unit,
) {
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var stateObserverJob: Job? = null
    private var panelView: View? = null
    private var expandedBarView: View? = null
    private var collapsedBubbleView: FrameLayout? = null
    private var collapsedDotView: View? = null
    private var panelParams: WindowManager.LayoutParams? = null
    private var isCollapsed: Boolean = false

    private var statusDotView: View? = null
    private var statusTextView: TextView? = null
    private var startPauseButton: TextView? = null
    private var crosshairButton: TextView? = null

    private var pickerView: View? = null
    private var regionSelectorView: View? = null
    private var gateCalibrationView: View? = null
    private var logViewerView: View? = null
    private var logObserverJob: Job? = null
    private var logErrorsOnly: Boolean = false
    private var isCrosshairScanning: Boolean = false

    val isShowing: Boolean
        get() = panelView != null

    val isPickerVisible: Boolean
        get() = pickerView != null

    val isInteractiveOverlayOpen: Boolean
        get() =
            pickerView != null ||
                regionSelectorView != null ||
                gateCalibrationView != null ||
                logViewerView != null

    /**
     * Attaches the compact draggable floating control bar if overlay permission is granted.
     */
    @SuppressLint("ClickableViewAccessibility")
    fun show() {
        if (panelView != null) return
        if (!Settings.canDrawOverlays(context)) {
            Log.w(TAG, "Cannot attach floating overlay: SYSTEM_ALERT_WINDOW not granted")
            return
        }

        val container = FrameLayout(context)

        val expandedBar =
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(8), dp(6), dp(8), dp(6))
                background =
                    GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = dp(24).toFloat()
                        setColor(Color.parseColor("#E60D1520"))
                        setStroke(dp(1), Color.parseColor("#5500E676"))
                    }
                elevation = dp(10).toFloat()
            }

        val dot =
            View(context).apply {
                layoutParams =
                    LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(5) }
                background = circleDrawable(Color.parseColor("#00E676"))
            }
        statusDotView = dot

        val statusLabel =
            TextView(context).apply {
                text = context.getString(R.string.overlay_status_searching)
                setTextColor(Color.parseColor("#EBF3FF"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 1
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
                maxWidth = dp(122)
                setPadding(dp(4), dp(3), dp(4), dp(3))
                background =
                    GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = dp(8).toFloat()
                        setColor(Color.parseColor("#182538"))
                    }
                contentDescription = context.getString(R.string.overlay_log_title)
                setOnClickListener { showVlmLogViewer() }
            }
        statusTextView = statusLabel

        val pauseBtn =
            createActionChip(
                label = context.getString(R.string.overlay_btn_pause),
                bgColor = Color.parseColor("#1D2C40"),
                textColor = Color.parseColor("#00E676"),
                horizontalPaddingDp = 6,
            ) {
                onTogglePause()
            }
        startPauseButton = pauseBtn

        val logBtn =
            createActionChip(
                label = context.getString(R.string.overlay_btn_log),
                bgColor = Color.parseColor("#242042"),
                textColor = Color.parseColor("#C7B8FF"),
                horizontalPaddingDp = 6,
            ) {
                showVlmLogViewer()
            }

        val aimBtn =
            createActionChip(
                label = context.getString(R.string.overlay_btn_crosshair),
                bgColor = Color.parseColor("#113742"),
                textColor = Color.parseColor("#18FFFF"),
                horizontalPaddingDp = 6,
            ) {
                if (!isCrosshairScanning) {
                    setCrosshairScanning(true)
                    setTemporarilyHidden(true)
                    onRequestCrosshairScan()
                }
            }
        crosshairButton = aimBtn

        val gatesBtn =
            createActionChip(
                label = context.getString(R.string.overlay_btn_gates),
                bgColor = Color.parseColor("#3B280D"),
                textColor = Color.parseColor("#FFB74D"),
                horizontalPaddingDp = 6,
            ) {
                showGateCalibrationOverlay()
            }

        val collapseBtn =
            createActionChip(
                label = context.getString(R.string.overlay_btn_collapse_symbol),
                bgColor = Color.parseColor("#1C2A3B"),
                textColor = Color.parseColor("#B5CBE6"),
                horizontalPaddingDp = 7,
            ) {
                setCollapsed(true)
            }.apply {
                contentDescription = context.getString(R.string.overlay_btn_collapse)
            }

        val closeBtn =
            createActionChip(
                label = context.getString(R.string.overlay_btn_close_symbol),
                bgColor = Color.parseColor("#421722"),
                textColor = Color.parseColor("#FF7A8A"),
                horizontalPaddingDp = 7,
            ) {
                dismissVlmLogViewer()
                dismissCrosshairPicker()
                dismissRegionSelectorOverlay(restorePanel = false)
                dismissGateCalibrationOverlay(restorePanel = false)
                onCloseService()
            }.apply {
                contentDescription = context.getString(R.string.overlay_btn_close)
            }

        expandedBar.addView(dot)
        expandedBar.addView(statusLabel)
        expandedBar.addView(pauseBtn)
        expandedBar.addView(logBtn)
        expandedBar.addView(aimBtn)
        expandedBar.addView(gatesBtn)
        expandedBar.addView(collapseBtn)
        expandedBar.addView(closeBtn)

        val bubbleSize = dp(44)
        val bubbleDot =
            View(context).apply {
                layoutParams =
                    FrameLayout.LayoutParams(dp(10), dp(10), Gravity.TOP or Gravity.END).apply {
                        topMargin = dp(6)
                        marginEnd = dp(6)
                    }
                background = circleDrawable(Color.parseColor("#00E676"))
            }
        collapsedDotView = bubbleDot

        val bubbleGlyph =
            TextView(context).apply {
                text = "V"
                setTextColor(Color.parseColor("#EBF3FF"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                layoutParams =
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT,
                    )
            }

        val collapsedBubble =
            FrameLayout(context).apply {
                layoutParams = FrameLayout.LayoutParams(bubbleSize, bubbleSize)
                background =
                    GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(Color.parseColor("#E60D1520"))
                        setStroke(dp(2), Color.parseColor("#AA00E676"))
                    }
                elevation = dp(10).toFloat()
                contentDescription = context.getString(R.string.overlay_btn_expand)
                visibility = View.GONE
                addView(bubbleGlyph)
                addView(bubbleDot)
            }

        container.addView(expandedBar)
        container.addView(collapsedBubble)

        val params =
            WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = dp(14)
                y = dp(110)
            }

        attachDragBehavior(target = expandedBar, windowRoot = container, params = params)
        attachDragBehavior(
            target = collapsedBubble,
            windowRoot = container,
            params = params,
            onTap = { setCollapsed(false) },
        )

        try {
            windowManager.addView(container, params)
            panelView = container
            expandedBarView = expandedBar
            collapsedBubbleView = collapsedBubble
            panelParams = params
            isCollapsed = false
            observeServiceState()
        } catch (ex: Exception) {
            Log.e(TAG, "Failed to attach floating overlay panel", ex)
        }
    }

    /**
     * Collapses the floating bar into a compact 44dp circular icon (or expands it back),
     * preventing the panel from blocking bottom game buttons such as "Продолжить" or "Повтор".
     */
    fun setCollapsed(collapsed: Boolean) {
        if (isCollapsed == collapsed) return
        isCollapsed = collapsed
        expandedBarView?.visibility = if (collapsed) View.GONE else View.VISIBLE
        collapsedBubbleView?.visibility = if (collapsed) View.VISIBLE else View.GONE

        val root = panelView ?: return
        val params = panelParams ?: return
        runCatching { windowManager.updateViewLayout(root, params) }
        if (!collapsed) {
            root.post { clampPanelWithinScreen() }
        }
    }

    private fun clampPanelWithinScreen() {
        val root = panelView ?: return
        val params = panelParams ?: return
        val (screenW, screenH) = resolveScreenSize()
        val maxX = (screenW - root.width).coerceAtLeast(0)
        val maxY = (screenH - root.height).coerceAtLeast(0)
        val clampedX = params.x.coerceIn(0, maxX)
        val clampedY = params.y.coerceIn(0, maxY)
        if (clampedX != params.x || clampedY != params.y) {
            params.x = clampedX
            params.y = clampedY
            runCatching { windowManager.updateViewLayout(root, params) }
        }
    }

    /**
     * Temporarily hides or restores the overlay views without detaching them from [WindowManager],
     * preventing the floating bar or region selector from leaking into captured game frames or clicks.
     */
    fun setTemporarilyHidden(hidden: Boolean) {
        val targetVisibility = if (hidden) View.INVISIBLE else View.VISIBLE
        panelView?.visibility = targetVisibility
        if (hidden) {
            pickerView?.visibility = View.INVISIBLE
            regionSelectorView?.visibility = View.INVISIBLE
            gateCalibrationView?.visibility = View.INVISIBLE
            logViewerView?.visibility = View.INVISIBLE
        }
    }

    /**
     * Returns the current screen-space rectangle of the floating control panel,
     * or null if the panel is hidden or not attached.
     */
    fun getOverlayScreenBounds(includeHidden: Boolean = false): Rect? {
        val view = panelView ?: return null
        if ((!includeHidden && view.visibility != View.VISIBLE) || view.width <= 0 || view.height <= 0) {
            return null
        }
        val location = IntArray(2)
        view.getLocationOnScreen(location)
        val left = location[0]
        val top = location[1]
        return Rect(left, top, left + view.width, top + view.height)
    }

    fun setCrosshairScanning(scanning: Boolean) {
        isCrosshairScanning = scanning
        crosshairButton?.text =
            if (scanning) {
                context.getString(R.string.overlay_btn_crosshair_busy)
            } else {
                context.getString(R.string.overlay_btn_crosshair)
            }
    }

    /**
     * Displays an interactive translucent picker over the game listing every text/button
     * detected by ML Kit so the user can save a rule in 1 tap.
     */
    fun showCrosshairPicker(detectedTexts: List<DetectedScreenText>) {
        setCrosshairScanning(false)
        dismissCrosshairPicker()
        if (!Settings.canDrawOverlays(context)) return

        val (screenW, screenH) = resolveScreenSize()
        val cardWidth = (screenW * 0.88f).toInt().coerceIn(dp(260), dp(420))
        val maxListHeight = (screenH * 0.48f).toInt().coerceAtLeast(dp(180))

        val card =
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(16), dp(16), dp(14))
                background =
                    GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = dp(22).toFloat()
                        setColor(Color.parseColor("#F20D1520"))
                        setStroke(dp(1), Color.parseColor("#6618FFFF"))
                    }
                elevation = dp(14).toFloat()
            }

        val title =
            TextView(context).apply {
                text = context.getString(R.string.crosshair_picker_title)
                setTextColor(Color.parseColor("#EBF3FF"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                typeface = Typeface.DEFAULT_BOLD
            }

        val subtitle =
            TextView(context).apply {
                text =
                    if (detectedTexts.isEmpty()) {
                        context.getString(R.string.crosshair_picker_empty)
                    } else {
                        context.getString(R.string.crosshair_picker_subtitle, detectedTexts.size)
                    }
                setTextColor(Color.parseColor("#8DA2BC"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(0, dp(4), 0, dp(12))
            }

        card.addView(title)
        card.addView(subtitle)

        val selectRegionBtn =
            TextView(context).apply {
                text = context.getString(R.string.crosshair_select_region_btn)
                setTextColor(Color.parseColor("#032111"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                minHeight = dp(40)
                setPadding(dp(14), dp(9), dp(14), dp(9))
                background =
                    GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = dp(12).toFloat()
                        setColor(Color.parseColor("#00E676"))
                    }
                layoutParams =
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        bottomMargin = dp(12)
                    }
                setOnClickListener {
                    dismissCrosshairPicker()
                    showRegionSelectorOverlay()
                }
            }
        card.addView(selectRegionBtn)

        if (detectedTexts.isNotEmpty()) {
            val listContainer =
                LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                }

            detectedTexts.forEachIndexed { index, item ->
                val row =
                    LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(12), dp(10), dp(12), dp(10))
                        background =
                            GradientDrawable().apply {
                                shape = GradientDrawable.RECTANGLE
                                cornerRadius = dp(12).toFloat()
                                setColor(Color.parseColor("#162233"))
                                setStroke(dp(1), Color.parseColor("#2B3F59"))
                            }
                        layoutParams =
                            LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT,
                            ).apply {
                                if (index > 0) topMargin = dp(8)
                            }
                        setOnClickListener {
                            dismissCrosshairPicker()
                            onWordSelected(item)
                        }
                    }

                val wordText =
                    TextView(context).apply {
                        text = item.text
                        setTextColor(Color.parseColor("#EBF3FF"))
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                        typeface = Typeface.DEFAULT_BOLD
                        maxLines = 2
                        ellipsize = TextUtils.TruncateAt.END
                        layoutParams =
                            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    }

                val addBadge =
                    TextView(context).apply {
                        text = context.getString(R.string.crosshair_picker_add_badge)
                        setTextColor(Color.parseColor("#032111"))
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                        typeface = Typeface.DEFAULT_BOLD
                        setPadding(dp(10), dp(5), dp(10), dp(5))
                        background =
                            GradientDrawable().apply {
                                shape = GradientDrawable.RECTANGLE
                                cornerRadius = dp(999).toFloat()
                                setColor(Color.parseColor("#00E676"))
                            }
                        layoutParams =
                            LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.WRAP_CONTENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT,
                            ).apply {
                                marginStart = dp(10)
                            }
                    }

                row.addView(wordText)
                row.addView(addBadge)
                listContainer.addView(row)
            }

            val scrollView =
                ScrollView(context).apply {
                    isVerticalScrollBarEnabled = true
                    layoutParams =
                        LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            maxListHeight,
                        )
                    addView(listContainer)
                }
            card.addView(scrollView)
        }

        val footer =
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
                setPadding(0, dp(14), 0, 0)
            }

        val rescanBtn =
            createActionChip(
                label = context.getString(R.string.crosshair_picker_rescan),
                bgColor = Color.parseColor("#113742"),
                textColor = Color.parseColor("#18FFFF"),
                horizontalPaddingDp = 14,
            ) {
                dismissCrosshairPicker()
                setCrosshairScanning(true)
                setTemporarilyHidden(true)
                onRequestCrosshairScan()
            }

        val cancelBtn =
            createActionChip(
                label = context.getString(R.string.action_cancel),
                bgColor = Color.parseColor("#233348"),
                textColor = Color.parseColor("#EBF3FF"),
                horizontalPaddingDp = 14,
            ) {
                dismissCrosshairPicker()
            }

        footer.addView(rescanBtn)
        footer.addView(cancelBtn)
        card.addView(footer)

        val params =
            WindowManager.LayoutParams(
                cardWidth,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.CENTER
            }

        try {
            windowManager.addView(card, params)
            pickerView = card
        } catch (ex: Exception) {
            Log.e(TAG, "Failed to display Crosshair picker overlay", ex)
        }
    }

    fun dismissCrosshairPicker() {
        pickerView?.let { view ->
            runCatching { windowManager.removeView(view) }
        }
        pickerView = null
    }

    /**
     * Displays a full-screen translucent region selector with a draggable and resizable box
     * so the user can capture any game button or icon as a PNG template.
     */
    fun showRegionSelectorOverlay() {
        dismissCrosshairPicker()
        dismissRegionSelectorOverlay(restorePanel = false)
        if (!Settings.canDrawOverlays(context)) return

        setTemporarilyHidden(true)

        val selectorView = RegionSelectorView(context)
        val root =
            FrameLayout(context).apply {
                addView(
                    selectorView,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT,
                    ),
                )
            }

        val hintBanner =
            TextView(context).apply {
                text = context.getString(R.string.region_selector_hint)
                setTextColor(Color.parseColor("#EBF3FF"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setPadding(dp(14), dp(8), dp(14), dp(8))
                background =
                    GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = dp(16).toFloat()
                        setColor(Color.parseColor("#E60D1520"))
                        setStroke(dp(1), Color.parseColor("#5518FFFF"))
                    }
            }
        root.addView(
            hintBanner,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL,
            ).apply {
                topMargin = dp(44)
                marginStart = dp(16)
                marginEnd = dp(16)
            },
        )

        val controlsBar =
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background =
                    GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = dp(24).toFloat()
                        setColor(Color.parseColor("#EE0D1520"))
                        setStroke(dp(1), Color.parseColor("#6600E676"))
                    }
                elevation = dp(12).toFloat()
            }

        val cancelBtn =
            createActionChip(
                label = context.getString(R.string.action_cancel),
                bgColor = Color.parseColor("#233348"),
                textColor = Color.parseColor("#EBF3FF"),
                horizontalPaddingDp = 14,
            ) {
                dismissRegionSelectorOverlay(restorePanel = true)
            }.apply {
                (layoutParams as LinearLayout.LayoutParams).marginStart = 0
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                minHeight = dp(38)
            }

        val saveBtn =
            createActionChip(
                label = context.getString(R.string.region_selector_save),
                bgColor = Color.parseColor("#00E676"),
                textColor = Color.parseColor("#032111"),
                horizontalPaddingDp = 16,
            ) {
                val location = IntArray(2)
                root.getLocationOnScreen(location)
                val localRect = selectorView.getLocalSelectionRect()
                val rect =
                    Rect(
                        (localRect.left + location[0]).roundToInt().coerceAtLeast(0),
                        (localRect.top + location[1]).roundToInt().coerceAtLeast(0),
                        (localRect.right + location[0]).roundToInt().coerceAtLeast(1),
                        (localRect.bottom + location[1]).roundToInt().coerceAtLeast(1),
                    )
                // Hide both the floating bar and the selection overlay BEFORE the 120ms capture delay.
                setTemporarilyHidden(true)
                onRegionSelected(rect)
            }.apply {
                (layoutParams as LinearLayout.LayoutParams).marginStart = dp(10)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                minHeight = dp(38)
            }

        controlsBar.addView(cancelBtn)
        controlsBar.addView(saveBtn)

        root.addView(
            controlsBar,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
            ).apply {
                bottomMargin = dp(44)
            },
        )

        val params =
            WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT,
            ).apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }

        try {
            windowManager.addView(root, params)
            regionSelectorView = root
        } catch (ex: Exception) {
            Log.e(TAG, "Failed to display region selector overlay", ex)
            setTemporarilyHidden(false)
        }
    }

    fun dismissRegionSelectorOverlay(restorePanel: Boolean = true) {
        regionSelectorView?.let { view ->
            runCatching { windowManager.removeView(view) }
        }
        regionSelectorView = null
        if (restorePanel) {
            setTemporarilyHidden(false)
        }
    }

    /**
     * Displays two simultaneous translucent draggable & resizable frames ("Левые врата" and
     * "Правые врата") with a "Сохранить зоны" action bar so the user can align dual-gate
     * color & star detection directly over the live game.
     */
    fun showGateCalibrationOverlay() {
        dismissCrosshairPicker()
        dismissRegionSelectorOverlay(restorePanel = false)
        dismissGateCalibrationOverlay(restorePanel = false)
        if (!Settings.canDrawOverlays(context)) return

        setTemporarilyHidden(true)

        val currentConfig = getGateConfig().sanitized()
        val calibrationView =
            GateCalibrationView(
                context = context,
                initialLeftNormalized = currentConfig.leftGateRect,
                initialRightNormalized = currentConfig.rightGateRect,
            )
        val root =
            FrameLayout(context).apply {
                addView(
                    calibrationView,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT,
                    ),
                )
            }

        val hintBanner =
            TextView(context).apply {
                text = context.getString(R.string.gate_calibration_hint)
                setTextColor(Color.parseColor("#EBF3FF"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setPadding(dp(14), dp(8), dp(14), dp(8))
                background =
                    GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = dp(16).toFloat()
                        setColor(Color.parseColor("#E60D1520"))
                        setStroke(dp(1), Color.parseColor("#66FFB74D"))
                    }
            }
        root.addView(
            hintBanner,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL,
            ).apply {
                topMargin = dp(44)
                marginStart = dp(16)
                marginEnd = dp(16)
            },
        )

        val controlsBar =
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background =
                    GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = dp(24).toFloat()
                        setColor(Color.parseColor("#EE0D1520"))
                        setStroke(dp(1), Color.parseColor("#6600E676"))
                    }
                elevation = dp(12).toFloat()
            }

        val cancelBtn =
            createActionChip(
                label = context.getString(R.string.action_cancel),
                bgColor = Color.parseColor("#233348"),
                textColor = Color.parseColor("#EBF3FF"),
                horizontalPaddingDp = 14,
            ) {
                dismissGateCalibrationOverlay(restorePanel = true)
            }.apply {
                (layoutParams as LinearLayout.LayoutParams).marginStart = 0
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                minHeight = dp(38)
            }

        val saveBtn =
            createActionChip(
                label = context.getString(R.string.gate_calibration_save),
                bgColor = Color.parseColor("#00E676"),
                textColor = Color.parseColor("#032111"),
                horizontalPaddingDp = 16,
            ) {
                val (screenW, screenH) = resolveScreenSize()
                val (leftNorm, rightNorm) =
                    calibrationView.getNormalizedGateRects(screenW, screenH)
                onGateZonesSaved(leftNorm, rightNorm)
                dismissGateCalibrationOverlay(restorePanel = true)
            }.apply {
                (layoutParams as LinearLayout.LayoutParams).marginStart = dp(10)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                minHeight = dp(38)
            }

        controlsBar.addView(cancelBtn)
        controlsBar.addView(saveBtn)

        root.addView(
            controlsBar,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
            ).apply {
                bottomMargin = dp(44)
            },
        )

        val params =
            WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT,
            ).apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }

        try {
            windowManager.addView(root, params)
            gateCalibrationView = root
        } catch (ex: Exception) {
            Log.e(TAG, "Failed to display gate calibration overlay", ex)
            setTemporarilyHidden(false)
        }
    }

    fun dismissGateCalibrationOverlay(restorePanel: Boolean = true) {
        gateCalibrationView?.let { view ->
            runCatching { windowManager.removeView(view) }
        }
        gateCalibrationView = null
        if (restorePanel) {
            setTemporarilyHidden(false)
        }
    }

    /**
     * Opens a translucent overlay popup displaying the latest 30 VLM diagnostic log lines
     * with red error / yellow warning highlights, an "Errors only" filter toggle,
     * and Clipboard copy + Close actions.
     */
    fun showVlmLogViewer() {
        dismissVlmLogViewer()
        if (!Settings.canDrawOverlays(context)) return

        val (screenW, screenH) = resolveScreenSize()
        val cardWidth = (screenW * 0.92f).toInt().coerceIn(dp(280), dp(460))
        val maxListHeight = (screenH * 0.50f).toInt().coerceAtLeast(dp(200))

        val card =
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(14), dp(14), dp(12))
                background =
                    GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = dp(20).toFloat()
                        setColor(Color.parseColor("#F00B121D"))
                        setStroke(dp(1), Color.parseColor("#66C7B8FF"))
                    }
                elevation = dp(14).toFloat()
            }

        val headerRow =
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams =
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        bottomMargin = dp(10)
                    }
            }

        val titleView =
            TextView(context).apply {
                text = context.getString(R.string.overlay_log_title)
                setTextColor(Color.parseColor("#EBF3FF"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                typeface = Typeface.DEFAULT_BOLD
                layoutParams =
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }

        val listContainer =
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
            }

        fun renderEntries(entries: List<LogEntry>) {
            listContainer.removeAllViews()
            val filtered =
                if (logErrorsOnly) {
                    entries.filter { it.level == VlmLogLevel.ERROR }
                } else {
                    entries
                }
            val recent = filtered.takeLast(30).asReversed()
            if (recent.isEmpty()) {
                listContainer.addView(
                    TextView(context).apply {
                        text = context.getString(R.string.overlay_log_empty)
                        setTextColor(Color.parseColor("#8DA2BC"))
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                        setPadding(dp(4), dp(12), dp(4), dp(12))
                    }
                )
                return
            }
            recent.forEach { entry ->
                val colorHex =
                    when (entry.level) {
                        VlmLogLevel.ERROR -> "#FF5C72"
                        VlmLogLevel.WARN -> "#FFB74D"
                        VlmLogLevel.DECISION -> "#00E676"
                        VlmLogLevel.NET -> "#18FFFF"
                        VlmLogLevel.INFO -> "#B8C7DC"
                    }
                listContainer.addView(
                    TextView(context).apply {
                        text = entry.formatLine()
                        setTextColor(Color.parseColor(colorHex))
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                        typeface = Typeface.MONOSPACE
                        setPadding(dp(6), dp(4), dp(6), dp(4))
                        background =
                            GradientDrawable().apply {
                                shape = GradientDrawable.RECTANGLE
                                cornerRadius = dp(6).toFloat()
                                setColor(
                                    if (entry.level == VlmLogLevel.ERROR) {
                                        Color.parseColor("#2A1219")
                                    } else {
                                        Color.parseColor("#131E2E")
                                    }
                                )
                            }
                        layoutParams =
                            LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT,
                            ).apply {
                                bottomMargin = dp(4)
                            }
                    }
                )
            }
        }

        val filterChip =
            TextView(context).apply {
                text = context.getString(R.string.overlay_log_errors_only)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(10), dp(6), dp(10), dp(6))
                fun updateChipStyle() {
                    if (logErrorsOnly) {
                        setTextColor(Color.parseColor("#FFFFFF"))
                        background =
                            GradientDrawable().apply {
                                shape = GradientDrawable.RECTANGLE
                                cornerRadius = dp(10).toFloat()
                                setColor(Color.parseColor("#B3263E"))
                            }
                    } else {
                        setTextColor(Color.parseColor("#B5CBE6"))
                        background =
                            GradientDrawable().apply {
                                shape = GradientDrawable.RECTANGLE
                                cornerRadius = dp(10).toFloat()
                                setColor(Color.parseColor("#1C2A3B"))
                            }
                    }
                }
                updateChipStyle()
                setOnClickListener {
                    logErrorsOnly = !logErrorsOnly
                    updateChipStyle()
                    renderEntries(VlmLogger.logs.value)
                }
            }

        headerRow.addView(titleView)
        headerRow.addView(filterChip)
        card.addView(headerRow)

        val scrollView =
            ScrollView(context).apply {
                layoutParams =
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        maxListHeight,
                    ).apply {
                        bottomMargin = dp(10)
                    }
                addView(listContainer)
            }
        card.addView(scrollView)

        val footerRow =
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
                layoutParams =
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    )
            }

        val copyBtn =
            TextView(context).apply {
                text = context.getString(R.string.overlay_log_copy)
                setTextColor(Color.parseColor("#032111"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                minHeight = dp(38)
                setPadding(dp(14), dp(8), dp(14), dp(8))
                background =
                    GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = dp(10).toFloat()
                        setColor(Color.parseColor("#00E676"))
                    }
                layoutParams =
                    LinearLayout.LayoutParams(
                        0,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        1f,
                    ).apply {
                        marginEnd = dp(8)
                    }
                setOnClickListener {
                    val textToCopy = VlmLogger.exportAsText()
                    val clipboard =
                        context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(ClipData.newPlainText("VisionClick VLM Log", textToCopy))
                    Toast.makeText(
                        context,
                        context.getString(R.string.toast_log_copied),
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }

        val closeBtn =
            TextView(context).apply {
                text = context.getString(R.string.overlay_log_close)
                setTextColor(Color.parseColor("#EBF3FF"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                minHeight = dp(38)
                setPadding(dp(14), dp(8), dp(14), dp(8))
                background =
                    GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = dp(10).toFloat()
                        setColor(Color.parseColor("#2A3B52"))
                    }
                layoutParams =
                    LinearLayout.LayoutParams(
                        0,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        1f,
                    )
                setOnClickListener { dismissVlmLogViewer() }
            }

        footerRow.addView(copyBtn)
        footerRow.addView(closeBtn)
        card.addView(footerRow)

        val backdrop =
            FrameLayout(context).apply {
                setBackgroundColor(Color.parseColor("#77000000"))
                setOnClickListener { dismissVlmLogViewer() }
                addView(
                    card,
                    FrameLayout.LayoutParams(
                        cardWidth,
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                        Gravity.CENTER,
                    ),
                )
            }
        card.setOnClickListener { /* consume backdrop tap */ }

        val params =
            WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT,
            )

        try {
            windowManager.addView(backdrop, params)
            logViewerView = backdrop
            logObserverJob =
                uiScope.launch {
                    VlmLogger.logs.collect { entries -> renderEntries(entries) }
                }
        } catch (ex: Exception) {
            Log.e(TAG, "Failed to display VLM log overlay popup", ex)
        }
    }

    fun dismissVlmLogViewer() {
        logObserverJob?.cancel()
        logObserverJob = null
        logViewerView?.let { view ->
            runCatching { windowManager.removeView(view) }
        }
        logViewerView = null
    }

    fun destroy() {
        stateObserverJob?.cancel()
        stateObserverJob = null
        dismissVlmLogViewer()
        dismissCrosshairPicker()
        dismissRegionSelectorOverlay(restorePanel = false)
        dismissGateCalibrationOverlay(restorePanel = false)
        panelView?.let { view ->
            runCatching { windowManager.removeView(view) }
        }
        panelView = null
        expandedBarView = null
        collapsedBubbleView = null
        collapsedDotView = null
        panelParams = null
        isCollapsed = false
        statusDotView = null
        statusTextView = null
        startPauseButton = null
        crosshairButton = null
        uiScope.cancel()
    }

    private fun observeServiceState() {
        stateObserverJob?.cancel()
        stateObserverJob =
            uiScope.launch {
                combine(stateFlow, statusInfoFlow, isPausedFlow) { state, info, paused ->
                    Triple(state, info, paused)
                }.collect { (state, info, paused) ->
                    renderPanelState(state, info, paused)
                }
            }
    }

    private fun renderPanelState(
        state: MonitorState,
        info: MonitorStatusInfo,
        paused: Boolean,
    ) {
        val dotColor =
            when {
                state == MonitorState.CAPTURE_STOPPED -> Color.parseColor("#FF5C72")
                paused -> Color.parseColor("#FFB74D")
                state == MonitorState.SCANNING -> Color.parseColor("#00E676")
                state == MonitorState.CLICKED -> Color.parseColor("#18FFFF")
                state == MonitorState.COOLDOWN -> Color.parseColor("#FFB74D")
                state == MonitorState.ERROR -> Color.parseColor("#FF5C72")
                else -> Color.parseColor("#8DA2BC")
            }

        val ruleTitle =
            info.lastRuleName?.takeIf { it.isNotBlank() }
                ?: info.lastMatchedAction?.takeIf { it.isNotBlank() }

        val heartbeatSuffix =
            if (info.heartbeatCount > 0L) " • ${info.heartbeatCount % 1000L}" else ""

        val customStatus = info.customStatusText?.takeIf { it.isNotBlank() }

        val label =
            when {
                state == MonitorState.CAPTURE_STOPPED ->
                    context.getString(R.string.overlay_status_capture_stopped)
                paused -> context.getString(R.string.overlay_status_paused)
                state == MonitorState.SCANNING ->
                    when {
                        customStatus != null -> customStatus + heartbeatSuffix
                        info.activeRulesCount > 0 ->
                            context.getString(
                                R.string.overlay_status_searching_count,
                                info.activeRulesCount,
                            ) + heartbeatSuffix
                        else -> context.getString(R.string.overlay_status_searching) + heartbeatSuffix
                    }
                state == MonitorState.CLICKED ->
                    when {
                        customStatus != null -> customStatus
                        ruleTitle != null ->
                            context.getString(R.string.overlay_status_clicked_target, ruleTitle)
                        else -> context.getString(R.string.monitor_state_clicked)
                    }
                state == MonitorState.COOLDOWN ->
                    when {
                        customStatus != null -> customStatus
                        ruleTitle != null ->
                            context.getString(R.string.overlay_status_cooldown_target, ruleTitle)
                        else -> context.getString(R.string.monitor_state_cooldown)
                    }
                state == MonitorState.ERROR ->
                    info.errorMessage?.takeIf { it.isNotBlank() }?.let { "⚠ $it" }
                        ?: context.getString(R.string.monitor_state_error)
                else -> context.getString(R.string.monitor_state_idle)
            }

        val dotAlpha =
            if (state == MonitorState.SCANNING && !paused && info.heartbeatCount > 0L) {
                if (info.heartbeatCount % 2L == 0L) 1.0f else 0.40f
            } else {
                1.0f
            }

        statusDotView?.background = circleDrawable(dotColor)
        statusDotView?.alpha = dotAlpha
        collapsedDotView?.background = circleDrawable(dotColor)
        collapsedDotView?.alpha = dotAlpha
        (collapsedBubbleView?.background as? GradientDrawable)?.setStroke(dp(2), dotColor)
        statusTextView?.text = label
        startPauseButton?.text =
            if (paused) {
                context.getString(R.string.overlay_btn_start)
            } else {
                context.getString(R.string.overlay_btn_pause)
            }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachDragBehavior(
        target: View,
        windowRoot: View,
        params: WindowManager.LayoutParams,
        onTap: (() -> Unit)? = null,
    ) {
        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var isDragging = false

        target.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    isDragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - initialTouchX).toInt()
                    val dy = (event.rawY - initialTouchY).toInt()
                    if (abs(dx) > DRAG_SLOP_PX || abs(dy) > DRAG_SLOP_PX) {
                        isDragging = true
                        val (screenW, screenH) = resolveScreenSize()
                        val maxX = (screenW - windowRoot.width).coerceAtLeast(0)
                        val maxY = (screenH - windowRoot.height).coerceAtLeast(0)
                        params.x = (initialX + dx).coerceIn(0, maxX)
                        params.y = (initialY + dy).coerceIn(0, maxY)
                        runCatching { windowManager.updateViewLayout(windowRoot, params) }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!isDragging && onTap != null) {
                        onTap()
                        true
                    } else {
                        isDragging
                    }
                }
                else -> false
            }
        }
    }

    private fun createActionChip(
        label: String,
        bgColor: Int,
        textColor: Int,
        horizontalPaddingDp: Int = 8,
        onClick: () -> Unit,
    ): TextView {
        return TextView(context).apply {
            text = label
            setTextColor(textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            maxLines = 1
            isSingleLine = true
            minHeight = dp(30)
            setPadding(dp(horizontalPaddingDp), dp(5), dp(horizontalPaddingDp), dp(5))
            layoutParams =
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    marginStart = dp(4)
                }
            background =
                GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(14).toFloat()
                    setColor(bgColor)
                }
            setOnClickListener { onClick() }
        }
    }

    private fun circleDrawable(color: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
        }

    @Suppress("DEPRECATION")
    private fun resolveScreenSize(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            bounds.width().coerceAtLeast(1) to bounds.height().coerceAtLeast(1)
        } else {
            val metrics = DisplayMetrics()
            windowManager.defaultDisplay.getRealMetrics(metrics)
            metrics.widthPixels.coerceAtLeast(1) to metrics.heightPixels.coerceAtLeast(1)
        }
    }

    private fun dp(value: Int): Int = (value * context.resources.displayMetrics.density).toInt()

    companion object {
        private const val TAG = "OverlayManager"
        private const val DRAG_SLOP_PX = 5
    }
}

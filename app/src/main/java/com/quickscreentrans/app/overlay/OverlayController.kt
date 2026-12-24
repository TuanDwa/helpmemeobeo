package com.quickscreentrans.app.overlay

import android.animation.ValueAnimator
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import com.quickscreentrans.app.data.SupportedLanguages
import com.quickscreentrans.app.data.TranslationMode
import com.quickscreentrans.app.translation.TranslatedBlock
import com.quickscreentrans.app.translation.TranslationResult
import kotlin.math.max
import kotlin.math.min

/**
 * Kiến trúc Multi-Window Overlay (v2.0.0):
 * - Thanh nổi Kính lỏng (Liquid Glass) kiểu Dynamic Island 2 hàng cân đối:
 *   + Hàng 1: « | Nhanh | AI | Cuộn | Dừng | Copy | ✕ — cân chia trọng số vừa khít 100%, không cắt chữ.
 *   + Hàng 2: Nút đổi nhanh cặp ngôn ngữ (Trung → Việt ⇄ / Anh → Việt ⇄) + trạng thái hiện tại.
 * - Hiệu ứng Kính lỏng (Liquid Glass) dùng gradient bán trong suốt (~68-76% alpha), ánh phản quang xanh/trắng
 *   mép trên, viền kép 1dp và bóng đổ elevation — không làm mờ toàn màn hình phía sau.
 * - Các hộp bản dịch mặc định bật FLAG_NOT_TOUCHABLE để cảm ứng & cuộn đi xuyên 100% xuống app bên dưới.
 */
class OverlayController(
    private val appContext: Context,
    initialSourceLang: String = "zh",
    initialAutoScroll: Boolean = true,
    initialLiquidGlass: Boolean = true,
    private val onSwitchMode: (TranslationMode) -> Unit,
    private val onToggleLangPair: (String) -> Unit,
    private val onToggleAutoScroll: (Boolean) -> Unit,
    private val onCopyModeChanged: (Boolean) -> Unit,
    private val onStopPause: () -> Unit,
    private val onDismissed: () -> Unit,
    private val onPassThroughGesture: (Float, Float, Float, Float, Long) -> Unit
) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val windowManager =
        appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val touchSlop = ViewConfiguration.get(appContext).scaledTouchSlop

    private var boxesRoot: FrameLayout? = null
    private var boxesLayoutParams: WindowManager.LayoutParams? = null
    private var pillRoot: View? = null
    private var pillLayoutParams: WindowManager.LayoutParams? = null
    private var pillHiddenForScreenshot: Boolean = false
    private val boxViews = mutableListOf<View>()

    private var liquidGlassEnabled: Boolean = initialLiquidGlass
    private var isCopyMode: Boolean = false
    private var copyPopupView: View? = null
    private var highlightedBoxView: AutoFitBoxView? = null
    private var lastResultStatusText: String = "Sẵn sàng"

    private enum class PillDockState { TOP_CENTER, DOCK_RIGHT, DOCK_LEFT }

    private var expandedPillContainer: LiquidGlassFrameLayout? = null
    private var compactIslandContainer: FrameLayout? = null
    private var dockPauseBtn: TextView? = null
    private var dockExpandBtn: TextView? = null

    private var modeSegmentContainer: FrameLayout? = null
    private var modeSlidingIndicator: View? = null
    private var slideXAnim: SpringAnimation? = null
    private var slideScaleAnim: SpringAnimation? = null
    private var lastAnimatedMode: TranslationMode? = null

    private var langSegmentContainer: FrameLayout? = null
    private var langSlidingIndicator: View? = null
    private var btnLangZh: TextView? = null
    private var btnLangEn: TextView? = null
    private var langSlideXAnim: SpringAnimation? = null
    private var langSlideScaleAnim: SpringAnimation? = null
    private var lastAnimatedSourceLang: String? = null

    private var lastRenderedSignature: String = ""

    private var btnFast: TextView? = null
    private var btnDeep: TextView? = null
    private var btnAutoScroll: TextView? = null
    private var btnStop: TextView? = null
    private var copyBtn: TextView? = null
    private var statusBadge: TextView? = null
    private var loadingSpinner: ProgressBar? = null
    private var errorBanner: TextView? = null

    private var dockState: PillDockState = PillDockState.TOP_CENTER
    private var dockedY: Int = -1
    private var isPausedUi: Boolean = false
    private var currentMode: TranslationMode = TranslationMode.FAST_MLKIT
    private var currentSourceLang: String = if (initialSourceLang == "en") "en" else "zh"
    private var autoScrollEnabled: Boolean = initialAutoScroll
    private var lastTranslatedText: String = ""

    fun getCurrentMode(): TranslationMode = currentMode

    fun hasBoxes(): Boolean = boxViews.isNotEmpty()

    fun setStatusText(message: String) {
        mainHandler.post {
            loadingSpinner?.visibility = View.GONE
            errorBanner?.visibility = View.GONE
            statusBadge?.text = message
        }
    }

    fun setLiquidGlassEnabled(enabled: Boolean) {
        mainHandler.post {
            liquidGlassEnabled = enabled
            expandedPillContainer?.setLiquidGlassEnabled(enabled)
            compactIslandContainer?.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(999f)
                setColor(Color.parseColor(if (enabled) "#C8141418" else "#A6000000"))
                setStroke(dp(1), Color.parseColor(if (enabled) "#45FFFFFF" else "#38FFFFFF"))
            }
        }
    }

    fun showIdlePill(mode: TranslationMode, statusMessage: String) {
        mainHandler.post {
            if (!Settings.canDrawOverlays(appContext)) return@post
            exitCopyModeInternal(notifyCallback = true, resumeStatus = false)
            currentMode = mode
            ensurePillAttached()
            pillRoot?.visibility = View.VISIBLE
            pillHiddenForScreenshot = false
            removeBoxViewsInternal()
            updateIslandVisibility()
            updateModeToggleVisuals(mode)
            updateLangPairVisuals(animate = false)
            updateAutoScrollVisuals(autoScrollEnabled)
            loadingSpinner?.visibility = View.GONE
            errorBanner?.visibility = View.GONE
            lastResultStatusText = statusMessage
            statusBadge?.text = statusMessage
            updateCopyButtonVisuals()
        }
    }

    fun showLoading(mode: TranslationMode, statusMessage: String = "Đang dịch...") {
        mainHandler.post {
            if (!Settings.canDrawOverlays(appContext)) {
                Toast.makeText(
                    appContext,
                    "Chưa cấp quyền Hiển thị trên ứng dụng khác (Overlay).",
                    Toast.LENGTH_SHORT
                ).show()
                return@post
            }

            exitCopyModeInternal(notifyCallback = true, resumeStatus = false)
            currentMode = mode
            isPausedUi = false
            ensurePillAttached()
            pillRoot?.visibility = View.VISIBLE
            pillHiddenForScreenshot = false
            updateIslandVisibility()
            updateModeToggleVisuals(mode)
            updateLangPairVisuals(animate = true)
            updateAutoScrollVisuals(autoScrollEnabled)
            updateDockButtonsVisuals()
            loadingSpinner?.visibility = View.VISIBLE
            statusBadge?.text = if (mode == TranslationMode.DEEP_GEMINI) "Đang dịch AI..." else "Đang dịch..."
            errorBanner?.visibility = View.GONE
            errorBanner?.text = statusMessage
            copyBtn?.isEnabled = false
            copyBtn?.alpha = 0.45f
        }
    }

    fun showResult(result: TranslationResult, excludeBottomScreenPx: Int? = null) {
        mainHandler.post {
            if (!Settings.canDrawOverlays(appContext)) return@post
            ensurePillAttached()
            pillRoot?.visibility = View.VISIBLE
            pillHiddenForScreenshot = false

            currentMode = result.mode
            isPausedUi = false
            lastTranslatedText = if (result.isError) "" else result.translatedText

            updateIslandVisibility()
            updateModeToggleVisuals(result.mode)
            updateLangPairVisuals(animate = true)
            updateAutoScrollVisuals(autoScrollEnabled)
            updateDockButtonsVisuals()
            loadingSpinner?.visibility = View.GONE

            val timeSec = String.format("%.1fs", result.elapsedMs / 1000.0)
            if (result.isError) {
                lastResultStatusText = "Lỗi dịch"
                statusBadge?.text = lastResultStatusText
                errorBanner?.text = result.translatedText
                errorBanner?.visibility = View.VISIBLE
                removeBoxViewsInternal()
            } else {
                val modeTag = if (result.mode == TranslationMode.DEEP_GEMINI) "AI" else "Nhanh"
                lastResultStatusText = "$modeTag • $timeSec"
                if (!isCopyMode) {
                    statusBadge?.text = lastResultStatusText
                }
                errorBanner?.visibility = View.GONE
                attachBoxViewsInternal(
                    blocks = result.blocks,
                    srcWidth = result.sourceWidth,
                    srcHeight = result.sourceHeight,
                    excludeBottomScreenPx = excludeBottomScreenPx
                )
            }

            if (result.usedFallbackFast) {
                Toast.makeText(
                    appContext,
                    "AI đang bận, tạm dùng dịch Nhanh",
                    Toast.LENGTH_SHORT
                ).show()
            }

            updateCopyButtonVisuals()
        }
    }

    fun clearBoxesOnly() {
        mainHandler.post {
            removeBoxViewsInternal()
        }
    }

    /**
     * Tạm ẩn đồng thời lớp hộp chữ dịch và thanh nổi trong đúng 1 frame ngắn (~40ms)
     * ngay trước takeScreenshot để OCR lấy sạch chữ nằm phía sau thanh dịch.
     */
    fun setOverlaysHiddenForScreenshot(hidden: Boolean) {
        val action = Runnable {
            if (hidden) {
                boxesRoot?.visibility = View.INVISIBLE
                val pill = pillRoot
                if (pill != null && pill.visibility == View.VISIBLE) {
                    pill.visibility = View.INVISIBLE
                    pillHiddenForScreenshot = true
                }
            } else {
                boxesRoot?.visibility = View.VISIBLE
                if (pillHiddenForScreenshot) {
                    pillRoot?.visibility = View.VISIBLE
                    pillHiddenForScreenshot = false
                }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action.run()
        } else {
            mainHandler.post(action)
        }
    }

    /**
     * Ẩn/hiện tức thời các hộp chữ dịch trong khoảnh khắc gọi takeScreenshot (~40-60ms)
     * mà KHÔNG xóa view hay làm trắng màn hình -> triệt tiêu hiện tượng chớp tắt khi dịch liên tục.
     */
    fun setBoxesInvisibleForScreenshot(invisible: Boolean) {
        val action = Runnable {
            boxesRoot?.visibility = if (invisible) View.INVISIBLE else View.VISIBLE
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action.run()
        } else {
            mainHandler.post(action)
        }
    }

    fun setPillVisible(visible: Boolean) {
        mainHandler.post {
            pillHiddenForScreenshot = false
            pillRoot?.visibility = if (visible) View.VISIBLE else View.INVISIBLE
        }
    }

    fun setBoxesTouchable(touchable: Boolean) {
        // Các hộp chữ dịch nằm trong boxesRoot luôn bật FLAG_NOT_TOUCHABLE để xuyên chạm 100%
    }

    fun setAutoScrollState(enabled: Boolean) {
        mainHandler.post {
            autoScrollEnabled = enabled
            updateAutoScrollVisuals(enabled)
        }
    }

    fun updatePillBackdrop(fullScreenshot: Bitmap?) {
        if (!liquidGlassEnabled) return
        if (fullScreenshot == null || fullScreenshot.isRecycled) return
        val strip = runCatching {
            val bounds = windowManager.currentWindowMetrics.bounds
            val screenW = bounds.width().coerceAtLeast(1)
            val screenH = bounds.height().coerceAtLeast(1)
            val scaleX = fullScreenshot.width.toFloat() / screenW.toFloat()
            val scaleY = fullScreenshot.height.toFloat() / screenH.toFloat()
            val pillTop = (getStatusBarHeightPx() + dp(6))
            val pillH = max(dp(72), pillRoot?.height ?: dp(72))
            val cropTop = (pillTop * scaleY).toInt().coerceIn(0, (fullScreenshot.height - 2).coerceAtLeast(0))
            val cropH = (pillH * scaleY).toInt().coerceIn(1, (fullScreenshot.height - cropTop).coerceAtLeast(1))
            val cropW = (min(screenW - dp(16), dp(380)) * scaleX).toInt().coerceIn(1, fullScreenshot.width)
            val cropLeft = ((fullScreenshot.width - cropW) / 2).coerceAtLeast(0)
            val rawStrip = Bitmap.createBitmap(fullScreenshot, cropLeft, cropTop, cropW, cropH)
            val scaledW = 240
            val scaledH = max(24, (cropH.toFloat() * scaledW / cropW.toFloat()).toInt())
            val small = Bitmap.createScaledBitmap(rawStrip, scaledW, scaledH, true)
            if (small !== rawStrip) rawStrip.recycle()
            small
        }.getOrNull() ?: return

        mainHandler.post {
            val expanded = expandedPillContainer
            if (expanded != null) {
                expanded.setBackdropBitmap(strip)
            } else if (!strip.isRecycled) {
                strip.recycle()
            }
        }
    }

    fun dismiss() {
        mainHandler.post {
            exitCopyModeInternal(notifyCallback = true, resumeStatus = false)
            removeBoxViewsInternal()
            slideXAnim?.cancel()
            slideScaleAnim?.cancel()
            slideXAnim = null
            slideScaleAnim = null
            lastAnimatedMode = null

            langSlideXAnim?.cancel()
            langSlideScaleAnim?.cancel()
            langSlideXAnim = null
            langSlideScaleAnim = null
            lastAnimatedSourceLang = null

            modeSegmentContainer = null
            modeSlidingIndicator = null
            langSegmentContainer = null
            langSlidingIndicator = null
            btnLangZh = null
            btnLangEn = null
            expandedPillContainer?.releaseBackdrop()
            val pill = pillRoot
            if (pill != null) {
                safeRemoveView(pill)
                pillRoot = null
                pillLayoutParams = null
            }
            val boxesLayer = boxesRoot
            if (boxesLayer != null) {
                safeRemoveView(boxesLayer)
                boxesRoot = null
                boxesLayoutParams = null
            }
            pillHiddenForScreenshot = false
            expandedPillContainer = null
            compactIslandContainer = null
            dockPauseBtn = null
            dockExpandBtn = null
            dockState = PillDockState.TOP_CENTER
            dockedY = -1
            isPausedUi = false
            btnFast = null
            btnDeep = null
            btnAutoScroll = null
            btnStop = null
            copyBtn = null
            statusBadge = null
            loadingSpinner = null
            errorBanner = null
            onDismissed()
        }
    }

    fun isShowing(): Boolean = pillRoot != null

    fun getStatusBarHeightPx(): Int {
        return runCatching {
            val insets = windowManager.currentWindowMetrics.windowInsets
                .getInsetsIgnoringVisibility(WindowInsets.Type.statusBars())
            if (insets.top > 0) insets.top else fallbackStatusBarHeightPx()
        }.getOrElse { fallbackStatusBarHeightPx() }
    }

    /**
     * Vùng loại trừ nghiêm ngặt phía trên màn hình (StatusBar + thanh Liquid Glass 2 hàng + khoảng đệm)
     * để không bao giờ OCR hay vẽ hộp chữ đè lên thanh công cụ.
     */
    fun getTopExclusionPx(): Int {
        val statusBar = getStatusBarHeightPx()
        // Khi thanh nổi đã nép sang mép trái/phải, giải phóng hoàn toàn vùng chữ ở cạnh trên cho OCR
        if (dockState != PillDockState.TOP_CENTER) {
            return statusBar + dp(4)
        }
        val measuredPill = pillRoot?.height ?: 0
        return max(statusBar + dp(88), statusBar + measuredPill + dp(10))
    }

    fun getPillExclusionRect(): Rect? {
        val bounds = windowManager.currentWindowMetrics.bounds
        return Rect(0, 0, bounds.width(), getTopExclusionPx())
    }

    private fun ensurePillAttached() {
        if (boxesRoot == null) {
            val layer = FrameLayout(appContext).apply {
                clipChildren = false
                clipToPadding = false
            }
            val layerParams = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = 0
                y = 0
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            runCatching {
                windowManager.addView(layer, layerParams)
                boxesRoot = layer
                boxesLayoutParams = layerParams
            }.onFailure { err ->
                Log.e(TAG, "Lỗi addView boxesRoot", err)
            }
        }
        if (pillRoot != null) return

        val screenW = windowManager.currentWindowMetrics.bounds.width()
        val pillWidth = min(max(dp(280), screenW - dp(16)), dp(380))

        val topColumn = LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }

        // === 1. Trạng thái KÉO DÀI (2-row Liquid Glass Dynamic Island — 0 cắt chữ) ===
        val expandedGlass = LiquidGlassFrameLayout(
            context = appContext,
            radiusDp = 24f,
            initialLiquidGlass = liquidGlassEnabled
        ).apply {
            elevation = dpF(16f)
        }

        val twoRowContent = LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
        }

        // Hàng 1: « | Nhanh | AI | Cuộn | Dừng | Copy | ✕ (chia tỷ lệ vừa khít 100% chiều ngang)
        val row1 = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(5), dp(4), dp(5), dp(3))
        }

        val collapseBtn = createRowButton(
            label = "⇆",
            bgHex = "#24FFFFFF",
            textHex = "#F4F4F5"
        ) {
            exitCopyModeInternal(notifyCallback = true, resumeStatus = false)
            dockState = PillDockState.DOCK_RIGHT
            updateIslandVisibility()
            applyDockPositionInternal()
        }

        btnFast = createRowButton(
            label = "Nhanh",
            bgHex = null,
            textHex = "#E2E8F0"
        ) {
            if (currentMode != TranslationMode.FAST_MLKIT || boxViews.isEmpty()) {
                currentMode = TranslationMode.FAST_MLKIT
                updateModeToggleVisuals(currentMode)
                onSwitchMode(TranslationMode.FAST_MLKIT)
            }
        }

        btnDeep = createRowButton(
            label = "AI",
            bgHex = null,
            textHex = "#E2E8F0"
        ) {
            if (currentMode != TranslationMode.DEEP_GEMINI || boxViews.isEmpty()) {
                currentMode = TranslationMode.DEEP_GEMINI
                updateModeToggleVisuals(currentMode)
                onSwitchMode(TranslationMode.DEEP_GEMINI)
            }
        }

        btnAutoScroll = createRowButton(
            label = "Cuộn",
            bgHex = null,
            textHex = "#E2E8F0"
        ) {
            autoScrollEnabled = !autoScrollEnabled
            updateAutoScrollVisuals(autoScrollEnabled)
            onToggleAutoScroll(autoScrollEnabled)
            val msg = if (autoScrollEnabled) {
                "Đã BẬT tự dịch khi cuộn (500ms)"
            } else {
                "Đã TẮT tự dịch khi cuộn"
            }
            Toast.makeText(appContext, msg, Toast.LENGTH_SHORT).show()
        }

        btnStop = createRowButton(
            label = "Dừng",
            bgHex = "#2AFB7185",
            textHex = "#FDA4AF"
        ) {
            exitCopyModeInternal(notifyCallback = true, resumeStatus = false)
            isPausedUi = true
            autoScrollEnabled = false
            updateAutoScrollVisuals(false)
            updateDockButtonsVisuals()
            loadingSpinner?.visibility = View.GONE
            removeBoxViewsInternal()
            lastResultStatusText = "Đã tạm dừng"
            statusBadge?.text = lastResultStatusText
            errorBanner?.visibility = View.GONE
            onStopPause()
            Toast.makeText(appContext, "Đã tạm dừng dịch", Toast.LENGTH_SHORT).show()
        }

        copyBtn = createRowButton(
            label = "Copy",
            bgHex = "#2EFFFFFF",
            textHex = "#FFFFFF"
        ) {
            if (isCopyMode) {
                exitCopyModeInternal(notifyCallback = true, resumeStatus = true)
            } else {
                if (boxViews.isEmpty()) {
                    Toast.makeText(
                        appContext,
                        "Chưa có ô chữ dịch trên màn hình",
                        Toast.LENGTH_SHORT
                    ).show()
                } else {
                    enterCopyModeInternal()
                }
            }
        }

        val closeBtn = createRowButton(
            label = "✕",
            bgHex = "#2AFFFFFF",
            textHex = "#F4F4F5"
        ) { dismiss() }

        row1.addView(collapseBtn, weightedButtonParams(0.70f, 3))

        // Viên thuốc chỉ báo trượt đàn hồi (Elastic Liquid Glass Sliding Pill) cho [Nhanh | AI]
        val segmentContainer = ModeSlideFrameLayout(
            context = appContext,
            touchSlop = touchSlop,
            onSlideDrag = { rawOffsetX ->
                val ind = modeSlidingIndicator ?: return@ModeSlideFrameLayout
                val host = modeSegmentContainer ?: return@ModeSlideFrameLayout
                val maxTx = max(0f, (host.width - ind.width).toFloat())
                ind.translationX = (ind.translationX + rawOffsetX).coerceIn(0f, maxTx)
            },
            onSlideRelease = {
                val ind = modeSlidingIndicator ?: return@ModeSlideFrameLayout
                val host = modeSegmentContainer ?: return@ModeSlideFrameLayout
                val center = ind.translationX + ind.width * 0.5f
                val targetMode = if (center < host.width * 0.5f) {
                    TranslationMode.FAST_MLKIT
                } else {
                    TranslationMode.DEEP_GEMINI
                }
                if (targetMode != currentMode || boxViews.isEmpty()) {
                    currentMode = targetMode
                    updateModeToggleVisuals(targetMode)
                    onSwitchMode(targetMode)
                } else {
                    animateSlidingIndicator(targetMode == TranslationMode.FAST_MLKIT, animate = true)
                }
            }
        ).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(999f)
                setColor(Color.parseColor("#1EFFFFFF"))
                setStroke(dp(1), Color.parseColor("#2EFFFFFF"))
            }
        }
        modeSegmentContainer = segmentContainer

        val slidingDrop = View(appContext).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(
                    Color.parseColor("#4CFFFFFF"),
                    Color.parseColor("#2CFFFFFF")
                )
            ).apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(999f)
                setStroke(dp(1), Color.parseColor("#70FFFFFF"))
            }
        }
        modeSlidingIndicator = slidingDrop
        segmentContainer.addView(
            slidingDrop,
            FrameLayout.LayoutParams(dp(48), dp(31), Gravity.START or Gravity.CENTER_VERTICAL)
        )

        val tabsRow = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        tabsRow.addView(btnFast, weightedButtonParams(1.15f, 0))
        tabsRow.addView(btnDeep, weightedButtonParams(0.81f, 0))
        segmentContainer.addView(
            tabsRow,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        segmentContainer.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (slideXAnim?.isRunning != true) {
                animateSlidingIndicator(currentMode == TranslationMode.FAST_MLKIT, animate = false)
            }
        }

        row1.addView(segmentContainer, weightedButtonParams(1.96f, 3))
        row1.addView(btnAutoScroll, weightedButtonParams(1.05f, 3))
        row1.addView(btnStop, weightedButtonParams(1.05f, 3))
        row1.addView(copyBtn, weightedButtonParams(1.05f, 3))
        row1.addView(closeBtn, weightedButtonParams(0.76f, 0))

        // Đường kẻ mảnh phân cách 2 hàng (#28FFFFFF)
        val divider = View(appContext).apply {
            setBackgroundColor(Color.parseColor("#28FFFFFF"))
        }

        // Hàng 2: Cụm segmented Liquid Glass [Trung → Việt | Anh → Việt] + dải trạng thái mảnh
        val row2 = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(3), dp(10), dp(5))
        }

        val langSegment = ModeSlideFrameLayout(
            context = appContext,
            touchSlop = touchSlop,
            onSlideDrag = { rawOffsetX ->
                val ind = langSlidingIndicator ?: return@ModeSlideFrameLayout
                val host = langSegmentContainer ?: return@ModeSlideFrameLayout
                val maxTx = max(0f, (host.width - ind.width).toFloat())
                ind.translationX = (ind.translationX + rawOffsetX).coerceIn(0f, maxTx)
            },
            onSlideRelease = {
                val ind = langSlidingIndicator ?: return@ModeSlideFrameLayout
                val host = langSegmentContainer ?: return@ModeSlideFrameLayout
                val center = ind.translationX + ind.width * 0.5f
                val targetLang = if (center < host.width * 0.5f) "zh" else "en"
                if (targetLang != currentSourceLang) {
                    currentSourceLang = targetLang
                    updateLangPairVisuals(animate = true)
                    onToggleLangPair(targetLang)
                } else {
                    animateLangSlidingIndicator(targetLang == "zh", animate = true)
                }
            }
        ).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(999f)
                setColor(Color.parseColor("#1EFFFFFF"))
                setStroke(dp(1), Color.parseColor("#2EFFFFFF"))
            }
        }
        langSegmentContainer = langSegment

        val langDrop = View(appContext).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(
                    Color.parseColor("#4CFFFFFF"),
                    Color.parseColor("#2CFFFFFF")
                )
            ).apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(999f)
                setStroke(dp(1), Color.parseColor("#70FFFFFF"))
            }
        }
        langSlidingIndicator = langDrop
        langSegment.addView(
            langDrop,
            FrameLayout.LayoutParams(dp(86), dp(24), Gravity.START or Gravity.CENTER_VERTICAL)
        )

        btnLangZh = createLangTab("ZH → VN") {
            if (currentSourceLang != "zh") {
                currentSourceLang = "zh"
                updateLangPairVisuals(animate = true)
                onToggleLangPair("zh")
            }
        }
        btnLangEn = createLangTab("EN → VN") {
            if (currentSourceLang != "en") {
                currentSourceLang = "en"
                updateLangPairVisuals(animate = true)
                onToggleLangPair("en")
            }
        }

        val langTabsRow = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        langTabsRow.addView(btnLangZh, LinearLayout.LayoutParams(0, dp(26), 1.0f))
        langTabsRow.addView(btnLangEn, LinearLayout.LayoutParams(0, dp(26), 1.0f))
        langSegment.addView(
            langTabsRow,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        langSegment.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (langSlideXAnim?.isRunning != true) {
                animateLangSlidingIndicator(currentSourceLang != "en", animate = false)
            }
        }

        val statusGroup = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }

        loadingSpinner = ProgressBar(appContext, null, android.R.attr.progressBarStyleSmall).apply {
            isIndeterminate = true
            visibility = View.GONE
        }

        statusBadge = TextView(appContext).apply {
            text = "Sẵn sàng"
            isSingleLine = true
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            setTextColor(Color.parseColor("#E2E8F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        }

        statusGroup.addView(
            loadingSpinner,
            LinearLayout.LayoutParams(dp(12), dp(12)).apply { marginEnd = dp(5) }
        )
        statusGroup.addView(
            statusBadge,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )

        row2.addView(
            langSegment,
            LinearLayout.LayoutParams(0, dp(26), 1.35f)
        )
        row2.addView(
            statusGroup,
            LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1.15f
            ).apply { marginStart = dp(6) }
        )

        twoRowContent.addView(
            row1,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40))
        )
        twoRowContent.addView(
            divider,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
                marginStart = dp(12)
                marginEnd = dp(12)
            }
        )
        twoRowContent.addView(
            row2,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(34))
        )

        expandedGlass.addView(
            twoRowContent,
            FrameLayout.LayoutParams(pillWidth, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        expandedPillContainer = expandedGlass

        // === 2. Viên thuốc thu gọn siêu nhỏ dạng Liquid Glass [ ✕ | ⏸ | > ] nép sát mép ===
        val miniDock = DraggableDockPill(
            context = appContext,
            touchSlop = touchSlop,
            onDragStart = {
                val screenH = windowManager.currentWindowMetrics.bounds.height()
                if (dockedY < 0) dockedY = (screenH * 0.28f).toInt()
                pillLayoutParams?.y ?: dockedY
            },
            onDragMoveY = { newY ->
                val screenH = windowManager.currentWindowMetrics.bounds.height()
                val minY = getStatusBarHeightPx() + dp(12)
                val maxY = max(minY, screenH - dp(80))
                dockedY = newY.coerceIn(minY, maxY)
                applyDockPositionInternal()
            },
            onDragEndRawX = { rawX ->
                val screenW = windowManager.currentWindowMetrics.bounds.width()
                dockState = if (rawX < screenW * 0.5f) {
                    PillDockState.DOCK_LEFT
                } else {
                    PillDockState.DOCK_RIGHT
                }
                updateDockButtonsVisuals()
                applyDockPositionInternal()
            }
        ).apply {
            visibility = View.GONE
            elevation = dpF(14f)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(999f)
                setColor(Color.parseColor(if (liquidGlassEnabled) "#C8141418" else "#A6000000"))
                setStroke(dp(1), Color.parseColor(if (liquidGlassEnabled) "#45FFFFFF" else "#38FFFFFF"))
            }
        }

        val miniRow = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(3), dp(3), dp(3), dp(3))
        }

        val miniCloseBtn = createMiniDockIcon("✕", "#24FFFFFF", "#F4F4F5", 12f) {
            dismiss()
        }
        val miniPauseBtn = createMiniDockIcon("⏸", "#383B82F6", "#FFFFFF", 12.5f) {
            exitCopyModeInternal(notifyCallback = true, resumeStatus = false)
            if (isPausedUi) {
                isPausedUi = false
                updateDockButtonsVisuals()
                onSwitchMode(currentMode)
            } else {
                isPausedUi = true
                autoScrollEnabled = false
                updateAutoScrollVisuals(false)
                updateDockButtonsVisuals()
                removeBoxViewsInternal()
                lastResultStatusText = "Đã tạm dừng"
                statusBadge?.text = lastResultStatusText
                onStopPause()
                Toast.makeText(appContext, "Đã tạm dừng dịch", Toast.LENGTH_SHORT).show()
            }
        }
        dockPauseBtn = miniPauseBtn

        val miniExpandBtn = createMiniDockIcon("<", "#24FFFFFF", "#F4F4F5", 14f) {
            dockState = PillDockState.TOP_CENTER
            updateIslandVisibility()
            applyDockPositionInternal()
        }
        dockExpandBtn = miniExpandBtn

        miniRow.addView(miniCloseBtn, LinearLayout.LayoutParams(dp(32), dp(32)).apply { marginEnd = dp(4) })
        miniRow.addView(miniPauseBtn, LinearLayout.LayoutParams(dp(32), dp(32)).apply { marginEnd = dp(4) })
        miniRow.addView(miniExpandBtn, LinearLayout.LayoutParams(dp(32), dp(32)))

        miniDock.addView(
            miniRow,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(38)
            )
        )
        compactIslandContainer = miniDock

        topColumn.addView(
            expandedGlass,
            LinearLayout.LayoutParams(pillWidth, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        topColumn.addView(
            miniDock,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(38)
            )
        )

        errorBanner = TextView(appContext).apply {
            visibility = View.GONE
            setTextColor(Color.parseColor("#FFE4E6"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(dp(12), dp(7), dp(12), dp(7))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(14f)
                setColor(Color.parseColor("#EB4C1D24"))
                setStroke(dp(1), Color.parseColor("#FB7185"))
            }
        }
        topColumn.addView(
            errorBanner,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(6)
                marginStart = dp(16)
                marginEnd = dp(16)
            }
        )

        val params = baseOverlayLayoutParams(
            width = WindowManager.LayoutParams.WRAP_CONTENT,
            height = WindowManager.LayoutParams.WRAP_CONTENT,
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL,
            x = 0,
            y = getStatusBarHeightPx() + dp(6)
        )

        runCatching {
            windowManager.addView(topColumn, params)
            pillRoot = topColumn
            pillLayoutParams = params
            updateIslandVisibility()
            updateLangPairVisuals(animate = false)
        }.onFailure { err ->
            Toast.makeText(
                appContext,
                "Không thể hiển thị thanh nổi: ${err.localizedMessage}",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun updateIslandVisibility() {
        val collapsed = dockState != PillDockState.TOP_CENTER
        expandedPillContainer?.visibility = if (collapsed) View.GONE else View.VISIBLE
        compactIslandContainer?.visibility = if (collapsed) View.VISIBLE else View.GONE
    }

    private fun applyDockPositionInternal() {
        val pill = pillRoot ?: return
        val params = pillLayoutParams ?: return
        val screenH = windowManager.currentWindowMetrics.bounds.height()
        if (dockedY < 0) {
            dockedY = (screenH * 0.28f).toInt()
        }
        when (dockState) {
            PillDockState.TOP_CENTER -> {
                params.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                params.x = 0
                params.y = getStatusBarHeightPx() + dp(6)
            }
            PillDockState.DOCK_RIGHT -> {
                params.gravity = Gravity.TOP or Gravity.END
                params.x = dp(4)
                params.y = dockedY
            }
            PillDockState.DOCK_LEFT -> {
                params.gravity = Gravity.TOP or Gravity.START
                params.x = dp(4)
                params.y = dockedY
            }
        }
        runCatching {
            if (pill.isAttachedToWindow || pill.parent != null) {
                windowManager.updateViewLayout(pill, params)
            }
        }.onFailure { err ->
            Log.e(TAG, "Lỗi applyDockPositionInternal", err)
        }
    }

    private fun enterCopyModeInternal() {
        val root = boxesRoot ?: return
        val lp = boxesLayoutParams ?: return
        if (boxViews.isEmpty()) return

        isCopyMode = true
        lp.flags = lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        runCatching {
            if (root.isAttachedToWindow || root.parent != null) {
                windowManager.updateViewLayout(root, lp)
            }
        }.onFailure { err ->
            Log.e(TAG, "Lỗi gỡ FLAG_NOT_TOUCHABLE khi bật CopyMode", err)
        }
        root.setOnTouchListener { _, ev ->
            if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
                dismissCopyPopupInternal()
            }
            isCopyMode
        }
        updateCopyButtonVisuals()
        statusBadge?.text = "Giữ 0.5s ô chữ để Copy"
        onCopyModeChanged(true)
        Log.i(TAG, "CopyMode ON -> boxes touchable, OCR frozen")
    }

    private fun exitCopyModeInternal(notifyCallback: Boolean, resumeStatus: Boolean) {
        val wasCopy = isCopyMode
        dismissCopyPopupInternal()
        isCopyMode = false
        val root = boxesRoot
        val lp = boxesLayoutParams
        if (root != null && lp != null) {
            root.setOnTouchListener(null)
            if ((lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) == 0) {
                lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                runCatching {
                    if (root.isAttachedToWindow || root.parent != null) {
                        windowManager.updateViewLayout(root, lp)
                    }
                }.onFailure { err ->
                    Log.e(TAG, "Lỗi khôi phục FLAG_NOT_TOUCHABLE khi thoát CopyMode", err)
                }
                Log.i(TAG, "CopyMode OFF -> FLAG_NOT_TOUCHABLE restored")
            }
        }
        updateCopyButtonVisuals()
        if (resumeStatus) {
            statusBadge?.text = lastResultStatusText
        }
        if (wasCopy && notifyCallback) {
            onCopyModeChanged(false)
        }
    }

    private fun updateCopyButtonVisuals() {
        val btn = copyBtn ?: return
        if (isCopyMode) {
            btn.text = "Xong"
            btn.setTextColor(Color.parseColor("#ECFEFF"))
            btn.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(999f)
                setColor(Color.parseColor("#4022D3EE"))
                setStroke(dp(1), Color.parseColor("#22D3EE"))
            }
            btn.isEnabled = true
            btn.alpha = 1f
        } else {
            val hasAny = boxViews.isNotEmpty()
            btn.text = "Copy"
            btn.setTextColor(Color.parseColor("#FFFFFF"))
            btn.background = roundedBg("#2EFFFFFF", 999f)
            btn.isEnabled = hasAny
            btn.alpha = if (hasAny) 1f else 0.45f
        }
    }

    private fun dismissCopyPopupInternal() {
        highlightedBoxView?.setCopyHighlighted(false)
        highlightedBoxView = null
        val popup = copyPopupView ?: return
        copyPopupView = null
        runCatching {
            boxesRoot?.removeView(popup)
        }
    }

    private fun showCopyMiniPopupInternal(
        anchorBox: PlannedBox,
        origText: String,
        transText: String,
        offsetX: Float,
        offsetY: Float
    ) {
        val root = boxesRoot ?: return
        dismissCopyPopupInternal()

        val popup = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(5), dp(4), dp(5), dp(4))
            elevation = dpF(20f)
            translationZ = dpF(20f)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(999f)
                setColor(Color.parseColor("#F214151A"))
                setStroke(dp(1), Color.parseColor("#5522D3EE"))
            }
        }

        val btnCopyOrig = TextView(appContext).apply {
            text = "Copy Gốc"
            isSingleLine = true
            maxLines = 1
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#F8FAFC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(999f)
                setColor(Color.parseColor("#26FFFFFF"))
                setStroke(dp(1), Color.parseColor("#45FFFFFF"))
            }
            attachSpringPress(this)
            setOnClickListener {
                copyToClipboard("SestoTrans-Orig", origText, "Đã copy bản gốc")
                dismissCopyPopupInternal()
            }
        }

        val btnCopyTrans = TextView(appContext).apply {
            text = "Copy Dịch"
            isSingleLine = true
            maxLines = 1
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#67E8F9"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(999f)
                setColor(Color.parseColor("#3322D3EE"))
                setStroke(dp(1), Color.parseColor("#8022D3EE"))
            }
            attachSpringPress(this)
            setOnClickListener {
                copyToClipboard("SestoTrans-Trans", transText, "Đã copy bản dịch")
                dismissCopyPopupInternal()
            }
        }

        popup.addView(
            btnCopyOrig,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(5) }
        )
        popup.addView(
            btnCopyTrans,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )

        val spec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        popup.measure(spec, spec)
        val popupW = popup.measuredWidth.coerceAtLeast(dp(150))
        val popupH = popup.measuredHeight.coerceAtLeast(dp(36))

        val bounds = windowManager.currentWindowMetrics.bounds
        val screenW = bounds.width()
        val screenH = bounds.height()
        val edgePad = dp(8).toFloat()

        val desiredX = ((anchorBox.left + anchorBox.right) * 0.5f) - popupW * 0.5f
        val popupX = desiredX.coerceIn(edgePad, max(edgePad, (screenW - popupW - edgePad)))

        val minPopupY = getTopExclusionPx().toFloat() + dp(4)
        val aboveY = anchorBox.top - popupH - dp(6)
        val belowY = min((screenH - popupH - dp(16)).toFloat(), anchorBox.bottom + dp(6))
        val popupY = if (aboveY >= minPopupY) aboveY else max(minPopupY, belowY)

        val lp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            leftMargin = (popupX - offsetX).toInt()
            topMargin = (popupY - offsetY).toInt()
        }

        popup.alpha = 0f
        popup.scaleX = 0.90f
        popup.scaleY = 0.90f
        root.addView(popup, lp)
        copyPopupView = popup
        popup.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(110L)
            .setInterpolator(OvershootInterpolator(1.3f))
            .start()
    }

    private data class PlannedBox(
        val text: String,
        val originalText: String,
        val origLeft: Float,
        val origTop: Float,
        val origRight: Float,
        val origBottom: Float,
        var left: Float,
        var top: Float,
        var right: Float,
        var bottom: Float,
        val textSizePx: Float,
        val isDarkBackground: Boolean,
        val isWrapped: Boolean
    )

    private fun attachBoxViewsInternal(
        blocks: List<TranslatedBlock>,
        srcWidth: Int,
        srcHeight: Int,
        excludeBottomScreenPx: Int? = null
    ) {
        val root = boxesRoot ?: return
        if (blocks.isEmpty()) {
            removeBoxViewsInternal()
            return
        }

        // So sánh chữ ký nội dung/vị trí: nếu không đổi thì giữ nguyên overlay cũ để không chớp tắt!
        val newSignature = blocks.joinToString("|") {
            "${it.translatedText.trim()}@${it.boundingBox.left / 16},${it.boundingBox.top / 16}"
        }
        if (newSignature == lastRenderedSignature && boxViews.isNotEmpty()) {
            root.visibility = View.VISIBLE
            return
        }

        val oldBoxViews = boxViews.toList()
        val newBoxViews = mutableListOf<View>()

        val bounds = windowManager.currentWindowMetrics.bounds
        val screenW = bounds.width()
        val screenH = bounds.height()
        if (screenW <= 0 || screenH <= 0) return

        val rootLoc = IntArray(2)
        root.getLocationOnScreen(rootLoc)
        val offsetX = rootLoc[0].toFloat()
        val offsetY = rootLoc[1].toFloat()

        val scaleX = if (srcWidth > 0) screenW.toFloat() / srcWidth.toFloat() else 1f
        val scaleY = if (srcHeight > 0) screenH.toFloat() / srcHeight.toFloat() else 1f
        val statusBarPx = getStatusBarHeightPx().toFloat()
        val screenMargin = dpF(6f)
        val boxPadH = dpF(4f)
        val boxPadV = dpF(2.5f)
        val gapH = dpF(4f)
        val gapV = dpF(2f)
        val minBoxW = dpF(28f)
        val minBoxH = dpF(18f)
        val minTop = statusBarPx + dpF(2f)
        val maxBottomPx = if (excludeBottomScreenPx != null && excludeBottomScreenPx > minTop) {
            excludeBottomScreenPx.toFloat() - dpF(2f)
        } else {
            screenH - screenMargin
        }

        val minSingleLinePx = spF(10.5f)
        val minWrapPx = spF(10.0f)
        val maxTextPx = spF(15.5f)
        val measurePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
        }

        // Lọc và sắp xếp trên xuống dưới, trái sang phải (cho phép chữ phía sau thanh nổi được dịch!)
        data class RawRect(
            val text: String,
            val originalText: String,
            val left: Float,
            val top: Float,
            val right: Float,
            val bottom: Float,
            val isDarkBackground: Boolean
        )

        val candidates = blocks.mapNotNull { block ->
            val cleanText = block.translatedText.replace(Regex("\\s*\\n+\\s*"), " ").trim()
            if (cleanText.isEmpty()) return@mapNotNull null
            val cleanOrig = block.originalText.replace(Regex("\\s*\\n+\\s*"), " ").trim().ifEmpty { cleanText }

            val origTop = block.boundingBox.top * scaleY
            val origBottom = block.boundingBox.bottom * scaleY
            if (origBottom <= statusBarPx + dpF(4f) || origTop < statusBarPx * 0.75f) {
                return@mapNotNull null
            }
            if (excludeBottomScreenPx != null &&
                (origBottom > excludeBottomScreenPx || origTop >= excludeBottomScreenPx)
            ) {
                return@mapNotNull null
            }

            val left = (block.boundingBox.left * scaleX).coerceIn(screenMargin, max(screenMargin, screenW - screenMargin - minBoxW))
            val right = (block.boundingBox.right * scaleX).coerceIn(left + minBoxW * 0.5f, screenW - screenMargin)
            val top = origTop.coerceIn(minTop, max(minTop, maxBottomPx - minBoxH))
            val bottom = origBottom.coerceIn(top + minBoxH * 0.5f, maxBottomPx)

            RawRect(cleanText, cleanOrig, left, top, right, bottom, block.isDarkBackground)
        }.sortedWith(compareBy<RawRect> { it.top }.thenBy { it.left })

        val planned = mutableListOf<PlannedBox>()

        for (i in candidates.indices) {
            val c = candidates[i]
            val origW = max(minBoxW, c.right - c.left)
            val origH = max(minBoxH, c.bottom - c.top)

            // Xác định vùng ngang cho phép mở rộng không va chạm với ô cùng hàng
            var minLeftAllowed = screenMargin
            var maxRightAllowed = screenW - screenMargin

            // Không đè sang ô đã đặt ở bên trái cùng hàng
            for (p in planned) {
                val vOverlap = min(p.bottom, c.bottom) - max(p.top, c.top)
                val minH = max(1f, min(p.bottom - p.top, origH))
                if (vOverlap > minH * 0.35f && p.right <= c.left + dpF(8f)) {
                    minLeftAllowed = max(minLeftAllowed, p.right + gapH)
                }
            }
            // Không đè sang ô gốc chưa đặt ở bên phải cùng hàng
            for (j in i + 1 until candidates.size) {
                val n = candidates[j]
                val vOverlap = min(n.bottom, c.bottom) - max(n.top, c.top)
                val minH = max(1f, min(n.bottom - n.top, origH))
                if (vOverlap > minH * 0.35f && n.left >= c.right - dpF(8f)) {
                    maxRightAllowed = min(maxRightAllowed, n.left - gapH)
                }
            }

            if (maxRightAllowed < minLeftAllowed + minBoxW) {
                minLeftAllowed = screenMargin
                maxRightAllowed = max(minLeftAllowed + minBoxW, screenW - screenMargin)
            }

            val availableW = max(origW + boxPadH * 2f, maxRightAllowed - minLeftAllowed)
            val idealSizePx = min(maxTextPx, max(minSingleLinePx, origH * 0.74f))

            // Tầng 1: Giữ 1 dòng ở cỡ chữ lý tưởng bằng cách mở rộng ngang thông minh
            measurePaint.textSize = idealSizePx
            var chosenSizePx = idealSizePx
            var neededW = measurePaint.measureText(c.text) + boxPadH * 2f + dpF(2f)
            var isWrapped = false

            // Tầng 2: Nếu vượt quá vùng ngang khả dụng -> co nhẹ cỡ chữ tối thiểu 10.5sp để giữ 1 dòng
            if (neededW > availableW) {
                var size = idealSizePx
                var fitSingleLine = false
                while (size > minSingleLinePx) {
                    size = max(minSingleLinePx, size - spF(0.5f))
                    measurePaint.textSize = size
                    val w = measurePaint.measureText(c.text) + boxPadH * 2f + dpF(2f)
                    if (w <= availableW) {
                        chosenSizePx = size
                        neededW = w
                        fitSingleLine = true
                        break
                    }
                }
                if (!fitSingleLine) {
                    isWrapped = true
                    chosenSizePx = minSingleLinePx
                }
            }

            var finalLeft: Float
            var finalRight: Float
            var finalTop = c.top - boxPadV
            var finalBottom: Float

            if (!isWrapped) {
                val targetW = max(origW + boxPadH * 2f, min(neededW, availableW))
                finalLeft = c.left - boxPadH
                finalRight = finalLeft + targetW
                if (finalRight > maxRightAllowed) {
                    finalRight = maxRightAllowed
                    finalLeft = max(minLeftAllowed, finalRight - targetW)
                }
                if (finalLeft < minLeftAllowed) {
                    finalLeft = minLeftAllowed
                    finalRight = min(maxRightAllowed, finalLeft + targetW)
                }
                val boxH = max(minBoxH, max(origH + boxPadV * 2f, chosenSizePx * 1.32f + boxPadV * 2f))
                finalBottom = finalTop + boxH
            } else {
                // Tầng 3: Xuống dòng đầy đủ trong hộp (TUYỆT ĐỐI KHÔNG cắt "...") và tăng opacity nền
                finalLeft = min(max(minLeftAllowed, c.left - boxPadH), max(minLeftAllowed, maxRightAllowed - minBoxW))
                finalRight = min(maxRightAllowed, max(finalLeft + minBoxW, finalLeft + availableW))
                if (finalRight - finalLeft < min(availableW, screenW - screenMargin * 2f) && c.left > minLeftAllowed) {
                    finalLeft = minLeftAllowed
                    finalRight = maxRightAllowed
                }
                val innerW = max(dp(20), (finalRight - finalLeft - boxPadH * 2f).toInt())
                var wrapSize = minSingleLinePx
                measurePaint.textSize = wrapSize
                var wrapLayout = StaticLayout.Builder
                    .obtain(c.text, 0, c.text.length, measurePaint, innerW)
                    .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                    .setLineSpacing(0f, 1.04f)
                    .setIncludePad(false)
                    .build()
                if (wrapLayout.lineCount > 3 && wrapSize > minWrapPx) {
                    wrapSize = minWrapPx
                    measurePaint.textSize = wrapSize
                    wrapLayout = StaticLayout.Builder
                        .obtain(c.text, 0, c.text.length, measurePaint, innerW)
                        .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                        .setLineSpacing(0f, 1.04f)
                        .setIncludePad(false)
                        .build()
                }
                chosenSizePx = wrapSize
                val boxH = max(origH + boxPadV * 2f, wrapLayout.height + boxPadV * 2f)
                finalBottom = finalTop + boxH
            }

            finalTop = finalTop.coerceIn(minTop, max(minTop, maxBottomPx - minBoxH))
            if (finalBottom > maxBottomPx) {
                val h = finalBottom - finalTop
                finalBottom = maxBottomPx
                finalTop = max(minTop, finalBottom - h)
            }

            planned.add(
                PlannedBox(
                    text = c.text,
                    originalText = c.originalText,
                    origLeft = c.left,
                    origTop = c.top,
                    origRight = c.right,
                    origBottom = c.bottom,
                    left = finalLeft,
                    top = finalTop,
                    right = finalRight,
                    bottom = finalBottom,
                    textSizePx = chosenSizePx,
                    isDarkBackground = c.isDarkBackground,
                    isWrapped = isWrapped
                )
            )
        }

        // Chống đè dọc giữa các hộp liền kề sau khi xuống dòng
        for (i in planned.indices) {
            val cur = planned[i]
            val h = max(minBoxH, cur.bottom - cur.top)
            for (k in 0 until i) {
                val prev = planned[k]
                val hOverlap = min(cur.right, prev.right) - max(cur.left, prev.left)
                if (hOverlap > dpF(4f) && cur.top < prev.bottom + gapV && cur.bottom > prev.top) {
                    val shiftedTop = prev.bottom + gapV
                    if (shiftedTop + h <= maxBottomPx) {
                        cur.top = shiftedTop
                        cur.bottom = shiftedTop + h
                    }
                }
            }
        }

        root.visibility = View.VISIBLE
        dismissCopyPopupInternal()
        for (box in planned) {
            val boxW = max(minBoxW.toInt(), (box.right - box.left).toInt())
            val boxH = max(minBoxH.toInt(), (box.bottom - box.top).toInt())
            val innerW = max(1, (boxW - boxPadH * 2f).toInt())

            val boxView = AutoFitBoxView(
                context = appContext,
                text = box.text,
                isDarkBackground = box.isDarkBackground,
                isWrapped = box.isWrapped,
                innerWidth = innerW,
                textSizePx = box.textSizePx,
                padH = boxPadH,
                padV = boxPadV
            )

            // Chỉ hoạt động khi đang ở chế độ Copy (FLAG_NOT_TOUCHABLE đã được gỡ).
            // Chạm nhẹ không copy nhầm; nhấn giữ đủ 500ms mới rung và mở mini popup [Copy Gốc | Copy Dịch].
            var downRawX = 0f
            var downRawY = 0f
            var longPressFired = false
            val longPressRunnable = Runnable {
                try {
                    if (isCopyMode && boxView.isAttachedToWindow) {
                        longPressFired = true
                        runCatching {
                            boxView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        }
                        dismissCopyPopupInternal()
                        highlightedBoxView = boxView
                        boxView.setCopyHighlighted(true)
                        showCopyMiniPopupInternal(
                            anchorBox = box,
                            origText = box.originalText,
                            transText = box.text,
                            offsetX = offsetX,
                            offsetY = offsetY
                        )
                    }
                } catch (err: Throwable) {
                    Log.e(TAG, "Lỗi longPressRunnable CopyMode", err)
                }
            }
            boxView.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) = Unit
                override fun onViewDetachedFromWindow(v: View) {
                    mainHandler.removeCallbacks(longPressRunnable)
                }
            })
            boxView.setOnTouchListener { _, event ->
                if (!isCopyMode) return@setOnTouchListener false
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        dismissCopyPopupInternal()
                        downRawX = event.rawX
                        downRawY = event.rawY
                        longPressFired = false
                        mainHandler.removeCallbacks(longPressRunnable)
                        mainHandler.postDelayed(longPressRunnable, LONG_PRESS_COPY_MS)
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dist = kotlin.math.hypot(
                            (event.rawX - downRawX).toDouble(),
                            (event.rawY - downRawY).toDouble()
                        )
                        if (dist > touchSlop) {
                            mainHandler.removeCallbacks(longPressRunnable)
                        }
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        mainHandler.removeCallbacks(longPressRunnable)
                        true
                    }
                    else -> false
                }
            }

            val lp = FrameLayout.LayoutParams(boxW, boxH).apply {
                gravity = Gravity.TOP or Gravity.START
                leftMargin = (box.left - offsetX).toInt()
                topMargin = (box.top - offsetY).toInt()
            }

            boxView.alpha = 0f
            root.addView(boxView, lp)
            newBoxViews.add(boxView)
            boxView.animate().alpha(1f).setDuration(110L).start()
        }

        // Swap mượt: xóa view cũ sau khi đã thêm view mới vào cùng boxesRoot (0 WindowManager IPC!)
        for (old in oldBoxViews) {
            root.removeView(old)
        }
        boxViews.clear()
        boxViews.addAll(newBoxViews)
        lastRenderedSignature = newSignature
    }

    private fun removeBoxViewsInternal() {
        exitCopyModeInternal(notifyCallback = true, resumeStatus = false)
        boxesRoot?.removeAllViews()
        boxViews.clear()
        lastRenderedSignature = ""
        updateCopyButtonVisuals()
    }

    private fun safeRemoveView(view: View) {
        try {
            if (!view.isAttachedToWindow && view.parent == null) return
            windowManager.removeViewImmediate(view)
        } catch (err: IllegalArgumentException) {
            Log.w(TAG, "View đã bị gỡ trước đó: ${err.message}")
        } catch (err: Throwable) {
            try {
                if (view.isAttachedToWindow || view.parent != null) {
                    windowManager.removeView(view)
                }
            } catch (err2: Throwable) {
                Log.e(TAG, "Lỗi safeRemoveView", err2)
            }
        }
    }

    private fun baseOverlayLayoutParams(
        width: Int,
        height: Int,
        gravity: Int,
        x: Int,
        y: Int
    ): WindowManager.LayoutParams {
        return WindowManager.LayoutParams(
            width,
            height,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            this.gravity = gravity
            this.x = x
            this.y = y
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
    }

    private fun createRowButton(
        label: String,
        bgHex: String?,
        textHex: String,
        onClick: () -> Unit
    ): TextView {
        return TextView(appContext).apply {
            text = label
            isSingleLine = true
            maxLines = 1
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor(textHex))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(2), 0, dp(2), 0)
            background = if (bgHex != null) roundedBg(bgHex, 999f) else null
            attachSpringPress(this)
            setOnClickListener { onClick() }
        }
    }

    private fun attachSpringPress(view: View) {
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.animate()
                        .scaleX(0.94f)
                        .scaleY(0.94f)
                        .setDuration(90L)
                        .start()
                }
                MotionEvent.ACTION_UP,
                MotionEvent.ACTION_CANCEL -> {
                    v.animate()
                        .scaleX(1.0f)
                        .scaleY(1.0f)
                        .setDuration(200L)
                        .setInterpolator(OvershootInterpolator(1.6f))
                        .start()
                }
            }
            false
        }
    }

    private fun createLangTab(label: String, onClick: () -> Unit): TextView =
        TextView(appContext).apply {
            text = label
            isSingleLine = true
            maxLines = 1
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#A1A1AA"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(2), 0, dp(2), 0)
            attachSpringPress(this)
            setOnClickListener { onClick() }
        }

    private fun updateLangPairVisuals(animate: Boolean) {
        val zhSelected = currentSourceLang != "en"
        btnLangZh?.setTextColor(
            Color.parseColor(if (zhSelected) "#FFFFFF" else "#A1A1AA")
        )
        btnLangEn?.setTextColor(
            Color.parseColor(if (!zhSelected) "#FFFFFF" else "#A1A1AA")
        )
        val changed = lastAnimatedSourceLang != currentSourceLang
        lastAnimatedSourceLang = currentSourceLang
        if (animate && !changed && langSlideXAnim?.isRunning == true) return
        animateLangSlidingIndicator(toZh = zhSelected, animate = animate && changed)
    }

    private fun animateLangSlidingIndicator(toZh: Boolean, animate: Boolean) {
        val ind = langSlidingIndicator ?: return
        val targetView = (if (toZh) btnLangZh else btnLangEn) ?: return
        if (targetView.width <= 0) return

        val targetX = targetView.left.toFloat()
        val targetW = targetView.width
        val lp = ind.layoutParams ?: return

        if (!animate) {
            langSlideXAnim?.cancel()
            langSlideScaleAnim?.cancel()
            lp.width = targetW
            ind.layoutParams = lp
            ind.translationX = targetX
            ind.scaleX = 1f
            return
        }

        val startW = lp.width.coerceAtLeast(1)
        if (startW != targetW) {
            ValueAnimator.ofInt(startW, targetW).apply {
                duration = 200L
                addUpdateListener { anim ->
                    val w = anim.animatedValue as Int
                    val curLp = ind.layoutParams ?: return@addUpdateListener
                    if (curLp.width != w) {
                        curLp.width = w
                        ind.layoutParams = curLp
                    }
                }
                start()
            }
        }

        langSlideXAnim?.cancel()
        langSlideXAnim = SpringAnimation(ind, DynamicAnimation.TRANSLATION_X, targetX).apply {
            spring = SpringForce(targetX).apply {
                dampingRatio = 0.62f
                stiffness = 380f
            }
            start()
        }

        langSlideScaleAnim?.cancel()
        ind.animate().scaleX(1.12f).setDuration(65L).withEndAction {
            langSlideScaleAnim = SpringAnimation(ind, DynamicAnimation.SCALE_X, 1f).apply {
                spring = SpringForce(1f).apply {
                    dampingRatio = 0.62f
                    stiffness = 380f
                }
                start()
            }
        }.start()
    }

    private fun createMiniDockIcon(
        label: String,
        bgHex: String,
        textHex: String,
        textSp: Float,
        onClick: () -> Unit
    ): TextView = TextView(appContext).apply {
        text = label
        isSingleLine = true
        gravity = Gravity.CENTER
        setTextColor(Color.parseColor(textHex))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, textSp)
        setTypeface(typeface, Typeface.BOLD)
        background = roundedBg(bgHex, 999f)
        attachSpringPress(this)
        setOnClickListener { onClick() }
    }

    private fun updateDockButtonsVisuals() {
        dockPauseBtn?.apply {
            text = if (isPausedUi) "▶" else "⏸"
            background = roundedBg(if (isPausedUi) "#38F59E0B" else "#383B82F6", 999f)
        }
        dockExpandBtn?.text = if (dockState == PillDockState.DOCK_LEFT) ">" else "<"
    }

    private fun updateModeToggleVisuals(activeMode: TranslationMode) {
        val fastSelected = activeMode == TranslationMode.FAST_MLKIT
        btnFast?.apply {
            setTextColor(if (fastSelected) Color.parseColor("#FFFFFF") else Color.parseColor("#A1A1AA"))
            background = null
        }
        btnDeep?.apply {
            setTextColor(if (!fastSelected) Color.parseColor("#FFFFFF") else Color.parseColor("#A1A1AA"))
            background = null
        }
        val changed = lastAnimatedMode != activeMode
        lastAnimatedMode = activeMode
        if (changed || slideXAnim?.isRunning != true) {
            animateSlidingIndicator(toFast = fastSelected, animate = changed)
        }
        updateDockButtonsVisuals()
    }

    private fun animateSlidingIndicator(toFast: Boolean, animate: Boolean) {
        val ind = modeSlidingIndicator ?: return
        val targetView = (if (toFast) btnFast else btnDeep) ?: return
        if (targetView.width <= 0) return

        val targetX = targetView.left.toFloat()
        val targetW = targetView.width
        val lp = ind.layoutParams ?: return

        if (!animate) {
            slideXAnim?.cancel()
            slideScaleAnim?.cancel()
            lp.width = targetW
            ind.layoutParams = lp
            ind.translationX = targetX
            ind.scaleX = 1f
            return
        }

        // Chiều rộng khớp nút đích mượt mà
        val startW = lp.width.coerceAtLeast(1)
        if (startW != targetW) {
            ValueAnimator.ofInt(startW, targetW).apply {
                duration = 200L
                addUpdateListener { anim ->
                    val w = anim.animatedValue as Int
                    val curLp = ind.layoutParams ?: return@addUpdateListener
                    if (curLp.width != w) {
                        curLp.width = w
                        ind.layoutParams = curLp
                    }
                }
                start()
            }
        }

        // Trượt đàn hồi bằng SpringAnimation (~220-260ms)
        slideXAnim?.cancel()
        slideXAnim = SpringAnimation(ind, DynamicAnimation.TRANSLATION_X, targetX).apply {
            spring = SpringForce(targetX).apply {
                dampingRatio = 0.62f
                stiffness = 380f
            }
            start()
        }

        // Giãn nhẹ chiều rộng (scaleX 1.12f) giữa quãng đường rồi nảy đàn hồi về 1.0f
        slideScaleAnim?.cancel()
        ind.animate().scaleX(1.12f).setDuration(65L).withEndAction {
            slideScaleAnim = SpringAnimation(ind, DynamicAnimation.SCALE_X, 1f).apply {
                spring = SpringForce(1f).apply {
                    dampingRatio = 0.62f
                    stiffness = 380f
                }
                start()
            }
        }.start()
    }

    private fun updateAutoScrollVisuals(enabled: Boolean) {
        btnAutoScroll?.apply {
            setTextColor(if (enabled) Color.parseColor("#FFFFFF") else Color.parseColor("#A1A1AA"))
            background = if (enabled) roundedBg("#38FFFFFF", 999f) else null
            if (enabled) animateActivePill(this)
        }
        updateDockButtonsVisuals()
    }

    private fun animateActivePill(view: View) {
        view.scaleX = 0.94f
        view.scaleY = 0.94f
        view.alpha = 0.78f
        view.animate()
            .scaleX(1f)
            .scaleY(1f)
            .alpha(1f)
            .setDuration(140L)
            .start()
    }

    private fun copyToClipboard(label: String, content: String?, toastMsg: String) {
        val safeText = content?.trim()
        if (safeText.isNullOrBlank()) return

        val action = Runnable {
            try {
                val cm = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                if (cm == null) {
                    Log.e(TAG, "ClipboardManager null")
                    Toast.makeText(appContext, "Không thể truy cập Clipboard.", Toast.LENGTH_SHORT).show()
                    return@Runnable
                }
                val clip = ClipData.newPlainText(label.ifBlank { "SestoTrans" }, safeText)
                cm.setPrimaryClip(clip)
                Toast.makeText(appContext, toastMsg, Toast.LENGTH_SHORT).show()
            } catch (err: Throwable) {
                Log.e(TAG, "Lỗi copyToClipboard trên HyperOS", err)
                runCatching {
                    Toast.makeText(
                        appContext,
                        "Không thể copy (HyperOS chặn hoặc lỗi hệ thống).",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }

        if (Looper.myLooper() == Looper.getMainLooper()) {
            action.run()
        } else {
            mainHandler.post(action)
        }
    }

    private fun previewSnippet(text: String): String {
        val single = text.replace("\n", " ").trim()
        return if (single.length > 36) "${single.take(36)}…" else single
    }

    private fun fallbackStatusBarHeightPx(): Int {
        val resId = appContext.resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (resId > 0) appContext.resources.getDimensionPixelSize(resId) else dp(28)
    }

    private fun roundedBg(hexColor: String, radiusDp: Float): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpF(radiusDp)
            setColor(Color.parseColor(hexColor))
        }
    }

    private fun weightedButtonParams(weight: Float, endDp: Int): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            0,
            dp(33),
            weight
        ).apply {
            if (endDp > 0) marginEnd = dp(endDp)
        }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            appContext.resources.displayMetrics
        ).toInt()

    private fun spF(value: Float): Float =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP,
            value,
            appContext.resources.displayMetrics
        )

    private fun dpF(value: Float): Float =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value,
            appContext.resources.displayMetrics
        )

    companion object {
        private const val TAG = "OverlayController"
        private const val LONG_PRESS_COPY_MS = 500L
    }
}

/**
 * Segmented FrameLayout cho [Nhanh | AI] cho phép vuốt ngón tay trực tiếp để kéo giọt kính trượt.
 */
private class ModeSlideFrameLayout(
    context: Context,
    private val touchSlop: Int,
    private val onSlideDrag: (Float) -> Unit,
    private val onSlideRelease: () -> Unit
) : FrameLayout(context) {

    private var downX = 0f
    private var lastX = 0f
    private var isSliding = false

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.rawX
                lastX = ev.rawX
                isSliding = false
            }
            MotionEvent.ACTION_MOVE -> {
                if (kotlin.math.abs(ev.rawX - downX) > touchSlop) {
                    isSliding = true
                    lastX = ev.rawX
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                isSliding = false
            }
        }
        return super.onInterceptTouchEvent(ev)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                if (isSliding) {
                    val dx = event.rawX - lastX
                    lastX = event.rawX
                    onSlideDrag(dx)
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (isSliding) {
                    isSliding = false
                    onSlideRelease()
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}

/**
 * Container cho viên thuốc thu gọn siêu nhỏ [ ✕ | ⏸ | > ] hỗ trợ kéo trượt dọc/ngang
 * mà vẫn để các nút bấm bên trong nhận short tap bình thường.
 */
private class DraggableDockPill(
    context: Context,
    private val touchSlop: Int,
    private val onDragStart: () -> Int,
    private val onDragMoveY: (Int) -> Unit,
    private val onDragEndRawX: (Float) -> Unit
) : FrameLayout(context) {

    private var downRawX = 0f
    private var downRawY = 0f
    private var startParamY = 0
    private var isDragging = false

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = ev.rawX
                downRawY = ev.rawY
                startParamY = onDragStart()
                isDragging = false
            }
            MotionEvent.ACTION_MOVE -> {
                val dist = kotlin.math.hypot(
                    (ev.rawX - downRawX).toDouble(),
                    (ev.rawY - downRawY).toDouble()
                )
                if (dist > touchSlop) {
                    isDragging = true
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                isDragging = false
            }
        }
        return super.onInterceptTouchEvent(ev)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                if (isDragging) {
                    val dy = (event.rawY - downRawY).toInt()
                    onDragMoveY(startParamY + dy)
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (isDragging) {
                    isDragging = false
                    onDragEndRawX(event.rawX)
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                isDragging = false
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}

/**
 * View đại diện cho 1 hộp bản dịch thông minh:
 * - TUYỆT ĐỐI KHÔNG cắt chữ bằng "..." (không dùng ellipsize).
 * - Khi phải xuống dòng (isWrapped = true), tăng độ đặc nền để che sạch chữ gốc phía sau.
 */
private class AutoFitBoxView(
    context: Context,
    text: String,
    isDarkBackground: Boolean,
    isWrapped: Boolean,
    innerWidth: Int,
    textSizePx: Float,
    private val padH: Float,
    private val padV: Float
) : View(context) {

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = when {
            isDarkBackground && isWrapped -> Color.parseColor("#F50F172A")
            isDarkBackground -> Color.parseColor("#EA0F172A")
            isWrapped -> Color.parseColor("#F8FFFFFF")
            else -> Color.parseColor("#F2FFFFFF")
        }
        style = Paint.Style.FILL
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = if (isDarkBackground) Color.parseColor("#6638BDF8") else Color.parseColor("#380F172A")
        style = Paint.Style.STROKE
        strokeWidth = dpF(0.8f)
    }
    private val defaultBorderColor = borderPaint.color
    private val defaultStrokeWidth = dpF(0.8f)

    fun setCopyHighlighted(highlighted: Boolean) {
        if (highlighted) {
            borderPaint.color = Color.parseColor("#22D3EE")
            borderPaint.strokeWidth = dpF(1.8f)
        } else {
            borderPaint.color = defaultBorderColor
            borderPaint.strokeWidth = defaultStrokeWidth
        }
        invalidate()
    }
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = if (isDarkBackground) Color.parseColor("#F8FAFC") else Color.parseColor("#0F172A")
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
        textSize = textSizePx
    }

    private val cornerRadius = dpF(4f)
    private val rectF = RectF()
    private val layout: StaticLayout = StaticLayout.Builder
        .obtain(text, 0, text.length, textPaint, max(1, innerWidth))
        .setAlignment(Layout.Alignment.ALIGN_NORMAL)
        .setLineSpacing(0f, 1.04f)
        .setIncludePad(false)
        .setMaxLines(Int.MAX_VALUE)
        .build()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) return

        val strokeHalf = borderPaint.strokeWidth * 0.5f
        rectF.set(strokeHalf, strokeHalf, width - strokeHalf, height - strokeHalf)
        canvas.drawRoundRect(rectF, cornerRadius, cornerRadius, bgPaint)
        canvas.drawRoundRect(rectF, cornerRadius, cornerRadius, borderPaint)

        canvas.save()
        canvas.clipRect(rectF)
        val drawX = padH
        val drawY = max(padV * 0.5f, (height - layout.height) * 0.5f)
        canvas.translate(drawX, drawY)
        layout.draw(canvas)
        canvas.restore()
    }

    private fun dpF(value: Float): Float =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value,
            resources.displayMetrics
        )
}

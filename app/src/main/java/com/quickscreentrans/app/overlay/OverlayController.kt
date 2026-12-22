package com.quickscreentrans.app.overlay

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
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
import android.view.ViewOutlineProvider
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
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
    private val onSwitchMode: (TranslationMode) -> Unit,
    private val onToggleLangPair: (String) -> Unit,
    private val onToggleAutoScroll: (Boolean) -> Unit,
    private val onStopPause: () -> Unit,
    private val onDismissed: () -> Unit,
    private val onPassThroughGesture: (Float, Float, Float, Float, Long) -> Unit
) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val windowManager =
        appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val touchSlop = ViewConfiguration.get(appContext).scaledTouchSlop

    private var pillRoot: View? = null
    private var pillLayoutParams: WindowManager.LayoutParams? = null
    private val boxViews = mutableListOf<View>()

    private var expandedPillContainer: View? = null
    private var compactIslandContainer: View? = null
    private var compactModeLabel: TextView? = null
    private var compactScrollDot: View? = null

    private var btnFast: TextView? = null
    private var btnDeep: TextView? = null
    private var btnAutoScroll: TextView? = null
    private var btnStop: TextView? = null
    private var copyBtn: TextView? = null
    private var btnLangPair: TextView? = null
    private var statusBadge: TextView? = null
    private var loadingSpinner: ProgressBar? = null
    private var errorBanner: TextView? = null

    private var isIslandCollapsed: Boolean = false
    private var currentMode: TranslationMode = TranslationMode.FAST_MLKIT
    private var currentSourceLang: String = if (initialSourceLang == "en") "en" else "zh"
    private var autoScrollEnabled: Boolean = false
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

    fun showIdlePill(mode: TranslationMode, statusMessage: String) {
        mainHandler.post {
            if (!Settings.canDrawOverlays(appContext)) return@post
            currentMode = mode
            ensurePillAttached()
            pillRoot?.visibility = View.VISIBLE
            removeBoxViewsInternal()
            updateIslandVisibility()
            updateModeToggleVisuals(mode)
            updateLangPairVisuals()
            updateAutoScrollVisuals(autoScrollEnabled)
            loadingSpinner?.visibility = View.GONE
            errorBanner?.visibility = View.GONE
            statusBadge?.text = statusMessage
            copyBtn?.isEnabled = false
            copyBtn?.alpha = 0.45f
            bringPillToFrontInternal()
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

            currentMode = mode
            ensurePillAttached()
            pillRoot?.visibility = View.VISIBLE
            updateIslandVisibility()
            updateModeToggleVisuals(mode)
            updateLangPairVisuals()
            updateAutoScrollVisuals(autoScrollEnabled)
            loadingSpinner?.visibility = View.VISIBLE
            statusBadge?.text = if (mode == TranslationMode.DEEP_GEMINI) "Đang dịch AI..." else "Đang dịch..."
            errorBanner?.visibility = View.GONE
            errorBanner?.text = statusMessage
            copyBtn?.isEnabled = false
            copyBtn?.alpha = 0.45f
            bringPillToFrontInternal()
        }
    }

    fun showResult(result: TranslationResult, excludeBottomScreenPx: Int? = null) {
        mainHandler.post {
            if (!Settings.canDrawOverlays(appContext)) return@post
            ensurePillAttached()
            pillRoot?.visibility = View.VISIBLE

            currentMode = result.mode
            lastTranslatedText = if (result.isError) "" else result.translatedText

            updateIslandVisibility()
            updateModeToggleVisuals(result.mode)
            updateLangPairVisuals()
            updateAutoScrollVisuals(autoScrollEnabled)
            loadingSpinner?.visibility = View.GONE

            val srcName = SupportedLanguages.displayName(result.detectedSourceLang)
            val dstName = SupportedLanguages.displayName(result.targetLang)
            val timeSec = String.format("%.1fs", result.elapsedMs / 1000.0)
            if (result.isError) {
                statusBadge?.text = "Lỗi dịch"
                errorBanner?.text = result.translatedText
                errorBanner?.visibility = View.VISIBLE
                removeBoxViewsInternal()
            } else {
                statusBadge?.text = "$srcName → $dstName • $timeSec"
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

            // Đảm bảo thanh Floating Pill luôn nằm ở lớp trên cùng (top Z-order)
            bringPillToFrontInternal()

            val canCopy = lastTranslatedText.isNotBlank()
            copyBtn?.isEnabled = canCopy
            copyBtn?.alpha = if (canCopy) 1f else 0.45f
        }
    }

    fun clearBoxesOnly() {
        mainHandler.post {
            removeBoxViewsInternal()
        }
    }

    fun setPillVisible(visible: Boolean) {
        mainHandler.post {
            pillRoot?.visibility = if (visible) View.VISIBLE else View.INVISIBLE
        }
    }

    fun setBoxesTouchable(touchable: Boolean) {
        mainHandler.post {
            for (v in boxViews) {
                val lp = v.layoutParams as? WindowManager.LayoutParams ?: continue
                val newFlags = if (touchable) {
                    lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                } else {
                    lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                }
                if (newFlags != lp.flags) {
                    lp.flags = newFlags
                    runCatching {
                        windowManager.updateViewLayout(v, lp)
                    }.onFailure { err ->
                        Log.e(TAG, "Lỗi updateViewLayout box", err)
                    }
                }
            }
        }
    }

    fun setAutoScrollState(enabled: Boolean) {
        mainHandler.post {
            autoScrollEnabled = enabled
            updateAutoScrollVisuals(enabled)
        }
    }

    fun dismiss() {
        mainHandler.post {
            removeBoxViewsInternal()
            val pill = pillRoot
            if (pill != null) {
                safeRemoveView(pill)
                pillRoot = null
                pillLayoutParams = null
            }
            expandedPillContainer = null
            compactIslandContainer = null
            compactModeLabel = null
            compactScrollDot = null
            isIslandCollapsed = false
            btnFast = null
            btnDeep = null
            btnAutoScroll = null
            btnStop = null
            copyBtn = null
            btnLangPair = null
            statusBadge = null
            loadingSpinner = null
            errorBanner = null
            autoScrollEnabled = false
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
        val measuredPill = pillRoot?.height ?: 0
        return max(statusBar + dp(88), statusBar + measuredPill + dp(10))
    }

    fun getPillExclusionRect(): Rect? {
        val bounds = windowManager.currentWindowMetrics.bounds
        return Rect(0, 0, bounds.width(), getTopExclusionPx())
    }

    private fun ensurePillAttached() {
        if (pillRoot != null) return

        val screenW = windowManager.currentWindowMetrics.bounds.width()
        val pillWidth = min(max(dp(280), screenW - dp(16)), dp(380))

        val topColumn = LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }

        // === 1. Trạng thái KÉO DÀI (2-row Liquid Glass Dynamic Island — 0 cắt chữ) ===
        val expandedGlass = LiquidGlassContainer(appContext, radiusDp = 24f).apply {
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
            label = "«",
            bgHex = "#2EFFFFFF",
            textHex = "#F8FAFC"
        ) {
            isIslandCollapsed = true
            updateIslandVisibility()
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
            bgHex = "#3DFB7185",
            textHex = "#FECDD3"
        ) {
            autoScrollEnabled = false
            updateAutoScrollVisuals(false)
            loadingSpinner?.visibility = View.GONE
            removeBoxViewsInternal()
            statusBadge?.text = "Đã tạm dừng"
            errorBanner?.visibility = View.GONE
            onStopPause()
            Toast.makeText(appContext, "Đã tạm dừng dịch", Toast.LENGTH_SHORT).show()
        }

        copyBtn = createRowButton(
            label = "Copy",
            bgHex = "#CC22D3EE",
            textHex = "#04101E"
        ) {
            if (lastTranslatedText.isNotBlank()) {
                copyToClipboard("QuickScreenTrans", lastTranslatedText, "Đã copy toàn bộ bản dịch")
            }
        }

        val closeBtn = createRowButton(
            label = "✕",
            bgHex = "#52475569",
            textHex = "#F8FAFC"
        ) { dismiss() }

        row1.addView(collapseBtn, weightedButtonParams(0.70f, 3))
        row1.addView(btnFast, weightedButtonParams(1.18f, 3))
        row1.addView(btnDeep, weightedButtonParams(0.78f, 3))
        row1.addView(btnAutoScroll, weightedButtonParams(1.05f, 3))
        row1.addView(btnStop, weightedButtonParams(1.05f, 3))
        row1.addView(copyBtn, weightedButtonParams(1.05f, 3))
        row1.addView(closeBtn, weightedButtonParams(0.76f, 0))

        // Đường kẻ mảnh phân cách 2 hàng
        val divider = View(appContext).apply {
            setBackgroundColor(Color.WHITE)
            alpha = 0.16f
        }

        // Hàng 2: Nút đổi nhanh cặp ngôn ngữ + dải trạng thái mảnh đủ rộng
        val row2 = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(2), dp(10), dp(4))
        }

        btnLangPair = TextView(appContext).apply {
            text = langPairLabel(currentSourceLang)
            isSingleLine = true
            maxLines = 1
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#E0F2FE"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(8), 0, dp(8), 0)
            background = roundedBg("#2EFFFFFF", 999f)
            attachSpringPress(this)
            setOnClickListener {
                currentSourceLang = if (currentSourceLang == "en") "zh" else "en"
                updateLangPairVisuals()
                onToggleLangPair(currentSourceLang)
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
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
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
            btnLangPair,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(24)
            )
        )
        row2.addView(
            statusGroup,
            LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1f
            ).apply { marginStart = dp(8) }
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
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(30))
        )

        expandedGlass.addView(
            twoRowContent,
            FrameLayout.LayoutParams(pillWidth, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        expandedPillContainer = expandedGlass

        // === 2. Trạng thái THU GỌN (Compact Dynamic Island) ===
        val compactGlass = LiquidGlassContainer(appContext, radiusDp = 999f).apply {
            visibility = View.GONE
            elevation = dpF(16f)
        }

        val compactRow = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(40)
            setPadding(dp(12), dp(3), dp(6), dp(3))
        }

        val expandArea = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(4), dp(10), dp(4))
            setOnClickListener {
                isIslandCollapsed = false
                updateIslandVisibility()
            }
        }
        attachSpringPress(expandArea)

        compactScrollDot = View(appContext).apply {
            background = roundedBg("#38BDF8", 999f)
        }
        compactModeLabel = TextView(appContext).apply {
            text = "Nhanh"
            isSingleLine = true
            maxLines = 1
            setTextColor(Color.parseColor("#F8FAFC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTypeface(typeface, Typeface.BOLD)
        }
        val expandHint = TextView(appContext).apply {
            text = "Mở »"
            isSingleLine = true
            maxLines = 1
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        }

        expandArea.addView(
            compactScrollDot,
            LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(7) }
        )
        expandArea.addView(
            compactModeLabel,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(8) }
        )
        expandArea.addView(
            expandHint,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )

        val compactCloseBtn = TextView(appContext).apply {
            text = "✕"
            isSingleLine = true
            maxLines = 1
            gravity = Gravity.CENTER
            minWidth = dp(36)
            minimumWidth = dp(36)
            setTextColor(Color.parseColor("#F8FAFC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(typeface, Typeface.BOLD)
            background = roundedBg("#52475569", 999f)
            attachSpringPress(this)
            setOnClickListener { dismiss() }
        }

        compactRow.addView(
            expandArea,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        compactRow.addView(
            compactCloseBtn,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(32)
            )
        )
        compactGlass.addView(
            compactRow,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        compactIslandContainer = compactGlass

        topColumn.addView(
            expandedGlass,
            LinearLayout.LayoutParams(pillWidth, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        topColumn.addView(
            compactGlass,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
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
            updateLangPairVisuals()
        }.onFailure { err ->
            Toast.makeText(
                appContext,
                "Không thể hiển thị thanh nổi: ${err.localizedMessage}",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun updateIslandVisibility() {
        expandedPillContainer?.visibility = if (isIslandCollapsed) View.GONE else View.VISIBLE
        compactIslandContainer?.visibility = if (isIslandCollapsed) View.VISIBLE else View.GONE
    }

    private fun bringPillToFrontInternal() {
        val pill = pillRoot ?: return
        val params = pillLayoutParams ?: return
        try {
            if (pill.isAttachedToWindow || pill.parent != null) {
                windowManager.removeViewImmediate(pill)
            }
            windowManager.addView(pill, params)
        } catch (err: Throwable) {
            Log.e(TAG, "Lỗi bringPillToFrontInternal", err)
        }
    }

    private fun attachBoxViewsInternal(
        blocks: List<TranslatedBlock>,
        srcWidth: Int,
        srcHeight: Int,
        excludeBottomScreenPx: Int? = null
    ) {
        removeBoxViewsInternal()
        if (blocks.isEmpty()) return

        val bounds = windowManager.currentWindowMetrics.bounds
        val screenW = bounds.width()
        val screenH = bounds.height()
        if (screenW <= 0 || screenH <= 0) return

        val scaleX = if (srcWidth > 0) screenW.toFloat() / srcWidth.toFloat() else 1f
        val scaleY = if (srcHeight > 0) screenH.toFloat() / srcHeight.toFloat() else 1f
        val topExclusion = getTopExclusionPx().toFloat()
        val margin = dpF(2f)
        val boxPadH = dpF(3f)
        val boxPadV = dpF(2f)
        val minBoxW = dpF(22f)
        val minBoxH = dpF(16f)
        val maxBottomPx = if (excludeBottomScreenPx != null && excludeBottomScreenPx > topExclusion) {
            excludeBottomScreenPx.toFloat()
        } else {
            screenH - margin
        }

        for (block in blocks) {
            val text = block.translatedText.trim()
            if (text.isEmpty()) continue

            val origTop = block.boundingBox.top * scaleY
            val origBottom = block.boundingBox.bottom * scaleY

            // Tuyệt đối không vẽ hộp chữ nào xâm phạm vùng StatusBar + Floating Pill hoặc bàn phím ảo (IME)
            if (origBottom <= topExclusion + minBoxH * 0.5f || origTop < topExclusion) {
                continue
            }
            if (excludeBottomScreenPx != null &&
                (origBottom > excludeBottomScreenPx || origTop >= excludeBottomScreenPx)
            ) {
                continue
            }

            var left = block.boundingBox.left * scaleX - boxPadH
            var top = origTop - boxPadV
            var right = block.boundingBox.right * scaleX + boxPadH
            var bottom = origBottom + boxPadV

            if (right - left < minBoxW) {
                val cx = (left + right) * 0.5f
                left = cx - minBoxW * 0.5f
                right = cx + minBoxW * 0.5f
            }
            if (bottom - top < minBoxH) {
                val cy = (top + bottom) * 0.5f
                top = cy - minBoxH * 0.5f
                bottom = cy + minBoxH * 0.5f
            }

            val minTop = topExclusion + margin
            val safeMaxBottom = max(minTop + minBoxH, maxBottomPx)
            left = left.coerceIn(margin, max(margin, screenW - margin - minBoxW))
            top = top.coerceIn(minTop, max(minTop, safeMaxBottom - minBoxH))
            right = right.coerceIn(left + minBoxW, screenW - margin)
            bottom = bottom.coerceIn(top + minBoxH, safeMaxBottom)

            // Khóa chặt kích thước khung overlay theo boundingBox gốc (+ padding nhỏ 2–3dp)
            val boxW = max(minBoxW.toInt(), (right - left).toInt())
            val boxH = max(minBoxH.toInt(), (bottom - top).toInt())
            val finalH = min(boxH, (safeMaxBottom - top).toInt().coerceAtLeast(minBoxH.toInt()))
            val innerW = max(1, (boxW - boxPadH * 2f).toInt())
            val innerH = max(1f, finalH - boxPadV * 2f)

            val boxView = AutoFitBoxView(
                context = appContext,
                text = text,
                isDarkBackground = block.isDarkBackground,
                innerWidth = innerW,
                targetInnerHeight = innerH,
                padH = boxPadH,
                padV = boxPadV
            )

            // Chạm thường (< 500ms) hoặc kéo cuộn: chuyển tiếp xuyên thẳng xuống app bên dưới.
            // Chỉ khi NHẤN GIỮ đủ 500ms mới rung phản hồi nhẹ và copy bản dịch vào Clipboard.
            var downRawX = 0f
            var downRawY = 0f
            var lastRawX = 0f
            var lastRawY = 0f
            var downTimeMs = 0L
            var longPressFired = false
            var movedBeyondSlop = false

            val longPressRunnable = Runnable {
                try {
                    if (!movedBeyondSlop && boxView.isAttachedToWindow) {
                        longPressFired = true
                        try {
                            boxView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        } catch (hErr: Throwable) {
                            Log.w(TAG, "Bỏ qua lỗi HapticFeedback", hErr)
                        }
                        copyToClipboard(
                            label = "QuickScreenTrans-VI",
                            content = block.translatedText,
                            toastMsg = "Đã copy: ${previewSnippet(block.translatedText)}"
                        )
                    }
                } catch (err: Throwable) {
                    Log.e(TAG, "Lỗi trong longPressRunnable", err)
                }
            }

            // Hủy callback ngay khi view bị gỡ khỏi WindowManager để tránh đụng view đã chết
            boxView.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) = Unit
                override fun onViewDetachedFromWindow(v: View) {
                    mainHandler.removeCallbacks(longPressRunnable)
                }
            })

            boxView.setOnTouchListener { v, event ->
                try {
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            downRawX = event.rawX
                            downRawY = event.rawY
                            lastRawX = event.rawX
                            lastRawY = event.rawY
                            downTimeMs = event.downTime
                            longPressFired = false
                            movedBeyondSlop = false
                            mainHandler.removeCallbacks(longPressRunnable)
                            mainHandler.postDelayed(longPressRunnable, LONG_PRESS_COPY_MS)
                            true
                        }
                        MotionEvent.ACTION_MOVE -> {
                            lastRawX = event.rawX
                            lastRawY = event.rawY
                            val dist = kotlin.math.hypot(
                                (lastRawX - downRawX).toDouble(),
                                (lastRawY - downRawY).toDouble()
                            )
                            if (dist > touchSlop) {
                                movedBeyondSlop = true
                                mainHandler.removeCallbacks(longPressRunnable)
                            }
                            true
                        }
                        MotionEvent.ACTION_UP -> {
                            mainHandler.removeCallbacks(longPressRunnable)
                            lastRawX = event.rawX
                            lastRawY = event.rawY
                            val elapsed = (event.eventTime - downTimeMs).coerceAtLeast(40L)
                            if (!longPressFired) {
                                onPassThroughGesture(downRawX, downRawY, lastRawX, lastRawY, elapsed)
                            } else {
                                v.performClick()
                            }
                            true
                        }
                        MotionEvent.ACTION_CANCEL -> {
                            mainHandler.removeCallbacks(longPressRunnable)
                            true
                        }
                        else -> false
                    }
                } catch (err: Throwable) {
                    mainHandler.removeCallbacks(longPressRunnable)
                    Log.e(TAG, "Lỗi trong onTouchListener box overlay", err)
                    false
                }
            }

            val params = baseOverlayLayoutParams(
                width = boxW,
                height = finalH,
                gravity = Gravity.TOP or Gravity.START,
                x = left.toInt(),
                y = top.toInt()
            ).apply {
                // Để các hộp chữ dịch hoàn toàn xuyên chạm (pass-through) xuống Taobao / app bên dưới
                flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            }

            runCatching {
                windowManager.addView(boxView, params)
                boxViews.add(boxView)
            }.onFailure { err ->
                Log.e(TAG, "Lỗi addView box overlay", err)
            }
        }
    }

    private fun removeBoxViewsInternal() {
        for (v in boxViews) {
            safeRemoveView(v)
        }
        boxViews.clear()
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

    private fun langPairLabel(sourceLang: String): String =
        if (sourceLang == "en") "Anh → Việt ⇄" else "Trung → Việt ⇄"

    private fun updateLangPairVisuals() {
        btnLangPair?.text = langPairLabel(currentSourceLang)
    }

    private fun updateModeToggleVisuals(activeMode: TranslationMode) {
        val fastSelected = activeMode == TranslationMode.FAST_MLKIT
        btnFast?.apply {
            setTextColor(if (fastSelected) Color.parseColor("#04101E") else Color.parseColor("#E2E8F0"))
            background = if (fastSelected) roundedBg("#E638BDF8", 999f) else null
        }
        btnDeep?.apply {
            setTextColor(if (!fastSelected) Color.parseColor("#04101E") else Color.parseColor("#E2E8F0"))
            background = if (!fastSelected) roundedBg("#E6FBBF24", 999f) else null
        }
        compactModeLabel?.text = if (fastSelected) "Nhanh" else "AI"
        updateCompactDot()
    }

    private fun updateAutoScrollVisuals(enabled: Boolean) {
        btnAutoScroll?.apply {
            setTextColor(if (enabled) Color.parseColor("#04101E") else Color.parseColor("#E2E8F0"))
            background = if (enabled) roundedBg("#E634D399", 999f) else null
        }
        updateCompactDot()
    }

    private fun updateCompactDot() {
        val colorHex = when {
            autoScrollEnabled -> "#34D399"
            currentMode == TranslationMode.DEEP_GEMINI -> "#FBBF24"
            else -> "#38BDF8"
        }
        compactScrollDot?.background = roundedBg(colorHex, 999f)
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
                val clip = ClipData.newPlainText(label.ifBlank { "QuickScreenTrans" }, safeText)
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
 * Container Kính lỏng (Liquid Glass) nhiều lớp:
 * - Nền gradient 3 điểm trong suốt hơn ở tâm (~45-55% alpha).
 * - Lớp phản quang xanh/trắng nhẹ ở mép trên như mặt thủy tinh cong.
 * - Viền kép mảnh 1dp chuyển sắc sáng #80FFFFFF (trên/trái) → #25FFFFFF (dưới/phải).
 */
private class LiquidGlassContainer(
    context: Context,
    private val radiusDp: Float
) : FrameLayout(context) {

    private val radiusPx = dpF(radiusDp)
    private val strokeWidthPx = dpF(1f)
    private val rectF = RectF()
    private val clipPath = Path()

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = strokeWidthPx
    }

    init {
        setWillNotDraw(false)
        clipToOutline = true
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                val r = min(radiusPx, min(view.width, view.height) * 0.5f)
                outline.setRoundRect(0, 0, view.width, view.height, r)
            }
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return

        val effectiveRadius = min(radiusPx, min(w, h) * 0.5f)
        rectF.set(0f, 0f, w.toFloat(), h.toFloat())
        clipPath.reset()
        clipPath.addRoundRect(rectF, effectiveRadius, effectiveRadius, Path.Direction.CW)

        fillPaint.shader = LinearGradient(
            0f, 0f, 0f, h.toFloat(),
            intArrayOf(
                Color.parseColor("#BA1E293B"),
                Color.parseColor("#AD0F172A"),
                Color.parseColor("#C20B1120")
            ),
            floatArrayOf(0f, 0.5f, 1f),
            Shader.TileMode.CLAMP
        )

        sheenPaint.shader = LinearGradient(
            0f, 0f, 0f, h * 0.58f,
            intArrayOf(
                Color.parseColor("#40E0F2FE"),
                Color.parseColor("#14FFFFFF"),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.45f, 1f),
            Shader.TileMode.CLAMP
        )

        rimPaint.shader = LinearGradient(
            0f, 0f, w.toFloat(), h.toFloat(),
            Color.parseColor("#80FFFFFF"),
            Color.parseColor("#25FFFFFF"),
            Shader.TileMode.CLAMP
        )
    }

    override fun onDraw(canvas: Canvas) {
        if (width > 0 && height > 0) {
            val effectiveRadius = min(radiusPx, min(width, height) * 0.5f)
            canvas.drawRoundRect(rectF, effectiveRadius, effectiveRadius, fillPaint)
            canvas.save()
            canvas.clipPath(clipPath)
            canvas.drawRect(0f, 0f, width.toFloat(), height * 0.58f, sheenPaint)
            canvas.restore()
        }
        super.onDraw(canvas)
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        if (width > 0 && height > 0) {
            val half = strokeWidthPx * 0.5f
            val r = min(radiusPx, min(width, height) * 0.5f)
            canvas.drawRoundRect(
                half,
                half,
                width - half,
                height - half,
                r,
                r,
                rimPaint
            )
        }
    }

    private fun dpF(value: Float): Float =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value,
            resources.displayMetrics
        )
}

/**
 * View đại diện cho đúng 1 hộp bản dịch khóa chặt trong boundingBox gốc.
 * Tự động co cỡ chữ bằng StaticLayout từ max 16sp xuống min 9sp và cắt gọn (...) nếu vẫn vượt khung.
 */
private class AutoFitBoxView(
    context: Context,
    text: String,
    isDarkBackground: Boolean,
    innerWidth: Int,
    targetInnerHeight: Float,
    private val padH: Float,
    private val padV: Float
) : View(context) {

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = if (isDarkBackground) Color.parseColor("#DC0F172A") else Color.parseColor("#EBFFFFFF")
        style = Paint.Style.FILL
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = if (isDarkBackground) Color.parseColor("#6638BDF8") else Color.parseColor("#380F172A")
        style = Paint.Style.STROKE
        strokeWidth = dpF(0.8f)
    }
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = if (isDarkBackground) Color.parseColor("#F8FAFC") else Color.parseColor("#0F172A")
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
    }

    private val cornerRadius = dpF(4f)
    private val minTextSizePx = spF(9f)
    private val maxTextSizePx = spF(16f)
    private val rectF = RectF()
    private val layout: StaticLayout

    init {
        layout = buildAutoFitLayout(text, innerWidth, targetInnerHeight)
    }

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

    private fun buildAutoFitLayout(text: String, innerWidth: Int, innerHeight: Float): StaticLayout {
        val initialSize = min(maxTextSizePx, max(minTextSizePx, innerHeight * 0.78f))
        var size = initialSize
        var best = createStaticLayout(text, innerWidth, size, maxLines = Int.MAX_VALUE, ellipsize = false)
        while (size > minTextSizePx && best.height > innerHeight) {
            size = max(minTextSizePx, size - dpF(0.5f))
            best = createStaticLayout(text, innerWidth, size, maxLines = Int.MAX_VALUE, ellipsize = false)
        }
        if (best.height > innerHeight) {
            textPaint.textSize = minTextSizePx
            val maxLines = max(1, (innerHeight / max(1f, textPaint.fontSpacing)).toInt())
            best = createStaticLayout(text, innerWidth, minTextSizePx, maxLines = maxLines, ellipsize = true)
        }
        return best
    }

    private fun createStaticLayout(
        text: String,
        innerWidth: Int,
        textSizePx: Float,
        maxLines: Int,
        ellipsize: Boolean
    ): StaticLayout {
        textPaint.textSize = textSizePx
        val builder = StaticLayout.Builder
            .obtain(text, 0, text.length, textPaint, innerWidth)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setLineSpacing(0f, 1.0f)
            .setIncludePad(false)
            .setMaxLines(maxLines)
        if (ellipsize) {
            builder.setEllipsize(TextUtils.TruncateAt.END)
        }
        return builder.build()
    }

    private fun dpF(value: Float): Float =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value,
            resources.displayMetrics
        )

    private fun spF(value: Float): Float =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP,
            value,
            resources.displayMetrics
        )
}

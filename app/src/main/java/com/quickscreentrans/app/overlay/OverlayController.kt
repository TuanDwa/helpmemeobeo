package com.quickscreentrans.app.overlay

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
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
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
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
 * Kiến trúc Multi-Window Overlay (Cách A v1.2.0):
 * - Mỗi hộp chữ dịch là 1 Window riêng đúng tọa độ boundingBox:
 *   + Chạm thường: copy bản dịch tiếng Việt
 *   + Nhấn giữ: copy chữ Hán gốc (tiện dán tìm trên Taobao / 1688)
 * - Vùng trống ngoài hộp chữ hoàn toàn không bị window che -> chạm & cuộn xuyên xuống app bên dưới 100%.
 * - Thanh Floating Pill riêng trên cùng: [Nhanh] | [Sâu AI] | [Cuộn] | trạng thái | [Copy] | [✕].
 */
class OverlayController(
    private val appContext: Context,
    private val onSwitchMode: (TranslationMode) -> Unit,
    private val onToggleAutoScroll: (Boolean) -> Unit,
    private val onDismissed: () -> Unit
) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val windowManager =
        appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private var pillRoot: View? = null
    private val boxViews = mutableListOf<View>()

    private var btnFast: TextView? = null
    private var btnDeep: TextView? = null
    private var btnAutoScroll: TextView? = null
    private var statusBadge: TextView? = null
    private var loadingSpinner: ProgressBar? = null
    private var copyBtn: TextView? = null
    private var errorBanner: TextView? = null

    private var currentMode: TranslationMode = TranslationMode.FAST_MLKIT
    private var autoScrollEnabled: Boolean = false
    private var lastTranslatedText: String = ""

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
            updateModeToggleVisuals(mode)
            updateAutoScrollVisuals(autoScrollEnabled)
            loadingSpinner?.visibility = View.VISIBLE
            statusBadge?.text = if (mode == TranslationMode.DEEP_GEMINI) "AI..." else "Dịch..."
            errorBanner?.visibility = View.GONE
            errorBanner?.text = statusMessage
            copyBtn?.isEnabled = false
            copyBtn?.alpha = 0.45f
        }
    }

    fun showResult(result: TranslationResult) {
        mainHandler.post {
            if (!Settings.canDrawOverlays(appContext)) return@post
            ensurePillAttached()
            pillRoot?.visibility = View.VISIBLE

            currentMode = result.mode
            lastTranslatedText = if (result.isError) "" else result.translatedText

            updateModeToggleVisuals(result.mode)
            updateAutoScrollVisuals(autoScrollEnabled)
            loadingSpinner?.visibility = View.GONE

            val srcName = SupportedLanguages.displayName(result.detectedSourceLang)
            val dstName = SupportedLanguages.displayName(result.targetLang)
            val timeSec = String.format("%.1fs", result.elapsedMs / 1000.0)
            statusBadge?.text = if (result.isError) {
                "Lỗi"
            } else {
                "$srcName→$dstName $timeSec"
            }

            if (result.isError) {
                errorBanner?.text = result.translatedText
                errorBanner?.visibility = View.VISIBLE
                removeBoxViewsInternal()
            } else {
                errorBanner?.visibility = View.GONE
                attachBoxViewsInternal(
                    blocks = result.blocks,
                    srcWidth = result.sourceWidth,
                    srcHeight = result.sourceHeight
                )
            }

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
            }
            btnFast = null
            btnDeep = null
            btnAutoScroll = null
            statusBadge = null
            loadingSpinner = null
            copyBtn = null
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

    fun getPillExclusionRect(): Rect? {
        val pill = pillRoot ?: return null
        if (pill.width > 0 && pill.height > 0) {
            val loc = IntArray(2)
            pill.getLocationOnScreen(loc)
            val pad = dp(6)
            return Rect(
                max(0, loc[0] - pad),
                max(0, loc[1] - pad),
                loc[0] + pill.width + pad,
                loc[1] + pill.height + pad
            )
        }
        val bounds = windowManager.currentWindowMetrics.bounds
        val top = getStatusBarHeightPx()
        return Rect(0, top, bounds.width(), top + dp(62))
    }

    private fun ensurePillAttached() {
        if (pillRoot != null) return

        val topColumn = LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }

        val pill = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(5), dp(4), dp(5), dp(4))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(26f)
                setColor(Color.parseColor("#EB0F172A"))
                setStroke(dp(1), Color.parseColor("#6638BDF8"))
            }
            elevation = dpF(12f)
        }

        btnFast = createPillTab("Nhanh") {
            if (currentMode != TranslationMode.FAST_MLKIT) {
                currentMode = TranslationMode.FAST_MLKIT
                updateModeToggleVisuals(currentMode)
                onSwitchMode(TranslationMode.FAST_MLKIT)
            }
        }
        btnDeep = createPillTab("Sâu AI") {
            if (currentMode != TranslationMode.DEEP_GEMINI) {
                currentMode = TranslationMode.DEEP_GEMINI
                updateModeToggleVisuals(currentMode)
                onSwitchMode(TranslationMode.DEEP_GEMINI)
            }
        }
        btnAutoScroll = createPillTab("Cuộn") {
            autoScrollEnabled = !autoScrollEnabled
            updateAutoScrollVisuals(autoScrollEnabled)
            onToggleAutoScroll(autoScrollEnabled)
            val msg = if (autoScrollEnabled) {
                "Đã BẬT tự dịch khi cuộn"
            } else {
                "Đã TẮT tự dịch khi cuộn"
            }
            Toast.makeText(appContext, msg, Toast.LENGTH_SHORT).show()
        }

        loadingSpinner = ProgressBar(appContext, null, android.R.attr.progressBarStyleSmall).apply {
            isIndeterminate = true
            visibility = View.VISIBLE
        }

        statusBadge = TextView(appContext).apply {
            text = "Dịch..."
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            setPadding(dp(4), 0, dp(4), 0)
        }

        copyBtn = TextView(appContext).apply {
            text = "Copy"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#04101E"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(8), dp(5), dp(8), dp(5))
            background = roundedBg("#22D3EE", 16f)
            setOnClickListener {
                if (lastTranslatedText.isNotBlank()) {
                    copyToClipboard("QuickScreenTrans", lastTranslatedText, "Đã copy toàn bộ bản dịch")
                }
            }
        }

        val closeBtn = TextView(appContext).apply {
            text = "✕"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#F8FAFC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            background = roundedBg("#334155", 16f)
            setOnClickListener { dismiss() }
        }

        pill.addView(btnFast, wrapMarginEnd(2))
        pill.addView(btnDeep, wrapMarginEnd(2))
        pill.addView(btnAutoScroll, wrapMarginEnd(4))
        pill.addView(
            loadingSpinner,
            LinearLayout.LayoutParams(dp(14), dp(14)).apply { marginEnd = dp(2) }
        )
        pill.addView(statusBadge, wrapMarginEnd(3))
        pill.addView(copyBtn, wrapMarginEnd(4))
        pill.addView(closeBtn, wrapMarginEnd(0))

        topColumn.addView(
            pill,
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
                cornerRadius = dpF(12f)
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
        }.onFailure { err ->
            Toast.makeText(
                appContext,
                "Không thể hiển thị thanh nổi: ${err.localizedMessage}",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun attachBoxViewsInternal(
        blocks: List<TranslatedBlock>,
        srcWidth: Int,
        srcHeight: Int
    ) {
        removeBoxViewsInternal()
        if (blocks.isEmpty()) return

        val bounds = windowManager.currentWindowMetrics.bounds
        val screenW = bounds.width()
        val screenH = bounds.height()
        if (screenW <= 0 || screenH <= 0) return

        val scaleX = if (srcWidth > 0) screenW.toFloat() / srcWidth.toFloat() else 1f
        val scaleY = if (srcHeight > 0) screenH.toFloat() / srcHeight.toFloat() else 1f
        val statusTop = getStatusBarHeightPx()
        val margin = dpF(2f)
        val boxPadH = dpF(4f)
        val boxPadV = dpF(2f)
        val minBoxW = dpF(28f)
        val minBoxH = dpF(18f)

        for (block in blocks) {
            val text = block.translatedText.trim()
            if (text.isEmpty()) continue

            var left = block.boundingBox.left * scaleX - boxPadH
            var top = block.boundingBox.top * scaleY - boxPadV
            var right = block.boundingBox.right * scaleX + boxPadH
            var bottom = block.boundingBox.bottom * scaleY + boxPadV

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

            val minTop = statusTop + margin
            left = left.coerceIn(margin, max(margin, screenW - margin - minBoxW))
            top = top.coerceIn(minTop, max(minTop, screenH - margin - minBoxH))
            right = right.coerceIn(left + minBoxW, screenW - margin)
            bottom = bottom.coerceIn(top + minBoxH, screenH - margin)

            val boxW = max(minBoxW.toInt(), (right - left).toInt())
            val innerW = max(1, (boxW - boxPadH * 1.4f).toInt())
            val initialInnerH = max(1f, (bottom - top) - boxPadV * 1.2f)

            val boxView = AutoFitBoxView(
                context = appContext,
                text = text,
                isDarkBackground = block.isDarkBackground,
                innerWidth = innerW,
                targetInnerHeight = initialInnerH,
                padH = boxPadH,
                padV = boxPadV
            )

            val finalH = min(
                (screenH - margin - top).toInt().coerceAtLeast(minBoxH.toInt()),
                max((bottom - top).toInt(), boxView.requiredHeightPx)
            )

            boxView.isClickable = true
            boxView.isLongClickable = true
            boxView.setOnClickListener {
                copyToClipboard(
                    label = "QuickScreenTrans-VI",
                    content = block.translatedText,
                    toastMsg = "Đã copy: ${previewSnippet(block.translatedText)}"
                )
            }
            boxView.setOnLongClickListener {
                val original = block.originalText.ifBlank { block.translatedText }
                copyToClipboard(
                    label = "QuickScreenTrans-SRC",
                    content = original,
                    toastMsg = "Đã copy gốc: ${previewSnippet(original)}"
                )
                true
            }

            val params = baseOverlayLayoutParams(
                width = boxW,
                height = finalH,
                gravity = Gravity.TOP or Gravity.START,
                x = left.toInt(),
                y = top.toInt()
            )

            runCatching {
                windowManager.addView(boxView, params)
                boxViews.add(boxView)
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
        runCatching {
            windowManager.removeViewImmediate(view)
        }.onFailure {
            runCatching { windowManager.removeView(view) }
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
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            this.gravity = gravity
            this.x = x
            this.y = y
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
    }

    private fun createPillTab(label: String, onClick: () -> Unit): TextView {
        return TextView(appContext).apply {
            text = label
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(8), dp(5), dp(8), dp(5))
            setOnClickListener { onClick() }
        }
    }

    private fun updateModeToggleVisuals(activeMode: TranslationMode) {
        val fastSelected = activeMode == TranslationMode.FAST_MLKIT
        btnFast?.apply {
            setTextColor(if (fastSelected) Color.parseColor("#04101E") else Color.parseColor("#94A3B8"))
            background = if (fastSelected) roundedBg("#38BDF8", 16f) else null
        }
        btnDeep?.apply {
            setTextColor(if (!fastSelected) Color.parseColor("#04101E") else Color.parseColor("#94A3B8"))
            background = if (!fastSelected) roundedBg("#FBBF24", 16f) else null
        }
    }

    private fun updateAutoScrollVisuals(enabled: Boolean) {
        btnAutoScroll?.apply {
            setTextColor(if (enabled) Color.parseColor("#04101E") else Color.parseColor("#94A3B8"))
            background = if (enabled) roundedBg("#34D399", 16f) else null
        }
    }

    private fun copyToClipboard(label: String, content: String, toastMsg: String) {
        val cm = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, content))
        Toast.makeText(appContext, toastMsg, Toast.LENGTH_SHORT).show()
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

    private fun wrapMarginEnd(endDp: Int): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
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
}

/**
 * View đại diện cho đúng 1 hộp bản dịch trên màn hình (tự co giãn cỡ chữ bằng StaticLayout).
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
        color = if (isDarkBackground) Color.parseColor("#DC0F172A") else Color.parseColor("#E6FFFFFF")
        style = Paint.Style.FILL
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = if (isDarkBackground) Color.parseColor("#6638BDF8") else Color.parseColor("#440F172A")
        style = Paint.Style.STROKE
        strokeWidth = dpF(1f)
    }
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = if (isDarkBackground) Color.parseColor("#F8FAFC") else Color.parseColor("#0F172A")
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
    }

    private val cornerRadius = dpF(6f)
    private val minTextSizePx = spF(8.5f)
    private val maxTextSizePx = spF(17f)
    private val rectF = RectF()
    private val layout: StaticLayout

    val requiredHeightPx: Int

    init {
        layout = buildAutoFitLayout(text, innerWidth, targetInnerHeight)
        requiredHeightPx = (layout.height + padV * 2f).toInt().coerceAtLeast(18)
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
        val drawX = padH * 0.7f
        val drawY = max(padV * 0.5f, (height - layout.height) * 0.5f)
        canvas.translate(drawX, drawY)
        layout.draw(canvas)
        canvas.restore()
    }

    private fun buildAutoFitLayout(text: String, innerWidth: Int, innerHeight: Float): StaticLayout {
        val initialSize = min(maxTextSizePx, max(minTextSizePx, innerHeight * 0.72f))
        var size = initialSize
        var best = createStaticLayout(text, innerWidth, size)
        while (size > minTextSizePx && best.height > innerHeight) {
            size = max(minTextSizePx, size - dpF(1f))
            best = createStaticLayout(text, innerWidth, size)
        }
        return best
    }

    private fun createStaticLayout(text: String, innerWidth: Int, textSizePx: Float): StaticLayout {
        textPaint.textSize = textSizePx
        return StaticLayout.Builder
            .obtain(text, 0, text.length, textPaint, innerWidth)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setLineSpacing(0f, 1.0f)
            .setIncludePad(false)
            .build()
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

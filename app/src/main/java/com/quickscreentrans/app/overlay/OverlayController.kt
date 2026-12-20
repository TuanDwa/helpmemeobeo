package com.quickscreentrans.app.overlay

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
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
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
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
 * Cách A (In-Place Overlay): Lớp phủ toàn màn hình trong suốt vẽ bản dịch tiếng Việt
 * đè trực tiếp lên đúng tọa độ boundingBox của chữ gốc, kèm 1 thanh Floating Pill siêu gọn ở trên cùng.
 */
class OverlayController(
    private val appContext: Context,
    private val onSwitchMode: (TranslationMode) -> Unit
) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val windowManager =
        appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private var rootView: View? = null
    private var canvasOverlayView: InPlaceOverlayView? = null
    private var btnFast: TextView? = null
    private var btnDeep: TextView? = null
    private var statusBadge: TextView? = null
    private var loadingSpinner: ProgressBar? = null
    private var copyBtn: TextView? = null
    private var errorBanner: TextView? = null

    private var currentMode: TranslationMode = TranslationMode.FAST_MLKIT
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
            ensureOverlayAttached()
            updateModeToggleVisuals(mode)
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
            if (rootView == null) {
                if (!Settings.canDrawOverlays(appContext)) return@post
                ensureOverlayAttached()
            }

            currentMode = result.mode
            lastTranslatedText = if (result.isError) "" else result.translatedText

            updateModeToggleVisuals(result.mode)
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
            } else {
                errorBanner?.visibility = View.GONE
            }

            canvasOverlayView?.setBlocks(
                blocks = if (result.isError) emptyList() else result.blocks,
                srcWidth = result.sourceWidth,
                srcHeight = result.sourceHeight
            )

            val canCopy = lastTranslatedText.isNotBlank()
            copyBtn?.isEnabled = canCopy
            copyBtn?.alpha = if (canCopy) 1f else 0.45f
        }
    }

    fun dismiss() {
        mainHandler.post {
            val view = rootView ?: return@post
            runCatching {
                windowManager.removeViewImmediate(view)
            }.onFailure {
                runCatching { windowManager.removeView(view) }
            }
            rootView = null
            canvasOverlayView = null
            btnFast = null
            btnDeep = null
            statusBadge = null
            loadingSpinner = null
            copyBtn = null
            errorBanner = null
        }
    }

    fun isShowing(): Boolean = rootView != null

    private fun ensureOverlayAttached() {
        if (rootView != null) return

        val container = FrameLayout(appContext).apply {
            setBackgroundColor(Color.TRANSPARENT)
        }

        // 1. Lớp vẽ đè toàn màn hình (chạm vùng trống ngoài hộp chữ sẽ đóng ngay)
        val overlayView = InPlaceOverlayView(appContext) {
            dismiss()
        }
        canvasOverlayView = overlayView
        container.addView(
            overlayView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        // 2. Thanh điều khiển nổi siêu gọn (Floating Pill) + banner lỗi nếu có
        val topColumn = LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }

        val pill = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(5), dp(6), dp(5))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(26f)
                setColor(Color.parseColor("#E60F172A"))
                setStroke(dp(1), Color.parseColor("#5538BDF8"))
            }
            elevation = dpF(12f)
            setOnClickListener { }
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

        loadingSpinner = ProgressBar(appContext, null, android.R.attr.progressBarStyleSmall).apply {
            isIndeterminate = true
            visibility = View.VISIBLE
        }

        statusBadge = TextView(appContext).apply {
            text = "Dịch..."
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            setPadding(dp(6), 0, dp(6), 0)
        }

        copyBtn = TextView(appContext).apply {
            text = "Copy"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#04101E"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = roundedBg("#22D3EE", 18f)
            setOnClickListener {
                if (lastTranslatedText.isNotBlank()) {
                    val cm =
                        appContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("QuickScreenTrans", lastTranslatedText))
                    Toast.makeText(appContext, "Đã copy toàn bộ bản dịch", Toast.LENGTH_SHORT).show()
                }
            }
        }

        val closeBtn = TextView(appContext).apply {
            text = "✕"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#F8FAFC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(9), dp(5), dp(9), dp(5))
            background = roundedBg("#334155", 18f)
            setOnClickListener { dismiss() }
        }

        pill.addView(btnFast, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(3) })
        pill.addView(btnDeep, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(6) })
        pill.addView(loadingSpinner, LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginEnd = dp(2) })
        pill.addView(statusBadge, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        pill.addView(copyBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(5) })
        pill.addView(closeBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))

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
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(12f)
                setColor(Color.parseColor("#E64C1D24"))
                setStroke(dp(1), Color.parseColor("#FB7185"))
            }
            setOnClickListener { }
        }
        topColumn.addView(
            errorBanner,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(8)
                marginStart = dp(18)
                marginEnd = dp(18)
            }
        )

        container.addView(
            topColumn,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply {
                topMargin = dp(44)
            }
        )

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }

        runCatching {
            windowManager.addView(container, params)
            rootView = container
        }.onFailure { err ->
            Toast.makeText(
                appContext,
                "Không thể hiển thị lớp phủ dịch: ${err.localizedMessage}",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun createPillTab(label: String, onClick: () -> Unit): TextView {
        return TextView(appContext).apply {
            text = label
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            setOnClickListener { onClick() }
        }
    }

    private fun updateModeToggleVisuals(activeMode: TranslationMode) {
        val fastSelected = activeMode == TranslationMode.FAST_MLKIT
        btnFast?.apply {
            setTextColor(if (fastSelected) Color.parseColor("#04101E") else Color.parseColor("#94A3B8"))
            background = if (fastSelected) roundedBg("#38BDF8", 18f) else null
        }
        btnDeep?.apply {
            setTextColor(if (!fastSelected) Color.parseColor("#04101E") else Color.parseColor("#94A3B8"))
            background = if (!fastSelected) roundedBg("#FBBF24", 18f) else null
        }
    }

    private fun roundedBg(hexColor: String, radiusDp: Float): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpF(radiusDp)
            setColor(Color.parseColor(hexColor))
        }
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
 * Custom View vẽ từng hộp bản dịch đè đúng vị trí chữ gốc kèm auto-fit text size.
 */
private class InPlaceOverlayView(
    context: Context,
    private val onTapOutside: () -> Unit
) : View(context) {

    private val darkBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#DC0F172A") // Đen mờ ~86%
        style = Paint.Style.FILL
    }
    private val lightBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#E6FFFFFF") // Trắng mờ ~90%
        style = Paint.Style.FILL
    }
    private val darkBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#5538BDF8")
        style = Paint.Style.STROKE
        strokeWidth = dpF(1f)
    }
    private val lightBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#440F172A")
        style = Paint.Style.STROKE
        strokeWidth = dpF(1f)
    }
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
    }

    private var blocks: List<TranslatedBlock> = emptyList()
    private var sourceWidth: Int = 0
    private var sourceHeight: Int = 0
    private val renderedRects = mutableListOf<RectF>()

    private val boxPadH = dpF(4f)
    private val boxPadV = dpF(2.5f)
    private val cornerRadius = dpF(6f)
    private val minTextSizePx = spF(8.5f)
    private val maxTextSizePx = spF(18f)

    fun setBlocks(blocks: List<TranslatedBlock>, srcWidth: Int, srcHeight: Int) {
        this.blocks = blocks
        this.sourceWidth = srcWidth
        this.sourceHeight = srcHeight
        invalidate()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_UP) {
            val hitBox = renderedRects.any { it.contains(event.x, event.y) }
            if (!hitBox) {
                onTapOutside()
                return true
            }
        }
        return true
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        renderedRects.clear()
        if (blocks.isEmpty() || width <= 0 || height <= 0) return

        val scaleX = if (sourceWidth > 0) width.toFloat() / sourceWidth.toFloat() else 1f
        val scaleY = if (sourceHeight > 0) height.toFloat() / sourceHeight.toFloat() else 1f
        val screenMargin = dpF(3f)

        for (block in blocks) {
            val text = block.translatedText.trim()
            if (text.isEmpty()) continue

            val rawLeft = block.boundingBox.left * scaleX
            val rawTop = block.boundingBox.top * scaleY
            val rawRight = block.boundingBox.right * scaleX
            val rawBottom = block.boundingBox.bottom * scaleY

            var left = rawLeft - boxPadH
            var top = rawTop - boxPadV
            var right = rawRight + boxPadH
            var bottom = rawBottom + boxPadV

            // Mở rộng tối thiểu để chữ tiếng Việt dễ đọc khi chữ Trung quá ngắn
            val minBoxW = dpF(28f)
            val minBoxH = dpF(18f)
            if (right - left < minBoxW) {
                val centerX = (left + right) * 0.5f
                left = centerX - minBoxW * 0.5f
                right = centerX + minBoxW * 0.5f
            }
            if (bottom - top < minBoxH) {
                val centerY = (top + bottom) * 0.5f
                top = centerY - minBoxH * 0.5f
                bottom = centerY + minBoxH * 0.5f
            }

            left = left.coerceIn(screenMargin, max(screenMargin, width - screenMargin - minBoxW))
            top = top.coerceIn(screenMargin, max(screenMargin, height - screenMargin - minBoxH))
            right = right.coerceIn(left + minBoxW, width - screenMargin)
            bottom = bottom.coerceIn(top + minBoxH, height - screenMargin)

            val boxRect = RectF(left, top, right, bottom)
            val innerW = max(1, (boxRect.width() - boxPadH * 1.4f).toInt())
            val innerH = max(1f, boxRect.height() - boxPadV * 1.2f)

            val useDark = block.isDarkBackground
            val bgPaint = if (useDark) darkBgPaint else lightBgPaint
            val borderPaint = if (useDark) darkBorderPaint else lightBorderPaint
            textPaint.color = if (useDark) Color.parseColor("#F8FAFC") else Color.parseColor("#0F172A")

            val fittedLayout = buildAutoFitLayout(text, innerW, innerH)
            val neededBottom = top + max(boxRect.height(), fittedLayout.height + boxPadV * 2f)
            if (neededBottom > boxRect.bottom && neededBottom <= height - screenMargin) {
                boxRect.bottom = min(height - screenMargin, neededBottom)
            }

            canvas.drawRoundRect(boxRect, cornerRadius, cornerRadius, bgPaint)
            canvas.drawRoundRect(boxRect, cornerRadius, cornerRadius, borderPaint)
            renderedRects.add(boxRect)

            canvas.save()
            canvas.clipRect(boxRect)
            val drawX = boxRect.left + boxPadH * 0.7f
            val drawY = boxRect.top + max(boxPadV * 0.5f, (boxRect.height() - fittedLayout.height) * 0.5f)
            canvas.translate(drawX, drawY)
            fittedLayout.draw(canvas)
            canvas.restore()
        }
    }

    private fun buildAutoFitLayout(text: String, innerWidth: Int, innerHeight: Float): StaticLayout {
        val initialSize = min(maxTextSizePx, max(minTextSizePx, innerHeight * 0.72f))
        var size = initialSize
        var bestLayout = createStaticLayout(text, innerWidth, size)

        while (size > minTextSizePx && bestLayout.height > innerHeight) {
            size = max(minTextSizePx, size - dpF(1f))
            bestLayout = createStaticLayout(text, innerWidth, size)
        }
        return bestLayout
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

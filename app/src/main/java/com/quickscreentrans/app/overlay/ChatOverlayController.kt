package com.quickscreentrans.app.overlay

import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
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
import com.quickscreentrans.app.data.ChatLangPair
import com.quickscreentrans.app.data.TranslationMode
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Thanh nút nổi dịch nhanh trên bàn phím (In-Place Chat Translator) v3.4.0:
 * - Khóa chiều rộng cố định 100% (Fixed Width: 256dp, 0px xê dịch ở mọi trạng thái).
 * - Kéo thả tự do trên màn hình, clamp trong vùng an toàn và lưu tọa độ vào SharedPreferences.
 * - Tách rạch ròi Drag vs Click qua touchSlop; debounce 280ms cho nút đổi ngôn ngữ & chế độ.
 * - Giao diện Kính Lỏng Trong Suốt Sáng (Clear Liquid Glass) với RenderEffect nội bộ (KHÔNG làm mờ toàn màn hình).
 */
class ChatOverlayController(
    private val appContext: Context,
    initialPair: ChatLangPair,
    initialMode: TranslationMode,
    initialLiquidGlass: Boolean = true,
    private val loadSavedPosition: () -> Pair<Int, Int>?,
    private val onSavePosition: (Int, Int) -> Unit,
    private val onCyclePair: (ChatLangPair) -> Unit,
    private val onToggleMode: (TranslationMode) -> Unit,
    private val onTranslateClick: (ChatLangPair, TranslationMode) -> Unit,
    private val onUserDismiss: () -> Unit
) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val windowManager =
        appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val touchSlop = ViewConfiguration.get(appContext).scaledTouchSlop
    private val argbEvaluator = ArgbEvaluator()

    private var pillView: DraggableClearGlassPill? = null
    private var pillParams: WindowManager.LayoutParams? = null
    private var btnPair: TextView? = null
    private var btnMode: TextView? = null
    private var modeChipBg: GradientDrawable? = null
    private var modeColorAnim: ValueAnimator? = null
    private var spinner: ProgressBar? = null
    private var btnTranslate: TextView? = null
    private var btnCloseRef: TextView? = null

    private var currentPair: ChatLangPair = initialPair
    private var currentMode: TranslationMode = initialMode
    private var liquidGlassEnabled: Boolean = initialLiquidGlass
    private var lastRenderedMode: TranslationMode? = null
    private var isLoading: Boolean = false
    private var lastPairClickMs: Long = 0L
    private var lastModeClickMs: Long = 0L

    private val pillWidthPx by lazy { dp(TOTAL_WIDTH_DP) }
    private val pillHeightPx by lazy { dp(TOTAL_HEIGHT_DP) }

    fun setLiquidGlassEnabled(enabled: Boolean) {
        mainHandler.post {
            liquidGlassEnabled = enabled
            pillView?.setLiquidGlassEnabled(enabled)
            refreshChipGlassStyles()
        }
    }

    /**
     * Hiện thanh dịch bàn phím mà KHÔNG ghi đè state đang hoạt động (currentPair / currentMode)
     * bằng dữ liệu DataStore cũ từ các sự kiện Accessibility lặp lại.
     */
    fun show() {
        mainHandler.post {
            if (!Settings.canDrawOverlays(appContext)) return@post
            ensureAttached()
            updatePairLabel()
            if (lastRenderedMode == null) {
                applyModeVisuals(currentMode, animate = false)
            }
            pillView?.visibility = View.VISIBLE
        }
    }

    fun setLoading(loading: Boolean) {
        mainHandler.post {
            isLoading = loading
            spinner?.visibility = if (loading) View.VISIBLE else View.GONE
            btnTranslate?.isEnabled = !loading
            btnTranslate?.alpha = if (loading) 0.65f else 1f
            btnTranslate?.text = if (loading) "" else "Dịch"
        }
    }

    fun setTemporarilyHidden(hidden: Boolean) {
        mainHandler.post {
            pillView?.visibility = if (hidden) View.INVISIBLE else View.VISIBLE
        }
    }

    fun hide() {
        mainHandler.post {
            // Chỉ ẩn bằng View.GONE trên Main Thread, KHÔNG removeView hay hủy tham chiếu
            // để thanh luôn bật lại tức thì khi gõ tiếp hoặc sau ACTION_SET_TEXT.
            pillView?.visibility = View.GONE
            spinner?.visibility = View.GONE
            btnTranslate?.isEnabled = true
            btnTranslate?.alpha = 1f
            btnTranslate?.text = "Dịch"
            isLoading = false
        }
    }

    fun destroy() {
        mainHandler.post {
            modeColorAnim?.cancel()
            modeColorAnim = null
            val view = pillView ?: return@post
            try {
                if (view.isAttachedToWindow || view.parent != null) {
                    windowManager.removeViewImmediate(view)
                }
            } catch (err: Throwable) {
                Log.e(TAG, "Lỗi removeView chat pill", err)
            }
            pillView = null
            pillParams = null
            btnPair = null
            btnMode = null
            modeChipBg = null
            spinner = null
            btnTranslate = null
            btnCloseRef = null
            lastRenderedMode = null
            isLoading = false
        }
    }

    fun isShowing(): Boolean = pillView != null && pillView?.visibility == View.VISIBLE

    private fun ensureAttached() {
        if (pillView != null) return

        val container = DraggableClearGlassPill(
            context = appContext,
            initialLiquidGlass = liquidGlassEnabled,
            touchSlop = touchSlop,
            onDragStart = {
                val lp = pillParams
                (lp?.x ?: 0) to (lp?.y ?: 0)
            },
            onDragMove = { rawX, rawY ->
                val lp = pillParams ?: return@DraggableClearGlassPill
                val view = pillView ?: return@DraggableClearGlassPill
                val (cx, cy) = clampPosition(rawX, rawY)
                if (cx != lp.x || cy != lp.y) {
                    lp.x = cx
                    lp.y = cy
                    runCatching {
                        if (view.isAttachedToWindow || view.parent != null) {
                            windowManager.updateViewLayout(view, lp)
                        }
                    }.onFailure { err ->
                        Log.e(TAG, "Lỗi updateViewLayout khi kéo chat pill", err)
                    }
                }
            },
            onDragEnd = {
                val lp = pillParams ?: return@DraggableClearGlassPill
                onSavePosition(lp.x, lp.y)
            }
        ).apply {
            elevation = dpF(10f)
        }

        val row = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(PAD_H_DP), dp(PAD_V_DP), dp(PAD_H_DP), dp(PAD_V_DP))
        }

        // 1. Nút cặp ngôn ngữ (khóa cố định 80dp)
        btnPair = createGlassChip(
            label = currentPair.shortLabel,
            fillHex = "#28FFFFFF",
            strokeHex = "#78FFFFFF",
            textHex = "#FFFFFF"
        ).apply {
            setOnClickListener {
                val now = SystemClock.elapsedRealtime()
                if (now - lastPairClickMs < CLICK_DEBOUNCE_MS) return@setOnClickListener
                lastPairClickMs = now
                currentPair = currentPair.next()
                updatePairLabel()
                onCyclePair(currentPair)
            }
        }

        // 2. Nút chế độ Nhanh / AI (khóa cố định 66dp, transition kính mượt 180ms)
        val modeDrawable = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpF(999f)
            setColor(Color.parseColor("#3038BDF8"))
            setStroke(dp(1), Color.parseColor("#9938BDF8"))
        }
        modeChipBg = modeDrawable

        btnMode = TextView(appContext).apply {
            isSingleLine = true
            maxLines = 1
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTypeface(typeface, Typeface.BOLD)
            setShadowLayer(dpF(2.8f), 0f, dpF(1f), Color.parseColor("#CC000000"))
            background = modeDrawable
            attachElasticPress(this)
            setOnClickListener {
                val now = SystemClock.elapsedRealtime()
                if (now - lastModeClickMs < CLICK_DEBOUNCE_MS) return@setOnClickListener
                lastModeClickMs = now
                val nextMode = if (currentMode == TranslationMode.FAST_MLKIT) {
                    TranslationMode.DEEP_GEMINI
                } else {
                    TranslationMode.FAST_MLKIT
                }
                currentMode = nextMode
                applyModeVisuals(nextMode, animate = true)
                onToggleMode(nextMode)
            }
        }

        // 3. Ô Dịch cố định 52dp chứa cả nhãn "Dịch" lẫn ProgressBar ở tâm (0px giật ngang khi loading)
        val translateSlot = FrameLayout(appContext)
        btnTranslate = createGlassChip(
            label = "Dịch",
            fillHex = "#3310B981",
            strokeHex = "#9934D399",
            textHex = "#6EE7B7"
        ).apply {
            setOnClickListener {
                if (!isLoading) {
                    onTranslateClick(currentPair, currentMode)
                }
            }
        }
        spinner = ProgressBar(appContext, null, android.R.attr.progressBarStyleSmall).apply {
            isIndeterminate = true
            visibility = View.GONE
        }
        translateSlot.addView(
            btnTranslate,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        translateSlot.addView(
            spinner,
            FrameLayout.LayoutParams(dp(15), dp(15), Gravity.CENTER)
        )

        // 4. Nút Đóng cố định 34dp
        val btnClose = createGlassChip(
            label = "✕",
            fillHex = "#24FFFFFF",
            strokeHex = "#66FFFFFF",
            textHex = "#FFFFFF"
        ).apply {
            setOnClickListener {
                hide()
                onUserDismiss()
            }
        }
        btnCloseRef = btnClose

        row.addView(btnPair, fixedChipParams(WIDTH_PAIR_DP, GAP_DP))
        row.addView(btnMode, fixedChipParams(WIDTH_MODE_DP, GAP_DP))
        row.addView(translateSlot, fixedChipParams(WIDTH_TRANSLATE_DP, GAP_DP))
        row.addView(btnClose, fixedChipParams(WIDTH_CLOSE_DP, 0))

        container.addView(
            row,
            FrameLayout.LayoutParams(pillWidthPx, pillHeightPx)
        )

        val bounds = windowManager.currentWindowMetrics.bounds
        val saved = loadSavedPosition()
        val initialX = saved?.first ?: (bounds.width() - pillWidthPx - dp(10))
        val initialY = saved?.second ?: (bounds.height() * 0.43f).toInt()
        val (clampedX, clampedY) = clampPosition(initialX, initialY)

        val params = WindowManager.LayoutParams(
            pillWidthPx,
            pillHeightPx,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = clampedX
            y = clampedY
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }

        runCatching {
            windowManager.addView(container, params)
            pillView = container
            pillParams = params
            refreshChipGlassStyles()
            applyModeVisuals(currentMode, animate = false)
        }.onFailure { err ->
            Log.e(TAG, "Lỗi addView chat pill", err)
        }
    }

    private fun refreshChipGlassStyles() {
        val glass = liquidGlassEnabled
        (btnPair?.background as? GradientDrawable)?.apply {
            setColor(Color.parseColor(if (glass) "#28FFFFFF" else "#24FFFFFF"))
            setStroke(dp(1), Color.parseColor(if (glass) "#78FFFFFF" else "#40FFFFFF"))
        }
        (btnTranslate?.background as? GradientDrawable)?.apply {
            setColor(Color.parseColor(if (glass) "#3310B981" else "#2E10B981"))
            setStroke(dp(1), Color.parseColor(if (glass) "#9934D399" else "#6634D399"))
        }
        (btnCloseRef?.background as? GradientDrawable)?.apply {
            setColor(Color.parseColor(if (glass) "#24FFFFFF" else "#1FFFFFFF"))
            setStroke(dp(1), Color.parseColor(if (glass) "#66FFFFFF" else "#38FFFFFF"))
        }
    }

    private fun updatePairLabel() {
        btnPair?.text = currentPair.shortLabel
    }

    private fun applyModeVisuals(mode: TranslationMode, animate: Boolean) {
        val labelView = btnMode ?: return
        val bg = modeChipBg ?: return
        val isAi = mode == TranslationMode.DEEP_GEMINI
        labelView.text = if (isAi) "AI" else "Nhanh"

        val targetFill = Color.parseColor(if (isAi) "#33F59E0B" else "#3038BDF8")
        val targetStroke = Color.parseColor(if (isAi) "#A6FBBF24" else "#9938BDF8")
        val targetText = Color.parseColor(if (isAi) "#FCD34D" else "#38BDF8")

        val prevMode = lastRenderedMode
        lastRenderedMode = mode

        if (!animate || prevMode == null || prevMode == mode) {
            modeColorAnim?.cancel()
            bg.setColor(targetFill)
            bg.setStroke(dp(1), targetStroke)
            labelView.setTextColor(targetText)
            return
        }

        val fromAi = prevMode == TranslationMode.DEEP_GEMINI
        val startFill = Color.parseColor(if (fromAi) "#33F59E0B" else "#3038BDF8")
        val startStroke = Color.parseColor(if (fromAi) "#A6FBBF24" else "#9938BDF8")
        val startText = Color.parseColor(if (fromAi) "#FCD34D" else "#38BDF8")

        modeColorAnim?.cancel()
        modeColorAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 180L
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                val curFill = argbEvaluator.evaluate(f, startFill, targetFill) as Int
                val curStroke = argbEvaluator.evaluate(f, startStroke, targetStroke) as Int
                val curText = argbEvaluator.evaluate(f, startText, targetText) as Int
                bg.setColor(curFill)
                bg.setStroke(dp(1), curStroke)
                labelView.setTextColor(curText)
            }
            start()
        }
    }

    private fun createGlassChip(
        label: String,
        fillHex: String,
        strokeHex: String,
        textHex: String
    ): TextView {
        return TextView(appContext).apply {
            text = label
            isSingleLine = true
            maxLines = 1
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor(textHex))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTypeface(typeface, Typeface.BOLD)
            setShadowLayer(dpF(2.8f), 0f, dpF(1f), Color.parseColor("#CC000000"))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(999f)
                setColor(Color.parseColor(fillHex))
                setStroke(dp(1), Color.parseColor(strokeHex))
            }
            attachElasticPress(this)
        }
    }

    private fun attachElasticPress(view: View) {
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.animate()
                        .scaleX(0.95f)
                        .scaleY(0.95f)
                        .setDuration(85L)
                        .start()
                }
                MotionEvent.ACTION_UP,
                MotionEvent.ACTION_CANCEL -> {
                    v.animate()
                        .scaleX(1.0f)
                        .scaleY(1.0f)
                        .setDuration(180L)
                        .setInterpolator(OvershootInterpolator(1.5f))
                        .start()
                }
            }
            // Luôn trả về false để không cản trở Drag interception hoặc OnClickListener
            false
        }
    }

    private fun clampPosition(rawX: Int, rawY: Int): Pair<Int, Int> {
        val metrics = windowManager.currentWindowMetrics
        val screenW = metrics.bounds.width()
        val screenH = metrics.bounds.height()
        val statusBarH = runCatching {
            val top = metrics.windowInsets
                .getInsetsIgnoringVisibility(WindowInsets.Type.statusBars()).top
            if (top > 0) top else fallbackStatusBarPx()
        }.getOrElse { fallbackStatusBarPx() }
        val navBarH = runCatching {
            metrics.windowInsets
                .getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars()).bottom
        }.getOrDefault(0)

        val minX = dp(6)
        val maxX = max(minX, screenW - pillWidthPx - dp(6))
        val minY = statusBarH + dp(6)
        val maxY = max(minY, screenH - navBarH - pillHeightPx - dp(8))

        return rawX.coerceIn(minX, maxX) to rawY.coerceIn(minY, maxY)
    }

    private fun fallbackStatusBarPx(): Int {
        val resId = appContext.resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (resId > 0) appContext.resources.getDimensionPixelSize(resId) else dp(28)
    }

    private fun fixedChipParams(widthDp: Int, endDp: Int): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(dp(widthDp), dp(CHIP_HEIGHT_DP)).apply {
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
        private const val TAG = "ChatOverlay"
        private const val CLICK_DEBOUNCE_MS = 280L

        private const val PAD_H_DP = 6
        private const val PAD_V_DP = 5
        private const val GAP_DP = 4
        private const val CHIP_HEIGHT_DP = 32
        private const val WIDTH_PAIR_DP = 74
        private const val WIDTH_MODE_DP = 66
        private const val WIDTH_TRANSLATE_DP = 52
        private const val WIDTH_CLOSE_DP = 34
        private const val TOTAL_WIDTH_DP =
            (PAD_H_DP * 2) + WIDTH_PAIR_DP + GAP_DP + WIDTH_MODE_DP + GAP_DP +
                WIDTH_TRANSLATE_DP + GAP_DP + WIDTH_CLOSE_DP // 250dp
        private const val TOTAL_HEIGHT_DP = (PAD_V_DP * 2) + CHIP_HEIGHT_DP // 42dp
    }
}

/**
 * Khung Kính Lỏng Trong Suốt Sáng (Clear Liquid Glass) có hỗ trợ kéo thả tự do toàn màn hình.
 * - Blur cục bộ bằng RenderEffect (API 31+) CHỈ bên trong khung pill (tuyệt đối không làm mờ màn hình sau).
 * - Tách bạch hoàn toàn Drag vs Click bằng touchSlop trong onInterceptTouchEvent/onTouchEvent.
 */
private class DraggableClearGlassPill(
    context: Context,
    initialLiquidGlass: Boolean,
    private val touchSlop: Int,
    private val onDragStart: () -> Pair<Int, Int>,
    private val onDragMove: (Int, Int) -> Unit,
    private val onDragEnd: () -> Unit
) : FrameLayout(context) {

    private var liquidGlassEnabled: Boolean = initialLiquidGlass
    private val radiusPx = dpF(999f)
    private val strokePx = dpF(1f)
    private val rectF = RectF()
    private val clipPath = Path()

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val outerRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = strokePx
        color = Color.parseColor("#280F172A")
    }
    private val specularRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = strokePx
    }
    private val flatFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#A6000000")
    }
    private val flatRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = strokePx
        color = Color.parseColor("#3DFFFFFF")
    }

    private val frostChild = object : View(context) {
        private val blobPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        override fun onDraw(canvas: Canvas) {
            if (width <= 0 || height <= 0) return
            blobPaint.shader = RadialGradient(
                width * 0.24f,
                height * 0.10f,
                max(width, height) * 0.72f,
                intArrayOf(
                    Color.parseColor("#52FFFFFF"),
                    Color.parseColor("#1CE0F2FE"),
                    Color.TRANSPARENT
                ),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), blobPaint)
        }
    }.apply {
        isClickable = false
        isFocusable = false
        visibility = if (initialLiquidGlass) View.VISIBLE else View.GONE
        if (initialLiquidGlass && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching {
                setRenderEffect(
                    RenderEffect.createBlurEffect(dpF(12f), dpF(12f), Shader.TileMode.CLAMP)
                )
            }
        }
    }

    fun setLiquidGlassEnabled(enabled: Boolean) {
        if (liquidGlassEnabled == enabled) return
        liquidGlassEnabled = enabled
        if (!enabled) {
            frostChild.visibility = View.GONE
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                runCatching { frostChild.setRenderEffect(null) }
            }
        } else {
            frostChild.visibility = View.VISIBLE
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                runCatching {
                    frostChild.setRenderEffect(
                        RenderEffect.createBlurEffect(dpF(12f), dpF(12f), Shader.TileMode.CLAMP)
                    )
                }
            }
        }
        invalidate()
    }

    private var downRawX = 0f
    private var downRawY = 0f
    private var startX = 0
    private var startY = 0
    private var isDragging = false

    init {
        setWillNotDraw(false)
        clipToOutline = true
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                val r = min(radiusPx, min(view.width, view.height) * 0.5f)
                outline.setRoundRect(0, 0, view.width, view.height, r)
            }
        }
        addView(
            frostChild,
            LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        val effectiveR = min(radiusPx, min(w, h) * 0.5f)
        rectF.set(0f, 0f, w.toFloat(), h.toFloat())
        clipPath.reset()
        clipPath.addRoundRect(rectF, effectiveR, effectiveR, Path.Direction.CW)

        fillPaint.shader = LinearGradient(
            0f, 0f, 0f, h.toFloat(),
            intArrayOf(
                Color.parseColor("#36FFFFFF"),
                Color.parseColor("#26F8FAFC"),
                Color.parseColor("#30E2E8F0")
            ),
            floatArrayOf(0f, 0.52f, 1f),
            Shader.TileMode.CLAMP
        )
        sheenPaint.shader = LinearGradient(
            0f, 0f, 0f, h * 0.48f,
            intArrayOf(
                Color.parseColor("#38FFFFFF"),
                Color.TRANSPARENT
            ),
            null,
            Shader.TileMode.CLAMP
        )
        specularRimPaint.shader = LinearGradient(
            0f, 0f, w.toFloat(), h.toFloat(),
            intArrayOf(
                Color.parseColor("#CCFFFFFF"),
                Color.parseColor("#55FFFFFF"),
                Color.parseColor("#99FFFFFF")
            ),
            floatArrayOf(0f, 0.5f, 1f),
            Shader.TileMode.CLAMP
        )
    }

    override fun dispatchDraw(canvas: Canvas) {
        if (width > 0 && height > 0) {
            val r = min(radiusPx, min(width, height) * 0.5f)
            canvas.save()
            canvas.clipPath(clipPath)
            if (liquidGlassEnabled) {
                drawChild(canvas, frostChild, drawingTime)
                canvas.drawRect(rectF, fillPaint)
                canvas.drawRect(0f, 0f, width.toFloat(), height * 0.48f, sheenPaint)
            } else {
                // Chế độ tiết kiệm pin: đen mờ phẳng ~65% (#A6000000), không blur/sheen
                canvas.drawRect(rectF, flatFillPaint)
            }
            canvas.restore()

            for (i in 0 until childCount) {
                val child = getChildAt(i)
                if (child !== frostChild && child.visibility == View.VISIBLE) {
                    drawChild(canvas, child, drawingTime)
                }
            }

            val half = strokePx * 0.5f
            if (liquidGlassEnabled) {
                // Viền ngoài mảnh tối nhẹ để rõ form trên nền trắng (Zalo/Taobao)
                canvas.drawRoundRect(half, half, width - half, height - half, r, r, outerRimPaint)
                // Viền trong sáng phản quang thủy tinh
                val inset = strokePx * 1.4f
                canvas.drawRoundRect(
                    inset, inset, width - inset, height - inset,
                    max(0f, r - inset), max(0f, r - inset), specularRimPaint
                )
            } else {
                canvas.drawRoundRect(half, half, width - half, height - half, r, r, flatRimPaint)
            }
        } else {
            super.dispatchDraw(canvas)
        }
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = ev.rawX
                downRawY = ev.rawY
                val pos = onDragStart()
                startX = pos.first
                startY = pos.second
                isDragging = false
            }
            MotionEvent.ACTION_MOVE -> {
                val dist = hypot(
                    (ev.rawX - downRawX).toDouble(),
                    (ev.rawY - downRawY).toDouble()
                )
                if (dist > touchSlop) {
                    isDragging = true
                    return true
                }
            }
            MotionEvent.ACTION_UP,
            MotionEvent.ACTION_CANCEL -> {
                isDragging = false
            }
        }
        return false
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = ev.rawX
                downRawY = ev.rawY
                val pos = onDragStart()
                startX = pos.first
                startY = pos.second
                isDragging = false
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = ev.rawX - downRawX
                val dy = ev.rawY - downRawY
                if (!isDragging && hypot(dx.toDouble(), dy.toDouble()) > touchSlop) {
                    isDragging = true
                }
                if (isDragging) {
                    onDragMove(startX + dx.toInt(), startY + dy.toInt())
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (isDragging) {
                    isDragging = false
                    onDragEnd()
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                isDragging = false
                return true
            }
        }
        return super.onTouchEvent(ev)
    }

    private fun dpF(value: Float): Float =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value,
            resources.displayMetrics
        )
}

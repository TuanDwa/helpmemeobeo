package com.quickscreentrans.app.overlay

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.OvershootInterpolator
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.quickscreentrans.app.data.CircleChatHistoryStore
import com.quickscreentrans.app.data.CircleChatTurn
import kotlin.math.max
import kotlin.math.min

/**
 * Giao diện "Khoanh AI" chuẩn phong cách Google Circle to Search (CTS):
 * 1. Vùng khoanh sáng rõ kèm 4 góc bo trắng (L-shaped rounded corners) + viền glow đa sắc.
 * 2. Nút nổi dưới khung khoanh: [ Hỏi AI ] và [ Chọn chữ ] (OCR nhanh copy Clipboard).
 * 3. Bottom Sheet tối đặc (#FF18191E) tự nhảy lên ngay trên đỉnh bàn phím ảo (dual IME detection:
 *    WindowInsetsCompat.Type.ime() + AccessibilityWindowInfo.TYPE_INPUT_METHOD).
 * 4. Giữ nguyên lịch sử hội thoại bền vững (Multi-turn Chat) + Render Markdown sạch.
 */
class CircleToAskOverlayController(
    private val appContext: Context,
    private val historyStore: CircleChatHistoryStore,
    private val encodeCropToBase64: (Bitmap) -> String,
    private val onExtractTextFromCrop: (Bitmap, (Result<String>) -> Unit) -> Unit,
    private val queryImeHeightPx: () -> Int,
    private val onSendQuestion: (croppedJpegBase64: String?, question: String, onComplete: (Result<String>) -> Unit) -> Unit,
    private val onClosed: () -> Unit
) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val windowManager =
        appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private var selectionRoot: View? = null
    private var selectionActionPill: View? = null
    private var sheetRoot: View? = null
    private var sheetLayoutParams: WindowManager.LayoutParams? = null
    private var messagesContainer: LinearLayout? = null
    private var messagesScroll: ScrollView? = null
    private var inputField: EditText? = null
    private var sendBtn: TextView? = null
    private var loadingSpinner: ProgressBar? = null
    private var thumbnailView: ImageView? = null

    private var frozenBitmap: Bitmap? = null
    private var thumbnailBitmap: Bitmap? = null
    private var currentCroppedImageBase64: String? = null
    private var selectedRectInView: RectF? = null
    private var selectionViewW: Int = 0
    private var selectionViewH: Int = 0

    private var insetsImeHeightPx: Int = 0
    private var a11yImeHeightPx: Int = 0
    private var currentAppliedImePx: Int = -1
    private var maxScrollHeightPx: Int = dp(230)

    private var lastModelReply: String = ""
    private var isSending: Boolean = false

    private val imeCheckRunnable1 = Runnable {
        if (sheetRoot != null) {
            a11yImeHeightPx = queryImeHeightPx()
            applyKeyboardOffset()
        }
    }
    private val imeCheckRunnable2 = Runnable {
        if (sheetRoot != null) {
            a11yImeHeightPx = queryImeHeightPx()
            applyKeyboardOffset()
        }
    }

    fun isActive(): Boolean = selectionRoot != null || sheetRoot != null

    /**
     * Cơ chế dự phòng đọc chiều cao bàn phím từ AccessibilityService.getWindows()
     * đảm bảo khung Khoanh AI luôn nhảy lên trên bàn phím trên Xiaomi HyperOS.
     */
    fun updateKeyboardHeightFromAccessibility(heightPx: Int) {
        mainHandler.post {
            if (sheetRoot == null) return@post
            a11yImeHeightPx = heightPx.coerceAtLeast(0)
            applyKeyboardOffset()
        }
    }

    fun startSelection(screenshotBitmap: Bitmap) {
        mainHandler.post {
            if (!Settings.canDrawOverlays(appContext)) {
                safeRecycle(screenshotBitmap)
                Toast.makeText(
                    appContext,
                    "Chưa cấp quyền Hiển thị trên ứng dụng khác (Overlay).",
                    Toast.LENGTH_SHORT
                ).show()
                onClosed()
                return@post
            }

            closeAllInternal(notifyClosed = false)
            frozenBitmap = screenshotBitmap

            val root = FrameLayout(appContext)

            val frozenView = ImageView(appContext).apply {
                setImageBitmap(screenshotBitmap)
                scaleType = ImageView.ScaleType.FIT_XY
            }
            root.addView(
                frozenView,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )

            // Nút viên thuốc nổi xuất hiện ngay dưới vùng vừa khoanh: [ Hỏi AI | Chọn chữ ]
            val actionPill = LinearLayout(appContext).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                visibility = View.GONE
                setPadding(dp(6), dp(5), dp(6), dp(5))
                elevation = dpF(16f)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dpF(999f)
                    setColor(Color.parseColor("#E618191E"))
                    setStroke(dp(1), Color.parseColor("#44FFFFFF"))
                }
            }
            selectionActionPill = actionPill

            val askAiBtn = TextView(appContext).apply {
                text = "✦ Hỏi AI"
                isSingleLine = true
                gravity = Gravity.CENTER
                setTextColor(Color.parseColor("#04101E"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setTypeface(typeface, Typeface.BOLD)
                setPadding(dp(12), dp(6), dp(12), dp(6))
                background = roundedBg("#E638BDF8", 999f)
                attachSpringPress(this)
                setOnClickListener {
                    val rect = selectedRectInView ?: return@setOnClickListener
                    handleRegionSelected(rect, selectionViewW, selectionViewH)
                }
            }
            val selectTextBtn = TextView(appContext).apply {
                text = "Chọn chữ"
                isSingleLine = true
                gravity = Gravity.CENTER
                setTextColor(Color.parseColor("#F4F4F5"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setTypeface(typeface, Typeface.BOLD)
                setPadding(dp(12), dp(6), dp(12), dp(6))
                background = roundedBg("#2EFFFFFF", 999f)
                attachSpringPress(this)
                setOnClickListener {
                    val rect = selectedRectInView ?: return@setOnClickListener
                    handleSelectTextFromRegion(rect, selectionViewW, selectionViewH)
                }
            }
            actionPill.addView(
                askAiBtn,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(6) }
            )
            actionPill.addView(
                selectTextBtn,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )

            val selectorView = CircleSelectionView(
                context = appContext,
                onDragStarted = {
                    selectedRectInView = null
                    actionPill.visibility = View.GONE
                },
                onRegionLocked = { rectInView, viewW, viewH ->
                    selectedRectInView = RectF(rectInView)
                    selectionViewW = viewW
                    selectionViewH = viewH
                    positionActionPillBelowRect(actionPill, rectInView, viewW, viewH)
                }
            )
            root.addView(
                selectorView,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
            root.addView(
                actionPill,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP or Gravity.START
                )
            )

            // Thanh hướng dẫn gọn ở mép trên: Khoanh vùng | Cả màn hình | Hủy ✕
            val topGlass = LiquidGlassFrameLayout(appContext, radiusDp = 999f).apply {
                elevation = dpF(14f)
            }
            val topRow = LinearLayout(appContext).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(6), dp(8), dp(6))
            }
            val hintLabel = TextView(appContext).apply {
                text = "Khoanh vùng"
                isSingleLine = true
                maxLines = 1
                setTextColor(Color.parseColor("#F4F4F5"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setTypeface(typeface, Typeface.BOLD)
            }
            val fullScreenBtn = TextView(appContext).apply {
                text = "Cả màn hình"
                isSingleLine = true
                maxLines = 1
                gravity = Gravity.CENTER
                setTextColor(Color.parseColor("#E0F2FE"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTypeface(typeface, Typeface.BOLD)
                setPadding(dp(10), dp(5), dp(10), dp(5))
                background = roundedBg("#3838BDF8", 999f)
                attachSpringPress(this)
                setOnClickListener {
                    handleFullScreenSelected()
                }
            }
            val cancelBtn = TextView(appContext).apply {
                text = "Hủy ✕"
                isSingleLine = true
                maxLines = 1
                gravity = Gravity.CENTER
                setTextColor(Color.parseColor("#FECDD3"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTypeface(typeface, Typeface.BOLD)
                setPadding(dp(10), dp(5), dp(10), dp(5))
                background = roundedBg("#3DFB7185", 999f)
                attachSpringPress(this)
                setOnClickListener {
                    closeAllInternal(notifyClosed = true)
                }
            }
            topRow.addView(
                hintLabel,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(8) }
            )
            topRow.addView(
                fullScreenBtn,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(6) }
            )
            topRow.addView(
                cancelBtn,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
            topGlass.addView(
                topRow,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )

            val topParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply {
                topMargin = getStatusBarHeightPx() + dp(12)
            }
            root.addView(topGlass, topParams)

            val winParams = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }

            runCatching {
                windowManager.addView(root, winParams)
                selectionRoot = root
            }.onFailure { err ->
                Log.e(TAG, "Lỗi mở overlay chọn vùng Khoanh AI", err)
                closeAllInternal(notifyClosed = true)
            }
        }
    }

    private fun positionActionPillBelowRect(
        actionPill: View,
        rect: RectF,
        viewW: Int,
        viewH: Int
    ) {
        actionPill.visibility = View.VISIBLE
        actionPill.measure(
            View.MeasureSpec.makeMeasureSpec(viewW, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(viewH, View.MeasureSpec.AT_MOST)
        )
        val pw = actionPill.measuredWidth
        val ph = actionPill.measuredHeight
        val lp = actionPill.layoutParams as? FrameLayout.LayoutParams ?: return
        val desiredLeft = (rect.centerX() - pw * 0.5f).toInt()
        lp.leftMargin = desiredLeft.coerceIn(dp(12), max(dp(12), viewW - pw - dp(12)))
        val belowTop = (rect.bottom + dp(12)).toInt()
        val aboveTop = (rect.top - ph - dp(12)).toInt()
        lp.topMargin = if (belowTop + ph <= viewH - dp(24)) {
            belowTop
        } else {
            aboveTop.coerceIn(getStatusBarHeightPx() + dp(60), max(getStatusBarHeightPx() + dp(60), viewH - ph - dp(20)))
        }
        actionPill.layoutParams = lp
    }

    private fun handleSelectTextFromRegion(rectInView: RectF, viewW: Int, viewH: Int) {
        val src = frozenBitmap ?: return
        if (src.isRecycled || viewW <= 0 || viewH <= 0) {
            closeAllInternal(notifyClosed = true)
            return
        }

        val scaleX = src.width.toFloat() / viewW.toFloat()
        val scaleY = src.height.toFloat() / viewH.toFloat()
        val left = (rectInView.left * scaleX).toInt().coerceIn(0, src.width - 2)
        val top = (rectInView.top * scaleY).toInt().coerceIn(0, src.height - 2)
        val right = (rectInView.right * scaleX).toInt().coerceIn(left + 1, src.width)
        val bottom = (rectInView.bottom * scaleY).toInt().coerceIn(top + 1, src.height)

        val ocrBitmap = runCatching {
            Bitmap.createBitmap(src, left, top, (right - left).coerceAtLeast(1), (bottom - top).coerceAtLeast(1))
        }.getOrNull()

        removeSelectionView()
        safeRecycle(frozenBitmap)
        frozenBitmap = null

        if (ocrBitmap == null) {
            Toast.makeText(appContext, "Không thể cắt vùng chọn chữ.", Toast.LENGTH_SHORT).show()
            closeAllInternal(notifyClosed = true)
            return
        }

        Toast.makeText(appContext, "Đang quét chữ trong vùng chọn...", Toast.LENGTH_SHORT).show()
        onExtractTextFromCrop(ocrBitmap) { result ->
            safeRecycle(ocrBitmap)
            mainHandler.post {
                result.fold(
                    onSuccess = { extracted ->
                        if (extracted.isNotBlank()) {
                            copyToClipboard("QuickScreenTrans-OCR", extracted, "Đã copy chữ đã chọn")
                        } else {
                            Toast.makeText(appContext, "Không tìm thấy chữ trong vùng chọn.", Toast.LENGTH_SHORT).show()
                        }
                    },
                    onFailure = {
                        Toast.makeText(appContext, "Lỗi nhận diện chữ.", Toast.LENGTH_SHORT).show()
                    }
                )
                closeAllInternal(notifyClosed = true)
            }
        }
    }

    private fun handleFullScreenSelected() {
        val src = frozenBitmap ?: return
        if (src.isRecycled) {
            closeAllInternal(notifyClosed = true)
            return
        }
        var thumb: Bitmap? = null
        try {
            currentCroppedImageBase64 = encodeCropToBase64(src)
            Log.i(TAG, "KhoanhAI encoded full-screen base64 length=${currentCroppedImageBase64?.length ?: 0}")
            val thumbMax = 140
            val thumbScale = min(1f, thumbMax.toFloat() / max(src.width, src.height).toFloat())
            val tW = max(1, (src.width * thumbScale).toInt())
            val tH = max(1, (src.height * thumbScale).toInt())
            thumb = Bitmap.createScaledBitmap(src, tW, tH, true)
            if (thumb === src) {
                thumb = src.copy(Bitmap.Config.ARGB_8888, false)
            }
        } catch (err: Throwable) {
            Log.e(TAG, "Lỗi chụp toàn màn hình Khoanh AI", err)
            safeRecycle(thumb)
            Toast.makeText(appContext, "Không thể xử lý ảnh toàn màn hình.", Toast.LENGTH_SHORT).show()
            closeAllInternal(notifyClosed = true)
            return
        } finally {
            removeSelectionView()
            safeRecycle(frozenBitmap)
            frozenBitmap = null
        }

        replaceThumbnail(thumb)
        showChatSheet()
    }

    private fun handleRegionSelected(rectInView: RectF, viewW: Int, viewH: Int) {
        val src = frozenBitmap ?: return
        if (src.isRecycled || viewW <= 0 || viewH <= 0) {
            closeAllInternal(notifyClosed = true)
            return
        }

        val scaleX = src.width.toFloat() / viewW.toFloat()
        val scaleY = src.height.toFloat() / viewH.toFloat()

        val left = (rectInView.left * scaleX).toInt().coerceIn(0, src.width - 2)
        val top = (rectInView.top * scaleY).toInt().coerceIn(0, src.height - 2)
        val right = (rectInView.right * scaleX).toInt().coerceIn(left + 1, src.width)
        val bottom = (rectInView.bottom * scaleY).toInt().coerceIn(top + 1, src.height)
        val cropW = (right - left).coerceAtLeast(1)
        val cropH = (bottom - top).coerceAtLeast(1)

        var cropped: Bitmap? = null
        var thumb: Bitmap? = null
        try {
            cropped = Bitmap.createBitmap(src, left, top, cropW, cropH)
            currentCroppedImageBase64 = encodeCropToBase64(cropped)
            Log.i(TAG, "KhoanhAI encoded crop base64 length=${currentCroppedImageBase64?.length ?: 0}")

            val thumbMax = 140
            val thumbScale = min(1f, thumbMax.toFloat() / max(cropW, cropH).toFloat())
            val tW = max(1, (cropW * thumbScale).toInt())
            val tH = max(1, (cropH * thumbScale).toInt())
            thumb = Bitmap.createScaledBitmap(cropped, tW, tH, true)
            if (thumb === cropped) {
                thumb = cropped.copy(Bitmap.Config.ARGB_8888, false)
            }
        } catch (err: Throwable) {
            Log.e(TAG, "Lỗi cắt ảnh vùng Khoanh AI", err)
            safeRecycle(cropped)
            safeRecycle(thumb)
            Toast.makeText(appContext, "Không thể cắt vùng đã chọn.", Toast.LENGTH_SHORT).show()
            closeAllInternal(notifyClosed = true)
            return
        } finally {
            safeRecycle(cropped)
            removeSelectionView()
            safeRecycle(frozenBitmap)
            frozenBitmap = null
        }

        replaceThumbnail(thumb)
        showChatSheet()
    }

    private fun showChatSheet() {
        removeSheetView()
        insetsImeHeightPx = 0
        a11yImeHeightPx = 0
        currentAppliedImePx = -1
        maxScrollHeightPx = dp(230)

        val bounds = windowManager.currentWindowMetrics.bounds
        val sheetWidth = min(max(dp(280), bounds.width() - dp(12)), dp(420))

        // Nền tối đặc (#FF18191E) chuẩn Google CTS, bo góc 24dp, viền sáng mảnh 1dp (#26FFFFFF)
        val solidCard = FrameLayout(appContext).apply {
            elevation = dpF(20f)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(24f)
                setColor(Color.parseColor("#FF18191E"))
                setStroke(dp(1), Color.parseColor("#26FFFFFF"))
            }
        }

        // Cơ chế 1: Đọc chiều cao bàn phím qua WindowInsetsCompat.Type.ime()
        ViewCompat.setOnApplyWindowInsetsListener(solidCard) { _, insets ->
            val imeBottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            insetsImeHeightPx = imeBottom
            applyKeyboardOffset()
            insets
        }

        val content = LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(12))
        }

        // Thanh kéo ngang mảnh (drag handle) chính giữa mép trên
        val handleBar = View(appContext).apply {
            background = roundedBg("#55FFFFFF", 999f)
        }
        content.addView(
            handleBar,
            LinearLayout.LayoutParams(dp(36), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(8)
            }
        )

        // === Hàng nhập câu hỏi kiểu Google CTS gốc ngay trên đầu ===
        val inputCapsule = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(5), dp(6), dp(5))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(999f)
                setColor(Color.parseColor("#24262E"))
                setStroke(dp(1), Color.parseColor("#26FFFFFF"))
            }
        }

        val sparkIcon = TextView(appContext).apply {
            text = "✦"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#60A5FA"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTypeface(typeface, Typeface.BOLD)
        }

        val thumbImg = ImageView(appContext).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setImageBitmap(thumbnailBitmap)
            background = roundedBg("#22FFFFFF", 8f)
            clipToOutline = true
        }
        thumbnailView = thumbImg

        val edit = EditText(appContext).apply {
            hint = "Hỏi về ảnh này..."
            setHintTextColor(Color.parseColor("#9CA3AF"))
            setTextColor(Color.parseColor("#FFFFFF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            maxLines = 2
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            imeOptions = EditorInfo.IME_ACTION_SEND
            background = null
            setPadding(dp(8), dp(4), dp(6), dp(4))
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) {
                    val q = text?.toString()?.trim().orEmpty()
                    if (q.isNotEmpty()) submitQuestion(q)
                    true
                } else {
                    false
                }
            }
            setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus) {
                    mainHandler.removeCallbacks(imeCheckRunnable1)
                    mainHandler.removeCallbacks(imeCheckRunnable2)
                    mainHandler.postDelayed(imeCheckRunnable1, 180L)
                    mainHandler.postDelayed(imeCheckRunnable2, 380L)
                }
            }
        }
        inputField = edit

        val btnSend = TextView(appContext).apply {
            text = "Gửi"
            isSingleLine = true
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#04101E"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(12), 0, dp(12), 0)
            background = roundedBg("#E660A5FA", 999f)
            attachSpringPress(this)
            setOnClickListener {
                val q = edit.text?.toString()?.trim().orEmpty()
                if (q.isNotEmpty()) {
                    submitQuestion(q)
                } else if (!currentCroppedImageBase64.isNullOrBlank()) {
                    submitQuestion("Hãy giải thích nội dung trong vùng ảnh này.")
                }
            }
        }
        sendBtn = btnSend

        inputCapsule.addView(sparkIcon, LinearLayout.LayoutParams(dp(24), dp(24)).apply { marginEnd = dp(4) })
        inputCapsule.addView(thumbImg, LinearLayout.LayoutParams(dp(34), dp(34)).apply { marginEnd = dp(4) })
        inputCapsule.addView(edit, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        inputCapsule.addView(btnSend, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(32)))

        content.addView(inputCapsule, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // === Hàng nút thao tác cuộn ngang: Giải thích | Tóm tắt | Dịch & phân tích | Chat mới | Copy | X ===
        val actionScroll = HorizontalScrollView(appContext).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            isFillViewport = false
            setPadding(0, dp(8), 0, dp(8))
        }
        val actionRow = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val chipExplain = createCtsChip("Giải thích", "#2438BDF8", "#E0F2FE") {
            submitQuestion("Hãy giải thích ngắn gọn và rõ ràng nội dung trong vùng ảnh này.")
        }
        val chipSummary = createCtsChip("Tóm tắt", "#2434D399", "#D1FAE5") {
            submitQuestion("Hãy tóm tắt các ý chính quan trọng nhất trong vùng ảnh này.")
        }
        val chipTranslate = createCtsChip("Dịch & phân tích", "#24A78BFA", "#EDE9FE") {
            submitQuestion("Hãy dịch toàn bộ chữ trong vùng ảnh sang tiếng Việt và phân tích ý nghĩa/lưu ý quan trọng (giá, size, thuật ngữ nếu có).")
        }
        val chipNewChat = createCtsChip("Chat mới", "#24FBBF24", "#FEF08A") {
            historyStore.clearHistory()
            lastModelReply = ""
            renderHistory(historyStore.loadHistory())
            Toast.makeText(appContext, "Đã tạo cuộc trò chuyện mới", Toast.LENGTH_SHORT).show()
        }
        val chipCopy = createCtsChip("Copy", "#2422D3EE", "#BAE6FD") {
            if (lastModelReply.isNotBlank()) {
                copyToClipboard("QuickScreenTrans-AI", lastModelReply, "Đã copy câu trả lời AI")
            } else {
                Toast.makeText(appContext, "Chưa có câu trả lời để copy.", Toast.LENGTH_SHORT).show()
            }
        }
        val chipClose = createCtsChip("✕", "#38475569", "#F4F4F5") {
            closeAllInternal(notifyClosed = true)
        }

        actionRow.addView(chipExplain, chipParams(6))
        actionRow.addView(chipSummary, chipParams(6))
        actionRow.addView(chipTranslate, chipParams(6))
        actionRow.addView(chipNewChat, chipParams(6))
        actionRow.addView(chipCopy, chipParams(6))
        actionRow.addView(chipClose, chipParams(0))
        actionScroll.addView(
            actionRow,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        content.addView(actionScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // === Tiêu đề ✦ AI Overview ===
        val overviewHeader = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(2), dp(2), dp(6))
        }
        val overviewTitle = TextView(appContext).apply {
            text = "✦ AI Overview"
            isSingleLine = true
            setTextColor(Color.parseColor("#93C5FD"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(typeface, Typeface.BOLD)
        }
        loadingSpinner = ProgressBar(appContext, null, android.R.attr.progressBarStyleSmall).apply {
            isIndeterminate = true
            visibility = View.GONE
        }
        overviewHeader.addView(overviewTitle, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        overviewHeader.addView(loadingSpinner, LinearLayout.LayoutParams(dp(16), dp(16)))
        content.addView(overviewHeader, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        content.addView(createHairlineDivider())

        // === Khu vực nội dung đa lượt bền vững (tự thu maxHeight khi bàn phím mở) ===
        val scrollView = object : ScrollView(appContext) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val maxHSpec = MeasureSpec.makeMeasureSpec(maxScrollHeightPx, MeasureSpec.AT_MOST)
                super.onMeasure(widthMeasureSpec, maxHSpec)
            }
        }.apply {
            isVerticalScrollBarEnabled = true
        }
        messagesScroll = scrollView

        val msgList = LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(2), dp(8), dp(2), dp(4))
        }
        messagesContainer = msgList
        scrollView.addView(
            msgList,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        content.addView(scrollView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        solidCard.addView(
            content,
            FrameLayout.LayoutParams(sheetWidth, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        val params = WindowManager.LayoutParams(
            sheetWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(12)
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }

        runCatching {
            windowManager.addView(solidCard, params)
            sheetRoot = solidCard
            sheetLayoutParams = params
            val history = historyStore.loadHistory()
            lastModelReply = history.lastOrNull { it.role == "model" }?.text.orEmpty()
            renderHistory(history)
            a11yImeHeightPx = queryImeHeightPx()
            applyKeyboardOffset()
        }.onFailure { err ->
            Log.e(TAG, "Lỗi mở CTS Bottom Sheet Khoanh AI", err)
            closeAllInternal(notifyClosed = true)
        }
    }

    private fun applyKeyboardOffset() {
        val root = sheetRoot ?: return
        val params = sheetLayoutParams ?: return
        val targetIme = max(insetsImeHeightPx, a11yImeHeightPx)
        if (targetIme == currentAppliedImePx) return
        currentAppliedImePx = targetIme

        params.y = if (targetIme > 0) targetIme + dp(8) else dp(12)
        maxScrollHeightPx = if (targetIme > 0) dp(120) else dp(230)
        messagesScroll?.requestLayout()

        runCatching {
            if (root.isAttachedToWindow || root.parent != null) {
                windowManager.updateViewLayout(root, params)
            }
        }.onFailure { err ->
            Log.e(TAG, "Lỗi đẩy khung Khoanh AI lên trên bàn phím", err)
        }
    }

    private fun submitQuestion(question: String) {
        if (isSending) return
        val clean = question.trim()
        if (clean.isEmpty()) return

        // Giữ nguyên currentCroppedImageBase64 suốt phiên mở Khoanh AI để mọi nút gợi ý & câu hỏi nối tiếp
        // đều gửi kèm ảnh inline_data chính xác, chỉ xóa khi người dùng đóng sheet hoặc khoanh ảnh mới.
        val cropToSend = currentCroppedImageBase64
        if (cropToSend.isNullOrBlank()) {
            Log.w(TAG, "KhoanhAI sending question WITHOUT image")
        } else {
            Log.i(TAG, "KhoanhAI sending question WITH image base64Len=${cropToSend.length}")
        }
        isSending = true
        inputField?.setText("")
        setSendingUi(true)

        appendBubble("user", clean, hasImage = !cropToSend.isNullOrBlank())
        scrollMessagesToBottom()

        onSendQuestion(cropToSend, clean) { result ->
            mainHandler.post {
                isSending = false
                setSendingUi(false)
                result.fold(
                    onSuccess = { reply ->
                        lastModelReply = reply
                        renderHistory(historyStore.loadHistory())
                    },
                    onFailure = { err ->
                        Toast.makeText(
                            appContext,
                            err.localizedMessage ?: "Lỗi gọi Gemini AI.",
                            Toast.LENGTH_SHORT
                        ).show()
                        renderHistory(historyStore.loadHistory())
                    }
                )
            }
        }
    }

    private fun setSendingUi(sending: Boolean) {
        loadingSpinner?.visibility = if (sending) View.VISIBLE else View.GONE
        sendBtn?.isEnabled = !sending
        sendBtn?.alpha = if (sending) 0.5f else 1f
    }

    private fun renderHistory(turns: List<CircleChatTurn>) {
        val list = messagesContainer ?: return
        list.removeAllViews()
        if (turns.isEmpty()) {
            val emptyHint = TextView(appContext).apply {
                text = "Chọn gợi ý hoặc gõ câu hỏi về ảnh. Cuộc trò chuyện sẽ tự động ghi nhớ ngữ cảnh cũ."
                setTextColor(Color.parseColor("#CBD5E1"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setPadding(dp(8), dp(12), dp(8), dp(12))
                gravity = Gravity.CENTER
            }
            list.addView(emptyHint)
            return
        }
        for (turn in turns) {
            appendBubble(turn.role, turn.text, turn.hasImage)
        }
        scrollMessagesToBottom()
    }

    private fun appendBubble(role: String, text: String, hasImage: Boolean) {
        val list = messagesContainer ?: return
        val isModel = role == "model"
        val wrapper = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = if (isModel) Gravity.START else Gravity.END
            setPadding(0, dp(3), 0, dp(3))
        }
        val bubble = TextView(appContext).apply {
            this.text = if (isModel) {
                renderBasicMarkdown(text)
            } else if (hasImage) {
                "🖼 $text"
            } else {
                text
            }
            setTextColor(Color.parseColor(if (isModel) "#F4F4F5" else "#FFFFFF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setLineSpacing(0f, 1.24f)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            maxWidth = dp(330)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(14f)
                setColor(Color.parseColor(if (isModel) "#22242C" else "#2563EB"))
                if (isModel) {
                    setStroke(dp(1), Color.parseColor("#1AFFFFFF"))
                }
            }
            setOnLongClickListener {
                copyToClipboard("QuickScreenTrans-AI", text, "Đã copy tin nhắn")
                true
            }
        }
        wrapper.addView(
            bubble,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        list.addView(
            wrapper,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
    }

    private fun scrollMessagesToBottom() {
        messagesScroll?.post {
            messagesScroll?.fullScroll(View.FOCUS_DOWN)
        }
    }

    private fun renderBasicMarkdown(raw: String): CharSequence {
        val out = SpannableStringBuilder()
        val lines = raw.replace("\r\n", "\n").split("\n")
        for ((idx, originalLine) in lines.withIndex()) {
            if (idx > 0) out.append("\n")
            val trimmedStart = originalLine.trimStart()
            val indentLen = originalLine.length - trimmedStart.length
            val indent = if (indentLen > 0) " ".repeat(min(indentLen, 4)) else ""

            val headingMatch = HEADING_REGEX.matchEntire(trimmedStart)
            if (headingMatch != null) {
                val start = out.length
                appendInlineMarkdown(out, headingMatch.groupValues[1])
                if (out.length > start) {
                    out.setSpan(StyleSpan(Typeface.BOLD), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                continue
            }

            val bulletMatch = BULLET_REGEX.matchEntire(trimmedStart)
            if (bulletMatch != null) {
                out.append(indent).append("• ")
                appendInlineMarkdown(out, bulletMatch.groupValues[1])
                continue
            }

            appendInlineMarkdown(out, originalLine)
        }
        return out
    }

    private fun appendInlineMarkdown(out: SpannableStringBuilder, line: String) {
        var i = 0
        val n = line.length
        while (i < n) {
            if (line.startsWith("**", i)) {
                val end = line.indexOf("**", i + 2)
                if (end > i + 2) {
                    val start = out.length
                    out.append(line.substring(i + 2, end))
                    out.setSpan(StyleSpan(Typeface.BOLD), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    i = end + 2
                    continue
                }
            }
            if (line[i] == '`') {
                val end = line.indexOf('`', i + 1)
                if (end > i + 1) {
                    val start = out.length
                    out.append(line.substring(i + 1, end))
                    out.setSpan(TypefaceSpan("monospace"), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    out.setSpan(
                        BackgroundColorSpan(Color.parseColor("#2AFFFFFF")),
                        start,
                        out.length,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                    i = end + 1
                    continue
                }
            }
            if (line[i] == '*' && (i + 1 < n && !line[i + 1].isWhitespace())) {
                val end = line.indexOf('*', i + 1)
                if (end > i + 1 && !line[end - 1].isWhitespace()) {
                    val start = out.length
                    out.append(line.substring(i + 1, end))
                    out.setSpan(StyleSpan(Typeface.ITALIC), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    i = end + 1
                    continue
                }
            }
            out.append(line[i])
            i++
        }
    }

    private fun createHairlineDivider(): View = View(appContext).apply {
        setBackgroundColor(Color.parseColor("#28FFFFFF"))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            dp(1)
        )
    }

    private fun createCtsChip(
        label: String,
        bgHex: String,
        textHex: String,
        onClick: () -> Unit
    ): TextView {
        return TextView(appContext).apply {
            text = label
            isSingleLine = true
            maxLines = 1
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor(textHex))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(11), 0, dp(11), 0)
            background = roundedBg(bgHex, 999f)
            attachSpringPress(this)
            setOnClickListener { onClick() }
        }
    }

    private fun chipParams(endDp: Int): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(30)).apply {
            if (endDp > 0) marginEnd = dp(endDp)
        }

    private fun attachSpringPress(view: View) {
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.animate().scaleX(0.94f).scaleY(0.94f).setDuration(90L).start()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate().scaleX(1.0f).scaleY(1.0f).setDuration(200L)
                        .setInterpolator(OvershootInterpolator(1.6f)).start()
                }
            }
            false
        }
    }

    fun close() {
        mainHandler.post {
            closeAllInternal(notifyClosed = true)
        }
    }

    private fun closeAllInternal(notifyClosed: Boolean) {
        mainHandler.removeCallbacks(imeCheckRunnable1)
        mainHandler.removeCallbacks(imeCheckRunnable2)
        removeSelectionView()
        removeSheetView()
        safeRecycle(frozenBitmap)
        frozenBitmap = null
        replaceThumbnail(null)
        currentCroppedImageBase64 = null
        selectedRectInView = null
        isSending = false
        insetsImeHeightPx = 0
        a11yImeHeightPx = 0
        currentAppliedImePx = -1
        if (notifyClosed) {
            onClosed()
        }
    }

    private fun removeSelectionView() {
        selectionActionPill = null
        val v = selectionRoot ?: return
        safeRemoveView(v)
        selectionRoot = null
    }

    private fun removeSheetView() {
        val v = sheetRoot ?: return
        safeRemoveView(v)
        sheetRoot = null
        sheetLayoutParams = null
        messagesContainer = null
        messagesScroll = null
        inputField = null
        sendBtn = null
        loadingSpinner = null
        thumbnailView = null
    }

    private fun replaceThumbnail(newThumb: Bitmap?) {
        val old = thumbnailBitmap
        thumbnailBitmap = newThumb
        thumbnailView?.setImageBitmap(newThumb)
        if (old != null && old !== newThumb) {
            safeRecycle(old)
        }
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

    private fun safeRecycle(bmp: Bitmap?) {
        if (bmp != null && !bmp.isRecycled) {
            runCatching { bmp.recycle() }
        }
    }

    private fun copyToClipboard(label: String, content: String?, toastMsg: String) {
        val safeText = content?.trim()
        if (safeText.isNullOrBlank()) return
        mainHandler.post {
            try {
                val cm = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    ?: return@post
                cm.setPrimaryClip(ClipData.newPlainText(label, safeText))
                Toast.makeText(appContext, toastMsg, Toast.LENGTH_SHORT).show()
            } catch (err: Throwable) {
                Log.e(TAG, "Lỗi copyToClipboard Khoanh AI", err)
                runCatching {
                    Toast.makeText(appContext, "Không thể copy nội dung.", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun getStatusBarHeightPx(): Int {
        return runCatching {
            val insets = windowManager.currentWindowMetrics.windowInsets
                .getInsetsIgnoringVisibility(WindowInsets.Type.statusBars())
            if (insets.top > 0) insets.top else dp(28)
        }.getOrDefault(dp(28))
    }

    private fun roundedBg(hexColor: String, radiusDp: Float): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpF(radiusDp)
            setColor(Color.parseColor(hexColor))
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
        private const val TAG = "CircleToAskOverlay"
        private val HEADING_REGEX = Regex("^#{1,6}\\s+(.+)$")
        private val BULLET_REGEX = Regex("^[*\\-•]\\s+(.+)$")
    }
}

/**
 * View chọn vùng kiểu Google Circle to Search gốc:
 * - Khoét sáng vùng chọn bằng PorterDuff.Mode.CLEAR.
 * - Viền ánh sáng đa sắc mờ nhẹ (CTS glow) + 4 góc bo trắng hình chữ L sắc nét.
 */
private class CircleSelectionView(
    context: Context,
    private val onDragStarted: () -> Unit,
    private val onRegionLocked: (RectF, Int, Int) -> Unit
) : View(context) {

    private val scrimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#88000000")
        style = Paint.Style.FILL
    }
    private val clearPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
        style = Paint.Style.FILL
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dpF(6f)
        alpha = 190
    }
    private val cornerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = dpF(4f)
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val freePathPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#E0F2FE")
        style = Paint.Style.STROKE
        strokeWidth = dpF(3f)
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val freePath = Path()
    private val currentRect = RectF()
    private val lockedRect = RectF()
    private var isDrawing = false
    private val minSelectionPx = dpF(24f)
    private val cornerR = dpF(14f)

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0) {
            glowPaint.shader = LinearGradient(
                0f, 0f, w.toFloat(), h.toFloat(),
                intArrayOf(
                    Color.parseColor("#38BDF8"),
                    Color.parseColor("#60A5FA"),
                    Color.parseColor("#FBBF24"),
                    Color.parseColor("#34D399")
                ),
                null,
                Shader.TileMode.CLAMP
            )
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val saveCount = canvas.saveLayer(0f, 0f, width.toFloat(), height.toFloat(), null)
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), scrimPaint)

        val displayRect = when {
            isDrawing && currentRect.width() > 6f && currentRect.height() > 6f -> currentRect
            !lockedRect.isEmpty -> lockedRect
            else -> null
        }

        if (displayRect != null) {
            canvas.drawRoundRect(displayRect, cornerR, cornerR, clearPaint)
        }
        canvas.restoreToCount(saveCount)

        if (displayRect != null) {
            canvas.drawRoundRect(displayRect, cornerR, cornerR, glowPaint)
            drawCtsCorners(canvas, displayRect)
        }

        if (isDrawing && !freePath.isEmpty) {
            canvas.drawPath(freePath, freePathPaint)
        }
    }

    private fun drawCtsCorners(canvas: Canvas, r: RectF) {
        val arm = min(dpF(22f), min(r.width(), r.height()) * 0.28f)
        val rad = min(cornerR, arm * 0.85f)
        val d = rad * 2f

        val p = Path()
        // Góc trên-trái
        p.moveTo(r.left, r.top + arm)
        p.lineTo(r.left, r.top + rad)
        p.arcTo(r.left, r.top, r.left + d, r.top + d, 180f, 90f, false)
        p.lineTo(r.left + arm, r.top)

        // Góc trên-phải
        p.moveTo(r.right - arm, r.top)
        p.lineTo(r.right - rad, r.top)
        p.arcTo(r.right - d, r.top, r.right, r.top + d, 270f, 90f, false)
        p.lineTo(r.right, r.top + arm)

        // Góc dưới-phải
        p.moveTo(r.right, r.bottom - arm)
        p.lineTo(r.right, r.bottom - rad)
        p.arcTo(r.right - d, r.bottom - d, r.right, r.bottom, 0f, 90f, false)
        p.lineTo(r.right - arm, r.bottom)

        // Góc dưới-trái
        p.moveTo(r.left + arm, r.bottom)
        p.lineTo(r.left + rad, r.bottom)
        p.arcTo(r.left, r.bottom - d, r.left + d, r.bottom, 90f, 90f, false)
        p.lineTo(r.left, r.bottom - arm)

        canvas.drawPath(p, cornerPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val x = event.x.coerceIn(0f, width.toFloat())
        val y = event.y.coerceIn(0f, height.toFloat())
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                isDrawing = true
                lockedRect.setEmpty()
                freePath.reset()
                freePath.moveTo(x, y)
                currentRect.set(x, y, x, y)
                onDragStarted()
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                freePath.lineTo(x, y)
                currentRect.union(x, y)
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP -> {
                isDrawing = false
                currentRect.union(x, y)
                freePath.reset()
                if (currentRect.width() >= minSelectionPx && currentRect.height() >= minSelectionPx) {
                    lockedRect.set(currentRect)
                    onRegionLocked(RectF(lockedRect), width, height)
                } else {
                    lockedRect.setEmpty()
                }
                currentRect.setEmpty()
                invalidate()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                isDrawing = false
                freePath.reset()
                currentRect.setEmpty()
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun dpF(value: Float): Float =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value,
            resources.displayMetrics
        )
}

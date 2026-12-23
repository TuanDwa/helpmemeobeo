package com.quickscreentrans.app.overlay

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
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
import com.quickscreentrans.app.data.CircleChatHistoryStore
import com.quickscreentrans.app.data.CircleChatTurn
import kotlin.math.max
import kotlin.math.min

/**
 * Quản lý luồng "Khoanh AI" (Circle-to-Ask) thay thế Mi CTS trên Xiaomi HyperOS:
 * 1. Đóng băng khung hình và cho phép khoanh tròn tự do hoặc kéo khung chữ nhật.
 * 2. Cắt ảnh vùng khoanh chỉ trong RAM (tuyệt đối không lưu MediaStore/Gallery), gọi recycle() ngay.
 * 3. Mở Mini Bottom Sheet Overlay kiểu Liquid Glass iPhone với lịch sử chat đa lượt bền vững.
 */
class CircleToAskOverlayController(
    private val appContext: Context,
    private val historyStore: CircleChatHistoryStore,
    private val encodeCropToBase64: (Bitmap) -> String,
    private val onSendQuestion: (croppedJpegBase64: String?, question: String, onComplete: (Result<String>) -> Unit) -> Unit,
    private val onClosed: () -> Unit
) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val windowManager =
        appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private var selectionRoot: View? = null
    private var sheetRoot: View? = null
    private var messagesContainer: LinearLayout? = null
    private var messagesScroll: ScrollView? = null
    private var inputField: EditText? = null
    private var sendBtn: TextView? = null
    private var loadingSpinner: ProgressBar? = null
    private var thumbnailView: ImageView? = null
    private var previewRow: View? = null

    private var frozenBitmap: Bitmap? = null
    private var thumbnailBitmap: Bitmap? = null
    private var pendingCropBase64: String? = null
    private var lastModelReply: String = ""
    private var isSending: Boolean = false

    fun isActive(): Boolean = selectionRoot != null || sheetRoot != null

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

            val selectorView = CircleSelectionView(appContext) { rectInView, viewW, viewH ->
                handleRegionSelected(rectInView, viewW, viewH)
            }
            root.addView(
                selectorView,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )

            // Thanh hướng dẫn Kính lỏng ở phía trên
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

    private fun handleFullScreenSelected() {
        val src = frozenBitmap ?: return
        if (src.isRecycled) {
            closeAllInternal(notifyClosed = true)
            return
        }
        var thumb: Bitmap? = null
        try {
            pendingCropBase64 = encodeCropToBase64(src)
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
            pendingCropBase64 = encodeCropToBase64(cropped)

            // Tạo thumbnail nhỏ (<= 140px) chỉ lưu trong RAM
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
            // Giải phóng NGAY ảnh chụp màn hình gốc sau khi đã gỡ ImageView để tránh crash recycled bitmap
            safeRecycle(frozenBitmap)
            frozenBitmap = null
        }

        replaceThumbnail(thumb)
        showChatSheet()
    }

    private fun showChatSheet() {
        removeSheetView()

        val bounds = windowManager.currentWindowMetrics.bounds
        val sheetWidth = min(max(dp(280), bounds.width() - dp(16)), dp(410))

        // Nền tối đặc dễ đọc (#F5141519), bo góc 24dp, viền sáng mảnh 1dp (#26FFFFFF)
        val solidCard = FrameLayout(appContext).apply {
            elevation = dpF(18f)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(24f)
                setColor(Color.parseColor("#F5141519"))
                setStroke(dp(1), Color.parseColor("#26FFFFFF"))
            }
        }

        val content = LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }

        // === Header ===
        val header = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(appContext).apply {
            text = "✨ Khoanh AI"
            isSingleLine = true
            setTextColor(Color.parseColor("#F8FAFC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTypeface(typeface, Typeface.BOLD)
        }
        val newChatBtn = createGlassChip("Chat mới", "#33FBBF24", "#FEF08A") {
            historyStore.clearHistory()
            lastModelReply = ""
            renderHistory(historyStore.loadHistory())
            Toast.makeText(appContext, "Đã tạo cuộc trò chuyện mới", Toast.LENGTH_SHORT).show()
        }
        val copyBtn = createGlassChip("Copy", "#3322D3EE", "#BAE6FD") {
            if (lastModelReply.isNotBlank()) {
                copyToClipboard("QuickScreenTrans-AI", lastModelReply, "Đã copy câu trả lời AI")
            } else {
                Toast.makeText(appContext, "Chưa có câu trả lời để copy.", Toast.LENGTH_SHORT).show()
            }
        }
        val closeBtn = createGlassChip("✕", "#4D475569", "#F8FAFC") {
            closeAllInternal(notifyClosed = true)
        }

        header.addView(
            title,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        header.addView(
            newChatBtn,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(30)).apply {
                marginEnd = dp(6)
            }
        )
        header.addView(
            copyBtn,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(30)).apply {
                marginEnd = dp(6)
            }
        )
        header.addView(
            closeBtn,
            LinearLayout.LayoutParams(dp(34), dp(30))
        )

        // === Preview thumbnail + 3 nút hỏi nhanh ===
        val preview = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(8))
        }
        previewRow = preview

        val thumbImg = ImageView(appContext).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setImageBitmap(thumbnailBitmap)
            background = roundedBg("#22FFFFFF", 10f)
            clipToOutline = true
        }
        thumbnailView = thumbImg

        val quickScroll = HorizontalScrollView(appContext).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            isFillViewport = false
        }
        val quickRow = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val chipExplain = createGlassChip("Giải thích", "#2E38BDF8", "#E0F2FE") {
            submitQuestion("Hãy giải thích ngắn gọn và rõ ràng nội dung trong vùng ảnh này.")
        }
        val chipSummary = createGlassChip("Tóm tắt", "#2E34D399", "#D1FAE5") {
            submitQuestion("Hãy tóm tắt các ý chính quan trọng nhất trong vùng ảnh này.")
        }
        val chipTranslate = createGlassChip("Dịch & phân tích", "#2EA78BFA", "#EDE9FE") {
            submitQuestion("Hãy dịch toàn bộ chữ trong vùng ảnh sang tiếng Việt và phân tích ý nghĩa/lưu ý quan trọng (giá, size, thuật ngữ nếu có).")
        }
        quickRow.addView(chipExplain, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(30)).apply { marginEnd = dp(6) })
        quickRow.addView(chipSummary, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(30)).apply { marginEnd = dp(6) })
        quickRow.addView(chipTranslate, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(30)))
        quickScroll.addView(
            quickRow,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        preview.addView(
            thumbImg,
            LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(8) }
        )
        preview.addView(
            quickScroll,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )

        // === Lịch sử hội thoại bền vững ===
        val scrollView = object : ScrollView(appContext) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val maxHSpec = MeasureSpec.makeMeasureSpec(dp(220), MeasureSpec.AT_MOST)
                super.onMeasure(widthMeasureSpec, maxHSpec)
            }
        }.apply {
            isVerticalScrollBarEnabled = true
        }
        messagesScroll = scrollView

        val msgList = LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(2), dp(6), dp(2), dp(6))
        }
        messagesContainer = msgList
        scrollView.addView(
            msgList,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )

        // === Thanh nhập câu hỏi tiếp ===
        val inputRow = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        val edit = EditText(appContext).apply {
            hint = "Hỏi tiếp Gemini..."
            setHintTextColor(Color.parseColor("#94A3B8"))
            setTextColor(Color.parseColor("#F8FAFC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            maxLines = 3
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            imeOptions = EditorInfo.IME_ACTION_SEND
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(16f)
                setColor(Color.parseColor("#2AFFFFFF"))
                setStroke(dp(1), Color.parseColor("#38FFFFFF"))
            }
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) {
                    val q = text?.toString()?.trim().orEmpty()
                    if (q.isNotEmpty()) submitQuestion(q)
                    true
                } else {
                    false
                }
            }
        }
        inputField = edit

        loadingSpinner = ProgressBar(appContext, null, android.R.attr.progressBarStyleSmall).apply {
            isIndeterminate = true
            visibility = View.GONE
        }

        val btnSend = TextView(appContext).apply {
            text = "Gửi"
            isSingleLine = true
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#04101E"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(14), 0, dp(14), 0)
            background = roundedBg("#E638BDF8", 999f)
            attachSpringPress(this)
            setOnClickListener {
                val q = edit.text?.toString()?.trim().orEmpty()
                if (q.isNotEmpty()) {
                    submitQuestion(q)
                } else if (!pendingCropBase64.isNullOrBlank()) {
                    submitQuestion("Hãy giải thích nội dung trong vùng ảnh này.")
                }
            }
        }
        sendBtn = btnSend

        inputRow.addView(edit, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
        inputRow.addView(loadingSpinner, LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(6) })
        inputRow.addView(btnSend, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36)))

        // Lắp ráp layout + vạch chia kính mảnh #28FFFFFF
        content.addView(header, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        content.addView(createHairlineDivider())
        content.addView(preview, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        content.addView(createHairlineDivider())
        content.addView(scrollView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        content.addView(createHairlineDivider())
        content.addView(inputRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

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
            val history = historyStore.loadHistory()
            lastModelReply = history.lastOrNull { it.role == "model" }?.text.orEmpty()
            renderHistory(history)
        }.onFailure { err ->
            Log.e(TAG, "Lỗi mở Mini Bottom Sheet Khoanh AI", err)
            closeAllInternal(notifyClosed = true)
        }
    }

    private fun submitQuestion(question: String) {
        if (isSending) return
        val clean = question.trim()
        if (clean.isEmpty()) return

        val cropToSend = pendingCropBase64
        pendingCropBase64 = null
        isSending = true
        inputField?.setText("")
        setSendingUi(true)

        // Hiện ngay tin nhắn user tạm thời + cuộn xuống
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
                text = "Chọn nút hỏi nhanh hoặc gõ câu hỏi bên dưới. Mọi câu hỏi sau sẽ tự nhớ ngữ cảnh cuộc trò chuyện này."
                setTextColor(Color.parseColor("#CBD5E1"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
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
            setLineSpacing(0f, 1.22f)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            maxWidth = dp(318)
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

    private fun createHairlineDivider(): View = View(appContext).apply {
        setBackgroundColor(Color.parseColor("#28FFFFFF"))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            dp(1)
        )
    }

    /**
     * Render Markdown cơ bản sang SpannableStringBuilder (tiêu đề #, gạch đầu dòng •, **đậm**, *nghiêng*, `code`)
     * để không bao giờ lộ ký tự thô như "* **Lidar**" trong khung trả lời Khoanh AI.
     */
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

    private fun createGlassChip(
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
            setPadding(dp(10), 0, dp(10), 0)
            background = roundedBg(bgHex, 999f)
            attachSpringPress(this)
            setOnClickListener { onClick() }
        }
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
        removeSelectionView()
        removeSheetView()
        safeRecycle(frozenBitmap)
        frozenBitmap = null
        replaceThumbnail(null)
        pendingCropBase64 = null
        isSending = false
        if (notifyClosed) {
            onClosed()
        }
    }

    private fun removeSelectionView() {
        val v = selectionRoot ?: return
        safeRemoveView(v)
        selectionRoot = null
    }

    private fun removeSheetView() {
        val v = sheetRoot ?: return
        safeRemoveView(v)
        sheetRoot = null
        messagesContainer = null
        messagesScroll = null
        inputField = null
        sendBtn = null
        loadingSpinner = null
        thumbnailView = null
        previewRow = null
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
 * View tương tác cho phép khoanh tròn tự do (lasso) hoặc kéo khung chữ nhật quanh vùng cần hỏi Gemini.
 */
private class CircleSelectionView(
    context: Context,
    private val onRegionPicked: (RectF, Int, Int) -> Unit
) : View(context) {

    private val scrimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#66000000")
        style = Paint.Style.FILL
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#E0F2FE")
        style = Paint.Style.STROKE
        strokeWidth = dpF(3f)
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#8838BDF8")
        style = Paint.Style.STROKE
        strokeWidth = dpF(7f)
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val rectDashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#B0FFFFFF")
        style = Paint.Style.STROKE
        strokeWidth = dpF(1.5f)
        pathEffect = DashPathEffect(floatArrayOf(dpF(8f), dpF(6f)), 0f)
    }

    private val freePath = Path()
    private val boundsRect = RectF()
    private var isDrawing = false
    private val minSelectionPx = dpF(24f)

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), scrimPaint)
        if (!freePath.isEmpty) {
            canvas.drawPath(freePath, glowPaint)
            canvas.drawPath(freePath, strokePaint)
        }
        if (isDrawing && boundsRect.width() > 8f && boundsRect.height() > 8f) {
            canvas.drawRoundRect(boundsRect, dpF(12f), dpF(12f), rectDashPaint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val x = event.x.coerceIn(0f, width.toFloat())
        val y = event.y.coerceIn(0f, height.toFloat())
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                isDrawing = true
                freePath.reset()
                freePath.moveTo(x, y)
                boundsRect.set(x, y, x, y)
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                freePath.lineTo(x, y)
                boundsRect.union(x, y)
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP -> {
                isDrawing = false
                boundsRect.union(x, y)
                val rectCopy = RectF(boundsRect)
                freePath.reset()
                boundsRect.setEmpty()
                invalidate()
                if (rectCopy.width() >= minSelectionPx && rectCopy.height() >= minSelectionPx) {
                    onRegionPicked(rectCopy, width, height)
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                isDrawing = false
                freePath.reset()
                boundsRect.setEmpty()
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

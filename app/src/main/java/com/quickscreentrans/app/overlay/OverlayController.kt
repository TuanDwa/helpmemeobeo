package com.quickscreentrans.app.overlay

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.quickscreentrans.app.data.SupportedLanguages
import com.quickscreentrans.app.data.TranslationMode
import com.quickscreentrans.app.translation.TranslationResult

/**
 * Thẻ nổi (Overlay Bottom Sheet) hiển thị gọn gàng phía dưới màn hình bằng WindowManager.
 * Cho phép chuyển nhanh giữa [Nhanh - ML Kit] và [Sâu - Gemini AI], Copy bản dịch, và chạm ra ngoài để đóng.
 */
class OverlayController(
    private val appContext: Context,
    private val onSwitchMode: (TranslationMode) -> Unit
) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val windowManager =
        appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private var rootView: View? = null
    private var btnFast: TextView? = null
    private var btnDeep: TextView? = null
    private var metaText: TextView? = null
    private var loadingBar: ProgressBar? = null
    private var bodyText: TextView? = null
    private var copyButton: Button? = null

    private var currentMode: TranslationMode = TranslationMode.FAST_MLKIT
    private var lastTranslatedText: String = ""

    fun showLoading(mode: TranslationMode, statusMessage: String = "Đang nhận diện và dịch màn hình...") {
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
            metaText?.text = "Đang xử lý..."
            loadingBar?.visibility = View.VISIBLE
            bodyText?.setTextColor(Color.parseColor("#CBD5E1"))
            bodyText?.text = statusMessage
            copyButton?.isEnabled = false
            copyButton?.alpha = 0.5f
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
            loadingBar?.visibility = View.GONE

            val srcName = SupportedLanguages.displayName(result.detectedSourceLang)
            val dstName = SupportedLanguages.displayName(result.targetLang)
            val timeSec = String.format("%.2fs", result.elapsedMs / 1000.0)
            metaText?.text = if (result.isError) {
                "Thông báo • $timeSec"
            } else {
                "$srcName → $dstName • $timeSec"
            }

            bodyText?.setTextColor(
                if (result.isError) Color.parseColor("#FDA4AF") else Color.parseColor("#F8FAFC")
            )
            bodyText?.text = result.translatedText

            val canCopy = lastTranslatedText.isNotBlank()
            copyButton?.isEnabled = canCopy
            copyButton?.alpha = if (canCopy) 1f else 0.5f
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
            btnFast = null
            btnDeep = null
            metaText = null
            loadingBar = null
            bodyText = null
            copyButton = null
        }
    }

    fun isShowing(): Boolean = rootView != null

    private fun ensureOverlayAttached() {
        if (rootView != null) return

        val backdrop = FrameLayout(appContext).apply {
            setBackgroundColor(Color.parseColor("#55000000"))
            // Chạm ra vùng tối bên ngoài để đóng nhanh thẻ
            setOnClickListener { dismiss() }
        }

        val sheet = LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(16))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(Color.parseColor("#0F172A"))
                cornerRadii = floatArrayOf(
                    dpF(22f), dpF(22f),
                    dpF(22f), dpF(22f),
                    0f, 0f,
                    0f, 0f
                )
                setStroke(dp(1), Color.parseColor("#334155"))
            }
            // Ngăn sự kiện chạm trong thẻ lan ra ngoài backdrop
            setOnClickListener { }
            elevation = dpF(16f)
        }

        // Thanh nắm trên cùng
        val handle = View(appContext).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(4f)
                setColor(Color.parseColor("#475569"))
            }
        }
        sheet.addView(
            handle,
            LinearLayout.LayoutParams(dp(42), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(10)
            }
        )

        // Hàng tiêu đề + nút Đóng
        val headerRow = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val titleCol = LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
        }

        val titleTv = TextView(appContext).apply {
            text = "Bản dịch màn hình"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTypeface(typeface, Typeface.BOLD)
        }

        metaText = TextView(appContext).apply {
            text = "Đang xử lý..."
            setTextColor(Color.parseColor("#38BDF8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        }

        titleCol.addView(titleTv)
        titleCol.addView(metaText)

        val closeBtn = TextView(appContext).apply {
            text = "✕"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#E2E8F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = roundedBg("#1E293B", 18f)
            setOnClickListener { dismiss() }
        }

        headerRow.addView(
            titleCol,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        headerRow.addView(
            closeBtn,
            LinearLayout.LayoutParams(dp(34), dp(34))
        )
        sheet.addView(
            headerRow,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        )

        // Thanh chuyển nhanh [Nhanh - ML Kit] / [Sâu - Gemini AI]
        val toggleContainer = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(4), dp(4), dp(4), dp(4))
            background = roundedBg("#1E293B", 12f)
        }

        btnFast = createToggleTab("Nhanh - ML Kit") {
            if (currentMode != TranslationMode.FAST_MLKIT) {
                currentMode = TranslationMode.FAST_MLKIT
                updateModeToggleVisuals(currentMode)
                onSwitchMode(TranslationMode.FAST_MLKIT)
            }
        }
        btnDeep = createToggleTab("Sâu - Gemini AI") {
            if (currentMode != TranslationMode.DEEP_GEMINI) {
                currentMode = TranslationMode.DEEP_GEMINI
                updateModeToggleVisuals(currentMode)
                onSwitchMode(TranslationMode.DEEP_GEMINI)
            }
        }

        toggleContainer.addView(
            btnFast,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(4)
            }
        )
        toggleContainer.addView(
            btnDeep,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        sheet.addView(
            toggleContainer,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        )

        // Loading bar
        loadingBar = ProgressBar(appContext, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            visibility = View.VISIBLE
        }
        sheet.addView(
            loadingBar,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(6)
            ).apply { bottomMargin = dp(6) }
        )

        // Nội dung bản dịch cuộn được & cho phép bôi đen copy
        val maxContentHeight = (appContext.resources.displayMetrics.heightPixels * 0.36f).toInt()
        val scroll = ScrollView(appContext).apply {
            isVerticalScrollBarEnabled = true
            background = roundedBg("#111C33", 12f)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        bodyText = TextView(appContext).apply {
            setTextColor(Color.parseColor("#F8FAFC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setLineSpacing(dpF(3f), 1.0f)
            setTextIsSelectable(true)
            text = "Đang dịch..."
        }
        scroll.addView(
            bodyText,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        sheet.addView(
            scroll,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                maxContentHeight
            ).apply { bottomMargin = dp(12) }
        )

        // Hàng nút hành động: Copy + Đóng
        val actionsRow = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
        }

        copyButton = Button(appContext).apply {
            text = "Copy bản dịch"
            isAllCaps = false
            setTextColor(Color.parseColor("#04101E"))
            setTypeface(typeface, Typeface.BOLD)
            background = roundedBg("#22D3EE", 10f)
            setOnClickListener {
                if (lastTranslatedText.isNotBlank()) {
                    val cm =
                        appContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("QuickScreenTrans", lastTranslatedText))
                    Toast.makeText(appContext, "Đã copy bản dịch", Toast.LENGTH_SHORT).show()
                }
            }
        }

        val closeActionBtn = Button(appContext).apply {
            text = "Đóng"
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = roundedBg("#334155", 10f)
            setOnClickListener { dismiss() }
        }

        actionsRow.addView(
            copyButton,
            LinearLayout.LayoutParams(0, dp(42), 1.3f).apply { marginEnd = dp(8) }
        )
        actionsRow.addView(
            closeActionBtn,
            LinearLayout.LayoutParams(0, dp(42), 0.7f)
        )
        sheet.addView(
            actionsRow,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )

        backdrop.addView(
            sheet,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            )
        )

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )

        runCatching {
            windowManager.addView(backdrop, params)
            rootView = backdrop
        }.onFailure { err ->
            Toast.makeText(
                appContext,
                "Không thể hiển thị thẻ nổi: ${err.localizedMessage}",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun createToggleTab(label: String, onClick: () -> Unit): TextView {
        return TextView(appContext).apply {
            text = label
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            setOnClickListener { onClick() }
        }
    }

    private fun updateModeToggleVisuals(activeMode: TranslationMode) {
        val fastSelected = activeMode == TranslationMode.FAST_MLKIT
        btnFast?.apply {
            setTextColor(if (fastSelected) Color.parseColor("#04101E") else Color.parseColor("#94A3B8"))
            background = if (fastSelected) roundedBg("#38BDF8", 9f) else null
        }
        btnDeep?.apply {
            setTextColor(if (!fastSelected) Color.parseColor("#04101E") else Color.parseColor("#94A3B8"))
            background = if (!fastSelected) roundedBg("#FBBF24", 9f) else null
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

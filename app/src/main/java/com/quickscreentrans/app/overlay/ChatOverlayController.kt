package com.quickscreentrans.app.overlay

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import com.quickscreentrans.app.data.ChatLangPair
import com.quickscreentrans.app.data.TranslationMode

/**
 * Thanh nút nổi siêu nhỏ (Phương án A) dùng cho "Dịch bàn phím ngay tại chỗ":
 * Chỉ hiện khi người dùng đang gõ chữ trong ô nhập liệu (Taobao, Zalo, WeChat, Messenger...).
 * Dùng FLAG_NOT_FOCUSABLE để KHÔNG bao giờ làm mất focus hoặc tụt bàn phím khi bấm dịch!
 */
class ChatOverlayController(
    private val appContext: Context,
    private val onCyclePair: (ChatLangPair) -> Unit,
    private val onToggleMode: (TranslationMode) -> Unit,
    private val onTranslateClick: (ChatLangPair, TranslationMode) -> Unit,
    private val onUserDismiss: () -> Unit
) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val windowManager =
        appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private var pillView: View? = null
    private var btnPair: TextView? = null
    private var btnMode: TextView? = null
    private var spinner: ProgressBar? = null
    private var btnTranslate: TextView? = null

    private var currentPair: ChatLangPair = ChatLangPair.VI_ZH
    private var currentMode: TranslationMode = TranslationMode.FAST_MLKIT
    private var isLoading: Boolean = false

    fun show(pair: ChatLangPair, mode: TranslationMode) {
        mainHandler.post {
            if (!Settings.canDrawOverlays(appContext)) return@post
            currentPair = pair
            currentMode = mode
            ensureAttached()
            updateVisuals()
            pillView?.visibility = View.VISIBLE
        }
    }

    fun setLoading(loading: Boolean) {
        mainHandler.post {
            isLoading = loading
            spinner?.visibility = if (loading) View.VISIBLE else View.GONE
            btnTranslate?.isEnabled = !loading
            btnTranslate?.alpha = if (loading) 0.55f else 1f
            btnTranslate?.text = if (loading) "..." else "Dịch"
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
            val view = pillView ?: return@post
            try {
                if (view.isAttachedToWindow || view.parent != null) {
                    windowManager.removeViewImmediate(view)
                }
            } catch (err: Throwable) {
                Log.e("ChatOverlay", "Lỗi removeView chat pill", err)
            }
            pillView = null
            btnPair = null
            btnMode = null
            spinner = null
            btnTranslate = null
            isLoading = false
        }
    }

    fun isShowing(): Boolean = pillView != null && pillView?.visibility == View.VISIBLE

    private fun ensureAttached() {
        if (pillView != null) return

        val row = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(5), dp(4), dp(5), dp(4))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(22f)
                setColor(Color.parseColor("#EE0F172A"))
                setStroke(dp(1), Color.parseColor("#8834D399"))
            }
            elevation = dpF(14f)
        }

        btnPair = createChip(currentPair.shortLabel, "#1E293B", "#6EE7B7") {
            currentPair = currentPair.next()
            updateVisuals()
            onCyclePair(currentPair)
        }

        btnMode = createChip("Nhanh", "#1E293B", "#7DD3FC") {
            currentMode = if (currentMode == TranslationMode.FAST_MLKIT) {
                TranslationMode.DEEP_GEMINI
            } else {
                TranslationMode.FAST_MLKIT
            }
            updateVisuals()
            onToggleMode(currentMode)
        }

        spinner = ProgressBar(appContext, null, android.R.attr.progressBarStyleSmall).apply {
            isIndeterminate = true
            visibility = View.GONE
        }

        btnTranslate = createChip("Dịch", "#34D399", "#04101E") {
            if (!isLoading) {
                onTranslateClick(currentPair, currentMode)
            }
        }

        val btnClose = createChip("✕", "#334155", "#F8FAFC") {
            hide()
            onUserDismiss()
        }

        row.addView(btnPair, wrapMarginEnd(3))
        row.addView(btnMode, wrapMarginEnd(3))
        row.addView(
            spinner,
            LinearLayout.LayoutParams(dp(14), dp(14)).apply { marginEnd = dp(3) }
        )
        row.addView(btnTranslate, wrapMarginEnd(3))
        row.addView(btnClose, wrapMarginEnd(0))

        val screenH = windowManager.currentWindowMetrics.bounds.height()
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = dp(8)
            // Đặt sát phía trên bàn phím ảo mà không che nội dung tin nhắn phía trên
            y = (screenH * 0.43f).toInt()
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }

        runCatching {
            windowManager.addView(row, params)
            pillView = row
        }
    }

    private fun updateVisuals() {
        btnPair?.text = currentPair.shortLabel
        val isAi = currentMode == TranslationMode.DEEP_GEMINI
        btnMode?.text = if (isAi) "AI" else "Nhanh"
        btnMode?.setTextColor(
            Color.parseColor(if (isAi) "#FBBF24" else "#7DD3FC")
        )
    }

    private fun createChip(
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
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(8), dp(5), dp(8), dp(5))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(16f)
                setColor(Color.parseColor(bgHex))
            }
            setOnClickListener { onClick() }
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

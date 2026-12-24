package com.quickscreentrans.app.overlay

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.Shader
import android.os.Build
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import kotlin.math.min

/**
 * Container Kính lỏng (Liquid Glass) phong cách iPhone dùng chung cho thanh nổi Dịch màn hình
 * và Mini Bottom Sheet Khoanh AI.
 *
 * AN TOÀN TUYỆT ĐỐI TRÊN HYPEROS:
 * - Không bao giờ dùng cờ làm mờ cửa sổ hệ thống phía sau -> vùng ngoài khung kính luôn nét 100%.
 * - Khi có ảnh crop đúng vùng nằm dưới khung kính (backdrop), tự làm mờ nội bộ bằng RenderEffect (API 31+)
 *   kèm lớp kính tint bán trong suốt + ánh phản quang đỉnh + viền sáng kép 1dp (#A6FFFFFF -> #30FFFFFF).
 * - Khi không có backdrop, fallback mượt về kính gradient đa lớp có chiều sâu 3D.
 */
class LiquidGlassFrameLayout(
    context: Context,
    private val radiusDp: Float,
    initialLiquidGlass: Boolean = true
) : FrameLayout(context) {

    private var liquidGlassEnabled: Boolean = initialLiquidGlass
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

    private var backdropBitmap: Bitmap? = null
    private val backdropImageView = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        visibility = View.GONE
        alpha = 0.88f
        if (liquidGlassEnabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching {
                setRenderEffect(
                    RenderEffect.createBlurEffect(dpF(18f), dpF(18f), Shader.TileMode.CLAMP)
                )
            }
        }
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
        addView(
            backdropImageView,
            LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
    }

    fun setLiquidGlassEnabled(enabled: Boolean) {
        if (liquidGlassEnabled == enabled) return
        liquidGlassEnabled = enabled
        if (!enabled) {
            val old = backdropBitmap
            backdropBitmap = null
            backdropImageView.setImageDrawable(null)
            backdropImageView.visibility = View.GONE
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                runCatching { backdropImageView.setRenderEffect(null) }
            }
            if (old != null && !old.isRecycled) {
                runCatching { old.recycle() }
            }
        } else {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                runCatching {
                    backdropImageView.setRenderEffect(
                        RenderEffect.createBlurEffect(dpF(18f), dpF(18f), Shader.TileMode.CLAMP)
                    )
                }
            }
        }
        rebuildShaders(width, height)
        invalidate()
    }

    fun setBackdropBitmap(bmp: Bitmap?) {
        if (!liquidGlassEnabled) {
            if (bmp != null && !bmp.isRecycled) {
                runCatching { bmp.recycle() }
            }
            return
        }
        val old = backdropBitmap
        if (bmp != null && !bmp.isRecycled) {
            backdropBitmap = bmp
            backdropImageView.setImageBitmap(bmp)
            backdropImageView.visibility = View.VISIBLE
        } else {
            backdropBitmap = null
            backdropImageView.setImageDrawable(null)
            backdropImageView.visibility = View.GONE
        }
        if (old != null && old !== bmp && !old.isRecycled) {
            runCatching { old.recycle() }
        }
        rebuildShaders(width, height)
        invalidate()
    }

    fun releaseBackdrop() {
        setBackdropBitmap(null)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        val effectiveRadius = min(radiusPx, min(w, h) * 0.5f)
        rectF.set(0f, 0f, w.toFloat(), h.toFloat())
        clipPath.reset()
        clipPath.addRoundRect(rectF, effectiveRadius, effectiveRadius, Path.Direction.CW)
        rebuildShaders(w, h)
    }

    private fun rebuildShaders(w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        if (!liquidGlassEnabled) {
            fillPaint.shader = null
            fillPaint.color = Color.parseColor("#A6000000")
            sheenPaint.shader = null
            sheenPaint.color = Color.TRANSPARENT
            rimPaint.shader = null
            rimPaint.color = Color.parseColor("#38FFFFFF")
            return
        }
        val hasBackdrop = backdropBitmap != null && backdropImageView.visibility == View.VISIBLE
        val topFill = if (hasBackdrop) "#B8121216" else "#CC121216"
        val midFill = if (hasBackdrop) "#C4141419" else "#D4141419"
        val botFill = if (hasBackdrop) "#CC16161A" else "#DB16161A"

        fillPaint.shader = LinearGradient(
            0f, 0f, 0f, h.toFloat(),
            intArrayOf(
                Color.parseColor(topFill),
                Color.parseColor(midFill),
                Color.parseColor(botFill)
            ),
            floatArrayOf(0f, 0.52f, 1f),
            Shader.TileMode.CLAMP
        )

        sheenPaint.shader = LinearGradient(
            0f, 0f, 0f, h * 0.50f,
            intArrayOf(
                Color.parseColor("#1EFFFFFF"),
                Color.parseColor("#0AFFFFFF"),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.45f, 1f),
            Shader.TileMode.CLAMP
        )

        rimPaint.shader = LinearGradient(
            0f, 0f, w.toFloat(), h.toFloat(),
            Color.parseColor("#38FFFFFF"),
            Color.parseColor("#1CFFFFFF"),
            Shader.TileMode.CLAMP
        )
    }

    override fun dispatchDraw(canvas: Canvas) {
        if (width > 0 && height > 0) {
            val effectiveRadius = min(radiusPx, min(width, height) * 0.5f)
            canvas.save()
            canvas.clipPath(clipPath)
            if (liquidGlassEnabled) {
                // Vẽ ảnh nền kính mờ trước (nếu có)
                if (backdropImageView.visibility == View.VISIBLE) {
                    drawChild(canvas, backdropImageView, drawingTime)
                }
                // Phủ lớp kính tint bán trong suốt + ánh phản quang mép trên
                canvas.drawRect(rectF, fillPaint)
                canvas.drawRect(0f, 0f, width.toFloat(), height * 0.55f, sheenPaint)
            } else {
                // Chế độ tiết kiệm pin: nền đen mờ phẳng ~65% (#A6000000), không blur/sheen
                canvas.drawRect(rectF, fillPaint)
            }
            canvas.restore()

            // Vẽ các view con (nút bấm, text...) phía trên lớp nền
            for (i in 0 until childCount) {
                val child = getChildAt(i)
                if (child !== backdropImageView && child.visibility == View.VISIBLE) {
                    drawChild(canvas, child, drawingTime)
                }
            }

            // Viền mỏng 1dp sắc nét
            val half = strokeWidthPx * 0.5f
            canvas.drawRoundRect(
                half,
                half,
                width - half,
                height - half,
                effectiveRadius,
                effectiveRadius,
                rimPaint
            )
        } else {
            super.dispatchDraw(canvas)
        }
    }

    private fun dpF(value: Float): Float =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value,
            resources.displayMetrics
        )
}

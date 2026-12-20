package com.quickscreentrans.app.service

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.widget.Toast
import com.quickscreentrans.app.QuickScreenTransApp
import com.quickscreentrans.app.data.TranslationMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference

/**
 * Dịch vụ Trợ năng sử dụng AccessibilityService.takeScreenshot (Android 11+)
 * để chụp toàn màn hình không cần MediaProjection, hỗ trợ tự dịch lại khi cuộn trang (debounce + LRU cache).
 */
class ScreenCaptureAccessibilityService : AccessibilityService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var scrollDebounceJob: Job? = null
    private var lastScreenshotElapsedMs: Long = 0L
    private var captureGeneration: Long = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        activeRef = WeakReference(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || event.eventType != AccessibilityEvent.TYPE_VIEW_SCROLLED) return
        // Bỏ qua sự kiện từ chính app QuickScreenTrans
        if (event.packageName?.toString() == packageName) return

        val app = application as? QuickScreenTransApp ?: return
        if (!app.isAutoScrollEnabled || !app.overlayController.isShowing()) return

        // Ngay khi phát hiện cuộn -> tăng thế hệ & ẩn các box cũ để không bị lệch khỏi nội dung
        captureGeneration++
        app.overlayController.clearBoxesOnly()

        scrollDebounceJob?.cancel()
        scrollDebounceJob = serviceScope.launch {
            delay(SCROLL_DEBOUNCE_MS)
            if (!app.isAutoScrollEnabled || !app.overlayController.isShowing()) return@launch

            val elapsedSinceLast = SystemClock.elapsedRealtime() - lastScreenshotElapsedMs
            if (elapsedSinceLast < MIN_SCREENSHOT_INTERVAL_MS) {
                delay(MIN_SCREENSHOT_INTERVAL_MS - elapsedSinceLast)
            }
            if (!app.isAutoScrollEnabled || !app.overlayController.isShowing()) return@launch

            captureAndTranslateInternal(
                isAutoScroll = true,
                forceMode = TranslationMode.FAST_MLKIT
            )
        }
    }

    override fun onInterrupt() {
        // Không cần xử lý gián đoạn
    }

    override fun onDestroy() {
        scrollDebounceJob?.cancel()
        if (activeRef?.get() === this) {
            activeRef = null
        }
        serviceScope.cancel()
        super.onDestroy()
    }

    fun captureAndTranslate() {
        scrollDebounceJob?.cancel()
        serviceScope.launch {
            captureAndTranslateInternal(isAutoScroll = false, forceMode = null)
        }
    }

    private suspend fun captureAndTranslateInternal(
        isAutoScroll: Boolean,
        forceMode: TranslationMode?
    ) {
        val app = application as? QuickScreenTransApp ?: return
        val settings = app.settingsRepository.getCurrentSettings()
        val statusBarHeight = app.overlayController.getStatusBarHeightPx()
        val pillExclusion: Rect? = if (isAutoScroll) {
            app.overlayController.getPillExclusionRect()
        } else {
            null
        }

        if (isAutoScroll) {
            app.overlayController.clearBoxesOnly()
            app.overlayController.setPillVisible(false)
            delay(70L)
        } else {
            // 1. Đóng toàn bộ thẻ nổi cũ để không chụp dính chính bản dịch
            app.overlayController.dismiss()

            // 2. Thu gọn thanh Control Center / Notification Shade (API 31+)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                performGlobalAction(GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE)
            }

            // 3. Chờ hoạt ảnh thu gọn + hiệu ứng blur của HyperOS biến mất hoàn toàn
            delay(settings.captureDelayMs.coerceIn(300L, 1000L))
        }

        lastScreenshotElapsedMs = SystemClock.elapsedRealtime()
        val myGeneration = ++captureGeneration
        val effectiveMode = forceMode ?: settings.defaultMode

        takeScreenshot(
            Display.DEFAULT_DISPLAY,
            mainExecutor,
            object : TakeScreenshotCallback {
                override fun onSuccess(screenshot: ScreenshotResult) {
                    val hardwareBuffer = screenshot.hardwareBuffer
                    val softwareBitmap = try {
                        val wrapped = Bitmap.wrapHardwareBuffer(
                            hardwareBuffer,
                            screenshot.colorSpace
                        )
                        val copied = wrapped?.copy(Bitmap.Config.ARGB_8888, false)
                        wrapped?.recycle()
                        copied
                    } catch (_: Throwable) {
                        null
                    } finally {
                        hardwareBuffer.close()
                    }

                    if (softwareBitmap == null) {
                        if (isAutoScroll) {
                            app.overlayController.setPillVisible(true)
                        } else {
                            Toast.makeText(
                                this@ScreenCaptureAccessibilityService,
                                "Không thể giải mã ảnh chụp màn hình.",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                        return
                    }

                    app.overlayController.showLoading(
                        mode = effectiveMode,
                        statusMessage = if (effectiveMode == TranslationMode.DEEP_GEMINI) {
                            "Đang gửi ảnh lên Gemini 2.5 Flash..."
                        } else {
                            "Đang nhận diện chữ & dịch offline..."
                        }
                    )

                    serviceScope.launch {
                        val result = app.translationEngine.translateNewCapture(
                            bitmap = softwareBitmap,
                            settings = settings,
                            excludeTopPx = statusBarHeight,
                            excludeRect = pillExclusion,
                            forceMode = forceMode
                        )
                        if (myGeneration == captureGeneration && app.overlayController.isShowing()) {
                            app.overlayController.showResult(result)
                        }
                    }
                }

                override fun onFailure(errorCode: Int) {
                    if (isAutoScroll) {
                        app.overlayController.setPillVisible(true)
                        return
                    }
                    val reason = when (errorCode) {
                        ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT ->
                            "Chụp quá nhanh, vui lòng chờ 1 giây rồi thử lại."
                        ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS ->
                            "Chưa bật quyền chụp màn hình cho Trợ năng."
                        ERROR_TAKE_SCREENSHOT_SECURE_WINDOW ->
                            "Ứng dụng hiện tại chặn chụp màn hình (FLAG_SECURE)."
                        else -> "Không thể chụp màn hình (mã lỗi $errorCode)."
                    }
                    Toast.makeText(
                        this@ScreenCaptureAccessibilityService,
                        reason,
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        )
    }

    companion object {
        private const val SCROLL_DEBOUNCE_MS = 360L
        private const val MIN_SCREENSHOT_INTERVAL_MS = 1050L

        @Volatile
        private var activeRef: WeakReference<ScreenCaptureAccessibilityService>? = null

        fun isConnected(): Boolean = activeRef?.get() != null

        fun requestCaptureAndTranslate(): Boolean {
            val service = activeRef?.get() ?: return false
            service.captureAndTranslate()
            return true
        }
    }
}

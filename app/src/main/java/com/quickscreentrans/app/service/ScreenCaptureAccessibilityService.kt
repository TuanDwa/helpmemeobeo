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
 * Dịch vụ Trợ năng sử dụng AccessibilityService.takeScreenshot (Android 11+):
 * - Chờ đúng 1000ms sau khi thu gọn Control Center để không chụp dính thanh thông báo.
 * - Tự động xóa sạch overlay khi thoát app / đổi sang ứng dụng khác (TYPE_WINDOW_STATE_CHANGED).
 * - Debounce 500ms khi cuộn/lướt ở chế độ Live (TYPE_VIEW_SCROLLED) + LRU cache siêu nhanh.
 */
class ScreenCaptureAccessibilityService : AccessibilityService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var scrollDebounceJob: Job? = null
    private var lastScreenshotElapsedMs: Long = 0L
    private var captureGeneration: Long = 0L

    @Volatile
    private var activeTargetPackage: String? = null

    @Volatile
    private var currentForegroundPackage: String? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        activeRef = WeakReference(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString() ?: return

        // Bỏ qua sự kiện từ chính app QuickScreenTrans
        if (pkg == packageName) return

        val app = application as? QuickScreenTransApp ?: return

        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                if (shouldIgnorePackageSwitch(pkg)) return
                currentForegroundPackage = pkg

                val tracked = activeTargetPackage
                if (app.overlayController.isShowing() && tracked != null && pkg != tracked) {
                    // Người dùng vừa thoát Taobao về màn hình chính hoặc đổi sang app khác -> xóa sạch overlay ngay!
                    cancelPendingInternal()
                    activeTargetPackage = null
                    app.overlayController.dismiss()
                }
            }

            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                if (!app.isAutoScrollEnabled || !app.overlayController.isShowing()) return

                // Nếu đang cuộn ở app khác (phòng trường hợp không kịp nhận TYPE_WINDOW_STATE_CHANGED)
                val tracked = activeTargetPackage
                if (tracked != null && pkg != tracked && !shouldIgnorePackageSwitch(pkg)) {
                    cancelPendingInternal()
                    activeTargetPackage = null
                    app.overlayController.dismiss()
                    return
                }

                // Ngay khi cuộn -> xóa ngay box cũ để không bị lệch và reset debounce 500ms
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
        }
    }

    override fun onInterrupt() {
        // Không cần xử lý gián đoạn
    }

    override fun onDestroy() {
        cancelPendingInternal()
        if (activeRef?.get() === this) {
            activeRef = null
        }
        serviceScope.cancel()
        super.onDestroy()
    }

    fun captureAndTranslate() {
        cancelPendingInternal()
        serviceScope.launch {
            captureAndTranslateInternal(isAutoScroll = false, forceMode = null)
        }
    }

    private fun cancelPendingInternal() {
        scrollDebounceJob?.cancel()
        scrollDebounceJob = null
        captureGeneration++
    }

    private fun shouldIgnorePackageSwitch(pkg: String): Boolean {
        return pkg == "com.android.systemui" ||
            pkg.contains("inputmethod", ignoreCase = true) ||
            pkg.contains("gboard", ignoreCase = true) ||
            pkg.contains("sogou", ignoreCase = true) ||
            pkg.contains("baidu.input", ignoreCase = true)
    }

    private suspend fun captureAndTranslateInternal(
        isAutoScroll: Boolean,
        forceMode: TranslationMode?
    ) {
        val app = application as? QuickScreenTransApp ?: return
        val settings = app.settingsRepository.getCurrentSettings()
        val topExclusionPx = app.overlayController.getTopExclusionPx()
        val pillExclusion: Rect = app.overlayController.getPillExclusionRect()
            ?: Rect(0, 0, resources.displayMetrics.widthPixels, topExclusionPx)

        if (isAutoScroll) {
            app.overlayController.clearBoxesOnly()
            app.overlayController.setPillVisible(false)
            delay(70L)
        } else {
            // 1. Đóng toàn bộ overlay cũ để không chụp dính chính bản dịch
            activeTargetPackage = null
            app.overlayController.dismiss()

            // 2. Thu gọn thanh Control Center / Quick Settings (API 31+)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                performGlobalAction(GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE)
            }

            // 3. Chờ đủ độ trễ (mặc định 1000ms) để thanh thông báo HyperOS đóng hẳn
            delay(settings.captureDelayMs.coerceIn(400L, 1500L))

            // 4. Lưu package đang mở để tự động xóa overlay khi thoát app / về màn hình chính
            val fgPkg = runCatching {
                rootInActiveWindow?.packageName?.toString()
            }.getOrNull() ?: currentForegroundPackage
            if (fgPkg != null && fgPkg != packageName && !shouldIgnorePackageSwitch(fgPkg)) {
                activeTargetPackage = fgPkg
            }
        }

        lastScreenshotElapsedMs = SystemClock.elapsedRealtime()
        val myGeneration = ++captureGeneration
        val effectiveMode = forceMode ?: settings.defaultMode

        takeScreenshot(
            Display.DEFAULT_DISPLAY,
            mainExecutor,
            object : TakeScreenshotCallback {
                override fun onSuccess(screenshot: ScreenshotResult) {
                    if (myGeneration != captureGeneration) {
                        screenshot.hardwareBuffer.close()
                        if (isAutoScroll) app.overlayController.setPillVisible(true)
                        return
                    }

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
                            excludeTopPx = topExclusionPx,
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
        private const val SCROLL_DEBOUNCE_MS = 500L
        private const val MIN_SCREENSHOT_INTERVAL_MS = 1050L

        @Volatile
        private var activeRef: WeakReference<ScreenCaptureAccessibilityService>? = null

        fun isConnected(): Boolean = activeRef?.get() != null

        fun requestCaptureAndTranslate(): Boolean {
            val service = activeRef?.get() ?: return false
            service.captureAndTranslate()
            return true
        }

        fun cancelPendingAutoScroll() {
            activeRef?.get()?.cancelPendingInternal()
        }
    }
}

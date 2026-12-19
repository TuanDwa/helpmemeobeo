package com.quickscreentrans.app.service

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.os.Build
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.widget.Toast
import com.quickscreentrans.app.QuickScreenTransApp
import com.quickscreentrans.app.data.TranslationMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference

/**
 * Dịch vụ Trợ năng sử dụng AccessibilityService.takeScreenshot (Android 11+)
 * để chụp màn hình tức thì mà không bị hỏi lại quyền MediaProjection mỗi lần.
 */
class ScreenCaptureAccessibilityService : AccessibilityService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onServiceConnected() {
        super.onServiceConnected()
        activeRef = WeakReference(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Không theo dõi thao tác cá nhân của người dùng
    }

    override fun onInterrupt() {
        // Không cần xử lý gián đoạn
    }

    override fun onDestroy() {
        if (activeRef?.get() === this) {
            activeRef = null
        }
        serviceScope.cancel()
        super.onDestroy()
    }

    fun captureAndTranslate() {
        val app = application as? QuickScreenTransApp ?: return

        serviceScope.launch {
            val settings = app.settingsRepository.getCurrentSettings()

            // 1. Đóng thẻ nổi cũ để không chụp dính chính bản dịch
            app.overlayController.dismiss()

            // 2. Thu gọn thanh Control Center / Notification Shade (API 31+ có API chuyên dụng)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                performGlobalAction(GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE)
            }

            // 3. Chờ hoạt ảnh thu gọn Control Center của HyperOS hoàn tất
            delay(settings.captureDelayMs.coerceIn(250L, 800L))

            // 4. Chụp màn hình hiện tại bằng AccessibilityService.takeScreenshot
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
                            Toast.makeText(
                                this@ScreenCaptureAccessibilityService,
                                "Không thể giải mã ảnh chụp màn hình.",
                                Toast.LENGTH_SHORT
                            ).show()
                            return
                        }

                        app.overlayController.showLoading(
                            mode = settings.defaultMode,
                            statusMessage = if (settings.defaultMode == TranslationMode.DEEP_GEMINI) {
                                "Đang gửi ảnh lên Gemini 2.5 Flash..."
                            } else {
                                "Đang nhận diện chữ & dịch offline..."
                            }
                        )

                        serviceScope.launch {
                            val result = app.translationEngine.translateNewCapture(
                                bitmap = softwareBitmap,
                                settings = settings
                            )
                            app.overlayController.showResult(result)
                        }
                    }

                    override fun onFailure(errorCode: Int) {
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
    }

    companion object {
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

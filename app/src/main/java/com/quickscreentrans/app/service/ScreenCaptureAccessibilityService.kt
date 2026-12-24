package com.quickscreentrans.app.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Toast
import com.quickscreentrans.app.QuickScreenTransApp
import com.quickscreentrans.app.data.AppSettings
import com.quickscreentrans.app.data.ChatLangPair
import com.quickscreentrans.app.data.SupportedLanguages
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
 * Dịch vụ Trợ năng đa nhiệm:
 * 1. Chụp màn hình không cần MediaProjection (chờ 1000ms sau khi đóng Control Center).
 * 2. Tự động xóa sạch overlay khi thoát app / đổi sang ứng dụng khác (TYPE_WINDOW_STATE_CHANGED).
 * 3. Tự reset & dịch lại sau 500ms khi cuộn trang (TYPE_VIEW_SCROLLED) + LRU cache.
 * 4. Dịch bàn phím ngay tại chỗ (In-Place Chat Translator: VI ⇄ ZH ⇄ EN) qua ACTION_SET_TEXT.
 */
class ScreenCaptureAccessibilityService : AccessibilityService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var scrollDebounceJob: Job? = null
    private var appSwitchDebounceJob: Job? = null
    private var chatHideDebounceJob: Job? = null
    private var lastScreenshotElapsedMs: Long = 0L
    private var lastContentCheckElapsedMs: Long = 0L
    private var captureGeneration: Long = 0L

    @Volatile
    private var cachedSettings: AppSettings = AppSettings()

    @Volatile
    private var isReplacingText: Boolean = false

    @Volatile
    private var isPausedOnHome: Boolean = false

    @Volatile
    private var activeTargetPackage: String? = null

    @Volatile
    private var currentForegroundPackage: String? = null

    private val launcherPackages = mutableSetOf<String>()

    @Volatile
    private var lastEditableText: String = ""

    @Volatile
    private var lastEditableNode: AccessibilityNodeInfo? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        activeRef = WeakReference(this)
        refreshLauncherPackages()
        KeepAliveForegroundService.start(this)
        val app = application as? QuickScreenTransApp
        if (app != null) {
            serviceScope.launch {
                app.settingsRepository.settingsFlow.collect { latest ->
                    cachedSettings = latest
                    if (!latest.chatTranslatorEnabled) {
                        app.chatOverlayController.hide()
                    }
                }
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        try {
            handleAccessibilityEventSafe(event)
        } catch (err: Throwable) {
            Log.e(TAG, "Lỗi xử lý AccessibilityEvent", err)
        }
    }

    private fun handleAccessibilityEventSafe(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString() ?: return

        // Bỏ qua sự kiện từ chính app QuickScreenTrans
        if (pkg == packageName) return

        val app = application as? QuickScreenTransApp ?: return

        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                if (app.isCircleModeActive) {
                    app.circleToAskOverlayController.updateKeyboardHeightFromAccessibility(
                        getCurrentImeHeightPx()
                    )
                    return
                }
                if (isReplacingText) return
                if (shouldIgnorePackageSwitch(pkg)) return
                val changedApp = currentForegroundPackage != null && currentForegroundPackage != pkg
                currentForegroundPackage = pkg

                if (changedApp) {
                    lastEditableText = ""
                    lastEditableNode = null
                    scheduleChatPillHide(app)
                }

                if (app.overlayController.isShowing()) {
                    if (isLauncherPackage(pkg)) {
                        // Về màn hình chính (Home/Launcher) -> xóa sạch chữ dịch cũ, tạm dừng quét, GIỮ thanh công cụ nổi
                        cancelPendingInternal()
                        activeTargetPackage = null
                        isPausedOnHome = true
                        app.overlayController.clearBoxesOnly()
                        app.overlayController.setStatusText("Đang ở màn hình chính")
                    } else if (pkg != activeTargetPackage) {
                        // Chuyển sang app khác -> GIỮ thanh nổi, xóa hộp chữ cũ, tự dịch lại nếu chưa bấm Dừng
                        cancelPendingInternal()
                        activeTargetPackage = pkg
                        isPausedOnHome = false
                        app.overlayController.clearBoxesOnly()
                        if (!app.isTranslationPaused) {
                            app.overlayController.setStatusText("Đang chuyển app...")
                            val targetPkg = pkg
                            appSwitchDebounceJob = serviceScope.launch {
                                delay(APP_SWITCH_DEBOUNCE_MS)
                                if (!app.overlayController.isShowing() ||
                                    app.isTranslationPaused ||
                                    isPausedOnHome ||
                                    currentForegroundPackage != targetPkg
                                ) return@launch

                                val elapsedSinceLast = SystemClock.elapsedRealtime() - lastScreenshotElapsedMs
                                if (elapsedSinceLast < MIN_SCREENSHOT_INTERVAL_MS) {
                                    delay(MIN_SCREENSHOT_INTERVAL_MS - elapsedSinceLast)
                                }
                                if (!app.overlayController.isShowing() ||
                                    app.isTranslationPaused ||
                                    isPausedOnHome ||
                                    currentForegroundPackage != targetPkg
                                ) return@launch

                                captureAndTranslateInternal(
                                    isAutoScroll = true,
                                    forceMode = app.overlayController.getCurrentMode()
                                )
                            }
                        }
                    }
                }
            }

            AccessibilityEvent.TYPE_VIEW_FOCUSED,
            AccessibilityEvent.TYPE_VIEW_CLICKED,
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> {
                if (app.isCircleModeActive) {
                    if (event.eventType == AccessibilityEvent.TYPE_VIEW_FOCUSED ||
                        event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED
                    ) {
                        app.circleToAskOverlayController.updateKeyboardHeightFromAccessibility(
                            getCurrentImeHeightPx()
                        )
                    }
                    return
                }
                if (!app.settingsRepository.isChatTranslateEnabledSync()) {
                    app.chatOverlayController.hide()
                    return
                }
                if (shouldIgnorePackageSwitch(pkg)) return
                evaluateChatPillVisibility(app, pkg, event)
            }

            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                if (app.isCircleModeActive) {
                    app.circleToAskOverlayController.updateKeyboardHeightFromAccessibility(
                        getCurrentImeHeightPx()
                    )
                    return
                }
                if (isReplacingText) return
                if (app.overlayController.isShowing() && isLauncherPackage(pkg) && !isPausedOnHome) {
                    cancelPendingInternal()
                    activeTargetPackage = null
                    isPausedOnHome = true
                    app.overlayController.clearBoxesOnly()
                    app.overlayController.setStatusText("Đang ở màn hình chính")
                }
                if (!app.settingsRepository.isChatTranslateEnabledSync()) {
                    app.chatOverlayController.hide()
                    return
                }
                val now = SystemClock.elapsedRealtime()
                if (now - lastContentCheckElapsedMs < 120L) return
                lastContentCheckElapsedMs = now
                if (shouldIgnorePackageSwitch(pkg)) return
                evaluateChatPillVisibility(app, pkg, event)
            }

            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                if (app.isCircleModeActive ||
                    app.isCopyFreezeActive ||
                    !app.isAutoScrollEnabled ||
                    !app.overlayController.isShowing() ||
                    app.isTranslationPaused ||
                    isPausedOnHome ||
                    isLauncherPackage(pkg)
                ) return

                val tracked = activeTargetPackage
                if (tracked != null && pkg != tracked && !shouldIgnorePackageSwitch(pkg)) {
                    activeTargetPackage = pkg
                }

                captureGeneration++

                scrollDebounceJob?.cancel()
                scrollDebounceJob = serviceScope.launch {
                    delay(SCROLL_DEBOUNCE_MS)
                    if (!app.isAutoScrollEnabled ||
                        app.isCopyFreezeActive ||
                        !app.overlayController.isShowing() ||
                        app.isTranslationPaused ||
                        isPausedOnHome
                    ) return@launch

                    val elapsedSinceLast = SystemClock.elapsedRealtime() - lastScreenshotElapsedMs
                    if (elapsedSinceLast < MIN_SCREENSHOT_INTERVAL_MS) {
                        delay(MIN_SCREENSHOT_INTERVAL_MS - elapsedSinceLast)
                    }
                    if (!app.isAutoScrollEnabled ||
                        app.isCopyFreezeActive ||
                        !app.overlayController.isShowing() ||
                        app.isTranslationPaused ||
                        isPausedOnHome
                    ) return@launch

                    captureAndTranslateInternal(
                        isAutoScroll = true,
                        forceMode = TranslationMode.FAST_MLKIT
                    )
                }
            }
        }
    }

    private fun isImeWindowVisible(): Boolean {
        return runCatching {
            windows?.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD } == true
        }.getOrDefault(false)
    }

    private fun getCurrentImeHeightPx(): Int {
        val screenH = runCatching {
            val wm = getSystemService(Context.WINDOW_SERVICE) as? android.view.WindowManager
            wm?.currentWindowMetrics?.bounds?.height() ?: resources.displayMetrics.heightPixels
        }.getOrElse { resources.displayMetrics.heightPixels }
        if (screenH <= 0) return 0

        val imeWindow = runCatching {
            windows?.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        }.getOrNull() ?: return 0

        val rect = Rect()
        runCatching { imeWindow.getBoundsInScreen(rect) }
        return if (!rect.isEmpty && rect.top in 1 until screenH) {
            (screenH - rect.top).coerceIn(0, (screenH * 0.70f).toInt())
        } else {
            0
        }
    }

    private fun getImeExclusionTopPx(screenHeightPx: Int): Int? {
        if (screenHeightPx <= 0) return null
        val imeWindow = runCatching {
            windows?.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        }.getOrNull() ?: return null
        val rect = Rect()
        runCatching { imeWindow.getBoundsInScreen(rect) }
        return if (!rect.isEmpty && rect.top in 1 until screenHeightPx) {
            rect.top
        } else {
            // Dự phòng khi IME đang mở nhưng ROM không trả boundsInScreen: loại 40% phía dưới
            (screenHeightPx * 0.60f).toInt()
        }
    }

    private fun findFocusedEditableNode(event: AccessibilityEvent?): AccessibilityNodeInfo? {
        val fromEvent = event?.source
        if (fromEvent != null && fromEvent.isEditable && !fromEvent.isPassword) {
            return fromEvent
        }
        val fromRoot = runCatching {
            rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        }.getOrNull()
        if (fromRoot != null && fromRoot.isEditable && !fromRoot.isPassword) {
            return fromRoot
        }
        return null
    }

    private fun evaluateChatPillVisibility(
        app: QuickScreenTransApp,
        pkg: String,
        event: AccessibilityEvent
    ) {
        val settings = cachedSettings
        if (!app.settingsRepository.isChatTranslateEnabledSync()) {
            app.chatOverlayController.hide()
            return
        }

        val editableNode = findFocusedEditableNode(event)
        val imeOpen = isImeWindowVisible()

        if (editableNode != null) {
            lastEditableNode = editableNode
            val nodeText = if (editableNode.isShowingHintText) "" else editableNode.text?.toString().orEmpty()
            val eventText = if (event.eventType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED) {
                event.text.joinToString("")
            } else {
                ""
            }
            val currentText = nodeText.ifBlank { eventText }
            if (currentText.isNotBlank() && !editableNode.isShowingHintText) {
                lastEditableText = currentText
            }
        }

        val shouldShow = (editableNode != null && (editableNode.isFocused || event.eventType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED || event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED)) || imeOpen

        if (shouldShow) {
            chatHideDebounceJob?.cancel()
            chatHideDebounceJob = null
            app.chatOverlayController.show()
        } else if (!isReplacingText && app.chatOverlayController.isShowing()) {
            scheduleChatPillHide(app)
        }
    }

    private fun scheduleChatPillHide(app: QuickScreenTransApp) {
        if (isReplacingText) return
        chatHideDebounceJob?.cancel()
        if (!app.settingsRepository.isChatTranslateEnabledSync()) {
            app.chatOverlayController.hide()
            return
        }
        chatHideDebounceJob = serviceScope.launch {
            delay(CHAT_HIDE_DEBOUNCE_MS)
            if (isReplacingText) return@launch
            if (!app.settingsRepository.isChatTranslateEnabledSync() ||
                (!isImeWindowVisible() && findFocusedEditableNode(null) == null)
            ) {
                app.chatOverlayController.hide()
            }
        }
    }

    private fun translateFocusedInput(pair: ChatLangPair, mode: TranslationMode) {
        val app = application as? QuickScreenTransApp ?: return
        val focusedNode = runCatching {
            rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        }.getOrNull() ?: lastEditableNode

        if (focusedNode == null || !focusedNode.isEditable || focusedNode.isPassword) {
            Toast.makeText(
                this,
                "Không tìm thấy ô nhập liệu đang gõ.",
                Toast.LENGTH_SHORT
            ).show()
            return
        }

        val rawText = if (focusedNode.isShowingHintText) {
            ""
        } else {
            focusedNode.text?.toString().orEmpty()
        }.ifBlank { lastEditableText }.trim()

        if (rawText.isEmpty()) {
            Toast.makeText(
                this,
                "Hãy gõ nội dung cần dịch vào ô nhập liệu trước.",
                Toast.LENGTH_SHORT
            ).show()
            return
        }

        app.chatOverlayController.setLoading(true)
        serviceScope.launch {
            val settings = app.settingsRepository.getCurrentSettings()
            val chatContext = if (mode == TranslationMode.DEEP_GEMINI && settings.chatContextEnabled) {
                runCatching {
                    extractChatContextAbove(
                        root = rootInActiveWindow,
                        focusedInput = focusedNode,
                        statusBarHeightPx = app.overlayController.getStatusBarHeightPx(),
                        currentInputText = rawText
                    )
                }.getOrDefault("")
            } else {
                ""
            }

            val result = app.translationEngine.translateChatInput(
                text = rawText,
                pair = pair,
                mode = mode,
                settings = settings,
                chatContext = chatContext
            )
            app.chatOverlayController.setLoading(false)

            result.fold(
                onSuccess = { chatRes ->
                    val targetLang = chatRes.targetLang
                    val translated = chatRes.translatedText
                    lastEditableText = translated

                    if (chatRes.usedFallbackFast) {
                        Toast.makeText(
                            this@ScreenCaptureAccessibilityService,
                            "AI đang bận, tạm dùng dịch Nhanh",
                            Toast.LENGTH_SHORT
                        ).show()
                    }

                    // Bật cờ tạm thời để bỏ qua các sự kiện focus/window giả khi thay text
                    isReplacingText = true
                    chatHideDebounceJob?.cancel()
                    chatHideDebounceJob = null

                    val args = Bundle().apply {
                        putCharSequence(
                            AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                            translated
                        )
                    }
                    val targetNode = runCatching {
                        rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                    }.getOrNull() ?: lastEditableNode ?: focusedNode

                    val replaced = runCatching {
                        targetNode.isEditable &&
                            !targetNode.isPassword &&
                            targetNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                    }.getOrDefault(false)

                    // Cập nhật lại node mới nhất và giữ thanh dịch hiển thị nếu công tắc vẫn đang Bật
                    lastEditableNode = runCatching {
                        rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                    }.getOrNull() ?: targetNode
                    if (app.settingsRepository.isChatTranslateEnabledSync()) {
                        app.chatOverlayController.show()
                    } else {
                        app.chatOverlayController.hide()
                    }

                    serviceScope.launch {
                        delay(550L)
                        isReplacingText = false
                    }

                    if (replaced) {
                        val dstLabel = SupportedLanguages.displayName(targetLang)
                        Toast.makeText(
                            this@ScreenCaptureAccessibilityService,
                            "Đã dịch sang tiếng $dstLabel",
                            Toast.LENGTH_SHORT
                        ).show()
                    } else {
                        val safeTranslated = translated.trim()
                        if (safeTranslated.isNotBlank()) {
                            mainExecutor.execute {
                                try {
                                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                    cm?.setPrimaryClip(ClipData.newPlainText("SestoTrans", safeTranslated))
                                    Toast.makeText(
                                        this@ScreenCaptureAccessibilityService,
                                        "Đã dịch & copy (bấm Dán)",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                } catch (err: Throwable) {
                                    Log.e(TAG, "Lỗi copy fallback chat", err)
                                }
                            }
                        }
                    }
                },
                onFailure = { err ->
                    isReplacingText = false
                    Toast.makeText(
                        this@ScreenCaptureAccessibilityService,
                        err.localizedMessage ?: "Lỗi dịch tin nhắn.",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            )
        }
    }

    override fun onInterrupt() {
        // Không cần xử lý gián đoạn
    }

    override fun onDestroy() {
        cancelPendingInternal()
        chatHideDebounceJob?.cancel()
        val app = application as? QuickScreenTransApp
        app?.chatOverlayController?.destroy()
        app?.circleToAskOverlayController?.close()
        KeepAliveForegroundService.stop(this)
        if (activeRef?.get() === this) {
            activeRef = null
        }
        serviceScope.cancel()
        super.onDestroy()
    }

    /**
     * Tạm bật FLAG_NOT_TOUCHABLE trên các hộp chữ dịch và phát lại thao tác chạm/cuộn
     * xuyên thẳng xuống ứng dụng bên dưới (Taobao, Zalo, WeChat...).
     */
    private fun dispatchPassThroughGesture(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Long
    ) {
        val app = application as? QuickScreenTransApp ?: return
        val safeDuration = durationMs.coerceIn(40L, 320L)

        app.overlayController.setBoxesTouchable(false)

        val restored = java.util.concurrent.atomic.AtomicBoolean(false)
        val restoreBoxes = {
            if (restored.compareAndSet(false, true)) {
                app.overlayController.setBoxesTouchable(true)
            }
        }

        // Bảo hiểm khôi phục touchable nếu hệ thống bỏ qua callback
        serviceScope.launch {
            delay(safeDuration + 180L)
            restoreBoxes()
        }

        serviceScope.launch {
            delay(18L)
            runCatching {
                val path = Path().apply {
                    moveTo(startX, startY)
                    if (kotlin.math.hypot((endX - startX).toDouble(), (endY - startY).toDouble()) > 4.0) {
                        lineTo(endX, endY)
                    }
                }
                val stroke = GestureDescription.StrokeDescription(path, 0L, safeDuration)
                val gesture = GestureDescription.Builder().addStroke(stroke).build()
                val dispatched = dispatchGesture(
                    gesture,
                    object : GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) {
                            restoreBoxes()
                        }

                        override fun onCancelled(gestureDescription: GestureDescription?) {
                            restoreBoxes()
                        }
                    },
                    null
                )
                if (!dispatched) {
                    restoreBoxes()
                }
            }.onFailure { err ->
                Log.e(TAG, "Lỗi dispatchPassThroughGesture", err)
                restoreBoxes()
            }
        }
    }

    fun captureAndTranslate() {
        val app = application as? QuickScreenTransApp
        app?.setTranslationPaused(false)
        app?.setScreenTranslateActive(true)
        cancelPendingInternal()
        serviceScope.launch {
            captureAndTranslateInternal(isAutoScroll = false, forceMode = TranslationMode.FAST_MLKIT)
        }
    }

    private fun startCircleToAsk() {
        val app = application as? QuickScreenTransApp ?: return
        cancelPendingInternal()
        app.setCopyFreezeActive(false)
        app.setCircleModeActive(true)
        app.overlayController.clearBoxesOnly()
        app.overlayController.setPillVisible(false)
        app.chatOverlayController.hide()

        serviceScope.launch {
            val settings = app.settingsRepository.getCurrentSettings()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                runCatching { performGlobalAction(GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE) }
            }
            // Chờ Control Center HyperOS thu gọn hẳn để không chụp dính thanh thông báo
            delay(settings.captureDelayMs.coerceIn(500L, 1200L))

            try {
                takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    mainExecutor,
                    object : TakeScreenshotCallback {
                        override fun onSuccess(screenshot: ScreenshotResult) {
                            val hb = screenshot.hardwareBuffer
                            val softwareBitmap = try {
                                val wrapped = Bitmap.wrapHardwareBuffer(hb, screenshot.colorSpace)
                                val copied = wrapped?.copy(Bitmap.Config.ARGB_8888, false)
                                wrapped?.recycle()
                                copied
                            } catch (err: Throwable) {
                                Log.e(TAG, "Lỗi giải mã ảnh chụp Khoanh AI", err)
                                null
                            } finally {
                                runCatching { hb.close() }
                            }

                            if (softwareBitmap == null) {
                                app.setCircleModeActive(false)
                                if (app.isScreenTranslateActive && app.overlayController.isShowing()) {
                                    app.overlayController.setPillVisible(true)
                                }
                                Toast.makeText(
                                    this@ScreenCaptureAccessibilityService,
                                    "Không thể giải mã ảnh chụp cho Khoanh AI.",
                                    Toast.LENGTH_SHORT
                                ).show()
                                return
                            }

                            app.circleToAskOverlayController.startSelection(softwareBitmap)
                        }

                        override fun onFailure(errorCode: Int) {
                            app.setCircleModeActive(false)
                            if (app.isScreenTranslateActive && app.overlayController.isShowing()) {
                                app.overlayController.setPillVisible(true)
                            }
                            Toast.makeText(
                                this@ScreenCaptureAccessibilityService,
                                "Không thể chụp màn hình cho Khoanh AI (mã $errorCode).",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                )
            } catch (err: Throwable) {
                Log.e(TAG, "Lỗi gọi takeScreenshot Khoanh AI", err)
                app.setCircleModeActive(false)
                if (app.isScreenTranslateActive && app.overlayController.isShowing()) {
                    app.overlayController.setPillVisible(true)
                }
            }
        }
    }

    private fun quickRecapture(mode: TranslationMode) {
        val app = application as? QuickScreenTransApp ?: return
        app.setTranslationPaused(false)
        cancelPendingInternal()
        serviceScope.launch {
            val fgPkg = runCatching {
                rootInActiveWindow?.packageName?.toString()
            }.getOrNull() ?: currentForegroundPackage
            if (fgPkg != null && isLauncherPackage(fgPkg)) {
                isPausedOnHome = true
                activeTargetPackage = null
                app.overlayController.showIdlePill(mode, "Đang ở màn hình chính")
                return@launch
            }
            isPausedOnHome = false
            captureAndTranslateInternal(isAutoScroll = true, forceMode = mode)
        }
    }

    private fun refreshLauncherPackages() {
        launcherPackages.clear()
        launcherPackages.add("com.miui.home")
        launcherPackages.add("com.mi.android.globallauncher")
        launcherPackages.add("com.android.launcher")
        launcherPackages.add("com.android.launcher3")
        runCatching {
            val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            val resolved = packageManager.queryIntentActivities(
                homeIntent,
                PackageManager.MATCH_DEFAULT_ONLY
            )
            for (info in resolved) {
                val p = info.activityInfo?.packageName
                if (!p.isNullOrBlank()) {
                    launcherPackages.add(p)
                }
            }
        }
    }

    private fun isLauncherPackage(pkg: String): Boolean {
        if (launcherPackages.contains(pkg)) return true
        return pkg == "com.miui.home" ||
            pkg == "com.mi.android.globallauncher" ||
            pkg.contains("launcher", ignoreCase = true)
    }

    private fun dismissShadeAndRefreshChat() {
        val app = application as? QuickScreenTransApp ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching {
                performGlobalAction(GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE)
            }
        }
        serviceScope.launch {
            delay(350L)
            if (!app.settingsRepository.isChatTranslateEnabledSync()) return@launch
            val imeOpen = isImeWindowVisible()
            val focusedEditable = findFocusedEditableNode(null)
            if (focusedEditable != null) {
                lastEditableNode = focusedEditable
            }
            if (imeOpen || focusedEditable != null) {
                app.chatOverlayController.show()
            }
        }
    }

    private fun clearChatStateOnDisableInternal() {
        chatHideDebounceJob?.cancel()
        chatHideDebounceJob = null
        lastEditableText = ""
        lastEditableNode = null
        isReplacingText = false
        (application as? QuickScreenTransApp)?.chatOverlayController?.hide()
    }

    private fun cancelPendingInternal() {
        scrollDebounceJob?.cancel()
        scrollDebounceJob = null
        appSwitchDebounceJob?.cancel()
        appSwitchDebounceJob = null
        captureGeneration++
    }

    private fun shouldIgnorePackageSwitch(pkg: String): Boolean {
        return pkg == packageName ||
            pkg == "com.android.systemui" ||
            pkg == "com.miui.screenshot" ||
            pkg == "com.xiaomi.misettings" ||
            pkg == "com.miui.securitycenter" ||
            pkg == "com.miui.notification" ||
            pkg.contains("screenshot", ignoreCase = true) ||
            pkg.contains("inputmethod", ignoreCase = true) ||
            pkg.contains("gboard", ignoreCase = true) ||
            pkg.contains("sogou", ignoreCase = true) ||
            pkg.contains("baidu.input", ignoreCase = true)
    }

    /**
     * Duyệt cây AccessibilityNodeInfo (giới hạn 250 node) để gom 5–10 đoạn tin nhắn hiển thị
     * phía trên ô EditText đang gõ, loại trừ Status Bar, header app, giờ giấc và thanh công cụ nổi.
     */
    private fun extractChatContextAbove(
        root: AccessibilityNodeInfo?,
        focusedInput: AccessibilityNodeInfo,
        statusBarHeightPx: Int,
        currentInputText: String
    ): String {
        if (root == null) return ""

        val inputRect = Rect()
        focusedInput.getBoundsInScreen(inputRect)
        if (inputRect.top <= statusBarHeightPx) return ""

        val headerMarginPx = (52f * resources.displayMetrics.density).toInt()
        val minY = statusBarHeightPx + headerMarginPx
        val maxY = inputRect.top

        data class Snippet(val top: Int, val text: String)

        val collected = mutableListOf<Snippet>()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0

        while (queue.isNotEmpty() && visited < MAX_CONTEXT_NODES) {
            val node = queue.removeFirst()
            visited++

            if (!node.isVisibleToUser) continue
            if (node.packageName?.toString() == packageName) continue

            val childCount = node.childCount
            if (!node.isEditable && !node.isPassword && !node.isShowingHintText) {
                val raw = node.text?.toString()?.trim().orEmpty()
                if (raw.isNotEmpty() && raw != currentInputText && !isContextNoise(raw)) {
                    val rect = Rect()
                    node.getBoundsInScreen(rect)
                    if (!rect.isEmpty && rect.bottom > minY && rect.top < maxY && rect.centerY() < maxY) {
                        collected.add(Snippet(rect.top, raw))
                    }
                }
            }

            for (i in 0 until childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }

        if (collected.isEmpty()) return ""

        val deduped = mutableListOf<String>()
        for (item in collected.sortedBy { it.top }) {
            val clean = item.text.replace(Regex("\\s+"), " ").trim()
            if (clean.isEmpty()) continue
            if (deduped.lastOrNull() != clean) {
                deduped.add(clean)
            }
        }

        val recentLines = deduped.takeLast(MAX_CONTEXT_LINES)
        val joined = recentLines.joinToString("\n")
        return if (joined.length > MAX_CONTEXT_CHARS) {
            joined.takeLast(MAX_CONTEXT_CHARS)
        } else {
            joined
        }
    }

    private fun isContextNoise(text: String): Boolean {
        val clean = text.trim()
        if (clean.length < 2) return true
        if (TIMESTAMP_REGEX.matches(clean)) return true
        val lower = clean.lowercase()
        return NOISE_DATE_LABELS.contains(lower)
    }

    private suspend fun captureAndTranslateInternal(
        isAutoScroll: Boolean,
        forceMode: TranslationMode?
    ) {
        val app = application as? QuickScreenTransApp ?: return
        val settings = app.settingsRepository.getCurrentSettings()
        val statusBarScreenPx = app.overlayController.getStatusBarHeightPx()

        val wasChatShowing = app.chatOverlayController.isShowing()
        if (isAutoScroll) {
            if (isPausedOnHome) {
                app.overlayController.setStatusText("Đang ở màn hình chính")
                return
            }
            // Tạm ẩn cả hộp chữ dịch & thanh nổi đúng 1 frame ngắn (~40ms) để chụp màn hình SẠCH 100%
            app.overlayController.setOverlaysHiddenForScreenshot(true)
            if (wasChatShowing) app.chatOverlayController.setTemporarilyHidden(true)
            delay(40L)
        } else {
            // 1. Giữ nguyên thanh nổi trong lúc chờ đóng Control Center, chỉ tạm ẩn hộp chữ cũ
            activeTargetPackage = null
            app.overlayController.setBoxesInvisibleForScreenshot(true)
            app.chatOverlayController.hide()

            // 2. Gọi thêm GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE song song với CollapseShadeActivity (API 31+)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                performGlobalAction(GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE)
            }

            // 3. Chờ đủ độ trễ (mặc định 1000ms) để thanh Control Center HyperOS đóng hẳn
            delay(settings.captureDelayMs.coerceIn(400L, 1500L))

            // 4. Nếu đang ở màn hình chính (Home/Launcher) -> chỉ giữ thanh nổi ở trạng thái chờ, KHÔNG quét icon
            val fgPkg = runCatching {
                rootInActiveWindow?.packageName?.toString()
            }.getOrNull() ?: currentForegroundPackage
            if (fgPkg != null && isLauncherPackage(fgPkg)) {
                activeTargetPackage = null
                isPausedOnHome = true
                app.overlayController.showIdlePill(
                    mode = TranslationMode.FAST_MLKIT,
                    statusMessage = "Đang ở màn hình chính"
                )
                return
            }
            isPausedOnHome = false
            if (fgPkg != null && fgPkg != packageName && !shouldIgnorePackageSwitch(fgPkg)) {
                activeTargetPackage = fgPkg
            }
            // Tạm ẩn thanh nổi & hộp chữ đúng 1 frame ngắn ngay trước takeScreenshot để OCR lấy sạch chữ sau thanh
            app.overlayController.setOverlaysHiddenForScreenshot(true)
            delay(40L)
        }

        lastScreenshotElapsedMs = SystemClock.elapsedRealtime()
        val myGeneration = ++captureGeneration
        val effectiveMode = forceMode ?: settings.defaultMode
        val screenH = resources.displayMetrics.heightPixels
        val imeTopScreenPx = getImeExclusionTopPx(screenH)
        val hasFocusedInput = imeTopScreenPx != null || findFocusedEditableNode(null) != null

        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        // Hiện lại NGAY thanh nổi & bản dịch cũ trong lúc luồng nền đang xử lý -> không chớp tắt
                        app.overlayController.setOverlaysHiddenForScreenshot(false)
                        if (wasChatShowing && isAutoScroll) {
                            app.chatOverlayController.setTemporarilyHidden(false)
                        }
                        if (myGeneration != captureGeneration) {
                            runCatching { screenshot.hardwareBuffer.close() }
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
                        } catch (err: Throwable) {
                            Log.e(TAG, "Lỗi giải mã HardwareBuffer", err)
                            null
                        } finally {
                            runCatching { hardwareBuffer.close() }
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
                                "Đang gửi ảnh lên Gemini AI..."
                            } else {
                                "Đang nhận diện chữ & dịch offline..."
                            }
                        )

                        serviceScope.launch {
                            try {
                                // Cắt nhanh dải hậu cảnh phía sau thanh kính Liquid Glass trước khi recycle bitmap gốc
                                app.overlayController.updatePillBackdrop(softwareBitmap)

                                val statusBarBitmapPx = if (screenH > 0) {
                                    (statusBarScreenPx.toFloat() * softwareBitmap.height / screenH.toFloat()).toInt()
                                } else {
                                    statusBarScreenPx
                                }
                                val imeTopBitmapPx = if (imeTopScreenPx != null && screenH > 0) {
                                    (imeTopScreenPx.toFloat() * softwareBitmap.height / screenH.toFloat()).toInt()
                                } else {
                                    null
                                }
                                val result = app.translationEngine.translateNewCapture(
                                    bitmap = softwareBitmap,
                                    settings = settings,
                                    excludeTopPx = statusBarBitmapPx,
                                    excludeRect = null,
                                    excludeBottomPx = imeTopBitmapPx,
                                    filterSingleBottomKeys = hasFocusedInput,
                                    forceMode = forceMode
                                )
                                if (myGeneration == captureGeneration && app.overlayController.isShowing()) {
                                    app.overlayController.showResult(
                                        result = result,
                                        excludeBottomScreenPx = imeTopScreenPx
                                    )
                                }
                            } catch (err: Throwable) {
                                Log.e(TAG, "Lỗi luồng dịch ảnh chụp màn hình", err)
                                runCatching {
                                    if (!softwareBitmap.isRecycled) softwareBitmap.recycle()
                                }
                                if (isAutoScroll) {
                                    app.overlayController.setPillVisible(true)
                                } else {
                                    Toast.makeText(
                                        this@ScreenCaptureAccessibilityService,
                                        "Lỗi dịch màn hình: ${err.localizedMessage ?: "Không rõ nguyên nhân"}",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                }
                            }
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        app.overlayController.setOverlaysHiddenForScreenshot(false)
                        if (wasChatShowing && isAutoScroll) {
                            app.chatOverlayController.setTemporarilyHidden(false)
                        }
                        if (isAutoScroll) {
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
        } catch (err: Throwable) {
            Log.e(TAG, "Lỗi gọi takeScreenshot", err)
            app.overlayController.setOverlaysHiddenForScreenshot(false)
            if (wasChatShowing && isAutoScroll) {
                app.chatOverlayController.setTemporarilyHidden(false)
            }
            if (!isAutoScroll) {
                Toast.makeText(
                    this@ScreenCaptureAccessibilityService,
                    "Không thể chụp màn hình: ${err.localizedMessage ?: "Lỗi hệ thống"}",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    companion object {
        private const val TAG = "QstAccessibility"
        private const val SCROLL_DEBOUNCE_MS = 500L
        private const val APP_SWITCH_DEBOUNCE_MS = 650L
        private const val CHAT_HIDE_DEBOUNCE_MS = 320L
        private const val MIN_SCREENSHOT_INTERVAL_MS = 1050L
        private const val MAX_CONTEXT_NODES = 250
        private const val MAX_CONTEXT_LINES = 10
        private const val MAX_CONTEXT_CHARS = 750
        private val TIMESTAMP_REGEX = Regex("^\\d{1,2}:\\d{2}(\\s?[AaPp][Mm])?$|^\\d{1,4}[/-]\\d{1,2}([/-]\\d{1,4})?$")
        private val NOISE_DATE_LABELS = setOf("hôm qua", "hôm nay", "昨天", "今天", "前天", "yesterday", "today")

        @Volatile
        private var activeRef: WeakReference<ScreenCaptureAccessibilityService>? = null

        fun isConnected(): Boolean = activeRef?.get() != null

        fun requestCaptureAndTranslate(): Boolean {
            val service = activeRef?.get() ?: return false
            service.captureAndTranslate()
            return true
        }

        fun requestCircleToAsk(): Boolean {
            val service = activeRef?.get() ?: return false
            service.startCircleToAsk()
            return true
        }

        fun queryCurrentImeHeightPx(): Int = activeRef?.get()?.getCurrentImeHeightPx() ?: 0

        fun requestQuickRecapture(mode: TranslationMode) {
            activeRef?.get()?.quickRecapture(mode)
        }

        fun requestTranslateFocusedInput(pair: ChatLangPair, mode: TranslationMode) {
            activeRef?.get()?.translateFocusedInput(pair, mode)
        }

        fun requestDismissShadeAndRefreshChat() {
            activeRef?.get()?.dismissShadeAndRefreshChat()
        }

        fun clearChatStateOnDisable() {
            activeRef?.get()?.clearChatStateOnDisableInternal()
        }

        fun cancelPendingAutoScroll() {
            activeRef?.get()?.cancelPendingInternal()
        }

        fun requestPassThroughGesture(
            startX: Float,
            startY: Float,
            endX: Float,
            endY: Float,
            durationMs: Long
        ) {
            activeRef?.get()?.dispatchPassThroughGesture(startX, startY, endX, endY, durationMs)
        }
    }
}

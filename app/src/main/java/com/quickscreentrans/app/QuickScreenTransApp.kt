package com.quickscreentrans.app

import android.app.Application
import com.quickscreentrans.app.data.CircleChatHistoryStore
import com.quickscreentrans.app.data.SettingsRepository
import com.quickscreentrans.app.data.TranslationMode
import com.quickscreentrans.app.overlay.ChatOverlayController
import com.quickscreentrans.app.overlay.CircleToAskOverlayController
import com.quickscreentrans.app.overlay.OverlayController
import com.quickscreentrans.app.service.ScreenCaptureAccessibilityService
import com.quickscreentrans.app.translation.TranslationEngine
import com.quickscreentrans.app.util.CrashLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class QuickScreenTransApp : Application() {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    // 3 cờ trạng thái độc lập để các chế độ không chồng chéo nhau
    @Volatile
    var isScreenTranslateActive: Boolean = false
        private set

    @Volatile
    var isCircleModeActive: Boolean = false
        private set

    @Volatile
    var isAutoScrollEnabled: Boolean = false
        private set

    @Volatile
    var isTranslationPaused: Boolean = false
        private set

    @Volatile
    var isCopyFreezeActive: Boolean = false
        private set

    fun setScreenTranslateActive(active: Boolean) {
        isScreenTranslateActive = active
    }

    fun setCircleModeActive(active: Boolean) {
        isCircleModeActive = active
    }

    fun setTranslationPaused(paused: Boolean) {
        isTranslationPaused = paused
    }

    fun setCopyFreezeActive(frozen: Boolean) {
        isCopyFreezeActive = frozen
    }

    lateinit var settingsRepository: SettingsRepository
        private set

    lateinit var circleChatHistoryStore: CircleChatHistoryStore
        private set

    lateinit var translationEngine: TranslationEngine
        private set

    lateinit var overlayController: OverlayController
        private set

    lateinit var chatOverlayController: ChatOverlayController
        private set

    lateinit var circleToAskOverlayController: CircleToAskOverlayController
        private set

    override fun onCreate() {
        super.onCreate()
        CrashLogger.install(this)
        settingsRepository = SettingsRepository(this)
        circleChatHistoryStore = CircleChatHistoryStore(this)
        // Mặc định bật sẵn chế độ "Cuộn" (đồng bộ SharedPreferences), vẫn giữ chế độ dịch mặc định là "Nhanh"
        isAutoScrollEnabled = settingsRepository.isAutoScrollEnabledSync()
        settingsRepository.resetDefaultModeToFastSync()
        appScope.launch {
            settingsRepository.updateDefaultMode(TranslationMode.FAST_MLKIT)
        }
        translationEngine = TranslationEngine()
        val initialLiquidGlass = settingsRepository.isLiquidGlassEnabledSync()
        overlayController = OverlayController(
            appContext = this,
            initialSourceLang = settingsRepository.getScreenSourceLangSync(),
            initialAutoScroll = isAutoScrollEnabled,
            initialLiquidGlass = initialLiquidGlass,
            onSwitchMode = { newMode ->
                isTranslationPaused = false
                isCopyFreezeActive = false
                if (overlayController.hasBoxes()) {
                    retranslateOnOverlay(newMode)
                } else {
                    ScreenCaptureAccessibilityService.requestQuickRecapture(newMode)
                }
            },
            onToggleLangPair = { newSourceLang ->
                isTranslationPaused = false
                isCopyFreezeActive = false
                switchScreenLangPair(newSourceLang)
            },
            onToggleAutoScroll = { enabled ->
                isAutoScrollEnabled = enabled
                settingsRepository.setAutoScrollEnabledSync(enabled)
                if (enabled) {
                    isTranslationPaused = false
                } else {
                    ScreenCaptureAccessibilityService.cancelPendingAutoScroll()
                }
            },
            onCopyModeChanged = { active ->
                isCopyFreezeActive = active
                if (active) {
                    ScreenCaptureAccessibilityService.cancelPendingAutoScroll()
                }
            },
            onStopPause = {
                isTranslationPaused = true
                isCopyFreezeActive = false
                ScreenCaptureAccessibilityService.cancelPendingAutoScroll()
            },
            onDismissed = {
                isScreenTranslateActive = false
                isTranslationPaused = false
                isCopyFreezeActive = false
                ScreenCaptureAccessibilityService.cancelPendingAutoScroll()
            },
            onPassThroughGesture = { startX, startY, endX, endY, durationMs ->
                ScreenCaptureAccessibilityService.requestPassThroughGesture(
                    startX, startY, endX, endY, durationMs
                )
            }
        )

        chatOverlayController = ChatOverlayController(
            appContext = this,
            initialPair = settingsRepository.getChatLangPairSync(),
            initialMode = settingsRepository.getChatModeSync(),
            initialLiquidGlass = initialLiquidGlass,
            loadSavedPosition = { settingsRepository.getChatPillPositionSync() },
            onSavePosition = { x, y -> settingsRepository.setChatPillPositionSync(x, y) },
            onCyclePair = { newPair ->
                settingsRepository.setChatLangPairSync(newPair)
                appScope.launch {
                    settingsRepository.updateChatLangPair(newPair)
                }
            },
            onToggleMode = { newMode ->
                // Lưu riêng chế độ dịch bàn phím, không ghi đè chế độ mặc định dịch màn hình (luôn giữ Nhanh)
                settingsRepository.setChatModeSync(newMode)
            },
            onTranslateClick = { pair, mode ->
                ScreenCaptureAccessibilityService.requestTranslateFocusedInput(pair, mode)
            },
            onUserDismiss = {
                setChatTranslatorEnabled(false)
                ScreenCaptureAccessibilityService.clearChatStateOnDisable()
            }
        )

        circleToAskOverlayController = CircleToAskOverlayController(
            appContext = this,
            historyStore = circleChatHistoryStore,
            encodeCropToBase64 = { bmp ->
                translationEngine.encodeCroppedBitmapToBase64Jpeg(bmp)
            },
            onExtractTextFromCrop = { bmp, onDone ->
                appScope.launch {
                    val result = translationEngine.extractTextFromCroppedBitmap(bmp)
                    onDone(result)
                }
            },
            queryImeHeightPx = {
                ScreenCaptureAccessibilityService.queryCurrentImeHeightPx()
            },
            onSendQuestion = { croppedJpegBase64, question, onComplete ->
                appScope.launch {
                    val settings = settingsRepository.getCurrentSettings()
                    val priorHistory = circleChatHistoryStore.loadHistory()
                    circleChatHistoryStore.appendTurn(
                        role = "user",
                        text = question,
                        hasImage = !croppedJpegBase64.isNullOrBlank()
                    )
                    val result = translationEngine.askCircleQuestion(
                        croppedJpegBase64 = croppedJpegBase64,
                        question = question,
                        history = priorHistory,
                        settings = settings
                    )
                    result.onSuccess { reply ->
                        circleChatHistoryStore.appendTurn(
                            role = "model",
                            text = reply,
                            hasImage = false
                        )
                    }
                    onComplete(result)
                }
            },
            onClosed = {
                isCircleModeActive = false
                if (isScreenTranslateActive && overlayController.isShowing()) {
                    overlayController.setPillVisible(true)
                }
            }
        )
    }

    fun setChatTranslatorEnabled(enabled: Boolean) {
        settingsRepository.setChatTranslateEnabledSync(enabled)
        if (!enabled) {
            chatOverlayController.hide()
        }
        appScope.launch {
            settingsRepository.updateChatTranslatorEnabled(enabled)
        }
    }

    fun setLiquidGlassEnabled(enabled: Boolean) {
        settingsRepository.setLiquidGlassEnabledSync(enabled)
        overlayController.setLiquidGlassEnabled(enabled)
        chatOverlayController.setLiquidGlassEnabled(enabled)
        appScope.launch {
            settingsRepository.updateLiquidGlassEnabled(enabled)
        }
    }

    private fun switchScreenLangPair(newSourceLang: String) {
        settingsRepository.setScreenSourceLangSync(newSourceLang)
        appScope.launch {
            settingsRepository.updateSourceLang(newSourceLang)
            settingsRepository.updateTargetLang("vi")
            val mode = overlayController.getCurrentMode()
            if (overlayController.hasBoxes()) {
                retranslateOnOverlay(mode)
            } else {
                ScreenCaptureAccessibilityService.requestQuickRecapture(mode)
            }
        }
    }

    private fun retranslateOnOverlay(mode: TranslationMode) {
        overlayController.showLoading(
            mode = mode,
            statusMessage = if (mode == TranslationMode.DEEP_GEMINI) {
                "Đang dịch lại bằng Gemini AI..."
            } else {
                "Đang dịch lại bằng ML Kit Offline..."
            }
        )
        appScope.launch {
            val settings = settingsRepository.getCurrentSettings()
            val result = translationEngine.retranslateLastCapture(mode, settings)
            overlayController.showResult(result)
        }
    }
}

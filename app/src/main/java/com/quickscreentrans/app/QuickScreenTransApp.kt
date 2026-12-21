package com.quickscreentrans.app

import android.app.Application
import com.quickscreentrans.app.data.SettingsRepository
import com.quickscreentrans.app.data.TranslationMode
import com.quickscreentrans.app.overlay.ChatOverlayController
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

    @Volatile
    var isAutoScrollEnabled: Boolean = false
        private set

    lateinit var settingsRepository: SettingsRepository
        private set

    lateinit var translationEngine: TranslationEngine
        private set

    lateinit var overlayController: OverlayController
        private set

    lateinit var chatOverlayController: ChatOverlayController
        private set

    override fun onCreate() {
        super.onCreate()
        CrashLogger.install(this)
        settingsRepository = SettingsRepository(this)
        translationEngine = TranslationEngine()
        overlayController = OverlayController(
            appContext = this,
            onSwitchMode = { newMode ->
                retranslateOnOverlay(newMode)
            },
            onToggleAutoScroll = { enabled ->
                isAutoScrollEnabled = enabled
                if (!enabled) {
                    ScreenCaptureAccessibilityService.cancelPendingAutoScroll()
                }
            },
            onStopPause = {
                isAutoScrollEnabled = false
                ScreenCaptureAccessibilityService.cancelPendingAutoScroll()
            },
            onDismissed = {
                isAutoScrollEnabled = false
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
            onCyclePair = { newPair ->
                appScope.launch {
                    settingsRepository.updateChatLangPair(newPair)
                }
            },
            onToggleMode = { newMode ->
                appScope.launch {
                    settingsRepository.updateDefaultMode(newMode)
                }
            },
            onTranslateClick = { pair, mode ->
                ScreenCaptureAccessibilityService.requestTranslateFocusedInput(pair, mode)
            },
            onUserDismiss = {
                setChatTranslatorEnabled(false)
                ScreenCaptureAccessibilityService.clearChatStateOnDisable()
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

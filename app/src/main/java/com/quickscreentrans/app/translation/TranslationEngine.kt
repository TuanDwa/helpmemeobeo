package com.quickscreentrans.app.translation

import android.graphics.Bitmap
import android.os.SystemClock
import com.quickscreentrans.app.data.AppSettings
import com.quickscreentrans.app.data.TranslationMode

/**
 * Điều phối dịch thuật và lưu cache phiên chụp gần nhất để chuyển đổi tức thì giữa
 * [Nhanh - ML Kit] và [Sâu - Gemini AI] ngay trên Overlay mà không cần chụp lại.
 */
class TranslationEngine(
    private val mlKitProvider: MlKitTranslationProvider = MlKitTranslationProvider(),
    private val geminiProvider: GeminiTranslationProvider = GeminiTranslationProvider()
) {

    @Volatile
    private var lastSession: CaptureSession? = null

    suspend fun translateNewCapture(bitmap: Bitmap, settings: AppSettings): TranslationResult {
        replaceSession(CaptureSession(bitmap = bitmap))
        return executeTranslation(settings.defaultMode, settings)
    }

    suspend fun retranslateLastCapture(
        mode: TranslationMode,
        settings: AppSettings
    ): TranslationResult {
        if (lastSession == null) {
            return TranslationResult(
                mode = mode,
                detectedSourceLang = settings.sourceLang,
                targetLang = settings.targetLang,
                translatedText = "Chưa có ảnh chụp màn hình nào. Hãy bấm phím tắt \"Dịch nhanh\" trên thanh công cụ.",
                originalText = "",
                elapsedMs = 0L,
                isError = true
            )
        }
        return executeTranslation(mode, settings)
    }

    suspend fun checkOfflineModels(): OfflineModelStatus = mlKitProvider.checkDownloadedModels()

    suspend fun downloadOfflineModels(onProgress: (String) -> Unit): Result<OfflineModelStatus> =
        mlKitProvider.ensureCoreModelsDownloaded(onProgress)

    private suspend fun executeTranslation(
        mode: TranslationMode,
        settings: AppSettings
    ): TranslationResult {
        val session = lastSession ?: return TranslationResult(
            mode = mode,
            detectedSourceLang = settings.sourceLang,
            targetLang = settings.targetLang,
            translatedText = "Không tìm thấy phiên chụp màn hình.",
            originalText = "",
            elapsedMs = 0L,
            isError = true
        )

        val startMs = SystemClock.elapsedRealtime()

        // Ở chế độ ML Kit luôn chạy OCR trước; ở chế độ Gemini vẫn dùng OCR cached nếu có
        if (mode == TranslationMode.FAST_MLKIT) {
            return runCatching {
                if (session.ocrText.isBlank() && session.bitmap != null && !session.bitmap.isRecycled) {
                    session.ocrText = mlKitProvider.extractText(session.bitmap)
                }
                if (session.ocrText.isBlank()) {
                    return TranslationResult(
                        mode = mode,
                        detectedSourceLang = settings.sourceLang,
                        targetLang = settings.targetLang,
                        translatedText = "Không phát hiện chữ rõ ràng trên màn hình. Thử chuyển sang [Sâu - Gemini AI] để đọc chữ trên ảnh/banner.",
                        originalText = "",
                        elapsedMs = SystemClock.elapsedRealtime() - startMs,
                        isError = false
                    )
                }

                val detected = mlKitProvider.detectLanguage(session.ocrText, settings.sourceLang)
                session.detectedSourceLang = detected
                val translated = mlKitProvider.translateText(
                    text = session.ocrText,
                    sourceLang = detected,
                    targetLang = settings.targetLang
                )

                TranslationResult(
                    mode = mode,
                    detectedSourceLang = detected,
                    targetLang = settings.targetLang,
                    translatedText = translated,
                    originalText = session.ocrText,
                    elapsedMs = SystemClock.elapsedRealtime() - startMs
                )
            }.getOrElse { err ->
                TranslationResult(
                    mode = mode,
                    detectedSourceLang = session.detectedSourceLang,
                    targetLang = settings.targetLang,
                    translatedText = "Lỗi dịch ML Kit: ${err.localizedMessage ?: "Không rõ nguyên nhân"}.\nHãy kiểm tra đã tải gói ngôn ngữ offline hoặc có mạng lần đầu chưa.",
                    originalText = session.ocrText,
                    elapsedMs = SystemClock.elapsedRealtime() - startMs,
                    isError = true
                )
            }
        }

        // Chế độ Dịch sâu - Gemini 2.5 Flash (multimodal: gửi ảnh chụp màn hình + OCR fallback)
        val geminiResult = geminiProvider.translateDeep(
            apiKey = settings.geminiApiKey,
            bitmap = session.bitmap,
            ocrFallbackText = session.ocrText,
            sourceLang = settings.sourceLang,
            targetLang = settings.targetLang
        )

        val elapsed = SystemClock.elapsedRealtime() - startMs
        return geminiResult.fold(
            onSuccess = { text ->
                TranslationResult(
                    mode = mode,
                    detectedSourceLang = session.detectedSourceLang.ifBlank { settings.sourceLang },
                    targetLang = settings.targetLang,
                    translatedText = text,
                    originalText = session.ocrText,
                    elapsedMs = elapsed
                )
            },
            onFailure = { err ->
                TranslationResult(
                    mode = mode,
                    detectedSourceLang = session.detectedSourceLang,
                    targetLang = settings.targetLang,
                    translatedText = err.localizedMessage ?: "Không thể gọi Gemini AI.",
                    originalText = session.ocrText,
                    elapsedMs = elapsed,
                    isError = true
                )
            }
        )
    }

    @Synchronized
    private fun replaceSession(newSession: CaptureSession) {
        val old = lastSession
        lastSession = newSession
        old?.release()
    }
}

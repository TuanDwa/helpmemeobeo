package com.quickscreentrans.app.translation

import android.graphics.Bitmap
import android.os.SystemClock
import com.quickscreentrans.app.data.AppSettings
import com.quickscreentrans.app.data.TranslationMode

/**
 * Điều phối dịch thuật In-Place (Cách A) và lưu cache phiên chụp gần nhất để chuyển đổi
 * tức thì giữa [Nhanh - ML Kit] và [Sâu - Gemini AI] ngay trên thanh Floating Pill.
 */
class TranslationEngine(
    private val mlKitProvider: MlKitTranslationProvider = MlKitTranslationProvider(),
    private val geminiProvider: GeminiTranslationProvider = GeminiTranslationProvider()
) {

    @Volatile
    private var lastSession: CaptureSession? = null

    suspend fun translateNewCapture(bitmap: Bitmap, settings: AppSettings): TranslationResult {
        val session = CaptureSession(
            bitmap = bitmap,
            sourceWidth = bitmap.width,
            sourceHeight = bitmap.height
        )
        replaceSession(session)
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
                translatedText = "Chưa có ảnh chụp màn hình nào. Hãy bấm phím tắt \"Dịch nhanh\" trên thanh điều khiển.",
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

        // Luôn trích xuất tọa độ OCR một lần cho cả 2 chế độ để vẽ khung đè chính xác
        if (session.ocrBlocks.isEmpty() && session.bitmap != null && !session.bitmap.isRecycled) {
            runCatching {
                val blocks = mlKitProvider.extractBlocks(session.bitmap)
                session.ocrBlocks = blocks
                session.ocrText = blocks.joinToString("\n") { it.text }
                if (session.ocrText.isNotBlank()) {
                    session.detectedSourceLang =
                        mlKitProvider.detectLanguage(session.ocrText, settings.sourceLang)
                }
            }
        }

        if (mode == TranslationMode.FAST_MLKIT) {
            return runCatching {
                if (session.ocrBlocks.isEmpty()) {
                    return TranslationResult(
                        mode = mode,
                        detectedSourceLang = settings.sourceLang,
                        targetLang = settings.targetLang,
                        translatedText = "Không phát hiện chữ rõ ràng. Thử bấm [Sâu AI] để dịch chữ trên ảnh/banner.",
                        originalText = "",
                        elapsedMs = SystemClock.elapsedRealtime() - startMs,
                        isError = true,
                        sourceWidth = session.sourceWidth,
                        sourceHeight = session.sourceHeight
                    )
                }

                val detected = if (session.detectedSourceLang.isBlank() || session.detectedSourceLang == "auto") {
                    mlKitProvider.detectLanguage(session.ocrText, settings.sourceLang)
                } else {
                    session.detectedSourceLang
                }
                session.detectedSourceLang = detected

                val translatedBlocks = mlKitProvider.translateBlocks(
                    blocks = session.ocrBlocks,
                    sourceLang = detected,
                    targetLang = settings.targetLang
                )
                val joined = translatedBlocks.joinToString("\n") { it.translatedText }

                TranslationResult(
                    mode = mode,
                    detectedSourceLang = detected,
                    targetLang = settings.targetLang,
                    translatedText = joined,
                    originalText = session.ocrText,
                    elapsedMs = SystemClock.elapsedRealtime() - startMs,
                    blocks = translatedBlocks,
                    sourceWidth = session.sourceWidth,
                    sourceHeight = session.sourceHeight
                )
            }.getOrElse { err ->
                TranslationResult(
                    mode = mode,
                    detectedSourceLang = session.detectedSourceLang,
                    targetLang = settings.targetLang,
                    translatedText = "Lỗi dịch ML Kit: ${err.localizedMessage ?: "Không rõ nguyên nhân"}.",
                    originalText = session.ocrText,
                    elapsedMs = SystemClock.elapsedRealtime() - startMs,
                    isError = true,
                    sourceWidth = session.sourceWidth,
                    sourceHeight = session.sourceHeight
                )
            }
        }

        // Chế độ Dịch sâu - Gemini 2.5 Flash (dịch lại đúng từng khối tọa độ OCR theo ngữ cảnh Taobao/得物)
        val geminiResult = geminiProvider.translateBlocksDeep(
            apiKey = settings.geminiApiKey,
            bitmap = session.bitmap,
            blocks = session.ocrBlocks,
            sourceLang = settings.sourceLang,
            targetLang = settings.targetLang
        )

        val elapsed = SystemClock.elapsedRealtime() - startMs
        return geminiResult.fold(
            onSuccess = { blocks ->
                val joined = blocks.joinToString("\n") { it.translatedText }
                TranslationResult(
                    mode = mode,
                    detectedSourceLang = session.detectedSourceLang.ifBlank { settings.sourceLang },
                    targetLang = settings.targetLang,
                    translatedText = joined,
                    originalText = session.ocrText,
                    elapsedMs = elapsed,
                    blocks = blocks,
                    sourceWidth = session.sourceWidth,
                    sourceHeight = session.sourceHeight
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
                    isError = true,
                    sourceWidth = session.sourceWidth,
                    sourceHeight = session.sourceHeight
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

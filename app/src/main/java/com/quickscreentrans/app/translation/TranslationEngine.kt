package com.quickscreentrans.app.translation

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.SystemClock
import com.quickscreentrans.app.data.AppSettings
import com.quickscreentrans.app.data.ChatLangPair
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

    suspend fun translateNewCapture(
        bitmap: Bitmap,
        settings: AppSettings,
        excludeTopPx: Int = 0,
        excludeRect: Rect? = null,
        forceMode: TranslationMode? = null
    ): TranslationResult {
        val session = CaptureSession(
            bitmap = bitmap,
            sourceWidth = bitmap.width,
            sourceHeight = bitmap.height
        )
        replaceSession(session)
        return executeTranslation(
            mode = forceMode ?: settings.defaultMode,
            settings = settings,
            excludeTopPx = excludeTopPx,
            excludeRect = excludeRect
        )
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
        return executeTranslation(mode = mode, settings = settings)
    }

    suspend fun checkOfflineModels(): OfflineModelStatus = mlKitProvider.checkDownloadedModels()

    suspend fun downloadOfflineModels(onProgress: (String) -> Unit): Result<OfflineModelStatus> =
        mlKitProvider.ensureCoreModelsDownloaded(onProgress)

    /**
     * Dịch tin nhắn đang gõ trong ô nhập liệu (In-Place Chat Translator) theo cặp ngôn ngữ 2 chiều.
     * Trả về Pair(ngôn ngữ đích, bản dịch).
     */
    suspend fun translateChatInput(
        text: String,
        pair: ChatLangPair,
        mode: TranslationMode,
        settings: AppSettings,
        chatContext: String = ""
    ): Result<Pair<String, String>> {
        val clean = text.trim()
        if (clean.isEmpty()) {
            return Result.failure(IllegalArgumentException("Ô nhập liệu đang trống."))
        }

        val (sourceLang, targetLang) = resolveChatDirection(clean, pair)

        return if (mode == TranslationMode.DEEP_GEMINI) {
            geminiProvider.translateChatMessage(
                apiKey = settings.geminiApiKey,
                text = clean,
                sourceLang = sourceLang,
                targetLang = targetLang,
                model = settings.geminiModel,
                chatContext = chatContext
            ).map { translated -> targetLang to translated }
        } else {
            runCatching {
                val translated = mlKitProvider.translateText(
                    text = clean,
                    sourceLang = sourceLang,
                    targetLang = targetLang
                ).trim()
                if (translated.isEmpty()) {
                    throw IllegalStateException("Không nhận được bản dịch ML Kit.")
                }
                targetLang to translated
            }
        }
    }

    private suspend fun resolveChatDirection(text: String, pair: ChatLangPair): Pair<String, String> {
        val hasCjk = text.any { ch -> ch in '\u4E00'..'\u9FFF' || ch in '\u3400'..'\u4DBF' }
        val hasViDiacritics = text.any { ch ->
            ch in "ăâđêôơưĂÂĐÊÔƠƯáàảãạấầẩẫậắằẳẵặéèẻẽẹếềểễệíìỉĩịóòỏõọốồổỗộớờởỡợúùủũụứừửữựýỳỷỹỵ"
        }

        return when (pair) {
            ChatLangPair.VI_ZH -> if (hasCjk) "zh" to "vi" else "vi" to "zh"
            ChatLangPair.ZH_EN -> if (hasCjk) "zh" to "en" else "en" to "zh"
            ChatLangPair.VI_EN -> {
                if (hasViDiacritics) {
                    "vi" to "en"
                } else {
                    val detected = mlKitProvider.detectLanguage(text, "auto")
                    if (detected == "en") "en" to "vi" else "vi" to "en"
                }
            }
        }
    }

    private suspend fun executeTranslation(
        mode: TranslationMode,
        settings: AppSettings,
        excludeTopPx: Int = 0,
        excludeRect: Rect? = null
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

        // Luôn trích xuất tọa độ OCR một lần cho cả 2 chế độ và báo lỗi rõ nếu OCR gặp sự cố
        if (session.ocrBlocks.isEmpty() && session.bitmap != null && !session.bitmap.isRecycled) {
            val ocrAttempt = runCatching {
                val blocks = mlKitProvider.extractBlocks(
                    bitmap = session.bitmap,
                    excludeTopPx = excludeTopPx,
                    excludeRect = excludeRect
                )
                session.ocrBlocks = blocks
                session.ocrText = blocks.joinToString("\n") { it.text }
                if (session.ocrText.isNotBlank()) {
                    session.detectedSourceLang =
                        mlKitProvider.detectLanguage(session.ocrText, settings.sourceLang)
                }
            }
            ocrAttempt.onFailure { err ->
                if (mode == TranslationMode.FAST_MLKIT) {
                    return TranslationResult(
                        mode = mode,
                        detectedSourceLang = settings.sourceLang,
                        targetLang = settings.targetLang,
                        translatedText = "Lỗi OCR ML Kit: ${err.localizedMessage ?: "Không thể nhận diện chữ."}",
                        originalText = "",
                        elapsedMs = SystemClock.elapsedRealtime() - startMs,
                        isError = true,
                        sourceWidth = session.sourceWidth,
                        sourceHeight = session.sourceHeight
                    )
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
                        translatedText = "Không phát hiện chữ rõ ràng trên màn hình. Thử tăng độ trễ chụp hoặc bấm [Sâu AI].",
                        originalText = "",
                        elapsedMs = SystemClock.elapsedRealtime() - startMs,
                        isError = true,
                        sourceWidth = session.sourceWidth,
                        sourceHeight = session.sourceHeight
                    )
                }

                // Nếu nguồn là "auto", chuyển "auto" xuống provider để tự nhận diện theo từng block (Trung / Anh / số)
                val sourceForBlocks = if (settings.sourceLang == "auto") {
                    "auto"
                } else {
                    session.detectedSourceLang.ifBlank { settings.sourceLang }
                }

                val translatedBlocks = mlKitProvider.translateBlocks(
                    blocks = session.ocrBlocks,
                    sourceLang = sourceForBlocks,
                    targetLang = settings.targetLang
                )
                val joined = translatedBlocks.joinToString("\n") { it.translatedText }

                TranslationResult(
                    mode = mode,
                    detectedSourceLang = session.detectedSourceLang.ifBlank { settings.sourceLang },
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

        // Chế độ Dịch sâu - Gemini AI (dịch lại đúng từng khối tọa độ OCR theo ngữ cảnh Taobao/得物)
        val geminiResult = geminiProvider.translateBlocksDeep(
            apiKey = settings.geminiApiKey,
            bitmap = session.bitmap,
            blocks = session.ocrBlocks,
            sourceLang = settings.sourceLang,
            targetLang = settings.targetLang,
            model = settings.geminiModel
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

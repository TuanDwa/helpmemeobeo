package com.quickscreentrans.app.translation

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.SystemClock
import android.util.Log
import com.quickscreentrans.app.data.AppSettings
import com.quickscreentrans.app.data.ChatLangPair
import com.quickscreentrans.app.data.CircleChatTurn
import com.quickscreentrans.app.data.TranslationMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Điều phối dịch thuật In-Place (Cách A) + chống tràn RAM (recycle Bitmap ngay sau khi OCR/nén JPEG)
 * + tự động fallback về dịch Nhanh (ML Kit offline) khi Gemini API báo lỗi 503/429 hoặc mất mạng.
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
        excludeBottomPx: Int? = null,
        filterSingleBottomKeys: Boolean = false,
        forceMode: TranslationMode? = null
    ): TranslationResult {
        val startMs = SystemClock.elapsedRealtime()
        val effectiveMode = forceMode ?: settings.defaultMode

        val session = CaptureSession(
            sourceWidth = bitmap.width,
            sourceHeight = bitmap.height
        )

        var ocrError: Throwable? = null
        try {
            // 1. Trích xuất OCR ngay trên Bitmap
            runCatching {
                val blocks = mlKitProvider.extractBlocks(
                    bitmap = bitmap,
                    excludeTopPx = excludeTopPx,
                    excludeRect = excludeRect,
                    excludeBottomPx = excludeBottomPx,
                    filterSingleBottomKeys = filterSingleBottomKeys
                )
                session.ocrBlocks = blocks
                session.ocrText = blocks.joinToString("\n") { it.text }
                if (session.ocrText.isNotBlank()) {
                    session.detectedSourceLang =
                        mlKitProvider.detectLanguage(session.ocrText, settings.sourceLang)
                }
            }.onFailure { err ->
                ocrError = err
                Log.e(TAG, "Lỗi OCR ML Kit", err)
            }

            // 2. Nén nhẹ sang JPEG Base64 (không giữ Bitmap thô >10MB trong RAM!)
            // Chỉ cần nén khi user đang ở chế độ AI hoặc có API Key để chuyển nhanh sang AI
            if (effectiveMode == TranslationMode.DEEP_GEMINI || settings.geminiApiKey.isNotBlank()) {
                withContext(Dispatchers.Default) {
                    runCatching {
                        session.compressedJpegBase64 = geminiProvider.encodeBitmapToBase64Jpeg(bitmap)
                    }.onFailure { err ->
                        Log.e(TAG, "Lỗi nén ảnh JPEG cho Gemini", err)
                    }
                }
            }
        } finally {
            // 3. Giải phóng bộ nhớ Bitmap NGAY LẬP TỨC sau khi OCR/nén xong
            runCatching {
                if (!bitmap.isRecycled) {
                    bitmap.recycle()
                }
            }
        }

        replaceSession(session)

        if (ocrError != null && effectiveMode == TranslationMode.FAST_MLKIT) {
            return TranslationResult(
                mode = effectiveMode,
                detectedSourceLang = settings.sourceLang,
                targetLang = settings.targetLang,
                translatedText = "Lỗi OCR ML Kit: ${ocrError?.localizedMessage ?: "Không thể nhận diện chữ."}",
                originalText = "",
                elapsedMs = SystemClock.elapsedRealtime() - startMs,
                isError = true,
                sourceWidth = session.sourceWidth,
                sourceHeight = session.sourceHeight
            )
        }

        return executeTranslation(mode = effectiveMode, settings = settings, startMs = startMs)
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
        return executeTranslation(mode = mode, settings = settings, startMs = SystemClock.elapsedRealtime())
    }

    suspend fun checkOfflineModels(): OfflineModelStatus = mlKitProvider.checkDownloadedModels()

    suspend fun downloadOfflineModels(onProgress: (String) -> Unit): Result<OfflineModelStatus> =
        mlKitProvider.ensureCoreModelsDownloaded(onProgress)

    fun encodeCroppedBitmapToBase64Jpeg(bitmap: Bitmap): String =
        geminiProvider.encodeCroppedBitmapToBase64Jpeg(bitmap)

    suspend fun extractTextFromCroppedBitmap(bitmap: Bitmap): Result<String> =
        runCatching { mlKitProvider.extractText(bitmap).trim() }

    suspend fun askCircleQuestion(
        croppedJpegBase64: String?,
        question: String,
        history: List<CircleChatTurn>,
        settings: AppSettings
    ): Result<String> = geminiProvider.askAboutCroppedRegion(
        apiKey = settings.geminiApiKey,
        croppedJpegBase64 = croppedJpegBase64,
        question = question,
        history = history,
        model = settings.geminiModel
    )

    /**
     * Dịch tin nhắn đang gõ trong ô nhập liệu (In-Place Chat Translator) theo cặp ngôn ngữ 2 chiều.
     * Tự động fallback về ML Kit offline nếu Gemini quá tải (503 / 429) sau 2 lần retry.
     */
    suspend fun translateChatInput(
        text: String,
        pair: ChatLangPair,
        mode: TranslationMode,
        settings: AppSettings,
        chatContext: String = ""
    ): Result<ChatTranslateResult> {
        val clean = text.trim()
        if (clean.isEmpty()) {
            return Result.failure(IllegalArgumentException("Ô nhập liệu đang trống."))
        }

        val (sourceLang, targetLang) = resolveChatDirection(clean, pair)

        if (mode == TranslationMode.DEEP_GEMINI) {
            val aiResult = geminiProvider.translateChatMessage(
                apiKey = settings.geminiApiKey,
                text = clean,
                sourceLang = sourceLang,
                targetLang = targetLang,
                model = settings.geminiModel,
                chatContext = chatContext
            )
            if (aiResult.isSuccess) {
                return aiResult.map { translated ->
                    ChatTranslateResult(
                        targetLang = targetLang,
                        translatedText = preserveQuestionMark(clean, translated, targetLang)
                    )
                }
            }

            val err = aiResult.exceptionOrNull()
            if (err is GeminiBusyException) {
                Log.w(TAG, "Gemini chat quá tải (${err.statusCode}), fallback về ML Kit Nhanh")
                return runCatching {
                    val fastTranslated = mlKitProvider.translateText(
                        text = clean,
                        sourceLang = sourceLang,
                        targetLang = targetLang
                    ).trim()
                    if (fastTranslated.isEmpty()) {
                        throw IllegalStateException("Không nhận được bản dịch ML Kit dự phòng.")
                    }
                    ChatTranslateResult(
                        targetLang = targetLang,
                        translatedText = preserveQuestionMark(clean, fastTranslated, targetLang),
                        usedFallbackFast = true
                    )
                }
            }
            return Result.failure(err ?: IllegalStateException("Lỗi dịch Gemini AI."))
        }

        return runCatching {
            val translated = mlKitProvider.translateText(
                text = clean,
                sourceLang = sourceLang,
                targetLang = targetLang
            ).trim()
            if (translated.isEmpty()) {
                throw IllegalStateException("Không nhận được bản dịch ML Kit.")
            }
            ChatTranslateResult(
                targetLang = targetLang,
                translatedText = preserveQuestionMark(clean, translated, targetLang)
            )
        }
    }

    /**
     * Hậu xử lý nhẹ đảm bảo câu hỏi trong bản gốc không bị mất dấu hỏi khi dịch.
     */
    private fun preserveQuestionMark(original: String, translated: String, targetLang: String): String {
        val out = translated.trim()
        if (out.isEmpty()) return out
        if (out.endsWith("?") || out.endsWith("？")) return out

        val lower = original.trim().lowercase()
        val hasExplicitQuestionMark = lower.endsWith("?") || lower.endsWith("？")
        val hasViQuestionPattern =
            lower.endsWith(" không") ||
                lower.endsWith(" ko") ||
                lower.endsWith(" chưa") ||
                lower.endsWith(" thế") ||
                lower.endsWith(" nhỉ") ||
                lower.endsWith(" à") ||
                lower.endsWith(" ạ?") ||
                lower.endsWith(" được không") ||
                lower.endsWith(" bao nhiêu") ||
                lower.endsWith(" mấy") ||
                lower.contains("bao nhiêu") ||
                lower.contains("được không") ||
                lower.contains("có phải") ||
                lower.contains("tại sao") ||
                lower.contains("khi nào") ||
                lower.contains("ở đâu") ||
                lower.contains("cái nào") ||
                lower.contains("size nào") ||
                lower.contains("màu nào")
        val hasZhQuestionWord = original.contains("吗") || original.contains("呢") ||
            original.contains("多少") || original.contains("怎么") || original.contains("哪")

        if (hasExplicitQuestionMark || hasViQuestionPattern || hasZhQuestionWord) {
            val stripped = out.trimEnd('.', '。', '!', '！', ' ')
            return if (targetLang == "zh") "$stripped？" else "$stripped?"
        }
        return out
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
        startMs: Long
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

        if (mode == TranslationMode.FAST_MLKIT) {
            return runFastMlKit(session, settings, startMs, usedFallbackFast = false)
        }

        // Chế độ Dịch sâu - Gemini AI (có retry 2 lần khi 503/429 & fallback ML Kit Nhanh)
        val geminiResult = geminiProvider.translateBlocksDeep(
            apiKey = settings.geminiApiKey,
            jpegBase64 = session.compressedJpegBase64,
            sourceWidth = session.sourceWidth,
            sourceHeight = session.sourceHeight,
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
                if (err is GeminiBusyException && session.ocrBlocks.isNotEmpty()) {
                    Log.w(TAG, "Gemini quá tải (${err.statusCode}), tự động fallback sang dịch Nhanh ML Kit")
                    return runFastMlKit(session, settings, startMs, usedFallbackFast = true)
                }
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

    private suspend fun runFastMlKit(
        session: CaptureSession,
        settings: AppSettings,
        startMs: Long,
        usedFallbackFast: Boolean
    ): TranslationResult {
        return runCatching {
            if (session.ocrBlocks.isEmpty()) {
                return TranslationResult(
                    mode = TranslationMode.FAST_MLKIT,
                    detectedSourceLang = settings.sourceLang,
                    targetLang = settings.targetLang,
                    translatedText = "Không phát hiện chữ rõ ràng trên màn hình. Thử tăng độ trễ chụp hoặc bấm [AI].",
                    originalText = "",
                    elapsedMs = SystemClock.elapsedRealtime() - startMs,
                    isError = true,
                    sourceWidth = session.sourceWidth,
                    sourceHeight = session.sourceHeight,
                    usedFallbackFast = usedFallbackFast
                )
            }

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
                mode = TranslationMode.FAST_MLKIT,
                detectedSourceLang = session.detectedSourceLang.ifBlank { settings.sourceLang },
                targetLang = settings.targetLang,
                translatedText = joined,
                originalText = session.ocrText,
                elapsedMs = SystemClock.elapsedRealtime() - startMs,
                blocks = translatedBlocks,
                sourceWidth = session.sourceWidth,
                sourceHeight = session.sourceHeight,
                usedFallbackFast = usedFallbackFast
            )
        }.getOrElse { err ->
            Log.e(TAG, "Lỗi dịch ML Kit", err)
            TranslationResult(
                mode = TranslationMode.FAST_MLKIT,
                detectedSourceLang = session.detectedSourceLang,
                targetLang = settings.targetLang,
                translatedText = "Lỗi dịch ML Kit: ${err.localizedMessage ?: "Không rõ nguyên nhân"}.",
                originalText = session.ocrText,
                elapsedMs = SystemClock.elapsedRealtime() - startMs,
                isError = true,
                sourceWidth = session.sourceWidth,
                sourceHeight = session.sourceHeight,
                usedFallbackFast = usedFallbackFast
            )
        }
    }

    @Synchronized
    private fun replaceSession(newSession: CaptureSession) {
        val old = lastSession
        lastSession = newSession
        old?.release()
    }

    companion object {
        private const val TAG = "TranslationEngine"
    }
}

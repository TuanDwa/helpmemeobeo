package com.quickscreentrans.app.translation

import android.graphics.Rect
import com.quickscreentrans.app.data.TranslationMode

data class OcrBlock(
    val id: Int,
    val text: String,
    val boundingBox: Rect,
    val isDarkBackground: Boolean = true
)

data class TranslatedBlock(
    val id: Int,
    val originalText: String,
    val translatedText: String,
    val boundingBox: Rect,
    val isDarkBackground: Boolean = true
)

data class TranslationResult(
    val mode: TranslationMode,
    val detectedSourceLang: String,
    val targetLang: String,
    val translatedText: String,
    val originalText: String,
    val elapsedMs: Long,
    val isError: Boolean = false,
    val blocks: List<TranslatedBlock> = emptyList(),
    val sourceWidth: Int = 0,
    val sourceHeight: Int = 0,
    val usedFallbackFast: Boolean = false
)

data class ChatTranslateResult(
    val targetLang: String,
    val translatedText: String,
    val usedFallbackFast: Boolean = false
)

/**
 * Lưu phiên chụp gọn nhẹ bằng ảnh JPEG đã nén Base64 (~120KB) thay vì giữ Bitmap thô (>10MB)
 * để tránh OutOfMemoryError khi bật chế độ cuộn/reset liên tục trên HyperOS.
 */
data class CaptureSession(
    var compressedJpegBase64: String? = null,
    val sourceWidth: Int = 0,
    val sourceHeight: Int = 0,
    var ocrText: String = "",
    var ocrBlocks: List<OcrBlock> = emptyList(),
    var detectedSourceLang: String = "auto"
) {
    fun release() {
        compressedJpegBase64 = null
    }
}

data class OfflineModelStatus(
    val hasChinese: Boolean = false,
    val hasEnglish: Boolean = false,
    val hasVietnamese: Boolean = false
) {
    val allReady: Boolean
        get() = hasChinese && hasEnglish && hasVietnamese
}

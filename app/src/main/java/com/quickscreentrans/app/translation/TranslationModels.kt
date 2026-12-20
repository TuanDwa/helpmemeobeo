package com.quickscreentrans.app.translation

import android.graphics.Bitmap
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
    val sourceHeight: Int = 0
)

data class CaptureSession(
    val bitmap: Bitmap?,
    val sourceWidth: Int = 0,
    val sourceHeight: Int = 0,
    var ocrText: String = "",
    var ocrBlocks: List<OcrBlock> = emptyList(),
    var detectedSourceLang: String = "auto"
) {
    fun release() {
        if (bitmap != null && !bitmap.isRecycled) {
            bitmap.recycle()
        }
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

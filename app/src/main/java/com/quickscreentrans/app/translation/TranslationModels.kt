package com.quickscreentrans.app.translation

import android.graphics.Bitmap
import com.quickscreentrans.app.data.TranslationMode

data class TranslationResult(
    val mode: TranslationMode,
    val detectedSourceLang: String,
    val targetLang: String,
    val translatedText: String,
    val originalText: String,
    val elapsedMs: Long,
    val isError: Boolean = false
)

data class CaptureSession(
    val bitmap: Bitmap?,
    var ocrText: String = "",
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

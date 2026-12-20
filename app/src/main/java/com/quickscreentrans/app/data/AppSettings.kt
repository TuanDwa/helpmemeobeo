package com.quickscreentrans.app.data

enum class TranslationMode(val label: String) {
    FAST_MLKIT("Nhanh - ML Kit"),
    DEEP_GEMINI("Sâu - Gemini AI")
}

data class LanguageOption(
    val code: String,
    val label: String
)

object SupportedLanguages {
    val sourceOptions = listOf(
        LanguageOption("auto", "Tự động (Trung / Anh)"),
        LanguageOption("zh", "Tiếng Trung"),
        LanguageOption("en", "Tiếng Anh"),
        LanguageOption("ja", "Tiếng Nhật"),
        LanguageOption("ko", "Tiếng Hàn")
    )

    val targetOptions = listOf(
        LanguageOption("vi", "Tiếng Việt"),
        LanguageOption("en", "Tiếng Anh"),
        LanguageOption("zh", "Tiếng Trung")
    )

    fun displayName(code: String): String = when (code) {
        "zh", "zh-Hans", "zh-Hant" -> "Trung"
        "en" -> "Anh"
        "vi" -> "Việt"
        "ja" -> "Nhật"
        "ko" -> "Hàn"
        "auto" -> "Tự động"
        else -> code.uppercase()
    }
}

data class AppSettings(
    val geminiApiKey: String = "",
    val sourceLang: String = "auto",
    val targetLang: String = "vi",
    val defaultMode: TranslationMode = TranslationMode.FAST_MLKIT,
    val captureDelayMs: Long = 1000L
)

package com.quickscreentrans.app.data

enum class TranslationMode(val label: String) {
    FAST_MLKIT("Nhanh - ML Kit"),
    DEEP_GEMINI("Sâu - Gemini AI")
}

enum class ChatLangPair(
    val shortLabel: String,
    val langA: String,
    val langB: String
) {
    VI_ZH("VN⇄ZH", "vi", "zh"),
    VI_EN("VN⇄EN", "vi", "en"),
    ZH_EN("ZH⇄EN", "zh", "en");

    fun next(): ChatLangPair {
        val all = entries
        return all[(ordinal + 1) % all.size]
    }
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

const val DEFAULT_GEMINI_MODEL = "gemini-3.5-flash-lite"

data class AppSettings(
    val geminiApiKey: String = "",
    val geminiModel: String = DEFAULT_GEMINI_MODEL,
    val sourceLang: String = "auto",
    val targetLang: String = "vi",
    val defaultMode: TranslationMode = TranslationMode.FAST_MLKIT,
    val captureDelayMs: Long = 1000L,
    val chatTranslatorEnabled: Boolean = false,
    val chatContextEnabled: Boolean = true,
    val chatLangPair: ChatLangPair = ChatLangPair.VI_ZH,
    val liquidGlassEnabled: Boolean = true
)

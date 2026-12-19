package com.quickscreentrans.app.translation

import android.graphics.Bitmap
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.languageid.LanguageIdentificationOptions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext

/**
 * Xử lý OCR ngoại tuyến (Trung Giản/Phồn thể + Latin/Anh) và dịch nhanh bằng ML Kit Translate.
 */
class MlKitTranslationProvider {

    private val recognizer by lazy {
        TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
    }

    private val languageIdentifier by lazy {
        LanguageIdentification.getClient(
            LanguageIdentificationOptions.Builder()
                .setConfidenceThreshold(0.35f)
                .build()
        )
    }

    private val modelManager by lazy { RemoteModelManager.getInstance() }

    suspend fun extractText(bitmap: Bitmap): String = withContext(Dispatchers.Default) {
        val image = InputImage.fromBitmap(bitmap, 0)
        val result = recognizer.process(image).await()
        // Giữ nguyên thứ tự các block chữ để dễ đọc trên màn hình mua sắm / chat
        result.textBlocks
            .map { it.text.trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
    }

    suspend fun detectLanguage(text: String, preferredSource: String): String {
        if (preferredSource != "auto") {
            return normalizeToMlKitCode(preferredSource)
        }
        val clean = text.trim()
        if (clean.isEmpty()) return TranslateLanguage.CHINESE

        // Ưu tiên kiểm tra ký tự CJK để không nhận nhầm nhãn ngắn trên Taobao / 得物
        val cjkCount = clean.count { ch ->
            ch in '\u4E00'..'\u9FFF' || ch in '\u3400'..'\u4DBF'
        }
        if (cjkCount >= 2 || (cjkCount >= 1 && clean.length <= 8)) {
            return TranslateLanguage.CHINESE
        }

        val identified = runCatching {
            languageIdentifier.identifyLanguage(clean.take(400)).await()
        }.getOrDefault("und")

        return when {
            identified.startsWith("zh") -> TranslateLanguage.CHINESE
            identified == "en" -> TranslateLanguage.ENGLISH
            identified == "ja" -> TranslateLanguage.JAPANESE
            identified == "ko" -> TranslateLanguage.KOREAN
            identified == "vi" -> TranslateLanguage.VIETNAMESE
            cjkCount > 0 -> TranslateLanguage.CHINESE
            else -> TranslateLanguage.ENGLISH
        }
    }

    suspend fun translateText(
        text: String,
        sourceLang: String,
        targetLang: String
    ): String = withContext(Dispatchers.IO) {
        val mlSource = normalizeToMlKitCode(sourceLang)
        val mlTarget = normalizeToMlKitCode(targetLang)

        if (text.isBlank()) return@withContext ""
        if (mlSource == mlTarget) return@withContext text

        val options = TranslatorOptions.Builder()
            .setSourceLanguage(mlSource)
            .setTargetLanguage(mlTarget)
            .build()

        val translator = Translation.getClient(options)
        try {
            val conditions = DownloadConditions.Builder().build()
            translator.downloadModelIfNeeded(conditions).await()
            translator.translate(text).await()
        } finally {
            translator.close()
        }
    }

    suspend fun checkDownloadedModels(): OfflineModelStatus = withContext(Dispatchers.IO) {
        val downloaded = runCatching {
            modelManager.getDownloadedModels(TranslateRemoteModel::class.java).await()
        }.getOrDefault(emptySet())
        val codes = downloaded.map { it.language }.toSet()
        OfflineModelStatus(
            hasChinese = codes.contains(TranslateLanguage.CHINESE),
            hasEnglish = codes.contains(TranslateLanguage.ENGLISH),
            hasVietnamese = codes.contains(TranslateLanguage.VIETNAMESE)
        )
    }

    suspend fun ensureCoreModelsDownloaded(onProgress: (String) -> Unit): Result<OfflineModelStatus> =
        withContext(Dispatchers.IO) {
            runCatching {
                val conditions = DownloadConditions.Builder().build()
                val targets = listOf(
                    TranslateLanguage.CHINESE to "Tiếng Trung",
                    TranslateLanguage.ENGLISH to "Tiếng Anh",
                    TranslateLanguage.VIETNAMESE to "Tiếng Việt"
                )
                for ((code, name) in targets) {
                    onProgress("Đang tải gói $name...")
                    val model = TranslateRemoteModel.Builder(code).build()
                    modelManager.download(model, conditions).await()
                }
                checkDownloadedModels()
            }
        }

    fun close() {
        recognizer.close()
        languageIdentifier.close()
    }

    private fun normalizeToMlKitCode(code: String): String = when (code.lowercase()) {
        "zh", "zh-hans", "zh-hant", "zh-cn", "zh-tw" -> TranslateLanguage.CHINESE
        "en" -> TranslateLanguage.ENGLISH
        "ja" -> TranslateLanguage.JAPANESE
        "ko" -> TranslateLanguage.KOREAN
        "vi" -> TranslateLanguage.VIETNAMESE
        else -> TranslateLanguage.ENGLISH
    }
}

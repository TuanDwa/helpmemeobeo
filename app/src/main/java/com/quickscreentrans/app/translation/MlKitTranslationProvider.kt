package com.quickscreentrans.app.translation

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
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
 * Xử lý OCR ngoại tuyến (Trung Giản/Phồn thể + Latin/Anh) kèm tọa độ boundingBox
 * và dịch nhanh từng khối bằng ML Kit Translate.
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

    suspend fun extractBlocks(bitmap: Bitmap): List<OcrBlock> = withContext(Dispatchers.Default) {
        if (bitmap.isRecycled) return@withContext emptyList()
        val image = InputImage.fromBitmap(bitmap, 0)
        val result = recognizer.process(image).await()

        val extracted = mutableListOf<OcrBlock>()
        var nextId = 0
        val tallThreshold = (bitmap.height * 0.25f).toInt()

        for (block in result.textBlocks) {
            val blockBox = block.boundingBox ?: continue
            val blockText = block.text.trim()
            if (blockText.isEmpty()) continue

            if (block.lines.size > 4 && blockBox.height() > tallThreshold) {
                for (line in block.lines) {
                    val lineBox = line.boundingBox ?: continue
                    val lineText = line.text.trim()
                    if (lineText.isEmpty()) continue
                    extracted.add(
                        OcrBlock(
                            id = nextId++,
                            text = lineText,
                            boundingBox = Rect(lineBox),
                            isDarkBackground = sampleIsDarkBackground(bitmap, lineBox)
                        )
                    )
                }
            } else {
                extracted.add(
                    OcrBlock(
                        id = nextId++,
                        text = blockText,
                        boundingBox = Rect(blockBox),
                        isDarkBackground = sampleIsDarkBackground(bitmap, blockBox)
                    )
                )
            }
        }
        extracted
    }

    suspend fun extractText(bitmap: Bitmap): String {
        return extractBlocks(bitmap).joinToString("\n") { it.text }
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

    suspend fun translateBlocks(
        blocks: List<OcrBlock>,
        sourceLang: String,
        targetLang: String
    ): List<TranslatedBlock> = withContext(Dispatchers.IO) {
        if (blocks.isEmpty()) return@withContext emptyList()
        val mlSource = normalizeToMlKitCode(sourceLang)
        val mlTarget = normalizeToMlKitCode(targetLang)

        if (mlSource == mlTarget) {
            return@withContext blocks.map { b ->
                TranslatedBlock(
                    id = b.id,
                    originalText = b.text,
                    translatedText = b.text,
                    boundingBox = Rect(b.boundingBox),
                    isDarkBackground = b.isDarkBackground
                )
            }
        }

        val options = TranslatorOptions.Builder()
            .setSourceLanguage(mlSource)
            .setTargetLanguage(mlTarget)
            .build()

        val translator = Translation.getClient(options)
        try {
            val conditions = DownloadConditions.Builder().build()
            translator.downloadModelIfNeeded(conditions).await()
            blocks.map { block ->
                val translated = runCatching {
                    translator.translate(block.text).await().trim()
                }.getOrDefault(block.text)
                TranslatedBlock(
                    id = block.id,
                    originalText = block.text,
                    translatedText = translated.ifBlank { block.text },
                    boundingBox = Rect(block.boundingBox),
                    isDarkBackground = block.isDarkBackground
                )
            }
        } finally {
            translator.close()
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

    /**
     * Lấy mẫu độ sáng trung bình xung quanh khung chữ gốc để chọn hộp nền trắng/đen dễ đọc nhất.
     */
    private fun sampleIsDarkBackground(bitmap: Bitmap, box: Rect): Boolean {
        return try {
            val maxX = bitmap.width - 1
            val maxY = bitmap.height - 1
            if (maxX <= 0 || maxY <= 0) return true

            val pad = 4
            val left = (box.left - pad).coerceIn(0, maxX)
            val right = (box.right + pad).coerceIn(0, maxX)
            val top = (box.top - pad).coerceIn(0, maxY)
            val bottom = (box.bottom + pad).coerceIn(0, maxY)
            val midX = ((left + right) / 2).coerceIn(0, maxX)
            val midY = ((top + bottom) / 2).coerceIn(0, maxY)

            val coords = listOf(
                left to top,
                midX to top,
                right to top,
                left to bottom,
                midX to bottom,
                right to bottom,
                left to midY,
                right to midY
            )

            var lumaSum = 0.0
            for ((x, y) in coords) {
                val pixel = bitmap.getPixel(x, y)
                val r = Color.red(pixel)
                val g = Color.green(pixel)
                val b = Color.blue(pixel)
                lumaSum += (0.299 * r) + (0.587 * g) + (0.114 * b)
            }
            val avgLuma = lumaSum / coords.size
            avgLuma < 145.0
        } catch (_: Throwable) {
            true
        }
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

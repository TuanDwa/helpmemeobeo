package com.quickscreentrans.app.translation

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.util.LruCache
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.languageid.LanguageIdentificationOptions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.min

/**
 * Xử lý OCR ngoại tuyến (Trung Giản/Phồn thể + Latin/Anh), loại trừ Status Bar & Floating Pill,
 * gom nhóm các dòng gần nhau cùng cột, tái sử dụng Translator và LRU Cache trong RAM để cuộn mượt.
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
    private val translationCache = LruCache<String, String>(500)
    private val translatorMutex = Mutex()
    private val translators = mutableMapOf<String, Translator>()
    private val readyModelPairs = mutableSetOf<String>()

    suspend fun extractBlocks(
        bitmap: Bitmap,
        excludeTopPx: Int = 0,
        excludeRect: Rect? = null
    ): List<OcrBlock> = withContext(Dispatchers.Default) {
        if (bitmap.isRecycled) return@withContext emptyList()
        val image = InputImage.fromBitmap(bitmap, 0)
        val result = recognizer.process(image).await()

        val rawBlocks = mutableListOf<OcrBlock>()
        var tempId = 0
        val tallThreshold = (bitmap.height * 0.25f).toInt()

        for (block in result.textBlocks) {
            val blockBox = block.boundingBox ?: continue
            val blockText = block.text.trim()
            if (!isMeaningfulText(blockText)) continue

            if (block.lines.size > 4 && blockBox.height() > tallThreshold) {
                for (line in block.lines) {
                    val lineBox = line.boundingBox ?: continue
                    val lineText = line.text.trim()
                    if (!isMeaningfulText(lineText)) continue
                    if (shouldExcludeBox(lineBox, excludeTopPx, excludeRect)) continue
                    rawBlocks.add(
                        OcrBlock(
                            id = tempId++,
                            text = lineText,
                            boundingBox = Rect(lineBox),
                            isDarkBackground = sampleIsDarkBackground(bitmap, lineBox)
                        )
                    )
                }
            } else {
                if (shouldExcludeBox(blockBox, excludeTopPx, excludeRect)) continue
                rawBlocks.add(
                    OcrBlock(
                        id = tempId++,
                        text = blockText,
                        boundingBox = Rect(blockBox),
                        isDarkBackground = sampleIsDarkBackground(bitmap, blockBox)
                    )
                )
            }
        }

        val merged = mergeNearbyBlocks(rawBlocks, bitmap.height)
        val capped = if (merged.size > MAX_OVERLAY_BLOCKS) {
            merged
                .sortedByDescending { b ->
                    val cjkBonus = if (containsCjk(b.text)) 1_000_000L else 0L
                    cjkBonus + (b.boundingBox.width().toLong() * b.boundingBox.height().toLong())
                }
                .take(MAX_OVERLAY_BLOCKS)
        } else {
            merged
        }

        // Sắp xếp lại theo thứ tự đọc từ trên xuống dưới, trái sang phải
        capped
            .sortedWith(compareBy<OcrBlock> { it.boundingBox.top / 24 }.thenBy { it.boundingBox.left })
            .mapIndexed { index, block -> block.copy(id = index) }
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

        val cjkCount = clean.count { ch -> isCjkChar(ch) }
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
        val mlTarget = normalizeToMlKitCode(targetLang)
        val autoMode = sourceLang == "auto"

        blocks.map { block ->
            val blockSource = if (autoMode) {
                resolveBlockSourceLanguage(block.text)
            } else {
                normalizeToMlKitCode(sourceLang)
            }

            if (blockSource == null || blockSource == mlTarget) {
                return@map TranslatedBlock(
                    id = block.id,
                    originalText = block.text,
                    translatedText = block.text,
                    boundingBox = Rect(block.boundingBox),
                    isDarkBackground = block.isDarkBackground
                )
            }

            val cacheKey = "$blockSource:$mlTarget:${block.text}"
            val cached = translationCache.get(cacheKey)
            val translated = if (cached != null) {
                cached
            } else {
                val value = runCatching {
                    val translator = getOrCreateTranslator(blockSource, mlTarget)
                    translator.translate(block.text).await().trim()
                }.getOrDefault(block.text).ifBlank { block.text }

                if (value.isNotBlank() && value != block.text) {
                    translationCache.put(cacheKey, value)
                }
                value
            }

            TranslatedBlock(
                id = block.id,
                originalText = block.text,
                translatedText = translated,
                boundingBox = Rect(block.boundingBox),
                isDarkBackground = block.isDarkBackground
            )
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

        val cacheKey = "$mlSource:$mlTarget:$text"
        translationCache.get(cacheKey)?.let { return@withContext it }

        val translator = getOrCreateTranslator(mlSource, mlTarget)
        val result = translator.translate(text).await()
        if (result.isNotBlank()) {
            translationCache.put(cacheKey, result)
        }
        result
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
        synchronized(translators) {
            translators.values.forEach { it.close() }
            translators.clear()
            readyModelPairs.clear()
        }
    }

    private suspend fun getOrCreateTranslator(sourceCode: String, targetCode: String): Translator {
        val key = "$sourceCode->$targetCode"
        return translatorMutex.withLock {
            val translator = translators.getOrPut(key) {
                val options = TranslatorOptions.Builder()
                    .setSourceLanguage(sourceCode)
                    .setTargetLanguage(targetCode)
                    .build()
                Translation.getClient(options)
            }
            if (!readyModelPairs.contains(key)) {
                val conditions = DownloadConditions.Builder().build()
                translator.downloadModelIfNeeded(conditions).await()
                readyModelPairs.add(key)
            }
            translator
        }
    }

    private fun shouldExcludeBox(box: Rect, excludeTopPx: Int, excludeRect: Rect?): Boolean {
        if (excludeTopPx > 0 && box.bottom <= excludeTopPx) return true
        if (excludeTopPx > 0 && box.centerY() < excludeTopPx * 0.85f) return true
        if (excludeRect != null && !excludeRect.isEmpty) {
            val intersection = Rect()
            if (intersection.setIntersect(box, excludeRect)) {
                val boxArea = max(1, box.width() * box.height())
                val interArea = intersection.width() * intersection.height()
                if (interArea.toFloat() / boxArea.toFloat() >= 0.35f) {
                    return true
                }
            }
        }
        return false
    }

    /**
     * Gom nhóm các dòng chữ nằm sát nhau trong cùng một cột và cùng kiểu nền sáng/tối
     * để hạn chế khung rời rạc trên giao diện Taobao / 得物.
     */
    private fun mergeNearbyBlocks(blocks: List<OcrBlock>, bitmapHeight: Int): List<OcrBlock> {
        if (blocks.size <= 1) return blocks
        val sorted = blocks.sortedWith(
            compareBy<OcrBlock> { it.boundingBox.top }.thenBy { it.boundingBox.left }
        )
        val maxMergedHeight = (bitmapHeight * 0.24f).toInt().coerceAtLeast(120)
        val result = mutableListOf<OcrBlock>()

        for (candidate in sorted) {
            var mergedIntoExisting = false
            for (i in result.indices) {
                val existing = result[i]
                if (existing.isDarkBackground != candidate.isDarkBackground) continue

                val a = existing.boundingBox
                val b = candidate.boundingBox
                val overlapW = min(a.right, b.right) - max(a.left, b.left)
                val minW = max(1, min(a.width(), b.width()))
                val overlapRatio = overlapW.toFloat() / minW.toFloat()
                if (overlapRatio < 0.50f) continue

                val verticalGap = max(0, b.top - a.bottom)
                val refLineH = max(12, min(a.height(), b.height()))
                val maxGap = min((refLineH * 0.9f).toInt(), 44)
                val alreadyTouching = b.top <= a.bottom + maxGap && b.bottom >= a.top - maxGap
                if (!alreadyTouching || verticalGap > maxGap) continue

                val union = Rect(
                    min(a.left, b.left),
                    min(a.top, b.top),
                    max(a.right, b.right),
                    max(a.bottom, b.bottom)
                )
                if (union.height() > maxMergedHeight) continue

                result[i] = existing.copy(
                    text = "${existing.text}\n${candidate.text}",
                    boundingBox = union
                )
                mergedIntoExisting = true
                break
            }

            if (!mergedIntoExisting) {
                result.add(candidate)
            }
        }
        return result
    }

    private fun resolveBlockSourceLanguage(text: String): String? {
        if (containsCjk(text)) return TranslateLanguage.CHINESE
        if (text.any { it in 'a'..'z' || it in 'A'..'Z' }) return TranslateLanguage.ENGLISH
        // Giá tiền thuần túy (¥129.00), số lượng (99+), ký hiệu -> giữ nguyên không cần gọi dịch
        return null
    }

    private fun isMeaningfulText(text: String): Boolean {
        if (text.isBlank()) return false
        return text.any { ch ->
            isCjkChar(ch) || ch.isLetterOrDigit() || ch == '¥' || ch == '￥'
        }
    }

    private fun containsCjk(text: String): Boolean = text.any { isCjkChar(it) }

    private fun isCjkChar(ch: Char): Boolean =
        ch in '\u4E00'..'\u9FFF' || ch in '\u3400'..'\u4DBF'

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

    companion object {
        private const val MAX_OVERLAY_BLOCKS = 40
    }
}

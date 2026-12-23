package com.quickscreentrans.app.translation

import android.graphics.Bitmap
import android.graphics.Rect
import android.util.Base64
import android.util.Log
import com.quickscreentrans.app.data.CircleChatTurn
import com.quickscreentrans.app.data.DEFAULT_GEMINI_MODEL
import com.quickscreentrans.app.data.SupportedLanguages
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Ngoại lệ đánh dấu Gemini API đang quá tải / giới hạn tạm thời (503, 429 hoặc lỗi mạng)
 * để TranslationEngine tự động chuyển về chế độ dịch Nhanh (ML Kit offline).
 */
class GeminiBusyException(
    val statusCode: Int,
    message: String
) : IllegalStateException(message)

/**
 * Dịch sâu bằng Gemini API (mặc định gemini-3.5-flash-lite, có thể đổi model ngay trong Cài đặt).
 * Hỗ trợ tự động retry tối đa 2 lần (mỗi lần cách nhau 1.5s) khi gặp lỗi 503 / 429.
 */
class GeminiTranslationProvider {

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(35, TimeUnit.SECONDS)
        .writeTimeout(25, TimeUnit.SECONDS)
        .build()

    private fun buildEndpointUrl(model: String, apiKey: String): String {
        val cleanModel = model.trim().removePrefix("models/").trim().ifEmpty { DEFAULT_GEMINI_MODEL }
        return "https://generativelanguage.googleapis.com/v1beta/models/$cleanModel:generateContent?key=$apiKey"
    }

    fun encodeBitmapToBase64Jpeg(bitmap: Bitmap): String {
        if (bitmap.isRecycled) return ""
        val scaled = scaleBitmapIfNeeded(bitmap, maxDim = 1280)
        val out = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, 78, out)
        if (scaled !== bitmap) {
            scaled.recycle()
        }
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    fun encodeCroppedBitmapToBase64Jpeg(bitmap: Bitmap): String {
        if (bitmap.isRecycled) return ""
        val scaled = scaleBitmapIfNeeded(bitmap, maxDim = 1024)
        val out = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, 80, out)
        val bytes = out.toByteArray()
        val w = scaled.width
        val h = scaled.height
        if (scaled !== bitmap) {
            scaled.recycle()
        }
        val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
        Log.i(TAG, "encodeCroppedBitmapToBase64Jpeg: ${w}x${h}, bytes=${bytes.size}, b64Len=${b64.length}")
        return b64
    }

    /**
     * Hỏi đáp đa lượt bền vững (Persistent Multi-turn Chat) với Gemini Vision cho tính năng Khoanh AI.
     * Tái sử dụng executeWithRetry (retry tối đa 2 lần cách 1.5s khi gặp 503/429).
     */
    suspend fun askAboutCroppedRegion(
        apiKey: String,
        croppedJpegBase64: String?,
        question: String,
        history: List<CircleChatTurn>,
        model: String = DEFAULT_GEMINI_MODEL
    ): Result<String> = withContext(Dispatchers.IO) {
        val trimmedKey = apiKey.trim()
        if (trimmedKey.isEmpty()) {
            return@withContext Result.failure(
                IllegalStateException("Chưa nhập Gemini API Key. Hãy mở app QuickScreenTrans để nhập và lưu key.")
            )
        }

        val cleanQuestion = question.trim()
        if (cleanQuestion.isEmpty()) {
            return@withContext Result.failure(IllegalArgumentException("Hãy nhập câu hỏi hoặc chọn gợi ý."))
        }

        val systemInstruction = JSONObject().put(
            "parts",
            JSONArray().put(
                JSONObject().put(
                    "text",
                    "Bạn là trợ lý Khoanh AI thông minh trên điện thoại Xiaomi HyperOS. Hãy trả lời bằng tiếng Việt súc tích, rõ ràng, đúng trọng tâm và nối tiếp liền mạch ngữ cảnh của cuộc trò chuyện trước đó. Nếu ảnh có chữ Trung/Anh hoặc sản phẩm (Taobao, Dewu, 1688, tài liệu học tập...), hãy giải thích chính xác, dễ hiểu."
                )
            )
        )

        val contents = JSONArray()
        for (turn in history.takeLast(20)) {
            val role = if (turn.role == "model") "model" else "user"
            val textVal = if (turn.hasImage && role == "user") {
                "[Ảnh đã gửi trước đó] ${turn.text}"
            } else {
                turn.text
            }
            contents.put(
                JSONObject()
                    .put("role", role)
                    .put("parts", JSONArray().put(JSONObject().put("text", textVal)))
            )
        }

        val currentParts = JSONArray()
        if (!croppedJpegBase64.isNullOrBlank()) {
            currentParts.put(
                JSONObject().put(
                    "inline_data",
                    JSONObject()
                        .put("mime_type", "image/jpeg")
                        .put("data", croppedJpegBase64)
                )
            )
        }
        currentParts.put(JSONObject().put("text", cleanQuestion))
        contents.put(
            JSONObject()
                .put("role", "user")
                .put("parts", currentParts)
        )

        runCatching {
            val payload = JSONObject()
                .put("systemInstruction", systemInstruction)
                .put("contents", contents)
                .put(
                    "generationConfig",
                    JSONObject()
                        .put("temperature", 0.35)
                        .put("maxOutputTokens", 1400)
                )

            val request = Request.Builder()
                .url(buildEndpointUrl(model, trimmedKey))
                .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()

            Log.i(
                TAG,
                "askAboutCroppedRegion: model=$model, hasImage=${!croppedJpegBase64.isNullOrBlank()}, b64Len=${croppedJpegBase64?.length ?: 0}, historySize=${history.size}"
            )
            val body = executeWithRetry(request)
            Log.i(TAG, "askAboutCroppedRegion HTTP success, responseLen=${body.length}")
            parseGeminiText(body).trim()
        }
    }

    suspend fun translateBlocksDeep(
        apiKey: String,
        jpegBase64: String?,
        sourceWidth: Int,
        sourceHeight: Int,
        blocks: List<OcrBlock>,
        sourceLang: String,
        targetLang: String,
        model: String = DEFAULT_GEMINI_MODEL
    ): Result<List<TranslatedBlock>> = withContext(Dispatchers.IO) {
        val trimmedKey = apiKey.trim()
        if (trimmedKey.isEmpty()) {
            return@withContext Result.failure(
                IllegalStateException("Chưa nhập Gemini API Key. Hãy mở app QuickScreenTrans để nhập và lưu key.")
            )
        }

        if (blocks.isEmpty()) {
            val fallback = translateDeep(
                apiKey = trimmedKey,
                jpegBase64 = jpegBase64,
                ocrFallbackText = "",
                sourceLang = sourceLang,
                targetLang = targetLang,
                model = model
            )
            return@withContext fallback.map { text ->
                val w = if (sourceWidth > 0) sourceWidth else 1080
                val h = if (sourceHeight > 0) sourceHeight else 2400
                listOf(
                    TranslatedBlock(
                        id = 0,
                        originalText = "",
                        translatedText = text,
                        boundingBox = Rect(
                            (w * 0.08f).roundToInt(),
                            (h * 0.25f).roundToInt(),
                            (w * 0.92f).roundToInt(),
                            (h * 0.72f).roundToInt()
                        ),
                        isDarkBackground = true
                    )
                )
            }
        }

        val targetName = SupportedLanguages.displayName(targetLang)
        val sourceHint = if (sourceLang == "auto") {
            "tự nhận diện ngôn ngữ gốc (ưu tiên tiếng Trung Giản/Phồn thể và tiếng Anh)"
        } else {
            "từ tiếng ${SupportedLanguages.displayName(sourceLang)}"
        }

        val blockLines = blocks.joinToString("\n") { b ->
            val singleLine = b.text.replace("\n", " ").take(260)
            "[${b.id}] $singleLine"
        }

        val prompt = """
            Bạn là chuyên gia dịch màn hình điện thoại sang tiếng $targetName ($sourceHint).
            Dựa vào ảnh chụp màn hình và danh sách khối chữ OCR đánh số bên dưới, hãy dịch từng khối ngắn gọn, tự nhiên, đúng ngữ cảnh giao tiếp thực tế và mua sắm Trung Quốc (Taobao, Tmall, 得物 Dewu, Pinduoduo, 1688, WeChat: giá tệ, voucher, size, màu, phí ship, nút bấm).
            Dịch thật ngắn gọn, súc tích để vừa khít khung chữ gốc, không dùng dấu '/' nối các mục khác nhau.
            Trả về DUY NHẤT JSON đúng cấu trúc sau (giữ nguyên id, không thêm markdown):
            {"items":[{"id":0,"t":"bản dịch ngắn gọn"}]}

            Danh sách khối chữ:
            $blockLines
        """.trimIndent()

        runCatching {
            val parts = JSONArray()
            parts.put(JSONObject().put("text", prompt))

            if (!jpegBase64.isNullOrBlank()) {
                parts.put(
                    JSONObject().put(
                        "inline_data",
                        JSONObject()
                            .put("mime_type", "image/jpeg")
                            .put("data", jpegBase64)
                    )
                )
            }

            val payload = JSONObject()
                .put("contents", JSONArray().put(JSONObject().put("parts", parts)))
                .put(
                    "generationConfig",
                    JSONObject()
                        .put("temperature", 0.2)
                        .put("maxOutputTokens", 1800)
                        .put("responseMimeType", "application/json")
                )

            val request = Request.Builder()
                .url(buildEndpointUrl(model, trimmedKey))
                .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()

            val body = executeWithRetry(request)
            val rawText = parseGeminiText(body)
            val mapped = parseJsonTranslations(rawText)
            blocks.map { block ->
                val translated = mapped[block.id]?.trim().orEmpty()
                TranslatedBlock(
                    id = block.id,
                    originalText = block.text,
                    translatedText = if (translated.isNotEmpty()) translated else block.text,
                    boundingBox = Rect(block.boundingBox),
                    isDarkBackground = block.isDarkBackground
                )
            }
        }
    }

    suspend fun translateDeep(
        apiKey: String,
        jpegBase64: String?,
        ocrFallbackText: String,
        sourceLang: String,
        targetLang: String,
        model: String = DEFAULT_GEMINI_MODEL
    ): Result<String> = withContext(Dispatchers.IO) {
        val trimmedKey = apiKey.trim()
        if (trimmedKey.isEmpty()) {
            return@withContext Result.failure(
                IllegalStateException("Chưa nhập Gemini API Key. Hãy mở ứng dụng QuickScreenTrans để nhập và lưu key.")
            )
        }

        val targetName = SupportedLanguages.displayName(targetLang)
        val sourceHint = if (sourceLang == "auto") {
            "tự nhận diện ngôn ngữ gốc (ưu tiên tiếng Trung Giản/Phồn thể và tiếng Anh)"
        } else {
            "từ tiếng ${SupportedLanguages.displayName(sourceLang)}"
        }

        val systemPrompt = buildPrompt(sourceHint, targetName)

        runCatching {
            val parts = JSONArray()
            parts.put(JSONObject().put("text", systemPrompt))

            if (!jpegBase64.isNullOrBlank()) {
                parts.put(
                    JSONObject().put(
                        "inline_data",
                        JSONObject()
                            .put("mime_type", "image/jpeg")
                            .put("data", jpegBase64)
                    )
                )
                if (ocrFallbackText.isNotBlank()) {
                    parts.put(
                        JSONObject().put(
                            "text",
                            "Văn bản OCR tham khảo:\n${ocrFallbackText.take(2500)}"
                        )
                    )
                }
            } else if (ocrFallbackText.isNotBlank()) {
                parts.put(JSONObject().put("text", "Văn bản cần dịch:\n$ocrFallbackText"))
            } else {
                throw IllegalStateException("Không tìm thấy ảnh chụp màn hình hoặc văn bản để dịch.")
            }

            val payload = JSONObject().put(
                "contents",
                JSONArray().put(JSONObject().put("parts", parts))
            ).put(
                "generationConfig",
                JSONObject()
                    .put("temperature", 0.2)
                    .put("maxOutputTokens", 1200)
            )

            val request = Request.Builder()
                .url(buildEndpointUrl(model, trimmedKey))
                .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()

            val body = executeWithRetry(request)
            parseGeminiText(body)
        }
    }

    suspend fun translateChatMessage(
        apiKey: String,
        text: String,
        sourceLang: String,
        targetLang: String,
        model: String = DEFAULT_GEMINI_MODEL,
        chatContext: String = ""
    ): Result<String> = withContext(Dispatchers.IO) {
        val trimmedKey = apiKey.trim()
        if (trimmedKey.isEmpty()) {
            return@withContext Result.failure(
                IllegalStateException("Chưa nhập Gemini API Key. Hãy mở app để lưu key hoặc chuyển sang [Nhanh].")
            )
        }

        val srcName = SupportedLanguages.displayName(sourceLang)
        val dstName = if (targetLang == "zh") {
            "Tiếng Trung giản thể"
        } else {
            "Tiếng ${SupportedLanguages.displayName(targetLang)}"
        }

        val questionRule = "Giữ nguyên tuyệt đối ngữ khí và loại câu của bản gốc: nếu câu gốc là câu hỏi (có từ để hỏi như 'không', 'chưa', 'mấy', 'sao', 'nào', 'bao nhiêu', 'được không', hoặc dấu '?') thì BẮT BUỘC phải dịch thành câu hỏi tự nhiên ở ngôn ngữ đích (tiếng Trung dùng đúng trợ từ nghi vấn như 吗 / 呢 / 还是 / 多少 / 怎么... + dấu '？'; tiếng Anh dùng đúng cấu trúc câu hỏi + '?'). Tuyệt đối KHÔNG biến câu hỏi thành câu khẳng định."

        val prompt = if (chatContext.isNotBlank()) {
            """
                Bạn là trợ lý dịch tin nhắn giao tiếp thực tế (nhất là mua bán, hỏi hàng).
                Dưới đây là ngữ cảnh các tin nhắn ngay phía trên để bạn hiểu đúng ý định, xưng hô và thuật ngữ (size, màu, giá, ship...).
                Hãy CHỈ DỊCH câu trả lời của tôi từ tiếng $srcName sang $dstName sao cho tự nhiên, lịch sự, đúng ngữ cảnh.
                $questionRule
                Chỉ trả về duy nhất câu đã dịch, không giải thích, không thêm dấu ngoặc kép.

                [NGỮ CẢNH HỘI THOẠI PHÍA TRÊN - CHỈ ĐỂ THAM KHẢO, KHÔNG DỊCH PHẦN NÀY]:
                $chatContext

                [CÂU TRẢ LỜI CỦA TÔI CẦN DỊCH]:
                $text
            """.trimIndent()
        } else {
            val extraHint = if (targetLang == "zh") {
                "Dùng tiếng Trung Giản thể tự nhiên, lịch sự đúng ngữ cảnh nhắn tin hằng ngày hoặc hỏi shop Taobao/得物/1688."
            } else {
                "Giữ giọng văn giao tiếp tự nhiên, lịch sự và ngắn gọn như người bản xứ."
            }
            """
                Hãy dịch tin nhắn sau từ tiếng $srcName sang $dstName.
                $extraHint
                $questionRule
                Chỉ trả về đúng câu bản dịch để gửi ngay, KHÔNG giải thích, KHÔNG đặt trong dấu ngoặc kép.

                Tin nhắn gốc:
                $text
            """.trimIndent()
        }

        runCatching {
            val parts = JSONArray().put(JSONObject().put("text", prompt))
            val payload = JSONObject()
                .put("contents", JSONArray().put(JSONObject().put("parts", parts)))
                .put(
                    "generationConfig",
                    JSONObject()
                        .put("temperature", 0.25)
                        .put("maxOutputTokens", 400)
                )

            val request = Request.Builder()
                .url(buildEndpointUrl(model, trimmedKey))
                .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()

            Log.i(
                TAG,
                "askAboutCroppedRegion: model=$model, hasImage=${!croppedJpegBase64.isNullOrBlank()}, b64Len=${croppedJpegBase64?.length ?: 0}, historySize=${history.size}"
            )
            val body = executeWithRetry(request)
            Log.i(TAG, "askAboutCroppedRegion HTTP success, responseLen=${body.length}")
            parseGeminiText(body).trim().removeSurrounding("\"")
        }
    }

    /**
     * Gọi API có cơ chế retry tối đa 2 lần (cách nhau 1.5s) khi gặp lỗi tạm thời 503, 429 hoặc lỗi mạng.
     */
    private suspend fun executeWithRetry(request: Request): String {
        var lastError: Throwable? = null
        for (attempt in 0..MAX_RETRIES) {
            try {
                val (isSuccessful, code, body) = client.newCall(request).execute().use { response ->
                    Triple(response.isSuccessful, response.code, response.body?.string().orEmpty())
                }
                if (isSuccessful) {
                    return body
                }
                val errorMsg = extractApiError(body, code)
                if (code == 503 || code == 429) {
                    Log.w(TAG, "Gemini HTTP $code (attempt ${attempt + 1}/${MAX_RETRIES + 1})")
                    lastError = GeminiBusyException(code, errorMsg)
                    if (attempt < MAX_RETRIES) {
                        delay(RETRY_DELAY_MS)
                        continue
                    }
                    throw lastError as GeminiBusyException
                }
                throw IllegalStateException(errorMsg)
            } catch (busy: GeminiBusyException) {
                throw busy
            } catch (io: IOException) {
                Log.w(TAG, "Gemini IOException (attempt ${attempt + 1}/${MAX_RETRIES + 1}): ${io.message}")
                lastError = GeminiBusyException(0, "Lỗi kết nối mạng tới Gemini API: ${io.localizedMessage}")
                if (attempt < MAX_RETRIES) {
                    delay(RETRY_DELAY_MS)
                    continue
                }
                throw lastError as GeminiBusyException
            }
        }
        throw (lastError ?: GeminiBusyException(503, "Gemini API tạm thời quá tải."))
    }

    private fun parseJsonTranslations(rawText: String): Map<Int, String> {
        val cleaned = rawText
            .trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()

        val resultMap = mutableMapOf<Int, String>()
        val root = JSONObject(cleaned)
        val items = root.optJSONArray("items") ?: return resultMap
        for (i in 0 until items.length()) {
            val obj = items.optJSONObject(i) ?: continue
            val id = obj.optInt("id", -1)
            val text = obj.optString("t", "").trim()
            if (id >= 0 && text.isNotEmpty()) {
                resultMap[id] = text
            }
        }
        return resultMap
    }

    private fun buildPrompt(sourceHint: String, targetName: String): String = """
        Bạn là chuyên gia dịch màn hình điện thoại sang tiếng $targetName ($sourceHint).
        Hãy dịch toàn bộ nội dung quan trọng trên ảnh chụp màn hình một cách tự nhiên, ngắn gọn, dễ đọc ngay trên khung nổi.
        Quy tắc:
        - Nếu là ứng dụng mua sắm / giao tiếp Trung Quốc (Taobao, Tmall, 得物 Dewu, Pinduoduo, 1688, WeChat): ưu tiên ngữ cảnh thực tế/thương mại (giá tiền tệ, voucher/mã giảm giá, kích thước/màu sắc, phí ship, nút đặt hàng, đánh giá, bảo hành).
        - Bao gồm cả chữ nằm trên banner/ảnh sản phẩm mà OCR dễ bỏ sót.
        - Trình bày theo từng dòng gọn gàng, không thêm lời chào.
    """.trimIndent()

    private fun scaleBitmapIfNeeded(src: Bitmap, maxDim: Int): Bitmap {
        val largest = max(src.width, src.height)
        if (largest <= maxDim) return src
        val ratio = maxDim.toFloat() / largest.toFloat()
        val newW = (src.width * ratio).roundToInt().coerceAtLeast(1)
        val newH = (src.height * ratio).roundToInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(src, newW, newH, true)
    }

    private fun parseGeminiText(rawJson: String): String {
        val root = JSONObject(rawJson)
        val candidates = root.optJSONArray("candidates")
            ?: throw IllegalStateException("Gemini không trả về kết quả dịch.")
        if (candidates.length() == 0) {
            throw IllegalStateException("Không nhận được bản dịch từ Gemini.")
        }
        val first = candidates.getJSONObject(0)
        val parts = first.optJSONObject("content")?.optJSONArray("parts")
            ?: throw IllegalStateException("Phản hồi Gemini bị trống.")

        val sb = StringBuilder()
        for (i in 0 until parts.length()) {
            val text = parts.getJSONObject(i).optString("text", "")
            if (text.isNotEmpty()) sb.append(text)
        }
        val output = sb.toString().trim()
        if (output.isEmpty()) {
            throw IllegalStateException("Gemini không đọc được nội dung chữ trong ảnh.")
        }
        return output
    }

    private fun extractApiError(body: String, statusCode: Int): String {
        val apiMessage = runCatching {
            JSONObject(body).optJSONObject("error")?.optString("message").orEmpty()
        }.getOrDefault("")
        return when (statusCode) {
            400, 403 -> "API Key Gemini không hợp lệ hoặc bị giới hạn ($statusCode). ${apiMessage.take(120)}"
            429 -> "Vượt quá giới hạn gọi Gemini API (429). Hãy chờ vài giây rồi thử lại."
            503 -> "Gemini API đang quá tải tạm thời (503)."
            else -> "Lỗi Gemini API ($statusCode): ${apiMessage.ifBlank { "Không thể kết nối máy chủ." }.take(140)}"
        }
    }

    companion object {
        private const val TAG = "GeminiProvider"
        private const val MAX_RETRIES = 2
        private const val RETRY_DELAY_MS = 1500L
    }
}

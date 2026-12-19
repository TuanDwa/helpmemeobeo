package com.quickscreentrans.app.translation

import android.graphics.Bitmap
import android.util.Base64
import com.quickscreentrans.app.data.SupportedLanguages
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Dịch sâu bằng Gemini 2.5 Flash (gửi ảnh màn hình đã nén JPEG kèm prompt thương mại Taobao/得物,
 * tự fallback sang văn bản OCR nếu không có ảnh).
 */
class GeminiTranslationProvider {

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(40, TimeUnit.SECONDS)
        .writeTimeout(25, TimeUnit.SECONDS)
        .build()

    suspend fun translateDeep(
        apiKey: String,
        bitmap: Bitmap?,
        ocrFallbackText: String,
        sourceLang: String,
        targetLang: String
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

            if (bitmap != null && !bitmap.isRecycled) {
                val base64Jpeg = encodeBitmapToBase64Jpeg(bitmap)
                parts.put(
                    JSONObject().put(
                        "inline_data",
                        JSONObject()
                            .put("mime_type", "image/jpeg")
                            .put("data", base64Jpeg)
                    )
                )
                if (ocrFallbackText.isNotBlank()) {
                    parts.put(
                        JSONObject().put(
                            "text",
                            "Văn bản OCR tham khảo (có thể thiếu chữ trên banner ảnh):\n${ocrFallbackText.take(2500)}"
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

            val url = "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent?key=$trimmedKey"
            val request = Request.Builder()
                .url(url)
                .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()

            client.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    val errorMsg = extractApiError(body, response.code)
                    throw IllegalStateException(errorMsg)
                }
                parseGeminiText(body)
            }
        }
    }

    private fun buildPrompt(sourceHint: String, targetName: String): String = """
        Bạn là chuyên gia dịch màn hình điện thoại sang tiếng $targetName ($sourceHint).
        Hãy dịch toàn bộ nội dung quan trọng trên ảnh chụp màn hình một cách tự nhiên, ngắn gọn, dễ đọc ngay trên thẻ nổi.
        Quy tắc:
        - Nếu là ứng dụng mua sắm / giao tiếp Trung Quốc (Taobao, Tmall, 得物 Dewu, Pinduoduo, 1688, WeChat): ưu tiên ngữ cảnh thực tế/thương mại (giá tiền tệ, voucher/mã giảm giá, kích thước/màu sắc, phí ship, nút đặt hàng, đánh giá, bảo hành).
        - Bao gồm cả chữ nằm trên banner/ảnh sản phẩm mà OCR dễ bỏ sót.
        - Trình bày theo từng dòng hoặc gạch đầu dòng gọn gàng.
        - Không giải thích dài dòng, không thêm lời chào, chỉ xuất bản dịch.
    """.trimIndent()

    private fun encodeBitmapToBase64Jpeg(bitmap: Bitmap): String {
        val scaled = scaleBitmapIfNeeded(bitmap, maxDim = 1280)
        val out = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, 80, out)
        if (scaled !== bitmap) {
            scaled.recycle()
        }
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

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
            else -> "Lỗi Gemini API ($statusCode): ${apiMessage.ifBlank { "Không thể kết nối máy chủ." }.take(140)}"
        }
    }
}

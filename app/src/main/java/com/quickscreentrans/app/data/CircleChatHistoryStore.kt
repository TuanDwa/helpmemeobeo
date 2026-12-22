package com.quickscreentrans.app.data

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class CircleChatTurn(
    val role: String,
    val text: String,
    val hasImage: Boolean = false,
    val timestampMs: Long = System.currentTimeMillis()
)

/**
 * Lưu lịch sử trò chuyện bền vững duy nhất cho tính năng Khoanh AI trong filesDir
 * (tuyệt đối KHÔNG lưu ảnh vào MediaStore / Thư viện ảnh máy).
 */
class CircleChatHistoryStore(context: Context) {

    private val historyFile = File(context.applicationContext.filesDir, HISTORY_FILE_NAME)
    private val lock = Any()

    fun loadHistory(): List<CircleChatTurn> = synchronized(lock) {
        if (!historyFile.exists()) return emptyList()
        return runCatching {
            val raw = historyFile.readText(Charsets.UTF_8)
            if (raw.isBlank()) return emptyList()
            val arr = JSONArray(raw)
            val result = ArrayList<CircleChatTurn>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val role = obj.optString("role", "user").trim()
                val text = obj.optString("text", "").trim()
                if (text.isEmpty()) continue
                result.add(
                    CircleChatTurn(
                        role = if (role == "model") "model" else "user",
                        text = text,
                        hasImage = obj.optBoolean("hasImage", false),
                        timestampMs = obj.optLong("timestampMs", 0L)
                    )
                )
            }
            result
        }.onFailure { err ->
            Log.e(TAG, "Lỗi đọc lịch sử Khoanh AI", err)
        }.getOrDefault(emptyList())
    }

    fun appendTurn(role: String, text: String, hasImage: Boolean = false): List<CircleChatTurn> =
        synchronized(lock) {
            val clean = text.trim()
            if (clean.isEmpty()) return loadHistory()
            val updated = loadHistory().toMutableList()
            updated.add(
                CircleChatTurn(
                    role = if (role == "model") "model" else "user",
                    text = clean,
                    hasImage = hasImage,
                    timestampMs = System.currentTimeMillis()
                )
            )
            val trimmed = if (updated.size > MAX_TURNS) {
                updated.takeLast(MAX_TURNS)
            } else {
                updated
            }
            persist(trimmed)
            trimmed
        }

    fun clearHistory() = synchronized(lock) {
        runCatching {
            if (historyFile.exists()) {
                historyFile.delete()
            }
        }.onFailure { err ->
            Log.e(TAG, "Lỗi xóa lịch sử Khoanh AI", err)
        }
    }

    private fun persist(turns: List<CircleChatTurn>) {
        runCatching {
            val arr = JSONArray()
            for (turn in turns) {
                arr.put(
                    JSONObject()
                        .put("role", turn.role)
                        .put("text", turn.text)
                        .put("hasImage", turn.hasImage)
                        .put("timestampMs", turn.timestampMs)
                )
            }
            historyFile.writeText(arr.toString(), Charsets.UTF_8)
        }.onFailure { err ->
            Log.e(TAG, "Lỗi lưu lịch sử Khoanh AI", err)
        }
    }

    companion object {
        private const val TAG = "CircleChatHistory"
        private const val HISTORY_FILE_NAME = "circle_chat_history.json"
        private const val MAX_TURNS = 24
    }
}

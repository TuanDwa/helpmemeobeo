package com.quickscreentrans.app.util

import android.content.Context
import android.util.Log
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Bộ bắt lỗi toàn cục (Crash Logger) ghi lại stack trace ngắn gọn vào SharedPreferences
 * để hiển thị ngay trên màn hình chính ở lần mở app tiếp theo nếu xảy ra crash bất ngờ.
 */
object CrashLogger {

    private const val TAG = "CrashLogger"
    private const val PREFS_NAME = "qst_crash_log"
    private const val KEY_LAST_CRASH = "last_crash_trace"
    private const val MAX_LINES = 25
    private const val MAX_CHARS = 2500

    @Volatile
    private var installed = false

    fun install(context: Context) {
        if (installed) return
        installed = true
        val appContext = context.applicationContext
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()

        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                    .format(Date())
                val sw = StringWriter()
                throwable.printStackTrace(PrintWriter(sw))
                val fullLines = sw.toString().lines()
                val shortTrace = fullLines.take(MAX_LINES).joinToString("\n").take(MAX_CHARS)

                val report = buildString {
                    appendLine("Thời gian: $timestamp")
                    appendLine("Luồng: ${thread.name}")
                    appendLine("Lỗi: ${throwable.javaClass.name}: ${throwable.message ?: ""}")
                    appendLine("---")
                    append(shortTrace)
                }

                // Dùng commit() đồng bộ để đảm bảo ghi kịp trước khi tiến trình bị đóng
                appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putString(KEY_LAST_CRASH, report)
                    .commit()

                Log.e(TAG, report)
            } catch (err: Throwable) {
                Log.e(TAG, "Không thể ghi crash log", err)
            } finally {
                previousHandler?.uncaughtException(thread, throwable)
            }
        }
    }

    fun getLastCrash(context: Context): String? {
        return runCatching {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.getString(KEY_LAST_CRASH, null)?.takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    fun clearLastCrash(context: Context) {
        runCatching {
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .remove(KEY_LAST_CRASH)
                .apply()
        }
    }
}

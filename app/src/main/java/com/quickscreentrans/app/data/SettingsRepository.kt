package com.quickscreentrans.app.data

import android.content.Context
import android.content.SharedPreferences
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.quickscreentrans.app.service.ChatTranslateTileService
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "quick_screen_trans_settings"
)

class SettingsRepository(private val context: Context) {

    private val togglePrefs: SharedPreferences =
        context.getSharedPreferences(CHAT_TOGGLE_PREFS, Context.MODE_PRIVATE)

    private object Keys {
        val GEMINI_API_KEY = stringPreferencesKey("gemini_api_key")
        val GEMINI_MODEL = stringPreferencesKey("gemini_model")
        val SOURCE_LANG = stringPreferencesKey("source_lang")
        val TARGET_LANG = stringPreferencesKey("target_lang")
        val DEFAULT_MODE = stringPreferencesKey("default_mode")
        val CAPTURE_DELAY_MS = longPreferencesKey("capture_delay_ms")
        val CHAT_TRANSLATOR_ENABLED = booleanPreferencesKey("chat_translator_enabled")
        val CHAT_CONTEXT_ENABLED = booleanPreferencesKey("chat_context_enabled")
        val CHAT_LANG_PAIR = stringPreferencesKey("chat_lang_pair")
    }

    val settingsFlow: Flow<AppSettings> = context.settingsDataStore.data.map { prefs ->
        val modeRaw = togglePrefs.getString(KEY_DEFAULT_MODE, TranslationMode.FAST_MLKIT.name)
            ?: TranslationMode.FAST_MLKIT.name
        val mode = runCatching { TranslationMode.valueOf(modeRaw) }
            .getOrDefault(TranslationMode.FAST_MLKIT)

        val pairRaw = prefs[Keys.CHAT_LANG_PAIR] ?: ChatLangPair.VI_ZH.name
        val chatPair = runCatching { ChatLangPair.valueOf(pairRaw) }
            .getOrDefault(ChatLangPair.VI_ZH)

        val storedModel = prefs[Keys.GEMINI_MODEL]?.trim().orEmpty()
        val effectiveModel = if (storedModel.isEmpty() || storedModel == "gemini-2.5-flash") {
            DEFAULT_GEMINI_MODEL
        } else {
            storedModel
        }

        val effectiveSourceLang =
            togglePrefs.getString(KEY_SCREEN_SOURCE_LANG, null)
                ?: prefs[Keys.SOURCE_LANG]
                ?: "zh"

        AppSettings(
            geminiApiKey = prefs[Keys.GEMINI_API_KEY] ?: "",
            geminiModel = effectiveModel,
            sourceLang = effectiveSourceLang,
            targetLang = prefs[Keys.TARGET_LANG] ?: "vi",
            defaultMode = mode,
            captureDelayMs = (prefs[Keys.CAPTURE_DELAY_MS] ?: 1000L).coerceIn(400L, 1500L),
            chatTranslatorEnabled = isChatTranslateEnabledSync(),
            chatContextEnabled = prefs[Keys.CHAT_CONTEXT_ENABLED] ?: true,
            chatLangPair = chatPair
        )
    }

    suspend fun getCurrentSettings(): AppSettings = settingsFlow.first()

    suspend fun updateGeminiApiKey(apiKey: String) {
        context.settingsDataStore.edit { it[Keys.GEMINI_API_KEY] = apiKey.trim() }
    }

    suspend fun updateGeminiModel(model: String) {
        val clean = model.trim().removePrefix("models/").trim()
        context.settingsDataStore.edit {
            it[Keys.GEMINI_MODEL] = clean.ifEmpty { DEFAULT_GEMINI_MODEL }
        }
    }

    fun getScreenSourceLangSync(): String {
        return togglePrefs.getString(KEY_SCREEN_SOURCE_LANG, "zh") ?: "zh"
    }

    fun setScreenSourceLangSync(code: String) {
        togglePrefs.edit().putString(KEY_SCREEN_SOURCE_LANG, code).commit()
    }

    fun resetDefaultModeToFastSync() {
        togglePrefs.edit().putString(KEY_DEFAULT_MODE, TranslationMode.FAST_MLKIT.name).commit()
    }

    suspend fun updateSourceLang(code: String) {
        setScreenSourceLangSync(code)
        context.settingsDataStore.edit { it[Keys.SOURCE_LANG] = code }
    }

    suspend fun updateTargetLang(code: String) {
        context.settingsDataStore.edit { it[Keys.TARGET_LANG] = code }
    }

    suspend fun updateDefaultMode(mode: TranslationMode) {
        togglePrefs.edit().putString(KEY_DEFAULT_MODE, mode.name).commit()
        context.settingsDataStore.edit { it[Keys.DEFAULT_MODE] = mode.name }
    }

    suspend fun updateCaptureDelayMs(delayMs: Long) {
        context.settingsDataStore.edit {
            it[Keys.CAPTURE_DELAY_MS] = delayMs.coerceIn(400L, 1500L)
        }
    }

    fun isAutoScrollEnabledSync(): Boolean {
        return togglePrefs.getBoolean(KEY_AUTO_SCROLL_ENABLED, true)
    }

    fun setAutoScrollEnabledSync(enabled: Boolean) {
        togglePrefs.edit().putBoolean(KEY_AUTO_SCROLL_ENABLED, enabled).commit()
    }

    fun isChatTranslateEnabledSync(): Boolean {
        return togglePrefs.getBoolean(KEY_IS_CHAT_TRANSLATE_ENABLED, false)
    }

    fun setChatTranslateEnabledSync(enabled: Boolean) {
        togglePrefs.edit().putBoolean(KEY_IS_CHAT_TRANSLATE_ENABLED, enabled).commit()
    }

    suspend fun updateChatTranslatorEnabled(enabled: Boolean) {
        setChatTranslateEnabledSync(enabled)
        context.settingsDataStore.edit { it[Keys.CHAT_TRANSLATOR_ENABLED] = enabled }
        ChatTranslateTileService.requestStateRefresh(context)
    }

    suspend fun updateChatContextEnabled(enabled: Boolean) {
        context.settingsDataStore.edit { it[Keys.CHAT_CONTEXT_ENABLED] = enabled }
    }

    suspend fun updateChatLangPair(pair: ChatLangPair) {
        context.settingsDataStore.edit { it[Keys.CHAT_LANG_PAIR] = pair.name }
    }

    companion object {
        private const val CHAT_TOGGLE_PREFS = "qst_chat_toggle"
        private const val KEY_IS_CHAT_TRANSLATE_ENABLED = "isChatTranslateEnabled"
        private const val KEY_AUTO_SCROLL_ENABLED = "isAutoScrollEnabled"
        private const val KEY_SCREEN_SOURCE_LANG = "screenSourceLang"
        private const val KEY_DEFAULT_MODE = "defaultTranslationMode"
    }
}

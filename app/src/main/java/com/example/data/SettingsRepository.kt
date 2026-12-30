package com.example.data

import android.content.Context
import android.net.Uri
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.browserSettingsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "geckolite_settings"
)

enum class SearchEngine(val key: String, val displayName: String, private val queryTemplate: String) {
    DUCKDUCKGO("ddg", "DuckDuckGo", "https://duckduckgo.com/?q=%s"),
    GOOGLE("google", "Google", "https://www.google.com/search?q=%s"),
    BRAVE("brave", "Brave Search", "https://search.brave.com/search?q=%s"),
    STARTPAGE("startpage", "Startpage", "https://www.startpage.com/sp/search?query=%s");

    fun buildSearchUrl(query: String): String =
        queryTemplate.format(Uri.encode(query.trim()))

    companion object {
        fun fromKey(key: String?): SearchEngine =
            entries.firstOrNull { it.key == key } ?: DUCKDUCKGO
    }
}

enum class EtpMode(val key: String) {
    STANDARD("standard"),
    STRICT("strict");

    companion object {
        fun fromKey(key: String?): EtpMode =
            entries.firstOrNull { it.key == key } ?: STANDARD
    }
}

enum class ThemeMode(val key: String) {
    SYSTEM("system"),
    DARK_AMOLED("dark_amoled"),
    LIGHT("light");

    companion object {
        fun fromKey(key: String?): ThemeMode =
            entries.firstOrNull { it.key == key } ?: SYSTEM
    }
}

data class BrowserSettings(
    val searchEngine: SearchEngine = SearchEngine.DUCKDUCKGO,
    val httpsOnly: Boolean = true,
    val etpMode: EtpMode = EtpMode.STANDARD,
    val dynamicToolbar: Boolean = true,
    val autoHideStatusBar: Boolean = false,
    val openNewTabOnLaunch: Boolean = false,
    val videoAssistantEnabled: Boolean = true,
    val saveHistory: Boolean = true,
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val lastActiveNormalTabId: String? = null
)

class SettingsRepository(private val context: Context) {

    private object Keys {
        val SEARCH_ENGINE = stringPreferencesKey("search_engine")
        val HTTPS_ONLY = booleanPreferencesKey("https_only")
        val ETP_MODE = stringPreferencesKey("etp_mode")
        val DYNAMIC_TOOLBAR = booleanPreferencesKey("dynamic_toolbar")
        val AUTO_HIDE_STATUS_BAR = booleanPreferencesKey("auto_hide_status_bar")
        val OPEN_NEW_TAB_ON_LAUNCH = booleanPreferencesKey("open_new_tab_on_launch")
        val VIDEO_ASSISTANT_ENABLED = booleanPreferencesKey("video_assistant_enabled")
        val SAVE_HISTORY = booleanPreferencesKey("save_history")
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val LAST_ACTIVE_NORMAL_TAB_ID = stringPreferencesKey("last_active_normal_tab_id")
    }

    val settingsFlow: Flow<BrowserSettings> = context.browserSettingsDataStore.data.map { prefs ->
        BrowserSettings(
            searchEngine = SearchEngine.fromKey(prefs[Keys.SEARCH_ENGINE]),
            httpsOnly = prefs[Keys.HTTPS_ONLY] ?: true,
            etpMode = EtpMode.fromKey(prefs[Keys.ETP_MODE]),
            dynamicToolbar = prefs[Keys.DYNAMIC_TOOLBAR] ?: true,
            autoHideStatusBar = prefs[Keys.AUTO_HIDE_STATUS_BAR] ?: false,
            openNewTabOnLaunch = prefs[Keys.OPEN_NEW_TAB_ON_LAUNCH] ?: false,
            videoAssistantEnabled = prefs[Keys.VIDEO_ASSISTANT_ENABLED] ?: true,
            saveHistory = prefs[Keys.SAVE_HISTORY] ?: true,
            themeMode = ThemeMode.fromKey(prefs[Keys.THEME_MODE]),
            lastActiveNormalTabId = prefs[Keys.LAST_ACTIVE_NORMAL_TAB_ID]
        )
    }

    suspend fun getSnapshot(): BrowserSettings = settingsFlow.first()

    suspend fun setSearchEngine(engine: SearchEngine) {
        context.browserSettingsDataStore.edit { it[Keys.SEARCH_ENGINE] = engine.key }
    }

    suspend fun setHttpsOnly(enabled: Boolean) {
        context.browserSettingsDataStore.edit { it[Keys.HTTPS_ONLY] = enabled }
    }

    suspend fun setEtpMode(mode: EtpMode) {
        context.browserSettingsDataStore.edit { it[Keys.ETP_MODE] = mode.key }
    }

    suspend fun setDynamicToolbar(enabled: Boolean) {
        context.browserSettingsDataStore.edit { it[Keys.DYNAMIC_TOOLBAR] = enabled }
    }

    suspend fun setAutoHideStatusBar(enabled: Boolean) {
        context.browserSettingsDataStore.edit { it[Keys.AUTO_HIDE_STATUS_BAR] = enabled }
    }

    suspend fun setOpenNewTabOnLaunch(enabled: Boolean) {
        context.browserSettingsDataStore.edit { it[Keys.OPEN_NEW_TAB_ON_LAUNCH] = enabled }
    }

    suspend fun setVideoAssistantEnabled(enabled: Boolean) {
        context.browserSettingsDataStore.edit { it[Keys.VIDEO_ASSISTANT_ENABLED] = enabled }
    }

    suspend fun setSaveHistory(enabled: Boolean) {
        context.browserSettingsDataStore.edit { it[Keys.SAVE_HISTORY] = enabled }
    }

    suspend fun setThemeMode(mode: ThemeMode) {
        context.browserSettingsDataStore.edit { it[Keys.THEME_MODE] = mode.key }
    }

    suspend fun setLastActiveNormalTabId(tabId: String?) {
        context.browserSettingsDataStore.edit {
            if (tabId == null) it.remove(Keys.LAST_ACTIVE_NORMAL_TAB_ID)
            else it[Keys.LAST_ACTIVE_NORMAL_TAB_ID] = tabId
        }
    }
}

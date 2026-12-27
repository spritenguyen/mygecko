package com.example

import android.app.Application
import android.content.ComponentCallbacks2
import com.example.core.ExtensionManager
import com.example.core.FaviconCache
import com.example.core.GeckoRuntimeProvider
import com.example.core.TabManager
import com.example.data.SettingsRepository
import com.example.data.db.BrowserDatabase
import com.example.data.db.BrowserRepository
import com.example.userscript.UserscriptEngine
import com.example.userscript.UserscriptRepository
import com.example.video.VideoAssistantBridge

/**
 * Process-wide Manual DI container with ultra-clean Main Thread cold start:
 * - Zero synchronous Room or DataStore reads in onCreate()
 * - Lazy GeckoRuntimeProvider singleton
 * - Proactive onTrimMemory() hook to hibernate background GeckoSessions under RAM pressure
 */
class BrowserApplication : Application() {

    lateinit var runtimeProvider: GeckoRuntimeProvider
        private set

    lateinit var settingsRepository: SettingsRepository
        private set

    val database: BrowserDatabase by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        BrowserDatabase.getInstance(this)
    }

    val repository: BrowserRepository by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        BrowserRepository(
            bookmarkDao = database.bookmarkDao(),
            historyDao = database.historyDao(),
            savedTabDao = database.savedTabDao()
        )
    }

    val userscriptRepository: UserscriptRepository by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        UserscriptRepository(
            scriptDao = database.userscriptDao(),
            storageDao = database.userscriptStorageDao(),
            resourceDao = database.userscriptResourceDao()
        )
    }

    val videoAssistantBridge: VideoAssistantBridge by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        VideoAssistantBridge()
    }

    val userscriptEngine: UserscriptEngine by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        UserscriptEngine(
            context = this,
            runtimeProvider = runtimeProvider,
            repository = userscriptRepository,
            settingsRepository = settingsRepository,
            videoBridge = videoAssistantBridge
        )
    }

    val tabManager: TabManager by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        TabManager(
            runtimeProvider = runtimeProvider,
            repository = repository,
            settingsRepository = settingsRepository
        )
    }

    val extensionManager: ExtensionManager by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        ExtensionManager(runtimeProvider = runtimeProvider)
    }

    val faviconCache: FaviconCache by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        FaviconCache()
    }

    override fun onCreate() {
        super.onCreate()
        runtimeProvider = GeckoRuntimeProvider(this)
        settingsRepository = SettingsRepository(this)
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN
        ) {
            tabManager.hibernateBackgroundTabs()
            if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) {
                faviconCache.clear()
            }
        }
    }
}

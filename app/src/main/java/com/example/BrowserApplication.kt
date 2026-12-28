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
import com.example.video.VideoAssistantBridge
import com.example.video.VideoAssistantController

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

    val videoAssistantBridge: VideoAssistantBridge by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        VideoAssistantBridge()
    }

    val videoAssistantController: VideoAssistantController by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        VideoAssistantController(
            runtimeProvider = runtimeProvider,
            bridge = videoAssistantBridge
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

package com.example.core

import com.example.data.SettingsRepository
import com.example.data.db.BrowserRepository
import com.example.data.db.SavedTabEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSessionSettings
import java.util.UUID

data class TabManagerState(
    val tabs: List<BrowserTab> = emptyList(),
    val activeTabId: String? = null
) {
    val activeTab: BrowserTab?
        get() = tabs.firstOrNull { it.id == activeTabId } ?: tabs.firstOrNull()

    val normalTabs: List<BrowserTab>
        get() = tabs.filter { !it.isPrivate }

    val privateTabs: List<BrowserTab>
        get() = tabs.filter { it.isPrivate }
}

/**
 * Manages Normal & Private tabs with strict RAM optimization:
 * - Active tab: setActive(true) + PRIORITY_HIGH
 * - Background tabs: setActive(false) + PRIORITY_DEFAULT
 * - MAX_LIVE_TABS = 5 with LRU auto-hibernation (captures SessionState, closes GeckoSession)
 * - Lazy Restore: only opens the active tab on startup; background tabs stay hibernated until tapped
 * - Memory pressure: onTrimMemory() hibernates all background tabs immediately
 */
class TabManager(
    private val runtimeProvider: GeckoRuntimeProvider,
    private val repository: BrowserRepository,
    private val settingsRepository: SettingsRepository
) {
    companion object {
        const val MAX_LIVE_TABS = 5
        const val DEFAULT_HOME_URL = "https://duckduckgo.com/"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(TabManagerState())
    val state: StateFlow<TabManagerState> = _state.asStateFlow()

    var sessionBinder: ((BrowserTab, GeckoSession) -> Unit)? = null
    var onAllPrivateTabsClosed: (() -> Unit)? = null

    private var restoredFromDb = false
    private var activeWebExtensionSession: GeckoSession? = null

    fun getActiveTab(): BrowserTab? = _state.value.activeTab

    fun getTabById(id: String): BrowserTab? = _state.value.tabs.firstOrNull { it.id == id }

    fun getLiveSessions(): List<GeckoSession> =
        _state.value.tabs.mapNotNull { tab -> tab.session?.takeIf { it.isOpen } }

    fun syncWebExtensionActiveTab(session: GeckoSession?) {
        val controller = runtimeProvider.getOrCreateRuntime().webExtensionController
        val prev = activeWebExtensionSession
        if (prev != null && prev !== session && prev.isOpen) {
            runCatching { controller.setTabActive(prev, false) }
        }
        activeWebExtensionSession = session
        if (session != null && session.isOpen) {
            runCatching { controller.setTabActive(session, true) }
        }
    }

    /**
     * Ensures at least one active tab exists synchronously for first-frame rendering.
     */
    fun ensureInitialTab(initialUrl: String? = null): BrowserTab {
        val existing = _state.value.activeTab
        if (existing != null) {
            if (!initialUrl.isNullOrBlank()) {
                val session = ensureLiveSession(existing)
                session.loadUri(initialUrl)
            }
            return existing
        }
        return createTab(url = initialUrl ?: DEFAULT_HOME_URL, isPrivate = false, select = true)
    }

    /**
     * Restores persisted normal tabs lazily on Dispatchers.IO AFTER the first frame draws.
     * Background tabs keep only lightweight metadata (session == null) until the user taps them.
     */
    fun restoreSavedTabsLazily(onActiveTabReady: (BrowserTab) -> Unit) {
        if (restoredFromDb) return
        restoredFromDb = true

        scope.launch {
            val saved = repository.loadSavedTabs()
            if (saved.isEmpty()) return@launch
            val settings = settingsRepository.getSnapshot()
            val current = _state.value

            val restoredTabs = saved.map { entity ->
                BrowserTab(
                    id = entity.tabId,
                    url = entity.url,
                    title = entity.title,
                    isPrivate = false,
                    isDesktopMode = entity.isDesktopMode,
                    lastAccessedAt = entity.lastAccessedAt,
                    sessionStateJson = entity.sessionStateJson,
                    session = null
                )
            }

            // If user opened an external link or already navigated, append saved tabs in background (hibernated)
            val currentActive = current.activeTab
            val shouldReplaceInitialBlank = current.tabs.size == 1 &&
                currentActive != null &&
                !currentActive.isPrivate &&
                (currentActive.url == DEFAULT_HOME_URL || currentActive.url == "about:blank")

            if (shouldReplaceInitialBlank) {
                // Close temporary placeholder session cleanly on Main via callback
                val targetId = settings.lastActiveNormalTabId
                    ?.takeIf { id -> restoredTabs.any { it.id == id } }
                    ?: restoredTabs.first().id
                val oldSession = currentActive?.session
                _state.value = TabManagerState(tabs = restoredTabs, activeTabId = targetId)
                scope.launch(Dispatchers.Main) {
                    if (oldSession != null) {
                        clearWebExtensionActiveFlag(oldSession)
                        oldSession.close()
                    }
                    val selected = getTabById(targetId)
                    if (selected != null) {
                        val live = ensureLiveSession(selected)
                        applyActivePriority(live)
                        onActiveTabReady(selected)
                    }
                }
            } else {
                val existingIds = current.tabs.map { it.id }.toSet()
                val merged = current.tabs + restoredTabs.filter { it.id !in existingIds }
                _state.value = current.copy(tabs = merged)
            }
        }
    }

    fun createTab(
        url: String = DEFAULT_HOME_URL,
        isPrivate: Boolean = false,
        select: Boolean = true,
        preCreatedSession: GeckoSession? = null
    ): BrowserTab {
        val tabId = UUID.randomUUID().toString()
        val tab = BrowserTab(
            id = tabId,
            url = url,
            title = if (isPrivate) "Tab ẩn danh" else "",
            isPrivate = isPrivate,
            lastAccessedAt = System.currentTimeMillis(),
            session = preCreatedSession
        )

        val currentTabs = _state.value.tabs.toMutableList()
        currentTabs.add(tab)
        val newActiveId = if (select) tab.id else (_state.value.activeTabId ?: tab.id)
        _state.value = TabManagerState(tabs = currentTabs, activeTabId = newActiveId)

        if (select) {
            demoteBackgroundTabs(exceptTabId = tab.id)
            val session = ensureLiveSession(tab, loadIfFresh = preCreatedSession == null && url != "about:blank")
            applyActivePriority(session)
        } else if (preCreatedSession != null) {
            if (!preCreatedSession.isOpen) {
                preCreatedSession.open(runtimeProvider.getOrCreateRuntime())
            }
            sessionBinder?.invoke(tab, preCreatedSession)
            applyBackgroundPriority(preCreatedSession)
        }

        enforceLiveTabLimit()
        persistNormalTabAsync(tab)
        if (select && !tab.isPrivate) {
            scope.launch { settingsRepository.setLastActiveNormalTabId(tab.id) }
        }
        return tab
    }

    fun selectTab(tabId: String): BrowserTab? {
        val target = getTabById(tabId) ?: return null
        val now = System.currentTimeMillis()
        updateTabInList(tabId) { it.copy(lastAccessedAt = now) }
        _state.value = _state.value.copy(activeTabId = tabId)

        demoteBackgroundTabs(exceptTabId = tabId)
        val refreshedTarget = getTabById(tabId) ?: target
        val session = ensureLiveSession(refreshedTarget, loadIfFresh = true)
        applyActivePriority(session)
        enforceLiveTabLimit()

        if (!refreshedTarget.isPrivate) {
            scope.launch { settingsRepository.setLastActiveNormalTabId(tabId) }
        }
        return getTabById(tabId)
    }

    fun closeTab(tabId: String): BrowserTab? {
        val current = _state.value
        val target = current.tabs.firstOrNull { it.id == tabId } ?: return current.activeTab
        val wasPrivate = target.isPrivate

        target.session?.let {
            clearWebExtensionActiveFlag(it)
            it.setActive(false)
            it.close()
        }
        target.session = null
        target.cachedSessionState = null

        val remaining = current.tabs.filterNot { it.id == tabId }
        if (!wasPrivate) {
            scope.launch { repository.deleteSavedTab(tabId) }
        }

        val hadPrivateBefore = wasPrivate
        val hasPrivateNow = remaining.any { it.isPrivate }
        if (hadPrivateBefore && !hasPrivateNow) {
            onAllPrivateTabsClosed?.invoke()
        }

        if (remaining.isEmpty()) {
            _state.value = TabManagerState(tabs = emptyList(), activeTabId = null)
            return createTab(url = DEFAULT_HOME_URL, isPrivate = false, select = true)
        }

        val nextActiveId = if (current.activeTabId == tabId) {
            remaining.maxByOrNull { it.lastAccessedAt }?.id ?: remaining.first().id
        } else {
            current.activeTabId
        }
        _state.value = TabManagerState(tabs = remaining, activeTabId = nextActiveId)
        return nextActiveId?.let { selectTab(it) }
    }

    fun closeAllPrivateTabs(): BrowserTab? {
        val current = _state.value
        val privates = current.tabs.filter { it.isPrivate }
        if (privates.isEmpty()) return current.activeTab

        privates.forEach { tab ->
            tab.session?.let {
                clearWebExtensionActiveFlag(it)
                it.setActive(false)
                it.close()
            }
            tab.session = null
            tab.cachedSessionState = null
        }

        val remaining = current.tabs.filterNot { it.isPrivate }
        onAllPrivateTabsClosed?.invoke()

        if (remaining.isEmpty()) {
            _state.value = TabManagerState(tabs = emptyList(), activeTabId = null)
            return createTab(url = DEFAULT_HOME_URL, isPrivate = false, select = true)
        }

        val nextActiveId = if (current.activeTab?.isPrivate == true) {
            remaining.maxByOrNull { it.lastAccessedAt }?.id ?: remaining.first().id
        } else {
            current.activeTabId
        }
        _state.value = TabManagerState(tabs = remaining, activeTabId = nextActiveId)
        return nextActiveId?.let { selectTab(it) }
    }

    /**
     * Ensures the given tab has an open GeckoSession, lazily restoring SessionState if hibernated.
     */
    fun ensureLiveSession(tab: BrowserTab, loadIfFresh: Boolean = true): GeckoSession {
        val existing = tab.session
        if (existing != null && existing.isOpen) {
            return existing
        }

        val runtime: GeckoRuntime = runtimeProvider.getOrCreateRuntime()
        val sessionSettings = GeckoSessionSettings.Builder()
            .usePrivateMode(tab.isPrivate)
            .useTrackingProtection(true)
            .userAgentMode(
                if (tab.isDesktopMode) GeckoSessionSettings.USER_AGENT_MODE_DESKTOP
                else GeckoSessionSettings.USER_AGENT_MODE_MOBILE
            )
            .viewportMode(
                if (tab.isDesktopMode) GeckoSessionSettings.VIEWPORT_MODE_DESKTOP
                else GeckoSessionSettings.VIEWPORT_MODE_MOBILE
            )
            .build()

        val session = GeckoSession(sessionSettings)
        tab.session = session
        sessionBinder?.invoke(tab, session)
        session.open(runtime)

        val stateToRestore = tab.cachedSessionState ?: tab.sessionStateJson?.let { json ->
            runCatching { GeckoSession.SessionState.fromString(json) }.getOrNull()
        }

        if (stateToRestore != null) {
            session.restoreState(stateToRestore)
        } else if (loadIfFresh && tab.url.isNotBlank() && tab.url != "about:blank") {
            session.loadUri(tab.url)
        }

        return session
    }

    fun updateTabMetadata(
        tabId: String,
        transform: (BrowserTab) -> BrowserTab
    ) {
        updateTabInList(tabId, transform)
        val updated = getTabById(tabId) ?: return
        persistNormalTabAsync(updated)
    }

    fun updateSessionState(tabId: String, sessionState: GeckoSession.SessionState) {
        val tab = getTabById(tabId) ?: return
        tab.cachedSessionState = sessionState
        if (tab.isPrivate) return // Zero-leak: never serialize or persist Private Mode state

        val json = runCatching { sessionState.toString() }.getOrNull()
        if (json != null) {
            updateTabInList(tabId) {
                it.copy(sessionStateJson = json).also { copy ->
                    copy.session = it.session
                    copy.cachedSessionState = sessionState
                }
            }
            getTabById(tabId)?.let { persistNormalTabAsync(it) }
        }
    }

    fun toggleDesktopMode(tabId: String): Boolean {
        val tab = getTabById(tabId) ?: return false
        val nextDesktop = !tab.isDesktopMode
        updateTabInList(tabId) {
            it.copy(isDesktopMode = nextDesktop).also { copy ->
                copy.session = it.session
                copy.cachedSessionState = it.cachedSessionState
            }
        }
        val session = tab.session
        if (session != null && session.isOpen) {
            session.settings.userAgentMode = if (nextDesktop) {
                GeckoSessionSettings.USER_AGENT_MODE_DESKTOP
            } else {
                GeckoSessionSettings.USER_AGENT_MODE_MOBILE
            }
            session.settings.viewportMode = if (nextDesktop) {
                GeckoSessionSettings.VIEWPORT_MODE_DESKTOP
            } else {
                GeckoSessionSettings.VIEWPORT_MODE_MOBILE
            }
            session.reload(GeckoSession.LOAD_FLAGS_BYPASS_CACHE)
        }
        getTabById(tabId)?.let { persistNormalTabAsync(it) }
        return nextDesktop
    }

    /**
     * Hibernates all background tabs immediately (e.g., onTrimMemory low-RAM pressure).
     * Active tab remains completely untouched.
     */
    fun hibernateBackgroundTabs() {
        val activeId = _state.value.activeTabId
        _state.value.tabs.forEach { tab ->
            if (tab.id != activeId && tab.session != null) {
                hibernateTab(tab)
            }
        }
    }

    private fun enforceLiveTabLimit() {
        val activeId = _state.value.activeTabId
        val liveTabs = _state.value.tabs.filter { it.session != null }
        if (liveTabs.size <= MAX_LIVE_TABS) return

        val candidatesToHibernate = liveTabs
            .filter { it.id != activeId }
            .sortedBy { it.lastAccessedAt }

        var excess = liveTabs.size - MAX_LIVE_TABS
        for (candidate in candidatesToHibernate) {
            if (excess <= 0) break
            hibernateTab(candidate)
            excess--
        }
    }

    private fun hibernateTab(tab: BrowserTab) {
        val liveSession = tab.session ?: return
        clearWebExtensionActiveFlag(liveSession)
        liveSession.setActive(false)
        liveSession.setPriorityHint(GeckoSession.PRIORITY_DEFAULT)
        liveSession.close()
        tab.session = null
        // Refresh state flow so TabSwitcher reflects hibernated badge if open
        _state.value = _state.value.copy(tabs = _state.value.tabs.toList())
    }

    private fun demoteBackgroundTabs(exceptTabId: String) {
        _state.value.tabs.forEach { tab ->
            if (tab.id != exceptTabId) {
                tab.session?.let { applyBackgroundPriority(it) }
            }
        }
    }

    private fun applyActivePriority(session: GeckoSession) {
        session.setActive(true)
        session.setPriorityHint(GeckoSession.PRIORITY_HIGH)
        syncWebExtensionActiveTab(session)
    }

    private fun applyBackgroundPriority(session: GeckoSession) {
        clearWebExtensionActiveFlag(session)
        session.setActive(false)
        session.setPriorityHint(GeckoSession.PRIORITY_DEFAULT)
    }

    private fun clearWebExtensionActiveFlag(session: GeckoSession) {
        if (session.isOpen) {
            runCatching {
                runtimeProvider.getOrCreateRuntime().webExtensionController.setTabActive(session, false)
            }
        }
        if (activeWebExtensionSession === session) {
            activeWebExtensionSession = null
        }
    }

    private fun updateTabInList(tabId: String, transform: (BrowserTab) -> BrowserTab) {
        val current = _state.value
        val updatedList = current.tabs.map { tab ->
            if (tab.id == tabId) {
                val next = transform(tab)
                next.session = tab.session
                if (next.cachedSessionState == null) {
                    next.cachedSessionState = tab.cachedSessionState
                }
                next
            } else {
                tab
            }
        }
        _state.value = current.copy(tabs = updatedList)
    }

    private fun persistNormalTabAsync(tab: BrowserTab) {
        if (tab.isPrivate) return
        val index = _state.value.tabs.filter { !it.isPrivate }.indexOfFirst { it.id == tab.id }
            .coerceAtLeast(0)
        scope.launch {
            repository.saveTab(
                SavedTabEntity(
                    tabId = tab.id,
                    url = tab.url,
                    title = tab.title,
                    isDesktopMode = tab.isDesktopMode,
                    sessionStateJson = tab.sessionStateJson,
                    lastAccessedAt = tab.lastAccessedAt,
                    position = index
                )
            )
        }
    }
}

package com.example.core

import org.mozilla.geckoview.GeckoSession

/**
 * Lightweight tab representation supporting Tab Hibernation & Lazy Restore.
 * When hibernated, [session] is null while [url], [title], and [sessionState] remain in memory/Room.
 */
data class BrowserTab(
    val id: String,
    val url: String = "about:blank",
    val title: String = "",
    val isPrivate: Boolean = false,
    val isDesktopMode: Boolean = false,
    val isSecure: Boolean = false,
    val securityHost: String = "",
    val canGoBack: Boolean = false,
    val canGoForward: Boolean = false,
    val progress: Int = 0,
    val isLoading: Boolean = false,
    val lastAccessedAt: Long = System.currentTimeMillis(),
    val sessionStateJson: String? = null,
    @Transient var session: GeckoSession? = null,
    @Transient var cachedSessionState: GeckoSession.SessionState? = null
) {
    val isHibernated: Boolean
        get() = session == null
}

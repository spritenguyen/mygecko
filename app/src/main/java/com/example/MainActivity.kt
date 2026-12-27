package com.example

import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.util.Rational
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.core.BrowserTab
import com.example.core.ExtensionInstallPromptRequest
import com.example.core.TabManager
import com.example.core.UBlockStatus
import com.example.data.BrowserSettings
import com.example.databinding.ActivityMainBinding
import com.example.security.DownloadHelper
import com.example.security.DownloadResult
import com.example.security.UrlSecurityHelper
import com.example.ui.BookmarksActivity
import com.example.ui.BrowserPromptDelegate
import com.example.ui.ExtensionPopupDialog
import com.example.ui.MainMenuSheet
import com.example.ui.SettingsActivity
import com.example.ui.TabSwitcherSheet
import com.example.ui.UserscriptInstallDialog
import com.example.ui.UserscriptsActivity
import com.example.userscript.ScriptInstallResult
import com.example.userscript.UserscriptMenuCommand
import com.example.userscript.UserscriptParser
import com.example.video.VideoPlaybackState
import com.example.video.VideoPlayerHudController
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.WebRequestError
import org.mozilla.geckoview.WebExtension
import org.mozilla.geckoview.WebResponse
import kotlin.math.roundToInt

/**
 * Main 120Hz One UI GeckoView host activity:
 * - Zero-flash AMOLED coverUntilFirstPaint()
 * - Pure GPU translationY + setDynamicToolbarMaxHeight() + setVerticalClipping() (never resizes GeckoView)
 * - RenderThread scaleX/alpha progress indicator
 * - Anti-URL-spoofing address bar updated exclusively from NavigationDelegate.onLocationChange
 * - Zero-leak Private Mode (FLAG_SECURE + no history + memory wipe)
 * - Fullscreen video with WindowInsetsControllerCompat + landscape orientation management
 * - Hardened external intent & download confirmation dialogs
 */
class MainActivity : AppCompatActivity(),
    TabSwitcherSheet.Listener,
    MainMenuSheet.Listener {

    private lateinit var binding: ActivityMainBinding
    private lateinit var app: BrowserApplication

    private var currentSettings = BrowserSettings()
    private var attachedTabId: String? = null
    private var uBlockBannerDismissed = false

    // 120Hz GPU Dynamic Toolbar & Safe-Area Status Bar state
    private var toolbarHeightPx = 0
    private var currentToolbarOffsetPx = 0f
    private var lastScrollY = 0
    private var isImeVisible = false
    private var isFullscreen = false
    private var isCssFallbackFullscreen = false
    private var orientationBeforeFullscreen = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED

    // Native Video Player (Samsung Video Assistant style) & PiP state
    private lateinit var videoPlayerHudController: VideoPlayerHudController
    private var lastFabVideoId: String? = null
    private val fabShrinkHandler = Handler(Looper.getMainLooper())
    private val shrinkVideoFabRunnable = Runnable {
        if (binding.btnVideoAssistantFab.visibility == View.VISIBLE) {
            binding.btnVideoAssistantFab.shrink()
        }
    }

    private val pipActionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                ACTION_PIP_REWIND -> app.videoAssistantBridge.sendSeekBy(-10.0)
                ACTION_PIP_PLAY_PAUSE -> app.videoAssistantBridge.sendTogglePlay()
                ACTION_PIP_FORWARD -> app.videoAssistantBridge.sendSeekBy(10.0)
            }
        }
    }

    // Samsung / Cutout safe-area insets & optional auto-hide status bar state
    private var topSafeInsetPx = 0
    private var leftSafeInsetPx = 0
    private var rightSafeInsetPx = 0
    private var isStatusBarAutoHidden = false
    private var statusBarScrollAccum = 0
    private val bypassedUserscriptUrls = mutableSetOf<String>()

    // Pending SAF file upload callback
    private var pendingFileCallback: ((List<Uri>) -> Unit)? = null

    private val openSingleDocumentLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        val cb = pendingFileCallback
        pendingFileCallback = null
        cb?.invoke(if (uri != null) listOf(uri) else emptyList())
    }

    private val openMultipleDocumentsLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        val cb = pendingFileCallback
        pendingFileCallback = null
        cb?.invoke(uris)
    }

    private val bookmarksLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            val url = result.data?.getStringExtra(BookmarksActivity.EXTRA_SELECTED_URL)
            if (!url.isNullOrBlank()) {
                loadUrlInActiveTab(url)
            }
        }
    }

    private val settingsLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK &&
            result.data?.getBooleanExtra(SettingsActivity.EXTRA_OPEN_UBLOCK_DASHBOARD, false) == true
        ) {
            openUBlockDashboardOrInstall()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        app = application as BrowserApplication
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        syncSystemBarAppearance()
        setupVideoAssistant()
        setupWindowInsets()
        setupProgressBarPivot()
        setupBottomBarListeners()
        setupFindInPageListeners()
        setupBackNavigation()
        wireCoreCallbacks()

        // Ensure single active tab immediately for crisp first-frame paint
        val incomingUrl = extractSafeIntentUrl(intent)
        val activeTab = app.tabManager.ensureInitialTab(incomingUrl)
        attachTabToGeckoView(activeTab)

        observeAppFlows()

        // Defer non-critical background work (uBlock + Native Userscript Engine + lazy background tab restore)
        // until AFTER the first frame draws for instantaneous Cold Start.
        window.decorView.post {
            app.extensionManager.initializeAsync()
            app.userscriptEngine.initializeAsync()
            app.tabManager.restoreSavedTabsLazily { restoredActiveTab ->
                attachTabToGeckoView(restoredActiveTab)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val incomingUrl = extractSafeIntentUrl(intent)
        if (!incomingUrl.isNullOrBlank()) {
            val newTab = app.tabManager.createTab(url = incomingUrl, isPrivate = false, select = true)
            attachTabToGeckoView(newTab)
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyCanvasCoverColor()
        syncSystemBarAppearance()
        ViewCompat.requestApplyInsets(binding.rootContainer)
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (currentSettings.videoAssistantEnabled &&
            isFullscreen &&
            !isInPictureInPictureMode &&
            app.videoAssistantBridge.state.value.isPlaying
        ) {
            enterVideoPipMode()
        }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        videoPlayerHudController.setPipMode(isInPictureInPictureMode)
        if (isInPictureInPictureMode) {
            hideVideoAssistantFab()
            binding.bottomBarContainer.visibility = View.GONE
            binding.statusBarScrim.visibility = View.GONE
            binding.uBlockBanner.visibility = View.GONE
            binding.findInPageBar.visibility = View.GONE
        } else {
            if (!isFullscreen) {
                binding.bottomBarContainer.visibility = View.VISIBLE
            }
            applyGeckoViewportInsets()
            updateVideoAssistantFab(app.videoAssistantBridge.state.value)
        }
    }

    override fun onDestroy() {
        fabShrinkHandler.removeCallbacks(shrinkVideoFabRunnable)
        runCatching { unregisterReceiver(pipActionReceiver) }
        if (::videoPlayerHudController.isInitialized) {
            videoPlayerHudController.hide(restoreWebControls = false)
        }
        binding.geckoView.releaseSession()
        super.onDestroy()
    }

    // --- Window Insets, Samsung Camera Cutout Safe Area & 120Hz Dynamic Chrome ---

    private fun syncSystemBarAppearance() {
        val isNight = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.isAppearanceLightStatusBars = !isNight
        controller.isAppearanceLightNavigationBars = !isNight
    }

    private fun setupWindowInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootContainer) { _, insets ->
            val stableSysBars = insets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.systemBars())
            val visibleSysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val cutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
            val imeInsets = insets.getInsets(WindowInsetsCompat.Type.ime())
            isImeVisible = insets.isVisible(WindowInsetsCompat.Type.ime())

            // True safe-area insets: prevents overlap with status bar & Samsung camera cutout in all modes
            topSafeInsetPx = maxOf(stableSysBars.top, cutout.top)
            leftSafeInsetPx = maxOf(visibleSysBars.left, cutout.left)
            rightSafeInsetPx = maxOf(visibleSysBars.right, cutout.right)

            // Update top status bar scrim height only when changed
            val scrimLp = binding.statusBarScrim.layoutParams
            if (scrimLp.height != topSafeInsetPx) {
                scrimLp.height = topSafeInsetPx
                binding.statusBarScrim.layoutParams = scrimLp
            }

            // Top inset for Find-in-Page bar
            binding.findInPageBar.translationY = topSafeInsetPx.toFloat()

            // Bottom inset for Bottom Bar (respects both gesture nav bar, landscape cutout, and IME keyboard)
            val bottomPadding = maxOf(visibleSysBars.bottom, imeInsets.bottom)
            binding.bottomBarContainer.setPadding(
                leftSafeInsetPx,
                0,
                rightSafeInsetPx,
                bottomPadding
            )

            if (isImeVisible) {
                resetToolbarVisible(animate = false)
                setStatusBarAutoHidden(false, animate = false)
            }

            applyGeckoViewportInsets()
            insets
        }

        binding.bottomBarContainer.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            val newHeight = bottom - top
            val oldHeight = oldBottom - oldTop
            if (newHeight > 0 && newHeight != oldHeight) {
                toolbarHeightPx = newHeight
                if (!isFullscreen) {
                    binding.geckoView.setDynamicToolbarMaxHeight(toolbarHeightPx)
                    syncVerticalClipping()
                }
            }
        }
    }

    /**
     * Keeps GeckoView strictly below the status bar and camera cutout by default (zero overlap on Samsung).
     * Only expands to top edge when Fullscreen video OR discrete Auto-Hide Status Bar state is active.
     */
    private fun applyGeckoViewportInsets() {
        val fullBleed = isFullscreen || isInPictureInPictureMode
        val desiredTop = when {
            fullBleed -> 0
            currentSettings.autoHideStatusBar && isStatusBarAutoHidden -> 0
            else -> topSafeInsetPx
        }
        val desiredLeft = if (fullBleed) 0 else leftSafeInsetPx
        val desiredRight = if (fullBleed) 0 else rightSafeInsetPx

        val lp = binding.geckoView.layoutParams as? ViewGroup.MarginLayoutParams
        if (lp != null &&
            (lp.topMargin != desiredTop || lp.leftMargin != desiredLeft || lp.rightMargin != desiredRight)
        ) {
            lp.topMargin = desiredTop
            lp.leftMargin = desiredLeft
            lp.rightMargin = desiredRight
            binding.geckoView.layoutParams = lp
        }

        if (fullBleed || topSafeInsetPx <= 0) {
            binding.statusBarScrim.visibility = View.GONE
        } else {
            binding.statusBarScrim.visibility = View.VISIBLE
            if (!currentSettings.autoHideStatusBar || !isStatusBarAutoHidden) {
                binding.statusBarScrim.animate().cancel()
                binding.statusBarScrim.translationY = 0f
            }
        }
    }

    private fun applyStatusBarScrollDelta(deltaY: Int, scrollY: Int) {
        if (!currentSettings.autoHideStatusBar || isFullscreen || isImeVisible || topSafeInsetPx <= 0) {
            return
        }
        if (scrollY <= 12) {
            statusBarScrollAccum = 0
            setStatusBarAutoHidden(false, animate = true)
            return
        }
        val density = resources.displayMetrics.density
        val hideThreshold = maxOf((topSafeInsetPx * 1.6f).roundToInt(), (56 * density).roundToInt())
        val showThreshold = (36 * density).roundToInt()

        if (deltaY > 0) {
            statusBarScrollAccum = if (statusBarScrollAccum < 0) deltaY else statusBarScrollAccum + deltaY
            if (!isStatusBarAutoHidden && statusBarScrollAccum >= hideThreshold && scrollY > topSafeInsetPx) {
                statusBarScrollAccum = 0
                setStatusBarAutoHidden(true, animate = true)
            }
        } else if (deltaY < 0) {
            statusBarScrollAccum = if (statusBarScrollAccum > 0) deltaY else statusBarScrollAccum + deltaY
            if (isStatusBarAutoHidden && statusBarScrollAccum <= -showThreshold) {
                statusBarScrollAccum = 0
                setStatusBarAutoHidden(false, animate = true)
            }
        }
    }

    private fun setStatusBarAutoHidden(hidden: Boolean, animate: Boolean = true) {
        if (isFullscreen) return
        val targetHidden = hidden && currentSettings.autoHideStatusBar && topSafeInsetPx > 0
        if (isStatusBarAutoHidden == targetHidden && !targetHidden) {
            applyGeckoViewportInsets()
            return
        }
        if (isStatusBarAutoHidden == targetHidden) return
        isStatusBarAutoHidden = targetHidden

        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (targetHidden) {
            controller.hide(WindowInsetsCompat.Type.statusBars())
        } else {
            controller.show(WindowInsetsCompat.Type.statusBars())
        }

        val targetScrimY = if (targetHidden) -topSafeInsetPx.toFloat() else 0f
        if (animate) {
            binding.statusBarScrim.animate()
                .translationY(targetScrimY)
                .setDuration(160L)
                .start()
        } else {
            binding.statusBarScrim.animate().cancel()
            binding.statusBarScrim.translationY = targetScrimY
        }
        applyGeckoViewportInsets()
    }

    private fun setupProgressBarPivot() {
        binding.progressBarView.pivotX = 0f
        binding.progressBarView.scaleX = 0f
        binding.progressBarView.alpha = 0f
    }

    private fun applyToolbarScrollDelta(deltaY: Int) {
        if (!currentSettings.dynamicToolbar || isImeVisible || isFullscreen || toolbarHeightPx <= 0) {
            return
        }
        val nextOffset = (currentToolbarOffsetPx + deltaY)
            .coerceIn(0f, toolbarHeightPx.toFloat())
        if (nextOffset != currentToolbarOffsetPx) {
            currentToolbarOffsetPx = nextOffset
            binding.bottomBarContainer.translationY = currentToolbarOffsetPx
            binding.btnVideoAssistantFab.translationY = currentToolbarOffsetPx
            syncVerticalClipping()
        }
    }

    private fun resetToolbarVisible(animate: Boolean = true) {
        currentToolbarOffsetPx = 0f
        if (animate) {
            binding.bottomBarContainer.animate()
                .translationY(0f)
                .setDuration(150L)
                .start()
            binding.btnVideoAssistantFab.animate()
                .translationY(0f)
                .setDuration(150L)
                .start()
        } else {
            binding.bottomBarContainer.translationY = 0f
            binding.btnVideoAssistantFab.translationY = 0f
        }
        syncVerticalClipping()
    }

    private fun syncVerticalClipping() {
        if (isFullscreen || toolbarHeightPx <= 0) {
            binding.geckoView.setVerticalClipping(0)
            return
        }
        val visibleToolbarHeight = (toolbarHeightPx - currentToolbarOffsetPx).roundToInt().coerceAtLeast(0)
        binding.geckoView.setVerticalClipping(-visibleToolbarHeight)
    }

    // --- UI Listeners ---

    private fun setupBottomBarListeners() {
        binding.etUrlBar.setOnEditorActionListener { v, actionId, event ->
            val isGo = actionId == EditorInfo.IME_ACTION_GO ||
                actionId == EditorInfo.IME_ACTION_SEARCH ||
                (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            if (isGo) {
                val input = v.text?.toString().orEmpty()
                val normalized = UrlSecurityHelper.normalizeInput(input, currentSettings.searchEngine)
                hideKeyboard()
                binding.etUrlBar.clearFocus()
                loadUrlInActiveTab(normalized)
                true
            } else {
                false
            }
        }

        binding.etUrlBar.setOnFocusChangeListener { _, hasFocus ->
            val tab = app.tabManager.getActiveTab() ?: return@setOnFocusChangeListener
            if (hasFocus) {
                setStatusBarAutoHidden(false, animate = true)
                val raw = tab.url.takeUnless { it == "about:blank" }.orEmpty()
                binding.etUrlBar.setText(raw)
                binding.etUrlBar.selectAll()
            } else {
                updateAddressBarDisplay(tab)
            }
        }

        binding.btnSecurity.setOnClickListener {
            val tab = app.tabManager.getActiveTab() ?: return@setOnClickListener
            val host = tab.securityHost.ifBlank { UrlSecurityHelper.extractHost(tab.url) }
            val msg = when {
                tab.url.startsWith("moz-extension://") -> "Trang tiện ích mở rộng cục bộ (uBlock Origin)"
                tab.isSecure -> "Kết nối HTTPS được mã hóa an toàn tới $host"
                UrlSecurityHelper.isHttpInsecure(tab.url) -> "Cảnh báo: Kết nối HTTP không được mã hóa ($host)"
                else -> "Trang nội bộ hoặc chưa xác minh chứng chỉ"
            }
            Snackbar.make(binding.rootContainer, msg, Snackbar.LENGTH_SHORT)
                .setAnchorView(binding.bottomBarContainer)
                .show()
        }

        binding.btnReloadStop.setOnClickListener {
            val tab = app.tabManager.getActiveTab() ?: return@setOnClickListener
            val session = tab.session ?: return@setOnClickListener
            if (tab.isLoading) session.stop() else session.reload()
        }

        binding.btnShield.setOnClickListener {
            app.extensionManager.triggerShieldAction(app.tabManager.getActiveTab()?.session)
        }

        binding.btnShield.setOnLongClickListener { view ->
            view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            openUBlockDashboardOrInstall()
            true
        }

        binding.btnBannerInstall.setOnClickListener {
            app.extensionManager.installUBlockOrigin()
        }

        binding.btnBannerDismiss.setOnClickListener {
            uBlockBannerDismissed = true
            binding.uBlockBanner.visibility = View.GONE
        }

        binding.btnBack.setOnClickListener {
            val tab = app.tabManager.getActiveTab()
            if (tab?.canGoBack == true) {
                tab.session?.goBack()
            }
        }

        binding.btnForward.setOnClickListener {
            val tab = app.tabManager.getActiveTab()
            if (tab?.canGoForward == true) {
                tab.session?.goForward()
            }
        }

        binding.btnQuickNewTab.setOnClickListener {
            val activeIsPrivate = app.tabManager.getActiveTab()?.isPrivate == true
            val newTab = app.tabManager.createTab(
                url = "about:blank",
                isPrivate = activeIsPrivate,
                select = true
            )
            attachTabToGeckoView(newTab)
            binding.etUrlBar.requestFocus()
            showKeyboard(binding.etUrlBar)
        }

        binding.btnTabSwitcher.setOnClickListener {
            TabSwitcherSheet().show(supportFragmentManager, TabSwitcherSheet.TAG)
        }

        binding.btnMenu.setOnClickListener {
            val tab = app.tabManager.getActiveTab() ?: return@setOnClickListener
            lifecycleScope.launch {
                val bookmarked = app.repository.isBookmarked(tab.url)
                MainMenuSheet.newInstance(
                    isDesktop = tab.isDesktopMode,
                    isBookmarked = bookmarked
                ).show(supportFragmentManager, MainMenuSheet.TAG)
            }
        }

        binding.btnVideoAssistantFab.setOnClickListener {
            app.videoAssistantBridge.sendEnterFullscreen()
        }
    }

    private fun setupFindInPageListeners() {
        binding.etFindQuery.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val query = s?.toString().orEmpty()
                runFindInPage(query, flags = 0)
            }

            override fun afterTextChanged(s: Editable?) = Unit
        })

        binding.btnFindNext.setOnClickListener {
            runFindInPage(binding.etFindQuery.text?.toString().orEmpty(), flags = 0)
        }

        binding.btnFindPrev.setOnClickListener {
            runFindInPage(
                binding.etFindQuery.text?.toString().orEmpty(),
                flags = GeckoSession.FINDER_FIND_BACKWARDS
            )
        }

        binding.btnFindClose.setOnClickListener {
            closeFindInPage()
        }
    }

    private fun runFindInPage(query: String, flags: Int) {
        val session = app.tabManager.getActiveTab()?.session ?: return
        if (query.isBlank()) {
            session.finder.clear()
            binding.tvFindCount.text = ""
            return
        }
        session.finder.find(query, flags).accept(
            { result ->
                runOnUiThread {
                    if (result != null && result.total > 0) {
                        binding.tvFindCount.text = "${result.current}/${result.total}"
                    } else {
                        binding.tvFindCount.text = "0/0"
                    }
                }
            },
            { _ -> }
        )
    }

    private fun closeFindInPage() {
        binding.findInPageBar.visibility = View.GONE
        binding.etFindQuery.setText("")
        binding.tvFindCount.text = ""
        app.tabManager.getActiveTab()?.session?.finder?.clear()
        hideKeyboard()
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    videoPlayerHudController.isScreenLocked -> {
                        binding.videoPlayerHud.btnUnlockScreen.visibility = View.VISIBLE
                    }
                    isFullscreen -> {
                        exitActiveVideoFullscreen()
                    }
                    binding.findInPageBar.visibility == View.VISIBLE -> {
                        closeFindInPage()
                    }
                    binding.etUrlBar.hasFocus() -> {
                        binding.etUrlBar.clearFocus()
                        hideKeyboard()
                    }
                    app.tabManager.getActiveTab()?.canGoBack == true -> {
                        app.tabManager.getActiveTab()?.session?.goBack()
                    }
                    else -> {
                        moveTaskToBack(true)
                    }
                }
            }
        })
    }

    // --- Core Callbacks & Delegates ---

    private fun wireCoreCallbacks() {
        app.tabManager.sessionBinder = { tab, session ->
            bindDelegates(tab.id, session)
        }

        app.tabManager.onAllPrivateTabsClosed = {
            runOnUiThread {
                Toast.makeText(this, R.string.msg_private_wiped, Toast.LENGTH_SHORT).show()
            }
        }

        app.extensionManager.liveSessionsProvider = {
            app.tabManager.getLiveSessions()
        }

        app.userscriptEngine.liveSessionsProvider = {
            app.tabManager.getLiveSessions()
        }

        app.extensionManager.onRequestInstallConfirmation = { req ->
            runOnUiThread { showExtensionInstallConfirmation(req) }
        }

        app.extensionManager.onOpenExtensionPopup = { popupSession ->
            runOnUiThread {
                val existing = supportFragmentManager.findFragmentByTag(ExtensionPopupDialog.TAG)
                    as? ExtensionPopupDialog
                existing?.dismissAllowingStateLoss()
                val dialog = ExtensionPopupDialog()
                dialog.attachPopupSession(popupSession)
                dialog.show(supportFragmentManager, ExtensionPopupDialog.TAG)
            }
        }

        app.extensionManager.onPopupFallbackNotice = { msg ->
            runOnUiThread {
                Snackbar.make(binding.rootContainer, msg, Snackbar.LENGTH_SHORT)
                    .setAnchorView(binding.bottomBarContainer)
                    .show()
            }
        }

        app.extensionManager.onOpenExtensionTab = { url ->
            val targetUrl = url ?: "about:blank"
            val newTab = app.tabManager.createTab(
                url = targetUrl,
                isPrivate = false,
                select = true
            )
            runOnUiThread { attachTabToGeckoView(newTab) }
            app.tabManager.ensureLiveSession(newTab, loadIfFresh = false)
        }

        app.userscriptEngine.onOpenTab = { url, active ->
            runOnUiThread {
                val parentPrivate = app.tabManager.getActiveTab()?.isPrivate == true
                val newTab = app.tabManager.createTab(
                    url = url,
                    isPrivate = parentPrivate,
                    select = active
                )
                if (active) {
                    attachTabToGeckoView(newTab)
                } else {
                    app.tabManager.ensureLiveSession(newTab, loadIfFresh = true)
                }
            }
        }

        app.userscriptEngine.onShowNotification = { title, text ->
            runOnUiThread {
                val msg = if (text.isNotBlank()) "$title: $text" else title
                Snackbar.make(binding.rootContainer, msg, Snackbar.LENGTH_LONG)
                    .setAnchorView(binding.bottomBarContainer)
                    .show()
            }
        }

        app.videoAssistantBridge.onCssFallbackFullscreenChanged = { enterCssFs ->
            runOnUiThread {
                if (enterCssFs && !isFullscreen) {
                    handleFullscreen(true, isCssFallback = true)
                } else if (!enterCssFs && isFullscreen && isCssFallbackFullscreen) {
                    handleFullscreen(false, isCssFallback = true)
                }
            }
        }
    }

    private fun bindDelegates(tabId: String, session: GeckoSession) {
        val promptDelegate = BrowserPromptDelegate(
            context = this,
            currentUrlProvider = { app.tabManager.getTabById(tabId)?.url.orEmpty() },
            onLaunchFilePicker = { mimeTypes, allowMultiple, callback ->
                pendingFileCallback = callback
                if (allowMultiple) {
                    openMultipleDocumentsLauncher.launch(mimeTypes)
                } else {
                    openSingleDocumentLauncher.launch(mimeTypes)
                }
            }
        )
        session.promptDelegate = promptDelegate

        session.navigationDelegate = object : GeckoSession.NavigationDelegate {
            override fun onLocationChange(
                session: GeckoSession,
                url: String?,
                perms: MutableList<GeckoSession.PermissionDelegate.ContentPermission>,
                hasUserGesture: Boolean
            ) {
                val safeUrl = url.orEmpty()
                val oldHost = UrlSecurityHelper.extractHost(app.tabManager.getTabById(tabId)?.url)
                val newHost = UrlSecurityHelper.extractHost(safeUrl)
                if (oldHost != newHost) {
                    promptDelegate.resetPageDialogState(oldHost)
                }

                app.tabManager.updateTabMetadata(tabId) { tab ->
                    tab.copy(url = safeUrl)
                }
                if (tabId == attachedTabId) {
                    app.userscriptEngine.onActiveTabUrlChanged(safeUrl)
                }

                val currentTab = app.tabManager.getTabById(tabId)
                if (currentTab != null && !currentTab.isPrivate && currentSettings.saveHistory) {
                    lifecycleScope.launch {
                        app.repository.recordHistory(currentTab.title, safeUrl)
                    }
                }
            }

            override fun onCanGoBack(session: GeckoSession, canGoBack: Boolean) {
                app.tabManager.updateTabMetadata(tabId) { it.copy(canGoBack = canGoBack) }
            }

            override fun onCanGoForward(session: GeckoSession, canGoForward: Boolean) {
                app.tabManager.updateTabMetadata(tabId) { it.copy(canGoForward = canGoForward) }
            }

            override fun onLoadRequest(
                session: GeckoSession,
                request: GeckoSession.NavigationDelegate.LoadRequest
            ): GeckoResult<AllowOrDeny> {
                val uri = request.uri
                if (UserscriptParser.isUserScriptUrl(uri) && !bypassedUserscriptUrls.remove(uri)) {
                    runOnUiThread { interceptAndPromptUserscriptUrl(uri, session) }
                    return GeckoResult.fromValue(AllowOrDeny.DENY)
                }
                if (UrlSecurityHelper.isInternalAllowedUrl(uri)) {
                    return GeckoResult.fromValue(AllowOrDeny.ALLOW)
                }
                if (UrlSecurityHelper.isExternalAppScheme(uri)) {
                    runOnUiThread { promptExternalAppNavigation(uri) }
                    return GeckoResult.fromValue(AllowOrDeny.DENY)
                }
                // Block dangerous schemes (javascript:, data:, file:, content:)
                return GeckoResult.fromValue(AllowOrDeny.DENY)
            }

            override fun onNewSession(session: GeckoSession, uri: String): GeckoResult<GeckoSession> {
                val parentPrivate = app.tabManager.getTabById(tabId)?.isPrivate == true
                val newTab = app.tabManager.createTab(
                    url = uri,
                    isPrivate = parentPrivate,
                    select = true
                )
                val newSession = app.tabManager.ensureLiveSession(newTab, loadIfFresh = false)
                runOnUiThread { attachTabToGeckoView(newTab) }
                return GeckoResult.fromValue(newSession)
            }

            override fun onLoadError(
                session: GeckoSession,
                uri: String?,
                error: WebRequestError
            ): GeckoResult<String>? {
                // Security Hardening: NEVER bypass SSL/TLS errors; let Gecko display its safe error page.
                return null
            }
        }

        session.progressDelegate = object : GeckoSession.ProgressDelegate {
            override fun onPageStart(session: GeckoSession, url: String) {
                app.tabManager.updateTabMetadata(tabId) {
                    it.copy(isLoading = true, progress = 10)
                }
                if (url.isNotBlank()) {
                    app.userscriptEngine.clearPageStateForUrl(url)
                }
                if (tabId == attachedTabId) {
                    runOnUiThread {
                        app.videoAssistantBridge.clearActiveVideo()
                        if (isFullscreen && isCssFallbackFullscreen) {
                            handleFullscreen(false, isCssFallback = true)
                        }
                        lastScrollY = 0
                        statusBarScrollAccum = 0
                        resetToolbarVisible(animate = true)
                        setStatusBarAutoHidden(false, animate = true)
                        animateProgress(10, isLoading = true)
                    }
                }
            }

            override fun onPageStop(session: GeckoSession, success: Boolean) {
                app.tabManager.updateTabMetadata(tabId) {
                    it.copy(isLoading = false, progress = 100)
                }
                if (tabId == attachedTabId) {
                    runOnUiThread { animateProgress(100, isLoading = false) }
                }
            }

            override fun onProgressChange(session: GeckoSession, progress: Int) {
                if (tabId == attachedTabId) {
                    runOnUiThread { animateProgress(progress, isLoading = progress < 100) }
                }
            }

            override fun onSecurityChange(
                session: GeckoSession,
                securityInfo: GeckoSession.ProgressDelegate.SecurityInformation
            ) {
                app.tabManager.updateTabMetadata(tabId) {
                    it.copy(
                        isSecure = securityInfo.isSecure,
                        securityHost = securityInfo.host.orEmpty()
                    )
                }
            }

            override fun onSessionStateChange(
                session: GeckoSession,
                sessionState: GeckoSession.SessionState
            ) {
                app.tabManager.updateSessionState(tabId, sessionState)
            }
        }

        session.contentDelegate = object : GeckoSession.ContentDelegate {
            override fun onTitleChange(session: GeckoSession, title: String?) {
                val cleanTitle = title.orEmpty()
                app.tabManager.updateTabMetadata(tabId) { it.copy(title = cleanTitle) }
            }

            override fun onFullScreen(session: GeckoSession, fullScreen: Boolean) {
                if (tabId != attachedTabId) return
                runOnUiThread { handleFullscreen(fullScreen) }
            }

            override fun onExternalResponse(session: GeckoSession, response: WebResponse) {
                val meta = DownloadHelper.extractMetadata(response)
                if (UserscriptParser.isUserScriptUrl(response.uri) ||
                    meta.fileName.endsWith(".user.js", ignoreCase = true)
                ) {
                    runOnUiThread { handleUserscriptExternalResponse(response, meta) }
                    return
                }
                runOnUiThread { confirmAndStartDownload(response, meta) }
            }

            override fun onCrash(session: GeckoSession) {
                recoverCrashedTab(tabId)
            }

            override fun onKill(session: GeckoSession) {
                recoverCrashedTab(tabId)
            }
        }

        session.scrollDelegate = object : GeckoSession.ScrollDelegate {
            override fun onScrollChanged(session: GeckoSession, scrollX: Int, scrollY: Int) {
                if (tabId != attachedTabId) return
                val deltaY = scrollY - lastScrollY
                lastScrollY = scrollY
                if (kotlin.math.abs(deltaY) < 4) return
                if (currentSettings.dynamicToolbar) {
                    applyToolbarScrollDelta(deltaY)
                }
                if (currentSettings.autoHideStatusBar) {
                    applyStatusBarScrollDelta(deltaY, scrollY)
                }
            }
        }

        app.extensionManager.attachToSession(session)
        app.userscriptEngine.attachToSession(session)
    }

    private fun recoverCrashedTab(tabId: String) {
        val tab = app.tabManager.getTabById(tabId) ?: return
        tab.session?.close()
        tab.session = null
        if (tabId == attachedTabId) {
            runOnUiThread {
                val freshSession = app.tabManager.ensureLiveSession(tab, loadIfFresh = true)
                applyCanvasCoverColor()
                binding.geckoView.setSession(freshSession)
            }
        }
    }

    // --- Tab Attachment, Zero-Flash & FLAG_SECURE ---

    private fun attachTabToGeckoView(tab: BrowserTab) {
        val session = app.tabManager.ensureLiveSession(tab, loadIfFresh = true)
        app.extensionManager.attachToSession(session)
        app.userscriptEngine.attachToSession(session)
        app.tabManager.syncWebExtensionActiveTab(session)
        app.extensionManager.onActiveSessionChanged(session)

        if (binding.geckoView.session !== session) {
            applyCanvasCoverColor()
            binding.geckoView.setSession(session)
        }
        attachedTabId = tab.id
        app.videoAssistantBridge.clearActiveVideo()
        if (isFullscreen && isCssFallbackFullscreen) {
            handleFullscreen(false, isCssFallback = true)
        }
        lastScrollY = 0
        statusBarScrollAccum = 0
        resetToolbarVisible(animate = false)
        setStatusBarAutoHidden(false, animate = false)
        app.userscriptEngine.onActiveTabUrlChanged(tab.url)
        updateFlagSecure(isPrivate = tab.isPrivate)
        renderActiveTabChrome(tab)
    }

    private fun applyCanvasCoverColor() {
        val bgColor = ContextCompat.getColor(this, R.color.bg_canvas)
        binding.geckoView.coverUntilFirstPaint(bgColor)
    }

    private fun updateFlagSecure(isPrivate: Boolean) {
        if (isPrivate) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    // --- Reactive UI Rendering ---

    private fun observeAppFlows() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    app.settingsRepository.settingsFlow.collect { settings ->
                        currentSettings = settings
                        SettingsActivity.applyNightMode(settings.themeMode)
                        syncSystemBarAppearance()
                        app.runtimeProvider.applySettings(settings)
                        if (!settings.dynamicToolbar) {
                            resetToolbarVisible(animate = true)
                        }
                        if (!settings.autoHideStatusBar) {
                            setStatusBarAutoHidden(false, animate = true)
                        }
                        if (!settings.videoAssistantEnabled) {
                            hideVideoAssistantFab()
                            videoPlayerHudController.hide(restoreWebControls = true)
                        } else {
                            updateVideoAssistantFab(app.videoAssistantBridge.state.value)
                        }
                        applyGeckoViewportInsets()
                    }
                }
                launch {
                    app.tabManager.state.collect { state ->
                        val active = state.activeTab
                        val sameModeCount = if (active?.isPrivate == true) {
                            state.privateTabs.size
                        } else {
                            state.normalTabs.size
                        }
                        binding.tvTabCount.text = if (sameModeCount > 99) ":D" else sameModeCount.toString()
                        if (active != null && active.id == attachedTabId) {
                            renderActiveTabChrome(active)
                        }
                    }
                }
                launch {
                    app.extensionManager.status.collect { status ->
                        renderUBlockStatus(status)
                    }
                }
                launch {
                    app.videoAssistantBridge.state.collect { videoState ->
                        videoPlayerHudController.onVideoStateUpdated(videoState)
                        updateVideoAssistantFab(videoState)
                        if (isFullscreen &&
                            currentSettings.videoAssistantEnabled &&
                            !isInPictureInPictureMode &&
                            videoState.hasActiveVideo &&
                            !videoPlayerHudController.isActive
                        ) {
                            videoPlayerHudController.show(videoState)
                        }
                        if (isInPictureInPictureMode) {
                            runCatching { setPictureInPictureParams(buildPipParams(videoState)) }
                        }
                    }
                }
            }
        }
    }

    private fun renderActiveTabChrome(tab: BrowserTab) {
        updateFlagSecure(tab.isPrivate)
        binding.urlPillContainer.setBackgroundResource(
            if (tab.isPrivate) R.drawable.bg_url_pill_private else R.drawable.bg_url_pill
        )
        binding.etUrlBar.setHint(
            if (tab.isPrivate) R.string.hint_url_or_search_private else R.string.hint_url_or_search
        )

        if (!binding.etUrlBar.hasFocus()) {
            updateAddressBarDisplay(tab)
        }

        // Security icon indicator
        when {
            tab.isSecure -> {
                binding.btnSecurity.setImageResource(R.drawable.ic_lock)
                binding.btnSecurity.setColorFilter(ContextCompat.getColor(this, R.color.accent_shield_active))
            }
            UrlSecurityHelper.isHttpInsecure(tab.url) -> {
                binding.btnSecurity.setImageResource(R.drawable.ic_warning)
                binding.btnSecurity.setColorFilter(ContextCompat.getColor(this, R.color.accent_warning))
            }
            else -> {
                binding.btnSecurity.setImageResource(
                    if (tab.isPrivate) R.drawable.ic_private_mask else R.drawable.ic_public
                )
                binding.btnSecurity.setColorFilter(
                    ContextCompat.getColor(
                        this,
                        if (tab.isPrivate) R.color.accent_private else R.color.text_secondary
                    )
                )
            }
        }

        binding.btnReloadStop.setImageResource(
            if (tab.isLoading) R.drawable.ic_close else R.drawable.ic_refresh
        )
        binding.btnBack.isEnabled = tab.canGoBack
        binding.btnBack.alpha = if (tab.canGoBack) 1.0f else 0.35f
        binding.btnForward.isEnabled = tab.canGoForward
        binding.btnForward.alpha = if (tab.canGoForward) 1.0f else 0.35f
    }

    private fun updateAddressBarDisplay(tab: BrowserTab) {
        val hostColor = ContextCompat.getColor(this, R.color.text_primary)
        val mutedColor = ContextCompat.getColor(this, R.color.text_secondary)
        val formatted = UrlSecurityHelper.formatDisplayUrl(tab.url, hostColor, mutedColor)
        binding.etUrlBar.setText(formatted)
    }

    private fun animateProgress(progress: Int, isLoading: Boolean) {
        val fraction = (progress / 100f).coerceIn(0.05f, 1f)
        if (isLoading) {
            binding.progressBarView.animate()
                .alpha(1f)
                .scaleX(fraction)
                .setDuration(120L)
                .start()
        } else {
            binding.progressBarView.animate()
                .scaleX(1f)
                .alpha(0f)
                .setDuration(180L)
                .withEndAction { binding.progressBarView.scaleX = 0f }
                .start()
        }
    }

    private fun renderUBlockStatus(status: UBlockStatus) {
        when (status) {
            is UBlockStatus.Installed -> {
                binding.uBlockBanner.visibility = View.GONE
                binding.ivShieldIcon.setColorFilter(
                    ContextCompat.getColor(this, R.color.accent_shield_active)
                )
                if (status.badgeText.isNotBlank()) {
                    binding.tvShieldBadge.text = status.badgeText
                    binding.tvShieldBadge.visibility = View.VISIBLE
                } else {
                    binding.tvShieldBadge.visibility = View.GONE
                }
            }
            is UBlockStatus.Installing -> {
                binding.uBlockBanner.visibility = View.GONE
                binding.ivShieldIcon.setColorFilter(
                    ContextCompat.getColor(this, R.color.accent_primary)
                )
                binding.tvShieldBadge.visibility = View.GONE
                Snackbar.make(binding.rootContainer, R.string.ublock_installing, Snackbar.LENGTH_SHORT)
                    .setAnchorView(binding.bottomBarContainer)
                    .show()
            }
            is UBlockStatus.NotInstalled -> {
                binding.ivShieldIcon.setColorFilter(
                    ContextCompat.getColor(this, R.color.text_secondary)
                )
                binding.tvShieldBadge.visibility = View.GONE
                if (!uBlockBannerDismissed && !isFullscreen) {
                    binding.uBlockBanner.visibility = View.VISIBLE
                }
            }
            is UBlockStatus.Error -> {
                binding.ivShieldIcon.setColorFilter(
                    ContextCompat.getColor(this, R.color.accent_warning)
                )
                binding.tvShieldBadge.visibility = View.GONE
                Snackbar.make(binding.rootContainer, status.message, Snackbar.LENGTH_LONG)
                    .setAnchorView(binding.bottomBarContainer)
                    .show()
            }
            is UBlockStatus.Checking -> Unit
        }
    }

    // --- Native Video Assistant, Fullscreen Video & Picture-in-Picture ---

    private fun setupVideoAssistant() {
        videoPlayerHudController = VideoPlayerHudController(
            activity = this,
            binding = binding.videoPlayerHud,
            bridge = app.videoAssistantBridge,
            onRequestExitFullscreen = { exitActiveVideoFullscreen() },
            onRequestPip = { enterVideoPipMode() }
        )

        val pipFilter = IntentFilter().apply {
            addAction(ACTION_PIP_REWIND)
            addAction(ACTION_PIP_PLAY_PAUSE)
            addAction(ACTION_PIP_FORWARD)
        }
        ContextCompat.registerReceiver(
            this,
            pipActionReceiver,
            pipFilter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    private fun updateVideoAssistantFab(videoState: VideoPlaybackState) {
        val shouldShow = currentSettings.videoAssistantEnabled &&
            !isFullscreen &&
            !isInPictureInPictureMode &&
            !isImeVisible &&
            videoState.hasActiveVideo &&
            (videoState.isPlaying || videoState.currentTimeSec > 0.0)

        if (!shouldShow) {
            hideVideoAssistantFab()
            return
        }

        val isNewVideo = videoState.videoId != lastFabVideoId
        lastFabVideoId = videoState.videoId
        if (binding.btnVideoAssistantFab.visibility != View.VISIBLE) {
            binding.btnVideoAssistantFab.visibility = View.VISIBLE
            binding.btnVideoAssistantFab.extend()
            fabShrinkHandler.removeCallbacks(shrinkVideoFabRunnable)
            fabShrinkHandler.postDelayed(shrinkVideoFabRunnable, FAB_AUTO_SHRINK_MS)
        } else if (isNewVideo) {
            binding.btnVideoAssistantFab.extend()
            fabShrinkHandler.removeCallbacks(shrinkVideoFabRunnable)
            fabShrinkHandler.postDelayed(shrinkVideoFabRunnable, FAB_AUTO_SHRINK_MS)
        }
    }

    private fun hideVideoAssistantFab() {
        fabShrinkHandler.removeCallbacks(shrinkVideoFabRunnable)
        binding.btnVideoAssistantFab.visibility = View.GONE
    }

    private fun exitActiveVideoFullscreen() {
        if (isCssFallbackFullscreen) {
            app.videoAssistantBridge.sendExitFullscreen()
            handleFullscreen(false, isCssFallback = true)
        } else {
            app.tabManager.getActiveTab()?.session?.exitFullScreen()
            app.videoAssistantBridge.sendExitFullscreen()
        }
    }

    private fun handleFullscreen(enter: Boolean, isCssFallback: Boolean = false) {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        if (enter) {
            if (!isFullscreen) {
                orientationBeforeFullscreen = requestedOrientation
            }
            isFullscreen = true
            isCssFallbackFullscreen = isCssFallback
            hideVideoAssistantFab()
            binding.bottomBarContainer.visibility = View.GONE
            binding.uBlockBanner.visibility = View.GONE
            binding.findInPageBar.visibility = View.GONE
            binding.geckoView.setDynamicToolbarMaxHeight(0)
            binding.geckoView.setVerticalClipping(0)
            applyGeckoViewportInsets()
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())

            val videoState = app.videoAssistantBridge.state.value
            requestedOrientation = if (videoState.isVerticalVideo) {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            } else {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            }

            if (currentSettings.videoAssistantEnabled && (videoState.hasActiveVideo || isCssFallback)) {
                videoPlayerHudController.show(videoState)
            }
        } else {
            isFullscreen = false
            isCssFallbackFullscreen = false
            videoPlayerHudController.hide(restoreWebControls = true)
            isStatusBarAutoHidden = false
            statusBarScrollAccum = 0
            controller.show(WindowInsetsCompat.Type.systemBars())
            requestedOrientation = orientationBeforeFullscreen
            if (!isInPictureInPictureMode) {
                binding.bottomBarContainer.visibility = View.VISIBLE
            }
            if (toolbarHeightPx > 0) {
                binding.geckoView.setDynamicToolbarMaxHeight(toolbarHeightPx)
            }
            resetToolbarVisible(animate = false)
            applyGeckoViewportInsets()
            updateVideoAssistantFab(app.videoAssistantBridge.state.value)
        }
    }

    private fun enterVideoPipMode() {
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) {
            Toast.makeText(this, R.string.video_pip_unavailable, Toast.LENGTH_SHORT).show()
            return
        }
        val state = app.videoAssistantBridge.state.value
        runCatching {
            enterPictureInPictureMode(buildPipParams(state))
        }.onFailure {
            Toast.makeText(this, R.string.video_pip_unavailable, Toast.LENGTH_SHORT).show()
        }
    }

    private fun buildPipParams(state: VideoPlaybackState): PictureInPictureParams {
        val rawW = state.videoWidth.coerceAtLeast(1)
        val rawH = state.videoHeight.coerceAtLeast(1)
        val ratioFloat = rawW.toFloat() / rawH.toFloat()
        val clampedRatio = when {
            ratioFloat < 0.42f -> Rational(42, 100)
            ratioFloat > 2.38f -> Rational(238, 100)
            else -> Rational(rawW, rawH)
        }

        val actions = listOf(
            createPipAction(
                iconRes = R.drawable.ic_replay_10,
                title = getString(R.string.cd_video_rewind_10),
                action = ACTION_PIP_REWIND,
                requestCode = 701
            ),
            createPipAction(
                iconRes = if (state.isPlaying) R.drawable.ic_pause else R.drawable.ic_play,
                title = getString(R.string.cd_video_play_pause),
                action = ACTION_PIP_PLAY_PAUSE,
                requestCode = 702
            ),
            createPipAction(
                iconRes = R.drawable.ic_forward_10,
                title = getString(R.string.cd_video_forward_10),
                action = ACTION_PIP_FORWARD,
                requestCode = 703
            )
        )

        return PictureInPictureParams.Builder()
            .setAspectRatio(clampedRatio)
            .setActions(actions)
            .build()
    }

    private fun createPipAction(
        iconRes: Int,
        title: String,
        action: String,
        requestCode: Int
    ): RemoteAction {
        val intent = Intent(action).setPackage(packageName)
        val pendingIntent = PendingIntent.getBroadcast(
            this,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return RemoteAction(
            Icon.createWithResource(this, iconRes),
            title,
            title,
            pendingIntent
        )
    }

    // --- Security Dialogs (Downloads, External Apps, WebExtension Installs) ---

    private fun confirmAndStartDownload(
        response: WebResponse,
        meta: com.example.security.DownloadMetadata
    ) {
        val sizeStr = DownloadHelper.formatByteSize(meta.contentLengthBytes)
        val details = buildString {
            append("Tệp: ").append(meta.fileName)
            if (sizeStr.isNotEmpty()) append("\nKích thước: ").append(sizeStr)
            if (meta.originHost.isNotEmpty()) append("\nNguồn: ").append(meta.originHost)
        }

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.dialog_download_title)
            .setMessage(details)
            .setNegativeButton(R.string.dialog_cancel) { _, _ ->
                runCatching { response.body?.close() }
            }
            .setPositiveButton(R.string.dialog_download_action) { _, _ ->
                Toast.makeText(
                    this,
                    getString(R.string.msg_download_started, meta.fileName),
                    Toast.LENGTH_SHORT
                ).show()
                lifecycleScope.launch {
                    when (val res = DownloadHelper.saveResponseToDownloads(this@MainActivity, response, meta)) {
                        is DownloadResult.Success -> {
                            Snackbar.make(
                                binding.rootContainer,
                                getString(R.string.msg_download_saved, res.savedLocation),
                                Snackbar.LENGTH_LONG
                            ).setAnchorView(binding.bottomBarContainer).show()
                        }
                        is DownloadResult.Failure -> {
                            Snackbar.make(
                                binding.rootContainer,
                                res.message,
                                Snackbar.LENGTH_LONG
                            ).setAnchorView(binding.bottomBarContainer).show()
                        }
                    }
                }
            }
            .setOnCancelListener {
                runCatching { response.body?.close() }
            }
            .show()
    }

    private fun promptExternalAppNavigation(uriString: String) {
        val intent = runCatching {
            if (uriString.startsWith("intent://", ignoreCase = true)) {
                Intent.parseUri(uriString, Intent.URI_INTENT_SCHEME).apply {
                    addCategory(Intent.CATEGORY_BROWSABLE)
                    component = null
                    selector = null
                }
            } else {
                Intent(Intent.ACTION_VIEW, Uri.parse(uriString))
            }
        }.getOrNull() ?: return

        val resolved = packageManager.resolveActivity(intent, 0) ?: return
        val targetAppName = resolved.loadLabel(packageManager)?.toString().orEmpty()
            .ifBlank { resolved.activityInfo.packageName }

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.dialog_external_app_title)
            .setMessage("Trang web muốn mở ứng dụng \"$targetAppName\".\n\n$uriString")
            .setNegativeButton(R.string.dialog_cancel, null)
            .setPositiveButton(R.string.dialog_external_app_action) { _, _ ->
                runCatching { startActivity(intent) }
            }
            .show()
    }

    private fun showExtensionInstallConfirmation(req: ExtensionInstallPromptRequest) {
        val meta = req.extension.metaData
        val summary = buildString {
            append("Tên: ").append(meta.name.orEmpty().ifBlank { req.extension.id })
            append("\nID: ").append(req.extension.id)
            if (req.permissions.isNotEmpty()) {
                append("\n\nQuyền yêu cầu:\n• ").append(req.permissions.joinToString("\n• "))
            }
            if (req.origins.isNotEmpty()) {
                append("\n\nPhạm vi trang web:\n• ").append(req.origins.take(5).joinToString("\n• "))
            }
        }

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.dialog_extension_install_title)
            .setMessage(summary)
            .setNegativeButton(R.string.dialog_block) { _, _ ->
                req.result.complete(WebExtension.PermissionPromptResponse(false, false, false))
            }
            .setPositiveButton(R.string.dialog_allow) { _, _ ->
                req.result.complete(WebExtension.PermissionPromptResponse(true, true, false))
            }
            .setOnCancelListener {
                req.result.complete(WebExtension.PermissionPromptResponse(false, false, false))
            }
            .show()
    }

    // --- TabSwitcherSheet.Listener ---

    override fun onTabSelected(tabId: String) {
        app.tabManager.selectTab(tabId)?.let { attachTabToGeckoView(it) }
    }

    override fun onTabClosed(tabId: String) {
        app.tabManager.closeTab(tabId)?.let { attachTabToGeckoView(it) }
    }

    override fun onCreateNewTab(isPrivate: Boolean) {
        val tab = app.tabManager.createTab(
            url = if (isPrivate) "about:blank" else TabManager.DEFAULT_HOME_URL,
            isPrivate = isPrivate,
            select = true
        )
        attachTabToGeckoView(tab)
    }

    override fun onCloseAllPrivateTabs() {
        app.tabManager.closeAllPrivateTabs()?.let { attachTabToGeckoView(it) }
    }

    // --- MainMenuSheet.Listener ---

    override fun onMenuNewTab() = onCreateNewTab(isPrivate = false)

    override fun onMenuNewPrivateTab() = onCreateNewTab(isPrivate = true)

    override fun onMenuToggleDesktopSite() {
        val tab = app.tabManager.getActiveTab() ?: return
        app.tabManager.toggleDesktopMode(tab.id)
    }

    override fun onMenuToggleBookmark() {
        val tab = app.tabManager.getActiveTab() ?: return
        if (tab.url.isBlank() || tab.url == "about:blank") return
        lifecycleScope.launch {
            val saved = app.repository.toggleBookmark(tab.title, tab.url)
            Snackbar.make(
                binding.rootContainer,
                if (saved) R.string.msg_bookmark_saved else R.string.msg_bookmark_removed,
                Snackbar.LENGTH_SHORT
            ).setAnchorView(binding.bottomBarContainer).show()
        }
    }

    override fun onMenuFindInPage() {
        binding.findInPageBar.visibility = View.VISIBLE
        binding.etFindQuery.requestFocus()
        showKeyboard(binding.etFindQuery)
    }

    override fun onMenuShareCurrentUrl() {
        val tab = app.tabManager.getActiveTab() ?: return
        if (tab.url.isBlank() || tab.url == "about:blank") return
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, tab.title)
            putExtra(Intent.EXTRA_TEXT, tab.url)
        }
        startActivity(Intent.createChooser(shareIntent, getString(R.string.menu_share)))
    }

    override fun onMenuOpenBookmarksHistory() {
        bookmarksLauncher.launch(Intent(this, BookmarksActivity::class.java))
    }

    override fun onMenuOpenUBlockSettings() {
        openUBlockDashboardOrInstall()
    }

    override fun onMenuOpenUserscripts() {
        startActivity(Intent(this, UserscriptsActivity::class.java))
    }

    override fun onMenuInvokeUserscriptCommand(command: UserscriptMenuCommand) {
        app.userscriptEngine.invokeMenuCommand(command)
    }

    override fun onMenuOpenBrowserSettings() {
        settingsLauncher.launch(Intent(this, SettingsActivity::class.java))
    }

    override fun onMenuQuickClearData() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.dialog_clear_data_title)
            .setMessage(R.string.dialog_clear_data_message)
            .setNegativeButton(R.string.dialog_cancel, null)
            .setPositiveButton(R.string.dialog_confirm) { _, _ ->
                app.runtimeProvider.clearAllBrowsingData()
                app.faviconCache.clear()
                lifecycleScope.launch { app.repository.clearHistory() }
                Snackbar.make(binding.rootContainer, R.string.msg_data_cleared, Snackbar.LENGTH_SHORT)
                    .setAnchorView(binding.bottomBarContainer)
                    .show()
            }
            .show()
    }

    // --- Native Userscript Auto-Detection (.user.js) ---

    private fun interceptAndPromptUserscriptUrl(url: String, session: GeckoSession) {
        Toast.makeText(this, R.string.userscript_fetching, Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val fetched = app.userscriptEngine.repository.fetchRemoteScriptText(url)
            val code = fetched.getOrNull()
            if (code != null && UserscriptParser.hasMetadataHeader(code)) {
                promptUserscriptInstall(code = code, sourceUrl = url)
            } else {
                // Not a valid userscript — load normally without intercepting again
                bypassedUserscriptUrls += url
                session.loadUri(url)
            }
        }
    }

    private fun handleUserscriptExternalResponse(
        response: WebResponse,
        meta: com.example.security.DownloadMetadata
    ) {
        lifecycleScope.launch {
            val code = withContext(Dispatchers.IO) {
                runCatching {
                    response.body?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                }.getOrNull()
            }
            if (!code.isNullOrBlank() && UserscriptParser.hasMetadataHeader(code)) {
                promptUserscriptInstall(
                    code = code,
                    sourceUrl = response.uri,
                    fallbackName = meta.fileName.removeSuffix(".user.js")
                )
            } else {
                Snackbar.make(
                    binding.rootContainer,
                    "Tệp .user.js không chứa khối // ==UserScript== hợp lệ",
                    Snackbar.LENGTH_LONG
                ).setAnchorView(binding.bottomBarContainer).show()
            }
        }
    }

    private suspend fun promptUserscriptInstall(
        code: String,
        sourceUrl: String,
        fallbackName: String = "Downloaded Script"
    ) {
        val parsed = UserscriptParser.parse(code, fallbackName = fallbackName, sourceUrl = sourceUrl)
        val existing = app.userscriptEngine.repository.findExistingByIdentity(parsed.namespace, parsed.name)
        UserscriptInstallDialog.show(
            context = this,
            meta = parsed,
            sourceCode = code,
            sourceUrl = sourceUrl,
            isUpdate = existing != null
        ) {
            lifecycleScope.launch {
                when (
                    val res = app.userscriptEngine.repository.saveOrInstallScript(
                        sourceCode = code,
                        sourceUrl = sourceUrl,
                        fallbackName = fallbackName
                    )
                ) {
                    is ScriptInstallResult.Installed -> {
                        val msg = if (res.isUpdate) {
                            getString(R.string.userscript_updated_msg, res.script.name, res.script.version)
                        } else {
                            getString(R.string.userscript_installed_msg, res.script.name)
                        }
                        Snackbar.make(binding.rootContainer, msg, Snackbar.LENGTH_LONG)
                            .setAnchorView(binding.bottomBarContainer)
                            .show()
                    }
                    is ScriptInstallResult.Failure -> {
                        Snackbar.make(binding.rootContainer, res.message, Snackbar.LENGTH_LONG)
                            .setAnchorView(binding.bottomBarContainer)
                            .show()
                    }
                }
            }
        }
    }

    // --- Helpers ---

    private fun openUBlockDashboardOrInstall() {
        if (!app.extensionManager.openUBlockDashboard()) {
            app.extensionManager.installUBlockOrigin()
        }
    }

    private fun loadUrlInActiveTab(url: String) {
        val active = app.tabManager.getActiveTab() ?: app.tabManager.ensureInitialTab(url)
        val session = app.tabManager.ensureLiveSession(active, loadIfFresh = false)
        if (binding.geckoView.session !== session) {
            attachTabToGeckoView(active)
        }
        session.loadUri(url)
    }

    private fun extractSafeIntentUrl(intent: Intent?): String? {
        if (intent?.action != Intent.ACTION_VIEW) return null
        val uri = intent.data
        return if (UrlSecurityHelper.isSafeExternalIntentUrl(uri)) uri.toString() else null
    }

    private fun showKeyboard(view: View) {
        val imm = getSystemService(InputMethodManager::class.java)
        imm?.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun hideKeyboard() {
        val imm = getSystemService(InputMethodManager::class.java)
        currentFocus?.let { imm?.hideSoftInputFromWindow(it.windowToken, 0) }
    }

    companion object {
        private const val FAB_AUTO_SHRINK_MS = 4000L
        private const val ACTION_PIP_REWIND = "com.example.action.PIP_VIDEO_REWIND"
        private const val ACTION_PIP_PLAY_PAUSE = "com.example.action.PIP_VIDEO_PLAY_PAUSE"
        private const val ACTION_PIP_FORWARD = "com.example.action.PIP_VIDEO_FORWARD"
    }
}

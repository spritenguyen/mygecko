package com.example.ui

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.BrowserApplication
import com.example.R
import com.example.core.ExtensionStatus
import com.example.data.BrowserSettings
import com.example.data.EtpMode
import com.example.data.SearchEngine
import com.example.data.ThemeMode
import com.example.databinding.ActivitySettingsBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch

class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private var currentSettings = BrowserSettings()
    private var isUpdatingUi = false

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.settingsRoot) { v, insets ->
            val sys = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(sys.left, sys.top, sys.right, sys.bottom)
            insets
        }

        val app = application as BrowserApplication
        val settingsRepo = app.settingsRepository

        binding.toolbarSettings.setNavigationOnClickListener { finish() }

        binding.rowSearchEngine.setOnClickListener {
            val engines = SearchEngine.entries
            val names = engines.map { it.displayName }.toTypedArray()
            val selectedIdx = engines.indexOf(currentSettings.searchEngine).coerceAtLeast(0)
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.settings_search_engine)
                .setSingleChoiceItems(names, selectedIdx) { dialog, which ->
                    lifecycleScope.launch { settingsRepo.setSearchEngine(engines[which]) }
                    dialog.dismiss()
                }
                .setNegativeButton(R.string.dialog_cancel, null)
                .show()
        }

        binding.switchHttpsOnly.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingUi) return@setOnCheckedChangeListener
            lifecycleScope.launch {
                settingsRepo.setHttpsOnly(isChecked)
                app.runtimeProvider.applySettings(currentSettings.copy(httpsOnly = isChecked))
            }
        }

        binding.rowEtpMode.setOnClickListener {
            val labels = arrayOf(
                getString(R.string.settings_etp_standard),
                getString(R.string.settings_etp_strict)
            )
            val checked = if (currentSettings.etpMode == EtpMode.STRICT) 1 else 0
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.settings_etp_mode)
                .setSingleChoiceItems(labels, checked) { dialog, which ->
                    val mode = if (which == 1) EtpMode.STRICT else EtpMode.STANDARD
                    lifecycleScope.launch {
                        settingsRepo.setEtpMode(mode)
                        app.runtimeProvider.applySettings(currentSettings.copy(etpMode = mode))
                    }
                    dialog.dismiss()
                }
                .setNegativeButton(R.string.dialog_cancel, null)
                .show()
        }

        binding.switchSaveHistory.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingUi) return@setOnCheckedChangeListener
            lifecycleScope.launch { settingsRepo.setSaveHistory(isChecked) }
        }

        binding.rowThemeMode.setOnClickListener {
            val modes = listOf(ThemeMode.SYSTEM, ThemeMode.DARK_AMOLED, ThemeMode.LIGHT)
            val labels = arrayOf(
                getString(R.string.settings_theme_system),
                getString(R.string.settings_theme_dark),
                getString(R.string.settings_theme_light)
            )
            val checked = modes.indexOf(currentSettings.themeMode).coerceAtLeast(0)
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.settings_theme_mode)
                .setSingleChoiceItems(labels, checked) { dialog, which ->
                    val chosen = modes[which]
                    lifecycleScope.launch {
                        settingsRepo.setThemeMode(chosen)
                        app.runtimeProvider.applySettings(currentSettings.copy(themeMode = chosen))
                        applyNightMode(chosen)
                    }
                    dialog.dismiss()
                }
                .setNegativeButton(R.string.dialog_cancel, null)
                .show()
        }

        binding.switchDynamicToolbar.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingUi) return@setOnCheckedChangeListener
            lifecycleScope.launch { settingsRepo.setDynamicToolbar(isChecked) }
        }

        binding.switchAutoHideStatusBar.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingUi) return@setOnCheckedChangeListener
            lifecycleScope.launch { settingsRepo.setAutoHideStatusBar(isChecked) }
        }

        binding.switchVideoAssistant.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingUi) return@setOnCheckedChangeListener
            lifecycleScope.launch { settingsRepo.setVideoAssistantEnabled(isChecked) }
        }

        binding.switchOpenNewTabOnLaunch.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingUi) return@setOnCheckedChangeListener
            lifecycleScope.launch { settingsRepo.setOpenNewTabOnLaunch(isChecked) }
        }

        binding.btnViolentmonkeyUpdate.setOnClickListener {
            app.extensionManager.updateViolentmonkey { _, msg ->
                runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }
            }
        }

        binding.btnViolentmonkeyDashboard.setOnClickListener {
            setResult(RESULT_OK, Intent().putExtra(EXTRA_OPEN_VIOLENTMONKEY_DASHBOARD, true))
            finish()
        }

        binding.btnUblockUpdate.setOnClickListener {
            app.extensionManager.updateUBlockOrigin { _, msg ->
                runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }
            }
        }

        binding.btnUblockDashboard.setOnClickListener {
            setResult(RESULT_OK, Intent().putExtra(EXTRA_OPEN_UBLOCK_DASHBOARD, true))
            finish()
        }

        binding.rowClearAllData.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.dialog_clear_data_title)
                .setMessage(R.string.dialog_clear_data_message)
                .setNegativeButton(R.string.dialog_cancel, null)
                .setPositiveButton(R.string.dialog_confirm) { _, _ ->
                    app.runtimeProvider.clearAllBrowsingData()
                    app.faviconCache.clear()
                    lifecycleScope.launch {
                        app.repository.clearHistory()
                    }
                    Toast.makeText(this, R.string.msg_data_cleared, Toast.LENGTH_SHORT).show()
                }
                .show()
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    settingsRepo.settingsFlow.collect { settings ->
                        currentSettings = settings
                        bindSettings(settings)
                    }
                }
                launch {
                    app.extensionManager.status.collect { status ->
                        binding.tvUblockStatus.text = when (status) {
                            is ExtensionStatus.Checking -> getString(R.string.ublock_installing)
                            is ExtensionStatus.Installing -> getString(R.string.ublock_installing)
                            is ExtensionStatus.NotInstalled -> getString(R.string.ublock_not_installed)
                            is ExtensionStatus.Installed -> getString(R.string.ublock_installed_format, status.version)
                            is ExtensionStatus.Error -> status.message
                        }
                        binding.btnUblockDashboard.isEnabled = status is ExtensionStatus.Installed
                    }
                }
                launch {
                    app.extensionManager.violentmonkeyStatus.collect { status ->
                        binding.tvViolentmonkeyStatus.text = when (status) {
                            is ExtensionStatus.Checking -> getString(R.string.violentmonkey_installing)
                            is ExtensionStatus.Installing -> getString(R.string.violentmonkey_installing)
                            is ExtensionStatus.NotInstalled -> getString(R.string.violentmonkey_not_installed)
                            is ExtensionStatus.Installed -> getString(R.string.violentmonkey_installed_format, status.version)
                            is ExtensionStatus.Error -> status.message
                        }
                        val installed = status is ExtensionStatus.Installed
                        binding.btnViolentmonkeyUpdate.text = getString(
                            if (installed) R.string.settings_violentmonkey_update
                            else R.string.settings_violentmonkey_install
                        )
                        binding.btnViolentmonkeyUpdate.isEnabled = status !is ExtensionStatus.Installing
                        binding.btnViolentmonkeyDashboard.isEnabled = installed
                    }
                }
            }
        }
    }

    private fun bindSettings(settings: BrowserSettings) {
        isUpdatingUi = true
        binding.tvSearchEngineValue.text = settings.searchEngine.displayName
        binding.switchHttpsOnly.isChecked = settings.httpsOnly
        binding.tvEtpModeValue.text = getString(
            if (settings.etpMode == EtpMode.STRICT) R.string.settings_etp_strict
            else R.string.settings_etp_standard
        )
        binding.switchSaveHistory.isChecked = settings.saveHistory
        binding.switchDynamicToolbar.isChecked = settings.dynamicToolbar
        binding.switchAutoHideStatusBar.isChecked = settings.autoHideStatusBar
        binding.switchVideoAssistant.isChecked = settings.videoAssistantEnabled
        binding.switchOpenNewTabOnLaunch.isChecked = settings.openNewTabOnLaunch
        binding.tvThemeModeValue.text = when (settings.themeMode) {
            ThemeMode.SYSTEM -> getString(R.string.settings_theme_system)
            ThemeMode.DARK_AMOLED -> getString(R.string.settings_theme_dark)
            ThemeMode.LIGHT -> getString(R.string.settings_theme_light)
        }
        isUpdatingUi = false
    }

    companion object {
        const val EXTRA_OPEN_UBLOCK_DASHBOARD = "open_ublock_dashboard"
        const val EXTRA_OPEN_VIOLENTMONKEY_DASHBOARD = "open_violentmonkey_dashboard"

        fun applyNightMode(mode: ThemeMode) {
            val nightMode = when (mode) {
                ThemeMode.SYSTEM -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
                ThemeMode.DARK_AMOLED -> AppCompatDelegate.MODE_NIGHT_YES
                ThemeMode.LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
            }
            AppCompatDelegate.setDefaultNightMode(nightMode)
        }
    }
}

package com.example.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.PopupMenu
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import androidx.core.content.ContextCompat
import com.example.BrowserApplication
import com.example.R
import com.example.data.db.UserscriptEntity
import com.example.databinding.ActivityUserscriptsBinding
import com.example.databinding.ItemUserscriptBinding
import com.example.userscript.ActivePageScript
import com.example.userscript.ScriptInstallResult
import com.example.userscript.ScriptRunStatus
import com.example.userscript.UserscriptParser
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class UserscriptsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityUserscriptsBinding
    private lateinit var app: BrowserApplication
    private lateinit var adapter: UserscriptAdapter
    private var isUpdatingSwitch = false

    private val importFileLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            importFromUri(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        app = application as BrowserApplication
        binding = ActivityUserscriptsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.userscriptsRoot) { v, insets ->
            val sys = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(sys.left, sys.top, sys.right, sys.bottom)
            insets
        }

        binding.btnBackUserscripts.setOnClickListener { finish() }
        binding.btnImportUrl.setOnClickListener { showImportUrlDialog() }
        binding.btnImportFile.setOnClickListener { launchFileImport() }
        binding.btnEmptyImportFile.setOnClickListener { launchFileImport() }
        binding.btnEmptyCreate.setOnClickListener { openEditor(scriptId = -1L) }
        binding.fabCreateUserscript.setOnClickListener { openEditor(scriptId = -1L) }

        binding.switchEngineEnabled.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingSwitch) return@setOnCheckedChangeListener
            lifecycleScope.launch {
                app.settingsRepository.setUserscriptsEnabled(isChecked)
            }
        }

        adapter = UserscriptAdapter(
            worldLabelProvider = { world -> app.userscriptEngine.formatWorldLabel(world) },
            onToggle = { script, enabled ->
                lifecycleScope.launch {
                    app.userscriptEngine.repository.setEnabled(script.id, enabled)
                }
            },
            onOpenEditor = { script ->
                openEditor(script.id)
            },
            onOpenLogs = { script ->
                openLogs(script)
            },
            onMoreClick = { anchor, script ->
                showScriptMenu(anchor, script)
            }
        )

        binding.rvUserscripts.layoutManager = LinearLayoutManager(this)
        binding.rvUserscripts.adapter = adapter

        observeData()
    }

    private fun observeData() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    app.settingsRepository.settingsFlow.collect { settings ->
                        isUpdatingSwitch = true
                        binding.switchEngineEnabled.isChecked = settings.userscriptsEnabled
                        isUpdatingSwitch = false
                    }
                }
                launch {
                    app.userscriptEngine.repository.allScripts.collect { scripts ->
                        adapter.submitList(scripts)
                        val isEmpty = scripts.isEmpty()
                        binding.emptyUserscriptsView.visibility = if (isEmpty) View.VISIBLE else View.GONE
                        binding.rvUserscripts.visibility = if (isEmpty) View.GONE else View.VISIBLE
                    }
                }
                launch {
                    app.userscriptEngine.latestStatusByScriptId.collect { statusMap ->
                        adapter.updateRuntimeStatuses(statusMap)
                    }
                }
            }
        }
    }

    private fun openLogs(script: UserscriptEntity) {
        UserscriptLogDialog.show(
            context = this,
            scriptId = script.id,
            scriptName = script.name,
            engine = app.userscriptEngine,
            onOpenEditor = { openEditor(script.id) }
        )
    }

    private fun openEditor(scriptId: Long) {
        val intent = Intent(this, UserscriptEditorActivity::class.java).apply {
            if (scriptId > 0L) {
                putExtra(UserscriptEditorActivity.EXTRA_SCRIPT_ID, scriptId)
            }
        }
        startActivity(intent)
    }

    private fun launchFileImport() {
        importFileLauncher.launch(arrayOf("text/*", "application/javascript", "application/x-javascript", "*/*"))
    }

    private fun importFromUri(uri: Uri) {
        lifecycleScope.launch {
            val fileName = resolveFileName(uri).removeSuffix(".user.js").removeSuffix(".js")
            val content = withContext(Dispatchers.IO) {
                runCatching {
                    contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                }.getOrNull()
            }
            if (content.isNullOrBlank()) {
                Toast.makeText(this@UserscriptsActivity, "Không đọc được nội dung tệp", Toast.LENGTH_SHORT).show()
                return@launch
            }
            previewAndInstall(sourceCode = content, sourceUrl = "", fallbackName = fileName.ifBlank { "Imported Script" })
        }
    }

    private fun showImportUrlDialog() {
        val density = resources.displayMetrics.density
        val pad = (20 * density).toInt()
        val input = EditText(this).apply {
            hint = getString(R.string.userscript_import_url_hint)
            setSingleLine(true)
        }
        val container = FrameLayout(this).apply {
            setPadding(pad, pad / 2, pad, 0)
            addView(input)
        }

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.userscript_import_url)
            .setView(container)
            .setNegativeButton(R.string.dialog_cancel, null)
            .setPositiveButton(R.string.dialog_confirm) { _, _ ->
                val url = input.text?.toString()?.trim().orEmpty()
                if (url.isNotBlank()) {
                    fetchAndPromptInstall(url)
                }
            }
            .show()
    }

    private fun fetchAndPromptInstall(url: String) {
        Toast.makeText(this, R.string.userscript_fetching, Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val result = app.userscriptEngine.repository.fetchRemoteScriptText(url)
            result.onSuccess { code ->
                previewAndInstall(sourceCode = code, sourceUrl = url, fallbackName = "Downloaded Script")
            }.onFailure { err ->
                Snackbar.make(
                    binding.userscriptsRoot,
                    err.localizedMessage ?: "Không thể tải userscript từ URL này",
                    Snackbar.LENGTH_LONG
                ).show()
            }
        }
    }

    private suspend fun previewAndInstall(sourceCode: String, sourceUrl: String, fallbackName: String) {
        val meta = UserscriptParser.parse(sourceCode, fallbackName = fallbackName, sourceUrl = sourceUrl)
        val existing = app.userscriptEngine.repository.findExistingByIdentity(meta.namespace, meta.name)
        UserscriptInstallDialog.show(
            context = this,
            meta = meta,
            sourceCode = sourceCode,
            sourceUrl = sourceUrl,
            isUpdate = existing != null
        ) {
            lifecycleScope.launch {
                when (
                    val res = app.userscriptEngine.repository.saveOrInstallScript(
                        sourceCode = sourceCode,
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
                        Snackbar.make(binding.userscriptsRoot, msg, Snackbar.LENGTH_LONG).show()
                    }
                    is ScriptInstallResult.Failure -> {
                        Snackbar.make(binding.userscriptsRoot, res.message, Snackbar.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    private fun showScriptMenu(anchor: View, script: UserscriptEntity) {
        val popup = PopupMenu(this, anchor)
        popup.menu.add(0, 1, 0, R.string.userscript_menu_edit)
        popup.menu.add(0, 5, 1, R.string.userscript_menu_view_log)
        popup.menu.add(0, 2, 2, R.string.userscript_menu_update)
        popup.menu.add(0, 3, 3, R.string.userscript_menu_clear_storage)
        popup.menu.add(0, 4, 4, R.string.userscript_menu_delete)
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> openEditor(script.id)
                5 -> openLogs(script)
                2 -> {
                    Toast.makeText(this, R.string.userscript_fetching, Toast.LENGTH_SHORT).show()
                    lifecycleScope.launch {
                        when (val res = app.userscriptEngine.repository.checkAndUpdateScript(script.id)) {
                            is ScriptInstallResult.Installed -> {
                                Snackbar.make(
                                    binding.userscriptsRoot,
                                    getString(R.string.userscript_updated_msg, res.script.name, res.script.version),
                                    Snackbar.LENGTH_SHORT
                                ).show()
                            }
                            is ScriptInstallResult.Failure -> {
                                Snackbar.make(binding.userscriptsRoot, res.message, Snackbar.LENGTH_LONG).show()
                            }
                        }
                    }
                }
                3 -> {
                    lifecycleScope.launch {
                        app.userscriptEngine.repository.clearScriptStorage(script.id)
                        Snackbar.make(
                            binding.userscriptsRoot,
                            getString(R.string.userscript_storage_cleared_msg, script.name),
                            Snackbar.LENGTH_SHORT
                        ).show()
                    }
                }
                4 -> {
                    MaterialAlertDialogBuilder(this)
                        .setTitle(R.string.userscript_menu_delete)
                        .setMessage("Xóa \"${script.name}\" cùng toàn bộ dữ liệu GM đã lưu của script này?")
                        .setNegativeButton(R.string.dialog_cancel, null)
                        .setPositiveButton(R.string.cd_delete) { _, _ ->
                            lifecycleScope.launch {
                                app.userscriptEngine.repository.deleteScript(script.id)
                                Snackbar.make(
                                    binding.userscriptsRoot,
                                    getString(R.string.userscript_deleted_msg, script.name),
                                    Snackbar.LENGTH_SHORT
                                ).show()
                            }
                        }
                        .show()
                }
            }
            true
        }
        popup.show()
    }

    private fun resolveFileName(uri: Uri): String {
        return runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull().orEmpty()
    }

    private class UserscriptAdapter(
        private val worldLabelProvider: (String) -> String,
        private val onToggle: (UserscriptEntity, Boolean) -> Unit,
        private val onOpenEditor: (UserscriptEntity) -> Unit,
        private val onOpenLogs: (UserscriptEntity) -> Unit,
        private val onMoreClick: (View, UserscriptEntity) -> Unit
    ) : ListAdapter<UserscriptEntity, UserscriptAdapter.ViewHolder>(DIFF) {

        private var runtimeStatuses: Map<Long, ActivePageScript> = emptyMap()

        fun updateRuntimeStatuses(statuses: Map<Long, ActivePageScript>) {
            runtimeStatuses = statuses
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val binding = ItemUserscriptBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return ViewHolder(binding)
        }

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            holder.bind(getItem(position))
        }

        inner class ViewHolder(private val b: ItemUserscriptBinding) : RecyclerView.ViewHolder(b.root) {
            fun bind(item: UserscriptEntity) {
                b.tvScriptName.text = item.name
                b.tvScriptVersion.text = "v${item.version}"
                b.tvScriptDescription.text = item.description.ifBlank { item.namespace }
                b.tvScriptDescription.visibility = View.VISIBLE

                val matches = UserscriptParser.jsonToList(item.matchesJson) +
                    UserscriptParser.jsonToList(item.includesJson)
                val scopeSummary = when {
                    matches.isEmpty() -> "*://*/*"
                    matches.size == 1 -> matches[0]
                    else -> "${matches[0]} (+${matches.size - 1})"
                }
                b.tvScriptScope.text = scopeSummary
                b.tvScriptRunAt.text = item.runAt

                val runtime = runtimeStatuses[item.id]
                if (runtime != null) {
                    val ctx = b.root.context
                    b.tvScriptRuntimeStatus.visibility = View.VISIBLE
                    when (runtime.status) {
                        ScriptRunStatus.RUNNING -> {
                            b.tvScriptRuntimeStatus.setTextColor(
                                ContextCompat.getColor(ctx, R.color.accent_shield_active)
                            )
                            b.tvScriptRuntimeStatus.text =
                                "● Đang chạy (${worldLabelProvider(runtime.world)}) • Chạm xem log"
                        }
                        ScriptRunStatus.ERROR -> {
                            b.tvScriptRuntimeStatus.setTextColor(
                                ContextCompat.getColor(ctx, R.color.accent_danger)
                            )
                            b.tvScriptRuntimeStatus.text =
                                "● Lỗi: ${runtime.lastError.ifBlank { "Chạm xem chi tiết" }}"
                        }
                        ScriptRunStatus.MATCHED -> {
                            b.tvScriptRuntimeStatus.setTextColor(
                                ContextCompat.getColor(ctx, R.color.text_secondary)
                            )
                            b.tvScriptRuntimeStatus.text = "○ Đã khớp URL • Chạm xem log"
                        }
                    }
                    b.tvScriptRuntimeStatus.setOnClickListener { onOpenLogs(item) }
                } else {
                    b.tvScriptRuntimeStatus.visibility = View.GONE
                    b.tvScriptRuntimeStatus.setOnClickListener(null)
                }

                b.switchScriptEnabled.setOnCheckedChangeListener(null)
                b.switchScriptEnabled.isChecked = item.enabled
                b.switchScriptEnabled.setOnCheckedChangeListener { _, isChecked ->
                    onToggle(item, isChecked)
                }

                b.cardUserscript.setOnClickListener { onOpenEditor(item) }
                b.btnScriptMore.setOnClickListener { onMoreClick(it, item) }
            }
        }

        companion object {
            private val DIFF = object : DiffUtil.ItemCallback<UserscriptEntity>() {
                override fun areItemsTheSame(oldItem: UserscriptEntity, newItem: UserscriptEntity): Boolean =
                    oldItem.id == newItem.id

                override fun areContentsTheSame(oldItem: UserscriptEntity, newItem: UserscriptEntity): Boolean =
                    oldItem == newItem
            }
        }
    }
}

package com.example.ui

import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.example.BrowserApplication
import com.example.R
import com.example.databinding.ActivityUserscriptEditorBinding
import com.example.userscript.ScriptInstallResult
import com.example.userscript.UserscriptParser
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch

class UserscriptEditorActivity : AppCompatActivity() {

    private lateinit var binding: ActivityUserscriptEditorBinding
    private lateinit var app: BrowserApplication

    private var editingScriptId: Long = -1L
    private var wordWrapEnabled = true

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        app = application as BrowserApplication
        binding = ActivityUserscriptEditorBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.editorRoot) { v, insets ->
            val sys = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            v.setPadding(sys.left, sys.top, sys.right, maxOf(sys.bottom, ime.bottom))
            insets
        }

        editingScriptId = intent.getLongExtra(EXTRA_SCRIPT_ID, -1L)
        binding.tvEditorTitle.setText(
            if (editingScriptId > 0L) R.string.title_userscript_editor_edit
            else R.string.title_userscript_editor_new
        )

        binding.btnBackEditor.setOnClickListener { finish() }
        binding.btnToggleWrap.setOnClickListener { toggleWordWrap() }
        binding.btnSaveScript.setOnClickListener { attemptSave() }

        binding.etScriptCode.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                updateMetadataStrip(s?.toString().orEmpty())
            }

            override fun afterTextChanged(s: Editable?) = Unit
        })

        if (editingScriptId > 0L) {
            lifecycleScope.launch {
                val existing = app.userscriptEngine.repository.getById(editingScriptId)
                if (existing != null) {
                    binding.etScriptCode.setText(existing.sourceCode)
                    updateMetadataStrip(existing.sourceCode)
                } else {
                    finish()
                }
            }
        } else {
            val template = UserscriptParser.defaultTemplate()
            binding.etScriptCode.setText(template)
            updateMetadataStrip(template)
        }
    }

    private fun toggleWordWrap() {
        wordWrapEnabled = !wordWrapEnabled
        binding.etScriptCode.setHorizontallyScrolling(!wordWrapEnabled)
        binding.btnToggleWrap.setColorFilter(
            ContextCompat.getColor(
                this,
                if (wordWrapEnabled) R.color.accent_primary else R.color.text_secondary
            )
        )
    }

    private fun updateMetadataStrip(code: String) {
        if (!UserscriptParser.hasMetadataHeader(code)) {
            binding.tvEditorMetaSummary.text = "Chưa có khối // ==UserScript== … // ==/UserScript=="
            binding.tvEditorMetaSummary.setTextColor(ContextCompat.getColor(this, R.color.accent_warning))
            return
        }
        val meta = UserscriptParser.parse(code)
        val scopeCount = meta.allTargetPatterns.size
        val grantsLabel = meta.effectiveGrants.joinToString(", ")
        binding.tvEditorMetaSummary.text =
            "${meta.name} v${meta.version} • $scopeCount phạm vi • ${meta.runAt} • @grant: $grantsLabel"
        binding.tvEditorMetaSummary.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
    }

    private fun attemptSave() {
        val code = binding.etScriptCode.text?.toString().orEmpty()
        if (code.isBlank()) {
            Toast.makeText(this, "Mã nguồn đang trống", Toast.LENGTH_SHORT).show()
            return
        }
        if (!UserscriptParser.hasMetadataHeader(code)) {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.userscript_invalid_header_title)
                .setMessage(R.string.userscript_invalid_header_msg)
                .setNegativeButton(R.string.dialog_cancel, null)
                .setPositiveButton(R.string.userscript_save_anyway) { _, _ ->
                    commitSave(code)
                }
                .show()
            return
        }
        commitSave(code)
    }

    private fun commitSave(code: String) {
        binding.btnSaveScript.isEnabled = false
        lifecycleScope.launch {
            val res = app.userscriptEngine.repository.saveOrInstallScript(
                sourceCode = code,
                editScriptId = editingScriptId.takeIf { it > 0L }
            )
            binding.btnSaveScript.isEnabled = true
            when (res) {
                is ScriptInstallResult.Installed -> {
                    Toast.makeText(
                        this@UserscriptEditorActivity,
                        getString(R.string.userscript_installed_msg, res.script.name),
                        Toast.LENGTH_SHORT
                    ).show()
                    finish()
                }
                is ScriptInstallResult.Failure -> {
                    Toast.makeText(this@UserscriptEditorActivity, res.message, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    companion object {
        const val EXTRA_SCRIPT_ID = "script_id"
    }
}

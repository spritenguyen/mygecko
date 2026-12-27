package com.example.ui

import android.content.Context
import android.net.Uri
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import com.example.R
import com.example.security.UrlSecurityHelper
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSession.PromptDelegate

/**
 * Modular GeckoSession.PromptDelegate with:
 * - Anti-freeze JS dialog throttling ("Block additional dialogs from this page" after 1+ dialogs)
 * - Native Material 3 Alert / Confirm / Text / HTML <select> Choice dialogs
 * - Zero-permission SAF File Upload delegation (OpenDocument / OpenMultipleDocuments)
 */
class BrowserPromptDelegate(
    private val context: Context,
    private val currentUrlProvider: () -> String,
    private val onLaunchFilePicker: (
        mimeTypes: Array<String>,
        allowMultiple: Boolean,
        callback: (List<Uri>) -> Unit
    ) -> Unit
) : PromptDelegate {

    private val dialogCountByHost = mutableMapOf<String, Int>()
    private val blockedHosts = mutableSetOf<String>()

    fun resetPageDialogState(host: String) {
        if (host.isNotBlank()) {
            dialogCountByHost.remove(host)
            blockedHosts.remove(host)
        }
    }

    override fun onAlertPrompt(
        session: GeckoSession,
        prompt: PromptDelegate.AlertPrompt
    ): GeckoResult<PromptDelegate.PromptResponse> {
        val host = UrlSecurityHelper.extractHost(currentUrlProvider())
        if (host.isNotBlank() && host in blockedHosts) {
            return GeckoResult.fromValue(prompt.dismiss())
        }
        val count = (dialogCountByHost[host] ?: 0) + 1
        if (host.isNotBlank()) dialogCountByHost[host] = count

        val result = GeckoResult<PromptDelegate.PromptResponse>()
        val container = createDialogContainer()
        val blockCheckbox = if (count >= 2 && host.isNotBlank()) {
            CheckBox(context).apply {
                setText(R.string.dialog_js_block_more)
            }.also { container.addView(it) }
        } else null

        MaterialAlertDialogBuilder(context)
            .setTitle(prompt.title?.takeIf { it.isNotBlank() } ?: host.ifBlank { context.getString(R.string.app_name) })
            .setMessage(prompt.message.orEmpty())
            .apply { if (blockCheckbox != null) setView(container) }
            .setPositiveButton(android.R.string.ok) { _, _ ->
                if (blockCheckbox?.isChecked == true && host.isNotBlank()) blockedHosts.add(host)
                result.complete(prompt.dismiss())
            }
            .setOnCancelListener {
                result.complete(prompt.dismiss())
            }
            .show()

        return result
    }

    override fun onButtonPrompt(
        session: GeckoSession,
        prompt: PromptDelegate.ButtonPrompt
    ): GeckoResult<PromptDelegate.PromptResponse> {
        val host = UrlSecurityHelper.extractHost(currentUrlProvider())
        if (host.isNotBlank() && host in blockedHosts) {
            return GeckoResult.fromValue(prompt.dismiss())
        }
        val count = (dialogCountByHost[host] ?: 0) + 1
        if (host.isNotBlank()) dialogCountByHost[host] = count

        val result = GeckoResult<PromptDelegate.PromptResponse>()
        val container = createDialogContainer()
        val blockCheckbox = if (count >= 2 && host.isNotBlank()) {
            CheckBox(context).apply {
                setText(R.string.dialog_js_block_more)
            }.also { container.addView(it) }
        } else null

        MaterialAlertDialogBuilder(context)
            .setTitle(prompt.title?.takeIf { it.isNotBlank() } ?: host.ifBlank { context.getString(R.string.app_name) })
            .setMessage(prompt.message.orEmpty())
            .apply { if (blockCheckbox != null) setView(container) }
            .setPositiveButton(R.string.dialog_confirm) { _, _ ->
                if (blockCheckbox?.isChecked == true && host.isNotBlank()) blockedHosts.add(host)
                result.complete(prompt.confirm(PromptDelegate.ButtonPrompt.Type.POSITIVE))
            }
            .setNegativeButton(R.string.dialog_cancel) { _, _ ->
                if (blockCheckbox?.isChecked == true && host.isNotBlank()) blockedHosts.add(host)
                result.complete(prompt.confirm(PromptDelegate.ButtonPrompt.Type.NEGATIVE))
            }
            .setOnCancelListener {
                result.complete(prompt.dismiss())
            }
            .show()

        return result
    }

    override fun onTextPrompt(
        session: GeckoSession,
        prompt: PromptDelegate.TextPrompt
    ): GeckoResult<PromptDelegate.PromptResponse> {
        val host = UrlSecurityHelper.extractHost(currentUrlProvider())
        if (host.isNotBlank() && host in blockedHosts) {
            return GeckoResult.fromValue(prompt.dismiss())
        }
        val count = (dialogCountByHost[host] ?: 0) + 1
        if (host.isNotBlank()) dialogCountByHost[host] = count

        val result = GeckoResult<PromptDelegate.PromptResponse>()
        val container = createDialogContainer()
        val editText = EditText(context).apply {
            setText(prompt.defaultValue.orEmpty())
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        container.addView(editText)

        val blockCheckbox = if (count >= 2 && host.isNotBlank()) {
            CheckBox(context).apply {
                setText(R.string.dialog_js_block_more)
            }.also { container.addView(it) }
        } else null

        MaterialAlertDialogBuilder(context)
            .setTitle(prompt.title?.takeIf { it.isNotBlank() } ?: host.ifBlank { context.getString(R.string.app_name) })
            .setMessage(prompt.message.orEmpty())
            .setView(container)
            .setPositiveButton(R.string.dialog_confirm) { _, _ ->
                if (blockCheckbox?.isChecked == true && host.isNotBlank()) blockedHosts.add(host)
                result.complete(prompt.confirm(editText.text?.toString().orEmpty()))
            }
            .setNegativeButton(R.string.dialog_cancel) { _, _ ->
                if (blockCheckbox?.isChecked == true && host.isNotBlank()) blockedHosts.add(host)
                result.complete(prompt.dismiss())
            }
            .setOnCancelListener {
                result.complete(prompt.dismiss())
            }
            .show()

        return result
    }

    override fun onChoicePrompt(
        session: GeckoSession,
        prompt: PromptDelegate.ChoicePrompt
    ): GeckoResult<PromptDelegate.PromptResponse> {
        val choices = prompt.choices
        if (choices.isEmpty()) {
            return GeckoResult.fromValue(prompt.dismiss())
        }
        val labels = choices.map { it.label }.toTypedArray()
        val result = GeckoResult<PromptDelegate.PromptResponse>()

        if (prompt.type == PromptDelegate.ChoicePrompt.Type.MULTIPLE) {
            val checked = choices.map { it.selected }.toBooleanArray()
            MaterialAlertDialogBuilder(context)
                .setTitle(prompt.title.orEmpty())
                .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                    checked[which] = isChecked
                }
                .setPositiveButton(R.string.dialog_confirm) { _, _ ->
                    val selectedIds = choices.indices
                        .filter { checked[it] }
                        .map { choices[it].id }
                        .toTypedArray()
                    result.complete(prompt.confirm(selectedIds))
                }
                .setNegativeButton(R.string.dialog_cancel) { _, _ ->
                    result.complete(prompt.dismiss())
                }
                .setOnCancelListener {
                    result.complete(prompt.dismiss())
                }
                .show()
        } else {
            val selectedIdx = choices.indexOfFirst { it.selected }.coerceAtLeast(0)
            MaterialAlertDialogBuilder(context)
                .setTitle(prompt.title.orEmpty())
                .setSingleChoiceItems(labels, selectedIdx) { dialog, which ->
                    result.complete(prompt.confirm(choices[which]))
                    dialog.dismiss()
                }
                .setNegativeButton(R.string.dialog_cancel) { _, _ ->
                    result.complete(prompt.dismiss())
                }
                .setOnCancelListener {
                    result.complete(prompt.dismiss())
                }
                .show()
        }
        return result
    }

    override fun onFilePrompt(
        session: GeckoSession,
        prompt: PromptDelegate.FilePrompt
    ): GeckoResult<PromptDelegate.PromptResponse> {
        val result = GeckoResult<PromptDelegate.PromptResponse>()
        val allowMultiple = prompt.type == PromptDelegate.FilePrompt.Type.MULTIPLE
        val rawMimes = prompt.mimeTypes?.filter { it.isNotBlank() }?.toTypedArray()
        val mimeTypes = if (rawMimes.isNullOrEmpty()) arrayOf("*/*") else rawMimes

        onLaunchFilePicker(mimeTypes, allowMultiple) { uris ->
            if (uris.isEmpty()) {
                result.complete(prompt.dismiss())
            } else if (allowMultiple) {
                result.complete(prompt.confirm(context, uris.toTypedArray()))
            } else {
                result.complete(prompt.confirm(context, uris.first()))
            }
        }
        return result
    }

    private fun createDialogContainer(): LinearLayout {
        val pad = (20 * context.resources.displayMetrics.density).toInt()
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
    }
}

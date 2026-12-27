package com.example.ui

import android.content.Context
import android.graphics.Typeface
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.example.R
import com.example.userscript.ParsedUserscriptMetadata
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * Displays parsed Tampermonkey/Violentmonkey metadata, matched sites, @grant permissions,
 * and an optional source-code inspector before installing or updating a userscript.
 */
object UserscriptInstallDialog {

    fun show(
        context: Context,
        meta: ParsedUserscriptMetadata,
        sourceCode: String,
        sourceUrl: String,
        isUpdate: Boolean,
        onConfirmInstall: () -> Unit
    ) {
        val summary = buildString {
            append("Tên: ").append(meta.name)
            append("\nPhiên bản: v").append(meta.version)
            if (meta.author.isNotBlank()) {
                append("\nTác giả: ").append(meta.author)
            }
            if (meta.description.isNotBlank()) {
                append("\nMô tả: ").append(meta.description)
            }
            if (sourceUrl.isNotBlank()) {
                append("\nNguồn: ").append(sourceUrl)
            }

            append("\n\nPhạm vi trang web (@match / @include):")
            val patterns = meta.allTargetPatterns
            patterns.take(5).forEach { p -> append("\n• ").append(p) }
            if (patterns.size > 5) {
                append("\n• … và ${patterns.size - 5} quy tắc khác")
            }

            append("\n\nQuyền yêu cầu (@grant):")
            meta.effectiveGrants.forEach { g -> append("\n• ").append(g) }

            if (meta.hasElevatedPermissions) {
                append("\n\n⚠ Cảnh báo: Script yêu cầu quyền nâng cao (GM_xmlhttpRequest hoặc unsafeWindow). Chỉ cài đặt nếu bạn tin tưởng nguồn này.")
            }

            if (meta.requires.isNotEmpty()) {
                append("\n\nThư viện @require (${meta.requires.size}):")
                meta.requires.take(3).forEach { r -> append("\n• ").append(r) }
            }
            append("\n\nThời điểm chạy: ").append(meta.runAt)
        }

        val titleRes = if (isUpdate) R.string.userscript_update_title else R.string.userscript_install_title
        val actionRes = if (isUpdate) R.string.userscript_update_action else R.string.userscript_install_action

        MaterialAlertDialogBuilder(context)
            .setTitle(titleRes)
            .setMessage(summary)
            .setNegativeButton(R.string.dialog_cancel, null)
            .setNeutralButton(R.string.userscript_view_source) { _, _ ->
                showSourcePreviewDialog(context, meta, sourceCode, sourceUrl, isUpdate, onConfirmInstall)
            }
            .setPositiveButton(actionRes) { _, _ ->
                onConfirmInstall()
            }
            .show()
    }

    private fun showSourcePreviewDialog(
        context: Context,
        meta: ParsedUserscriptMetadata,
        sourceCode: String,
        sourceUrl: String,
        isUpdate: Boolean,
        onConfirmInstall: () -> Unit
    ) {
        val density = context.resources.displayMetrics.density
        val pad = (16 * density).toInt()
        val tv = TextView(context).apply {
            text = sourceCode.take(60_000)
            typeface = Typeface.MONOSPACE
            textSize = 11.5f
            setTextColor(ContextCompat.getColor(context, R.color.text_primary))
            setPadding(pad, pad, pad, pad)
            setTextIsSelectable(true)
        }
        val scroll = ScrollView(context).apply {
            addView(tv)
        }

        val actionRes = if (isUpdate) R.string.userscript_update_action else R.string.userscript_install_action
        MaterialAlertDialogBuilder(context)
            .setTitle(meta.name)
            .setView(scroll)
            .setNegativeButton(R.string.cd_back) { _, _ ->
                show(context, meta, sourceCode, sourceUrl, isUpdate, onConfirmInstall)
            }
            .setPositiveButton(actionRes) { _, _ ->
                onConfirmInstall()
            }
            .show()
    }
}

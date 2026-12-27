package com.example.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.example.R
import com.example.userscript.ScriptRunStatus
import com.example.userscript.UserscriptEngine
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Displays real runtime execution status, execution world (Page/Content), GM_log messages,
 * and JavaScript error stack traces for an individual Userscript.
 */
object UserscriptLogDialog {

    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    fun show(
        context: Context,
        scriptId: Long,
        scriptName: String,
        engine: UserscriptEngine,
        onOpenEditor: (() -> Unit)? = null
    ) {
        val status = engine.getCurrentPageStatusForScript(scriptId)
        val logs = engine.getLogsForScript(scriptId)

        val primaryColor = ContextCompat.getColor(context, R.color.text_primary)
        val secondaryColor = ContextCompat.getColor(context, R.color.text_secondary)
        val okColor = ContextCompat.getColor(context, R.color.accent_shield_active)
        val warnColor = ContextCompat.getColor(context, R.color.accent_warning)
        val errColor = ContextCompat.getColor(context, R.color.accent_danger)
        val accentColor = ContextCompat.getColor(context, R.color.accent_primary)

        val sb = SpannableStringBuilder()
        val plainText = StringBuilder()

        // Header status summary
        val statusLabel = when (status?.status) {
            ScriptRunStatus.RUNNING -> "Đang chạy (${engine.formatWorldLabel(status.world)})"
            ScriptRunStatus.ERROR -> "Lỗi thực thi (${engine.formatWorldLabel(status.world)})"
            ScriptRunStatus.MATCHED -> "Đã khớp URL (đang chờ tiêm mã)"
            null -> "Chưa có lượt chạy nào trong phiên này"
        }
        val statusColor = when (status?.status) {
            ScriptRunStatus.RUNNING -> okColor
            ScriptRunStatus.ERROR -> errColor
            ScriptRunStatus.MATCHED -> accentColor
            null -> secondaryColor
        }
        appendColored(sb, "Trạng thái: ", secondaryColor)
        appendColored(sb, "$statusLabel\n", statusColor)
        plainText.append("Script: $scriptName\nTrạng thái: $statusLabel\n\n")

        if (logs.isEmpty()) {
            appendColored(
                sb,
                "\nChưa có nhật ký thực thi hoặc GM_log nào cho script này.\nHãy tải lại trang khớp @match để xem kết quả chạy thực tế.",
                secondaryColor
            )
            plainText.append("(Chưa có nhật ký)\n")
        } else {
            appendColored(sb, "\nNhật ký gần nhất (${logs.size} mục):\n", accentColor)
            logs.forEach { entry ->
                val ts = timeFormat.format(Date(entry.timestampMs))
                val tag = when (entry.level) {
                    "error" -> "[LỖI]"
                    "warn" -> "[FALLBACK]"
                    "stage" -> "[TIÊM MÃ]"
                    "log" -> "[GM_log]"
                    else -> "[OK]"
                }
                val tagColor = when (entry.level) {
                    "error" -> errColor
                    "warn" -> warnColor
                    "stage" -> accentColor
                    "log" -> accentColor
                    else -> okColor
                }
                val msgColor = when (entry.level) {
                    "error" -> errColor
                    "warn" -> warnColor
                    else -> primaryColor
                }
                appendColored(sb, "\n$ts ", secondaryColor)
                appendColored(sb, "$tag ", tagColor)
                appendColored(sb, "${entry.message}\n", msgColor)
                if (entry.pageUrl.isNotBlank()) {
                    appendColored(sb, "  ↳ ${entry.pageUrl}\n", secondaryColor)
                }
                plainText.append("$ts $tag ${entry.message}\n")
                if (entry.pageUrl.isNotBlank()) {
                    plainText.append("  -> ${entry.pageUrl}\n")
                }
            }
        }

        val density = context.resources.displayMetrics.density
        val padH = (20 * density).toInt()
        val padV = (12 * density).toInt()
        val tv = TextView(context).apply {
            text = sb
            textSize = 12.5f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(padH, padV, padH, padV)
        }
        val scroll = ScrollView(context).apply {
            addView(tv)
        }

        val builder = MaterialAlertDialogBuilder(context)
            .setTitle(context.getString(R.string.userscript_log_dialog_title, scriptName))
            .setView(scroll)
            .setPositiveButton(R.string.cd_close, null)
            .setNeutralButton(R.string.userscript_log_copy) { _, _ ->
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("NDB Userscript Log", plainText.toString()))
                Toast.makeText(context, R.string.userscript_log_copied, Toast.LENGTH_SHORT).show()
            }

        if (onOpenEditor != null) {
            builder.setNegativeButton(R.string.userscript_menu_edit) { _, _ ->
                onOpenEditor()
            }
        } else if (logs.isNotEmpty()) {
            builder.setNegativeButton(R.string.userscript_log_clear) { _, _ ->
                engine.clearLogsForScript(scriptId)
                Toast.makeText(context, R.string.userscript_log_cleared, Toast.LENGTH_SHORT).show()
            }
        }

        builder.show()
    }

    private fun appendColored(sb: SpannableStringBuilder, text: String, color: Int) {
        val start = sb.length
        sb.append(text)
        sb.setSpan(ForegroundColorSpan(color), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }
}

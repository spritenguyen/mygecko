package com.example.ui

import android.content.Intent
import android.os.Bundle
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.example.BrowserApplication
import com.example.R
import com.example.databinding.BottomSheetMenuBinding
import com.example.userscript.ActivePageScript
import com.example.userscript.ScriptRunStatus
import com.example.userscript.UserscriptMenuCommand
import com.google.android.material.bottomsheet.BottomSheetDialogFragment

class MainMenuSheet : BottomSheetDialogFragment() {

    interface Listener {
        fun onMenuNewTab()
        fun onMenuNewPrivateTab()
        fun onMenuToggleDesktopSite()
        fun onMenuToggleBookmark()
        fun onMenuFindInPage()
        fun onMenuShareCurrentUrl()
        fun onMenuOpenBookmarksHistory()
        fun onMenuOpenUBlockSettings()
        fun onMenuOpenUserscripts()
        fun onMenuInvokeUserscriptCommand(command: UserscriptMenuCommand)
        fun onMenuOpenBrowserSettings()
        fun onMenuQuickClearData()
    }

    private var _binding: BottomSheetMenuBinding? = null
    private val binding get() = _binding!!

    private val listener: Listener?
        get() = activity as? Listener

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomSheetMenuBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val isDesktop = arguments?.getBoolean(ARG_IS_DESKTOP, false) ?: false
        val isBookmarked = arguments?.getBoolean(ARG_IS_BOOKMARKED, false) ?: false

        binding.switchDesktopSite.isChecked = isDesktop
        binding.menuBookmarkToggle.text = getString(
            if (isBookmarked) R.string.menu_bookmark_remove else R.string.menu_bookmark_add
        )
        val bookmarkDrawable = ContextCompat.getDrawable(
            requireContext(),
            if (isBookmarked) R.drawable.ic_bookmark_filled else R.drawable.ic_bookmark_border
        )
        binding.menuBookmarkToggle.setCompoundDrawablesRelativeWithIntrinsicBounds(
            bookmarkDrawable, null, null, null
        )

        val app = requireActivity().application as BrowserApplication
        val activeScripts = app.userscriptEngine.activePageScripts.value
        val runningCount = activeScripts.count { it.status == ScriptRunStatus.RUNNING }
        val errorCount = activeScripts.count { it.status == ScriptRunStatus.ERROR }

        binding.menuUserscripts.text = when {
            errorCount > 0 -> getString(R.string.menu_userscripts_status_error_format, runningCount, errorCount)
            runningCount > 0 -> getString(R.string.menu_userscripts_active_format, runningCount)
            else -> getString(R.string.menu_userscripts)
        }
        renderUserscriptPageStatus(app, activeScripts)

        val commands = app.userscriptEngine.menuCommands.value
        renderUserscriptCommands(commands)

        binding.menuNewTab.setOnClickListener {
            listener?.onMenuNewTab()
            dismiss()
        }
        binding.menuNewPrivateTab.setOnClickListener {
            listener?.onMenuNewPrivateTab()
            dismiss()
        }
        binding.menuDesktopSiteRow.setOnClickListener {
            listener?.onMenuToggleDesktopSite()
            dismiss()
        }
        binding.menuBookmarkToggle.setOnClickListener {
            listener?.onMenuToggleBookmark()
            dismiss()
        }
        binding.menuFindInPage.setOnClickListener {
            listener?.onMenuFindInPage()
            dismiss()
        }
        binding.menuShare.setOnClickListener {
            listener?.onMenuShareCurrentUrl()
            dismiss()
        }
        binding.menuBookmarksHistory.setOnClickListener {
            listener?.onMenuOpenBookmarksHistory()
            dismiss()
        }
        binding.menuUBlock.setOnClickListener {
            listener?.onMenuOpenUBlockSettings()
            dismiss()
        }
        binding.menuUserscripts.setOnClickListener {
            listener?.onMenuOpenUserscripts()
            dismiss()
        }
        binding.menuSettings.setOnClickListener {
            listener?.onMenuOpenBrowserSettings()
            dismiss()
        }
        binding.menuClearData.setOnClickListener {
            listener?.onMenuQuickClearData()
            dismiss()
        }
    }

    private fun renderUserscriptPageStatus(app: BrowserApplication, scripts: List<ActivePageScript>) {
        val container = binding.userscriptStatusContainer
        container.removeAllViews()
        if (scripts.isEmpty()) {
            binding.userscriptStatusSection.visibility = View.GONE
            return
        }
        binding.userscriptStatusSection.visibility = View.VISIBLE

        val density = resources.displayMetrics.density
        val minTouchPx = (48 * density).toInt()
        val padH = (6 * density).toInt()
        val outVal = TypedValue()
        requireContext().theme.resolveAttribute(android.R.attr.selectableItemBackground, outVal, true)

        val okColor = ContextCompat.getColor(requireContext(), R.color.accent_shield_active)
        val errColor = ContextCompat.getColor(requireContext(), R.color.accent_danger)
        val mutedColor = ContextCompat.getColor(requireContext(), R.color.text_secondary)
        val primaryColor = ContextCompat.getColor(requireContext(), R.color.text_primary)

        scripts.forEach { item ->
            val row = LinearLayout(requireContext()).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                minimumHeight = minTouchPx
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(padH, 0, padH, 0)
                setBackgroundResource(outVal.resourceId)
                isClickable = true
                isFocusable = true
            }

            val dot = TextView(requireContext()).apply {
                text = when (item.status) {
                    ScriptRunStatus.RUNNING -> "●"
                    ScriptRunStatus.ERROR -> "●"
                    ScriptRunStatus.MATCHED -> "○"
                }
                textSize = 14f
                setTextColor(
                    when (item.status) {
                        ScriptRunStatus.RUNNING -> okColor
                        ScriptRunStatus.ERROR -> errColor
                        ScriptRunStatus.MATCHED -> mutedColor
                    }
                )
                setPadding(0, 0, (8 * density).toInt(), 0)
            }

            val titleCol = LinearLayout(requireContext()).apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                orientation = LinearLayout.VERTICAL
            }

            val tvName = TextView(requireContext()).apply {
                text = item.name
                textSize = 13.5f
                setTextColor(primaryColor)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }

            val statusText = when (item.status) {
                ScriptRunStatus.RUNNING -> "Đang chạy • ${app.userscriptEngine.formatWorldLabel(item.world)}"
                ScriptRunStatus.ERROR -> "Lỗi: ${item.lastError.ifBlank { "Chạm để xem chi tiết" }}"
                ScriptRunStatus.MATCHED -> "Đã khớp @match • Đang chờ tiêm mã"
            }
            val tvSub = TextView(requireContext()).apply {
                text = statusText
                textSize = 11.5f
                setTextColor(if (item.status == ScriptRunStatus.ERROR) errColor else mutedColor)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }

            titleCol.addView(tvName)
            titleCol.addView(tvSub)

            val tvLogHint = TextView(requireContext()).apply {
                text = "Log"
                textSize = 12f
                setTextColor(ContextCompat.getColor(requireContext(), R.color.accent_primary))
                setPadding((8 * density).toInt(), 0, 0, 0)
            }

            row.addView(dot)
            row.addView(titleCol)
            row.addView(tvLogHint)

            row.setOnClickListener {
                val hostActivity = activity ?: return@setOnClickListener
                UserscriptLogDialog.show(
                    context = hostActivity,
                    scriptId = item.scriptId,
                    scriptName = item.name,
                    engine = app.userscriptEngine,
                    onOpenEditor = {
                        val intent = Intent(hostActivity, UserscriptEditorActivity::class.java).apply {
                            putExtra(UserscriptEditorActivity.EXTRA_SCRIPT_ID, item.scriptId)
                        }
                        hostActivity.startActivity(intent)
                    }
                )
                dismiss()
            }

            container.addView(row)
        }
    }

    private fun renderUserscriptCommands(commands: List<UserscriptMenuCommand>) {
        val container = binding.userscriptCommandsContainer
        container.removeAllViews()
        if (commands.isEmpty()) {
            binding.userscriptCommandsSection.visibility = View.GONE
            return
        }
        binding.userscriptCommandsSection.visibility = View.VISIBLE
        val density = resources.displayMetrics.density
        val minTouchPx = (48 * density).toInt()
        val padH = (8 * density).toInt()
        val outVal = TypedValue()
        requireContext().theme.resolveAttribute(android.R.attr.selectableItemBackground, outVal, true)

        commands.forEach { cmd ->
            val tv = TextView(requireContext()).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                minHeight = minTouchPx
                gravity = Gravity.CENTER_VERTICAL
                setPadding(padH, 0, padH, 0)
                setBackgroundResource(outVal.resourceId)
                isClickable = true
                isFocusable = true
                textSize = 14f
                setTextColor(ContextCompat.getColor(requireContext(), R.color.text_primary))
                text = "${cmd.caption}  •  ${cmd.scriptName}"
                setOnClickListener {
                    listener?.onMenuInvokeUserscriptCommand(cmd)
                    dismiss()
                }
            }
            container.addView(tv)
        }
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }

    companion object {
        const val TAG = "MainMenuSheet"
        private const val ARG_IS_DESKTOP = "is_desktop"
        private const val ARG_IS_BOOKMARKED = "is_bookmarked"

        fun newInstance(isDesktop: Boolean, isBookmarked: Boolean): MainMenuSheet {
            return MainMenuSheet().apply {
                arguments = Bundle().apply {
                    putBoolean(ARG_IS_DESKTOP, isDesktop)
                    putBoolean(ARG_IS_BOOKMARKED, isBookmarked)
                }
            }
        }
    }
}

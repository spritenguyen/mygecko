package com.example.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import com.example.BrowserApplication
import com.example.R
import com.example.core.ExtensionStatus
import com.example.databinding.BottomSheetMenuBinding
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
        fun onMenuOpenViolentmonkey()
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
        binding.menuUserscripts.text = when (val vmStatus = app.extensionManager.violentmonkeyStatus.value) {
            is ExtensionStatus.Installed -> {
                val badge = vmStatus.badgeText.trim()
                if (badge.isNotEmpty() && badge != "0") {
                    getString(R.string.menu_violentmonkey_badge_format, badge)
                } else {
                    getString(R.string.menu_violentmonkey)
                }
            }
            is ExtensionStatus.Installing, is ExtensionStatus.Checking -> {
                getString(R.string.menu_violentmonkey_installing)
            }
            is ExtensionStatus.NotInstalled, is ExtensionStatus.Error -> {
                getString(R.string.menu_violentmonkey_not_installed)
            }
        }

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
            listener?.onMenuOpenViolentmonkey()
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

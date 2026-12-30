package com.example.ui

import android.content.DialogInterface
import android.content.res.ColorStateList
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.core.widget.ImageViewCompat
import com.example.BrowserApplication
import com.example.R
import com.example.core.ExtensionManager
import com.example.core.ExtensionPopupRequest
import com.example.databinding.DialogExtensionPopupBinding
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import org.mozilla.geckoview.GeckoSession

/**
 * Displays live WebExtension popup UIs (uBlock Origin and Violentmonkey) inside a secondary GeckoView,
 * with a dynamic header title/icon and 1-tap jump to the extension's full Dashboard.
 */
class ExtensionPopupDialog : BottomSheetDialogFragment() {

    private var _binding: DialogExtensionPopupBinding? = null
    private val binding get() = _binding!!

    private var popupSession: GeckoSession? = null
    private var extensionId: String = ExtensionManager.UBLOCK_ID
    private var extensionTitle: String = "uBlock Origin"

    fun attachPopupRequest(request: ExtensionPopupRequest) {
        extensionId = request.extensionId
        extensionTitle = request.title
        popupSession = request.session
        request.session.contentDelegate = object : GeckoSession.ContentDelegate {
            override fun onCloseRequest(session: GeckoSession) {
                activity?.runOnUiThread {
                    if (isAdded && !isStateSaved) {
                        dismissAllowingStateLoss()
                    }
                }
            }
        }
        _binding?.let { b ->
            bindHeader(b)
            b.extensionGeckoView.coverUntilFirstPaint(
                ContextCompat.getColor(requireContext(), R.color.bg_sheet)
            )
            b.extensionGeckoView.setSession(request.session)
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = DialogExtensionPopupBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        (dialog as? BottomSheetDialog)?.behavior?.apply {
            state = BottomSheetBehavior.STATE_EXPANDED
            skipCollapsed = true
        }

        bindHeader(binding)

        val bgColor = ContextCompat.getColor(requireContext(), R.color.bg_sheet)
        binding.extensionGeckoView.coverUntilFirstPaint(bgColor)
        popupSession?.let { binding.extensionGeckoView.setSession(it) }

        binding.btnOpenExtensionDashboard.setOnClickListener {
            val app = requireActivity().application as BrowserApplication
            val targetExtId = extensionId
            dismissAllowingStateLoss()
            app.extensionManager.openDashboardById(targetExtId)
        }

        binding.btnCloseExtensionPopup.setOnClickListener {
            dismissAllowingStateLoss()
        }
    }

    private fun bindHeader(b: DialogExtensionPopupBinding) {
        val isViolentmonkey = extensionId == ExtensionManager.VIOLENTMONKEY_ID
        b.tvExtensionPopupTitle.text = extensionTitle
        b.ivExtensionPopupIcon.setImageResource(
            if (isViolentmonkey) R.drawable.ic_code else R.drawable.ic_shield
        )
        val tintColor = ContextCompat.getColor(
            requireContext(),
            if (isViolentmonkey) R.color.accent_primary else R.color.accent_shield_active
        )
        ImageViewCompat.setImageTintList(b.ivExtensionPopupIcon, ColorStateList.valueOf(tintColor))
    }

    override fun onDismiss(dialog: DialogInterface) {
        cleanupSession()
        super.onDismiss(dialog)
    }

    override fun onDestroyView() {
        cleanupSession()
        _binding = null
        super.onDestroyView()
    }

    private fun cleanupSession() {
        _binding?.extensionGeckoView?.releaseSession()
        popupSession?.let {
            if (it.isOpen) it.close()
        }
        popupSession = null
    }

    companion object {
        const val TAG = "ExtensionPopupDialog"
    }
}

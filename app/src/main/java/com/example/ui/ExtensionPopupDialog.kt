package com.example.ui

import android.content.DialogInterface
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import com.example.BrowserApplication
import com.example.R
import com.example.databinding.DialogExtensionPopupBinding
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import org.mozilla.geckoview.GeckoSession

/**
 * Displays the live uBlock Origin WebExtension popup UI inside a secondary GeckoView,
 * allowing 1-tap site whitelisting (power button), element picking, and opening the full Dashboard.
 */
class ExtensionPopupDialog : BottomSheetDialogFragment() {

    private var _binding: DialogExtensionPopupBinding? = null
    private val binding get() = _binding!!

    private var popupSession: GeckoSession? = null

    fun attachPopupSession(session: GeckoSession) {
        popupSession = session
        session.contentDelegate = object : GeckoSession.ContentDelegate {
            override fun onCloseRequest(session: GeckoSession) {
                activity?.runOnUiThread {
                    if (isAdded && !isStateSaved) {
                        dismissAllowingStateLoss()
                    }
                }
            }
        }
        _binding?.extensionGeckoView?.let { gv ->
            gv.coverUntilFirstPaint(ContextCompat.getColor(requireContext(), R.color.bg_sheet))
            gv.setSession(session)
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

        val bgColor = ContextCompat.getColor(requireContext(), R.color.bg_sheet)
        binding.extensionGeckoView.coverUntilFirstPaint(bgColor)
        popupSession?.let { binding.extensionGeckoView.setSession(it) }

        binding.btnOpenUblockDashboard.setOnClickListener {
            val app = requireActivity().application as BrowserApplication
            app.extensionManager.openUBlockDashboard()
            dismissAllowingStateLoss()
        }

        binding.btnCloseExtensionPopup.setOnClickListener {
            dismissAllowingStateLoss()
        }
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

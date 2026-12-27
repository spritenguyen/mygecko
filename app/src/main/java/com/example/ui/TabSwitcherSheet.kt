package com.example.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.example.BrowserApplication
import com.example.R
import com.example.core.BrowserTab
import com.example.databinding.BottomSheetTabsBinding
import com.example.databinding.ItemTabBinding
import com.example.security.UrlSecurityHelper
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.tabs.TabLayout
import kotlinx.coroutines.launch

class TabSwitcherSheet : BottomSheetDialogFragment() {

    interface Listener {
        fun onTabSelected(tabId: String)
        fun onTabClosed(tabId: String)
        fun onCreateNewTab(isPrivate: Boolean)
        fun onCloseAllPrivateTabs()
    }

    private var _binding: BottomSheetTabsBinding? = null
    private val binding get() = _binding!!

    private var showPrivateTabs = false
    private lateinit var adapter: TabListAdapter

    private val listener: Listener?
        get() = activity as? Listener

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomSheetTabsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val app = requireActivity().application as BrowserApplication
        showPrivateTabs = app.tabManager.getActiveTab()?.isPrivate == true

        adapter = TabListAdapter(
            onSelect = { tab ->
                listener?.onTabSelected(tab.id)
                dismiss()
            },
            onClose = { tab ->
                listener?.onTabClosed(tab.id)
            }
        )

        binding.rvTabs.layoutManager = LinearLayoutManager(requireContext())
        binding.rvTabs.adapter = adapter

        if (showPrivateTabs) {
            binding.tabModeLayout.getTabAt(1)?.select()
        }

        binding.tabModeLayout.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                showPrivateTabs = tab.position == 1
                renderState(app.tabManager.state.value.tabs, app.tabManager.state.value.activeTabId)
            }

            override fun onTabUnselected(tab: TabLayout.Tab) = Unit
            override fun onTabReselected(tab: TabLayout.Tab) = Unit
        })

        binding.btnNewNormalTab.setOnClickListener {
            listener?.onCreateNewTab(isPrivate = false)
            dismiss()
        }

        binding.btnNewPrivateTab.setOnClickListener {
            listener?.onCreateNewTab(isPrivate = true)
            dismiss()
        }

        binding.btnCloseAllPrivate.setOnClickListener {
            listener?.onCloseAllPrivateTabs()
            dismiss()
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                app.tabManager.state.collect { state ->
                    val normalCount = state.normalTabs.size
                    val privateCount = state.privateTabs.size
                    binding.tabModeLayout.getTabAt(0)?.text =
                        "${getString(R.string.tabs_normal_header)} ($normalCount)"
                    binding.tabModeLayout.getTabAt(1)?.text =
                        "${getString(R.string.tabs_private_header)} ($privateCount)"
                    renderState(state.tabs, state.activeTabId)
                }
            }
        }
    }

    private fun renderState(allTabs: List<BrowserTab>, activeTabId: String?) {
        val filtered = allTabs.filter { it.isPrivate == showPrivateTabs }
        adapter.activeTabId = activeTabId
        adapter.submitList(filtered)

        binding.tvEmptyPrivate.visibility =
            if (showPrivateTabs && filtered.isEmpty()) View.VISIBLE else View.GONE
        binding.btnCloseAllPrivate.visibility =
            if (showPrivateTabs && filtered.isNotEmpty()) View.VISIBLE else View.GONE
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }

    private class TabListAdapter(
        private val onSelect: (BrowserTab) -> Unit,
        private val onClose: (BrowserTab) -> Unit
    ) : ListAdapter<BrowserTab, TabListAdapter.TabViewHolder>(DIFF) {

        var activeTabId: String? = null

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): TabViewHolder {
            val binding = ItemTabBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return TabViewHolder(binding)
        }

        override fun onBindViewHolder(holder: TabViewHolder, position: Int) {
            holder.bind(getItem(position), activeTabId)
        }

        inner class TabViewHolder(
            private val binding: ItemTabBinding
        ) : RecyclerView.ViewHolder(binding.root) {

            fun bind(tab: BrowserTab, activeId: String?) {
                val ctx = binding.root.context
                val isActive = tab.id == activeId
                val host = UrlSecurityHelper.extractHost(tab.url)
                binding.tvTabTitle.text = tab.title.ifBlank {
                    host.ifBlank { ctx.getString(R.string.tab_untitled) }
                }
                binding.tvTabUrl.text = host.ifBlank { tab.url }

                binding.ivTabIcon.setImageResource(
                    if (tab.isPrivate) R.drawable.ic_private_mask else R.drawable.ic_public
                )
                val iconTint = ContextCompat.getColor(
                    ctx,
                    if (tab.isPrivate) R.color.accent_private else R.color.accent_primary
                )
                binding.ivTabIcon.setColorFilter(iconTint)

                val strokeColor = ContextCompat.getColor(
                    ctx,
                    when {
                        isActive && tab.isPrivate -> R.color.accent_private
                        isActive -> R.color.accent_primary
                        else -> R.color.divider_hairline
                    }
                )
                binding.cardTab.strokeColor = strokeColor
                binding.cardTab.strokeWidth = if (isActive) {
                    (2 * ctx.resources.displayMetrics.density).toInt()
                } else {
                    (1 * ctx.resources.displayMetrics.density).toInt()
                }

                binding.tvHibernateBadge.visibility =
                    if (tab.isHibernated && !isActive) View.VISIBLE else View.GONE

                binding.cardTab.setOnClickListener { onSelect(tab) }
                binding.btnCloseTab.setOnClickListener { onClose(tab) }
            }
        }

        companion object {
            private val DIFF = object : DiffUtil.ItemCallback<BrowserTab>() {
                override fun areItemsTheSame(oldItem: BrowserTab, newItem: BrowserTab): Boolean =
                    oldItem.id == newItem.id

                override fun areContentsTheSame(oldItem: BrowserTab, newItem: BrowserTab): Boolean =
                    oldItem.title == newItem.title &&
                        oldItem.url == newItem.url &&
                        oldItem.isPrivate == newItem.isPrivate &&
                        oldItem.isHibernated == newItem.isHibernated
            }
        }
    }

    companion object {
        const val TAG = "TabSwitcherSheet"
    }
}

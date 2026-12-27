package com.example.ui

import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.enableEdgeToEdge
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
import com.example.BrowserApplication
import com.example.R
import com.example.databinding.ActivityBookmarksBinding
import com.example.databinding.ItemBookmarkHistoryBinding
import com.example.security.UrlSecurityHelper
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.tabs.TabLayout
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

@OptIn(ExperimentalCoroutinesApi::class)
class BookmarksActivity : AppCompatActivity() {

    private lateinit var binding: ActivityBookmarksBinding
    private val selectedTab = MutableStateFlow(0) // 0 = Bookmarks, 1 = History
    private val searchQuery = MutableStateFlow("")

    private data class DisplayEntry(
        val id: Long,
        val title: String,
        val url: String,
        val isHistory: Boolean
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityBookmarksBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.bookmarksRoot) { v, insets ->
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(sys.left, sys.top, sys.right, sys.bottom)
            insets
        }

        val app = application as BrowserApplication
        val repo = app.repository

        binding.toolbarBookmarks.setNavigationOnClickListener { finish() }

        val adapter = EntryAdapter(
            onClick = { entry ->
                setResult(RESULT_OK, Intent().putExtra(EXTRA_SELECTED_URL, entry.url))
                finish()
            },
            onDelete = { entry ->
                lifecycleScope.launch {
                    if (entry.isHistory) repo.deleteHistoryItem(entry.id)
                    else repo.deleteBookmark(entry.id)
                }
            }
        )

        binding.rvItems.layoutManager = LinearLayoutManager(this)
        binding.rvItems.adapter = adapter

        binding.tabLayoutBookmarks.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                selectedTab.value = tab.position
                binding.btnClearHistory.visibility = if (tab.position == 1) View.VISIBLE else View.GONE
            }

            override fun onTabUnselected(tab: TabLayout.Tab) = Unit
            override fun onTabReselected(tab: TabLayout.Tab) = Unit
        })

        binding.etSearchItems.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                searchQuery.value = s?.toString().orEmpty()
            }

            override fun afterTextChanged(s: Editable?) = Unit
        })

        binding.btnClearHistory.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.action_clear_history)
                .setMessage(R.string.dialog_clear_data_message)
                .setNegativeButton(R.string.dialog_cancel, null)
                .setPositiveButton(R.string.dialog_confirm) { _, _ ->
                    lifecycleScope.launch { repo.clearHistory() }
                }
                .show()
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(selectedTab, searchQuery) { tab, query -> tab to query }
                    .flatMapLatest { (tab, query) ->
                        if (tab == 0) {
                            repo.observeBookmarks(query).map { list ->
                                list.map { DisplayEntry(it.id, it.title, it.url, isHistory = false) }
                            }
                        } else {
                            repo.observeHistory(query).map { list ->
                                list.map { DisplayEntry(it.id, it.title, it.url, isHistory = true) }
                            }
                        }
                    }
                    .collect { entries ->
                        adapter.submitList(entries)
                        binding.tvEmptyState.visibility =
                            if (entries.isEmpty()) View.VISIBLE else View.GONE
                        binding.tvEmptyState.setText(
                            if (selectedTab.value == 0) R.string.empty_bookmarks
                            else R.string.empty_history
                        )
                    }
            }
        }
    }

    private class EntryAdapter(
        private val onClick: (DisplayEntry) -> Unit,
        private val onDelete: (DisplayEntry) -> Unit
    ) : ListAdapter<DisplayEntry, EntryAdapter.VH>(DIFF) {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val binding = ItemBookmarkHistoryBinding.inflate(
                LayoutInflater.from(parent.context),
                parent,
                false
            )
            return VH(binding)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            holder.bind(getItem(position))
        }

        inner class VH(private val binding: ItemBookmarkHistoryBinding) :
            RecyclerView.ViewHolder(binding.root) {

            fun bind(item: DisplayEntry) {
                binding.ivItemIcon.setImageResource(
                    if (item.isHistory) R.drawable.ic_history else R.drawable.ic_bookmark_filled
                )
                val host = UrlSecurityHelper.extractHost(item.url)
                binding.tvItemTitle.text = item.title.ifBlank { host.ifBlank { item.url } }
                binding.tvItemUrl.text = host.ifBlank { item.url }
                binding.root.setOnClickListener { onClick(item) }
                binding.btnDeleteItem.setOnClickListener { onDelete(item) }
            }
        }

        companion object {
            private val DIFF = object : DiffUtil.ItemCallback<DisplayEntry>() {
                override fun areItemsTheSame(oldItem: DisplayEntry, newItem: DisplayEntry): Boolean =
                    oldItem.id == newItem.id && oldItem.isHistory == newItem.isHistory

                override fun areContentsTheSame(oldItem: DisplayEntry, newItem: DisplayEntry): Boolean =
                    oldItem == newItem
            }
        }
    }

    companion object {
        const val EXTRA_SELECTED_URL = "selected_url"
    }
}

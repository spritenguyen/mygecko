package com.example.data.db

import kotlinx.coroutines.flow.Flow

class BrowserRepository(
    private val bookmarkDao: BookmarkDao,
    private val historyDao: HistoryDao,
    private val savedTabDao: SavedTabDao
) {
    fun observeBookmarks(query: String = ""): Flow<List<BookmarkEntity>> {
        val trimmed = query.trim()
        return if (trimmed.isEmpty()) bookmarkDao.observeAll() else bookmarkDao.search(trimmed)
    }

    suspend fun isBookmarked(url: String): Boolean = bookmarkDao.existsByUrl(url)

    suspend fun toggleBookmark(title: String, url: String): Boolean {
        return if (bookmarkDao.existsByUrl(url)) {
            bookmarkDao.deleteByUrl(url)
            false
        } else {
            bookmarkDao.upsert(BookmarkEntity(title = title.ifBlank { url }, url = url))
            true
        }
    }

    suspend fun deleteBookmark(id: Long) = bookmarkDao.deleteById(id)

    fun observeHistory(query: String = ""): Flow<List<HistoryEntity>> {
        val trimmed = query.trim()
        return if (trimmed.isEmpty()) historyDao.observeRecent() else historyDao.search(trimmed)
    }

    suspend fun recordHistory(title: String, url: String) {
        if (url.isBlank() || url.startsWith("about:") || url.startsWith("moz-extension:")) return
        historyDao.insert(HistoryEntity(title = title.ifBlank { url }, url = url))
    }

    suspend fun deleteHistoryItem(id: Long) = historyDao.deleteById(id)

    suspend fun clearHistory() = historyDao.clearAll()

    suspend fun loadSavedTabs(): List<SavedTabEntity> = savedTabDao.getAllOnce()

    suspend fun saveTab(tab: SavedTabEntity) = savedTabDao.upsert(tab)

    suspend fun deleteSavedTab(tabId: String) = savedTabDao.deleteById(tabId)

    suspend fun clearSavedTabs() = savedTabDao.clearAll()
}

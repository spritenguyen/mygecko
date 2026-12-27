package com.example.data.db

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * Persists normal tab metadata and serialized GeckoSession.SessionState safely in Room
 * instead of Activity Bundle to avoid TransactionTooLargeException.
 * Private tabs are NEVER written to this table.
 */
@Entity(tableName = "saved_tabs")
data class SavedTabEntity(
    @PrimaryKey val tabId: String,
    val url: String,
    val title: String,
    val isDesktopMode: Boolean = false,
    val sessionStateJson: String? = null,
    val lastAccessedAt: Long = System.currentTimeMillis(),
    val position: Int = 0
)

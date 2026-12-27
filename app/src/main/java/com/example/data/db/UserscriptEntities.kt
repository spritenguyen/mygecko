package com.example.data.db

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "userscripts",
    indices = [
        Index(value = ["namespace", "name"], unique = true),
        Index(value = ["enabled"])
    ]
)
data class UserscriptEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val name: String,
    val namespace: String,
    val version: String,
    val author: String,
    val description: String,
    val sourceCode: String,
    val matchesJson: String,
    val includesJson: String,
    val excludesJson: String,
    val excludeMatchesJson: String,
    val grantsJson: String,
    val requiresJson: String,
    val resourcesJson: String,
    val connectsJson: String,
    val runAt: String,
    val noFrames: Boolean,
    val iconUrl: String,
    val sourceUrl: String,
    val updateUrl: String,
    val downloadUrl: String,
    val enabled: Boolean = true,
    val installedAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "userscript_storage",
    primaryKeys = ["scriptId", "storageKey"],
    foreignKeys = [
        ForeignKey(
            entity = UserscriptEntity::class,
            parentColumns = ["id"],
            childColumns = ["scriptId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index(value = ["scriptId"])]
)
data class UserscriptStorageEntity(
    val scriptId: Long,
    val storageKey: String,
    val valueJson: String,
    val updatedAt: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "userscript_resources",
    primaryKeys = ["scriptId", "resourceType", "resourceName"],
    foreignKeys = [
        ForeignKey(
            entity = UserscriptEntity::class,
            parentColumns = ["id"],
            childColumns = ["scriptId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index(value = ["scriptId"])]
)
data class UserscriptResourceEntity(
    val scriptId: Long,
    /** "require" or "resource" */
    val resourceType: String,
    /** URL for @require, logical name for @resource */
    val resourceName: String,
    val url: String,
    val mimeType: String,
    val textContent: String,
    val dataUri: String,
    val fetchedAt: Long = System.currentTimeMillis()
)

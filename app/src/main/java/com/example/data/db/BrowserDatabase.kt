package com.example.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        BookmarkEntity::class,
        HistoryEntity::class,
        SavedTabEntity::class,
        UserscriptEntity::class,
        UserscriptStorageEntity::class,
        UserscriptResourceEntity::class
    ],
    version = 2,
    exportSchema = false
)
abstract class BrowserDatabase : RoomDatabase() {
    abstract fun bookmarkDao(): BookmarkDao
    abstract fun historyDao(): HistoryDao
    abstract fun savedTabDao(): SavedTabDao
    abstract fun userscriptDao(): UserscriptDao
    abstract fun userscriptStorageDao(): UserscriptStorageDao
    abstract fun userscriptResourceDao(): UserscriptResourceDao

    companion object {
        @Volatile
        private var instance: BrowserDatabase? = null

        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `userscripts` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `name` TEXT NOT NULL,
                        `namespace` TEXT NOT NULL,
                        `version` TEXT NOT NULL,
                        `author` TEXT NOT NULL,
                        `description` TEXT NOT NULL,
                        `sourceCode` TEXT NOT NULL,
                        `matchesJson` TEXT NOT NULL,
                        `includesJson` TEXT NOT NULL,
                        `excludesJson` TEXT NOT NULL,
                        `excludeMatchesJson` TEXT NOT NULL,
                        `grantsJson` TEXT NOT NULL,
                        `requiresJson` TEXT NOT NULL,
                        `resourcesJson` TEXT NOT NULL,
                        `connectsJson` TEXT NOT NULL,
                        `runAt` TEXT NOT NULL,
                        `noFrames` INTEGER NOT NULL,
                        `iconUrl` TEXT NOT NULL,
                        `sourceUrl` TEXT NOT NULL,
                        `updateUrl` TEXT NOT NULL,
                        `downloadUrl` TEXT NOT NULL,
                        `enabled` INTEGER NOT NULL,
                        `installedAt` INTEGER NOT NULL,
                        `updatedAt` INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS `index_userscripts_namespace_name` ON `userscripts` (`namespace`, `name`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_userscripts_enabled` ON `userscripts` (`enabled`)"
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `userscript_storage` (
                        `scriptId` INTEGER NOT NULL,
                        `storageKey` TEXT NOT NULL,
                        `valueJson` TEXT NOT NULL,
                        `updatedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`scriptId`, `storageKey`),
                        FOREIGN KEY(`scriptId`) REFERENCES `userscripts`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_userscript_storage_scriptId` ON `userscript_storage` (`scriptId`)"
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `userscript_resources` (
                        `scriptId` INTEGER NOT NULL,
                        `resourceType` TEXT NOT NULL,
                        `resourceName` TEXT NOT NULL,
                        `url` TEXT NOT NULL,
                        `mimeType` TEXT NOT NULL,
                        `textContent` TEXT NOT NULL,
                        `dataUri` TEXT NOT NULL,
                        `fetchedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`scriptId`, `resourceType`, `resourceName`),
                        FOREIGN KEY(`scriptId`) REFERENCES `userscripts`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_userscript_resources_scriptId` ON `userscript_resources` (`scriptId`)"
                )
            }
        }

        fun getInstance(context: Context): BrowserDatabase {
            return instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    BrowserDatabase::class.java,
                    "geckolite_browser.db"
                ).addMigrations(MIGRATION_1_2)
                    .fallbackToDestructiveMigrationOnDowngrade(dropAllTables = true)
                    .build()
                    .also { instance = it }
            }
        }
    }
}

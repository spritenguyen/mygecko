package com.example.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface UserscriptDao {
    @Query("SELECT * FROM userscripts ORDER BY enabled DESC, updatedAt DESC")
    fun observeAll(): Flow<List<UserscriptEntity>>

    @Query("SELECT * FROM userscripts ORDER BY enabled DESC, updatedAt DESC")
    suspend fun getAllOnce(): List<UserscriptEntity>

    @Query("SELECT * FROM userscripts WHERE enabled = 1 ORDER BY id ASC")
    suspend fun getAllEnabledOnce(): List<UserscriptEntity>

    @Query("SELECT * FROM userscripts WHERE id = :id LIMIT 1")
    suspend fun getById(id: Long): UserscriptEntity?

    @Query("SELECT * FROM userscripts WHERE namespace = :namespace AND name = :name LIMIT 1")
    suspend fun getByIdentity(namespace: String, name: String): UserscriptEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(script: UserscriptEntity): Long

    @Update
    suspend fun update(script: UserscriptEntity)

    @Query("UPDATE userscripts SET enabled = :enabled, updatedAt = :updatedAt WHERE id = :id")
    suspend fun setEnabled(id: Long, enabled: Boolean, updatedAt: Long = System.currentTimeMillis())

    @Query("DELETE FROM userscripts WHERE id = :id")
    suspend fun deleteById(id: Long)
}

@Dao
interface UserscriptStorageDao {
    @Query("SELECT * FROM userscript_storage WHERE scriptId = :scriptId")
    suspend fun getAllForScript(scriptId: Long): List<UserscriptStorageEntity>

    @Query("SELECT * FROM userscript_storage WHERE scriptId IN (:scriptIds)")
    suspend fun getAllForScripts(scriptIds: List<Long>): List<UserscriptStorageEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entry: UserscriptStorageEntity)

    @Query("DELETE FROM userscript_storage WHERE scriptId = :scriptId AND storageKey = :key")
    suspend fun deleteKey(scriptId: Long, key: String)

    @Query("DELETE FROM userscript_storage WHERE scriptId = :scriptId")
    suspend fun clearScriptStorage(scriptId: Long)
}

@Dao
interface UserscriptResourceDao {
    @Query("SELECT * FROM userscript_resources WHERE scriptId = :scriptId")
    suspend fun getAllForScript(scriptId: Long): List<UserscriptResourceEntity>

    @Query("SELECT * FROM userscript_resources WHERE scriptId IN (:scriptIds)")
    suspend fun getAllForScripts(scriptIds: List<Long>): List<UserscriptResourceEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(resources: List<UserscriptResourceEntity>)

    @Query("DELETE FROM userscript_resources WHERE scriptId = :scriptId")
    suspend fun deleteForScript(scriptId: Long)
}

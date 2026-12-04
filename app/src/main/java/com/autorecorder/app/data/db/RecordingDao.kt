package com.autorecorder.app.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface RecordingDao {

    @Query("SELECT * FROM recordings ORDER BY startTimeMs DESC")
    fun observeAllDesc(): Flow<List<RecordingEntity>>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(entity: RecordingEntity): Long

    @Query("SELECT filePath FROM recordings")
    suspend fun getAllFilePaths(): List<String>

    @Query("SELECT * FROM recordings ORDER BY startTimeMs DESC LIMIT 1")
    suspend fun getLatest(): RecordingEntity?

    @Query("UPDATE recordings SET isStarred = :starred WHERE id = :id")
    suspend fun setStarred(id: Long, starred: Boolean)

    @Query("DELETE FROM recordings WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("SELECT * FROM recordings WHERE isStarred = 0 ORDER BY startTimeMs ASC")
    suspend fun getNonStarredAsc(): List<RecordingEntity>

    @Query("SELECT COALESCE(SUM(fileSizeBytes), 0) FROM recordings")
    suspend fun getTotalSizeBytes(): Long
}

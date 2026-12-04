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

    @Query("SELECT * FROM recordings WHERE id = :id LIMIT 1")
    suspend fun getById(id: Long): RecordingEntity?

    @Query("UPDATE recordings SET isStarred = :starred WHERE id = :id")
    suspend fun setStarred(id: Long, starred: Boolean)

    @Query("UPDATE recordings SET note = :note WHERE id = :id")
    suspend fun updateNote(id: Long, note: String?)

    @Query("UPDATE recordings SET publicExportUri = :uri WHERE id = :id")
    suspend fun updatePublicExportUri(id: Long, uri: String?)

    @Query("DELETE FROM recordings WHERE id = :id AND isStarred = 0")
    suspend fun deleteNonStarredById(id: Long): Int

    @Query("SELECT * FROM recordings WHERE isStarred = 0 ORDER BY startTimeMs ASC")
    suspend fun getNonStarredAsc(): List<RecordingEntity>

    @Query("SELECT COALESCE(SUM(fileSizeBytes), 0) FROM recordings")
    suspend fun getTotalSizeBytes(): Long

    @Query("UPDATE recordings SET asrStatus = :asrStatus, transcript = :transcript WHERE id = :id")
    suspend fun updateAsrState(id: Long, asrStatus: Int, transcript: String?)

    @Query("UPDATE recordings SET asrStatus = :asrStatus WHERE id = :id")
    suspend fun updateAsrStatusOnly(id: Long, asrStatus: Int)

    @Query("UPDATE recordings SET asrStatus = 0 WHERE asrStatus = 1")
    suspend fun resetStuckAsrStatus()

    @Query("SELECT * FROM recordings WHERE asrStatus IN (0, 3) ORDER BY startTimeMs DESC LIMIT :limit")
    suspend fun getPendingAsrDesc(limit: Int = 40): List<RecordingEntity>

    @Query("SELECT COUNT(*) FROM recordings WHERE asrStatus IN (0, 3)")
    fun observePendingAsrCount(): Flow<Int>
}

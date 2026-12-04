package com.autorecorder.app.data.db

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Room entity representing a persisted ADTS `.aac` speech segment.
 *
 * `filePath` is uniquely indexed so concurrent [OrphanFileRecovery] runs and normal
 * segment finalization can never insert duplicate rows for the same recording file.
 */
@Entity(
    tableName = "recordings",
    indices = [
        Index(value = ["filePath"], unique = true),
        Index(value = ["dateKey"]),
        Index(value = ["startTimeMs"])
    ]
)
data class RecordingEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val filePath: String,
    val fileName: String,
    val dateKey: String,
    val sampleRate: Int = 16_000,
    val startTimeMs: Long,
    val endTimeMs: Long,
    val durationMs: Long,
    val fileSizeBytes: Long,
    val peakRms: Int,
    val isStarred: Boolean = false,
    val isRecovered: Boolean = false,
    val note: String? = null,
    val publicExportUri: String? = null,
    val transcript: String? = null,
    val asrStatus: Int = AsrStatus.NONE
)

object AsrStatus {
    const val NONE = 0
    const val RUNNING = 1
    const val DONE = 2
    const val FAILED = 3
}

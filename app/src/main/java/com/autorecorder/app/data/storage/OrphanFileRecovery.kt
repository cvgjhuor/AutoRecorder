package com.autorecorder.app.data.storage

import android.content.Context
import com.autorecorder.app.audio.AdtsFrameScanner
import com.autorecorder.app.data.db.AppDatabase
import com.autorecorder.app.data.db.RecordingEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Scans `recordings/YYYY-MM-DD/` on startup to recover `.aac` files left unindexed after
 * sudden 0% power loss or kernel OOM termination.
 */
object OrphanFileRecovery {

    private const val MIN_VALID_ORPHAN_BYTES = 1024L

    suspend fun recoverOrphans(context: Context): Int = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val root = RecordingFileManager.getRecordingsRoot(appContext)
        if (!root.exists()) return@withContext 0

        val dao = AppDatabase.getInstance(appContext).recordingDao()
        val knownPaths = dao.getAllFilePaths().toHashSet()
        val activePath = ActiveRecordingTracker.activeFilePath

        var recoveredCount = 0

        root.walkTopDown()
            .filter { it.isFile && it.extension.equals("aac", ignoreCase = true) }
            .forEach { file ->
                val path = file.absolutePath
                // Never touch the file currently being written by L2 encoder.
                if (path == activePath || path == ActiveRecordingTracker.activeFilePath) {
                    return@forEach
                }
                if (knownPaths.contains(path)) {
                    return@forEach
                }

                val size = file.length()
                if (size < MIN_VALID_ORPHAN_BYTES) {
                    runCatching { file.delete() }
                    return@forEach
                }

                val scan = AdtsFrameScanner.scanFile(file)
                if (scan.validFrameCount <= 0 || scan.durationMs <= 0L) {
                    runCatching { file.delete() }
                    return@forEach
                }

                val parsedStart = RecordingFileManager.parseStartTimeMsFromFileName(file.name)
                val startTimeMs = parsedStart ?: (file.lastModified() - scan.durationMs).coerceAtLeast(0L)
                val endTimeMs = startTimeMs + scan.durationMs
                val dateKey = RecordingFileManager.formatDateKey(startTimeMs)

                val entity = RecordingEntity(
                    filePath = path,
                    fileName = file.name,
                    dateKey = dateKey,
                    sampleRate = scan.sampleRateHz,
                    startTimeMs = startTimeMs,
                    endTimeMs = endTimeMs,
                    durationMs = scan.durationMs,
                    fileSizeBytes = size,
                    peakRms = 0,
                    isStarred = false,
                    isRecovered = true
                )
                val rowId = dao.insertIgnore(entity)
                if (rowId > 0L) {
                    recoveredCount++
                }
            }

        RecordingFileManager.pruneEmptyDateDirectories(root)
        recoveredCount
    }
}

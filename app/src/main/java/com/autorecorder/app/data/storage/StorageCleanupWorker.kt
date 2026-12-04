package com.autorecorder.app.data.storage

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.autorecorder.app.data.db.AppDatabase
import com.autorecorder.app.data.prefs.SettingsRepository
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Daily FIFO quota worker enforcing "maxStorageMb OR maxRetentionDays" (whichever hits first)
 * while exempting starred clips and deferring cleanup when battery is < 15% and not charging.
 */
class StorageCleanupWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        if (isBatteryCriticallyLow()) {
            // Iron Rule 2: preserve all remaining power for recording below 15%.
            return Result.retry()
        }

        val settings = SettingsRepository.getInstance(applicationContext).getSnapshot()
        if (settings.maxStorageMb <= 0 && settings.maxRetentionDays <= 0) {
            return Result.success()
        }

        val dao = AppDatabase.getInstance(applicationContext).recordingDao()
        val activePath = ActiveRecordingTracker.activeFilePath

        val enforceSpaceLimit = settings.maxStorageMb > 0
        val enforceAgeLimit = settings.maxRetentionDays > 0
        val maxBytes = settings.maxStorageMb.toLong() * 1024L * 1024L
        val maxAgeMs = settings.maxRetentionDays.toLong() * DAY_MS
        val cutoffTimeMs = System.currentTimeMillis() - maxAgeMs

        var totalBytes = dao.getTotalSizeBytes()
        val candidates = dao.getNonStarredAsc()

        for (item in candidates) {
            val overSpace = enforceSpaceLimit && totalBytes > maxBytes
            val overAge = enforceAgeLimit && item.startTimeMs < cutoffTimeMs
            if (!overSpace && !overAge) break
            if (item.isStarred || item.filePath == activePath) continue

            val deletedRows = dao.deleteNonStarredById(item.id)
            if (deletedRows > 0) {
                val file = File(item.filePath)
                if (file.exists()) {
                    runCatching { file.delete() }
                }
                totalBytes = (totalBytes - item.fileSizeBytes).coerceAtLeast(0L)
            }
        }

        RecordingFileManager.pruneEmptyDateDirectories(
            RecordingFileManager.getRecordingsRoot(applicationContext)
        )
        return Result.success()
    }

    private fun isBatteryCriticallyLow(): Boolean {
        val status = applicationContext.registerReceiver(
            null,
            IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        ) ?: return false
        val level = status.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = status.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        val plugged = status.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        if (level < 0 || scale <= 0) return false
        val pct = (level * 100) / scale
        return pct < 15 && plugged == 0
    }

    companion object {
        private const val UNIQUE_WORK_NAME = "daily_storage_cleanup"
        private const val DAY_MS = 24L * 60L * 60L * 1_000L

        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<StorageCleanupWorker>(24, TimeUnit.HOURS)
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
                UNIQUE_WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request
            )
        }
    }
}

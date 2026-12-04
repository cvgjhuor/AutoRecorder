package com.autorecorder.app.asr

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.autorecorder.app.data.prefs.SettingsRepository
import java.util.concurrent.TimeUnit

/**
 * Periodic worker that converts pending recordings into searchable text in the isolated `:asr`
 * child process strictly while the device is plugged in and battery is not low.
 */
class ChargingAsrWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val settings = SettingsRepository.getInstance(applicationContext).getSnapshot()
        if (!settings.autoAsrWhileCharging) return Result.success()
        AsrCoordinator.transcribePendingBatch(applicationContext, requireCharging = true)
        return Result.success()
    }

    companion object {
        private const val UNIQUE_WORK_NAME = "charging_offline_asr"

        fun schedule(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiresCharging(true)
                .setRequiresBatteryNotLow(true)
                .build()

            val request = PeriodicWorkRequestBuilder<ChargingAsrWorker>(2, TimeUnit.HOURS)
                .setConstraints(constraints)
                .build()

            WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
                UNIQUE_WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request
            )
        }
    }
}

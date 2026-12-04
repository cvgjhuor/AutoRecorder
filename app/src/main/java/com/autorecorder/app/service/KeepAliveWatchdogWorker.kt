package com.autorecorder.app.service

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.autorecorder.app.data.prefs.SettingsRepository
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.TimeUnit

/**
 * Shared Android 14+ compliant recovery helper for boot and periodic watchdog checks.
 */
object ServiceRecoveryHelper {

    private val recoveryMutex = Mutex()

    suspend fun attemptStartOrNotify(context: Context, fallbackReason: String) =
        recoveryMutex.withLock {
            val appContext = context.applicationContext
            val settings = SettingsRepository.getInstance(appContext).getSnapshot()
            if (!settings.isRecordingEnabled) return@withLock
            if (ServiceStateBus.state.value.isServiceRunning) return@withLock

            val hasMic = ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            if (!hasMic) {
                NotificationHelper.showRecoveryNotification(
                    appContext,
                    "麦克风权限已被系统收回，点击此处重新授权并恢复监听。"
                )
                return@withLock
            }

            val startIntent = Intent(appContext, AlwaysOnRecordService::class.java).apply {
                action = AlwaysOnRecordService.ACTION_START
            }

            try {
                ContextCompat.startForegroundService(appContext, startIntent)
            } catch (_: Throwable) {
                // Expected on Android 14+ when app lacks an active while-in-use foreground context.
                NotificationHelper.showRecoveryNotification(appContext, fallbackReason)
            }
        }
}

/**
 * Periodic watchdog detecting unexpected OEM background kills when the master toggle is still ON.
 */
class KeepAliveWatchdogWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        ServiceRecoveryHelper.attemptStartOrNotify(
            applicationContext,
            "后台监听服务被系统暂停，点击此处 1 秒恢复 24 小时监听。"
        )
        return Result.success()
    }

    companion object {
        private const val WORK_NAME = "keep_alive_watchdog"

        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<KeepAliveWatchdogWorker>(
                15,
                TimeUnit.MINUTES
            ).build()
            WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request
            )
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context.applicationContext).cancelUniqueWork(WORK_NAME)
        }
    }
}

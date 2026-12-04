package com.autorecorder.app

import android.app.Application
import com.autorecorder.app.data.storage.OrphanFileRecovery
import com.autorecorder.app.data.storage.StorageCleanupWorker
import com.autorecorder.app.data.prefs.SettingsRepository
import com.autorecorder.app.service.KeepAliveWatchdogWorker
import com.autorecorder.app.service.NotificationHelper
import com.autorecorder.app.service.ServiceRecoveryHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Application entry point initializing notification channels, daily FIFO cleanup,
 * orphan power-loss recovery, and watchdog monitoring.
 */
class AutoRecorderApp : Application() {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        NotificationHelper.ensureChannels(this)
        StorageCleanupWorker.schedule(this)

        appScope.launch {
            OrphanFileRecovery.recoverOrphans(this@AutoRecorderApp)
            if (SettingsRepository.getInstance(this@AutoRecorderApp).getSnapshot().isRecordingEnabled) {
                KeepAliveWatchdogWorker.schedule(this@AutoRecorderApp)
                ServiceRecoveryHelper.attemptStartOrNotify(
                    this@AutoRecorderApp,
                    "应用重启后监听尚未运行，点击此处恢复 24 小时人声监听。"
                )
            }
        }
    }
}

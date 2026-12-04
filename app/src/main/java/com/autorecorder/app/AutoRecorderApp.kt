package com.autorecorder.app

import android.app.Application
import com.autorecorder.app.asr.AsrModelManager
import com.autorecorder.app.asr.ChargingAsrWorker
import com.autorecorder.app.data.db.AppDatabase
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
        if (getProcessName() != packageName) {
            // Child processes (e.g. `:asr`) must not touch WorkManager, DataStore, or Room.
            return
        }
        NotificationHelper.ensureChannels(this)
        StorageCleanupWorker.schedule(this)

        appScope.launch {
            AppDatabase.getInstance(this@AutoRecorderApp).recordingDao().resetStuckAsrStatus()
            val settings = SettingsRepository.getInstance(this@AutoRecorderApp).getSnapshot()
            AsrModelManager.refreshState(this@AutoRecorderApp, settings.asrModelPreset)
            ChargingAsrWorker.schedule(this@AutoRecorderApp)
            OrphanFileRecovery.recoverOrphans(this@AutoRecorderApp)
            if (settings.isRecordingEnabled) {
                KeepAliveWatchdogWorker.schedule(this@AutoRecorderApp)
                ServiceRecoveryHelper.attemptStartOrNotify(
                    this@AutoRecorderApp,
                    "应用重启后语音笔记服务尚未运行，点此恢复。"
                )
            }
        }
    }
}

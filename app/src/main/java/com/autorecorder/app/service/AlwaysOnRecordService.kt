package com.autorecorder.app.service

import android.Manifest
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.service.quicksettings.TileService
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.autorecorder.app.audio.AudioCapturePipeline
import com.autorecorder.app.audio.EncodedSegmentSummary
import com.autorecorder.app.audio.PipelineState
import com.autorecorder.app.audio.SampleRateProfile
import com.autorecorder.app.data.db.AppDatabase
import com.autorecorder.app.data.db.RecordingEntity
import com.autorecorder.app.data.prefs.AppSettings
import com.autorecorder.app.data.prefs.SettingsRepository
import com.autorecorder.app.data.storage.ActiveRecordingTracker
import com.autorecorder.app.data.storage.ExportOutcome
import com.autorecorder.app.data.storage.PublicExportManager
import com.autorecorder.app.data.storage.RecordingFileManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 24-hour foreground microphone service (`foregroundServiceType="microphone"`).
 */
class AlwaysOnRecordService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    // Outlives serviceScope.cancel() in onDestroy() so final flushed segments always persist/export.
    private val persistScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private lateinit var settingsRepo: SettingsRepository
    private lateinit var conflictGuard: ConflictGuard
    private lateinit var wakeLock: PowerManager.WakeLock

    private var pipeline: AudioCapturePipeline? = null
    private var activeProfile: SampleRateProfile? = null
    private var settingsJob: Job? = null
    private var speakerPollJob: Job? = null
    private var shutdownReceiverRegistered = false

    @Volatile
    private var starCurrentSegmentPending = false

    private val shutdownReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SHUTDOWN) {
                // Flush current ADTS stream immediately before device powers off.
                pipeline?.stop()
                ActiveRecordingTracker.activeFilePath = null
                releaseWakeLockIfHeld()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        settingsRepo = SettingsRepository.getInstance(this)
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
            setReferenceCounted(false)
        }

        conflictGuard = ConflictGuard(
            context = this,
            onLowBatteryChanged = { lowBat ->
                ServiceStateBus.update {
                    it.copy(
                        isLowBatterySurvival = lowBat,
                        peakAmplitude = if (lowBat) 0 else it.peakAmplitude
                    )
                }
                NotificationHelper.updateRecordingNotificationIfPermitted(
                    this,
                    ServiceStateBus.state.value
                )
            },
            onSpeakerPauseChanged = { speakerPaused ->
                pipeline?.setExternalPause(speakerPaused)
                ServiceStateBus.update { it.copy(isSpeakerPaused = speakerPaused) }
                NotificationHelper.updateRecordingNotificationIfPermitted(
                    this,
                    ServiceStateBus.state.value
                )
                ensureSpeakerPollLoop(speakerPaused)
            }
        )

        ContextCompat.registerReceiver(
            this,
            shutdownReceiver,
            IntentFilter(Intent.ACTION_SHUTDOWN),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        shutdownReceiverRegistered = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                serviceScope.launch {
                    settingsRepo.setRecordingEnabled(false)
                    stopPipelineAndSelf("已手动停止语音笔记")
                }
                return START_NOT_STICKY
            }
            ACTION_STAR_CURRENT_OR_LAST -> {
                handleStarAction()
                return START_STICKY
            }
        }

        if (!hasRecordPermission()) {
            ServiceStateBus.resetStopped("缺少麦克风权限，无法开启语音笔记")
            stopSelf()
            return START_NOT_STICKY
        }

        // Must enter foreground immediately on Android 14+.
        val initialNotification = NotificationHelper.buildRecordingNotification(
            this,
            ServiceStateBus.state.value.copy(
                isServiceRunning = true,
                pipelineState = PipelineState.L0_SLEEP_GATE
            )
        )
        try {
            val fgType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                0
            }
            ServiceCompat.startForeground(
                this,
                NotificationHelper.NOTIFICATION_RECORDING_ID,
                initialNotification,
                fgType
            )
        } catch (_: Throwable) {
            ServiceStateBus.resetStopped("Android 14 限制后台启动，请从桌面或通知恢复")
            NotificationHelper.showRecoveryNotification(
                this,
                "系统要求前台上下文才能启动语音笔记服务，点此立即恢复。"
            )
            stopSelf()
            return START_NOT_STICKY
        }

        NotificationHelper.cancelRecoveryNotification(this)
        ServiceStateBus.update {
            it.copy(
                isServiceRunning = true,
                statusNote = null
            )
        }
        requestTileRefresh()

        if (intent?.action == ACTION_START) {
            serviceScope.launch { settingsRepo.setRecordingEnabled(true) }
        }

        startObservingSettingsIfNeeded()
        return START_STICKY
    }

    override fun onDestroy() {
        settingsJob?.cancel()
        speakerPollJob?.cancel()
        if (shutdownReceiverRegistered) {
            runCatching { unregisterReceiver(shutdownReceiver) }
            shutdownReceiverRegistered = false
        }
        conflictGuard.stop()
        val stoppingPipeline = pipeline
        pipeline = null
        stoppingPipeline?.stop()
        ActiveRecordingTracker.activeFilePath = null
        releaseWakeLockIfHeld()
        ServiceStateBus.resetStopped()
        requestTileRefresh()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startObservingSettingsIfNeeded() {
        if (settingsJob != null) return

        conflictGuard.start(initialPauseOnSpeakerEnabled = false)

        settingsJob = serviceScope.launch {
            settingsRepo.settingsFlow.collectLatest { settings ->
                if (!settings.isRecordingEnabled && pipeline != null) {
                    stopPipelineAndSelf("语音笔记已关闭")
                    return@collectLatest
                }
                applySettingsToPipeline(settings)
            }
        }
    }

    private fun applySettingsToPipeline(settings: AppSettings) {
        conflictGuard.setPauseOnSpeakerEnabled(settings.pauseOnSpeakerPlayback)
        val desiredConfig = settings.toPipelineConfig()

        if (pipeline == null || activeProfile != settings.sampleRateProfile) {
            pipeline?.stop()
            ActiveRecordingTracker.activeFilePath = null

            val newPipeline = AudioCapturePipeline(
                context = this,
                initialConfig = desiredConfig,
                segmentFileProvider = { startMs ->
                    RecordingFileManager.createSegmentFile(this, startMs)
                },
                onActiveFileChanged = { path ->
                    ActiveRecordingTracker.activeFilePath = path
                },
                isLowBatteryProvider = { conflictGuard.isLowBatterySurvival },
                onTelemetryChanged = { telemetry ->
                    handleTelemetryChange(telemetry.state, telemetry.peakAmplitude, telemetry.isClientSilenced, telemetry.isSystemMicMutedSuspected, telemetry.routedBuiltInMic)
                },
                onSegmentCompleted = { summary ->
                    persistCompletedSegment(summary)
                }
            )
            pipeline = newPipeline
            activeProfile = settings.sampleRateProfile
            newPipeline.setExternalPause(conflictGuard.isSpeakerPaused)
            newPipeline.start()
            KeepAliveWatchdogWorker.schedule(this)
        } else {
            pipeline?.updateConfig(desiredConfig)
        }
    }

    private fun handleTelemetryChange(
        state: PipelineState,
        peakAmplitude: Int,
        isClientSilenced: Boolean,
        isSystemMicMutedSuspected: Boolean,
        routedBuiltInMic: Boolean
    ) {
        if (state == PipelineState.L0_SLEEP_GATE ||
            state == PipelineState.L1_VAD_VERIFY ||
            state == PipelineState.L2_RECORDING
        ) {
            acquireWakeLockIfNeeded()
        } else {
            releaseWakeLockIfHeld()
        }

        val runningNow = state != PipelineState.STOPPED && pipeline != null
        val prev = ServiceStateBus.state.value
        val visibleAmplitude = if (!runningNow || conflictGuard.isLowBatterySurvival) 0 else peakAmplitude

        ServiceStateBus.update {
            it.copy(
                isServiceRunning = runningNow,
                pipelineState = state,
                peakAmplitude = visibleAmplitude,
                isClientSilenced = isClientSilenced,
                isSystemMicMutedSuspected = isSystemMicMutedSuspected,
                routedBuiltInMic = routedBuiltInMic
            )
        }

        if (shouldRefreshNotification(prev, ServiceStateBus.state.value)) {
            NotificationHelper.updateRecordingNotificationIfPermitted(
                this,
                ServiceStateBus.state.value
            )
            requestTileRefresh()
        }
    }

    /**
     * Avoid spamming One UI notification pipeline on frequent L0 <-> L1 micro-transitions.
     */
    private fun shouldRefreshNotification(prev: ServiceUiState, next: ServiceUiState): Boolean {
        val prevBucket = notificationStateBucket(prev)
        val nextBucket = notificationStateBucket(next)
        return prevBucket != nextBucket ||
            prev.isClientSilenced != next.isClientSilenced ||
            prev.isSystemMicMutedSuspected != next.isSystemMicMutedSuspected ||
            prev.isLowBatterySurvival != next.isLowBatterySurvival
    }

    private fun notificationStateBucket(ui: ServiceUiState): Int = when (ui.pipelineState) {
        PipelineState.L0_SLEEP_GATE,
        PipelineState.L1_VAD_VERIFY -> 0
        PipelineState.L2_RECORDING -> 1
        PipelineState.WAITING_FOR_MIC -> 2
        PipelineState.STOPPED -> 3
    }

    private fun persistCompletedSegment(summary: EncodedSegmentSummary) {
        val file = summary.file ?: return
        if (!file.exists() || file.length() == 0L) return

        val shouldStar = starCurrentSegmentPending
        starCurrentSegmentPending = false
        ServiceStateBus.update { it.copy(isStarPendingForActiveSegment = false) }

        persistScope.launch {
            val dao = AppDatabase.getInstance(applicationContext).recordingDao()
            val entity = RecordingEntity(
                filePath = file.absolutePath,
                fileName = file.name,
                dateKey = RecordingFileManager.formatDateKey(summary.startTimeMs),
                sampleRate = summary.sampleRateHz,
                startTimeMs = summary.startTimeMs,
                endTimeMs = summary.endTimeMs,
                durationMs = summary.durationMs,
                fileSizeBytes = file.length(),
                peakRms = summary.peakAmplitude,
                isStarred = shouldStar,
                isRecovered = false
            )
            val rowId = dao.insertIgnore(entity)
            if (shouldStar && rowId > 0L) {
                dao.getById(rowId)?.let { saved ->
                    PublicExportManager.exportRecordingToSystem(applicationContext, saved)
                }
            }
        }
    }

    private fun handleStarAction() {
        val currentState = ServiceStateBus.state.value.pipelineState
        if (currentState == PipelineState.L2_RECORDING) {
            starCurrentSegmentPending = true
            ServiceStateBus.update {
                it.copy(
                    isStarPendingForActiveSegment = true,
                    statusNote = "当前片段保存结束后将自动收藏并导出到系统目录"
                )
            }
            NotificationHelper.updateRecordingNotificationIfPermitted(this, ServiceStateBus.state.value)
        } else {
            persistScope.launch {
                val dao = AppDatabase.getInstance(applicationContext).recordingDao()
                val latest = dao.getLatest()
                if (latest != null) {
                    val res = PublicExportManager.setStarredWithAutoExport(applicationContext, latest.id, true)
                    val exportSuffix = when (val out = res.exportOutcome) {
                        is ExportOutcome.Exported -> "，已导出到 ${out.folderLabel}"
                        is ExportOutcome.AlreadyPresent -> "，系统目录已有备份"
                        else -> ""
                    }
                    ServiceStateBus.update {
                        it.copy(statusNote = "已星标保护 (${latest.fileName})$exportSuffix")
                    }
                }
            }
        }
    }

    private fun ensureSpeakerPollLoop(speakerPaused: Boolean) {
        if (!speakerPaused) {
            speakerPollJob?.cancel()
            speakerPollJob = null
            return
        }
        if (speakerPollJob?.isActive == true) return
        speakerPollJob = serviceScope.launch {
            while (isActive && conflictGuard.isSpeakerPaused) {
                delay(1_000L)
                conflictGuard.reevaluateSpeakerPause()
            }
        }
    }

    private fun stopPipelineAndSelf(note: String) {
        KeepAliveWatchdogWorker.cancel(this)
        conflictGuard.stop()
        val stoppingPipeline = pipeline
        pipeline = null
        stoppingPipeline?.stop()
        ActiveRecordingTracker.activeFilePath = null
        releaseWakeLockIfHeld()
        ServiceStateBus.resetStopped(note)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        requestTileRefresh()
        stopSelf()
    }

    private fun acquireWakeLockIfNeeded() {
        if (!wakeLock.isHeld) {
            runCatching { wakeLock.acquire() }
        }
    }

    private fun releaseWakeLockIfHeld() {
        if (::wakeLock.isInitialized && wakeLock.isHeld) {
            runCatching { wakeLock.release() }
        }
    }

    private fun hasRecordPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun requestTileRefresh() {
        runCatching {
            TileService.requestListeningState(
                this,
                ComponentName(this, QuickToggleTileService::class.java)
            )
        }
    }

    companion object {
        const val ACTION_START = "com.autorecorder.app.action.START"
        const val ACTION_STOP = "com.autorecorder.app.action.STOP"
        const val ACTION_STAR_CURRENT_OR_LAST = "com.autorecorder.app.action.STAR_CURRENT_OR_LAST"
        private const val WAKE_LOCK_TAG = "AutoRecorder::MicWakeLock"
    }
}

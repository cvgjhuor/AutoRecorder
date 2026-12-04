package com.autorecorder.app.ui

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.autorecorder.app.asr.AsrCoordinator
import com.autorecorder.app.asr.AsrModelManager
import com.autorecorder.app.asr.AsrModelState
import com.autorecorder.app.asr.SingleAsrOutcome
import com.autorecorder.app.data.db.AppDatabase
import com.autorecorder.app.data.db.RecordingEntity
import com.autorecorder.app.data.prefs.AppSettings
import com.autorecorder.app.data.prefs.SettingsRepository
import com.autorecorder.app.data.storage.ActiveRecordingTracker
import com.autorecorder.app.data.storage.ExportOutcome
import com.autorecorder.app.data.storage.PublicExportManager
import com.autorecorder.app.service.AlwaysOnRecordService
import com.autorecorder.app.service.ServiceStateBus
import com.autorecorder.app.ui.settings.KeepAliveHealthStatus
import com.autorecorder.app.ui.settings.RomKeepAliveHelper
import com.autorecorder.app.ui.settings.SettingsScreen
import com.autorecorder.app.ui.timeline.AudioPlayerController
import com.autorecorder.app.ui.timeline.TimelineScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File

class MainActivity : ComponentActivity() {

    private var healthState by mutableStateOf<KeepAliveHealthStatus?>(null)

    private val permissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        healthState = RomKeepAliveHelper.inspectHealth(this)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val settingsRepo = SettingsRepository.getInstance(this)
        val recordingDao = AppDatabase.getInstance(this).recordingDao()
        healthState = RomKeepAliveHelper.inspectHealth(this)

        setContent {
            val serviceState by ServiceStateBus.state.collectAsState()
            val settings by settingsRepo.settingsFlow.collectAsState(initial = AppSettings())
            val recordings by recordingDao.observeAllDesc().collectAsState(initial = emptyList())
            val asrModelState by AsrModelManager.state.collectAsState()
            val asrBatchStatus by AsrCoordinator.batchStatus.collectAsState()
            val pendingAsrCount by recordingDao.observePendingAsrCount().collectAsState(initial = 0)
            val currentHealth = healthState ?: RomKeepAliveHelper.inspectHealth(this)

            LaunchedEffect(settings.asrModelPreset) {
                AsrModelManager.refreshState(this@MainActivity, settings.asrModelPreset)
            }

            val playerController = remember { AudioPlayerController(this) }
            val playbackState by playerController.playbackState.collectAsState()
            DisposableEffect(Unit) {
                onDispose { playerController.release() }
            }

            val scope = rememberCoroutineScope()
            val snackbarHostState = remember { SnackbarHostState() }
            var selectedTab by remember { mutableIntStateOf(0) }

            val showMessage: (String) -> Unit = { msg ->
                scope.launch {
                    snackbarHostState.currentSnackbarData?.dismiss()
                    snackbarHostState.showSnackbar(msg)
                }
            }

            MaterialTheme {
                Scaffold(
                    snackbarHost = { SnackbarHost(snackbarHostState) },
                    bottomBar = {
                        NavigationBar {
                            NavigationBarItem(
                                selected = selectedTab == 0,
                                onClick = { selectedTab = 0 },
                                icon = { Icon(Icons.Filled.History, contentDescription = null) },
                                label = { Text("时间轴") }
                            )
                            NavigationBarItem(
                                selected = selectedTab == 1,
                                onClick = {
                                    healthState = RomKeepAliveHelper.inspectHealth(this@MainActivity)
                                    AsrModelManager.refreshState(this@MainActivity, settings.asrModelPreset)
                                    selectedTab = 1
                                },
                                icon = { Icon(Icons.Filled.Settings, contentDescription = null) },
                                label = { Text("设置") }
                            )
                        }
                    }
                ) { innerPadding ->
                    if (selectedTab == 0) {
                        TimelineScreen(
                            serviceState = serviceState,
                            recordings = recordings,
                            playbackState = playbackState,
                            hasRecordPermission = currentHealth.hasRecordAudioPermission,
                            hasNotificationPermission = currentHealth.hasPostNotificationPermission,
                            onRequestPermissions = ::requestRequiredPermissions,
                            onToggleRecording = { enable ->
                                toggleRecordingService(settingsRepo, scope, enable)
                            },
                            onToggleStar = { item ->
                                val nextStarred = !item.isStarred
                                scope.launch {
                                    val result = PublicExportManager.setStarredWithAutoExport(
                                        this@MainActivity,
                                        item.id,
                                        nextStarred
                                    )
                                    val msg = if (!result.starred) {
                                        "已取消星标保护（系统目录原有导出保留不变）"
                                    } else {
                                        when (val out = result.exportOutcome) {
                                            is ExportOutcome.Exported ->
                                                "已星标保护，并自动导出到 ${out.folderLabel}/${out.displayName}"
                                            is ExportOutcome.AlreadyPresent ->
                                                "已星标保护，系统目录已有备份 ${out.folderLabel}/${out.displayName}"
                                            is ExportOutcome.Failed ->
                                                "已星标保护，但导出系统目录失败：${out.reason}"
                                            null -> "已星标保护"
                                        }
                                    }
                                    showMessage(msg)
                                }
                            },
                            onUpdateNote = { item, newNote ->
                                scope.launch {
                                    PublicExportManager.updateNoteAndSyncExport(
                                        this@MainActivity,
                                        item.id,
                                        newNote
                                    )
                                    showMessage(if (newNote.isNullOrBlank()) "已清除备注" else "已保存备注")
                                }
                            },
                            onExportToSystem = { item ->
                                scope.launch {
                                    when (val out = PublicExportManager.exportRecordingToSystem(this@MainActivity, item)) {
                                        is ExportOutcome.Exported ->
                                            showMessage("已导出到系统目录：${out.folderLabel}/${out.displayName}")
                                        is ExportOutcome.AlreadyPresent ->
                                            showMessage("系统目录已存在：${out.folderLabel}/${out.displayName}")
                                        is ExportOutcome.Failed ->
                                            showMessage("导出失败：${out.reason}")
                                    }
                                }
                            },
                            onTranscribe = { item ->
                                scope.launch {
                                    when (val res = AsrCoordinator.transcribeSingle(this@MainActivity, item.id)) {
                                        is SingleAsrOutcome.Success ->
                                            showMessage(
                                                if (res.transcript.isBlank()) "未识别出文字内容" else "已完成离线转写"
                                            )
                                        SingleAsrOutcome.ModelMissing ->
                                            showMessage("请先到「设置 -> 离线语音转文字」下载离线模型")
                                        is SingleAsrOutcome.Failed ->
                                            showMessage("转写失败：${res.reason}")
                                    }
                                }
                            },
                            onPlayPause = { item ->
                                playerController.togglePlay(
                                    recordingId = item.id,
                                    filePath = item.filePath,
                                    knownDurationMs = item.durationMs
                                )
                            },
                            onSeek = { posMs -> playerController.seekTo(posMs) },
                            onCycleSpeed = { playerController.cycleSpeed() },
                            onShare = ::shareRecordingFile,
                            onBlockedStarDelete = {
                                showMessage("已星标永久保护不可删除；若需删除请先取消 ★ 星标")
                            },
                            onDelete = { item ->
                                if (item.isStarred) {
                                    showMessage("已星标永久保护不可删除")
                                } else if (item.filePath == ActiveRecordingTracker.activeFilePath) {
                                    showMessage("当前片段正在写入，暂不可删除")
                                } else {
                                    playerController.stopIfPlaying(item.id)
                                    scope.launch(Dispatchers.IO) {
                                        val deletedRows = recordingDao.deleteNonStarredById(item.id)
                                        if (deletedRows > 0) {
                                            runCatching { File(item.filePath).delete() }
                                        }
                                    }
                                }
                            },
                            modifier = Modifier.padding(innerPadding)
                        )
                    } else {
                        val totalBytes = remember(recordings) {
                            recordings.sumOf { it.fileSizeBytes }
                        }
                        SettingsScreen(
                            settings = settings,
                            usedStorageBytes = totalBytes,
                            healthStatus = currentHealth,
                            asrModelState = asrModelState,
                            asrBatchStatus = asrBatchStatus,
                            pendingAsrCount = pendingAsrCount,
                            onRequestPermissions = ::requestRequiredPermissions,
                            onSampleRateChanged = { profile ->
                                scope.launch { settingsRepo.setSampleRateProfile(profile) }
                            },
                            onSensitivityChanged = { preset ->
                                scope.launch { settingsRepo.setSensitivity(preset) }
                            },
                            onSilenceSplitChanged = { ms ->
                                scope.launch { settingsRepo.setSilenceSplitMs(ms) }
                            },
                            onMaxSegmentMinutesChanged = { mins ->
                                scope.launch { settingsRepo.setMaxSegmentMinutes(mins) }
                            },
                            onPauseOnSpeakerChanged = { enabled ->
                                scope.launch { settingsRepo.setPauseOnSpeakerPlayback(enabled) }
                            },
                            onStorageQuotaChanged = { maxMb, maxDays ->
                                scope.launch { settingsRepo.setStorageQuota(maxMb, maxDays) }
                            },
                            onAutoAsrChargingChanged = { enabled ->
                                scope.launch { settingsRepo.setAutoAsrWhileCharging(enabled) }
                            },
                            onAsrPresetChanged = { preset ->
                                scope.launch {
                                    settingsRepo.setAsrModelPreset(preset)
                                    AsrModelManager.refreshState(this@MainActivity, preset)
                                }
                            },
                            onDownloadAsrModel = { preset ->
                                scope.launch {
                                    val result = AsrModelManager.downloadModel(
                                        context = this@MainActivity,
                                        preset = preset,
                                        preferMirror = true
                                    )
                                    if (result is AsrModelState.Ready) {
                                        showMessage("模型安装成功：${result.presetLabel}")
                                    } else if (result is AsrModelState.Error) {
                                        showMessage(result.message)
                                    }
                                }
                            },
                            onDeleteAsrModel = {
                                scope.launch {
                                    AsrModelManager.deleteAllModels(this@MainActivity)
                                    showMessage("已清理离线识别模型目录")
                                }
                            },
                            onRunAsrBatchNow = {
                                scope.launch {
                                    val doneCount = AsrCoordinator.transcribePendingBatch(
                                        this@MainActivity,
                                        requireCharging = false
                                    )
                                    showMessage("本次离线转写完成 $doneCount 条语音笔记")
                                }
                            },
                            modifier = Modifier.padding(innerPadding)
                        )
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        healthState = RomKeepAliveHelper.inspectHealth(this)
    }

    private fun requestRequiredPermissions() {
        val perms = buildList {
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        permissionsLauncher.launch(perms.toTypedArray())
    }

    private fun toggleRecordingService(
        settingsRepo: SettingsRepository,
        scope: kotlinx.coroutines.CoroutineScope,
        enable: Boolean
    ) {
        scope.launch {
            settingsRepo.setRecordingEnabled(enable)
            val intent = Intent(this@MainActivity, AlwaysOnRecordService::class.java).apply {
                action = if (enable) {
                    AlwaysOnRecordService.ACTION_START
                } else {
                    AlwaysOnRecordService.ACTION_STOP
                }
            }
            if (enable) {
                ContextCompat.startForegroundService(this@MainActivity, intent)
            } else if (ServiceStateBus.state.value.isServiceRunning) {
                startService(intent)
            }
        }
    }

    private fun shareRecordingFile(entity: RecordingEntity) {
        val file = File(entity.filePath)
        if (!file.exists()) return
        val uri = FileProvider.getUriForFile(
            this,
            "${packageName}.fileprovider",
            file
        )
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "audio/aac"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(shareIntent, "导出语音笔记 (${entity.fileName})"))
    }
}

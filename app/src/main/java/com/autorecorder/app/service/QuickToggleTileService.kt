package com.autorecorder.app.service

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.autorecorder.app.audio.PipelineState

/**
 * Quick Settings Tile providing 1-tap start/stop from the notification shade.
 * Uses [RecordStartBridgeActivity] on start to satisfy Android 14 while-in-use microphone rules.
 */
class QuickToggleTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        syncTileVisual()
    }

    override fun onClick() {
        super.onClick()
        val uiState = ServiceStateBus.state.value
        if (uiState.isServiceRunning) {
            val stopIntent = Intent(this, AlwaysOnRecordService::class.java).apply {
                action = AlwaysOnRecordService.ACTION_STOP
            }
            startService(stopIntent)
            qsTile?.apply {
                state = Tile.STATE_INACTIVE
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    subtitle = "已停止"
                }
                updateTile()
            }
            return
        }

        val bridgeIntent = Intent(this, RecordStartBridgeActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }

        unlockAndRun {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val pendingIntent = PendingIntent.getActivity(
                    this,
                    20,
                    bridgeIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                startActivityAndCollapse(pendingIntent)
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(bridgeIntent)
            }
        }
    }

    private fun syncTileVisual() {
        val tile = qsTile ?: return
        val uiState = ServiceStateBus.state.value
        tile.state = if (uiState.isServiceRunning) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = when {
                !uiState.isServiceRunning -> "已停止"
                uiState.isClientSilenced -> "避让中"
                uiState.pipelineState == PipelineState.L2_RECORDING -> "录制中 (L2)"
                uiState.pipelineState == PipelineState.L1_VAD_VERIFY -> "检测中 (L1)"
                else -> "监听中 (L0)"
            }
        }
        tile.updateTile()
    }
}

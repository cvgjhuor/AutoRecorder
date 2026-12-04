package com.autorecorder.app.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.autorecorder.app.audio.PipelineState
import com.autorecorder.app.ui.MainActivity

object NotificationHelper {

    const val CHANNEL_RECORDING_ID = "auto_recorder_status"
    const val CHANNEL_RECOVERY_ID = "auto_recorder_recovery"

    const val NOTIFICATION_RECORDING_ID = 1001
    const val NOTIFICATION_RECOVERY_ID = 1002

    fun ensureChannels(context: Context) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        val statusChannel = NotificationChannel(
            CHANNEL_RECORDING_ID,
            "24小时监听状态",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "后台人声监听与录制状态常驻通知（静音无震动）"
            setShowBadge(false)
        }

        val recoveryChannel = NotificationChannel(
            CHANNEL_RECOVERY_ID,
            "服务恢复提醒",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "手机重启或系统拦截后台录音时发出强提醒，点击一键恢复"
        }

        manager.createNotificationChannel(statusChannel)
        manager.createNotificationChannel(recoveryChannel)
    }

    fun buildRecordingNotification(context: Context, uiState: ServiceUiState): Notification {
        ensureChannels(context)

        val openAppIntent = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = PendingIntent.getService(
            context,
            1,
            Intent(context, AlwaysOnRecordService::class.java).apply {
                action = AlwaysOnRecordService.ACTION_STOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val starIntent = PendingIntent.getService(
            context,
            2,
            Intent(context, AlwaysOnRecordService::class.java).apply {
                action = AlwaysOnRecordService.ACTION_STAR_CURRENT_OR_LAST
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val (title, body) = formatStatusText(uiState)
        val starLabel = if (uiState.isStarPendingForActiveSegment) {
            "已标记本段星标"
        } else {
            "星标当前/上一片段"
        }

        return NotificationCompat.Builder(context, CHANNEL_RECORDING_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(title)
            .setContentText(body)
            .setContentIntent(openAppIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(0, "停止录音", stopIntent)
            .addAction(0, starLabel, starIntent)
            .build()
    }

    fun updateRecordingNotificationIfPermitted(context: Context, uiState: ServiceUiState) {
        if (!hasPostNotificationsPermission(context)) return
        runCatching {
            NotificationManagerCompat.from(context)
                .notify(NOTIFICATION_RECORDING_ID, buildRecordingNotification(context, uiState))
        }
    }

    fun showRecoveryNotification(context: Context, message: String) {
        ensureChannels(context)
        if (!hasPostNotificationsPermission(context)) return

        val resumeIntent = PendingIntent.getActivity(
            context,
            10,
            Intent(context, RecordStartBridgeActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(context, CHANNEL_RECOVERY_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("24 小时录音等待恢复")
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setContentIntent(resumeIntent)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .addAction(0, "立即恢复监听", resumeIntent)
            .build()

        runCatching {
            NotificationManagerCompat.from(context).notify(NOTIFICATION_RECOVERY_ID, notification)
        }
    }

    fun cancelRecoveryNotification(context: Context) {
        runCatching {
            NotificationManagerCompat.from(context).cancel(NOTIFICATION_RECOVERY_ID)
        }
    }

    private fun hasPostNotificationsPermission(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    private fun formatStatusText(uiState: ServiceUiState): Pair<String, String> {
        val prefix = if (uiState.isLowBatterySurvival) "低电量保命录音中 · " else ""
        return when {
            uiState.isSystemMicMutedSuspected ->
                "系统麦克风权限被临时关闭" to "服务保持待命，打开系统麦开关后自动恢复"
            uiState.isSpeakerPaused ->
                "外放媒体避让中" to "检测到手机扬声器播放，暂停监听"
            uiState.isClientSilenced || uiState.pipelineState == PipelineState.WAITING_FOR_MIC ->
                "通话/应用抢麦避让中" to "冲突结束后约 1.5 秒自动恢复监听"
            uiState.pipelineState == PipelineState.L2_RECORDING ->
                "${prefix}正在录制人声 (L2)" to "实时 ADTS 流式落盘中"
            uiState.pipelineState == PipelineState.L1_VAD_VERIFY ->
                "${prefix}人声精判中 (L1)" to "Silero VAD 校验中"
            else ->
                "${prefix}休眠监听中 (L0)" to "超低功耗底噪门限守候中"
        }
    }
}

package com.autorecorder.app.ui.timeline

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.autorecorder.app.audio.PipelineState
import com.autorecorder.app.data.db.RecordingEntity
import com.autorecorder.app.service.ServiceUiState
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.min

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun TimelineScreen(
    serviceState: ServiceUiState,
    recordings: List<RecordingEntity>,
    playbackState: PlaybackUiState,
    hasRecordPermission: Boolean,
    hasNotificationPermission: Boolean,
    onRequestPermissions: () -> Unit,
    onToggleRecording: (enable: Boolean) -> Unit,
    onToggleStar: (RecordingEntity) -> Unit,
    onPlayPause: (RecordingEntity) -> Unit,
    onSeek: (Long) -> Unit,
    onCycleSpeed: () -> Unit,
    onShare: (RecordingEntity) -> Unit,
    onDelete: (RecordingEntity) -> Unit,
    modifier: Modifier = Modifier
) {
    var expandedId by remember { mutableStateOf<Long?>(null) }

    val grouped = remember(recordings) {
        recordings.groupBy { it.dateKey }
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item(key = "master_control_card") {
            MasterControlCard(
                serviceState = serviceState,
                hasRecordPermission = hasRecordPermission,
                hasNotificationPermission = hasNotificationPermission,
                onRequestPermissions = onRequestPermissions,
                onToggleRecording = onToggleRecording
            )
        }

        if (recordings.isEmpty()) {
            item(key = "empty_hint") {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
                    )
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            text = "暂无人声录音片段",
                            style = MaterialTheme.typography.titleMedium
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = "开启 24 小时监听后，检测到人声会自动触发保存，说话结束静音后自动落盘并显示在此处。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        } else {
            grouped.forEach { (dateKey, dayItems) ->
                stickyHeader(key = "header_$dateKey") {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        color = MaterialTheme.colorScheme.background
                    ) {
                        Text(
                            text = formatDateSectionLabel(dateKey),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(vertical = 6.dp)
                        )
                    }
                }

                items(items = dayItems, key = { it.id }) { item ->
                    val isExpanded = expandedId == item.id || playbackState.activeRecordingId == item.id
                    RecordingCard(
                        entity = item,
                        isExpanded = isExpanded,
                        playbackState = playbackState,
                        onToggleExpand = {
                            expandedId = if (expandedId == item.id) null else item.id
                        },
                        onToggleStar = { onToggleStar(item) },
                        onPlayPause = { onPlayPause(item) },
                        onSeek = onSeek,
                        onCycleSpeed = onCycleSpeed,
                        onShare = { onShare(item) },
                        onDelete = { onDelete(item) }
                    )
                }
            }
        }
    }
}

@Composable
private fun MasterControlCard(
    serviceState: ServiceUiState,
    hasRecordPermission: Boolean,
    hasNotificationPermission: Boolean,
    onRequestPermissions: () -> Unit,
    onToggleRecording: (Boolean) -> Unit
) {
    val isRunning = serviceState.isServiceRunning
    val (statusLabel, badgeColor) = resolveBadge(serviceState)

    Card(
        modifier = Modifier.fillMaxWidth(),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "24 小时智能人声守护",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(badgeColor.copy(alpha = 0.16f))
                        .padding(horizontal = 10.dp, vertical = 4.dp)
                ) {
                    Text(
                        text = statusLabel,
                        style = MaterialTheme.typography.labelMedium,
                        color = badgeColor,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            if (isRunning) {
                if (serviceState.isLowBatterySurvival) {
                    Text(
                        text = "低电量保命录音中（电量 < 15%，已暂停实时波形省电）",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.tertiary
                    )
                } else {
                    val levelFraction = min(1f, serviceState.peakAmplitude / 12000f)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "音量",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        LinearProgressIndicator(
                            progress = { levelFraction },
                            modifier = Modifier
                                .weight(1f)
                                .height(6.dp)
                                .clip(RoundedCornerShape(3.dp))
                        )
                    }
                }
                Spacer(modifier = Modifier.height(12.dp))
            }

            if (!hasRecordPermission || !hasNotificationPermission) {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 12.dp)
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text(
                            text = if (!hasRecordPermission) {
                                "缺少麦克风录音权限，无法开启后台监听"
                            } else {
                                "建议开启通知权限，用于展示常驻监听状态与重启恢复提醒"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        OutlinedButton(onClick = onRequestPermissions) {
                            Text("一键授予权限")
                        }
                    }
                }
            }

            Button(
                onClick = {
                    if (!hasRecordPermission && !isRunning) {
                        onRequestPermissions()
                    } else {
                        onToggleRecording(!isRunning)
                    }
                },
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (isRunning) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.primary
                    }
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(
                    imageVector = if (isRunning) Icons.Filled.MicOff else Icons.Filled.Mic,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(if (isRunning) "停止 24 小时监听" else "开启 24 小时智能监听")
            }

            if (!serviceState.statusNote.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = serviceState.statusNote,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun RecordingCard(
    entity: RecordingEntity,
    isExpanded: Boolean,
    playbackState: PlaybackUiState,
    onToggleExpand: () -> Unit,
    onToggleStar: () -> Unit,
    onPlayPause: () -> Unit,
    onSeek: (Long) -> Unit,
    onCycleSpeed: () -> Unit,
    onShare: () -> Unit,
    onDelete: () -> Unit
) {
    val isThisActive = playbackState.activeRecordingId == entity.id
    val isThisPlaying = isThisActive && playbackState.isPlaying
    val effectiveDurationMs = if (isThisActive && playbackState.durationMs > 0L) {
        playbackState.durationMs
    } else {
        entity.durationMs.coerceAtLeast(1L)
    }
    val currentPosMs = if (isThisActive) playbackState.positionMs else 0L

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onToggleExpand),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "${formatTimeRange(entity.startTimeMs, entity.endTimeMs)}",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold
                        )
                        if (entity.isRecovered) {
                            Spacer(modifier = Modifier.width(6.dp))
                            TagPill(text = "断电恢复", color = MaterialTheme.colorScheme.tertiary)
                        }
                        if (entity.sampleRate == 8_000) {
                            Spacer(modifier = Modifier.width(6.dp))
                            TagPill(text = "8kHz", color = MaterialTheme.colorScheme.secondary)
                        }
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "时长 ${formatDuration(entity.durationMs)} · ${formatSize(entity.fileSizeBytes)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                IconButton(onClick = onToggleStar) {
                    Icon(
                        imageVector = if (entity.isStarred) Icons.Filled.Star else Icons.Filled.StarBorder,
                        contentDescription = "星标收藏",
                        tint = if (entity.isStarred) Color(0xFFFFB300) else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            AnimatedVisibility(visible = isExpanded) {
                Column(modifier = Modifier.padding(top = 10.dp)) {
                    Slider(
                        value = currentPosMs.coerceAtMost(effectiveDurationMs).toFloat(),
                        onValueChange = { target -> onSeek(target.toLong()) },
                        valueRange = 0f..effectiveDurationMs.toFloat().coerceAtLeast(1f),
                        enabled = isThisActive
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "${formatDuration(currentPosMs)} / ${formatDuration(effectiveDurationMs)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )

                        Row(verticalAlignment = Alignment.CenterVertically) {
                            IconButton(onClick = onPlayPause) {
                                Icon(
                                    imageVector = if (isThisPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                                    contentDescription = if (isThisPlaying) "暂停" else "播放"
                                )
                            }
                            TextButton(onClick = onCycleSpeed) {
                                Text("${playbackState.speed}x")
                            }
                            IconButton(onClick = onShare) {
                                Icon(Icons.Filled.Share, contentDescription = "导出分享")
                            }
                            IconButton(onClick = onDelete) {
                                Icon(
                                    Icons.Filled.Delete,
                                    contentDescription = "删除",
                                    tint = MaterialTheme.colorScheme.error
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TagPill(text: String, color: Color) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(4.dp))
            .background(color.copy(alpha = 0.15f))
            .padding(horizontal = 6.dp, vertical = 2.dp)
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = color
        )
    }
}

private fun resolveBadge(state: ServiceUiState): Pair<String, Color> {
    return when {
        !state.isServiceRunning || state.pipelineState == PipelineState.STOPPED ->
            "已停止" to Color(0xFF757575)
        state.isSystemMicMutedSuspected ->
            "系统麦被禁用" to Color(0xFFD32F2F)
        state.isSpeakerPaused ->
            "外放避让中" to Color(0xFFF57C00)
        state.isClientSilenced || state.pipelineState == PipelineState.WAITING_FOR_MIC ->
            "通话/冲突避让中" to Color(0xFFF57C00)
        state.pipelineState == PipelineState.L2_RECORDING ->
            "人声录制中 (L2)" to Color(0xFFD32F2F)
        state.pipelineState == PipelineState.L1_VAD_VERIFY ->
            "人声检测中 (L1)" to Color(0xFF1976D2)
        else ->
            "休眠监听中 (L0)" to Color(0xFF2E7D32)
    }
}

private fun formatDateSectionLabel(dateKey: String): String {
    val today = LocalDate.now()
    return when (dateKey) {
        today.toString() -> "今天 ($dateKey)"
        today.minusDays(1).toString() -> "昨天 ($dateKey)"
        else -> dateKey
    }
}

private val timeFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")

private fun formatTimeRange(startMs: Long, endMs: Long): String {
    val zone = ZoneId.systemDefault()
    val start = timeFormatter.format(Instant.ofEpochMilli(startMs).atZone(zone))
    val end = timeFormatter.format(Instant.ofEpochMilli(endMs).atZone(zone))
    return "$start - $end"
}

private fun formatDuration(durationMs: Long): String {
    val totalSec = (durationMs / 1_000L).coerceAtLeast(0L)
    val min = totalSec / 60L
    val sec = totalSec % 60L
    return String.format(Locale.US, "%02d:%02d", min, sec)
}

private fun formatSize(bytes: Long): String {
    return if (bytes < 1024L * 1024L) {
        String.format(Locale.US, "%.0f KB", bytes / 1024.0)
    } else {
        String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0))
    }
}

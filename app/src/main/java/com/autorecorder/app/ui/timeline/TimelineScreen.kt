package com.autorecorder.app.ui.timeline

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SaveAlt
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.autorecorder.app.audio.PipelineState
import com.autorecorder.app.data.db.AsrStatus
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
    onUpdateNote: (RecordingEntity, String?) -> Unit,
    onExportToSystem: (RecordingEntity) -> Unit,
    onTranscribe: (RecordingEntity) -> Unit,
    onPlayPause: (RecordingEntity) -> Unit,
    onSeek: (Long) -> Unit,
    onCycleSpeed: () -> Unit,
    onShare: (RecordingEntity) -> Unit,
    onBlockedStarDelete: () -> Unit,
    onDelete: (RecordingEntity) -> Unit,
    modifier: Modifier = Modifier
) {
    var expandedId by remember { mutableStateOf<Long?>(null) }
    var showStarredOnly by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }
    var pendingDeleteEntity by remember { mutableStateOf<RecordingEntity?>(null) }
    var pendingNoteEntity by remember { mutableStateOf<RecordingEntity?>(null) }
    var draftNoteText by remember { mutableStateOf("") }

    val starredCount = remember(recordings) { recordings.count { it.isStarred } }
    val visibleRecordings = remember(recordings, showStarredOnly, searchQuery) {
        recordings.filter { item ->
            (!showStarredOnly || item.isStarred) && matchesRecordingSearch(item, searchQuery)
        }
    }

    val grouped = remember(visibleRecordings) {
        visibleRecordings.groupBy { it.dateKey }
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

        if (recordings.isNotEmpty()) {
            item(key = "search_bar") {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    leadingIcon = {
                        Icon(Icons.Filled.Search, contentDescription = null)
                    },
                    trailingIcon = {
                        if (searchQuery.isNotEmpty()) {
                            IconButton(onClick = { searchQuery = "" }) {
                                Icon(Icons.Filled.Close, contentDescription = "清除搜索")
                            }
                        }
                    },
                    placeholder = { Text("搜索转写文字、备注或日期关键词") }
                )
            }

            item(key = "filter_bar") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    FilterChip(
                        selected = !showStarredOnly,
                        onClick = { showStarredOnly = false },
                        label = { Text("全部 (${recordings.size})") }
                    )
                    FilterChip(
                        selected = showStarredOnly,
                        onClick = { showStarredOnly = true },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Filled.Star,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                                tint = Color(0xFFFFB300)
                            )
                        },
                        label = { Text("只看星标 ($starredCount)") }
                    )
                }
            }
        }

        if (visibleRecordings.isEmpty()) {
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
                            text = when {
                                searchQuery.isNotBlank() -> "未找到匹配“$searchQuery”的笔记"
                                showStarredOnly -> "暂无星标语音笔记"
                                else -> "暂无语音笔记片段"
                            },
                            style = MaterialTheme.typography.titleMedium
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = when {
                                searchQuery.isNotBlank() ->
                                    "请尝试更换关键词，或点击右侧清除搜索；只有已完成转文字或写了备注的片段支持关键词匹配。"
                                showStarredOnly ->
                                    "点击任意片段右侧 ★ 按钮即可收藏；星标片段永久禁止删除，并会自动导出备份到系统文件夹。"
                                else ->
                                    "点击上方按钮开启语音笔记，生成的音频片段与转写文字将按日期归档显示在此处。"
                            },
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
                        onOpenNoteEditor = {
                            draftNoteText = item.note.orEmpty()
                            pendingNoteEntity = item
                        },
                        onExportToSystem = { onExportToSystem(item) },
                        onTranscribe = { onTranscribe(item) },
                        onPlayPause = { onPlayPause(item) },
                        onSeek = onSeek,
                        onCycleSpeed = onCycleSpeed,
                        onShare = { onShare(item) },
                        onDeleteClick = {
                            if (item.isStarred) {
                                onBlockedStarDelete()
                            } else {
                                pendingDeleteEntity = item
                            }
                        }
                    )
                }
            }
        }
    }

    pendingDeleteEntity?.let { target ->
        AlertDialog(
            onDismissRequest = { pendingDeleteEntity = null },
            title = { Text("确认删除这条语音笔记？") },
            text = {
                val timeText = formatTimeRange(target.startTimeMs, target.endTimeMs)
                val noteLine = target.note?.takeIf { it.isNotBlank() }?.let { "\n备注：$it" } ?: ""
                Text("时段：$timeText$noteLine\n删除后将永久移除本地音频与记录，无法恢复。")
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingDeleteEntity = null
                        onDelete(target)
                    },
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = MaterialTheme.colorScheme.error
                    )
                ) {
                    Text("确认删除")
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteEntity = null }) {
                    Text("取消")
                }
            }
        )
    }

    pendingNoteEntity?.let { target ->
        AlertDialog(
            onDismissRequest = { pendingNoteEntity = null },
            title = { Text("编辑语音笔记备注") },
            text = {
                Column {
                    Text(
                        text = "${formatDateSectionLabel(target.dateKey)} ${formatTimeRange(target.startTimeMs, target.endTimeMs)}",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedTextField(
                        value = draftNoteText,
                        onValueChange = { draftNoteText = it },
                        placeholder = { Text("例如：和客户讨论部署方案") },
                        maxLines = 3,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingNoteEntity = null
                        onUpdateNote(target, draftNoteText)
                    }
                ) {
                    Text("保存")
                }
            },
            dismissButton = {
                Row {
                    if (!target.note.isNullOrBlank()) {
                        TextButton(
                            onClick = {
                                pendingNoteEntity = null
                                onUpdateNote(target, null)
                            }
                        ) {
                            Text("清空")
                        }
                    }
                    TextButton(onClick = { pendingNoteEntity = null }) {
                        Text("取消")
                    }
                }
            }
        )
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
                    text = "语音笔记",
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
                        text = "低电量省电记录中（电量 < 15%，已暂停实时波形）",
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
                                "需要麦克风权限才能录入语音笔记"
                            } else {
                                "建议开启通知权限，用于展示当前状态与恢复提醒"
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
                Text(if (isRunning) "停止语音笔记" else "开启语音笔记")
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RecordingCard(
    entity: RecordingEntity,
    isExpanded: Boolean,
    playbackState: PlaybackUiState,
    onToggleExpand: () -> Unit,
    onToggleStar: () -> Unit,
    onOpenNoteEditor: () -> Unit,
    onExportToSystem: () -> Unit,
    onTranscribe: () -> Unit,
    onPlayPause: () -> Unit,
    onSeek: (Long) -> Unit,
    onCycleSpeed: () -> Unit,
    onShare: () -> Unit,
    onDeleteClick: () -> Unit
) {
    val isThisActive = playbackState.activeRecordingId == entity.id
    val isThisPlaying = isThisActive && playbackState.isPlaying
    val effectiveDurationMs = if (isThisActive && playbackState.durationMs > 0L) {
        playbackState.durationMs
    } else {
        entity.durationMs.coerceAtLeast(1L)
    }
    var sliderOverrideMs by remember(entity.id) { mutableStateOf<Long?>(null) }
    val currentPosMs = sliderOverrideMs ?: if (isThisActive) playbackState.positionMs else 0L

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
                    if (!entity.note.isNullOrBlank()) {
                        Text(
                            text = entity.note,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = formatTimeRange(entity.startTimeMs, entity.endTimeMs),
                            style = if (entity.note.isNullOrBlank()) {
                                MaterialTheme.typography.titleSmall
                            } else {
                                MaterialTheme.typography.bodySmall
                            },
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
                        if (!entity.publicExportUri.isNullOrBlank()) {
                            Spacer(modifier = Modifier.width(6.dp))
                            TagPill(text = "已导系统", color = Color(0xFF2E7D32))
                        }
                        when (entity.asrStatus) {
                            AsrStatus.RUNNING -> {
                                Spacer(modifier = Modifier.width(6.dp))
                                TagPill(text = "转写中", color = Color(0xFF1976D2))
                            }
                            AsrStatus.DONE -> if (!entity.transcript.isNullOrBlank()) {
                                Spacer(modifier = Modifier.width(6.dp))
                                TagPill(text = "已转文字", color = Color(0xFF5E35B1))
                            }
                            AsrStatus.FAILED -> {
                                Spacer(modifier = Modifier.width(6.dp))
                                TagPill(text = "转写失败", color = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "时长 ${formatDuration(entity.durationMs)} · ${formatSize(entity.fileSizeBytes)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (!isExpanded && !entity.transcript.isNullOrBlank()) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = entity.transcript,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                IconButton(onClick = onToggleStar) {
                    Icon(
                        imageVector = if (entity.isStarred) Icons.Filled.Star else Icons.Filled.StarBorder,
                        contentDescription = if (entity.isStarred) "已星标保护" else "星标收藏并导出",
                        tint = if (entity.isStarred) Color(0xFFFFB300) else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            AnimatedVisibility(visible = isExpanded) {
                Column(modifier = Modifier.padding(top = 10.dp)) {
                    if (!entity.transcript.isNullOrBlank()) {
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(bottom = 8.dp),
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.75f)
                        ) {
                            SelectionContainer {
                                Text(
                                    text = entity.transcript,
                                    style = MaterialTheme.typography.bodyMedium,
                                    modifier = Modifier.padding(10.dp)
                                )
                            }
                        }
                    } else if (entity.asrStatus == AsrStatus.DONE) {
                        Text(
                            text = "（该片段未识别出明显文字内容）",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(bottom = 6.dp)
                        )
                    }

                    Slider(
                        value = currentPosMs.coerceAtMost(effectiveDurationMs).toFloat(),
                        onValueChange = { target -> sliderOverrideMs = target.toLong() },
                        onValueChangeFinished = {
                            sliderOverrideMs?.let(onSeek)
                            sliderOverrideMs = null
                        },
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
                        }
                    }

                    Spacer(modifier = Modifier.height(4.dp))
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = onTranscribe,
                            enabled = entity.asrStatus != AsrStatus.RUNNING
                        ) {
                            Icon(Icons.Filled.Description, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                when (entity.asrStatus) {
                                    AsrStatus.RUNNING -> "转写中..."
                                    AsrStatus.DONE -> "重转文字"
                                    else -> "转文字"
                                }
                            )
                        }
                        OutlinedButton(onClick = onOpenNoteEditor) {
                            Icon(Icons.Filled.Edit, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(if (entity.note.isNullOrBlank()) "备注" else "改备注")
                        }
                        OutlinedButton(onClick = onExportToSystem) {
                            Icon(Icons.Filled.SaveAlt, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("存系统")
                        }
                        OutlinedButton(onClick = onShare) {
                            Icon(Icons.Filled.Share, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("分享")
                        }
                        if (entity.isStarred) {
                            OutlinedButton(onClick = onDeleteClick) {
                                Icon(Icons.Filled.Lock, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("已受保护")
                            }
                        } else {
                            OutlinedButton(onClick = onDeleteClick) {
                                Icon(
                                    Icons.Filled.Delete,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                    tint = MaterialTheme.colorScheme.error
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("删除", color = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                }
            }
        }
    }
}

internal fun matchesRecordingSearch(entity: RecordingEntity, rawQuery: String): Boolean {
    val q = rawQuery.trim()
    if (q.isEmpty()) return true
    return entity.transcript?.contains(q, ignoreCase = true) == true ||
        entity.note?.contains(q, ignoreCase = true) == true ||
        entity.dateKey.contains(q, ignoreCase = true) ||
        entity.fileName.contains(q, ignoreCase = true)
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
            "麦克风暂不可用" to Color(0xFFD32F2F)
        state.isSpeakerPaused ->
            "媒体外放暂停中" to Color(0xFFF57C00)
        state.isClientSilenced || state.pipelineState == PipelineState.WAITING_FOR_MIC ->
            "通话/应用占用中" to Color(0xFFF57C00)
        state.pipelineState == PipelineState.L2_RECORDING ->
            "正在保存" to Color(0xFFD32F2F)
        else ->
            "运行中" to Color(0xFF2E7D32)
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

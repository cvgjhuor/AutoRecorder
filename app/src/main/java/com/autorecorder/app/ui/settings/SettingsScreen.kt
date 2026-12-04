package com.autorecorder.app.ui.settings

import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.autorecorder.app.asr.AsrBatchStatus
import com.autorecorder.app.asr.AsrModelPreset
import com.autorecorder.app.asr.AsrModelState
import com.autorecorder.app.audio.SampleRateProfile
import com.autorecorder.app.audio.SensitivityPreset
import com.autorecorder.app.data.prefs.AppSettings
import java.util.Locale
import kotlin.math.roundToInt

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    settings: AppSettings,
    usedStorageBytes: Long,
    healthStatus: KeepAliveHealthStatus,
    asrModelState: AsrModelState,
    asrBatchStatus: AsrBatchStatus,
    pendingAsrCount: Int,
    onRequestPermissions: () -> Unit,
    onSampleRateChanged: (SampleRateProfile) -> Unit,
    onSensitivityChanged: (SensitivityPreset) -> Unit,
    onSilenceSplitChanged: (Int) -> Unit,
    onMaxSegmentMinutesChanged: (Int) -> Unit,
    onPauseOnSpeakerChanged: (Boolean) -> Unit,
    onStorageQuotaChanged: (maxStorageMb: Int, maxRetentionDays: Int) -> Unit,
    onAutoAsrChargingChanged: (Boolean) -> Unit,
    onAsrPresetChanged: (AsrModelPreset) -> Unit,
    onDownloadAsrModel: (AsrModelPreset) -> Unit,
    onDeleteAsrModel: () -> Unit,
    onRunAsrBatchNow: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            SectionCard(title = "后台运行状态体检（Android 14 / 三星 One UI 6.1）") {
                HealthCheckRow("麦克风权限 (RECORD_AUDIO)", healthStatus.hasRecordAudioPermission)
                HealthCheckRow("状态栏通知权限 (POST_NOTIFICATIONS)", healthStatus.hasPostNotificationPermission)
                HealthCheckRow("忽略电池优化 / 电池不受限制", healthStatus.isIgnoringBatteryOptimizations)

                Spacer(modifier = Modifier.height(10.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!healthStatus.hasRecordAudioPermission || !healthStatus.hasPostNotificationPermission) {
                        OutlinedButton(onClick = onRequestPermissions) {
                            Text("补齐权限")
                        }
                    }
                    if (!healthStatus.isIgnoringBatteryOptimizations) {
                        Button(onClick = { RomKeepAliveHelper.requestIgnoreBatteryOptimizations(context) }) {
                            Text("开启电池白名单")
                        }
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))
                if (healthStatus.vendor == RomVendor.SAMSUNG) {
                    Text(
                        text = "检测到三星 One UI 设备，建议完成以下 3 项后台运行设置：",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "1. 将本应用加入“从不自动休眠的应用”，并关闭“将未使用的应用置于休眠”；\n" +
                            "2. 应用信息 -> 电池 -> 设为“不受限制”；\n" +
                            "3. 在多任务最近列表点击顶部应用图标 -> 选择“保持打开 (Keep open)”。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { RomKeepAliveHelper.openSamsungNeverSleepingApps(context) }) {
                            Text("打开从不休眠清单")
                        }
                        OutlinedButton(onClick = { RomKeepAliveHelper.openAppDetailsSettings(context) }) {
                            Text("应用电池设置")
                        }
                    }
                } else {
                    Button(onClick = { RomKeepAliveHelper.openVendorKeepAliveSettings(context) }) {
                        Text("打开系统后台保活设置 (${healthStatus.vendor.name})")
                    }
                }
            }
        }

        item {
            SectionCard(title = "音频与分段设置") {
                Text("采样率与编码档位", style = MaterialTheme.typography.labelLarge)
                Spacer(modifier = Modifier.height(6.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = settings.sampleRateProfile == SampleRateProfile.STANDARD_16K,
                        onClick = { onSampleRateChanged(SampleRateProfile.STANDARD_16K) },
                        label = { Text("16kHz 标准 (推荐)") }
                    )
                    FilterChip(
                        selected = settings.sampleRateProfile == SampleRateProfile.LOW_POWER_8K,
                        onClick = { onSampleRateChanged(SampleRateProfile.LOW_POWER_8K) },
                        label = { Text("8kHz 省电小体积") }
                    )
                }

                Spacer(modifier = Modifier.height(12.dp))
                Text("拾音灵敏度", style = MaterialTheme.typography.labelLarge)
                Spacer(modifier = Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SensitivityChip(
                        label = "高",
                        selected = settings.sensitivity == SensitivityPreset.HIGH,
                        onClick = { onSensitivityChanged(SensitivityPreset.HIGH) }
                    )
                    SensitivityChip(
                        label = "中 (默认)",
                        selected = settings.sensitivity == SensitivityPreset.MEDIUM,
                        onClick = { onSensitivityChanged(SensitivityPreset.MEDIUM) }
                    )
                    SensitivityChip(
                        label = "低",
                        selected = settings.sensitivity == SensitivityPreset.LOW,
                        onClick = { onSensitivityChanged(SensitivityPreset.LOW) }
                    )
                }

                Spacer(modifier = Modifier.height(12.dp))
                val silenceSec = settings.silenceSplitMs / 1000
                Text(
                    text = "静音切分时长：$silenceSec 秒（2 - 10 秒）",
                    style = MaterialTheme.typography.labelLarge
                )
                Slider(
                    value = silenceSec.toFloat(),
                    onValueChange = { valSec ->
                        onSilenceSplitChanged(valSec.roundToInt().coerceIn(2, 10) * 1_000)
                    },
                    valueRange = 2f..10f,
                    steps = 7
                )

                Spacer(modifier = Modifier.height(8.dp))
                Text("单段最大时长", style = MaterialTheme.typography.labelLarge)
                Spacer(modifier = Modifier.height(6.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(5, 10, 20, 30).forEach { mins ->
                        FilterChip(
                            selected = settings.maxSegmentMinutes == mins,
                            onClick = { onMaxSegmentMinutesChanged(mins) },
                            label = { Text("${mins}分") }
                        )
                    }
                }
            }
        }

        item {
            SectionCard(title = "音频冲突处理") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "外放媒体时暂停录入",
                            style = MaterialTheme.typography.titleSmall
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = "默认关闭。开启后，手机扬声器播放音视频期间会暂停录入；戴耳机时始终正常。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    Switch(
                        checked = settings.pauseOnSpeakerPlayback,
                        onCheckedChange = onPauseOnSpeakerChanged
                    )
                }
            }
        }

        item {
            SectionCard(title = "存储配额（设为不限则永久保存，收藏片段永久豁免）") {
                val usedMb = usedStorageBytes / (1024.0 * 1024.0)
                Text(
                    text = String.format(Locale.US, "当前已用空间：%.2f MB", usedMb),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(modifier = Modifier.height(10.dp))

                Text("最大空间上限", style = MaterialTheme.typography.labelLarge)
                Spacer(modifier = Modifier.height(6.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(
                        512 to "512MB",
                        1024 to "1GB",
                        2048 to "2GB",
                        5120 to "5GB",
                        AppSettings.UNLIMITED to "不限"
                    ).forEach { (mb, label) ->
                        FilterChip(
                            selected = settings.maxStorageMb == mb,
                            onClick = { onStorageQuotaChanged(mb, settings.maxRetentionDays) },
                            label = { Text(label) }
                        )
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))
                Text("最长保留天数", style = MaterialTheme.typography.labelLarge)
                Spacer(modifier = Modifier.height(6.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(
                        7 to "7天",
                        15 to "15天",
                        30 to "30天",
                        90 to "90天",
                        AppSettings.UNLIMITED to "不限"
                    ).forEach { (days, label) ->
                        FilterChip(
                            selected = settings.maxRetentionDays == days,
                            onClick = { onStorageQuotaChanged(settings.maxStorageMb, days) },
                            label = { Text(label) }
                        )
                    }
                }
            }
        }

        item {
            SectionCard(title = "离线语音转文字与搜索（外置模型）") {
                Text(
                    text = "模型保存在独立外置目录，平时完全离线且不占常驻内存；识别在独立子进程按需运行，用完立即释放。仅点击下载按钮时联网获取官方模型。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(10.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("充电时自动转为文字", style = MaterialTheme.typography.titleSmall)
                        Text(
                            text = "已安装模型时，仅插电空闲期自动批处理未转写音频",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    Switch(
                        checked = settings.autoAsrWhileCharging,
                        onCheckedChange = onAutoAsrChargingChanged
                    )
                }

                Spacer(modifier = Modifier.height(12.dp))
                Text("识别模型选择", style = MaterialTheme.typography.labelLarge)
                Spacer(modifier = Modifier.height(6.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AsrModelPreset.entries.forEach { preset ->
                        FilterChip(
                            selected = settings.asrModelPreset == preset,
                            onClick = { onAsrPresetChanged(preset) },
                            label = { Text("${preset.displayName} (${preset.approxSizeLabel})") }
                        )
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))
                when (asrModelState) {
                    is AsrModelState.Downloading -> {
                        val dlMb = asrModelState.downloadedBytes / (1024.0 * 1024.0)
                        val totalMb = asrModelState.totalBytes / (1024.0 * 1024.0)
                        Text(
                            text = String.format(
                                Locale.US,
                                "正在下载 %s：%.1f / %.1f MB",
                                asrModelState.fileLabel,
                                dlMb,
                                totalMb
                            ),
                            style = MaterialTheme.typography.bodySmall
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        LinearProgressIndicator(
                            progress = { asrModelState.progressFraction },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    is AsrModelState.Ready -> {
                        val sizeMb = asrModelState.sizeBytes / (1024.0 * 1024.0)
                        Text(
                            text = String.format(
                                Locale.US,
                                "当前模型已就绪：%s（%.1f MB）",
                                asrModelState.presetLabel,
                                sizeMb
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            color = Color(0xFF2E7D32),
                            fontWeight = FontWeight.SemiBold
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = onRunAsrBatchNow,
                                enabled = !asrBatchStatus.isRunning && pendingAsrCount > 0
                            ) {
                                Text(
                                    if (asrBatchStatus.isRunning) {
                                        asrBatchStatus.note ?: "正在转写..."
                                    } else if (pendingAsrCount > 0) {
                                        "立即转写待处理 ($pendingAsrCount 条)"
                                    } else {
                                        "全部片段已转写"
                                    }
                                )
                            }
                            OutlinedButton(
                                onClick = onDeleteAsrModel,
                                enabled = !asrBatchStatus.isRunning
                            ) {
                                Text("删除模型释放空间")
                            }
                        }
                    }
                    is AsrModelState.Error -> {
                        Text(
                            text = asrModelState.message,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Button(onClick = { onDownloadAsrModel(settings.asrModelPreset) }) {
                            Text("重试下载 (${settings.asrModelPreset.approxSizeLabel})")
                        }
                    }
                    AsrModelState.NotInstalled -> {
                        Text(
                            text = "尚未安装离线模型（或可手动将 model.int8.onnx 与 tokens.txt 放入 Android/data/com.autorecorder.app/files/asr_model/）",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Button(onClick = { onDownloadAsrModel(settings.asrModelPreset) }) {
                            Text("下载离线模型 (${settings.asrModelPreset.approxSizeLabel})")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionCard(
    title: String,
    content: @Composable () -> Unit
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
            Spacer(modifier = Modifier.height(10.dp))
            content()
        }
    }
}

@Composable
private fun HealthCheckRow(label: String, passed: Boolean) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = if (passed) Icons.Filled.CheckCircle else Icons.Filled.Warning,
            contentDescription = null,
            tint = if (passed) Color(0xFF2E7D32) else Color(0xFFF57C00),
            modifier = Modifier.size(18.dp)
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(text = label, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun SensitivityChip(label: String, selected: Boolean, onClick: () -> Unit) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = { Text(label) }
    )
}

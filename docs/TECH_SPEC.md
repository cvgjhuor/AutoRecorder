# Android 24 小时智能人声自动录音 App 技术架构与开发实施规范

> **文档版本**：v1.3（Android 14 / 三星 One UI 6.1 工程落地定稿）  
> **目标平台**：Android 14+（API 34–35，向下兼容 API 29+），原生 Kotlin  
> **适用设备**：日常主力 Android 手机（重点适配 Samsung One UI 6.1 / Android 14）

### v1.3 定稿核心修订（基于 v1.2 工程审查结果）

1. **Silero VAD 库契约实测对齐**：`com.github.gkonovalov.android-vad:silero:2.0.9`（对齐 Kotlin `2.0.21` 与 ONNX Runtime `1.20.0`）内部包名为 `com.konovalov.vad.silero.*`，支持 `ShortArray` / `ByteArray` / `FloatArray`，且**无公开 `reset()` 方法**；通过设置 `speechDurationMs = 0, silenceDurationMs = 0` 关闭库内滞回计时器，进入 `L1` 时从环形缓冲预取最近 `160–192ms` 帧直接预热更新 LSTM 隐状态。
2. **修正 L0 512ms 批处理切入 L1 时吞短句的问题**：`L0` 命中能量门限切入 `L1` 时，除先用触发前的最近帧预热 Silero 上下文外，**把当前 512ms 批处理块中从第一个超限子块起到末尾的所有子帧直接送入 `VadStateMachine` 参与 L1 连续人声计数**，避免 < 500ms 的短话在批处理块内部说完却被吞掉。
3. **补齐 `MediaCodec` 分片喂入与 EOS 排空**：`L1 → L2` 排空的 2 秒缓冲（16kHz 下为 `64,000` 字节）按 `inputBuffer.remaining()` 分片提交，每次提交前后循环排空编码输出，段尾（`L2 → L0`、抢麦、关机）必须发送 `BUFFER_FLAG_END_OF_STREAM` 排空尾帧；满 10 分钟切段在 ADTS 帧边界直接切换输出流，不销毁重建 `MediaCodec`。
4. **外放检测与冲突避让**：Android 13/14+ 改用 `AudioManager.getDevicesForAttributes(USAGE_MEDIA)` 判断真实外放路由（避免戴蓝牙耳机时因物理扬声器常驻列表而误判）；冲突避让同时支持 `isClientSilenced` 保持句柄与硬件报错 3 秒重建双分支，并在 Phase 2 结合三星 One UI 6.1 真机实测相机/通话并发。
5. **Android 14 + 三星 One UI 6.1 合规保活**：`QuickToggleTileService` 开启录音走 `unlockAndRun` + `startActivityAndCollapse(PendingIntent.getActivity(...))` 透明桥接 Activity；`RomKeepAliveHelper` 补充三星 `com.samsung.android.lool` 直达“从不自动休眠的应用”、电池“不受限制”及多任务“保持打开”；`SYSTEM_ALERT_WINDOW` 仅作可选加分项，以强提醒通知/Activity 兜底为主。
6. **孤儿文件扫描幂等防护**：统一扫描 `getExternalFilesDir(null)/recordings/YYYY-MM-DD/`，扫描时跳过当前活跃录制文件，并在 Room `RecordingEntity.filePath` 建立 `UNIQUE` 索引，杜绝并发重复入库。

---

## 1. 核心业务铁律与系统边界

1. **唯一手动总开关原则**：开启后持久化运行状态，除非用户手动关闭，绝不主动退出监听服务。
2. **静音 / 勿扰 / 低电量全天候不停止**：`< 15%` 时仅暂停 UI 波形推送、延后清理任务、提高 L0 门限倍率至 `2.6`。
3. **外放媒体暂停默认关闭**：`pauseOnSpeakerPlayback` 默认 `false`。
4. **不毁蓝牙音质、冲突让权与自恢复**：`VOICE_RECOGNITION` + `setPreferredDevice(TYPE_BUILTIN_MIC)`，严禁触发蓝牙 SCO/HFP。
5. **0% 突然断电零损毁**：硬件 `MediaCodec` AAC-LC + 7 字节 MPEG-4 ADTS 头实时刷盘，配合 ADTS 帧扫描孤儿自愈。

---

## 2. 分阶段实施路线

* **Phase 1（当前阶段）**：Gradle 工程骨架 + 云端 CI（GitHub Actions）+ 核心音频管线（`AudioConfig`、`PcmRingBuffer`、`RmsEnergyGate`、`VadDetector`/`SileroVadDetector`、`AdtsFrameScanner`、`AdtsAacEncoder`、`VadStateMachine`、`AudioCapturePipeline`）+ JVM 单元测试。
* **Phase 2**：`AlwaysOnRecordService`（`microphone` 前台服务）、`ConflictGuard`、`OrphanFileRecovery`、`KeepAliveWatchdogWorker`、`BootReminderReceiver`、`QuickToggleTileService`（透明 Activity 桥接）、Room 数据库与 DataStore。
* **Phase 3**：Jetpack Compose 时间轴首页、Media3 ExoPlayer（`setConstantBitrateSeekingEnabled(true)`）内联回放、设置页与三星 One UI 6.1 / 国产 ROM 保活体检引导。

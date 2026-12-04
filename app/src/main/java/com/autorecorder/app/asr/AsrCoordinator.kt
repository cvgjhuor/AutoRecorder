package com.autorecorder.app.asr

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.os.BatteryManager
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import com.autorecorder.app.data.db.AppDatabase
import com.autorecorder.app.data.db.AsrStatus
import com.autorecorder.app.data.db.RecordingEntity
import com.autorecorder.app.data.prefs.SettingsRepository
import com.autorecorder.app.data.storage.ActiveRecordingTracker
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

data class AsrBatchStatus(
    val isRunning: Boolean = false,
    val activeRecordingId: Long? = null,
    val completedCount: Int = 0,
    val totalCount: Int = 0,
    val note: String? = null
)

sealed class SingleAsrOutcome {
    data class Success(val transcript: String) : SingleAsrOutcome()
    data object ModelMissing : SingleAsrOutcome()
    data class Failed(val reason: String) : SingleAsrOutcome()
}

/**
 * Coordinates transcription tasks from the main process, managing [AsrInferenceService] (`:asr`)
 * via Binder Messenger IPC so the main recording process never retains ONNX weights in RAM.
 */
object AsrCoordinator {

    private val workMutex = Mutex()
    private val reqSeq = AtomicLong(1L)

    private val _batchStatus = MutableStateFlow(AsrBatchStatus())
    val batchStatus: StateFlow<AsrBatchStatus> = _batchStatus.asStateFlow()

    suspend fun transcribeSingle(context: Context, recordingId: Long): SingleAsrOutcome {
        val appContext = context.applicationContext
        val settings = SettingsRepository.getInstance(appContext).getSnapshot()
        val readyModel = AsrModelManager.resolveReadyModel(appContext, settings.asrModelPreset)
            ?: return SingleAsrOutcome.ModelMissing

        return workMutex.withLock {
            withContext(Dispatchers.IO) {
                val dao = AppDatabase.getInstance(appContext).recordingDao()
                val entity = dao.getById(recordingId)
                    ?: return@withContext SingleAsrOutcome.Failed("未找到音频记录")
                if (entity.filePath == ActiveRecordingTracker.activeFilePath) {
                    return@withContext SingleAsrOutcome.Failed("当前片段正在写入，结束后可转写")
                }

                val session = AsrBinderSession(appContext)
                try {
                    _batchStatus.value = AsrBatchStatus(
                        isRunning = true,
                        activeRecordingId = recordingId,
                        completedCount = 0,
                        totalCount = 1,
                        note = "正在识别文字..."
                    )
                    transcribeOneWithSession(dao, entity, readyModel, session)
                } finally {
                    session.unloadAndClose()
                    _batchStatus.value = AsrBatchStatus()
                }
            }
        }
    }

    suspend fun transcribePendingBatch(
        context: Context,
        requireCharging: Boolean
    ): Int {
        val appContext = context.applicationContext
        if (requireCharging && !isDeviceCharging(appContext)) return 0

        val settings = SettingsRepository.getInstance(appContext).getSnapshot()
        val readyModel = AsrModelManager.resolveReadyModel(appContext, settings.asrModelPreset)
            ?: return 0

        return workMutex.withLock {
            withContext(Dispatchers.IO) {
                val dao = AppDatabase.getInstance(appContext).recordingDao()
                val activePath = ActiveRecordingTracker.activeFilePath
                val pending = dao.getPendingAsrDesc(limit = 40)
                    .filter { it.filePath != activePath && File(it.filePath).exists() }
                if (pending.isEmpty()) return@withContext 0

                val session = AsrBinderSession(appContext)
                var successCount = 0
                try {
                    _batchStatus.value = AsrBatchStatus(
                        isRunning = true,
                        totalCount = pending.size,
                        note = "正在转写待处理语音 (0/${pending.size})"
                    )
                    for ((index, item) in pending.withIndex()) {
                        if (requireCharging && !isDeviceCharging(appContext)) {
                            break
                        }
                        if (item.filePath == ActiveRecordingTracker.activeFilePath) {
                            continue
                        }
                        _batchStatus.value = _batchStatus.value.copy(
                            activeRecordingId = item.id,
                            completedCount = index,
                            note = "正在转写 (${index + 1}/${pending.size})"
                        )
                        val outcome = transcribeOneWithSession(dao, item, readyModel, session)
                        if (outcome is SingleAsrOutcome.Success) {
                            successCount++
                        }
                    }
                    successCount
                } finally {
                    session.unloadAndClose()
                    _batchStatus.value = AsrBatchStatus()
                }
            }
        }
    }

    fun isDeviceCharging(context: Context): Boolean {
        val status = context.applicationContext.registerReceiver(
            null,
            IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        ) ?: return false
        val plugged = status.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        return plugged != 0
    }

    private suspend fun transcribeOneWithSession(
        dao: com.autorecorder.app.data.db.RecordingDao,
        entity: RecordingEntity,
        model: AsrModelState.Ready,
        session: AsrBinderSession
    ): SingleAsrOutcome {
        val file = File(entity.filePath)
        if (!file.exists() || file.length() == 0L) {
            dao.updateAsrStatusOnly(entity.id, AsrStatus.FAILED)
            return SingleAsrOutcome.Failed("音频文件不存在")
        }

        dao.updateAsrStatusOnly(entity.id, AsrStatus.RUNNING)
        return try {
            val transcript = session.requestTranscribe(
                filePath = file.absolutePath,
                modelPath = model.modelFile.absolutePath,
                tokensPath = model.tokensFile.absolutePath,
                modelType = model.modelType
            )
            dao.updateAsrState(entity.id, AsrStatus.DONE, transcript)
            SingleAsrOutcome.Success(transcript)
        } catch (t: Throwable) {
            dao.updateAsrStatusOnly(entity.id, AsrStatus.FAILED)
            SingleAsrOutcome.Failed(t.message ?: "离线识别异常")
        }
    }

    private class AsrBinderSession(private val appContext: Context) {

        private val pendingReplies = ConcurrentHashMap<Long, CompletableDeferred<String>>()
        private var boundServiceMessenger: Messenger? = null
        private var bound = false

        private val replyHandler = object : Handler(Looper.getMainLooper()) {
            override fun handleMessage(msg: Message) {
                val data = msg.data
                val reqId = data.getLong(AsrInferenceService.EXTRA_REQ_ID, -1L)
                val deferred = pendingReplies.remove(reqId) ?: return
                when (msg.what) {
                    AsrInferenceService.MSG_RESULT -> {
                        deferred.complete(data.getString(AsrInferenceService.EXTRA_TRANSCRIPT).orEmpty())
                    }
                    AsrInferenceService.MSG_ERROR -> {
                        deferred.completeExceptionally(
                            IllegalStateException(data.getString(AsrInferenceService.EXTRA_ERROR) ?: "识别失败")
                        )
                    }
                }
            }
        }

        private val clientMessenger = Messenger(replyHandler)
        private val connectionReady = CompletableDeferred<Messenger>()

        private val serviceConnection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                val messenger = Messenger(service)
                boundServiceMessenger = messenger
                if (!connectionReady.isCompleted) {
                    connectionReady.complete(messenger)
                }
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                boundServiceMessenger = null
                failAllPending(IllegalStateException("转写子进程已断开"))
            }

            override fun onBindingDied(name: ComponentName?) {
                boundServiceMessenger = null
                failAllPending(IllegalStateException("转写子进程异常退出"))
            }
        }

        suspend fun requestTranscribe(
            filePath: String,
            modelPath: String,
            tokensPath: String,
            modelType: String
        ): String {
            val remote = ensureConnected()
            val reqId = reqSeq.getAndIncrement()
            val replyDeferred = CompletableDeferred<String>()
            pendingReplies[reqId] = replyDeferred

            val msg = Message.obtain(null, AsrInferenceService.MSG_TRANSCRIBE).apply {
                replyTo = clientMessenger
                data = Bundle().apply {
                    putLong(AsrInferenceService.EXTRA_REQ_ID, reqId)
                    putString(AsrInferenceService.EXTRA_FILE_PATH, filePath)
                    putString(AsrInferenceService.EXTRA_MODEL_PATH, modelPath)
                    putString(AsrInferenceService.EXTRA_TOKENS_PATH, tokensPath)
                    putString(AsrInferenceService.EXTRA_MODEL_TYPE, modelType)
                }
            }
            remote.send(msg)
            return replyDeferred.await()
        }

        fun unloadAndClose() {
            failAllPending(IllegalStateException("会话已关闭"))
            runCatching {
                boundServiceMessenger?.send(Message.obtain(null, AsrInferenceService.MSG_UNLOAD))
            }
            if (bound) {
                runCatching { appContext.unbindService(serviceConnection) }
                bound = false
            }
            boundServiceMessenger = null
        }

        private suspend fun ensureConnected(): Messenger {
            boundServiceMessenger?.let { return it }
            if (!bound) {
                val intent = Intent(appContext, AsrInferenceService::class.java)
                val ok = appContext.bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
                if (!ok) {
                    error("当前系统后台限制下无法拉起识别子进程")
                }
                bound = true
            }
            return withTimeout(BIND_TIMEOUT_MS) { connectionReady.await() }
        }

        private fun failAllPending(error: Throwable) {
            val keys = pendingReplies.keys.toList()
            for (k in keys) {
                pendingReplies.remove(k)?.completeExceptionally(error)
            }
            if (!connectionReady.isCompleted) {
                connectionReady.completeExceptionally(error)
            }
        }

        private companion object {
            const val BIND_TIMEOUT_MS = 10_000L
        }
    }
}

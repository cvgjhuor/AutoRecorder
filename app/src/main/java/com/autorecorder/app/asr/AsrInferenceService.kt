package com.autorecorder.app.asr

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineParaformerModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig

/**
 * Isolated OS child-process (`android:process=":asr"`) service running Sherpa-ONNX offline
 * speech recognition. Keeping ONNX model weights out of the main 24-hour recording process guarantees
 * zero permanent RAM overhead and prevents Android LMK memory-kill interference.
 */
class AsrInferenceService : Service() {

    private lateinit var workerThread: HandlerThread
    private lateinit var workerHandler: Handler
    private lateinit var serviceMessenger: Messenger

    private var recognizer: OfflineRecognizer? = null
    private var loadedModelKey: String? = null

    private val idleUnloadRunnable = Runnable {
        releaseRecognizer()
        stopSelf()
    }

    override fun onCreate() {
        super.onCreate()
        workerThread = HandlerThread("AsrInferenceWorker").apply { start() }
        workerHandler = WorkerHandler(workerThread.looper)
        serviceMessenger = Messenger(workerHandler)
    }

    override fun onBind(intent: Intent?): IBinder = serviceMessenger.binder

    override fun onUnbind(intent: Intent?): Boolean {
        workerHandler.post {
            releaseRecognizer()
            stopSelf()
        }
        return false
    }

    override fun onDestroy() {
        workerHandler.removeCallbacksAndMessages(null)
        workerHandler.post {
            releaseRecognizer()
        }
        runCatching { workerThread.quitSafely() }
        super.onDestroy()
    }

    private inner class WorkerHandler(looper: Looper) : Handler(looper) {
        override fun handleMessage(msg: Message) {
            removeCallbacks(idleUnloadRunnable)
            when (msg.what) {
                MSG_TRANSCRIBE -> {
                    handleTranscribeRequest(msg)
                    postDelayed(idleUnloadRunnable, IDLE_UNLOAD_TIMEOUT_MS)
                }
                MSG_UNLOAD -> {
                    releaseRecognizer()
                    stopSelf()
                }
            }
        }
    }

    private fun handleTranscribeRequest(msg: Message) {
        val data = msg.data
        val reqId = data.getLong(EXTRA_REQ_ID, -1L)
        val filePath = data.getString(EXTRA_FILE_PATH).orEmpty()
        val modelPath = data.getString(EXTRA_MODEL_PATH).orEmpty()
        val tokensPath = data.getString(EXTRA_TOKENS_PATH).orEmpty()
        val modelType = data.getString(EXTRA_MODEL_TYPE).orEmpty()
        val replyTo = msg.replyTo ?: return

        try {
            val activeRecognizer = ensureRecognizer(modelPath, tokensPath, modelType)
            val chunkTexts = mutableListOf<String>()

            PcmDecoderChunker.streamDecodeAacTo16kChunks(filePath) { pcm16kChunk ->
                if (pcm16kChunk.isEmpty()) return@streamDecodeAacTo16kChunks
                val stream = activeRecognizer.createStream()
                try {
                    stream.acceptWaveform(pcm16kChunk, PcmDecoderChunker.TARGET_SAMPLE_RATE)
                    activeRecognizer.decode(stream)
                    val text = activeRecognizer.getResult(stream).text.trim()
                    if (text.isNotEmpty()) {
                        chunkTexts += text
                    }
                } finally {
                    stream.release()
                }
            }

            val fullText = PcmDecoderChunker.joinChunkTranscripts(chunkTexts)
            sendReply(
                replyTo = replyTo,
                what = MSG_RESULT,
                payload = Bundle().apply {
                    putLong(EXTRA_REQ_ID, reqId)
                    putString(EXTRA_TRANSCRIPT, fullText)
                }
            )
        } catch (t: Throwable) {
            sendReply(
                replyTo = replyTo,
                what = MSG_ERROR,
                payload = Bundle().apply {
                    putLong(EXTRA_REQ_ID, reqId)
                    putString(EXTRA_ERROR, t.message ?: t.javaClass.simpleName)
                }
            )
        }
    }

    private fun ensureRecognizer(
        modelPath: String,
        tokensPath: String,
        modelType: String
    ): OfflineRecognizer {
        val desiredKey = "$modelType|$modelPath|$tokensPath"
        val existing = recognizer
        if (existing != null && loadedModelKey == desiredKey) {
            return existing
        }

        releaseRecognizer()
        val modelConfig = if (modelType == "paraformer") {
            OfflineModelConfig(
                paraformer = OfflineParaformerModelConfig(model = modelPath),
                tokens = tokensPath,
                modelType = "paraformer",
                numThreads = 2,
                debug = false,
                provider = "cpu"
            )
        } else {
            OfflineModelConfig(
                senseVoice = OfflineSenseVoiceModelConfig(
                    model = modelPath,
                    language = "",
                    useInverseTextNormalization = true
                ),
                tokens = tokensPath,
                numThreads = 2,
                debug = false,
                provider = "cpu"
            )
        }

        val config = OfflineRecognizerConfig(
            featConfig = FeatureConfig(
                sampleRate = PcmDecoderChunker.TARGET_SAMPLE_RATE,
                featureDim = 80
            ),
            modelConfig = modelConfig,
            decodingMethod = "greedy_search"
        )

        return OfflineRecognizer(assetManager = null, config = config).also {
            recognizer = it
            loadedModelKey = desiredKey
        }
    }

    private fun releaseRecognizer() {
        loadedModelKey = null
        val old = recognizer
        recognizer = null
        runCatching { old?.release() }
    }

    private fun sendReply(replyTo: Messenger, what: Int, payload: Bundle) {
        val msg = Message.obtain(null, what).apply { data = payload }
        runCatching { replyTo.send(msg) }
    }

    companion object {
        const val MSG_TRANSCRIBE = 1
        const val MSG_UNLOAD = 2
        const val MSG_RESULT = 10
        const val MSG_ERROR = 11

        const val EXTRA_REQ_ID = "req_id"
        const val EXTRA_FILE_PATH = "file_path"
        const val EXTRA_MODEL_PATH = "model_path"
        const val EXTRA_TOKENS_PATH = "tokens_path"
        const val EXTRA_MODEL_TYPE = "model_type"
        const val EXTRA_TRANSCRIPT = "transcript"
        const val EXTRA_ERROR = "error"

        private const val IDLE_UNLOAD_TIMEOUT_MS = 15_000L
    }
}

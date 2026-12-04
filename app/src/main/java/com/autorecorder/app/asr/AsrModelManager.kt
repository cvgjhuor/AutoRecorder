package com.autorecorder.app.asr

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

sealed class AsrModelState {
    data object NotInstalled : AsrModelState()
    data class Downloading(
        val preset: AsrModelPreset,
        val downloadedBytes: Long,
        val totalBytes: Long,
        val fileLabel: String
    ) : AsrModelState() {
        val progressFraction: Float
            get() = if (totalBytes > 0L) (downloadedBytes.toFloat() / totalBytes).coerceIn(0f, 1f) else 0f
    }

    data class Ready(
        val presetLabel: String,
        val modelType: String,
        val modelFile: File,
        val tokensFile: File,
        val sizeBytes: Long
    ) : AsrModelState()

    data class Error(val message: String) : AsrModelState()
}

/**
 * Manages optional external offline ASR weights stored cleanly outside the APK under
 * `getExternalFilesDir(null)/asr_model/<presetId>/` so the APK stays lean and models can
 * be downloaded or removed on demand.
 */
object AsrModelManager {

    private const val MODEL_ROOT_DIR = "asr_model"
    private const val MODEL_TYPE_MARKER = "model_type.txt"
    private const val MIN_VALID_ONNX_BYTES = 1_000_000L

    private val opMutex = Mutex()
    private val _state = MutableStateFlow<AsrModelState>(AsrModelState.NotInstalled)
    val state: StateFlow<AsrModelState> = _state.asStateFlow()

    fun getModelsRoot(context: Context): File {
        val base = context.applicationContext.getExternalFilesDir(null) ?: context.applicationContext.filesDir
        return File(base, MODEL_ROOT_DIR).apply { mkdirs() }
    }

    fun getPresetDir(context: Context, preset: AsrModelPreset): File =
        File(getModelsRoot(context), preset.id)

    fun refreshState(
        context: Context,
        preferredPreset: AsrModelPreset = AsrModelPreset.SENSE_VOICE_INT8
    ): AsrModelState {
        if (_state.value is AsrModelState.Downloading) return _state.value
        val resolved = resolveReadyModel(context, preferredPreset)
        val next = resolved ?: AsrModelState.NotInstalled
        _state.value = next
        return next
    }

    fun resolveReadyModel(
        context: Context,
        preferredPreset: AsrModelPreset = AsrModelPreset.SENSE_VOICE_INT8
    ): AsrModelState.Ready? {
        val root = getModelsRoot(context)
        val candidates = buildList<Pair<AsrModelPreset?, File>> {
            add(preferredPreset to getPresetDir(context, preferredPreset))
            for (preset in AsrModelPreset.entries) {
                if (preset != preferredPreset) {
                    add(preset to getPresetDir(context, preset))
                }
            }
            root.listFiles()?.filter { it.isDirectory }?.forEach { customDir ->
                if (none { it.second.absolutePath == customDir.absolutePath }) {
                    add(null to customDir)
                }
            }
        }

        for ((preset, dir) in candidates) {
            if (!dir.exists() || !dir.isDirectory) continue
            val modelFile = findModelFile(dir) ?: continue
            val tokensFile = File(dir, "tokens.txt")
            if (!tokensFile.exists() || tokensFile.length() == 0L) continue
            if (modelFile.length() < MIN_VALID_ONNX_BYTES) continue

            val detectedType = detectModelType(dir, tokensFile, preset)
            val label = preset?.displayName ?: "本地离线模型 (${dir.name})"
            val bytes = modelFile.length() + tokensFile.length()
            return AsrModelState.Ready(
                presetLabel = label,
                modelType = detectedType,
                modelFile = modelFile,
                tokensFile = tokensFile,
                sizeBytes = bytes
            )
        }
        return null
    }

    fun inferModelTypeFromTokensSample(sampleLines: List<String>): String {
        val hasSenseVoiceMarkers = sampleLines.any { line ->
            line.contains("<|zh|>") || line.contains("<|en|>") ||
                line.startsWith("▁") || line.startsWith("<s> ")
        }
        return if (hasSenseVoiceMarkers) "sensevoice" else "paraformer"
    }

    suspend fun downloadModel(
        context: Context,
        preset: AsrModelPreset,
        preferMirror: Boolean = true
    ): AsrModelState = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        opMutex.withLock {
            val targetDir = getPresetDir(appContext, preset).apply { mkdirs() }
            val modelDest = File(targetDir, preset.modelFileName)
            val tokensDest = File(targetDir, preset.tokensFileName)
            val totalBytes = preset.totalBytes

            try {
                _state.value = AsrModelState.Downloading(
                    preset = preset,
                    downloadedBytes = 0L,
                    totalBytes = totalBytes,
                    fileLabel = "词表 tokens.txt"
                )
                downloadFileWithFallback(
                    urls = preset.candidateDownloadUrls(preset.tokensFileName, preferMirror),
                    dest = tokensDest,
                    expectedMinBytes = 10_000L
                ) { received ->
                    _state.value = AsrModelState.Downloading(
                        preset = preset,
                        downloadedBytes = received,
                        totalBytes = totalBytes,
                        fileLabel = "词表 tokens.txt"
                    )
                }

                val baseOffset = tokensDest.length()
                downloadFileWithFallback(
                    urls = preset.candidateDownloadUrls(preset.modelFileName, preferMirror),
                    dest = modelDest,
                    expectedMinBytes = MIN_VALID_ONNX_BYTES
                ) { received ->
                    _state.value = AsrModelState.Downloading(
                        preset = preset,
                        downloadedBytes = baseOffset + received,
                        totalBytes = totalBytes,
                        fileLabel = "模型权重 ${preset.modelFileName}"
                    )
                }

                File(targetDir, MODEL_TYPE_MARKER).writeText(preset.modelType)
                val ready = AsrModelState.Ready(
                    presetLabel = preset.displayName,
                    modelType = preset.modelType,
                    modelFile = modelDest,
                    tokensFile = tokensDest,
                    sizeBytes = modelDest.length() + tokensDest.length()
                )
                _state.value = ready
                ready
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                val err = AsrModelState.Error("下载失败：${t.message ?: "请检查网络或代理"}")
                _state.value = err
                err
            }
        }
    }

    suspend fun deleteAllModels(context: Context) = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        opMutex.withLock {
            runCatching { getModelsRoot(appContext).deleteRecursively() }
            getModelsRoot(appContext).mkdirs()
            _state.value = AsrModelState.NotInstalled
        }
    }

    private fun findModelFile(dir: File): File? {
        val int8 = File(dir, "model.int8.onnx")
        if (int8.exists()) return int8
        val full = File(dir, "model.onnx")
        if (full.exists()) return full
        return dir.listFiles()?.firstOrNull { it.isFile && it.name.endsWith(".onnx") }
    }

    private fun detectModelType(
        dir: File,
        tokensFile: File,
        preset: AsrModelPreset?
    ): String {
        val marker = File(dir, MODEL_TYPE_MARKER)
        if (marker.exists()) {
            val saved = runCatching { marker.readText().trim() }.getOrNull()
            if (saved == "sensevoice" || saved == "paraformer") return saved
        }
        if (preset != null) return preset.modelType
        val head = runCatching {
            tokensFile.bufferedReader().useLines { seq -> seq.take(40).toList() }
        }.getOrDefault(emptyList())
        return inferModelTypeFromTokensSample(head)
    }

    private fun downloadFileWithFallback(
        urls: List<String>,
        dest: File,
        expectedMinBytes: Long,
        onBytes: (Long) -> Unit
    ) {
        var lastError: Throwable? = null
        for (urlStr in urls) {
            val partFile = File(dest.parentFile, "${dest.name}.part")
            try {
                downloadSingleUrl(urlStr, partFile, onBytes)
                if (partFile.length() < expectedMinBytes) {
                    error("文件大小异常 (${partFile.length()} B)")
                }
                if (dest.exists()) dest.delete()
                if (!partFile.renameTo(dest)) {
                    partFile.copyTo(dest, overwrite = true)
                    partFile.delete()
                }
                return
            } catch (t: Throwable) {
                lastError = t
                runCatching { partFile.delete() }
            }
        }
        throw lastError ?: IllegalStateException("所有下载源均不可用")
    }

    private fun downloadSingleUrl(
        urlStr: String,
        partFile: File,
        onBytes: (Long) -> Unit
    ) {
        var currentUrl = urlStr
        var connection: HttpURLConnection? = null
        for (redirect in 0 until 6) {
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 15_000
                readTimeout = 30_000
                setRequestProperty("User-Agent", "AutoRecorder-Android/1.0")
            }
            val code = conn.responseCode
            if (code in 300..399) {
                val loc = conn.getHeaderField("Location") ?: error("重定向缺少 Location")
                currentUrl = URL(URL(currentUrl), loc).toString()
                conn.disconnect()
                continue
            }
            connection = conn
            break
        }

        val activeConn = connection ?: error("重定向次数过多")
        try {
            val code = activeConn.responseCode
            if (code !in 200..299) {
                error("HTTP $code")
            }
            val buf = ByteArray(32 * 1024)
            var total = 0L
            var lastUiReport = 0L
            activeConn.inputStream.use { input ->
                FileOutputStream(partFile).use { output ->
                    while (true) {
                        val read = input.read(buf)
                        if (read < 0) break
                        output.write(buf, 0, read)
                        total += read
                        if (total - lastUiReport >= 256 * 1024L) {
                            lastUiReport = total
                            onBytes(total)
                        }
                    }
                    output.flush()
                }
            }
            onBytes(total)
        } finally {
            activeConn.disconnect()
        }
    }
}

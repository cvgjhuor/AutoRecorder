package com.autorecorder.app.asr

/**
 * Supported offline int8 ASR models hosted cleanly outside the APK.
 */
enum class AsrModelPreset(
    val id: String,
    val modelType: String,
    val displayName: String,
    val approxSizeLabel: String,
    val hfRepoId: String,
    val modelFileName: String,
    val modelSizeBytes: Long,
    val tokensFileName: String,
    val tokensSizeBytes: Long
) {
    SENSE_VOICE_INT8(
        id = "sensevoice-int8",
        modelType = "sensevoice",
        displayName = "SenseVoice 多语含标点",
        approxSizeLabel = "约 226 MB",
        hfRepoId = "csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2025-09-09",
        modelFileName = "model.int8.onnx",
        modelSizeBytes = 237_115_547L,
        tokensFileName = "tokens.txt",
        tokensSizeBytes = 315_894L
    ),
    PARAFORMER_ZH_SMALL_INT8(
        id = "paraformer-zh-small-int8",
        modelType = "paraformer",
        displayName = "Paraformer 中文轻量",
        approxSizeLabel = "约 78 MB",
        hfRepoId = "csukuangfj/sherpa-onnx-paraformer-zh-small-2024-03-09",
        modelFileName = "model.int8.onnx",
        modelSizeBytes = 81_828_675L,
        tokensFileName = "tokens.txt",
        tokensSizeBytes = 75_352L
    );

    val totalBytes: Long
        get() = modelSizeBytes + tokensSizeBytes

    fun candidateDownloadUrls(fileName: String, preferMirror: Boolean): List<String> {
        val mirror = "https://hf-mirror.com/$hfRepoId/resolve/main/$fileName?download=true"
        val official = "https://huggingface.co/$hfRepoId/resolve/main/$fileName?download=true"
        return if (preferMirror) listOf(mirror, official) else listOf(official, mirror)
    }
}

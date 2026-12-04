package com.autorecorder.app.audio

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import android.media.AudioRouting
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Log
import androidx.core.content.ContextCompat
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max

/**
 * Diagnostic snapshot published from [AudioCapturePipeline] to foreground service / UI bus.
 */
data class CaptureTelemetry(
    val state: PipelineState = PipelineState.STOPPED,
    val peakAmplitude: Int = 0,
    val isClientSilenced: Boolean = false,
    val isSystemMicMutedSuspected: Boolean = false,
    val routedBuiltInMic: Boolean = true
)

/**
 * Owns the dedicated high-priority `AudioRecord` capture thread, locks built-in mic routing
 * (preventing Bluetooth SCO/HFP degradation), handles dual-mode conflict recovery, and drives
 * [VadStateMachine].
 */
class AudioCapturePipeline(
    private val context: Context,
    initialConfig: AudioPipelineConfig,
    segmentFileProvider: (startTimeMs: Long) -> File,
    private val onActiveFileChanged: (String?) -> Unit = {},
    private val isLowBatteryProvider: () -> Boolean = { false },
    private val onTelemetryChanged: (CaptureTelemetry) -> Unit = {},
    private val onSegmentCompleted: (EncodedSegmentSummary) -> Unit = {}
) {

    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private val vadDetector = SileroVadDetector(
        context = appContext,
        profile = initialConfig.profile,
        initialSensitivity = initialConfig.sensitivity.vadSensitivity
    )
    private val encoder = AdtsAacEncoder(
        profile = initialConfig.profile,
        segmentFileProvider = segmentFileProvider,
        onActiveFileChanged = onActiveFileChanged
    )

    private val stateMachine = VadStateMachine(
        config = initialConfig,
        vadDetector = vadDetector,
        segmentSink = encoder,
        onStateChanged = { next -> updateTelemetry(state = next) },
        onPeakAmplitude = { peak -> updateTelemetry(peakAmplitude = peak) },
        onSegmentCompleted = onSegmentCompleted
    )

    private val running = AtomicBoolean(false)
    private val externalPauseRequested = AtomicBoolean(false)

    @Volatile
    private var silencedBySystem = false

    @Volatile
    private var activeAudioRecord: AudioRecord? = null

    @Volatile
    private var pendingConfig: AudioPipelineConfig? = null

    @Volatile
    private var telemetry = CaptureTelemetry()

    private var captureThread: Thread? = null
    private var consecutiveZeroSamples = 0L
    private var lastZeroSelfHealMs = 0L

    private val recordingCallback = object : AudioManager.AudioRecordingCallback() {
        override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>) {
            val record = activeAudioRecord ?: return
            val mine = configs.firstOrNull { it.clientAudioSessionId == record.audioSessionId }
            if (mine != null) {
                val silenced = mine.isClientSilenced
                if (silencedBySystem != silenced) {
                    silencedBySystem = silenced
                    updateTelemetry(isClientSilenced = silenced)
                }
            }
        }
    }

    private val routingListener = AudioRouting.OnRoutingChangedListener { router ->
        val routed = router.routedDevice
        val isBuiltIn = routed == null || routed.type == AudioDeviceInfo.TYPE_BUILTIN_MIC
        updateTelemetry(routedBuiltInMic = isBuiltIn)
        if (!isBuiltIn && router is AudioRecord) {
            preferBuiltInMic(router)
        }
    }

    /**
     * Starts the capture thread and enters `L0_SLEEP_GATE`.
     */
    @Synchronized
    fun start() {
        if (running.get()) return
        check(
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
        ) {
            "RECORD_AUDIO permission must be granted before starting AudioCapturePipeline"
        }

        running.set(true)
        silencedBySystem = false
        consecutiveZeroSamples = 0L
        lastZeroSelfHealMs = 0L

        captureThread = Thread(::captureLoop, "AudioCaptureThread").apply {
            start()
        }
    }

    /**
     * Requests runtime configuration update, applied safely on the capture thread.
     */
    fun updateConfig(newConfig: AudioPipelineConfig) {
        pendingConfig = newConfig
    }

    /**
     * Requests temporary passive pause (e.g. optional speaker-playback pause).
     */
    fun setExternalPause(paused: Boolean) {
        externalPauseRequested.set(paused)
    }

    /**
     * Stops capture cleanly without racing the capture thread over state machine or ONNX resources.
     */
    @Synchronized
    fun stop() {
        val thread = captureThread
        val wasRunning = running.getAndSet(false)
        if (!wasRunning && thread == null) {
            vadDetector.close()
            resetStoppedTelemetry()
            return
        }

        runCatching { activeAudioRecord?.stop() }
        runCatching { thread?.interrupt() }
        if (thread != null && Thread.currentThread() !== thread) {
            runCatching { thread.join(STOP_JOIN_TIMEOUT_MS) }
        }
        if (thread == null || !thread.isAlive) {
            captureThread = null
            releaseAudioRecord(activeAudioRecord)
            activeAudioRecord = null
            stateMachine.interruptTo(PipelineState.STOPPED, System.currentTimeMillis())
            vadDetector.close()
            resetStoppedTelemetry()
        }
    }

    private fun captureLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)

        val profile = stateMachine.config.profile
        val batchBuf = ShortArray(profile.l0BatchSamples)
        val frameBuf = ShortArray(profile.vadFrameSamples)

        var record = acquireAndStartAudioRecord(profile)
        if (record == null) {
            enterWaitingForMic(System.currentTimeMillis())
        } else {
            stateMachine.resumeToSleepGate()
        }

        try {
            while (running.get()) {
                val updated = pendingConfig
                if (updated != null) {
                    pendingConfig = null
                    if (updated.profile == stateMachine.config.profile) {
                        stateMachine.updateConfig(updated)
                    }
                }

                // 1. Check conflict / external pause conditions before blocking read.
                if (silencedBySystem || externalPauseRequested.get() || record == null) {
                    if (stateMachine.state != PipelineState.WAITING_FOR_MIC) {
                        enterWaitingForMic(System.currentTimeMillis())
                    }

                    if (record == null) {
                        // Branch B: Hardware error / exclusive lock -> probe recreation every 3s.
                        if (!sleepInterruptibly(HARDWARE_PROBE_INTERVAL_MS)) break
                        record = acquireAndStartAudioRecord(profile)
                        if (record != null && !silencedBySystem && !externalPauseRequested.get()) {
                            stateMachine.resumeToSleepGate()
                        }
                        continue
                    }

                    // Branch A: isClientSilenced == true (or external pause) -> keep handle open,
                    // drain 512ms low-frequency reads so system callback can cleanly recover to false.
                    consecutiveZeroSamples = 0L
                    if (telemetry.isSystemMicMutedSuspected) {
                        updateTelemetry(isSystemMicMutedSuspected = false)
                    }
                    val readResult = record.read(batchBuf, 0, batchBuf.size, AudioRecord.READ_BLOCKING)
                    if (readResult < 0) {
                        releaseAudioRecord(record)
                        record = null
                        continue
                    }

                    if (!silencedBySystem && !externalPauseRequested.get()) {
                        // Conflict cleared -> wait 1.5s settle window, then recreate AudioRecord so
                        // Qualcomm/Samsung PAL HAL establishes a fresh Built-In Mic patch (avoiding
                        // zombie all-zero streams after Bluetooth SCO / VoIP teardown).
                        if (!sleepInterruptibly(CONFLICT_SETTLE_DELAY_MS)) break
                        if (!silencedBySystem && !externalPauseRequested.get() && running.get()) {
                            Log.i(TAG, "Conflict cleared; recreating AudioRecord for fresh mic patch")
                            releaseAudioRecord(record)
                            consecutiveZeroSamples = 0L
                            updateTelemetry(isSystemMicMutedSuspected = false)
                            record = acquireAndStartAudioRecord(profile)
                            if (record != null && !silencedBySystem && !externalPauseRequested.get()) {
                                stateMachine.resumeToSleepGate()
                            }
                        }
                    }
                    continue
                }

                // 2. Active state machine read: 512ms batch in L0, 32ms frame in L1/L2.
                val currentState = stateMachine.state
                if (currentState == PipelineState.L0_SLEEP_GATE) {
                    val readSamples = record.read(batchBuf, 0, batchBuf.size, AudioRecord.READ_BLOCKING)
                    if (readSamples < 0) {
                        Log.w(TAG, "AudioRecord L0 read error=$readSamples; releasing for probe")
                        enterWaitingForMic(System.currentTimeMillis())
                        releaseAudioRecord(record)
                        record = null
                        continue
                    }
                    if (readSamples > 0) {
                        if (trackAllZeroSilenceAndCheckHeal(batchBuf, readSamples)) {
                            record = attemptZeroStreamSelfHeal(record, profile)
                            continue
                        }
                        stateMachine.processL0Batch(
                            batch = batchBuf,
                            length = readSamples,
                            batchEndTimeMs = System.currentTimeMillis(),
                            isLowBattery = isLowBatteryProvider()
                        )
                    }
                } else {
                    val readSamples = record.read(frameBuf, 0, frameBuf.size, AudioRecord.READ_BLOCKING)
                    if (readSamples < 0) {
                        Log.w(TAG, "AudioRecord L1/L2 read error=$readSamples; releasing for probe")
                        enterWaitingForMic(System.currentTimeMillis())
                        releaseAudioRecord(record)
                        record = null
                        continue
                    }
                    if (readSamples == frameBuf.size) {
                        if (trackAllZeroSilenceAndCheckHeal(frameBuf, readSamples)) {
                            record = attemptZeroStreamSelfHeal(record, profile)
                            continue
                        }
                        stateMachine.processRealtimeFrame(
                            frame = frameBuf,
                            offset = 0,
                            length = readSamples,
                            frameEndTimeMs = System.currentTimeMillis()
                        )
                    }
                }
            }
        } finally {
            // Clear interrupt flag from stop() before draining MediaCodec EOS and closing JNI VAD.
            Thread.interrupted()
            runCatching { stateMachine.interruptTo(PipelineState.STOPPED, System.currentTimeMillis()) }
            releaseAudioRecord(record)
            activeAudioRecord = null
            runCatching { vadDetector.close() }
            resetStoppedTelemetry()
        }
    }

    @SuppressLint("MissingPermission")
    private fun acquireAndStartAudioRecord(profile: SampleRateProfile): AudioRecord? {
        if (
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.RECORD_AUDIO
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            return null
        }

        val minBufBytes = AudioRecord.getMinBufferSize(
            profile.sampleRateHz,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBufBytes <= 0) return null

        val targetBufferBytes = max(minBufBytes * 4, profile.sampleRateHz * 2)

        return try {
            val audioRecord = AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(profile.sampleRateHz)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build()
                )
                .setBufferSizeInBytes(targetBufferBytes)
                .build()

            if (audioRecord.state != AudioRecord.STATE_INITIALIZED) {
                audioRecord.release()
                return null
            }

            preferBuiltInMic(audioRecord)
            audioRecord.registerAudioRecordingCallback(
                ContextCompat.getMainExecutor(appContext),
                recordingCallback
            )
            audioRecord.addOnRoutingChangedListener(routingListener, mainHandler)
            audioRecord.startRecording()

            if (audioRecord.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                releaseAudioRecord(audioRecord)
                return null
            }

            activeAudioRecord = audioRecord
            audioRecord
        } catch (_: Throwable) {
            null
        }
    }

    private fun releaseAudioRecord(audioRecord: AudioRecord?) {
        if (audioRecord == null) return
        if (activeAudioRecord === audioRecord) {
            activeAudioRecord = null
        }
        runCatching { audioRecord.unregisterAudioRecordingCallback(recordingCallback) }
        runCatching { audioRecord.removeOnRoutingChangedListener(routingListener) }
        runCatching { audioRecord.stop() }
        runCatching { audioRecord.release() }
    }

    private fun preferBuiltInMic(audioRecord: AudioRecord) {
        val inputs = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
        val builtInMic = inputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
        if (builtInMic != null) {
            audioRecord.setPreferredDevice(builtInMic)
        }
    }

    private fun trackAllZeroSilenceAndCheckHeal(samples: ShortArray, length: Int): Boolean {
        var nonZero = false
        for (i in 0 until length) {
            if (samples[i] != 0.toShort()) {
                nonZero = true
                break
            }
        }
        if (nonZero) {
            if (consecutiveZeroSamples > 0L || telemetry.isSystemMicMutedSuspected) {
                consecutiveZeroSamples = 0L
                updateTelemetry(isSystemMicMutedSuspected = false)
            }
            return false
        }

        consecutiveZeroSamples += length
        val thresholdSamples =
            stateMachine.config.profile.sampleRateHz.toLong() * ZERO_SILENCE_ALERT_SECONDS
        if (consecutiveZeroSamples >= thresholdSamples && !silencedBySystem) {
            updateTelemetry(isSystemMicMutedSuspected = true)
            val now = System.currentTimeMillis()
            if (now - lastZeroSelfHealMs >= ZERO_STREAM_SELF_HEAL_COOLDOWN_MS) {
                return true
            }
        }
        return false
    }

    private fun attemptZeroStreamSelfHeal(
        oldRecord: AudioRecord,
        profile: SampleRateProfile
    ): AudioRecord? {
        val now = System.currentTimeMillis()
        lastZeroSelfHealMs = now
        consecutiveZeroSamples = 0L
        Log.w(TAG, "Sustained all-zero PCM while unsilenced; self-healing AudioRecord")

        enterWaitingForMic(now)
        releaseAudioRecord(oldRecord)
        val freshRecord = acquireAndStartAudioRecord(profile)
        if (freshRecord != null && !silencedBySystem && !externalPauseRequested.get()) {
            stateMachine.resumeToSleepGate()
        }
        return freshRecord
    }

    private fun enterWaitingForMic(nowMs: Long) {
        stateMachine.interruptTo(PipelineState.WAITING_FOR_MIC, nowMs)
        updateTelemetry(state = PipelineState.WAITING_FOR_MIC, peakAmplitude = 0)
    }

    private fun resetStoppedTelemetry() {
        updateTelemetry(
            state = PipelineState.STOPPED,
            peakAmplitude = 0,
            isClientSilenced = false,
            isSystemMicMutedSuspected = false,
            routedBuiltInMic = true
        )
    }

    private fun sleepInterruptibly(durationMs: Long): Boolean {
        return try {
            Thread.sleep(durationMs)
            running.get()
        } catch (_: InterruptedException) {
            false
        }
    }

    private fun updateTelemetry(
        state: PipelineState = telemetry.state,
        peakAmplitude: Int = telemetry.peakAmplitude,
        isClientSilenced: Boolean = telemetry.isClientSilenced,
        isSystemMicMutedSuspected: Boolean = telemetry.isSystemMicMutedSuspected,
        routedBuiltInMic: Boolean = telemetry.routedBuiltInMic
    ) {
        val next = CaptureTelemetry(
            state = state,
            peakAmplitude = peakAmplitude,
            isClientSilenced = isClientSilenced,
            isSystemMicMutedSuspected = isSystemMicMutedSuspected,
            routedBuiltInMic = routedBuiltInMic
        )
        if (next != telemetry) {
            telemetry = next
            onTelemetryChanged(next)
        }
    }

    companion object {
        private const val TAG = "AudioCapturePipeline"
        private const val HARDWARE_PROBE_INTERVAL_MS = 3_000L
        private const val CONFLICT_SETTLE_DELAY_MS = 1_500L
        private const val STOP_JOIN_TIMEOUT_MS = 3_000L
        private const val ZERO_SILENCE_ALERT_SECONDS = 3L
        private const val ZERO_STREAM_SELF_HEAL_COOLDOWN_MS = 30_000L
    }
}

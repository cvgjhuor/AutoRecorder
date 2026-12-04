package com.autorecorder.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat

/**
 * Monitors battery survival mode (<15% and unplugged) and optional built-in speaker playback
 * pause (Iron Rule 3: disabled by default, and never mistakes Bluetooth/wired headphones for speaker).
 */
class ConflictGuard(
    context: Context,
    private val onLowBatteryChanged: (Boolean) -> Unit,
    private val onSpeakerPauseChanged: (Boolean) -> Unit
) {

    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    var isLowBatterySurvival: Boolean = false
        private set

    @Volatile
    var isSpeakerPaused: Boolean = false
        private set

    @Volatile
    private var pauseOnSpeakerEnabled: Boolean = false

    private var started = false

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            evaluateBatteryIntent(intent)
        }
    }

    private val playbackCallback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: List<AudioPlaybackConfiguration>) {
            reevaluateSpeakerPause()
        }
    }

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            reevaluateSpeakerPause()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            reevaluateSpeakerPause()
        }
    }

    fun start(initialPauseOnSpeakerEnabled: Boolean) {
        if (started) return
        started = true
        pauseOnSpeakerEnabled = initialPauseOnSpeakerEnabled

        val stickyBattery = ContextCompat.registerReceiver(
            appContext,
            batteryReceiver,
            IntentFilter(Intent.ACTION_BATTERY_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        evaluateBatteryIntent(stickyBattery)

        audioManager.registerAudioPlaybackCallback(playbackCallback, mainHandler)
        audioManager.registerAudioDeviceCallback(deviceCallback, mainHandler)
        reevaluateSpeakerPause()
    }

    fun setPauseOnSpeakerEnabled(enabled: Boolean) {
        pauseOnSpeakerEnabled = enabled
        reevaluateSpeakerPause()
    }

    /**
     * Safe to invoke periodically when paused to guarantee unpause even if a player
     * stopped without emitting a fresh playback config event.
     */
    fun reevaluateSpeakerPause() {
        val next = pauseOnSpeakerEnabled && isPlayingOnBuiltInSpeaker()
        if (next != isSpeakerPaused) {
            isSpeakerPaused = next
            onSpeakerPauseChanged(next)
        }
    }

    fun stop() {
        if (!started) return
        started = false
        runCatching { appContext.unregisterReceiver(batteryReceiver) }
        runCatching { audioManager.unregisterAudioPlaybackCallback(playbackCallback) }
        runCatching { audioManager.unregisterAudioDeviceCallback(deviceCallback) }
        isLowBatterySurvival = false
        isSpeakerPaused = false
    }

    private fun evaluateBatteryIntent(intent: Intent?) {
        if (intent == null) return
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        if (level < 0 || scale <= 0) return

        val pct = (level * 100) / scale
        val nextLow = pct < 15 && plugged == 0
        if (nextLow != isLowBatterySurvival) {
            isLowBatterySurvival = nextLow
            onLowBatteryChanged(nextLow)
        }
    }

    /**
     * Determines whether music/video is actively playing out of the phone's built-in speaker
     * using public SDK APIs (without calling hidden `@SystemApi` or signature-only APIs).
     */
    private fun isPlayingOnBuiltInSpeaker(): Boolean {
        if (!audioManager.isMusicActive) return false

        // 1. Prefer API 31+ public AudioPlaybackConfiguration.audioDeviceInfo when populated.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val mediaConfigs = audioManager.activePlaybackConfigurations.filter {
                it.audioAttributes.usage == AudioAttributes.USAGE_MEDIA
            }
            val explicitDevices = mediaConfigs.mapNotNull { it.audioDeviceInfo }
            if (explicitDevices.isNotEmpty()) {
                return explicitDevices.any {
                    it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER ||
                        it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE
                }
            }
        }

        // 2. Fallback: music is active and no headphones / BT A2DP / BLE / USB output is connected.
        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val hasExternalAudioDevice = outputs.any { dev ->
            when (dev.type) {
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                AudioDeviceInfo.TYPE_USB_HEADSET,
                AudioDeviceInfo.TYPE_USB_DEVICE -> true
                else -> Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    (dev.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                        dev.type == AudioDeviceInfo.TYPE_BLE_SPEAKER)
            }
        }
        return !hasExternalAudioDevice
    }
}

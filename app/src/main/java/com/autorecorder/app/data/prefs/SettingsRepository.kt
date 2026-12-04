package com.autorecorder.app.data.prefs

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.autorecorder.app.asr.AsrModelPreset
import com.autorecorder.app.audio.AudioPipelineConfig
import com.autorecorder.app.audio.SampleRateProfile
import com.autorecorder.app.audio.SensitivityPreset
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(name = "recorder_settings")

/**
 * Persisted user preferences enforcing Iron Rules 1 (manual toggle) and 3 (speaker pause defaults false).
 */
data class AppSettings(
    val isRecordingEnabled: Boolean = false,
    val sampleRateProfile: SampleRateProfile = SampleRateProfile.STANDARD_16K,
    val sensitivity: SensitivityPreset = SensitivityPreset.MEDIUM,
    val silenceSplitMs: Int = 4_000,
    val maxSegmentMinutes: Int = 10,
    val pauseOnSpeakerPlayback: Boolean = false,
    val maxStorageMb: Int = 2048,      // 0 = unlimited
    val maxRetentionDays: Int = 30,    // 0 = unlimited
    val autoAsrWhileCharging: Boolean = true,
    val asrModelPreset: AsrModelPreset = AsrModelPreset.SENSE_VOICE_INT8
) {
    companion object {
        const val UNLIMITED = 0
    }
    fun toPipelineConfig(): AudioPipelineConfig = AudioPipelineConfig(
        profile = sampleRateProfile,
        sensitivity = sensitivity,
        silenceSplitMs = silenceSplitMs.coerceIn(2_000, 10_000),
        maxSegmentMs = maxSegmentMinutes.coerceIn(5, 30) * 60_000L
    )
}

class SettingsRepository private constructor(private val appContext: Context) {

    val settingsFlow: Flow<AppSettings> = appContext.settingsDataStore.data.map { prefs ->
        val profileName = prefs[KEY_SAMPLE_RATE_PROFILE] ?: SampleRateProfile.STANDARD_16K.name
        val sensitivityName = prefs[KEY_SENSITIVITY] ?: SensitivityPreset.MEDIUM.name
        val asrPresetName = prefs[KEY_ASR_MODEL_PRESET] ?: AsrModelPreset.SENSE_VOICE_INT8.name
        AppSettings(
            isRecordingEnabled = prefs[KEY_RECORDING_ENABLED] ?: false,
            sampleRateProfile = runCatching { SampleRateProfile.valueOf(profileName) }
                .getOrDefault(SampleRateProfile.STANDARD_16K),
            sensitivity = runCatching { SensitivityPreset.valueOf(sensitivityName) }
                .getOrDefault(SensitivityPreset.MEDIUM),
            silenceSplitMs = (prefs[KEY_SILENCE_SPLIT_MS] ?: 4_000).coerceIn(2_000, 10_000),
            maxSegmentMinutes = (prefs[KEY_MAX_SEGMENT_MINUTES] ?: 10).coerceIn(5, 30),
            pauseOnSpeakerPlayback = prefs[KEY_PAUSE_ON_SPEAKER] ?: false,
            maxStorageMb = (prefs[KEY_MAX_STORAGE_MB] ?: 2048).coerceAtLeast(0),
            maxRetentionDays = (prefs[KEY_MAX_RETENTION_DAYS] ?: 30).coerceAtLeast(0),
            autoAsrWhileCharging = prefs[KEY_AUTO_ASR_CHARGING] ?: true,
            asrModelPreset = runCatching { AsrModelPreset.valueOf(asrPresetName) }
                .getOrDefault(AsrModelPreset.SENSE_VOICE_INT8)
        )
    }

    suspend fun getSnapshot(): AppSettings = settingsFlow.first()

    suspend fun setRecordingEnabled(enabled: Boolean) {
        appContext.settingsDataStore.edit { prefs ->
            prefs[KEY_RECORDING_ENABLED] = enabled
        }
    }

    suspend fun setSampleRateProfile(profile: SampleRateProfile) {
        appContext.settingsDataStore.edit { prefs ->
            prefs[KEY_SAMPLE_RATE_PROFILE] = profile.name
        }
    }

    suspend fun setSensitivity(preset: SensitivityPreset) {
        appContext.settingsDataStore.edit { prefs ->
            prefs[KEY_SENSITIVITY] = preset.name
        }
    }

    suspend fun setSilenceSplitMs(durationMs: Int) {
        appContext.settingsDataStore.edit { prefs ->
            prefs[KEY_SILENCE_SPLIT_MS] = durationMs.coerceIn(2_000, 10_000)
        }
    }

    suspend fun setMaxSegmentMinutes(minutes: Int) {
        appContext.settingsDataStore.edit { prefs ->
            prefs[KEY_MAX_SEGMENT_MINUTES] = minutes.coerceIn(5, 30)
        }
    }

    suspend fun setPauseOnSpeakerPlayback(enabled: Boolean) {
        appContext.settingsDataStore.edit { prefs ->
            prefs[KEY_PAUSE_ON_SPEAKER] = enabled
        }
    }

    suspend fun setStorageQuota(maxStorageMb: Int, maxRetentionDays: Int) {
        appContext.settingsDataStore.edit { prefs ->
            prefs[KEY_MAX_STORAGE_MB] = maxStorageMb.coerceAtLeast(0)
            prefs[KEY_MAX_RETENTION_DAYS] = maxRetentionDays.coerceAtLeast(0)
        }
    }

    suspend fun setAutoAsrWhileCharging(enabled: Boolean) {
        appContext.settingsDataStore.edit { prefs ->
            prefs[KEY_AUTO_ASR_CHARGING] = enabled
        }
    }

    suspend fun setAsrModelPreset(preset: AsrModelPreset) {
        appContext.settingsDataStore.edit { prefs ->
            prefs[KEY_ASR_MODEL_PRESET] = preset.name
        }
    }

    companion object {
        private val KEY_RECORDING_ENABLED = booleanPreferencesKey("is_recording_enabled")
        private val KEY_SAMPLE_RATE_PROFILE = stringPreferencesKey("sample_rate_profile")
        private val KEY_SENSITIVITY = stringPreferencesKey("sensitivity_preset")
        private val KEY_SILENCE_SPLIT_MS = intPreferencesKey("silence_split_ms")
        private val KEY_MAX_SEGMENT_MINUTES = intPreferencesKey("max_segment_minutes")
        private val KEY_PAUSE_ON_SPEAKER = booleanPreferencesKey("pause_on_speaker_playback")
        private val KEY_MAX_STORAGE_MB = intPreferencesKey("max_storage_mb")
        private val KEY_MAX_RETENTION_DAYS = intPreferencesKey("max_retention_days")
        private val KEY_AUTO_ASR_CHARGING = booleanPreferencesKey("auto_asr_charging")
        private val KEY_ASR_MODEL_PRESET = stringPreferencesKey("asr_model_preset")

        @Volatile
        private var instance: SettingsRepository? = null

        fun getInstance(context: Context): SettingsRepository {
            return instance ?: synchronized(this) {
                instance ?: SettingsRepository(context.applicationContext).also { instance = it }
            }
        }
    }
}

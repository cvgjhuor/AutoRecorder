package com.autorecorder.app.service

import com.autorecorder.app.audio.PipelineState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Live service state broadcast to Compose UI, permanent notification, and Quick Settings Tile.
 */
data class ServiceUiState(
    val isServiceRunning: Boolean = false,
    val pipelineState: PipelineState = PipelineState.STOPPED,
    val peakAmplitude: Int = 0,
    val isClientSilenced: Boolean = false,
    val isLowBatterySurvival: Boolean = false,
    val isSpeakerPaused: Boolean = false,
    val isSystemMicMutedSuspected: Boolean = false,
    val routedBuiltInMic: Boolean = true,
    val isStarPendingForActiveSegment: Boolean = false,
    val statusNote: String? = null
)

object ServiceStateBus {

    private val _state = MutableStateFlow(ServiceUiState())
    val state: StateFlow<ServiceUiState> = _state.asStateFlow()

    fun update(transform: (ServiceUiState) -> ServiceUiState) {
        _state.update(transform)
    }

    fun resetStopped(note: String? = null) {
        _state.value = ServiceUiState(
            isServiceRunning = false,
            pipelineState = PipelineState.STOPPED,
            statusNote = note
        )
    }
}

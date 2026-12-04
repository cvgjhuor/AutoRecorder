package com.autorecorder.app.ui.timeline

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ts.AdtsExtractor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File

data class PlaybackUiState(
    val activeRecordingId: Long? = null,
    val isPlaying: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val speed: Float = 1.0f
)

/**
 * Media3 ExoPlayer controller explicitly configured with [AdtsExtractor.FLAG_ENABLE_CONSTANT_BITRATE_SEEKING]
 * so raw containerless ADTS `.aac` streams support duration detection and timeline scrubbing.
 */
@OptIn(UnstableApi::class)
class AudioPlayerController(context: Context) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var progressJob: Job? = null

    private val _playbackState = MutableStateFlow(PlaybackUiState())
    val playbackState: StateFlow<PlaybackUiState> = _playbackState.asStateFlow()

    private val player: ExoPlayer = run {
        val extractorsFactory = DefaultExtractorsFactory()
            .setConstantBitrateSeekingEnabled(true)
            .setAdtsExtractorFlags(AdtsExtractor.FLAG_ENABLE_CONSTANT_BITRATE_SEEKING)
        val mediaSourceFactory = DefaultMediaSourceFactory(context.applicationContext, extractorsFactory)

        ExoPlayer.Builder(context.applicationContext)
            .setMediaSourceFactory(mediaSourceFactory)
            .build()
    }

    init {
        player.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                val dur = player.duration.takeIf { it > 0L } ?: _playbackState.value.durationMs
                _playbackState.value = _playbackState.value.copy(
                    isPlaying = isPlaying,
                    durationMs = dur
                )
                if (isPlaying) startProgressPolling() else stopProgressPolling()
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY) {
                    val dur = player.duration.takeIf { it > 0L } ?: _playbackState.value.durationMs
                    _playbackState.value = _playbackState.value.copy(durationMs = dur)
                } else if (playbackState == Player.STATE_ENDED) {
                    stopProgressPolling()
                    _playbackState.value = _playbackState.value.copy(
                        isPlaying = false,
                        positionMs = 0L
                    )
                    player.seekTo(0L)
                    player.pause()
                }
            }
        })
    }

    fun togglePlay(recordingId: Long, filePath: String, knownDurationMs: Long) {
        val current = _playbackState.value
        if (current.activeRecordingId == recordingId) {
            if (player.isPlaying) {
                player.pause()
            } else {
                player.play()
            }
            return
        }

        val file = File(filePath)
        if (!file.exists()) return

        player.setMediaItem(MediaItem.fromUri(Uri.fromFile(file)))
        player.playbackParameters = PlaybackParameters(current.speed)
        player.prepare()
        player.play()

        _playbackState.value = PlaybackUiState(
            activeRecordingId = recordingId,
            isPlaying = true,
            positionMs = 0L,
            durationMs = knownDurationMs,
            speed = current.speed
        )
    }

    fun seekTo(positionMs: Long) {
        player.seekTo(positionMs.coerceAtLeast(0L))
        _playbackState.value = _playbackState.value.copy(positionMs = positionMs.coerceAtLeast(0L))
    }

    fun cycleSpeed() {
        val nextSpeed = when (_playbackState.value.speed) {
            1.0f -> 1.5f
            1.5f -> 2.0f
            else -> 1.0f
        }
        player.playbackParameters = PlaybackParameters(nextSpeed)
        _playbackState.value = _playbackState.value.copy(speed = nextSpeed)
    }

    fun stopIfPlaying(recordingId: Long) {
        if (_playbackState.value.activeRecordingId == recordingId) {
            stop()
        }
    }

    fun stop() {
        stopProgressPolling()
        player.stop()
        _playbackState.value = PlaybackUiState(speed = _playbackState.value.speed)
    }

    fun release() {
        stopProgressPolling()
        player.release()
        scope.cancel()
    }

    private fun startProgressPolling() {
        if (progressJob?.isActive == true) return
        progressJob = scope.launch {
            while (isActive) {
                val dur = player.duration.takeIf { it > 0L } ?: _playbackState.value.durationMs
                _playbackState.value = _playbackState.value.copy(
                    positionMs = player.currentPosition.coerceAtLeast(0L),
                    durationMs = dur
                )
                delay(200L)
            }
        }
    }

    private fun stopProgressPolling() {
        progressJob?.cancel()
        progressJob = null
    }
}

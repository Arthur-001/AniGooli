package com.anigooli.player

import android.content.Context
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import com.anigooli.core.logging.AppLog
import com.anigooli.core.logging.MemoryTelemetry
import java.io.IOException

private const val PLAYER_LOG_TAG = "PlayerTelemetry"
private const val DROPPED_FRAMES_LOG_THRESHOLD = 15

/**
 * Structured Media3 [AnalyticsListener] and UI/backend event logger that records player lifecycle,
 * track/codec selection, load errors, dropped frames, failover transitions, and memory telemetry.
 */
@Suppress("TooManyFunctions")
class PlayerEventLogger(
    private val context: Context,
    private val slotProvider: () -> String?,
    private val isLocalProvider: () -> Boolean,
    private val preBufferBytesProvider: () -> Long,
) : AnalyticsListener {

    private var lastState: Int = Player.STATE_IDLE

    override fun onPlaybackStateChanged(eventTime: AnalyticsListener.EventTime, state: Int) {
        if (state == lastState && state != Player.STATE_READY) return
        lastState = state
        val name = when (state) {
            Player.STATE_IDLE -> "IDLE"
            Player.STATE_BUFFERING -> "BUFFERING"
            Player.STATE_READY -> "READY"
            Player.STATE_ENDED -> "ENDED"
            else -> "STATE_$state"
        }
        AppLog.i(
            PLAYER_LOG_TAG,
            "State->$name pos=${eventTime.currentPlaybackPositionMs}ms " +
                "local=${isLocalProvider()} slot=${slotProvider()}",
        )
    }

    override fun onTracksChanged(eventTime: AnalyticsListener.EventTime, tracks: Tracks) {
        val selectedSummary = tracks.groups
            .asSequence()
            .filter { it.isSelected }
            .mapNotNull { group ->
                val fmt = (0 until group.length)
                    .firstOrNull { group.isTrackSelected(it) }
                    ?.let { group.getTrackFormat(it) }
                    ?: return@mapNotNull null
                when (group.type) {
                    C.TRACK_TYPE_VIDEO -> "V(${fmt.width}x${fmt.height},${fmt.sampleMimeType ?: "?"})"
                    C.TRACK_TYPE_AUDIO -> "A(${fmt.sampleMimeType ?: "?"},ch=${fmt.channelCount})"
                    else -> null
                }
            }
            .joinToString(" ")
        if (selectedSummary.isNotBlank()) {
            AppLog.i(PLAYER_LOG_TAG, "Tracks [$selectedSummary] slot=${slotProvider()}")
        }
    }

    override fun onLoadError(
        eventTime: AnalyticsListener.EventTime,
        loadEventInfo: LoadEventInfo,
        mediaLoadData: MediaLoadData,
        error: IOException,
        wasCanceled: Boolean,
    ) {
        if (wasCanceled) return
        AppLog.w(
            PLAYER_LOG_TAG,
            "LoadError dataType=${mediaLoadData.dataType} pos=${eventTime.currentPlaybackPositionMs}ms " +
                "local=${isLocalProvider()} slot=${slotProvider()}: ${error.message}",
            error,
        )
    }

    override fun onVideoCodecError(eventTime: AnalyticsListener.EventTime, videoCodecError: Exception) {
        AppLog.e(
            PLAYER_LOG_TAG,
            "VideoCodecError pos=${eventTime.currentPlaybackPositionMs}ms slot=${slotProvider()}: " +
                "${videoCodecError.message}",
            videoCodecError,
        )
    }

    override fun onAudioCodecError(eventTime: AnalyticsListener.EventTime, audioCodecError: Exception) {
        AppLog.e(
            PLAYER_LOG_TAG,
            "AudioCodecError pos=${eventTime.currentPlaybackPositionMs}ms slot=${slotProvider()}: " +
                "${audioCodecError.message}",
            audioCodecError,
        )
    }

    override fun onDroppedVideoFrames(
        eventTime: AnalyticsListener.EventTime,
        droppedFrames: Int,
        elapsedMs: Long,
    ) {
        if (droppedFrames >= DROPPED_FRAMES_LOG_THRESHOLD) {
            AppLog.w(
                PLAYER_LOG_TAG,
                "DroppedFrames count=$droppedFrames in ${elapsedMs}ms slot=${slotProvider()}",
            )
        }
    }

    override fun onPlayerError(eventTime: AnalyticsListener.EventTime, error: PlaybackException) {
        val mem = MemoryTelemetry.formatMemorySummary(context, preBufferBytesProvider())
        AppLog.e(
            PLAYER_LOG_TAG,
            "PlayerError [${error.errorCodeName}/${error.errorCode}] pos=${eventTime.currentPlaybackPositionMs}ms " +
                "local=${isLocalProvider()} slot=${slotProvider()} [$mem]: ${error.message}",
            error,
        )
    }

    /** Logs a player UI interaction (seek, play/pause, quality, audio/subs, download, MPV, exit). */
    fun logUiAction(action: String, detail: String = "") {
        val suffix = if (detail.isBlank()) "" else " ($detail)"
        AppLog.i(PLAYER_LOG_TAG, "UI[$action]$suffix slot=${slotProvider()}")
    }

    /** Logs periodic playback health and memory snapshot. */
    fun logHeartbeat(posMs: Long, durMs: Long, isPlaying: Boolean, isBuffering: Boolean) {
        val mem = MemoryTelemetry.formatMemorySummary(context, preBufferBytesProvider())
        AppLog.i(
            PLAYER_LOG_TAG,
            "Heartbeat pos=${posMs}ms/${durMs}ms playing=$isPlaying buffering=$isBuffering " +
                "local=${isLocalProvider()} slot=${slotProvider()} [$mem]",
        )
    }
}

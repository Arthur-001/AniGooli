package com.anigooli.player

import androidx.lifecycle.Lifecycle

/** Playback action to execute in response to an Activity lifecycle transition. */
enum class LifecyclePlaybackAction {
    /** Leave playback state unchanged (e.g., entering PiP or multi-window on `ON_PAUSE`). */
    NONE,

    /** Pause playback while keeping the media loaded for a later resume. */
    PAUSE,

    /** Immediately pause and stop playback because the player is exiting. */
    STOP,
}

/**
 * Pure lifecycle playback rules ensuring video/audio never continues in the background
 * when no player window or Picture-in-Picture window is visible.
 */
object PlayerLifecyclePolicy {

    /**
     * Determines how ExoPlayer should react to [event].
     *
     * - On `ON_PAUSE`, playback stops immediately if the activity [isFinishing] (Back / exit),
     *   but continues otherwise so Picture-in-Picture and split-screen remain uninterrupted.
     * - On `ON_STOP`, the activity is no longer visible (neither fullscreen nor PiP), so playback
     *   always stops when [isFinishing] or pauses otherwise.
     * - On `ON_DESTROY`, playback always stops.
     */
    fun actionForEvent(
        event: Lifecycle.Event,
        isFinishing: Boolean,
    ): LifecyclePlaybackAction = when (event) {
        Lifecycle.Event.ON_PAUSE -> if (isFinishing) {
            LifecyclePlaybackAction.STOP
        } else {
            LifecyclePlaybackAction.NONE
        }
        Lifecycle.Event.ON_STOP -> if (isFinishing) {
            LifecyclePlaybackAction.STOP
        } else {
            LifecyclePlaybackAction.PAUSE
        }
        Lifecycle.Event.ON_DESTROY -> LifecyclePlaybackAction.STOP
        else -> LifecyclePlaybackAction.NONE
    }

    /**
     * Returns true only when the player is still visible (fullscreen, split-screen, or PiP)
     * and not in the process of finishing, so asynchronous source loads/failovers cannot
     * start background audio after the user has already exited.
     */
    fun canAutoStartPlayback(
        lifecycleState: Lifecycle.State,
        isFinishing: Boolean,
    ): Boolean = !isFinishing && lifecycleState.isAtLeast(Lifecycle.State.STARTED)

    /**
     * Returns true when leaving the activity via Home/Recents should request PiP mode.
     */
    fun shouldEnterPipOnUserLeave(
        isFinishing: Boolean,
        isInPipMode: Boolean,
        isPlaybackActive: Boolean,
    ): Boolean = !isFinishing && !isInPipMode && isPlaybackActive
}

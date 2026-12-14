package com.anigooli.player

import androidx.lifecycle.Lifecycle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerLifecyclePolicyTest {

    @Test
    fun `onPause stops playback immediately when activity is finishing`() {
        assertEquals(
            LifecyclePlaybackAction.STOP,
            PlayerLifecyclePolicy.actionForEvent(
                event = Lifecycle.Event.ON_PAUSE,
                isFinishing = true,
            ),
        )
    }

    @Test
    fun `onPause does not pause when not finishing so PiP and multi-window keep playing`() {
        assertEquals(
            LifecyclePlaybackAction.NONE,
            PlayerLifecyclePolicy.actionForEvent(
                event = Lifecycle.Event.ON_PAUSE,
                isFinishing = false,
            ),
        )
    }

    @Test
    fun `onStop pauses playback when backgrounded without PiP or PiP dismissed`() {
        assertEquals(
            LifecyclePlaybackAction.PAUSE,
            PlayerLifecyclePolicy.actionForEvent(
                event = Lifecycle.Event.ON_STOP,
                isFinishing = false,
            ),
        )
    }

    @Test
    fun `onStop stops playback when activity is finishing`() {
        assertEquals(
            LifecyclePlaybackAction.STOP,
            PlayerLifecyclePolicy.actionForEvent(
                event = Lifecycle.Event.ON_STOP,
                isFinishing = true,
            ),
        )
    }

    @Test
    fun `onDestroy always stops playback`() {
        assertEquals(
            LifecyclePlaybackAction.STOP,
            PlayerLifecyclePolicy.actionForEvent(
                event = Lifecycle.Event.ON_DESTROY,
                isFinishing = false,
            ),
        )
    }

    @Test
    fun `onResume and onStart do not pause or stop playback`() {
        assertEquals(
            LifecyclePlaybackAction.NONE,
            PlayerLifecyclePolicy.actionForEvent(
                event = Lifecycle.Event.ON_START,
                isFinishing = false,
            ),
        )
        assertEquals(
            LifecyclePlaybackAction.NONE,
            PlayerLifecyclePolicy.actionForEvent(
                event = Lifecycle.Event.ON_RESUME,
                isFinishing = false,
            ),
        )
    }

    @Test
    fun `canAutoStartPlayback allows started or resumed when not finishing`() {
        assertTrue(
            PlayerLifecyclePolicy.canAutoStartPlayback(
                lifecycleState = Lifecycle.State.RESUMED,
                isFinishing = false,
            ),
        )
        assertTrue(
            PlayerLifecyclePolicy.canAutoStartPlayback(
                lifecycleState = Lifecycle.State.STARTED,
                isFinishing = false,
            ),
        )
    }

    @Test
    fun `canAutoStartPlayback blocks playback when finishing or stopped`() {
        assertFalse(
            PlayerLifecyclePolicy.canAutoStartPlayback(
                lifecycleState = Lifecycle.State.RESUMED,
                isFinishing = true,
            ),
        )
        assertFalse(
            PlayerLifecyclePolicy.canAutoStartPlayback(
                lifecycleState = Lifecycle.State.STARTED,
                isFinishing = true,
            ),
        )
        assertFalse(
            PlayerLifecyclePolicy.canAutoStartPlayback(
                lifecycleState = Lifecycle.State.CREATED,
                isFinishing = false,
            ),
        )
        assertFalse(
            PlayerLifecyclePolicy.canAutoStartPlayback(
                lifecycleState = Lifecycle.State.DESTROYED,
                isFinishing = false,
            ),
        )
    }

    @Test
    fun `shouldEnterPipOnUserLeave only triggers when actively playing and not finishing`() {
        assertTrue(
            PlayerLifecyclePolicy.shouldEnterPipOnUserLeave(
                isFinishing = false,
                isInPipMode = false,
                isPlaybackActive = true,
            ),
        )
        assertFalse(
            PlayerLifecyclePolicy.shouldEnterPipOnUserLeave(
                isFinishing = true,
                isInPipMode = false,
                isPlaybackActive = true,
            ),
        )
        assertFalse(
            PlayerLifecyclePolicy.shouldEnterPipOnUserLeave(
                isFinishing = false,
                isInPipMode = true,
                isPlaybackActive = true,
            ),
        )
        assertFalse(
            PlayerLifecyclePolicy.shouldEnterPipOnUserLeave(
                isFinishing = false,
                isInPipMode = false,
                isPlaybackActive = false,
            ),
        )
    }
}

package io.github.ayuemin.voiceauthor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceCaptureFlowTest {
    private fun tap(mode: CaptureMode, id: String) =
        VoiceCaptureMachine.reduce(CaptureState.Paused, CaptureEvent.Tap(mode, id))

    @Test fun tapWhilePausedStartsThatMode() {
        val result = tap(CaptureMode.DICTATION, "d1")
        assertEquals(CaptureState.Active(CaptureMode.DICTATION, "d1"), result.state)
        assertEquals(listOf(CaptureEffect.StartSession(CaptureMode.DICTATION, "d1")), result.effects)
    }

    @Test fun finalInActiveSessionIsRoutedToItsMode() {
        val state = CaptureState.Active(CaptureMode.DICTATION, "d1")
        val result = VoiceCaptureMachine.reduce(state, CaptureEvent.Final("d1", "Текст"))
        assertEquals(state, result.state)
        assertEquals(listOf(CaptureEffect.AppendDictation("d1", "Текст")), result.effects)
    }

    @Test fun commandFinalIsApplied() {
        val state = CaptureState.Active(CaptureMode.COMMAND, "c1")
        val result = VoiceCaptureMachine.reduce(state, CaptureEvent.Final("c1", "замени слово"))
        assertEquals(listOf(CaptureEffect.ApplyCommand("c1", "замени слово")), result.effects)
    }

    @Test fun sameActiveButtonStopsWithoutStartingAnotherSession() {
        val result = VoiceCaptureMachine.reduce(
            CaptureState.Active(CaptureMode.COMMAND, "c1"),
            CaptureEvent.Tap(CaptureMode.COMMAND, "unused"),
        )
        assertEquals(CaptureState.Stopping(CaptureMode.COMMAND, "c1"), result.state)
        assertEquals(listOf(CaptureEffect.RequestStop("c1")), result.effects)
    }

    @Test fun switchingModeWaitsForStoppedBeforeStartingNext() {
        val stopping = VoiceCaptureMachine.reduce(
            CaptureState.Active(CaptureMode.DICTATION, "d1"),
            CaptureEvent.Tap(CaptureMode.COMMAND, "ignored"),
        )
        assertEquals(CaptureState.Stopping(CaptureMode.DICTATION, "d1", CaptureMode.COMMAND), stopping.state)
        assertEquals(listOf(CaptureEffect.RequestStop("d1")), stopping.effects)
        assertTrue(stopping.effects.none { it is CaptureEffect.StartSession })

        val stopped = VoiceCaptureMachine.reduce(stopping.state, CaptureEvent.EngineStopped("d1", "c1"))
        assertEquals(CaptureState.Active(CaptureMode.COMMAND, "c1"), stopped.state)
        assertEquals(listOf(CaptureEffect.StartSession(CaptureMode.COMMAND, "c1")), stopped.effects)
    }

    @Test fun staleFinalFromPreviousSessionNeverEntersNextMode() {
        val state = CaptureState.Active(CaptureMode.COMMAND, "c1")
        val stale = VoiceCaptureMachine.reduce(state, CaptureEvent.Final("d1", "старая диктовка"))
        assertEquals(state, stale.state)
        assertTrue(stale.effects.isEmpty())
    }

    @Test fun lateFinalArrivingAfterTheSwitchIsDropped() {
        val flow = VoiceCaptureFlow()
        val d1 = (flow.tap(CaptureMode.DICTATION).single() as CaptureEffect.StartSession).sessionId
        flow.tap(CaptureMode.COMMAND)
        val c1 = (flow.engineStopped(d1).single() as CaptureEffect.StartSession).sessionId
        assertTrue(flow.final(d1, "опоздавший хвост").isEmpty())
        assertEquals(CaptureState.Active(CaptureMode.COMMAND, c1), flow.state)
    }

    @Test fun finalIsStillDeliveredWhileStoppingToItsOwnSession() {
        val state = CaptureState.Stopping(CaptureMode.DICTATION, "d1", CaptureMode.COMMAND)
        val result = VoiceCaptureMachine.reduce(state, CaptureEvent.Final("d1", "хвост"))
        assertEquals(listOf(CaptureEffect.AppendDictation("d1", "хвост")), result.effects)
        assertEquals(state, result.state)
    }

    @Test fun finalOfQueuedModeBeforeItStartsIsDropped() {
        val state = CaptureState.Stopping(CaptureMode.DICTATION, "d1", CaptureMode.COMMAND)
        val result = VoiceCaptureMachine.reduce(state, CaptureEvent.Final("c1", "слишком рано"))
        assertEquals(state, result.state)
        assertTrue(result.effects.isEmpty())
    }

    @Test fun repeatTapDuringStoppingKeepsThePendingSwitch() {
        val stopping = CaptureState.Stopping(CaptureMode.DICTATION, "d1", CaptureMode.COMMAND)
        for (mode in CaptureMode.entries) {
            val result = VoiceCaptureMachine.reduce(stopping, CaptureEvent.Tap(mode, "x"))
            assertEquals(stopping, result.state)
            assertTrue(result.effects.isEmpty())
        }
        // And the queued mode still starts exactly once, on STOPPED.
        val stopped = VoiceCaptureMachine.reduce(stopping, CaptureEvent.EngineStopped("d1", "c2"))
        assertEquals(CaptureState.Active(CaptureMode.COMMAND, "c2"), stopped.state)
    }

    @Test fun tapOnTheOtherModeWhileStoppingQueuesItButStartsNothing() {
        val stopping = CaptureState.Stopping(CaptureMode.DICTATION, "d1")
        val queued = VoiceCaptureMachine.reduce(stopping, CaptureEvent.Tap(CaptureMode.COMMAND, "x"))
        assertEquals(CaptureState.Stopping(CaptureMode.DICTATION, "d1", CaptureMode.COMMAND), queued.state)
        assertTrue(queued.effects.isEmpty())

        // The same button that ended the session stays inert.
        val repeated = VoiceCaptureMachine.reduce(stopping, CaptureEvent.Tap(CaptureMode.DICTATION, "x"))
        assertEquals(stopping, repeated.state)
        assertTrue(repeated.effects.isEmpty())
    }

    @Test fun queuedSwitchSurvivesLaterFinalsAndStartsOnlyOnStopped() {
        val flow = VoiceCaptureFlow()
        val d1 = (flow.tap(CaptureMode.DICTATION).single() as CaptureEffect.StartSession).sessionId
        flow.tap(CaptureMode.COMMAND)
        assertEquals(listOf(CaptureEffect.AppendDictation(d1, "стабильный финал")), flow.final(d1, "стабильный финал"))
        assertEquals(CaptureState.Stopping(CaptureMode.DICTATION, d1, CaptureMode.COMMAND), flow.state)
    }

    @Test fun switchingBackAfterACompletedSwitchIsAllowed() {
        val flow = VoiceCaptureFlow()
        val d1 = (flow.tap(CaptureMode.DICTATION).single() as CaptureEffect.StartSession).sessionId
        flow.tap(CaptureMode.COMMAND)
        val c1 = (flow.engineStopped(d1).single() as CaptureEffect.StartSession).sessionId
        flow.tap(CaptureMode.DICTATION)
        val d2 = (flow.engineStopped(c1).single() as CaptureEffect.StartSession).sessionId
        assertTrue(d2 != d1 && d2 != c1)
    }

    @Test fun emptyCommandIsRejectedAndSessionStaysUsable() {
        val state = CaptureState.Active(CaptureMode.COMMAND, "c1")
        val result = VoiceCaptureMachine.reduce(state, CaptureEvent.Final("c1", "   "))
        assertEquals(state, result.state)
        assertEquals(
            listOf(CaptureEffect.RejectCommand("c1", CommandRejection.EMPTY)),
            result.effects,
        )
    }

    @Test fun blankDictationFinalIsDroppedWithoutRejection() {
        val state = CaptureState.Active(CaptureMode.DICTATION, "d1")
        val result = VoiceCaptureMachine.reduce(state, CaptureEvent.Final("d1", ""))
        assertEquals(state, result.state)
        assertTrue(result.effects.isEmpty())
    }

    @Test fun lifecycleInterruptionCancelsQueuedSwitch() {
        val stopping = CaptureState.Stopping(CaptureMode.DICTATION, "d1", CaptureMode.COMMAND)
        val interrupted = VoiceCaptureMachine.reduce(stopping, CaptureEvent.LifecycleInterrupted)
        assertEquals(CaptureState.Stopping(CaptureMode.DICTATION, "d1"), interrupted.state)
        assertTrue(interrupted.effects.isEmpty())

        val stopped = VoiceCaptureMachine.reduce(interrupted.state, CaptureEvent.EngineStopped("d1", "c1"))
        assertEquals(CaptureState.Paused, stopped.state)
        assertTrue(stopped.effects.isEmpty())
    }

    @Test fun lifecycleInterruptionStopsAnActiveSession() {
        val state = CaptureState.Active(CaptureMode.COMMAND, "c1")
        val result = VoiceCaptureMachine.reduce(state, CaptureEvent.LifecycleInterrupted)
        assertEquals(CaptureState.Stopping(CaptureMode.COMMAND, "c1"), result.state)
        assertEquals(listOf(CaptureEffect.RequestStop("c1")), result.effects)
    }

    @Test fun lifecycleInterruptionWhilePausedIsNoOp() {
        val result = VoiceCaptureMachine.reduce(CaptureState.Paused, CaptureEvent.LifecycleInterrupted)
        assertEquals(CaptureTransition(CaptureState.Paused), result)
    }

    @Test fun spontaneousEngineStopEndsActiveSession() {
        val result = VoiceCaptureMachine.reduce(
            CaptureState.Active(CaptureMode.DICTATION, "d1"),
            CaptureEvent.EngineStopped("d1", "unused"),
        )
        assertEquals(CaptureState.Paused, result.state)
        assertTrue(result.effects.isEmpty())
    }

    @Test fun stoppedForUnknownSessionIsIgnored() {
        val state = CaptureState.Stopping(CaptureMode.DICTATION, "d1", CaptureMode.COMMAND)
        val result = VoiceCaptureMachine.reduce(state, CaptureEvent.EngineStopped("old", "c1"))
        assertEquals(state, result.state)
        assertTrue(result.effects.isEmpty())
    }

    @Test fun facadeTracksModeAndGeneratesDistinctSessionIds() {
        val flow = VoiceCaptureFlow()
        assertNull(flow.activeMode)

        val started = flow.tap(CaptureMode.DICTATION)
        val first = (started.single() as CaptureEffect.StartSession).sessionId
        assertEquals(CaptureMode.DICTATION, flow.activeMode)

        val switching = flow.tap(CaptureMode.COMMAND)
        assertEquals(listOf(CaptureEffect.RequestStop(first)), switching)

        val next = flow.engineStopped(first).single() as CaptureEffect.StartSession
        assertEquals(CaptureMode.COMMAND, next.mode)
        assertTrue(next.sessionId != first)
        assertEquals(CaptureMode.COMMAND, flow.activeMode)

        val second = next.sessionId
        flow.final(second, "стоп")
        assertEquals(CaptureMode.COMMAND, flow.activeMode)
        flow.tap(CaptureMode.COMMAND)
        flow.engineStopped(second)
        assertEquals(CaptureState.Paused, flow.state)
        assertNull(flow.activeMode)
    }
}

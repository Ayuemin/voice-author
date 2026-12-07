package io.github.ayuemin.voiceauthor

import java.util.concurrent.atomic.AtomicLong

/**
 * Capture modes are mutually exclusive. At most one session exists at any moment: either article
 * dictation or a spoken edit command, and otherwise the flow is paused.
 */
enum class CaptureMode { DICTATION, COMMAND }

sealed interface CaptureState {
    data object Paused : CaptureState
    data class Active(val mode: CaptureMode, val sessionId: String) : CaptureState

    /** The engine was asked to stop; [queued] is the mode to start after STOPPED, if any. */
    data class Stopping(
        val mode: CaptureMode,
        val sessionId: String,
        val queued: CaptureMode? = null,
    ) : CaptureState
}

enum class CommandRejection { EMPTY }

/** Integration effects. The model itself does not start engines, touch audio or use the network. */
sealed interface CaptureEffect {
    data class StartSession(val mode: CaptureMode, val sessionId: String) : CaptureEffect
    data class RequestStop(val sessionId: String) : CaptureEffect
    data class AppendDictation(val sessionId: String, val text: String) : CaptureEffect
    data class ApplyCommand(val sessionId: String, val text: String) : CaptureEffect
    data class RejectCommand(val sessionId: String, val reason: CommandRejection) : CaptureEffect
}

/**
 * Inputs supplied by the integrator. Session ids are generated outside the reducer so that a stale
 * final can be recognised by id alone; ids must be unique for the lifetime of the flow.
 */
sealed interface CaptureEvent {
    /** [newSessionId] is consumed only when the tap starts a session from [CaptureState.Paused]. */
    data class Tap(val mode: CaptureMode, val newSessionId: String) : CaptureEvent
    data class Final(val sessionId: String, val text: String) : CaptureEvent
    data class EngineStopped(val sessionId: String, val nextSessionId: String) : CaptureEvent
    data object LifecycleInterrupted : CaptureEvent
}

data class CaptureTransition(
    val state: CaptureState,
    val effects: List<CaptureEffect> = emptyList(),
)

/**
 * Pure, deterministic capture-mode reducer.
 *
 * Rules:
 * - a tap while paused starts that mode;
 * - a tap on the active mode asks the engine to stop and queues nothing;
 * - a tap on the other mode asks the engine to stop and queues that mode;
 * - while stopping, a pending switch cannot be replaced and the ended mode's button is inert;
 * - finals are routed to the mode whose session id they carry, even while stopping;
 * - the next session starts only after STOPPED for the current session;
 * - finals with any other session id are dropped, so stale text never enters the next mode;
 * - a blank command is rejected instead of being applied, a blank dictation final is dropped;
 * - lifecycle interruption stops an active session and cancels a queued switch.
 */
object VoiceCaptureMachine {
    fun initial(): CaptureState = CaptureState.Paused

    fun reduce(state: CaptureState, event: CaptureEvent): CaptureTransition = when (event) {
        is CaptureEvent.Tap -> onTap(state, event)
        is CaptureEvent.Final -> onFinal(state, event)
        is CaptureEvent.EngineStopped -> onStopped(state, event)
        CaptureEvent.LifecycleInterrupted -> onInterrupted(state)
    }

    private fun onTap(state: CaptureState, event: CaptureEvent.Tap): CaptureTransition = when (state) {
        CaptureState.Paused -> start(event.mode, event.newSessionId)

        is CaptureState.Active -> {
            val queued = event.mode.takeIf { it != state.mode }
            CaptureTransition(
                CaptureState.Stopping(state.mode, state.sessionId, queued),
                listOf(CaptureEffect.RequestStop(state.sessionId)),
            )
        }

        // Stopping: the active button already ended the session, so repeating it changes nothing.
        // A pending switch cannot be replaced either. The one useful input is tapping the other
        // mode while nothing is queued yet; it is queued and still starts only after STOPPED.
        is CaptureState.Stopping -> when {
            state.queued != null -> CaptureTransition(state)
            event.mode == state.mode -> CaptureTransition(state)
            else -> CaptureTransition(state.copy(queued = event.mode))
        }
    }

    private fun onFinal(state: CaptureState, event: CaptureEvent.Final): CaptureTransition {
        // Finals are attributed to the session that produced them, never to "whatever is active".
        val (mode, currentId) = when (state) {
            CaptureState.Paused -> return CaptureTransition(state)
            is CaptureState.Active -> state.mode to state.sessionId
            is CaptureState.Stopping -> state.mode to state.sessionId
        }
        if (event.sessionId != currentId) return CaptureTransition(state)
        if (event.text.isBlank()) {
            val rejection = if (mode == CaptureMode.COMMAND) {
                listOf(CaptureEffect.RejectCommand(currentId, CommandRejection.EMPTY))
            } else {
                emptyList()
            }
            return CaptureTransition(state, rejection)
        }
        val effect = when (mode) {
            CaptureMode.DICTATION -> CaptureEffect.AppendDictation(currentId, event.text)
            CaptureMode.COMMAND -> CaptureEffect.ApplyCommand(currentId, event.text)
        }
        return CaptureTransition(state, listOf(effect))
    }

    private fun onStopped(state: CaptureState, event: CaptureEvent.EngineStopped): CaptureTransition = when (state) {
        CaptureState.Paused -> CaptureTransition(state)

        // A spontaneous engine stop is still an end of the session; nothing is queued.
        is CaptureState.Active -> if (event.sessionId == state.sessionId) {
            CaptureTransition(CaptureState.Paused)
        } else {
            CaptureTransition(state)
        }

        is CaptureState.Stopping -> when {
            event.sessionId != state.sessionId -> CaptureTransition(state)
            state.queued == null -> CaptureTransition(CaptureState.Paused)
            else -> start(state.queued, event.nextSessionId)
        }
    }

    private fun onInterrupted(state: CaptureState): CaptureTransition = when (state) {
        CaptureState.Paused -> CaptureTransition(state)
        is CaptureState.Active -> CaptureTransition(
            CaptureState.Stopping(state.mode, state.sessionId),
            listOf(CaptureEffect.RequestStop(state.sessionId)),
        )
        is CaptureState.Stopping -> if (state.queued == null) {
            CaptureTransition(state)
        } else {
            CaptureTransition(state.copy(queued = null))
        }
    }

    private fun start(mode: CaptureMode, sessionId: String): CaptureTransition {
        check(sessionId.isNotBlank()) { "A new session needs a non-blank id" }
        return CaptureTransition(
            CaptureState.Active(mode, sessionId),
            listOf(CaptureEffect.StartSession(mode, sessionId)),
        )
    }
}

/**
 * Thin stateful facade for the editor/main thread. It only generates session ids and applies
 * [VoiceCaptureMachine]; audio, speech recognition and persistence stay with the caller.
 */
class VoiceCaptureFlow(
    private val nextSessionId: () -> String = generatedSessionIds(),
) {
    var state: CaptureState = VoiceCaptureMachine.initial()
        private set

    /** Mode of the current or stopping session, null while paused. */
    val activeMode: CaptureMode?
        get() = when (val current = state) {
            CaptureState.Paused -> null
            is CaptureState.Active -> current.mode
            is CaptureState.Stopping -> current.mode
        }

    fun tap(mode: CaptureMode): List<CaptureEffect> =
        dispatch(CaptureEvent.Tap(mode, nextSessionId()))

    fun final(sessionId: String, text: String): List<CaptureEffect> =
        dispatch(CaptureEvent.Final(sessionId, text))

    fun engineStopped(sessionId: String): List<CaptureEffect> =
        dispatch(CaptureEvent.EngineStopped(sessionId, nextSessionId()))

    fun lifecycleInterrupted(): List<CaptureEffect> =
        dispatch(CaptureEvent.LifecycleInterrupted)

    private fun dispatch(event: CaptureEvent): List<CaptureEffect> {
        val transition = VoiceCaptureMachine.reduce(state, event)
        state = transition.state
        return transition.effects
    }
}

private fun generatedSessionIds(): () -> String {
    val next = AtomicLong()
    return { "capture-${next.incrementAndGet()}" }
}

package io.github.ayuemin.voiceauthor

/**
 * Privacy-safe speech telemetry events.
 *
 * Rules: no transcript text, no audio, no paths, no provider URLs, no Throwable messages,
 * no microphone levels. Only a closed enum, a [SpeechDiagnostic.Phase] and bounded numbers.
 */
data class SpeechDiagnostic(
    val engine: Engine,
    val phase: Phase,
    /** Milliseconds for LOADED/SEGMENT_PROCESSED/SESSION_FINISHED, otherwise null. */
    val durationMs: Long? = null,
    /** Android STT / AudioRecord style error code when one exists; never a message. */
    val errorCode: Int? = null,
    /** Number of decoded segments covered by an aggregate event. */
    val count: Int? = null
) {
    enum class Engine { VOSK, GIGAAM, ANDROID_ON_DEVICE, ANDROID_SYSTEM }

    enum class Phase {
        /** start() passed its preflight checks and the session was created. */
        STARTED,
        /** Model/recognizer loaded locally, or Android STT became ready. */
        LOADED,
        /** Microphone opened and capture began. */
        RECORDING,
        /** A finalized segment was decoded (durationMs may be average per segment). */
        SEGMENT_PROCESSED,
        /** Session ended normally. */
        STOPPED,
        /** Microphone permission missing or revoked. */
        ERROR_MICROPHONE_PERMISSION,
        /** Microphone could not be opened or capture/write failed mid-session. */
        ERROR_MICROPHONE,
        /** Recorder bytes were lost on return from the microphone. */
        ERROR_MICROPHONE_INTERRUPTED,
        /** Model or session ran out of memory. */
        ERROR_OUT_OF_MEMORY,
        /** Native library failed to load or link on this ABI. */
        ERROR_NATIVE_LOAD,
        /** Local decoder threw. */
        ERROR_DECODER,
        /** Local decoder is slower than real time and the audio queue overflowed. */
        ERROR_QUEUE_OVERFLOW,
        /** Android STT reported an error code. */
        ERROR_SYSTEM_STT,
        /** Android STT engine could not start. */
        ERROR_SYSTEM_START,
        /** Audio focus was not granted. */
        ERROR_AUDIO_FOCUS,
        /** Kept-audio WAV could not be created or finalized. */
        ERROR_AUDIO_STORAGE
    }
}

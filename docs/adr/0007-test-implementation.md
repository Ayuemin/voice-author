# ADR-0007 — Test APK implementation trade-offs

Accepted as reversible implementation choices within the autonomous task, not a waiver of SPEC/ADDENDUM.

## Durable document

Use canonical immutable-valued segments with stable IDs, source text, origin, revision, processing state and audio reference. Manual edits split segments using the actual changed range; speech appends at the document end, independent of selection. Correction is snapshot-bound; a changed target conflicts, an appended tail does not. Explicit selection is isolated before a separately consented request.

For this test build, Android AtomicFile + versioned JSON snapshots replaces the proposed Room layer. Complete current document/history/notes are committed atomically; serialized strings cross the I/O boundary, not live mutable state. Autosave is debounced 350 ms for manual input and immediate for final speech, independent of animation. A failed write never displays “Saved”. Actual crash-loss window and storage/performance on long phone sessions remain unmeasured. Restore creates a new snapshot, never deletes the newer one. Undo/redo is session-local; incoming speech clears its manual undo stack to avoid deleting newly recognized speech. Trash preserves files but its restore UI is not yet implemented.

## Speech

Vosk Android 0.3.75 with JNA 5.18.1 is available from Maven, both 64-bit native libraries have 16 KiB ELF LOAD alignment. Two local profiles share one verified small-Russian model; no model is a predetermined accuracy winner. Other runtime families are not presented as working. Native capture has its own worker and a bounded queue to a separate decoder; overflow is an explicit stop/error rather than silent loss. Captured samples never wait on UI, persistence, correction or drawing. App-owned WAV retention is opt-in with segment-level ranges; no false character precision.

Android default/selected service and on-device are separate adapters. The default service may use network and owns its mic; no app-owned source WAV is promised. Sessions are utterance-sized; no ten-minute continuity claim or silent restart/fallback. On-device availability/language handling needs physical-device acceptance. No proprietary STT/cloud transcription is wired in this build.

## Editor and presentation

Native Compose BasicTextField is the only editable Markdown source; Markwon TextView is a read-only derived view, with no WebView/JavaScript or image-loader plugin. Text layout of the canonical source supplies the next grapheme's bounds, transparent styling masks queued committed append characters without modifying IME state. A frame-clock contact reveals that grapheme; whitespace advances without strike. The matte rail/carriage/three-leaf ornament are original, not a copied reference asset. OS serif/sans/mono fonts avoid redistributing an unverified font binary.

Known prototype limitations, not silent waivers: IME composing remains immediately visible and is not replayed on commit; old-range edits and large pastes use fast rendering. The full committed phrase is laid out while masked, so a backlog can reserve invisible line space. Contact geometry does not prove ink-outline accuracy for ligatures or a physical 60fps device. Carriage travel/return and visual timing require the supplied frame/video evidence plus phone acceptance; no subjective acceptance is inferred from compilation.

## Correction

HTTPS OpenAI-compatible chat completions only, explicit action, no automatic/paid retries. User endpoint/model/key/prompt/timeout are configurable. Key uses AndroidKeyStore AES-GCM, outside document history/export; app backup is disabled. Read-only context is bounded. Strict allowlisted JSON fields, request/target binding, response limits, numeric/link/Markdown/dictionary and lexical checks fail closed. Lexical changes become separately accepted revision-bound notes; cosmetic changes have a pre/post snapshot and a programmatic diff. This does not mathematically prove semantic equivalence of punctuation changes. `/models` connectivity check is a separate explicit no-text GET.

## Distribution and acceptance

Standard public GitHub-hosted runners only, no local Android toolchain. Debug/test signing is automatically generated in the disposable runner, not a new personal commit-signing identity or a key committed to Git. Future test builds may have a different certificate; export before uninstall/replacement. A stable upgrade-signing policy is deferred, never imply cross-run updates preserve app data.

A test APK meeting the task's delivery minimum is not the full v1 Definition of Done. Ten-minute real Russian speech, WER/CER, resource/thermal measurements, physical Android 16/ARM installation, TalkBack/font-scale/keyboard variations, calls/permission-revocation and subjective visual acceptance remain explicit phone checks.

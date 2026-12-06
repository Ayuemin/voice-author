# ADR-0009 — Local safe diagnostics journal

Accepted 2026-12-06. Scope: the correction pipeline, endpoint checks, dictation, model management and storage failures.

## Problem

A failed "Обработать" showed only a vague network message, and there was no way for a user to tell a 401 from a timeout or a broken response without sending the draft somewhere.

## Decision

- Journal entries are written through `DiagnosticsStore.record(stage, code, httpStatus, elapsedMs)` or `record(SpeechDiagnostic)`. The write path has **no free-text parameter**, so keys, headers, URLs and query strings, prompts, draft text, model replies, raw exception messages and personal data cannot enter the journal by construction — not by filtering afterwards.
- `DiagnosticStage` and `DiagnosticCode` are closed enums; `CorrectionClient` reports stage transitions (`endpoint_check`, `request_build`, `transport_start`, `http_response`, `response_parse`, `schema_check`); the ViewModel records the actual `apply` outcome. Diagnostics include phase failures with the HTTP status, and `DiagnosticCode` failures via `DiagnosticsClassifier`, which switches on exception **type** only.
- HTTP status is accepted only in `100..599`; durations and STT numeric codes are bounded. Speech events use enumerated engines and phases, with aggregate timing, not per-sample or per-partial records.
- Storage is a bounded local `AtomicFile` (`filesDir/diagnostics.log`): at most 120 entries and 16 KiB, oldest evicted first. Writes are serialized off the UI and capture threads. Diagnostics failures are swallowed and never affect the feature being observed.
- No automatic transmission. The only exits are explicit user actions in the «Диагностика» panel (⋮ or Настройки): Очистить, Скопировать в буфер обмена, Выгрузить в файл via SAF `CreateDocument`. Export uses a ViewModel-held snapshot so an Activity recreation cannot write an empty file.
- Parsing on load is strict: any line that does not match the fixed schema is dropped, so hand-edited or corrupted files cannot smuggle text into the panel.

## Consequence

The journal answers "which stage failed and with which HTTP status/timeout class" without becoming a second copy of the user's text. It is not crash reporting and not telemetry; it stays on the device until the user clears or exports it.

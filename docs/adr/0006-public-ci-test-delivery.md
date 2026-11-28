# ADR-0006 — Public CI and autonomous test delivery

Accepted 2026-11-28, owner decision on t_af5b0eec. Supersedes PRIVATE and private billing gates in SPEC, research, ADR-0001…0005. Repository visibility was read back PUBLIC. Standard ubuntu-latest GitHub-hosted runners only, no larger/self-hosted runners, no paid APIs. Timeout 30 minutes, concurrency cancellation, artifacts 3 days, no build caches. Android builds/tests only in CI, no local SDK/JDK/NDK/emulator.

A/B/C/D/E are internal checkpoints, not approval pauses. Test APK is not v1 acceptance. Physical Android 16, IME, ten-minute recognition, power/heat and subjective animation acceptance remain explicitly unverified without a phone.

Conservative first build matrix: AGP 8.10.1, Gradle 8.11.1, Kotlin/Compose compiler 2.1.21, Compose BOM 2025.05.01, JDK17, compile/target36, min26. This is an intentional reversible alternative to the newer unproven matrix in research. Native runtime candidate Vosk Android 0.3.75 (Maven metadata verified), streaming model directories, Android service adapter separately. No predetermined quality winner; catalogue descriptions must distinguish compatibility from measured accuracy. Two compatible RU packages will be checked where possible. No arbitrary ONNX/GGUF promise.

Durable canonical segments and atomic snapshots are independent of presentation. Native IME buffer must not be delayed; animation presentation masks only committed append text, not composing/selection/replacement. Fail closed on correction lexical changes; explicit review for those. No audio upload from correction. No hidden network fallback.

Contract: real recognizer + editable Markdown + glyph-layout animation + durable local documents + explicitly configured correction; exact SHA CI tests/lint/APK, manifest/ABI/alignment/hash and download read-back. No publication of private reference media, credentials, real dictation or personal data. Public test prerelease is permitted by the owner; no public project licence is inferred.

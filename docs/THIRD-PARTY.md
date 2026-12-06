# Third-party inventory

Pinned runtime coordinates are in `app/build.gradle.kts`. Original licence texts/notice inventory are bundled at `app/src/main/assets/licenses/`; no licence is assigned here to the application's own source.

| Component | Pinned version | Licence / source |
|---|---|---|
| AGP / Kotlin compiler | 8.10.1 / 2.1.21 | Apache-2.0; Google Maven / Maven Central |
| Compose | BOM 2025.05.01 | Apache-2.0; AndroidX |
| Activity / Lifecycle | 1.10.1 / 2.9.0 | Apache-2.0; AndroidX |
| Coroutines | 1.10.2 | Apache-2.0; JetBrains |
| OkHttp / Okio | 4.12.0 / transitive pinned POM | Apache-2.0; Square |
| Vosk Android | 0.3.75 | Apache-2.0; https://github.com/alphacep/vosk-api |
| sherpa-onnx / ONNX Runtime | 2.0.3 static-link Android AAR | Apache-2.0 / MIT; https://github.com/k2-fsa/sherpa-onnx and https://github.com/microsoft/onnxruntime |
| Apache Commons Compress | 1.28.0 | Apache-2.0; Maven Central |
| GigaAM v3 transducer model | Sherpa export 2025-12-16 | MIT (GigaChat Team); downloaded separately, not bundled in the main APK |
| JNA | 5.18.1 AAR | Apache-2.0 option of dual licensing; https://github.com/java-native-access/jna |
| Markwon | 4.6.2 | Apache-2.0; https://github.com/noties/Markwon |
| commonmark-java | 0.15.2 | BSD-2-Clause; https://github.com/commonmark/commonmark-java |
| OpenBLAS (upstream native linkage precaution) | upstream Vosk binary | BSD-3-Clause; https://github.com/OpenMathLib/OpenBLAS |

Downloaded runtime AARs inspected before integration:

- Vosk: 13,472,638 bytes; SHA-256 `ab2f8b91ac8051561aa325546b35fed9a68b36b8121bac5c6fb927525c4adfad` (also matches Central SHA-256 sidecar).
- JNA: 522,677 bytes; SHA-256 `7f053e3ec99e14dd71259c82c1c8a02738d64a13c31226b2acc170f3060951e0`; upstream Vosk POM selects this JNA version.
- Both arm64-v8a and x86_64 ELF PT_LOAD alignments ≥16,384; final APK additionally passes the CI APK-level verifier/zipalign only when its run is green. The exact final report supersedes preliminary standalone-AAR inspection.

The native Vosk AAR is an upstream binary, not a rebuilt or exhaustively audited transitive native dependency tree. No proprietary service SDK, analytics SDK, private reference graphics/video or real dictation is bundled. System fonts come from the OS. Test-only dependencies do not ship in the main APK. Model licence and runtime licence are separate; see MODEL-PACKAGES.md.

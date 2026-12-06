# Third-party notices bundled with the test APK

This directory contains licence texts for bundled libraries, not a licence grant for Voice Author's own code.

- AndroidX / Compose / Lifecycle / Activity (Android Open Source Project): Apache-2.0.
- Kotlin and kotlinx.coroutines (JetBrains): Apache-2.0.
- OkHttp / Okio (Square): Apache-2.0.
- Vosk Android 0.3.75 (Alpha Cephei; includes Kaldi/OpenFST code): Apache-2.0. Kaldi and OpenFST retain their respective upstream copyrights.
- sherpa-onnx 2.0.3 (k2-fsa): Apache-2.0; statically linked ONNX Runtime (Microsoft): MIT, see ONNX-Runtime.txt.
- Apache Commons Compress 1.28.0 (Apache Software Foundation): Apache-2.0.
- GigaAM v3 model (GigaChat Team): MIT, see GigaAM.txt. Model weights are downloaded separately.
- JNA 5.18.1 (JNA contributors): dual Apache-2.0 or LGPL-2.1-or-later; this distribution uses the Apache-2.0 option. The dual-licensing notice is retained.
- Markwon 4.6.2 (Dimitry Ivanov): Apache-2.0.
- commonmark-java 0.15.2 (Atlassian and contributors): BSD-2-Clause.
- OpenBLAS code that may be statically linked by the upstream Vosk binary: BSD-3-Clause. Its notice is retained as a precaution; the native binary's transitive build is not rebuilt here.

Vosk RU 0.22 is not bundled in the main APK. A user-triggered pinned download uses the model's Apache-2.0 catalogue entry. Its archive SHA-256 is documented in docs/MODEL-PACKAGES.md. System Android fonts are supplied by the OS, not redistributed here. The ornament and interface drawing are original; private reference media are not bundled.

Runtime dependencies are pinned in app/build.gradle.kts. Test-only JUnit, Robolectric, AndroidX Test and MockWebServer do not ship in the main APK. Sources: Maven POMs and upstream repositories listed in docs/THIRD-PARTY.md.

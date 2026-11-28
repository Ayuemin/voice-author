# Model packages in test v0.1

The APK contains a trusted **Vosk Android 0.3.75** adapter and Android system/on-device service adapters. It does not execute code from model packages or promise arbitrary ONNX/GGUF support. The two local profiles differ in partial-update cadence (250 / 750 ms) and native word alignment configuration; they share the selected acoustic model. They are not two independent models or a measured accuracy ranking.

## Catalogue model

- Vosk small Russian 0.22, mono PCM signed 16-bit little-endian, 16 kHz.
- URL: https://alphacephei.com/vosk/models/vosk-model-small-ru-0.22.zip
- Actual downloaded archive: **46,236,750 bytes**.
- Actual SHA-256: `961d5ff98a17f4aa6de69864d0aa71fa5bac682301d2b5d17a3f24c5c99a46d4`.
- Extracted file bytes: 91,289,240. The UI requests at least 180 MiB free for staging.
- Apache-2.0 per https://alphacephei.com/vosk/models ; the archive itself has no licence file. Runtime licence is separate.
- Compatibility is checked by structure, per-file size/hash and a native load probe. Russian synthetic PCM inference is a separate CI test. Real speech accuracy, heat and RAM on a physical phone are not established by either.

No second acoustic model is labelled verified. Old RU 0.4 has an unverified licence and 8 kHz frontend; RU 0.42 is a ~1.94 GB server model. Neither is silently offered as a mobile-quality substitute. Whisper, GigaAM and sherpa are research candidates, not implemented adapters in this test build.

## Imported data-only package, schema 1

ZIP root: `manifest.json` and `model/` containing a complete compatible Vosk Kaldi model directory. Manifest fields:

```json
{
  "schemaVersion": 1,
  "modelId": "custom-ru-model",
  "adapterId": "vosk",
  "architecture": "vosk-kaldi",
  "runtimeVersion": "0.3.75",
  "version": "1",
  "displayName": "Custom Russian model",
  "language": "ru-RU",
  "sampleRate": 16000,
  "license": "Apache-2.0",
  "files": [
    {"path": "am/final.mdl", "size": 123, "sha256": "REPLACE_WITH_ACTUAL_64_HEX_DIGEST"}
  ]
}
```

The illustrated `files` entry is **not a usable manifest**: include every actual file and its real size/hash, not example values. Required: `am/final.mdl`, `conf/model.conf`, `conf/mfcc.conf`, and either the supported HCLr/Gr or HCLG/words decoder graph set. Relative paths only. File set must match exactly. No executable extensions, symlink restoration, external absolute config paths or pipe commands. Import/URL archives are limited to 128 MiB, extracted data to 256 MiB, entries to 128. These bounds intentionally exclude server-sized models.

SHA supplied with a user package detects corruption, not authenticity. Use trusted model publishers: native parsers are not a security sandbox. A new compatible data package does not need a new APK; a different architecture/runtime requires an APK update. Downloads use explicit HTTPS and do not follow redirects or attach API credentials.

## Selection, update, removal

A successful install does **not** silently change the active profile/model. Choose both explicitly. Switching is blocked while a session is active. To remove the active model, choose another or explicitly clear the choice first; there is no hidden fallback. Models live separately from documents/history/audio. System models are managed by Android, not physically deleted by this app.

No cloud STT adapter is implemented in this test. A normal system service can still use a network; its use is separately warned before each session. Correction consent never authorizes sound upload. The local Vosk adapter has no HTTP path.

# Дополнение исследования: открытый STT-менеджер

Дата: 2026-11-28. Статус: исследование и **Proposed** архитектура, без реализации. Обязательный источник — [ADDENDUM-01.md](ADDENDUM-01.md), дополняющий неизменённое [ТЗ](SPEC.md). Никакая модель, включая GigaAM, Whisper и T-one, не назначается приоритетной. Таблицы — совместимость по первоисточникам, не каталог уже испытанных в нашем APK моделей.

## 1. Движок, модель, профиль — разные сущности

**Предложение:**
- `AdapterDescriptor(id, apiVersion, runtimeVersion, supportedArchitectures, configSchemaVersion, capabilities)` — встроенный в APK доверенный код. Native runtime и JNI соответствуют одной закреплённой версии. Скачанный пакет не добавляет executable adapter.
- `ModelPackage(id, packageVersion, manifestSchemaVersion, adapterId, architectureId, runtimeConstraints, files, license, provenance, capabilities, resourceHints)` — только декларативные данные и веса/токенизаторы поддерживаемой архитектуры.
- `ModelInstallation(id, packageId, version, state, privatePaths, verifiedAt, measuredDiskBytes, contentHashes)` — локальная установка. Состояния: discovered/downloading/importing/verifying/ready/incompatible/error/removing. Отдельно OS-managed и remote resource: их нельзя выдавать за локальные файлы приложения.
- `SttProfile(id, name, adapterId, installationId?, serviceComponent?, endpoint?, remoteModel?, language, audioConfig, decodingConfig, networkMode, credentialRef?, revision)` — пользовательские настройки и выбор, секрет не часть export/manifest. Два профиля могут использовать одни веса; новая версия установки не меняет профиль незаметно.
- `SttSession(id, documentId, profileId, profileRevision, packageVersion?, adapterVersion, mode, startedAt, state)` — зафиксированный на весь сеанс выбор. SourceSegment хранит sessionId и provenance. Переключение только после stop/flush/commit; ошибка финализации не переключает engine и не уничтожает текст.

Capabilities типизированы: `offline`, `networkAudio`, `partial`, `streamingKind` (stateful/windowed/endpointBatch/serviceDependent), `timestamps` (none/segment/word), `inputOwnership` (appPcm/serviceMic/optionalExternalPcm), `supportsPause`, `vocabularyBias`, `languageDiscovery`, `modelDownload`, `modelDelete`. Возможности не равны маркетинговому имени engine: на конкретном профиле intersect(adapter, package, service support). Unknown показывается как Unknown, а не true.

Интерфейс: discover/checkSupport, prepare, start, pause/resume, stop/flush, cancel/release; события sessionId+sequence+Partial/Final/Error с utteranceId и audio range/precision при наличии. Если сервис не умеет pause/resume напрямую — честный stop/finalize + новый utterance в том же документе, с проверкой разрыва, не fake «бесшовно». Это архитектура для разработки после A, не код API.

## 2. Равноправное сравнение локальных семейств

Whisper/whisper.cpp, Vosk, sherpa/T-one/Zipformer рассмотрены в [research §3](research.md). Их порядок в таблице не приоритет. Основные различия: Whisper GGML `.bin` требует whisper.cpp, Vosk — комплект model directory, sherpa — конкретные поддержанные ONNX graph signatures и tokens. **ONNX — контейнер, не достаточный контракт совместимости; GGUF не означает Whisper-модель.** Android JNI, tokenizer и pre/postprocessing должны соответствовать architectureId. Нельзя обещать импорт любого ONNX/GGUF.

### GigaAM — актуальное состояние, не заранее выбранный победитель

Официальный `salute-developers/GigaAM` существует, не archived, MIT; проверенный HEAD `e9bbf2e773eedd217c6f0d3b89b9728c41332b7d` от 27.11.2026. README перечисляет v1/v2/v3 и более новую multilingual line (220M/600M, charwise CTC); не корректно назвать GigaAM-v2 единственной актуальной версией. Изучены LICENSE, model.py, onnx_utils.py, __init__.py, streaming.py и tests/test_streaming.py. Tests прочитаны, не запускались.[52]

| Вариант GigaAM | Формат / streaming | Ресурсы / качество / Android |
|---|---|---|
| v3 CTC/RNNT, E2E | Официальный Python/PyTorch runtime, ONNX export. E2E включает пунктуацию и нормализацию; обычный transcribe и longform не равны streaming.[52][53] | Нет нашего Android benchmark. Python package и `trust_remote_code=True` не импортируются на телефон; нужна встроенная доверенная реализация |
| istupakov v3 ONNX | Пакет для **onnx-asr**, не автоматически sherpa-compatible. SHA `322c3b29492673eb7d0b434bfa9dfb8653e34d02`; CTC int8 224721181 байт, fp32 885264128; config/vocab и decoder graph обязательны.[54][56] | MIT card/LICENSE. Качество, PSS, latency/thermal на TECNO не проверены; native Android adapter потребует точного frontend/decoder |
| Alexxerm v3 E2E RNNT sherpa conversion | SHA `c0acd38c8aeb2bdc04da221bd661ffcdb9645f7d`, encoder.int8 + decoder + joiner + tokens. Model card использует **OfflineRecognizer**, feature_dim64 и nemo_transducer; описывает преобразование IO signature, metadata и порядка входов.[55][57] | Заявлен Android use сторонним packager; это **не наша совместимость**. Чужие S25 Ultra RAM/RTF не переносим. Package license/notices, файлы/хэши и реальный inference проверять до Ready |
| Multilingual | Официальный HF main SHA `2f8a57144e6ec3adfd32fe0484d9ea9913305bc8`; card ru/en/kk/ky/uz, MIT. Наличие этого model repo не доказывает готовый Android ONNX package.[58] | Размер и память выбранного runnable комплекта неизвестны; не подменять число параметров peak RAM |
| Streaming в текущем HEAD | `GigaAMStreaming.transcribe_partial/flush`, state caches, ONNX export streaming=True. Явно требует Conv1d subsampling, center=False, cfg.streaming.contexts; тесты отклоняют неподходящий frontend.[59][60] | Это реальный source-level streaming path, **но не доказательство, что любой старый v3 checkpoint/ONNX пакет его поддерживает**. Checkpoint/config и Android-compatible экспорт требуют spike; это отдельный architectureId |

Чужие «30%», «70:30», модельные leaderboard и RTF на другом телефоне — заявления источников, не критерий назначения GigaAM/Whisper приоритетным. Сравнение на одном корпусе и целевом устройстве остаётся обязательным. E2E/ITN может нормализовать «1,33» и другие авторские формы до корректора: raw/source и профиль normalization должны быть видимы; corpus на числа/лексику нужен и на STT, не только на LLM.

**Каталог v1:** пока ни одной записи со статусом «проверено в Voice Author» нет. Разрешается подготовить candidate manifests с неизменяемыми revisions/digests, но каталог Ready публикуется только после форматной проверки, успешного Android inference, русского sample и regression checks. Проверенный upstream LICENSE не заменяет тест Android.

## 3. Системный Android / Google сервис — обязательное направление

`SpeechRecognizer` предоставляет isRecognitionAvailable, createSpeechRecognizer, выбор ComponentName; on-device API включает isOnDeviceRecognitionAvailable/createOnDeviceSpeechRecognizer. Обычный recognizer **может отправлять звук на сервер**, docs прямо не рекомендуют его для непрерывного распознавания. Методы SpeechRecognizer вызываются на main thread, destroy обязателен; это исключение из правила «весь STT background»: callback dispatch/main API, тяжёлая обработка/БД вне UI.[48]

В профилях отдельно:
- **System default / выбранный установленный Google-сервис:** только при наличии, с предупреждением «режим сети определяется сервисом; может передавать аудио». Название Google не гарантирует, что сервис установлен на TECNO или доступен русский.
- **System on-device:** только если API availability и поддержка языка/Intent подтвердились. API on-device доступен начиная31, checkRecognitionSupport начиная33; при minSdk26 предусмотреть runtime gating, а не crash. При недоступности явный disabled/error, без автоматического online fallback.[48]

`EXTRA_PREFER_OFFLINE` — пожелание, не доказательство локальности. `EXTRA_PARTIAL_RESULTS`, segmented sessions, audio source/format и biasing strings зависят от реализации. Точный provider support выяснять checkRecognitionSupport, а не считать constants гарантированно исполненными. Partial callback может не прийти; обработать onResults/onError и отсутствующие timestamps.[48][49]

**Критический audio ownership:** обычный системный сервис может сам владеть микрофоном; нельзя параллельно запускать AudioRecord и обещать тот же звук/таймкоды. `EXTRA_AUDIO_SOURCE` с ParcelFileDescriptor и параметрами PCM — документированный путь внешнего источника API33+, но support сервиса надо проверять. Если он игнорирует/не поддерживает source, профиль `serviceMic` показывает «исходное аудио и точная связь с текстом недоступны»; согласовать ограничение STT-05 для такого профиля. Не ломать обязательную локальную appPcm-диктовку из-за особенностей системного профиля.[49]

Десятиминутная диктовка системным сервисом не обещана: endpoint/silence timeouts, ERROR_RECOGNIZER_BUSY/TOO_MANY_REQUESTS/SERVER_DISCONNECTED и gaps при перезапуске измерить. Перезапуск listening только в явно активном сеансе, bounded backoff, без скрытой записи после Back. При непригодности continuous mode можно показывать supported short-utterance режим; это согласуемое ограничение профиля, не молчаливая замена продукта.

Системные модели OS-managed: triggerModelDownload/checkSupport по capability, управление установкой через доступный системный UI. «Удалить профиль» не «удалить Google model file». Не заявлять физическое удаление/обновление, если API этого не даёт. Проверить на устройстве provider locale, censoring (`EXTRA_MASK_OFFENSIVE_WORDS=false` там, где поддержано), форматирование/словарь и истинное отсутствие сети. Manifest queries только требуемые recognition services, никаких accessibility/всех приложений.

## 4. Внешние STT API — отдельные адаптеры, не корректор

| Кандидат | Проверенные свойства | Архитектура / риски |
|---|---|---|
| OpenAI-compatible transcription | У OpenAI `POST /audio/transcriptions`, multipart file + model, optional language/prompt, ряд response formats и stream events зависят от модели.[51] | Не chat/completions. Совместимость стороннего endpoint не гарантирует timestamps/streaming; проверка capability/profile. `stream=true` обработки загруженного файла не равно live input stream. Windowed multipart, realtime protocol — разные adapterId/режимы. Endpoint/base path, auth, supported formats, max chunk/timeout настраиваются; ошибки не вызывают paid auto-retry |
| Yandex SpeechKit | Docs рекомендуют gRPC v3 для новых проектов, partial/final/final_refinement, IAM/API key; поток максимум5мин/10MB, один канал; chunks не реже чем раз в5с.[50] | Это не OpenAI-compatible endpoint. Для10мин нужны явные reconnect sessions + sample offsets/дедуп/refinement policy, отсутствие gaps доказать. Нельзя считать final_refinement разрешением переписать уже защищённый текст. gRPC/protobuf Android footprint и quota/стоимость проверить перед включением |

В этой работе ни один облачный STT API не вызван, аккаунты/ключи не запрашивались, цены/квоты конкретного аккаунта неизвестны. Приложение может полностью использоваться с локальным профилем без этих сервисов.

**Согласие разделено:** кнопка коррекции разрешает отправку выбранного текста, не звука. Выбор network STT profile требует явного предупреждения «передаётся аудио [endpoint]», сохранённого выбора и понятного статуса во время записи. Не использовать correction API key в STT автоматически. Offline-only state запрещает любые networkAudio adapters; local engine error не запускает system-online/cloud. API-ключи — credentialRef+Keystore ciphertext, не manifest, не диагностический export. Изменение endpoint отменяет старое согласие, credentials на другой host не пересылаются.

## 5. Декларативный manifest — контракт на согласование

Предлагаемые обязательные поля:

| Группа | Поля / правила |
|---|---|
| Идентичность | schemaVersion, modelId, packageVersion, displayName, publisher/provenance, sourceRevision; installed ID отдельно от model ID |
| Совместимость | adapterId, architectureId, runtime min/max/version range, ABI applicability, requiredFeatures, modelConfigSchemaVersion; неизвестная schema/architecture запрещает activation |
| Файлы | относительный path, role (encoder/decoder/joiner/tokens/vocab/config/weights), byteSize, sha256, immutable URL либо SAF source; required files полный набор; никаких .so/.dex/.apk/.py, startup hooks и shell scripts |
| Язык/аудио | language tags, sampleRate, channels, PCM encoding, frontend features/frame parameters; resampling оговорён, max utterance/chunk и decoder params по allowlist |
| Capabilities | partial/final, streamingKind, timestamps precision, bias vocabulary и normalization/ITN; capabilities подтверждает adapter, manifest не может сам включить неподдержанное |
| Лицензия | SPDX если применимо, полный license text/URL+hash, notices, модель и runtime отдельно; неизвестные права требуют review, не «свободно потому что ONNX» |
| Ресурсы | downloadBytes, installedBytes, staging reserve, minFreeSpace; RAM estimate и источник/статус измерения, не выдуманное requiredRAM; память может быть Unknown до теста |
| Доверие | catalog publisher/signature опционально после решения, hash pins; пользовательский пакет показывает Unknown origin. Hash из того же недоверенного пакета ловит повреждение, но не доказывает подлинность |

Системный и remote profile не выдумывают local files/возможность физического удаления. Их descriptors/config schemas отдельны, а не «модельный ZIP без файлов».

**Import pipeline:** SAF→private staging (не исполнять и не активировать с внешнего URI)→предел байтов/числа entries/uncompressed size→path traversal/absolute paths/duplicates/symlinks/zip-bomb reject→schema/architecture/runtime/file-set→size/hash→license/provenance review→adapter dry validation graph IO/tokenizer→bounded sample inference→atomic Ready. External-data ONNX paths разрешены только внутри проверенного набора, custom operators/remote code не подгружаются. YAML config не позволяет object instantiation; только typed allowlist. Подходящий формат ещё может быть вредоносным для native parser: фиксированные обновляемые runtime и parser limits обязательны, полной безопасности одного hash не обещаем.

HTTPS URL download отдельным действием с размером/происхождением/режимом. Redirect ограничен и не несёт ключи; не скачивать по file://, content:// из URL поля; SAF — другой путь. Для user URL локальной сети только отдельное предупреждение/политика, не silently trust. Cancel/error удаляет только незавершённый staging, старый Ready не повреждается; атомарное обновление оставляет предыдущую версию до успешной проверки. Не удалять файлы по произвольным путям из manifest.

Менеджер: installed/available/imported/OS-managed/remote фильтры, выбрать активный профиль, install/import/link/test/update/delete, storage и язык/версия/формат/compatibility/offline. В idle можно менять выбор; при active recording сначала явное завершение/финализация. Удаление active installation требует выбора/подтверждения остановки и нового профиля, **никакого скрытого выбора вместо пользователя**; история/документы/audio untouched. Профиль и active choice durable после restart. Ошибка OOM/graph/tokenizer/service/API оставляет документ и текущие saved segments целыми.

Новая модель **поддержанной architectureId** — manifest+files без пересборки APK. Новая несовместимая архитектура/ops/decoder — новый доверенный adapter и обновление APK. UI показывает различие «добавить данные» / «требуется обновление приложения», не обещает plugin store с загрузкой кода.

## 6. Приёмка дополнения и риски

Эти тесты ещё **не выполнялись**:

| ID | Сценарий / ожидаемое доказательство |
|---|---|
| ADD-T01 | Минимум2 поддержанных профиля/модели; одинаковый корпус, независимые settings/provenance; переключение между сеансами, выбор восстанавливается после kill/restart |
| ADD-T02 | Импорт совместимого package по SAF в неизменённый APK, sample test, activation; версию APK и новый manifest/hash записать, доказать отсутствие пересборки |
| ADD-T03 | Неверная architecture/schema/runtime, missing tokens, corrupt hash, oversized/zipbomb/path traversal/custom-code package — отказ до Ready без правки документа |
| ADD-T04 | URL download cancel/network failure/update failure/low disk/OOM сохраняют прежний Ready и текст; незавершённое не появляется готовым |
| ADD-T05 | Удалить неактивный/активный пакет, cancel удаления, OS-managed profile: нет потери docs/history/audio, нет скрытого fallback; активный сеанс не меняет engine посередине |
| ADD-T06 | Offline local profile: airplane mode,10мин; никаких аудиозапросов. System available/unavailable + on-device available/unavailable + ru missing + optional extras ignored; корректная диагностика |
| ADD-T07 | Network STT только после отдельного выбора/согласия; revoke/cancel/background прекращают отправку. Correction permission не открывает STT. Fake server auth/timeout/rate limit/partial/final/refinement/reconnect, нет платного вызова для автоматического теста |
| ADD-T08 | ServiceMic vs appPcm ownership, отсутствующее аудио/таймкоды честно отражены; смена не запускает2микрофона. Case-sensitive numbers/slang/profanity/ITN corpus одинаков для всех engine |

Риски: объём расширяемости увеличивает поддержку graph signatures, storage staging, license inventory и privacy test matrix; OS/service capabilities нестабильны; десятиминутная системная диктовка может не пройти. Альтернатива не монолитная единственная модель, а ограниченный **проверенный** каталог с расширяемым manifest и честным Unsupported. Исследовательский план на этапе3 пересматривается: 7–15 рабочих дней на capability/engine spikes и device tests; менеджер/storage/import/security ещё 6–12 дней с интеграцией этапа4. Это планировочные диапазоны, не даты/стоимость; зависит от выбранного количества адаптеров и feedback.

## 7. Контрольная точка A

Рекомендуется утвердить принцип **открытого менеджера**, не конкретную модель. Предложение объёма v1 для обсуждения: четыре встроенных семейства адаптеров — Android/system (default + on-device capability), whisper.cpp, sherpa-onnx, Vosk; конкретные runnable architecture/package entries допускаются только после C. Это предложение, а не утверждённый список гарантированной совместимости. GigaAM исследуется на равных и может стать одной или несколькими architectureId в sherpa/специальном ONNX adapter, но не «любым импортируемым ONNX».

Нужно решение владельца о точном числе адаптеров/пакетов v1 и о включении network OpenAI-compatible/SpeechKit adapters в v1 либо последующую очередь. Системный Android/on-device путь и импорт/смена/удаление — обязательные направления ADDENDUM, не факультативная косметика. Нельзя молча урезать их до fixed-model selector.

Этап2 после A по-прежнему только UX/animation + fake STT; можно показать **mock** выбор двух профилей и смену между simulated sessions, явно без реальной загрузки. Реальные manager/import/runtime/service/network реализуются только в отдельно разрешённых последующих этапах. A не получена, код не написан.

## Sources

[48] https://developer.android.com/reference/android/speech/SpeechRecognizer
[49] https://developer.android.com/reference/android/speech/RecognizerIntent
[50] https://aistudio.yandex.ru/docs/en/speechkit/stt/streaming.html
[51] https://developers.openai.com/api/reference/resources/audio/subresources/transcriptions/methods/create
[52] https://github.com/salute-developers/GigaAM
[53] https://huggingface.co/ai-sage/GigaAM-v3
[54] https://huggingface.co/istupakov/gigaam-v3-onnx
[55] https://huggingface.co/Alexxerm/gigaam-v3-e2e-rnnt-sherpa-onnx
[56] https://huggingface.co/api/models/istupakov/gigaam-v3-onnx?blobs=true
[57] https://huggingface.co/api/models/Alexxerm/gigaam-v3-e2e-rnnt-sherpa-onnx?blobs=true
[58] https://huggingface.co/api/models/ai-sage/GigaAM-Multilingual?blobs=true
[59] https://raw.githubusercontent.com/salute-developers/GigaAM/e9bbf2e773eedd217c6f0d3b89b9728c41332b7d/gigaam/streaming.py
[60] https://raw.githubusercontent.com/salute-developers/GigaAM/e9bbf2e773eedd217c6f0d3b89b9728c41332b7d/tests/test_streaming.py

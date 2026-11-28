# Техническое исследование — этап 1

Дата проверки: 28.11.2026 UTC. Статус: **предложение к контрольной точке A, не реализация**. Источники требований — [SPEC.md](SPEC.md), прежде всего §§12, 14, 15, 18, и обязательное [ADDENDUM-01.md](ADDENDUM-01.md). Исходное ТЗ, дополнение и выдержки перенесены без редакции. Публичная лицензия проекта не назначена.

## 1. Краткий вывод и границы доказательств

Рекомендуется собственный нативный Android-проект с открытым менеджером STT-моделей/профилей и расширяемыми адаптерами, не форк готового приложения. Первый прототип после A — только редактор/IME и измеряемая анимация с fake STT. **Никакой модели не назначается приоритет:** Whisper, GigaAM, sherpa/T-one/Zipformer и Vosk исследуются на равных; Android/system и доступный Google/on-device сервис — обязательное направление. Добавление/импорт/смена/удаление/обновление моделей входят в v1 по дополнению. Подробное сравнение актуального GigaAM, системного и облачного STT, контракт manifest, менеджер и дополнительные тесты — [stt-customization.md](stt-customization.md). Ни один движок на целевом телефоне в этой работе не запускался.

**Фактически выполнено:** проверены GitHub API, README, тексты лицензий и выбранные исходники пяти приложений; официальные STT runtime, Android docs, Maven metadata/POM и model metadata; доступ к семи Drive-файлам; просмотр принятого макета и кадров исходного видео. Зафиксированы SHA в [upstream-snapshot.json](upstream-snapshot.json), модели — в [model-manifest.proposed.json](model-manifest.proposed.json). Чтение исходников не является аудитом всего дерева или доказательством сборки.

**Не выполнено:** Android-сборки, APK, STT inference, замеры WER/CER/RAM/нагрева/батареи, платные API-вызовы, CI-запуски, создание SDK/NDK или эмулятора. Нет оснований обещать p95 ≤3 с, 60 fps, точность попадания 1–2 dp или конкретное качество русского. Это цели проверки из ТЗ.

**Операционный недочёт этапа 0:** запись AGENTS.md отклонена системной защитой instruction files (approval timeout); файл отсутствует, обход не предпринимался. До разрешённой записи полный критерий этапов 0–1 не выполнен. Это не технический выбор приложения.

## 2. Проверенные готовые проекты

Все пять буквальных ссылок из ARCH-03 существуют, содержат Android-код и не помечены archived на момент проверки: Vox Transcribe и localVoice проверены отдельно.[1][2] whisperpp, OpenWhispr_Android и WhisperNote также проверены отдельно; Release/latest — метка GitHub, не доказательство работоспособности APK.[3][4][5]

| Проект; проверенный HEAD; latest release | Факт по README и коду | Русский / live | Вывод для Voice Author |
|---|---|---|---|
| Danmoreng/vox-transcribe; `ac49cd14cce9abe6f9458d006a6e9aa92ad726c0`; v0.1.0 | Kotlin/Compose/Room, `ParakeetTranscriptionRepository`, `TranscriptionService`, JNI. MIT. README: Nemotron 3.5 streaming + Gemma, 12 GB RAM рекомендованы; автоматические title/summary/cleanup | В `ParakeetTranscriptionLanguage.kt` только auto, de-DE, en-US; русский не доказан | Не база: автоматические действия против COR-01, другая семантика документа, тяжёлые модели. Изучить границы audio/streaming, но не копировать текстовое логирование: `TranscriptionService` пишет entry.text в Log.d.[1] |
| lighteningAB/localVoice; `15b6dee822db9a794c8b22b9f995e0b5c6a1c585`; релиза latest нет | MIT, Compose, JNI, Room/WorkManager. `TranscribeWorker.kt` передаёт полный samples в transcribe. CMake FetchContent whisper.cpp v1.7.4; обязательный `-march=armv8.2-a+dotprod+fp16` | Multilingual small; memo после записи, IME tap-stop-transcribe; это не live streaming. README-цифры задержек — чужие наблюдения | Возможны идеи JNI/model manager после проверки notices; не наследовать ISA-флаги, лимит 60 с и обязательный LLM.[2] |
| shekohex/whisperpp; `bd0a8f8e6f65b473557f7694603596edbcd50560`; v0.1.3 | Android IME, `SttTranscriber.kt` через ProviderFactory; README прямо: no on-device models. GPLv3 | Realtime у облачных провайдеров, не локальный русский STT | Не соответствует офлайн-ядру. Не копировать код в проект с нерешённой лицензией; GPL не запрещает личное использование, но распространение производного требует выполнения условий.[3] |
| MrASrivastava/OpenWhispr_Android; `bf2b7362521edf2efb7a766f5386f276c16f586f`; latest нет | LICENSE Apache-2.0; README в конце неформально «Do whatever…», ссылки установки ведут на другой fork EdiBianco — не считать их релизами исследованного repo. `LocalTranscriber` использует OfflineRecognizer, полный FloatArray и один decode; JNI находится в gitignored jniLibs | Локальный режим есть в исходниках, но push-to-talk после остановки. Multilingual в README не доказывает русский для каждого пункта каталога | Не база: accessibility overlay, фоновый сервис, переписывание/команды против ТЗ. Не переносить лишние разрешения; reproducibility native dependency требует доработки.[4] |
| nazmos-sakib/WhisperNote; `0dc0af34fcbf5b09aa642720e9f306e1a0d3fb7f`; v1.1 | LICENSE текст MIT для своего кода + separate third-party terms, хотя API SPDX=NOASSERTION. Kotlin/Compose, SQLite, pinned whisper.cpp v1.8.3; `bridge.cpp` new_segment_callback | Callback выдаёт сегменты при декодировании готового аудио, не доказательство живого microphone streaming. Запись v1.1 сначала сохраняет M4A и ставит транскрипцию в очередь | Полезны идеи checkpoint, model hashes, сегментного аудио. Не форк: перевод/фоновая обработка/сегментный UI не единый защищённый редактор. Цифры Pixel 6a в README не переносим на TECNO.[5] |

Для каждой лицензии прочитан actual LICENSE, не только badge. Наличие MIT/Apache у оболочки не распространяется автоматически на модели, native зависимости, графику и шрифты. До любого заимствования нужен список транзитивных компонентов с notices; в этом исследовании чужой код в проект не скопирован.

## 3. Локальный русский STT

| Вариант | Русский, режим, partial/final | Размер и RAM | Лицензия / интеграция / сопровождение |
|---|---|---|---|
| **whisper.cpp v1.9.6**, release SHA `96ec4d9823e9d0211944172da35f9f29134af990` | Multilingual модель, не `.en`; `language=ru`, transcribe, не translate. Нативный decoder оконный; upstream stream сам назван naive: повторный decode через 500 ms, rolling output переписывается. Final callback не тождественен streaming encoder.[6] | HF Base Q5_1 59 707 625 байт, Tiny Q5_1 32 152 673, Small Q5_1 190 085 487. В README runtime ориентиры для стандартных tiny/base/small ~273/388/852 MB, **не наш замер и не точный RAM Q5**.[6][25] | MIT runtime и MIT модель. JNI/CMake, CPU arm64 первым; GPU не обещан. Нужен собственный assembler overlap и cancellation; качество разговорной русской речи/терминов проверить. Сложность средняя–высокая |
| **sherpa-onnx v2.0.3** + `sherpa-onnx-streaming-t-one-russian-2025-09-08` | Реально online CTC русский. Kotlin binding содержит toneCtc, createStream, isReady/decode/getResult/isEndpoint/reset. T-one специализируется на телефонии, 300 ms chunks и 8 kHz; это не гарантия latency телефона и качества диктовки с английскими терминами.[7][30][31] | Docs: model.onnx 138M; исходный HF model 144 193 371 байт. GitHub metadata конвертированного архива: 128 468 156 байт, digest SHA256 зафиксирован в manifest. Архив не скачан, содержимое и фактический checksum не проверены. Runtime RAM/APK не измерены; архив и веса — разные размеры.[26][30][47] | Apache-2.0 runtime и T-one code/models по upstream LICENSE/card. Android JNI есть; готовый AAR должен соответствовать выбранной версии и ABI. Нет доказательства, что generic hotwords API работает для T-one CTC. Сложность средняя; сильный риск доменного словаря.[7][26][29] |
| sherpa-onnx + offline Russian Zipformer Small | Русские offline модели существуют. Их наличие не доказывает streaming: VAD + offline — порции законченных фраз, не устойчивые partial.[45] | RAM/размер выбранного полного комплекта не фиксированы | Равноправный кандидат, лицензию конкретного model package проверить отдельно |
| GigaAM v3 / Multilingual / текущий streaming HEAD | Актуальные линии и разные ONNX signatures рассмотрены в [дополнительной таблице](stt-customization.md). В HEAD есть stateful streaming с требованиями к frontend; старые offline ONNX не становятся streaming автоматически.[52][59] | Например v3 CTC int8 224721181 байт; RAM/latency на TECNO неизвестны.[56] | MIT upstream, permissive conversion не гарантирует Android-compatible graph. Равноправный кандидат, без назначения приоритета |
| **Vosk v0.3.50** + `vosk-model-small-ru-0.22` | Локальный streaming, Recognizer: acceptWaveForm/getPartialResult/getResult/getFinalResult. Русская мобильная модель в официальном каталоге.[8][10] | Каталог: 45M, small models обычно ~300 MB runtime. WER в каталоге зависит от корпуса; ни RAM, ни WER здесь не измерялись. Не сравнивать его числа с T-one/Whisper как одинаковый benchmark.[10] | Apache-2.0 runtime и выбранная RU-модель. Android wrapper, меньше логики overlap; словарь/grammar не равны свободной подсказке редких терминов. Равноправный кандидат в проверяемый каталог |

Качество русского у всех кандидатов на TECNO — **неизвестно**. APK размеров нет: движки и модели отдельно, модели не в Git/APK; после C измерить arm64 APK с native libs. Android `SpeechRecognizer` обязателен как исследуемый/поддерживаемый путь по ADDENDUM, но **не как гарантированно офлайн-сервис**: различать системный default/Google и on-device availability, язык, аудиовладение и continuous ограничения. Точные доступные capabilities проверяются на телефоне.[48][49]

### Решение STT до и после C

1. После B и отдельного разрешения на этап 3 сделать одинаковый corpus→adapter тест: 10 минут, 2–3 повторения, обычная/быстрая речь, тишина, термины, паузы. Whisper, GigaAM, sherpa-модели, Vosk и системные профили проверять по одинаковым критериям без заранее назначенной приоритетной пары. Список runnable пакетов и точное число адаптеров первой версии утвердить в A. AudioRecord master подходит appPcm-adapters; serviceMic/system профиль требует другого capture ownership, см. stt-customization §3.
2. Латентность разбить: конец речевого фрагмента→stable commit; stable commit→появление; cold model load отдельно. p50/p95, max backlog, RTF, peak PSS/native heap, thermal status, заряд/температура до/после. Не считать короткую фразу тестом 10 минут.
3. WER/CER по одному согласованному эталону; отдельно сущности, цифры, авторские слова, латиница. Нормализацию пунктуации/регистра описать и сохранить также raw transcript. Низкая средняя WER не оправдывает систематическую порчу имён.
4. Критерий C: нет потерянных/дублированных stable событий; стабильный десятиминутный запуск; отсутствие нарастающей очереди; обсуждение достижимости p95 ≤3 c и приемлемости WER/нагрева. Числового порога WER в ТЗ нет — утверждается владельцем по корпусу, не выдумывается исследованием.
5. Если профиль не проходит, показать результаты и дать пользователю выбрать другой совместимый профиль; никаких скрытых fallback. Облачные STT профили допустимы только как явный самостоятельный выбор с согласием на отправку аудио, не замена обязательного автономного локального режима. Новый формат/архитектура может потребовать adapter/APK update, а не импорт любого файла.

### Audio и сборка сегментов — предложение

AudioRecord foreground, независимый capture worker, моно PCM; внутренний master 16 kHz s16, для T-one качественный resample до 8 kHz в адаптере (проверить тракт; native engine не обязан принимать 16 kHz без преобразования). Ограниченный ring buffer и счётчик sample offsets, нумерация кадров. Если decoder не успевает и ring переполнен — явная ошибка/пауза, не тихий drop. При включённом хранении — app-private chunk files с атомарной финализацией; при выключенном — только bounded RAM и временные данные, очищаемые штатным жизненным циклом. Метки в sample/ms, не обещать посимвольное аудио.

События адаптера: sessionId, utteranceId, sequence, sampleStart/end, hypothesisRevision, Partial/Final/Interrupted. Partial заменяет только собственный ephemeral tail. Final имеет уникальный ключ и сохраняется однократно, стабильный текст не меняется последующими partial. Пауза flush→persist→release mic; звонок, permission revoke, Back/background вызывают явное завершение/прерывание; ротация не создаёт второго capture. keep-screen-on только при активной записи.

Whisper overlap: хранить аудио с абсолютными sample offsets и watermark принятого stable хвоста, сопоставлять overlap по временным сегментам и токенам, не удалять повторы строковой эвристикой («да да» бывает смыслом). Два совпавших окна — кандидат финализации, но только измерение определит задержку; принятый пользователем фрагмент immutable. При неоднозначности сохранить исходные версии кандидатов и не перезаписывать документ. Тесты границ окна обязательны.

## 4. Редактор и стек

### Сравнение

| Решение | Польза | Риск / вывод |
|---|---|---|
| **Compose BasicTextField + TextFieldState, Markdown source + read-only preview** | Native IME/selection, единый source, onTextLayout; state holder синхронизирует редактирование разных источников.[11][44] | Рекомендуемый первый путь, но синхронизацию animation reveal с composing ещё надо доказать. Не заменять всё содержимое state на каждом partial. Раздельный полноэкранный preview допускается ED-03, окончательно после B |
| Android EditText/Spannable + Markwon preview | Native input, Markwon рендерит Spannable без WebView, editor-модуль подсвечивает Markdown.[39] | Реальный fallback, если Compose IME/layout не проходит B. Нужен мост AndroidView, координаты Android Layout и трансляция прокрутки. Apache-2.0; HEAD `2ea148c30a07f91ffa37c0aa36af1cf2670441af`, latest v4.6.2 |
| Compose Rich Editor | WYSIWYG Markdown/HTML и rich undo по upstream README.[38] | Apache-2.0; HEAD `3254ff75efe42d911c02756caab54d01adc9e387`, latest v1.2.0. Семантическая сериализация может нормализовать исходный Markdown и смещать protection anchors. Не выбирать до round-trip/IME тестов; rich undo не заменяет версии документа |
| WebView + JS editor | Возможность богатого Markdown UI | Дополнительные DOM↔IME↔native offsets, attack surface HTML/JS, сложнее точный strike. Не нужен для v1 |

Две независимо редактируемые копии Markdown и rich text недопустимы. Preview производный, не источник данных. В нём запретить active HTML/JS и автоматические внешние изображения/URL-fetch; переход по ссылке только действием пользователя.

### Проверенная доступность версий, а не подтверждённая сборочная матрица

| Компонент | Наблюдение / рабочий кандидат |
|---|---|
| Android / ABI | Из ТЗ: TECNO Pova 7 5G, Android 16 / arm64. В этой работе аппарат не подключён; реальный build, RAM, ABI, page size и клавиатура не проверены. Предлагается minSdk 26, compileSdk 36, targetSdk 36; minSdk — решение v1, не обещание поддержки всех устройств |
| AGP / Gradle / JDK | Документирован AGP 9.5.1, Maven POM существует; compatibility 9.5: Gradle 9.6.0, JDK17, Build Tools36.0.0, NDK28.2.13676358. Google metadata уже содержит 9.5.3, release page описывает патчи не полностью. Для первой CI-пробы кандидат **9.5.1**, не «самая новая версия».[13][19][37] |
| Gradle 9.6.0 | Released=true в official versions API, checksum дистрибутива `bbaeb2fef8710818cf0e261201dab964c572f92b942812df0c3620d62a529a01`. Сам дистрибутив не скачивался.[46] |
| Kotlin / compiler | Maven Central: stable 2.4.21 существует. AGP9.5.1 POM несёт Kotlin2.2.10 и KSP2.2.10-2.0.2: нельзя случайно смешать их с новым compiler. AGP9 built-in Kotlin, не добавлять второй kotlin-android plugin. Предлагается явное выравнивание Kotlin/Compose compiler **2.4.21**, совместимость проверить первой CI-сборкой, не считать доказанной.[14][23][37][42] |
| Compose | BOM2026.11.01 POM проверен: foundation/ui/runtime1.13.0, material3 1.5.0. Это кандидат стабильного набора, alpha1.14 не берём.[15][20][21][36] |
| Room | Для v1 консервативный кандидат **androidx.room 2.8.5**. Общая training-страница уже показывает `androidx.room3:room3-runtime:3.0.3`, в старой release-линейке stable2.8.5; оба реально опубликованы. Не смешивать namespace/schema API. Room3 отложить, не подменять незаметно.[16][22][35][40] |
| KSP | Central metadata содержит2.3.14; Google metadata данного group устарела (1.5.30-1.0.0). Кандидат2.3.14 только для будущего Room-модуля с отдельной compatibility gate; прототип B Room/KSP не требует.[24][34] |
| STT | pin release SHA выше; current HEAD отдельно в snapshot. Движок добавлять только на этапе3; JNI binding/version должна совпасть с native бинарями |
| UI assets | Literata: OFL1.1 допускает bundling с сохранением лицензии, Google Fonts metadata включает cyrillic/cyrillic-ext и source commit `0c2761b727a1b3a7cffd313c37f0f5163dfc7a63`. Фактический font binary/hash и рендер «ё/й/ударений» ещё проверить при включении.[27][28] |

Coroutines/Flow, HTTP-клиент (предлагается OkHttp), JSON serialization и diff-библиотека — интерфейсные кандидаты; версии в этой работе не выбраны, runtime не подключён. После A закрепить все реально нужные зависимости в version catalog/lock/verification metadata; не заявлять этот документ уже воспроизводимой сборкой. Native libs проверить на 16 KB page size: NDK28 не доказывает совместимость любых сторонних .so.[18]

## 5. Модель данных и конкурентная правка

**Предлагаемая схема v1, не DDL и не миграция:**

- `Document(id, title, createdAt, updatedAt, currentRevision, schemaVersion, settings, deletedAt?)`.
- `Segment(id, documentId, orderKey, origin, status, revision, currentText, sourceSegmentId?, audioRangeId?)`. stable ID, unique `(documentId, orderKey)`, revision монотонна. `rawText` вынести в immutable `SourceSegment(id, sessionId, sequence, text, modelId, modelRevision, sampleStart, sampleEnd)`; ручная правка не стирает распознанный оригинал.
- `ProtectedRange(id, segmentId, segmentRevision, startUtf16, endUtf16, kind, affinityStart, affinityEnd, originalHash)`. Полуоткрытые диапазоны; защита manual/header/link/code/note/authorWord; range anchors не глобальные смещения строки.
- `SegmentLineage(parentId, childId, operationId)` — split/merge, чтобы исходное аудио не терялось при ручной вставке заголовка. Порядок не определяется временем создания ID.
- `Revision(id, documentId, parentId, createdAt, reason, schemaVersion, snapshot, contentHash)` — immutable полный снимок текста, порядка, статусов, protected ranges, источников и audio refs. Одинаковый hash не порождает копию без явной причины. Restore создаёт новую revision, не rewinds/deletes историю.
- `EditOperation(id, documentId, fromRevision, toRevision, origin, affectedSegments, selectionBefore/After, timestamp)` для группировки undo/redo и аудита. Малые undo-группы и исторические checkpoint — разные сущности; replay огромного журнала для открытия не нужен.
- `CorrectionRequest(id, documentId, schemaVersion, baseDocumentRevision, targetSnapshot, readonlyContext, status, appliedRevision?, createdAt)`; target содержит segmentId, segmentRevision, range, originalText/hash, protectionDigest. Текст контекста локален, в логах не появляется.
- `Suggestion(id, requestId, segmentId, segmentRevision, startUtf16, endUtf16, original, replacement, category, reason, status)`; range + original проверяются при принятии.
- `DictionaryEntry(id, kind, text, preferredSpelling?, revision)`, `AudioAsset(id, relativePrivatePath, format, sampleRate, channelCount, durationSamples, finalized, contentHash?)`, `AudioRange(id, assetId, startSample, endSample, precision)`.

UTF-16 выбран для совместимости Kotlin/Android offsets; нельзя разрезать surrogate pair или grapheme cluster. Внешние offsets от LLM недоверенны; пересчитать локально. Export собирает ordered currentText в один Markdown без ID/статусов. TXT — текстовое представление через parser, не regex, который может стереть смысловые символы.

### Применение ручного изменения

Single-writer document actor сериализует editor/STT/API/restore операции. На committed edit `[a,b)→replacement` пересчитать пересекаемые segments, split на границах ручной вставки, создать protected manual run, обновить anchors и ревизии затронутых сегментов одной транзакцией. Вставка на границе использует affinity; удалённые anchors становятся stale, а не приклеиваются к случайному слову. При composing редактирование отображается сразу, но анимация и необратимая сегментация ждут commit; autosave должен сохранять валидный редакторский текст отдельно от декоративной очереди. В тесте уточнить восстановление незавершённой композиции, не выдавать remember-state за durable storage.

Диктовка имеет собственный end-of-session anchor, не берёт selection ручного курсора как точку вставки. При правке старого абзаца новые Final идут в конец; при риске вмешательства в composing STT сохраняется независимо, UI применяет хвост в безопасной editor transaction. Время до показа мерить; текст нельзя держать только в UI-очереди.

### Коррекция и конфликты

Предлагаемый контракт API-02: `schemaVersion=1`, requestId, baseRevision, edits с разрешёнными segmentId/targetId и replacement, suggestions с точной привязкой. Запрос только по кнопке, только stable unprocessed снимок; partial никогда не отправляется. Read-only контекст не может быть целью edits. Установить max body/edits/text length, запрет unknown fields/operations, strict JSON parsing без исполнения Markdown/инструкций. Structured outputs не требуются от провайдера; JSON fence/проза не считаются валидным JSON.

Перед отправкой checkpoint; перед применением схема→allowlist targets→проверка revisions/hash→protection/числа/ссылки/словарь/порядок→программный token diff→транзакция. Совпавший documentRevision не обязателен, если изменился только новый хвост; обязательны версии **каждой цели**, protection и контекст применения. При изменении цели консервативно отклонить весь результат запроса как конфликтный, предложить пересмотр, не применять половину без явного UX. Дубли requestId/appliedRevision идемпотентны. Pending после kill становится Interrupted, не запускает сетевой повтор сам.

Лексические изменения не могут быть доказаны безопасными промптом. Пунктуация/абзацы проходят ограниченные правила, удаления повторов/слов и грамматические замены показываются для подтверждения, если валидатор не может гарантировать допустимость. Необычное слово не ошибка. Сохранить raw/source и pre-correction snapshot всегда.

Room transaction: current document, changed segments, anchors, new history snapshot и request status применяются вместе. Disk full — ошибка сохранения и сохранённый старый checkpoint, а не ложное «Сохранено». Audio file и SQLite не одна транзакция: staged chunks + finalize marker + reconciliation orphan files без автоматического удаления пользовательского аудио. Schema migrations проверять без destructive fallback. Размер полных snapshots и частоту autosave измерить на 10-минутных документах; retention/удаление истории только с согласием.

## 6. Layout и синхронизация механизма

Факт: TextLayoutResult даёт character bounds в px, cursorRect, baseline и lineForOffset. CursorRect — область курсора, **не центр будущего глифа**; character bounds не обещают точный ink outline лигатуры.[12] Следовательно решение требует экспериментального подтверждения B, не просто вызова getCursorRect.

**Предлагаемый алгоритм:**

1. Canonical документ немедленно сохраняет Final/committed manual input. Presentation хранит раскрытую границу и очередь `(segmentId, revision, graphemeRange)`, не единственную копию текста. Partial не попадает в ударную очередь.
2. На следующую графему выполнить lookahead layout с теми же font resolver, style, width, density, fontScale, direction, padding и paragraph settings, что у editor. Для границы переноса измерять активный абзац с контекстом слова; измерение только одного символа вне shaping контекста может дать другой wrap. Если следующий lookahead изменяет уже раскрытый wrap — переякорить до удара, не показывать предварительно пустые страницы от всего невидимого документа.
3. Найти UTF-16 диапазон extended grapheme cluster, union относящихся к нему character boxes в одной visual run; точку контакта определять в локальных координатах layout как центр измеренной графемы/печатной области, с явно выбранным y относительно baseline. Курсор отдельно используется для позиционирования перехода, не подменяет удар. Для zero-width marks отдельный удар запрещён; пробел advance, newline return/position без печатного удара.
4. Перевести в overlay через actual LayoutCoordinates/localPositionOf: учитывать именно применённый scroll transform и inset, не вычитать scroll второй раз. Rail под активной строкой, head contact в targetPx; ornament оригинальный. Сохранять layoutRevision и geometry generation.
5. Единый frame clock: idle→travel→strike/reveal→lift→advance, return→position на переносе. Reveal и contact в одном rendered frame. При resize/font/scroll/IME invalidate geometry; устаревшая цель не печатается, пересчитать. Отключение анимации мгновенно flush presentation до canonical без DB rewrite.
6. В покое clock не крутится. При ручной прокрутке вверх hidden и follow=false; кнопка возврата к активной строке. Механизм не перекрывает текст/selection handles и не меняет layout произвольной вставкой spacer после каждого символа.

**Ключевой нерешённый риск IME:** задерживать сам input buffer ради эффекта нельзя — сломаются composing и автокоррекция. Исследовать маскирование только committed графем в presentation с сохранением размеров/selection и единым layout; composing остаётся штатным, без удара до commit. Accessibility читает canonical, а не каждый удар. Если маскирование нарушает IME/скролл — EditText fallback и отдельная измеряемая presentation область, затем решение владельца; нельзя объявить requirement ANI-06 выполненным, показывая символ до контакта.

Для вставки большого текста, редактирования старого абзаца, restore и API replace быстрый режим без показа старого текста заново. Ускорение от backlog ограничено frame budget; при 5/10/20 графемах/с измерять очередь, контакт и кадровые интервалы. Графема — не Kotlin Char и не произвольный UTF-16 code unit. При перегрузе явный catch-up / отключение эффекта по утверждённому правилу; аудио/БД не тормозить.

## 7. Визуальные референсы

Метаданные **всех семи** Drive IDs из REFERENCES.md прочитаны через существующую Google Workspace авторизацию. Файлы №2 и №5 с `.jpg` реально `image/webp`. Скачаны и изучены №7 — последний принятый PNG, №3 — исходный MP4 движения (HEVC, 240×240, 30 fps, 11.533008 с). MP4 просмотрен как контактные листы, включая более частую выборку начального движения и последние секунды; это не измерение каждого кадра оригинала. Остальные файлы доступны по метаданным, их содержимое в этой работе не анализировалось.

Принятый рисунок: тёплый книжный лист, компактная верхняя панель, слева раскрытая колонка значков, нижняя кнопка записи справа, лёгкая направляющая и светлая каретка с растительным украшением. В рисунке боковая колонка шире требуемого закрытого состояния, геометрия молоточка не доказывает точку контакта. Видео низкого разрешения показывает стилизацию горизонтального движения/возврата; не даёт доказательства попадания в реальный layout нашего редактора или отдельного корректного удара каждой графемы. Описания мелких деталей по выборке кадров неоднозначны — точную кинематику задаёт §11 ТЗ, а не домыслы о референсе.

В прототипе исправить по тексту: три элемента, очень тонкая ножка и маленькая головка, без ленты/валиков/металла, rail непосредственно у активной строки, слева только ручка 8–16 dp в закрытом состоянии, touch zone отдельно; запись строго справа во всех состояниях. Никаких ранних отвергнутых вариантов. Исходные медиа не скопированы в репозиторий; там только исходный реестр ссылок.

## 8. CI, VPS, безопасность

Измерено read-only на рабочем сервере 28.11.2026: x86_64, 2 доступных CPU, RAM3915 MiB, available754 MiB, swap5119 MiB (used1827 MiB), свободно68G в разделе проекта. Это моментальный снимок, не квота гарантированных ресурсов. SDK/NDK/JDK/Gradle/эмулятор не устанавливались, службы не менялись.

После A — только GitHub-hosted Linux CI с предварительно проверенным бюджетом; **private Actions не безусловно бесплатны**, compute/artifact/cache лимиты раздельны, аккаунтный остаток/платёжные настройки здесь не проверены.[33] До запуска подтвердить нулевой допустимый перерасход; не менять бюджеты автоматически. Self-hosted VPS runner не рассматривается.

Предлагаемый pipeline после A (сейчас workflow отсутствует):
- manual workflow_dispatch первым; permissions contents:read, timeout, concurrency cancel superseded, pinned action SHAs, отдельная ветка. Никаких publish/release/Pages.
- wrapper checksum, version catalog, dependency verification; JDK17, явные SDK platform36/build-tools36.0.0; NDK28.2 только при появлении JNI в этапе3, не для UX-прототипа.
- lint + JVM tests + assembleDebug; Room migration/instrumentation на disposable emulator отдельным job, x86_64 fake STT для UI, arm64 реальный STT на телефоне. 16 KB ELF/ZIP alignment gate для всех native .so; не рассчитывать на compat mode.[18]
- JSON/API fake server без реальных ключей/расходов; synthetic corpus; no network STT тест после загрузки моделей.
- reports upload on failure, APK download привязан к точному headSha, sha256, ограниченный retention с согласованным лимитом. Проверить source SHA→run→artifact→install на телефоне без ПК. Не публиковать релиз без согласия.
- signing strategy и upgrade continuity согласовать до распространения APK; новый случайный debug key каждого runner может сделать обновление невозможным без удаления данных. Приватный ключ не в Git; release подпись отдельный gate.

Keystore хранит **криптографический ключ**, а не произвольную строку API напрямую: AES-GCM key в AndroidKeyStore, ciphertext+IV в private preferences/file, исключить из cloud/device backup, обработать invalidation/reset, не логировать plaintext.[17] Наличие Keystore не шифрует автоматически документы/аудио. Профиль провайдера HTTPS, no auth redirects на другой host, localhost HTTP только явным узким исключением. Никаких analytics SDK. Model manager: explicit download→staging→size/SHA256→atomic publish; corrupt/partial не Ready, прежняя модель не заменяется до проверки.

## 9. Тестовый план и трассировка

Все строки ниже — **не запускались**; исходные цели сохранены в ACCEPTANCE.md. Результат каждого будущего теста должен содержать SHA, device/build/ABI, model/hash, вход, expected/actual, отчёт/видео, ограничения.

| Требования | Проверка / уровень | Gate |
|---|---|---|
| T-01, STT-01/03 | 10 минут одного корпуса + паузы/быстрая речь, partial→final/repeat events, окно overlap, тишина; WER/CER, p50/p95, backlog, PSS/thermal/battery; engine on/off animation | C и v1 на телефоне |
| T-02, ED-04/06 | Сохранённый первый corrected + новый tail + manual heading; protection anchors при split/merge/delete, property-based операции, canonical/export order | D/E |
| T-03, API-01…06 | Fake server 401/429/5xx/timeout/cancel/empty/invalid/truncated/oversize JSON, unknown segment/op, duplicate response, edited target vs append-only tail, prompt-injection как данные; оригинал неизменён | E |
| T-04, COR-07/08 | ≥30 синтетических русских примеров: все строки COR-08, числа/имена/мат/двусмысленность/смысловое «ну»/списки/code/links/словарь. Protected bytes/value checks + lexical diff + ручная рубрика смысла. Реальный LLM позже только с одобрением API | E |
| T-05, HIS-04 | Unit transaction + instrumented kill до/после commit, low disk, corrupt audio staging, rotation/theme/font, interrupted request; измерить autosave loss window 0.5–1 с как цель | D/v1 |
| T-06, HIS-01…03 | Снимки A/B, restore A создаёт C, B доступен; word/char diff из данных; stale suggestion не заменяет похожее слово | D/E |
| T-07, ANI-01…09 | Fixture «Широкий W, узкий i, ё, й, ё, 1,33, …», emoji ZWJ и комбинируемые символы, ligatures; 5/10/20 графем/с, newline/wrap, pause/resume/off, IME composing/autocorrect/paste/selection. Layout target px vs head contact, reveal frame; slow-motion video и замеры допуска1–2 dp | B; повтор v1 |
| T-08, UI-04/05/07 | Узкий экран, клавиатура/insets/fontScale, правый mic, два уровня свайпа, system Back, touch48dp, TalkBack, reduced motion, rotation; mic focus/permission revoke/call/background, keep-screen-on lifecycle | B/C/v1 |
| T-09, SEC-01…05 | Авиарежим: dictation/edit/history/export, segment audio; разрешённый model-download отдельно. Network capture отсутствия текста/аудио без кнопки; no-secret logs/export/backup, active HTML blocked, mic denied | C/D/E/v1 |
| T-10, ARCH-06 | CI clean build по pins, unit/lint/DB migrations/fake API/UI отчёты, native alignment, exact SHA/APK checksum; установка/обновление без ПК, реальные размеры/RAM/thermal | Каждый этап; final только на телефоне |

## 10. Риски, альтернативы и критерии решения

| Риск | Тест / сигнал остановки | Альтернатива / решение |
|---|---|---|
| STT не успевает/греет | C: растущий backlog, audio overflow, crash, thermal degradation | Другой engine/model/thread count, Vosk; не скрывать задержку, не включать cloud автоматически |
| T-one портит латиницу/термины и авторские слова | Corpus сущностей, сравнение raw с Whisper | Multilingual Whisper или offline sherpa, подсказки только поддерживаемого decoder; engine выбирается на C |
| Whisper overlap дублирует/теряет | Boundary audio fixtures, genuine repeated phrase, pause/restart | Строгий stable watermark, больше задержка финализации с согласованием; не substring-dedupe |
| IME ломается от reveal | B: composing/autocorrect/cursor тесты, контакт в том же frame | EditText fallback; если не решено — не строить весь продукт поверх бага |
| Молоточек ударяет не туда / очередь отстаёт | B: measured layout, font/wrap/scroll, frame timestamps и slow motion | Пересчёт координат, bounded queue и согласованный catch-up; нельзя вычеркнуть обязательную анимацию |
| LLM переписывает смысл | T-04, lexical diff и human rubric, malicious response | Fail closed, review lexical edits, исходник; provider не выбран до согласованных проб |
| Ручная правка конфликтует с API | T-02/03 и concurrent property tests | Segment revisions + snapshot; конфликт вместо overwrite |
| Утечка/потеря данных | Kill/low disk/backup/network/log tests | DB transaction, independent autosave, Keystore ciphertext, explicit export; no destructive migration |
| GPL/модели/графика | License inventory до заимствования и релиза | Собственный проект + permissive libraries, оригинальный орнамент; не выбирать public license за владельца |
| CI дорог/недоступен, VPS мал | Read billing/limits до первого run | Остановить сборку, согласовать бюджет/окружение; не переносить SDK на VPS |
| Новые версии несовместимы | Первая CI compatibility build, особенно Kotlin/KSP/Room namespace | Закрепить прошедший набор с ADR, не silent downgrade и не отключать тесты |
| История/аудио разрастаются | Размер БД/пакета после многих10-мин сеансов | Согласованный backup/retention позже; не удалять автоматически |

## 11. Этапы и оценка трудоёмкости

Оценка планирования, **не срок и не бюджет**. Предположения: один Android-разработчик, своевременная обратная связь, доступный бюджет CI, владелец устанавливает APK на целевой телефон. Единица — рабочий день исполнения/проверки, не календарный день и не гарантированное время агента.

| Этап | Диапазон | Что может расширить |
|---|---|---|
| 2: изолированный UX/animation prototype | 4–8 дней | IME/reveal, coordinate mapping, несколько циклов визуальной B |
| 3: равноправные STT/capability spikes по ADDENDUM | 7–15 дней | Число адаптеров в A, JNI/AAR/16KB, system ownership, модель/термины, реальные прогоны |
| STT manager/import, интеграция с этапом4 | 6–12 дней | Безопасный manifest/SAF/URL/staging, смена/удаление/обновление, OS-managed и remote profiles |
| 4: документ/история/защита/export | 6–12 дней | Anchors, undo, миграции, crash recovery |
| 5: API/validator/замечания/словари | 4–8 дней | Непослушный LLM, конфликтные ответы, corpus quality |
| 6: интеграция/UI/audio/accessibility | 5–10 дней | Совместная нагрузка STT и механизма, клавиатура/жесты |
| 7: hardening и приватный выпуск | 3–6 дней | Регрессии устройства/подпись/CI quotas |

Диапазоны независимы, календарное суммирование без учёта ожидания B/C/тестов не используется. Если B не проходит, пересматриваем подход до этапа3, не начинаем параллельно всё приложение.

## 12. Решение A, которое предлагается владельцу

**Утвердить техническое направление:** собственный Android/Kotlin/Compose, исходный Markdown + отдельный preview как кандидат, Room2.8.5 на этапе4, открытый менеджер моделей/профилей и расширяемые STT/API адаптеры, независимый Canvas/presentation. Никакой STT не назначать приоритетным. Принять snapshot/revisions/protection и adapter/model/profile разделение как рабочую архитектуру, не как доказанную реализацию. На A определить число адаптеров/каталог v1: предложены system, whisper.cpp, sherpa-onnx, Vosk как четыре семейства, только с проверенными compatible packages; включение OpenAI-compatible STT/SpeechKit решить отдельно, подробности в stt-customization §7.

**Разрешить только этап2:** изолированный прототип без микрофона, моделей, Room и сети; русская fixture, fake STT с регулируемым темпом, настоящий ввод IME, удар/reveal/wrap/pause/off, тонкое двухступенчатое меню, mic справа, темы/fontScale. CI/APK + обычное и замедленное видео и измерения. Не считать A разрешением этапов3–7 или платных расходов. Расходы/остаток CI проверить до запуска.

Вопрос: **подтверждаешь этот путь и объём этапа2 для контрольной точки A, с обязательной визуальной приёмкой B до интеграции STT?** Дополнительно требуется разрешить защищённую запись AGENTS.md, чтобы закрыть недочёт этапа0. До этих решений — никаких app/prototype/CI workflow.

## Sources

[1] https://github.com/Danmoreng/vox-transcribe
[2] https://github.com/lighteningAB/localVoice
[3] https://github.com/shekohex/whisperpp
[4] https://github.com/MrASrivastava/OpenWhispr_Android
[5] https://github.com/nazmos-sakib/WhisperNote
[6] https://github.com/ggml-org/whisper.cpp
[7] https://github.com/k2-fsa/sherpa-onnx
[8] https://github.com/alphacep/vosk-api
[10] https://alphacephei.com/vosk/models
[11] https://developer.android.com/develop/ui/compose/text/user-input
[12] https://developer.android.com/reference/kotlin/androidx/compose/ui/text/TextLayoutResult
[13] https://developer.android.com/build/releases/agp-9-5-0-release-notes
[14] https://developer.android.com/jetpack/androidx/releases/compose-kotlin
[15] https://developer.android.com/jetpack/androidx/releases/compose-foundation
[16] https://developer.android.com/jetpack/androidx/releases/room
[17] https://developer.android.com/privacy-and-security/keystore
[18] https://developer.android.com/guide/practices/page-sizes
[19] https://dl.google.com/dl/android/maven2/com/android/tools/build/gradle/maven-metadata.xml
[20] https://dl.google.com/dl/android/maven2/androidx/compose/compose-bom/maven-metadata.xml
[21] https://dl.google.com/dl/android/maven2/androidx/compose/foundation/foundation/maven-metadata.xml
[22] https://dl.google.com/dl/android/maven2/androidx/room/room-runtime/maven-metadata.xml
[23] https://repo.maven.apache.org/maven2/org/jetbrains/kotlin/kotlin-gradle-plugin/maven-metadata.xml
[24] https://dl.google.com/dl/android/maven2/com/google/devtools/ksp/symbol-processing-gradle-plugin/maven-metadata.xml
[25] https://huggingface.co/api/models/ggerganov/whisper.cpp?blobs=true
[26] https://huggingface.co/api/models/t-tech/T-one?blobs=true
[27] https://raw.githubusercontent.com/google/fonts/main/ofl/literata/OFL.txt
[28] https://raw.githubusercontent.com/google/fonts/main/ofl/literata/METADATA.pb
[29] https://raw.githubusercontent.com/voicekit-team/T-one/main/LICENSE
[30] https://k2-fsa.github.io/sherpa/onnx/pretrained_models/online-ctc/t-one-ctc-models.html
[31] https://github.com/voicekit-team/T-one
[33] https://docs.github.com/en/billing/concepts/product-billing/github-actions
[34] https://repo.maven.apache.org/maven2/com/google/devtools/ksp/symbol-processing-gradle-plugin/maven-metadata.xml
[35] https://dl.google.com/dl/android/maven2/androidx/room3/room3-runtime/maven-metadata.xml
[36] https://dl.google.com/dl/android/maven2/androidx/compose/compose-bom/2026.11.01/compose-bom-2026.11.01.pom
[37] https://dl.google.com/dl/android/maven2/com/android/tools/build/gradle/9.5.1/gradle-9.5.1.pom
[38] https://github.com/MohamedRejeb/compose-rich-editor
[39] https://github.com/noties/Markwon
[40] https://developer.android.com/training/data-storage/room
[42] https://developer.android.com/build/migrate-to-built-in-kotlin
[44] https://developer.android.com/reference/kotlin/androidx/compose/foundation/text/package-summary
[45] https://k2-fsa.github.io/sherpa/onnx/pretrained_models/offline-transducer/zipformer-transducer-models.html
[46] https://services.gradle.org/versions/all
[47] https://api.github.com/repos/k2-fsa/sherpa-onnx/releases/tags/asr-models
[48] https://developer.android.com/reference/android/speech/SpeechRecognizer
[49] https://developer.android.com/reference/android/speech/RecognizerIntent
[52] https://github.com/salute-developers/GigaAM
[56] https://huggingface.co/api/models/istupakov/gigaam-v3-onnx?blobs=true
[59] https://raw.githubusercontent.com/salute-developers/GigaAM/e9bbf2e773eedd217c6f0d3b89b9728c41332b7d/gigaam/streaming.py

# ADR-0003 — STT выбирается измерением; Android-сборки только в CI

Дата: 2026-11-28. Статус: **Proposed; A не утверждена**.

## Контекст

STT-01…07, ARCH-04/06, T-01/09/10, SEC-01…05. [Research §§3, 4, 8](../research.md) содержит проверенные версии, источники, лицензии и незакрытые риски. На VPS 2 CPU и около4 GiB RAM, доступная память в момент проверки менее1 GiB; SDK/NDK/эмулятор запрещены. Целевой телефон пока не подключён.

## Предложение

На этапе3 после разрешения сравнивать профили/модели на равных. Обязательное [Дополнение01](../ADDENDUM-01.md) исключает заранее назначенный приоритет. Открытый менеджер, Android/Google/on-device и manifest описаны в [ADR-0004](0004-open-stt-manager.md) и [stt-customization](../stt-customization.md). Кандидаты, не ранжированный список:

- sherpa-onnx v2.0.3 (release commit `38016c6e0622e90bf417c35e8b47e0eb805af417`) + русский streaming T-one 2025-09-08, 8kHz, Apache-2.0; offline Zipformer как отдельная architecture, не скрытая замена.
- whisper.cpp v1.9.6 (release commit `96ec4d9823e9d0211944172da35f9f29134af990`) + multilingual Base Q5_1, MIT. Не использовать `.en`, не называть оконное повторное распознавание настоящим streaming. Нужен overlap assembler.
- Vosk v0.3.50 + small-ru-0.22 как равноправное локальное семейство.
- GigaAM v3, Multilingual и streaming path текущего HEAD; Android-compatible ONNX зависит от frontend, graph IO и decoder, не от расширения файла. MIT upstream, совместимость пакетов ещё не доказана.
- System Android/Google и on-device профили при реальной availability; обычный system service не гарантирует offline или непрерывные10мин, ownership аудио проверить отдельно.

Решение C по одному русскому корпусу и десятиминутным прогонам: ошибки слов/сущностей, loss/duplication stable events, p50/p95 commit и reveal отдельно, backlog/RTF, peak RAM/нагрев/батарея. Порог WER и компромиссы latency выбирает владелец по результатам; чужие benchmark не заменяют тест TECNO. C формирует проверенный каталог/capabilities, а не зашивает единственного победителя. Непроходящий профиль не включает облако или другую модель автоматически. Network STT — только явный отдельно настроенный профиль с согласием на отправку аудио.

Capture/decoder/storage/UI независимы. Partial заменяет только ephemeral tail, Final сохраняется once по session/utterance/sequence, accepted текст не переписывается. Сохранение аудио по выбору; segment timestamps не обещают точные char timestamps. Download только действием пользователя, model version+byte count+SHA256, staged verification→atomic ready. Веса не в Git/APK.

## CI и versions

UX-прототип не включает JNI/Room/network. Кандидат первой сборки: compile/target36, min26, AGP9.5.1, Gradle9.6.0, JDK17, BOM2026.11.01; Kotlin/compiler выравниваются явно, proposed2.4.21. AGP POM по умолчанию тянет Kotlin2.2.10 — совместимость нового compiler ещё не доказана. Room2.8.5/KSP2.3.14 — отдельная будущая gate, не часть B. NDK28.2.13676358 — только с JNI этапа3. Native libs и упаковку проверить на 16 KB, даже если upstream examples используют старый NDK.

Сборка/lint/JVM/instrumentation — GitHub-hosted Linux, не VPS. До первого запуска проверить остаток включённого compute/storage и исключить несогласованный перерасход; настройки бюджета не менять автоматически. Manual first, timeout/concurrency, pinned actions/checksums, минимальные permissions, синтетические fixtures, no secrets/audio в logs. Exact SHA→CI result→APK checksum→установка без ПК. Отдельная подпись для сохраняющих данные обновлений согласуется до распространения. Ни платного API smoke test, ни Actions в этом исследовании нет.

## Альтернативы

Серверный Whisper и cloud provider не выбираются обязательным ядром: локальный режим независим. Как явные необязательные профили внешние OpenAI-compatible transcription и Yandex SpeechKit исследованы по Дополнению01, конкретное включение в v1 решает A. Fork готового app не даёт нужного assembler и защиты текста автоматически. Нельзя экономить на проверке потерь/дубликатов ради красивой анимации; нельзя ради CI установить toolchain на рабочий VPS.

## Открытые пункты

Модель sherpa-conversion archive ещё не скачана/не хэширована; хэш исходного HF T-one не равен хэшу конвертированного пакета. Реальные AAR/.so зависимости и notices проверить перед включением. Итоговые APK/RAM/latency/phone ABI/page size неизвестны. CI limits/budget и signing не согласованы. A разрешает только объём ADR-0001, не выполнение этого STT spike.

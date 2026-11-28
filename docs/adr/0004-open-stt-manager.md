# ADR-0004 — Открытый менеджер STT: adapter / model / profile

Дата: 2026-11-28. Статус: **Proposed**, обязательное направление задано [ADDENDUM-01](../ADDENDUM-01.md); точный объём адаптеров A ещё не утверждён.

## Контекст

Пользователь требует максимальную кастомизацию: добавлять, удалять, импортировать и выбирать STT-модели/сервисы. Никакая модель, в том числе GigaAM или Whisper, заранее не приоритетна. Нельзя интерпретировать раннее исследование как разрешение зашить единственный engine или объявить «любой ONNX/GGUF» совместимым. Первичные источники, актуальные GigaAM v3/Multilingual/streaming source, Android/system и network API исследованы в [stt-customization.md](../stt-customization.md); общий план — [research.md](../research.md).

## Предложение

1. Встроенный доверенный adapter/runtime код, декларативный ModelPackage с architectureId/file set и пользовательский SttProfile разделены. Editor/animation/storage получают единый поток Partial/Final/Error и не зависят от выбранного engine. Session фиксирует версии профиля/adapter/model до завершения.
2. Локальный менеджер: каталог/установленные, SAF import, explicit HTTPS user URL, test sample, update/delete/activate, совместимость/язык/размер/лицензия/resources/режим. Выбранный профиль сохраняется после restart. Новая совместимая модель добавляется без пересборки APK; новая архитектура/decoder требует нового встроенного adapter и обновления APK.
3. Manifest содержит schemaVersion, modelId/packageVersion, adapterId/architecture/runtime constraints, роли и exact size/hash каждого файла и tokenizer, audio/decode параметры, language/capabilities/streaming/timestamps/normalization, license/provenance/resources. Unknown resources не заменяются выдуманными цифрами. Package не исполняет код, не подгружает custom native ops.
4. Import/download идёт в bounded staging: schema/file-set/path/size/hash/license/graph IO checks → sample test → atomic Ready. Отказ/cancel/OOM не меняет документ и прежнюю установку. Не выполнять Python/pickle/HF remote code. Пользовательский hash проверяет целостность, не гарантирует подлинность.
5. Смену active profile/model не делать посреди записи: stop/flush/persist, явный выбор, следующий сеанс. При удалении активного запросить другое решение; ни ошибки, ни restart не включают другой engine/облако скрытно. Удаление модели не удаляет документы/историю/аудио.
6. Android SpeechRecognizer — предусмотренный adapter: system default/Google availability отдельно от on-device availability. Main-thread API lifecycle, language/support checks, короткие sessions и optional external audio исследовать. OS-managed модели не обещать физически удалять. Если service сам владеет mic, показать отсутствие app-owned audio/timestamps, не запускать параллельно AudioRecord ради ложной гарантии STT-05.
7. Network STT отдельно от корректора. OpenAI-compatible multipart transcription и Yandex SpeechKit gRPC — разные протоколы/adapter config. Явный audio-sharing consent и credentialRef; отсутствует автоматический online fallback. Локальный профиль работает полностью без сети. Количество cloud adapters v1 согласует A; их отсутствие не блокирует локальное использование.
8. Каталог содержит только подтверждённые compatible packages; пока все записи исследовательские, ни одна не проверена в Voice Author. Whisper, GigaAM, sherpa-модели, Vosk проходят одинаковый корпус/ресурсные тесты. Порядок списка не приоритет.

## Альтернативы и последствия

- Единственная модель плюс dropdown названия: не отвечает дополнению, отвергнуто.
- Выполнение скачанного plugin/Python или загрузка любой .so: риск и несовместимость; не принимается.
- Универсальная ONNX import без graph/frontend/decoder contract: технически недостоверна; Unsupported честнее потери текста.
- System offline flag как гарантия Google-local: недостоверно, нужны availability и device/network tests.
- Автоматический cloud fallback: нарушает согласие и может создавать расходы, отвергнуто.

Менеджер увеличивает scope и security/test matrix: baseline spikes 7–15 рабочих дней, manager/import ещё6–12 с оговорками research. Эти диапазоны не дата и не бюджет. Тесты ADD-T01…08 обязательны вместе с T-01…10; минимум2 профиля/модели, импорт в тот же APK, invalid package/cancel/delete/restart/system unavailable/offline/no silent audio upload.

## На A

Предложено обсудить четыре семейства встроенных адаптеров v1: system, whisper.cpp, sherpa-onnx, Vosk; конкретные architecture/package entries и статус GigaAM зависят от C, не от чужих бенчмарков. Точное число/пакеты и наличие cloud adapters утверждает владелец. На этом шаге предлагается разрешить только изолированный UX/animation prototype ADR-0001 с fake профилями; реальные STT/import/system/cloud не реализуются до отдельного разрешения соответствующих этапов.

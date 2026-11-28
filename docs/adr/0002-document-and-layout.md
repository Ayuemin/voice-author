# ADR-0002 — Canonical Markdown, защита диапазонов, layout-driven presentation

Дата: 2026-11-28. Статус: **Proposed; A не утверждена**.

## Контекст и источники

ED-01…08, HIS-01…06, API-02…05, ANI-02…08. Проверенные Android text/layout API и сравнение редакторов: [research §§4–6](../research.md). Схема там — предложение, а не готовая БД. ТЗ не меняется.

## Предложение

1. Единственный логический документ — ordered segments Markdown. Preview производный и не редактируется независимо. BasicTextField/TextFieldState первым, Android EditText/Markwon fallback при провале IME. WYSIWYG отложить до доказанного round-trip, не обещать его в первой демонстрации.
2. Источники диктовки immutable; current сегменты имеют stable IDs, origin/status/revision. Manual input разбивает runs и становится protected; split/merge сохраняет lineage и audio refs. Защита не означает запрет пользователю редактировать свой текст — она запрещает автоматическую коррекцию.
3. Anchors локальны сегменту и его revision, диапазоны полуоткрытые UTF-16 с grapheme-boundary checks и affinity на вставках. Не хранить только абсолютный offset целого документа. При удалении/конфликте anchor становится stale.
4. Single-writer document actor последовательно применяет команды editor/STT/correction/restore. Room2.8.5 — кандидат durable storage на этапе4, audio вне БД. Snapshot содержит текст+метаданные, immutable history не уничтожается restore. Undo/redo мелкого редактирования отдельно.
5. Перед correction — checkpoint и target snapshot с revisions/hashes/protection. В ответе разрешены только отправленные targets. Проверка JSON, lexical diff/чисел/ссылок/ручных ranges перед атомарным commit. Изменение нового хвоста не конфликт, правка цели — конфликт всего запроса; неизвестные операции/дубли не применяются. Недостаточность смысловой проверки приводит к review или сохранению оригинала.
6. Canonical commit/сохранение не ждут молоточка. Presentation queue содержит ссылки на committed графемы и layout generation. Geometry от фактического text layout, а не от длины строки или процента. Один frame clock для contact/reveal; пробел без удара, wrap с return. Font/insets/scroll changes инвалидируют цель.
7. IME buffer не задерживать ради декора. Сначала доказать маскирование только committed графем без поломки selection/composition, одинаковое shaping/переносы. Если не получается — остановить и согласовать fallback, не объявлять произвольный overlay точной синхронизацией.

## Альтернативы

- Два editable source/rich документа: риск рассинхронизации и защиты, отвергнуто ED-01.
- Rich editor с преобразованием Markdown туда-обратно: риски нормализации байтов и anchors; проверить позже.
- Абсолютные смещения + только global revision: либо неверные замены, либо любой новый tail блокирует корректный ответ. Segment revisions точнее.
- Настоящий Git на телефоне: лишний слой, не требуется HIS-01. Простые полные snapshots для коротких документов проверить по размеру.
- GIF/таймер/фиксированная ширина букв: не синхронизируется с layout и IME, против ANI-03/04.
- Текст существует только в animation buffer: потеря при rotation/crash, отвергнуто.

## Последствия и проверки

Сложнее модель anchors и history, зато защита проверяется программно. Главный риск — IME и presentation layout; главный риск хранения — split/merge/audio provenance и атомарность файлов с БД. Проверки T-02…07 и T-09 из research §9 обязательны. До C нет измеренной latency, до D нет доказанной crash recovery, до E нет доказанного сохранения авторской лексики. Объём backup/retention не согласован; автоматической очистки аудио/истории нет.

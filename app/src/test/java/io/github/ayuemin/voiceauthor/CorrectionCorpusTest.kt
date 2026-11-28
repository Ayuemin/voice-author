package io.github.ayuemin.voiceauthor

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

@RunWith(Parameterized::class)
class CorrectionCorpusTest(private val source: String, private val proposed: String, private val expected: Boolean) {
    @Test fun lexicalSafetyIsFailClosed() { assertEquals("$source → $proposed", expected, CorrectionPolicy.safe(source, proposed)) }
    companion object {
        @JvmStatic @Parameterized.Parameters(name = "{index}: {0}") fun cases(): List<Array<Any>> {
            val preserved = listOf(
                "Получился такой сплошняковый текст", "Прога оказалась толковой", "Не особо-то оно и нужно",
                "Ну и что тут такого?", "Hermes и Obsidian", "У меня 1,33 га", "На VPS 4 ГБ", "Поковыряться в коде",
                "Оторви и выбрось", "Вот именно это", "Ну да, конечно", "Да нет же", "Это чертовски странно",
                "Да пошёл ты", "Это хрень", "Я, я, я попробовал запустить", "В 2026 году", "Модель GigaAM-v3",
                "Первая мысль. Вторая мысль", "Не менять название", "Слово ёжик", "ё и й", "Первое — проверь", "CPU arm64",
                "**Прога**", "[ссылка](https://example.org/a)", "`rm -rf` это пример", "## Что меня удивило", "- Первый\n  - Вложенный",
                "<!-- Проверить факт -->", "Эй, приятель!", "Значит, так", "Версия 0.22", "Контакт: test@example.org"
            )
            val rows = preserved.map { arrayOf<Any>(it, it, true) }.toMutableList()
            rows += arrayOf<Any>("прога оказалась толковой", "Прога оказалась толковой.", true)
            rows += arrayOf<Any>("прога оказалась толковой", "Приложение оказалось хорошим.", false)
            rows += arrayOf<Any>("У меня 1,33 га", "У меня 133 га", false)
            rows += arrayOf<Any>("Ну и что тут такого?", "И что тут такого?", false)
            rows += arrayOf<Any>("Я, я, я попробовал", "Я попробовал", false)
            rows += arrayOf<Any>("## Что меня удивило", "## Что меня удивило!", false)
            rows += arrayOf<Any>("[ссылка](https://example.org/a)", "[ссылка](https://example.org/b)", false)
            rows += arrayOf<Any>("Hermes и Obsidian", "hermes и obsidian", false)
            rows += arrayOf<Any>("Не особо-то оно и нужно", "Не особо то оно и нужно", false)
            rows += arrayOf<Any>("это хрень", "это ерунда", false)
            return rows
        }
    }
}

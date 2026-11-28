package app.ocmobile.data

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * English, Spanish and Russian. The app is written in English; texts shown through [t] are looked
 * up in i18n/es.tsv or i18n/ru.tsv (English, tab, translation), and phrases with numbers or names
 * go through the patterns below. A text without a translation stays English.
 */
object I18n {
    /** "system", "en", "es" or "ru". Changing it repaints every text at once. */
    var lang by mutableStateOf("system")

    val ru: Boolean get() = lang == "ru" || (lang == "system" && java.util.Locale.getDefault().language == "ru")
    val es: Boolean get() = lang == "es" || (lang == "system" && java.util.Locale.getDefault().language == "es")

    private fun load(name: String): Map<String, String> = runCatching {
        open(name).bufferedReader().readLines()
    }.getOrDefault(emptyList()).mapNotNull { l ->
        val i = l.indexOf('\t'); if (i <= 0) null else l.substring(0, i) to l.substring(i + 1)
    }.toMap()

    private val dictRu: Map<String, String> by lazy { load("i18n/ru.tsv") }
    private val dictEs: Map<String, String> by lazy { load("i18n/es.tsv") }

    private fun open(name: String): java.io.InputStream = app.ocmobile.Graph.app.assets.open(name)

    private val patternsRu = listOf(
        "Read (.+)" to "Прочитал $1", "Edited (.+)" to "Изменил $1", "Wrote (.+)" to "Записал $1",
        "Searched for (.+)" to "Искал $1", "Opened (.+)" to "Открыл $1", "Frees up in (.+)" to "Освободится через $1",
        "Imported (\\d+) notes into memory" to "В память добавлено заметок: $1", "Saved to (.+)" to "Сохранено в $1",
        "Couldn't import: (.+)" to "Не получилось импортировать: $1", "Couldn't save: (.+)" to "Не получилось сохранить: $1",
        "Updated to v(.+)" to "Обновлено до v$1", "(v\\S+) is out" to "Вышла $1",
        "(\\d+) helpers?" to "Помощников: $1", "(\\d+) on" to "$1 вкл.", "(\\d+) facts on (\\d+) shelves" to "$1 фактов на $2 полках",
        "level (\\d+)  ·  best (\\d+)" to "уровень $1  ·  рекорд $2", "best (\\d+)(.*)" to "рекорд $1$2", "rally (\\d+)" to "розыгрыш $1",
        "Working on (\\d+) chats?" to "В работе чатов: $1", "Yes! (\\d+) in a row" to "Да! $1 подряд",
        "Oops\\. That was (\\d+)\\. Tap to try again\\." to "Ой. Было $1. Нажми, чтобы ещё раз.",
        "(\\d+) min" to "$1 мин", "(\\d+) hr (\\d+) min" to "$1 ч $2 мин", "(\\d+) d (\\d+) hr" to "$1 д $2 ч",
        "Go on with (.+)" to "Продолжить на $1",
        "Version (.+)" to "Версия $1", "OpenCode (\\S+) is kept" to "Сохранена OpenCode $1", "OpenCode updated to (.+)" to "OpenCode обновлён до $1",
        "Downloading OpenCode (\\S+)…" to "Скачиваю OpenCode $1…", "OpenCode (\\S+) is waiting for the chats to finish" to "OpenCode $1 ждёт, пока чаты закончат работу",
        "Testing OpenCode (\\S+)…" to "Проверяю OpenCode $1…", "Switching to OpenCode (\\S+)…" to "Переключаюсь на OpenCode $1…", "Going back to OpenCode (\\S+)…" to "Возвращаю OpenCode $1…",
        "OpenCode (\\S+) stays off: (.+)" to "OpenCode $1 не включена: $2", "OpenCode (\\S+) did not start, back on the previous one: (.+)" to "OpenCode $1 не запустилась, вернул прошлую: $2",
        "Could not update OpenCode: (.+)" to "Не получилось обновить OpenCode: $1", "Could not go back: (.+)" to "Не получилось вернуть: $1",
        "it reports version (.+)" to "она называет себя версией $1", "its API changed \\(the app speaks OpenCode (.+)\\)" to "у неё другой API (приложение работает с OpenCode $1)",
        "the server did not answer(.*)" to "сервер не ответил$1",
        "(\\d+)% of the 5-hour limit is used\\. Free models keep working when it runs out\\." to "Потрачено $1% пятичасового лимита. Когда он кончится, бесплатные модели продолжат работать.",
        "(\\d+)% of the weekly limit is used\\. Free models keep working when it runs out\\." to "Потрачено $1% недельного лимита. Когда он кончится, бесплатные модели продолжат работать.",
        "(\\d+)% of the monthly limit is used\\. Free models keep working when it runs out\\." to "Потрачено $1% месячного лимита. Когда он кончится, бесплатные модели продолжат работать.",
        "Today (.+)" to "Сегодня $1", "14 days (.+)" to "За 14 дней $1", "Last 14 days (.+)" to "За 14 дней $1",
    ).map { (a, b) -> Regex("^$a$") to b }

    private val patternsEs = listOf(
        "Read (.+)" to "Leído $1", "Edited (.+)" to "Editado $1", "Wrote (.+)" to "Escrito $1",
        "Searched for (.+)" to "Buscado $1", "Opened (.+)" to "Abierto $1", "Saved to (.+)" to "Guardado en $1",
        "Updated to v(.+)" to "Actualizado a v$1", "(v\\S+) is out" to "Ya está $1",
        "(\\d+) helpers?" to "Ayudantes: $1", "(\\d+) facts on (\\d+) shelves" to "$1 datos en $2 estanterías",
        "(\\d+) min" to "$1 min", "(\\d+) hr (\\d+) min" to "$1 h $2 min",
        "Working on (\\d+) chats?" to "Trabajando en $1 chats", "Go on with (.+)" to "Continuar con $1",
        "Version (.+)" to "Versión $1", "OpenCode (\\S+) is kept" to "Se conserva OpenCode $1",
        "OpenCode updated to (.+)" to "OpenCode actualizado a $1",
        "Reconnecting to (.+)" to "Reconectando con $1", "Downloading… (\\d+)%" to "Descargando… $1%",
        "Show all (\\d+) lines" to "Mostrar las $1 líneas", "(\\d+) lines" to "$1 líneas",
        "Can't open (.+)" to "No se puede abrir $1", "(\\d+) pages" to "$1 páginas",
        "OpenCode is (.+)…" to "OpenCode está $1…", "(v\\S+) is out" to "Ya está $1",
        "Opening the installer…" to "Abriendo el instalador…", "Next attempt in (.+)" to "Próximo intento en $1",
        "Allow (.+)\\?" to "¿Permitir $1?", "Ask (.+) for help\\?" to "¿Pedir ayuda a $1?",
        "Sign in with (.+) in your browser" to "Inicia sesión con $1 en tu navegador", "(.+) connected" to "$1 conectado",
        "Open (.+) again" to "Abrir $1 de nuevo", "Today (.+)" to "Hoy $1", "14 days (.+)" to "14 días $1",
        "This PDF can't be opened: (.+)" to "Este PDF no se puede abrir: $1",
        "Petted (\\d+) (.+)" to "Acariciado $1 $2", "1. Sign in on (.+)" to "1. Inicia sesión en $1",
        "Ubuntu 24\\.04 \\(proot\\) · 127\\.0\\.0\\.1:(\\d+)" to "Ubuntu 24.04 (proot) · 127.0.0.1:$1",
        "best (\\d+)  ·  (.+)" to "mejor $1 · $2", "(\\d+) pages" to "$1 páginas",
        "Edited (.+) · \\+(\\d+) −(\\d+)" to "Editado $1 · +$2 −$3",
        "1 tool used ›" to "1 herramienta utilizada ›", "(\\d+) tools used ›" to "$1 herramientas utilizadas ›",
    ).map { (a, b) -> Regex("^$a$") to b }

    private val cache = object : LinkedHashMap<String, String>(256, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, String>) = size > 3000
    }

    /** [s] in the chosen language; the cache key includes the language so switches repaint at once. */
    fun t(s: String): String {
        if (s.length < 2 || !(ru || es)) return s
        val key = lang + "|" + s
        synchronized(cache) { cache[key]?.let { return it } }
        val dict = if (ru) dictRu else dictEs
        val patterns = if (ru) patternsRu else patternsEs
        dict[s]?.let { return it }
        val translated = patterns.firstNotNullOfOrNull { (re, to) ->
            re.find(s)?.let { m -> re.replace(s, to).takeIf { m.value.isNotEmpty() } }
        } ?: s
        synchronized(cache) { cache[key] = translated }
        return translated
    }
}

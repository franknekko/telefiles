package app.telefiles

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.io.File

/**
 * Automatic translation like in Telegram: posts in the languages you chose ("aus") are shown in your language ("in");
 * everything else stays as it is. The language of a post is recognised on the phone (letters and common words), the
 * translation comes from Telegram (TDLib translateMessageText) and is kept on the phone.
 */
object Translate {
    val languages = listOf("ru" to tr("Russisch"), "uk" to tr("Ukrainisch"), "en" to tr("Englisch"), "de" to tr("Deutsch"), "pl" to tr("Polnisch"))
    private val fromNames = mapOf("ru" to tr("dem Russischen"), "uk" to tr("dem Ukrainischen"), "en" to tr("dem Englischen"), "de" to tr("dem Deutschen"), "pl" to tr("dem Polnischen"))
    fun name(code: String) = languages.firstOrNull { it.first == code }?.second ?: code
    fun fromName(code: String) = fromNames[code] ?: code

    private val prefs get() = Repo.app.getSharedPreferences("telefiles", android.content.Context.MODE_PRIVATE)
    // (read on first use: never while the object is being made)
    private var fromState: MutableState<Set<String>>? = null
    private var toState: MutableState<String>? = null
    private fun fromRef(): MutableState<Set<String>> = fromState ?: mutableStateOf(runCatching {
        prefs.getStringSet("translate_from", null)?.toSet() ?: (if (!prefs.getString("translate_ru_to", "").isNullOrEmpty()) setOf("ru") else emptySet())
    }.getOrDefault(emptySet())).also { fromState = it }
    private fun toRef(): MutableState<String> = toState ?: mutableStateOf(runCatching {
        prefs.getString("translate_to", null) ?: prefs.getString("translate_ru_to", "")?.takeIf { it.isNotEmpty() } ?: "uk"
    }.getOrDefault("uk")).also { toState = it }
    /** The languages that are translated (empty = off). */
    var from: Set<String>
        get() = fromRef().value
        set(v) { fromRef().value = v; runCatching { prefs.edit().putStringSet("translate_from", v).apply() } }
    /** The language they are translated into. */
    var target: String
        get() = toRef().value
        set(v) { toRef().value = v; from = from - v; runCatching { prefs.edit().putString("translate_to", v).apply() } }
    val on get() = from.isNotEmpty()
    fun summary() = if (!on) "aus" else from.joinToString(", ") { name(it) } + " → " + name(target)

    private val de = setOf("der", "die", "das", "und", "ist", "nicht", "ein", "eine", "ich", "mit", "für", "auf", "sie", "es", "zu", "den", "von", "wir", "auch", "sich")
    private val en = setOf("the", "and", "is", "are", "of", "to", "in", "that", "it", "for", "with", "you", "this", "on", "was", "be", "have", "not", "they", "we")
    /** The language of a text: "ru", "uk", "en", "de", "pl", or null when it is not clear. */
    fun detect(t: String): String? {
        var cyr = 0; var lat = 0; var ru = 0; var ua = 0; var pl = 0; var um = 0
        for (ch in t.lowercase()) {
            if (ch in 'а'..'я' || ch in "ёіїєґ") cyr++ else if (ch in 'a'..'z' || ch in "äöüßąćęłńóśźż") lat++
            if (ch in "ыэъё") ru++
            if (ch in "іїєґ") ua++
            if (ch in "ąćęłńśźż") pl++
            if (ch in "äöüß") um++
        }
        if (cyr >= 12 && cyr > lat) return when { ru > 0 && ru > ua * 3 -> "ru"; ua > 0 && ua >= ru -> "uk"; else -> null }
        if (lat < 15) return null
        if (pl >= 2) return "pl"
        val words = t.lowercase().split(Regex("[^\\p{L}]+"))
        val d = words.count { it in de } + um; val e = words.count { it in en }
        return when { d >= 2 && d > e -> "de"; e >= 2 && e > d -> "en"; else -> null }
    }

    // translations kept on the phone: "<lang>|<chat>:<msg>" -> text
    private val file get() = File(Repo.app.filesDir, "translations.json")
    private var cache: LinkedHashMap<String, String>? = null
    private fun c(): LinkedHashMap<String, String> = cache ?: LinkedHashMap<String, String>().also { m ->
        runCatching { val o = org.json.JSONObject(file.readText()); o.keys().forEach { k -> m[k] = o.getString(k) } }
        cache = m
    }
    private fun save() { runCatching { val m = c(); while (m.size > 3000) m.remove(m.keys.first()); val o = org.json.JSONObject(); m.forEach { (k, v) -> o.put(k, v) }; file.writeText(o.toString()) } }

    private fun textMessage(item: Item): J? = item.messages.firstOrNull { m -> val ct = m.d("content"); !(ct?.d("text")?.s("text") ?: ct?.d("caption")?.s("text")).isNullOrBlank() }

    /** Already translated (shown at once, without waiting). */
    fun cached(item: Item, text: String): String? {
        if (!on || detect(text)?.let { it in from && it != target } != true) return null
        val m = textMessage(item) ?: return null
        return synchronized(this) { c()["$target|${item.chatId}:${m.i("id")}"] }
    }

    /** The post in your language when it is in one of the chosen languages; otherwise null (show it as it is). */
    suspend fun of(item: Item, text: String): String? {
        val to = target
        val lang = detect(text) ?: return null
        if (!on || lang !in from || lang == to) return null
        val m = textMessage(item) ?: return null
        val k = "$to|${item.chatId}:${m.i("id")}"
        synchronized(this) { c()[k] }?.let { return it }
        var r = TdClient.call(req("@type" to "translateMessageText", "chat_id" to item.chatId, "message_id" to m.i("id"), "to_language_code" to to))
        if (r.type == "error") r = TdClient.call(req("@type" to "translateText", "text" to req("@type" to "formattedText", "text" to text, "entities" to emptyList<Any>()), "to_language_code" to to))
        val out = r.s("text")?.takeIf { r.type == "formattedText" && it.isNotBlank() } ?: return null
        synchronized(this) { c()[k] = out; save() }
        return out
    }
}

/** The choice: which languages are translated, and into which one (in the feed's menu and in the settings). */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TranslateSetting(modifier: Modifier = Modifier, side: androidx.compose.ui.unit.Dp = 20.dp) {
    Column(modifier.fillMaxWidth().padding(horizontal = side, vertical = 8.dp)) {
        Text(tr("Übersetzen aus"), style = MaterialTheme.typography.titleSmall)
        Text(tr("Beiträge in diesen Sprachen erscheinen übersetzt. Keine gewählt = aus."), Modifier.padding(top = 2.dp),
            color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        FlowRow(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Translate.languages.filter { it.first != Translate.target }.forEach { (code, label) ->
                val on = code in Translate.from
                GlassChip(label, on) { Translate.from = if (on) Translate.from - code else Translate.from + code }
            }
        }
        Text(tr("Übersetzen in"), Modifier.padding(top = 16.dp), style = MaterialTheme.typography.titleSmall)
        FlowRow(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Translate.languages.forEach { (code, label) -> GlassChip(label, Translate.target == code) { Translate.target = code } }
        }
        Text(tr("Ein Tipp auf „Original“ im Beitrag zeigt den ursprünglichen Text."), Modifier.padding(top = 12.dp),
            color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
    }
}

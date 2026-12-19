package app.telefiles

import android.content.Context
import android.content.Intent
import org.json.JSONObject
import java.util.Locale

/**
 * Languages: the German text is the key, the English one comes from assets/lang/en.json (missing ones stay German).
 * The phone's language decides (German → German, anything else → English) unless one is chosen in the settings.
 * Loaded in TelefilesApp.onCreate, before anything shows text.
 */
object I18n {
    val langs = listOf("de" to "Deutsch", "en" to "English")
    @Volatile var lang = "de"; private set
    @Volatile private var dict: Map<String, String> = emptyMap()
    /** For dates and numbers. */
    val locale: Locale get() = if (lang == "en") Locale.ENGLISH else Locale.GERMAN
    fun get(de: String) = dict[de] ?: de

    fun load(ctx: Context) {
        val saved = ctx.getSharedPreferences("telefiles", Context.MODE_PRIVATE).getString("lang", null)
        lang = saved?.takeIf { s -> langs.any { it.first == s } } ?: if (Locale.getDefault().language == "de") "de" else "en"
        dict = if (lang == "de") emptyMap() else runCatching {
            val o = JSONObject(ctx.assets.open("lang/$lang.json").bufferedReader().use { it.readText() })
            o.keys().asSequence().associateWith { o.getString(it) }
        }.getOrDefault(emptyMap())
    }

    /** Saves the choice and starts the app anew, so every text (also those already kept in memory) is in the new language. */
    fun choose(ctx: Context, l: String) {
        if (l == lang) return
        ctx.getSharedPreferences("telefiles", Context.MODE_PRIVATE).edit().putString("lang", l).commit()
        ctx.packageManager.getLaunchIntentForPackage(ctx.packageName)?.let { ctx.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) }
        Runtime.getRuntime().exit(0)
    }
}

private val slot = Regex("\\{(\\d+)\\}")
/** tr("{0} Dateien", n): the text in the chosen language, {0} {1} … filled in. */
fun tr(de: String, vararg a: Any?): String {
    val s = I18n.get(de)
    return if (a.isEmpty()) s else slot.replace(s) { m -> m.groupValues[1].toInt().let { if (it < a.size) a[it].toString() else m.value } }
}

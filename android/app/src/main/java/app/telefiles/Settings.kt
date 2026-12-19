package app.telefiles

import kotlin.math.roundToInt

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import android.text.format.Formatter

/** Cache limits, applied through TDLib's optimizeStorage. */
object CacheSettings {
    private val prefs get() = Repo.app.getSharedPreferences("telefiles", Context.MODE_PRIVATE)
    val sizeOptions = listOf("5 GB" to 5L * 1024 * 1024 * 1024, "16 GB" to 16L * 1024 * 1024 * 1024, "32 GB" to 32L * 1024 * 1024 * 1024, tr("Kein Limit") to -1L)
    val ttlOptions = listOf(tr("Niemals") to -1, tr("2 Tage") to 2 * 86400, tr("1 Woche") to 7 * 86400, tr("1 Monat") to 30 * 86400)
    var maxSize by mutableStateOf(5L * 1024 * 1024 * 1024)
    var ttl by mutableStateOf(7 * 86400)
    /** Files over 100 MB leave the cache earlier (-1 = like all others). */
    val bigOptions = listOf(tr("1 Tag") to 86400, tr("2 Tage") to 2 * 86400, tr("3 Tage") to 3 * 86400, tr("Wie andere Dateien") to -1)
    const val BIG_LIMIT = 100L * 1024 * 1024
    var bigTtl by mutableStateOf(86400)
    /** In WLAN the first 2 MB of videos on the screen are loaded in advance, so a tap starts them at once. */
    var preloadVideos by mutableStateOf(prefsSafe()?.getBoolean("preload_videos", true) ?: true)
    private fun prefsSafe() = runCatching { prefs }.getOrNull()
    fun setPreload(on: Boolean) { preloadVideos = on; prefs.edit().putBoolean("preload_videos", on).apply() }
    private var loaded = false

    private fun load() { if (loaded) return; loaded = true; maxSize = prefs.getLong("cache_max", 5L * 1024 * 1024 * 1024); ttl = prefs.getInt("cache_ttl", 7 * 86400); bigTtl = prefs.getInt("cache_big_ttl", 86400) }
    fun ensureLoaded() = load()

    fun set(size: Long = maxSize, t: Int = ttl, big: Int = bigTtl) {
        maxSize = size; ttl = t; bigTtl = big
        prefs.edit().putLong("cache_max", size).putInt("cache_ttl", t).putInt("cache_big_ttl", big).apply()
        apply()
    }

    /** Big cached files (over 100 MB) are removed from the device once they are older than [bigTtl]; younger than 10 minutes is never touched. */
    private fun trimBig() {
        if (bigTtl < 0) return
        val now = System.currentTimeMillis()
        val cutoff = now - bigTtl * 1000L
        val root = java.io.File(Repo.app.filesDir, "tdfiles")
        for (sub in listOf("documents", "videos", "video_notes", "animations", "audio", "voice", "music")) {
            java.io.File(root, sub).listFiles()?.forEach { f ->
                if (f.isFile && f.length() > BIG_LIMIT && f.lastModified() < cutoff && now - f.lastModified() > 600_000L) runCatching { f.delete() }
            }
        }
    }

    fun apply() {
        load()
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch { runCatching { trimBig() } }
        if (maxSize < 0 && ttl < 0) return
        optimize(maxSize, ttl)
    }

    private fun optimize(size: Long, ttlSec: Int) {
        TdClient.send(req("@type" to "optimizeStorage", "size" to size, "ttl" to ttlSec, "count" to -1, "immunity_delay" to 600,
            "file_types" to emptyList<Any>(), "chat_ids" to emptyList<Long>(), "exclude_chat_ids" to emptyList<Long>(),
            "return_deleted_file_statistics" to false, "chat_limit" to 0))
    }

    suspend fun clear() {
        Repo.forgetPaths()
        TdClient.call(req("@type" to "optimizeStorage", "size" to 0, "ttl" to 0, "count" to 0, "immunity_delay" to 60,
            "file_types" to emptyList<Any>(), "chat_ids" to emptyList<Long>(), "exclude_chat_ids" to emptyList<Long>(),
            "return_deleted_file_statistics" to false, "chat_limit" to 0))
    }

    /** category name -> bytes */
    suspend fun stats(): LinkedHashMap<String, Long> {
        val out = linkedMapOf(tr("Dateien") to 0L, tr("Videos") to 0L, tr("Musik") to 0L, tr("Bilder") to 0L, tr("Andere") to 0L)
        val r = TdClient.call(req("@type" to "getStorageStatistics", "chat_limit" to 0))
        for (chat in r.a("by_chat")) for (t in chat.a("by_file_type")) {
            val sz = t.i("size")
            val key = when (t.d("file_type")?.type) {
                "fileTypeDocument" -> tr("Dateien")
                "fileTypeVideo", "fileTypeVideoNote", "fileTypeAnimation" -> tr("Videos")
                "fileTypeAudio", "fileTypeVoiceNote" -> tr("Musik")
                "fileTypePhoto", "fileTypeSticker", "fileTypeThumbnail", "fileTypeProfilePhoto", "fileTypeWallpaper", "fileTypePhotoStory" -> tr("Bilder")
                else -> tr("Andere")
            }
            out[key] = out.getValue(key) + sz
        }
        return out
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsOverlay(page: String, onNav: (String?) -> Unit) {
    BackHandler { onNav(if (page == "cache") "settings" else null) }
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton({ onNav(if (page == "cache") "settings" else null) }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, tr("Zurück")) }
                Text(if (page == "cache") tr("Speicherverbrauch") else if (page == "zip") tr("ZIP-Dateien optimieren") else tr("Einstellungen"), style = MaterialTheme.typography.titleLarge)
            }
            if (page == "settings") {
                ListItem(headlineContent = { Text(tr("Speicherverbrauch")) }, supportingContent = { Text(tr("Cache leeren und Limits")) },
                    leadingContent = { Icon(Icons.Filled.Storage, null) }, modifier = Modifier.clickable { onNav("cache") })
            } else if (page == "zip") ZipOptimizerPage() else CachePage()
            if (page == "settings") TextSizeSetting()
            if (page == "settings") LanguageSetting()
            if (page == "settings") TranslateSetting()
            if (page == "settings") {
                ListItem(headlineContent = { Text(tr("Rundgang wiederholen")) }, supportingContent = { Text(tr("Kurze Einführung mit Übungen")) },
                    leadingContent = { Icon(Icons.Filled.School, null) }, modifier = Modifier.clickable { Repo.tutorialOpen = true })
            }
            if (page == "settings") {
                val vctx = androidx.compose.ui.platform.LocalContext.current
                val ver = remember { runCatching { vctx.packageManager.getPackageInfo(vctx.packageName, 0).versionName }.getOrNull() ?: "?" }
                ListItem(headlineContent = { Text("Version") }, supportingContent = { Text(ver) }, leadingContent = { Icon(Icons.Filled.Info, null) })
            }
        }
    }
}

@Composable
private fun CachePage() {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    var stats by remember { mutableStateOf<Map<String, Long>?>(null) }
    var clearing by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { CacheSettings.ensureLoaded(); stats = runCatching { CacheSettings.stats() }.getOrNull() }
    val colors = mapOf(tr("Dateien") to Color(0xFF4CAF50), tr("Videos") to Color(0xFF2196F3), tr("Musik") to Color(0xFF9C27B0), tr("Bilder") to Color(0xFF03A9F4), tr("Andere") to Color(0xFFFF9800))
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp)) {
        val total = stats?.values?.sum() ?: 0L
        Text(if (stats == null) tr("Wird berechnet…") else Formatter.formatFileSize(ctx, total), style = MaterialTheme.typography.headlineMedium)
        Spacer(Modifier.height(12.dp))
        stats?.forEach { (k, v) ->
            Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.CheckCircle, null, tint = colors[k] ?: Color.Gray)
                Spacer(Modifier.width(16.dp))
                Text(k, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                Text(Formatter.formatFileSize(ctx, v), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Spacer(Modifier.height(12.dp))
        Button({ clearing = true; scope.launch { runCatching { CacheSettings.clear() }; stats = runCatching { CacheSettings.stats() }.getOrNull(); clearing = false } },
            Modifier.fillMaxWidth().height(52.dp), enabled = !clearing) {
            Text(if (clearing) tr("Wird geleert…") else tr("Cache leeren {0}", if (stats != null) Formatter.formatFileSize(ctx, total) else "").trim())
        }
        Text(tr("Alle Medien bleiben in der Telegram-Cloud und können jederzeit wieder heruntergeladen werden."), Modifier.padding(vertical = 12.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)

        Text(tr("Zwischengespeicherte Medien automatisch entfernen"), style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 12.dp))
        Choice(CacheSettings.ttlOptions.map { it.first }, CacheSettings.ttlOptions.indexOfFirst { it.second == CacheSettings.ttl }.coerceAtLeast(0)) { CacheSettings.set(t = CacheSettings.ttlOptions[it].second) }
        Text(tr("Dateien, auf die du in diesem Zeitraum nicht zugegriffen hast, werden von diesem Gerät entfernt, um Speicherplatz zu sparen."), Modifier.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)

        Row(Modifier.fillMaxWidth().padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(tr("Videos im WLAN vorladen"), style = MaterialTheme.typography.titleSmall)
                Text(tr("Von Videos, die du in einer Liste siehst, wird im WLAN der Anfang (2 MB) vorab geladen – ein Tipp startet sie dann sofort. Sobald du etwas abspielst oder öffnest, pausiert das Vorladen."),
                    Modifier.padding(top = 4.dp, bottom = 8.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            }
            Spacer(Modifier.width(12.dp))
            Switch(CacheSettings.preloadVideos, { CacheSettings.setPreload(it) })
        }

        var directOn by remember { mutableStateOf(Direct.enabled) }
        Row(Modifier.fillMaxWidth().padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(tr("Direkt zwischen meinen Geräten senden"), style = MaterialTheme.typography.titleSmall)
                Text(if (!directOn) tr("Aus: Dateien gehen nur über Telegram.")
                    else if (Direct.peers > 0) tr("Verbunden mit {0} Gerät(en). Eine Datei, die du in einen Ordner legst, der auf dem anderen Gerät offline ist, geht gleichzeitig direkt dorthin und zu Telegram.", Direct.peers)
                    else tr("Kein anderes Gerät im Netz gefunden. Beide Geräte brauchen diese Version, dasselbe Konto und dasselbe WLAN.") + (Direct.status?.let { "\n$it" } ?: ""),
                    Modifier.padding(top = 4.dp, bottom = 8.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            }
            Spacer(Modifier.width(12.dp))
            Switch(directOn, { directOn = it; Direct.setEnabled(it) })
        }
        if (directOn) {
            val ctx = androidx.compose.ui.platform.LocalContext.current
            var bgOn by remember { mutableStateOf(DirectService.keepOn) }
            Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(tr("Im Hintergrund verbunden bleiben"), style = MaterialTheme.typography.titleSmall)
                    Text(if (bgOn) tr("An: eine stille Benachrichtigung hält die Verbindung, auch bei gesperrtem Bildschirm. Im WLAN bleiben dafür WLAN und Prozessor wach – das kostet etwas Akku.")
                        else tr("Aus: Dateien kommen nur direkt an, solange Telefiles offen ist."),
                        Modifier.padding(top = 4.dp, bottom = 8.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                }
                Spacer(Modifier.width(12.dp))
                Switch(bgOn, { bgOn = it; DirectService.setKeep(ctx, it) })
            }
        }

        Text(tr("Große Dateien (über 100 MB)"), style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 12.dp))
        Choice(CacheSettings.bigOptions.map { it.first }, CacheSettings.bigOptions.indexOfFirst { it.second == CacheSettings.bigTtl }.coerceAtLeast(0)) { CacheSettings.set(big = CacheSettings.bigOptions[it].second) }
        Text(tr("Große Dateien verschwinden früher vom Gerät als alle anderen. In Telegram bleiben sie erhalten."), Modifier.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)

        Text(tr("Maximale Cache-Größe"), style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 12.dp))
        Choice(CacheSettings.sizeOptions.map { it.first }, CacheSettings.sizeOptions.indexOfFirst { it.second == CacheSettings.maxSize }.coerceAtLeast(0)) { CacheSettings.set(size = CacheSettings.sizeOptions[it].second) }
        Text(tr("Wenn der Cache diese Größe überschreitet, werden die ältesten Medien vom Gerät entfernt."), Modifier.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
        Spacer(Modifier.height(40.dp))
    }
}

@Composable
private fun Choice(labels: List<String>, selected: Int, onPick: (Int) -> Unit) {
    GlassSegmented(labels, selected, Modifier.fillMaxWidth().padding(top = 8.dp), onGlass = true, onSelect = onPick)
}

/**
 * Text size for the whole app, on top of the phone's own setting: the middle is as before; smaller, or larger for reading more easily.
 * Read on first use (not when the object is created: the app's preferences are not there yet then).
 */
object TextSize {
    val steps = listOf(0.88f, 1f, 1.15f)
    private var state: androidx.compose.runtime.MutableFloatState? = null
    private fun ref(): androidx.compose.runtime.MutableFloatState? = state ?: runCatching {
        androidx.compose.runtime.mutableFloatStateOf(Repo.app.getSharedPreferences("telefiles", Context.MODE_PRIVATE).getFloat("text_scale", 1f))
    }.getOrNull()?.also { state = it }
    var scale: Float
        get() = (ref()?.floatValue ?: 1f).let { v -> steps.minByOrNull { Math.abs(it - v) } ?: 1f }   // values of the older six steps land on the nearest
        set(v) { ref()?.floatValue = v; runCatching { Repo.app.getSharedPreferences("telefiles", Context.MODE_PRIVATE).edit().putFloat("text_scale", v).apply() } }
}

/** Everything inside – text, rows, pictures, buttons, bars – in the chosen size (the whole app is scaled, like zooming). */
@Composable
fun TextScaled(content: @Composable () -> Unit) {
    val d = androidx.compose.ui.platform.LocalDensity.current
    androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(d.density * TextSize.scale, d.fontScale), content = content)
}

@Composable
private fun LanguageSetting() {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Filled.Language, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(16.dp))
            Text(tr("Sprache"), style = MaterialTheme.typography.bodyLarge)
        }
        Box(Modifier.padding(start = 40.dp)) {
            Choice(I18n.langs.map { it.second }, I18n.langs.indexOfFirst { it.first == I18n.lang }.coerceAtLeast(0)) { I18n.choose(ctx, I18n.langs[it].first) }
        }
    }
}

@Composable
private fun TextSizeSetting() {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Filled.FormatSize, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text(tr("Anzeigegröße"), style = MaterialTheme.typography.bodyLarge)
                Text(tr("Alles in der App: Schrift, Zeilen, Bilder, Knöpfe. In der Mitte ist die normale Größe."), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        val idx = TextSize.steps.indexOfFirst { Math.abs(it - TextSize.scale) < 0.01f }.takeIf { it >= 0 } ?: 1
        Row(Modifier.fillMaxWidth().padding(start = 40.dp, top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("A", style = MaterialTheme.typography.bodySmall)
            Slider(idx.toFloat(), { TextSize.scale = TextSize.steps[it.roundToInt().coerceIn(0, TextSize.steps.lastIndex)] }, Modifier.weight(1f).padding(horizontal = 10.dp),
                valueRange = 0f..TextSize.steps.lastIndex.toFloat(), steps = TextSize.steps.size - 2)
            Text("A", style = MaterialTheme.typography.titleLarge)
        }
        Text(listOf(tr("Kleiner"), tr("Normal"), tr("Größer"))[idx], Modifier.padding(start = 40.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

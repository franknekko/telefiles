package app.telefiles

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.material.icons.filled.Language
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File

/**
 * "Aus dem Web": a link (YouTube, Instagram, TikTok, any page with a video or audio, or a file link) becomes a file in a folder.
 * yt-dlp does the recognising (it runs inside the app); it updates itself once a week, because the sites change.
 * Long interviews can be taken as audio only, to listen to them like a podcast.
 */
object WebImport {
    class Info(val url: String, var title: String, val duration: Int, val hasVideo: Boolean, val site: String, val extra: List<Pair<String, String>> = emptyList())
    /** The useful line of a yt-dlp error (its "ERROR: …", or the last line of a Python traceback), and the whole text into the protocol. */
    fun reason(e: Throwable): String {
        val t = e.message ?: return tr("unbekannter Fehler")
        Repo.dlLog("Aus dem Web: " + t.take(3000))
        val lines = t.lines().map { it.trim() }.filter { it.isNotEmpty() }
        return (lines.lastOrNull { it.startsWith("ERROR") } ?: lines.lastOrNull() ?: t).removePrefix("ERROR:").trim().take(220)
    }
    // YouTube changes often; when the normal way fails, these clients still answer without a JavaScript engine
    private val youtubeFallbacks = listOf(listOf("--extractor-args" to "youtube:player_client=android_vr"), listOf("--extractor-args" to "youtube:player_client=tv,web_safari"))
    var dialogUrl by mutableStateOf<String?>(null)        // the dialog is open with this link ("" = empty)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    @Volatile private var ready = false
    private val prefs get() = Repo.app.getSharedPreferences("telefiles", android.content.Context.MODE_PRIVATE)

    fun open(text: String?) { dialogUrl = linkIn(text) ?: "" }

    // ---- YouTube sometimes wants to see that a real person asks ("Sign in to confirm you're not a bot"): then the cookies of
    //      your YouTube login are sent along (signed in once inside the app, or a cookies.txt from a computer browser)
    val cookieFile get() = File(Repo.app.filesDir, "cookies.txt")
    fun hasCookies() = cookieFile.length() > 0
    fun needsLogin(msg: String?) = msg != null && (msg.contains("not a bot") || msg.contains("Sign in to confirm") || msg.contains("cookies"))
    private fun withCookies(r: YoutubeDLRequest): YoutubeDLRequest { if (hasCookies()) r.addOption("--cookies", cookieFile.absolutePath); return r }
    /** The cookies of the in-app login (YouTube / Google) written as a Netscape cookies.txt for yt-dlp. */
    fun saveWebViewCookies(): Int {
        val cm = android.webkit.CookieManager.getInstance(); cm.flush()
        val exp = System.currentTimeMillis() / 1000 + 180L * 86400
        val sb = StringBuilder("# Netscape HTTP Cookie File\n")
        var n = 0
        for ((host, domain) in listOf("https://www.youtube.com" to ".youtube.com", "https://accounts.google.com" to ".google.com", "https://www.google.com" to ".google.com")) {
            cm.getCookie(host)?.split(";")?.map { it.trim() }?.filter { it.contains('=') }?.forEach { c ->
                val (k, v) = c.substringBefore('=') to c.substringAfter('=')
                sb.append("$domain\tTRUE\t/\tTRUE\t$exp\t$k\t$v\n"); n++
            }
        }
        if (n > 0) cookieFile.writeText(sb.toString())
        return n
    }
    fun importCookies(uri: android.net.Uri): Boolean = runCatching {
        Repo.app.contentResolver.openInputStream(uri)!!.use { inp -> cookieFile.outputStream().use { inp.copyTo(it) } }
        cookieFile.readText().contains("youtube")
    }.getOrDefault(false)
    fun forgetCookies() { cookieFile.delete(); android.webkit.CookieManager.getInstance().removeAllCookies(null) }
    fun linkIn(text: String?): String? = text?.let { Regex("""https?://\S+""").find(it)?.value?.trimEnd('.', ',', ')', '"', '\'') }

    private val updateLock = kotlinx.coroutines.sync.Mutex()
    private fun initOnly() {
        if (ready) return
        synchronized(this) {
            if (ready) return
            YoutubeDL.getInstance().init(Repo.app)
            FFmpeg.getInstance().init(Repo.app)
            ready = true
        }
    }
    /** Ready to go before the button is tapped: yt-dlp is unpacked while the dialog is open; the weekly update runs here in the background, never in front of a download. */
    fun warmUp() {
        scope.launch(Dispatchers.IO) {
            runCatching { initOnly() }
            // once a day, in WLAN: YouTube changes often, yt-dlp follows quickly
            if (Repo.onWifi() && System.currentTimeMillis() - prefs.getLong("ytdlp_updated", 0L) > 86_400_000L && !updateLock.isLocked) updateLock.withLockSafe {
                runCatching { YoutubeDL.getInstance().updateYoutubeDL(Repo.app, YoutubeDL.UpdateChannel._STABLE); prefs.edit().putLong("ytdlp_updated", System.currentTimeMillis()).apply() }
            }
        }
    }
    private suspend fun kotlinx.coroutines.sync.Mutex.withLockSafe(f: () -> Unit) { lock(); try { f() } finally { unlock() } }
    /** Right now (something did not work): the newest yt-dlp. */
    suspend fun updateNow() = withContext(Dispatchers.IO) {
        initOnly()
        updateLock.withLockSafe { runCatching { YoutubeDL.getInstance().updateYoutubeDL(Repo.app, YoutubeDL.UpdateChannel._STABLE); prefs.edit().putLong("ytdlp_updated", System.currentTimeMillis()).apply() } }
    }
    /** All videos of a channel, newest first, [count] from [start] (1-based) – through yt-dlp (the channel's video list,
     *  with an approximate date and the length). Null when it did not work. */
    suspend fun channelVideos(ch: YouTube.Chan, start: Int, count: Int): List<YouTube.Video>? = withContext(Dispatchers.IO) {
        prepare()
        fun once(): List<YouTube.Video>? = runCatching {
            val r = withCookies(YoutubeDLRequest("https://www.youtube.com/channel/${ch.id}/videos")).addOption("--flat-playlist").addOption("-J")
                .addOption("--playlist-start", start.toString()).addOption("--playlist-end", (start + count - 1).toString())
                .addOption("--extractor-args", "youtubetab:approximate_date")
            val j = org.json.JSONObject(YoutubeDL.getInstance().execute(r).out)
            val es = j.optJSONArray("entries") ?: return@runCatching emptyList()
            (0 until es.length()).mapNotNull { i ->
                val e = es.optJSONObject(i) ?: return@mapNotNull null
                val id = e.optString("id").takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                YouTube.Video(id, ch.id, ch.title, e.optString("title"), e.optLong("timestamp", 0L), "https://i.ytimg.com/vi/$id/hqdefault.jpg", e.optDouble("duration", 0.0).toInt())
            }
        }.getOrNull()
        once() ?: run { updateNow(); once() }
    }

    /** The address of a video's file (with sound, up to 720p) for the app's own player – no YouTube player, so no ads.
     *  When it fails, yt-dlp is brought up to date and it is tried once more. */
    suspend fun streamUrl(url: String): String? = withContext(Dispatchers.IO) {
        prepare()
        fun once(extra: List<Pair<String, String>>): String? = runCatching {
            val r = withCookies(YoutubeDLRequest(url)).addOption("--no-playlist").addOption("-f", "b[height<=720][ext=mp4][protocol^=http]/b[height<=720][protocol^=http]/b[height<=720]/b").addOption("-g")
            extra.forEach { (k, v) -> r.addOption(k, v) }
            YoutubeDL.getInstance().execute(r).out.lines().firstOrNull { it.startsWith("http") }
        }.getOrNull()
        val ways = listOf(emptyList<Pair<String, String>>()) + youtubeFallbacks
        for (w in ways) once(w)?.let { return@withContext it }
        updateNow()
        for (w in ways) once(w)?.let { return@withContext it }
        null
    }
    /** Waits only if an update is just being installed. */
    private suspend fun prepare() { initOnly(); updateLock.withLockSafe { } }

    var lastAudio: Boolean
        get() = prefs.getBoolean("web_audio", false)
        set(v) { prefs.edit().putBoolean("web_audio", v).apply() }
    @Volatile var loginHint = false

    /** The title of a YouTube video in a fraction of a second (YouTube's public oEmbed lookup); other sites: none. */
    suspend fun quickTitle(url: String): String? = withContext(Dispatchers.IO) {
        if (!url.contains("youtu")) return@withContext null
        runCatching {
            val c = java.net.URL("https://www.youtube.com/oembed?format=json&url=" + java.net.URLEncoder.encode(url, "UTF-8")).openConnection() as java.net.HttpURLConnection
            c.connectTimeout = 4000; c.readTimeout = 4000
            try { org.json.JSONObject(c.inputStream.bufferedReader().readText()).optString("title").takeIf { it.isNotBlank() } } finally { c.disconnect() }
        }.getOrNull()
    }

    /** A readable name: the video title; Instagram / TikTok often have none ("Video by …"), then the first line of the post text and the account. */
    private fun niceTitle(key0: String?, full: String?, title0: String?, description: String?, uploader: String?, uploaderId: String?): String {
        val key = (key0 ?: "").lowercase()
        val plain = (full ?: title0)?.trim().orEmpty()
        val firstLine = description?.lineSequence()?.map { it.trim() }?.firstOrNull { it.isNotEmpty() }?.take(80)
        val who = uploader?.takeIf { it.isNotBlank() } ?: uploaderId
        return when {
            (key.contains("instagram") || key.contains("tiktok")) && firstLine != null -> listOfNotNull(firstLine, who).joinToString(" – ")
            plain.isNotEmpty() && !plain.startsWith("Video by") && !plain.matches(Regex("""^\d+$""")) -> plain
            firstLine != null -> listOfNotNull(firstLine, who).joinToString(" – ")
            who != null -> tr("Video von {0}", who)
            else -> "Download"
        }
    }

    /** Downloads (video or audio only) and sends the file into the folder; progress is shown at the bottom like the ZIP jobs. */
    fun start(info: Info, audioOnly: Boolean, folderId: Long, playNow: Boolean = false) {
        val pj = Repo.PackJob(if (audioOnly) tr("„{0}“ als Audio", info.title) else tr("„{0}“ als Video", info.title))
        pj.folderId = folderId; pj.name = info.title; pj.symbol = if (audioOnly) "audio" else "video"; pj.phase = tr("Lade herunter …")
        Repo.packJobs = Repo.packJobs + pj
        val pid = "web-" + System.nanoTime()
        pj.job = scope.launch {
            val dir = File(Repo.app.cacheDir, "web").apply { mkdirs() }
            dir.listFiles()?.forEach { if (System.currentTimeMillis() - it.lastModified() > 7 * 86_400_000L) it.deleteRecursively() }
            val tag = System.currentTimeMillis().toString()
            try {
                pj.phase = tr("Lade herunter …")
                withContext(Dispatchers.IO) {
                    prepare()
                    // YouTube: the way that worked last time is tried first (that saves the slow failed attempts)
                    val yt = info.url.contains("youtu")
                    val ways: List<List<Pair<String, String>>> = if (!yt) listOf(emptyList()) else {
                        val all = listOf(emptyList<Pair<String, String>>()) + youtubeFallbacks
                        val good = prefs.getInt("yt_way", 0).coerceIn(0, all.lastIndex)
                        listOf(all[good]) + all.filterIndexed { k, _ -> k != good }
                    }
                    var last: Throwable? = null
                    for ((n, extra) in ways.withIndex()) {
                        if (n > 0) scope.launch { pj.phase = tr("Versuche einen anderen Weg …") }
                        dir.listFiles()?.filter { it.name.startsWith("$tag ") }?.forEach { it.delete() }
                        val r = withCookies(YoutubeDLRequest(info.url)).addOption("--no-playlist").addOption("--no-mtime").addOption("--write-info-json")
                            .addOption("-o", "${dir.absolutePath}/$tag %(title).120B.%(ext)s")
                        extra.forEach { (k, v) -> r.addOption(k, v) }
                        if (audioOnly) { r.addOption("-f", "bestaudio[ext=m4a]/bestaudio"); r.addOption("--embed-thumbnail"); r.addOption("--convert-thumbnails", "jpg") }   // the video picture becomes the album cover
                        else r.addOption("-f", "bv*[height<=1080][ext=mp4]+ba[ext=m4a]/b[height<=1080][ext=mp4]/bv*[height<=1080]+ba/b").addOption("--merge-output-format", "mp4")
                        val ok = runCatching {
                            YoutubeDL.getInstance().execute(r, pid) { p, eta, _ ->
                                scope.launch { if (p >= 0f) { pj.frac = (p / 100f).coerceIn(0f, 1f) * 0.75f; pj.phase = tr("Lade herunter … {0} %", p.toInt()) + if (eta > 0) tr(" · noch {0}s", eta) else "" } }
                            }
                        }
                        if (ok.isSuccess) { if (yt) { val all = listOf(emptyList<Pair<String, String>>()) + youtubeFallbacks; prefs.edit().putInt("yt_way", all.indexOf(extra).coerceAtLeast(0)).apply() }; last = null; break }
                        last = ok.exceptionOrNull()
                        if (last is kotlinx.coroutines.CancellationException || !isActive) throw last!!
                    }
                    last?.let { throw it }
                }
                // the real name, from what yt-dlp found out while loading
                dir.listFiles()?.firstOrNull { it.name.startsWith("$tag ") && it.name.endsWith(".info.json") }?.let { jf ->
                    runCatching {
                        val j = org.json.JSONObject(jf.readText())
                        fun o(k: String) = j.optString(k).takeIf { it.isNotBlank() && it != "null" }
                        val t = niceTitle(o("extractor_key"), o("fulltitle"), o("title"), o("description"), o("uploader"), o("uploader_id"))
                        if (t != "Download" || info.title.isBlank()) info.title = t
                    }
                    jf.delete()
                }
                val file = dir.listFiles()?.filter { it.name.startsWith("$tag ") && !it.name.endsWith(".part") && !it.name.endsWith(".ytdl") && !it.name.endsWith(".json") }?.maxByOrNull { it.length() }
                    ?: throw IllegalStateException(tr("Nichts heruntergeladen"))
                if (file.length() > Repo.maxFileSize) throw IllegalStateException(tr("Die Datei ist größer als {0} GB", if (Repo.isPremium) "4" else "2"))
                val ext = file.name.substringAfterLast('.', if (audioOnly) "m4a" else "mp4")
                val clean = info.title.replace(Regex("""[\\/:*?"<>|\n\r\t]"""), " ").replace(Regex(" +"), " ").trim().take(120).ifEmpty { "Download" }
                val named = File(File(dir, tag).apply { mkdirs() }, "$clean.$ext")
                if (!file.renameTo(named)) file.copyTo(named, overwrite = true)
                pj.name = info.title
                pj.phase = tr("Sende {0} …", named.name); pj.frac = 0.8f
                val fid = Repo.sendLocal(named.absolutePath, named.name, folderId, "")
                // play straight away from the phone; sending to Telegram goes on in the background (the bar at the bottom)
                if (playNow && audioOnly && fid != null) {
                    val ref = StreamRef(fid, named.length(), if (ext == "m4a") "audio/mp4" else "audio/" + ext, false, named.name)
                    Repo.audioList = listOf(ref); Repo.audioNow = ref; Repo.playRequestAt = System.currentTimeMillis()
                }
                android.widget.Toast.makeText(Repo.app, tr("„{0}“ wird in den Ordner gesendet", info.title), android.widget.Toast.LENGTH_SHORT).show()
            } catch (e: kotlinx.coroutines.CancellationException) {
                runCatching { YoutubeDL.getInstance().destroyProcessById(pid) }
                throw e
            } catch (e: Throwable) {
                // YouTube wants a login: the dialog comes back with the way to sign in
                if (needsLogin(e.message)) { reason(e); loginHint = true; dialogUrl = info.url; Repo.error = tr("YouTube möchte eine Anmeldung – melde dich im Fenster an und tippe dann noch einmal auf „holen“.") }
                else Repo.error = tr("Aus dem Web: ") + reason(e)
            } finally {
                Repo.packJobs = Repo.packJobs - pj
            }
        }
    }
}

/** Link field → check → "Video" or "Nur Audio" → folder. */
@Composable
fun WebImportDialog(start: String) {
    val scope = rememberCoroutineScope()
    var url by remember { mutableStateOf(start) }
    var fail by remember { mutableStateOf<String?>(null) }
    var audio by remember { mutableStateOf(WebImport.lastAudio) }
    var folder by remember { mutableStateOf(Repo.selected?.takeIf { it.id != Repo.trashChatId() } ?: Repo.savedFolder()) }
    var pickFolder by remember { mutableStateOf(false) }
    var playNow by remember { mutableStateOf(false) }
    var login by remember { mutableStateOf(false) }
    var needLogin by remember { mutableStateOf(false) }
    val cookiePicker = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) { u ->
        if (u != null) { if (WebImport.importCookies(u)) { needLogin = false; fail = null } else fail = tr("In dieser Datei sind keine YouTube-Cookies.") }
    }
    // no "Prüfen" any more: the choices are there at once, the download itself finds out what is behind the link.
    // For YouTube the title comes in a moment from YouTube's quick lookup (well under a second).
    val link = WebImport.linkIn(url)
    val host = link?.let { runCatching { java.net.URI(it).host?.removePrefix("www.")?.removePrefix("m.") }.getOrNull() } ?: ""
    var title by remember(link) { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { WebImport.warmUp(); if (WebImport.loginHint) { needLogin = true; WebImport.loginHint = false } }
    LaunchedEffect(link) { title = null; if (link != null) title = WebImport.quickTitle(link) }
    GlassAlertDialog(onDismissRequest = { WebImport.dialogUrl = null }, shape = RoundedCornerShape(28.dp),
        icon = { Icon(androidx.compose.material.icons.Icons.Filled.Language, null) },
        title = { Text(tr("Aus dem Web")) },
        text = {
            Column {
                OutlinedTextField(url, { url = it; fail = null }, Modifier.fillMaxWidth(), label = { Text(tr("Link (YouTube, Instagram, TikTok, …)")) }, singleLine = true, shape = RoundedCornerShape(16.dp))
                fail?.let { Text(it, Modifier.padding(top = 10.dp), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                if (needLogin) {
                    Text(if (WebImport.hasCookies()) tr("YouTube lässt sich gerade trotz deiner Anmeldung nicht abfragen. Melde dich noch einmal an oder versuche es später.")
                        else tr("YouTube möchte sicher sein, dass ein Mensch fragt. Melde dich einmal in der App bei YouTube an – danach geht es mit deiner Anmeldung."),
                        Modifier.padding(top = 10.dp), style = MaterialTheme.typography.bodySmall)
                    Row(Modifier.padding(top = 6.dp)) {
                        TextButton({ login = true }) { Text(tr("Bei YouTube anmelden")) }
                        TextButton({ cookiePicker.launch(arrayOf("text/*", "*/*")) }) { Text(tr("cookies.txt …")) }
                    }
                }
                if (link != null) {
                    Spacer(Modifier.height(12.dp))
                    Text(title ?: host, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (title == null) Text(tr("Der Name kommt beim Laden."), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(10.dp))
                    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                        SegmentedButton(!audio, { audio = false; WebImport.lastAudio = false }, SegmentedButtonDefaults.itemShape(0, 2)) { Text(tr("Video")) }
                        SegmentedButton(audio, { audio = true; WebImport.lastAudio = true }, SegmentedButtonDefaults.itemShape(1, 2)) { Text(tr("Nur Audio")) }
                    }
                    if (audio) Text(tr("Gut für lange Interviews: viel kleiner, und im Player mit Tempo und Hörposition wie ein Podcast."), Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (audio) Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp)) {
                        Checkbox(playNow, { playNow = it })
                        Text(tr("Sofort abspielen, sobald es geladen ist"), style = MaterialTheme.typography.bodySmall)
                    }
                    Row(Modifier.fillMaxWidth().padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("In: " + (folder?.let { if (it.isSaved) tr("Meine Dateien") else it.title } ?: "–"), Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        TextButton({ pickFolder = true }) { Text(tr("Ändern")) }
                    }
                } else if (url.isNotBlank()) Text(tr("Das sieht nicht wie ein Link aus."), Modifier.padding(top = 10.dp), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            TextButton({
                val l = link ?: return@TextButton
                folder?.let { f -> WebImport.start(WebImport.Info(l, title ?: host.ifEmpty { "Download" }, 0, true, host), audio, f.id, playNow) }
                WebImport.dialogUrl = null
            }, enabled = link != null && folder != null) { Text(if (audio) tr("Audio holen") else tr("Video holen")) }
        },
        dismissButton = { TextButton({ WebImport.dialogUrl = null }) { Text(tr("Abbrechen")) } })
    if (login) androidx.compose.ui.window.Dialog(onDismissRequest = { login = false }, properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().systemBarsPadding()) {
                Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(tr("Bei YouTube anmelden"), Modifier.weight(1f).padding(start = 8.dp), style = MaterialTheme.typography.titleMedium)
                    TextButton({ val n = WebImport.saveWebViewCookies(); login = false; if (n > 0) { needLogin = false; fail = null } else fail = tr("Noch nicht angemeldet.") }) { Text(tr("Fertig")) }
                }
                Text(tr("Melde dich an und tippe danach auf „Fertig“. Telefiles merkt sich nur die Anmeldung für YouTube, nicht dein Passwort."), Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodySmall)
                androidx.compose.ui.viewinterop.AndroidView(factory = { c -> android.webkit.WebView(c).apply {
                    settings.javaScriptEnabled = true; settings.domStorageEnabled = true
                    android.webkit.CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                    webViewClient = android.webkit.WebViewClient()
                    loadUrl("https://accounts.google.com/ServiceLogin?service=youtube&continue=https%3A%2F%2Fm.youtube.com%2F")
                } }, modifier = Modifier.fillMaxSize().padding(top = 8.dp))
            }
        }
    }
    if (pickFolder) PickFolder(tr("Speichern in…"), Repo.moveTargets(setOfNotNull(Repo.trashChatId())), false, { pickFolder = false }, tr("Hier speichern")) { id ->
        folder = Repo.folders.firstOrNull { it.id == id } ?: folder; pickFolder = false
    }
}

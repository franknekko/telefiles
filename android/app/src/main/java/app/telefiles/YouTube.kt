package app.telefiles

import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * The YouTube feed: channels you add (by a link), their new videos as one list – from YouTube's open channel feed
 * (videos.xml, no account, no key). Videos play in the app's own player (the file itself, so no ads); a swipe saves the
 * sound as a podcast into a folder (through the web import). The channel list is shared with the Mac (settings channel).
 */
object YouTube {
    class Chan(val id: String, val title: String)
    class Video(val id: String, val chan: String, val chanTitle: String, val title: String, val published: Long, val thumb: String, val duration: Int = 0) {
        val url get() = "https://www.youtube.com/watch?v=$id"
        /** Plays it in the app's own video player at the top (the same one as for files: full screen, swipes, double tap …). */
        fun play() { Repo.showStream(StreamRef(-(id.hashCode() and 0x3fffffff) - 1, 0L, "video/mp4", true, title, web = url)); markSeen(id) }
    }

    private val prefs get() = Repo.app.getSharedPreferences("telefiles", android.content.Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    // ---- channels (read on first use: never while the object is made)
    private var chanState: MutableState<List<Chan>>? = null
    private fun chanRef(): MutableState<List<Chan>> = chanState ?: mutableStateOf(runCatching { parseChans(prefs.getString("yt_channels", "[]") ?: "[]") }.getOrDefault(emptyList())).also { chanState = it }
    val channels: List<Chan> get() = chanRef().value
    fun parseChans(s: String): List<Chan> { val a = org.json.JSONArray(s); return (0 until a.length()).map { val o = a.getJSONObject(it); Chan(o.getString("id"), o.optString("title", tr("Kanal"))) } }
    fun chansJson(l: List<Chan> = channels): org.json.JSONArray = org.json.JSONArray().also { a -> l.forEach { a.put(org.json.JSONObject().put("id", it.id).put("title", it.title)) } }
    private fun storeChans(l: List<Chan>, share: Boolean = true) {
        chanRef().value = l
        prefs.edit().putString("yt_channels", chansJson(l).toString()).apply()
        if (share) Waves.ytChanged(chansJson(l))
    }
    /** The list as another device saved it (no new upload). */
    fun applyShared(a: org.json.JSONArray) { val l = parseChans(a.toString()); storeChans(l, share = false); scope.launch { refresh() } }
    fun remove(id: String) { storeChans(channels.filter { it.id != id }); videos.removeAll { it.chan == id } }

    // ---- what is seen / hidden, and where you are in each video
    private fun ids(key: String) = runCatching { prefs.getStringSet(key, emptySet())!!.toMutableSet() }.getOrDefault(mutableSetOf())
    var seenRev by mutableStateOf(0)
    private val seen by lazy { ids("yt_seen") }
    private val hidden by lazy { ids("yt_hidden") }
    fun isSeen(id: String) = id in seen
    fun markSeen(id: String) { if (seen.add(id)) { if (seen.size > 3000) seen.remove(seen.first()); prefs.edit().putStringSet("yt_seen", seen.toSet()).apply(); seenRev++ } }
    fun markAllSeen() { videos.forEach { seen.add(it.id) }; prefs.edit().putStringSet("yt_seen", seen.toSet()).apply(); seenRev++ }
    fun hide(id: String) { hidden.add(id); prefs.edit().putStringSet("yt_hidden", hidden.toSet()).apply(); videos.removeAll { it.id == id } }
    fun posFor(id: String) = prefs.getLong("ytpos_$id", 0L)
    fun savePos(id: String, ms: Long) { prefs.edit().putLong("ytpos_$id", ms).apply() }
    val unread get() = videos.count { it.id !in seen }

    // ---- the feed
    val videos = mutableStateListOf<Video>()
    var loading by mutableStateOf(false)
    var lastError by mutableStateOf<String?>(null)

    private fun get(url: String): String {
        val c = java.net.URL(url).openConnection() as java.net.HttpURLConnection
        c.connectTimeout = 8000; c.readTimeout = 10000
        c.setRequestProperty("User-Agent", "Mozilla/5.0 (Macintosh; Intel Mac OS X 14_0) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Safari/605.1.15")
        c.setRequestProperty("Accept-Language", "de,en;q=0.8")
        c.setRequestProperty("Cookie", "SOCS=CAI; CONSENT=YES+cb")      // skips the cookie question in the EU
        try { return c.inputStream.bufferedReader().readText() } finally { c.disconnect() }
    }

    /** The videos of one channel (the newest ~15). */
    private fun feed(ch: Chan): Pair<String?, List<Video>> {
        val xml = get("https://www.youtube.com/feeds/videos.xml?channel_id=${ch.id}")
        val p = android.util.Xml.newPullParser(); p.setInput(java.io.StringReader(xml))
        val out = ArrayList<Video>()
        var chanTitle: String? = null
        var inEntry = false; var id = ""; var title = ""; var pub = 0L; var thumb = ""; var link = ""
        var ev = p.eventType
        while (ev != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
            if (ev == org.xmlpull.v1.XmlPullParser.START_TAG) {
                when (p.name) {
                    "entry" -> { inEntry = true; id = ""; title = ""; pub = 0L; thumb = ""; link = "" }
                    "yt:videoId", "videoId" -> if (inEntry) id = p.nextText()
                    "title" -> { val t = p.nextText(); if (inEntry) title = t else if (chanTitle == null) chanTitle = t }
                    "published" -> if (inEntry) pub = runCatching { java.time.OffsetDateTime.parse(p.nextText()).toEpochSecond() }.getOrDefault(0L)
                    "media:thumbnail", "thumbnail" -> if (inEntry) thumb = p.getAttributeValue(null, "url") ?: thumb
                    "link" -> if (inEntry) link = p.getAttributeValue(null, "href") ?: link
                }
            } else if (ev == org.xmlpull.v1.XmlPullParser.END_TAG && p.name == "entry") {
                inEntry = false
                // shorts are left out (this is for long videos and podcasts)
                if (id.isNotEmpty() && !link.contains("/shorts/")) out += Video(id, ch.id, chanTitle ?: ch.title, title, pub, thumb.ifEmpty { "https://i.ytimg.com/vi/$id/hqdefault.jpg" })
            }
            ev = p.next()
        }
        return chanTitle to out
    }

    suspend fun refresh() {
        if (loading || channels.isEmpty()) return
        loading = true; lastError = null
        try {
            val all = ArrayList<Video>(); var renamed = false
            val list = channels
            val fresh = list.map { ch ->
                val r = withContext(Dispatchers.IO) { runCatching { feed(ch) } }
                r.getOrNull()?.let { (t, vs) -> all += vs; if (t != null && t != ch.title) { renamed = true; Chan(ch.id, t) } else ch } ?: ch.also { lastError = tr("Nicht alle Kanäle konnten geladen werden.") }
            }
            if (renamed) storeChans(fresh)
            val sorted = all.filter { it.id !in hidden }.distinctBy { it.id }.sortedByDescending { it.published }
            videos.clear(); videos.addAll(sorted)
        } finally { loading = false }
    }

    /** A channel from a link: youtube.com/@name, /channel/UC…, /c/…, or any video of it. Returns an error text, or null when added. */
    suspend fun add(link: String): String? {
        val l = link.trim().let { if (it.startsWith("http")) it else if (it.startsWith("@")) "https://www.youtube.com/$it" else "https://www.youtube.com/@$it" }
        val id = withContext(Dispatchers.IO) {
            Regex("""/channel/(UC[\w-]{22})""").find(l)?.groupValues?.get(1) ?: runCatching {
                val html = get(l)
                listOf(""""externalId":"(UC[\w-]{22})"""", """itemprop="identifier" content="(UC[\w-]{22})"""", """"channelId":"(UC[\w-]{22})"""", """channel_id=(UC[\w-]{22})""")
                    .firstNotNullOfOrNull { Regex(it).find(html)?.groupValues?.get(1) }
            }.getOrNull()
        } ?: return tr("Kein YouTube-Kanal unter diesem Link gefunden.")
        if (channels.any { it.id == id }) return tr("Diesen Kanal hast du schon.")
        val (title, vs) = withContext(Dispatchers.IO) { runCatching { feed(Chan(id, tr("Kanal"))) }.getOrNull() } ?: return tr("Der Kanal ließ sich nicht laden.")
        storeChans(channels + Chan(id, title ?: tr("Kanal")))
        // the videos of a new channel count as seen: only what comes from now on is "new"
        vs.forEach { seen.add(it.id) }; prefs.edit().putStringSet("yt_seen", seen.toSet()).apply()
        refresh()
        return null
    }

    // ---- kept up to date in the background (only in WLAN)
    private var bg: Job? = null
    fun startBackground() {
        if (bg != null) return
        bg = scope.launch {
            delay(10_000)
            while (true) { if (Repo.onWifi() && !Repo.offlineNow) runCatching { refresh() }; delay(30 * 60_000L) }
        }
    }

    // ---- small pictures from the web, kept in the cache (loaded only in WLAN, like all previews)
    private val mem = android.util.LruCache<String, android.graphics.Bitmap>(80)
    suspend fun image(url: String): android.graphics.Bitmap? {
        mem.get(url)?.let { return it }
        val f = File(File(Repo.app.cacheDir, "yt").apply { mkdirs() }, url.hashCode().toUInt().toString() + ".jpg")
        return withContext(Dispatchers.IO) {
            if (!f.exists()) {
                if (!Repo.onWifi()) return@withContext null
                runCatching { (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply { connectTimeout = 8000; readTimeout = 10000 }.inputStream.use { i -> f.outputStream().use { i.copyTo(it) } } }
            }
            Repo.decodeCapped(f.path)?.also { mem.put(url, it) }
        }
    }
}

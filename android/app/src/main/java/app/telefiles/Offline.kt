package app.telefiles

import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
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
import java.util.concurrent.ConcurrentHashMap

/**
 * "Offline verfügbar" (like Dropbox): chosen folders (with everything below them) and single files are kept on the phone for good.
 * They live in their own folder (files/offline/<Telegram unique id>/<name>), outside TDLib's cache, so neither the cache limits
 * nor "Cache leeren" ever remove them. Without a connection the app reads folders from TDLib's local database and opens these files
 * from here. A linked phone folder (e.g. Download) that is offline gets the files on the phone itself instead (see PhoneSync).
 */
object Offline {
    class F(val fid: Int, val uid: String, val name: String, val thumb: Boolean, val msgId: Long)

    private val prefs get() = Repo.app.getSharedPreferences("telefiles", android.content.Context.MODE_PRIVATE)
    // (read lazily: an object must never touch the preferences while it is being created)
    private var markedState: MutableState<Set<String>>? = null
    private fun markedRef(): MutableState<Set<String>> = markedState ?: mutableStateOf(runCatching { prefs.getStringSet("offline_marked", emptySet())!!.toSet() }.getOrDefault(emptySet())).also { markedState = it }
    /** "f<chat id>" for a folder, the entry's id ("<chat>-<message>") for a single file. */
    val marked: Set<String> get() = markedRef().value
    var rev by mutableStateOf(0)
    /** What is being made available right now (shown in the uploads bar): label, 0…1. */
    var work by mutableStateOf<Pair<String, Float>?>(null)

    private val dir: File get() = File(Repo.app.filesDir, "offline").apply { mkdirs() }
    private val stored = ConcurrentHashMap<String, String>()      // unique id -> path
    /** file id -> local path (filled while rows are drawn and while syncing): players and "open" read from here. */
    val byFid = ConcurrentHashMap<Int, String>()
    @Volatile private var scanned = false
    private fun scan() {
        if (scanned) return; scanned = true
        dir.listFiles()?.forEach { d -> d.listFiles()?.firstOrNull { it.isFile && !it.name.endsWith(".part") }?.let { stored[d.name] = it.path } }
    }

    /** A file that came here directly (before its Telegram message): kept as the offline copy of that Telegram file. */
    fun adopt(uid: String, name: String, src: File): File? {
        scan()
        val d = File(dir, uid).apply { mkdirs() }
        val t = File(d, name.replace('/', '-'))
        if (!(src.renameTo(t) || runCatching { src.copyTo(t, overwrite = true); src.delete(); true }.getOrDefault(false))) return null
        stored[uid] = t.path
        // came directly (also from a chat, which is not offline): kept a week, so it is not tidied away before it is used
        keepUntil[uid] = System.currentTimeMillis() + 7L * 86_400_000
        prefs.edit().putString("offline_direct_keep", org.json.JSONObject(keepUntil.mapValues { it.value }).toString()).apply()
        return t
    }
    private val keepUntil: MutableMap<String, Long> by lazy {
        java.util.concurrent.ConcurrentHashMap<String, Long>().also { m -> runCatching { val o = org.json.JSONObject(prefs.getString("offline_direct_keep", "{}")!!); o.keys().forEach { m[it] = o.getLong(it) } } }
    }

    // ---- what is offline
    fun folderDirect(id: Long) = "f$id" in marked
    fun folderOn(id: Long): Boolean {
        var c: Long? = id; var n = 0
        while (c != null && n++ < 40) { if ("f$c" in marked) return true; c = Repo.parent(c) }
        return false
    }
    fun itemDirect(item: Item) = item.id in marked
    fun itemOn(item: Item) = item.id in marked || folderOn(item.chatId)

    fun set(keys: Collection<String>, on: Boolean) {
        val r = markedRef()
        r.value = if (on) r.value + keys else r.value - keys.toSet()
        prefs.edit().putStringSet("offline_marked", r.value).apply()
        rev++
        kick(800)
    }

    // ---- the files of an entry
    private fun uidOf(j: Any?, fid: Int): String? {
        when (j) {
            is org.json.JSONObject -> {
                if (j.optLong("id", -1L) == fid.toLong() && j.has("remote")) return j.optJSONObject("remote")?.optString("unique_id")?.takeIf { it.isNotEmpty() }
                val ks = j.keys(); while (ks.hasNext()) uidOf(j.opt(ks.next()), fid)?.let { return it }
            }
            is org.json.JSONArray -> for (i in 0 until j.length()) uidOf(j.opt(i), fid)?.let { return it }
        }
        return null
    }
    fun safe(n: String) = n.replace(Regex("[/\\\\:*?\"<>|\\u0000]"), "_").trim().ifEmpty { "datei" }.take(150)
    fun filesOf(item: Item): List<F> {
        val out = ArrayList<F>()
        for (m in item.messages) {
            val c = m.d("content") ?: continue
            val p = parseContent(c)
            val id = m.i("id")
            p.file?.let { fid -> uidOf(c, fid)?.let { uid ->
                val name = when {
                    p.symbol == "photo" -> "Foto_$id.jpg"
                    p.name == "Video" -> "Video_$id.mp4"
                    p.name == "Sprachnachricht" -> "Sprachnachricht_$id.ogg"
                    else -> safe(p.name ?: "Datei_$id")
                }
                out += F(fid, uid, name, false, id)
            } }
            p.thumb?.let { fid -> if (fid != p.file) uidOf(c, fid)?.let { uid -> out += F(fid, uid, "thumb.jpg", true, id) } }
        }
        return out
    }

    /** Where this file of the entry is on the phone: in the offline folder, or as a file of a linked phone folder. */
    private fun localPath(item: Item, f: F): String? {
        stored[f.uid]?.let { if (File(it).isFile) return it else stored.remove(f.uid) }
        if (!f.thumb) PhoneSync.localFor(item.chatId, f.msgId)?.let { return it }
        return null
    }

    /** 0: not offline, 1: offline but not on the phone yet, 2: on the phone. */
    fun stateOf(item: Item): Int {
        if (!itemOn(item)) return 0
        scan()
        var ok = true
        for (f in filesOf(item)) {
            val p = localPath(item, f)
            if (p != null) byFid[f.fid] = p else if (!f.thumb) ok = false
        }
        return if (ok) 2 else 1
    }

    /** For Repo.path: the kept copy of a file, if there is one. */
    suspend fun pathFor(fid: Int): String? {
        byFid[fid]?.let { if (File(it).isFile) return it else byFid.remove(fid) }
        scan()
        if (stored.isEmpty()) return null
        val uid = TdClient.call(req("@type" to "getFile", "file_id" to fid)).d("remote")?.s("unique_id") ?: return null
        return stored[uid]?.takeIf { File(it).isFile }?.also { byFid[fid] = it }
    }

    // ---- keeping it up to date
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var job: Job? = null
    @Volatile private var again = false
    fun kick(delayMs: Long = 1500) {
        if (job?.isActive == true) { again = true; return }
        job = scope.launch { delay(delayMs); do { again = false; runCatching { syncAll() }.onFailure { Repo.dlLog("Offline: ${it.message}") } } while (again) }
    }
    /** Something new arrived in a folder: when it is offline, it is fetched soon. */
    fun onNewMessage(chatId: Long) { if (marked.isNotEmpty() && folderOn(chatId)) kick(1_500) }
    /** Something is offline but could not be fetched for lack of WLAN: it is fetched as soon as the phone is in WLAN. */
    @Volatile var waitingForWifi = false
    /** Anything offline in this folder or below it (then it does not look faded while there is no connection). */
    fun hasAny(id: Long): Boolean = marked.any { k ->
        val start = if (k.startsWith("f")) k.drop(1).toLongOrNull() else k.substring(0, k.lastIndexOf('-').coerceAtLeast(0)).toLongOrNull()
        start != null && generateSequence(start) { Repo.parent(it) }.take(40).any { it == id }
    }

    private suspend fun history(chatId: Long, local: Boolean): List<Item>? {
        val all = ArrayList<J>(); var from = 0L
        for (n in 0 until 60) {
            val r = TdClient.call(req("@type" to "getChatHistory", "chat_id" to chatId, "from_message_id" to from, "offset" to 0, "limit" to 100, "only_local" to local))
            if (r.type == "error") { if (all.isEmpty()) return null; break }
            val ms = r.a("messages"); if (ms.isEmpty()) break
            all += ms; from = ms.last().i("id")
        }
        val groups = ArrayList<ArrayList<J>>(); val albums = HashMap<Long, Int>()
        for (m in all) {
            val a = m.i("media_album_id")
            if (a != 0L && albums.containsKey(a)) { groups[albums[a]!!].add(m); continue }
            if (a != 0L) albums[a] = groups.size
            groups.add(arrayListOf(m))
        }
        return groups.map { g -> Repo.makeItem(chatId, g.sortedBy { it.i("id") }) }
    }

    private suspend fun syncAll() {
        withContext(Dispatchers.IO) { scan() }
        val keys = marked
        if (keys.isEmpty() && stored.isEmpty()) return
        val online = !Repo.offlineNow
        // every chat that is needed: offline folders with all their subfolders, and the folders of single offline files
        val chats = LinkedHashSet<Long>()
        fun walk(id: Long) { if (chats.add(id)) Repo.children(id).forEach { walk(it.id) } }
        keys.filter { it.startsWith("f") }.mapNotNull { it.drop(1).toLongOrNull() }.forEach { walk(it) }
        val singles = keys.filter { !it.startsWith("f") }
        val singleChats = singles.mapNotNull { it.substring(0, it.lastIndexOf('-').coerceAtLeast(0)).toLongOrNull() }.toSet()
        val want = ArrayList<Pair<Item, F>>()
        var complete = true
        for (c in chats + singleChats) {
            val items = history(c, !online) ?: run { complete = false; null } ?: continue
            for (it in items) if (c in chats || it.id in singles) filesOf(it).forEach { f -> want += it to f }
        }
        // missing on the phone: fetched (only with a connection), then moved out of TDLib's cache into the offline folder
        val todo = want.filter { (it, f) -> localPath(it, f)?.also { p -> byFid[f.fid] = p } == null && !(!f.thumb && Direct.expects(it.chatId, f.name)) }
        rev++
        // fetched by itself only in WLAN (a tap on a file still loads it anywhere); without WLAN the grey arrow stays until then
        if (online && todo.isNotEmpty() && !Repo.onWifi()) { work = null; waitingForWifi = true }
        else if (online && todo.isNotEmpty()) {
            waitingForWifi = false
            val total = todo.filter { !it.second.thumb }.size.coerceAtLeast(1)
            var n = 0
            for ((it, f) in todo) {
                if (Repo.offlineNow || !Repo.onWifi()) break
                if (!f.thumb) { n++; work = tr("Offline verfügbar machen: {0} von {1} – {2}", n, total, it.title) to (n - 1f) / total }
                val p = (if (f.thumb) Repo.thumbPath(f.fid) else Repo.path(f.fid)) ?: continue
                val ok = withContext(Dispatchers.IO) {
                    runCatching {
                        val d = File(dir, f.uid).apply { mkdirs() }
                        val part = File(d, f.name + ".part"); val t = File(d, f.name)
                        val src = File(p)
                        if (!src.renameTo(part)) src.copyTo(part, true)
                        part.renameTo(t); stored[f.uid] = t.path; byFid[f.fid] = t.path
                        true
                    }.getOrDefault(false)
                }
                if (ok) Repo.release(listOf(f.fid))        // TDLib forgets its copy: the file is not kept twice
                rev++
            }
            work = null
        }
        // no longer offline (or on the phone itself now): removed – only when everything could be read, so nothing goes by mistake
        if (complete && (online || keys.isEmpty())) {
            val keep = want.filter { (it, f) -> f.thumb || PhoneSync.localFor(it.chatId, f.msgId) == null }.map { it.second.uid }.toHashSet()
            withContext(Dispatchers.IO) {
                for (uid in stored.keys.toList()) if (uid !in keep && (keepUntil[uid] ?: 0L) < System.currentTimeMillis()) { File(dir, uid).deleteRecursively(); stored.remove(uid) }
            }
            byFid.entries.removeIf { !File(it.value).isFile }
            rev++
        }
    }

    /** Space used by the offline files (for the settings). */
    fun bytes(): Long = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
}

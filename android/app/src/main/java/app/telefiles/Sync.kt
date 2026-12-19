package app.telefiles

import android.net.Uri
import android.provider.DocumentsContract
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * A folder of the phone (e.g. "Download") linked with a Telegram folder, like the linked folders on the Mac:
 * every file in it (and in its sub-folders, which become sub-folders) is sent to Telegram; new files follow
 * when the app is opened and every 15 minutes while it is open. Files deleted on the phone stay in Telegram.
 */
object PhoneSync {
    class Link(val tree: String, val chatId: Long, val name: String)
    class Plan(val tree: Uri, val name: String, val files: Int, val bytes: Long, val dirs: Int)

    private val prefs get() = Repo.app.getSharedPreferences("telefiles", android.content.Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    var links by mutableStateOf(load())
    var plan by mutableStateOf<Plan?>(null)
    var running by mutableStateOf(false)
    var lastRun by mutableStateOf(prefs.getLong("phonesync_last", 0L))
    private var loopStarted = false

    private fun load(): List<Link> = runCatching {
        val a = org.json.JSONArray(Repo.app.getSharedPreferences("telefiles", android.content.Context.MODE_PRIVATE).getString("phonesync_links", "[]"))
        (0 until a.length()).map { val o = a.getJSONObject(it); Link(o.getString("tree"), o.getLong("chat"), o.getString("name")) }
    }.getOrDefault(emptyList())
    private fun save() { val a = org.json.JSONArray(); links.forEach { a.put(org.json.JSONObject().put("tree", it.tree).put("chat", it.chatId).put("name", it.name)) }; prefs.edit().putString("phonesync_links", a.toString()).apply() }

    // which files were already sent: relative path -> "size|modified"
    private fun doneFile(chat: Long) = File(Repo.app.filesDir, "phonesync-$chat.json")
    private fun loadDone(chat: Long): MutableMap<String, String> = runCatching { val o = org.json.JSONObject(doneFile(chat).readText()); o.keys().asSequence().associateWith { o.getString(it) }.toMutableMap() }.getOrDefault(mutableMapOf())
    // which Telegram message belongs to which phone file: relative path -> "chatId:messageId" (for deleting along)
    private fun msgFile(chat: Long) = File(Repo.app.filesDir, "phonesync-msgs-$chat.json")
    private fun loadMsgs(chat: Long): MutableMap<String, String> = runCatching { val o = org.json.JSONObject(msgFile(chat).readText()); o.keys().asSequence().associateWith { o.getString(it) }.toMutableMap() }.getOrDefault(mutableMapOf())
    private fun saveMsgs(chat: Long, m: Map<String, String>) { runCatching { val o = org.json.JSONObject(); m.forEach { (k, v) -> o.put(k, v) }; msgFile(chat).writeText(o.toString()) } }
    // a message being sent has a temporary id; once it is sent, it gets its final one
    private val pendingRel = java.util.concurrent.ConcurrentHashMap<Long, Triple<Long, String, Long>>()   // temp id -> (link chat, rel, target chat)
    private var listening = false
    fun listen() {
        if (listening) return; listening = true
        Repo.sentListeners += { old, m ->
            pendingRel.remove(old)?.let { (linkChat, rel, target) ->
                val ms = loadMsgs(linkChat); ms[rel] = "$target:${m.i("id")}"; saveMsgs(linkChat, ms)
            }
        }
        // deleted in Telefiles (on this phone): the file in the linked phone folder is deleted too
        Repo.deleteListeners += { chat, ids ->
            scope.launch(Dispatchers.IO) {
                for (l in links) {
                    val ms = loadMsgs(l.chatId)
                    val hit = ms.filterValues { v -> v.substringBefore('|').let { k -> ids.any { id -> k == "$chat:$id" } } }.keys
                    if (hit.isEmpty()) continue
                    val done = loadDone(l.chatId)
                    for (rel in hit) { runCatching { deleteOnPhone(l, rel) }; ms.remove(rel); done.remove(rel) }
                    saveMsgs(l.chatId, ms); saveDone(l.chatId, done)
                }
            }
        }
    }
    // ---- free up space (like Google Photos): files that are safely in Telegram leave the phone, they stay in Telefiles
    class Free(val link: Link, val files: List<Pair<String, Long>>) { val bytes get() = files.sumOf { it.second } }   // (rel, size)
    var free by mutableStateOf<Free?>(null)
    var freeChecking by mutableStateOf<Link?>(null)

    /** Step 1: which files of this folder are completely in Telegram? (same name and size in the linked folder or its subfolders, fully uploaded) */
    /** The files of a linked folder that are completely in Telegram (same name and size in the linked folder or its subfolders, fully uploaded). */
    private suspend fun safeToFree(l: Link): List<Entry> {
        val (files, _) = withContext(Dispatchers.IO) { scanAny(Uri.parse(l.tree)) }
        val chats = ArrayList<Long>(); fun walk(id: Long) { chats += id; Repo.children(id).forEach { walk(it.id) } }; walk(l.chatId)
        val inTg = HashSet<String>()      // "name|size"
        for (cid in chats) {
            var from = 0L
            for (page in 0 until 100) {
                val r = TdClient.call(req("@type" to "getChatHistory", "chat_id" to cid, "from_message_id" to from, "offset" to 0, "limit" to 100, "only_local" to false))
                val ms = r.a("messages"); if (ms.isEmpty()) break
                for (m in ms) {
                    if (m.d("sending_state") != null) continue                     // still being sent: not safe yet
                    val c = m.d("content") ?: continue
                    val doc = c.d("document") ?: c.d("audio") ?: c.d("video")
                    val name = doc?.s("file_name") ?: continue
                    val f = doc.d("document") ?: doc.d("audio") ?: doc.d("video") ?: continue
                    if (f.d("remote")?.b("is_uploading_completed") == false) continue
                    inTg += "$name|${f.i("size")}"
                }
                from = ms.last().i("id")
            }
        }
        return files.filter { "${it.name}|${it.size}" in inTg }
    }

    /** Step 1: which files of this folder are completely in Telegram? */
    fun checkFree(l: Link) {
        if (freeChecking != null) return
        freeChecking = l
        scope.launch {
            try { free = Free(l, safeToFree(l).map { it.rel to it.size }) }
            catch (e: Throwable) { Repo.error = tr("Prüfen nicht möglich: {0}", e.message ?: "") } finally { freeChecking = null }
        }
    }

    // ---- automatically: files older than the chosen time leave the phone (only what is safely in Telegram); checked once a day
    val autoOptions = listOf(tr("Aus") to 0, tr("1 Woche") to 7, tr("2 Wochen") to 14, tr("1 Monat") to 30, tr("3 Monate") to 90)
    // each linked folder has its own time (a camera folder can stay as it is); folders linked before this existed keep the one common time they had
    private fun autoKey(l: Link) = "autofree_link.${l.tree}"
    var autoRev by mutableStateOf(0)
    fun autoFor(l: Link): Int { autoRev; return prefs.getInt(autoKey(l), prefs.getInt("autofree_days", 0)) }
    fun setAuto(l: Link, days: Int) {
        prefs.edit().putInt(autoKey(l), days).putLong("autofree_last", 0L).apply(); autoRev++
        if (days > 0) scope.launch { autoFree() }
    }
    private suspend fun autoFree() {
        if (links.none { autoFor(it) > 0 }) return
        if (System.currentTimeMillis() - prefs.getLong("autofree_last", 0L) < 20 * 3_600_000L) return
        prefs.edit().putLong("autofree_last", System.currentTimeMillis()).apply()
        var n = 0; var bytes = 0L
        for (l in links.toList()) {
            val days = autoFor(l); if (days <= 0) continue
            val limit = System.currentTimeMillis() - days * 86_400_000L
            val old = runCatching { safeToFree(l) }.getOrDefault(emptyList()).filter { it.modified in 1 until limit }
            if (old.isEmpty()) continue
            val ms = loadMsgs(l.chatId); old.forEach { ms.remove(it.rel) }; saveMsgs(l.chatId, ms)
            withContext(Dispatchers.IO) { for (e in old) if (runCatching { deleteOnPhone(l, e.rel) }.getOrDefault(false)) { n++; bytes += e.size } }
        }
        if (n > 0) android.widget.Toast.makeText(Repo.app, tr("Speicher freigegeben: {0} ältere Dateien vom Handy entfernt ({1}) – sie bleiben in Telefiles.", n, android.text.format.Formatter.formatShortFileSize(Repo.app, bytes)), android.widget.Toast.LENGTH_LONG).show()
    }

    /** Step 2: delete them from the phone. They are taken out of the "deleted on the phone → Papierkorb" check first, so they stay in Telefiles. */
    fun doFree() {
        val f = free ?: return
        free = null
        scope.launch(Dispatchers.IO) {
            val l = f.link
            val ms = loadMsgs(l.chatId); f.files.forEach { ms.remove(it.first) }; saveMsgs(l.chatId, ms)
            var n = 0; var bytes = 0L
            for ((rel, size) in f.files) if (runCatching { deleteOnPhone(l, rel) }.getOrDefault(false)) { n++; bytes += size }
            withContext(Dispatchers.Main) {
                android.widget.Toast.makeText(Repo.app, tr("{0} Dateien vom Handy entfernt ({1} frei) – sie bleiben in Telefiles.", n, android.text.format.Formatter.formatShortFileSize(Repo.app, bytes)), android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }

    /** Deletes one file of a linked phone folder (by its path inside the folder). */
    private fun deleteOnPhone(l: Link, rel: String): Boolean {
        val tree = Uri.parse(l.tree)
        if (tree.scheme == "file") return File(File(tree.path ?: return false), rel).delete()
        // a folder picked in Android's picker: walk down by name, then delete the document (needs write access to the folder)
        val cr = Repo.app.contentResolver
        var docId = DocumentsContract.getTreeDocumentId(tree)
        for (part in rel.split('/')) {
            var next: String? = null
            cr.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId), arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { c ->
                while (c.moveToNext()) if (c.getString(1) == part) { next = c.getString(0); break }
            }
            docId = next ?: return false
        }
        return DocumentsContract.deleteDocument(cr, DocumentsContract.buildDocumentUriUsingTree(tree, docId))
    }
    // ---- which Telegram message is which file on the phone (folders picked with "access to all files"): for offline opening
    private val phoneIndex = java.util.concurrent.ConcurrentHashMap<String, String>()     // "chat:msg" -> absolute path
    @Volatile private var indexed = false
    fun rebuildIndex() {
        val idx = HashMap<String, String>()
        for (l in links) {
            val tree = Uri.parse(l.tree); if (tree.scheme != "file") continue
            val root = File(tree.path ?: continue)
            loadMsgs(l.chatId).forEach { (rel, v) -> idx[v.substringBefore('|')] = File(root, rel).path }
        }
        phoneIndex.clear(); phoneIndex.putAll(idx); indexed = true
    }
    fun localFor(chat: Long, msg: Long): String? {
        if (!indexed) rebuildIndex()
        return phoneIndex["$chat:$msg"]?.takeIf { File(it).isFile }
    }

    /** A linked phone folder that is also "offline verfügbar": what is in Telegram (e.g. dragged in on the Mac) is written into the
     *  phone folder itself (Download …), with the same subfolders – not only shown in Telefiles. Deleting stays connected both ways. */
    private suspend fun pullDown(l: Link) {
        val tree = Uri.parse(l.tree)
        if (tree.scheme != "file" || !Offline.folderOn(l.chatId) || Repo.offlineNow || !Repo.onWifi()) return
        val root = File(tree.path ?: return)
        val msgs = loadMsgs(l.chatId); val done = loadDone(l.chatId)
        val known = msgs.values.map { it.substringBefore('|') }.toHashSet()
        // every chat of the linked folder with its path on the phone
        val chats = ArrayList<Pair<Long, String>>()
        fun walk(id: Long, rel: String) { chats += id to rel; Repo.children(id).forEach { c -> walk(c.id, if (rel.isEmpty()) c.title else "$rel/${c.title}") } }
        walk(l.chatId, "")
        class Want(val chat: Long, val rel: String, val msg: J, val fid: Int, val name: String, val size: Long)
        val want = ArrayList<Want>()
        for ((cid, rel) in chats) {
            var from = 0L
            for (page in 0 until 60) {
                val r = TdClient.call(req("@type" to "getChatHistory", "chat_id" to cid, "from_message_id" to from, "offset" to 0, "limit" to 100, "only_local" to false))
                val ms = r.a("messages"); if (ms.isEmpty()) break
                for (m in ms) {
                    if (m.d("sending_state") != null || "$cid:${m.i("id")}" in known) continue
                    val p = parseContent(m.d("content") ?: continue)
                    val fid = p.file ?: continue
                    if (p.symbol == "text") continue
                    val id = m.i("id")
                    val name = when { p.symbol == "photo" -> "Foto_$id.jpg"; p.name == "Video" -> "Video_$id.mp4"; else -> (p.name ?: "Datei_$id").replace('/', '_') }
                    want += Want(cid, rel, m, fid, name, p.size)
                }
                from = ms.last().i("id")
            }
        }
        if (want.isEmpty()) return
        for ((i, w) in want.withIndex()) {
            if (Repo.offlineNow || !Repo.onWifi()) break
            val relFile = if (w.rel.isEmpty()) w.name else "${w.rel}/${w.name}"
            var target = File(root, relFile)
            // the same file is already there (e.g. it came from this phone before the link existed): only remember it
            if (!(target.isFile && target.length() == w.size)) {
                if (target.exists()) { val base = target.nameWithoutExtension; val ext = target.extension.let { if (it.isEmpty()) "" else ".$it" }; var k = 2; while (target.exists()) target = File(target.parentFile, "$base ($k)$ext").also { k++ } }
                Offline.work = tr("Ins Handy laden „{0}“: {1} von {2} – {3}", l.name, i + 1, want.size, w.name) to i.toFloat() / want.size
                val src = Offline.pathFor(w.fid) ?: Repo.path(w.fid) ?: continue
                val ok = withContext(Dispatchers.IO) { runCatching { target.parentFile?.mkdirs(); File(src).copyTo(target, true); true }.getOrDefault(false) }
                if (!ok) continue
                runCatching { android.media.MediaScannerConnection.scanFile(Repo.app, arrayOf(target.path), null, null) }
                if (!src.startsWith(File(Repo.app.filesDir, "offline").path)) Repo.release(listOf(w.fid))     // TDLib's copy is not needed twice
            }
            val rel = target.relativeTo(root).path
            done[rel] = "${target.length()}|${target.lastModified()}"; msgs[rel] = "${w.chat}:${w.msg.i("id")}"
            saveDone(l.chatId, done); saveMsgs(l.chatId, msgs)
        }
        Offline.work = null
        rebuildIndex(); Offline.rev++
    }
    private fun saveDone(chat: Long, m: Map<String, String>) { runCatching { val o = org.json.JSONObject(); m.forEach { (k, v) -> o.put(k, v) }; doneFile(chat).writeText(o.toString()) } }

    private class Entry(val uri: Uri, val rel: String, val name: String, val size: Long, val modified: Long)
    private class Dir(val docId: String, val rel: String, val name: String)

    private fun skip(name: String) = name.startsWith(".") || name.endsWith(".crdownload") || name.endsWith(".part") || name.endsWith(".tmp") || name.endsWith(".download")

    /** A folder read straight from the storage (file:// – the Download folder, with "Zugriff auf alle Dateien"). */
    private fun scanFiles(root: File): Pair<List<Entry>, List<Dir>> {
        val files = ArrayList<Entry>(); val dirs = ArrayList<Dir>()
        fun walk(dir: File, rel: String, depth: Int) {
            if (depth > 12 || files.size > 50_000) return
            for (f in dir.listFiles().orEmpty().sortedBy { it.name }) {
                if (skip(f.name)) continue
                val path = if (rel.isEmpty()) f.name else "$rel/${f.name}"
                if (f.isDirectory) { dirs += Dir(f.path, path, f.name); walk(f, path, depth + 1) }
                else files += Entry(Uri.fromFile(f), path, f.name, f.length(), f.lastModified())
            }
        }
        if (!root.canRead()) throw SecurityException("no access")
        walk(root, "", 0)
        return files to dirs
    }

    /** Is "Zugriff auf alle Dateien" granted? (Needed for the Download folder.) */
    fun allFiles(): Boolean = android.os.Build.VERSION.SDK_INT < 30 || android.os.Environment.isExternalStorageManager()
    val downloadDir: File get() = android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS)
    /** Opens the system page where the user allows "Zugriff auf alle Dateien" for Telefiles. */
    fun askAllFiles(ctx: android.content.Context) {
        val i = android.content.Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:" + ctx.packageName))
        runCatching { ctx.startActivity(i) }.onFailure { runCatching { ctx.startActivity(android.content.Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) } }
    }
    /** Step 1 for the Download folder (instead of the picker, which Android blocks for it). */
    fun pickDownload() {
        val uri = Uri.fromFile(downloadDir)
        if (links.any { it.tree == uri.toString() }) { Repo.error = tr("Der Download-Ordner ist schon verknüpft."); return }
        scope.launch {
            val (files, dirs) = runCatching { withContext(Dispatchers.IO) { scanFiles(downloadDir) } }.getOrElse { Repo.error = tr("Kein Zugriff auf den Download-Ordner."); return@launch }
            plan = Plan(uri, "Download", files.size, files.sumOf { it.size }, dirs.size)
        }
    }
    private fun scanAny(tree: Uri) = if (tree.scheme == "file") scanFiles(File(tree.path ?: "/")) else scan(tree)

    /** Everything in the linked folder: files (with path) and folders. */
    private fun scan(tree: Uri): Pair<List<Entry>, List<Dir>> {
        val files = ArrayList<Entry>(); val dirs = ArrayList<Dir>()
        val cr = Repo.app.contentResolver
        fun walk(docId: String, rel: String, depth: Int) {
            if (depth > 12 || files.size > 50_000) return
            val kids = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
            cr.query(kids, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED), null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0); val name = c.getString(1) ?: continue; val mime = c.getString(2) ?: ""
                    if (skip(name)) continue
                    val path = if (rel.isEmpty()) name else "$rel/$name"
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) { dirs += Dir(id, path, name); walk(id, path, depth + 1) }
                    else files += Entry(DocumentsContract.buildDocumentUriUsingTree(tree, id), path, name, c.getLong(3), c.getLong(4))
                }
            }
        }
        walk(DocumentsContract.getTreeDocumentId(tree), "", 0)
        return files to dirs
    }

    /** Step 1: the user picked a folder; show what would happen. */
    fun pick(tree: Uri) {
        // read and write: write is needed to delete a file here when you delete it in Telefiles
        runCatching { Repo.app.contentResolver.takePersistableUriPermission(tree, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
            .onFailure { runCatching { Repo.app.contentResolver.takePersistableUriPermission(tree, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) } }
        if (links.any { it.tree == tree.toString() }) { Repo.error = tr("Dieser Ordner ist schon verknüpft."); return }
        scope.launch {
            val (files, dirs) = withContext(Dispatchers.IO) { scan(tree) }
            val name = DocumentsContract.getTreeDocumentId(tree).substringAfterLast('/').substringAfterLast(':').ifEmpty { tr("Handy-Ordner") }
            plan = Plan(tree, name, files.size, files.sumOf { it.size }, dirs.size)
        }
    }

    /** Step 2: confirmed – a new Telegram folder of the same name, then everything is sent. */
    fun confirm() {
        val p = plan ?: return
        plan = null
        scope.launch {
            val chat = Repo.syncRootFolder(p.name) ?: run { Repo.error = tr("Ordner konnte nicht angelegt werden."); return@launch }
            links = links + Link(p.tree.toString(), chat, p.name); prefs.edit().putInt("autofree_link.${p.tree}", 0).apply(); save()
            run(links.last())
        }
    }

    fun unlink(l: Link) { links = links.filter { it !== l }; save(); runCatching { Repo.app.contentResolver.releasePersistableUriPermission(Uri.parse(l.tree), android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) } }

    /** All links: new files go to Telegram. Also starts the 15-minute repetition while the app is open. */
    fun runAll(delayMs: Long = 0) {
        listen()
        if (!loopStarted) { loopStarted = true; scope.launch { while (true) { delay(15 * 60_000L); runAll() } } }
        if (links.isEmpty() || running) return
        if (!Repo.onWifi()) { Repo.wifiWanted = true; return }       // phone folders are sent only in WLAN
        scope.launch { delay(delayMs); if (running) return@launch; for (l in links.toList()) run(l); runCatching { autoFree() } }
    }

    private suspend fun run(l: Link) {
        if (running) return
        running = true
        try {
            val tree = Uri.parse(l.tree)
            val (files, _) = runCatching { withContext(Dispatchers.IO) { scanAny(tree) } }.getOrElse { Repo.error = if (tree.scheme == "file") tr("„{0}“: Telefiles braucht wieder „Zugriff auf alle Dateien“ (Einstellungen → Apps → Telefiles).", l.name) else tr("„{0}“: kein Zugriff mehr auf den Handy-Ordner – bitte neu verknüpfen.", l.name); return }
            val done = loadDone(l.chatId)
            listen()
            // deleted on the phone: into the Papierkorb in Telegram (30 days, can be restored). Only files sent since this exists are known.
            // Safety: when (almost) everything is missing at once – storage not ready, access lost – nothing is deleted.
            val msgs = loadMsgs(l.chatId)
            val present = files.map { it.rel }.toHashSet()
            // entries whose message is no longer in Telegram (deleted on the Mac, already in the Papierkorb …) are just forgotten
            val gone = HashMap<String, J>()
            for (rel in msgs.keys.filter { it !in present }) {
                val (cid, mid) = msgs[rel]!!.substringBefore('|').split(":").let { (it.getOrNull(0)?.toLongOrNull() ?: 0L) to (it.getOrNull(1)?.toLongOrNull() ?: 0L) }
                val m = TdClient.call(req("@type" to "getMessage", "chat_id" to cid, "message_id" to mid))
                if (m.type == "message") gone[rel] = m
                else if (m.i("code") == 404L || m.i("code") == 400L || m.s("message")?.contains("not found", true) == true) { msgs.remove(rel); done.remove(rel) }
            }
            saveMsgs(l.chatId, msgs); saveDone(l.chatId, done)
            // Safety: when very many are missing at once (storage not ready, a card out …) nothing happens the first time.
            // Still missing on a later run (at least 10 minutes on) means they were really deleted on the phone: then they go too.
            val many = gone.size >= 20 && gone.size * 2 > msgs.size
            val sig = gone.keys.sorted().hashCode().toString()
            val seenKey = "phonesync_missing_${l.chatId}"
            val seen = prefs.getString(seenKey, "")!!.split('|')
            val confirmed = many && seen.getOrNull(0) == sig && System.currentTimeMillis() - (seen.getOrNull(1)?.toLongOrNull() ?: Long.MAX_VALUE) >= 10 * 60_000L
            if (gone.isNotEmpty() && files.isNotEmpty() && (!many || confirmed)) {
                for ((rel, m) in gone) {
                    Repo.delete(Repo.makeItem(m.i("chat_id"), listOf(m)), fromSync = true)
                    msgs.remove(rel); done.remove(rel)
                }
                saveMsgs(l.chatId, msgs); saveDone(l.chatId, done)
                prefs.edit().remove(seenKey).apply()
            } else if (many) {
                if (seen.getOrNull(0) != sig) {         // said once per change, not every 15 minutes
                    prefs.edit().putString(seenKey, "$sig|${System.currentTimeMillis()}").apply()
                    Repo.error = tr("„{0}“: {1} Dateien fehlen auf dem Handy. Fehlen sie in 15 Minuten noch, kommen sie in Telefiles in den Papierkorb (30 Tage wiederherstellbar).", l.name, gone.size)
                }
            } else prefs.edit().remove(seenKey).apply()
            val todo = files.filter { done[it.rel] != "${it.size}|${it.modified}" && it.size > 0 && it.size <= Repo.maxFileSize }
            val folderOf = HashMap<String, Long?>(); folderOf[""] = l.chatId
            suspend fun folder(rel: String): Long? {
                folderOf[rel]?.let { return it }
                val parentRel = rel.substringBeforeLast('/', "")
                val parent = folder(parentRel) ?: return null
                val id = Repo.syncSubfolder(parent, rel.substringAfterLast('/'))
                folderOf[rel] = id
                return id
            }
            Repo.enqueue(todo.map { Repo.Waiting(it.uri.toString(), it.name, it.size) })      // the uploads bar counts them all in
            for ((i, e) in todo.withIndex()) {
                val target = folder(e.rel.substringBeforeLast('/', "")) ?: continue
                Repo.treeStatus = tr("Sync „{0}“: {1} von {2} – {3}", l.name, i + 1, todo.size, e.name)
                Repo.syncSend(e.uri, e.name, target)?.let { tmp -> pendingRel[tmp] = Triple(l.chatId, e.rel, target) }
                done[e.rel] = "${e.size}|${e.modified}"; saveDone(l.chatId, done)
                delay(1200)
            }
            runCatching { pullDown(l) }.onFailure { Offline.work = null; Repo.dlLog("Ins Handy laden: ${it.message}") }
            lastRun = System.currentTimeMillis(); prefs.edit().putLong("phonesync_last", lastRun).apply()
        } finally { running = false; Repo.treeStatus = null }
    }
}

/** List of linked phone folders, with "add", "sync now" and "unlink". */
@Composable
fun PhoneSyncDialog(onAdd: () -> Unit, close: () -> Unit) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    // back from the system settings with "Zugriff auf alle Dateien" allowed: go on with the Download folder by itself
    var waitingForAccess by remember { mutableStateOf(false) }
    val owner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val ob = androidx.lifecycle.LifecycleEventObserver { _, e -> if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME && waitingForAccess && PhoneSync.allFiles()) { waitingForAccess = false; PhoneSync.pickDownload() } }
        owner.lifecycle.addObserver(ob); onDispose { owner.lifecycle.removeObserver(ob) }
    }
    GlassAlertDialog(onDismissRequest = close, shape = RoundedCornerShape(28.dp),
        title = { Text(tr("Handy-Ordner synchronisieren")) },
        text = {
            Column {
                Text(tr("Ein Ordner deines Handys (z. B. „Download“) wird mit einem Telegram-Ordner verknüpft: alles darin wird gesendet, neue Dateien folgen beim Öffnen der App und alle 15 Minuten, solange sie offen ist. Löschen gilt in beide Richtungen: was du auf dem Handy löschst, kommt in Telefiles in den Papierkorb (30 Tage, wiederherstellbar); was du in Telefiles löschst, wird auf dem Handy gelöscht – für Dateien, die ab jetzt gesendet werden."),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(12.dp))
                if (PhoneSync.links.isEmpty()) Text(tr("Noch kein Ordner verknüpft."), color = MaterialTheme.colorScheme.onSurfaceVariant)
                PhoneSync.links.forEach { l ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(l.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(tr("→ Telegram-Ordner „{0}“", Repo.folders.firstOrNull { it.id == l.chatId }?.title ?: l.name), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                        }
                        TextButton({ PhoneSync.unlink(l) }) { Text(tr("Trennen")) }
                    }
                    // like Google Photos: what is safely in Telegram can leave the phone
                    OutlinedButton({ PhoneSync.checkFree(l) }, Modifier.fillMaxWidth().padding(bottom = 6.dp), enabled = PhoneSync.freeChecking == null) {
                        Text(if (PhoneSync.freeChecking == l) tr("Prüfe, was sicher in Telegram ist …") else tr("Speicher auf dem Handy freigeben"))
                    }
                    // automatically, for this folder only
                    Text(tr("Automatisch Speicher freigeben"), style = MaterialTheme.typography.labelLarge)
                    Text(tr("Dateien dieses Ordners, die älter sind als …, werden vom Handy gelöscht, sobald sie sicher in Telegram liegen. In Telefiles bleiben sie. „Aus“: nie."),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(top = 6.dp, bottom = 10.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        PhoneSync.autoOptions.forEach { (label, d) -> GlassChip(label, PhoneSync.autoFor(l) == d) { PhoneSync.setAuto(l, d) } }
                    }
                }
                // the Download folder cannot be picked in Android's folder picker (Android 11 and newer): it goes through "Zugriff auf alle Dateien"
                if (PhoneSync.links.none { it.tree.startsWith("file:") }) {
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton({ if (PhoneSync.allFiles()) PhoneSync.pickDownload() else { waitingForAccess = true; PhoneSync.askAllFiles(ctx) } }, Modifier.fillMaxWidth()) {
                        Text(tr("Download-Ordner verknüpfen"))
                    }
                    if (!PhoneSync.allFiles()) Text(tr("Android lässt den Download-Ordner nicht über die normale Ordnerauswahl zu. Dafür braucht Telefiles „Zugriff auf alle Dateien“ – du erlaubst das gleich in den Einstellungen. Telefiles liest damit nur die Ordner, die du hier verknüpfst."),
                        Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (PhoneSync.lastRun > 0) Text(tr("Zuletzt: ") + java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT, I18n.locale).format(java.util.Date(PhoneSync.lastRun)),
                    Modifier.padding(top = 8.dp), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = { TextButton(onAdd) { Text(tr("Ordner verknüpfen …")) } },
        dismissButton = { Row { if (PhoneSync.links.isNotEmpty()) TextButton({ PhoneSync.runAll() }, enabled = !PhoneSync.running) { Text(if (PhoneSync.running) tr("Läuft …") else tr("Jetzt synchronisieren")) }; TextButton(close) { Text(tr("Schließen")) } } })

    PhoneSync.free?.let { f ->
        GlassAlertDialog(onDismissRequest = { PhoneSync.free = null }, shape = RoundedCornerShape(28.dp),
            title = { Text(tr("Speicher freigeben")) },
            text = { Text(if (f.files.isEmpty()) tr("In „{0}“ ist gerade nichts, das schon vollständig in Telegram liegt.", f.link.name)
                else tr("{0} Dateien ({1}) aus „{2}“ liegen vollständig in Telegram. ", f.files.size, android.text.format.Formatter.formatShortFileSize(Repo.app, f.bytes), f.link.name) +
                    tr("Sie werden vom Handy gelöscht und bleiben in Telefiles – dort kannst du sie jederzeit öffnen oder wieder herunterladen.\n\nDateien, die noch nicht fertig gesendet sind, bleiben auf dem Handy.")) },
            confirmButton = { if (f.files.isNotEmpty()) TextButton({ PhoneSync.doFree() }) { Text(tr("Vom Handy löschen")) } else TextButton({ PhoneSync.free = null }) { Text("OK") } },
            dismissButton = { if (f.files.isNotEmpty()) TextButton({ PhoneSync.free = null }) { Text(tr("Abbrechen")) } })
    }
    PhoneSync.plan?.let { p ->
        GlassAlertDialog(onDismissRequest = { PhoneSync.plan = null }, shape = RoundedCornerShape(28.dp),
            title = { Text(tr("„{0}“ verknüpfen?", p.name)) },
            text = { Text(tr("{0} Dateien ({1}) werden in einen neuen Telegram-Ordner „{2}“ gesendet", p.files, android.text.format.Formatter.formatShortFileSize(Repo.app, p.bytes), p.name) +
                (if (p.dirs > 0) tr(", die {0} Unterordner werden zu Unterordnern (Telegram erlaubt nur wenige neue Ordner pro Tag, das kann dauern).", p.dirs) else ".") +
                tr("\n\nDas läuft im Hintergrund, solange die App offen ist. Dateien über {0} GB werden übersprungen.", if (Repo.isPremium) "4" else "2")) },
            confirmButton = { TextButton({ PhoneSync.confirm() }) { Text(tr("Verknüpfen")) } },
            dismissButton = { TextButton({ PhoneSync.plan = null }) { Text(tr("Abbrechen")) } })
    }
}

package app.telefiles

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * ZIP optimizer (phone version). A ZIP "follows the rules" when it is one post named after the folder with a table of contents
 * stored in the settings channel. With that table of contents the ZIP can be looked into and single files can be downloaded.
 * The phone can add the missing table of contents to a single ZIP: it only reads the end of the file (the "central directory"),
 * not the whole archive. Re-packing (download, unpack, pack, upload again) is in ZipRepack.kt and only done after a warning.
 */
object ZipOpt {
    class Candidate(val chatId: Long, val key: String, val folderName: String, val parts: Int, val size: Long, val reason: String, val indexOnly: Boolean, val fileId: Int?, val messages: List<J> = emptyList()) {
        val id get() = "$chatId|$key"
        /** Phone can re-pack when every part is a .zip or a ".z01"-style part. */
        val repackable get() = !indexOnly && messages.isNotEmpty() && messages.all { m -> (m.d("content")?.d("document")?.s("file_name") ?: "").lowercase().let { n -> n.endsWith(".zip") || Regex(""".*\.z\d\d$""").matches(n) } }
    }

    var scanning by mutableStateOf(false)
    var candidates by mutableStateOf<List<Candidate>>(emptyList())
    var working by mutableStateOf<String?>(null)      // id of the ZIP being indexed
    var status by mutableStateOf<String?>(null)
    var fraction by mutableStateOf<Float?>(null)
    var failed by mutableStateOf<Set<String>>(emptySet())
    var finished by mutableStateOf<Set<String>>(emptySet())
    private const val MARKER = "TELEFILES-ZIPINDEX"

    /** Name of the archive without part markers; null when the name is no ZIP. */
    fun clusterKey(name: String): String? {
        val ext = name.substringAfterLast('.', "").lowercase(); val lower = name.lowercase()
        val isZ = ext.length == 3 && ext[0] == 'z' && ext != "zip" && ext.drop(1).toIntOrNull() != null
        val isNum = ext.length == 3 && ext.toIntOrNull() != null && lower.contains(".zip.")
        if (!(ext == "zip" || isZ || isNum)) return null
        var n = name.substringBeforeLast('.', name)
        if (n.lowercase().endsWith(".zip")) n = n.substringBeforeLast('.')
        for (p in listOf(""" \(Teil \d+ von \d+\)$""", """(?i)[._ -]?part ?\d+$""", """(?i)[._ -]teil ?\d+$""")) n = n.replace(Regex(p), "")
        n = n.trim()
        return n.ifEmpty { null }
    }

    fun settingsChat() = Repo.chats.entries.firstOrNull { it.value.s("title") == Repo.SETTINGS_TITLE && Repo.isManaged(it.value) }?.key

    /** Which "chat|key" pairs already have a table of contents (captions only, nothing is downloaded). */
    private suspend fun knownIndexes(): Set<String> {
        val out = HashSet<String>()
        val sc = settingsChat() ?: return out
        var from = 0L
        for (page in 0 until 60) {
            val r = TdClient.call(req("@type" to "getChatHistory", "chat_id" to sc, "from_message_id" to from, "offset" to 0, "limit" to 100, "only_local" to false))
            val msgs = r.a("messages")
            if (r.type == "error" || msgs.isEmpty()) break
            for (m in msgs) { val cap = m.d("content")?.d("caption")?.s("text") ?: continue; if (cap.startsWith("$MARKER|")) out.add(cap.removePrefix("$MARKER|")) }
            from = msgs.last().i("id")
        }
        return out
    }

    suspend fun scan() {
        if (scanning || working != null) return
        scanning = true; status = null
        try {
            val known = knownIndexes()
            val trash = Repo.trashChatId()
            val found = ArrayList<Candidate>()
            for (f in Repo.folders.toList()) {
                if (Repo.chats[f.id]?.s("title") == Repo.SETTINGS_TITLE || f.id == trash) continue
                val clusters = LinkedHashMap<String, MutableList<J>>()
                var from = 0L
                for (page in 0 until 40) {
                    val r = TdClient.call(req("@type" to "getChatHistory", "chat_id" to f.id, "from_message_id" to from, "offset" to 0, "limit" to 100, "only_local" to false))
                    val msgs = r.a("messages")
                    if (r.type == "error" || msgs.isEmpty()) break
                    for (m in msgs) {
                        val c = m.d("content") ?: continue
                        if (c.s("@type") != "messageDocument") continue
                        val name = c.d("document")?.s("file_name") ?: continue
                        val key = clusterKey(name) ?: continue
                        clusters.getOrPut(key) { ArrayList() }.add(m)
                    }
                    from = msgs.last().i("id")
                }
                for ((key, list) in clusters) {
                    val msgs = list.sortedBy { it.i("id") }
                    val size = msgs.sumOf { it.d("content")?.d("document")?.d("document")?.i("size") ?: 0L }
                    var expected: Int? = null
                    for (m in msgs) {
                        val cap = m.d("content")?.d("caption")?.s("text") ?: continue
                        val hit = Regex("""^.+? – (\d+) ZIP-Teile""").find(cap)
                        if (hit != null) { expected = hit.groupValues[1].toInt(); break }
                    }
                    if (expected != null && expected!! > msgs.size) continue          // parts are missing: nothing safe to rebuild
                    val hasIndex = "${f.id}|$key" in known
                    val structured = msgs.size == 1 || (expected == msgs.size && msgs.all { it.i("media_album_id") != 0L })
                    if (structured && hasIndex) continue
                    val why = ArrayList<String>()
                    if (!structured) why.add(tr("{0} Teile nicht als ein Post", msgs.size))
                    if (!hasIndex) why.add(tr("kein Inhaltsverzeichnis"))
                    val fid = if (msgs.size == 1) parseContent(msgs[0].d("content") ?: J()).file else null
                    found.add(Candidate(f.id, key, Repo.pathName(f), msgs.size, size, why.joinToString(" · "), msgs.size == 1 && structured, fid, msgs))
                }
            }
            candidates = found.sortedWith(compareByDescending<Candidate> { it.indexOnly }.thenBy { it.size })
            finished = emptySet()
        } finally { scanning = false }
    }

    /** Adds the missing table of contents for one single ZIP. */
    suspend fun index(c: Candidate): Boolean {
        val fid = c.fileId ?: return false
        if (working != null) return false
        working = c.id; status = tr("Lese Inhaltsverzeichnis von „{0}“ …", c.key)
        val ok = try {
            val entries = readEntries(fid, c.size)
            if (entries.isNullOrEmpty()) false else store(c.chatId, c.key, entries)
        } finally { working = null }
        if (ok) { finished = finished + c.id; status = tr("Inhaltsverzeichnis für „{0}“ gespeichert.", c.key) } else { failed = failed + c.id; status = tr("„{0}“: Inhaltsverzeichnis konnte nicht gelesen werden.", c.key) }
        return ok
    }

    suspend fun indexAll() {
        for (c in candidates.filter { it.indexOnly && it.id !in finished }) index(c)
    }

    /** Index for the ZIP opened in the viewer (single part only). */
    suspend fun indexItem(item: Item): Boolean {
        val fid = item.mainFileId ?: return false
        val key = clusterKey(item.fileName ?: item.title) ?: return false
        val c = Candidate(item.chatId, key, "", 1, item.size, "", true, fid)
        return index(c)
    }

    private suspend fun readRange(fid: Int, off: Long, n: Int): ByteArray? {
        val out = java.io.ByteArrayOutputStream(); var got = 0
        while (got < n) {
            val b = Repo.readStream(fid, off + got, n - got, (n - got).toLong()) ?: return null
            if (b.isEmpty()) return null
            out.write(b); got += b.size
        }
        return out.toByteArray()
    }

    private fun u16(b: ByteArray, p: Int) = (b[p].toInt() and 0xFF) or ((b[p + 1].toInt() and 0xFF) shl 8)
    private fun u32(b: ByteArray, p: Int) = ByteBuffer.wrap(b, p, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
    private fun u64(b: ByteArray, p: Int) = ByteBuffer.wrap(b, p, 8).order(ByteOrder.LITTLE_ENDIAN).long

    /** Reads the file list from the end of a ZIP (ZIP64 included) without downloading the archive. */
    suspend fun readEntries(fid: Int, size: Long): List<Repo.ZipFileEntry>? = withContext(Dispatchers.IO) {
        if (size < 22) return@withContext null
        val tailLen = minOf(size, 70_000L).toInt()
        val tail = readRange(fid, size - tailLen, tailLen) ?: return@withContext null
        var e = -1
        for (i in tail.size - 22 downTo 0) if (u32(tail, i) == 0x06054b50L) { e = i; break }
        if (e < 0) return@withContext null
        var count = u16(tail, e + 10).toLong(); var cdSize = u32(tail, e + 12); var cdOff = u32(tail, e + 16)
        if (cdOff == 0xFFFFFFFFL || cdSize == 0xFFFFFFFFL || count == 0xFFFFL) {
            if (e < 20 || u32(tail, e - 20) != 0x07064b50L) return@withContext null
            val z64 = u64(tail, e - 20 + 8)
            val rec = readRange(fid, z64, 56) ?: return@withContext null
            if (u32(rec, 0) != 0x06064b50L) return@withContext null
            count = u64(rec, 32); cdSize = u64(rec, 40); cdOff = u64(rec, 48)
        }
        if (cdSize <= 0 || cdSize > 96L * 1024 * 1024) return@withContext null
        val cd = readRange(fid, cdOff, cdSize.toInt()) ?: return@withContext null
        val out = ArrayList<Repo.ZipFileEntry>()
        var p = 0
        while (p + 46 <= cd.size && u32(cd, p) == 0x02014b50L) {
            val flags = u16(cd, p + 8)
            var comp = u32(cd, p + 20); var unc = u32(cd, p + 24)
            val nl = u16(cd, p + 28); val xl = u16(cd, p + 30); val cl = u16(cd, p + 32)
            var off = u32(cd, p + 42)
            if (p + 46 + nl + xl > cd.size) break
            val raw = cd.copyOfRange(p + 46, p + 46 + nl)
            if (unc == 0xFFFFFFFFL || comp == 0xFFFFFFFFL || off == 0xFFFFFFFFL) {
                var q = p + 46 + nl; val end = q + xl
                while (q + 4 <= end) {
                    val id = u16(cd, q); val len = u16(cd, q + 2)
                    if (id == 1) {
                        var r = q + 4
                        if (unc == 0xFFFFFFFFL && r + 8 <= end) { unc = u64(cd, r); r += 8 }
                        if (comp == 0xFFFFFFFFL && r + 8 <= end) { comp = u64(cd, r); r += 8 }
                        if (off == 0xFFFFFFFFL && r + 8 <= end) { off = u64(cd, r) }
                        break
                    }
                    q += 4 + len
                }
            }
            val name = if (flags and 0x800 != 0) String(raw, Charsets.UTF_8) else {
                val s = String(raw, Charsets.UTF_8); if (s.contains('�')) String(raw, charset("IBM437")) else s
            }
            if (!name.endsWith("/") && !name.startsWith("__MACOSX/") && !name.endsWith(".DS_Store")) out.add(Repo.ZipFileEntry(name, unc))
            p += 46 + nl + xl + cl
        }
        out
    }

    /** Stores the table of contents in the settings channel, in the same form the Mac app uses. */
    suspend fun store(chatId: Long, key: String, entries: List<Repo.ZipFileEntry>): Boolean {
        val sc = settingsChat() ?: return false
        val arr = org.json.JSONArray()
        entries.forEach { arr.put(org.json.JSONObject().put("path", it.path).put("size", it.size).apply { it.part?.let { p -> put("part", p) } }) }
        val f = File(Repo.app.cacheDir, "zipindex-${System.currentTimeMillis()}.json")
        withContext(Dispatchers.IO) { f.writeText(arr.toString()) }
        val r = TdClient.call(req("@type" to "sendMessage", "chat_id" to sc, "input_message_content" to req(
            "@type" to "inputMessageDocument",
            "document" to req("@type" to "inputDocument", "document" to req("@type" to "inputFileLocal", "path" to f.path), "disable_content_type_detection" to true),
            "caption" to req("@type" to "formattedText", "text" to "$MARKER|$chatId|$key"))))
        return r.type != "error"
    }
}

/** Settings page "ZIP-Dateien optimieren". */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ZipOptimizerPage() {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    // checked again every time the page opens: the list kept from before may name ZIPs that got their table of contents in the meantime (e.g. from the Mac)
    LaunchedEffect(Unit) { if (!ZipOpt.scanning && ZipOpt.working == null) ZipOpt.scan() }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
        Text(tr("ZIP-Dateien, die nicht den Regeln der App folgen (ein Post, benannt wie der Ordner, mit Inhaltsverzeichnis). Mit Inhaltsverzeichnis kannst du in die ZIP hineinschauen und einzelne Dateien herunterladen, ohne alles zu laden."),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(6.dp))
        Text(tr("Einzelne ZIPs ohne Verzeichnis kann das Handy selbst reparieren: Es liest nur das Ende der Datei, nichts wird komplett geladen. Geteilte ZIPs kann das Handy auch neu verpacken (laden, entpacken, neu packen, hochladen). Das dauert länger, die App muss dabei offen bleiben, der Bildschirm bleibt an. Auch ZIPs in „.z01“-Teilen und sehr große Einzeldateien (werden in ZIP-Teile geschnitten) gehen."),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f))
        Spacer(Modifier.height(12.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            val todo = ZipOpt.candidates.count { it.indexOnly && it.id !in ZipOpt.finished }
            Button({ scope.launch { ZipOpt.indexAll() } }, enabled = todo > 0 && ZipOpt.working == null && !ZipOpt.scanning) { Text(if (todo > 1) tr("Alle {0} reparieren", todo) else tr("Reparieren")) }
            Spacer(Modifier.weight(1f))
            if (ZipOpt.scanning) CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
            IconButton({ scope.launch { ZipOpt.scan() } }, enabled = !ZipOpt.scanning && ZipOpt.working == null) { Icon(Icons.Filled.Refresh, tr("Neu prüfen")) }
        }
        ZipOpt.status?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(vertical = 4.dp)) }
        Spacer(Modifier.height(8.dp))
        if (ZipOpt.candidates.isEmpty()) Text(if (ZipOpt.scanning) tr("Suche …") else tr("Alle ZIP-Dateien sind in Ordnung."), color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(vertical = 24.dp))
        ZipOpt.candidates.forEachIndexed { i, c ->
            androidx.compose.runtime.CompositionLocalProvider(LocalRowShape provides rowShape(i, ZipOpt.candidates.size)) {
                Box(Modifier.padding(vertical = 1.dp)) { Box(Modifier.clip(LocalRowShape.current).background(rowBg())) {
                    val done = c.id in ZipOpt.finished
                    CardRow({}, null, { SymbolTile("doc") }, c.key,
                        android.text.format.Formatter.formatShortFileSize(ctx, c.size) + " · " + (if (done) tr("Verzeichnis gespeichert") else c.reason) + " · " + c.folderName,
                        action = {
                            when {
                                done -> Text(tr("Fertig"), color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(end = 12.dp))
                                ZipOpt.working == c.id -> CircularProgressIndicator(Modifier.padding(end = 12.dp).size(22.dp), strokeWidth = 2.dp)
                                c.indexOnly -> FilledTonalButton({ scope.launch { ZipOpt.index(c) } }, enabled = ZipOpt.working == null, modifier = Modifier.padding(end = 8.dp)) { Text(if (c.id in ZipOpt.failed) tr("Nochmal") else tr("Reparieren")) }
                                c.repackable -> FilledTonalButton({ scope.launch { ZipRepack.run(c) } }, enabled = ZipOpt.working == null, modifier = Modifier.padding(end = 8.dp)) { Text(if (c.id in ZipOpt.failed) tr("Nochmal") else tr("Neu verpacken")) }
                                else -> Text("Mac-App", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(end = 12.dp))
                            }
                        })
                } }
            }
        }
        Spacer(Modifier.height(24.dp))
    }
}

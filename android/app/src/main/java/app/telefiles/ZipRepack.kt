package app.telefiles

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Full ZIP optimization on the phone: download all parts, unpack, pack again by the app's rules (one folder named like the archive,
 * parts below the Telegram limit), upload as one post, store the table of contents, and only then move the old files to the Papierkorb.
 * The old files stay untouched until everything new is uploaded. Temporary files are deleted at the end (also on failure).
 */
object ZipRepack {
    private fun step(text: String, f: Float?) { ZipOpt.status = text; ZipOpt.fraction = f }

    suspend fun run(c: ZipOpt.Candidate): Boolean {
        if (ZipOpt.working != null || !c.repackable) return false
        // rough time: download, unpack + pack, upload
        if (!Repo.confirmBig(c.size, c.size * 2, repack = true)) return false
        ZipOpt.working = c.id
        val work = File(Repo.app.cacheDir, "optimize-${System.currentTimeMillis()}")
        val temp = ArrayList<Int>()
        val sentIds = ArrayList<Long>()
        var ok = false
        var err: String? = null
        try {
            val unDir = File(work, "un").apply { mkdirs() }
            val packDir = File(work, "pack").apply { mkdirs() }
            // 1. download every part
            val parts = ArrayList<String>()
            val partNames = ArrayList<String>()
            for ((i, m) in c.messages.withIndex()) {
                val fid = parseContent(m.d("content") ?: J()).file ?: run { err = tr("Teil {0} hat keine Datei.", i + 1); return false }
                val size = m.d("content")?.d("document")?.d("document")?.i("size") ?: 0L
                if (!Repo.wasLocal(fid)) temp += fid
                val poll = kotlinx.coroutines.CoroutineScope(Dispatchers.Default).launchPoll(fid, size) { f -> step(tr("Lade Teil {0} von {1} … {2} %", i + 1, c.messages.size, (f * 100).toInt()), (i + f) / c.messages.size * 0.3f) }
                val p = Repo.path(fid)
                poll.cancel()
                if (p == null) { err = tr("Teil {0} konnte nicht geladen werden.", i + 1); return false }
                parts += p
                partNames += (m.d("content")?.d("document")?.s("file_name") ?: "")
            }
            // 2. unpack (files go below "un/", the common top folder is dropped)
            step(tr("Entpacke …"), 0.3f)
            val rels = ArrayList<Pair<String, Long>>()
            val total = c.size.coerceAtLeast(1)
            var done = 0L
            val closers = ArrayList<java.io.Closeable>()
            try {
            withContext(Dispatchers.IO) {
                class Src(val name: String, val csize: Long, val open: () -> java.io.InputStream)
                val srcs = ArrayList<Src>()
                val isSplit = partNames.any { Regex(""".*\.z\d\d$""", RegexOption.IGNORE_CASE).matches(it) }
                if (isSplit) {
                    fun ord(n: String) = if (n.lowercase().endsWith(".zip")) Int.MAX_VALUE else n.takeLast(2).toIntOrNull() ?: 0
                    val ordered = parts.indices.sortedBy { ord(partNames[it]) }.map { File(parts[it]) }
                    val z = SplitZip(ordered); closers += z
                    z.entries().filter { !it.isDirectory }.forEach { e -> srcs += Src(e.name, e.csize) { z.open(e) } }
                } else for (p in parts) {
                    val z = ZipFile(p); closers += z
                    z.entries().asSequence().filter { !it.isDirectory }.forEach { e -> srcs += Src(e.name, e.compressedSize) { z.getInputStream(e) } }
                }
                val clean = srcs.filter { !it.name.startsWith("__MACOSX/") && !it.name.endsWith(".DS_Store") && !it.name.contains("..") }
                val tops = clean.map { it.name.substringBefore('/', "") }.toSet()
                val strip = tops.size == 1 && tops.first().isNotEmpty() && clean.all { it.name.contains('/') }
                for (e in clean) {
                    val rel = if (strip) e.name.substringAfter('/') else e.name
                    val out = File(unDir, rel)
                    out.parentFile?.mkdirs()
                    e.open().use { ins -> out.outputStream().buffered().use { ins.copyTo(it) } }
                    rels += rel to out.length()
                    done += e.csize.coerceAtLeast(0)
                    step(tr("Entpacke … {0} Dateien", rels.size), 0.3f + 0.2f * (done.toFloat() / total).coerceIn(0f, 1f))
                }
            }
            } finally { closers.forEach { runCatching { it.close() } } }
            if (rels.isEmpty()) { err = tr("Entpacken ist fehlgeschlagen (keine Dateien gefunden)."); return false }
            Repo.release(temp.toList()); temp.clear()               // parts are no longer needed: free the space before packing
            // 3. pack by our rules
            val limit = Repo.maxFileSize / 10 * 9
            val huge = rels.filter { it.second > limit }
            val sorted = rels.filter { it.second <= limit }.sortedBy { it.first }
            val groups = ArrayList<MutableList<Pair<String, Long>>>().apply { add(ArrayList()) }
            var cur = 0L
            for (f in sorted) { if (cur + f.second > limit && groups.last().isNotEmpty()) { groups.add(ArrayList()); cur = 0 }; groups.last().add(f); cur += f.second }
            if (sorted.isEmpty()) groups.clear()
            val zips = ArrayList<File>()
            val allBytes = sorted.sumOf { it.second }.coerceAtLeast(1)
            var packed = 0L
            withContext(Dispatchers.IO) {
                for ((gi, g) in groups.withIndex()) {
                    val zname = if (groups.size == 1) "${c.key}.zip" else "${c.key} (Teil ${gi + 1} von ${groups.size}).zip" /* parsed by every app: stays German */
                    val zf = File(packDir, zname.replace('/', '-'))
                    ZipOutputStream(zf.outputStream().buffered()).use { zo ->
                        zo.setLevel(Deflater.BEST_SPEED)
                        for ((rel, size) in g) {
                            val src = File(unDir, rel)
                            zo.putNextEntry(ZipEntry("${c.key}/$rel"))
                            src.inputStream().use { it.copyTo(zo, 256 * 1024) }
                            zo.closeEntry()
                            src.delete()                          // frees space while packing
                            packed += size
                            step(tr("Verpacke … {0} %", (packed * 100 / allBytes).toInt()), 0.5f + 0.2f * packed.toFloat() / allBytes)
                        }
                    }
                    zips += zf
                }
            }
            // files bigger than Telegram's limit: each one as a split ZIP (name.z01, name.z02, ..., name.zip) of its own post, like the Mac app
            class Post(val key: String, val zips: List<File>, val entries: List<Repo.ZipFileEntry>, val caption: String?)
            val posts = ArrayList<Post>()
            if (groups.isNotEmpty()) {
                val entries = groups.flatMapIndexed { gi, g -> g.map { (rel, size) -> Repo.ZipFileEntry("${c.key}/$rel", size, if (groups.size > 1) gi + 1 else null) } }
                posts += Post(c.key, zips, entries, null)
            }
            for ((hi, h) in huge.withIndex()) {
                val base = h.first.substringAfterLast('/')
                val hd = File(packDir, "huge$hi").apply { mkdirs() }
                val parts2 = withContext(Dispatchers.IO) {
                    SplitZip.writeSingle(File(unDir, h.first), base, hd, base, limit) { b -> step(tr("Teile „{0}“ in ZIP-Teile … {1} %", base, (b * 100 / (h.second.coerceAtLeast(1))).toInt()), 0.5f + 0.2f * (b.toFloat() / h.second.coerceAtLeast(1))) }
                }
                File(unDir, h.first).delete()
                posts += Post(base, parts2, listOf(Repo.ZipFileEntry(base, h.second)),
                    "$base – ${parts2.size} ZIP-Teile (${Repo.formatSize(h.second)})\nZum Entpacken alle Teile in einen Ordner legen und die .zip-Datei entpacken." /* parsed by every app: stays German */)
            }
            // 4. upload; the old files stay until this is complete
            fun doc(f: File, caption: String?) = req("@type" to "inputMessageDocument",
                "document" to req("@type" to "inputDocument", "document" to req("@type" to "inputFileLocal", "path" to f.path), "disable_content_type_detection" to true)).also { j ->
                if (caption != null) j.put("caption", req("@type" to "formattedText", "text" to caption)) }
            val totalZips = posts.sumOf { it.zips.size }
            var sentZips = 0
            for (post in posts) {
                var i = 0
                while (i < post.zips.size) {
                    val batch = post.zips.subList(i, minOf(i + 10, post.zips.size))
                    val msgs: List<J> = if (post.zips.size == 1) {
                        val r = TdClient.call(req("@type" to "sendMessage", "chat_id" to c.chatId, "input_message_content" to doc(post.zips[0], post.caption)))
                        if (r.type == "error") { err = r.s("message") ?: tr("Senden nicht möglich"); return false }
                        listOf(r)
                    } else {
                        val caption = post.caption?.let { if (i > 0) "$it (ab Teil ${i + 1})" else it } ?: ("${post.key} – ${post.zips.size} ZIP-Teile" + (if (i > 0) " (ab Teil ${i + 1})" else ""))
                        val r = TdClient.call(req("@type" to "sendMessageAlbum", "chat_id" to c.chatId, "input_message_contents" to batch.mapIndexed { k, f -> doc(f, if (k == 0) caption else null) }))
                        if (r.type == "error") { err = r.s("message") ?: tr("Senden nicht möglich"); return false }
                        r.a("messages")
                    }
                    val ids = msgs.map { it.i("id") }
                    sentIds += ids; msgs.forEach { Repo.trackSent(it) }
                    val samples = ArrayDeque<Pair<Long, Long>>()      // recent (time, bytes): the real speed
                    while (true) {                                    // wait until this batch is in Telegram
                        val mine = Repo.uploads.filter { it.id in ids }
                        if (mine.any { it.failure != null }) { err = tr("Hochladen nicht abgeschlossen: {0}", mine.first { it.failure != null }.failure); return false }
                        if (mine.isEmpty()) break
                        val tot = mine.sumOf { maxOf(it.size, 1L) }; val sent = mine.sumOf { it.uploaded }
                        val now = System.currentTimeMillis()
                        samples.addLast(now to sent); while (now - samples.first().first > 20_000) samples.removeFirst()
                        val dt = (samples.last().first - samples.first().first) / 1000.0
                        val speed = if (dt >= 3) (samples.last().second - samples.first().second) / dt else 0.0
                        val rate = if (speed > 1024) tr(" · {0}/s · noch {1}", android.text.format.Formatter.formatShortFileSize(Repo.app, speed.toLong()), Repo.hoursText(((tot - sent) / speed * 1000).toLong())) else ""
                        step(tr("Lade hoch … {0} % ({1} von {2}){3}", (sent * 100 / tot).toInt(), sentZips + batch.size, totalZips, rate), 0.7f + 0.25f * ((sentZips + batch.size * sent.toFloat() / tot) / totalZips))
                        delay(1000)
                    }
                    sentZips += batch.size
                    i += 10
                }
            }
            step(tr("Speichere Inhaltsverzeichnis …"), 0.96f)
            for (post in posts) if (!ZipOpt.store(c.chatId, post.key, post.entries)) { err = tr("Inhaltsverzeichnis konnte nicht gespeichert werden."); return false }
            step(tr("Lösche alte Dateien …"), 0.98f)
            Repo.trashMessages(c.chatId, c.messages)
            ok = true
            return true
        } finally {
            if (!ok && sentIds.isNotEmpty()) runCatching { TdClient.call(req("@type" to "deleteMessages", "chat_id" to c.chatId, "message_ids" to sentIds, "revoke" to true)) }
            Repo.release(temp)
            withContext(Dispatchers.IO) { runCatching { work.deleteRecursively() } }
            ZipOpt.working = null; ZipOpt.fraction = null
            if (ok) { ZipOpt.finished = ZipOpt.finished + c.id; ZipOpt.status = tr("„{0}“ ist optimiert. Die alten Dateien liegen 30 Tage im Papierkorb.", c.key) }
            else { ZipOpt.failed = ZipOpt.failed + c.id; ZipOpt.status = tr("„{0}“: {1} Die alten Dateien bleiben unverändert.", c.key, err ?: tr("Nicht abgeschlossen")) }
            if (ok) Repo.reload()
        }
    }

    private fun kotlinx.coroutines.CoroutineScope.launchPoll(fid: Int, size: Long, onFraction: (Float) -> Unit) = launch {
        while (true) {
            val got = TdClient.call(req("@type" to "getFile", "file_id" to fid)).d("local")?.i("downloaded_size") ?: 0L
            onFraction(if (size > 0) minOf(got.toFloat() / size, 1f) else 0f)
            delay(500)
        }
    }
}

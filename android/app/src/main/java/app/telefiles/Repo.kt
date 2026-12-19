package app.telefiles

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.util.Locale

enum class Stage { Credentials, Starting, Phone, Code, Password, Qr, Unsupported, Ready }

data class StreamRef(val fileId: Int, val size: Long, val mime: String, val isVideo: Boolean, val title: String, val web: String? = null) {
    /** A YouTube video (played from the web, its place kept under its video id). */
    val ytId: String? get() = web?.substringAfter("v=", "")?.substringBefore('&')?.takeIf { it.isNotEmpty() }
}

data class Folder(val id: Long, val title: String, val isSaved: Boolean = false)

/** One entry of a folder: a plain file, or a Telegram post (text, album, forwarded message). */
data class Item(
    val id: String, val chatId: Long, val messages: List<J>, val isPost: Boolean,
    val title: String, val subtitle: String, val text: String, val dateSec: Long, val symbol: String,
    val thumbFileId: Int?, val mainFileId: Int?, val fileName: String?, val size: Long, val mime: String?,
) {
    val messageIds get() = messages.map { it.i("id") }
    val fileIds get() = messages.mapNotNull { parseContent(it.d("content") ?: J()).file }
}

data class Parsed(
    val text: String = "", val thumb: Int? = null, val file: Int? = null, val name: String? = null,
    val symbol: String = "doc", val size: Long = 0, val mime: String? = null,
)

fun parseContent(c: J): Parsed {
    fun fid(f: J?): Int? = f?.i("id")?.toInt()
    return when (c.type) {
        "messageText" -> Parsed(text = c.d("text")?.s("text") ?: "", symbol = "text")
        "messagePhoto" -> {
            val sizes = c.d("photo")?.a("sizes") ?: emptyList()
            val big = sizes.lastOrNull()?.d("photo")
            val thumb = sizes.minByOrNull { Math.abs(it.i("width") - 320) }?.d("photo")
            Parsed(c.d("caption")?.s("text") ?: "", fid(thumb), fid(big), tr("Foto"), "photo", big?.i("size") ?: 0, "image/jpeg")
        }
        "messageVideo", "messageAnimation" -> {
            val v = c.d(if (c.type == "messageVideo") "video" else "animation")
            val f = v?.d(if (c.type == "messageVideo") "video" else "animation")
            Parsed(c.d("caption")?.s("text") ?: "", fid(v?.d("thumbnail")?.d("file")), fid(f),
                v?.s("file_name")?.takeIf { it.isNotEmpty() } ?: "Video", "video", f?.i("size") ?: 0, v?.s("mime_type") ?: "video/mp4")
        }
        "messageAudio" -> {
            val a = c.d("audio")
            val title = a?.s("title") ?: ""
            Parsed(c.d("caption")?.s("text") ?: "", fid(a?.d("album_cover_thumbnail")?.d("file")), fid(a?.d("audio")),
                if (title.isEmpty()) (a?.s("file_name") ?: "Audio") else title, "audio", a?.d("audio")?.i("size") ?: 0, a?.s("mime_type") ?: "audio/mpeg")
        }
        "messageVoiceNote" -> {
            val v = c.d("voice_note")?.d("voice")
            Parsed(c.d("caption")?.s("text") ?: "", null, fid(v), "Sprachnachricht", "audio", v?.i("size") ?: 0,
                c.d("voice_note")?.s("mime_type") ?: "audio/ogg")
        }
        "messageDocument" -> {
            val d = c.d("document")
            val name = d?.s("file_name") ?: tr("Datei"); val mime = d?.s("mime_type"); val ext = name.substringAfterLast('.', "").lowercase()
            val sym = when {
                mime?.startsWith("video/") == true || ext in setOf("mp4", "mov", "m4v", "webm") -> "video"
                mime?.startsWith("audio/") == true || ext in setOf("mp3", "m4a", "aac", "wav", "ogg", "opus", "flac") -> "audio"
                else -> "doc"
            }
            Parsed(c.d("caption")?.s("text") ?: "", fid(d?.d("thumbnail")?.d("file")), fid(d?.d("document")),
                name, sym, d?.d("document")?.i("size") ?: 0, mime)
        }
        "messageVideoNote" -> {
            val v = c.d("video_note")
            val f = v?.d("video")
            Parsed("", fid(v?.d("thumbnail")?.d("file")), fid(f), "Videonachricht", "video", f?.i("size") ?: 0, "video/mp4")
        }
        else -> describeOther(c)
    }
}

/** Everything that is neither a file nor plain text: shown as readable German text (service messages, polls, places, contacts …). */
fun describeOther(c: J): Parsed {
    fun dur(sec: Long): String = if (sec >= 3600) "${sec / 3600} Std ${(sec % 3600) / 60} Min" else if (sec >= 60) "${sec / 60} Min ${sec % 60} s" else "$sec s"
    return when (c.type) {
        "messageSticker" -> Parsed(name = ((c.d("sticker")?.s("emoji") ?: "") + tr(" Sticker")).trim())
        "messageAnimatedEmoji" -> Parsed(name = c.d("animated_emoji")?.d("sticker")?.s("emoji") ?: c.s("emoji") ?: "Emoji")
        "messageDice" -> Parsed(name = tr("🎲 Würfel: {0}", c.i("value")))
        "messageLocation" -> { val l = c.d("location"); Parsed(text = "📍 Standort\n${l?.s("latitude")}, ${l?.s("longitude")}", name = tr("Standort")) }
        "messageVenue" -> { val v = c.d("venue"); Parsed(text = "📍 ${v?.s("title") ?: tr("Ort")}\n${v?.s("address") ?: ""}".trim(), name = v?.s("title") ?: tr("Ort")) }
        "messageContact" -> { val ct = c.d("contact"); val n = listOfNotNull(ct?.s("first_name"), ct?.s("last_name")).joinToString(" ").trim()
            Parsed(text = "👤 Kontakt: $n\n${ct?.s("phone_number") ?: ""}".trim(), name = n.ifEmpty { tr("Kontakt") }) }
        "messagePoll" -> { val po = c.d("poll"); val q = po?.d("question")?.s("text") ?: po?.s("question") ?: tr("Umfrage")
            val opts = po?.a("options")?.joinToString("\n") { "• " + (it.d("text")?.s("text") ?: it.s("text") ?: "") } ?: ""
            Parsed(text = "📊 $q\n$opts".trim(), name = q) }
        "messageVideoChatStarted" -> Parsed(name = tr("🔴 Live-Übertragung gestartet"))
        "messageVideoChatEnded" -> Parsed(name = tr("⏹ Live-Übertragung beendet") + c.i("duration").takeIf { it > 0 }?.let { " (${dur(it)})" }.orEmpty())
        "messageVideoChatScheduled" -> Parsed(name = tr("🗓 Live-Übertragung geplant"))
        "messageInviteVideoChatParticipants" -> Parsed(name = tr("Zur Live-Übertragung eingeladen"))
        "messageChatAddMembers" -> Parsed(name = tr("Neue Mitglieder hinzugefügt"))
        "messageChatJoinByLink", "messageChatJoinByRequest" -> Parsed(name = tr("Ist dem Kanal beigetreten"))
        "messageChatDeleteMember" -> Parsed(name = tr("Mitglied entfernt"))
        "messageChatChangeTitle" -> Parsed(name = tr("Name geändert zu „{0}“", c.s("title") ?: ""))
        "messageChatChangePhoto" -> Parsed(name = tr("Kanalbild geändert"))
        "messageChatDeletePhoto" -> Parsed(name = tr("Kanalbild entfernt"))
        "messagePinMessage" -> Parsed(name = tr("📌 Nachricht angeheftet"))
        "messageScreenshotTaken" -> Parsed(name = tr("Screenshot gemacht"))
        "messageChatSetMessageAutoDeleteTime" -> Parsed(name = tr("Automatisches Löschen geändert"))
        "messageContactRegistered" -> Parsed(name = tr("Ist jetzt bei Telegram"))
        "messageCall" -> Parsed(name = tr("📞 Anruf") + c.i("duration").takeIf { it > 0 }?.let { " (${dur(it)})" }.orEmpty())
        "messageGame" -> Parsed(name = tr("🎮 Spiel"))
        "messageGameScore" -> Parsed(name = tr("🎮 Spielstand: {0}", c.i("score")))
        "messageInvoice" -> Parsed(name = tr("🧾 Rechnung"))
        "messageStory" -> Parsed(name = "Story")
        "messageExpiredPhoto" -> Parsed(name = tr("Foto (abgelaufen)"))
        "messageExpiredVideo" -> Parsed(name = tr("Video (abgelaufen)"))
        "messageGiftedPremium" -> Parsed(name = tr("🎁 Premium verschenkt"))
        "messagePremiumGiveaway", "messagePremiumGiveawayCreated" -> Parsed(name = tr("🎁 Verlosung"))
        "messageSupergroupChatCreate", "messageBasicGroupChatCreate" -> Parsed(name = tr("Kanal erstellt"))
        "messageUnsupported" -> Parsed(name = tr("Nachricht (mit dieser App nicht darstellbar)"))
        else -> Parsed(name = tr("Hinweis: ") + c.type.removePrefix("message").replace(Regex("([a-z])([A-Z])"), "$1 $2"))
    }
}

object Repo {
    lateinit var app: Application
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val prefs get() = app.getSharedPreferences("telefiles", Context.MODE_PRIVATE)

    // ---- Auth state
    var stage by mutableStateOf(Stage.Credentials)
    var authError by mutableStateOf<String?>(null)
    var busy by mutableStateOf(false)
    /** Where Telegram sent the login code, e.g. "in der Telegram-App" or "per SMS". */
    var codeHint by mutableStateOf("")
    var canResend by mutableStateOf(false)
    var qrLink by mutableStateOf("")
    private var creds: Pair<Int, String>? = null
    private var begun = false

    // ---- Library state
    var folders by mutableStateOf<List<Folder>>(emptyList())
    var parents by mutableStateOf<Map<Long, Long>>(emptyMap())
    private var startedInSaved = false
    var selected by mutableStateOf<Folder?>(null)
    var items by mutableStateOf<List<Item>>(emptyList())
    var loading by mutableStateOf(false)
    var scanning by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)

    var sharedIds by mutableStateOf<Set<Long>>(emptySet())
    var hidden by mutableStateOf<Set<Long>>(emptySet())
    /** Folder id -> epoch seconds when it was moved to the Papierkorb (the whole subtree counts as deleted). */
    var trashedFolders by mutableStateOf<Map<Long, Long>>(emptyMap())
    private fun saveTrashed() = prefs.edit().putStringSet("trashed_folders", trashedFolders.map { "${it.key}:${it.value}" }.toSet()).apply()
    fun inTrashedTree(id: Long): Boolean {
        var c: Long? = id; var n = 0
        while (c != null && n++ < 50) { if (c in trashedFolders) return true; c = parent(c) }
        return false
    }
    /** Hidden by the user or inside a folder that is in the Papierkorb. */
    val hiddenAll: Set<Long> by androidx.compose.runtime.derivedStateOf { hidden + folders.filter { inTrashedTree(it.id) }.map { it.id } }
    fun trashedRoots(): List<Folder> = folders.filter { it.id in trashedFolders && (parent(it.id)?.let { p -> !inTrashedTree(p) } ?: true) }
        .sortedByDescending { trashedFolders[it.id] ?: 0L }
    fun trashDaysLeft(id: Long): Int = Math.ceil(((trashedFolders[id] ?: 0L) + 30L * 86400 - System.currentTimeMillis() / 1000) / 86400.0).toInt().coerceAtLeast(0)
    fun trashFolder(f: Folder) {
        if (f.isSaved || f.id == trashChatId()) return
        trashedFolders = trashedFolders + (f.id to System.currentTimeMillis() / 1000); saveTrashed(); stamp(listOf(f.id))
        if (selected?.let { inTrashedTree(it.id) && it.id != trashChatId() } == true) select(parent(f.id)?.let { id -> folders.firstOrNull { it.id == id } })
    }
    fun restoreFolder(f: Folder) { trashedFolders = trashedFolders - f.id; saveTrashed(); stamp(listOf(f.id)); restoredNote = RestoredNote(tr("Ordner „{0}“ wiederhergestellt in: {1}", f.title, pathName(f).substringBeforeLast(" / ", tr("Meine Dateien"))), f) }
    suspend fun purgeTrashedFolders() {
        val limit = System.currentTimeMillis() / 1000 - 30L * 86400
        for (f in trashedRoots()) if ((trashedFolders[f.id] ?: Long.MAX_VALUE) < limit) hardDeleteFolder(f)
    }
    /** Folder id -> index into the colour palette chosen by the user. */
    var folderColorIdx by mutableStateOf<Map<Long, Int>>(emptyMap())
    fun setFolderColor(id: Long, idx: Int?) {
        folderColorIdx = if (idx == null) folderColorIdx - id else folderColorIdx + (id to idx)
        saveColors(); stamp(listOf(id)); FolderPhoto.sync(id)
    }
    private fun saveColors() = prefs.edit().putStringSet("folder_colors", folderColorIdx.map { "${it.key}:${it.value}" }.toSet()).apply()

    // ---- Settings sync through the private channel "Telefiles Einstellungen" ----
    private val settingsT: HashMap<Long, Long> by lazy {
        HashMap<Long, Long>().also { m -> (prefs.getStringSet("settings_t", emptySet()) ?: emptySet()).forEach { e -> e.split(":").let { p -> if (p.size == 2) { val a = p[0].toLongOrNull(); val b = p[1].toLongOrNull(); if (a != null && b != null) m[a] = b } } } }
    }
    private fun saveStamps() = prefs.edit().putStringSet("settings_t", settingsT.map { "${it.key}:${it.value}" }.toSet()).apply()
    private var settingsJob: kotlinx.coroutines.Job? = null
    private fun stamp(ids: List<Long>) {
        val now = System.currentTimeMillis() / 1000
        ids.forEach { settingsT[it] = now }
        saveStamps()
        settingsJob?.cancel()
        settingsJob = scope.launch { kotlinx.coroutines.delay(2000); syncSettings() }
    }

    /** Merges hidden folders and folder colors with the text message in the private settings channel (newest change per folder wins)
     *  and writes the result back when this device has newer values. The channel is created on the first write and never shown as a folder. */
    /** Tutorial: shown once after the first login; "done" is also stored in the settings channel so that a reinstall does not show it again. */
    /** View mode per folder (0 = list, 1 = grid, 2 = gallery); key 0 is the top level. Stored on this device only. */
    val viewModes by lazy { androidx.compose.runtime.mutableStateMapOf<Long, Int>().apply { prefs.all.forEach { (k, v) -> if (k.startsWith("view_") && v is Int) k.removePrefix("view_").toLongOrNull()?.let { put(it, v) } } } }
    // the column view (like the Mac's Finder): one setting for all folders, read on first use (never while the object is made)
    private var columnsState: androidx.compose.runtime.MutableState<Boolean>? = null
    private fun columnsRef() = columnsState ?: mutableStateOf(runCatching { prefs.getBoolean("columns_view", false) }.getOrDefault(false)).also { columnsState = it }
    var columnsView: Boolean
        get() = columnsRef().value
        set(v) { columnsRef().value = v; prefs.edit().putBoolean("columns_view", v).apply() }
    // ---- how much is in each folder (its own files; with the subfolders it is added up when shown)
    private var bytesState: androidx.compose.runtime.snapshots.SnapshotStateMap<Long, Long>? = null
    private fun bytesRef() = bytesState ?: androidx.compose.runtime.mutableStateMapOf<Long, Long>().also { m ->
        runCatching { val o = org.json.JSONObject(prefs.getString("folder_bytes", "{}") ?: "{}"); o.keys().forEach { k -> k.toLongOrNull()?.let { m[it] = o.getLong(k) } } }
        bytesState = m
    }
    /** Moves a size between folders at once (a file into the Papierkorb, back out, or gone for good), so the numbers change in real time. */
    fun shiftBytes(n: Long, from: Long?, to: Long?) {
        if (n <= 0) return
        val m = bytesRef()
        from?.let { f -> m[f]?.let { noteFolderBytes(f, maxOf(0L, it - n)) } }
        to?.let { t -> m[t]?.let { noteFolderBytes(t, it + n) } }
    }
    fun noteFolderBytes(id: Long, bytes: Long) {
        val m = bytesRef(); if (m[id] == bytes) return
        m[id] = bytes
        runCatching { val o = org.json.JSONObject(); m.forEach { (k, v) -> o.put(k.toString(), v) }; prefs.edit().putString("folder_bytes", o.toString()).apply() }
    }
    /** Everything in the folder and below it (null while it was never counted). */
    fun folderTotalBytes(id: Long): Long? {
        val m = bytesRef(); val own = m[id] ?: return null
        var sum = own; val seen = HashSet<Long>()
        fun walk(x: Long) { for (c in children(x)) if (seen.add(c.id)) { sum += m[c.id] ?: 0L; walk(c.id) } }
        walk(id)
        return sum
    }
    /** All your files together (every folder that is not in the Papierkorb, and Meine Dateien itself); null while never counted. */
    fun allBytes(): Long? {
        val m = bytesRef(); if (m.isEmpty()) return null
        val t = trashChatId()
        return folders.filter { it.id != t && !inTrashedTree(it.id) && it.id != myUserId }.sumOf { m[it.id] ?: 0L } + (m[myUserId] ?: 0L)
    }
    /** The Papierkorb: its own files plus the deleted folders (with everything in them). */
    fun trashBytes(): Long? {
        val t = trashChatId() ?: return null
        val own = bytesRef()[t] ?: return null
        return own + trashedRoots().sumOf { f -> folderTotalBytes(f.id) ?: 0L }
    }
    /** The two parts of the Papierkorb size: its own files, and the deleted folders (with everything in them). */
    fun trashParts(): Pair<Long, Long>? {
        val t = trashChatId() ?: return null
        val own = bytesRef()[t] ?: return null
        return own to trashedRoots().sumOf { f -> folderTotalBytes(f.id) ?: 0L }
    }
    private fun bytesOf(msgs: List<J>): Long = msgs.sumOf { parseContent(it.d("content") ?: J()).size }
    fun itemBytes(it: Item): Long = it.messages.sumOf { m -> parseContent(m.d("content") ?: J()).size.coerceAtLeast(0L) }

    // ---- course progress: the videos of a folder (and its subfolders) – how much is watched, how much is left
    private var videosState: androidx.compose.runtime.snapshots.SnapshotStateMap<Long, Map<String, Long>>? = null
    private fun videosRef() = videosState ?: androidx.compose.runtime.mutableStateMapOf<Long, Map<String, Long>>().also { m ->
        runCatching { val o = org.json.JSONObject(prefs.getString("folder_videos", "{}") ?: "{}")
            o.keys().forEach { k -> val v = o.getJSONObject(k); k.toLongOrNull()?.let { id -> m[id] = v.keys().asSequence().associateWith { v.getLong(it) } } } }
        videosState = m
    }
    /** Telegram unique id of each video → its length in ms (0 when unknown). */
    private fun videosOf(msgs: List<J>): Map<String, Long> {
        val out = HashMap<String, Long>()
        for (m in msgs) {
            val c = m.d("content") ?: continue
            var f: J? = null; var dur = 0L
            if (c.type == "messageVideo") { f = c.d("video")?.d("video"); dur = c.d("video")?.i("duration") ?: 0L }
            else if (c.type == "messageDocument") { val d = c.d("document"); val n = (d?.s("file_name") ?: "").substringAfterLast('.', "").lowercase()
                if ((d?.s("mime_type") ?: "").startsWith("video/") || n in setOf("mp4", "mov", "m4v", "mkv", "webm", "avi")) f = d?.d("document") }
            f?.d("remote")?.s("unique_id")?.takeIf { it.isNotEmpty() }?.let { out[it] = dur * 1000 }
        }
        return out
    }
    fun noteFolderVideos(id: Long, v: Map<String, Long>) {
        val m = videosRef(); if (m[id] == v) return
        if (v.isEmpty()) m.remove(id) else m[id] = v
        runCatching { val o = org.json.JSONObject(); m.forEach { (k, vv) -> o.put(k.toString(), org.json.JSONObject(vv as Map<*, *>)) }; prefs.edit().putString("folder_videos", o.toString()).apply() }
    }
    class Course(val videos: Int, val seen: Int, val watchedMs: Long, val totalMs: Long) {
        val fraction: Float get() = if (totalMs > 0) (watchedMs.toFloat() / totalMs).coerceIn(0f, 1f) else if (videos > 0) seen.toFloat() / videos else 0f
        val leftMs: Long get() = (totalMs - watchedMs).coerceAtLeast(0L)
    }
    /** How far you are in the videos of a folder and its subfolders (null with fewer than 2 videos). */
    fun courseProgress(id: Long): Course? {
        @Suppress("UNUSED_VARIABLE") val rev = Waves.rev       // read: changes when you watch on
        val m = videosRef()
        val all = HashMap<String, Long>(m[id] ?: emptyMap())
        val seenIds = HashSet<Long>()
        fun walk(x: Long) { for (c in children(x)) if (seenIds.add(c.id)) { m[c.id]?.let { all.putAll(it) }; walk(c.id) } }
        walk(id)
        if (all.size < 2) return null
        var watched = 0L; var total = 0L; var seen = 0
        for ((k, d) in all) {
            val st = Waves.listen(k)
            val len = if (d > 0) d else st?.len ?: 0L
            total += len
            if (st != null && st.done > 0) { watched += len; seen++ } else if (st != null) watched += minOf(len, st.pos.coerceAtLeast(0L))
        }
        return Course(all.size, seen, watched, total)
    }
    fun hoursText(ms: Long): String { val m = (ms / 60_000).toInt(); return if (m < 60) "${maxOf(1, m)} Min." else if (m % 60 == 0) "${m / 60} Std." else "${m / 60} Std. ${m % 60} Min." }
    private var measuring = false
    /** Counts all folders from what TDLib keeps on the phone (no download, no mobile data); once at start and then every 6 hours. */
    suspend fun measureFolders() {
        if (measuring) return
        measuring = true
        try {
            for (f in (folders.map { it.id } + listOfNotNull(trashChatId())).distinct()) {
                if (f == myUserId) continue
                // the Papierkorb is emptied from other devices too: open it once so that Telegram tells this phone what is gone (else the old entries are still counted)
                if (f == trashChatId() && !offlineNow) { TdClient.call(req("@type" to "openChat", "chat_id" to f)); kotlinx.coroutines.delay(1200); TdClient.call(req("@type" to "closeChat", "chat_id" to f)); reconcileTrash(force = true) }
                var from = 0L; var sum = 0L; var n = 0
                val vids = HashMap<String, Long>()
                while (n < 60) {
                    val r = TdClient.call(req("@type" to "getChatHistory", "chat_id" to f, "from_message_id" to from, "offset" to 0, "limit" to 100, "only_local" to true))
                    val ms = r.a("messages"); if (r.type == "error" || ms.isEmpty()) break
                    sum += bytesOf(ms); videosOf(ms).forEach { (k, v) -> vids.putIfAbsent(k, v) }; from = ms.last().i("id"); n++
                }
                if (f == trashChatId()) {
                    // what the phone has stored vs. what Telegram really has: both are written to the log (Protokoll)
                    var fromS = 0L; var sumS = 0L; var cntS = 0; var cntL = 0; var pg = 0
                    var fl = 0L; while (pg < 60) { val rl = TdClient.call(req("@type" to "getChatHistory", "chat_id" to f, "from_message_id" to fl, "offset" to 0, "limit" to 100, "only_local" to true)); val m2 = rl.a("messages"); if (rl.type == "error" || m2.isEmpty()) break; cntL += m2.size; fl = m2.last().i("id"); pg++ }
                    pg = 0
                    while (pg < 60 && !offlineNow) { val rs = TdClient.call(req("@type" to "getChatHistory", "chat_id" to f, "from_message_id" to fromS, "offset" to 0, "limit" to 100, "only_local" to false)); val m2 = rs.a("messages"); if (rs.type == "error" || m2.isEmpty()) break; sumS += bytesOf(m2); cntS += m2.size; fromS = m2.last().i("id"); pg++ }
                    dlLog("Papierkorb: lokal $cntL Nachrichten, ${formatSize(sum)} gezählt · von Telegram $cntS Nachrichten, ${formatSize(sumS)} · gelöschte Ordner: " + trashedRoots().joinToString { it.title + " " + formatSize(folderTotalBytes(it.id) ?: 0L) })
                    if (!offlineNow && cntS > 0) { noteFolderBytes(f, sumS); kotlinx.coroutines.delay(30); continue }
                }
                if (n > 0 || bytesRef()[f] == null) noteFolderBytes(f, sum)
                if (n > 0) noteFolderVideos(f, vids)
                kotlinx.coroutines.delay(30)
            }
        } finally { measuring = false }
    }

    fun setViewMode(folderId: Long?, mode: Int) { applyViewMode(folderId ?: 0L, mode); if (folderId != null) Waves.viewChanged(folderId, mode) }
    /** A view chosen on another device (or here): only this phone's memory, no sharing. */
    fun applyViewMode(folderId: Long, mode: Int) { viewModes[folderId] = mode; prefs.edit().putInt("view_$folderId", mode).apply() }
    var tutorialDone by mutableStateOf(false)
    var tutorialOpen by mutableStateOf(false)
    var settingsLoaded by mutableStateOf(false)
    fun finishTutorial() {
        tutorialDone = true; tutorialOpen = false
        prefs.edit().putBoolean("tutorial_done", true).apply()
        stamp(emptyList())
    }

    suspend fun syncSettings() {
        // the direct transfer starts only after the hidden folders are known (nothing of Telefiles may go into a hidden channel)
        try { syncSettingsInner() } finally { settingsLoaded = true; Direct.start(); DirectService.update(app); FolderPhoto.sync() }
    }

    private suspend fun syncSettingsInner() {
        var remoteTut = false
        val remote = HashMap<Long, Triple<Long, Int, Long>>()
        var chatId = chats.entries.firstOrNull { it.value.s("title") == SETTINGS_TITLE && isManaged(it.value) }?.key
        var msgId = 0L
        if (chatId != null) {
            var from = 0L
            pages@ for (page in 0 until 60) {       // the settings message may lie far back behind ZIP indexes
                val r = TdClient.call(req("@type" to "getChatHistory", "chat_id" to chatId, "from_message_id" to from, "offset" to 0, "limit" to 100, "only_local" to offlineNow))
                val msgs = r.a("messages")
                if (r.type == "error" || msgs.isEmpty()) break
                for (m in msgs) {
                    val text = m.d("content")?.d("text")?.s("text") ?: continue
                    if (!text.startsWith(SETTINGS_MARKER)) continue
                    val root = runCatching { org.json.JSONObject(text.substringAfter('\n')) }.getOrNull() ?: continue
                    remoteTut = root.optInt("tut") == 1
                    val obj = root.optJSONObject("f") ?: continue
                    msgId = m.i("id")
                    for (k in obj.keys()) {
                        val v = obj.optJSONArray(k) ?: continue
                        val id = k.toLongOrNull() ?: continue
                        if (v.length() == 3) remote[id] = Triple(v.optLong(0), v.optInt(1, -1), v.optLong(2))
                    }
                    break@pages
                }
                from = msgs.last().i("id")
            }
        }
        // Values from before sync existed count as "old" (t = 1) so that real changes always win over them.
        for (id in hidden + folderColorIdx.keys + trashedFolders.keys) if (id !in settingsT) settingsT[id] = 1L
        var changedLocal = false; var needsWrite = false
        if (remoteTut && !tutorialDone) { tutorialDone = true; prefs.edit().putBoolean("tutorial_done", true).apply() }
        if (tutorialDone && !remoteTut) needsWrite = true
        for (id in remote.keys + settingsT.keys) {
            val lt = settingsT[id] ?: 0L
            val r = remote[id]
            if (r != null && r.third > lt) {
                if (r.first > 1) { trashedFolders = trashedFolders + (id to r.first); hidden = hidden - id }
                else { trashedFolders = trashedFolders - id; hidden = if (r.first == 1L) hidden + id else hidden - id }
                folderColorIdx = if (r.second >= 0) folderColorIdx + (id to r.second) else folderColorIdx - id
                settingsT[id] = r.third; changedLocal = true
            } else if (lt > (r?.third ?: -1L)) needsWrite = true
        }
        if (changedLocal) {
            prefs.edit().putStringSet("hidden", hidden.map { it.toString() }.toSet()).apply()
            saveColors(); saveStamps(); saveTrashed()
        }
        if (!needsWrite) return
        val f = org.json.JSONObject()
        for ((id, t) in settingsT) f.put(id.toString(), org.json.JSONArray(listOf(trashedFolders[id] ?: if (id in hidden) 1L else 0L, folderColorIdx[id] ?: -1, t)))
        val text = SETTINGS_MARKER + "\n" + org.json.JSONObject().put("f", f).apply { if (tutorialDone) put("tut", 1) }.toString()
        if (text.length > 4000) { error = tr("Einstellungen sind zu groß für die Synchronisierung."); return }
        if (chatId == null) {
            val r = TdClient.call(req("@type" to "createNewSupergroupChat", "title" to SETTINGS_TITLE, "is_channel" to true,
                "description" to "Interne Einstellungen von Telefiles (Synchronisierung). Bitte nicht löschen."))
            if (r.type == "error") { error = tr("Einstellungen-Kanal nicht möglich: {0}", r.s("message")); return }
            chatId = r.i("id"); chats[chatId] = r
            TdClient.call(req("@type" to "addChatToList", "chat_id" to chatId, "chat_list" to req("@type" to "chatListArchive")))
        }
        val content = req("@type" to "inputMessageText", "text" to req("@type" to "formattedText", "text" to text),
            "link_preview_options" to req("@type" to "linkPreviewOptions", "is_disabled" to true))
        if (msgId != 0L) TdClient.call(req("@type" to "editMessageText", "chat_id" to chatId, "message_id" to msgId, "input_message_content" to content))
        else TdClient.call(req("@type" to "sendMessage", "chat_id" to chatId, "input_message_content" to content))
    }
    var isPremium = false
    val maxFileSize get() = if (isPremium) 4_000_000_000L else 2_000_000_000L
    private var searchRaw by mutableStateOf("")
    var searchText: String
        get() = searchRaw
        set(v) { searchRaw = v; scheduleSearch(); updateSuggestions() }
    /** Searching inside a folder looks only there and in its subfolders; the ✕ on the folder chip widens it to everything. */
    private var everywhereRaw by mutableStateOf(false)
    var searchEverywhere: Boolean
        get() = everywhereRaw
        set(v) { if (v != everywhereRaw) { everywhereRaw = v; scheduleSearch() } }
    /** The folder the search is limited to (null: everywhere). */
    fun searchRoot(): Folder? = selected?.takeIf { !it.isSaved && !everywhereRaw }
    private fun subtree(id: Long): Set<Long> { val out = LinkedHashSet<Long>(); fun walk(x: Long) { if (out.add(x) && out.size < 5000) children(x).forEach { walk(it.id) } }; walk(id); return out }
    /** Matches from the open folder and all folders below it (found with Telegram's search). */
    var searchHits by mutableStateOf<List<Item>>(emptyList())
    private var searchJob: Job? = null

    private fun scheduleSearch() {
        searchJob?.cancel()
        val q = searchRaw.trim()
        val sel = selected ?: folders.firstOrNull { it.isSaved }
        if (q.isEmpty() || sel == null) { searchHits = emptyList(); return }
        searchJob = scope.launch {
            kotlinx.coroutines.delay(100)
            // Search covers everything (not hidden, not the settings channel); the open folder is asked first.
            val root = searchRoot()
            val ids = if (root != null) subtree(root.id).filter { it !in hiddenAll }.toList()
                else listOf(sel.id) + folders.filter { it.id != sel.id && it.id !in hiddenAll && chats[it.id]?.s("title") != SETTINGS_TITLE }.map { it.id }
            val known = setOf("messageText", "messagePhoto", "messageVideo", "messageAudio", "messageDocument", "messageAnimation", "messageVoiceNote")
            val found = ArrayList<Item>()
            // 1) Local index first: answers at once, words in any order.
            loadIndex()
            val tokens = fold(q).split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }
            val scopeIds = ids.toSet()
            val seen = HashSet<String>()
            val local = kotlinx.coroutines.withContext(Dispatchers.Default) {
                sIndex.values.toList().filter { it.chat in scopeIds && tokens.isNotEmpty() && tokens.all { t -> it.folded.contains(t) } }
                    .sortedByDescending { it.date }.take(100)
            }
            val byChat = local.groupBy { it.chat }
            val fetched = kotlinx.coroutines.coroutineScope {
                byChat.map { (chat, es) -> async { chat to TdClient.call(req("@type" to "getMessages", "chat_id" to chat, "message_ids" to es.map { it.msg })).a("messages") } }.map { it.await() }
            }
            for ((chat, msgs) in fetched) for (r in msgs) {
                if ((r.d("content")?.type ?: "") !in known || isLinkPost(listOf(r), chat)) continue
                val item = makeItem(chat, listOf(r))
                if (seen.add(item.id)) found += item
            }
            if (searchRaw.trim() == q) searchHits = found.toList()
            for (batch in ids.take(80).chunked(8)) {
                val results = kotlinx.coroutines.coroutineScope {
                    batch.map { cid -> async { cid to TdClient.call(req("@type" to "searchChatMessages", "chat_id" to cid, "query" to q, "from_message_id" to 0, "offset" to 0, "limit" to 100)) } }.map { it.await() }
                }
                for ((cid, r) in results) {
                    if (r.type == "error") continue
                    val groups = ArrayList<ArrayList<J>>(); val albums = HashMap<Long, Int>()
                    for (m in r.a("messages")) {
                        val a = m.i("media_album_id")
                        if (a != 0L && albums.containsKey(a)) { groups[albums[a]!!].add(m); continue }
                        if (a != 0L) albums[a] = groups.size
                        groups.add(arrayListOf(m))
                    }
                    for (g in groups) if ((g.first().d("content")?.type ?: "") in known && !isLinkPost(g, cid)) {
                        val item = makeItem(cid, g)
                        if (seen.add(item.id)) found += item
                    }
                }
                if (searchRaw.trim() == q) searchHits = found.toList()
            }
            if (searchRaw.trim() == q) searchHits = found.toList()
        }
    }
    /** Sort per folder: "name", "date" or "size" with direction, remembered per folder. */
    var sortTick by mutableStateOf(0)
    var composing by mutableStateOf<ComposerModel?>(null)
    var playing by mutableStateOf<StreamRef?>(null)
    private val streamOffsets = HashMap<Int, Long>()
    var aiStyles by mutableStateOf<List<Pair<String, String>>>(emptyList())

    private class Pending(val waiting: MutableSet<Long>, val chatId: Long, val deleteIds: List<Long>)
    private val pendingPublishes = ArrayList<Pending>()
    private val pendingHierarchy = HashMap<Long, Long>()
    private val folderLinks = HashMap<Long, String>()
    private val lastPostText = HashMap<Long, String>()
    private val pinnedHierarchy = HashSet<Long>()
    private var writeChain: kotlinx.coroutines.Job? = null
    private val cleanedFolders = HashSet<Long>()
    const val MARKER = "[telefiles-folder]"
    const val SETTINGS_TITLE = "Telefiles Einstellungen"
    const val SETTINGS_MARKER = "TELEFILES-SETTINGS v1"
    /** Date (epoch seconds) of the newest message per chat = "last changed" of a folder. */
    val folderLast = androidx.compose.runtime.mutableStateMapOf<Long, Long>()
    val chats = HashMap<Long, J>()
    /** Counts changes of the chat list (new chat, title, last message, position) so the Chats screen can refresh. */
    var chatsRev by mutableStateOf(0)
    private val supergroups = HashMap<Long, J>()
    private val childOrder = HashMap<Long, List<Long>>()
    private val hierarchyMsg = HashMap<Long, Long>()
    private val linkChat = HashMap<String, Long>()
    private val triedOrigins = HashSet<Long>()
    private var hashIndex = HashMap<String, Long>()
    private var floodUntil = 0L
    var myUserId = 0L
    private val filePaths = HashMap<Int, String>()

    // ---- network: TDLib is told about every network change, and again when the app comes back (after the screen was locked
    //      Android may have frozen the connection; without this TDLib can stay at "Verbinde …" until the app is restarted)
    private var lastNet = ""
    private fun netType(): String {
        val cm = app.getSystemService(android.net.ConnectivityManager::class.java) ?: return "networkTypeOther"
        val c = cm.getNetworkCapabilities(cm.activeNetwork) ?: return "networkTypeNone"
        return when {
            c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) || c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET) -> "networkTypeWiFi"
            c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> "networkTypeMobile"
            else -> "networkTypeOther"
        }
    }
    private fun pushNet(force: Boolean, why: String) {
        val t = runCatching { netType() }.getOrDefault("networkTypeOther")
        if (!force && t == lastNet) return
        lastNet = t
        dlLog("Netz an TDLib gemeldet: ${t.removePrefix("networkType")} ($why)")
        TdClient.send(req("@type" to "setNetworkType", "type" to req("@type" to t)))
    }
    /** In WLAN again: what is waiting to be offline (and phone folders that are offline) is fetched now. */
    /** Something automatic waited for WLAN (previews, phone folders, sync, housekeeping): it runs once the phone is in WLAN. */
    @Volatile var wifiWanted = false
    private fun wifiCheck() {
        if ((Offline.waitingForWifi || wifiWanted) && onWifi() && stage == Stage.Ready) {
            Offline.waitingForWifi = false; wifiWanted = false
            Offline.kick(3000); PhoneSync.runAll(4000)
            scope.launch { kotlinx.coroutines.delay(5000); runCatching { Waves.pull() }; thumbRev++; indexAll(); maintainSnapshot(); maintainIfDue() }
        }
    }
    /** Counts up when previews may load again (in WLAN): rows ask for their pictures once more. */
    var thumbRev by mutableStateOf(0)
    private fun watchNetwork() {
        runCatching {
            val cm = app.getSystemService(android.net.ConnectivityManager::class.java) ?: return
            cm.registerDefaultNetworkCallback(object : android.net.ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: android.net.Network) { pushNet(false, "Netz da"); wifiCheck() }
                override fun onLost(network: android.net.Network) { pushNet(false, "Netz weg") }
                override fun onCapabilitiesChanged(network: android.net.Network, caps: android.net.NetworkCapabilities) { pushNet(false, tr("Netz geändert")); wifiCheck() }
            })
        }
    }
    private var resumeJob: Job? = null
    /** Called when the app is in front again (after unlocking the screen): reconnect at once, and once more if it is still not connected after 15 s. */
    fun onAppResumed() {
        if (!this::app.isInitialized) return
        pushNet(true, "App wieder aktiv")
        PhoneSync.runAll(delayMs = 5_000)
        // what the Mac changed meanwhile (pins, where you are in audio and video)
        if (stage == Stage.Ready) scope.launch { kotlinx.coroutines.delay(3_000); runCatching { Waves.pull() } }
        wifiCheck()
        resumeJob?.cancel()
        resumeJob = scope.launch {
            kotlinx.coroutines.delay(15_000)
            if (conn != "Ready" && conn != "Updating") pushNet(true, tr("nach 15 s noch nicht verbunden"))
        }
    }

    fun init(application: Application) {
        app = application
        watchNetwork()
        runCatching { File(application.cacheDir, "send-zips").listFiles()?.forEach { if (System.currentTimeMillis() - it.lastModified() > 3 * 3600_000L) it.delete() } }
        val id = prefs.getInt("api_id", 0)
        val hash = prefs.getString("api_hash", "") ?: ""
        if (id != 0 && hash.isNotEmpty()) creds = id to hash
        restoreTree()
        runCatching {
            val o = JSONObject(prefs.getString("linkindex", "{}") ?: "{}")
            o.keys().forEach { hashIndex[it] = o.getLong(it) }
        }
        folderColorIdx = (prefs.getStringSet("folder_colors", emptySet()) ?: emptySet()).mapNotNull { e -> e.split(":").let { p -> if (p.size == 2) (p[0].toLongOrNull() ?: return@let null) to (p[1].toIntOrNull() ?: return@let null) else null } }.toMap()
        hidden = (prefs.getStringSet("hidden", emptySet()) ?: emptySet()).mapNotNull { it.toLongOrNull() }.toSet()
        tutorialDone = prefs.getBoolean("tutorial_done", false)
        trashedFolders = (prefs.getStringSet("trashed_folders", emptySet()) ?: emptySet()).mapNotNull { e -> e.split(":").let { p -> if (p.size == 2) (p[0].toLongOrNull() ?: return@let null) to (p[1].toLongOrNull() ?: return@let null) else null } }.toMap()
        sharedIds = (prefs.getStringSet("shared", emptySet()) ?: emptySet()).mapNotNull { it.toLongOrNull() }.toSet()
        TdClient.addListener(::handle)
        if (creds != null) begin()
    }

    // ================= Auth =================

    fun saveCredentials(apiId: String, apiHash: String) {
        val id = apiId.trim().toIntOrNull()
        if (id == null) { authError = tr("Die api_id muss eine Zahl sein."); return }
        if (apiHash.trim().length < 16) { authError = tr("Der api_hash sieht zu kurz aus."); return }
        prefs.edit().putInt("api_id", id).putString("api_hash", apiHash.trim()).apply()
        creds = id to apiHash.trim(); authError = null
        begin()
    }

    private fun begin() {
        stage = Stage.Starting
        if (begun) return
        begun = true
        TdClient.start()
    }

    fun submitPhone(p: String) { busy = true; authError = null; TdClient.send(req("@type" to "setAuthenticationPhoneNumber", "phone_number" to p)) }
    fun submitCode(c: String) { busy = true; authError = null; TdClient.send(req("@type" to "checkAuthenticationCode", "code" to c)) }
    fun startQr() { busy = true; authError = null; TdClient.send(req("@type" to "requestQrCodeAuthentication", "other_user_ids" to emptyList<Long>())) }
    fun backToPhone() { authError = null; stage = Stage.Phone }
    fun resendCode() { authError = null; TdClient.send(req("@type" to "resendAuthenticationCode")) }
    fun submitPassword(p: String) { busy = true; authError = null; TdClient.send(req("@type" to "checkAuthenticationPassword", "password" to p)) }

    private fun handle(j: J) {
        when (j.type) {
            "updateConnectionState" -> {
                val st = (j.d("state")?.type ?: "").removePrefix("connectionState")
                if (st.isNotEmpty() && st != conn) { val was = offlineNow; dlLog("Verbindung: $conn -> $st"); conn = st; if (was && !offlineNow && stage == Stage.Ready) { reload(); Offline.kick(3000) } }
            }
            "updateAuthorizationState" -> {
                val st = j.d("authorization_state")?.type ?: return
                busy = false; authError = null
                when (st) {
                    "authorizationStateWaitTdlibParameters" -> {
                        val c = creds
                        if (c == null) { stage = Stage.Credentials; return }
                        TdClient.send(req(
                            "@type" to "setTdlibParameters", "use_test_dc" to false,
                            "database_directory" to File(app.filesDir, "td").apply { mkdirs() }.path,
                            "files_directory" to File(app.filesDir, "tdfiles").apply { mkdirs() }.path,
                            "use_file_database" to true, "use_chat_info_database" to true, "use_message_database" to true,
                            "use_secret_chats" to false, "api_id" to c.first, "api_hash" to c.second,
                            "system_language_code" to Locale.getDefault().language, "device_model" to Build.MODEL,
                            "system_version" to Build.VERSION.RELEASE, "application_version" to "0.1",
                            "database_encryption_key" to ""))
                    }
                    "authorizationStateWaitPhoneNumber" -> stage = Stage.Phone
                    "authorizationStateWaitCode" -> {
                        val info = j.d("authorization_state")?.d("code_info")
                        val t = info?.d("type")?.type ?: ""
                        codeHint = when (t) {
                            "authenticationCodeTypeTelegramMessage" -> tr("Der Code kam als Nachricht von „Telegram“ in deine Telegram-App (auf Handy oder Mac), nicht per SMS.")
                            "authenticationCodeTypeSms", "authenticationCodeTypeSmsWord", "authenticationCodeTypeSmsPhrase" -> tr("Der Code kommt per SMS.")
                            "authenticationCodeTypeCall", "authenticationCodeTypeFlashCall", "authenticationCodeTypeMissedCall" -> tr("Der Code kommt per Anruf.")
                            "authenticationCodeTypeFragment" -> tr("Der Code steht auf fragment.com.")
                            "authenticationCodeTypeFirebaseAndroid", "authenticationCodeTypeFirebaseIos" -> tr("Der Code wird per SMS-Prüfung gesendet.")
                            else -> tr("Du bekommst den Code in Telegram oder per SMS.")
                        }
                        canResend = info?.has("next_type") == true && !info.isNull("next_type")
                        stage = Stage.Code
                    }
                    "authorizationStateWaitPassword" -> stage = Stage.Password
                    "authorizationStateWaitOtherDeviceConfirmation" -> {
                        qrLink = j.d("authorization_state")?.s("link") ?: ""
                        stage = Stage.Qr
                    }
                    "authorizationStateReady" -> { stage = Stage.Ready; TdClient.send(req("@type" to "setOption", "name" to "use_quick_ack", "value" to req("@type" to "optionValueBoolean", "value" to true))); TdClient.send(req("@type" to "setOption", "name" to "storage_max_files_size", "value" to req("@type" to "optionValueInteger", "value" to 2147483647L))); scope.launch { scanFolders(); loadTrashMap(); archiveManaged(); loadIndexSnapshot(); runCatching { Waves.pull() }; PhoneSync.runAll(delayMs = 20_000); Feed.startBackground(); YouTube.startBackground(); WebImport.warmUp(); Offline.kick(6000); if (onWifi()) { indexAll(); maintainSnapshot() } else wifiWanted = true; startSnapshotLoop(); maintainIfDue() }; CacheSettings.apply() }
                    "authorizationStateWaitRegistration" -> { stage = Stage.Unsupported; authError = tr("Für diese Nummer gibt es noch keinen Telegram-Account. Bitte zuerst in der Telegram-App registrieren.") }
                    "authorizationStateLoggingOut", "authorizationStateClosing", "authorizationStateClosed" -> {}
                    else -> { stage = Stage.Unsupported; authError = tr("Unbekannter Anmeldeschritt: {0}", st) }
                }
            }
            "error" -> {
                busy = false
                val msg = j.s("message") ?: tr("Unbekannter Fehler")
                if (stage != Stage.Ready) {
                    if (msg.contains("API_ID", true) || msg.contains("api_hash", true)) {
                        prefs.edit().clear().apply(); creds = null; stage = Stage.Credentials
                    }
                    authError = friendly(msg)
                }
            }
            "updateNewMessage" -> { j.d("message")?.let { m -> newMessageListeners.forEach { l -> runCatching { l(m) } } }; j.d("message")?.let { m -> runCatching { Feed.onNewMessage(m) } }; j.d("message")?.let { m -> Offline.onNewMessage(m.i("chat_id")) }; j.d("message")?.let { m -> scope.launch { runCatching { Direct.messageArrived(m) } } }; j.d("message")?.let { indexLive(it.i("chat_id"), it) }; if (selected?.id == j.d("message")?.i("chat_id")) scheduleViewReload()
                // another device made a new subfolder (its link post with "📁" arrives in the parent folder): show it right away
                j.d("message")?.let { m -> val t = m.d("content")?.d("text")?.s("text") ?: ""; if (t.contains("📁") && chats[m.i("chat_id")]?.let { isFolderChat(it) } == true) scheduleFolderRescan() } }
            "updateChatLastMessage" -> { chats[j.i("chat_id")]?.let { c -> j.d("last_message")?.let { lm -> c.put("last_message", lm as Any) }; j.optJSONArray("positions")?.let { ps -> c.put("positions", ps as Any) } }; chatsRev++; j.d("last_message")?.i("date")?.takeIf { it > 0 }?.let { folderLast[j.i("chat_id")] = it }; if (selected?.id == j.i("chat_id")) scheduleViewReload() }
            "updateMessageInteractionInfo" -> ChatReactions.map[j.i("message_id")] = j.d("interaction_info")?.d("reactions")?.a("reactions") ?: emptyList()
            "updateMessageContent" -> { indexRefresh(j.i("chat_id"), j.i("message_id")); if (selected?.id == j.i("chat_id")) scheduleViewReload() }
            "updateDeleteMessages" -> if (j["is_permanent"] == true) {
                val ids = j.a("message_ids"); val cid = j.i("chat_id")
                sIndex.keys.removeAll { k -> k.startsWith("$cid-") && ids.any { id -> k == "$cid-${(id as? Number)?.toLong() ?: id}" || k == "$cid-$id" } }
                if (selected?.id == cid) scheduleViewReload()
                // deleted elsewhere (Mac, other phone) in an offline phone folder: its file on the phone goes too
                if (Offline.folderOn(cid)) { val l = j.optJSONArray("message_ids")?.let { arr -> (0 until arr.length()).map { arr.optLong(it) } }?.filter { it != 0L } ?: emptyList(); if (l.isNotEmpty()) deleteListeners.forEach { f -> runCatching { f(cid, l) } } }
                if (Offline.marked.isNotEmpty() && Offline.folderOn(cid)) Offline.kick(2_000)
            }
            "updateNewChat" -> j.d("chat")?.let { chats[it.i("id")] = it; chatsRev++; it.d("last_message")?.i("date")?.takeIf { d -> d > 0 }?.let { d -> folderLast[it.i("id")] = d }
                // a channel that appears while the app runs may be a folder made on another device
                if (stage == Stage.Ready && isFolderChat(it) && folders.none { f -> f.id == it.i("id") }) scheduleFolderRescan() }
            "updateSupergroup" -> j.d("supergroup")?.let { supergroups[it.i("id")] = it }
            "updateFile" -> j.d("file")?.let { f ->
                noteFile(f)
                val fid = f.i("id").toInt()
                if (uploads.any { it.fileId == fid && it.failure == null })
                    uploads = uploads.map { if (it.fileId == fid) it.copy(uploaded = f.d("remote")?.i("uploaded_size") ?: it.uploaded, size = if (f.i("size") > 0) f.i("size") else it.size) else it }
            }
            "updateMessageSendSucceeded" -> {
                j.d("message")?.let { m -> val old = j.i("old_message_id"); sentListeners.forEach { l -> runCatching { l(old, m) } } }
                val old = j.i("old_message_id")
                uploads.firstOrNull { it.id == old }?.let { uploadDone += maxOf(it.size, it.uploaded); uploadDoneCount++ }
                uploads = uploads.filter { it.id != old }
                val msg = j.d("message")
                msg?.let { runCatching { Waves.afterUpload(it) } }
                pendingTrashOrigin.remove(old)?.let { o -> msg?.i("id")?.let { nid -> recordTrashOrigin(nid, o) } }
                pendingHierarchy.remove(old)?.let { hierarchyMsg[it] = msg?.i("id") ?: 0L }
                val pend = pendingPublishes.firstOrNull { old in it.waiting }
                if (pend != null) {
                    pend.waiting.remove(old)
                    if (pend.waiting.isEmpty()) { pendingPublishes.remove(pend); scope.launch { finishPending(pend) } }
                }
                val chat = msg?.i("chat_id") ?: 0L
                if (chat != 0L && chat == selected?.id && pend == null) scope.launch { delay(300); selected?.let { loadItems(it) } }
            }
            "updateMessageSendFailed" -> {
                val old = j.i("old_message_id")
                uploads = uploads.map { if (it.id == old) it.copy(failure = j.s("error_message") ?: tr("Fehler")) else it }
                val pend = pendingPublishes.firstOrNull { old in it.waiting }
                if (pend != null) { pendingPublishes.remove(pend); error = tr("Senden fehlgeschlagen, Originale bleiben erhalten: {0}", j.s("error_message") ?: "") }
                else error = tr("Hochladen fehlgeschlagen: {0}", j.s("error_message") ?: "")
            }
            "updateTextCompositionStyles" -> aiStyles = j.a("styles").mapNotNull { st ->
                val n = st.s("name") ?: st.d("style")?.s("name") ?: ""
                if (n.isEmpty()) null else n to (st.s("title") ?: st.d("style")?.s("title") ?: n)
            }
            "updateChatPosition" -> {
                val p = j.d("position")
                chats[j.i("chat_id")]?.let { c ->
                    if (p != null) {
                        val old = c.a("positions").filter { it.d("list")?.type != p.d("list")?.type }
                        val arr = org.json.JSONArray(); old.forEach { arr.put(it) }; if (p.i("order") != 0L) arr.put(p)
                        c.put("positions", arr); chatsRev++
                    }
                }
                if (p?.d("list")?.type == "chatListMain" && p.i("order") != 0L) {
                    val id = j.i("chat_id"); val c = chats[id]
                    if (c != null && stage == Stage.Ready && id !in hidden && isManaged(c)) scope.launch { archiveChat(id) }
                }
            }
            "updateChatTitle" -> { chats[j.i("chat_id")]?.put("title", j.s("title")); chatsRev++ }
        }
    }

    private fun friendly(m: String): String = when {
        m.contains("PHONE_NUMBER_INVALID") -> tr("Die Telefonnummer ist ungültig (mit Ländervorwahl, z. B. +49…).")
        m.contains("PHONE_CODE_INVALID") -> tr("Der Code ist falsch.")
        m.contains("PHONE_CODE_EXPIRED") -> tr("Der Code ist abgelaufen.")
        m.contains("PASSWORD_HASH_INVALID") -> tr("Das Passwort ist falsch.")
        m.contains("FLOOD") || m.contains("Too Many Requests") -> tr("Zu viele Versuche. Bitte kurz warten.")
        else -> m
    }

    // ================= Folder discovery =================

    private fun isChannel(chat: J): Boolean {
        val t = chat.d("type") ?: return false
        return t.type == "chatTypeSupergroup" && t.b("is_channel")
    }

    private fun displayTitle(chat: J): String {
        val t = (chat.s("title") ?: tr("Ordner")).replace(" [TD]", "").replace("[TD]", "").trim()
        return t.ifEmpty { tr("Ordner") }
    }

    fun isManaged(chat: J): Boolean {
        if (!isChannel(chat)) return false
        if (chat.s("title") == Updater.TITLE) return false // the public update channel is not a folder
        val sg = chat.d("type")?.i("supergroup_id") ?: return false
        val status = supergroups[sg]?.d("status")?.type ?: return false
        return status == "chatMemberStatusCreator" || status == "chatMemberStatusAdministrator"
    }

    /** Folders someone shared with you to look at only: you are a plain member of the channel, it carries the Telefiles marker. */
    var readOnlyFolders by mutableStateOf<Set<Long>>(emptySet())
    fun isReadOnly(id: Long?) = id != null && id in readOnlyFolders
    /** A channel that is a folder: your own (or shared with rights) or shared with you to look at. */
    fun isFolderChat(chat: J): Boolean = isManaged(chat) || chat.i("id") in readOnlyFolders
    private suspend fun findReadOnlyFolders() {
        val found = HashSet<Long>()
        for ((id, c) in chats.entries.toList()) {
            if (!isChannel(c) || isManaged(c)) continue
            val sg = c.d("type")?.i("supergroup_id") ?: continue
            if (supergroups[sg]?.d("status")?.type != "chatMemberStatusMember") continue
            val info = TdClient.call(req("@type" to "getSupergroupFullInfo", "supergroup_id" to sg))
            if ((info.s("description") ?: "").contains(MARKER)) found += id
        }
        readOnlyFolders = found
    }
    /** So that the people you share a folder with recognise it as a folder (also when they may only look): the marker in its description. */
    private suspend fun ensureMarker(chatId: Long) {
        val sg = chats[chatId]?.d("type")?.i("supergroup_id") ?: return
        val d = TdClient.call(req("@type" to "getSupergroupFullInfo", "supergroup_id" to sg)).s("description") ?: ""
        if (!d.contains(MARKER)) TdClient.call(req("@type" to "setChatDescription", "chat_id" to chatId, "description" to (d.trim() + "\n" + MARKER).trim()))
    }

    private fun inviteHash(link: String): String? {
        val idx = link.indexOf("/+").takeIf { it >= 0 }?.plus(2) ?: link.indexOf("joinchat/").takeIf { it >= 0 }?.plus(9) ?: return null
        return link.substring(idx).split('/', '?', '#').firstOrNull()
    }

    /** [quiet]: in the background (a folder made on another device) – no "Lädt …", no spinner. */
    private var scanBusy = false
    suspend fun scanFolders(quiet: Boolean = false) {
        if (scanBusy) return
        scanBusy = true
        try { scanFoldersInner(quiet) } finally { scanBusy = false; scanning = false }
    }
    private suspend fun scanFoldersInner(quiet: Boolean) {
        if (!quiet) { scanning = true; error = null }
        val me = TdClient.call(req("@type" to "getMe")); myUserId = me.i("id")
        isPremium = me.optBoolean("is_premium", false); prefs.edit().putBoolean("premium", isPremium).apply()
        val saved = TdClient.call(req("@type" to "createPrivateChat", "user_id" to myUserId, "force" to false))
        if (saved.type == "chat") chats[myUserId] = saved
        loadAllChats()
        runCatching { findReadOnlyFolders() }
        val seeds = chats.filter { isFolderChat(it.value) && it.value.s("title") != SETTINGS_TITLE }.keys.sortedBy { displayTitle(chats[it]!!).lowercase() }
        // Start from the last known tree (so nothing jumps around), drop folders that are gone, add new ones.
        val seedSet = seeds.toSet()
        val list = ArrayList<Folder>()
        list.add(Folder(myUserId, tr("Meine Dateien"), true))
        folders.filter { !it.isSaved && it.id in seedSet }.forEach { list.add(Folder(it.id, displayTitle(chats[it.id]!!))) }
        seeds.filter { id -> list.none { it.id == id } }.forEach { list.add(Folder(it, displayTitle(chats[it]!!))) }
        folders = list
        if (!startedInSaved) { startedInSaved = true; if (selected == null) select(list[0]) }
        buildLinkIndex(seeds)
        crawl(listOf(myUserId) + seeds)
        scanning = false
        saveTree()
        loadSharedFlags(seeds)
        syncSettings()
        purgeTrash()
    }

    /** Every folder channel (and the settings/trash channels) belongs in Telegram's archive, never in the main chat list. */
    private suspend fun archiveChat(id: Long) { TdClient.call(req("@type" to "addChatToList", "chat_id" to id, "chat_list" to req("@type" to "chatListArchive"))) }

    suspend fun archiveManaged() {
        for ((id, c) in chats.entries.toList()) {
            if (id in hidden || !isManaged(c)) continue
            val inMain = c.a("positions").any { it.d("list")?.type == "chatListMain" && it.i("order") != 0L }
            if (inMain) archiveChat(id)
        }
    }

    private suspend fun loadAllChats() {
        for (list in listOf("chatListMain", "chatListArchive")) {
            for (n in 0 until 50) {
                val r = TdClient.call(req("@type" to "loadChats", "chat_list" to req("@type" to list), "limit" to 200))
                if (r.type == "error") break
            }
        }
    }

    private suspend fun buildLinkIndex(ids: List<Long>) {
        for (id in ids) {
            val sg = chats[id]?.d("type")?.i("supergroup_id") ?: continue
            val info = TdClient.call(req("@type" to "getSupergroupFullInfo", "supergroup_id" to sg))
            info.d("invite_link")?.s("invite_link")?.let(::inviteHash)?.let { hashIndex[it] = id }
            if (myUserId != 0L) {
                val ex = TdClient.call(req("@type" to "getChatInviteLinks", "chat_id" to id, "creator_user_id" to myUserId,
                    "is_revoked" to false, "offset_date" to 0, "offset_invite_link" to "", "limit" to 100))
                ex.a("invite_links").forEach { l -> l.s("invite_link")?.let(::inviteHash)?.let { hashIndex[it] = id } }
            }
        }
        val o = JSONObject(); hashIndex.forEach { (k, v) -> o.put(k, v) }
        prefs.edit().putString("linkindex", o.toString()).apply()
    }

    private suspend fun crawl(seeds: List<Long>) {
        val queue = ArrayDeque(seeds)
        val visited = HashSet<Long>()
        val par = HashMap<Long, Long>(parents)
        while (queue.isNotEmpty()) {
            val id = queue.removeFirst()
            if (!visited.add(id)) continue
            val chat = chats[id] ?: continue
            if (!(isChannel(chat) || id == myUserId)) continue
            if (folders.none { it.id == id }) folders = folders + Folder(id, displayTitle(chat))
            val kids = readChildren(id)
            childOrder[id] = kids
            for (k in kids) {
                if (k == id || isDescendant(par, id, k)) continue
                par[k] = id
                if (k !in visited) queue.add(k)
            }
            parents = HashMap(par)
        }
    }

    private fun isDescendant(par: Map<Long, Long>, id: Long, of: Long): Boolean {
        var cur: Long? = par[id]; var n = 0
        while (cur != null && n < 50) { if (cur == of) return true; cur = par[cur]; n++ }
        return false
    }

    private suspend fun readChildren(id: Long): List<Long> {
        val r = TdClient.call(req("@type" to "searchChatMessages", "chat_id" to id, "query" to "", "from_message_id" to 0,
            "offset" to 0, "limit" to 100, "filter" to req("@type" to "searchMessagesFilterUrl")))
        var bestMsg = 0L; var best = emptyList<Long>()
        for (m in r.a("messages")) {
            val content = m.d("content") ?: continue
            if (content.type != "messageText") continue
            val text = content.d("text") ?: continue
            if (id == myUserId) {
                val lines = (text.s("text") ?: "").split('\n').map { it.trim() }.filter { it.isNotEmpty() }
                if (lines.isEmpty() || !lines.all { it.startsWith("📁") }) continue
            }
            val kids = ArrayList<Long>()
            for (link in linksIn(text)) {
                val cid = resolve(link) ?: continue
                val c = chats[cid] ?: continue
                if (cid != id && cid !in kids && isFolderChat(c)) kids.add(cid)
            }
            if (kids.size > best.size) { bestMsg = m.i("id"); best = kids }
        }
        if (bestMsg != 0L) hierarchyMsg[id] = bestMsg
        return best
    }

    private fun linksIn(text: J): List<String> {
        val str = text.s("text") ?: ""
        val out = ArrayList<String>()
        for (e in text.a("entities")) {
            val t = e.d("type") ?: continue
            if (t.type == "textEntityTypeTextUrl") t.s("url")?.let { out.add(it) }
            else if (t.type == "textEntityTypeUrl") {
                val o = e.i("offset").toInt(); val len = e.i("length").toInt()
                if (o >= 0 && o + len <= str.length) out.add(str.substring(o, o + len))
            }
        }
        return out
    }

    private suspend fun resolve(raw: String): Long? {
        linkChat[raw]?.let { return it }
        var l = raw.trim()
        for (p in listOf("https://", "http://")) if (l.lowercase().startsWith(p)) l = l.substring(p.length)
        l = l.replace("telegram.me/", "t.me/").replace("telegram.dog/", "t.me/")
        if (!l.lowercase().startsWith("t.me/")) return null
        val comps = l.substring(5).split('/', '?', '#').filter { it.isNotEmpty() }
        val first = comps.firstOrNull() ?: return null
        var chatId: Long? = null
        if (first == "c" && comps.size >= 2 && comps[1].toLongOrNull() != null) {
            chatId = "-100${comps[1]}".toLong()
        } else if (first.startsWith("+") || first == "joinchat") {
            val h = inviteHash(l)
            val known = h?.let { hashIndex[it] }
            if (known != null) chatId = known
            else if (System.currentTimeMillis() < floodUntil) return null
            else {
                val r = TdClient.call(req("@type" to "checkChatInviteLink", "invite_link" to "https://$l"))
                if (r.type == "chatInviteLinkInfo" && r.i("chat_id") != 0L) { chatId = r.i("chat_id"); h?.let { hashIndex[it] = r.i("chat_id") } }
                else if ((r.s("message") ?: "").contains("Too Many Requests")) floodUntil = System.currentTimeMillis() + 120_000
            }
        } else {
            val r = TdClient.call(req("@type" to "searchPublicChat", "username" to first))
            if (r.type == "chat") { chatId = r.i("id"); chats[r.i("id")] = r }
        }
        val id = chatId ?: return null
        if (chats[id] == null) {
            val r = TdClient.call(req("@type" to "getChat", "chat_id" to id))
            if (r.type == "chat") chats[id] = r
        }
        val chat = chats[id] ?: return null
        if (!isChannel(chat)) return null
        linkChat[raw] = id
        return id
    }

    // ================= Tree =================

    fun parent(id: Long): Long? {
        val p = parents[id] ?: return null
        return if (p != id && folders.any { it.id == p }) p else null
    }

    fun children(id: Long?): List<Folder> {
        val order = id?.let { childOrder[it] } ?: emptyList()
        fun rank(f: Folder) = order.indexOf(f.id).let { if (it < 0) Int.MAX_VALUE else it }
        return folders.filter { !it.isSaved && parent(it.id) == id }
            .sortedWith(compareBy<Folder> { rank(it) }.thenBy { it.title.lowercase() })
    }

    /** Folders from the top level down to [f]. */
    fun pathFolders(f: Folder): List<Folder> {
        val out = arrayListOf(f)
        var cur = parent(f.id); var n = 0
        while (cur != null && n < 50) { val pf = folders.firstOrNull { it.id == cur } ?: break; out.add(0, pf); cur = parent(cur); n++ }
        return out
    }

    fun pathName(f: Folder): String {
        val names = arrayListOf(f.title)
        var cur = parent(f.id); var n = 0
        while (cur != null && n < 50) { val pf = folders.firstOrNull { it.id == cur } ?: break; names.add(0, pf.title); cur = parent(cur); n++ }
        return names.joinToString(" / ")
    }

    // ================= Items =================

    fun select(f: Folder?) {
        selected?.let { o -> TdClient.send(req("@type" to "closeChat", "chat_id" to o.id)) }
        selected = f; items = emptyList()
        if (searchRaw.isNotEmpty()) searchText = ""      // opening a folder ends the search
        everywhereRaw = false
        if (f != null) {
            // An opened chat makes TDLib fetch its newest messages from Telegram right away.
            TdClient.send(req("@type" to "openChat", "chat_id" to f.id))
            scope.launch { loadItems(f) }
        }
        startPoll()
    }

    private var viewReload: Job? = null
    private var pollJob: Job? = null

    /** Realtime: when the open folder changes elsewhere (Mac, official Telegram app), the list refreshes quietly. */
    /** Folders made on another device (Mac, other phone) show up within seconds, not only on the next start. */
    private var folderRescan: kotlinx.coroutines.Job? = null
    private fun scheduleFolderRescan() {
        folderRescan?.cancel()
        folderRescan = scope.launch { kotlinx.coroutines.delay(4000); while (scanBusy) kotlinx.coroutines.delay(1000); runCatching { scanFolders(quiet = true) } }
    }
    private fun scheduleViewReload() {
        viewReload?.cancel()
        viewReload = scope.launch {
            kotlinx.coroutines.delay(800)
            var waited = 0
            while (loading && waited < 20) { kotlinx.coroutines.delay(500); waited++ }     // do not lose the update while another load runs
            val f = selected ?: return@launch
            loadItems(f, quiet = true)
        }
    }

    /** Safety net in case an update is lost: re-reads the open folder every 20 seconds. */
    private fun startPoll() {
        if (pollJob != null) return
        pollJob = scope.launch {
            while (true) {
                kotlinx.coroutines.delay(10_000)
                val f = selected ?: continue
                if (!loading && composing == null) loadItems(f, quiet = true)
            }
        }
    }

    /** Where the Papierkorb was opened from (menu), so "back" returns there. */
    var trashReturn: Folder? = null
    fun savedFolder(): Folder? = folders.firstOrNull { it.isSaved }

    /** One level up. "Gespeicherte Nachrichten" is the top: there is nothing above it. The Papierkorb goes back to where it was opened from. */
    fun up() {
        val cur = selected ?: return
        if (cur.isSaved) return
        if (cur.id == trashChatId()) { val back = trashReturn?.takeIf { r -> folders.any { it.id == r.id } } ?: savedFolder(); trashReturn = null; select(back); return }
        select(parent(cur.id)?.let { p -> folders.firstOrNull { it.id == p } } ?: savedFolder())
    }
    fun openTrash() {
        val t = folders.firstOrNull { it.id == trashChatId() } ?: return
        val cur = selected
        if (cur == null || cur.id != t.id) trashReturn = cur?.takeIf { !inTrashedTree(it.id) && it.id != t.id } ?: savedFolder()
        select(t)
    }

    fun reload() { selected?.let { f -> scope.launch { loadItems(f) } } }

    private fun isLinkPost(group: List<J>, folder: Long): Boolean {
        if (group.size != 1) return false
        val m = group[0]
        if (m.i("id") == hierarchyMsg[folder]) return true
        if (m.d("content")?.type != "messageText") return false
        val text = m.d("content")?.d("text")?.s("text") ?: return false
        if (Direct.isServiceText(text)) return true          // Telefiles' own hidden messages (keys, addresses)
        val lines = text.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
        return lines.isNotEmpty() && lines.all { it.startsWith("📁") }
    }

    private val undeletable = setOf("messageSupergroupChatCreate", "messageBasicGroupChatCreate", "messageChatUpgradeTo", "messageChatUpgradeFrom")

    suspend fun loadItems(folder: Folder, quiet: Boolean = false) {
        if (!quiet) { loading = true; error = null }
        // The Papierkorb is emptied from other devices too: opening the chat makes Telegram fetch what was deleted meanwhile (else old entries stay in the local copy)
        if (folder.id == trashChatId() && !offlineNow) {
            TdClient.call(req("@type" to "openChat", "chat_id" to folder.id)); delay(400)
            TdClient.call(req("@type" to "closeChat", "chat_id" to folder.id))
            reconcileTrash()
        }
        val known = setOf("messageText", "messagePhoto", "messageVideo", "messageAudio", "messageDocument", "messageAnimation",
            "messageVoiceNote", "messageVideoNote", "messageSticker", "messageLocation", "messageVenue", "messageContact", "messagePoll", "messageDice")
        suspend fun build(all: List<J>): List<Item> {
            val groups0 = ArrayList<ArrayList<J>>()
            val albumIndex = HashMap<Long, Int>()
            for (m in all) {
                val album = m.i("media_album_id")
                if (album != 0L && albumIndex.containsKey(album)) { groups0[albumIndex[album]!!].add(m); continue }
                if (album != 0L) albumIndex[album] = groups0.size
                groups0.add(arrayListOf(m))
            }
            // ZIP parts sent as several albums (more than 10 parts) are one entry
            val groups = ArrayList<ArrayList<J>>()
            val zipAt = HashMap<String, Int>()
            for (g in groups0) {
                val head = g.firstNotNullOfOrNull { m -> m.d("content")?.d("caption")?.s("text")?.let { Regex("^(.+?) – (\\d+) ZIP-Teile").find(it)?.value } }
                if (head != null) { val at = zipAt[head]; if (at != null) { groups[at].addAll(g); continue }; zipAt[head] = groups.size }
                groups.add(g)
            }
            val shown = groups.filter {
                val t = it.first().d("content")?.type ?: ""
                !isLinkPost(it, folder.id) && t in known && t !in undeletable
            }
            val missing = HashSet<Long>()
            for (g in shown) {
                val o = g.first().d("forward_info")?.d("origin") ?: continue
                val cid = if (o.type == "messageOriginChannel") o.i("chat_id") else if (o.type == "messageOriginChat") o.i("sender_chat_id") else 0L
                if (cid != 0L && chats[cid] == null && triedOrigins.add(cid)) missing.add(cid)
            }
            for (cid in missing) { val r = TdClient.call(req("@type" to "getChat", "chat_id" to cid)); if (r.type == "chat") chats[cid] = r }
            return shown.map { makeItem(folder.id, it) }
        }
        val all = ArrayList<J>()
        var from = 0L
        for (n in 0 until 40) {
            val r = TdClient.call(req("@type" to "getChatHistory", "chat_id" to folder.id, "from_message_id" to from,
                "offset" to 0, "limit" to 100, "only_local" to offlineNow))
            if (r.type == "error") { error = r.s("message"); break }
            val msgs = r.a("messages")
            if (msgs.isEmpty()) break
            all += msgs; from = msgs.last().i("id")
            // like Telegram X: the first page shows at once, the rest of the folder is read while you already look at it
            if (n == 0 && !quiet && msgs.size >= 100 && selected?.id == folder.id) { items = build(all.toList()); loading = false }
            if (all.size >= 2000) break
        }
        if (selected?.id == folder.id && folder.id !in cleanedFolders && chats[folder.id]?.let { isManaged(it) } == true) {
            val svc = all.filter { val t = it.d("content")?.type ?: ""; t !in known && t !in undeletable }.map { it.i("id") }
            if (svc.isNotEmpty()) {
                cleanedFolders.add(folder.id)
                scope.launch { svc.chunked(100).forEach { TdClient.call(req("@type" to "deleteMessages", "chat_id" to folder.id, "message_ids" to it, "revoke" to true)) } }
            }
        }
        val built = build(all)
        if (selected?.id == folder.id) items = built
        if (all.size < 2000 && error == null) { noteFolderBytes(folder.id, bytesOf(all)); noteFolderVideos(folder.id, videosOf(all)) }
        loading = false
    }

    private fun originName(m: J): String? {
        val o = m.d("forward_info")?.d("origin") ?: return null
        return when (o.type) {
            "messageOriginChannel" -> chats[o.i("chat_id")]?.s("title") ?: o.s("author_signature")
            "messageOriginChat" -> chats[o.i("sender_chat_id")]?.s("title") ?: o.s("author_signature")
            "messageOriginHiddenUser" -> o.s("sender_name")
            "messageOriginUser" -> tr("Nutzer")
            else -> null
        }
    }

    // ---- live previews of the other tab (the neighbour card while files are held)
    private val previews = HashMap<Long, List<Item>>()
    fun previewCached(folderId: Long): List<Item>? = if (selected?.id == folderId) items else previews[folderId]
    /** Remember what the open folder shows, so the tab that is left can be shown at once. */
    fun notePreview() { selected?.let { previews[it.id] = items } }
    suspend fun previewItems(folderId: Long): List<Item> {
        if (selected?.id == folderId) return items
        val r = TdClient.call(req("@type" to "getChatHistory", "chat_id" to folderId, "from_message_id" to 0L, "offset" to 0, "limit" to 40, "only_local" to offlineNow))
        val groups = ArrayList<ArrayList<J>>(); val albums = HashMap<Long, Int>()
        for (m in r.a("messages")) {
            val a = m.i("media_album_id")
            if (a != 0L && albums.containsKey(a)) { groups[albums[a]!!].add(m); continue }
            if (a != 0L) albums[a] = groups.size
            groups.add(arrayListOf(m))
        }
        val out = groups.map { makeItem(folderId, it) }
        if (out.isNotEmpty()) previews[folderId] = out
        return out
    }

    fun makeItem(chatId: Long, group: List<J>): Item {
        val msgs = group.sortedBy { it.i("id") }
        val first = msgs[0]
        val parts = msgs.map { parseContent(it.d("content") ?: J()) }
        val p0 = parts[0]
        val texts = ArrayList<String>()
        for (p in parts) if (p.text.isNotEmpty() && p.text !in texts) texts.add(p.text)
        val text = texts.joinToString("\n\n")
        val forwarded = first.has("forward_info") && !first.isNull("forward_info")
        val captionName = if (msgs.size == 1 && !forwarded && p0.symbol != "text" && p0.file != null &&
            p0.text.isNotEmpty() && !p0.text.contains("\n") && p0.text.length <= 200) p0.text else null
        // a forwarded single file without any text is just a file (it only becomes a post with text or several messages)
        val isPost = (forwarded && (text.isNotEmpty() || p0.file == null)) || (text.isNotEmpty() && captionName == null) || msgs.size > 1 || p0.symbol == "text"
        val origin = if (forwarded) originName(first) else null
        val title = if (isPost) {
            val line = text.split('\n').firstOrNull { it.isNotEmpty() } ?: ""
            if (line.isEmpty()) (origin?.let { tr("Post von {0}", it) } ?: tr("Post")) else line.take(80)
        } else captionName ?: p0.name ?: tr("Datei")
        val sub = if (isPost) listOfNotNull(origin, if (msgs.size > 1) "${msgs.size} Medien" else null).joinToString(" · ")
                  else if (p0.size > 0) formatSize(p0.size) else ""
        return Item("$chatId-${first.i("id")}", chatId, msgs, isPost, title, sub, text, first.i("date"),
            if (isPost && p0.symbol == "doc") "post" else if (p0.symbol == "text") "post" else p0.symbol,
            parts.firstNotNullOfOrNull { it.thumb }, p0.file, p0.name, p0.size, p0.mime)
    }

    fun formatSize(b: Long): String = when {
        b >= 1_000_000_000 -> String.format(I18n.locale, "%.1f GB", b / 1e9)
        b >= 1_000_000 -> String.format(I18n.locale, "%.1f MB", b / 1e6)
        b >= 1_000 -> String.format(I18n.locale, "%.0f KB", b / 1e3)
        else -> "$b B"
    }

    // ================= Files =================

    private val pdfThumbs = android.util.LruCache<Int, android.graphics.Bitmap>(60)
    private val pdfLock = kotlinx.coroutines.sync.Mutex()

    /** First page of a PDF as a small picture for the list (only PDFs up to 25 MB that are already on the device). */
    suspend fun pdfThumb(item: Item): android.graphics.Bitmap? {
        val fid = item.mainFileId ?: return null
        val isPdf = item.mime == "application/pdf" || (item.fileName ?: "").endsWith(".pdf", true)
        if (!isPdf || item.size > 25_000_000L) return null
        pdfThumbs.get(fid)?.let { return it }
        // Only for PDFs that are on the device anyway: a list must never download files just for a picture.
        val g = TdClient.call(req("@type" to "getFile", "file_id" to fid)).d("local")
        val p = if (g?.b("is_downloading_completed") == true) g.s("path") else null
        if (p.isNullOrEmpty() || !java.io.File(p).exists()) return null
        return kotlinx.coroutines.withContext(Dispatchers.IO) {
            pdfLock.withLock {
                runCatching {
                    android.graphics.pdf.PdfRenderer(android.os.ParcelFileDescriptor.open(java.io.File(p), android.os.ParcelFileDescriptor.MODE_READ_ONLY)).use { r ->
                        r.openPage(0).use { page ->
                            val w = 240; val h = (w * page.height.toFloat() / page.width).toInt().coerceAtLeast(1)
                            val bmp = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
                            bmp.eraseColor(android.graphics.Color.WHITE)
                            page.render(bmp, null, null, android.graphics.pdf.PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            pdfThumbs.put(fid, bmp); bmp
                        }
                    }
                }.getOrNull()
            }
        }
    }

    // ---- Pictures sent as files (jpg, heic …) often have no preview of their own from Telegram: the picture itself is fetched (WLAN only, up to 25 MB) and shrunk
    private val picThumbs = android.util.LruCache<Int, android.graphics.Bitmap>(120)
    private val picFailed = HashSet<Int>()
    suspend fun imageDocThumb(item: Item): android.graphics.Bitmap? {
        val fid = item.mainFileId ?: return null
        val ext = (item.fileName ?: "").substringAfterLast('.', "").lowercase()
        if (item.isPost || ext !in setOf("jpg", "jpeg", "png", "webp", "heic", "heif", "gif", "bmp") || item.size > 25_000_000L) return null
        picThumbs.get(fid)?.let { return it }
        if (fid in picFailed) return null
        val path = thumbPath(fid) ?: return null
        return kotlinx.coroutines.withContext(Dispatchers.IO) {
            runCatching {
                val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                android.graphics.BitmapFactory.decodeFile(path, o)
                var sample = 1
                while (o.outWidth / (sample * 2) >= 400 && o.outHeight / (sample * 2) >= 400) sample *= 2
                android.graphics.BitmapFactory.decodeFile(path, android.graphics.BitmapFactory.Options().apply { inSampleSize = sample })
            }.getOrNull()?.also { picThumbs.put(fid, it) } ?: run { picFailed.add(fid); null }
        }
    }

    // ---- Video preview picture: a frame from the middle of the video, fetched with a few small range downloads (not the whole file).
    private val videoThumbs = android.util.LruCache<String, android.graphics.Bitmap>(80)
    private val videoThumbFailed = HashSet<String>()
    private val videoThumbLock = kotlinx.coroutines.sync.Mutex()

    private class TdMediaSource(val fileId: Int, val total: Long) : android.media.MediaDataSource() {
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, n: Int): Int {
            if (position >= total) return -1
            val want = minOf(n.toLong(), total - position, 512L * 1024).toInt()
            val data = kotlinx.coroutines.runBlocking(Dispatchers.Main) { kotlinx.coroutines.withTimeoutOrNull(20_000) { readStream(fileId, position, want, 3L * 1024 * 1024) } } ?: return -1
            System.arraycopy(data, 0, buffer, offset, data.size)
            return data.size
        }
        override fun getSize() = total
        override fun close() {}
    }

    suspend fun videoThumb(item: Item): android.graphics.Bitmap? {
        val fid = item.mainFileId ?: return null
        val key = "${item.chatId}_${item.messageIds.firstOrNull() ?: 0}"
        videoThumbs.get(key)?.let { return it }
        if (key in videoThumbFailed) return null
        val dir = java.io.File(app.cacheDir, "vthumb").apply { mkdirs() }
        val cached = java.io.File(dir, "$key.jpg")
        if (cached.exists()) decodeCapped(cached.path)?.let { videoThumbs.put(key, it); return it }
        waitBriefly(8000)
        return kotlinx.coroutines.withContext(Dispatchers.IO) {
            videoThumbLock.withLock {
                videoThumbs.get(key)?.let { return@withLock it }
                val f = TdClient.call(req("@type" to "getFile", "file_id" to fid))
                val local = f.d("local")
                val complete = local?.b("is_downloading_completed") == true && !local.s("path").isNullOrEmpty()
                if (!complete && local?.b("is_downloading_active") == true) return@withLock null   // do not disturb a running download / playback
                if (!complete && !onWifi()) { wifiWanted = true; return@withLock null }                  // a frame from the video: only in WLAN
                val mr = android.media.MediaMetadataRetriever()
                val bmp = try {
                    if (complete) mr.setDataSource(local!!.s("path")) else mr.setDataSource(TdMediaSource(fid, item.size.takeIf { it > 0 } ?: f.i("size")))
                    val ms = mr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                    val frame = mr.getFrameAtTime(ms * 1000 / 2, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    frame?.let { fr -> val w = 360; val h = (w * fr.height.toFloat() / fr.width).toInt().coerceAtLeast(1); if (fr.width > w) android.graphics.Bitmap.createScaledBitmap(fr, w, h, true) else fr }
                } catch (e: Exception) { null } finally { runCatching { mr.release() } }
                if (!complete) TdClient.send(req("@type" to "cancelDownloadFile", "file_id" to fid, "only_if_pending" to false))
                if (bmp != null) {
                    videoThumbs.put(key, bmp)
                    runCatching { java.io.FileOutputStream(cached).use { bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 82, it) } }
                } else videoThumbFailed.add(key)
                bmp
            }
        }
    }

    /** TDLib's connection: Ready, WaitingForNetwork, Connecting, ConnectingToProxy, Updating. */
    var conn by mutableStateOf("Ready")
    /** No connection to Telegram: folders are read from the phone (TDLib's local database) and only offline files open. */
    val offlineNow: Boolean get() = conn != "Ready" && conn != "Updating"
    private var offlineToast = 0L
    private val logFile get() = File(app.filesDir, "verbindungs-protokoll.txt")
    @Synchronized fun dlLog(line: String) {
        runCatching {
            val f = logFile
            if (f.length() > 100_000) f.writeText(f.readText().takeLast(40_000))
            f.appendText(java.text.SimpleDateFormat("dd.MM. HH:mm:ss", java.util.Locale.GERMANY).format(java.util.Date()) + "  " + line + "\n")
        }
        android.util.Log.w("Telefiles", line)
    }
    /** The log as a file to send (Telefiles-Protokoll-<date>.txt): build, phone, Android version, then the whole log. */
    fun logFileForSharing(): String? = runCatching {
        val stamp = java.text.SimpleDateFormat("yyyy-MM-dd_HH-mm", java.util.Locale.GERMANY).format(java.util.Date())
        val f = File(File(app.cacheDir, "share").apply { mkdirs() }, tr("Telefiles-Protokoll-{0}.txt", stamp))
        val head = "Telefiles Android · Build $BUILD_STAMP · ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} · Android ${android.os.Build.VERSION.RELEASE}\n\n"
        f.writeText(head + runCatching { logFile.readText() }.getOrDefault("(leer)"))
        f.path
    }.getOrNull()
    fun dlLogText(): String = runCatching { logFile.readText().takeLast(20_000) }.getOrDefault("").ifBlank { "(leer)" }
    var fileFractions by mutableStateOf<Map<Int, Float>>(emptyMap())
    fun forgetPaths() { filePaths.clear(); localFiles = emptySet() }

    /** Files that are completely on the phone (no download button needed). */
    var localFiles by mutableStateOf<Set<Int>>(emptySet())
    private val manualDownloads = HashMap<Int, Job>()
    suspend fun refreshLocal(fileId: Int) {
        if (fileId in localFiles) return
        val g = TdClient.call(req("@type" to "getFile", "file_id" to fileId))
        val local = g.d("local")
        if (local?.b("is_downloading_completed") == true && usable(local.s("path"), g.i("size"))) localFiles = localFiles + fileId
    }
    /** Download button: fetch the file into the cache; the ring around the button follows [fileFractions]. */
    fun startDownload(fileId: Int) {
        if (manualDownloads[fileId]?.isActive == true) return
        manualDownloads[fileId] = scope.launch {
            if (path(fileId) != null) localFiles = localFiles + fileId
            manualDownloads.remove(fileId)
        }
    }
    /** What is loading right now (the list behind "Lädt Datei …"): name, folder, size, speed. */
    data class DlStat(val name: String, val chatId: Long?, val size: Long = 0, val have: Long = 0, val speed: Double = 0.0, val started: Long = System.currentTimeMillis())
    var dlStats by mutableStateOf<Map<Int, DlStat>>(emptyMap())
    private val dlCancelled: MutableSet<Int> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private val dlNames = java.util.concurrent.ConcurrentHashMap<Int, Pair<String, Long>>()
    fun noteDownload(fileId: Int, name: String, chatId: Long) { dlNames[fileId] = name to chatId }
    private fun dlLabel(fileId: Int): Pair<String, Long?> = dlNames[fileId]?.let { it.first to it.second }
        ?: items.firstOrNull { it.mainFileId == fileId || fileId in it.fileIds }?.let { (it.fileName ?: it.title) to it.chatId } ?: ("Datei" to null)

    fun cancelDownload(fileId: Int) {
        if (dlStats.containsKey(fileId)) dlCancelled += fileId      // the running download ends: no restart, no retry
        dlStats = dlStats - fileId
        manualDownloads.remove(fileId)?.cancel()
        TdClient.send(req("@type" to "cancelDownloadFile", "file_id" to fileId, "only_if_pending" to false))
        fileFractions = fileFractions - fileId
    }

    private fun usable(path: String?, expected: Long): Boolean {
        if (path.isNullOrEmpty()) return false
        val f = File(path)
        return f.isFile && f.length() > 0 && (expected <= 0 || f.length() >= expected)
    }

    /** Local path of a file, downloading it when needed. A file that TDLib reports as complete but that is missing or truncated
     *  (e.g. after "Cache leeren") is removed from TDLib's database and fetched again. [fresh] forces that. */
    /** Tutorial: sample pictures that exist only as local files (negative file ids), and the "save" hook of the practice editor. */
    const val DEMO_CHAT = -1L
    val demoPaths = HashMap<Int, String>()
    var demoSaved: ((String) -> Unit)? = null

    suspend fun path(fileId: Int, fresh: Boolean = false): String? {
        demoPaths[fileId]?.let { return it }
        if (!fresh) Offline.pathFor(fileId)?.let { return it }
        // no connection: only what is already on the phone can open
        if (offlineNow) {
            val g = TdClient.call(req("@type" to "getFile", "file_id" to fileId))
            val lp = g.d("local")?.s("path")
            if (g.d("local")?.b("is_downloading_completed") == true && !lp.isNullOrEmpty() && File(lp).isFile) return lp
            if (System.currentTimeMillis() - offlineToast > 15_000) { offlineToast = System.currentTimeMillis(); error = tr("Keine Verbindung – diese Datei ist nicht offline verfügbar.") }
            return null
        }
        if (fresh) { filePaths.remove(fileId); TdClient.call(req("@type" to "deleteFile", "file_id" to fileId)) }
        val first = pathOnce(fileId)
        if (first == null) return null
        val expected = TdClient.call(req("@type" to "getFile", "file_id" to fileId)).i("size")
        if (usable(first, expected)) return first
        filePaths.remove(fileId)
        TdClient.call(req("@type" to "deleteFile", "file_id" to fileId))
        val second = pathOnce(fileId)
        val exp2 = TdClient.call(req("@type" to "getFile", "file_id" to fileId)).i("size")
        return second?.takeIf { usable(it, exp2) }
    }

    /** The tiny picture Telegram sends inside the message itself (like the official app): shown at once, before the real thumbnail is loaded. */
    private val minis = android.util.LruCache<String, android.graphics.Bitmap>(300)
    fun miniThumb(item: Item): android.graphics.Bitmap? {
        minis.get(item.id)?.let { return it }
        val c = item.messages.firstOrNull()?.d("content") ?: return null
        val mt = (c.d("photo") ?: c.d("video") ?: c.d("document") ?: c.d("animation") ?: c.d("audio"))?.d("minithumbnail")
            ?: c.d("audio")?.d("album_cover_minithumbnail") ?: return null
        val data = mt.s("data") ?: return null
        val bmp = runCatching { val b = android.util.Base64.decode(data, android.util.Base64.DEFAULT); android.graphics.BitmapFactory.decodeByteArray(b, 0, b.size) }.getOrNull() ?: return null
        minis.put(item.id, bmp)
        return bmp
    }

    // ---- Decoded thumbnails kept in memory (like Telegram X's bitmap cache): scrolling back shows them at once, without reading the file again
    private val thumbMem by lazy { object : android.util.LruCache<Int, android.graphics.Bitmap>(
        (((app.getSystemService(android.content.Context.ACTIVITY_SERVICE) as android.app.ActivityManager).memoryClass / 7).coerceIn(8, 24)) * 1024 * 1024) {
        override fun sizeOf(key: Int, value: android.graphics.Bitmap) = value.allocationByteCount
    } }
    /** A picture from a file, never bigger than [maxSide] pixels on its longer side (a huge photo would crash the drawing). */
    fun decodeCapped(path: String, maxSide: Int = 2048): android.graphics.Bitmap? = runCatching {
        val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeFile(path, o)
        var sample = 1
        while (maxOf(o.outWidth, o.outHeight) / sample > maxSide) sample *= 2
        android.graphics.BitmapFactory.decodeFile(path, android.graphics.BitmapFactory.Options().apply { inSampleSize = sample })
    }.getOrNull()

    /** The thumbnail of a file as a picture: from memory when it was shown before, else from the file (a row that only flies past never starts a download). */
    suspend fun thumbBitmap(fileId: Int): android.graphics.Bitmap? {
        thumbMem.get(fileId)?.let { return it }
        if (filePaths[fileId]?.let { java.io.File(it).isFile } != true) delay(70)     // the row must stay on screen a moment first
        val path = thumbPath(fileId) ?: return null
        val bmp = kotlinx.coroutines.withContext(Dispatchers.IO) { decodeCapped(path) } ?: return null
        thumbMem.put(fileId, bmp)
        return bmp
    }

    /** Thumbnails and avatars: low priority (like Telegram X), so they never hold up a download the user asked for; no progress bar. */
    suspend fun thumbPath(fileId: Int): String? {
        filePaths[fileId]?.let { if (File(it).isFile) return it else filePaths.remove(fileId) }
        Offline.byFid[fileId]?.let { if (File(it).isFile) return it }
        if (offlineNow) return null
        // pictures and previews are only fetched in WLAN (mobile data and roaming stay untouched); what is on the phone shows
        if (!onWifi()) {
            val g = TdClient.call(req("@type" to "getFile", "file_id" to fileId)).d("local")
            val p = g?.s("path")
            return if (g?.b("is_downloading_completed") == true && !p.isNullOrEmpty() && File(p).isFile) p.also { filePaths[fileId] = it } else { wifiWanted = true; null }
        }
        waitBriefly(3000)
        // like Telegram X: a row that scrolled away before its picture arrived takes its request back (only while it is still waiting in the queue)
        val r = try { TdClient.call(req("@type" to "downloadFile", "file_id" to fileId, "priority" to 4, "offset" to 0, "limit" to 0, "synchronous" to true)) }
            catch (e: kotlinx.coroutines.CancellationException) { TdClient.send(req("@type" to "cancelDownloadFile", "file_id" to fileId, "only_if_pending" to true)); throw e }
        val local = r.d("local") ?: return null
        val path = local.s("path")
        if (r.type != "file" || !local.b("is_downloading_completed") || path.isNullOrEmpty()) return null
        filePaths[fileId] = path
        return path
    }

    /** The audio that plays in the player at the top of the page (it keeps playing while you move through folders and tabs). */
    var audioNow by mutableStateOf<StreamRef?>(null)
    /** When you last asked for a piece to play (a tap): only then a card may start a piece that is already loaded and paused (opening the app must not). */
    @Volatile var playRequestAt = 0L
    /** Only one thing makes sound: whoever starts playing claims it, every other player pauses (photos, PDFs etc. claim nothing). */
    var soundClaim by mutableStateOf(0 to 0)
    fun claimSound(fileId: Int) { soundClaim = (soundClaim.first + 1) to fileId }
    /** The audio files of the list the playing one came from (for "previous / next"). */
    var audioList by mutableStateOf<List<StreamRef>>(emptyList())
    private fun refOf(item: Item): StreamRef? {
        val fid = item.mainFileId ?: return null
        if (item.isPost || !Waves.isAudio(item)) return null
        return StreamRef(fid, item.size, item.mime ?: "audio/mpeg", false, item.title)
    }
    /** The video playing at the top of the page (like the audio player); it keeps playing while you move through folders and tabs. */
    var videoNow by mutableStateOf<StreamRef?>(null)
    /** The open video is wider than tall (null: not known yet) – only such a video turns the screen sideways in full screen. */
    var videoWide by mutableStateOf<Boolean?>(null)
    var videoFull by mutableStateOf(false)
    /** Plays a stream in the players at the top (they exist in every area: Dateien, Chats, Kanäle). A video opens in full screen,
     *  and a swipe down makes it small; audio goes to the audio player. */
    fun showStream(st: StreamRef, full: Boolean = true) {
        if (st.isVideo) { if (audioNow != null) { AudioCtl.stop(); audioNow = null }; videoWide = null; videoNow = st; videoFull = full }
        else { videoNow = null; audioList = listOf(st); audioNow = st; playRequestAt = System.currentTimeMillis() }
    }
    fun playVideo(item: Item): Boolean {
        if (item.isPost || item.symbol != "video") return false
        val st = streamOf(Parsed(file = item.mainFileId, name = item.fileName, symbol = item.symbol, size = item.size, mime = item.mime), item.title)?.takeIf { it.isVideo } ?: return false
        if (audioNow != null) { AudioCtl.stop(); audioNow = null }     // one player at the top at a time
        videoFull = false; videoWide = null; videoNow = st
        return true
    }
    fun playAudio(item: Item, list: List<Item> = emptyList()): Boolean {
        if (refOf(item) != null) videoNow = null
        val r = refOf(item) ?: return false
        // the queue follows the list; pieces you have heard already are left out (except the one you tapped)
        audioList = list.filter { it.id == item.id || (listenOf(it)?.done ?: 0L) == 0L }.mapNotNull { refOf(it) }.ifEmpty { listOf(r) }
        audioNow = r; playRequestAt = System.currentTimeMillis()
        return true
    }
    /** -1 previous, 1 next audio of the list; null when there is none. */
    fun neighbourAudio(d: Int): StreamRef? {
        val cur = audioNow ?: return null
        val i = audioList.indexOfFirst { it.fileId == cur.fileId }
        return audioList.getOrNull(i + d)?.takeIf { i >= 0 }
    }

    // ---- live chats: an open chat gets new messages at once
    val newMessageListeners = java.util.concurrent.CopyOnWriteArrayList<(J) -> Unit>()
    val sentListeners = java.util.concurrent.CopyOnWriteArrayList<(Long, J) -> Unit>()   // (temporary id, final message)
    fun openChatLive(chatId: Long) { TdClient.send(req("@type" to "openChat", "chat_id" to chatId)) }
    fun closeChatLater(chatId: Long) { scope.launch { delay(1000); if (selected?.id != chatId) TdClient.send(req("@type" to "closeChat", "chat_id" to chatId)) } }

    private suspend fun pathOnce(fileId: Int): String? {
        filePaths[fileId]?.let { if (File(it).isFile) return it else filePaths.remove(fileId) }
        pausePreloads(except = fileId)
        userDownloads.incrementAndGet()
        try { return pathOnceInner(fileId) } finally { userDownloads.decrementAndGet() }
    }

    /** Files you are downloading right now: nothing else (previews, preloading, waveforms) may change their download, or TDLib would stop at the other range. */
    val userFiles: MutableSet<Int> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    private suspend fun pathOnceInner(fileId: Int): String? {
        userFiles += fileId
        try { return pathOnceUser(fileId) } finally { userFiles -= fileId }
    }

    private suspend fun pathOnceUser(fileId: Int): String? {
        // Real progress for every download (bar at the top of the screen).
        fileFractions = fileFractions + (fileId to 0f)
        dlCancelled -= fileId
        dlLabel(fileId).let { (n, c) -> dlStats = dlStats + (fileId to DlStat(n, c)) }
        var restarts = 0
        var stalled = false
        val poll = scope.launch {
            var lastSize = -1L
            var lastMove = System.currentTimeMillis()
            var lastNudge = 0L
            var spHave = -1L; var spT = System.currentTimeMillis()
            while (true) {
                if (fileId in dlCancelled) break
                val g = TdClient.call(req("@type" to "getFile", "file_id" to fileId))
                kotlinx.coroutines.yield()
                if (fileId in dlCancelled) break
                val total = maxOf(g.i("size"), g.i("expected_size"), 1L)
                val got = g.d("local")?.i("downloaded_size") ?: 0L
                fileFractions = fileFractions + (fileId to minOf(got.toFloat() / total, 1f))
                dlStats[fileId]?.let { st ->
                    val t = System.currentTimeMillis(); val dt = (t - spT) / 1000.0
                    val sp = if (spHave >= 0 && dt > 0) { val inst = maxOf(0L, got - spHave) / dt; if (st.speed == 0.0) inst else st.speed * 0.85 + inst * 0.15 } else st.speed
                    spHave = got; spT = t
                    dlStats = dlStats + (fileId to st.copy(size = total, have = got, speed = sp))
                }
                val now = System.currentTimeMillis()
                // Waiting for the network is not a stall: the clock only runs while the connection is up, and TDLib keeps what it already has.
                val loc = g.d("local")
                // TDLib stopped although the file is not complete (another request changed its range, e.g. a preview): continue from where it is
                if (loc != null && !loc.b("is_downloading_active") && !loc.b("is_downloading_completed") && conn == "Ready" && now - lastMove > 4_000 && now - lastNudge > 4_000) {
                    lastNudge = now
                    dlLog("Download stand still (nicht aktiv): Datei $fileId, $got von $total Byte – fortgesetzt")
                    TdClient.send(req("@type" to "downloadFile", "file_id" to fileId, "priority" to 16, "offset" to 0, "limit" to 0, "synchronous" to false))
                }
                if (got != lastSize || conn != "Ready") { lastSize = got; lastMove = now }
                else if (now - lastMove > 60_000 && restarts < 3) {
                    restarts++; lastMove = now
                    dlLog("Download hängt: Datei $fileId, $got von $total Byte, Verbindung $conn, Neustart $restarts/3")
                    stalled = true
                    TdClient.send(req("@type" to "cancelDownloadFile", "file_id" to fileId, "only_if_pending" to false))
                }
                kotlinx.coroutines.delay(300)
            }
        }
        var r: J
        try {
            while (true) {
                stalled = false
                r = TdClient.call(req("@type" to "downloadFile", "file_id" to fileId, "priority" to 16, "offset" to 0, "limit" to 0, "synchronous" to true))
                kotlinx.coroutines.yield()
                if (fileId in dlCancelled) return null          // stopped with the X
                if (stalled && r.d("local")?.b("is_downloading_completed") != true) continue
                break
            }
        } finally { poll.cancel(); fileFractions = fileFractions - fileId; dlStats = dlStats - fileId; dlNames.remove(fileId) }
        kotlinx.coroutines.yield()          // cancelled by the user (X on the download button): stop here
        val local = r.d("local") ?: return null
        val path = local.s("path")
        if (r.type != "file" || !local.b("is_downloading_completed") || path.isNullOrEmpty()) return null
        filePaths[fileId] = path
        return path
    }

    // ================= Local search index (instant suggestions while typing) =================

    class SEntry(val chat: Long, val msg: Long, val title: String, val text: String, val date: Long, val file: Boolean) {
        val titleF = fold(title)
        val folded = fold("$title $text")
    }
    class Sugg(val id: String, val title: String, val sub: String, val chat: Long, val msg: Long?, val file: Boolean)

    private val sIndex = HashMap<String, SEntry>()
    private val sUpTo = HashMap<Long, Long>()
    private var sLoaded = false
    private var sIndexing = false
    private var sSave: Job? = null
    var suggestions by mutableStateOf<List<Sugg>>(emptyList())
    var pendingOpenMsg by mutableStateOf<Long?>(null)

    fun fold(s: String): String = java.text.Normalizer.normalize(s.lowercase(), java.text.Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "").replace("ß", "ss")

    private fun sFile() = File(app.filesDir, "search-index.json")

    private fun loadIndex() {
        if (sLoaded) return
        sLoaded = true
        runCatching {
            val o = org.json.JSONObject(sFile().readText())
            val a = o.getJSONArray("e")
            for (i in 0 until a.length()) { val e = a.getJSONArray(i); val x = SEntry(e.getLong(0), e.getLong(1), e.getString(2), e.getString(3), e.getLong(4), e.getBoolean(5)); sIndex["${x.chat}-${x.msg}"] = x }
            val u = o.getJSONObject("u"); u.keys().forEach { k -> sUpTo[k.toLong()] = u.getLong(k) }
        }
    }

    private fun scheduleIndexSave() {
        sSave?.cancel()
        sSave = scope.launch(Dispatchers.IO) {
            kotlinx.coroutines.delay(3000)
            runCatching {
                val a = org.json.JSONArray()
                sIndex.values.forEach { a.put(org.json.JSONArray().put(it.chat).put(it.msg).put(it.title).put(it.text).put(it.date).put(it.file)) }
                val u = org.json.JSONObject(); sUpTo.forEach { (k, v) -> u.put(k.toString(), v) }
                sFile().writeText(org.json.JSONObject().put("e", a).put("u", u).toString())
            }
        }
    }

    private fun entryOf(chat: Long, m: J): SEntry? {
        val type = m.d("content")?.type ?: ""
        if (type in undeletable) return null
        if (type == "messageText" && isLinkPost(listOf(m), chat)) return null
        val p = parseContent(m.d("content") ?: J())
        val oneLine = !p.text.contains("\n") && p.text.length <= 200
        val first = p.text.lineSequence().firstOrNull().orEmpty()
        val title = if (p.symbol == "text") first.ifEmpty { tr("Post") }.take(120) else if (oneLine && p.text.isNotEmpty()) p.text else (p.name ?: tr("Datei"))
        var text = p.text.take(600)
        if (p.name != null && p.name != title) text += " ${p.name}"
        return SEntry(chat, m.i("id"), title, text, m.i("date"), p.symbol != "text")
    }

    suspend fun indexAll() {
        if (sIndexing) return
        sIndexing = true
        try {
            loadIndex()
            // Entries of chats that are not folders (deleted, left, foreign) are dropped.
            if (folders.size > 1) {
                val knownIds = folders.map { it.id }.toSet()
                sIndex.values.map { it.chat }.toSet().filter { it !in knownIds }.forEach { c -> sIndex.keys.removeAll { it.startsWith("$c-") }; sUpTo.remove(c) }
                scheduleIndexSave()
            }
            for (f in folders.toList()) {
                if (chats[f.id]?.s("title") == SETTINGS_TITLE || f.id in hiddenAll) continue
                val known = sUpTo[f.id] ?: 0L
                var newest = known
                var from = 0L
                for (page in 0 until 100) {
                    val r = TdClient.call(req("@type" to "getChatHistory", "chat_id" to f.id, "from_message_id" to from, "offset" to 0, "limit" to 100, "only_local" to offlineNow))
                    val msgs = r.a("messages")
                    if (r.type == "error" || msgs.isEmpty()) break
                    for (m in msgs) { newest = maxOf(newest, m.i("id")); entryOf(f.id, m)?.let { sIndex["${it.chat}-${it.msg}"] = it } }
                    from = msgs.last().i("id")
                    if (from <= known) break
                }
                sUpTo[f.id] = newest
            }
            scheduleIndexSave()
        } finally { sIndexing = false }
    }

    private fun indexLive(chat: Long, m: J) {
        loadIndex()
        entryOf(chat, m)?.let { sIndex["${it.chat}-${it.msg}"] = it }
        sUpTo[chat] = maxOf(sUpTo[chat] ?: 0L, m.i("id"))
        scheduleIndexSave()
    }

    private fun indexRefresh(chat: Long, id: Long) {
        scope.launch { val r = TdClient.call(req("@type" to "getMessage", "chat_id" to chat, "message_id" to id)); if (r.type == "message") indexLive(chat, r) }
    }

    /** All words of the query occur in the title, in any order (case and accents ignored). */
    fun tokenMatch(title: String, query: String): Boolean {
        val t = fold(title)
        val tokens = fold(query).split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }
        return tokens.isNotEmpty() && tokens.all { t.contains(it) }
    }

    private fun within1(a: String, b: String): Boolean {
        if (kotlin.math.abs(a.length - b.length) > 1) return false
        var prev = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val cur = IntArray(b.length + 1); cur[0] = i
            for (j in 1..b.length) cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
            prev = cur
        }
        return prev[b.length] <= 1
    }

    private var suggJob: Job? = null
    private fun updateSuggestions() {
        suggJob?.cancel()
        val q = searchRaw.trim()
        if (q.isEmpty()) { suggestions = emptyList(); return }
        suggJob = scope.launch(Dispatchers.Default) {
            kotlinx.coroutines.delay(60)
            loadIndex()
            val tokens = fold(q).split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }
            if (tokens.isEmpty()) return@launch
            val out = ArrayList<Sugg>()
            val fq = fold(q)
            for (f in folders.toList()) {
                if (f.isSaved || f.id in hiddenAll || chats[f.id]?.s("title") == SETTINGS_TITLE) continue
                if (fold(f.title).contains(fq)) { out.add(Sugg("f${f.id}", f.title, pathName(f).takeIf { it != f.title } ?: tr("Ordner"), f.id, null, false)); if (out.size >= 3) break }
            }
            val scored = ArrayList<Pair<SEntry, Double>>()
            for (e in sIndex.values.toList()) {
                if (e.chat in hiddenAll) continue
                var score = 0.0; var ok = true
                val words by lazy(LazyThreadSafetyMode.NONE) { e.folded.split(Regex("[^\\p{L}\\p{N}]+")) }
                for (t in tokens) {
                    score += when {
                        e.titleF.startsWith(t) -> 6.0
                        words.any { it.startsWith(t) } -> 4.0
                        e.folded.contains(t) -> 2.0
                        t.length >= 4 && words.any { within1(it, t) || (it.length > t.length && within1(it.take(t.length), t)) } -> 1.0
                        else -> { ok = false; 0.0 }
                    }
                    if (!ok) break
                }
                if (!ok) continue
                if (e.titleF.contains(tokens.joinToString(" "))) score += 5
                scored.add(e to score + e.date / 1e11)
            }
            scored.sortByDescending { it.second }
            for ((e, _) in scored.take(8)) {
                val f = folders.firstOrNull { it.id == e.chat }
                out.add(Sugg("m${e.chat}-${e.msg}", e.title, f?.let { pathName(it) } ?: "", e.chat, e.msg, e.file))
            }
            suggestions = out
        }
    }

    fun openSuggestion(s: Sugg) {
        val f = folders.firstOrNull { it.id == s.chat } ?: return
        searchText = ""
        suggestions = emptyList()
        pendingOpenMsg = s.msg
        typeFilter = "all"
        select(f)
    }

    // ================= Folder tree cache and shared index snapshot =================

    private fun treeFile() = File(app.filesDir, "tree.json")

    private fun treeJson(): org.json.JSONObject {
        val f = org.json.JSONArray(); folders.forEach { f.put(org.json.JSONArray().put(it.id.toString()).put(it.title).put(if (it.isSaved) "1" else "0")) }
        val p = org.json.JSONObject(); parents.forEach { (k, v) -> p.put(k.toString(), v) }
        val o = org.json.JSONObject(); childOrder.forEach { (k, v) -> o.put(k.toString(), org.json.JSONArray(v)) }
        return org.json.JSONObject().put("folders", f).put("parents", p).put("order", o)
    }

    private fun applyTree(t: org.json.JSONObject) {
        val fa = t.getJSONArray("folders")
        val list = ArrayList<Folder>()
        for (i in 0 until fa.length()) { val r = fa.getJSONArray(i); list.add(Folder(r.getString(0).toLong(), r.getString(1), r.getString(2) == "1")) }
        if (list.none { it.isSaved }) return
        folders = list.sortedBy { if (it.isSaved) 0 else 1 }
        val pm = HashMap<Long, Long>(); t.getJSONObject("parents").let { p -> p.keys().forEach { pm[it.toLong()] = p.getLong(it) } }
        parents = pm
        childOrder.clear(); t.getJSONObject("order").let { o -> o.keys().forEach { k -> val a = o.getJSONArray(k); childOrder[k.toLong()] = (0 until a.length()).map { a.getLong(it) } } }
        folders.firstOrNull { it.isSaved }?.let { myUserId = it.id }
    }

    private fun saveTree() { runCatching { treeFile().writeText(treeJson().toString()) } }
    private fun restoreTree() { runCatching { if (treeFile().exists()) applyTree(org.json.JSONObject(treeFile().readText())) } }

    private val SNAP_MARKER = "TELEFILES-INDEX v1"

    private fun snapshotBytes(): ByteArray? = runCatching {
        val e = org.json.JSONArray()
        sIndex.values.forEach { e.put(org.json.JSONArray().put(it.chat).put(it.msg).put(it.title).put(it.text).put(it.date).put(if (it.file) 1 else 0).put(0L)) }
        val u = org.json.JSONObject(); sUpTo.forEach { (k, v) -> u.put(k.toString(), v) }
        val raw = org.json.JSONObject().put("v", 1).put("t", System.currentTimeMillis() / 1000).put("tree", treeJson()).put("e", e).put("u", u).toString().toByteArray()
        val d = java.util.zip.Deflater(java.util.zip.Deflater.DEFAULT_COMPRESSION, true)
        d.setInput(raw); d.finish()
        val out = java.io.ByteArrayOutputStream(); val buf = ByteArray(65536)
        while (!d.finished()) out.write(buf, 0, d.deflate(buf))
        d.end(); out.toByteArray()
    }.getOrNull()

    private fun decodeSnapshot(bytes: ByteArray): Boolean = runCatching {
        val inf = java.util.zip.Inflater(true)
        inf.setInput(bytes)
        val out = java.io.ByteArrayOutputStream(); val buf = ByteArray(65536)
        while (!inf.finished()) { val n = inf.inflate(buf); if (n == 0 && (inf.needsInput() || inf.needsDictionary())) break; out.write(buf, 0, n) }
        inf.end()
        val o = org.json.JSONObject(out.toString("UTF-8"))
        if (o.getInt("v") != 1) return@runCatching false
        loadIndex()
        val e = o.getJSONArray("e")
        for (i in 0 until e.length()) {
            val r = e.getJSONArray(i)
            val k = "${r.getLong(0)}-${r.getLong(1)}"
            if (!sIndex.containsKey(k)) sIndex[k] = SEntry(r.getLong(0), r.getLong(1), r.getString(2), r.getString(3), r.getLong(4), r.getInt(5) == 1)
        }
        o.getJSONObject("u").let { u -> u.keys().forEach { k -> sUpTo[k.toLong()] = maxOf(sUpTo[k.toLong()] ?: 0L, u.getLong(k)) } }
        if (folders.size <= 1) applyTree(o.getJSONObject("tree"))
        true
    }.getOrDefault(false)

    private class Snap(val msg: Long, val time: Long, val file: Int)

    private suspend fun findSnapshots(): List<Snap> {
        val sc = chats.entries.firstOrNull { it.value.s("title") == SETTINGS_TITLE && isManaged(it.value) }?.key ?: return emptyList()
        val out = ArrayList<Snap>()
        var from = 0L
        for (page in 0 until 15) {
            val r = TdClient.call(req("@type" to "getChatHistory", "chat_id" to sc, "from_message_id" to from, "offset" to 0, "limit" to 100, "only_local" to offlineNow))
            val msgs = r.a("messages")
            if (r.type == "error" || msgs.isEmpty()) break
            for (m in msgs) {
                val c = m.d("content") ?: continue
                val cap = c.d("caption")?.s("text") ?: continue
                if (!cap.startsWith(SNAP_MARKER)) continue
                val fid = c.d("document")?.d("document")?.i("id")?.toInt() ?: continue
                out.add(Snap(m.i("id"), cap.substringAfter("t=", "").trim().toLongOrNull() ?: m.i("date"), fid))
            }
            from = msgs.last().i("id")
        }
        return out.sortedByDescending { it.time }
    }

    suspend fun loadIndexSnapshot() {
        val newest = findSnapshots().firstOrNull() ?: return
        val p = path(newest.file) ?: return
        val bytes = kotlinx.coroutines.withContext(Dispatchers.IO) { runCatching { File(p).readBytes() }.getOrNull() } ?: return
        kotlinx.coroutines.withContext(Dispatchers.Default) { decodeSnapshot(bytes) }
    }

    /** Uploads a fresh snapshot when the newest one is older than an hour; older snapshots are removed. */
    suspend fun maintainSnapshot() {
        if (sIndex.isEmpty()) return
        val snaps = findSnapshots()
        if (snaps.firstOrNull()?.let { System.currentTimeMillis() / 1000 - it.time < 3600 } == true) return
        val bytes = kotlinx.coroutines.withContext(Dispatchers.Default) { snapshotBytes() } ?: return
        val sc = chats.entries.firstOrNull { it.value.s("title") == SETTINGS_TITLE && isManaged(it.value) }?.key ?: return
        val f = File(app.cacheDir, "telefiles-index.bin")
        kotlinx.coroutines.withContext(Dispatchers.IO) { f.writeBytes(bytes) }
        val r = TdClient.call(req("@type" to "sendMessage", "chat_id" to sc, "input_message_content" to req(
            "@type" to "inputMessageDocument",
            "document" to req("@type" to "inputDocument", "document" to req("@type" to "inputFileLocal", "path" to f.path), "disable_content_type_detection" to true),
            "caption" to req("@type" to "formattedText", "text" to "$SNAP_MARKER t=${System.currentTimeMillis() / 1000}"))))
        if (r.type == "error") return
        if (snaps.isNotEmpty()) TdClient.call(req("@type" to "deleteMessages", "chat_id" to sc, "message_ids" to snaps.map { it.msg }, "revoke" to true))
    }

    private var snapJob: Job? = null
    fun startSnapshotLoop() {
        if (snapJob != null) return
        snapJob = scope.launch { var n = 0; scope.launch { kotlinx.coroutines.delay(15_000); measureFolders() }; scope.launch { kotlinx.coroutines.delay(60_000); runCatching { Waves.sweep() } }; while (true) { kotlinx.coroutines.delay(10 * 60 * 1000L); if (++n % 2 == 0 && onWifi()) { indexAll(); maintainSnapshot() }; if (n % 36 == 0) measureFolders(); CacheSettings.apply() } }
    }

    // ================= Download =================

    // ---- big downloads: check the free space first, ask, and clean the temporary parts afterwards
    class BigAsk(val download: Long, val write: Long, val free: Long, val blocked: Boolean, val repack: Boolean, val result: kotlinx.coroutines.CompletableDeferred<Boolean>)
    var bigAsk by mutableStateOf<BigAsk?>(null)
    var bigDeclined = false

    suspend fun confirmBig(download: Long, write: Long, repack: Boolean = false): Boolean {
        bigDeclined = false
        val free = runCatching { android.os.StatFs(app.filesDir.path).availableBytes }.getOrDefault(Long.MAX_VALUE)
        val blocked = download + write + 300L * 1024 * 1024 > free
        if (!blocked && !repack && download < 500L * 1024 * 1024) return true
        val a = BigAsk(download, write, free, blocked, repack, kotlinx.coroutines.CompletableDeferred())
        bigAsk = a
        val ok = a.result.await() && !blocked
        bigAsk = null
        if (!ok) bigDeclined = true
        return ok
    }

    suspend fun wasLocal(fid: Int) = TdClient.call(req("@type" to "getFile", "file_id" to fid)).d("local")?.b("is_downloading_completed") == true

    /** Deletes temporary downloads from the cache again so the space is free right after the job. */
    suspend fun release(fids: Collection<Int>) { for (f in fids) { filePaths.remove(f); runCatching { TdClient.call(req("@type" to "deleteFile", "file_id" to f)) } } }

    /** Copies every file of the item (all parts of a split ZIP) into the phone's Downloads folder. Returns the number of files. */
    suspend fun saveToDownloads(item: Item): Int {
        var n = 0
        for (m in item.messages) {
            val p = parseContent(m.d("content") ?: continue)
            val fid = p.file ?: continue
            val src = path(fid) ?: continue
            val name = p.name ?: File(src).name
            val values = android.content.ContentValues().apply {
                put(android.provider.MediaStore.Downloads.DISPLAY_NAME, name)
                put(android.provider.MediaStore.Downloads.MIME_TYPE, p.mime ?: "application/octet-stream")
                put(android.provider.MediaStore.Downloads.RELATIVE_PATH, android.os.Environment.DIRECTORY_DOWNLOADS)
            }
            val uri = app.contentResolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: continue
            kotlinx.coroutines.withContext(Dispatchers.IO) {
                app.contentResolver.openOutputStream(uri)?.use { out -> File(src).inputStream().use { it.copyTo(out) } }
            }
            n++
        }
        return n
    }

    /** Downloads all ZIP parts and unpacks them into Downloads/<name>/ (for ZIPs of a folder; one big file cut into .z01 parts is only saved). Returns files written, or -1 if parts were only saved. */
    suspend fun unpackZipToDownloads(item: Item): Int {
        val key = (item.fileName ?: item.title).substringBeforeLast('.').replace(Regex(""" \(Teil \d+ von \d+\)$"""), "").replace('/', '-')
        val parts = item.messages.mapNotNull { m -> parseContent(m.d("content") ?: return@mapNotNull null).let { p -> p.file?.let { f -> f to (p.name ?: "teil.zip") } } }
        if (parts.any { (_, n) -> val e = n.substringAfterLast('.', "").lowercase(); e.startsWith("z") && e != "zip" }) { val tot = parts.sumOf { (fid, _) -> TdClient.call(req("@type" to "getFile", "file_id" to fid)).i("size") }; if (!confirmBig(tot, tot)) return 0; val tmp = parts.map { it.first }.filter { !wasLocal(it) }; try { saveToDownloads(item) } finally { release(tmp) }; return -1 }
        var count = 0
        val sizes = parts.sumOf { (fid, _) -> TdClient.call(req("@type" to "getFile", "file_id" to fid)).i("size") }
        if (!confirmBig(sizes, sizes)) return 0
        val temp = ArrayList<Int>()
        try {
        for ((fid, _) in parts) {
            if (!wasLocal(fid)) temp += fid
            val src = path(fid) ?: continue
            kotlinx.coroutines.withContext(Dispatchers.IO) {
                java.util.zip.ZipInputStream(File(src).inputStream().buffered()).use { zin ->
                    var e = zin.nextEntry
                    while (e != null) {
                        if (!e.isDirectory && !e.name.contains("..")) {
                            val rel = e.name.substringBeforeLast('/', "")
                            val values = android.content.ContentValues().apply {
                                put(android.provider.MediaStore.Downloads.DISPLAY_NAME, e.name.substringAfterLast('/'))
                                put(android.provider.MediaStore.Downloads.RELATIVE_PATH, android.os.Environment.DIRECTORY_DOWNLOADS + "/" + key + (if (rel.isEmpty()) "" else "/$rel"))
                            }
                            app.contentResolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)?.let { uri ->
                                app.contentResolver.openOutputStream(uri)?.use { out -> zin.copyTo(out) }
                                count++
                            }
                        }
                        e = zin.nextEntry
                    }
                }
            }
        }
        } finally { release(temp) }
        return count
    }

    class ZipDl(val phase: String, val fraction: Float? = null, val finished: Boolean = false, val failed: Boolean = false)
    var zipDl by mutableStateOf<ZipDl?>(null)

    /** Downloads only the ZIP parts that hold the chosen files and writes just those files to Downloads/<name>/. Returns files written, -1 = everything was unpacked instead. */
    suspend fun downloadZipEntries(item: Item, key: String, wanted: List<ZipFileEntry>): Int {
        if (wanted.isEmpty() || zipDl?.finished == false) return 0
        val byPart = HashMap<Int, Pair<Int, Long>>()           // part number -> (file id, size)
        val msgs = item.messages.mapNotNull { m -> parseContent(m.d("content") ?: return@mapNotNull null).let { p -> p.file?.let { f -> Triple(f, p.name ?: "", p.size) } } }
        for ((fid, name, size) in msgs) Regex(""" \(Teil (\d+) von \d+\)""".trim()).find(name)?.let { byPart[it.groupValues[1].toInt()] = fid to size }
        if (msgs.size == 1) byPart[1] = msgs[0].first to msgs[0].third
        if (byPart.isEmpty() || byPart.size != msgs.size) { zipDl = ZipDl(tr("Lade und entpacke alle Teile …")); val n = unpackZipToDownloads(item); zipDl = ZipDl(tr("Fertig"), 1f, true); return if (n >= 0) n else -1 }
        loading = true
        zipDl = ZipDl(tr("Starte …"))
        val temp = ArrayList<Int>()
        var ok = false
        try {
            val assign = HashMap<Int, MutableList<String>>()
            val unknown = ArrayList<String>()
            for (e in wanted) { val p = e.part; if (p != null && p in byPart) assign.getOrPut(p) { ArrayList() } += e.path else unknown += e.path }
            run {
                val need = (if (unknown.isEmpty()) assign.keys else byPart.keys).sumOf { byPart[it]?.second ?: 0L }
                if (!confirmBig(need, wanted.sumOf { it.size })) { zipDl = null; loading = false; return 0 }
            }
            val fetched = HashMap<Int, String>()
            var done = 0
            var base = 0f; var span = 1f; var label = ""
            suspend fun fetch(p: Int, total: Int): String? {
                fetched[p]?.let { return it }
                val (fid, size) = byPart[p] ?: return null
                val lab = label.ifEmpty { tr("Lade ZIP-Teil {0} ({1} von {2})", p, done + 1, total) }
                val b = base; val s = span
                val poll = scope.launch {
                    while (true) {
                        val r = TdClient.call(req("@type" to "getFile", "file_id" to fid))
                        val got = r.d("local")?.i("downloaded_size") ?: 0L
                        val f = if (size > 0) minOf(got.toFloat() / size, 1f) else 0f
                        zipDl = ZipDl("$lab · ${(f * 100).toInt()} %", b + s * f * 0.9f)
                        delay(400)
                    }
                }
                if (!wasLocal(fid)) temp += fid
                val pth = path(fid)
                poll.cancel()
                if (pth != null) { fetched[p] = pth; done++ }
                return pth
            }
            if (unknown.isNotEmpty()) {
                for (p in byPart.keys.sorted()) {
                    if (unknown.isEmpty()) break
                    label = tr("Suche die Datei in ZIP-Teil {0} von {1}", p, byPart.size); base = 0f; span = 0f
                    val lp = fetch(p, byPart.size) ?: run { error = tr("ZIP-Teil {0} konnte nicht geladen werden.", p); return 0 }
                    val names = kotlinx.coroutines.withContext(Dispatchers.IO) { runCatching { java.util.zip.ZipFile(File(lp)).use { z -> z.entries().asSequence().map { it.name }.toSet() } }.getOrDefault(emptySet()) }
                    val hit = unknown.filter { it in names }
                    if (hit.isNotEmpty()) { assign.getOrPut(p) { ArrayList() } += hit; unknown.removeAll(hit.toSet()) }
                }
                if (unknown.isNotEmpty()) { error = tr("{0} Datei(en) wurden in keinem ZIP-Teil gefunden.", unknown.size); return 0 }
            }
            var count = 0
            label = ""
            val total = assign.size
            var step = 0
            for (p in assign.keys.sorted()) {
                step++
                base = (step - 1).toFloat() / total; span = 1f / total
                val lp = fetch(p, total) ?: run { error = tr("ZIP-Teil {0} konnte nicht geladen werden.", p); return count }
                zipDl = ZipDl(tr("Entpacke aus ZIP-Teil {0} ({1} von {2})", p, step, total), base + 0.9f / total)
                kotlinx.coroutines.withContext(Dispatchers.IO) {
                    java.util.zip.ZipFile(File(lp)).use { z ->
                        for (name in assign[p]!!) {
                            val e = z.getEntry(name) ?: continue
                            if (name.contains("..")) continue
                            val rel = name.substringBeforeLast('/', "")
                            val values = android.content.ContentValues().apply {
                                put(android.provider.MediaStore.Downloads.DISPLAY_NAME, name.substringAfterLast('/'))
                                put(android.provider.MediaStore.Downloads.RELATIVE_PATH, android.os.Environment.DIRECTORY_DOWNLOADS + "/" + key.replace('/', '-') + (if (rel.isEmpty()) "" else "/$rel"))
                            }
                            app.contentResolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)?.let { uri ->
                                app.contentResolver.openOutputStream(uri)?.use { out -> z.getInputStream(e).use { it.copyTo(out) } }
                                count++
                            }
                        }
                    }
                }
            }
            ok = true
            zipDl = ZipDl(tr("{0} Datei(en) in „Downloads/{1}“ gespeichert", count, key.replace('/', '-')), 1f, true)
            return count
        } finally {
            loading = false
            release(temp)
            if (!ok && !bigDeclined) zipDl = ZipDl(error ?: tr("Nicht abgeschlossen"), null, true, true)
        }
    }

    // ================= ZIP index (written by the Mac app when it uploads a folder as ZIP) =================

    class ZipFileEntry(val path: String, val size: Long, val part: Int? = null)
    private val zipCache = HashMap<String, List<ZipFileEntry>>()

    fun isZip(item: Item): Boolean {
        val ext = (item.fileName ?: "").substringAfterLast('.', "").lowercase()
        return ext == "zip" || (ext.length == 3 && ext[0] == 'z' && ext.drop(1).toIntOrNull() != null)
    }

    /** Content list of a ZIP, or null when no index exists (only ZIPs uploaded with the Mac app have one). */
    suspend fun zipContents(item: Item): List<ZipFileEntry>? {
        val fn = item.fileName ?: return null
        val key = fn.substringBeforeLast('.').replace(Regex(""" \(Teil \d+ von \d+\)$"""), "")
        val ck = "${item.chatId}|$key"
        zipCache[ck]?.let { return it }
        val sc = chats.entries.firstOrNull { it.value.s("title") == SETTINGS_TITLE && isManaged(it.value) }?.key ?: return null
        val marker = "TELEFILES-ZIPINDEX|${item.chatId}|$key"
        var from = 0L
        for (page in 0 until 30) {
            val r = TdClient.call(req("@type" to "getChatHistory", "chat_id" to sc, "from_message_id" to from, "offset" to 0, "limit" to 100, "only_local" to offlineNow))
            val msgs = r.a("messages")
            if (r.type == "error" || msgs.isEmpty()) break
            for (m in msgs) {
                val c = m.d("content") ?: continue
                if (c.d("caption")?.s("text") != marker) continue
                val fid = c.d("document")?.d("document")?.i("id")?.toInt() ?: continue
                val p = path(fid) ?: continue
                val arr = runCatching { org.json.JSONArray(File(p).readText()) }.getOrNull() ?: continue
                val list = (0 until arr.length()).map { i -> arr.getJSONObject(i).let { ZipFileEntry(it.getString("path"), it.optLong("size"), it.optInt("part", -1).takeIf { p -> p > 0 }) } }
                zipCache[ck] = list
                return list
            }
            from = msgs.last().i("id")
        }
        return null
    }

    // ---- Housekeeping (at most every 12 hours) ----
    suspend fun maintainIfDue() {
        if (!onWifi()) { wifiWanted = true; return }        // housekeeping only in WLAN
        val last = prefs.getLong("last_cleanup", 0L)
        if (System.currentTimeMillis() - last < 12 * 3600_000L) return
        if (uploads.isNotEmpty()) return
        cleanSettingsChannel(); reconcileIndex(); pruneSettings(); purgeTrashedFolders()
        prefs.edit().putLong("last_cleanup", System.currentTimeMillis()).apply()
    }

    /** Settings channel: only the newest settings message, snapshot and table of contents per ZIP are kept. */
    private suspend fun cleanSettingsChannel() {
        val sc = chats.entries.firstOrNull { it.value.s("title") == SETTINGS_TITLE && isManaged(it.value) }?.key ?: return
        val all = ArrayList<J>()
        var from = 0L
        for (page in 0 until 100) {
            val r = TdClient.call(req("@type" to "getChatHistory", "chat_id" to sc, "from_message_id" to from, "offset" to 0, "limit" to 100, "only_local" to offlineNow))
            if (r.type == "error") return
            val msgs = r.a("messages")
            if (msgs.isEmpty()) break
            all += msgs; from = msgs.last().i("id")
        }
        val doomed = ArrayList<Long>()
        var settings = false; var snap = false; var tmap = false
        val idx = HashSet<String>()
        for (m in all) {
            val c = m.d("content")
            val t = c?.d("text")?.s("text")
            if (t != null && t.startsWith(SETTINGS_MARKER)) { if (settings) doomed += m.i("id") else settings = true; continue }
            val cap = c?.d("caption")?.s("text") ?: continue
            if (cap.startsWith("TELEFILES-TRASHMAP")) { if (tmap) doomed += m.i("id") else tmap = true }
            else if (cap.startsWith("TELEFILES-INDEX")) { if (snap) doomed += m.i("id") else snap = true }
            else if (cap.startsWith("TELEFILES-ZIPINDEX|") && !idx.add(cap)) doomed += m.i("id")
        }
        doomed.chunked(100).forEach { TdClient.call(req("@type" to "deleteMessages", "chat_id" to sc, "message_ids" to it, "revoke" to true)) }
    }

    /** Search index: drops entries of messages that were deleted elsewhere. */
    private suspend fun reconcileIndex() {
        loadIndex()
        val byChat = sIndex.values.groupBy { it.chat }
        var removed = false
        for ((chat, list) in byChat) {
            if (chats[chat] == null) { if (folders.size > 1) { list.forEach { sIndex.remove("${it.chat}-${it.msg}") }; removed = true }; continue }
            for (part in list.chunked(100)) {
                val r = TdClient.call(req("@type" to "getMessages", "chat_id" to chat, "message_ids" to part.map { it.msg }))
                if (r.type != "messages") continue
                val found = r.a("messages").map { it.i("id") }.toSet()
                part.filter { it.msg !in found }.forEach { sIndex.remove("${it.chat}-${it.msg}"); removed = true }
                kotlinx.coroutines.delay(150)
            }
        }
        if (removed) scheduleIndexSave()
    }

    /** Hidden/color settings of folders that no longer exist. */
    private fun pruneSettings() {
        if (folders.size <= 1 || chats.isEmpty()) return
        val gone = settingsT.keys.filter { chats[it] == null && folders.none { f -> f.id == it } }
        if (gone.isEmpty()) return
        gone.forEach { settingsT.remove(it) }
        trashedFolders = trashedFolders - gone.toSet(); saveTrashed(); hidden = hidden - gone.toSet(); folderColorIdx = folderColorIdx - gone.toSet()
        saveStamps(); saveColors()
        prefs.edit().putStringSet("hidden", hidden.map { it.toString() }.toSet()).apply()
    }

    /** Opens the message in the official Telegram app (works for channels, i.e. every folder except Saved Messages). */
    fun openInTelegram(ctx: Context, item: Item) {
        scope.launch {
            val id = item.messageIds.firstOrNull() ?: return@launch
            val link: String
            val type = chats[item.chatId]?.d("type")
            if (item.chatId == myUserId) {
                // Saved Messages have no web link; Telegram's own deep link jumps to the message in your own chat.
                link = "tg://openmessage?user_id=${item.chatId}&message_id=${id shr 20}"
            } else if (type?.type == "chatTypePrivate" || type?.type == "chatTypeSecret") {
                // a chat with a person has no message link either: open the chat with that person at the message
                link = "tg://openmessage?user_id=${type.i("user_id")}&message_id=${id shr 20}"
            } else if (type?.type == "chatTypeBasicGroup") {
                link = "tg://openmessage?chat_id=${type.i("basic_group_id")}&message_id=${id shr 20}"
            } else {
                val r = TdClient.call(req("@type" to "getMessageLink", "chat_id" to item.chatId, "message_id" to id, "for_album" to false, "for_comment" to false))
                val l = r.s("link")
                if (r.type == "error" || l.isNullOrEmpty()) {
                    val sg = type?.i("supergroup_id") ?: 0L
                    if (sg == 0L) { error = tr("Link nicht möglich: {0}", r.s("message")); return@launch }
                    link = "tg://privatepost?channel=$sg&post=${id shr 20}"
                } else {
                // https://t.me/c/<channel>/<post> would open the browser first; the tg:// form goes straight to the app.
                val m = Regex("""t\.me/c/(\d+)/(?:\d+/)?(\d+)""").find(l)
                link = if (m != null) "tg://privatepost?channel=${m.groupValues[1]}&post=${m.groupValues[2]}" else l
                }
            }
            val base = Intent(Intent.ACTION_VIEW, Uri.parse(link)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val tg = listOf("org.telegram.messenger", "org.telegram.messenger.web", "org.thunderdog.challegram").firstOrNull {
                runCatching { ctx.packageManager.getPackageInfo(it, 0) }.isSuccess
            }
            runCatching { ctx.startActivity(if (tg != null) Intent(base).setPackage(tg) else base) }
                .onFailure { runCatching { ctx.startActivity(base) } }
        }
    }

    /** Files / text shared from another app, waiting for the user to pick a folder. */
    class Share(val uris: List<Uri>, val text: String?)
    var pendingShare by mutableStateOf<Share?>(null)

    fun sendText(chatId: Long, text: String) {
        scope.launch {
            val r = callPatient(req("@type" to "sendMessage", "chat_id" to chatId, "input_message_content" to req(
                "@type" to "inputMessageText", "text" to req("@type" to "formattedText", "text" to text))))
            if (r.type == "error") error = r.s("message") else if (selected?.id == chatId) loadItems(selected!!)
        }
    }

    fun upload(uris: List<Uri>, folderId: Long? = null) {
        val folder = folderId?.let { id -> folders.firstOrNull { it.id == id } } ?: selected ?: return
        scope.launch {
            // all of them into the waiting list first (name and size), so the bar knows the whole amount from the start
            val named = uris.map { u ->
                var name = tr("Datei"); var size = 0L
                app.contentResolver.query(u, null, null, null, null)?.use { c ->
                    val i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME); val s = c.getColumnIndex(OpenableColumns.SIZE)
                    if (c.moveToFirst()) { if (i >= 0) name = c.getString(i); if (s >= 0) size = c.getLong(s) }
                }
                Triple(u, name, size)
            }
            enqueue(named.map { Waiting(it.first.toString(), it.second, it.third) })
            for ((u, name, _) in named) sendUri(u, name, folder.id)
        }
    }

    /** Files that are being sent to Telegram right now, with their progress. */
    data class Upl(val id: Long, val name: String, val fileId: Int, val chatId: Long, val size: Long, val uploaded: Long = 0, val failure: String? = null, val path: String? = null)   // path: the copy on the phone (it can be opened while it is sent)
    var uploads by mutableStateOf<List<Upl>>(emptyList())
    /** Bytes of finished uploads and start time of the current upload run (for speed / time display). */
    var uploadDone by mutableStateOf(0L)
    var uploadStart by mutableStateOf(0L)
    /** For the ZIP optimizer: register a message that is being sent so that the upload bar and the progress poll see it. */
    fun trackSent(m: J) {
        val d = m.d("content")?.d("document")
        addUpload(Upl(m.i("id"), d?.s("file_name") ?: "ZIP", d?.d("document")?.i("id")?.toInt() ?: 0, m.i("chat_id"), d?.d("document")?.i("size") ?: 0L, path = d?.d("document")?.d("local")?.s("path")?.takeIf { it.isNotEmpty() }))
    }
    /** For the ZIP optimizer: the old messages go to the Papierkorb once the new ones are safely uploaded. */
    suspend fun trashMessages(chatId: Long, msgs: List<J>): Boolean {
        val first = parseContent(msgs.first().d("content") ?: J())
        return moveToTrash(Item("zipopt", chatId, msgs, false, first.name ?: "ZIP", "", "", msgs.first().i("date"), "archive", null, null, first.name, 0L, null))
    }
    private fun addUpload(u: Upl) {
        if (uploads.none { it.failure == null } && waiting.isEmpty() && uploadDoneCount == 0) { uploadDone = 0; uploadStart = System.currentTimeMillis() }
        uploads = uploads + u
    }
    /** Files waiting for their turn (uploads run one after the other); the bar counts them in, so percent and time are for everything. */
    data class Waiting(val key: String, val name: String, val size: Long)
    var waiting by mutableStateOf<List<Waiting>>(emptyList())
    var uploadDoneCount by mutableStateOf(0)
    fun enqueue(list: List<Waiting>) {
        if (waiting.isEmpty() && uploads.none { it.failure == null }) { uploadDone = 0; uploadDoneCount = 0; uploadStart = System.currentTimeMillis(); BigFiles.forAll = null }
        waiting = waiting + list.filter { w -> waiting.none { it.key == w.key } }
    }
    fun dequeue(key: String) { waiting = waiting.filter { it.key != key } }
    /** One file at a time: waits until the one before is completely sent. */
    private suspend fun waitTurn() { var n = 0; while (uploads.any { it.failure == null } && n < 7200) { kotlinx.coroutines.delay(500); n++ } }

    /** Told when you delete files here (chat, message ids): a linked phone folder deletes its copy too. */
    val deleteListeners = java.util.concurrent.CopyOnWriteArrayList<(Long, List<Long>) -> Unit>()
    fun delete(item: Item, fromSync: Boolean = false) {
        scope.launch {
            val trash = trashChatId()
            if (trash != item.chatId) {
                // Deleted entries wait 30 days in the "Papierkorb" channel (the Mac removes its local copy when it syncs).
                if (moveToTrash(item)) {
                    items = items.filter { it.id != item.id }
                    if (!fromSync) deleteListeners.forEach { l -> runCatching { l(item.chatId, item.messageIds) } }
                }
                return@launch
            }
            val r = TdClient.call(req("@type" to "deleteMessages", "chat_id" to item.chatId, "message_ids" to item.messageIds, "revoke" to true))
            if (r.type == "error") error = tr("Löschen nicht möglich: {0}", r.s("message")) else { shiftBytes(itemBytes(item), item.chatId, null); items = items.filter { it.id != item.id } }
        }
    }

    // ================= Papierkorb =================

    /** All Papierkorb channels (normally one); the oldest (largest id, as channel ids are negative) is the one every device uses. */
    fun trashChatIds(): List<Long> = chats.entries.filter { it.value.s("title") == "Papierkorb" && isManaged(it.value) }.map { it.key }.sortedDescending()
    fun trashChatId(): Long? = trashChatIds().firstOrNull()

    /** Two devices can each have created a Papierkorb: move the entries of the extra ones into the main one. */
    private suspend fun mergeTrashDuplicates() {
        val ids = trashChatIds(); val main = ids.firstOrNull() ?: return
        for (dup in ids.drop(1)) {
            val mv = ArrayList<Long>(); var from = 0L
            for (page in 0 until 200) {
                val r = TdClient.call(req("@type" to "getChatHistory", "chat_id" to dup, "from_message_id" to from, "offset" to 0, "limit" to 100, "only_local" to false))
                val msgs = r.a("messages")
                if (r.type == "error" || msgs.isEmpty()) break
                mv += msgs.filter { (it.d("content")?.type ?: "") !in undeletable && !(it.d("content")?.d("text")?.s("text") ?: "").startsWith(TRASHMAP) }.map { it.i("id") }
                from = msgs.last().i("id")
            }
            for (part in mv.chunked(100)) {
                val r = TdClient.call(req("@type" to "forwardMessages", "chat_id" to main, "from_chat_id" to dup, "message_ids" to part, "send_copy" to true, "remove_caption" to false))
                if (r.type == "error" || r.a("messages").isEmpty()) return
                TdClient.call(req("@type" to "deleteMessages", "chat_id" to dup, "message_ids" to part, "revoke" to true))
            }
        }
    }

    private suspend fun moveToTrash(item: Item): Boolean {
        var trash = trashChatId()
        if (trash == null) {
            val r = TdClient.call(req("@type" to "createNewSupergroupChat", "title" to "Papierkorb", "is_channel" to true,
                "description" to "Gelöschte Dateien von Telefiles. Einträge werden nach 30 Tagen automatisch endgültig gelöscht."))
            if (r.type == "error") { error = tr("Papierkorb nicht möglich: {0}", r.s("message")); return false }
            chats[r.i("id")] = r
            trash = r.i("id")
            TdClient.call(req("@type" to "addChatToList", "chat_id" to r.i("id"), "chat_list" to req("@type" to "chatListArchive")))
            scanFolders()
        }
        val forwarded = item.messages.first().let { it.has("forward_info") && !it.isNull("forward_info") }
        val r = TdClient.call(req("@type" to "forwardMessages", "chat_id" to trash, "from_chat_id" to item.chatId,
            "message_ids" to item.messageIds, "send_copy" to !forwarded, "remove_caption" to false))
        if (r.type == "error") { error = tr("In den Papierkorb nicht möglich: {0}", r.s("message")); return false }
        val new = r.a("messages").map { it.i("id") }
        if (new.isEmpty()) { error = tr("In den Papierkorb nicht möglich (Telegram hat nichts kopiert)."); return false }
        shiftBytes(bytesOf(r.a("messages")), item.chatId, trash)
        for (m in r.a("messages")) { if (m.has("sending_state") && !m.isNull("sending_state")) pendingTrashOrigin[m.i("id")] = item.chatId else recordTrashOrigin(m.i("id"), item.chatId) }
        deleteAfterSend(new, item.chatId, item.messageIds)
        return true
    }

    /** Entries of the Papierkorb that this phone still has stored but that are gone in Telegram (emptied or restored on another device): asked
     *  from Telegram's own search, and only those that Telegram does not know any more are removed from the phone (deleting a message that is
     *  already gone from Telegram only cleans the phone's copy). Anything that cannot be checked for certain stays. */
    private var trashChecked = 0L
    suspend fun reconcileTrash(force: Boolean = false): Int {
        val t = trashChatId() ?: return 0
        if (offlineNow) return 0
        if (!force && System.currentTimeMillis() - trashChecked < 10 * 60_000) return 0
        trashChecked = System.currentTimeMillis()
        val kinds = mapOf("searchMessagesFilterDocument" to "messageDocument", "searchMessagesFilterPhoto" to "messagePhoto", "searchMessagesFilterVideo" to "messageVideo",
            "searchMessagesFilterAudio" to "messageAudio", "searchMessagesFilterVoiceNote" to "messageVoiceNote", "searchMessagesFilterVideoNote" to "messageVideoNote", "searchMessagesFilterAnimation" to "messageAnimation")
        val server = HashSet<Long>()
        for ((filter, _) in kinds) {
            var from = 0L; var pages = 0
            while (pages < 300) {
                val r = TdClient.call(req("@type" to "searchChatMessages", "chat_id" to t, "query" to "", "from_message_id" to from, "offset" to 0, "limit" to 100, "filter" to req("@type" to filter)))
                if (r.type == "error") return 0          // not sure: change nothing
                val ms = r.a("messages"); if (ms.isEmpty()) break
                ms.forEach { server.add(it.i("id")) }
                val next = r.i("next_from_message_id"); if (next == 0L || next == from) break
                from = next; pages++
            }
            if (pages >= 300) return 0
        }
        if (server.isEmpty()) return 0          // Telegram's search found nothing at all: more likely a failed search than an empty Papierkorb – change nothing
        val now = System.currentTimeMillis() / 1000
        val stale = ArrayList<Long>(); var from = 0L; var pg = 0
        while (pg < 200) {
            val r = TdClient.call(req("@type" to "getChatHistory", "chat_id" to t, "from_message_id" to from, "offset" to 0, "limit" to 100, "only_local" to true))
            val ms = r.a("messages"); if (r.type == "error" || ms.isEmpty()) break
            for (m in ms) {
                val type = m.d("content")?.type ?: ""
                if (type !in kinds.values) continue
                if (m.has("sending_state") && !m.isNull("sending_state")) continue
                if (now - m.i("date") < 600) continue          // just put there: Telegram's search may not know it yet
                if (m.i("id") !in server) stale.add(m.i("id"))
            }
            from = ms.last().i("id"); pg++
        }
        if (stale.isEmpty()) return 0
        dlLog("Papierkorb: ${stale.size} Einträge sind bei Telegram nicht mehr da und werden auf dem Handy bereinigt")
        stale.chunked(100).forEach { TdClient.call(req("@type" to "deleteMessages", "chat_id" to t, "message_ids" to it, "revoke" to true)) }
        return stale.size
    }

    /// Entries older than 30 days (counted from the day they were deleted) are removed for good.
    private suspend fun purgeTrash() {
        mergeTrashDuplicates()
        val t = trashChatId() ?: return
        val limit = System.currentTimeMillis() / 1000 - 30L * 86400
        val old = ArrayList<Long>(); val allIds = ArrayList<Long>()
        var from = 0L
        for (page in 0 until 100) {
            val r = TdClient.call(req("@type" to "getChatHistory", "chat_id" to t, "from_message_id" to from, "offset" to 0, "limit" to 100, "only_local" to offlineNow))
            val msgs = r.a("messages")
            if (r.type == "error" || msgs.isEmpty()) break
            old += msgs.filter { it.i("date") < limit }.map { it.i("id") }
            allIds += msgs.map { it.i("id") }
            from = msgs.last().i("id")
        }
        if (allIds.isNotEmpty() && trashOrigins.keys.any { it !in allIds }) { trashOrigins.keys.retainAll(allIds.toSet()); saveTrashOrigins(); scheduleTrashMapUpload() }
        old.chunked(100).forEach { TdClient.call(req("@type" to "deleteMessages", "chat_id" to t, "message_ids" to it, "revoke" to true)) }
    }

    // ---- Papierkorb: original folder of every entry, restore, empty ----
    private val trashOrigins: HashMap<Long, Long> by lazy {
        HashMap<Long, Long>().also { m -> (prefs.getStringSet("trash_origins", emptySet()) ?: emptySet()).forEach { e -> e.split(":").let { p -> if (p.size == 2) { val a = p[0].toLongOrNull(); val b = p[1].toLongOrNull(); if (a != null && b != null) m[a] = b } } } }
    }
    private val pendingTrashOrigin = HashMap<Long, Long>()
    private var trashMapJob: Job? = null
    private const val TRASHMAP = "TELEFILES-TRASHMAP v1"

    private fun saveTrashOrigins() = prefs.edit().putStringSet("trash_origins", trashOrigins.map { "${it.key}:${it.value}" }.toSet()).apply()
    private fun recordTrashOrigin(msg: Long, origin: Long) {
        if (msg == 0L || trashOrigins[msg] == origin) return
        trashOrigins[msg] = origin; saveTrashOrigins(); scheduleTrashMapUpload()
    }
    private fun scheduleTrashMapUpload() {
        trashMapJob?.cancel()
        trashMapJob = scope.launch { delay(6000); uploadTrashMap() }
    }
    private suspend fun trashMapMessages(sc: Long): List<J> {
        val out = ArrayList<J>()
        var from = 0L
        for (page in 0 until 60) {
            val r = TdClient.call(req("@type" to "getChatHistory", "chat_id" to sc, "from_message_id" to from, "offset" to 0, "limit" to 100, "only_local" to offlineNow))
            val msgs = r.a("messages")
            if (r.type == "error" || msgs.isEmpty()) break
            out += msgs.filter { (it.d("content")?.d("caption")?.s("text") ?: "").startsWith(TRASHMAP) }
            from = msgs.last().i("id")
        }
        return out
    }
    private suspend fun uploadTrashMap() {
        val sc = chats.entries.firstOrNull { it.value.s("title") == SETTINGS_TITLE && isManaged(it.value) }?.key ?: return
        val old = trashMapMessages(sc)
        val m = org.json.JSONObject(); trashOrigins.forEach { (k, v) -> m.put(k.toString(), v.toString()) }
        val f = File(app.cacheDir, "trash-map.json")
        kotlinx.coroutines.withContext(Dispatchers.IO) { f.writeText(org.json.JSONObject().put("m", m).toString()) }
        val r = TdClient.call(req("@type" to "sendMessage", "chat_id" to sc, "input_message_content" to req(
            "@type" to "inputMessageDocument",
            "document" to req("@type" to "inputDocument", "document" to req("@type" to "inputFileLocal", "path" to f.path), "disable_content_type_detection" to true),
            "caption" to req("@type" to "formattedText", "text" to TRASHMAP))))
        if (r.type != "error" && old.isNotEmpty()) TdClient.call(req("@type" to "deleteMessages", "chat_id" to sc, "message_ids" to old.map { it.i("id") }, "revoke" to true))
    }
    suspend fun loadTrashMap() {
        val sc = chats.entries.firstOrNull { it.value.s("title") == SETTINGS_TITLE && isManaged(it.value) }?.key ?: return
        val newest = trashMapMessages(sc).firstOrNull() ?: return
        val fid = newest.d("content")?.d("document")?.d("document")?.i("id")?.toInt() ?: return
        val p = path(fid) ?: return
        val o = runCatching { org.json.JSONObject(File(p).readText()).optJSONObject("m") }.getOrNull() ?: return
        var changed = false
        for (k in o.keys()) { val a = k.toLongOrNull(); val b = o.optString(k).toLongOrNull(); if (a != null && b != null && a !in trashOrigins) { trashOrigins[a] = b; changed = true } }
        if (changed) saveTrashOrigins()
    }
    fun trashOriginOf(item: Item): Folder? {
        for (m in item.messageIds) { val o = trashOrigins[m] ?: continue; folders.firstOrNull { it.id == o }?.let { return it } }
        return null
    }

    /** Puts entries back into their original folders (unknown or deleted folders: Gespeicherte Nachrichten). */
    class RestoredNote(val text: String, val target: Folder)
    /** Shown briefly after something came back from the Papierkorb: where it landed, with a button to go there. */
    var restoredNote by mutableStateOf<RestoredNote?>(null)

    fun restoreFromTrash(list: List<Item>) {
        val trash = trashChatId() ?: return
        scope.launch {
            val root = folders.firstOrNull { it.isSaved } ?: return@launch
            var fallback = 0
            val landed = LinkedHashMap<Long, Folder>()
            val dels = ArrayList<Long>(); val temps = ArrayList<Long>()
            for (item in list.filter { it.chatId == trash }) {
                val target = trashOriginOf(item) ?: run { fallback++; root }
                val ids = item.messageIds
                val forwarded = item.messages.first().let { it.has("forward_info") && !it.isNull("forward_info") }
                val r = TdClient.call(req("@type" to "forwardMessages", "chat_id" to target.id, "from_chat_id" to trash,
                    "message_ids" to ids, "send_copy" to !forwarded, "remove_caption" to false))
                val new = r.a("messages").map { it.i("id") }
                if (r.type == "error" || new.size < ids.size) { error = tr("Wiederherstellen nicht möglich: {0}", r.s("message") ?: tr("Telegram hat nicht alles kopiert")); continue }
                temps += new; dels += ids
                shiftBytes(bytesOf(r.a("messages")), trash, target.id)
                landed[target.id] = target
                ids.forEach { trashOrigins.remove(it) }
            }
            saveTrashOrigins(); scheduleTrashMapUpload()
            if (dels.isNotEmpty()) deleteAfterSend(temps, trash, dels)
            landed.values.firstOrNull()?.let { t ->
                restoredNote = RestoredNote(if (landed.size == 1) tr("Wiederhergestellt in: {0}", pathName(t)) else tr("Wiederhergestellt in {0} Ordnern, zum Beispiel: {1}", landed.size, pathName(t)), t)
            }
            if (fallback > 0) error = tr("{0} Eintrag/Einträge: Ursprungsordner unbekannt oder gelöscht, in „Meine Dateien“ wiederhergestellt.", fallback)
        }
    }

    fun emptyTrash() {
        val t = trashChatId() ?: return
        scope.launch {
            loading = true
            mergeTrashDuplicates()
            val ids = ArrayList<Long>()
            var from = 0L
            for (page in 0 until 200) {
                val r = TdClient.call(req("@type" to "getChatHistory", "chat_id" to t, "from_message_id" to from, "offset" to 0, "limit" to 100, "only_local" to offlineNow))
                val msgs = r.a("messages")
                if (r.type == "error" || msgs.isEmpty()) break
                ids += msgs.map { it.i("id") }
                from = msgs.last().i("id")
            }
            for (chunk in ids.chunked(100)) {
                val r = TdClient.call(req("@type" to "deleteMessages", "chat_id" to t, "message_ids" to chunk, "revoke" to true))
                if (r.type == "error") { error = tr("Papierkorb leeren nicht möglich: {0}", r.s("message")); break }
            }
            trashOrigins.clear(); saveTrashOrigins(); scheduleTrashMapUpload(); noteFolderBytes(t, 0L)
            for (f in trashedRoots()) hardDeleteFolder(f)
            loading = false
            selected?.let { if (it.id == t) loadItems(it) }
        }
    }

    // ================= Shared / hidden / sorting =================

    private suspend fun loadSharedFlags(ids: List<Long>) {
        val shared = HashSet<Long>()
        for (id in ids) {
            val sg = chats[id]?.d("type")?.i("supergroup_id") ?: continue
            val r = TdClient.call(req("@type" to "getSupergroupFullInfo", "supergroup_id" to sg))
            if (r.type == "error") { if ((r.s("message") ?: "").contains("Too Many")) break; if (id in sharedIds) shared.add(id); continue }
            if (r.i("administrator_count") > 1) shared.add(id)
        }
        sharedIds = shared
        prefs.edit().putStringSet("shared", shared.map { it.toString() }.toSet()).apply()
    }

    class Contact(val id: Long, val name: String)

    /** Telegram contacts (real people, no bots) for the share dialog. */
    suspend fun loadContacts(): List<Contact> {
        val r = TdClient.call(req("@type" to "getContacts"))
        val ids = r.optJSONArray("user_ids")?.let { arr -> (0 until arr.length()).map { arr.getLong(it) } } ?: emptyList()
        val out = ArrayList<Contact>()
        for (id in ids.take(500)) {
            val u = TdClient.call(req("@type" to "getUser", "user_id" to id))
            if (u.type == "error" || u.d("type")?.type != "userTypeRegular") continue
            val name = listOf(u.s("first_name") ?: "", u.s("last_name") ?: "").filter { it.isNotBlank() }.joinToString(" ")
            val un = u.d("usernames")?.optJSONArray("active_usernames")?.optString(0)?.takeIf { it.isNotEmpty() }?.let { "@$it" }
            out += Contact(id, name.ifBlank { un ?: tr("Unbekannt") } + (if (name.isNotBlank() && un != null) "  ·  $un" else ""))
        }
        return out.sortedBy { it.name.lowercase() }
    }

    /**
     * Shares a folder: the person becomes an administrator who may add, edit and delete posts, but cannot change the folder itself,
     * add admins or delete the channel. Returns null on success, otherwise a readable error (and an invite link as a fallback).
     */
    /** role: "owner", "full" (add, edit, delete), "add" (only add), "view" (only see). */
    class Member(val id: Long, val name: String, val owner: Boolean, val role: String = "full")
    /** Who has a folder: its admins (people it is shared with) and anyone else in the channel; you yourself are left out. */
    suspend fun folderMembers(chatId: Long): List<Member> {
        val sg = chats[chatId]?.d("type")?.i("supergroup_id") ?: return emptyList()
        val seen = LinkedHashMap<Long, Boolean>()
        for (x in TdClient.call(req("@type" to "getChatAdministrators", "chat_id" to chatId)).a("administrators")) seen[x.i("user_id")] = x.b("is_owner")
        val m = TdClient.call(req("@type" to "getSupergroupMembers", "supergroup_id" to sg, "filter" to req("@type" to "supergroupMembersFilterRecent"), "offset" to 0, "limit" to 200))
        for (x in m.a("members")) { val who = x.d("member_id"); if (who?.type == "messageSenderUser") seen.putIfAbsent(who.i("user_id"), false) }
        return seen.filterKeys { it != myUserId && it != 0L }.map { (id, own) -> Member(id, ChatData.userName(id).ifBlank { tr("Unbekannt") }, own, if (own) "owner" else roleOf(chatId, id)) }
    }
    private suspend fun roleOf(chatId: Long, userId: Long): String {
        val st = TdClient.call(req("@type" to "getChatMember", "chat_id" to chatId, "member_id" to req("@type" to "messageSenderUser", "user_id" to userId))).d("status") ?: return "view"
        return when (st.type) {
            "chatMemberStatusCreator" -> "owner"
            "chatMemberStatusAdministrator" -> { val r = st.d("rights"); if (r?.b("can_delete_messages") == true || r?.b("can_edit_messages") == true) "full" else "add" }
            else -> "view"
        }
    }
    /** The Telegram status for a role: "view" is a plain subscriber, "add" an admin who may only post, "full" one who may also edit and delete. */
    private fun statusFor(role: String): J {
        if (role == "view") return req("@type" to "chatMemberStatusMember", "member_until_date" to 0)
        val full = role == "full"
        val rights = req("@type" to "chatAdministratorRights", "can_manage_chat" to true, "can_change_info" to false, "can_post_messages" to true,
            "can_edit_messages" to full, "can_delete_messages" to full, "can_invite_users" to false, "can_restrict_members" to false, "can_pin_messages" to false,
            "can_manage_topics" to false, "can_promote_members" to false, "can_manage_video_chats" to false, "can_post_stories" to false,
            "can_edit_stories" to false, "can_delete_stories" to false, "is_anonymous" to false)
        return req("@type" to "chatMemberStatusAdministrator", "custom_title" to "", "can_be_edited" to false, "rights" to rights)
    }
    /** Changes what someone may do in a folder; null when it worked, otherwise a readable reason. */
    suspend fun setFolderRole(chatId: Long, userId: Long, role: String): String? {
        val r = TdClient.call(req("@type" to "setChatMemberStatus", "chat_id" to chatId, "member_id" to req("@type" to "messageSenderUser", "user_id" to userId), "status" to statusFor(role)))
        return if (r.type == "error") tr("Rechte ändern nicht möglich: {0}", r.s("message") ?: "") else null
    }
    /** Takes a folder away from someone again. */
    suspend fun unshareFolder(chatId: Long, userId: Long): Boolean {
        val r = TdClient.call(req("@type" to "setChatMemberStatus", "chat_id" to chatId, "member_id" to req("@type" to "messageSenderUser", "user_id" to userId), "status" to req("@type" to "chatMemberStatusLeft")))
        return r.type != "error"
    }

    suspend fun shareFolder(chatId: Long, userId: Long, role: String = "full"): Pair<String, String?>? {
        runCatching { ensureMarker(chatId) }
        val member = req("@type" to "messageSenderUser", "user_id" to userId)
        val add = TdClient.call(req("@type" to "addChatMember", "chat_id" to chatId, "user_id" to userId, "forward_limit" to 0))
        val addMsg = add.s("message") ?: ""
        // "only see": being in the channel is enough; otherwise the person becomes an admin with the chosen rights
        val addFailed = add.type == "failedToAddMembers" && add.a("failed_to_add_members").isNotEmpty()
        val r = if (role == "view") when {
            add.type == "error" && addMsg.contains("PARTICIPANT") -> TdClient.call(req("@type" to "setChatMemberStatus", "chat_id" to chatId, "member_id" to member, "status" to statusFor("view")))
            addFailed -> req("@type" to "error", "message" to "PRIVACY")
            else -> add
        } else TdClient.call(req("@type" to "setChatMemberStatus", "chat_id" to chatId, "member_id" to member, "status" to statusFor(role)))
        if (r.type != "error") { sharedIds = sharedIds + chatId; prefs.edit().putStringSet("shared", sharedIds.map { it.toString() }.toSet()).apply(); return null }
        val msg = (if (add.type == "error" && !addMsg.contains("PARTICIPANT")) addMsg else r.s("message") ?: "")
        val link = TdClient.call(req("@type" to "createChatInviteLink", "chat_id" to chatId, "name" to "Telefiles", "expiration_date" to 0, "member_limit" to 0, "creates_join_request" to false)).s("invite_link")
        val human = when {
            msg.contains("PRIVACY") -> tr("Diese Person erlaubt es nicht, dass man sie zu Kanälen hinzufügt.")
            msg.contains("CHAT_ADMIN_REQUIRED") || msg.contains("not enough rights") -> tr("Dafür fehlen dir die Rechte in diesem Ordner.")
            msg.isNotBlank() -> msg
            else -> tr("Das Hinzufügen hat nicht geklappt.")
        }
        return human to link
    }

    fun setHidden(id: Long, hide: Boolean) {
        hidden = if (hide) hidden + id else hidden - id
        prefs.edit().putStringSet("hidden", hidden.map { it.toString() }.toSet()).apply()
        stamp(listOf(id))
        Direct.foldersChanged()          // hidden: Telefiles' key and addresses leave that channel at once
    }

    fun sortOf(folderId: Long, list: List<Item>? = null): Pair<String, Boolean> {
        // a folder with only long audio (podcasts) is sorted by listening state by itself, until you choose another order
        // (an order chosen before listening state existed does not count: only a choice made since then keeps a podcast folder from it)
        if (!prefs.getBoolean("sortchosen.$folderId", false) && isPodcastFolder(list ?: if (selected?.id == folderId) items else emptyList())) return "listen" to false
        val v = (prefs.getString("sort.$folderId", "date|desc") ?: "date|desc").split('|')
        return v[0] to (v.getOrNull(1) != "desc")
    }

    // ================= Podcasts: listening state =================

    /** The id of the audio file that is the same on every device (the key of [Waves]). */
    fun audioKey(item: Item): String? {
        if (item.isPost || !Waves.isAudio(item)) return null
        val c = item.messages.firstOrNull()?.d("content") ?: return null
        return (c.d("audio")?.d("audio") ?: c.d("document")?.d("document") ?: c.d("voice_note")?.d("voice"))?.d("remote")?.s("unique_id")?.takeIf { it.isNotEmpty() }
    }
    /** Length in ms: from the message, otherwise what the player found out. */
    fun audioLength(item: Item): Long {
        val c = item.messages.firstOrNull()?.d("content")
        val s = c?.d("audio")?.i("duration") ?: c?.d("voice_note")?.i("duration") ?: 0L
        return if (s > 0) s * 1000 else Waves.lengthOf(audioKey(item))
    }
    fun listenOf(item: Item): Waves.Listen? = audioKey(item)?.let { Waves.listen(it) }
    /** Any audio or video file (not only podcasts): the key under which its place is kept. */
    fun mediaKey(item: Item): String? {
        if (item.isPost) return null
        val c = item.messages.firstOrNull()?.d("content") ?: return null
        val f = c.d("audio")?.d("audio") ?: c.d("video")?.d("video") ?: c.d("voice_note")?.d("voice") ?: c.d("video_note")?.d("video")
            ?: c.d("document")?.d("document")?.takeIf { Waves.isAudio(item) || item.symbol == "video" }
        return f?.d("remote")?.s("unique_id")?.takeIf { it.isNotEmpty() }
    }
    fun mediaLength(item: Item): Long {
        val c = item.messages.firstOrNull()?.d("content")
        val s = c?.d("audio")?.i("duration") ?: c?.d("video")?.i("duration") ?: c?.d("voice_note")?.i("duration") ?: c?.d("video_note")?.i("duration") ?: 0L
        return if (s > 0) s * 1000 else Waves.lengthOf(mediaKey(item))
    }
    fun mediaListen(item: Item): Waves.Listen? = mediaKey(item)?.let { Waves.listen(it) }
    /** Podcast-like: audio of 10 minutes or more. An mp3 sent as a file has no length in the message: then its size tells (9 MB ≈ 10 min). */
    fun isLongAudio(item: Item): Boolean {
        if (audioKey(item) == null) return false
        val len = audioLength(item)
        return if (len > 0) len >= 10 * 60_000L else item.size >= 9L * 1024 * 1024
    }
    /** Mostly podcasts (at least 2 of 3 entries; a cover picture or a note beside them does not matter). */
    fun isPodcastFolder(list: List<Item>): Boolean { val n = list.count { isLongAudio(it) }; return n >= 1 && n * 3 >= list.size * 2 }
    /** Started ones first (the one you listened to last at the top), then the ones not started (newest first), the heard ones at the end. */
    fun listenOrder(list: List<Item>): List<Item> {
        val ls = list.associate { it.id to listenOf(it) }
        val started = list.filter { ls[it.id]?.started == true }.sortedByDescending { ls[it.id]!!.last }
        val heard = list.filter { (ls[it.id]?.done ?: 0L) > 0L }.sortedByDescending { ls[it.id]!!.done }
        val rest = list.filter { it !in started && it !in heard }.sortedByDescending { it.dateSec }
        return started + rest + heard
    }
    private val heardTrashing = java.util.Collections.synchronizedSet(HashSet<String>())
    /** Off unless switched on for this folder (podcasts yes, video courses you keep no). */
    fun autoTrashOn(folderId: Long) = prefs.getBoolean("autotrash.$folderId", false)
    const val HEARD_KEEP_DAYS = 5
    /** Days until a heard entry goes into the Papierkorb (null: it does not). */
    fun heardDaysLeft(item: Item): Int? {
        if (!autoTrashOn(item.chatId)) return null
        val done = listenOf(item)?.done ?: return null
        if (done <= 0L) return null
        return Math.ceil((done + HEARD_KEEP_DAYS * 86_400_000L - System.currentTimeMillis()) / 86_400_000.0).toInt().coerceAtLeast(0)
    }
    fun setAutoTrash(folderId: Long, on: Boolean) { prefs.edit().putBoolean("autotrash.$folderId", on).apply(); sortTick++ }
    /** Heard more than 5 days ago: into the Papierkorb (only in folders sorted by listening state, and only while that is switched on). */
    fun trashHeard(folderId: Long) {
        if (!autoTrashOn(folderId) || folderId == trashChatId()) return
        val limit = System.currentTimeMillis() - 5 * 86_400_000L
        items.filter { it.chatId == folderId && it.id !in heardTrashing && (listenOf(it)?.done ?: 0L) in 1 until limit }.forEach { heardTrashing += it.id; delete(it) }
    }

    // ================= Pinned (at the top of their folder; kept on this device) =================
    // read on first use: when Repo is created the app (and its preferences) is not there yet – reading them here crashed the start
    // in their order (the first is at the very top); kept as a list, so they can be put in any order by dragging
    private var pinnedState: androidx.compose.runtime.MutableState<List<String>>? = null
    private fun pinnedRef(): androidx.compose.runtime.MutableState<List<String>> = pinnedState ?: mutableStateOf(runCatching {
        prefs.getString("pinned_list", null)?.let { s -> org.json.JSONArray(s).let { a -> (0 until a.length()).map { a.getString(it) } } }
            ?: prefs.getStringSet("pinned", emptySet())!!.toList()          // from before the order existed
    }.getOrDefault(emptyList())).also { pinnedState = it }
    val pinnedList: List<String> get() = pinnedRef().value
    val pinned: Set<String> get() = pinnedRef().value.toSet()
    fun isPinned(key: String) = key in pinnedRef().value
    /** Place among the pinned (0 = top); not pinned: after all of them. */
    fun pinIndex(key: String): Int = pinnedRef().value.indexOf(key).let { if (it < 0) Int.MAX_VALUE else it }
    private fun savePins() { prefs.edit().putString("pinned_list", org.json.JSONArray(pinnedRef().value).toString()).apply(); Waves.pinsChanged(pinnedRef().value) }
    /** The pins as another device saved them (no new upload). */
    fun applyPins(list: List<String>) { pinnedRef().value = list; prefs.edit().putString("pinned_list", org.json.JSONArray(list).toString()).apply() }
    fun setPinned(keys: Collection<String>, on: Boolean) {
        val r = pinnedRef()
        r.value = if (on) r.value + keys.filter { it !in r.value } else r.value - keys.toSet()
        savePins()
    }
    /** Dragging: the pinned entry [key] takes the place of [target] (the others move up or down). */
    fun movePin(key: String, target: String) {
        val r = pinnedRef(); val l = r.value.toMutableList()
        val from = l.indexOf(key); val to = l.indexOf(target)
        if (from < 0 || to < 0 || from == to) return
        l.removeAt(from); l.add(to, key); r.value = l; savePins()
    }
    fun setSort(folderId: Long, key: String, asc: Boolean) {
        prefs.edit().putString("sort.$folderId", "$key|${if (asc) "asc" else "desc"}").putBoolean("sortchosen.$folderId", true).apply(); sortTick++
    }

    /** File type filter: "all", "image", "video", "audio", "doc", "archive" or "post". */
    var typeFilter by mutableStateOf("all")
    fun typeOf(item: Item): String {
        if (item.isPost) return "post"
        val ext = (item.fileName ?: "").substringAfterLast('.', "").lowercase()
        return when {
            item.symbol == "photo" -> "image"
            item.symbol == "video" -> "video"
            item.symbol == "audio" -> "audio"
            ext in setOf("zip", "rar", "7z", "tar", "gz", "tgz", "bz2", "xz") || (ext.length == 3 && ext[0] == 'z' && ext.drop(1).toIntOrNull() != null) -> "archive"
            item.symbol == "text" -> "post"
            else -> "doc"
        }
    }

    fun visibleItems(): List<Item> {
        val q = searchText.trim()
        val f = selected ?: return if (q.isEmpty()) emptyList() else searchHits.filter { typeFilter == "all" || typeOf(it) == typeFilter }.sortedByDescending { it.dateSec }
        val (key, asc) = sortOf(f.id); sortTick
        val base0 = if (q.isEmpty()) items else (items.filter { tokenMatch(it.title, q) } + searchHits).distinctBy { it.id }
        val base = if (typeFilter == "all") base0 else base0.filter { typeOf(it) == typeFilter }
        val sorted = when (key) {
            "name" -> base.sortedWith { a, b -> naturalCompare(a.title, b.title) }
            "size" -> base.sortedBy { it.size }
            // by file type (extension; posts and notes as "~post"), then by name
            "type" -> base.sortedWith(compareBy({ if (it.isPost || it.fileName == null) "~post" else it.fileName.substringAfterLast('.', "").lowercase().ifEmpty { "~" } }, { it.title.lowercase() }))
            "listen" -> { Waves.rev; listenOrder(base) }
            else -> base.sortedBy { it.dateSec }
        }
        val ordered0 = if (asc || key == "listen") sorted else sorted.reversed()
        // pinned entries stay at the top
        val pins = pinned
        val ordered = ordered0.filter { it.id in pins }.sortedBy { pinIndex(it.id) } + ordered0.filter { it.id !in pins }
        // searching: deleted files (Papierkorb) go to the end
        val tid = trashChatId()
        return if (q.isNotEmpty() && selected?.id != tid) ordered.filter { it.chatId != tid } + ordered.filter { it.chatId == tid } else ordered
    }

    fun visibleChildren(id: Long?): List<Folder> {
        val q = searchText.trim()
        if (q.isNotEmpty())
            return searchRoot()?.let { root -> subtree(root.id) - root.id }.let { inside ->
                folders.filter { !it.isSaved && it.id !in hiddenAll && chats[it.id]?.s("title") != SETTINGS_TITLE && tokenMatch(it.title, q) && (inside == null || it.id in inside) } }
        if (id != null && id == trashChatId()) return trashedRoots()
        return children(id).filter { it.id !in hiddenAll && (q.isEmpty() || tokenMatch(it.title, q)) }.sortedBy { pinIndex("f${it.id}") }
    }

    // ================= Pending sends =================

    private suspend fun deleteAfterSend(temps: List<Long>, chatId: Long, deleteIds: List<Long>) {
        val pending = temps.filter { it != 0L }
        if (pending.isEmpty()) {
            val d = TdClient.call(req("@type" to "deleteMessages", "chat_id" to chatId, "message_ids" to deleteIds, "revoke" to true))
            if (d.type == "error") error = tr("Original nicht gelöscht: {0}", d.s("message"))
            else selected?.let { loadItems(it) }
        } else pendingPublishes.add(Pending(pending.toMutableSet(), chatId, deleteIds))
    }

    private suspend fun finishPending(p: Pending) {
        if (p.deleteIds.isNotEmpty()) {
            val r = TdClient.call(req("@type" to "deleteMessages", "chat_id" to p.chatId, "message_ids" to p.deleteIds, "revoke" to true))
            if (r.type == "error") error = tr("Originale konnten nicht gelöscht werden: {0}", r.s("message"))
        }
        selected?.let { if (it.id == p.chatId) loadItems(it) }
    }

    // ================= Link posts (hierarchy) =================

    private fun scheduleRewrite(folder: Long) {
        val prev = writeChain
        writeChain = scope.launch { prev?.join(); rewriteLinkPost(folder) }
    }

    private suspend fun folderLink(id: Long): String? {
        folderLinks[id]?.let { return it }
        val sg = chats[id]?.d("type")?.i("supergroup_id") ?: return null
        val info = TdClient.call(req("@type" to "getSupergroupFullInfo", "supergroup_id" to sg))
        var link = info.d("invite_link")?.s("invite_link")
        if (link == null && myUserId != 0L) {
            val ex = TdClient.call(req("@type" to "getChatInviteLinks", "chat_id" to id, "creator_user_id" to myUserId,
                "is_revoked" to false, "offset_date" to 0, "offset_invite_link" to "", "limit" to 20))
            link = ex.a("invite_links").firstNotNullOfOrNull { it.s("invite_link") }
        }
        if (link == null) link = TdClient.call(req("@type" to "replacePrimaryChatInviteLink", "chat_id" to id)).s("invite_link")
        link?.let { folderLinks[id] = it; inviteHash(it)?.let { h -> hashIndex[h] = id } }
        return link
    }

    private suspend fun rewriteLinkPost(folder: Long) {
        val kids = (childOrder[folder] ?: emptyList()).mapNotNull { id -> folders.firstOrNull { it.id == id } }
        val sb = StringBuilder()
        val entities = ArrayList<J>()
        for (k in kids) {
            val link = folderLink(k.id) ?: continue
            if (sb.isNotEmpty()) sb.append("\n\n")
            val label = "📁 " + k.title
            entities.add(req("@type" to "textEntity", "offset" to sb.length, "length" to label.length,
                "type" to req("@type" to "textEntityTypeTextUrl", "url" to link)))
            sb.append(label)
        }
        if (sb.isEmpty()) sb.append("📁 Keine Unterordner")
        val text = sb.toString()
        val content = req("@type" to "inputMessageText",
            "text" to req("@type" to "formattedText", "text" to text, "entities" to entities),
            "link_preview_options" to req("@type" to "linkPreviewOptions", "is_disabled" to true))
        val sig = text + "\u0000" + entities.joinToString { it.d("type")?.s("url") ?: "" }
        if (hierarchyMsg[folder] != null && lastPostText[folder] == sig) return
        lastPostText[folder] = sig
        suspend fun sendNew() {
            val r = TdClient.call(req("@type" to "sendMessage", "chat_id" to folder, "input_message_content" to content))
            if (r.type == "error") { error = r.s("message"); return }
            pendingHierarchy[r.i("id")] = folder
            hierarchyMsg.remove(folder)
            for (n in 0 until 100) { if (hierarchyMsg[folder] != null) break; delay(100) }
            pinnedHierarchy.remove(folder)
        }
        val mid = hierarchyMsg[folder]
        if (mid != null) {
            val r = TdClient.call(req("@type" to "editMessageText", "chat_id" to folder, "message_id" to mid, "input_message_content" to content))
            val msg = (r.s("message") ?: "").lowercase()
            if (r.type == "error" && !msg.contains("message_not_modified")) {
                if (msg.contains("edit") || msg.contains("invalid") || msg.contains("not found")) {
                    sendNew()
                    TdClient.call(req("@type" to "deleteMessages", "chat_id" to folder, "message_ids" to listOf(mid), "revoke" to true))
                } else error = r.s("message")
            }
        } else if (kids.isNotEmpty()) sendNew()
        val cur = hierarchyMsg[folder]
        if (cur != null && folder !in pinnedHierarchy) {
            val r = TdClient.call(req("@type" to "pinChatMessage", "chat_id" to folder, "message_id" to cur, "disable_notification" to true, "only_for_self" to false))
            if (r.type != "error") pinnedHierarchy.add(folder)
        }
    }

    // ================= Folder commands =================

    fun canMove(id: Long, to: Long?): Boolean {
        val f = folders.firstOrNull { it.id == id } ?: return false
        if (f.isSaved) return false
        return id != to && !isDescendant(parents, to ?: -1L, id) && parent(id) != to && to != id
    }

    fun moveFolder(id: Long, to: Long?) {
        if (!canMove(id, to)) return
        val old = parent(id)
        if (old != null) childOrder[old] = (childOrder[old] ?: emptyList()) - id
        val p = HashMap(parents)
        if (to != null) { p[id] = to; childOrder[to] = (childOrder[to] ?: emptyList()) + id } else p.remove(id)
        parents = p
        old?.let { scheduleRewrite(it) }
        to?.let { scheduleRewrite(it) }
    }

    fun renameFolder(id: Long, name: String) {
        val n = name.trim(); if (n.isEmpty()) return
        scope.launch {
            val r = TdClient.call(req("@type" to "setChatTitle", "chat_id" to id, "title" to n))
            if (r.type == "error") { error = tr("Umbenennen nicht möglich: {0}", r.s("message")); return@launch }
            chats[id]?.put("title", n)
            folders = folders.map { if (it.id == id) it.copy(title = n) else it }
            if (selected?.id == id) selected = folders.firstOrNull { it.id == id }
            parent(id)?.let { scheduleRewrite(it) }
        }
    }

    fun createFolder(name: String, parent: Long?) {
        val n = name.trim(); if (n.isEmpty()) return
        scope.launch { makeFolder(n, parent)?.let { select(it) } }
    }

    /** Creates the channel (archived) and links it below [parent]; null on failure. */
    private suspend fun makeFolder(n: String, parent: Long?): Folder? {
        val r = TdClient.call(req("@type" to "createNewSupergroupChat", "title" to n, "is_channel" to true, "description" to MARKER))
        if (r.type == "error") { error = r.s("message"); noteFlood(r.s("message")); return null }
        TdClient.call(req("@type" to "addChatToList", "chat_id" to r.i("id"), "chat_list" to req("@type" to "chatListArchive")))
        val f = Folder(r.i("id"), n)
        chats[f.id] = r
        folders = folders + f
        if (parent != null) {
            parents = parents + (f.id to parent)
            childOrder[parent] = (childOrder[parent] ?: emptyList()) + f.id
            scheduleRewrite(parent)
        }
        recordCreation()
        return f
    }

    // ================= Telegram limits for bulk uploads =================

    const val DAILY_CHANNEL_LIMIT = 8
    const val CHANNEL_SPACING_S = 90L
    private fun creations(): List<Long> {
        val cut = System.currentTimeMillis() - 24 * 3600_000L
        return (prefs.getStringSet("channel_creations", emptySet()) ?: emptySet()).mapNotNull { it.toLongOrNull() }.filter { it > cut }
    }
    private fun recordCreation() = prefs.edit().putStringSet("channel_creations", (creations() + System.currentTimeMillis()).map { it.toString() }.toSet()).apply()
    private fun noteFlood(msg: String?) {
        val s = Regex("retry after (\\d+)").find(msg ?: "")?.groupValues?.get(1)?.toLongOrNull() ?: return
        if (s > 600) prefs.edit().putLong("create_blocked_until", System.currentTimeMillis() + s * 1000).apply()
    }
    fun channelsLeftToday(): Int = maxOf(0, DAILY_CHANNEL_LIMIT - creations().size)

    /** Telegram call that waits out short "retry after N" flood errors. */
    private suspend fun callPatient(r: J): J {
        var res = TdClient.call(r)
        var tries = 0
        while (res.type == "error" && tries < 3) {
            val s = Regex("retry after (\\d+)").find(res.s("message") ?: "")?.groupValues?.get(1)?.toLongOrNull() ?: break
            if (s > 300) break
            treeStatus = tr("Telegram bremst – warte {0} s …", s)
            kotlinx.coroutines.delay((s + 1) * 1000); tries++
            res = TdClient.call(r)
        }
        return res
    }

    // ================= Folder upload =================

    class TreeNode(val name: String, val docId: String) {
        val files = ArrayList<Pair<Uri, String>>()
        val kids = ArrayList<TreeNode>()
        fun nonEmpty(): Boolean = files.isNotEmpty() || kids.any { it.nonEmpty() }
        fun count(): Int = 1 + kids.filter { it.nonEmpty() }.sumOf { it.count() }
        fun fileCount(): Int = files.size + kids.sumOf { it.fileCount() }
    }
    class TreePlan(val root: TreeNode, val parent: Long?, val channels: Int, val files: Int)
    var pendingTree by mutableStateOf<TreePlan?>(null)
    var treeStatus by mutableStateOf<String?>(null)

    private fun walk(tree: Uri, docId: String, name: String): TreeNode {
        val node = TreeNode(name, docId)
        val kidsUri = android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
        app.contentResolver.query(kidsUri, arrayOf(android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME, android.provider.DocumentsContract.Document.COLUMN_MIME_TYPE), null, null, null)?.use { c ->
            while (c.moveToNext()) {
                val id = c.getString(0); val n = c.getString(1) ?: continue
                if (n.startsWith(".")) continue
                if (c.getString(2) == android.provider.DocumentsContract.Document.MIME_TYPE_DIR) node.kids.add(walk(tree, id, n))
                else node.files.add(android.provider.DocumentsContract.buildDocumentUriUsingTree(tree, id) to n)
            }
        }
        return node
    }

    /** Reads the chosen folder and asks before anything is created. */
    fun planFolderUpload(tree: Uri) {
        scope.launch {
            val root = kotlinx.coroutines.withContext(Dispatchers.IO) {
                val id = android.provider.DocumentsContract.getTreeDocumentId(tree)
                walk(tree, id, id.substringAfterLast('/').substringAfterLast(':').ifEmpty { tr("Ordner") })
            }
            if (!root.nonEmpty()) { error = tr("Der Ordner enthält keine Dateien."); return@launch }
            val parent = selected?.takeIf { !it.isSaved }?.id
            pendingTree = TreePlan(root, parent, root.count(), root.fileCount())
        }
    }

    fun cancelTree() { pendingTree = null }

    fun runFolderUpload() {
        val plan = pendingTree ?: return
        pendingTree = null
        if (plan.channels > channelsLeftToday()) {
            error = tr("Das würde {0} Kanäle anlegen, heute sind aber nur noch {1} sicher (Telegram sperrt sonst das Anlegen für Stunden).", plan.channels, channelsLeftToday())
            return
        }
        val until = prefs.getLong("create_blocked_until", 0)
        if (until > System.currentTimeMillis()) { error = tr("Telegram erlaubt das Anlegen neuer Kanäle erst wieder ab {0}.", java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT, I18n.locale).format(until)); return }
        scope.launch {
            var failed = false
            suspend fun go(n: TreeNode, parent: Long?) {
                if (failed || !n.nonEmpty()) return
                val last = creations().maxOrNull()
                if (last != null) {
                    val wait = CHANNEL_SPACING_S * 1000 - (System.currentTimeMillis() - last)
                    if (wait > 0) { treeStatus = tr("Warte {0} s (Telegram-Limit) vor „{1}“ …", wait / 1000, n.name); kotlinx.coroutines.delay(wait) }
                }
                treeStatus = tr("Lege „{0}“ an …", n.name)
                val f = makeFolder(n.name, parent) ?: run { failed = true; return }
                for ((u, name) in n.files) {
                    treeStatus = tr("Sende {0} nach „{1}“", name, n.name)
                    sendUri(u, name, f.id)
                    kotlinx.coroutines.delay(1200)
                }
                for (k in n.kids) go(k, f.id)
            }
            go(plan.root, plan.parent)
            treeStatus = null
        }
    }

    /** For the phone-folder sync: a sub-folder with this name under [parent] (made when missing, with Telegram's spacing for new channels). */
    suspend fun syncSubfolder(parent: Long, name: String): Long? {
        children(parent).firstOrNull { it.title == name }?.let { return it.id }
        if (channelsLeftToday() <= 0) return null
        val last = creations().maxOrNull()
        if (last != null) { val wait = CHANNEL_SPACING_S * 1000 - (System.currentTimeMillis() - last); if (wait > 0) { treeStatus = tr("Warte {0} s (Telegram-Limit) vor „{1}“ …", wait / 1000, name); kotlinx.coroutines.delay(wait) } }
        return makeFolder(name, parent)?.id
    }
    /** A linked phone folder gets its folder inside "Gespeicherte Nachrichten" (the root), so every device shows it there. */
    suspend fun syncRootFolder(name: String): Long? = makeFolder(name, savedFolder()?.id)?.id
    /** Returns the (temporary) id of the message that is being sent, or null. */
    suspend fun syncSend(u: Uri, name: String, chatId: Long): Long? = sendUri(u, name, chatId)
    /** A file that is already on the device (web import): sent as a document, the link of its source in the caption; the upload shows in the bar. */
    suspend fun sendLocal(path: String, name: String, chatId: Long, source: String): Int? {
        val r = callPatient(req("@type" to "sendMessage", "chat_id" to chatId, "input_message_content" to req(
            "@type" to "inputMessageDocument",
            "document" to req("@type" to "inputDocument", "document" to req("@type" to "inputFileLocal", "path" to path), "disable_content_type_detection" to false))
            // no caption: a file with a text under it becomes a "post"; web imports are plain files, the name carries the title
            .also { c -> if (source.isNotEmpty()) c.put("caption", req("@type" to "formattedText", "text" to source)) }))
        if (r.type == "error") { error = r.s("message"); return null }
        trackSent(r)
        Direct.offer(File(path), chatId, r.i("id"))
        if (selected?.id == chatId) selected?.let { loadItems(it, quiet = true) }
        // TDLib keeps using the file on the phone for this message: it can be played at once, while it is still being sent
        return r.d("content")?.let { c -> (c.d("audio")?.d("audio") ?: c.d("video")?.d("video") ?: c.d("document")?.d("document"))?.i("id")?.toInt() }
    }

    private suspend fun sendUri(u: Uri, name: String, chatId: Long): Long? {
        waitTurn()
        dequeue(u.toString())
        val dir = File(app.cacheDir, "upload").apply { mkdirs() }
        // a folder of its own for each copy, so the file keeps its own name (Telegram takes the name of the file that is sent)
        // the file is copied first: is there room for the copy? (said at once, not after minutes of copying)
        val want = runCatching { app.contentResolver.query(u, arrayOf(android.provider.OpenableColumns.SIZE), null, null, null)?.use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else -1L } }.getOrNull() ?: -1L
        val free = dir.usableSpace
        if (want > 0 && want + 300_000_000L > free) {
            error = tr("„{0}“ ({1}) kann nicht gesendet werden: Zum Senden wird die Datei kurz kopiert und braucht dafür {2} freien Platz auf dem Handy – frei sind nur {3}. Bitte etwas Platz schaffen.", name, formatSize(want), formatSize(want + 300_000_000L), formatSize(free))
            return null
        }
        val f = File(File(dir, System.nanoTime().toString()).apply { mkdirs() }, name.replace('/', '_'))
        val copied = kotlinx.coroutines.withContext(Dispatchers.IO) {
            runCatching { app.contentResolver.openInputStream(u)?.use { input -> f.outputStream().use { input.copyTo(it) } }; true }.getOrDefault(false)
        }
        if (!copied) { f.parentFile?.deleteRecursively(); error = tr("„{0}“ konnte nicht vorbereitet werden – vermutlich ist der Speicher voll (frei: {1}).", name, formatSize(dir.usableSpace)); return null }
        if (f.length() == 0L) { error = tr("„{0}“ ist leer.", name); f.delete(); return null }
        if (f.length() > maxFileSize) {
            // too big for Telegram: make the video smaller, or split into ZIP parts (like on the Mac), or skip
            when (BigFiles.choose(name, f.length())) {
                BigFiles.SHRINK -> {
                    val small = BigFiles.shrink(f)
                    f.delete()
                    if (small == null) { error = tr("„{0}“ ließ sich nicht klein genug machen. Du kannst es in ZIP-Teile teilen.", name); return null }
                    return sendFile(small, small.name, chatId)
                }
                BigFiles.DIRECT -> {
                    // too big for Telegram: it goes only directly to devices; in the folder a note says so
                    Direct.offerDirectOnly(f, chatId)
                    callPatient(req("@type" to "sendMessage", "chat_id" to chatId, "input_message_content" to req("@type" to "inputMessageText",
                        "text" to req("@type" to "formattedText", "text" to "📎 $name\n${formatSize(f.length())}\n\nZu groß für Telegram – nicht in Telegram gespeichert, sondern direkt von „${android.os.Build.MODEL}“ an die verbundenen Geräte geschickt."),
                        "link_preview_options" to req("@type" to "linkPreviewOptions", "is_disabled" to true))))
                    return null
                }
                BigFiles.ZIP -> {
                    // the parts need about as much room again
                    if (f.length() + 300_000_000L > dir.usableSpace) { error = tr("Für die ZIP-Teile von „{0}“ fehlt Platz: nötig {1}, frei {2}.", name, formatSize(f.length() + 300_000_000L), formatSize(dir.usableSpace)); f.delete(); return null }
                    val parts = runCatching { BigFiles.splitZip(f) }.getOrElse { BigFiles.work = null; error = tr("ZIP-Teile für „{0}“ konnten nicht erstellt werden.", name); f.delete(); return null }
                    f.delete()
                    return sendParts(parts, chatId)
                }
                else -> { f.delete(); return null }
            }
        }
        return sendFile(f, name, chatId)
    }

    /** ZIP parts as one post (an album of documents; Telegram allows 10 per post). */
    private suspend fun sendParts(parts: List<File>, chatId: Long): Long? {
        var first: Long? = null
        for (chunk in parts.chunked(10)) {
            waitTurn()
            val r = callPatient(req("@type" to "sendMessageAlbum", "chat_id" to chatId, "input_message_contents" to chunk.map { p ->
                req("@type" to "inputMessageDocument", "document" to req("@type" to "inputFileLocal", "path" to p.path), "disable_content_type_detection" to true) }))
            if (r.type == "error") { error = r.s("message"); return first }
            r.a("messages").forEachIndexed { i, m ->
                val doc = m.d("content")?.d("document")?.d("document")
                addUpload(Upl(m.i("id"), chunk.getOrNull(i)?.name ?: "ZIP-Teil", (doc?.i("id") ?: 0L).toInt(), chatId, doc?.i("size") ?: (chunk.getOrNull(i)?.length() ?: 0L), path = chunk.getOrNull(i)?.path))
                if (first == null) first = m.i("id")
            }
        }
        return first
    }

    private suspend fun sendFile(f: File, name: String, chatId: Long, offerDirect: Boolean = true): Long? {
        val r = callPatient(req("@type" to "sendMessage", "chat_id" to chatId, "input_message_content" to req(
            "@type" to "inputMessageDocument",
            "document" to req("@type" to "inputDocument", "document" to req("@type" to "inputFileLocal", "path" to f.path),
                "disable_content_type_detection" to true))))
        if (r.type == "error") { error = r.s("message"); return null }
        val doc = r.d("content")?.d("document")?.d("document")
        addUpload(Upl(r.i("id"), name, (doc?.i("id") ?: 0L).toInt(), chatId, doc?.i("size") ?: f.length(), path = f.path))
        if (offerDirect) Direct.offer(f, chatId, r.i("id"))      // the other device gets it straight away when the folder is offline there
        return r.i("id")
    }
    /** A file that came here directly and whose sender went away: uploaded from here (not offered back). */
    suspend fun sendOwnCopy(f: File, chatId: Long): Long? = sendFile(f, f.name, chatId, offerDirect = false)

    fun isDescendantOf(id: Long, ancestor: Long): Boolean = isDescendant(parents, id, ancestor)

    fun isOwner(id: Long): Boolean {
        val sg = chats[id]?.d("type")?.i("supergroup_id") ?: return false
        return supergroups[sg]?.d("status")?.type == "chatMemberStatusCreator"
    }

    fun deleteFolder(f: Folder) {
        if (f.isSaved) return
        if (!isOwner(f.id)) { error = tr("„{0}“ gehört dir nicht. Nur der Besitzer kann einen Kanal löschen.", f.title); return }
        scope.launch { hardDeleteFolder(f) }
    }

    suspend fun hardDeleteFolder(f: Folder) {
        run {
            if (!isOwner(f.id)) { trashedFolders = trashedFolders - f.id; saveTrashed(); setHidden(f.id, true); return }
            if (folders.none { it.id == f.id }) return
            // Everything below the folder goes with it.
            val subs = folders.filter { it.id != f.id && !it.isSaved && isDescendant(parents, it.id, f.id) && isOwner(it.id) }
            val oldParent = parent(f.id)
            for (t in subs + f) {
                val r = TdClient.call(req("@type" to "deleteChat", "chat_id" to t.id))
                if (r.type == "error") { error = tr("Löschen nicht möglich: {0}", r.s("message")); if (t.id == f.id) return else continue }
                trashedFolders = trashedFolders - t.id; saveTrashed()
                val p = HashMap(parents)
                p.entries.removeAll { it.value == t.id || it.key == t.id }
                parents = p
                childOrder.remove(t.id)
                hierarchyMsg.remove(t.id); folderLinks.remove(t.id); chats.remove(t.id)
                folders = folders.filter { it.id != t.id }
            }
            oldParent?.let { childOrder[it] = (childOrder[it] ?: emptyList()) - f.id }
            if (selected?.id == f.id || folders.none { it.id == selected?.id }) select(oldParent?.let { id -> folders.firstOrNull { it.id == id } })
            oldParent?.let { scheduleRewrite(it) }
        }
    }

    /** All folders a folder or item may be moved into (excluding the given ones). */
    fun moveTargets(excluding: Set<Long> = emptySet()): List<Folder> =
        folders.filter { it.id !in excluding }.map { it to pathName(it).lowercase() }.sortedBy { it.second }.map { it.first }      // the path of each folder is worked out once, not at every comparison

    // ================= Item commands =================

    /** Files sent before the fix carry a time number in front of their name ("1794766260038-164 (1).pdf"): they get their real name back as their title. */
    private val nameFixed = java.util.Collections.synchronizedSet(HashSet<String>())
    private val stamped = Regex("""^\d{13}[-_](.+)$""")
    fun fixStampedNames(list: List<Item>) {
        for (it in list) {
            if (it.isPost || it.id in nameFixed) continue
            val fn = it.fileName ?: continue
            val m = stamped.find(fn) ?: continue
            val cap = it.messages.firstOrNull()?.d("content")?.d("caption")?.s("text").orEmpty()
            if (cap.isNotBlank()) continue
            nameFixed += it.id
            renameItem(it, m.groupValues[1])
        }
    }
    /** "Заняття_1_2_Особливості_Instagram.ts" → "Заняття 1.2 Особливості Instagram.ts": underscores between numbers become dots, the others spaces. */
    fun tidyName(n: String): String {
        val ext = n.substringAfterLast('.', "").takeIf { it.isNotEmpty() && it.length <= 5 && !it.contains('_') && !it.contains(' ') }
        val base = if (ext != null) n.removeSuffix(".$ext") else n
        val t = base.replace(Regex("""(?<=\d)_(?=\d)"""), ".").replace('_', ' ').replace(Regex(" +"), " ").trim()
        return if (ext != null) "$t.$ext" else t
    }
    fun tidyNames(list: List<Item>) { list.forEach { val t = tidyName(it.title); if (t != it.title) renameItem(it, t) } }
    fun renameItem(item: Item, raw: String) {
        val name = raw.trim().replace("\n", " ")
        if (name.isEmpty()) return
        scope.launch {
            val msg: J
            val call: J
            if (!item.isPost) {
                msg = item.messages.first()
                call = req("@type" to "editMessageCaption", "chat_id" to item.chatId, "message_id" to msg.i("id"),
                    "caption" to req("@type" to "formattedText", "text" to name))
            } else {
                fun textOf(m: J): J? {
                    val c = m.d("content")
                    val f = if (c?.type == "messageText") c.d("text") else c?.d("caption")
                    return if ((f?.s("text") ?: "").isEmpty()) null else f
                }
                msg = item.messages.firstOrNull { textOf(it) != null } ?: item.messages.first()
                val body = textOf(msg)?.let { splitTitle(it)?.second ?: it }
                val new = titled(name, body)
                call = if (msg.d("content")?.type == "messageText")
                    req("@type" to "editMessageText", "chat_id" to item.chatId, "message_id" to msg.i("id"),
                        "input_message_content" to req("@type" to "inputMessageText", "text" to new,
                            "link_preview_options" to req("@type" to "linkPreviewOptions", "is_disabled" to true)))
                else req("@type" to "editMessageCaption", "chat_id" to item.chatId, "message_id" to msg.i("id"), "caption" to new)
            }
            val r = TdClient.call(call)
            if (r.type == "error" && !(r.s("message") ?: "").contains("MESSAGE_NOT_MODIFIED")) {
                error = if ((r.s("message") ?: "").lowercase().contains("edit")) tr("Dieser Post lässt sich in Telegram nicht bearbeiten (z. B. weitergeleitet).")
                        else tr("Umbenennen nicht möglich: {0}", r.s("message"))
                return@launch
            }
            selected?.let { if (it.id == item.chatId) loadItems(it) }
        }
    }

    /** A post's title is its first line when that line is completely bold. */
    fun splitTitle(f: J): Pair<String, J>? {
        val text = f.s("text") ?: ""
        val nl = text.indexOf('\n')
        val len = if (nl < 0) text.length else nl
        if (len <= 0 || f.a("entities").none { it.d("type")?.type == "textEntityTypeBold" && it.i("offset") == 0L && it.i("length").toInt() == len }) return null
        var start = len; var skipped = 0
        while (start < text.length && skipped < 2 && text[start] == '\n') { start++; skipped++ }
        val ents = f.a("entities").filter { it.i("offset") >= start }.map { e ->
            J(e.toString()).also { it.put("offset", e.i("offset") - start) }
        }
        return text.substring(0, len) to req("@type" to "formattedText", "text" to text.substring(start), "entities" to ents)
    }

    fun titled(name: String, body: J?): J {
        val bodyText = body?.s("text") ?: ""
        var text = name
        val ents = arrayListOf<J>(req("@type" to "textEntity", "offset" to 0, "length" to name.length, "type" to req("@type" to "textEntityTypeBold")))
        if (bodyText.isNotEmpty()) {
            text += "\n\n$bodyText"
            val shift = name.length + 2
            body?.a("entities")?.forEach { e -> ents.add(J(e.toString()).also { it.put("offset", e.i("offset") + shift) }) }
        }
        return req("@type" to "formattedText", "text" to text, "entities" to ents)
    }

    /** Copies messages (e.g. files from a chat) into a folder; the originals stay where they are. */
    /** A folder that is packed into a ZIP and sent to a person, in the background (progress bar at the bottom). */
    class PackJob(val title: String) {
        var phase by mutableStateOf(tr("Sammle Dateien …"))
        var frac by mutableStateOf(0f)
        var job: Job? = null
        /** A file coming into a folder (web import): it shows as a row in that folder while it loads. */
        var folderId: Long? = null
        var name: String = title
        var symbol: String = "doc"
        /** The file is already on the phone (it came directly from another device): the row opens it. */
        var localPath: String? = null
    }
    var packJobs by mutableStateOf<List<PackJob>>(emptyList())

    fun sendFolderZip(folder: Folder, chatId: Long, text: String) {
        val chatTitle = chats[chatId]?.s("title") ?: tr("Chat")
        val pj = PackJob(tr("„{0}“ als ZIP an {1}", folder.title, chatTitle))
        packJobs = packJobs + pj
        pj.job = scope.launch {
            val dir = File(app.cacheDir, "send-zips").apply { mkdirs() }
            val safe = folder.title.replace(Regex("[\\\\/:*?\"<>|]"), "_").ifBlank { tr("Ordner") }
            val out = File(dir, "$safe.zip")
            try {
                // 1) everything in the folder and its subfolders (the ZIP keeps the folder structure)
                class Entry(val name: String, val fileId: Int, val size: Long)
                val entries = ArrayList<Entry>()
                val used = HashSet<String>()
                suspend fun collect(chat: Long, prefix: String) {
                    var from = 0L
                    for (page in 0 until 200) {
                        val r = TdClient.call(req("@type" to "getChatHistory", "chat_id" to chat, "from_message_id" to from, "offset" to 0, "limit" to 100, "only_local" to offlineNow))
                        val msgs = r.a("messages"); if (msgs.isEmpty()) break
                        for (m in msgs) {
                            val p = parseContent(m.d("content") ?: J()); val fid = p.file ?: continue
                            var n = (p.name ?: when (p.symbol) { "photo" -> "Foto_${m.i("id")}.jpg"; "video" -> "Video_${m.i("id")}.mp4"; "audio" -> "Audio_${m.i("id")}.mp3"; else -> "Datei_${m.i("id")}" }).replace("/", "_")
                            var full = prefix + n; var k = 2
                            while (!used.add(full.lowercase())) { val dot = n.lastIndexOf('.'); full = prefix + (if (dot > 0) n.substring(0, dot) + " ($k)" + n.substring(dot) else "$n ($k)"); k++ }
                            entries += Entry(full, fid, p.size)
                        }
                        from = msgs.last().i("id")
                    }
                    for (c in children(chat)) collect(c.id, prefix + c.title.replace("/", "_") + "/")
                }
                collect(folder.id, "")
                if (entries.isEmpty()) { error = tr("„{0}“ enthält keine Dateien.", folder.title); return@launch }
                val total = entries.sumOf { it.size }.coerceAtLeast(1L)
                if (total > 1_950_000_000L) { error = tr("„{0}“ ist zu groß für eine ZIP-Datei (über 2 GB).", folder.title); return@launch }
                // 2) download and pack (70 % of the bar)
                var done = 0L
                java.util.zip.ZipOutputStream(java.io.BufferedOutputStream(java.io.FileOutputStream(out))).use { zip ->
                    zip.setLevel(1)
                    for ((i, e) in entries.withIndex()) {
                        pj.phase = tr("Lade {0} von {1}: {2}", i + 1, entries.size, e.name.substringAfterLast('/'))
                        val path = path(e.fileId) ?: throw IllegalStateException(tr("„{0}“ ließ sich nicht laden", e.name))
                        kotlinx.coroutines.withContext(Dispatchers.IO) {
                            zip.putNextEntry(java.util.zip.ZipEntry(e.name)); File(path).inputStream().use { it.copyTo(zip, 256 * 1024) }; zip.closeEntry()
                        }
                        done += e.size; pj.frac = 0.7f * done / total
                    }
                }
                // 3) optional message, then the ZIP; the bar follows the upload (last 30 %)
                if (text.isNotBlank()) callPatient(req("@type" to "sendMessage", "chat_id" to chatId, "input_message_content" to req("@type" to "inputMessageText", "text" to req("@type" to "formattedText", "text" to text.trim()))))
                pj.phase = tr("Sende {0} …", out.name)
                val r = callPatient(req("@type" to "sendMessage", "chat_id" to chatId, "input_message_content" to req("@type" to "inputMessageDocument",
                    "document" to req("@type" to "inputFileLocal", "path" to out.absolutePath))))
                if (r.type == "error") throw IllegalStateException(r.s("message") ?: tr("Senden fehlgeschlagen"))
                val fid = r.d("content")?.d("document")?.d("document")?.i("id")?.toInt()
                if (fid != null) while (true) {
                    delay(700)
                    val f = TdClient.call(req("@type" to "getFile", "file_id" to fid))
                    val rem = f.d("remote")
                    val up = rem?.i("uploaded_size") ?: 0L
                    pj.frac = 0.7f + 0.3f * (up.toFloat() / out.length().coerceAtLeast(1L))
                    if (rem?.b("is_uploading_completed") == true || (rem?.b("is_uploading_active") != true && up >= out.length())) break
                }
                android.widget.Toast.makeText(app, tr("{0} an „{1}“ gesendet", out.name, chatTitle), android.widget.Toast.LENGTH_SHORT).show()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                error = tr("ZIP von „{0}“: {1}", folder.title, e.message)
            } finally {
                packJobs = packJobs - pj
            }
        }
    }
    fun cancelPack(pj: PackJob) { pj.job?.cancel(); packJobs = packJobs - pj }
    /** Stops an upload: the message that is still being sent is taken back (Telegram then stops sending the file). */
    fun cancelUpload(u: Upl) {
        uploads = uploads.filter { it.id != u.id }
        scope.launch { TdClient.call(req("@type" to "deleteMessages", "chat_id" to u.chatId, "message_ids" to listOf(u.id), "revoke" to true)) }
    }

    /** Files dropped on a person: an optional message first, then copies of the files. */
    fun sendToChat(list: List<Item>, chatId: Long, text: String) {
        scope.launch {
            if (text.isNotBlank()) {
                val r = callPatient(req("@type" to "sendMessage", "chat_id" to chatId, "input_message_content" to req("@type" to "inputMessageText", "text" to req("@type" to "formattedText", "text" to text.trim()))))
                if (r.type == "error") { error = tr("Nachricht nicht gesendet: {0}", r.s("message")); return@launch }
            }
            var n = 0
            for (item in list) {
                val r = TdClient.call(req("@type" to "forwardMessages", "chat_id" to chatId, "from_chat_id" to item.chatId, "message_ids" to item.messageIds, "send_copy" to true, "remove_caption" to false))
                if (r.type == "error") { error = tr("Senden nicht möglich: {0}", r.s("message")); break }
                n += item.messageIds.size
            }
            if (n > 0) android.widget.Toast.makeText(app, tr("{0} {1} an „{2}“ gesendet", n, if (n == 1) tr("Datei") else tr("Dateien"), chats[chatId]?.s("title") ?: tr("Chat")), android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    fun copyItems(list: List<Item>, target: Long) {
        scope.launch {
            var n = 0
            for (item in list) {
                val r = TdClient.call(req("@type" to "forwardMessages", "chat_id" to target, "from_chat_id" to item.chatId,
                    "message_ids" to item.messageIds, "send_copy" to true, "remove_caption" to false))
                if (r.type == "error") { error = tr("Kopieren nicht möglich: {0}", r.s("message")); break }
                n += item.messageIds.size
            }
            if (n > 0) {
                val name = folders.firstOrNull { it.id == target }?.title ?: tr("Ordner")
                android.widget.Toast.makeText(app, tr("{0} {1} nach „{2}“ kopiert", n, if (n == 1) tr("Datei") else tr("Dateien"), name), android.widget.Toast.LENGTH_SHORT).show()
                if (selected?.id == target) selected?.let { loadItems(it, quiet = true) }
            }
        }
    }

    fun moveItems(list: List<Item>, target: Long) {
        scope.launch {
            val picked = list.filter { it.chatId != target }
            val temps = HashMap<Long, MutableList<Long>>(); val dels = HashMap<Long, MutableList<Long>>()
            // all entries of one folder go over in one call (one call per entry made many files very slow)
            val groups = picked.groupBy { it.chatId to it.messages.first().let { m -> m.has("forward_info") && !m.isNull("forward_info") } }
            for ((key, group) in groups) {
                val (chat, forwarded) = key
                val ids = group.flatMap { it.messageIds }.sorted()
                val r = TdClient.call(req("@type" to "forwardMessages", "chat_id" to target, "from_chat_id" to chat,
                    "message_ids" to ids, "send_copy" to !forwarded, "remove_caption" to false))
                val new = r.a("messages").map { it.i("id") }
                if (r.type == "error") { error = tr("Verschieben nicht möglich: {0}", r.s("message")); break }
                if (new.isEmpty()) { error = tr("Verschieben nicht möglich (Telegram hat nichts kopiert)."); break }
                temps.getOrPut(chat) { ArrayList() } += new
                dels.getOrPut(chat) { ArrayList() } += ids
            }
            for ((chat, ids) in dels) deleteAfterSend(temps[chat] ?: emptyList(), chat, ids)
        }
    }

    fun splitItem(item: Item) {
        val media = item.messages.filter { it.d("content")?.type != "messageText" }
        if (media.isEmpty() || (media.size < 2 && !item.isPost)) return
        scope.launch {
            loading = true
            val temps = ArrayList<Long>()
            for (m in media) {
                suspend fun fwd(copy: Boolean) = TdClient.call(req("@type" to "forwardMessages", "chat_id" to item.chatId, "from_chat_id" to item.chatId,
                    "message_ids" to listOf(m.i("id")), "send_copy" to copy, "remove_caption" to true))
                var r = fwd(true)
                if (r.type == "error") r = fwd(false)
                if (r.type == "error") { error = tr("Ausbauen nicht möglich: {0}", r.s("message")); loading = false; return@launch }
                val new = r.a("messages").map { it.i("id") }
                if (new.isEmpty()) { error = tr("Ausbauen nicht möglich (Telegram hat nichts kopiert)."); loading = false; return@launch }
                temps += new
            }
            if (item.text.isNotEmpty()) {
                val text = item.messages.firstNotNullOfOrNull { m ->
                    val c = m.d("content"); (if (c?.type == "messageText") c.d("text") else c?.d("caption"))?.takeIf { (it.s("text") ?: "").isNotEmpty() }
                }
                if (text != null) {
                    val r = TdClient.call(req("@type" to "sendMessage", "chat_id" to item.chatId, "input_message_content" to req(
                        "@type" to "inputMessageText", "text" to text,
                        "link_preview_options" to req("@type" to "linkPreviewOptions", "is_disabled" to true))))
                    temps.add(r.i("id"))
                }
            }
            loading = false
            deleteAfterSend(temps, item.chatId, item.messageIds)
        }
    }

    fun newPost(title: String, body: String): Boolean {
        val f = selected ?: return false
        val t = title.trim()
        val text = req("@type" to "formattedText", "text" to body.trim(), "entities" to emptyList<J>())
        val content = if (t.isNotEmpty()) titled(t, if (body.isBlank()) null else text) else text
        if ((content.s("text") ?: "").isBlank()) return false
        scope.launch {
            val r = TdClient.call(req("@type" to "sendMessage", "chat_id" to f.id, "input_message_content" to req(
                "@type" to "inputMessageText", "text" to content,
                "link_preview_options" to req("@type" to "linkPreviewOptions", "is_disabled" to true))))
            if (r.type == "error") error = r.s("message")
        }
        return true
    }

    // ================= Composer (edit / merge / new document) =================

    private fun textOf(m: J): J? {
        val c = m.d("content")
        val f = if (c?.type == "messageText") c.d("text") else c?.d("caption")
        return if ((f?.s("text") ?: "").isEmpty()) null else f
    }

    private suspend fun originLink(m: J): Pair<String, String>? {
        val origin = m.d("forward_info")?.d("origin") ?: return null
        if (origin.type != "messageOriginChannel") return null
        val cid = origin.i("chat_id"); val mid = origin.i("message_id")
        if (chats[cid] == null) { val r = TdClient.call(req("@type" to "getChat", "chat_id" to cid)); if (r.type == "chat") chats[cid] = r }
        val title = chats[cid]?.s("title") ?: origin.s("author_signature") ?: tr("Original")
        val sg = chats[cid]?.d("type")?.i("supergroup_id") ?: 0L
        val uname = supergroups[sg]?.d("usernames")?.optJSONArray("active_usernames")?.optString(0)?.takeIf { it.isNotEmpty() }
        if (uname != null) return title to "https://t.me/$uname/$mid"
        val digits = (-cid).toString()
        return if (digits.startsWith("100")) title to "https://t.me/c/${digits.drop(3)}/$mid" else null
    }

    private fun joinFormatted(list: List<J>, sep: String): J {
        val sb = StringBuilder(); val ents = ArrayList<J>()
        list.forEachIndexed { n, f ->
            if (n > 0) sb.append(sep)
            val shift = sb.length
            sb.append(f.s("text") ?: "")
            f.a("entities").forEach { e -> ents.add(J(e.toString()).also { it.put("offset", e.i("offset") + shift) }) }
        }
        return req("@type" to "formattedText", "text" to sb.toString(), "entities" to ents)
    }

    fun newDocument() {
        val f = selected ?: return
        composing = ComposerModel(f.id, tr("Neues Dokument"), emptyList(), null, emptyList(), 1024)
    }

    fun startCompose(list: List<Item>) {
        val sorted = list.sortedBy { it.dateSec }
        val chatId = sorted.firstOrNull()?.chatId ?: return
        scope.launch {
            val parts = ArrayList<MediaPart>(); val ids = ArrayList<Long>()
            val links = ArrayList<Pair<String, String>>(); val texts = ArrayList<J>()
            var name = ""
            for (item in sorted) {
                for (m in item.messages) {
                    ids.add(m.i("id"))
                    MediaPart.from(m)?.let { parts.add(it) }
                    originLink(m)?.let { l -> if (links.none { it.second == l.second }) links.add(l) }
                }
                val f = item.messages.firstNotNullOfOrNull { textOf(it) }
                if (f != null && (item.isPost || item.messages.size > 1)) {
                    val st = if (sorted.size == 1) splitTitle(f) else null
                    if (st != null) { name = st.first; texts.add(st.second) } else texts.add(f)
                }
            }
            val pieces = ArrayList<J>()
            if (links.isNotEmpty()) {
                val sb = StringBuilder(); val ents = ArrayList<J>()
                links.forEachIndexed { n, l ->
                    if (n > 0) sb.append("\n")
                    val label = "🔗 ${l.first}"
                    ents.add(req("@type" to "textEntity", "offset" to sb.length, "length" to label.length, "type" to req("@type" to "textEntityTypeTextUrl", "url" to l.second)))
                    sb.append(label)
                }
                pieces.add(req("@type" to "formattedText", "text" to sb.toString(), "entities" to ents))
            }
            if (texts.isNotEmpty()) pieces.add(joinFormatted(texts, "\n\n"))
            val initial = if (pieces.isEmpty()) null else joinFormatted(pieces, "\n\n")
            val opt = TdClient.call(req("@type" to "getOption", "name" to "message_caption_length_max"))
            val limit = if (opt.type == "optionValueInteger") opt.i("value").toInt() else 1024
            composing = ComposerModel(chatId, if (list.size > 1) tr("Posts zusammenfügen") else tr("Post bearbeiten"), parts, initial, ids, limit, name)
        }
    }

    suspend fun publish(m: ComposerModel): Boolean {
        if (m.chatId == DEMO_CHAT) {   // tutorial: nothing is sent to Telegram
            demoSaved?.invoke(m.name.trim().ifBlank { m.controller.formatted().s("text")?.lineSequence()?.firstOrNull { it.isNotBlank() } ?: "" })
            return true
        }
        var caption = m.controller.formatted()
        var hasText = (caption.s("text") ?: "").isNotBlank()
        val title = m.name.trim().replace("\n", " ")
        if (title.isNotEmpty()) { caption = titled(title, if (hasText) caption else null); hasText = true }
        val formatted = if (hasText) caption else null
        val parts = m.parts.toList()
        if (parts.isEmpty() && !hasText) { m.error = tr("Es gibt nichts zu speichern."); return false }
        val temp: List<Long>
        if (parts.isEmpty()) {
            val r = TdClient.call(req("@type" to "sendMessage", "chat_id" to m.chatId, "input_message_content" to req(
                "@type" to "inputMessageText", "text" to formatted,
                "link_preview_options" to req("@type" to "linkPreviewOptions", "is_disabled" to true))))
            if (r.type == "error") { m.error = r.s("message"); return false }
            temp = listOf(r.i("id"))
        } else {
            // Telegram does not take a photo / video / audio file as a document by its id: in a mixed post these are loaded and sent again as plain files
            val mixed = !parts.all { it.kind == MediaPart.Kind.Photo || it.kind == MediaPart.Kind.Video } && !parts.all { it.kind == MediaPart.Kind.Audio }
            val local = HashMap<String, String>()
            if (mixed) for (p in parts) if (p.kind != MediaPart.Kind.Document) {
                val path = if (p.fileId != 0) path(p.fileId) else null
                if (path == null) { m.error = tr("„{0}“ konnte nicht geladen werden.", p.name); return false }
                local[p.id] = path
            }
            val contents = albumContents(parts, formatted, local)
            if (contents.size == 1) {
                val r = TdClient.call(req("@type" to "sendMessage", "chat_id" to m.chatId, "input_message_content" to contents[0]))
                if (r.type == "error") { m.error = r.s("message"); return false }
                temp = listOf(r.i("id"))
            } else {
                val r = TdClient.call(req("@type" to "sendMessageAlbum", "chat_id" to m.chatId, "input_message_contents" to contents))
                if (r.type == "error") { m.error = r.s("message"); return false }
                temp = r.a("messages").map { it.i("id") }
            }
        }
        pendingPublishes.add(Pending(temp.toMutableSet(), m.chatId, if (m.deleteOriginals) m.deleteIds else emptyList()))
        return true
    }

    private fun albumContents(parts: List<MediaPart>, caption: J?, local: Map<String, String> = emptyMap()): List<J> {
        val media = parts.all { it.kind == MediaPart.Kind.Photo || it.kind == MediaPart.Kind.Video }
        val audio = parts.all { it.kind == MediaPart.Kind.Audio }
        return parts.mapIndexed { i, p ->
            val file = local[p.id]?.let { req("@type" to "inputFileLocal", "path" to it) } ?: req("@type" to "inputFileRemote", "id" to p.remoteId)
            val c = when {
                media && p.kind == MediaPart.Kind.Photo -> req("@type" to "inputMessagePhoto", "photo" to req("@type" to "inputPhoto", "photo" to file, "width" to p.width, "height" to p.height))
                media && p.kind == MediaPart.Kind.Video -> req("@type" to "inputMessageVideo", "video" to req("@type" to "inputVideo", "video" to file, "duration" to p.duration, "width" to p.width, "height" to p.height, "supports_streaming" to true))
                audio -> req("@type" to "inputMessageAudio", "audio" to req("@type" to "inputAudio", "audio" to file, "duration" to p.duration))
                else -> req("@type" to "inputMessageDocument", "document" to req("@type" to "inputDocument", "document" to file, "disable_content_type_detection" to true))
            }
            if (i == 0 && caption != null) c.put("caption", caption)
            c
        }
    }

    suspend fun aiText(action: String, text: J, language: String = "", style: String = ""): Pair<J?, String?> {
        val q = when (action) {
            "fix" -> req("@type" to "fixTextWithAi", "text" to text)
            "translate" -> req("@type" to "translateText", "text" to text, "to_language_code" to language)
            else -> req("@type" to "composeTextWithAi", "text" to text, "translate_to_language_code" to "", "style_name" to style, "add_emojis" to (action == "emojis"))
        }
        val r = TdClient.call(q)
        if (r.type == "error") return null to (r.s("message") ?: tr("Unbekannter Fehler"))
        r.d("text")?.let { return it to null }
        if (r.type == "formattedText") return r to null
        return null to tr("Unerwartete Antwort von Telegram ({0})", r.type)
    }

    // ================= Streaming =================

    fun streamOf(p: Parsed, title: String): StreamRef? {
        val f = p.file ?: return null
        return if (p.symbol == "video" || p.symbol == "audio") StreamRef(f, p.size, p.mime ?: if (p.symbol == "video") "video/mp4" else "audio/mpeg", p.symbol == "video", title) else null
    }

    /** Starts downloading from the beginning right away, before the player asks for its first bytes. */
    // ---- video/audio streaming: TDLib pushes how far a file is (updateFile); the player's own thread reads from that,
    //      without asking TDLib for every piece and without going through the app's main thread
    private class FileState(val path: String, val dlOffset: Long, val prefix: Long, val completed: Boolean, val active: Boolean, val size: Long)
    private val fileStates = java.util.concurrent.ConcurrentHashMap<Int, FileState>()
    private val streamWanted = java.util.concurrent.ConcurrentHashMap<Int, Long>()
    private val streamLock = Object()
    private fun noteFile(f: J) {
        val id = f.i("id").toInt()
        if (!streamWanted.containsKey(id)) return
        val l = f.d("local") ?: return
        fileStates[id] = FileState(l.s("path") ?: "", l.i("download_offset"), l.i("downloaded_prefix_size"), l.b("is_downloading_completed"), l.b("is_downloading_active"), maxOf(f.i("size"), f.i("expected_size")))
        synchronized(streamLock) { streamLock.notifyAll() }
    }

    // ---- preloading the start of videos (WLAN, switch in the settings); it gives way as soon as something is played or opened
    private val preloaded = java.util.Collections.synchronizedSet(HashSet<Int>())
    private val preloadActive = java.util.Collections.synchronizedSet(HashSet<Int>())
    val busyForUser get() = streamWanted.isNotEmpty() || userDownloads.get() > 0
    private val userDownloads = java.util.concurrent.atomic.AtomicInteger(0)
    fun preloadVideo(item: Item) {
        val fid = item.mainFileId ?: return
        if (item.symbol != "video" || !CacheSettings.preloadVideos || fid in preloaded || busyForUser || item.size <= 0 || fid in userFiles) return
        if (runCatching { netType() }.getOrNull() != "networkTypeWiFi") return
        preloaded += fid; preloadActive += fid
        TdClient.send(req("@type" to "downloadFile", "file_id" to fid, "priority" to 1, "offset" to 0, "limit" to minOf(2L * 1024 * 1024, item.size), "synchronous" to false))
    }
    private fun pausePreloads(except: Int = 0) {
        val list = preloadActive.toList(); preloadActive.clear()
        for (fid in list) if (fid != except) { preloaded.remove(fid); TdClient.send(req("@type" to "cancelDownloadFile", "file_id" to fid, "only_if_pending" to false)) }
    }
    // ---- the viewer: while you watch, the start of the next and the previous video is loaded too (once the current one is safely ahead)
    private val lastRead = java.util.concurrent.ConcurrentHashMap<Int, Long>()
    fun streamComfortable(fid: Int): Boolean {
        val st = fileStates[fid] ?: return false
        if (st.completed) return true
        return st.dlOffset + st.prefix - (lastRead[fid] ?: 0L) > 8L * 1024 * 1024
    }
    /** The video of an entry (a video file, or the first video of a post): file id and size. */
    fun videoFileOf(item: Item): Pair<Int, Long>? {
        if (!item.isPost) return if (item.symbol == "video") item.mainFileId?.let { it to item.size } else null
        for (m in item.messages) { val p = parseContent(m.d("content") ?: J()); if (p.symbol == "video" && p.file != null) return p.file to p.size }
        return null
    }
    fun preloadNeighbor(item: Item) {
        val (fid, size) = videoFileOf(item) ?: return
        if (!CacheSettings.preloadVideos || fid in preloaded || streamWanted.containsKey(fid) || size <= 0 || fid in userFiles || !onWifi()) return
        preloaded += fid; preloadActive += fid
        TdClient.send(req("@type" to "downloadFile", "file_id" to fid, "priority" to 1, "offset" to 0, "limit" to minOf(2L * 1024 * 1024, size), "synchronous" to false))
    }

    fun onWifi(): Boolean = runCatching { netType() }.getOrNull() == "networkTypeWiFi"

    /** Background picture work waits while you watch or open something. */
    suspend fun waitForUser() { while (busyForUser) delay(400) }
    /** For thumbnails (a few KB): a moment's patience for a file the user is fetching, never for a player that merely stays open
     *  (a paused podcast keeps its stream registered – waiting for that held every thumbnail back for as long as the player was open). */
    suspend fun waitBriefly(maxMs: Long) { var t = 0L; while (userDownloads.get() > 0 && t < maxMs) { delay(200); t += 200 } }

    /** From the player's own thread: the stream is known even if the player opened the file before the app registered it. */
    fun ensureStream(fileId: Int) {
        if (streamWanted.putIfAbsent(fileId, 0L) != null) return
        TdClient.send(req("@type" to "downloadFile", "file_id" to fileId, "priority" to 32, "offset" to 0, "limit" to 0, "synchronous" to false))
        scope.launch { noteFile(TdClient.call(req("@type" to "getFile", "file_id" to fileId))) }
    }

    fun prefetchStream(fileId: Int) {
        pausePreloads(except = fileId)
        if (streamOffsets[fileId] != null) return
        streamOffsets[fileId] = 0
        streamWanted[fileId] = 0L
        TdClient.send(req("@type" to "downloadFile", "file_id" to fileId, "priority" to 32, "offset" to 0, "limit" to 0, "synchronous" to false))
        scope.launch { noteFile(TdClient.call(req("@type" to "getFile", "file_id" to fileId))) }   // a file that is already complete sends no update
    }

    fun stopStream(fileId: Int) {
        streamOffsets.remove(fileId); streamWanted.remove(fileId); fileStates.remove(fileId)
        TdClient.send(req("@type" to "cancelDownloadFile", "file_id" to fileId, "only_if_pending" to false))
        synchronized(streamLock) { streamLock.notifyAll() }
    }

    /** For the player's loading thread: waits until bytes at [offset] are on disk and returns (path, how many bytes are ready). Never touches the main thread. */
    fun streamReady(fileId: Int, offset: Long): Pair<String, Long>? {
        val deadline = System.currentTimeMillis() + 90_000
        var asked = -1L
        lastRead[fileId] = offset
        while (System.currentTimeMillis() < deadline) {
            if (!streamWanted.containsKey(fileId)) return null                 // the player was closed
            val st = fileStates[fileId]
            if (st != null) {
                val ready = when {
                    st.completed -> st.size - offset
                    offset >= st.dlOffset && offset < st.dlOffset + st.prefix -> st.dlOffset + st.prefix - offset
                    else -> 0L
                }
                if (ready > 0 && st.path.isNotEmpty()) return st.path to ready
                if (st.completed && offset >= st.size) return null
                // TDLib downloads from where it was started onwards; restart it only when the player jumped somewhere else
                val ahead = st.active && offset >= st.dlOffset && offset - (st.dlOffset + st.prefix) < 8L * 1024 * 1024
                if (!ahead && asked != offset) {
                    asked = offset; streamWanted[fileId] = offset
                    TdClient.send(req("@type" to "downloadFile", "file_id" to fileId, "priority" to 32, "offset" to offset, "limit" to 0, "synchronous" to false))
                }
            }
            synchronized(streamLock) { streamLock.wait(300) }
        }
        return null
    }

    /** Bytes [offset, offset+count) of a file; (re)starts a TDLib download at `offset` while they are not there yet. */
    suspend fun readStream(fileId: Int, offset: Long, count: Int, limit: Long = 0): ByteArray? {
        val deadline = System.currentTimeMillis() + 90_000
        while (System.currentTimeMillis() < deadline) {
            val f = TdClient.call(req("@type" to "getFile", "file_id" to fileId))
            if (f.type != "file") return null
            val local = f.d("local") ?: return null
            val path = local.s("path") ?: ""
            val completed = local.b("is_downloading_completed")
            val active = local.b("is_downloading_active")
            val dlOffset = local.i("download_offset")
            val prefix = local.i("downloaded_prefix_size")
            val size = f.i("size")
            val ready = when {
                completed -> size - offset
                offset >= dlOffset && offset < dlOffset + prefix -> dlOffset + prefix - offset
                else -> 0L
            }
            if (ready > 0 && path.isNotEmpty()) {
                return try {
                    kotlinx.coroutines.withContext(Dispatchers.IO) {
                        java.io.RandomAccessFile(path, "r").use { raf ->
                            raf.seek(offset)
                            val buf = ByteArray(minOf(count.toLong(), ready).toInt())
                            val n = raf.read(buf)
                            if (n <= 0) null else if (n < buf.size) buf.copyOf(n) else buf
                        }
                    }
                } catch (e: Exception) { null }
            }
            val aheadOfRunning = active && offset >= dlOffset && offset - (dlOffset + prefix) < 8L * 1024 * 1024
            if (fileId !in userFiles && !aheadOfRunning && !(active && streamOffsets[fileId] == offset)) {
                streamOffsets[fileId] = offset
                TdClient.send(req("@type" to "downloadFile", "file_id" to fileId, "priority" to 32, "offset" to offset, "limit" to limit, "synchronous" to false))
            }
            delay(40)
        }
        return null
    }
}

/** Names with numbers in the order people expect: "Урок_2" before "Урок_12" (numbers compared as numbers, letters without case). */
fun naturalCompare(a: String, b: String): Int {
    var i = 0; var j = 0
    while (i < a.length && j < b.length) {
        val ca = a[i]; val cb = b[j]
        if (ca.isDigit() && cb.isDigit()) {
            var ei = i; while (ei < a.length && a[ei].isDigit()) ei++
            var ej = j; while (ej < b.length && b[ej].isDigit()) ej++
            val na = a.substring(i, ei).trimStart('0'); val nb = b.substring(j, ej).trimStart('0')
            if (na.length != nb.length) return na.length - nb.length
            val c = na.compareTo(nb); if (c != 0) return c
            i = ei; j = ej
        } else {
            // spaces, "_", "-" and "." count alike, so "Заняття_1_2" and "Заняття 1.2" sort together
            val la = if (ca == '_' || ca == '-' || ca == '.') ' ' else ca.lowercaseChar(); val lb = if (cb == '_' || cb == '-' || cb == '.') ' ' else cb.lowercaseChar()
            if (la != lb) return la.compareTo(lb)
            i++; j++
        }
    }
    return (a.length - i) - (b.length - j)
}

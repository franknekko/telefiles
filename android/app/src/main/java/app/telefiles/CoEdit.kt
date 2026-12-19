package app.telefiles

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * Writing together in a text file, live, without a server (the same as CoEdit.swift on the Mac).
 *
 * Every character has an id of its own (a counter and the device). Typing sends only "these characters after that one" and "these are
 * gone" to the others over the direct connection; every device puts them in the same order (a replicated list: of two characters
 * inserted at the same place, the one with the higher id comes first), so all end with the same text – also when two type at the same
 * spot. Everyone starts from the text of the file (its characters get the same ids everywhere); who comes later gets the others' state.
 */
object CoEdit {
    data class Id(val c: Long, val s: String) : Comparable<Id> {
        override fun compareTo(other: Id) = if (c != other.c) c.compareTo(other.c) else s.compareTo(other.s)
        fun json() = JSONArray().put(c).put(s)
    }
    private fun idOf(a: JSONArray?) = if (a == null || a.length() < 2) null else Id(a.optLong(0), a.optString(1))
    class El(val id: Id, val after: Id?, val ch: Char, var del: Boolean)

    class Doc(val key: String, val chat: Long, base: String) {
        val site: String = Direct.myId.take(12)
        private val els = ArrayList<El>()
        private val byId = HashMap<Id, El>()
        private val pendingDel = HashSet<Id>()
        private var clock = 0L
        init {
            var prev: Id? = null
            base.forEachIndexed { i, ch -> val id = Id(i + 1L, "0"); val e = El(id, prev, ch, false); els.add(e); byId[id] = e; prev = id }
            clock = base.length.toLong()
        }
        @Synchronized fun text(): String = buildString { for (e in els) if (!e.del) append(e.ch) }
        @Synchronized private fun visible(pos: Int): El? { var n = 0; for (e in els) if (!e.del) { if (n == pos) return e; n++ }; return null }
        /** Inserts [e] at its place; false when it is known already. */
        @Synchronized fun integrate(e: El): Boolean {
            if (byId.containsKey(e.id)) return false
            var i = if (e.after == null) 0 else (els.indexOf(byId[e.after] ?: return false) + 1)
            while (i < els.size && els[i].id > e.id) i++
            els.add(i, e); byId[e.id] = e
            if (pendingDel.remove(e.id)) e.del = true
            if (e.id.c > clock) clock = e.id.c
            return true
        }
        @Synchronized fun localInsert(pos: Int, s: String): JSONObject {
            var after = if (pos > 0) visible(pos - 1)?.id else null
            val start = after
            val c0 = clock + 1
            for (ch in s) { clock++; val id = Id(clock, site); integrate(El(id, after, ch, false)); after = id }
            return JSONObject().put("t", "co-ins").put("key", key).put("chat", chat).put("site", site).put("c0", c0).put("after", start?.json() ?: JSONObject.NULL).put("s", s)
        }
        @Synchronized fun localDelete(pos: Int, len: Int): JSONObject {
            val ids = JSONArray(); var n = 0
            for (e in els) if (!e.del) { if (n in pos until pos + len) { e.del = true; ids.put(e.id.json()) }; n++; if (n >= pos + len) break }
            return JSONObject().put("t", "co-del").put("key", key).put("chat", chat).put("ids", ids)
        }
        @Synchronized fun remote(o: JSONObject) {
            when (o.optString("t")) {
                "co-ins" -> {
                    val site = o.optString("site"); val c0 = o.optLong("c0"); val s = o.optString("s")
                    var after = idOf(o.optJSONArray("after"))
                    for ((k, ch) in s.withIndex()) { val id = Id(c0 + k, site); integrate(El(id, after, ch, false)); after = id }
                }
                "co-del" -> { val a = o.optJSONArray("ids") ?: return; for (i in 0 until a.length()) idOf(a.optJSONArray(i))?.let { id -> byId[id]?.let { it.del = true } ?: pendingDel.add(id) } }
                "co-state" -> {
                    val a = o.optJSONArray("els") ?: return
                    for (i in 0 until a.length()) {
                        val x = a.optJSONArray(i) ?: continue
                        val id = Id(x.optLong(0), x.optString(1))
                        val after = if (x.isNull(2)) null else Id(x.optLong(2), x.optString(3))
                        val del = x.optInt(5) == 1
                        if (!integrate(El(id, after, x.optInt(4).toChar(), del)) && del) byId[id]?.del = true
                    }
                }
            }
        }
        /** Everything, in order (for a device that joins). Base characters are left out: everyone has them. */
        @Synchronized fun state(): JSONArray {
            val a = JSONArray()
            for (e in els) if (e.id.s != "0" || e.del) a.put(JSONArray().put(e.id.c).put(e.id.s).put(e.after?.c ?: JSONObject.NULL).put(e.after?.s ?: "").put(e.ch.code).put(if (e.del) 1 else 0))
            return a
        }
        /** The character before the cursor, so the cursor stays at its place when others type before it. */
        @Synchronized fun anchor(pos: Int): Id? = if (pos <= 0) null else visible(pos - 1)?.id
        @Synchronized fun posAfter(anchor: Id?): Int {
            if (anchor == null) return 0
            var n = 0
            for (e in els) { if (e.id == anchor) return if (e.del) n else n + 1; if (!e.del) n++ }
            return n
        }
    }

    var doc by mutableStateOf<Doc?>(null)
    var rev by mutableIntStateOf(0)
    var editors by mutableStateOf<Map<Long, Pair<String, Long>>>(emptyMap())        // user -> (name, until)
    var note by mutableStateOf<String?>(null)

    /** From another device (Direct). */
    fun onMessage(o: JSONObject) {
        val d = doc ?: return
        if (o.optString("key") != d.key) return
        when (o.optString("t")) {
            "co-ins", "co-del", "co-state" -> { d.remote(o); rev++ }
            "co-join" -> Direct.presence(d.chat, JSONObject().put("t", "co-state").put("key", d.key).put("chat", d.chat).put("els", d.state()))
            "co-here" -> { val uid = o.optLong("uid"); if (uid != Repo.myUserId) editors = editors + (uid to (o.optString("name") to System.currentTimeMillis() + 10_000)) }
            "co-saved" -> note = tr("{0} hat eine neue Version gespeichert", o.optString("name"))
        }
    }
    fun send(o: JSONObject) { doc?.let { Direct.presence(it.chat, o) } }
}

/** The text of a file, editable together with everyone who has it open right now. */
@Composable
fun CoEditor(item: Item, base: String, mono: Boolean, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    val key by produceState<String?>(null, item.id) { value = item.mainFileId?.let { Presence.keyOf(it) } }
    val k = key
    val paper = Color(0xFFFAF7F0); val ink = Color(0xFF26231E)
    if (k == null) { Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = Color.White) }; return }
    val doc = remember(k) { CoEdit.Doc(k, item.chatId, base).also { CoEdit.doc = it; CoEdit.editors = emptyMap(); CoEdit.note = null } }
    DisposableEffect(doc) { onDispose { if (CoEdit.doc === doc) CoEdit.doc = null } }
    var value by remember(doc) { mutableStateOf(TextFieldValue(base)) }
    var dirty by remember(doc) { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var myName by remember { mutableStateOf("") }
    LaunchedEffect(doc) {
        myName = runCatching { ChatData.userName(Repo.myUserId) }.getOrDefault("").ifBlank { android.os.Build.MODEL }
        CoEdit.send(JSONObject().put("t", "co-join").put("key", k).put("chat", item.chatId))
        while (true) {
            CoEdit.send(JSONObject().put("t", "co-here").put("key", k).put("chat", item.chatId).put("uid", Repo.myUserId).put("name", myName))
            CoEdit.editors = CoEdit.editors.filterValues { it.second > System.currentTimeMillis() }
            delay(3000)
        }
    }
    // what the others typed: the text changes, the cursor stays behind the same character
    val rev = CoEdit.rev
    LaunchedEffect(rev) {
        val t = doc.text()
        if (t != value.text) {
            val a = doc.anchor(value.selection.start)
            val p = doc.posAfter(a).coerceIn(0, t.length)
            value = TextFieldValue(t, TextRange(p)); dirty = true
        }
    }
    val cs = MaterialTheme.colorScheme
    Column(Modifier.fillMaxSize().statusBarsPadding().padding(top = 64.dp).padding(horizontal = 10.dp).navigationBarsPadding().imePadding()) {
        Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            val ed = CoEdit.editors.values.map { it.first }
            Box(Modifier.width((22 + 14 * (ed.size - 1).coerceAtLeast(0)).dp).height(24.dp)) {
                ed.take(3).forEachIndexed { i, n ->
                    Box(Modifier.offset(x = (14 * i).dp).size(24.dp).border(1.5.dp, Color.White, CircleShape).clip(CircleShape).background(cs.primary), contentAlignment = Alignment.Center) {
                        Text(n.take(1).uppercase(), color = cs.onPrimary, style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
            Text(CoEdit.note ?: when (ed.size) { 0 -> tr("Bearbeiten · wer die Datei jetzt öffnet, schreibt mit"); 1 -> tr("{0} schreibt mit", ed[0]); else -> tr("{0} und {1} weitere schreiben mit", ed[0], ed.size - 1) },
                Modifier.weight(1f).padding(start = 8.dp), color = Color.White, style = MaterialTheme.typography.labelLarge, maxLines = 1)
            TextButton({ onClose() }) { Text(tr("Fertig"), color = Color.White) }
            Button({
                saving = true
                scope.launch {
                    val ok = saveVersion(item, doc.text())
                    saving = false
                    if (ok) { dirty = false; CoEdit.note = tr("Als neue Version gespeichert"); CoEdit.send(JSONObject().put("t", "co-saved").put("key", k).put("chat", item.chatId).put("name", myName)) }
                    else CoEdit.note = tr("Speichern nicht möglich (darfst du in diesem Ordner etwas hinzufügen?)")
                }
            }, enabled = dirty && !saving) { Text(if (saving) tr("Speichert …") else tr("Speichern")) }
        }
        Surface(Modifier.fillMaxSize(), shape = RoundedCornerShape(14.dp), color = paper, shadowElevation = 6.dp) {
            BasicTextField(value, { nv ->
                val old = value.text; val new = nv.text
                if (new != old) {
                    // what changed: the same beginning and end, the middle was replaced
                    var p = 0; while (p < old.length && p < new.length && old[p] == new[p]) p++
                    var e = 0; while (e < old.length - p && e < new.length - p && old[old.length - 1 - e] == new[new.length - 1 - e]) e++
                    val delLen = old.length - p - e; val ins = new.substring(p, new.length - e)
                    if (delLen > 0) CoEdit.send(doc.localDelete(p, delLen))
                    if (ins.isNotEmpty()) CoEdit.send(doc.localInsert(p, ins))
                    dirty = true
                }
                value = nv
            }, Modifier.fillMaxSize().padding(horizontal = 18.dp, vertical = 16.dp),
                textStyle = TextStyle(color = ink, fontFamily = if (mono) FontFamily.Monospace else FontFamily.Default, fontSize = if (mono) 13.sp else 16.sp, lineHeight = if (mono) 19.sp else 25.sp),
                cursorBrush = SolidColor(cs.primary))
        }
    }
}

/** The text as a new version of the file in its folder; the old one goes (when you may delete there). */
private suspend fun saveVersion(item: Item, text: String): Boolean {
    val name = item.fileName ?: item.title
    val dir = java.io.File(Repo.app.cacheDir, "coedit/${System.nanoTime()}").apply { mkdirs() }
    val f = java.io.File(dir, name)
    runCatching { f.writeText(text) }.onFailure { return false }
    Repo.sendOwnCopy(f, item.chatId) ?: return false
    TdClient.call(req("@type" to "deleteMessages", "chat_id" to item.chatId, "message_ids" to JSONArray(item.messageIds), "revoke" to true))
    return true
}

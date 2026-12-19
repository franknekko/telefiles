package app.telefiles

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * Who is there in a shared folder: the members with their Telegram status (online, last seen), who is in this very folder right now, and
 * where the others are in a video or a song. "Here" and the play positions come from the other devices over the direct connection.
 */
object Presence {
    class Person(val id: Long, val name: String, val avatar: J, val status: String, val online: Boolean, val rank: Int, val here: Boolean)
    class Pos(val uid: Long, val name: String, val ms: Long, val dur: Long, val playing: Boolean, val at: Long)

    var people by mutableStateOf<List<Person>>(emptyList())
    var forChat by mutableStateOf(0L)
    var rev by mutableIntStateOf(0)
    private val here = ConcurrentHashMap<Long, ConcurrentHashMap<Long, Pair<String, Long>>>()        // chat -> user -> (name, until)
    private val positions = ConcurrentHashMap<String, ConcurrentHashMap<Long, Pos>>()              // file -> user -> position

    fun hereIn(chat: Long): List<Pair<Long, String>> = here[chat]?.filter { it.value.second > System.currentTimeMillis() && it.key != Repo.myUserId }?.map { it.key to it.value.first } ?: emptyList()
    fun positionsOf(key: String): List<Pos> = positions[key]?.values?.filter { System.currentTimeMillis() - it.at < 12_000 && it.uid != Repo.myUserId } ?: emptyList()

    /** From another device (Direct). */
    fun onMessage(o: JSONObject) {
        val uid = o.optLong("uid"); if (uid == 0L || uid == Repo.myUserId) return
        when (o.optString("t")) {
            "here" -> { here.getOrPut(o.optLong("chat")) { ConcurrentHashMap() }[uid] = o.optString("name") to System.currentTimeMillis() + 40_000; rev++ }
            "gone" -> { here[o.optLong("chat")]?.remove(uid); rev++ }
            "pos" -> {
                positions.getOrPut(o.optString("key")) { ConcurrentHashMap() }[uid] = Pos(uid, o.optString("name"), o.optLong("ms"), o.optLong("dur"), o.optBoolean("play"), System.currentTimeMillis())
                record(o.optString("key"), o.optLong("chat"), uid, o.optString("name"), o.optLong("ms"), o.optLong("dur"), System.currentTimeMillis())
                rev++
            }
        }
    }

    // ---- how far everyone got, kept (also when they are offline): every device keeps what it saw and passes it on when it meets another
    class Seen(val uid: Long, val name: String, val ms: Long, val dur: Long, val at: Long, val chat: Long) { val done get() = dur > 0 && ms >= dur - 15_000 }
    private val seen: ConcurrentHashMap<String, ConcurrentHashMap<Long, Seen>> by lazy {
        val m = ConcurrentHashMap<String, ConcurrentHashMap<Long, Seen>>()
        runCatching {
            val o = JSONObject(Repo.app.getSharedPreferences("telefiles", android.content.Context.MODE_PRIVATE).getString("presence_seen", "{}")!!)
            o.keys().forEach { k -> val a = o.getJSONArray(k); for (i in 0 until a.length()) { val x = a.getJSONObject(i); m.getOrPut(k) { ConcurrentHashMap() }[x.getLong("u")] = Seen(x.getLong("u"), x.optString("n"), x.optLong("ms"), x.optLong("d"), x.optLong("at"), x.optLong("c")) } }
        }
        m
    }
    private val io = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)
    @Volatile private var saveQueued = false
    fun record(key: String, chat: Long, uid: Long, name: String, ms: Long, dur: Long, at: Long) {
        if (key.isEmpty() || uid == 0L) return
        val m = seen.getOrPut(key) { ConcurrentHashMap() }
        val old = m[uid]
        if (old != null && old.at >= at) return
        m[uid] = Seen(uid, name.ifBlank { old?.name ?: "" }, ms, dur, at, chat)
        rev++
        if (!saveQueued) { saveQueued = true; io.launch { delay(5000); saveQueued = false; save() } }
    }
    private fun save() {
        val cut = System.currentTimeMillis() - 90L * 86_400_000
        val o = JSONObject()
        for ((k, m) in seen) { val a = org.json.JSONArray(); m.values.filter { it.at > cut }.forEach { a.put(JSONObject().put("u", it.uid).put("n", it.name).put("ms", it.ms).put("d", it.dur).put("at", it.at).put("c", it.chat)) }; if (a.length() > 0) o.put(k, a) }
        Repo.app.getSharedPreferences("telefiles", android.content.Context.MODE_PRIVATE).edit().putString("presence_seen", o.toString()).apply()
    }
    fun seenOf(key: String): List<Seen> = seen[key]?.values?.sortedByDescending { it.at } ?: emptyList()
    /** What this device knows, for a device it just met (only folders both may see). */
    fun db(allowed: (Long) -> Boolean): List<JSONObject> {
        val out = ArrayList<JSONObject>()
        for ((k, m) in seen) for (x in m.values) if (allowed(x.chat)) out += JSONObject().put("k", k).put("u", x.uid).put("n", x.name).put("ms", x.ms).put("d", x.dur).put("at", x.at).put("c", x.chat)
        return out
    }

    private var myName = ""
    private suspend fun me(): String { if (myName.isEmpty()) myName = runCatching { ChatData.userName(Repo.myUserId) }.getOrDefault("").ifBlank { android.os.Build.MODEL }; return myName }

    /** While a shared folder is open: tell the others every 15 s, and read who is online every 30 s. */
    suspend fun watch(chat: Long) {
        forChat = chat
        var n = 0
        try {
            while (true) {
                Direct.presence(chat, JSONObject().put("t", "here").put("chat", chat).put("uid", Repo.myUserId).put("name", me()))
                if (n % 2 == 0) load(chat)
                n++
                delay(15_000)
            }
        } finally {
            Direct.presence(chat, JSONObject().put("t", "gone").put("chat", chat).put("uid", Repo.myUserId))
            if (forChat == chat) forChat = 0L
        }
    }

    private suspend fun load(chat: Long) {
        val ids = LinkedHashSet<Long>()
        runCatching { Repo.folderMembers(chat).forEach { ids.add(it.id) } }
        hereIn(chat).forEach { ids.add(it.first) }
        val now = System.currentTimeMillis() / 1000
        val hereIds = hereIn(chat).map { it.first }.toSet()
        val out = ArrayList<Person>()
        for (id in ids) {
            if (id == Repo.myUserId || id == 0L) continue
            val u = TdClient.call(req("@type" to "getUser", "user_id" to id))
            if (u.type == "error") continue
            val name = listOf(u.s("first_name") ?: "", u.s("last_name") ?: "").filter { it.isNotBlank() }.joinToString(" ").ifBlank { tr("Unbekannt") }
            val st = u.d("status")
            val (text, online, rank) = when (st?.type) {
                "userStatusOnline" -> Triple("online", true, 1)
                "userStatusRecently" -> Triple(tr("kürzlich online"), false, 2)
                "userStatusOffline" -> { val w = st.i("was_online"); Triple(tr("zuletzt ") + ago(now - w, w), false, 3) }
                "userStatusLastWeek" -> Triple(tr("in dieser Woche online"), false, 4)
                "userStatusLastMonth" -> Triple(tr("in diesem Monat online"), false, 5)
                else -> Triple(tr("vor langer Zeit online"), false, 6)
            }
            val av = req("title" to name).also { o -> u.d("profile_photo")?.let { p -> o.put("photo", p) } }
            val h = id in hereIds
            out += Person(id, name, av, if (h) tr("gerade in diesem Ordner") else text, online || h, if (h) 0 else rank, h)
        }
        if (forChat == chat) people = out.sortedWith(compareBy({ it.rank }, { it.name.lowercase() }))
    }
    private fun ago(sec: Long, at: Long): String = when {
        sec < 60 -> tr("gerade eben")
        sec < 3600 -> tr("vor {0} Min.", sec / 60)
        sec < 86_400 -> tr("um ") + java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT, I18n.locale).format(java.util.Date(at * 1000))
        else -> tr("am ") + java.text.DateFormat.getDateInstance(java.text.DateFormat.SHORT, I18n.locale).format(java.util.Date(at * 1000))
    }

    /** Our own play position (every 2 s while something plays), for the others' timelines. */
    private var lastSent = 0L
    suspend fun report(key: String, ms: Long, dur: Long, playing: Boolean) {
        val chat = Repo.selected?.id ?: return
        if (!Direct.isShared(chat)) return
        val now = System.currentTimeMillis()
        if (now - lastSent < 2000) return
        lastSent = now
        record(key, chat, Repo.myUserId, me(), ms, dur, now)
        Direct.presence(chat, JSONObject().put("t", "pos").put("chat", chat).put("key", key).put("uid", Repo.myUserId).put("name", me()).put("ms", ms).put("dur", dur).put("play", playing))
    }
    /** The same file on every device: Telegram's unique id of the file. */
    suspend fun keyOf(fileId: Int): String? = TdClient.call(req("@type" to "getFile", "file_id" to fileId)).d("remote")?.s("unique_id")?.takeIf { it.isNotEmpty() }
}

/** Above the files of a shared folder: three faces and "Anna und 12 weitere sind online"; a tap shows everyone. */
@Composable
fun PresencePill(chat: Long, modifier: Modifier = Modifier) {
    if (!Direct.isShared(chat)) return
    LaunchedEffect(chat) { Presence.watch(chat) }
    val rev = Presence.rev
    val people = Presence.people.takeIf { Presence.forChat == chat } ?: emptyList()
    val hereN = remember(rev, people) { Presence.hereIn(chat).size }
    val online = people.filter { it.online }
    var open by remember { mutableStateOf(false) }
    val cs = MaterialTheme.colorScheme
    val shown = (people.filter { it.here } + online.filter { !it.here } + people.filter { !it.online }).distinctBy { it.id }.take(3)
    val text = when {
        people.isEmpty() && hereN == 0 -> tr("Wer ist da?")
        hereN > 0 -> (people.firstOrNull { it.here }?.name ?: tr("Jemand")) + (if (hereN > 1) tr(" und {0} weitere sind gerade hier", hereN - 1) else tr(" ist gerade hier")) + if (online.size > hereN) tr(" · {0} online", online.size) else ""
        online.isNotEmpty() -> online.first().name + if (online.size > 1) tr(" und {0} weitere sind online", online.size - 1) else tr(" ist online")
        else -> tr("Gerade niemand online · {0} Mitglieder", people.size)
    }
    Row(modifier.clip(RoundedCornerShape(20.dp)).clickable { open = true }.padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.width((22 + 14 * (shown.size - 1).coerceAtLeast(0)).dp).height(24.dp)) {
            shown.forEachIndexed { i, p ->
                Box(Modifier.offset(x = (14 * i).dp).size(24.dp).border(1.5.dp, cs.surface, CircleShape)) {
                    Avatar(p.avatar, 24)
                    if (p.online) Box(Modifier.align(Alignment.BottomEnd).size(7.dp).clip(CircleShape).background(if (p.here) cs.primary else Color(0xFF34A853)))
                }
            }
        }
        Spacer(Modifier.width(8.dp))
        Text(text, style = MaterialTheme.typography.labelLarge, color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
    if (open) GlassAlertDialog(onDismissRequest = { open = false },
        title = { Text(tr("Wer ist da?")) },
        text = {
            if (people.isEmpty()) Text(tr("Die Mitgliederliste eines Kanals zeigt Telegram nur seinen Admins. Wer gerade in diesem Ordner ist, erscheint hier, sobald sein Gerät direkt verbunden ist."),
                style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant)
            else LazyColumn(Modifier.heightIn(max = 420.dp)) {
                items(people, key = { it.id }) { p ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box { Avatar(p.avatar, 40); if (p.online) Box(Modifier.align(Alignment.BottomEnd).size(11.dp).border(2.dp, cs.surface, CircleShape).clip(CircleShape).background(if (p.here) cs.primary else Color(0xFF34A853))) }
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(p.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(p.status, style = MaterialTheme.typography.bodySmall, color = if (p.here) cs.primary else cs.onSurfaceVariant)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton({ open = false }) { Text("OK") } })
}

/** The others on the timeline of a video or song: their face at the place they are, with their name; and ours goes to them. */
@Composable
fun PlayMarkers(fileId: Int, posMs: Long, durMs: Long, playing: Boolean, modifier: Modifier = Modifier, light: Boolean = false) {
    val key by produceState<String?>(null, fileId) { value = Presence.keyOf(fileId) }
    val k = key ?: return
    LaunchedEffect(k, posMs / 2000, playing) { if (durMs > 0) Presence.report(k, posMs, durMs, playing) }
    val rev = Presence.rev
    var tick by remember { mutableIntStateOf(0) }
    LaunchedEffect(k) { while (true) { delay(3000); tick++ } }
    val others = remember(rev, tick, k) { Presence.positionsOf(k) }
    val seen = remember(rev, k) { Presence.seenOf(k) }
    if (others.isEmpty() && seen.none { it.uid != Repo.myUserId }) return
    val cs = MaterialTheme.colorScheme
    Column(modifier.fillMaxWidth()) {
    if (others.isNotEmpty()) BoxWithConstraints(Modifier.fillMaxWidth().height(30.dp)) {
        val w = maxWidth
        for (p in others) {
            // where they are now: when they are playing, their place moves on by itself between two messages
            val ms = if (p.playing) p.ms + (System.currentTimeMillis() - p.at) else p.ms
            val f = if (p.dur > 0) (ms.toFloat() / p.dur).coerceIn(0f, 1f) else 0f
            Column(Modifier.offset(x = (w - 22.dp) * f).width(22.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Box(Modifier.size(20.dp).border(1.5.dp, if (light) Color.White else cs.surface, CircleShape).clip(CircleShape).background(cs.primary), contentAlignment = Alignment.Center) {
                    Text(p.name.trim().take(1).uppercase(), color = cs.onPrimary, style = MaterialTheme.typography.labelSmall)
                }
                Box(Modifier.width(2.dp).height(6.dp).background(if (light) Color.White else cs.primary))
            }
        }
    }
    // the names, small, under the faces
    if (others.isNotEmpty()) Text(others.joinToString(" · ") { "${it.name.substringBefore(' ')} ${fmt(if (it.playing) it.ms + (System.currentTimeMillis() - it.at) else it.ms)}" },
        style = MaterialTheme.typography.labelSmall, color = if (light) Color.White else cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
    // who has watched or listened to it, and how far (kept, also while they are offline)
    val them = seen.filter { it.uid != Repo.myUserId }
    if (them.isNotEmpty()) {
        var open by remember { mutableStateOf(false) }
        Text("👁 " + them.first().name.substringBefore(' ') + (if (them.size > 1) tr(" und {0} weitere haben reingeschaut", them.size - 1) else tr(" hat reingeschaut")),
            Modifier.clip(RoundedCornerShape(8.dp)).clickable { open = true }.padding(vertical = 3.dp), style = MaterialTheme.typography.labelSmall,
            color = if (light) Color.White else cs.primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (open) GlassAlertDialog(onDismissRequest = { open = false }, title = { Text(tr("Wer hat es gesehen?")) },
            text = {
                LazyColumn(Modifier.heightIn(max = 420.dp)) {
                    items(seen, key = { it.uid }) { p ->
                        val f = if (p.dur > 0) (p.ms.toFloat() / p.dur).coerceIn(0f, 1f) else 0f
                        Column(Modifier.fillMaxWidth().padding(vertical = 7.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(if (p.uid == Repo.myUserId) "Du" else p.name, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(if (p.done) "fertig" else "${fmt(p.ms)} von ${fmt(p.dur)}", style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
                            }
                            androidx.compose.material3.LinearProgressIndicator(progress = { if (p.done) 1f else f }, Modifier.fillMaxWidth().padding(top = 4.dp).height(4.dp).clip(RoundedCornerShape(50)))
                            Text(whenText(p.at), style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant, modifier = Modifier.padding(top = 2.dp))
                        }
                    }
                }
            }, confirmButton = { TextButton({ open = false }) { Text("OK") } })
    }
    }
}
private fun whenText(at: Long): String {
    val s = (System.currentTimeMillis() - at) / 1000
    return when { s < 60 -> tr("gerade eben"); s < 3600 -> tr("vor {0} Min.", s / 60); s < 86_400 -> tr("vor {0} Std.", s / 3600); s < 172_800 -> tr("gestern"); else -> tr("vor {0} Tagen", s / 86_400) }
}
private fun fmt(ms: Long): String { val s = (ms / 1000).toInt(); return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60) }

package app.telefiles

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.DataInputStream
import java.io.File
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.BitSet
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Direct transfer between devices, like a torrent (protocol v2, the same as Direct.swift on the Mac).
 *
 * - Keys: every connection runs under one key – the key of your account (all folders; in the private settings channel) or the key of a
 *   shared folder (only that folder and the ones below it; a hidden message in the folder). Same key = may talk.
 * - Swarm: a file is cut into 1 MB pieces. Every device that wants it asks every connected device that has pieces for up to 8 of them at
 *   once (in order, so a video can be played early) and tells everyone about each new piece, so pieces spread from all to all.
 * - Telegram: only the device the file came from uploads it; the others see its progress. When it goes away, one device that has the
 *   whole file (the one with the lowest id) uploads it instead, and the first one cancels.
 * - Finding each other: Bonjour in the same network; beyond it, every device leaves its addresses in a hidden message (your settings
 *   channel; in a shared folder only while a file is moving) and the devices try to connect directly – and in the first 10 seconds of every
 *   minute both at once from a fixed port, which gets through many routers.
 */
object Direct {
    private const val SERVICE = "_tfdirect2._tcp."
    private const val MARKER = "TELEFILES-DIRECT v1"
    private const val FOLDER_MARKER = "TELEFILES-DIRECT-FOLDER v2"
    private const val ADDR_MARKER = "TELEFILES-DIRECT-ADDR v2"
    private const val CHAT_MARKER = "TELEFILES-DIRECT-CHAT v2"
    private val MAGIC = "TFD2".toByteArray()
    private const val PS = 1 shl 20          // piece size
    private const val WINDOW = 8             // pieces asked from one device at a time
    private const val MAX_SESSIONS = 24
    /** Telefiles' own hidden messages (keys, addresses): never shown as files. */
    fun isServiceText(t: String?) = t != null && t.startsWith("TELEFILES-DIRECT")

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val prefs get() = Repo.app.getSharedPreferences("telefiles", Context.MODE_PRIVATE)
    val myId: String by lazy {
        prefs.getString("direct_id", null) ?: UUID.randomUUID().toString().lowercase().also { prefs.edit().putString("direct_id", it).apply() }
    }
    var status by androidx.compose.runtime.mutableStateOf<String?>(null)
    var peers by androidx.compose.runtime.mutableIntStateOf(0)
    val enabled get() = prefs.getBoolean("direct", true)
    fun setEnabled(on: Boolean) { prefs.edit().putBoolean("direct", on).apply(); if (on) start(); DirectService.update(Repo.app) }
    /** Names of the connected devices (for the notification). */
    fun peerNames(): String = sessions.values.map { it.peerName }.distinct().joinToString(", ")

    // ================= keys =================
    private class Key(val id: String, val bytes: ByteArray, val scope: Long?, val chat: Boolean = false)   // scope null: your account – every folder; chat: a chat with other people
    private val keys = ConcurrentHashMap<String, Key>()
    private var accountKey: Key? = null
    private fun sha(b: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(b)
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    private fun unhex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    private fun keyOf(b: ByteArray, scope: Long?, chat: Boolean = false) = Key(hex(sha(b).copyOf(6)), b, scope, chat)
    private fun ancestors(chat: Long) = generateSequence(chat) { Repo.parent(it) }.take(40)
    private fun covers(k: Key, chat: Long) = k.scope == null || (if (k.chat) chat == k.scope else ancestors(chat).any { it == k.scope })
    /** The key of a shared folder [chat] lies in (not chat keys: nothing about addresses or presence goes into chats with people). */
    private fun folderKeyFor(chat: Long) = if (hiddenHere(chat)) null else keys.values.firstOrNull { it.scope != null && !it.chat && ancestors(chat).any { a -> a == it.scope } }

    // ---- chats with other people: switched on by hand (a key message in the chat; people without Telefiles see it once)
    /** Private chats and groups (not channels) can send directly. */
    fun canChatDirect(c: J): Boolean {
        val t = c.d("type") ?: return false
        return t.type == "chatTypePrivate" || t.type == "chatTypeBasicGroup" || (t.type == "chatTypeSupergroup" && !t.b("is_channel"))
    }
    fun chatDirectOn(chat: Long) = keys.values.any { it.chat && it.scope == chat }
    private fun saveChatKeys() {
        val o = JSONObject(); keys.values.filter { it.chat }.forEach { o.put(it.scope.toString(), android.util.Base64.encodeToString(it.bytes, android.util.Base64.NO_WRAP)) }
        prefs.edit().putString("direct_chat_keys", o.toString()).apply()
    }
    private fun loadChatKeys() {
        runCatching { val o = JSONObject(prefs.getString("direct_chat_keys", "{}")!!); o.keys().forEach { k -> val b = android.util.Base64.decode(o.getString(k), android.util.Base64.NO_WRAP); if (b.size == 32) keyOf(b, k.toLong(), true).let { keys[it.id] = it } } }
    }
    private fun addChatKey(chat: Long, b: ByteArray) {
        keys.values.filter { it.chat && it.scope == chat }.forEach { keys.remove(it.id) }
        keyOf(b, chat, true).let { keys[it.id] = it }
        saveChatKeys(); runCatching { register() }
    }
    /** On: a key message goes into the chat (or the one the other person made is taken). Off: the key messages go again. */
    suspend fun setChatDirect(chat: Long, on: Boolean): Boolean {
        if (on) {
            var k = scanKey(chat, CHAT_MARKER)
            if (k == null) {
                if (!postKey(chat, CHAT_MARKER, "📎 Telefiles: Direktübertragung eingeschaltet. Wer Telefiles hat, bekommt Dateien aus diesem Chat direkt von Gerät zu Gerät, wenn ihr im selben WLAN seid.")) return false
                delay(1500); k = scanKey(chat, CHAT_MARKER)
            }
            addChatKey(chat, k ?: return false)
            Repo.dlLog("Direkt: im Chat „${Repo.chats[chat]?.s("title") ?: chat}“ eingeschaltet")
        } else {
            keys.values.filter { it.chat && it.scope == chat }.forEach { k -> keys.remove(k.id); sessions.entries.removeAll { (_, s) -> (s.key === k).also { if (it) s.close() } } }
            saveChatKeys(); runCatching { register() }
            val r = TdClient.call(req("@type" to "searchChatMessages", "chat_id" to chat, "query" to CHAT_MARKER, "from_message_id" to 0, "offset" to 0, "limit" to 50))
            val ids = JSONArray(); r.a("messages").filter { it.d("content")?.d("text")?.s("text")?.startsWith(CHAT_MARKER) == true }.forEach { ids.put(it.i("id")) }
            if (ids.length() > 0) TdClient.call(req("@type" to "deleteMessages", "chat_id" to chat, "message_ids" to ids, "revoke" to true))
        }
        return true
    }

    private fun settingsChat(): Long? = Repo.chats.entries.firstOrNull { it.value.s("title") == Repo.SETTINGS_TITLE && Repo.isManaged(it.value) }?.key

    private suspend fun loadAccountKey(): ByteArray? {
        prefs.getString("direct_key", null)?.let { s -> runCatching { android.util.Base64.decode(s, android.util.Base64.NO_WRAP) }.getOrNull()?.takeIf { it.size == 32 }?.let { return it } }
        var sc = settingsChat()
        if (sc == null) {
            val r = TdClient.call(req("@type" to "createNewSupergroupChat", "title" to Repo.SETTINGS_TITLE, "is_channel" to true, "description" to "Interne Einstellungen von Telefiles (Synchronisierung). Bitte nicht löschen."))
            if (r.type == "error") return null
            sc = r.i("id"); Repo.chats[sc] = r
            TdClient.call(req("@type" to "addChatToList", "chat_id" to sc, "chat_list" to req("@type" to "chatListArchive")))
        }
        var found = scanKey(sc, MARKER)
        if (found == null) {
            postKey(sc, MARKER, "Dieser Schlüssel verbindet deine Geräte direkt miteinander. Bitte nicht löschen.")
            delay(3000)
            found = scanKey(sc, MARKER)
        }
        found?.let { prefs.edit().putString("direct_key", android.util.Base64.encodeToString(it, android.util.Base64.NO_WRAP)).apply() }
        return found
    }
    /** The oldest key message in [chat] wins (two devices may have made one at the same time). */
    private suspend fun scanKey(chat: Long, marker: String): ByteArray? {
        val r = TdClient.call(req("@type" to "searchChatMessages", "chat_id" to chat, "query" to marker, "from_message_id" to 0, "offset" to 0, "limit" to 50))
        var best: Pair<Long, ByteArray>? = null
        for (m in r.a("messages")) {
            val t = m.d("content")?.d("text")?.s("text") ?: continue
            if (!t.startsWith(marker)) continue
            val d = runCatching { android.util.Base64.decode(t.trim().lines().last(), android.util.Base64.NO_WRAP) }.getOrNull()?.takeIf { it.size == 32 } ?: continue
            if (best == null || m.i("id") < best.first) best = m.i("id") to d
        }
        return best?.second
    }
    private suspend fun postKey(chat: Long, marker: String, note: String): Boolean {
        val k = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val r = TdClient.call(req("@type" to "sendMessage", "chat_id" to chat, "input_message_content" to req("@type" to "inputMessageText",
            "text" to req("@type" to "formattedText", "text" to "$marker\n$note\n" + android.util.Base64.encodeToString(k, android.util.Base64.NO_WRAP)),
            "link_preview_options" to req("@type" to "linkPreviewOptions", "is_disabled" to true))))
        return r.type != "error"
    }

    /** Shared folders (more than one member) get a key of their own; who may post there makes it when there is none. */
    private suspend fun loadFolderKeys() {
        val cached = runCatching { JSONObject(prefs.getString("direct_folder_keys", "{}")!!) }.getOrDefault(JSONObject())
        val out = JSONObject()
        // hidden roots first, even if they are not in the folder list
        for (id in Repo.hidden) if (Repo.folders.none { it.id == id }) forgetFolder(id)
        for (f in Repo.folders) {
            if (f.isSaved) continue
            // hidden in Telefiles (or in the Papierkorb): a channel used for something else – nothing of Telefiles goes there, ever
            if (hiddenHere(f.id)) { forgetFolder(f.id); continue }
            prefs.getStringSet("direct_cleaned", emptySet())!!.let { d -> if (f.id.toString() in d) prefs.edit().putStringSet("direct_cleaned", d - f.id.toString()).apply() }      // shown again: hiding it later cleans again
            val chat = Repo.chats[f.id] ?: continue
            val sg = chat.d("type")?.i("supergroup_id")?.takeIf { it != 0L } ?: continue
            val g = TdClient.call(req("@type" to "getSupergroup", "supergroup_id" to sg))
            if (g.type == "error") continue
            var members = g.i("member_count")
            if (members == 0L) members = TdClient.call(req("@type" to "getSupergroupFullInfo", "supergroup_id" to sg)).i("member_count")
            if (members <= 1) continue
            var key = cached.optString(f.id.toString()).takeIf { it.isNotEmpty() }?.let { runCatching { android.util.Base64.decode(it, android.util.Base64.NO_WRAP) }.getOrNull() }?.takeIf { it.size == 32 }
            if (key == null) key = scanKey(f.id, FOLDER_MARKER)
            if (key == null && canPost(g)) {
                if (postKey(f.id, FOLDER_MARKER, "Dieser Schlüssel lässt die Geräte aller Mitglieder dieses Ordners Dateien direkt austauschen. Bitte nicht löschen.")) { delay(1500); key = scanKey(f.id, FOLDER_MARKER) }
            }
            if (key == null) continue
            out.put(f.id.toString(), android.util.Base64.encodeToString(key, android.util.Base64.NO_WRAP))
            val k = keyOf(key, f.id); keys[k.id] = k
        }
        prefs.edit().putString("direct_folder_keys", out.toString()).apply()
    }
    /** Shown / hidden changed: the folder keys are looked at again now (a hidden folder is cleaned at once). */
    fun foldersChanged() { if (started) scope.launch { runCatching { loadFolderKeys(); register() } } }
    /** Hidden by you (it or a folder above it) or in the Papierkorb. */
    fun hiddenHere(chat: Long) = ancestors(chat).any { it in Repo.hidden } || Repo.inTrashedTree(chat)
    /** A hidden folder: its key is forgotten, and Telefiles' messages there (keys, addresses) are removed – once. */
    private suspend fun forgetFolder(chat: Long) {
        keys.values.filter { !it.chat && it.scope == chat }.forEach { k -> keys.remove(k.id); sessions.entries.removeAll { (_, s) -> (s.key === k).also { if (it) s.close() } } }
        rendezvousMsgs.remove(chat)
        val done = prefs.getStringSet("direct_cleaned", emptySet())!!
        if (chat.toString() in done) return
        val ids = JSONArray()
        fun take(msgs: List<J>) { for (m in msgs) if (isServiceText(m.d("content")?.d("text")?.s("text")) && (0 until ids.length()).none { ids.getLong(it) == m.i("id") }) ids.put(m.i("id")) }
        for (q in listOf(FOLDER_MARKER, ADDR_MARKER, "TELEFILES-DIRECT", "TELEFILES")) {
            take(TdClient.call(req("@type" to "searchChatMessages", "chat_id" to chat, "query" to q, "from_message_id" to 0, "offset" to 0, "limit" to 100)).a("messages"))
        }
        // the search can miss: look through the latest messages as well
        var from = 0L
        for (page in 0 until 5) {
            val ms = TdClient.call(req("@type" to "getChatHistory", "chat_id" to chat, "from_message_id" to from, "offset" to 0, "limit" to 100, "only_local" to false)).a("messages")
            take(ms)
            if (ms.size <= 1) break
            from = ms.last().i("id")
        }
        if (ids.length() > 0) {
            val r = TdClient.call(req("@type" to "deleteMessages", "chat_id" to chat, "message_ids" to ids, "revoke" to true))
            val ok = r.type != "error"
            Repo.dlLog("Direkt: ausgeblendeter Ordner „${Repo.chats[chat]?.s("title") ?: chat}“ – ${ids.length()} Telefiles-Nachricht(en) " + if (ok) "entfernt" else tr("NICHT entfernt: {0} – nächster Versuch beim nächsten Start", r.s("message")))
            if (!ok) return
        }
        prefs.edit().putStringSet("direct_cleaned", done + chat.toString()).apply()
    }
    private fun canPost(g: J): Boolean {
        val st = g.d("status") ?: return false
        return st.type == "chatMemberStatusCreator" || (st.type == "chatMemberStatusAdministrator" && st.d("rights")?.b("can_post_messages") == true)
    }

    // ================= connections =================
    private var started = false
    private var server: ServerSocket? = null
    private var punchPort = 0
    private val sessions = ConcurrentHashMap<String, Session>()          // "device/key"
    private val connecting = ConcurrentHashMap.newKeySet<String>()
    private val known = ConcurrentHashMap<String, NsdServiceInfo>()
    private var nsdRef: NsdManager? = null
    private var reg: NsdManager.RegistrationListener? = null
    private var discovery: NsdManager.DiscoveryListener? = null
    private fun sk(dev: String, key: String) = "$dev/$key"
    private fun refreshPeers() { peers = sessions.values.map { it.peerId }.distinct().size }

    fun start() {
        if (started || !enabled) return
        started = true
        scope.launch {
            val k = loadAccountKey() ?: run { started = false; return@launch }
            accountKey = keyOf(k, null).also { keys[it.id] = it }
            runCatching { loadFolderKeys() }
            loadChatKeys()
            runCatching { Repo.app.cacheDir.resolve("direct").listFiles()?.forEach { if (System.currentTimeMillis() - it.lastModified() > 86_400_000L) it.deleteRecursively() } }
            val ss = runCatching { ServerSocket(0) }.getOrNull() ?: run { started = false; return@launch }
            server = ss
            punchPort = 20000 + (myId.hashCode() and 0x7fff) % 20000
            nsdRef = Repo.app.getSystemService(Context.NSD_SERVICE) as NsdManager
            register(); discover()
            Repo.sentListeners.add { old, m -> runCatching { sendSucceeded(old, m.i("id")) } }
            Repo.dlLog("Direkt: bereit (Gerät ${myId.take(8)}, ${keys.size} Schlüssel)")
            scope.launch { while (true) { val c = runCatching { ss.accept() }.getOrNull() ?: break; scope.launch { run(Session(c, false), null) } } }
            // every second a sign of life; every 2 s a new try in the network; nobody there for 30 s: the search starts again
            scope.launch {
                var tick = 0
                while (true) {
                    delay(1000); tick++
                    if (tick % 2 == 0) known.keys.forEach { tryConnect(it) }
                    if (tick % 30 == 0 && sessions.isEmpty()) runCatching { discover() }
                    for (s in sessions.values) { if (System.currentTimeMillis() - s.lastRecv > 15_000) s.close() else s.post(1, JSONObject().put("t", "ping")) }
                    runCatching { tickSwarms() }
                    if (tick % 4 == 0) runCatching { reportUploads(); watchTakeOver() }
                    if (tick % 600 == 0) runCatching { loadFolderKeys(); register() }
                }
            }
            // beyond the network: addresses through Telegram, every minute
            scope.launch { while (true) { runCatching { internetRound() }; val s = (System.currentTimeMillis() / 1000) % 60; delay(((110 - s) % 60 + 1) * 1000L) } }
        }
    }

    private fun register() {
        val nsd = nsdRef ?: return; val ss = server ?: return
        reg?.let { runCatching { nsd.unregisterService(it) } }
        val info = NsdServiceInfo().apply {
            serviceName = myId; serviceType = SERVICE; port = ss.localPort
            keys.keys.chunked(18).forEachIndexed { i, c -> setAttribute("k$i", c.joinToString(",")) }
        }
        val l = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(i: NsdServiceInfo) {}
            override fun onRegistrationFailed(i: NsdServiceInfo, e: Int) { Repo.dlLog("Direkt: Anmeldung im Netz fehlgeschlagen ($e)") }
            override fun onServiceUnregistered(i: NsdServiceInfo) {}
            override fun onUnregistrationFailed(i: NsdServiceInfo, e: Int) {}
        }
        reg = l
        nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, l)
    }
    private fun discover() {
        val nsd = nsdRef ?: return
        discovery?.let { runCatching { nsd.stopServiceDiscovery(it) } }
        val l = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(t: String) {}
            override fun onStartDiscoveryFailed(t: String, e: Int) {}
            override fun onStopDiscoveryFailed(t: String, e: Int) {}
            override fun onDiscoveryStopped(t: String) {}
            override fun onServiceLost(i: NsdServiceInfo) { known.remove(i.serviceName.lowercase()) }
            override fun onServiceFound(i: NsdServiceInfo) { known[i.serviceName.lowercase()] = i; tryConnect(i.serviceName.lowercase()) }
        }
        discovery = l
        nsd.discoverServices(SERVICE, NsdManager.PROTOCOL_DNS_SD, l)
    }

    /** The keys this device and [theirs] have in common – one connection per common key. */
    private fun common(theirs: Collection<String>) = theirs.mapNotNull { keys[it] }
    private fun tryConnect(dev: String) {
        val i = known[dev] ?: return
        val nsd = nsdRef ?: return
        if (dev == myId || sessions.size >= MAX_SESSIONS || !connecting.add("nsd:$dev")) return
        @Suppress("DEPRECATION")
        nsd.resolveService(i, object : NsdManager.ResolveListener {
            override fun onResolveFailed(s: NsdServiceInfo, e: Int) { connecting.remove("nsd:$dev") }
            override fun onServiceResolved(s: NsdServiceInfo) {
                val theirs = s.attributes.filterKeys { it.startsWith("k") }.values.flatMap { String(it ?: ByteArray(0)).split(',') }.filter { it.isNotEmpty() }
                val todo = common(theirs).filter { !sessions.containsKey(sk(dev, it.id)) }
                val host = s.host
                if (host == null || todo.isEmpty()) { connecting.remove("nsd:$dev"); return }
                scope.launch {
                    for (k in todo) runCatching { Socket().also { it.connect(InetSocketAddress(host, s.port), 5000) } }.getOrNull()?.let { run(Session(it, true, k), dev) }
                    connecting.remove("nsd:$dev")
                }
            }
        })
    }

    private fun run(s: Session, expecting: String?) {
        try {
            s.handshake()
            val key = sk(s.peerId, s.key!!.id)
            // both devices may connect at the same time: both keep the connection that the device with the lower id started
            fun preferred(x: Session) = (if (x.initiator) myId else x.peerId) == minOf(myId, x.peerId)
            val old = sessions[key]
            if (s.peerId == myId || (old != null && preferred(old) && !preferred(s) && System.currentTimeMillis() - old.lastRecv < 15_000)) { s.close(); return }
            old?.close(); sessions[key] = s; refreshPeers()
            Repo.dlLog("Direkt: verbunden mit ${s.peerName} (${if (s.key!!.scope == null) tr("eigenes Gerät") else tr("geteilter Ordner")}${if (s.remote) tr(", übers Internet") else ""})")
            joinSwarms(s)
            sendTook()
            // how far everyone got in videos and songs: what each side knows (only folders both may see)
            Presence.db { c -> covers(s.key!!, c) }.chunked(800).forEach { part -> s.post(1, JSONObject().put("t", "posdb").put("e", JSONArray(part))) }
            s.readLoop { t, body -> handle(s, t, body) }
        } catch (_: Throwable) { }
        s.close()
        val key = s.key?.let { sk(s.peerId, it.id) }
        if (key != null && sessions[key] === s) { sessions.remove(key); Repo.dlLog("Direkt: Verbindung zu ${s.peerName} getrennt") }
        for (sw in swarms.values) { sw.members.remove(s.tag); sw.inflight.entries.removeAll { it.value.first == s.tag } }
        refreshPeers()
    }

    // ================= swarm =================
    private class Swarm(val id: String, val chat: Long, val name: String, val size: Long, val origin: String, val originName: String, @Volatile var file: File, val receiving: Boolean, val only: Boolean = false) {
        val n = ((size + PS - 1) / PS).toInt().coerceAtLeast(1)
        val have = BitSet(n)
        val members = ConcurrentHashMap<String, BitSet>()                  // session tag -> its pieces
        val inflight = ConcurrentHashMap<Int, Pair<String, Long>>()        // piece -> (session tag, asked at)
        var raf: RandomAccessFile? = null
        val t0 = System.currentTimeMillis()
        @Volatile var bytesIn = 0L; @Volatile var bytesOut = 0L; @Volatile var lastActive = System.currentTimeMillis()
        @Volatile var job: Repo.PackJob? = null
        // Telegram side (for a device that receives)
        @Volatile var msg: J? = null
        @Volatile var lastUp = System.currentTimeMillis(); @Volatile var upFrac: Float? = null; @Volatile var upT0 = 0L; @Volatile var upF0 = 0f
        @Volatile var took = false; @Volatile var tookMsg = 0L; @Volatile var tookBy: String? = null
        @Volatile var placed = false
        val tookSeen = ConcurrentHashMap.newKeySet<String>()
        val complete get() = have.cardinality() >= n
    }
    private val swarms = ConcurrentHashMap<String, Swarm>()
    private fun bits(b: BitSet) = android.util.Base64.encodeToString(b.toByteArray(), android.util.Base64.NO_WRAP)
    private fun unbits(s: String) = BitSet.valueOf(android.util.Base64.decode(s, android.util.Base64.NO_WRAP))

    /** Sessions that may carry files of [chat]: one per device, the account key first. */
    private fun sessionsFor(chat: Long): List<Session> =
        sessions.values.filter { it.key?.let { k -> covers(k, chat) } == true }.groupBy { it.peerId }.values.map { l -> l.firstOrNull { it.key?.scope == null } ?: l.first() }

    private fun offerMsg(sw: Swarm) = JSONObject().put("t", "offer").put("id", sw.id).put("chat", sw.chat).put("name", sw.name).put("size", sw.size).put("origin", sw.origin).put("oname", sw.originName).put("only", sw.only)
    private fun announce(sw: Swarm, s: Session) { s.post(1, offerMsg(sw)); s.post(1, JSONObject().put("t", "have").put("id", sw.id).put("bits", bits(sw.have))) }
    /** A new connection hears about every file that is moving right now (and that it may see). */
    private fun joinSwarms(s: Session) {
        for (sw in swarms.values) if (System.currentTimeMillis() - sw.lastActive < 1_800_000 && s.key?.let { covers(it, sw.chat) } == true && (!sw.have.isEmpty || sw.receiving)) announce(sw, s)
    }

    private fun handle(s: Session, type: Int, body: ByteArray) {
        if (type == 3) { piece(s, body); return }
        if (type != 1) return
        val o = JSONObject(String(body))
        // a chat with another person has another id on each side: the key says which chat it is here
        if (s.key?.chat == true) { if (o.has("chat")) o.put("chat", s.key!!.scope); if (o.optString("t") in setOf("posdb", "here", "gone", "pos")) return }
        val id = o.optString("id")
        when (o.optString("t")) {
            "offer" -> {
                val chat = o.optLong("chat"); val name = o.optString("name").replace('/', '-'); val size = o.optLong("size")
                if (swarms[id] != null) { s.post(1, JSONObject().put("t", "have").put("id", id).put("bits", bits(swarms[id]!!.have))); return }
                val only = o.optBoolean("only")
                // a big file from one of your own devices (your account key): taken at once in the WLAN, even when the folder is not offline here – that is what makes big files fast
                val ownBig = s.key?.scope == null && s.key?.chat != true && size >= 10_000_000L && Repo.onWifi() && Repo.app.cacheDir.usableSpace > size + 500_000_000L
                if (id.isEmpty() || name.isEmpty() || size <= 0 || s.key?.let { covers(it, chat) } != true || !(only || Offline.folderOn(chat) || s.key?.chat == true || ownBig)) return
                // too big for Telegram, only sent directly: there is no other way to get it, so it is taken when there is room (into Download/Telefiles)
                val dir = if (only) directDir() else File(Repo.app.cacheDir, "direct/$id")
                if (only && dir.usableSpace < size + 500_000_000L) { Repo.dlLog("Direkt: „$name“ (${Repo.formatSize(size)}) passt nicht mehr auf das Handy"); return }
                dir.mkdirs()
                var f = File(dir, name); var n = 2
                while (only && f.exists()) { f = File(dir, name.substringBeforeLast('.') + " $n" + (if (name.contains('.')) "." + name.substringAfterLast('.') else "")); n++ }
                val sw = Swarm(id, chat, name, size, o.optString("origin"), o.optString("oname", s.peerName), f, true, only)
                runCatching { sw.raf = RandomAccessFile(f, "rw").also { it.setLength(size) } }.onFailure { return }
                if (swarms.putIfAbsent(id, sw) != null) return
                synchronized(incomingNames) { incomingNames.add(chat to name) }
                val pj = Repo.PackJob(tr("„{0}“ direkt", name)); pj.name = name; pj.symbol = "doc"; pj.folderId = chat; pj.phase = tr("Empfange …"); pj.localPath = null
                Repo.packJobs = Repo.packJobs + pj; sw.job = pj
                Repo.dlLog("Direkt: empfange „$name“ (${Repo.formatSize(size)})")
                // tell everyone else that may see it too: they can join and help
                for (x in sessionsFor(chat)) announce(sw, x)
            }
            "have" -> {
                val sw = swarms[id] ?: return
                val first = sw.members.put(s.tag, unbits(o.optString("bits"))) == null
                if (first) s.post(1, JSONObject().put("t", "have").put("id", id).put("bits", bits(sw.have)))
                schedule(sw)
            }
            "got" -> { val sw = swarms[id] ?: return; sw.members.getOrPut(s.tag) { BitSet(sw.n) }.set(o.optInt("p")); schedule(sw) }
            "req" -> {
                val sw = swarms[id] ?: return; val p = o.optInt("p")
                if (p !in 0 until sw.n || !sw.have.get(p)) { s.post(1, JSONObject().put("t", "nope").put("id", id).put("p", p)); return }
                s.postPiece(sw, p)
            }
            "nope" -> { val sw = swarms[id] ?: return; sw.inflight.remove(o.optInt("p")); sw.members[s.tag]?.clear(o.optInt("p")); schedule(sw) }
            "up" -> {
                val sw = swarms[id] ?: return
                sw.lastUp = System.currentTimeMillis()
                val f = o.optDouble("f").toFloat()
                if (sw.upFrac == null || f > sw.upFrac!! || f < sw.upF0) {
                    if (sw.upT0 == 0L || f < sw.upF0) { sw.upT0 = System.currentTimeMillis(); sw.upF0 = f }
                    sw.upFrac = f
                    for (x in sessionsFor(sw.chat)) if (x !== s) x.post(1, o)          // passed on: not everyone is connected to the sender
                }
                if (sw.complete && !sw.took) ghost(sw)
            }
            "took" -> took(id, o.optString("by"), s)
            "posdb" -> { val a = o.optJSONArray("e") ?: return; for (i in 0 until a.length()) { val x = a.optJSONObject(i) ?: continue; if (s.key?.let { covers(it, x.optLong("c")) } == true) Presence.record(x.optString("k"), x.optLong("c"), x.optLong("u"), x.optString("n"), x.optLong("ms"), x.optLong("d"), x.optLong("at")) } }
            "here", "gone", "pos" -> if (s.key?.let { covers(it, o.optLong("chat")) } == true) Presence.onMessage(o)
            "co-ins", "co-del", "co-state", "co-join", "co-here", "co-saved" -> if (s.key?.let { covers(it, o.optLong("chat")) } == true) CoEdit.onMessage(o)
        }
    }

    private fun schedule(sw: Swarm) {
        if (!sw.receiving || sw.complete) return
        for ((tag, theirs) in sw.members) {
            val s = sessions.values.firstOrNull { it.tag == tag } ?: continue
            var count = sw.inflight.values.count { it.first == tag }
            var i = sw.have.nextClearBit(0)
            while (count < WINDOW && i < sw.n) {
                if (!sw.inflight.containsKey(i) && theirs.get(i)) {
                    if (sw.inflight.putIfAbsent(i, tag to System.currentTimeMillis()) == null) { s.post(1, JSONObject().put("t", "req").put("id", sw.id).put("p", i)); count++ }
                }
                i = sw.have.nextClearBit(i + 1)
            }
        }
    }

    private fun piece(s: Session, body: ByteArray) {
        val bb = ByteBuffer.wrap(body)
        val idLen = bb.get().toInt() and 0xff
        val id = String(body, 1, idLen); bb.position(1 + idLen)
        val p = bb.int
        val sw = swarms[id] ?: return
        if (!sw.receiving || p !in 0 until sw.n || sw.have.get(p)) { sw.inflight.remove(p); return }
        val off = 1 + idLen + 4
        val len = body.size - off
        synchronized(sw) { sw.raf?.let { it.seek(p.toLong() * PS); it.write(body, off, len) } ?: return }
        sw.have.set(p); sw.inflight.remove(p); sw.bytesIn += len; sw.lastActive = System.currentTimeMillis()
        val got = JSONObject().put("t", "got").put("id", id).put("p", p)
        for (x in sessionsFor(sw.chat)) if (sw.members.containsKey(x.tag)) x.post(1, got)
        if (sw.complete) finish(sw) else schedule(sw)
    }

    /** Where files that are only sent directly land (they have no Telegram copy). */
    private fun directDir(): File {
        val pub = File(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS), "Telefiles")
        return if (runCatching { pub.mkdirs(); pub.canWrite() }.getOrDefault(false)) pub else File(Repo.app.getExternalFilesDir(android.os.Environment.DIRECTORY_DOWNLOADS), "Telefiles")
    }

    private fun finish(sw: Swarm) {
        synchronized(sw) { runCatching { sw.raf?.close() }; sw.raf = null }
        if (sw.only) {
            // nothing comes from Telegram: it stays where it is, the row opens it a while longer
            sw.placed = true
            Repo.dlLog("Direkt: „${sw.name}“ angekommen (nur direkt, nicht in Telegram) – gespeichert in ${sw.file.parent}")
            sw.job?.let { j -> j.localPath = sw.file.path; j.frac = 1f; j.phase = tr("Nur direkt · nicht in Telegram · in Download/Telefiles") }
            scope.launch { delay(600_000); sw.job?.let { Repo.packJobs = Repo.packJobs - it }; sw.job = null }
            return
        }
        sw.lastUp = System.currentTimeMillis()
        Repo.dlLog("Direkt: „${sw.name}“ angekommen (${Repo.formatSize(sw.size)} in ${(System.currentTimeMillis() - sw.t0) / 1000} s, von ${sw.members.size} Gerät(en))")
        val early = sw.msg
        if (early != null) scope.launch { runCatching { place(sw, early) } }
        else { sw.job?.localPath = sw.file.path; ghost(sw) }
    }

    /** Every second: progress rows, asking again for pieces that did not come, the sender's row, tidying up. */
    private fun tickSwarms() {
        val now = System.currentTimeMillis()
        for (sw in swarms.values) {
            if (sw.receiving && !sw.complete) {
                sw.inflight.entries.removeAll { now - it.value.second > 20_000 }
                schedule(sw)
                val done = sw.have.cardinality().toLong() * PS
                sw.job?.let { j -> j.frac = sw.have.cardinality().toFloat() / sw.n; j.phase = tr("Empfange · ") + rateText(minOf(done, sw.size), sw.size, sw.bytesIn, sw.t0) + tr(" · von {0} Gerät(en)", sw.members.size) }
            }
            if (!sw.receiving) {
                // the sender: one row while devices are fetching from it (a file that only goes directly: as long as it is offered)
                val busy = (now - sw.lastActive < 10_000 && sw.bytesOut > 0) || sw.only
                if (busy && sw.job == null) { val pj = Repo.PackJob(tr("„{0}“ direkt", sw.name)); pj.name = sw.name; pj.symbol = "doc"; Repo.packJobs = Repo.packJobs + pj; sw.job = pj }
                sw.job?.let { j ->
                    if (!busy) { Repo.packJobs = Repo.packJobs - j; sw.job = null }
                    else if (sw.only && sw.bytesOut == 0L) { j.frac = 0f; j.phase = tr("Nur direkt (zu groß für Telegram) · wartet auf verbundene Geräte") }
                    else { val el = maxOf((now - sw.t0) / 1000.0, 0.5); j.frac = 0f; j.phase = (if (sw.only) tr("Nur direkt · ") else tr("Verteile direkt · ")) + tr("{0} Gerät(e) · ", sw.members.size) + android.text.format.Formatter.formatShortFileSize(Repo.app, (sw.bytesOut / el).toLong()) + "/s" }
                }
            }
            if (now - sw.lastActive > 1_800_000 && (sw.placed || !sw.receiving || !sw.complete)) {
                swarms.remove(sw.id); sw.job?.let { Repo.packJobs = Repo.packJobs - it }
                // nobody had the rest any more: given up, Telegram brings it
                if (sw.receiving && !sw.complete) { synchronized(sw) { runCatching { sw.raf?.close() } }; sw.file.parentFile?.deleteRecursively(); Offline.kick(500) }
            }
        }
    }

    // ================= presence =================
    /** A folder with members of other accounts (it has a folder key). */
    fun isShared(chat: Long) = folderKeyFor(chat) != null
    /** "I am in this folder" / "I am at 1:23 in this video" – to the devices of the others in the folder. */
    fun presence(chat: Long, o: JSONObject) { for (s in sessionsFor(chat)) if (s.key?.scope != null || s.peerId != myId) s.post(1, o) }

    // ================= sending =================
    /** A file that is being uploaded into [chat]: every device that may see the folder can fetch it from here at once. */
    fun offer(file: File, chat: Long, msgId: Long = 0) {
        if (!enabled || !file.isFile || file.length() == 0L) return
        val id = UUID.randomUUID().toString()
        val sw = Swarm(id, chat, file.name, file.length(), myId, android.os.Build.MODEL, file, false)
        sw.have.set(0, sw.n)
        swarms[id] = sw
        if (msgId != 0L) { outs[id] = Out(chat, msgId, file.name); saveOuts() }
        val to = sessionsFor(chat)
        if (to.isEmpty()) { known.keys.forEach { tryConnect(it) }; Repo.dlLog("Direkt: noch kein Gerät verbunden – „${file.name}“ geht los, sobald eins da ist (30 Min.)") }
        for (s in to) announce(sw, s)
        scope.launch { runCatching { rendezvous(chat) } }
    }

    /** Too big for Telegram: only sent directly – to your other devices, and in shared folders / chats with direct sending to the others' devices. */
    fun offerDirectOnly(file: File, chat: Long) {
        if (!file.isFile) return
        val id = UUID.randomUUID().toString()
        val sw = Swarm(id, chat, file.name, file.length(), myId, android.os.Build.MODEL, file, false, only = true)
        sw.have.set(0, sw.n)
        swarms[id] = sw
        val to = sessionsFor(chat)
        Repo.dlLog("Direkt: „${file.name}“ (${Repo.formatSize(file.length())}) nur direkt angeboten – ${to.size} Gerät(e) verbunden")
        if (to.isEmpty()) known.keys.forEach { tryConnect(it) }
        for (s in to) announce(sw, s)
        scope.launch { runCatching { rendezvous(chat) } }
    }

    // ================= Telegram side =================
    /** What this device offered and is uploading to Telegram: its progress goes to the others; kept across restarts. */
    private class Out(val chat: Long, val msg: Long, val name: String)
    private val outs: ConcurrentHashMap<String, Out> by lazy {
        ConcurrentHashMap<String, Out>().also { m -> runCatching { val o = JSONObject(prefs.getString("direct_outs2", "{}")!!); o.keys().forEach { k -> val x = o.getJSONObject(k); m[k] = Out(x.getLong("chat"), x.getLong("msg"), x.optString("name")) } } }
    }
    private fun saveOuts() { val o = JSONObject(); outs.forEach { (k, v) -> o.put(k, JSONObject().put("chat", v.chat).put("msg", v.msg).put("name", v.name)) }; prefs.edit().putString("direct_outs2", o.toString()).apply() }
    private class TookDone(val chat: Long, val name: String, val size: Long, val msg: Long, val at: Long)
    private val tookDone = java.util.Collections.synchronizedList(mutableListOf<TookDone>())
    private val tookQueue = ConcurrentHashMap<String, Pair<Long, String>>()            // file id -> (chat, by): told to everyone as soon as possible
    private val incomingNames = mutableSetOf<Pair<Long, String>>()

    private fun broadcast(chat: Long, o: JSONObject) { for (s in sessionsFor(chat)) s.post(1, o) }

    private suspend fun reportUploads() {
        for ((id, o) in outs) {
            val u = Repo.uploads.firstOrNull { it.id == o.msg }
            val f = if (u != null) (if (u.size > 0) u.uploaded.toDouble() / u.size else 0.0) else {
                val r = TdClient.call(req("@type" to "getMessage", "chat_id" to o.chat, "message_id" to o.msg))
                if (r.type == "error" || !r.has("sending_state")) { outs.remove(id); saveOuts(); 1.0 } else 0.0
            }
            broadcast(o.chat, JSONObject().put("t", "up").put("id", id).put("f", f))
        }
    }

    private fun ghost(sw: Swarm) {
        val j = sw.job ?: return
        val f = sw.upFrac
        j.frac = f ?: 0f
        j.phase = if (sw.tookBy != null) tr("Schon da · ein anderes Gerät lädt es zu Telegram hoch")
        else if (f != null) {
            val el = (System.currentTimeMillis() - sw.upT0) / 1000.0
            val bytes = ((f - sw.upF0) * sw.size).toLong()
            val speed = if (el > 3 && bytes > 0) bytes / el else 0.0
            var t = tr("Schon da · Telegram-Upload {0} %", (f * 100).toInt())
            if (speed > 0) t += " · " + android.text.format.Formatter.formatShortFileSize(Repo.app, speed.toLong()) + tr("/s · noch ") + etaText((1f - f) * sw.size / speed)
            "$t · ${sw.originName}"
        } else tr("Schon da · wartet auf den Upload von {0}", sw.originName)
    }

    /** No word about the Telegram upload for a while (the sender went away) and the message is not there: one device that has the whole
     *  file uploads it – the one with the lowest id among those connected (only in WLAN). */
    private fun watchTakeOver() {
        val now = System.currentTimeMillis()
        for (sw in swarms.values) {
            if (sw.only || !sw.receiving || !sw.complete || sw.placed || sw.took || sw.tookBy != null || now - sw.lastUp < 90_000 || !sw.file.exists()) continue
            if (Repo.offlineNow || !Repo.onWifi()) continue
            val others = sw.members.filter { it.value.cardinality() >= sw.n }.keys.mapNotNull { t -> sessions.values.firstOrNull { it.tag == t }?.peerId }
            if (others.any { it < myId }) continue
            takeOver(sw)
        }
    }
    private fun takeOver(sw: Swarm) {
        sw.took = true
        scope.launch {
            val msg = Repo.sendOwnCopy(sw.file, sw.chat)
            if (msg == null) { sw.took = false; sw.lastUp = System.currentTimeMillis(); return@launch }
            sw.tookMsg = msg
            sw.job?.let { Repo.packJobs = Repo.packJobs - it }; sw.job = null
            Repo.dlLog("Direkt: vom Absender nichts mehr gehört – „${sw.name}“ wird von hier zu Telegram hochgeladen")
            tookQueue[sw.id] = sw.chat to myId
            sendTook()
        }
    }
    private fun sendTook() { for ((id, v) in tookQueue) broadcast(v.first, JSONObject().put("t", "took").put("id", id).put("by", v.second)) }

    /** Someone else uploads it now: the sender cancels its own upload; everyone passes the news on once. */
    private fun took(id: String, by: String, from: Session) {
        val sw = swarms[id]
        if (sw != null && !sw.tookSeen.add(by)) return
        if (sw != null && by != myId) { sw.tookBy = by; ghost(sw); broadcast(sw.chat, JSONObject().put("t", "took").put("id", id).put("by", by)) }
        val o = outs.remove(id) ?: return
        saveOuts()
        scope.launch {
            val r = TdClient.call(req("@type" to "getMessage", "chat_id" to o.chat, "message_id" to o.msg))
            if (r.type == "error" || !r.has("sending_state")) return@launch
            TdClient.call(req("@type" to "deleteMessages", "chat_id" to o.chat, "message_ids" to JSONArray().put(o.msg), "revoke" to true))
            Repo.uploads = Repo.uploads.filter { it.id != o.msg }
            Repo.dlLog("Direkt: ${from.peerName} hat das Hochladen von „${o.name}“ übernommen – hier abgebrochen")
        }
    }

    /** TDLib finished sending a message. */
    private fun sendSucceeded(old: Long, new: Long) {
        outs.entries.firstOrNull { it.value.msg == old }?.let { (k, o) -> outs.remove(k); saveOuts(); broadcast(o.chat, JSONObject().put("t", "up").put("id", k).put("f", 1.0)) }
        val sw = swarms.values.firstOrNull { it.took && it.tookMsg == old } ?: return
        sw.placed = true
        tookQueue.remove(sw.id)
        tookDone.add(TookDone(sw.chat, sw.name, sw.size, new, System.currentTimeMillis()))
        tookDone.removeAll { System.currentTimeMillis() - it.at > 86_400_000L }
        Repo.dlLog("Direkt: „${sw.name}“ von hier zu Telegram hochgeladen")
        Offline.kick(500)
    }

    /** A message arrived: when its file came here directly already, it is put where the offline folder keeps it (no second download). */
    suspend fun messageArrived(m: J) {
        if (m.has("sending_state")) return          // a message this device is sending itself
        val chat = m.i("chat_id")
        val c = m.d("content")
        if (c?.type == "messageText") {
            val t = c.d("text")?.s("text") ?: return
            if (t.startsWith(CHAT_MARKER)) {
                // the other person switched it on: taken here too (the oldest key message of the chat counts)
                scanKey(chat, CHAT_MARKER)?.let { if (!chatDirectOn(chat) || keys.values.none { k -> k.chat && k.scope == chat && k.bytes.contentEquals(it) }) { addChatKey(chat, it); Repo.dlLog("Direkt: im Chat „${Repo.chats[chat]?.s("title") ?: chat}“ eingeschaltet (von der anderen Seite)") } }
            } else if (isServiceText(t)) addrMessage(chat, t)
            return
        }
        if (swarms.isEmpty() && tookDone.isEmpty()) return
        val p = parseContent(c ?: return)
        val name = p.name?.replace('/', '-') ?: return
        // uploaded from here after taking over, and now the sender's message came after all: ours goes again (same file twice)
        synchronized(tookDone) { tookDone.firstOrNull { it.chat == chat && it.name == name && (it.size == p.size || p.size == 0L) && it.msg != m.i("id") }?.also { tookDone.remove(it) } }?.let { t ->
            TdClient.call(req("@type" to "deleteMessages", "chat_id" to t.chat, "message_ids" to JSONArray().put(t.msg), "revoke" to true))
            Repo.dlLog("Direkt: „$name“ kam doch noch vom Absender – die eigene Kopie wird entfernt")
            return
        }
        val sw = swarms.values.firstOrNull { it.receiving && !it.placed && it.chat == chat && it.name == name && (it.size == p.size || p.size == 0L) } ?: return
        if (sw.took && sw.tookMsg != 0L) {
            TdClient.call(req("@type" to "deleteMessages", "chat_id" to chat, "message_ids" to JSONArray().put(sw.tookMsg), "revoke" to true))
            Repo.uploads = Repo.uploads.filter { it.id != sw.tookMsg }
        }
        // still coming in: placed as soon as it is complete (the offline sync leaves it alone until then)
        if (!sw.complete) { sw.msg = m; return }
        place(sw, m)
    }

    private suspend fun place(sw: Swarm, m: J) {
        val p = parseContent(m.d("content") ?: return)
        sw.job?.let { Repo.packJobs = Repo.packJobs - it }; sw.job = null
        val fid = p.file ?: return
        val uid = TdClient.call(req("@type" to "getFile", "file_id" to fid)).d("remote")?.s("unique_id")?.takeIf { it.isNotEmpty() } ?: return
        sw.placed = true
        synchronized(incomingNames) { incomingNames.remove(sw.chat to sw.name) }
        Offline.adopt(uid, sw.name, sw.file)?.let { sw.file = it; Repo.dlLog("Direkt: „${sw.name}“ war schon da, wird nicht noch einmal geladen") }
        Offline.kick(300)
    }

    /** The offline sync does not download a file that is coming in directly right now (or is complete and waits for its message). */
    fun expects(chat: Long, name: String): Boolean =
        swarms.values.any { it.receiving && !it.placed && it.chat == chat && Offline.safe(it.name) == name && (it.took || it.complete || System.currentTimeMillis() - it.lastActive < 120_000) && it.file.exists() }

    // ================= beyond the network =================
    private class Cand(val host: String, val port: Int)
    private class Remote(val dev: String, val name: String, val keys: List<String>, val cands: List<Cand>, val punch: List<Cand>, val at: Long)
    private val remotes = ConcurrentHashMap<String, Remote>()
    @Volatile private var publicV4: String? = null
    private var lastPosted = ""
    private val rendezvousMsgs = ConcurrentHashMap<Long, Long>()          // shared folder -> our address message there

    /** Our addresses: the network ones (for the same network without Bonjour), global IPv6, and the public IPv4 (asked from a STUN server). */
    private fun myAddr(): JSONObject {
        val c = JSONArray(); val port = server?.localPort ?: 0
        runCatching {
            for (ni in java.net.NetworkInterface.getNetworkInterfaces()) {
                if (!ni.isUp || ni.isLoopback) continue
                for (a in ni.inetAddresses) {
                    val h = a.hostAddress?.substringBefore('%') ?: continue
                    if (a is java.net.Inet4Address && a.isSiteLocalAddress) c.put(JSONObject().put("h", h).put("p", port))
                    if (a is java.net.Inet6Address && !a.isLinkLocalAddress && !a.isSiteLocalAddress && !h.lowercase().startsWith("fd") && !h.lowercase().startsWith("fc")) c.put(JSONObject().put("h", h).put("p", port))
                }
            }
        }
        val pub = JSONArray()
        publicV4?.let { c.put(JSONObject().put("h", it).put("p", port)); pub.put(JSONObject().put("h", it).put("p", punchPort)) }
        return JSONObject().put("dev", myId).put("name", android.os.Build.MODEL).put("keys", JSONArray(keys.keys.toList())).put("c", c).put("q", pub)
    }

    /** Once a minute: refresh our public address, leave our addresses in the settings channel, read the others', connect. */
    private suspend fun internetRound() {
        if (!started || accountKey == null) return
        publicV4 = stun() ?: publicV4
        val sc = settingsChat() ?: return
        val a = myAddr()
        val body = a.toString()
        val stale = System.currentTimeMillis() - prefs.getLong("direct_addr_at", 0) > 15 * 60_000
        if (body != lastPosted || stale) {
            postAddr(sc, a, prefs.getLong("direct_addr_msg", 0)).let { if (it != 0L) prefs.edit().putLong("direct_addr_msg", it).putLong("direct_addr_at", System.currentTimeMillis()).apply() }
            lastPosted = body
        }
        readAddrs(sc)
        for (chat in swarms.values.filter { System.currentTimeMillis() - it.lastActive < 1_800_000 }.map { it.chat }.distinct()) {
            val k = folderKeyFor(chat) ?: continue
            readAddrs(k.scope!!)
        }
        // remove our address from shared folders where nothing moves any more
        for ((chat, msg) in rendezvousMsgs) if (swarms.values.none { it.chat == chat && System.currentTimeMillis() - it.lastActive < 600_000 }) {
            TdClient.call(req("@type" to "deleteMessages", "chat_id" to chat, "message_ids" to JSONArray().put(msg), "revoke" to true)); rendezvousMsgs.remove(chat)
        }
        connectRemotes()
    }
    /** A file moves in a shared folder: our addresses go there too, so members elsewhere can reach us (removed again afterwards). */
    private suspend fun rendezvous(chat: Long) {
        val k = folderKeyFor(chat) ?: return
        val folder = k.scope!!
        if (rendezvousMsgs.containsKey(folder)) return
        val id = postAddr(folder, myAddr(), 0)
        if (id != 0L) rendezvousMsgs[folder] = id
    }
    private suspend fun postAddr(chat: Long, a: JSONObject, old: Long): Long {
        val text = ADDR_MARKER + "\n" + a.put("t", System.currentTimeMillis() / 1000).toString()
        val content = req("@type" to "inputMessageText", "text" to req("@type" to "formattedText", "text" to text), "link_preview_options" to req("@type" to "linkPreviewOptions", "is_disabled" to true))
        if (old != 0L) {
            val r = TdClient.call(req("@type" to "editMessageText", "chat_id" to chat, "message_id" to old, "input_message_content" to content))
            if (r.type != "error") return old
        }
        val r = TdClient.call(req("@type" to "sendMessage", "chat_id" to chat, "input_message_content" to content))
        return if (r.type == "error") 0L else r.i("id")
    }
    private suspend fun readAddrs(chat: Long) {
        val r = TdClient.call(req("@type" to "searchChatMessages", "chat_id" to chat, "query" to ADDR_MARKER, "from_message_id" to 0, "offset" to 0, "limit" to 100))
        for (m in r.a("messages")) m.d("content")?.d("text")?.s("text")?.let { addrMessage(chat, it) }
    }
    private fun addrMessage(chat: Long, text: String) {
        if (!text.startsWith(ADDR_MARKER)) return
        val o = runCatching { JSONObject(text.substringAfter('\n')) }.getOrNull() ?: return
        val dev = o.optString("dev"); if (dev.isEmpty() || dev == myId) return
        val at = o.optLong("t") * 1000
        if (System.currentTimeMillis() - at > 3_600_000) return
        fun cands(a: JSONArray?) = (0 until (a?.length() ?: 0)).mapNotNull { a!!.optJSONObject(it) }.map { Cand(it.optString("h"), it.optInt("p")) }.filter { it.host.isNotEmpty() && it.port > 0 }
        val ks = o.optJSONArray("keys")?.let { a -> (0 until a.length()).map { a.optString(it) } } ?: emptyList()
        val old = remotes[dev]
        if (old != null && old.at > at) return
        remotes[dev] = Remote(dev, o.optString("name", tr("Gerät")), ks, cands(o.optJSONArray("c")), cands(o.optJSONArray("q")), at)
    }
    /** Direct tries to every address; in the first 10 s of the minute also the "both at once" way through the routers. */
    private fun connectRemotes() {
        for (r in remotes.values) {
            if (System.currentTimeMillis() - r.at > 3_600_000) { remotes.remove(r.dev); continue }
            val todo = common(r.keys).filter { !sessions.containsKey(sk(r.dev, it.id)) }
            if (todo.isEmpty() || !connecting.add("net:${r.dev}")) continue
            scope.launch {
                try {
                    val k = todo.first()
                    var ok = false
                    for (c in r.cands) {
                        val sock = runCatching { Socket().also { it.connect(InetSocketAddress(c.host, c.port), 3000) } }.getOrNull() ?: continue
                        ok = true; scope.launch { run(Session(sock, true, k, remote = !c.host.startsWith("192.168.") && !c.host.startsWith("10.")), r.dev) }; break
                    }
                    if (!ok && r.punch.isNotEmpty()) punch(r, k)
                } finally { connecting.remove("net:${r.dev}") }
            }
        }
    }
    private suspend fun punch(r: Remote, k: Key) {
        val start = System.currentTimeMillis()
        while (System.currentTimeMillis() - start < 11_000) {
            for (c in r.punch) {
                val s = runCatching {
                    Socket().also { it.reuseAddress = true; it.bind(InetSocketAddress(punchPort)); it.connect(InetSocketAddress(c.host, c.port), 1000) }
                }.getOrNull()
                if (s != null) {
                    Repo.dlLog("Direkt: Verbindung zu ${r.name} durch den Router geöffnet")
                    // both started: the device with the lower id leads the greeting
                    run(Session(s, myId < r.dev, if (myId < r.dev) k else null, remote = true), r.dev); return
                }
            }
            delay(1000)
        }
    }
    /** The public IPv4 as a STUN server sees it (from our punch port). */
    private fun stun(): String? = runCatching {
        java.net.DatagramSocket(null).use { ds ->
            ds.reuseAddress = true; runCatching { ds.bind(InetSocketAddress(punchPort)) }.onFailure { ds.bind(InetSocketAddress(0)) }
            ds.soTimeout = 2500
            val tx = ByteArray(12).also { SecureRandom().nextBytes(it) }
            val q = ByteBuffer.allocate(20).putShort(1).putShort(0).putInt(0x2112A442).put(tx).array()
            ds.send(java.net.DatagramPacket(q, q.size, InetAddress.getByName("stun.l.google.com"), 19302))
            val buf = ByteArray(512); val pk = java.net.DatagramPacket(buf, buf.size); ds.receive(pk)
            val bb = ByteBuffer.wrap(buf, 0, pk.length); bb.position(20)
            while (bb.remaining() >= 4) {
                val t = bb.short.toInt() and 0xffff; val len = bb.short.toInt() and 0xffff
                val v = ByteArray(len); bb.get(v); if (len % 4 != 0) bb.position(bb.position() + (4 - len % 4))
                if ((t == 0x20 || t == 1) && len >= 8 && v[1].toInt() == 1) {
                    val ip = ByteArray(4) { i -> if (t == 0x20) (v[4 + i].toInt() xor (0x2112A442 shr (24 - 8 * i))).toByte() else v[4 + i] }
                    return@runCatching InetAddress.getByAddress(ip).hostAddress
                }
            }
            null
        }
    }.getOrNull()

    // ================= text =================
    private fun etaText(sec: Double): String { val s = Math.ceil(sec).toInt(); return if (s < 60) "$s s" else if (s < 3600) "${s / 60} min ${s % 60} s" else "${s / 3600} h ${(s % 3600) / 60} min" }
    /** "45 % · 12,4 MB/s · noch 8 s" */
    private fun rateText(done: Long, total: Long, moved: Long, since: Long): String {
        val el = maxOf((System.currentTimeMillis() - since) / 1000.0, 0.2); val speed = moved / el
        var t = "${if (total > 0) (done * 100 / total).toInt() else 0} %"
        if (moved > 0) t += " · " + android.text.format.Formatter.formatShortFileSize(Repo.app, speed.toLong()) + "/s"
        if (speed > 1000 && done < total) t += tr(" · noch ") + etaText((total - done) / speed)
        return t
    }

    // ================= one connection =================
    /** 4-byte length, then AES-GCM (nonce = direction + counter). First byte inside: 1 = JSON, 3 = a piece ([id length][id][piece no.][data]). */
    private class Session(val sock: Socket, val initiator: Boolean, var key: Key? = null, val remote: Boolean = false) {
        var peerId = ""
        var peerName = tr("Gerät")
        val tag = UUID.randomUUID().toString()
        private val inp = DataInputStream(sock.getInputStream().buffered(1 shl 16))
        private val out = sock.getOutputStream().buffered(1 shl 16)
        private var aes: SecretKeySpec? = null
        private var sendCtr = 0L; private var recvCtr = 0L
        @Volatile var lastRecv = System.currentTimeMillis()
        // one writer per connection: the reading side never waits for writing (two devices writing at once would block each other)
        private val queue = java.util.concurrent.Executors.newSingleThreadExecutor()
        @Volatile private var closed = false

        fun close() { closed = true; runCatching { sock.close() }; queue.shutdownNow() }

        private fun hmac(k: ByteArray, d: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").also { it.init(SecretKeySpec(k, "HmacSHA256")) }.doFinal(d)
        fun handshake() {
            sock.soTimeout = 10_000
            val mine = ByteArray(16).also { SecureRandom().nextBytes(it) }
            val theirs = ByteArray(16)
            if (initiator) {
                out.write(MAGIC); out.write(unhex(key!!.id)); out.write(mine); out.flush()
                val m = ByteArray(4); inp.readFully(m); require(m.contentEquals(MAGIC)); inp.readFully(theirs)
            } else {
                val m = ByteArray(4); inp.readFully(m); require(m.contentEquals(MAGIC))
                val kid = ByteArray(6); inp.readFully(kid); inp.readFully(theirs)
                key = keys[hex(kid)] ?: throw IllegalStateException("unknown key")
                out.write(MAGIC); out.write(mine); out.flush()
            }
            val salt = if (initiator) mine + theirs else theirs + mine
            val prk = hmac(salt, key!!.bytes)
            aes = SecretKeySpec(hmac(prk, "tfdirect v2".toByteArray() + byteArrayOf(1)), "AES")
            sendFrame(1, JSONObject().put("t", "hello").put("dev", myId).put("name", android.os.Build.MODEL).toString().toByteArray())
            val (type, body) = readFrame()          // fails when the other side has another key
            val o = JSONObject(String(body))
            require(type.toInt() == 1 && o.optString("t") == "hello")
            peerId = o.getString("dev").lowercase()
            o.optString("name").takeIf { it.isNotBlank() }?.let { peerName = it }
            sock.soTimeout = 15_000
            sock.tcpNoDelay = true
        }
        private fun nonce(dirInit: Boolean, ctr: Long): ByteArray = ByteBuffer.allocate(12).put(if (dirInit) 0 else 1).put(0).put(0).put(0).putLong(ctr).array()
        @Synchronized private fun sendFrame(type: Int, payload: ByteArray) {
            val c = Cipher.getInstance("AES/GCM/NoPadding"); c.init(Cipher.ENCRYPT_MODE, aes, GCMParameterSpec(128, nonce(initiator, sendCtr)))
            sendCtr++
            val ct = c.doFinal(byteArrayOf(type.toByte()) + payload)
            out.write(ByteBuffer.allocate(4).putInt(ct.size).array()); out.write(ct); out.flush()
        }
        private fun readFrame(): Pair<Byte, ByteArray> {
            val len = inp.readInt(); require(len in 17..(PS + 4096))
            val body = ByteArray(len); inp.readFully(body)
            val c = Cipher.getInstance("AES/GCM/NoPadding"); c.init(Cipher.DECRYPT_MODE, aes, GCMParameterSpec(128, nonce(!initiator, recvCtr))); recvCtr++
            val plain = c.doFinal(body)
            return plain[0] to plain.copyOfRange(1, plain.size)
        }
        fun post(type: Int, o: JSONObject) { if (!closed) runCatching { queue.execute { runCatching { sendFrame(type, o.toString().toByteArray()) }.onFailure { close() } } } }
        fun postPiece(sw: Swarm, p: Int) {
            if (closed) return
            runCatching {
                queue.execute {
                    runCatching {
                        val len = minOf(PS.toLong(), sw.size - p.toLong() * PS).toInt()
                        val idb = sw.id.toByteArray()
                        val buf = ByteArray(1 + idb.size + 4 + len)
                        buf[0] = idb.size.toByte(); System.arraycopy(idb, 0, buf, 1, idb.size)
                        ByteBuffer.wrap(buf, 1 + idb.size, 4).putInt(p)
                        RandomAccessFile(sw.file, "r").use { it.seek(p.toLong() * PS); it.readFully(buf, 1 + idb.size + 4, len) }
                        sendFrame(3, buf)
                        sw.bytesOut += len; sw.lastActive = System.currentTimeMillis()
                    }.onFailure { if (it is java.io.IOException && !sw.file.exists()) Unit else close() }
                }
            }
        }
        fun readLoop(on: (Int, ByteArray) -> Unit) {
            while (true) {
                val (type, body) = readFrame()
                lastRecv = System.currentTimeMillis()
                on(type.toInt(), body)
            }
        }
    }
}

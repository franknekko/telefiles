package app.telefiles

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.isActive
import java.io.File
import java.nio.ByteOrder

/**
 * Waveforms of audio files: 900 peaks (0…1) per file, the same format as on the OKTAVS website (one byte per point, base64).
 * They are computed once (when a file is on the device anyway, or in the background in WLAN for files up to 100 MB),
 * kept locally and shared through the settings channel ("TELEFILES-WAVES v1"), so the Mac can use them later too.
 * Key: the file's remote unique id (the same on every device).
 */
object Waves {
    private const val MARKER = "TELEFILES-WAVES v1"
    private const val N = 900
    private val map = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val loud = java.util.concurrent.ConcurrentHashMap<String, Double>()      // key -> integrated loudness (LUFS, like the OKTAVS website)
    private val used = java.util.concurrent.ConcurrentHashMap<String, Long>()      // key -> day (epoch days) it was last shown
    private val pos = java.util.concurrent.ConcurrentHashMap<String, Long>()       // key -> where you stopped listening (ms)
    private val last = java.util.concurrent.ConcurrentHashMap<String, Long>()      // key -> when you last listened (epoch ms)
    private val done = java.util.concurrent.ConcurrentHashMap<String, Long>()      // key -> when you finished it (epoch ms; less than a minute left counts)
    private val dur = java.util.concurrent.ConcurrentHashMap<String, Long>()       // key -> length (ms), as the player found it
    private fun today() = System.currentTimeMillis() / 86_400_000L
    private fun touch(k: String) { val d = today(); if ((used[k] ?: 0L) < d) { used[k] = d; saveLocal() } }
    var rev by mutableIntStateOf(0)
    private var loaded = false
    private var dirty = false
    /** Pinned folders and files (in their order), shared with the Mac and other phones: whoever changed them last wins. */
    private var pinsAt = 0L
    private var pinsList: List<String> = emptyList()
    // the YouTube channels, shared the same way (the newer list wins)
    private var ytAt = 0L
    private var ytList = org.json.JSONArray()
    fun ytChanged(list: org.json.JSONArray) { load(); ytList = list; ytAt = System.currentTimeMillis(); dirty = true; saveLocal(); schedulePush() }
    /** The view of each folder ("list", "gallery"; the web app also has "compact"), shared with the web app: per folder the newer one wins. */
    private val views = java.util.concurrent.ConcurrentHashMap<String, Pair<String, Long>>()
    fun viewChanged(folderId: Long, mode: Int) {
        load(); views[folderId.toString()] = (if (mode == 2) "gallery" else "list") to System.currentTimeMillis(); dirty = true; saveLocal(); schedulePush()
    }
    /** Channels put away from the feed, shared with the web app and other phones: the newer list wins, the first time both are kept. */
    private var hidAt = 0L
    private var hidList: List<Long> = emptyList()
    fun feedHiddenChanged(list: Set<Long>) { load(); hidList = list.toList(); hidAt = System.currentTimeMillis(); dirty = true; saveLocal(); schedulePush() }
    fun pinsChanged(list: List<String>) {
        load(); pinsList = list; pinsAt = System.currentTimeMillis(); dirty = true; saveLocal(); schedulePush()
    }
    private var pushJob: kotlinx.coroutines.Job? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val busy = java.util.Collections.synchronizedSet(HashSet<Int>())
    private val tried = java.util.Collections.synchronizedSet(HashSet<Int>())

    private val file get() = File(Repo.app.filesDir, "waves.json")
    private fun load() {
        if (loaded) return; loaded = true
        runCatching {
            val o = org.json.JSONObject(file.readText())
            val w = o.optJSONObject("w") ?: o                       // older files were just the map
            w.keys().forEach { k -> map[k] = w.getString(k) }
            o.optJSONObject("u")?.let { u -> u.keys().forEach { k -> used[k] = u.getLong(k) } }
            o.optJSONObject("l")?.let { l -> l.keys().forEach { k -> loud[k] = l.getDouble(k) } }
            o.optJSONObject("p")?.let { q -> q.keys().forEach { k -> pos[k] = q.getLong(k) } }
            o.optJSONObject("t")?.let { q -> q.keys().forEach { k -> last[k] = q.getLong(k) } }
            o.optJSONObject("f")?.let { q -> q.keys().forEach { k -> done[k] = q.getLong(k) } }
            o.optJSONObject("d")?.let { q -> q.keys().forEach { k -> dur[k] = q.getLong(k) } }
            o.optJSONObject("pins")?.let { p -> pinsAt = p.optLong("at"); pinsList = p.optJSONArray("list")?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: emptyList() }
            o.optJSONObject("yt")?.let { p -> ytAt = p.optLong("at"); ytList = p.optJSONArray("list") ?: org.json.JSONArray() }
            o.optJSONObject("feedHidden")?.let { p -> hidAt = p.optLong("at"); hidList = p.optJSONArray("list")?.let { a -> (0 until a.length()).map { a.getLong(it) } } ?: emptyList() }
            o.optJSONObject("views")?.let { v -> v.keys().forEach { k -> v.optJSONArray(k)?.let { a -> views[k] = a.getString(0) to a.optLong(1) } } }
        }
        // the views chosen before they were shared: as very old entries, so a choice made elsewhere wins
        if (views.isEmpty() && !Repo.app.getSharedPreferences("telefiles", android.content.Context.MODE_PRIVATE).getBoolean("views_shared", false)) {
            Repo.viewModes.forEach { (id, m) -> if (m == 2) views[id.toString()] = "gallery" to 1L }
            Repo.app.getSharedPreferences("telefiles", android.content.Context.MODE_PRIVATE).edit().putBoolean("views_shared", true).apply()
            if (views.isNotEmpty()) dirty = true
        }
    }
    private fun json(): org.json.JSONObject {
        val w = org.json.JSONObject(); map.forEach { (k, v) -> w.put(k, v) }
        val u = org.json.JSONObject(); used.forEach { (k, v) -> u.put(k, v) }
        val l = org.json.JSONObject(); loud.forEach { (k, v) -> l.put(k, v) }
        val q = org.json.JSONObject(); pos.forEach { (k, v) -> q.put(k, v) }
        val t = org.json.JSONObject(); last.forEach { (k, v) -> t.put(k, v) }
        val f = org.json.JSONObject(); done.forEach { (k, v) -> f.put(k, v) }
        val d = org.json.JSONObject(); dur.forEach { (k, v) -> d.put(k, v) }
        return org.json.JSONObject().put("v", 1).put("w", w).put("u", u).put("l", l).put("p", q).put("t", t).put("f", f).put("d", d)
            .put("pins", org.json.JSONObject().put("at", pinsAt).put("list", org.json.JSONArray(pinsList)))
            .put("yt", org.json.JSONObject().put("at", ytAt).put("list", ytList))
            .put("feedHidden", org.json.JSONObject().put("at", hidAt).put("list", org.json.JSONArray(hidList)))
            .put("views", org.json.JSONObject().also { v -> views.forEach { (k, e) -> v.put(k, org.json.JSONArray().put(e.first).put(e.second)) } })
    }
    private fun saveLocal() { runCatching { file.writeText(json().toString()) } }
    /** Waveforms that nobody looked at for 180 days are forgotten. */
    private fun prune() {
        val limit = today() - 180
        val old = (map.keys + pos.keys + last.keys + done.keys).toSet().filter { (used[it] ?: today().also { d -> used[it] = d }) < limit }
        old.forEach { map.remove(it); used.remove(it); loud.remove(it); pos.remove(it); last.remove(it); done.remove(it); dur.remove(it) }
        if (old.isNotEmpty()) { dirty = true; saveLocal() }
    }

    fun encode(p: FloatArray): String { val b = ByteArray(p.size) { (p[it].coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte() }; return android.util.Base64.encodeToString(b, android.util.Base64.NO_WRAP) }
    fun decode(s: String): FloatArray? = runCatching { val b = android.util.Base64.decode(s, android.util.Base64.DEFAULT); FloatArray(b.size) { (b[it].toInt() and 0xFF) / 255f } }.getOrNull()

    private suspend fun uniqueId(fileId: Int): String? = TdClient.call(req("@type" to "getFile", "file_id" to fileId)).d("remote")?.s("unique_id")?.takeIf { it.isNotEmpty() }

    private fun cutOff(p: FloatArray): Boolean { val tail = p.size / 4; return p.size >= 100 && (p.size - tail until p.size).all { p[it] < 0.012f } }

    /** Where you stopped listening (ms); 0 when you listened to the end or never started. Shared with your other devices. */
    /** Where to go on: a little before the saved place, so you find back into it – 3 s, 10 s after more than an hour away, 20 s after more than a day. */
    suspend fun posFor(fileId: Int): Long {
        load(); val k = uniqueId(fileId) ?: return 0L; val p = pos[k] ?: return 0L
        val away = System.currentTimeMillis() - (last[k] ?: 0L)
        val back = when { away > 86_400_000L -> 20_000L; away > 3_600_000L -> 10_000L; else -> 3_000L }
        return if (p > 5_000) (p - back).coerceAtLeast(5_001) else p
    }
    suspend fun savePos(fileId: Int, ms: Long, ended: Boolean = false, length: Long = 0L) {
        load(); val k = uniqueId(fileId) ?: return
        if (length > 0) dur[k] = length
        val len = if (length > 0) length else dur[k] ?: 0L
        // less than a minute left counts as heard (for short pieces: the last tenth)
        val finished = ended || (len > 0 && ms > len - minOf(60_000L, len / 10))
        if (finished) { if (!done.containsKey(k)) done[k] = System.currentTimeMillis(); pos.remove(k) }
        else if (ms > 3_000) { pos[k] = ms; done.remove(k) }
        last[k] = System.currentTimeMillis()
        used[k] = today(); dirty = true; saveLocal(); schedulePush()
        withContext(Dispatchers.Main) { rev++ }
    }

    /** How far you are in an audio file: position, length, when you last listened, when you finished it (0 = not). */
    class Listen(val pos: Long, val len: Long, val last: Long, val done: Long) {
        val started get() = last > 0 && done == 0L
        fun left(lenFallback: Long): Float? { val l = if (len > 0) len else lenFallback; return if (l > 0) (1f - pos.toFloat() / l).coerceIn(0f, 1f) else null }
    }
    fun listen(key: String?): Listen? {
        if (key == null) return null
        load()
        val t = last[key]; val f = done[key]; val p = pos[key]
        if (t == null && f == null && p == null) return null
        return Listen(p ?: 0L, dur[key] ?: 0L, t ?: 1L, f ?: 0L)
    }
    fun lengthOf(key: String?): Long = key?.let { load(); dur[it] } ?: 0L

    /** Loudness of a file (LUFS), when known. */
    suspend fun loudFor(fileId: Int): Double? { load(); val k = uniqueId(fileId) ?: return null; return loud[k] }

    suspend fun forFile(fileId: Int): FloatArray? {
        load(); val k = uniqueId(fileId) ?: return null
        val p = map[k]?.let { decode(it) } ?: return null
        if (cutOff(p)) { map.remove(k); used.remove(k); saveLocal(); return null }      // incomplete from an older version: will be made again
        touch(k)
        return p
    }

    /** Peaks of a local audio file (any format Android can decode). */
    class Result(val peaks: FloatArray, val lufs: Double?)

    suspend fun compute(path: String): Result? = withContext(Dispatchers.Default) { runCatching {
        val ex = MediaExtractor(); ex.setDataSource(path)
        val ti = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true } ?: return@runCatching null
        ex.selectTrack(ti)
        val fmt = ex.getTrackFormat(ti)
        val durUs = if (fmt.containsKey(MediaFormat.KEY_DURATION)) fmt.getLong(MediaFormat.KEY_DURATION) else 0L
        if (durUs <= 0) return@runCatching null
        val codec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!)
        codec.configure(fmt, null, null, 0); codec.start()
        val peaks = FloatArray(N); val info = MediaCodec.BufferInfo()
        var inDone = false; var outDone = false; var float = false
        var lastBucket = 0
        val nb = (durUs / 100_000L + 2).toInt()                  // 100 ms blocks for the loudness
        val bSum = DoubleArray(nb); val bCnt = IntArray(nb)
        try {
            while (!outDone && kotlinx.coroutines.currentCoroutineContext().isActive) {
                if (!inDone) {
                    val ii = codec.dequeueInputBuffer(5_000)
                    if (ii >= 0) {
                        val buf = codec.getInputBuffer(ii)!!
                        val sz = ex.readSampleData(buf, 0)
                        if (sz < 0) { codec.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inDone = true }
                        else { codec.queueInputBuffer(ii, 0, sz, ex.sampleTime, 0); ex.advance() }
                    }
                }
                val oi = codec.dequeueOutputBuffer(info, 5_000)
                if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val of = codec.outputFormat
                    float = of.containsKey(MediaFormat.KEY_PCM_ENCODING) && of.getInteger(MediaFormat.KEY_PCM_ENCODING) == android.media.AudioFormat.ENCODING_PCM_FLOAT
                } else if (oi >= 0) {
                    val ob = codec.getOutputBuffer(oi)
                    if (ob != null && info.size > 0) {
                        ob.position(info.offset); ob.limit(info.offset + info.size)
                        val bucket = ((info.presentationTimeUs.toDouble() / durUs) * N).toInt().coerceIn(0, N - 1)
                        if (bucket > lastBucket) lastBucket = bucket
                        var m = peaks[bucket]
                        val blk = (info.presentationTimeUs / 100_000L).toInt().coerceIn(0, nb - 1)
                        var sq = 0.0; var cnt = 0
                        if (float) { val fb = ob.order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer(); var k = 0; while (k < fb.remaining()) { val x = fb.get(k); val v = Math.abs(x); if (v > m) m = v; sq += x * x; cnt++; k += 4 } }
                        else { val sb = ob.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer(); var k = 0; while (k < sb.remaining()) { val x = sb.get(k) / 32768.0; val v = Math.abs(x).toFloat(); if (v > m) m = v; sq += x * x; cnt++; k += 4 } }
                        bSum[blk] += sq; bCnt[blk] += cnt
                        peaks[bucket] = m
                    }
                    codec.releaseOutputBuffer(oi, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outDone = true
                }
            }
        } finally { runCatching { codec.stop() }; runCatching { codec.release() }; ex.release() }
        if (!outDone || lastBucket < N * 97 / 100) return@runCatching null      // stopped before the end (app closed, error): try again another time
        // empty buckets (a decoder that sends big blocks) take the neighbour's value
        for (i in 1 until N) if (peaks[i] == 0f) peaks[i] = peaks[i - 1] * 0.98f
        val mx = peaks.maxOrNull()?.takeIf { it > 0f } ?: return@runCatching null
        // integrated loudness like the website: 400 ms blocks, absolute gate -70, relative gate -10 (no K-filter)
        val ms = (0..nb - 4).map { j -> val c = bCnt[j] + bCnt[j + 1] + bCnt[j + 2] + bCnt[j + 3]; if (c == 0) 0.0 else (bSum[j] + bSum[j + 1] + bSum[j + 2] + bSum[j + 3]) / c }
        val lk = { x: Double -> -0.691 + 10 * Math.log10(x) }
        val a = ms.filter { it > 0 && lk(it) > -70 }
        val lufs = if (a.isEmpty()) null else { val rel = lk(a.average()) - 10; val b = a.filter { lk(it) > rel }; if (b.isEmpty()) null else lk(b.average()) }
        Result(FloatArray(N) { (peaks[it] / mx).coerceIn(0f, 1f) }, lufs)
    }.getOrNull() }

    /** Waveform for a file that is (or becomes) complete on the device: computed once, then remembered and shared. */
    suspend fun ensure(fileId: Int, path: String): FloatArray? {
        load()
        val k = uniqueId(fileId) ?: return null
        map[k]?.takeIf { loud.containsKey(k) }?.let { return decode(it) }
        if (!busy.add(fileId)) return null
        try {
            val res = compute(path) ?: return null
            map[k] = encode(res.peaks); used[k] = today(); res.lufs?.let { loud[k] = it }; dirty = true; saveLocal(); rev++
            schedulePush()
            return res.peaks
        } finally { busy.remove(fileId) }
    }

    /** Lists: an audio file up to 100 MB gets its waveform in the background, in WLAN only and never while you watch or open something. */
    fun background(item: Item) {
        val fid = item.mainFileId ?: return
        if (!isAudio(item)) return
        backgroundFile(fid, item.size)
    }

    /** An audio file you have just uploaded is on the phone already: its waveform is made at once (no download, no WLAN needed). */
    fun afterUpload(msg: J) {
        val c = msg.d("content") ?: return
        val f = c.d("audio")?.d("audio") ?: c.d("document")?.d("document") ?: return
        val name = c.d("audio")?.s("file_name") ?: c.d("document")?.s("file_name") ?: ""
        val mime = c.d("audio")?.s("mime_type") ?: c.d("document")?.s("mime_type") ?: ""
        if (c.type != "messageAudio" && !(mime.startsWith("audio/") || name.substringAfterLast('.', "").lowercase() in audioExt)) return
        val fid = f.i("id").toInt()
        scope.launch {
            val l = TdClient.call(req("@type" to "getFile", "file_id" to fid)).d("local")
            val path = l?.s("path")?.takeIf { it.isNotEmpty() && File(it).isFile } ?: return@launch
            runCatching { ensure(fid, path) }
        }
    }

    private var sweeping = false
    /** All audio files of all folders, one after the other in the background (WLAN only, up to 100 MB each, never while you play or open something). */
    suspend fun sweep() {
        if (sweeping) return
        sweeping = true
        try {
            load()
            for (f in Repo.folders.map { it.id }.distinct()) {
                if (!Repo.onWifi()) return
                var from = 0L; var pages = 0
                while (pages < 100) {
                    val r = TdClient.call(req("@type" to "searchChatMessages", "chat_id" to f, "query" to "", "from_message_id" to from, "offset" to 0, "limit" to 100, "filter" to req("@type" to "searchMessagesFilterAudio")))
                    val ms = r.a("messages"); if (r.type == "error" || ms.isEmpty()) break
                    for (m in ms) {
                        val a = m.d("content")?.d("audio")?.d("audio") ?: continue
                        val fid = a.i("id").toInt(); val size = a.i("size")
                        if (size <= 0 || size > 100L * 1024 * 1024 || !tried.add(fid)) continue
                        val k = uniqueId(fid) ?: continue
                        if (map.containsKey(k) && loud.containsKey(k)) continue
                        if (!Repo.onWifi()) return
                        Repo.waitForUser()
                        if (fid in Repo.userFiles) continue
                        val d = TdClient.call(req("@type" to "downloadFile", "file_id" to fid, "priority" to 1, "offset" to 0, "limit" to 0, "synchronous" to true)).d("local")
                        if (d?.b("is_downloading_completed") == true) ensure(fid, d.s("path") ?: continue)
                        kotlinx.coroutines.delay(300)
                    }
                    val next = r.i("next_from_message_id"); if (next == 0L || next == from) break
                    from = next; pages++
                }
            }
        } finally { sweeping = false }
    }

    private fun backgroundFile(fid: Int, size: Long) {
        if (size <= 0 || size > 100L * 1024 * 1024 || !tried.add(fid)) return
        scope.launch {
            load()
            val k = uniqueId(fid) ?: return@launch
            if (map.containsKey(k) && loud.containsKey(k)) return@launch
            if (!Repo.onWifi()) return@launch
            Repo.waitForUser()
            if (fid in Repo.userFiles) return@launch
            val r = TdClient.call(req("@type" to "downloadFile", "file_id" to fid, "priority" to 1, "offset" to 0, "limit" to 0, "synchronous" to true))
            val l = r.d("local") ?: return@launch
            if (!l.b("is_downloading_completed")) return@launch
            ensure(fid, l.s("path") ?: return@launch)
        }
    }

    private val audioExt = setOf("mp3", "wav", "m4a", "aac", "flac", "ogg", "oga", "opus", "aif", "aiff", "wma", "amr")
    fun isAudio(item: Item) = item.symbol == "audio" || item.mime?.startsWith("audio/") == true || (item.fileName ?: "").substringAfterLast('.', "").lowercase() in audioExt

    // ---- sharing through the settings channel
    private fun settingsChat(): Long? = Repo.chats.entries.firstOrNull { it.value.s("title") == Repo.SETTINGS_TITLE && Repo.isManaged(it.value) }?.key

    private suspend fun findDocs(): List<Pair<Long, Int>> {
        val sc = settingsChat() ?: return emptyList()
        val out = ArrayList<Pair<Long, Int>>()
        var from = 0L
        for (page in 0 until 15) {
            val r = TdClient.call(req("@type" to "getChatHistory", "chat_id" to sc, "from_message_id" to from, "offset" to 0, "limit" to 100, "only_local" to false))
            val msgs = r.a("messages"); if (r.type == "error" || msgs.isEmpty()) break
            for (m in msgs) {
                val c = m.d("content") ?: continue
                if (c.d("caption")?.s("text")?.startsWith(MARKER) != true) continue
                c.d("document")?.d("document")?.i("id")?.toInt()?.let { out += m.i("id") to it }
            }
            from = msgs.last().i("id")
        }
        return out    // newest first
    }

    /** Merges the waveforms saved by other devices. */
    suspend fun pull() {
        load()
        if (!Repo.onWifi()) { Repo.wifiWanted = true; return }       // the shared state (waveforms, places, pins) only in WLAN
        val newest = findDocs().firstOrNull() ?: return
        val p = Repo.path(newest.second) ?: return
        withContext(Dispatchers.IO) { runCatching {
            val bytes = java.util.zip.GZIPInputStream(File(p).inputStream()).readBytes()
            val all = org.json.JSONObject(String(bytes))
            val o = all.getJSONObject("w")
            var added = false
            o.keys().forEach { k -> if (!map.containsKey(k)) { map[k] = o.getString(k); added = true } }
            all.optJSONObject("l")?.let { l -> l.keys().forEach { k -> if (!loud.containsKey(k)) { loud[k] = l.getDouble(k); added = true } } }
            val tt = all.optJSONObject("t")
            all.optJSONObject("p")?.let { q -> q.keys().forEach { k -> if (tt?.has(k) == true) return@forEach; val theirs = all.optJSONObject("u")?.optLong(k) ?: 0L; if (!pos.containsKey(k) || theirs > (used[k] ?: 0L)) { pos[k] = q.getLong(k); added = true } } }
            // listening state: whoever listened last wins (position, heard or not)
            tt?.keys()?.forEach { k ->
                val theirs = tt.getLong(k)
                if (theirs > (last[k] ?: 0L)) {
                    last[k] = theirs
                    all.optJSONObject("p")?.optLong(k, -1L)?.takeIf { it >= 0 }?.let { pos[k] = it } ?: pos.remove(k)
                    all.optJSONObject("f")?.optLong(k, -1L)?.takeIf { it > 0 }?.let { done[k] = it } ?: done.remove(k)
                    added = true
                }
            }
            all.optJSONObject("d")?.let { q -> q.keys().forEach { k -> if (!dur.containsKey(k)) { dur[k] = q.getLong(k); added = true } } }
            all.optJSONObject("u")?.let { u -> u.keys().forEach { k -> val d = u.getLong(k); if ((used[k] ?: 0L) < d) used[k] = d } }
            // pins: the newer list wins; the very first time both are kept (theirs first, then the ones only this device had)
            all.optJSONObject("pins")?.let { p ->
                val theirsAt = p.optLong("at"); val theirs = p.optJSONArray("list")?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: emptyList()
                if (pinsAt == 0L) {
                    val mine = Repo.pinnedList
                    pinsList = theirs + mine.filter { it !in theirs }; pinsAt = maxOf(theirsAt, 1L); if (pinsList != theirs) { pinsAt = System.currentTimeMillis(); dirty = true }
                    val l = pinsList; withContext(Dispatchers.Main) { Repo.applyPins(l) }; added = true
                } else if (theirsAt > pinsAt) {
                    pinsAt = theirsAt; pinsList = theirs
                    withContext(Dispatchers.Main) { Repo.applyPins(theirs) }; added = true
                }
            } ?: run { if (pinsAt == 0L && Repo.pinnedList.isNotEmpty()) { pinsList = Repo.pinnedList; pinsAt = System.currentTimeMillis(); dirty = true } }
            // YouTube channels: the newer list wins; the first time both are kept
            all.optJSONObject("yt")?.let { p ->
                val theirsAt = p.optLong("at"); val theirs = p.optJSONArray("list") ?: org.json.JSONArray()
                if (ytAt == 0L) {
                    val mine = YouTube.chansJson(); val ids = (0 until theirs.length()).map { theirs.getJSONObject(it).getString("id") }.toHashSet()
                    val merged = org.json.JSONArray(theirs.toString()); for (i in 0 until mine.length()) if (mine.getJSONObject(i).getString("id") !in ids) merged.put(mine.getJSONObject(i))
                    ytList = merged; ytAt = if (merged.length() == theirs.length()) maxOf(theirsAt, 1L) else System.currentTimeMillis().also { dirty = true }
                    withContext(Dispatchers.Main) { YouTube.applyShared(merged) }; added = true
                } else if (theirsAt > ytAt) { ytAt = theirsAt; ytList = theirs; withContext(Dispatchers.Main) { YouTube.applyShared(theirs) }; added = true }
            } ?: run { if (ytAt == 0L && YouTube.channels.isNotEmpty()) { ytList = YouTube.chansJson(); ytAt = System.currentTimeMillis(); dirty = true } }
            // channels put away from the feed: the newer list wins; the very first time both are kept
            all.optJSONObject("feedHidden")?.let { p ->
                val theirsAt = p.optLong("at"); val theirs = p.optJSONArray("list")?.let { a -> (0 until a.length()).map { a.getLong(it) } } ?: emptyList()
                if (hidAt == 0L) {
                    val mine = Feed.hidden
                    hidList = theirs + mine.filter { it !in theirs }; hidAt = maxOf(theirsAt, 1L); if (hidList.size != theirs.size) { hidAt = System.currentTimeMillis(); dirty = true }
                    val l = hidList.toSet(); withContext(Dispatchers.Main) { Feed.applyHidden(l) }; added = true
                } else if (theirsAt > hidAt) {
                    hidAt = theirsAt; hidList = theirs
                    val l = theirs.toSet(); withContext(Dispatchers.Main) { Feed.applyHidden(l) }; added = true
                }
            } ?: run { if (hidAt == 0L && Feed.hidden.isNotEmpty()) { hidList = Feed.hidden.toList(); hidAt = System.currentTimeMillis(); dirty = true } }
            if ((all.optJSONObject("feedHidden")?.optLong("at") ?: -1L) < hidAt) dirty = true   // e.g. the Mac wrote the document without it
            // views: per folder the newer choice wins; what only this phone knows is shared again
            val tv = all.optJSONObject("views")
            tv?.keys()?.forEach { k ->
                val a = tv.optJSONArray(k) ?: return@forEach
                val t = a.optLong(1)
                if (t > (views[k]?.second ?: 0L)) {
                    val v = a.optString(0); views[k] = v to t; added = true
                    k.toLongOrNull()?.let { id -> withContext(Dispatchers.Main) { Repo.applyViewMode(id, if (v == "gallery") 2 else 0) } }
                }
            }
            if (views.any { (k, e) -> (tv?.optJSONArray(k)?.optLong(1) ?: -1L) < e.second }) dirty = true
            if (added) { saveLocal(); withContext(Dispatchers.Main) { rev++ } }
            if (o.length() < map.size) dirty = true          // this device knows more: share it
        } }
        prune()
        if (dirty) schedulePush()
    }

    private fun schedulePush() {
        if (pushJob?.isActive == true) return
        pushJob = scope.launch { delay(60_000); push() }
    }

    private suspend fun push() {
        if (!dirty) return
        if (!Repo.onWifi()) { Repo.wifiWanted = true; return }
        val sc = settingsChat() ?: return
        // first take over what the other devices (Mac, other phone) saved meanwhile – their copy is deleted after ours is sent
        runCatching { pull() }
        val old = findDocs()
        val f = File(Repo.app.cacheDir, "telefiles-waves.json.gz")
        withContext(Dispatchers.IO) {
            prune()
            java.util.zip.GZIPOutputStream(f.outputStream()).use { it.write(json().toString().toByteArray()) }
        }
        val r = TdClient.call(req("@type" to "sendMessage", "chat_id" to sc, "input_message_content" to req("@type" to "inputMessageDocument",
            "document" to req("@type" to "inputDocument", "document" to req("@type" to "inputFileLocal", "path" to f.path), "disable_content_type_detection" to true),
            "caption" to req("@type" to "formattedText", "text" to "$MARKER t=${System.currentTimeMillis() / 1000}"))))
        if (r.type == "error") return
        dirty = false
        // the older copies are not needed any more
        if (old.isNotEmpty()) TdClient.send(req("@type" to "deleteMessages", "chat_id" to sc, "message_ids" to old.map { it.first }, "revoke" to true))
    }
}

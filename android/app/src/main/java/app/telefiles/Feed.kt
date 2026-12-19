package app.telefiles

import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Translate as TranslateIcon
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Share
import androidx.compose.foundation.combinedClickable
import androidx.compose.material.icons.filled.DoneAll
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.FileCopy
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/** The channels you follow (not your own Telefiles folders) as one feed, newest post first. */
object Feed {
    private class Src(val chatId: Long, val lastRead: Long = 0L) { var from = 0L; var done = false; val buf = ArrayList<J>(); var oldest = Long.MAX_VALUE }
    /** Only the posts you have not read yet (the default): the list ends where the read ones begin, so there is no endless scrolling. */
    var unreadOnly by mutableStateOf(true)
    /** How many posts are new, and in how many channels (counted when the feed is loaded). */
    var unreadTotal by mutableStateOf(0L)
    var unreadChannels by mutableStateOf(0)
    /** Every followed channel up to its newest post counts as read (here and in Telegram). */
    suspend fun markAllRead() {
        for (c in channels()) {
            val fresh = TdClient.call(req("@type" to "getChat", "chat_id" to c.i("id")))
            if (fresh.type == "error" || fresh.i("unread_count") == 0L) continue
            val last = fresh.d("last_message")?.i("id") ?: continue
            TdClient.call(req("@type" to "viewMessages", "chat_id" to c.i("id"), "message_ids" to listOf(last), "force_read" to true))
        }
        unreadTotal = 0; unreadChannels = 0
    }
    fun showAll(all: Boolean) { if (unreadOnly == !all) return; unreadOnly = !all; reset() }
    /** Seen on the screen for a moment: read (also in Telegram). */
    private val markedRead = java.util.Collections.synchronizedSet(HashSet<String>())
    fun markRead(item: Item) {
        if (!markedRead.add(item.id)) return
        if (unreadOnly) unreadTotal = (unreadTotal - item.messageIds.size).coerceAtLeast(0)
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
            TdClient.call(req("@type" to "viewMessages", "chat_id" to item.chatId, "message_ids" to item.messageIds, "force_read" to true))
        }
    }
    val items = mutableStateListOf<Item>()
    /** New posts put on top while you were further down (for the "↑ 5 neue Posts" bubble). */
    var arrived by mutableStateOf(0)
    var loading by mutableStateOf(false)
    var end by mutableStateOf(false)
    private var srcs: List<Src>? = null

    private val prefs get() = Repo.app.getSharedPreferences("telefiles", android.content.Context.MODE_PRIVATE)
    /** Channels you swiped away: they stay out of the feed until you show them again. */
    var hidden by mutableStateOf(runCatching { prefs.getStringSet("feed_hidden", emptySet())!!.mapNotNull { it.toLongOrNull() }.toSet() }.getOrDefault(emptySet()))
    fun hide(chatId: Long) { storeHidden(hidden + chatId); items.removeAll { it.chatId == chatId } }
    fun unhide(chatId: Long) { storeHidden(hidden - chatId); reset() }
    private fun storeHidden(s: Set<Long>) { keepHidden(s); Waves.feedHiddenChanged(s) }
    private fun keepHidden(s: Set<Long>) { hidden = s; prefs.edit().putStringSet("feed_hidden", s.map { it.toString() }.toSet()).apply() }
    /** A list from the web app or another phone. */
    fun applyHidden(s: Set<Long>) { if (s == hidden) return; val more = s - hidden; keepHidden(s); if (more.isNotEmpty()) items.removeAll { it.chatId in more } else reset() }

    fun allChannels(): List<J> = Repo.chats.values.filter { c ->
        val t = c.d("type")
        t?.type == "chatTypeSupergroup" && t.b("is_channel") && !Repo.isFolderChat(c) && c.s("title") != Repo.SETTINGS_TITLE && c.a("positions").isNotEmpty()
    }
    fun channels(): List<J> = allChannels().filter { it.i("id") !in hidden }

    private var gen = 0
    /** Starts the feed over; a load that is still running for the old state is dropped when it ends. */
    fun reset() { gen++; items.clear(); srcs = null; end = false; loading = false }

    private suspend fun fetch(s: Src) {
        val r = TdClient.call(req("@type" to "getChatHistory", "chat_id" to s.chatId, "from_message_id" to s.from, "offset" to 0, "limit" to 20, "only_local" to Repo.offlineNow))
        val ms0 = r.a("messages")
        if (r.type == "error" || ms0.isEmpty()) { s.done = true; return }
        // unread only: what is older than the last read post of this channel is left out, and the channel is finished there
        val ms = if (unreadOnly) ms0.filter { it.i("id") > s.lastRead } else ms0
        if (unreadOnly && ms.size < ms0.size) s.done = true
        if (ms.isEmpty()) { s.done = true; return }
        s.buf.addAll(ms); s.from = ms.last().i("id"); s.oldest = ms.last().i("date")
    }

    /** Next part of the feed: the newest posts of all channels merged by time (a channel is asked again only when its posts are needed). */
    suspend fun more() {
        if (loading || end) return
        loading = true
        val g = gen
        try {
            val list = srcs ?: run {
                // the newest state of every channel: how far you have read, and how much is new (for the counter)
                var total = 0L; var chans = 0
                val l = channels().mapNotNull { c ->
                    val fresh = TdClient.call(req("@type" to "getChat", "chat_id" to c.i("id")))
                    val n = if (fresh.type == "error") 0L else fresh.i("unread_count")
                    if (n > 0) { total += n; chans++ }
                    if (unreadOnly) { if (n == 0L) null else Src(c.i("id"), fresh.i("last_read_inbox_message_id")) } else Src(c.i("id"))
                }
                unreadTotal = total; unreadChannels = chans
                l
            }.also { if (g == gen) srcs = it }
            list.filter { it.from == 0L && !it.done }.chunked(8).forEach { part -> coroutineScope { part.map { async { fetch(it) } }.awaitAll() } }
            var out: List<J> = emptyList()
            for (round in 0 until 12) {
                val active = list.filter { !it.done }
                val boundary = active.maxOfOrNull { it.oldest } ?: Long.MIN_VALUE   // everything newer than this is complete
                val ready = list.flatMap { s -> s.buf.filter { it.i("date") >= boundary } }
                if (ready.size >= 20 || active.isEmpty()) {
                    out = ready
                    val ids = ready.map { it.i("chat_id") to it.i("id") }.toHashSet()
                    list.forEach { s -> s.buf.removeAll { (it.i("chat_id") to it.i("id")) in ids } }
                    break
                }
                active.maxByOrNull { it.oldest }?.let { fetch(it) }
            }
            if (g != gen) { Repo.dlLog("Feed: Ladevorgang verworfen (neu gestartet)"); return }
            if (list.all { it.done && it.buf.isEmpty() }) end = true
            Repo.dlLog("Feed: ${list.size} Kanäle, ${out.size} Nachrichten geladen, ${if (unreadOnly) tr("nur neue") else "alle"}, Ende=${end}, Liste vorher ${items.size}")
            // posts: an album is one entry
            val sorted = out.sortedByDescending { it.i("date") * 1_000_000_000L + (it.i("id") shr 20) }
            val groups = ArrayList<ArrayList<J>>(); val albums = HashMap<String, Int>()
            for (m in sorted) {
                val a = m.i("media_album_id")
                val key = "${m.i("chat_id")}_$a"
                if (a != 0L && albums.containsKey(key)) { groups[albums[key]!!].add(m); continue }
                if (a != 0L) albums[key] = groups.size
                groups.add(arrayListOf(m))
            }
            if (g != gen) return
            items.addAll(groups.map { gr -> Repo.makeItem(gr.first().i("chat_id"), gr.sortedBy { it.i("id") }) })
        } finally { if (g == gen) loading = false }
    }

    // ---- kept up to date in the background: when you open Kanäle, the new posts are already there
    private var bgJob: kotlinx.coroutines.Job? = null
    private var poke: kotlinx.coroutines.Job? = null
    private val bgScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main)
    /** Started once the account is ready: loads the feed in advance and looks for new posts every 2 minutes (and soon after a channel gets one). */
    fun startBackground() {
        if (bgJob != null) return
        bgJob = bgScope.launch {
            kotlinx.coroutines.delay(8_000)
            while (true) {
                if (Repo.onWifi()) runCatching { if (items.isEmpty()) { if (!loading) { reset(); more() } } else refreshNew() }
                kotlinx.coroutines.delay(120_000)
            }
        }
    }
    /** A followed channel got a post: look in a moment (several posts of an album come together). */
    fun onNewMessage(m: J) {
        val cid = m.i("chat_id")
        if (cid in hidden || Repo.chats[cid]?.let { c -> channels().any { it.i("id") == cid } } != true) return
        if (!Repo.onWifi()) return
        poke?.cancel()
        poke = bgScope.launch { kotlinx.coroutines.delay(2_500); runCatching { refreshNew() } }
    }
    /** Puts posts that came after the newest one in the list on top (without reloading what is there). */
    suspend fun refreshNew() {
        if (loading || items.isEmpty()) return
        loading = true
        try {
            val have = items.flatMap { it.messageIds.map { id -> it.chatId to id } }.toHashSet()
            val newestOf = HashMap<Long, Long>()
            items.forEach { it.messageIds.maxOrNull()?.let { m -> if (m > (newestOf[it.chatId] ?: 0L)) newestOf[it.chatId] = m } }
            val fresh = ArrayList<J>()
            var total = 0L; var chans = 0
            for (c in channels()) {
                val id = c.i("id")
                val chat = TdClient.call(req("@type" to "getChat", "chat_id" to id))
                if (chat.type == "error") continue
                val n = chat.i("unread_count"); if (n > 0) { total += n; chans++ }
                val last = chat.d("last_message")?.i("id") ?: continue
                val since = maxOf(newestOf[id] ?: 0L, if (unreadOnly) chat.i("last_read_inbox_message_id") else 0L)
                if (last <= since || (newestOf[id] == null && !unreadOnly)) continue
                val r = TdClient.call(req("@type" to "getChatHistory", "chat_id" to id, "from_message_id" to 0L, "offset" to 0, "limit" to 20, "only_local" to Repo.offlineNow))
                r.a("messages").filter { it.i("id") > since && (id to it.i("id")) !in have }.let { fresh.addAll(it) }
            }
            unreadTotal = total; unreadChannels = chans
            if (fresh.isEmpty()) return
            val sorted = fresh.sortedByDescending { it.i("date") * 1_000_000_000L + (it.i("id") shr 20) }
            val groups = ArrayList<ArrayList<J>>(); val albums = HashMap<String, Int>()
            for (m in sorted) {
                val a = m.i("media_album_id"); val key = "${m.i("chat_id")}_$a"
                if (a != 0L && albums.containsKey(key)) { groups[albums[key]!!].add(m); continue }
                if (a != 0L) albums[key] = groups.size
                groups.add(arrayListOf(m))
            }
            items.addAll(0, groups.map { g -> Repo.makeItem(g.first().i("chat_id"), g.sortedBy { it.i("id") }) })
            arrived += groups.size
        } finally { loading = false }
    }

    fun textOf(item: Item): String = item.messages.firstNotNullOfOrNull { m ->
        val c = m.d("content") ?: return@firstNotNullOfOrNull null
        (c.d("text")?.s("text") ?: c.d("caption")?.s("text"))?.takeIf { it.isNotBlank() }
    } ?: ""

    fun hasMedia(item: Item): Boolean = item.messages.any { m -> parseContent(m.d("content") ?: J()).let { it.file != null && (it.symbol == "photo" || it.symbol == "video") } }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FeedScreen() {
    val scope = rememberCoroutineScope()
    var viewer by remember { mutableStateOf<Pair<List<Item>, Int>?>(null) }
    var copyOf by remember { mutableStateOf<Item?>(null) }
    var sheetFor by remember { mutableStateOf<Item?>(null) }
    var showHidden by remember { mutableStateOf(false) }
    var confirmAllRead by remember { mutableStateOf(false) }
    var askTranslate by remember { mutableStateOf(false) }
    SideEffect { Tabs.overlayOpen = viewer != null }
    DisposableEffect(Unit) { onDispose { Tabs.overlayOpen = false } }
    val shift = rememberTabShift()
    @OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
    val pager = androidx.compose.foundation.pager.rememberPagerState { Feed.items.size + 1 }
    // only one post is open at a time; the one you open moves up to the top of the screen, so it can be read from its beginning
    var openId by remember { mutableStateOf<String?>(null) }
    val rev = Repo.chatsRev
    // nothing new: do not stop at "Alles gelesen" – the read posts are right there to scroll through (unless you picked "Neu" yourself)
    var userNew by remember { mutableStateOf(false) }
    LaunchedEffect(Feed.unreadOnly) { pager.scrollToPage(0) }
    // "Neu" needs every new post first (to start with the oldest): keep loading until they are all there
    LaunchedEffect(Feed.unreadOnly, Feed.end, Feed.loading, Feed.items.size) { if (Feed.unreadOnly && !Feed.end && !Feed.loading) Feed.more() }
    LaunchedEffect(Feed.unreadOnly, Feed.end, Feed.items.size, Feed.loading) {
        if (!userNew && Feed.unreadOnly && Feed.end && Feed.items.isEmpty() && !Feed.loading) { Feed.showAll(true); Feed.more() }
    }
    // opening Kanäle: what is there shows at once, and a quick look for anything newer
    LaunchedEffect(rev > 0) { if (Feed.items.isEmpty()) Feed.more() else Feed.refreshNew() }
    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceContainer).windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))) {
        Column(Modifier.fillMaxSize().tabLayer(shift)) {
            // one bar on top (new / all, all read, more), below it the posts: one per screen, swiped vertically like TikTok
            Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 4.dp + LocalDockPad.current, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                GlassSegmented(listOf(if (Feed.unreadTotal > 0) tr("Neu · {0}", Feed.unreadTotal) else tr("Neu"), tr("Alle")), if (Feed.unreadOnly) 0 else 1, Modifier.weight(1f), onGlass = true) { i ->
                    userNew = i == 0; Feed.showAll(i == 1); scope.launch { Feed.more() }
                }
                Spacer(Modifier.width(4.dp))
                IconButton({ confirmAllRead = true }, enabled = Feed.unreadTotal > 0) { Icon(Icons.Filled.DoneAll, tr("Alle als gelesen markieren")) }
                Box {
                    var more by remember { mutableStateOf(false) }
                    IconButton({ more = true }) { Icon(Icons.Filled.MoreVert, tr("Mehr")) }
                    GlassDropdownMenu(more, { more = false }) {
                        DropdownMenuItem(text = { Text(tr("Alle als gelesen markieren")) }, leadingIcon = { Icon(Icons.Filled.DoneAll, null) }, enabled = Feed.unreadTotal > 0, onClick = { more = false; confirmAllRead = true })
                        DropdownMenuItem(text = { Text(tr("Ausgeblendete Kanäle") + if (Feed.hidden.isNotEmpty()) " (${Feed.hidden.size})" else "") }, leadingIcon = { Icon(Icons.Filled.VisibilityOff, null) }, onClick = { more = false; showHidden = true })
                        DropdownMenuItem(text = { Text(tr("Übersetzen: ") + Translate.summary()) }, leadingIcon = { Icon(androidx.compose.material.icons.Icons.Filled.TranslateIcon, null) }, onClick = { more = false; askTranslate = true })
                        DropdownMenuItem(text = { Text(tr("Aktualisieren")) }, leadingIcon = { Icon(Icons.Filled.Refresh, null) }, onClick = { more = false; Feed.reset(); scope.launch { Feed.more(); pager.scrollToPage(0) } })
                    }
                }
            }
            FeedPager(pager, Modifier.weight(1f).fillMaxWidth(), onOpenAt = { l, k -> viewer = l to k }, onMore = { sheetFor = it }, onOpenMedia = { item ->
                val media = Feed.items.filter { Feed.hasMedia(it) }
                val idx = media.indexOfFirst { it.id == item.id }
                if (idx >= 0) viewer = media to idx
            }, onAllOld = { Feed.showAll(true); scope.launch { Feed.more() } })
        }
            // new posts came in on top while you read further down: a bubble like in Telegram, a tap goes up to them
            val atTop = if (Feed.unreadOnly) pager.currentPage >= Feed.items.size - 1 else pager.currentPage <= 0
            LaunchedEffect(atTop) { if (atTop) Feed.arrived = 0 }
            androidx.compose.animation.AnimatedVisibility(Feed.arrived > 0 && !atTop, Modifier.align(Alignment.TopCenter).padding(top = LocalDockPad.current + 8.dp),
                enter = androidx.compose.animation.fadeIn() + androidx.compose.animation.slideInVertically { -it }, exit = androidx.compose.animation.fadeOut()) {
                Surface(onClick = { scope.launch { pager.animateScrollToPage(if (Feed.unreadOnly) maxOf(0, Feed.items.size - 1) else 0) }; Feed.arrived = 0 }, shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.primary, shadowElevation = 4.dp) {
                    Row(Modifier.padding(horizontal = 14.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Filled.ArrowUpward, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onPrimary)
                        Spacer(Modifier.width(6.dp))
                        Text(if (Feed.arrived == 1) tr("1 neuer Post") else tr("{0} neue Posts", Feed.arrived), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onPrimary)
                    }
                }
            }
        viewer?.let { (l, i) -> EnterFade { FileViewer(l, i) { viewer = null } } }
    }
    sheetFor?.let { it3 ->
        val ctx = androidx.compose.ui.platform.LocalContext.current
        val chat = Repo.chats[it3.chatId]
        ActionSheet(head = {
            if (chat != null) { Avatar(chat, 36); Spacer(Modifier.width(14.dp)) }
            Column {
                Text(chat?.s("title") ?: tr("Kanal"), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(Feed.textOf(it3).ifBlank { it3.title }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }, groups = listOf(
            listOf(Act(tr("Teilen"), androidx.compose.material.icons.Icons.Filled.Share) { scope.launch { shareOne(ctx, it3) } }),
            listOf(Act(tr("In Ordner kopieren"), Icons.Filled.FileCopy) { copyOf = it3 }),
            listOf(Act(tr("Kanal aus dem Feed ausblenden"), Icons.Filled.VisibilityOff) { Feed.hide(it3.chatId) })
        ), onDismiss = { sheetFor = null })
    }
    copyOf?.let { it2 ->
        PickFolder(tr("Kopieren nach…"), Repo.moveTargets(emptySet()), false, { copyOf = null }, tr("Hierher kopieren")) { id -> if (id != null) Repo.copyItems(listOf(it2), id) }
    }
    if (askTranslate) GlassAlertDialog(onDismissRequest = { askTranslate = false }, icon = { Icon(androidx.compose.material.icons.Icons.Filled.TranslateIcon, null) },
        title = { Text(tr("Übersetzen")) }, text = { TranslateSetting(side = 0.dp) },
        confirmButton = { TextButton({ askTranslate = false }) { Text(tr("Fertig")) } })
    if (confirmAllRead) GlassAlertDialog(onDismissRequest = { confirmAllRead = false },
        icon = { Icon(Icons.Filled.DoneAll, null) },
        title = { Text(tr("Alles als gelesen markieren?")) },
        text = { Text(if (Feed.unreadChannels == 1) tr("{0} neue Beiträge in 1 Kanal gelten danach als gelesen – auch in Telegram.", Feed.unreadTotal) else tr("{0} neue Beiträge in {1} Kanälen gelten danach als gelesen – auch in Telegram.", Feed.unreadTotal, Feed.unreadChannels)) },
        confirmButton = { TextButton({ confirmAllRead = false; scope.launch { Feed.markAllRead(); Feed.reset(); Feed.more() } }) { Text(tr("Als gelesen markieren")) } },
        dismissButton = { TextButton({ confirmAllRead = false }) { Text(tr("Abbrechen")) } })
    if (showHidden) GlassAlertDialog(onDismissRequest = { showHidden = false }, confirmButton = { TextButton({ showHidden = false }) { Text(tr("Fertig")) } },
        title = { Text(tr("Ausgeblendete Kanäle")) },
        text = {
            Column {
                val list = Feed.allChannels().filter { it.i("id") in Feed.hidden }
                if (list.isEmpty()) Text(tr("Keine."), color = MaterialTheme.colorScheme.onSurfaceVariant)
                list.forEach { c ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Avatar(c, 32); Spacer(Modifier.width(10.dp))
                        Text(c.s("title") ?: tr("Kanal"), Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        TextButton({ Feed.unhide(c.i("id")); scope.launch { Feed.more() } }) { Text(tr("Einblenden")) }
                    }
                }
            }
        })
}

/** One post, as compact as a file row: a small picture (when there is one), two lines – the text and "channel · time". A tap opens it:
 *  pictures and videos on top (a single video plays right there, with a button for full screen), the whole text below. */
@Composable
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
private fun FeedRow(item: Item, open: Boolean, onToggle: () -> Unit, onOpenAt: (List<Item>, Int) -> Unit, onMore: () -> Unit = {}, onOpenMedia: () -> Unit) {
    // on the screen for a moment = read (like in Telegram); it stays in the list until the feed is loaded again
    LaunchedEffect(item.id) { kotlinx.coroutines.delay(1500); Feed.markRead(item) }
    val chat = Repo.chats[item.chatId]
    val text0 = remember(item.id) { Feed.textOf(item) }
    // Russian posts in your language (Einstellungen → Übersetzen); "Original" shows the text as it was written
    val translated by produceState(Translate.cached(item, text0), item.id, Translate.target, Translate.from) { value = Translate.cached(item, text0) ?: Translate.of(item, text0) }
    val srcLang = remember(item.id) { Translate.detect(text0) }
    var original by remember(item.id) { mutableStateOf(false) }
    val text = if (translated != null && !original) translated!! else text0
    val media = remember(item.id) { Feed.hasMedia(item) }
    val cs = MaterialTheme.colorScheme
    val channel = chat?.s("title") ?: tr("Kanal")
    // the post's text: one step larger than ordinary small text (15 instead of 14), open and closed alike
    val postText = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp, lineHeight = 22.sp)
    // a sheet of paper, like the post preview in Dateien
    val bg = if (androidx.compose.foundation.isSystemInDarkTheme()) Color(0xFF2B2824) else Color(0xFFFAF7F0)
    Surface(Modifier.fillMaxWidth().clip(androidx.compose.ui.graphics.RectangleShape).clickable(indication = null, interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }, onClick = onToggle).animateContentSize(tween(420, easing = androidx.compose.animation.core.FastOutSlowInEasing)), shape = androidx.compose.ui.graphics.RectangleShape, color = bg, shadowElevation = 1.dp) {
        // opening: the small picture flies from the left of the row up into its full size (ease in / ease out, no bounce), the text fades in after it
        val fly = remember(item.id) { androidx.compose.animation.core.Animatable(if (open) 1f else 0f) }
        LaunchedEffect(open) {
            if (open) { fly.snapTo(0f); fly.animateTo(1f, tween(420, easing = androidx.compose.animation.core.FastOutSlowInEasing)) } else fly.snapTo(0f)
        }
        var headH by remember(item.id) { mutableStateOf(0) }
        // an open post with a picture gets the ambient light: the picture, blurred, glows behind it, on paper in the picture's hue
        val (glowPic, paperTint) = postGlow(item, media)
        val lit = false      // no glow any more: only the paper takes the picture's colour
        var liveFrame by remember(item.id) { mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null) }
        var mediaBottom by remember(item.id) { mutableStateOf(0f) }
        var mediaTop by remember(item.id) { mutableStateOf(0f) }
        var soloBox by remember(item.id) { mutableStateOf<Triple<androidx.compose.ui.unit.Dp, androidx.compose.ui.unit.Dp, androidx.compose.ui.unit.Dp>?>(null) }      // the video's own frame: (left, width, height)
        if (open) {
            Box(Modifier.let { if (paperTint != null) it.background(paperTint) else it }.grainBehind(0.5f, item.chatId.toInt())) {
            if (lit) {
                val dens = LocalDensity.current
                // like the post page: from the top of the card to a little below the picture over the whole width, paper colour fades over its bottom
                val gb = 24.dp; val pad = 10.dp
                val sb = soloBox
                val glowH = with(dens) { mediaBottom.toDp() } + 10.dp + gb
                Box(Modifier.matchParentSize()) {      // (does not make the card taller)
                    val left = with(dens) { (pad + (sb?.first ?: 0.dp)).toPx() }
                    val top = with(dens) { (mediaTop.toDp() + pad).toPx() }
                    val hh = sb?.third?.let { with(dens) { it.toPx() } } ?: (mediaBottom - mediaTop)
                    BoxWithConstraints(Modifier.fillMaxWidth().height(glowH + 340.dp).offset(y = -100.dp).graphicsLayer { alpha = fly.value.coerceIn(0f, 1f) }) {
                        val ww = sb?.second?.let { with(dens) { it.toPx() } } ?: with(dens) { (maxWidth - pad * 2).toPx() }
                        GlowCanvas(liveFrame ?: glowPic!!, left, top, ww, hh, Modifier.fillMaxSize())
                    }
                    Box(Modifier.fillMaxWidth().height(180.dp).offset(y = glowH - 40.dp).background(androidx.compose.ui.graphics.Brush.verticalGradient(0f to paperTint!!.copy(alpha = 0f), 0.2f to paperTint.copy(alpha = 0.04f), 0.4f to paperTint.copy(alpha = 0.2f), 0.6f to paperTint.copy(alpha = 0.5f), 0.8f to paperTint.copy(alpha = 0.85f), 1f to paperTint)))
                }
            }
            Column(Modifier.padding(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.onGloballyPositioned { headH = it.size.height }.graphicsLayer { alpha = fly.value.coerceIn(0f, 1f) }.padding(start = 2.dp, bottom = 8.dp)) {
                    if (chat != null) { Avatar(chat, 24); Spacer(Modifier.width(8.dp)) }
                    Text(channel, Modifier.weight(1f), style = MaterialTheme.typography.labelLarge, color = cs.primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(ChatData.timeOrDay(item.dateSec), style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
                    Box(Modifier.padding(start = 4.dp).size(40.dp).clip(androidx.compose.foundation.shape.CircleShape).clickable(onClick = onMore), contentAlignment = Alignment.Center) {
                        Icon(Icons.Filled.MoreVert, tr("Aktionen"), Modifier.size(20.dp), tint = cs.onSurfaceVariant)
                    }
                }
                if (media) Box(Modifier.onGloballyPositioned { mediaTop = it.positionInParent().y; mediaBottom = it.positionInParent().y + it.size.height }.graphicsLayer {
                    val p = fly.value
                    transformOrigin = androidx.compose.ui.graphics.TransformOrigin(0f, 0f)
                    val sx = (44.dp.toPx() / size.width.coerceAtLeast(1f)).coerceAtMost(1f); val sy = (44.dp.toPx() / size.height.coerceAtLeast(1f)).coerceAtMost(1f)
                    scaleX = sx + (1f - sx) * p; scaleY = sy + (1f - sy) * p
                    translationY = -(headH + 2.dp.toPx()) * (1f - p)
                    shape = RoundedCornerShape(14.dp); clip = !lit
                }) { Column {
                    val medias = remember(item.id) {
                        item.messages.mapNotNull { m ->
                            val p = parseContent(m.d("content") ?: J()); val fid = p.file ?: return@mapNotNull null
                            if (p.symbol != "photo" && p.symbol != "video") return@mapNotNull null
                            Triple(Item("${item.chatId}-${m.i("id")}", item.chatId, listOf(m), false, p.name ?: item.title, "", "", item.dateSec, p.symbol, p.thumb, fid, p.name, p.size, p.mime), p, m)
                        }
                    }
                    // the first piece is a video: it plays right away, here in the post (the rest of the album below it)
                    val solo = medias.firstOrNull()?.let { (_, p, m) -> Repo.streamOf(p, p.name ?: item.title)?.takeIf { it.isVideo }?.let { it to m } }
                    if (solo != null) {
                        // visible at once and playing; the button top right opens it in full screen
                        val (st, m) = solo
                        val c = m.d("content")
                        val v = c?.d("video") ?: c?.d("animation") ?: c?.d("document")?.d("thumbnail")
                        val w = v?.i("width") ?: 0L; val h = v?.i("height") ?: 0L
                        // the frame has the video's own shape (no black bars); very tall ones get narrower instead of taller than the screen
                        val ratio = if (w > 0 && h > 0) (w.toFloat() / h).coerceIn(0.3f, 3f) else 16f / 9f
                        BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        val maxH = LocalConfiguration.current.screenHeightDp.dp * 0.7f
                        val boxH = minOf(maxWidth / ratio, maxH)
                        SideEffect { val w = boxH * ratio; val t = Triple((maxWidth - w) / 2, w, boxH); if (soloBox != t) soloBox = t }
                        Box(Modifier.size(boxH * ratio, boxH).let { if (lit) it.softEdges(48.dp) else it.clip(RoundedCornerShape(14.dp)).background(Color.Black) }) {
                            StreamPlayer(st, Modifier.fillMaxSize(), autoplay = Repo.onWifi(), onFrame = if (lit) ({ b -> liveFrame = b.asImageBitmap() }) else null)      // starts by itself only in WLAN
                            Box(Modifier.align(Alignment.TopEnd).padding(8.dp).size(36.dp).clip(androidx.compose.foundation.shape.CircleShape).background(Color.Black.copy(alpha = 0.5f))
                                .clickable { Repo.showStream(st) }, contentAlignment = Alignment.Center) {
                                Icon(Icons.Filled.Fullscreen, tr("Vollbild"), Modifier.size(22.dp), tint = Color.White)
                            }
                        }
                        }
                        val rest = medias.drop(1)
                        if (rest.isNotEmpty()) {
                            val cells = rest.mapIndexed { k, (it2, p, _) ->
                                Triple(it2, p, { val st2 = Repo.streamOf(p, p.name ?: item.title); if (st2 != null && st2.isVideo) Repo.showStream(st2) else onOpenAt(rest.map { x -> x.first }, k) })
                            }
                            Spacer(Modifier.height(6.dp))
                            Box(Modifier.let { if (lit) it else it.clip(RoundedCornerShape(14.dp)) }) { if (cells.size == 1) PostMediaCard(cells[0].first, cells[0].second, lit, cells[0].third) else PostCollage(cells, soft = lit) }
                        }
                    } else {
                        // several: an album like the post preview; a tap opens a picture big, a video in full screen
                        val cells = medias.mapIndexed { k, (it2, p, _) ->
                            Triple(it2, p, { val st = Repo.streamOf(p, p.name ?: item.title); if (st != null && st.isVideo) Repo.showStream(st) else onOpenAt(medias.map { x -> x.first }, k) })
                        }
                        Box(Modifier.let { if (lit) it else it.clip(RoundedCornerShape(14.dp)) }) { if (cells.size == 1) PostMediaCard(cells[0].first, cells[0].second, lit, cells[0].third) else PostCollage(cells, soft = lit) }
                    }
                } }
                val files = remember(item.id) {
        item.messages.mapNotNull { m ->
            val p = parseContent(m.d("content") ?: J()); val fid = p.file ?: return@mapNotNull null
            if (p.symbol != "doc" && p.symbol != "audio") return@mapNotNull null
            Triple(Item("${item.chatId}-${m.i("id")}", item.chatId, listOf(m), false, p.name ?: item.title, "", "", item.dateSec, p.symbol, p.thumb, fid, p.name, p.size, p.mime), p, m)
        }
    }
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val fscope = rememberCoroutineScope()
    val body = text.ifEmpty { if (media || files.isNotEmpty()) "" else item.title }
                // an open post: hold the text to select and copy it (no flashing of the whole post while you scroll)
                if (body.isNotEmpty()) androidx.compose.foundation.text.selection.SelectionContainer {
                    // links in the text open on a tap (browser, or Telegram for t.me)
                    val linkColor = cs.primary
                    val linked = remember(body, linkColor) {
                        androidx.compose.ui.text.buildAnnotatedString {
                            append(body)
                            Regex("""(https?://|www\.|t\.me/)[^\s<>"]+""").findAll(body).forEach { m ->
                                var url = m.value; var end = m.range.last + 1
                                while (url.isNotEmpty() && url.last() in ".,;:!?)»”\"'") { url = url.dropLast(1); end-- }
                                if (url.isEmpty()) return@forEach
                                val full = if (url.startsWith("http")) url else "https://$url"
                                addLink(androidx.compose.ui.text.LinkAnnotation.Url(full, androidx.compose.ui.text.TextLinkStyles(androidx.compose.ui.text.SpanStyle(color = linkColor, textDecoration = androidx.compose.ui.text.style.TextDecoration.Underline))), m.range.first, end)
                            }
                        }
                    }
                    Text(linked, Modifier.graphicsLayer { alpha = ((fly.value - 0.35f) / 0.65f).coerceIn(0f, 1f) }.padding(start = 4.dp, end = 4.dp, top = if (media) 12.dp else 0.dp, bottom = 4.dp),
                        style = postText)   // the same size open and closed
                }
                if (translated != null) Text(if (original) tr("Übersetzung zeigen ({0})", Translate.name(Translate.target)) else tr("Übersetzt aus {0} · Original", Translate.fromName(srcLang ?: "")),
                    Modifier.padding(start = 4.dp, bottom = 4.dp).clip(RoundedCornerShape(8.dp)).clickable { original = !original }.padding(vertical = 4.dp, horizontal = 2.dp),
                    style = MaterialTheme.typography.labelMedium, color = cs.primary)
            }
            }
        } else {
            // closed: the size of a file row – picture 44 dp (only when the post has one), the text in one line, the channel and time below
            Row(Modifier.let { if (paperTint != null) it.background(paperTint) else it }.grainBehind(0.5f, item.chatId.toInt()).padding(start = if (media) 10.dp else 16.dp, end = 14.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (media) {
                    Box(Modifier.size(44.dp).clip(RoundedCornerShape(12.dp)).clickable(onClick = onOpenMedia)) {
                        FileTile(item, 44)
                        if (Repo.videoFileOf(item) != null) Box(Modifier.align(Alignment.Center).size(20.dp).clip(androidx.compose.foundation.shape.CircleShape).background(Color.Black.copy(alpha = 0.5f)), contentAlignment = Alignment.Center) {
                            Icon(Icons.Filled.PlayArrow, null, Modifier.size(14.dp), tint = Color.White)
                        }
                        val n = item.messages.size
                        if (n > 1) Text("$n", Modifier.align(Alignment.TopEnd).padding(2.dp).background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(50)).padding(horizontal = 4.dp),
                            color = Color.White, style = MaterialTheme.typography.labelSmall)
                    }
                    Spacer(Modifier.width(14.dp))
                }
                // two lines, both the post's own text (the channel shows when it is opened)
                Text(text.replace('\n', ' ').ifEmpty { if (media) tr("Beitrag") else item.title }, Modifier.weight(1f), style = postText, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/** The feed as one post per screen: swipe up for the next one, like TikTok. A long text is faded out at the bottom with "Mehr lesen". */
@Composable
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
private fun FeedPager(pager: androidx.compose.foundation.pager.PagerState, modifier: Modifier, onOpenAt: (List<Item>, Int) -> Unit, onMore: (Item) -> Unit, onOpenMedia: (Item) -> Unit, onAllOld: () -> Unit) {
    // a post that stays on the screen for a moment counts as read (like in Telegram)
    // "Neu": the oldest new post first, a swipe goes on towards the newest (shown once all of them are loaded); "Alle": newest first
    val view = if (Feed.unreadOnly) (if (Feed.end) Feed.items.reversed() else emptyList()) else Feed.items.toList()
    val cur = pager.settledPage
    LaunchedEffect(cur, view.size) {
        val it = view.getOrNull(cur) ?: return@LaunchedEffect
        kotlinx.coroutines.delay(1500); Feed.markRead(it)
    }
    LaunchedEffect(pager.currentPage, Feed.items.size) { if (!Feed.unreadOnly && Feed.items.isNotEmpty() && pager.currentPage >= Feed.items.size - 5) Feed.more() }
    androidx.compose.foundation.pager.VerticalPager(pager, modifier, beyondViewportPageCount = 0, key = { view.getOrNull(it)?.id ?: "end-${view.size}-${Feed.loading}" }) { page ->
        val item = view.getOrNull(page)
        if (item != null) FeedPage(item, pager.settledPage == page, onOpenAt, { onMore(item) }, { onOpenMedia(item) })
        else Column(Modifier.fillMaxSize().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            if (Feed.loading || (Feed.unreadOnly && !Feed.end)) CircularProgressIndicator(Modifier.size(28.dp))
            else if (Feed.unreadOnly && Feed.end) {
                Icon(Icons.Filled.CheckCircle, null, Modifier.size(40.dp), tint = Color(0xFF34A853))
                Text(if (view.isEmpty()) tr("Nichts Neues in deinen Kanälen") else tr("Alles gelesen"), Modifier.padding(top = 8.dp), style = MaterialTheme.typography.titleMedium)
                TextButton(onAllOld) { Text(tr("Ältere Beiträge anzeigen")) }
            } else Text(if (Feed.channels().isEmpty()) tr("Du folgst noch keinen Kanälen.") else tr("Keine Beiträge"), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** One full-screen post: channel line, the pictures / video, then the whole text. If it does not fit it fades out with "Mehr lesen"; a tap opens it to scroll. */
@Composable
private fun FeedPage(item: Item, active: Boolean, onOpenAt: (List<Item>, Int) -> Unit, onMore: () -> Unit, onOpenMedia: () -> Unit) {
    LaunchedEffect(item.id) { Repo.dlLog("Feed: Seite ${item.id} (${item.messages.size} Nachr., Typ ${item.messages.firstOrNull()?.d("content")?.type}), Speicher ${(Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) / 1_000_000} MB") }
    val cs = MaterialTheme.colorScheme
    val chat = Repo.chats[item.chatId]
    val text0 = remember(item.id) { Feed.textOf(item) }
    val translated by produceState(Translate.cached(item, text0), item.id, Translate.target, Translate.from) { value = Translate.cached(item, text0) ?: Translate.of(item, text0) }
    val srcLang = remember(item.id) { Translate.detect(text0) }
    var original by remember(item.id) { mutableStateOf(false) }
    var expanded by remember(item.id) { mutableStateOf(false) }
    val text = if (translated != null && !original) translated!! else text0
    val media = remember(item.id) { Feed.hasMedia(item) }
    val bg = if (androidx.compose.foundation.isSystemInDarkTheme()) Color(0xFF2B2824) else Color(0xFFFAF7F0)
    val files = remember(item.id) {
        item.messages.mapNotNull { m ->
            val p = parseContent(m.d("content") ?: J()); val fid = p.file ?: return@mapNotNull null
            if (p.symbol != "doc" && p.symbol != "audio") return@mapNotNull null
            Triple(Item("${item.chatId}-${m.i("id")}", item.chatId, listOf(m), false, p.name ?: item.title, "", "", item.dateSec, p.symbol, p.thumb, fid, p.name, p.size, p.mime), p, m)
        }
    }
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val fscope = rememberCoroutineScope()
    val body = text.ifEmpty { if (media || files.isNotEmpty()) "" else item.title }
    val postText = MaterialTheme.typography.bodyLarge.copy(fontSize = 17.sp, lineHeight = 25.sp)
    val linked = remember(body, cs.primary) { linkedPara(body, cs.primary) }
    var overflows by remember(item.id) { mutableStateOf(false) }
    val medias = remember(item.id) {
        item.messages.mapNotNull { m ->
            val p = parseContent(m.d("content") ?: J()); val fid = p.file ?: return@mapNotNull null
            if (p.symbol != "photo" && p.symbol != "video") return@mapNotNull null
            Triple(Item("${item.chatId}-${m.i("id")}", item.chatId, listOf(m), false, p.name ?: item.title, "", "", item.dateSec, p.symbol, p.thumb, fid, p.name, p.size, p.mime), p, m)
        }
    }
    @Composable fun Media() {
        if (!media || medias.isEmpty()) return
        val solo = medias.firstOrNull()?.let { (_, p, _) -> Repo.streamOf(p, p.name ?: item.title)?.takeIf { it.isVideo } }
        val maxH = LocalConfiguration.current.screenHeightDp.dp * (if (expanded) 0.6f else 0.42f)
        Box(Modifier.fillMaxWidth().heightIn(max = maxH).clip(RoundedCornerShape(14.dp))) {
            if (solo != null) {
                Box(Modifier.fillMaxWidth().height(maxH).background(Color.Black)) {
                    StreamPlayer(solo, Modifier.fillMaxSize(), autoplay = Repo.onWifi(), active = active)
                    Box(Modifier.align(Alignment.TopEnd).padding(8.dp).size(40.dp).clip(androidx.compose.foundation.shape.CircleShape).background(Color.Black.copy(alpha = 0.5f))
                        .clickable { Repo.showStream(solo) }, contentAlignment = Alignment.Center) { Icon(Icons.Filled.Fullscreen, tr("Vollbild"), Modifier.size(22.dp), tint = Color.White) }
                }
            } else {
                val cells = medias.mapIndexed { k, (it2, p, _) ->
                    Triple(it2, p, { val st = Repo.streamOf(p, p.name ?: item.title); if (st != null && st.isVideo) Repo.showStream(st) else onOpenAt(medias.map { x -> x.first }, k) })
                }
                if (cells.size == 1) PostMediaCard(cells[0].first, cells[0].second, false, cells[0].third) else PostCollage(cells)
            }
        }
    }
    @Composable fun Files() {
        // zip, pdf, music, voice messages …: a card with name and size; a tap plays or opens it
        files.forEach { (it2, p, _) ->
            Box(Modifier.padding(top = 8.dp).fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(cs.onSurface.copy(alpha = 0.06f))) {
                PostMediaCard(it2, p, false) {
                    if (Repo.playAudio(it2, files.filter { f -> f.second.symbol == "audio" }.map { f -> f.first })) return@PostMediaCard
                    if (needsViewer(it2)) onOpenAt(listOf(it2), 0)
                    else fscope.launch { it2.mainFileId?.let { fid -> Repo.path(fid)?.let { path -> openFile(ctx, path, it2.mime) } } }
                }
            }
        }
    }
    @Composable fun Header() {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
            if (chat != null) { Avatar(chat, 28); Spacer(Modifier.width(10.dp)) }
            Text(chat?.s("title") ?: tr("Kanal"), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, color = cs.primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(ChatData.timeOrDay(item.dateSec), style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
            Box(Modifier.padding(start = 4.dp).size(44.dp).clip(androidx.compose.foundation.shape.CircleShape).clickable(onClick = onMore), contentAlignment = Alignment.Center) {
                Icon(Icons.Filled.MoreVert, tr("Aktionen"), Modifier.size(22.dp), tint = cs.onSurfaceVariant)
            }
        }
    }
    @Composable fun Translation() {
        if (translated != null) Text(if (original) tr("Übersetzung zeigen ({0})", Translate.name(Translate.target)) else tr("Übersetzt aus {0} · Original", Translate.fromName(srcLang ?: "")),
            Modifier.padding(top = 6.dp).clip(RoundedCornerShape(8.dp)).clickable { original = !original }.padding(vertical = 6.dp, horizontal = 2.dp),
            style = MaterialTheme.typography.labelLarge, color = cs.primary)
    }
    // swipe right: save (copy to "Meine Dateien"), swipe left: hide this channel from the feed (same swipe as in the other lists)
    Box(Modifier.fillMaxSize().padding(horizontal = 8.dp, vertical = 4.dp).padding(bottom = LocalBottomPad.current)) {
    CompositionLocalProvider(LocalRowShape provides RoundedCornerShape(24.dp)) {
    BounceSwipe(enabled = true, moveIcon = Icons.Filled.Download, deleteIcon = Icons.Filled.VisibilityOff,
        onMove = { Repo.savedFolder()?.let { Repo.copyItems(listOf(item), it.id) } },
        onDelete = {
            android.widget.Toast.makeText(Repo.app, tr("Kanal ausgeblendet (wieder einblenden: ⋮ → Ausgeblendete Kanäle)"), android.widget.Toast.LENGTH_SHORT).show()
            Feed.hide(item.chatId)
        }) {
        Box(Modifier.fillMaxSize().clip(RoundedCornerShape(24.dp)).background(bg)) {
        if (expanded) {
            // opened: everything scrolls; when the end is reached a swipe goes on to the next post
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
                Header(); Media(); Files()
                if (body.isNotEmpty()) androidx.compose.foundation.text.selection.SelectionContainer { Text(linked, Modifier.padding(top = if (media) 12.dp else 0.dp), style = postText) }
                Translation()
                TextButton({ expanded = false }, Modifier.padding(top = 8.dp)) { Text(tr("Weniger anzeigen")) }
            }
        } else {
            Column(Modifier.fillMaxSize().padding(16.dp)) {
                Header(); Media(); Files()
                BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().padding(top = if (media) 12.dp else 0.dp)) {
                    if (body.isNotEmpty()) Text(linked, Modifier.heightIn(max = maxHeight).clipToBounds(), style = postText, onTextLayout = { overflows = it.didOverflowHeight })
                    if (overflows) Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(96.dp)
                        .background(Brush.verticalGradient(0f to bg.copy(alpha = 0f), 0.75f to bg)).clickable(indication = null, interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }) { expanded = true },
                        contentAlignment = Alignment.BottomCenter) {
                        Text(tr("Mehr lesen"), Modifier.padding(bottom = 4.dp).clip(RoundedCornerShape(20.dp)).background(cs.primary.copy(alpha = 0.12f)).padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.labelLarge, color = cs.primary)
                    }
                }
                Translation()
            }
        }
        }
    }
    }
    }
}

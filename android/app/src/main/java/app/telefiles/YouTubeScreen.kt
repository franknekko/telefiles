package app.telefiles

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DoneAll
import androidx.compose.material.icons.filled.Headphones
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Subscriptions
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.launch

/** The YouTube feed (the fourth place at the bottom): new videos of the channels you added, newest first. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun YouTubeScreen() {
    val scope = rememberCoroutineScope()
    val cs = MaterialTheme.colorScheme
    var showAll by remember { mutableStateOf(false) }
    var adding by remember { mutableStateOf(false) }
    var manage by remember { mutableStateOf(false) }
    var playing by remember { mutableStateOf<YouTube.Video?>(null) }
    var saveOf by remember { mutableStateOf<YouTube.Video?>(null) }
    // a channel's own page: all its videos (not only the newest from the feed)
    var openChan by remember { mutableStateOf<YouTube.Chan?>(null) }
    val chanVideos = remember { mutableStateListOf<YouTube.Video>() }
    var chanMore by remember { mutableStateOf(true) }
    var chanLoading by remember { mutableStateOf(false) }
    var chanFailed by remember { mutableStateOf(false) }
    fun loadChan() {
        val c = openChan ?: return
        if (chanLoading || !chanMore) return
        chanLoading = true
        scope.launch {
            val got = WebImport.channelVideos(c, chanVideos.size + 1, 50)
            if (openChan?.id == c.id) {
                if (got == null) chanFailed = true else { chanVideos.addAll(got.filter { v -> chanVideos.none { it.id == v.id } }); chanMore = got.size >= 50 }
            }
            chanLoading = false
        }
    }
    fun openChannel(id: String) {
        val c = YouTube.channels.firstOrNull { it.id == id } ?: return
        openChan = c; chanVideos.clear(); chanMore = true; chanFailed = false; loadChan()
    }
    androidx.activity.compose.BackHandler(enabled = openChan != null && playing == null) { openChan = null }
    val shift = rememberTabShift()
    val state = rememberLazyListState()
    LaunchedEffect(openChan?.id) { state.scrollToItem(0) }
    LaunchedEffect(Unit) { YouTube.refresh() }
    YouTube.seenRev
    // what was new when you came here stays in "Neu" while you are on this page, even after it counts as seen (gone the next time you open the page)
    val stay = remember { mutableStateListOf<String>() }
    val fresh = YouTube.videos.filter { !YouTube.isSeen(it.id) }
    SideEffect { fresh.forEach { if (it.id !in stay) stay.add(it.id) } }
    val list = if (openChan != null) chanVideos.toList() else if (showAll) YouTube.videos.toList() else YouTube.videos.filter { !YouTube.isSeen(it.id) || it.id in stay }
    Box(Modifier.fillMaxSize().background(cs.surfaceContainer).windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))) {
        Column(Modifier.fillMaxSize().tabLayer(shift)) {
            var refreshing by remember { mutableStateOf(false) }
            val ptr = androidx.compose.material3.pulltorefresh.rememberPullToRefreshState()
            PullToRefreshBox(isRefreshing = refreshing, state = ptr, indicator = { GlassRefresh(ptr, refreshing, LocalDockPad.current + 8.dp, null) },
                onRefresh = { refreshing = true; scope.launch { YouTube.refresh(); refreshing = false } }, modifier = Modifier.fillMaxSize()) {
                LazyColumn(Modifier.fillMaxSize().fadeTop(), state = state,
                    contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = LocalDockPad.current + 8.dp, bottom = 24.dp + LocalBottomPad.current), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (openChan != null) item(key = "chanbar") {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            IconButton({ openChan = null }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, tr("Zurück")) }
                            Column(Modifier.weight(1f)) {
                                Text(openChan!!.title, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(tr("Alle Videos des Kanals"), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                            }
                        }
                    }
                    if (openChan == null) item(key = "bar") {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            val n = YouTube.unread
                            GlassSegmented(listOf(if (n > 0) tr("Neu · {0}", n) else tr("Neu"), tr("Alle")), if (showAll) 1 else 0, Modifier.weight(1f), onGlass = true) { showAll = it == 1 }
                            IconButton({ adding = true }) { Icon(Icons.Filled.Add, tr("Kanal hinzufügen")) }
                            Box {
                                var more by remember { mutableStateOf(false) }
                                IconButton({ more = true }) { Icon(Icons.Filled.MoreVert, tr("Mehr")) }
                                GlassDropdownMenu(more, { more = false }) {
                                    DropdownMenuItem(text = { Text(tr("Alle als gesehen markieren")) }, leadingIcon = { Icon(Icons.Filled.DoneAll, null) }, onClick = { more = false; YouTube.markAllSeen() })
                                    DropdownMenuItem(text = { Text(tr("Kanäle ({0})", YouTube.channels.size)) }, leadingIcon = { Icon(Icons.Filled.Subscriptions, null) }, onClick = { more = false; manage = true })
                                    DropdownMenuItem(text = { Text(tr("Aktualisieren")) }, leadingIcon = { Icon(Icons.Filled.Refresh, null) }, onClick = { more = false; scope.launch { YouTube.refresh() } })
                                }
                            }
                        }
                    }
                    if (openChan == null && YouTube.channels.isEmpty()) item(key = "empty") {
                        Column(Modifier.fillMaxWidth().padding(vertical = 40.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            Icon(Icons.Filled.Subscriptions, null, Modifier.size(44.dp), tint = cs.primary)
                            Text(tr("Füge YouTube-Kanäle hinzu"), Modifier.padding(top = 10.dp), style = MaterialTheme.typography.titleMedium)
                            Text(tr("Ihre neuen Videos erscheinen dann hier – ohne Werbung. Nach rechts wischen speichert ein Video als Audio, z. B. in deinen Podcast-Ordner."),
                                Modifier.padding(horizontal = 24.dp, vertical = 6.dp), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                            FilledTonalButton({ adding = true }, Modifier.padding(top = 8.dp)) { Text(tr("Kanal hinzufügen")) }
                        }
                    } else if (openChan == null && list.isEmpty() && !YouTube.loading) item(key = "none") {
                        Text(if (showAll) tr("Noch keine Videos") else tr("Nichts Neues – „Alle“ zeigt auch die gesehenen."), Modifier.padding(24.dp), color = cs.onSurfaceVariant)
                    }
                    items(list, key = { it.id }) { v ->
                        Box(Modifier.animateItem()) {
                            CompositionLocalProvider(LocalRowShape provides RoundedCornerShape(18.dp)) {
                                BounceSwipe(enabled = true, onMove = { saveOf = v }, onDelete = { YouTube.hide(v.id); chanVideos.removeAll { it.id == v.id } }, moveIcon = Icons.Filled.Download, deleteIcon = Icons.Filled.VisibilityOff) {
                                    VideoCard(v, onChannel = if (openChan == null) { { openChannel(v.chan) } } else null) { v.play() }
                                }
                            }
                        }
                        if (openChan == null) LaunchedEffect(v.id) { kotlinx.coroutines.delay(2500); YouTube.markSeen(v.id) }
                    }
                    // the channel's page: the next 50 when you reach the end
                    if (openChan != null) item(key = "chanmore") {
                        Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                            when {
                                chanLoading -> Column(horizontalAlignment = Alignment.CenterHorizontally) { CircularProgressIndicator(Modifier.size(24.dp)); Text(tr("Lade Videos des Kanals …"), Modifier.padding(top = 8.dp), color = cs.onSurfaceVariant, style = MaterialTheme.typography.bodySmall) }
                                chanFailed -> Column(horizontalAlignment = Alignment.CenterHorizontally) { Text(tr("Die Videos ließen sich nicht laden."), color = cs.onSurfaceVariant); TextButton({ chanFailed = false; loadChan() }) { Text(tr("Nochmal")) } }
                                chanMore -> { FilledTonalButton({ loadChan() }) { Text(tr("Mehr laden")) }; LaunchedEffect(chanVideos.size) { if (chanVideos.isNotEmpty()) loadChan() } }
                                else -> Text(tr("Das waren alle Videos."), color = cs.onSurfaceVariant)
                            }
                        }
                    }
                    if (openChan == null && YouTube.loading) item { Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator(Modifier.size(24.dp)) } }
                }
            }
        }
    }
    if (adding) AddChannelDialog { adding = false }
    if (manage) GlassAlertDialog(onDismissRequest = { manage = false }, title = { Text(tr("YouTube-Kanäle")) },
        text = {
            Column(Modifier.heightIn(max = 420.dp).verticalScroll(androidx.compose.foundation.rememberScrollState())) {
                if (YouTube.channels.isEmpty()) Text(tr("Noch keine."), color = cs.onSurfaceVariant)
                YouTube.channels.forEach { c ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(c.title, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        IconButton({ YouTube.remove(c.id) }) { Icon(Icons.Filled.Close, tr("Entfernen")) }
                    }
                }
            }
        },
        confirmButton = { TextButton({ manage = false }) { Text(tr("Fertig")) } },
        dismissButton = { TextButton({ manage = false; adding = true }) { Text(tr("Hinzufügen")) } })
    // a swipe to the right: the sound of the video into a folder (the podcast folder you used last time is offered first)
    // first the question: the video or only its sound
    var saveAudio by remember { mutableStateOf<Boolean?>(null) }
    if (saveOf != null && saveAudio == null) {
        val v = saveOf!!
        ActionSheet(head = {
            Column {
                Text(tr("Speichern"), style = MaterialTheme.typography.titleMedium)
                Text(v.title, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }, groups = listOf(listOf(
            Act(tr("Als Video speichern"), Icons.Filled.Movie) { saveOf = v; saveAudio = false },
            Act(tr("Als Audio speichern"), Icons.Filled.Headphones) { saveOf = v; saveAudio = true }
        )), onDismiss = { saveOf = null })   // (the sheet calls this first and the chosen action after it: the action sets the video again)
    }
    if (saveOf != null && saveAudio != null) {
        val v = saveOf!!; val audio = saveAudio!!
        val prefs = Repo.app.getSharedPreferences("telefiles", android.content.Context.MODE_PRIVATE)
        val key = if (audio) "yt_folder" else "yt_folder_video"
        PickFolder(if (audio) tr("Als Audio speichern in…") else tr("Als Video speichern in…"), Repo.moveTargets(emptySet()), false, { saveOf = null; saveAudio = null }, tr("Hier speichern"),
            startAt = prefs.getLong(key, 0L).takeIf { it != 0L }) { id ->
            saveOf = null; saveAudio = null
            if (id != null) {
                prefs.edit().putLong(key, id).apply()
                WebImport.start(WebImport.Info(v.url, v.title, 0, true, "youtube"), audioOnly = audio, folderId = id)
                YouTube.markSeen(v.id)
            }
        }
    }
}

@Composable
private fun VideoCard(v: YouTube.Video, onChannel: (() -> Unit)? = null, onPlay: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    val img by produceState<android.graphics.Bitmap?>(null, v.thumb, Repo.thumbRev) { value = YouTube.image(v.thumb) }
    val pos = remember(v.id) { YouTube.posFor(v.id) }
    Surface(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).clickable(onClick = onPlay), shape = RoundedCornerShape(18.dp), color = cs.surfaceContainerLow) {
        Column {
            Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).background(Color.Black)) {
                img?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
                Box(Modifier.align(Alignment.Center).size(52.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.45f)), contentAlignment = Alignment.Center) {
                    Icon(Icons.Filled.PlayArrow, tr("Abspielen"), Modifier.size(32.dp), tint = Color.White)
                }
                if (!YouTube.isSeen(v.id)) Box(Modifier.align(Alignment.TopStart).padding(10.dp).clip(RoundedCornerShape(8.dp)).background(cs.primary).padding(horizontal = 8.dp, vertical = 2.dp)) {
                    Text(tr("Neu"), style = MaterialTheme.typography.labelSmall, color = cs.onPrimary)
                }
                if (pos > 0) Box(Modifier.align(Alignment.BottomStart).fillMaxWidth().height(3.dp).background(Color.White.copy(alpha = 0.3f)))
                if (v.duration > 0) Text(if (v.duration >= 3600) "%d:%02d:%02d".format(v.duration / 3600, v.duration / 60 % 60, v.duration % 60) else "%d:%02d".format(v.duration / 60, v.duration % 60),
                    Modifier.align(Alignment.BottomEnd).padding(8.dp).clip(RoundedCornerShape(6.dp)).background(Color.Black.copy(alpha = 0.7f)).padding(horizontal = 6.dp, vertical = 2.dp),
                    color = Color.White, style = MaterialTheme.typography.labelSmall)
            }
            Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                Text(v.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                // the channel's name opens its page with all of its videos
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(v.chanTitle, Modifier.then(if (onChannel != null) Modifier.clip(RoundedCornerShape(6.dp)).clickable(onClick = onChannel) else Modifier).padding(vertical = 2.dp),
                        style = MaterialTheme.typography.bodySmall, color = if (onChannel != null) cs.primary else cs.onSurfaceVariant, maxLines = 1)
                    if (v.published > 0) Text(" · " + ChatData.timeOrDay(v.published), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant, maxLines = 1)
                }
            }
        }
    }
}

/** The video in the app's own player (its file itself: no YouTube player, so no ads); goes on where you stopped. */
@Composable
private fun YouTubePlayer(v: YouTube.Video, onClose: () -> Unit) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val url by produceState<String?>(null, v.id) { value = WebImport.streamUrl(v.url) ?: "" }
    val player = remember(v.id) { androidx.media3.exoplayer.ExoPlayer.Builder(ctx).build() }
    var wide by remember { mutableStateOf<Boolean?>(null) }
    var failed by remember { mutableStateOf(false) }
    VideoRotation(true, wide)
    LaunchedEffect(url) {
        val u = url ?: return@LaunchedEffect
        if (u.isEmpty()) return@LaunchedEffect
        // a plain file, or a stream in parts (HLS, ".m3u8"): the player is told which
        val item = androidx.media3.common.MediaItem.Builder().setUri(u).apply { if (u.contains(".m3u8") || u.contains("/manifest/hls")) setMimeType(androidx.media3.common.MimeTypes.APPLICATION_M3U8) }.build()
        val ok = runCatching { player.setMediaItem(item); player.prepare() }
        if (ok.isFailure) { Repo.dlLog("YouTube-Player: ${ok.exceptionOrNull()}"); failed = true; return@LaunchedEffect }
        val at = YouTube.posFor(v.id); if (at > 5_000) player.seekTo(at - 3_000)
        player.playWhenReady = true
    }
    DisposableEffect(player) {
        val l = object : androidx.media3.common.Player.Listener {
            override fun onVideoSizeChanged(s: androidx.media3.common.VideoSize) { if (s.width > 0) wide = s.width > s.height }
            override fun onPlayerError(e: androidx.media3.common.PlaybackException) { Repo.dlLog("YouTube-Player: ${e.errorCodeName} ${e.message}"); failed = true }
        }
        player.addListener(l)
        onDispose {
            YouTube.savePos(v.id, player.currentPosition); player.removeListener(l); player.release()
            (ctx as? android.app.Activity)?.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED   // the phone decides again
        }
    }
    LaunchedEffect(player) { while (true) { kotlinx.coroutines.delay(10_000); if (player.isPlaying) YouTube.savePos(v.id, player.currentPosition) } }
    androidx.activity.compose.BackHandler { onClose() }
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        when (if (failed) "" else url) {
            null -> Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                CircularProgressIndicator(color = Color.White)
                Text(tr("Lade Video …"), Modifier.padding(top = 10.dp), color = Color.White)
            }
            "" -> Text(tr("Dieses Video ließ sich nicht laden. Bitte später noch einmal versuchen."), Modifier.align(Alignment.Center).padding(24.dp), color = Color.White)
            else -> AndroidView(modifier = Modifier.fillMaxSize(), factory = { c -> androidx.media3.ui.PlayerView(c).apply { this.player = player; useController = true } })
        }
        IconButton(onClose, Modifier.align(Alignment.TopEnd).statusBarsPadding().padding(8.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.5f))) {
            Icon(Icons.Filled.Close, tr("Schließen"), tint = Color.White)
        }
    }
}

@Composable
private fun AddChannelDialog(close: () -> Unit) {
    val scope = rememberCoroutineScope()
    var link by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var err by remember { mutableStateOf<String?>(null) }
    // a YouTube link copied before: offered straight away
    LaunchedEffect(Unit) {
        val clip = (Repo.app.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager)?.primaryClip?.getItemAt(0)?.text?.toString()
        if (clip != null && clip.contains("youtu")) link = clip.trim()
    }
    GlassAlertDialog(onDismissRequest = close, title = { Text(tr("YouTube-Kanal hinzufügen")) },
        text = {
            Column {
                Text(tr("Link zum Kanal (youtube.com/@name) oder zu irgendeinem Video des Kanals."), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedTextField(link, { link = it; err = null }, Modifier.fillMaxWidth().padding(top = 8.dp), singleLine = true, placeholder = { Text("https://www.youtube.com/@…") })
                err?.let { Text(it, Modifier.padding(top = 6.dp), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = {
            Button({ busy = true; scope.launch { val e = YouTube.add(link); busy = false; if (e == null) close() else err = e } }, enabled = link.isNotBlank() && !busy) {
                Text(if (busy) tr("Suche …") else tr("Hinzufügen"))
            }
        },
        dismissButton = { TextButton(close) { Text(tr("Abbrechen")) } })
}

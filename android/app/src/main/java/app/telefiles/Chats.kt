@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.ExperimentalFoundationApi::class)

package app.telefiles

import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitEachGesture

import android.content.Intent
import android.graphics.BitmapFactory
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.graphics.Color
import kotlinx.coroutines.flow.distinctUntilChanged
import androidx.compose.material.icons.filled.UnfoldMore
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.ui.layout.layout
import androidx.compose.ui.zIndex
import androidx.compose.material.icons.filled.DoneAll
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.animation.animateContentSize
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.border
import androidx.compose.ui.draw.rotate
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.ui.graphics.asComposeRenderEffect
import kotlinx.coroutines.delay
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

/** The app: the open tab shows files (folders) or chats; the bottom bar switches that for the open tab. */
@Composable
fun MainScreen() {
    val density = LocalDensity.current
    val imeUp = WindowInsets.ime.getBottom(density) > 0
    val barVisible = !Tabs.overlayOpen && !imeUp
    val barView = androidx.compose.ui.platform.LocalView.current
    // every tab keeps a recent picture of itself, so a neighbour that peeks in never shows only its name
    val snapKey = listOf(Tabs.active, Tabs.tick, Repo.selected?.id, Tabs.cur.mode, Tabs.cur.chat, Tabs.list.size, DragDrop.active)
    LaunchedEffect(snapKey) {
        kotlinx.coroutines.delay(900)
        if (!DragDrop.active && !Tabs.overlayOpen && !Tabs.overview) {
            val t = Tabs.cur
            Snap.grab(barView, android.graphics.Rect(0, 0, barView.rootView.width, barView.rootView.height), 0.6f) { if (!DragDrop.active && !Tabs.overlayOpen) t.snap = it }
        }
    }
    // scrolling down hides the rail, scrolling up brings it back
    val railScroll = remember { object : androidx.compose.ui.input.nestedscroll.NestedScrollConnection {
        // only what the list really scrolled counts: when everything fits on the screen nothing moves, so the bars and the player stay as they are
        override fun onPostScroll(consumed: androidx.compose.ui.geometry.Offset, available: androidx.compose.ui.geometry.Offset, source: androidx.compose.ui.input.nestedscroll.NestedScrollSource): androidx.compose.ui.geometry.Offset {
            Glass.kick()
            if (consumed.y < -6f && !Tabs.railHidden && !Tabs.listFits) Tabs.railHidden = true
            else if ((consumed.y > 6f || available.y > 6f) && Tabs.railHidden) Tabs.railHidden = false   // also pulling down at the top of a list that cannot scroll
            return androidx.compose.ui.geometry.Offset.Zero
        }
    } }
    val barShown = barVisible && (!Tabs.railHidden || DragDrop.active)     // while files are held it stays: dropping on its chips switches tabs
    // a new place starts with everything shown: a folder with few files (that cannot scroll) must never keep the collapsed state of the previous one
    LaunchedEffect(Repo.selected?.id, Tabs.active, Tabs.cur.mode, Tabs.cur.chat) { Tabs.railHidden = false }
    // liquid glass: the page is recorded once more; the tab strip, the bottom bar and the player show it behind themselves
    val main = rememberGlassSource()
    GlassClock()
    var stripH by remember { mutableStateOf(0) }
    var barH by remember { mutableStateOf(0) }
    var dockFull by remember { mutableStateOf(0) }
    val navB = WindowInsets.navigationBars.getBottom(density)
    // the room of the status bar (clock, WLAN, battery) and the camera cutout: the page starts below it
    stripH = WindowInsets.safeDrawing.getTop(density)
    val topChrome = with(density) { (if (Tabs.overlayOpen) 0 else stripH + 6.dp.roundToPx()).toDp() }   // + the strip's own 2 dp below = 8 dp gap
    // lists keep the same room at the bottom whether the bar is shown or slid away, so nothing jumps
    val bottomPad = with(density) { (if (barVisible) maxOf(barH, navB + 56.dp.roundToPx()) else navB).toDp() }
    val bottomNow by androidx.compose.animation.core.animateDpAsState(if (barShown) bottomPad else with(density) { navB.toDp() }, label = "bottomNow")
    SideEffect { Chrome.bottomNow = bottomNow }
    val dockPad = topChrome + with(density) { (if ((Repo.audioNow != null || Repo.videoNow != null) && !Tabs.overlayOpen) dockFull + 8.dp.roundToPx() else 0).toDp() }
    val dockPainter = rememberGlassPainter()
    val backdrop: androidx.compose.ui.graphics.drawscope.DrawScope.(androidx.compose.ui.geometry.Offset) -> Unit = { own -> with(dockPainter) { paint(main, own, 16.dp.toPx()) } }
    Box(Modifier.fillMaxSize().dragObserver().background(MaterialTheme.colorScheme.surfaceContainer).imePadding()
        // any touch wakes the glass up, so it follows the page smoothly while something moves
        .pointerInput(Unit) { awaitPointerEventScope { while (true) { awaitPointerEvent(androidx.compose.ui.input.pointer.PointerEventPass.Initial); Glass.kick() } } }) {
        Box(Modifier.fillMaxSize().nestedScroll(railScroll)
            .then(if (!Tabs.overlayOpen) Modifier.consumeWindowInsets(WindowInsets.statusBars) else Modifier)
            .then(if (Tabs.cur.mode != 0) Modifier.grainBehind(0.40f, 0) else Modifier)) {
            // the page fills the whole screen: it runs on under the tab strip, the player and the bottom bar
            androidx.compose.runtime.CompositionLocalProvider(LocalDockPad provides dockPad, LocalBottomPad provides bottomPad, LocalGlass provides main) {
                Box(Modifier.fillMaxSize().glassSource(main)) {
                    when (Tabs.cur.mode) { 0 -> FilesScreen(); 1 -> ChatsScreen(); 3 -> YouTubeScreen(); else -> FeedScreen() }
                }
            }
            // the audio player floats over the page (like on the OKTAVS website): the page scrolls on underneath, behind the glass, with a soft shadow
            Repo.audioNow?.let { a ->
                val hidden = Tabs.overlayOpen
                val flat by androidx.compose.animation.core.animateFloatAsState(if (Tabs.railHidden) 1f else 0f, androidx.compose.animation.core.spring(stiffness = androidx.compose.animation.core.Spring.StiffnessMediumLow), label = "dock")
                // swipe the player away to the left or right: it stops (the position is kept) and closes
                val dx = remember(a.fileId) { androidx.compose.animation.core.Animatable(0f) }
                val swipeScope = rememberCoroutineScope()
                Box(if (hidden) Modifier.layout { m, c -> m.measure(c); layout(0, 0) { } }
                    else Modifier.align(Alignment.TopCenter).padding(start = 10.dp, end = 10.dp, top = topChrome + 2.dp).onGloballyPositioned { if (flat < 0.01f) dockFull = it.size.height }
                        .graphicsLayer { translationX = dx.value; alpha = (1f - Math.abs(dx.value) / (size.width.coerceAtLeast(1f) * 0.9f)).coerceIn(0f, 1f); compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.ModulateAlpha }
                        .pointerInput(a.fileId) {
                            detectHorizontalDragGestures(
                                onDragEnd = {
                                    swipeScope.launch {
                                        if (Math.abs(dx.value) > size.width * 0.28f) {
                                            dx.animateTo(Math.signum(dx.value) * size.width * 1.15f, androidx.compose.animation.core.tween(180))
                                            AudioCtl.stop(); Repo.audioNow = null
                                        } else dx.animateTo(0f, androidx.compose.animation.core.spring(androidx.compose.animation.core.Spring.DampingRatioMediumBouncy, androidx.compose.animation.core.Spring.StiffnessMedium))
                                    }
                                },
                                onDragCancel = { swipeScope.launch { dx.animateTo(0f) } }
                            ) { ch, d -> ch.consume(); swipeScope.launch { dx.snapTo(dx.value + d) } }
                        }) {
                    androidx.compose.runtime.key(a.fileId) { AudioCard(a, collapse = flat, onClose = { AudioCtl.stop(); Repo.audioNow = null }, backdrop = backdrop) }
                }
            }
            androidx.compose.runtime.CompositionLocalProvider(LocalBottomPad provides bottomNow, LocalGlass provides main) { PackBars() }
            androidx.compose.runtime.CompositionLocalProvider(LocalGlass provides main) { DragLayer() }
            TabOverview()
            if (Repo.conn != "Ready" && Repo.conn != "Updating") Surface(Modifier.align(Alignment.TopCenter).padding(top = topChrome + 4.dp), shape = RoundedCornerShape(50), color = MaterialTheme.colorScheme.errorContainer, shadowElevation = 4.dp) {
                Text(when (Repo.conn) { "WaitingForNetwork" -> tr("Warte auf Netz …"); "ConnectingToProxy" -> tr("Verbinde mit Proxy …"); else -> tr("Verbinde …") },
                    Modifier.padding(horizontal = 14.dp, vertical = 5.dp), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onErrorContainer)
            }
        }
        // the tabs float over the top of the page, as glass
        // (the tabs are in the bar at the bottom now; at the top only the room of the status bar, and once the hint about two folders)
        if (!Tabs.overlayOpen) Box(Modifier.align(Alignment.BottomCenter).padding(bottom = bottomNow + 4.dp)) { TabHint(main) }
        // Dateien / Chats / Kanäle at the bottom, as glass; it slides away while a list is scrolled down and comes back when scrolling up
        if (barVisible) Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().onGloballyPositioned { if (barShown) barH = it.size.height }) {
            val slide by androidx.compose.animation.core.animateFloatAsState(if (barShown) 0f else 1f, androidx.compose.animation.core.spring(stiffness = androidx.compose.animation.core.Spring.StiffnessMediumLow), label = "bar")
            Row(Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom)).fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)     /* in landscape it keeps clear of the camera like the bar at the top */
                .graphicsLayer { translationY = slide * (size.height + 24.dp.toPx() + navB); alpha = 1f - slide }
                .height(48.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                BottomTabs(enabled = slide < 0.5f, src = main)
            }
        }
        // the video player at the top (like the audio player): it plays on while you move through folders; one button makes it
        // full screen and back – it is the same player, so the video simply goes on
        VideoRotation(Repo.videoNow != null && Repo.videoFull, Repo.videoWide)
        Repo.videoNow?.let { v ->
            val full = Repo.videoFull
            val hidden = Tabs.overlayOpen && !full
            // swipe it away to the left or right, like the audio player (its place is kept)
            val vdx = remember(v.fileId) { androidx.compose.animation.core.Animatable(0f) }
            val vdy = remember(v.fileId) { androidx.compose.animation.core.Animatable(0f) }
            val vScope = rememberCoroutineScope()
            Box(when {
                full -> Modifier.fillMaxSize().background(Color.Black)
                hidden -> Modifier.layout { m, c -> m.measure(c); layout(0, 0) { } }
                else -> Modifier.align(Alignment.TopCenter).padding(start = 10.dp, end = 10.dp, top = topChrome + 2.dp).fillMaxWidth().aspectRatio(16f / 9f)
                    .onGloballyPositioned { dockFull = it.size.height }
                    .graphicsLayer { translationX = vdx.value; alpha = (1f - Math.abs(vdx.value) / (size.width.coerceAtLeast(1f) * 0.9f)).coerceIn(0f, 1f) }
                    .graphicsLayer { shadowElevation = 10.dp.toPx(); shape = RoundedCornerShape(16.dp); clip = true }.background(Color.Black)
            }.then(if (hidden) Modifier else Modifier
                .graphicsLayer { translationY = vdy.value }
                // looked at before the video gets the touch: a clear sideways move swipes the small player away, a clear move up makes it
                // full screen, down (in full screen) small again; everything else (taps, double taps, holding) goes to the video
                .pointerInput(v.fileId, full) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false, pass = androidx.compose.ui.input.pointer.PointerEventPass.Initial)
                        var mode = 0; var tx = 0f; var ty = 0f            // 0 not yet, 1 sideways, 2 up/down
                        while (true) {
                            val ev = awaitPointerEvent(androidx.compose.ui.input.pointer.PointerEventPass.Initial)
                            val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                            if (!ch.pressed) break
                            val d = ch.position - ch.previousPosition
                            tx += d.x; ty += d.y
                            val slop = viewConfiguration.touchSlop
                            if (mode == 0) {
                                if (!full && Math.abs(tx) > slop && Math.abs(tx) > Math.abs(ty) * 1.5f) mode = 1
                                else if (Math.abs(ty) > slop * 1.5f && Math.abs(ty) > Math.abs(tx) * 1.5f && ((!full && ty < 0) || (full && ty > 0))) mode = 2
                            }
                            if (mode == 1) { ch.consume(); vScope.launch { vdx.snapTo(vdx.value + d.x) } }
                            if (mode == 2) { ch.consume(); vScope.launch { vdy.snapTo(ty * 0.4f) } }
                        }
                        when (mode) {
                            1 -> vScope.launch {
                                if (Math.abs(vdx.value) > size.width * 0.28f) {
                                    vdx.animateTo(Math.signum(vdx.value) * size.width * 1.15f, androidx.compose.animation.core.tween(180))
                                    Repo.videoFull = false; Repo.videoNow = null
                                } else vdx.animateTo(0f, androidx.compose.animation.core.spring(androidx.compose.animation.core.Spring.DampingRatioMediumBouncy, androidx.compose.animation.core.Spring.StiffnessMedium))
                            }
                            2 -> vScope.launch {
                                if (Math.abs(ty) > 56.dp.toPx()) Repo.videoFull = !full
                                vdy.animateTo(0f, androidx.compose.animation.core.spring(androidx.compose.animation.core.Spring.DampingRatioLowBouncy, androidx.compose.animation.core.Spring.StiffnessMedium))
                            }
                        }
                    }
                })) {
                androidx.compose.runtime.key(v.fileId) { VideoDock(v, full, { Repo.videoFull = it }) { Repo.videoFull = false; Repo.videoNow = null } }
            }
        }
    }
    DragDrop.sendTo?.let { SendDialog(it) }
    ChatUi.askDirect?.let { DirectAskDialog(it) }
    WebImport.dialogUrl?.let { WebImportDialog(it) }
}

/** Text turned by 90°, read from top to bottom. */
private fun Modifier.vertical(): Modifier = this.layout { m, c ->
    val p = m.measure(androidx.compose.ui.unit.Constraints())
    layout(p.height, p.width) { p.place(-(p.width / 2 - p.height / 2), -(p.height / 2 - p.width / 2)) }
}

/** With two tabs the other one always peeks in at its edge as a slim tab: a tap opens it. */
@Composable
private fun BoxScope.OtherTabHandle() {
    val show = Tabs.list.size == 2 && !DragDrop.active && !Tabs.overlayOpen
    val right = Tabs.hasRight
    val other = Tabs.list.getOrNull(if (right) Tabs.active + 1 else Tabs.active - 1)
    androidx.compose.animation.AnimatedVisibility(show && other != null, Modifier.align(if (right) Alignment.CenterEnd else Alignment.CenterStart),
        enter = slideInHorizontally { if (right) it else -it } + fadeIn(), exit = slideOutHorizontally { if (right) it else -it } + fadeOut()) {
        val t = other ?: return@AnimatedVisibility
        val shape = if (right) RoundedCornerShape(topStart = 14.dp, bottomStart = 14.dp) else RoundedCornerShape(topEnd = 14.dp, bottomEnd = 14.dp)
        Surface(Modifier.width(22.dp).fillMaxHeight(0.36f).clip(shape).clickable { Tabs.go(if (right) 1 else -1) }, shape = shape,
            color = MaterialTheme.colorScheme.surfaceContainerHighest, shadowElevation = 6.dp,
            border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
            Column(Modifier.fillMaxSize().padding(vertical = 10.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                Icon(if (t.mode == 1) Icons.Filled.Forum else Icons.Filled.Folder, null, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(8.dp))
                Text(Tabs.titleOf(t), Modifier.vertical().rotate(90f), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurface, maxLines = 1, softWrap = false)
            }
        }
    }
}

/** Dateien / Chats: a thin rail along the whole left edge, each half one button, the labels written downwards. */
@Composable
private fun ModeRail() {
    Column(Modifier.fillMaxHeight().width(30.dp).windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Start + WindowInsetsSides.Vertical)).padding(start = 3.dp, top = 6.dp, bottom = 6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        listOf(0 to (Icons.Filled.Folder to tr("Dateien")), 1 to (Icons.Filled.Forum to tr("Chats"))).forEach { (m, v) ->
            val on = Tabs.cur.mode == m
            val bg by androidx.compose.animation.animateColorAsState(if (on) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.5f), label = "rail")
            val fg = if (on) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant
            Box(Modifier.weight(1f).fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(bg).clickable { Tabs.setMode(m) }, contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(v.first, v.second, Modifier.size(16.dp), tint = fg)
                    Spacer(Modifier.height(8.dp))
                    Text(v.second, Modifier.vertical().rotate(90f), style = MaterialTheme.typography.labelLarge, color = fg, maxLines = 1, softWrap = false)
                }
            }
        }
    }
}

/** Switching on direct sending in a chat: what it does, and that the other person sees one message in Telegram. */
@Composable
private fun DirectAskDialog(chat: Long) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    GlassAlertDialog(onDismissRequest = { ChatUi.askDirect = null },
        title = { Text(tr("Direkt senden einschalten?")) },
        text = { Text(tr("Dateien aus diesem Chat gehen dann direkt von Gerät zu Gerät, wenn ihr beide Telefiles habt und im selben WLAN seid – viel schneller als über Telegram. Dafür kommt eine Nachricht mit einem Schlüssel in den Chat. In Telefiles ist sie unsichtbar, in der normalen Telegram-App sieht die andere Person sie einmal."),
            style = MaterialTheme.typography.bodyMedium) },
        confirmButton = { Button({ busy = true; scope.launch { Direct.setChatDirect(chat, true); Repo.chatsRev++; busy = false; ChatUi.askDirect = null } }, enabled = !busy) { Text(if (busy) tr("Schaltet ein …") else tr("Einschalten")) } },
        dismissButton = { TextButton({ ChatUi.askDirect = null }) { Text(tr("Abbrechen")) } })
}

/** Files dropped on a person: optionally a message, then "Senden". Folders cannot be sent as such: they go as a ZIP, packed in the background. */
@Composable
private fun SendDialog(d: DragDrop.Send) {
    var text by remember(d) { mutableStateOf("") }
    val chat = Repo.chats[d.chatId]
    val n = d.items.sumOf { it.messageIds.size }
    val what = listOfNotNull(
        if (n == 1) d.items.first().title else if (n > 1) tr("{0} Dateien", n) else null,
        if (d.folders.size == 1) tr("Ordner „{0}“", d.folders.first().title) else if (d.folders.size > 1) tr("{0} Ordner", d.folders.size) else null).joinToString(tr(" und "))
    GlassAlertDialog(onDismissRequest = { DragDrop.sendTo = null },
        icon = { if (chat != null) Avatar(chat, 52) },
        title = { Text(tr("An {0}", chat?.s("title") ?: tr("Chat")), textAlign = androidx.compose.ui.text.style.TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = {
            Column {
                Text(what, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (d.folders.isNotEmpty()) {
                    Spacer(Modifier.height(10.dp))
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.secondaryContainer).padding(10.dp), verticalAlignment = Alignment.Top) {
                        Icon(Icons.Filled.FolderZip, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSecondaryContainer)
                        Spacer(Modifier.width(10.dp))
                        Text(tr("Ordner lassen sich nicht direkt senden. {0} als ZIP-Datei verpackt und im Hintergrund gesendet – du kannst die App dabei weiter benutzen. Unterordner bleiben in der ZIP erhalten.", if (d.folders.size == 1) tr("Er wird") else tr("Sie werden")),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSecondaryContainer)
                    }
                }
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth(), placeholder = { Text(tr("Nachricht hinzufügen (optional)")) }, shape = RoundedCornerShape(16.dp), maxLines = 5)
            }
        },
        confirmButton = { Button({
            if (d.items.isNotEmpty()) Repo.sendToChat(d.items, d.chatId, text)
            d.folders.forEachIndexed { i, f -> Repo.sendFolderZip(f, d.chatId, if (d.items.isEmpty() && i == 0) text else "") }
            DragDrop.sendTo = null
        }) { Icon(if (d.folders.isNotEmpty()) Icons.Filled.FolderZip else Icons.AutoMirrored.Filled.Send, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text(if (d.folders.isNotEmpty()) tr("Als ZIP senden") else tr("Senden")) } },
        dismissButton = { TextButton({ DragDrop.sendTo = null }) { Text(tr("Abbrechen")) } })
}

/** Folders being packed and sent: one bar each, at the bottom of the screen (like the ZIP optimizer on the Mac). */
@Composable
private fun BoxScope.PackBars() {
    // what is already shown as a row in the open folder is not repeated down here
    val inView = if (Tabs.cur.mode == 0 && !Tabs.overlayOpen) Repo.selected?.id else null
    val src = LocalGlass.current
    Column(Modifier.align(Alignment.BottomStart).padding(start = 12.dp, end = 88.dp, bottom = 12.dp + LocalBottomPad.current), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        UploadsBar(Repo.uploads.filter { it.failure != null || it.chatId != inView }, src)
        BigFileDialog()
        Repo.packJobs.filter { it.folderId == null || it.folderId != inView }.forEach { pj ->
            Box(Modifier.glass(src, 20.dp)) {
                Row(Modifier.padding(start = 14.dp, end = 4.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.FolderZip, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(pj.title, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(pj.phase, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Spacer(Modifier.height(6.dp))
                        val fr by androidx.compose.animation.core.animateFloatAsState(pj.frac, label = "pack")
                        LinearProgressIndicator(progress = { fr }, Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(50)))
                    }
                    IconButton({ Repo.cancelPack(pj) }) { Icon(Icons.Filled.Close, tr("Abbrechen"), Modifier.size(18.dp)) }
                }
            }
        }
    }
}

// ================= data =================

/** A file of a chat: the Telegram message and a ready-made row item. */
class ChatFile(val msg: J, val item: Item, val caption: String)

object ChatData {
    suspend fun runCatchingAround(f: ChatFile): String = runCatching { ChatContext.around(f.item.chatId, f.msg.i("id")) }.getOrDefault("")
    private val userNames = HashMap<Long, String>()

    private fun fileKind(sym: String) = when (sym) { "photo" -> tr("Foto"); "video" -> "Video"; "audio" -> "Audio"; else -> tr("Datei") }

    fun toFile(chatId: Long, m: J): ChatFile {
        val p = parseContent(m.d("content") ?: J())
        val base = Repo.makeItem(chatId, listOf(m))
        val name = p.name ?: fileKind(p.symbol)
        val sub = listOfNotNull(if (p.size > 0) Repo.formatSize(p.size) else null, shortDay(m.i("date"))).joinToString(" · ")
        return ChatFile(m, base.copy(isPost = false, title = name, subtitle = sub), p.text)
    }

    fun shortDay(sec: Long): String = DateFormat.getDateInstance(DateFormat.MEDIUM, I18n.locale).format(Date(sec * 1000))
    fun timeOrDay(sec: Long): String {
        val now = System.currentTimeMillis()
        val ms = sec * 1000
        return if (now - ms < 20 * 3600_000L) DateFormat.getTimeInstance(DateFormat.SHORT, I18n.locale).format(Date(ms)) else DateFormat.getDateInstance(DateFormat.SHORT, I18n.locale).format(Date(ms))
    }

    private fun filtersFor(key: String) = when (key) {
        "all" -> listOf("Document", "PhotoAndVideo", "Audio")
        "photos" -> listOf("Photo", "Document")            // pictures/videos sent "as file" are documents in Telegram
        "videos" -> listOf("Video", "Animation", "Document")
        "docs" -> listOf("Document")
        "audio" -> listOf("Audio", "Document")
        else -> listOf("Url")
    }

    /** One page of files (newest first). Returns the messages and where the next page starts (0 = nothing more). */
    private val imageExt = setOf("jpg", "jpeg", "png", "gif", "webp", "heic", "heif", "bmp", "tif", "tiff", "svg", "dng", "cr2", "cr3", "nef", "arw", "raw", "psd")
    private val videoExt = setOf("mp4", "mov", "m4v", "mkv", "avi", "webm", "3gp", "mts", "m2ts", "mxf", "wmv", "flv", "braw", "r3d")
    private val audioExt = setOf("mp3", "wav", "m4a", "aac", "flac", "ogg", "oga", "opus", "aif", "aiff", "wma", "amr", "mid", "midi")
    /** What a message really is, by its type and (for files sent "as file") by file type: "media", "audio" or "docs". */
    fun kindOf(m: J): String {
        val c = m.d("content") ?: return "docs"
        when (c.type) {
            "messagePhoto" -> return "photos"
            "messageVideo", "messageAnimation", "messageVideoNote" -> return "videos"
            "messageAudio" -> return "audio"
            "messageVoiceNote" -> return "voice"          // voice messages are not files: never in this list
        }
        val d = c.d("document") ?: return "docs"
        val mime = d.s("mime_type") ?: ""
        val ext = (d.s("file_name") ?: "").substringAfterLast('.', "").lowercase()
        return when {
            mime.startsWith("image/") || ext in imageExt -> "photos"
            mime.startsWith("video/") || ext in videoExt -> "videos"
            mime.startsWith("audio/") || ext in audioExt -> "audio"
            else -> "docs"
        }
    }

    /** One page of files of the chosen kind; pages that the type filter emptied are skipped, so the list never stops too early. */
    /** Everything a file can be found by: its name, the title and artist of a song, the caption. */
    private fun searchText(m: J): String {
        val c = m.d("content") ?: return ""
        val parts = ArrayList<String>()
        for (k in listOf("document", "audio", "video", "animation")) c.d(k)?.let { d -> d.s("file_name")?.let(parts::add); d.s("title")?.let(parts::add); d.s("performer")?.let(parts::add) }
        c.d("caption")?.s("text")?.let(parts::add); c.d("text")?.s("text")?.let(parts::add)
        return java.text.Normalizer.normalize(parts.joinToString(" ").lowercase(), java.text.Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")
    }
    private fun matches(m: J, q: String): Boolean {
        val t = searchText(m)
        val tokens = java.text.Normalizer.normalize(q.lowercase(), java.text.Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "").split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }
        return tokens.isNotEmpty() && tokens.all { t.contains(it) }
    }

    suspend fun files(chatId: Long, key: String, query: String, from: Long): Pair<List<J>, Long> {
        val out = ArrayList<J>()
        var cur = from
        // searching: Telegram's own search misses file names (e.g. "eldorado" in "Eldorado6.mp3") – the files are read and compared here
        val q = query.trim()
        for (round in 0 until (if (q.isEmpty()) 8 else 60)) {
            val (page0, n) = filesPage(chatId, key, "", cur)
            val page = if (q.isEmpty()) page0 else page0.filter { matches(it, q) }
            out += if (key == "photos" || key == "videos" || key == "docs" || key == "audio") page.filter { kindOf(it) == key } else page.filter { kindOf(it) != "voice" }
            if (n == 0L || out.size >= 15) return out to n
            cur = n
        }
        return out to cur
    }

    private suspend fun filesPage(chatId: Long, key: String, query: String, from: Long): Pair<List<J>, Long> {
        val limit = 40
        val results = kotlinx.coroutines.coroutineScope { filtersFor(key).map { f -> async {
            TdClient.call(req("@type" to "searchChatMessages", "chat_id" to chatId, "query" to query, "from_message_id" to from, "offset" to 0, "limit" to limit,
                "filter" to req("@type" to "searchMessagesFilter$f"))).a("messages")
        } }.awaitAll() }
        val mins = results.mapNotNull { r -> if (r.size >= limit) r.last().i("id") else null }
        val cutoff = mins.maxOrNull() ?: 0L
        val merged = results.flatten().filter { it.i("id") >= cutoff }.sortedByDescending { it.i("id") }.distinctBy { it.i("id") }
        return merged to (if (mins.isEmpty()) 0L else cutoff)
    }

    /** Files with a name, over all chats (Telegram's own search). */
    suspend fun filesEverywhere(query: String): List<J> {
        val out = ArrayList<J>()
        for (f in listOf("Document", "PhotoAndVideo", "Audio")) {
            val r = TdClient.call(req("@type" to "searchMessages", "chat_list" to req("@type" to "chatListMain"), "query" to query, "offset" to "", "limit" to 15,
                "filter" to req("@type" to "searchMessagesFilter$f")))
            out += r.a("messages")
        }
        return out.sortedByDescending { it.i("date") }.distinctBy { "${it.i("chat_id")}-${it.i("id")}" }
    }

    suspend fun userName(id: Long): String {
        userNames[id]?.let { return it }
        val u = TdClient.call(req("@type" to "getUser", "user_id" to id))
        val n = listOfNotNull(u.s("first_name"), u.s("last_name")).joinToString(" ").trim().ifEmpty { tr("Unbekannt") }
        userNames[id] = n
        return n
    }

    fun preview(c: J?): String {
        if (c == null) return ""
        if (c.type == "messageText" && Direct.isServiceText(c.d("text")?.s("text"))) return tr("📎 Direktübertragung eingeschaltet")
        return when (c.type) {
            "messageText" -> c.d("text")?.s("text") ?: ""
            "messagePhoto" -> "📷 " + (c.d("caption")?.s("text")?.takeIf { it.isNotEmpty() } ?: tr("Foto"))
            "messageVideo" -> "🎞 " + (c.d("caption")?.s("text")?.takeIf { it.isNotEmpty() } ?: "Video")
            "messageDocument" -> "📄 " + (c.d("document")?.s("file_name") ?: tr("Datei"))
            "messageAudio" -> "🎵 " + (c.d("audio")?.s("title")?.takeIf { it.isNotEmpty() } ?: c.d("audio")?.s("file_name") ?: "Audio")
            "messageVoiceNote" -> tr("🎤 Sprachnachricht")
            "messageVideoNote" -> tr("⏺ Videonachricht")
            "messageSticker" -> (c.d("sticker")?.s("emoji") ?: "") + tr(" Sticker")
            "messageAnimation" -> "GIF"
            "messageLocation" -> tr("📍 Standort")
            "messageContact" -> tr("👤 Kontakt")
            "messagePoll" -> tr("📊 Umfrage")
            else -> c.type.removePrefix("message")
        }.replace('\n', ' ')
    }

    fun order(c: J, list: String): Long = c.a("positions").firstOrNull { it.d("list")?.type == list }?.i("order") ?: 0L
}

// ================= screens =================

@Composable
fun ChatsScreen() {
    val ctx = LocalContext.current
    val tab = Tabs.cur
    val scope = rememberCoroutineScope()
    var viewer by remember { mutableStateOf<Pair<List<Item>, Int>?>(null) }
    SideEffect { Tabs.overlayOpen = viewer != null }
    DisposableEffect(Unit) { onDispose { Tabs.overlayOpen = false } }
    BackHandler(enabled = tab.chat != 0L && viewer == null && !DragDrop.active) { tab.chat = 0L }
    BackHandler(enabled = DragDrop.active) { DragDrop.cancel() }
    val shift = rememberTabShift()

    fun openFile(f: ChatFile, all: List<ChatFile>) {
        val it = f.item
        if (Repo.playAudio(it, all.map { x -> x.item })) return
        if (Repo.playVideo(it)) return
        val fid = it.mainFileId
        if (fid != null && !needsViewer(it)) { scope.launch { Repo.path(fid)?.let { p -> openFile(ctx, p, it.mime) } }; return }
        val list = all.map { x -> x.item }.filter { x -> x.mainFileId != null && needsViewer(x) }
        val idx = list.indexOfFirst { x -> x.id == it.id }
        if (idx >= 0) viewer = list to idx
    }

    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceContainer).windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))) {
        Column(Modifier.fillMaxSize().tabLayer(shift)) {
            Box(Modifier.weight(1f)) { if (tab.chat == 0L) ChatList(::openFile) else ChatView(tab.chat, ::openFile) }
        }
        viewer?.let { (l, i) -> EnterFade { FileViewer(l, i) { viewer = null } } }
    }
}

private fun Modifier.graphicsLayerShift(x: Float): Modifier = this.graphicsLayer { translationX = x }

@Composable
fun Avatar(chat: J, size: Int = 46, shape: androidx.compose.ui.graphics.Shape = CircleShape, big: Boolean = false) {
    // big: the large profile picture (for a tile of ~100 dp the small one is blurry); the small one shows meanwhile
    val small = chat.d("photo")?.d("small")?.i("id")?.toInt()?.takeIf { it > 0 }
    val fid = (if (big) chat.d("photo")?.d("big")?.i("id")?.toInt()?.takeIf { it > 0 } else null) ?: small
    val bmp by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, fid, Repo.thumbRev) {
        if (fid != small && small != null) Repo.thumbPath(small)?.let { p -> value = Repo.decodeCapped(p)?.asImageBitmap() }
        if (fid != null) Repo.thumbPath(fid)?.let { p -> Repo.decodeCapped(p)?.asImageBitmap()?.let { value = it } }
    }
    val title = chat.s("title") ?: "?"
    Box(Modifier.size(size.dp).clip(shape).background(MaterialTheme.colorScheme.primaryContainer), contentAlignment = Alignment.Center) {
        val b = bmp
        if (b != null) Image(b, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else Text(title.trim().take(1).uppercase(), color = MaterialTheme.colorScheme.onPrimaryContainer, style = MaterialTheme.typography.titleMedium)
    }
}

@Composable
private fun SearchField(value: String, hint: String, onChange: (String) -> Unit, modifier: Modifier = Modifier) {
    Surface(modifier.fillMaxWidth(), shape = RoundedCornerShape(28.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Filled.Search, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(12.dp))
            Box(Modifier.weight(1f)) {
                if (value.isEmpty()) Text(hint, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyLarge)
                BasicTextField(value, onChange, singleLine = true, textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary), modifier = Modifier.fillMaxWidth())
            }
            if (value.isNotEmpty()) IconButton({ onChange("") }) { Icon(Icons.Filled.Close, tr("Löschen")) }
        }
    }
}

// ---- chat list

@Composable
private fun ChatList(onOpenFile: (ChatFile, List<ChatFile>) -> Unit) {
    val tab = Tabs.cur
    var q by remember { mutableStateOf("") }
    val rev = Repo.chatsRev
    val chats = remember(rev, q) {
        Repo.chats.values.filter { c ->
            val id = c.i("id")
            !Repo.isFolderChat(c) && id != Repo.myUserId && c.s("title") != Repo.SETTINGS_TITLE && (q.isBlank() || Repo.tokenMatch(c.s("title") ?: "", q))
        }.sortedWith(compareByDescending<J> { ChatData.order(it, "chatListMain") }.thenByDescending { ChatData.order(it, "chatListArchive") })
    }
    var found by remember { mutableStateOf<List<ChatFile>>(emptyList()) }
    LaunchedEffect(q) {
        found = emptyList()
        if (q.trim().length < 3) return@LaunchedEffect
        delay(450)
        found = ChatData.filesEverywhere(q.trim()).map { ChatData.toFile(it.i("chat_id"), it) }
    }
    var chatMenu by remember { mutableStateOf<Long?>(null) }
    val chatScope = rememberCoroutineScope()
    val chatListState = androidx.compose.foundation.lazy.rememberLazyListState()
    ReportFits(chatListState)
    LazyColumn(Modifier.fillMaxSize().fadeTop(), state = chatListState, contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 8.dp + LocalDockPad.current, bottom = 24.dp + LocalBottomPad.current)) {
        item { Text(tr("Chats"), style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) }
        item { SearchField(q, tr("Chats und Dateien suchen"), { q = it }, Modifier.padding(vertical = 8.dp)) }
        if (found.isNotEmpty()) {
            item { Text(tr("Dateien in allen Chats"), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(horizontal = 8.dp, vertical = 8.dp)) }
            itemsIndexed(found, key = { _, f -> "s${f.item.id}" }) { i, f ->
                FileRow(f, chatTitle = Repo.chats[f.item.chatId]?.s("title"), picked = null, onOpen = { onOpenFile(f, found) }, onLong = {}, onShow = { tab.chat = f.item.chatId; ChatNav.focus = f.msg.i("id"); ChatNav.messages = true }, onCopy = null)
            }
            item { Text(tr("Chats"), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(horizontal = 8.dp, vertical = 8.dp)) }
        }
        itemsIndexed(chats, key = { _, c -> c.i("id") }) { i, c ->
            Box {
            Row(Modifier.fillMaxWidth().chatDropTarget(c.i("id")).clip(RoundedCornerShape(16.dp))
                .then(if (DragDrop.hoverChat == c.i("id")) Modifier.background(MaterialTheme.colorScheme.primaryContainer).border(2.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(16.dp)) else Modifier)
                .combinedClickable(onClick = { ChatNav.reset(); tab.chat = c.i("id") }, onLongClick = { chatMenu = c.i("id") }).grain(0.40f, c.i("id").toInt()).padding(horizontal = 8.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Avatar(c)
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(c.s("title") ?: tr("Chat"), style = MaterialTheme.typography.titleMedium.copy(brush = inkBrushOf(MaterialTheme.colorScheme.onSurface)), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(ChatData.preview(c.d("last_message")?.d("content")), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if ((c.d("notification_settings")?.i("mute_for") ?: 0L) > 0) Icon(Icons.Filled.NotificationsOff, tr("Stumm"), Modifier.padding(start = 6.dp).size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                c.d("last_message")?.i("date")?.takeIf { it > 0 }?.let { Text(ChatData.timeOrDay(it), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 8.dp)) }
            }
            // long press: mute, pin to the top, archive
            GlassDropdownMenu(chatMenu == c.i("id"), { chatMenu = null }) {
                val cid = c.i("id")
                val muted = (c.d("notification_settings")?.i("mute_for") ?: 0L) > 0
                val pinned = c.a("positions").firstOrNull { it.d("list")?.type == "chatListMain" }?.b("is_pinned") == true
                DropdownMenuItem(text = { Text(if (muted) tr("Laut stellen") else tr("Stumm schalten")) }, leadingIcon = { Icon(if (muted) Icons.Filled.Notifications else Icons.Filled.NotificationsOff, null) }, onClick = {
                    chatMenu = null
                    chatScope.launch {
                        val ns = c.d("notification_settings") ?: J()
                        TdClient.call(req("@type" to "setChatNotificationSettings", "chat_id" to cid, "notification_settings" to req(
                            "@type" to "chatNotificationSettings", "use_default_mute_for" to false, "mute_for" to (if (muted) 0 else 2147483647),
                            "use_default_sound" to true, "use_default_show_preview" to true, "use_default_mute_stories" to true, "use_default_story_sound" to true,
                            "use_default_show_story_poster" to true, "use_default_disable_pinned_message_notifications" to true, "use_default_disable_mention_notifications" to true)))
                        Repo.chatsRev++
                    } })
                DropdownMenuItem(text = { Text(if (pinned) tr("Nicht mehr anpinnen") else tr("Oben anpinnen")) }, leadingIcon = { Icon(Icons.Filled.PushPin, null) }, onClick = {
                    chatMenu = null
                    chatScope.launch { TdClient.call(req("@type" to "toggleChatIsPinned", "chat_list" to req("@type" to "chatListMain"), "chat_id" to cid, "is_pinned" to !pinned)); Repo.chatsRev++ } })
                if (Direct.canChatDirect(c)) {
                    val on = Direct.chatDirectOn(cid)
                    DropdownMenuItem(text = { Text(if (on) tr("Direkt senden ausschalten") else tr("Direkt senden einschalten …")) }, leadingIcon = { Icon(Icons.AutoMirrored.Filled.Send, null) }, onClick = {
                        chatMenu = null
                        if (on) chatScope.launch { Direct.setChatDirect(cid, false); Repo.chatsRev++ } else ChatUi.askDirect = cid
                    })
                }
                DropdownMenuItem(text = { Text(tr("Archivieren")) }, leadingIcon = { Icon(Icons.Filled.Archive, null) }, onClick = {
                    chatMenu = null
                    chatScope.launch { TdClient.call(req("@type" to "addChatToList", "chat_id" to cid, "chat_list" to req("@type" to "chatListArchive"))); Repo.chatsRev++ } })
            }
            }
        }
        if (chats.isEmpty() && found.isEmpty()) item { Text(tr("Keine Chats"), Modifier.padding(24.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
}

/** What to show when a chat opens from a search hit. */
object ChatNav {
    var focus: Long? = null
    var messages by mutableStateOf(false)
    fun reset() { focus = null; messages = false }
}

/** What a chat view remembers while you look at its messages and come back. */
object ChatUi {
    /** A chat for which "Direkt senden" is about to be switched on (the question is open). */
    var askDirect by mutableStateOf<Long?>(null)
    /** The message the next one answers (set from the long-press menu), and a hashtag that was tapped (starts a search in the chat). */
    var replyTo by mutableStateOf<J?>(null)
    /** One of your own messages that is being changed (its text is in the input line). */
    var editing by mutableStateOf<J?>(null)
    var hashtag by mutableStateOf<String?>(null)
    /** Chats to forward a message to: set by the long-press menu, answered by a dialog in the chat view. */
    var forwarding by mutableStateOf<J?>(null)
    /** Several messages to forward at once (from the selection); null: just the one in [forwarding]. */
    var forwardIds by mutableStateOf<List<Long>?>(null)
    /** The chosen messages (select mode): [selChat] is the chat they belong to. */
    val sel = androidx.compose.runtime.mutableStateListOf<Long>()
    var selChat by mutableStateOf(0L)
    val filter = mutableMapOf<Long, String>()
    class Cache(val files: List<ChatFile>, val next: Long, val at: Long)
    val cache = HashMap<String, Cache>()
    private val replies = HashMap<Long, Pair<String, String>>()
    fun replyCached(msg: Long) = replies[msg]
    /** Who and what a message answers: ("Du" or the name, first line of the quoted message). */
    suspend fun reply(chatId: Long, m: J, rep: J): Pair<String, String> {
        replies[m.i("id")]?.let { return it }
        val q = TdClient.call(req("@type" to "getRepliedMessage", "chat_id" to chatId, "message_id" to m.i("id")))
        val who = if (q.type != "message") "" else if (q.b("is_outgoing")) "Du" else q.d("sender_id")?.let { s ->
            when (s.type) { "messageSenderUser" -> ChatData.userName(s.i("user_id")); "messageSenderChat" -> Repo.chats[s.i("chat_id")]?.s("title") ?: ""; else -> "" } } ?: ""
        val quote = rep.d("quote")?.d("text")?.s("text")?.takeIf { it.isNotBlank() }
        val txt = quote ?: if (q.type == "message") ChatData.preview(q.d("content")) else tr("Nachricht nicht verfügbar")
        val out = who.ifEmpty { tr("Antwort") } to txt.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()
        if (q.type == "message") replies[m.i("id")] = out
        return out
    }
    private val around = HashMap<Long, List<J>>()
    fun aroundCached(msg: Long): List<J>? = around[msg]
    /** The two messages before and after a file message (oldest first), remembered. */
    suspend fun around(chatId: Long, m: J): List<J> {
        val mid = m.i("id")
        around[mid]?.let { return it }
        suspend fun load() = TdClient.call(req("@type" to "getChatHistory", "chat_id" to chatId, "from_message_id" to mid, "offset" to -3, "limit" to 6, "only_local" to Repo.offlineNow)).a("messages")
        var all = load()
        if (all.size < 4) all = (all + load()).distinctBy { it.i("id") }
        val sorted = all.sortedBy { it.i("id") }
        val out = sorted.filter { it.i("id") < mid }.takeLast(2) + listOf(m) + sorted.filter { it.i("id") > mid }.take(2)
        around[mid] = out
        return out
    }
}

/** The line of text shown under a file name: the file's own message, or what the same person wrote just before / after it. */
object ChatContext {
    private val cache = HashMap<Long, String>()
    private fun textOf(m: J): String? {
        val c = m.d("content") ?: return null
        val t = c.d("text")?.s("text") ?: c.d("caption")?.s("text") ?: return null
        return t.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }
    }
    suspend fun around(chatId: Long, msgId: Long): String {
        cache[msgId]?.let { return it }
        val r = TdClient.call(req("@type" to "getChatHistory", "chat_id" to chatId, "from_message_id" to msgId, "offset" to -4, "limit" to 9, "only_local" to Repo.offlineNow))
        val msgs = r.a("messages").sortedBy { it.i("id") }
        val me = msgs.firstOrNull { it.i("id") == msgId }
        var out = ""
        if (me != null) {
            // only the same person's messages right next to the file count: walk back, then forward, and stop at anyone else's message
            val key = senderKey(me)
            val i = msgs.indexOf(me)
            fun walk(range: IntProgression): String? {
                for (k in range) { val x = msgs[k]; if (senderKey(x) != key) return null; textOf(x)?.let { return it } }
                return null
            }
            out = walk(i - 1 downTo 0) ?: walk(i + 1 until msgs.size) ?: ""
        }
        if (r.type != "error") cache[msgId] = out
        return out
    }
}

// ---- one chat

@Composable
private fun ChatView(chatId: Long, onOpenFile: (ChatFile, List<ChatFile>) -> Unit) {
    val tab = Tabs.cur
    val chat = Repo.chats[chatId] ?: return
    var showMessages by remember(chatId) { mutableStateOf(ChatNav.messages) }
    var focus by remember(chatId) { mutableStateOf(ChatNav.focus) }
    var searching by remember(chatId) { mutableStateOf(false) }
    var query by remember(chatId) { mutableStateOf("") }
    var fkey by remember(chatId) { mutableStateOf(ChatUi.filter[chatId]?.takeIf { k -> filterChips.any { it.first == k } } ?: "all") }
    // the header floats over the chat as glass: messages and files run on underneath it
    val src = rememberGlassSource()
    val dockPad = LocalDockPad.current
    var headH by remember(chatId) { mutableStateOf(0) }
    val headPad = dockPad + with(LocalDensity.current) { headH.toDp() } + 6.dp
    Box(Modifier.fillMaxSize()) {
        androidx.compose.runtime.CompositionLocalProvider(LocalHeadPad provides headPad) {
            Box(Modifier.fillMaxSize().glassSource(src)) {
                if (showMessages) {
                    if (searching && query.isNotBlank()) MessageSearch(chatId, query.trim()) { id -> focus = id; query = ""; searching = false }
                    else MessagesPane(chatId, focus, onOpenFile, onJump = { focus = it })
                } else FilesPane(chatId, query, fkey, onOpenFile, onShow = { f -> focus = f.msg.i("id"); showMessages = true })
            }
        }
        // the hashtag of a message was tapped: search for it in this chat
        LaunchedEffect(ChatUi.hashtag) { ChatUi.hashtag?.let { showMessages = true; searching = true; query = it; ChatUi.hashtag = null } }
        val selecting = ChatUi.sel.isNotEmpty() && ChatUi.selChat == chatId
        if (showMessages && !searching) Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().imePadding().padding(bottom = LocalBottomPad.current)) { if (selecting) SelectionBar(chatId) else MessageInput(chatId) }
        ChatUi.forwarding?.let { fm -> ForwardDialog(chatId, fm) { ChatUi.forwarding = null; ChatUi.forwardIds = null; ChatUi.sel.clear() } }
        // slides away while you scroll down (like the title bar in Dateien), comes back when you scroll up; the list itself never jumps
        val hideHead = Tabs.railHidden && !searching
        val headShift by androidx.compose.animation.core.animateFloatAsState(if (hideHead) -(headH + with(LocalDensity.current) { (dockPad + 8.dp).toPx() }) else 0f,
            androidx.compose.animation.core.spring(stiffness = androidx.compose.animation.core.Spring.StiffnessMediumLow), label = "chathead")
        Column(Modifier.align(Alignment.TopCenter).padding(top = dockPad).padding(horizontal = 10.dp).fillMaxWidth().onGloballyPositioned { headH = it.size.height }
            .graphicsLayer { translationY = headShift; alpha = (1f + headShift / (headH.coerceAtLeast(1) * 1.2f)).coerceIn(0f, 1f) }.glass(src, 26.dp).padding(bottom = 6.dp)) {
            // who the chat is with, and the way back to the chat list
            Row(Modifier.fillMaxWidth().padding(start = 2.dp, end = 10.dp, top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton({ tab.chat = 0L }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, tr("Zurück")) }
                Avatar(chat, 30)
                Spacer(Modifier.width(10.dp))
                Text(chat.s("title") ?: tr("Chat"), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Row(Modifier.fillMaxWidth().padding(start = 10.dp, end = 2.dp, top = 2.dp, bottom = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                GlassSegmented(listOf(tr("Dateien"), tr("Nachrichten")), if (showMessages) 1 else 0, Modifier.weight(1f), onGlass = true) { i ->
                    if (i == 0) showMessages = false else { showMessages = true; focus = null }
                }
                IconButton({ searching = !searching; if (!searching) query = "" }) { Icon(if (searching) Icons.Filled.Close else Icons.Filled.Search, if (searching) tr("Suche beenden") else tr("In diesem Chat suchen")) }
            }
            if (searching) Column(Modifier.padding(horizontal = 10.dp, vertical = 4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 8.dp)) {
                    Icon(Icons.Filled.Forum, null, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(6.dp))
                    Text(tr("Sucht nur in „{0}“", chat.s("title") ?: tr("Chat")), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                SearchField(query, if (showMessages) tr("Nachrichten in diesem Chat suchen") else tr("Dateien in diesem Chat suchen"), { query = it }, Modifier.padding(top = 4.dp))
            }
            // the filters belong to the files: they live in the glass header, so they stay in reach while the list scrolls
            if (!showMessages) Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 10.dp).padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                filterChips.forEach { (k, label) -> GlassChip(label, fkey == k) { fkey = k; ChatUi.filter[chatId] = k } }
            }
        }
    }
}

/** Pick a chat to forward a message to. */
@Composable
private fun ForwardDialog(fromChat: Long, m: J, close: () -> Unit) {
    val fwdIds = remember { ChatUi.forwardIds ?: listOf(m.i("id")) }
    val scope = rememberCoroutineScope()
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val chats = remember { Repo.chats.values.filter { !Repo.isFolderChat(it) && it.s("title") != Repo.SETTINGS_TITLE }.sortedByDescending { ChatData.order(it, "chatListMain") } }
    GlassAlertDialog(onDismissRequest = close, confirmButton = {}, dismissButton = { TextButton(close) { Text(tr("Abbrechen")) } }, title = { Text(tr("Weiterleiten an …")) }, text = {
        LazyColumn(Modifier.heightIn(max = 420.dp)) {
            items(chats.size) { i ->
                val c = chats[i]
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable {
                    close()
                    scope.launch {
                        val r = TdClient.call(req("@type" to "forwardMessages", "chat_id" to c.i("id"), "from_chat_id" to fromChat, "message_ids" to fwdIds, "send_copy" to false, "remove_caption" to false))
                        android.widget.Toast.makeText(ctx, if (r.type == "error") tr("Weiterleiten nicht möglich") else tr("Weitergeleitet an {0}", c.s("title") ?: tr("Chat")), android.widget.Toast.LENGTH_SHORT).show()
                    }
                }.padding(vertical = 8.dp, horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Avatar(c, 36); Spacer(Modifier.width(12.dp)); Text(c.s("title") ?: tr("Chat"), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    })
}

/** The bar in select mode: how many are chosen, forward, delete, cancel. */
@Composable
private fun SelectionBar(chatId: Long) {
    val cs = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    var ask by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp).clip(RoundedCornerShape(22.dp)).background(if (androidx.compose.foundation.isSystemInDarkTheme()) Color(0xFF182533) else Color.White).padding(horizontal = 6.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton({ ChatUi.sel.clear() }) { Icon(Icons.Filled.Close, tr("Abbrechen")) }
        Text(tr("{0} ausgewählt", ChatUi.sel.size), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
        IconButton({ ChatUi.forwardIds = ChatUi.sel.toList().sorted(); ChatUi.forwarding = J().put("id", ChatUi.sel.first()) }) { Icon(Icons.AutoMirrored.Filled.Send, tr("Weiterleiten"), tint = cs.primary) }
        IconButton({ ask = true }) { Icon(Icons.Filled.Delete, tr("Löschen"), tint = cs.error) }
    }
    if (ask) GlassAlertDialog(onDismissRequest = { ask = false }, title = { Text(tr("{0} Nachrichten löschen?", ChatUi.sel.size)) }, text = { Text(tr("Sie werden für alle im Chat gelöscht, wo es erlaubt ist, sonst nur bei dir.")) },
        confirmButton = { TextButton({ ask = false; val ids = ChatUi.sel.toList(); ChatUi.sel.clear()
            scope.launch { ids.chunked(100).forEach { part -> val r = TdClient.call(req("@type" to "deleteMessages", "chat_id" to chatId, "message_ids" to part, "revoke" to true)); if (r.type == "error") TdClient.call(req("@type" to "deleteMessages", "chat_id" to chatId, "message_ids" to part, "revoke" to false)) } } }) { Text(tr("Löschen"), color = cs.error) } },
        dismissButton = { TextButton({ ask = false }) { Text(tr("Abbrechen")) } })
}

/** The line at the bottom of a chat: text, answer to a message, draft (kept per chat), send now or later (hold the arrow), voice message (the microphone). */
@Composable
private fun MessageInput(chatId: Long) {
    val cs = MaterialTheme.colorScheme
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    var text by remember(chatId) { mutableStateOf(Repo.chats[chatId]?.d("draft_message")?.d("input_message_text")?.d("text")?.s("text") ?: "") }
    var later by remember { mutableStateOf(false) }
    var scheduled by remember(chatId) { mutableStateOf<List<J>>(emptyList()) }
    var showScheduled by remember { mutableStateOf(false) }
    suspend fun loadScheduled() { val r = TdClient.call(req("@type" to "getChatScheduledMessages", "chat_id" to chatId)); scheduled = if (r.type == "messages") r.a("messages") else emptyList() }
    LaunchedEffect(chatId) { loadScheduled() }
    var recording by remember { mutableStateOf<android.media.MediaRecorder?>(null) }
    var recFile by remember { mutableStateOf<java.io.File?>(null) }
    var recStart by remember { mutableStateOf(0L) }
    val reply = ChatUi.replyTo?.takeIf { it.i("chat_id") == chatId }
    val editing = ChatUi.editing?.takeIf { it.i("chat_id") == chatId }
    LaunchedEffect(editing?.i("id")) { editing?.let { e -> val c = e.d("content"); text = (c?.d("text") ?: c?.d("caption"))?.s("text") ?: "" } }
    fun say(t: String) = android.widget.Toast.makeText(ctx, t, android.widget.Toast.LENGTH_SHORT).show()
    // the draft is stored in Telegram (a moment after typing stops), so it is there on the other devices too
    LaunchedEffect(chatId, text) {
        delay(800)
        TdClient.call(req("@type" to "setChatDraftMessage", "chat_id" to chatId, "draft_message" to if (text.isBlank()) null else req(
            "@type" to "draftMessage", "input_message_text" to req("@type" to "inputMessageText", "text" to req("@type" to "formattedText", "text" to text)))))
    }
    fun replyField(): Any? = reply?.let { req("@type" to "inputMessageReplyToMessage", "message_id" to it.i("id")) }
    fun send(at: Long? = null) {
        val t = text.trim(); if (t.isEmpty()) return
        if (editing != null) {
            val e = editing; text = ""; ChatUi.editing = null
            scope.launch {
                val txt = req("@type" to "formattedText", "text" to t)
                val r = if (e.d("content")?.type == "messageText") TdClient.call(req("@type" to "editMessageText", "chat_id" to chatId, "message_id" to e.i("id"), "input_message_content" to req("@type" to "inputMessageText", "text" to txt)))
                        else TdClient.call(req("@type" to "editMessageCaption", "chat_id" to chatId, "message_id" to e.i("id"), "caption" to txt))
                if (r.type == "error") { say(tr("Ändern nicht möglich: {0}", r.s("message"))); text = t }
            }
            return
        }
        val r0 = replyField()
        text = ""; ChatUi.replyTo = null
        scope.launch {
            val q = req("@type" to "sendMessage", "chat_id" to chatId, "input_message_content" to req("@type" to "inputMessageText", "text" to req("@type" to "formattedText", "text" to t)))
            if (r0 != null) q.put("reply_to", r0)
            if (at != null) q.put("options", req("@type" to "messageSendOptions", "scheduling_state" to req("@type" to "messageSchedulingStateSendAtDate", "send_date" to at)))
            val r = TdClient.call(q)
            if (r.type == "error") { say(tr("Senden nicht möglich: {0}", r.s("message"))); text = t }
            else if (at != null) { say(tr("Geplant für ") + java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT, I18n.locale).format(java.util.Date(at * 1000))); loadScheduled() }
        }
    }
    fun startRec() {
        if (android.os.Build.VERSION.SDK_INT < 29) { say(tr("Sprachnachrichten brauchen Android 10 oder neuer")); return }
        val f = java.io.File(ctx.cacheDir, "voice-${System.currentTimeMillis()}.ogg")
        runCatching {
            val rec = android.media.MediaRecorder(ctx)
            rec.setAudioSource(android.media.MediaRecorder.AudioSource.MIC); rec.setOutputFormat(android.media.MediaRecorder.OutputFormat.OGG)
            rec.setAudioEncoder(android.media.MediaRecorder.AudioEncoder.OPUS); rec.setAudioSamplingRate(48000); rec.setAudioEncodingBitRate(32000)
            rec.setOutputFile(f.path); rec.prepare(); rec.start()
            recording = rec; recFile = f; recStart = System.currentTimeMillis()
        }.onFailure { say(tr("Aufnahme nicht möglich")) }
    }
    fun stopRec(sendIt: Boolean) {
        val rec = recording ?: return; val f = recFile
        recording = null
        runCatching { rec.stop() }; rec.release()
        val secs = ((System.currentTimeMillis() - recStart) / 1000).toInt()
        if (!sendIt || f == null || secs < 1) { f?.delete(); return }
        val r0 = replyField(); ChatUi.replyTo = null
        scope.launch {
            val q = req("@type" to "sendMessage", "chat_id" to chatId, "input_message_content" to req("@type" to "inputMessageVoiceNote",
                "voice_note" to req("@type" to "inputFileLocal", "path" to f.path), "duration" to secs))
            if (r0 != null) q.put("reply_to", r0)
            val r = TdClient.call(q)
            if (r.type == "error") say(tr("Senden nicht möglich: {0}", r.s("message")))
        }
    }
    val permit = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { ok -> if (ok) startRec() else say(tr("Ohne Mikrofon-Erlaubnis keine Sprachnachricht")) }
    // attach: photos / videos from the gallery, any file, and a video message (recorded with the camera)
    var attachMenu by remember { mutableStateOf(false) }
    fun sendUris(uris: List<android.net.Uri>) { if (uris.isEmpty()) return
        val r0 = replyField(); ChatUi.replyTo = null
        scope.launch { for (u in uris) {
            val name = ctx.contentResolver.query(u, null, null, null, null)?.use { c -> val i = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME); if (i >= 0 && c.moveToFirst()) c.getString(i) else null } ?: tr("Datei")
            Repo.syncSend(u, name, chatId)
        }; if (r0 != null) { /* replies to files are not supported by the upload queue */ } }
        say(if (uris.size == 1) tr("Wird gesendet …") else tr("{0} Dateien werden gesendet …", uris.size)) }
    val pickMedia = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.PickMultipleVisualMedia(20)) { sendUris(it) }
    val pickFile = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.GetMultipleContents()) { sendUris(it) }
    val camVideo = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()) { res ->
        val u = res.data?.data ?: return@rememberLauncherForActivityResult
        val r0 = replyField(); ChatUi.replyTo = null
        scope.launch {
            val f = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { java.io.File(ctx.cacheDir, "vnote-${System.currentTimeMillis()}.mp4").also { f -> ctx.contentResolver.openInputStream(u)?.use { i -> f.outputStream().use { o -> i.copyTo(o) } } } }
            val mr = android.media.MediaMetadataRetriever()
            val (len, dur) = runCatching { mr.setDataSource(f.path)
                val w = mr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toInt() ?: 384; val h = mr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toInt() ?: 384
                minOf(w, h).coerceAtMost(640) to ((mr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLong() ?: 1000L) / 1000).toInt().coerceAtLeast(1) }.getOrDefault(384 to 1)
            runCatching { mr.release() }
            val q = req("@type" to "sendMessage", "chat_id" to chatId, "input_message_content" to req("@type" to "inputMessageVideoNote",
                "video_note" to req("@type" to "inputFileLocal", "path" to f.path), "duration" to dur, "length" to len))
            if (r0 != null) q.put("reply_to", r0)
            val r = TdClient.call(q)
            if (r.type == "error") say(tr("Senden nicht möglich: {0}", r.s("message")))
        }
    }
    var stickerPicker by remember { mutableStateOf(false) }
    var linkFile by remember { mutableStateOf(false) }
    fun sendContent(content: J) { val r0 = replyField(); ChatUi.replyTo = null
        scope.launch { val q = req("@type" to "sendMessage", "chat_id" to chatId, "input_message_content" to content); if (r0 != null) q.put("reply_to", r0)
            val r = TdClient.call(q); if (r.type == "error") say(tr("Senden nicht möglich: {0}", r.s("message"))) } }
    fun sendLocation() {
        val lm = ctx.getSystemService(android.content.Context.LOCATION_SERVICE) as android.location.LocationManager
        val loc = runCatching { lm.getProviders(true).mapNotNull { lm.getLastKnownLocation(it) }.maxByOrNull { it.time } }.getOrNull()
        if (loc == null) say(tr("Kein Standort verfügbar – schalte den Standort ein und öffne kurz eine Karten-App"))
        else sendContent(req("@type" to "inputMessageLocation", "location" to req("@type" to "location", "latitude" to loc.latitude, "longitude" to loc.longitude, "horizontal_accuracy" to loc.accuracy.toDouble()),
            "live_period" to 0, "heading" to 0, "proximity_alert_radius" to 0))
    }
    fun sendLive() {
        val lm = ctx.getSystemService(android.content.Context.LOCATION_SERVICE) as android.location.LocationManager
        val loc = runCatching { lm.getProviders(true).mapNotNull { lm.getLastKnownLocation(it) }.maxByOrNull { it.time } }.getOrNull()
        if (loc == null) { say(tr("Kein Standort verfügbar – schalte den Standort ein")); return }
        val r0 = replyField(); ChatUi.replyTo = null
        scope.launch {
            val q = req("@type" to "sendMessage", "chat_id" to chatId, "input_message_content" to req("@type" to "inputMessageLocation",
                "location" to req("@type" to "location", "latitude" to loc.latitude, "longitude" to loc.longitude, "horizontal_accuracy" to loc.accuracy.toDouble()),
                "live_period" to 3600, "heading" to 0, "proximity_alert_radius" to 0))
            if (r0 != null) q.put("reply_to", r0)
            val r = TdClient.call(q)
            if (r.type == "error") { say(tr("Senden nicht möglich: {0}", r.s("message"))); return@launch }
            delay(2500)     // wait until Telegram has given the message its real number
            val h = TdClient.call(req("@type" to "getChatHistory", "chat_id" to chatId, "from_message_id" to 0, "offset" to 0, "limit" to 8, "only_local" to false))
            val mine = h.a("messages").firstOrNull { it.b("is_outgoing") && it.d("content")?.type == "messageLocation" && (it.d("content")?.i("live_period") ?: 0L) > 0L }
            if (mine != null) { LiveLocation.start(ctx, chatId, mine.i("id"), 3600); say(tr("Live-Standort für 1 Stunde (nur solange die App offen ist)")) }
        }
    }
    val livePermit = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { ok -> if (ok) sendLive() else say(tr("Ohne Standort-Erlaubnis kein Live-Standort")) }
    val locPermit = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { ok -> if (ok) sendLocation() else say(tr("Ohne Standort-Erlaubnis kein Standort")) }
    val pickContact = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.PickContact()) { u ->
        if (u != null) {
            val name = ctx.contentResolver.query(u, arrayOf(android.provider.ContactsContract.Contacts.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null } ?: tr("Kontakt")
            val phone = ctx.contentResolver.query(android.net.Uri.withAppendedPath(u, "data"), arrayOf(android.provider.ContactsContract.CommonDataKinds.Phone.NUMBER),
                android.provider.ContactsContract.Data.MIMETYPE + "=?", arrayOf(android.provider.ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE), null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
            if (phone == null) say(tr("Dieser Kontakt hat keine Telefonnummer"))
            else sendContent(req("@type" to "inputMessageContact", "contact" to req("@type" to "contact", "phone_number" to phone, "first_name" to name, "last_name" to "", "vcard" to "", "user_id" to 0)))
        }
    }
    if (stickerPicker) StickerGifPicker(chatId, replyField()) { stickerPicker = false; ChatUi.replyTo = null }
    if (linkFile) LinkFileDialog(chatId) { linkFile = false }
    // ticking clock while recording
    var tick by remember { mutableStateOf(0) }
    LaunchedEffect(recording) { while (recording != null) { delay(500); tick++ } }
    Column(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp).clip(RoundedCornerShape(22.dp)).background(if (androidx.compose.foundation.isSystemInDarkTheme()) Color(0xFF182533) else Color.White).padding(horizontal = 6.dp, vertical = 4.dp)) {
        if (scheduled.isNotEmpty()) Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable { showScheduled = true }.padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Filled.Schedule, null, Modifier.size(16.dp), tint = cs.primary); Spacer(Modifier.width(8.dp))
            Text("${scheduled.size} geplante ${if (scheduled.size == 1) tr("Nachricht") else tr("Nachrichten")}", style = MaterialTheme.typography.labelMedium, color = cs.primary)
        }
        if (showScheduled) GlassAlertDialog(onDismissRequest = { showScheduled = false }, title = { Text(tr("Geplante Nachrichten")) },
            confirmButton = { TextButton({ showScheduled = false }) { Text(tr("Fertig")) } },
            text = { LazyColumn(Modifier.heightIn(max = 380.dp)) { items(scheduled.size) { i ->
                val sm = scheduled[i]; val c = sm.d("content")
                val t = (c?.d("text") ?: c?.d("caption"))?.s("text")?.takeIf { it.isNotBlank() } ?: ChatData.preview(c)
                val whenSec = sm.d("scheduling_state")?.i("send_date") ?: 0L
                Column(Modifier.padding(vertical = 6.dp)) {
                    Text(t, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    if (whenSec > 0) Text(java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT, I18n.locale).format(java.util.Date(whenSec * 1000)), style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
                    Row {
                        TextButton({ scope.launch { TdClient.call(req("@type" to "editMessageSchedulingState", "chat_id" to chatId, "message_id" to sm.i("id"))); loadScheduled() } }) { Text(tr("Jetzt senden")) }
                        TextButton({ scope.launch { TdClient.call(req("@type" to "deleteMessages", "chat_id" to chatId, "message_ids" to listOf(sm.i("id")), "revoke" to true)); loadScheduled() } }) { Text(tr("Löschen"), color = cs.error) }
                    }
                }
            } } })
        if (editing != null) Row(Modifier.fillMaxWidth().padding(start = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Filled.Edit, null, Modifier.size(16.dp), tint = cs.primary); Spacer(Modifier.width(8.dp))
            Text(tr("Nachricht ändern"), Modifier.weight(1f), style = MaterialTheme.typography.labelMedium, color = cs.primary)
            IconButton({ ChatUi.editing = null; text = "" }) { Icon(Icons.Filled.Close, tr("Abbrechen")) }
        }
        if (reply != null) Row(Modifier.fillMaxWidth().padding(start = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.width(3.dp).height(30.dp).background(cs.primary))
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f)) {
                Text(tr("Antwort"), style = MaterialTheme.typography.labelMedium, color = cs.primary)
                Text(ChatData.preview(reply.d("content")), style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis, color = cs.onSurfaceVariant)
            }
            IconButton({ ChatUi.replyTo = null }) { Icon(Icons.Filled.Close, tr("Antwort verwerfen")) }
        }
        Row(verticalAlignment = Alignment.Bottom) {
            if (recording != null) {
                Icon(Icons.Filled.FiberManualRecord, null, tint = cs.error, modifier = Modifier.padding(start = 12.dp, bottom = 14.dp).size(14.dp))
                Text("%d:%02d".format(((System.currentTimeMillis() - recStart) / 1000) / 60, ((System.currentTimeMillis() - recStart) / 1000) % 60).also { tick }, Modifier.weight(1f).padding(start = 8.dp, bottom = 12.dp), color = cs.onSurface)
                IconButton({ stopRec(false) }) { Icon(Icons.Filled.Delete, tr("Verwerfen")) }
                IconButton({ stopRec(true) }) { Icon(Icons.AutoMirrored.Filled.Send, tr("Senden"), tint = cs.primary) }
            } else {
                Box {
                    IconButton({ attachMenu = true }) { Icon(Icons.Filled.AttachFile, tr("Anhängen")) }
                    GlassDropdownMenu(attachMenu, { attachMenu = false }) {
                        DropdownMenuItem(text = { Text(tr("Foto oder Video")) }, leadingIcon = { Icon(Icons.Filled.Image, null) }, onClick = { attachMenu = false
                            pickMedia.launch(androidx.activity.result.PickVisualMediaRequest(androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia.ImageAndVideo)) })
                        DropdownMenuItem(text = { Text(tr("Datei")) }, leadingIcon = { Icon(Icons.Filled.InsertDriveFile, null) }, onClick = { attachMenu = false; pickFile.launch("*/*") })
                        DropdownMenuItem(text = { Text(tr("Aus Telefiles")) }, leadingIcon = { Icon(Icons.Filled.Folder, null) }, onClick = { attachMenu = false; linkFile = true })
                        DropdownMenuItem(text = { Text(tr("Standort")) }, leadingIcon = { Icon(Icons.Filled.LocationOn, null) }, onClick = { attachMenu = false
                            if (androidx.core.content.ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.ACCESS_FINE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED) sendLocation() else locPermit.launch(android.Manifest.permission.ACCESS_FINE_LOCATION) })
                        if (LiveLocation.active == chatId) DropdownMenuItem(text = { Text(tr("Live-Standort beenden")) }, leadingIcon = { Icon(Icons.Filled.LocationOff, null) }, onClick = { attachMenu = false; LiveLocation.stop() })
                        else DropdownMenuItem(text = { Text(tr("Live-Standort (1 Std.)")) }, leadingIcon = { Icon(Icons.Filled.MyLocation, null) }, onClick = { attachMenu = false
                            if (androidx.core.content.ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.ACCESS_FINE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED) sendLive() else livePermit.launch(android.Manifest.permission.ACCESS_FINE_LOCATION) })
                        DropdownMenuItem(text = { Text(tr("Kontakt")) }, leadingIcon = { Icon(Icons.Filled.Person, null) }, onClick = { attachMenu = false; pickContact.launch(null) })
                        DropdownMenuItem(text = { Text(tr("Videonachricht aufnehmen")) }, leadingIcon = { Icon(Icons.Filled.Videocam, null) }, onClick = { attachMenu = false
                            camVideo.launch(android.content.Intent(android.provider.MediaStore.ACTION_VIDEO_CAPTURE).putExtra(android.provider.MediaStore.EXTRA_DURATION_LIMIT, 60).putExtra(android.provider.MediaStore.EXTRA_VIDEO_QUALITY, 1)) })
                    }
                }
                IconButton({ stickerPicker = true }) { Icon(Icons.Filled.EmojiEmotions, tr("Sticker und GIFs")) }
                OutlinedTextField(text, { text = it }, Modifier.weight(1f), placeholder = { Text(tr("Nachricht")) }, maxLines = 5,
                    colors = androidx.compose.material3.OutlinedTextFieldDefaults.colors(focusedBorderColor = Color.Transparent, unfocusedBorderColor = Color.Transparent))
                if (text.isBlank()) IconButton({
                    if (androidx.core.content.ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED) startRec() else permit.launch(android.Manifest.permission.RECORD_AUDIO)
                }) { Icon(Icons.Filled.Mic, tr("Sprachnachricht aufnehmen")) }
                else Box {
                    Box(Modifier.size(48.dp).clip(androidx.compose.foundation.shape.CircleShape).combinedClickable(onClick = { send() }, onLongClick = { later = true }), contentAlignment = Alignment.Center) {
                        Icon(Icons.AutoMirrored.Filled.Send, tr("Senden (halten: später senden)"), tint = cs.primary)
                    }
                    GlassDropdownMenu(later, { later = false }) {
                        Text(tr("Später senden"), Modifier.padding(horizontal = 16.dp, vertical = 6.dp), style = MaterialTheme.typography.labelLarge, color = cs.primary)
                        fun at(h: Int, minute: Int, plusDays: Int): Long { val c = java.util.Calendar.getInstance().apply { add(java.util.Calendar.DAY_OF_YEAR, plusDays); set(java.util.Calendar.HOUR_OF_DAY, h); set(java.util.Calendar.MINUTE, minute); set(java.util.Calendar.SECOND, 0) }; return c.timeInMillis / 1000 }
                        val now = System.currentTimeMillis() / 1000
                        DropdownMenuItem(text = { Text(tr("In einer Stunde")) }, onClick = { later = false; send(now + 3600) })
                        DropdownMenuItem(text = { Text(tr("Heute Abend, 20:00")) }, enabled = at(20, 0, 0) > now + 120, onClick = { later = false; send(at(20, 0, 0)) })
                        DropdownMenuItem(text = { Text(tr("Morgen früh, 9:00")) }, onClick = { later = false; send(at(9, 0, 1)) })
                        DropdownMenuItem(text = { Text(tr("Datum und Uhrzeit wählen …")) }, onClick = {
                            later = false
                            val now0 = java.util.Calendar.getInstance()
                            android.app.DatePickerDialog(ctx, { _, y, mo, d ->
                                android.app.TimePickerDialog(ctx, { _, h, mi ->
                                    val c = java.util.Calendar.getInstance().apply { set(y, mo, d, h, mi, 0) }
                                    if (c.timeInMillis / 1000 > System.currentTimeMillis() / 1000 + 30) send(c.timeInMillis / 1000) else say(tr("Der Zeitpunkt muss in der Zukunft liegen"))
                                }, 12, 0, true).show()
                            }, now0.get(java.util.Calendar.YEAR), now0.get(java.util.Calendar.MONTH), now0.get(java.util.Calendar.DAY_OF_MONTH)).apply { datePicker.minDate = System.currentTimeMillis() - 1000 }.show()
                        })
                    }
                }
            }
        }
    }
}

/** A poll you can vote in: tap an answer (several, when the poll allows it). */
@Composable
private fun PollView(chatId: Long, m: J) {
    val cs = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    var poll by remember(m.i("id")) { mutableStateOf(m.d("content")?.d("poll")) }
    val p = poll ?: return
    val multi = p.d("type")?.b("allow_multiple_answers") == true
    val closed = p.b("is_closed")
    val total = p.i("total_voter_count").coerceAtLeast(0)
    val answered = p.a("options").any { it.b("is_chosen") }
    val quiz = p.d("type")?.type == "pollTypeQuiz"
    val correct = p.d("type")?.i("correct_option_id") ?: -1L
    fun vote(ids: List<Int>) = scope.launch {
        TdClient.call(req("@type" to "setPollAnswer", "chat_id" to chatId, "message_id" to m.i("id"), "option_ids" to org.json.JSONArray(ids)))
        val nm = TdClient.call(req("@type" to "getMessage", "chat_id" to chatId, "message_id" to m.i("id")))
        nm.d("content")?.d("poll")?.let { poll = it }
    }
    Column(Modifier.padding(bottom = 4.dp)) {
        Text("📊 " + (p.d("question")?.s("text") ?: ""), style = MaterialTheme.typography.bodyLarge.copy(fontSize = 16.sp, fontWeight = FontWeight.SemiBold))
        p.a("options").forEachIndexed { i, o ->
            val chosen = o.b("is_chosen")
            Row(Modifier.fillMaxWidth().padding(top = 6.dp).clip(RoundedCornerShape(10.dp)).background(cs.primary.copy(alpha = if (chosen) 0.16f else 0.07f))
                .clickable(enabled = !closed && !(quiz && answered)) {
                    val now = p.a("options").mapIndexedNotNull { k, x -> if (x.b("is_chosen")) k else null }
                    vote(if (!multi) listOf(i) else if (chosen) now - i else now + i)
                }.padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (quiz && answered && i.toLong() == correct) Icon(Icons.Filled.CheckCircle, null, Modifier.size(18.dp), tint = Color(0xFF34A853))
                else if (quiz && answered && chosen) Icon(Icons.Filled.Cancel, null, Modifier.size(18.dp), tint = cs.error)
                else Icon(if (chosen) Icons.Filled.CheckCircle else Icons.Filled.RadioButtonUnchecked, null, Modifier.size(18.dp), tint = cs.primary)
                Spacer(Modifier.width(8.dp))
                Text(o.d("text")?.s("text") ?: "", Modifier.weight(1f))
                if (answered || closed) Text("${o.i("vote_percentage")} %", style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
            }
        }
        Row {
            if (answered && !closed && !quiz) TextButton({ scope.launch { TdClient.call(req("@type" to "setPollAnswer", "chat_id" to chatId, "message_id" to m.i("id"), "option_ids" to org.json.JSONArray())); val nm = TdClient.call(req("@type" to "getMessage", "chat_id" to chatId, "message_id" to m.i("id"))); nm.d("content")?.d("poll")?.let { poll = it } } }) { Text(tr("Stimme zurückziehen")) }
            if (!closed && m.b("is_outgoing")) TextButton({ scope.launch { TdClient.call(req("@type" to "stopPoll", "chat_id" to chatId, "message_id" to m.i("id"))); val nm = TdClient.call(req("@type" to "getMessage", "chat_id" to chatId, "message_id" to m.i("id"))); nm.d("content")?.d("poll")?.let { poll = it } } }) { Text(tr("Umfrage beenden")) }
        }
        Text((if (total == 1L) tr("1 Stimme") else tr("{0} Stimmen", total)) + if (closed) tr(" · beendet") else if (p.b("is_anonymous")) tr(" · anonym") else "", Modifier.padding(top = 4.dp), style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
    }
}

/** A poll as text: the question, the answers with their share (read only). */
private fun pollText(poll: J?): String {
    if (poll == null) return tr("📊 Umfrage")
    val total = poll.i("total_voter_count").coerceAtLeast(0)
    val opts = poll.a("options").joinToString("\n") { o ->
        val pct = if (total > 0) " · ${o.i("vote_percentage")} %" else ""
        (if (o.b("is_chosen")) "✔ " else "○ ") + (o.d("text")?.s("text") ?: o.s("text") ?: "") + pct
    }
    val q = poll.d("question")?.s("text") ?: poll.s("question") ?: ""
    return "📊 $q\n$opts\n" + (if (total == 1L) tr("1 Stimme") else tr("{0} Stimmen", total))
}

/** Links, #hashtags and @names in a message: a tap opens the page, searches the hashtag in the chat, or opens the person in Telegram. */
private fun linkedText(body: String, color: Color): androidx.compose.ui.text.AnnotatedString = androidx.compose.ui.text.buildAnnotatedString {
    append(body)
    val style = androidx.compose.ui.text.TextLinkStyles(androidx.compose.ui.text.SpanStyle(color = color, textDecoration = androidx.compose.ui.text.style.TextDecoration.Underline))
    Regex("""(https?://|www\.|t\.me/)[^\s<>"]+|#[\p{L}\p{N}_]+|@[A-Za-z0-9_]{4,}""").findAll(body).forEach { m ->
        var v = m.value; var end = m.range.last + 1
        while (v.isNotEmpty() && v.last() in ".,;:!?)»”\"'") { v = v.dropLast(1); end-- }
        if (v.length < 2) return@forEach
        when {
            v.startsWith("#") -> addLink(androidx.compose.ui.text.LinkAnnotation.Clickable("tag", style) { ChatUi.hashtag = v }, m.range.first, end)
            v.startsWith("@") -> addLink(androidx.compose.ui.text.LinkAnnotation.Url("https://t.me/${v.drop(1)}", style), m.range.first, end)
            else -> addLink(androidx.compose.ui.text.LinkAnnotation.Url(if (v.startsWith("http")) v else "https://$v", style), m.range.first, end)
        }
    }
}

private val filterChips = listOf("all" to tr("Alle"), "photos" to tr("Bilder"), "videos" to tr("Videos"), "docs" to tr("Dokumente"), "audio" to tr("Audio"), "links" to tr("Links"))

@Composable
private fun FilesPane(chatId: Long, query: String, key: String, onOpenFile: (ChatFile, List<ChatFile>) -> Unit, onShow: (ChatFile) -> Unit) {
    val ctx = LocalContext.current
    val view = androidx.compose.ui.platform.LocalView.current
    val scope = rememberCoroutineScope()
    val cached = remember(chatId, key, query) { ChatUi.cache["$chatId|$key|$query"]?.takeIf { System.currentTimeMillis() - it.at < 3 * 60_000 } }
    val files = remember(chatId, key, query) { mutableStateListOf<ChatFile>().also { l -> cached?.let { l.addAll(it.files) } } }
    var next by remember(chatId, key, query) { mutableStateOf(cached?.next ?: -1L) }     // -1 not loaded yet, 0 nothing more
    var loading by remember(chatId, key, query) { mutableStateOf(false) }
    val picked = remember(chatId) { mutableStateListOf<String>() }
    var pickDialog by remember { mutableStateOf<List<Item>?>(null) }
    var groupSheet by remember { mutableStateOf<List<ChatFile>?>(null) }
    groupSheet?.let { gs ->
        ActionSheet(head = {
            FileTile(gs.first().item, 40); Spacer(Modifier.width(14.dp))
            Text(tr("{0} Dateien", gs.size), style = MaterialTheme.typography.titleMedium)
        }, groups = listOf(
            listOf(Act(tr("Alle teilen"), Icons.Filled.Share) { scope.launch {
                val fl = ArrayList<Pair<String, String?>>()
                for (x in gs) x.item.mainFileId?.let { fid -> Repo.path(fid)?.let { p -> fl.add(p to x.item.mime) } }
                if (fl.isNotEmpty()) shareItems(ctx, fl, emptyList()) else Repo.error = tr("Nichts zum Teilen.")
            } }),
            listOf(Act(tr("Alle in Ordner kopieren"), Icons.Filled.FileCopy) { pickDialog = gs.map { it.item } },
                Act(tr("Alle auswählen"), Icons.Filled.CheckCircle) { gs.forEach { x -> if (x.item.id !in picked) picked.add(x.item.id) } })
        ), onDismiss = { groupSheet = null })
    }

    fun more() {
        if (loading || next == 0L) return
        loading = true
        scope.launch {
            val (msgs, n) = ChatData.files(chatId, key, query.trim(), if (next < 0) 0L else next)
            val have = files.map { it.msg.i("id") }.toHashSet()
            msgs.filter { it.i("id") !in have }.forEach { files.add(ChatFile(it, ChatData.toFile(chatId, it).item, parseContent(it.d("content") ?: J()).text)) }
            next = n; loading = false
            ChatUi.cache["$chatId|$key|$query"] = ChatUi.Cache(files.toList(), n, if (cached != null) cached.at else System.currentTimeMillis())
        }
    }
    LaunchedEffect(chatId, key, query) { if (query.isNotEmpty()) delay(400); if (next == -1L) more() }
    BackHandler(enabled = picked.isNotEmpty()) { picked.clear() }
    fun chosen() = files.filter { it.item.id in picked }.map { it.item }

    // one file can be opened in place: the card shows the messages around it
    var expandedId by remember(chatId) { mutableStateOf<String?>(null) }
    val openGroups = remember(chatId) { mutableStateListOf<String>() }
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    val cardPx = with(androidx.compose.ui.platform.LocalDensity.current) { 352.dp.roundToPx() }   // card 340 dp + its padding
    var rowTopBefore by remember(chatId) { mutableStateOf<Int?>(null) }   // where the file row was on the screen when it was opened
    var beforeH by remember(chatId) { mutableStateOf(0) }                 // height of the messages above the file inside the card
    fun expandAt(idx: Int) {
        val f = files.getOrNull(idx) ?: return
        rowTopBefore = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == f.item.id }?.offset
        expandedId = f.item.id
        beforeH = 0
        if (idx >= files.size - 3) more()
        // the neighbours are loaded in advance, so the arrows switch at once
        scope.launch { for (j in listOf(idx - 1, idx + 1)) files.getOrNull(j)?.let { runCatching { ChatUi.around(chatId, it.msg) } } }
    }
    // the card opens upwards and downwards around the file: the file itself stays exactly where it was
    LaunchedEffect(expandedId, beforeH) {
        val id = expandedId ?: return@LaunchedEffect
        val want = rowTopBefore ?: return@LaunchedEffect
        androidx.compose.runtime.withFrameNanos { }
        val card = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == id } ?: run { files.indexOfFirst { it.item.id == id }.takeIf { it >= 0 }?.let { listState.scrollToItem(it) }; return@LaunchedEffect }
        val delta = (card.offset + beforeH) - want
        if (delta != 0) listState.scrollBy(delta.toFloat())
    }



    Column(Modifier.fillMaxSize()) {
        if (picked.isNotEmpty()) {
            Spacer(Modifier.height(LocalHeadPad.current))
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton({ picked.clear() }) { Icon(Icons.Filled.Close, tr("Auswahl beenden")) }
                Text("${picked.size}", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                IconButton({ pickDialog = chosen() }) { Icon(Icons.Filled.FileCopy, tr("In Ordner kopieren")) }
            }
        }
        ReportFits(listState)
        LazyColumn(Modifier.fillMaxSize().fadeTop(), state = listState, contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 4.dp + (if (picked.isEmpty()) LocalHeadPad.current else 0.dp), bottom = 24.dp + LocalBottomPad.current), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            // a run of files whose names differ only in a number (slide_1 … slide_6), sent one after another: one row, opened with a tap
            val rows = fileRows(files, if (key == "links") emptySet() else openGroups.toSet(), expandedId)
            items(rows, key = { r -> if (r is Int) files[r].item.id else (r as FileGroup).key }) { r ->
                if (r is FileGroup) {
                    val gFiles = r.idx.map { files[it] }
                    Box(Modifier.animateItem().dragRow(r.key)) {
                        FileGroupRow(r, gFiles, open = r.key in openGroups, picked = if (picked.isNotEmpty()) gFiles.all { it.item.id in picked } else null,
                            onToggle = { if (picked.isNotEmpty()) { val all = gFiles.all { it.item.id in picked }; gFiles.forEach { g -> if (all) picked.remove(g.item.id) else if (g.item.id !in picked) picked.add(g.item.id) } }
                                         else if (r.key in openGroups) openGroups.remove(r.key) else openGroups.add(r.key) },
                            // holding the pile lifts all of its files at once (drop them on a folder or a chat)
                            onLong = { gFiles.forEach { g -> if (g.item.id !in picked) picked.add(g.item.id) }; DragDrop.begin(chosen(), emptyList(), copy = true) { picked.clear() }; DragDrop.startSystem(view, r.key) },
                            onMore = { groupSheet = gFiles })
                    }
                    return@items
                }
                val i = r as Int
                val f = files[i]
                if (i >= files.size - 5) LaunchedEffect(files.size) { more() }
                val isPicked = if (picked.isNotEmpty()) f.item.id in picked else null
                Box(Modifier.dragRow("i${f.item.id}")) {
                    if (f.item.id == expandedId) FileContextCard(chatId, f, onBefore = { beforeH = it }, hasNewer = i > 0, hasOlder = i < files.size - 1 || next != 0L,
                        onNewer = { expandAt(i - 1) }, onOlder = { expandAt(i + 1) }, onClose = { expandedId = null },
                        onOpenFile = { onOpenFile(f, files.toList()) }, onOpenInChat = { onShow(f) }, onOpenOther = onOpenFile,
                        onLong = { DragDrop.begin(listOf(f.item), emptyList(), copy = true) { }; DragDrop.startSystem(view, "c${f.item.id}") })
                    else if (key == "links") LinkRow(f, picked = isPicked, onOpen = { if (picked.isNotEmpty()) { if (f.item.id in picked) picked.remove(f.item.id) else picked.add(f.item.id) } else openFirstUrl(ctx, f.msg) },
                        onLong = { if (f.item.id !in picked) picked.add(f.item.id) }, onShow = { onShow(f) })
                    else FileRow(f, chatTitle = null, picked = isPicked,
                        onOpen = { if (picked.isNotEmpty()) { if (f.item.id in picked) picked.remove(f.item.id) else picked.add(f.item.id) } else onOpenFile(f, files.toList()) },
                        onLong = { if (f.item.id !in picked) picked.add(f.item.id); DragDrop.begin(chosen(), emptyList(), copy = true) { picked.clear() }; DragDrop.startSystem(view, "i${f.item.id}") }, onShow = { onShow(f) }, onCopy = { pickDialog = listOf(f.item) },
                        onExpand = { expandAt(i) })
                }
                        }
            if (loading) item { Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator(Modifier.size(24.dp)) } }
            else if (files.isEmpty() && next == 0L) item { Text(tr("Keine Dateien gefunden"), Modifier.padding(24.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
    }
    pickDialog?.let { list ->
        PickFolder(tr("Kopieren nach…"), Repo.moveTargets(emptySet()), false, { pickDialog = null }, tr("Hierher kopieren")) { id -> if (id != null) { Repo.copyItems(list, id); picked.clear() } }
    }
}

/** A file opened in place: the row of the file stays as it is; the two messages before it open above, the two after it below (oldest at the top, like in Telegram). */
@Composable
private fun FileContextCard(chatId: Long, f: ChatFile, onBefore: (Int) -> Unit, hasNewer: Boolean, hasOlder: Boolean, onNewer: () -> Unit, onOlder: () -> Unit, onClose: () -> Unit,
                            onOpenFile: () -> Unit, onOpenInChat: () -> Unit, onOpenOther: (ChatFile, List<ChatFile>) -> Unit, onLong: () -> Unit = {}) {
    val mid = f.msg.i("id")
    val around by produceState(ChatUi.aroundCached(mid), mid) { if (value == null) value = runCatching { ChatUi.around(chatId, f.msg) }.getOrDefault(listOf(f.msg)) }
    val isGroup = Repo.chats[chatId]?.d("type")?.type.let { it != "chatTypePrivate" && it != "chatTypeSecret" }
    val list = around ?: listOf(f.msg)
    val at = list.indexOfFirst { it.i("id") == mid }.coerceAtLeast(0)
    val cs = MaterialTheme.colorScheme
    Surface(Modifier.fillMaxWidth().padding(vertical = 4.dp).animateContentSize(androidx.compose.animation.core.spring(stiffness = androidx.compose.animation.core.Spring.StiffnessMediumLow)),
        shape = RoundedCornerShape(20.dp), color = if (androidx.compose.foundation.isSystemInDarkTheme()) cs.surfaceContainerLowest else cs.surfaceContainerHigh, shadowElevation = 2.dp, border = androidx.compose.foundation.BorderStroke(1.dp, cs.outlineVariant)) {
        Column {
            // above the file
            Column(Modifier.fillMaxWidth().padding(horizontal = 4.dp).onGloballyPositioned { onBefore(it.size.height) }) {
                list.take(at).forEachIndexed { k, m ->
                    val prev = list.getOrNull(k - 1); val nx = list.getOrNull(k + 1)
                    MessageBubble(chatId, m, isGroup, highlight = false, onOpenFile = onOpenOther, joinedAbove = prev != null && sameRun(prev, m), joinedBelow = nx != null && k + 1 < at && sameRun(m, nx))
                }
                if (at > 0) Spacer(Modifier.height(6.dp))
            }
            // the file as a message among the messages (your side or theirs); hold it to drag it somewhere
            Box(Modifier.dragRow("c${f.item.id}")) { FileRow(f, chatTitle = null, picked = null, onOpen = onOpenFile, onLong = onLong, onShow = onOpenInChat, onCopy = null, onExpand = onClose, bubble = true) }
            // below the file
            Column(Modifier.fillMaxWidth().padding(horizontal = 4.dp)) {
                if (at < list.size - 1) Spacer(Modifier.height(2.dp))
                list.drop(at + 1).forEachIndexed { k, m ->
                    val idx = at + 1 + k
                    val prev = list.getOrNull(idx - 1); val nx = list.getOrNull(idx + 1)
                    MessageBubble(chatId, m, isGroup, highlight = false, onOpenFile = onOpenOther, joinedAbove = k > 0 && prev != null && sameRun(prev, m), joinedBelow = nx != null && sameRun(m, nx))
                }
                if (around == null) Box(Modifier.fillMaxWidth().padding(10.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator(Modifier.size(20.dp)) }
            }
            Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, bottom = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onNewer, enabled = hasNewer) { Icon(Icons.Filled.KeyboardArrowUp, tr("Neuere Datei")) }
                IconButton(onOlder, enabled = hasOlder) { Icon(Icons.Filled.KeyboardArrowDown, tr("Ältere Datei")) }
                Spacer(Modifier.weight(1f))
                TextButton(onOpenInChat) { Icon(Icons.Filled.Forum, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text(tr("Im Chat öffnen")) }
                IconButton(onClose) { Icon(Icons.Filled.Close, tr("Zuklappen")) }
            }
        }
    }
}

private fun openFirstUrl(ctx: android.content.Context, m: J) {
    val text = parseContent(m.d("content") ?: J()).text
    val url = Regex("https?://\\S+").find(text)?.value ?: return
    runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
}

@Composable
private fun FileRow(f: ChatFile, chatTitle: String?, picked: Boolean?, onOpen: () -> Unit, onLong: () -> Unit, onShow: () -> Unit, onCopy: (() -> Unit)?, onExpand: (() -> Unit)? = null, bubble: Boolean = false) {
    var menu by remember { mutableStateOf(false) }
    if (f.item.symbol == "video") LaunchedEffect(f.item.mainFileId) { delay(700); Repo.preloadVideo(f.item) }
    val own = remember(f.item.id) { f.caption.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }?.takeIf { it != f.item.title } }
    // a photo or video without a name: its own caption, or else the message right next to it (same person), is its name – "Foto" moves to the second line
    val generic = f.item.title in setOf(tr("Foto"), "Video", "Audio", tr("Datei"))
    val nice by produceState(own, f.item.id) { if (generic && value == null) value = ChatData.runCatchingAround(f).takeIf { it.isNotBlank() } }
    val shownTitle = if (generic) nice ?: f.item.title else f.item.title
    val kindWord = if (generic && nice != null) f.item.title else ""
    val group = Repo.chats[f.item.chatId]?.d("type")?.type.let { it != "chatTypePrivate" && it != "chatTypeSecret" }
    val sender by produceState(if (!group) "" else if (f.msg.b("is_outgoing")) "Du" else "", f.item.id) {
        if (!group) return@produceState
        if (value.isEmpty()) { val s = f.msg.d("sender_id"); value = when (s?.type) { "messageSenderUser" -> ChatData.userName(s.i("user_id")); "messageSenderChat" -> Repo.chats[s.i("chat_id")]?.s("title") ?: ""; else -> "" } }
    }
    // bubble: inside an opened card the file looks like a message – only as wide as it needs, on your side or theirs, in the bubble's colour
    val mine = f.msg.b("is_outgoing")
    val dark = androidx.compose.foundation.isSystemInDarkTheme()
    val bubbleColor = bubbleColor(mine)
    val maxW = (androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp * 0.82f).dp
    if (bubble) Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 2.dp), horizontalArrangement = if (mine) Arrangement.End else Arrangement.Start) {
        Surface(Modifier.widthIn(max = maxW).clip(RoundedCornerShape(18.dp)).combinedClickable(onClick = onOpen, onLongClick = onLong).grain(0.40f, f.item.title.hashCode()), shape = RoundedCornerShape(18.dp), color = bubbleColor) {
            Row(Modifier.padding(start = 10.dp, top = 8.dp, bottom = 8.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                FileTile(f.item)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f, fill = false)) {
                    Text(f.item.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(listOfNotNull(sender.takeIf { it.isNotEmpty() }, f.item.subtitle).joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                }
                if (onExpand != null) IconButton(onExpand, Modifier.size(40.dp)) { Icon(Icons.Filled.UnfoldLess, tr("Zuklappen"), Modifier.size(22.dp)) }
            }
        }
    } else
    Surface(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).combinedClickable(onClick = onOpen, onLongClick = onLong).grain(0.40f, f.item.title.hashCode()), shape = RoundedCornerShape(14.dp),
        color = if (picked == true) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.background) {
        Row(Modifier.padding(start = 10.dp, top = 8.dp, bottom = 8.dp, end = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(contentAlignment = Alignment.Center) {
                FileTile(f.item)
                if (picked == true) Icon(Icons.Filled.CheckCircle, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.align(Alignment.TopEnd).size(18.dp))
            }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(shownTitle, style = MaterialTheme.typography.titleMedium.copy(brush = inkBrushOf(MaterialTheme.colorScheme.onSurface)), maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (chatTitle == null) {
                    // (no extra line with the message next to the file: name, then the facts – two lines like everywhere)
                    Text(listOf(sender, kindWord, f.item.subtitle).filter { it.isNotEmpty() }.joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                } else Text(listOfNotNull(chatTitle, f.item.subtitle).joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (chatTitle != null && f.caption.isNotEmpty() && f.caption != f.item.title) Text(f.caption, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 2.dp))
            }
            if (onExpand != null) IconButton(onExpand, Modifier.size(40.dp)) { Icon(Icons.Filled.UnfoldMore, tr("Im Chat aufklappen"), Modifier.size(22.dp)) }
            // ⋮: every action in the sheet from below (like in Dateien); hidden while several are being picked
            if (picked != true) Box(Modifier.size(40.dp).clip(androidx.compose.foundation.shape.CircleShape).clickable { menu = true }, contentAlignment = Alignment.Center) {
                Icon(Icons.Filled.MoreVert, tr("Aktionen"), Modifier.size(22.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (menu) {
                val ctx = LocalContext.current
                val scope = rememberCoroutineScope()
                ActionSheet(head = {
                    FileTile(f.item, 40); Spacer(Modifier.width(14.dp))
                    Text(f.item.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }, groups = listOf(
                    listOf(Act(tr("Teilen"), Icons.Filled.Share) { scope.launch { shareOne(ctx, f.item) } }),
                    listOfNotNull(
                        Act(tr("Im Chat zeigen"), Icons.Filled.Forum) { onShow() },
                        onExpand?.let { e -> Act(tr("Hier aufklappen (Nachrichten drumherum)"), Icons.Filled.UnfoldMore) { e() } },
                        onCopy?.let { cp -> Act(tr("In Ordner kopieren"), Icons.Filled.FileCopy) { cp() } })
                ), onDismiss = { menu = false })
            }
        }
    }
}

@Composable
private fun LinkRow(f: ChatFile, picked: Boolean?, onOpen: () -> Unit, onLong: () -> Unit, onShow: () -> Unit) {
    val text = f.caption
    Surface(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).combinedClickable(onClick = onOpen, onLongClick = onLong).grain(0.40f, f.item.title.hashCode()), shape = RoundedCornerShape(14.dp),
        color = if (picked == true) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.background) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Filled.Link, null, tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(text, style = MaterialTheme.typography.bodyMedium, maxLines = 3, overflow = TextOverflow.Ellipsis)
                Text(ChatData.shortDay(f.msg.i("date")), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            IconButton(onShow) { Icon(Icons.Filled.Forum, tr("Im Chat zeigen")) }
        }
    }
}

/** Focus: while the window is open everything else gets a little darker (no blur: it made the list look like a bad JPEG). */
private fun Modifier.dimBlur(f: () -> Float): Modifier = this.drawWithContent {
    drawContent()
    val v = f()
    if (v > 0.01f) drawRect(Color.Black.copy(alpha = 0.16f * v))
}

/** A row that is being taken into the window: first it is pulled long towards the window while it gets thin (a rope on the left), then the rope flows in. p = 0..1, may overshoot (bounce). */
private fun Modifier.swallow(p: () -> Float, belowWindow: Boolean): Modifier = this.layout { m, c ->
    val pl = m.measure(c)
    val e = p().coerceIn(-0.3f, 1.3f)
    val pull = (e / 0.5f).coerceIn(0f, 1f)
    val ps = pull * pull * (3f - 2f * pull)
    val stretch = 1f + 0.9f * ps                      // taller towards the window
    val col = ((e - 0.5f) / 0.5f).coerceIn(0f, 1f)    // second half: the rope flows in
    val hh = pl.height.toFloat()
    val h = (hh * (1f - col)).toInt()
    layout(pl.width, h) {
        pl.placeWithLayer(0, if (belowWindow) 0 else h - pl.height) {
            transformOrigin = androidx.compose.ui.graphics.TransformOrigin(0.04f, if (belowWindow) 1f else 0f)   // left edge; the side away from the window stays, the near end is pulled
            scaleX = 1f - 0.94f * ps
            scaleY = stretch * (1f - col)
            translationY = if (belowWindow) -col * hh else col * hh
            alpha = 1f - 0.4f * col
        }
    }
}

// ---- search in one chat (messages)

@Composable
private fun MessageSearch(chatId: Long, query: String, onPick: (Long) -> Unit) {
    val hits = remember(chatId, query) { mutableStateListOf<J>() }
    var loading by remember(chatId, query) { mutableStateOf(true) }
    var from by remember(chatId, query) { mutableStateOf(0L) }
    var end by remember(chatId, query) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    fun more() {
        if (end) return
        loading = true
        scope.launch {
            val r = TdClient.call(req("@type" to "searchChatMessages", "chat_id" to chatId, "query" to query, "from_message_id" to from, "offset" to 0, "limit" to 40,
                "filter" to req("@type" to "searchMessagesFilterEmpty")))
            val ms = r.a("messages")
            val have = hits.map { it.i("id") }.toHashSet()
            hits.addAll(ms.filter { it.i("id") !in have })
            val nx = r.i("next_from_message_id")
            if (ms.isEmpty() || nx == 0L) end = true else from = nx
            loading = false
        }
    }
    LaunchedEffect(chatId, query) { delay(350); more() }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 8.dp + LocalHeadPad.current, bottom = 8.dp + LocalBottomPad.current), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        itemsIndexed(hits, key = { _, m -> m.i("id") }) { i, m ->
            if (i >= hits.size - 4 && !loading) LaunchedEffect(hits.size) { more() }
            Surface(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).clickable { onPick(m.i("id")) }.grain(0.40f, m.i("id").toInt()), shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.background) {
                Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                    Text(ChatData.timeOrDay(m.i("date")), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(ChatData.preview(m.d("content")), style = MaterialTheme.typography.bodyMedium, maxLines = 3, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        if (loading) item { Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator(Modifier.size(24.dp)) } }
        else if (hits.isEmpty()) item { Text(tr("Nichts gefunden"), Modifier.padding(24.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
}

// ---- messages (read only)

@Composable
private fun MessagesPane(chatId: Long, focusId: Long?, onOpenFile: (ChatFile, List<ChatFile>) -> Unit, embedded: Boolean = false, highlightId: Long? = null, onCenter: ((Long) -> Unit)? = null, onVisible: ((Map<Long, Float>) -> Unit)? = null, onPush: ((Float) -> Unit)? = null, rubber: (() -> Float)? = null, onJump: ((Long) -> Unit)? = null) {
    var flash by remember(chatId) { mutableStateOf<Long?>(null) }
    val scope = rememberCoroutineScope()
    val msgs = remember(chatId, focusId) { mutableStateListOf<J>() }      // oldest first
    var loadingTop by remember(chatId, focusId) { mutableStateOf(false) }
    var loadingBottom by remember(chatId, focusId) { mutableStateOf(false) }
    var endTop by remember(chatId, focusId) { mutableStateOf(false) }
    var endBottom by remember(chatId, focusId) { mutableStateOf(focusId == null) }
    val state = rememberLazyListState()
    val isGroup = Repo.chats[chatId]?.d("type")?.type.let { it != "chatTypePrivate" && it != "chatTypeSecret" }
    val groups by remember(chatId, focusId) { derivedStateOf { if (embedded) msgs.map { listOf(it) } else groupMoments(msgs) } }
    fun gIdx(id: Long) = groups.indexOfFirst { g -> g.any { it.i("id") == id } }
    if (!embedded) DisposableEffect(chatId, focusId) {
        Repo.openChatLive(chatId)
        val onNew: (J) -> Unit = { m ->
            if (m.i("chat_id") == chatId && endBottom && msgs.none { it.i("id") == m.i("id") }) {
                val l = state.layoutInfo
                val atEnd = (l.visibleItemsInfo.lastOrNull()?.index ?: 0) >= l.totalItemsCount - 2
                msgs.add(m)
                if (atEnd) scope.launch { state.animateScrollToItem(groups.lastIndex.coerceAtLeast(0)) }
            }
        }
        val onSent: (Long, J) -> Unit = { old, m -> val i = msgs.indexOfFirst { it.i("id") == old }; if (i >= 0 && m.i("chat_id") == chatId) msgs[i] = m }
        Repo.newMessageListeners.add(onNew); Repo.sentListeners.add(onSent)
        onDispose { Repo.newMessageListeners.remove(onNew); Repo.sentListeners.remove(onSent); Repo.closeChatLater(chatId) }
    }

    suspend fun fetch(from: Long, offset: Int, limit: Int): List<J> =
        TdClient.call(req("@type" to "getChatHistory", "chat_id" to chatId, "from_message_id" to from, "offset" to offset, "limit" to limit, "only_local" to Repo.offlineNow)).a("messages")

    fun merge(list: List<J>) {
        val have = msgs.map { it.i("id") }.toHashSet()
        val add = list.filter { it.i("id") !in have }
        if (add.isEmpty()) return
        val all = (msgs.toList() + add).sortedBy { it.i("id") }
        msgs.clear(); msgs.addAll(all)
    }

    LaunchedEffect(chatId, focusId) {
        if (focusId == null) {   // what is already on the phone shows at once, the server follows
            val local = TdClient.call(req("@type" to "getChatHistory", "chat_id" to chatId, "from_message_id" to 0L, "offset" to 0, "limit" to 40, "only_local" to true)).a("messages")
            if (local.isNotEmpty()) { merge(local); state.scrollToItem(groups.lastIndex.coerceAtLeast(0)) }
        }
        var first = if (focusId != null) fetch(focusId, -25, 50) else fetch(0L, 0, 50)
        if (focusId == null && first.size < 20) first = first + fetch(first.minOfOrNull { it.i("id") } ?: 0L, 0, 40)
        merge(first)
        if (first.size < 20) { endTop = true }
        val idx = if (focusId != null) gIdx(focusId) else groups.lastIndex
        if (idx >= 0) {
            state.scrollToItem(idx)
            if (embedded) {   // the message sits in the middle of the window
                androidx.compose.runtime.withFrameNanos { }
                val l = state.layoutInfo
                val it = l.visibleItemsInfo.firstOrNull { x -> x.index == idx }
                if (it != null) state.scrollBy(-((l.viewportEndOffset - l.viewportStartOffset) / 2f - it.size / 2f))
            }
        }
    }
    if (onCenter != null) LaunchedEffect(chatId, focusId) {
        snapshotFlow {
            val l = state.layoutInfo
            val c = (l.viewportStartOffset + l.viewportEndOffset) / 2
            l.visibleItemsInfo.minByOrNull { Math.abs(it.offset + it.size / 2 - c) }?.key as? Long
        }.distinctUntilChanged().collect { id -> if (id != null && state.isScrollInProgress) onCenter(id) }
    }
    if (onVisible != null) LaunchedEffect(chatId, focusId) {
        snapshotFlow {
            val l = state.layoutInfo
            val vs = l.viewportStartOffset; val ve = l.viewportEndOffset
            l.visibleItemsInfo.mapNotNull { it ->
                val id = it.key as? Long ?: return@mapNotNull null
                val frac = (minOf(it.offset + it.size, ve) - maxOf(it.offset, vs)).toFloat() / it.size.coerceAtLeast(1)
                id to (Math.round(frac.coerceIn(0f, 1f) * 50f) / 50f)
            }.toMap()
        }.collect { onVisible(it) }
    }
    fun older() {
        if (loadingTop || endTop || msgs.isEmpty()) return
        loadingTop = true
        scope.launch {
            val r = fetch(msgs.first().i("id"), 0, 40)
            val before = msgs.size; val beforeG = groups.size
            merge(r)
            if (msgs.size == before) endTop = true else state.scrollToItem(state.firstVisibleItemIndex + (groups.size - beforeG))
            loadingTop = false
        }
    }
    fun newer() {
        if (loadingBottom || endBottom || msgs.isEmpty()) return
        loadingBottom = true
        scope.launch {
            val r = fetch(msgs.last().i("id"), -39, 40)
            val before = msgs.size
            merge(r)
            if (msgs.size == before) endBottom = true
            loadingBottom = false
        }
    }
    val atTop by remember { derivedStateOf { state.firstVisibleItemIndex <= 2 } }
    val atBottom by remember { derivedStateOf { val l = state.layoutInfo; l.totalItemsCount > 0 && (l.visibleItemsInfo.lastOrNull()?.index ?: 0) >= l.totalItemsCount - 3 } }
    LaunchedEffect(atTop, msgs.size) { if (atTop && msgs.isNotEmpty()) older() }
    LaunchedEffect(atBottom, msgs.size) { if (atBottom && msgs.isNotEmpty()) newer() }

    val push = remember(onPush) { object : androidx.compose.ui.input.nestedscroll.NestedScrollConnection {
        override fun onPreScroll(available: androidx.compose.ui.geometry.Offset, source: androidx.compose.ui.input.nestedscroll.NestedScrollSource): androidx.compose.ui.geometry.Offset {
            onPush?.invoke(available.y); return androidx.compose.ui.geometry.Offset.Zero
        }
    } }
    if (!embedded) ReportFits(state)
    LazyColumn((if (onPush != null) Modifier.fillMaxSize().nestedScroll(push) else Modifier.fillMaxSize()).fadeTop(), state = state, contentPadding = PaddingValues(start = 8.dp, end = 8.dp, top = 8.dp + (if (embedded) 0.dp else LocalHeadPad.current), bottom = 8.dp + (if (embedded) 0.dp else LocalBottomPad.current)), verticalArrangement = Arrangement.spacedBy(0.dp)) {
        itemsIndexed(groups, key = { _, g -> g.first().i("id") }) { i, g ->
            val m = g.first()
            val prev = groups.getOrNull(i - 1)?.last(); val next = groups.getOrNull(i + 1)?.first()
            val mid = m.i("id")
            val isFile = parseContent(m.d("content") ?: J()).file != null
            Box(if (!embedded || !isFile || rubber == null) Modifier else Modifier.graphicsLayer {
                // only files are made of rubber: they stretch with the scrolling and wobble back when you let go
                val st = rubber().coerceIn(-0.6f, 0.6f)
                val sy = 1f + Math.abs(st)
                transformOrigin = androidx.compose.ui.graphics.TransformOrigin(0.5f, if (st > 0) 0f else 1f)
                scaleY = sy; scaleX = 1f / Math.sqrt(sy.toDouble()).toFloat()
            }) { MessageBubble(chatId, m, isGroup, highlight = g.any { x -> x.i("id") == (highlightId ?: focusId) || x.i("id") == flash }, onOpenFile = onOpenFile, more = g.drop(1),
                onQuote = if (embedded) null else { target ->
                    // like Telegram: tapping the quote scrolls to the original message and lights it up for a moment
                    val idx = gIdx(target)
                    if (idx >= 0) scope.launch {
                        state.animateScrollToItem(idx, -(state.layoutInfo.viewportSize.height / 3))
                        flash = target; delay(1600); if (flash == target) flash = null
                    } else onJump?.invoke(target)
                },
                joinedAbove = prev != null && sameRun(prev, m), joinedBelow = next != null && sameRun(g.last(), next), newDay = prev == null || !sameDay(prev, m)) }
        }
    }
}

private fun senderColor(name: String): Color = listOf(Color(0xFFD1495B), Color(0xFF2E86AB), Color(0xFF3E8E41), Color(0xFFB5651D), Color(0xFF7B5EA7), Color(0xFF00897B))[Math.floorMod(name.hashCode(), 6)]
private fun senderKey(m: J) = (m.b("is_outgoing")).toString() + (m.d("sender_id")?.let { it.type + it.i("user_id") + it.i("chat_id") } ?: "")
private fun sameDay(a: J, b: J) = a.i("date") / 86400 == b.i("date") / 86400 && java.util.Calendar.getInstance().let { c -> c.timeInMillis = a.i("date") * 1000; val x = c.get(java.util.Calendar.DAY_OF_YEAR); c.timeInMillis = b.i("date") * 1000; x == c.get(java.util.Calendar.DAY_OF_YEAR) }
/** Only the view: messages of the same person sent within a minute of each other are shown as one message (an answer starts a new one). */
private fun groupMoments(list: List<J>): List<List<J>> {
    val out = ArrayList<ArrayList<J>>()
    for (m in list) {
        val g = out.lastOrNull(); val last = g?.last()
        if (g != null && last != null && senderKey(last) == senderKey(m) && m.i("date") - last.i("date") in 0..60 && sameDay(last, m) && m.d("reply_to") == null) g.add(m)
        else out.add(arrayListOf(m))
    }
    return out
}

/** Messages of the same person close in time are joined into one block, like in Telegram. */
private fun sameRun(a: J, b: J) = senderKey(a) == senderKey(b) && Math.abs(b.i("date") - a.i("date")) < 300 && sameDay(a, b)

@Composable
private fun DayChip(sec: Long) {
    val c = java.util.Calendar.getInstance(); val y = c.get(java.util.Calendar.YEAR); c.timeInMillis = sec * 1000
    val t = java.text.SimpleDateFormat(if (c.get(java.util.Calendar.YEAR) == y) tr("d. MMMM") else tr("d. MMMM yyyy"), I18n.locale).format(Date(sec * 1000))
    Box(Modifier.fillMaxWidth().padding(vertical = 10.dp), contentAlignment = Alignment.Center) {
        Surface(shape = RoundedCornerShape(50), color = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.9f)) {
            Text(t, Modifier.padding(horizontal = 12.dp, vertical = 4.dp), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun MessageBubble(chatId: Long, m: J, isGroup: Boolean, highlight: Boolean, onOpenFile: (ChatFile, List<ChatFile>) -> Unit,
                          joinedAbove: Boolean = false, joinedBelow: Boolean = false, newDay: Boolean = false, onQuote: ((Long) -> Unit)? = null, more: List<J> = emptyList()) {
    val mine = m.b("is_outgoing")
    val c = m.d("content") ?: J()
    if (c.type == "messageText" && Direct.isServiceText(c.d("text")?.s("text"))) return          // Telefiles' own hidden message (direct transfer key)
    val p = parseContent(c)
    val sender by produceState("", m.i("id")) {
        val s = m.d("sender_id")
        value = if (!isGroup || mine) "" else when (s?.type) {
            "messageSenderUser" -> ChatData.userName(s.i("user_id"))
            "messageSenderChat" -> Repo.chats[s.i("chat_id")]?.s("title") ?: ""
            else -> ""
        }
    }
    val text = if (c.type == "messagePoll" || c.type == "messageSticker") "" else if (p.file != null || p.symbol != "text") p.text else (c.d("text")?.s("text") ?: ChatData.preview(c))
    val hasFile = p.file != null
    val file = remember(m.i("id")) { if (hasFile) ChatData.toFile(chatId, m) else null }
    val time = remember(m.i("id"), more.size) { DateFormat.getTimeInstance(DateFormat.SHORT, I18n.locale).format(Date((more.lastOrNull() ?: m).i("date") * 1000)) }
    val big = 18.dp; val small = 5.dp
    // the side of the sender is flat where messages are joined; the last one of a block has a small corner (the "tail")
    val topNear = if (joinedAbove) small else big
    val shape = if (mine) RoundedCornerShape(topStart = big, topEnd = topNear, bottomEnd = small, bottomStart = big)
                else RoundedCornerShape(topStart = topNear, topEnd = big, bottomEnd = big, bottomStart = small)
    val maxW = (androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp * 0.82f).dp
    Column(Modifier.fillMaxWidth()) {
    if (newDay) DayChip(m.i("date"))
    Row(Modifier.fillMaxWidth().padding(top = if (joinedAbove && !newDay) 2.dp else 8.dp), horizontalArrangement = if (mine) Arrangement.End else Arrangement.Start) {
        var actions by remember(m.i("id")) { mutableStateOf(false) }
        var confirmDelete by remember(m.i("id")) { mutableStateOf(false) }
        val actCtx = androidx.compose.ui.platform.LocalContext.current
        val actScope = rememberCoroutineScope()
        Box {
        Surface(Modifier.widthIn(max = maxW).grain(0.40f, m.i("id").toInt()).combinedClickable(onClick = { if (ChatUi.sel.isNotEmpty() && ChatUi.selChat == chatId) { if (m.i("id") in ChatUi.sel) ChatUi.sel.remove(m.i("id")) else ChatUi.sel.add(m.i("id")) } }, onLongClick = { if (ChatUi.sel.isNotEmpty() && ChatUi.selChat == chatId) { if (m.i("id") in ChatUi.sel) ChatUi.sel.remove(m.i("id")) else ChatUi.sel.add(m.i("id")) } else actions = true }), shape = shape,
            color = if (highlight || (ChatUi.selChat == chatId && m.i("id") in ChatUi.sel)) MaterialTheme.colorScheme.tertiaryContainer else bubbleColor(mine)) {
            val meta: @Composable () -> Unit = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(time, style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp), color = androidx.compose.material3.LocalContentColor.current.copy(alpha = 0.78f))
                    if (mine) Icon(Icons.Filled.DoneAll, null, Modifier.padding(start = 3.dp).size(14.dp), tint = androidx.compose.material3.LocalContentColor.current.copy(alpha = 0.78f))
                }
            }
            Box(Modifier.padding(start = 11.dp, end = 11.dp, top = 6.dp, bottom = 5.dp)) {
                Column {
                    if (sender.isNotEmpty() && !joinedAbove) Text(sender, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, color = senderColor(sender), modifier = Modifier.padding(bottom = 2.dp))
                    // answer to another message: a quote with a bar on the left
                    val rep = m.d("reply_to")
                    if (rep != null && rep.type == "messageReplyToMessage") {
                        val cc = androidx.compose.material3.LocalContentColor.current
                        val quoted by produceState<Pair<String, String>?>(ChatUi.replyCached(m.i("id")), m.i("id")) { if (value == null) value = runCatching { ChatUi.reply(chatId, m, rep) }.getOrNull() }
                        Row(Modifier.padding(bottom = 4.dp).height(IntrinsicSize.Min).clip(RoundedCornerShape(6.dp)).background(cc.copy(alpha = 0.10f))
                            .then(if (onQuote != null && rep.i("chat_id").let { it == 0L || it == chatId }) Modifier.clickable { onQuote(rep.i("message_id")) } else Modifier)) {
                            Box(Modifier.width(3.dp).fillMaxHeight().background(if (mine) cc.copy(alpha = 0.7f) else MaterialTheme.colorScheme.primary))
                            Column(Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
                                Text(quoted?.first ?: "…", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, color = if (mine) cc else MaterialTheme.colorScheme.primary, maxLines = 1)
                                Text(quoted?.second ?: "", style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis, color = cc.copy(alpha = 0.8f))
                            }
                        }
                    }
                    if (c.type == "messagePoll") PollView(chatId, m)
                    if (c.type == "messageSticker") StickerView(c)
                    if (file != null) {
                        Row(Modifier.clip(RoundedCornerShape(10.dp)).clickable { onOpenFile(file, listOf(file)) }.padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                            FileTile(file.item, 44)
                            Spacer(Modifier.width(10.dp))
                            Column { Text(file.item.title, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis); Text(file.item.subtitle, style = MaterialTheme.typography.bodySmall, color = androidx.compose.material3.LocalContentColor.current.copy(alpha = 0.7f)) }
                        }
                    }
                    // the messages of one moment (same person, at most a minute apart) are shown as one; in Telegram they stay separate
                    val parts = listOf(file to text) + more.map { m2 -> val c2 = m2.d("content") ?: J(); val p2 = parseContent(c2)
                        (if (p2.file != null) ChatData.toFile(chatId, m2) else null) to (if (p2.file != null || p2.symbol != "text") p2.text else (c2.d("text")?.s("text") ?: ChatData.preview(c2))) }
                    parts.forEachIndexed { k, (pf, pt) ->
                        if (k > 0) {
                            Spacer(Modifier.height(6.dp))
                            if (pf != null) Row(Modifier.clip(RoundedCornerShape(10.dp)).clickable { onOpenFile(pf, listOf(pf)) }.padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                                FileTile(pf.item, 44)
                                Spacer(Modifier.width(10.dp))
                                Column { Text(pf.item.title, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis); Text(pf.item.subtitle, style = MaterialTheme.typography.bodySmall, color = androidx.compose.material3.LocalContentColor.current.copy(alpha = 0.7f)) }
                            }
                        }
                        val last = k == parts.lastIndex
                        if (pt.isNotEmpty()) SelectionContainer {
                            // blank space at the end of the last line keeps room for the time, which sits at the bottom right
                            Text(linkedText(pt + if (last) "\u00A0".repeat(if (mine) 13 else 9) else "", MaterialTheme.colorScheme.primary), style = MaterialTheme.typography.bodyLarge.copy(fontSize = 16.sp, lineHeight = 21.sp))
                        } else if (last) Spacer(Modifier.height(14.dp))
                    }
                    ReactionsRow(chatId, m)
                }
                Box(Modifier.align(Alignment.BottomEnd)) { meta() }
            }
        }
        if (confirmDelete) GlassAlertDialog(onDismissRequest = { confirmDelete = false }, title = { Text(tr("Nachricht löschen?")) },
            text = { Text(if (m.b("can_be_deleted_for_all_users")) tr("Sie wird für alle im Chat gelöscht und kann nicht zurückgeholt werden.") else tr("Sie wird nur bei dir gelöscht.")) },
            confirmButton = { TextButton({ confirmDelete = false; actScope.launch { TdClient.call(req("@type" to "deleteMessages", "chat_id" to chatId, "message_ids" to listOf(m.i("id")), "revoke" to m.b("can_be_deleted_for_all_users"))) } }) { Text(tr("Löschen"), color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton({ confirmDelete = false }) { Text(tr("Abbrechen")) } })
        // long press: what can be done with the message (like in Telegram)
        GlassDropdownMenu(actions, { actions = false }) {
            val say: (String) -> Unit = { t -> android.widget.Toast.makeText(actCtx, t, android.widget.Toast.LENGTH_SHORT).show() }
            if (mine && (c.type == "messageText" || c.d("caption") != null || p.file != null)) DropdownMenuItem(text = { Text(tr("Bearbeiten")) }, leadingIcon = { Icon(Icons.Filled.Edit, null) }, onClick = { actions = false; ChatUi.editing = m })
            if (m.b("can_be_deleted_for_all_users") || m.b("can_be_deleted_only_for_self")) DropdownMenuItem(text = { Text(tr("Löschen"), color = MaterialTheme.colorScheme.error) }, leadingIcon = { Icon(Icons.Filled.Delete, null, tint = MaterialTheme.colorScheme.error) }, onClick = { actions = false; confirmDelete = true })
            DropdownMenuItem(text = { Text(tr("Auswählen")) }, leadingIcon = { Icon(Icons.Filled.CheckCircle, null) }, onClick = { actions = false; ChatUi.sel.clear(); ChatUi.selChat = chatId; ChatUi.sel.add(m.i("id")) })
            DropdownMenuItem(text = { Text(tr("Antworten")) }, leadingIcon = { Icon(Icons.Filled.Reply, null) }, onClick = { actions = false; ChatUi.replyTo = m })
            DropdownMenuItem(text = { Text(tr("Weiterleiten")) }, leadingIcon = { Icon(Icons.AutoMirrored.Filled.Send, null) }, onClick = { actions = false; ChatUi.forwarding = m })
            if (text.isNotBlank()) DropdownMenuItem(text = { Text(tr("Text kopieren")) }, leadingIcon = { Icon(Icons.Filled.ContentCopy, null) }, onClick = {
                actions = false
                (actCtx.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager).setPrimaryClip(android.content.ClipData.newPlainText(tr("Nachricht"), text)); say(tr("Kopiert")) })
            DropdownMenuItem(text = { Text(tr("In „Meine Dateien“ speichern")) }, leadingIcon = { Icon(Icons.Filled.BookmarkBorder, null) }, onClick = {
                actions = false
                actScope.launch {
                    val sc = Repo.savedFolder()?.id
                    if (sc == null) say(tr("Nicht möglich")) else {
                        val r = TdClient.call(req("@type" to "forwardMessages", "chat_id" to sc, "from_chat_id" to chatId, "message_ids" to listOf(m.i("id")), "send_copy" to true, "remove_caption" to false))
                        say(if (r.type == "error") tr("Nicht möglich") else tr("Gespeichert"))
                    }
                } })
            if (m.b("is_pinned")) DropdownMenuItem(text = { Text(tr("Pin lösen")) }, leadingIcon = { Icon(Icons.Filled.PushPin, null) }, onClick = {
                actions = false
                actScope.launch { val r = TdClient.call(req("@type" to "unpinChatMessage", "chat_id" to chatId, "message_id" to m.i("id"))); say(if (r.type == "error") tr("Pin lösen nicht erlaubt") else tr("Pin gelöst")) } })
            else DropdownMenuItem(text = { Text(tr("Anpinnen")) }, leadingIcon = { Icon(Icons.Filled.PushPin, null) }, onClick = {
                actions = false
                actScope.launch {
                    val r = TdClient.call(req("@type" to "pinChatMessage", "chat_id" to chatId, "message_id" to m.i("id"), "disable_notification" to true, "only_for_self" to false))
                    say(if (r.type == "error") tr("Anpinnen nicht erlaubt") else tr("Angepinnt"))
                } })
            DropdownMenuItem(text = { Text(tr("Link kopieren")) }, leadingIcon = { Icon(Icons.Filled.Link, null) }, onClick = {
                actions = false
                actScope.launch {
                    val r = TdClient.call(req("@type" to "getMessageLink", "chat_id" to chatId, "message_id" to m.i("id"), "media_timestamp" to 0, "for_album" to false, "in_message_thread" to false))
                    val link = r.s("link")
                    if (r.type == "error" || link.isNullOrEmpty()) say(tr("Für diesen Chat gibt es keinen Link"))
                    else { (actCtx.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager).setPrimaryClip(android.content.ClipData.newPlainText(tr("Link"), link)); say(tr("Link kopiert")) }
                } })
            if (c.type == "messageSticker") DropdownMenuItem(text = { Text(tr("Zu Favoriten")) }, leadingIcon = { Icon(Icons.Filled.StarBorder, null) }, onClick = {
                actions = false
                actScope.launch { val r = TdClient.call(req("@type" to "addFavoriteSticker", "sticker" to req("@type" to "inputFileId", "id" to (c.d("sticker")?.d("sticker")?.i("id") ?: 0L)))); say(if (r.type == "error") tr("Nicht möglich") else tr("Sticker bei den Favoriten")) } })
            if (c.type == "messageAnimation") DropdownMenuItem(text = { Text(tr("GIF speichern")) }, leadingIcon = { Icon(Icons.Filled.StarBorder, null) }, onClick = {
                actions = false
                actScope.launch { val r = TdClient.call(req("@type" to "addSavedAnimation", "animation" to req("@type" to "inputFileId", "id" to (c.d("animation")?.d("animation")?.i("id") ?: 0L)))); say(if (r.type == "error") tr("Nicht möglich") else tr("GIF gespeichert")) } })
            val reactionList by produceState(listOf("👍", "❤️", "😂", "🔥", "😮", "🙏"), actions) {
                if (!actions) return@produceState
                val r = TdClient.call(req("@type" to "getMessageAvailableReactions", "chat_id" to chatId, "message_id" to m.i("id"), "row_size" to 8))
                val l = (r.a("top_reactions") + r.a("popular_reactions") + r.a("recent_reactions")).mapNotNull { it.d("type")?.s("emoji") }.distinct()
                if (l.isNotEmpty()) value = l.take(24)
            }
            Row(Modifier.widthIn(max = 280.dp).horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                reactionList.forEach { e ->
                    Box(Modifier.size(40.dp).clip(androidx.compose.foundation.shape.CircleShape).clickable {
                        actions = false
                        actScope.launch {
                            val r = TdClient.call(req("@type" to "addMessageReaction", "chat_id" to chatId, "message_id" to m.i("id"), "reaction_type" to req("@type" to "reactionTypeEmoji", "emoji" to e), "is_big" to false, "update_recent_reactions" to true))
                            if (r.type == "error") say(tr("Reaktion nicht möglich"))
                        } }, contentAlignment = Alignment.Center) { Text(e, fontSize = 22.sp) }
                }
            }
        }
        }
    }
    }
}


/** AGSL: the content seen through a rounded slab of glass. Near the rim the picture is pulled inwards (refraction) and the colours split a little. */
const val LIQUID_GLASS = """
uniform shader content;
uniform float2 size;
uniform float radius;
uniform float height;
uniform float amount;
float sdRR(float2 c, float2 h, float r) {
    float2 q = abs(c) - (h - r);
    return length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - r;
}
float circleMap(float x) { return 1.0 - sqrt(1.0 - x * x); }
half4 main(float2 coord) {
    float2 h = size * 0.5;
    float2 c = coord - h;
    float sd = sdRR(c, h, radius);
    // the middle of the glass is flat: the page is seen as it is; only the rounded bevel bends the light
    if (-sd >= height) return content.eval(coord);
    float d = circleMap(1.0 - (-sd) / height) * amount;
    float e = 1.0;
    float2 g = float2(sdRR(c + float2(e, 0.0), h, radius) - sdRR(c - float2(e, 0.0), h, radius),
                      sdRR(c + float2(0.0, e), h, radius) - sdRR(c - float2(0.0, e), h, radius));
    float2 n = normalize(g + float2(0.0001, 0.0001));
    float2 rc = coord - d * n;
    float k = d * 0.08;
    half4 m = content.eval(rc);
    half r = content.eval(rc - n * k).r;
    half b = content.eval(rc + n * k).b;
    return half4(r, m.g, b, m.a);
}
"""

/** Files that belong together: same name except for one number, sent within half an hour of each other. */
class FileGroup(val key: String, val idx: List<Int>, val title: String)

private val numbered = Regex("""^(.*?)(\d+)(\D*)$""")

/** The rows of the files list: single files (their index) and runs of 3 or more (a [FileGroup], followed by its files while it is open). */
fun fileRows(files: List<ChatFile>, open: Set<String>, expandedId: String?): List<Any> = itemRuns(files.map { it.item }, open, expandedId)

/** The same for folder entries (only real files with a file name; posts never join a run). */
fun itemRuns(files0: List<Item>, open: Set<String>, expandedId: String?): List<Any> {
    class W(val item: Item)
    val files = files0.map { W(it) }
    fun parts(f: W) = if (f.item.isPost) null else numbered.find(f.item.fileName ?: f.item.title)?.groupValues
    val out = ArrayList<Any>()
    var i = 0
    while (i < files.size) {
        val p = parts(files[i])
        var j = i + 1
        if (p != null) {
            val nums = hashSetOf(p[2].toLongOrNull())
            while (j < files.size) {
                val q = parts(files[j]) ?: break
                if (!q[1].equals(p[1], true) || !q[3].equals(p[3], true) || !nums.add(q[2].toLongOrNull())) break
                if (Math.abs(files[j].item.dateSec - files[j - 1].item.dateSec) > 1800) break
                j++
            }
        }
        if (j - i >= 3) {
            val idx = (i until j).toList()
            val ns = idx.mapNotNull { parts(files[it])?.get(2)?.toLongOrNull() }
            val base = p!![1].trimEnd('_', '-', ' ', '.').replace('_', ' ').ifBlank { p[3].trimStart('.').uppercase() }
            val g = FileGroup("g" + files[i].item.id, idx, "$base ${ns.minOrNull()} bis ${ns.maxOrNull()}")
            out += g
            if (g.key in open || idx.any { files[it].item.id == expandedId }) out.addAll(idx)
            i = j
        } else { out += i; i++ }
    }
    return out
}

/** One row for a run of files: their pictures stacked like a little pile, "slide 1 bis 6", how many and how big. */
@Composable
private fun FileGroupRow(g: FileGroup, files: List<ChatFile>, open: Boolean, picked: Boolean?, onToggle: () -> Unit, onLong: () -> Unit, onMore: (() -> Unit)? = null) {
    val ctx = LocalContext.current
    val total = files.sumOf { it.item.size }
    val ext = (files.first().item.fileName ?: "").substringAfterLast('.', "").uppercase()
    val date = java.text.SimpleDateFormat("dd.MM.yyyy", java.util.Locale.GERMANY).format(java.util.Date(files.first().item.dateSec * 1000))
    val sub = listOf(tr("{0} Dateien", files.size), ext, android.text.format.Formatter.formatShortFileSize(ctx, total), date).filter { it.isNotEmpty() }.joinToString(" · ")
    CardRow(onToggle, onLong, {
        PickLead(picked) {
            // a small pile: up to three pictures, each a little turned
            Box(Modifier.size(44.dp)) {
                files.take(3).reversed().forEachIndexed { k, f ->
                    val n = minOf(files.size, 3) - 1 - k
                    Box(Modifier.align(Alignment.Center).offset(x = (n * 3).dp, y = (-n * 3).dp).graphicsLayer { rotationZ = n * 6f; scaleX = 1f - n * 0.08f; scaleY = scaleX }) { FileTile(f.item, 40) }
                }
            }
        }
    }, g.title, sub, action = {
        Icon(if (open) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore, if (open) tr("Zuklappen") else tr("Aufklappen"), Modifier.padding(end = 8.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }, onMore = onMore.takeIf { picked == null })
}

/** Colours of the speech bubbles: the other person's stand out clearly from the background, yours a little less (but well readable). */
@Composable
fun bubbleColor(mine: Boolean): Color =
    // Telegram X: white and light blue by day; deep blue-grey (incoming) and the strong blue (outgoing) at night
    if (androidx.compose.foundation.isSystemInDarkTheme()) { if (mine) Color(0xFF2B5278) else Color(0xFF182533) }
    else { if (mine) Color(0xFFDCEBFA) else Color.White }

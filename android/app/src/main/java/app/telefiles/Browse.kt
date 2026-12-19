@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class, androidx.compose.foundation.ExperimentalFoundationApi::class)

package app.telefiles

import androidx.compose.ui.draw.rotate

import android.graphics.BitmapFactory
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ViewList
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.ui.draw.alpha
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.*
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

private val folderColors = listOf(Color(0xFF8AB4F8), Color(0xFFC58AF9), Color(0xFF81C995), Color(0xFFF28B82), Color(0xFFFDD663), Color(0xFFBDC1C6), Color(0xFF78D9EC), Color(0xFFFDA65D), Color(0xFFF48FB1), Color(0xFFA1887F))
fun folderColor(id: Long) = folderColors[Repo.folderColorIdx[id]?.coerceIn(0, folderColors.lastIndex) ?: (Math.abs(id) % 7).toInt()]

fun tile(symbol: String): Pair<Color, Color> = when (symbol) {
    "photo" -> Color(0xFF3C1E1E) to Color(0xFFF28B82)
    "video" -> Color(0xFF3B2A12) to Color(0xFFFDA65D)
    "audio" -> Color(0xFF2A1E3B) to Color(0xFFC58AF9)
    "post" -> Color(0xFF16321F) to Color(0xFF81C995)
    else -> Color(0xFF1B2B45) to Color(0xFF8AB4F8)
}

sealed interface Dialog2 {
    data class RenameItem(val item: Item) : Dialog2
    data class RenameFolder(val folder: Folder) : Dialog2
    data class NewFolder(val parent: Long?) : Dialog2
    data class MoveItem(val item: Item) : Dialog2
    data class MoveItems(val items: List<Item>) : Dialog2
    data class DeleteItems(val items: List<Item>) : Dialog2
    data class MoveFolder(val folder: Folder) : Dialog2
    data class MoveFolders(val folders: List<Folder>, val onDone: () -> Unit) : Dialog2
    data class TrashFolders(val folders: List<Folder>, val items: List<Item>, val onDone: () -> Unit) : Dialog2
    data class DeleteItem(val item: Item) : Dialog2
    data class DeleteFolder(val folder: Folder) : Dialog2
    data class FolderColor(val folder: Folder) : Dialog2
    data class FolderColors(val folders: List<Folder>, val done: () -> Unit) : Dialog2
    data class ShareFolder(val folder: Folder) : Dialog2
    data class ShareFolders(val folders: List<Folder>, val done: () -> Unit) : Dialog2
    data class Info(val item: Item) : Dialog2
    data object EmptyTrash : Dialog2
    data object NewDoc : Dialog2
}

/** What the action sheet is for: one row (from its ⋮) or everything selected. */
private class ActSheet(val items: List<Item>, val folders: List<Folder>, val fromSel: Boolean)
class Act(val label: String, val icon: androidx.compose.ui.graphics.vector.ImageVector, val danger: Boolean = false, val run: () -> Unit)

/** Shares one entry: its file when it is on the phone, otherwise its text. */
suspend fun shareOne(ctx: android.content.Context, it: Item) {
    val id = it.mainFileId
    val p = id?.let { f -> Repo.path(f) }
    if (p != null) shareItems(ctx, listOf(p to it.mime), emptyList()) else if (it.text.isNotEmpty()) shareItems(ctx, emptyList(), listOf(it.text)) else Repo.error = tr("Nichts zum Teilen.")
}

/** The sheet from below with every action for a file, a folder or the selection, in groups (like Dropbox). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ActionSheet(head: @Composable () -> Unit, groups: List<List<Act>>, onDismiss: () -> Unit) {
    val state = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = state, containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 12.dp)) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) { head() }
            groups.filter { it.isNotEmpty() }.forEach { g ->
                HorizontalDivider(Modifier.padding(vertical = 6.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
                g.forEach { a ->
                    val c = if (a.danger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
                    Row(Modifier.fillMaxWidth().clickable { scope.launch { state.hide() }.invokeOnCompletion { onDismiss(); a.run() } }.padding(horizontal = 24.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(a.icon, null, Modifier.size(22.dp), tint = c)
                        Spacer(Modifier.width(20.dp))
                        Text(a.label, style = MaterialTheme.typography.bodyLarge, color = c)
                    }
                }
            }
        }
    }
}

/** The file browser: folders and files of the open folder (the "Files" side of a tab). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FilesScreen() {
    val sel = Repo.selected
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var post by remember { mutableStateOf<Item?>(null) }
    var dialog by remember { mutableStateOf<Dialog2?>(null) }
    var showHidden by remember { mutableStateOf(false) }
    var viewer by remember { mutableStateOf<Int?>(null) }
    var drawer by remember { mutableStateOf(false) }
    var settingsPage by remember { mutableStateOf<String?>(null) }
    val mode = if (Repo.columnsView) 3 else if ((Repo.viewModes[sel?.id ?: 0L] ?: 0) == 2) 2 else 0   // list, gallery, or columns (3)
    val grid = mode != 0
    var plusMenu by remember { mutableStateOf(false) }
    var selMode by remember { mutableStateOf(false) }
    val picked = remember { mutableStateListOf<String>() }
    var sheet by remember { mutableStateOf<ActSheet?>(null) }
    LaunchedEffect(sel?.id) { selMode = false; picked.clear() }
    var sortMenu by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { Repo.upload(it) }
    val treePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { if (it != null) Repo.planFolderUpload(it) }
    var showPhoneSync by remember { mutableStateOf(false) }
    val syncPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { if (it != null) PhoneSync.pick(it) }
    BackHandler(enabled = selMode) { selMode = false; picked.clear() }
    BackHandler(enabled = sel != null && !sel.isSaved && !selMode) { Repo.up() }
    // "Gespeicherte Nachrichten" is the top level: the app always starts there
    LaunchedEffect(sel?.id, Repo.folders.size) { if (sel == null) Repo.savedFolder()?.let { Repo.select(it) } }

    val subfolders = (if (sel == null) emptyList() else if (sel.isSaved) Repo.visibleChildren(sel.id) + Repo.visibleChildren(null).filter { it.id != Repo.trashChatId() && !it.isSaved && it.id != sel.id && Repo.visibleChildren(sel.id).none { c -> c.id == it.id } } else Repo.visibleChildren(sel.id)).filter { it.id !in DragDrop.goneFolders || Repo.isPinned("f${it.id}") }.sortedBy { Repo.pinIndex("f${it.id}") }
    // files still being sent show as their own row with a ring (below), not as a finished entry
    val sending = Repo.uploads.filter { it.failure == null }.map { it.id }.toSet()
    // a pinned entry being dragged keeps its place in the list (faint): it moves among the pinned ones while you drag
    val entries = Repo.visibleItems().filter { (it.id !in DragDrop.goneItems || Repo.isPinned(it.id)) && it.messageIds.none { m -> m in sending } }
    val openRuns = remember(sel?.id) { mutableStateListOf<String>() }
    val incomingJobs = if (sel == null) emptyList() else Repo.packJobs.filter { it.folderId == sel.id }
    val incomingUploads = if (sel == null) emptyList() else Repo.uploads.filter { it.chatId == sel.id && it.failure == null }
    // Papierkorb: folders and files mixed, the most recently deleted first
    val inTrashView = sel != null && sel.id == Repo.trashChatId()
    val mixed: List<Pair<Folder?, Item?>>? = if (inTrashView) (subfolders.map { Triple<Folder?, Item?, Long>(it, null, Repo.trashedFolders[it.id] ?: 0L) } + entries.map { Triple<Folder?, Item?, Long>(null, it, it.dateSec) }).sortedByDescending { it.third }.map { it.first to it.second } else null

    val viewables = entries
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    val gridState = androidx.compose.foundation.lazy.grid.rememberLazyGridState()
    LaunchedEffect(Repo.searchText) { runCatching { listState.scrollToItem(0); gridState.scrollToItem(0) } }
    LaunchedEffect(Repo.items, Repo.pendingOpenMsg, Repo.loading) {
        val m = Repo.pendingOpenMsg ?: return@LaunchedEffect
        val idx = viewables.indexOfFirst { it.messageIds.contains(m) }
        if (idx >= 0) {
            Repo.pendingOpenMsg = null
            // bring the file into view behind the viewer (header + folders come first in the list), then open it
            runCatching { if (grid) gridState.scrollToItem(1 + subfolders.size + idx) else listState.scrollToItem(1 + subfolders.size + idx) }
            viewer = idx
        } else if (!Repo.loading && Repo.items.isNotEmpty()) {
            Repo.pendingOpenMsg = null
            Repo.error = tr("Die Datei wurde in diesem Ordner nicht gefunden (vielleicht gelöscht).")
        }
    }
    fun toggleF(f: Folder) { val k = "f${f.id}"; if (k in picked) picked.remove(k) else picked.add(k); if (picked.isEmpty()) selMode = false }
    fun open(item: Item) {
        if (selMode) { if (item.id in picked) picked.remove(item.id) else picked.add(item.id); if (picked.isEmpty()) selMode = false; return }
        if (Repo.playAudio(item, entries)) return          // audio plays in the player at the top of the page, no full-screen preview
        if (Repo.playVideo(item)) return                   // so does a video (with a button for full screen)
        val fid = item.mainFileId
        if (fid != null && !needsViewer(item)) {
            // Not a media file: no preview, hand it to the phone right away (APK -> installer).
            scope.launch { Repo.path(fid)?.let { openFile(ctx, it, item.mime) } }
            return
        }
        viewer = viewables.indexOfFirst { it.id == item.id }.takeIf { it >= 0 }
    }

    // ---- tabs and drag & drop: the open tab slides to the side while files are held, the neighbour peeks in
    LaunchedEffect(sel?.id) { Tabs.sync() }
    // uploads from before a fix have a time number in front of their names: they get their real names back (as their title)
    LaunchedEffect(sel?.id, Repo.items.size) { kotlinx.coroutines.delay(1200); if (sel != null && !Repo.isReadOnly(sel.id)) Repo.fixStampedNames(Repo.items.filter { it.chatId == sel.id }) }
    // dragging a pinned folder or file over another pinned one: they swap places (the order of the pinned is yours)
    // (one swap per row: after a swap the rows are only re-measured a frame later, so the same row must not trigger again
    //  until the finger has left it – otherwise the two would swap back and forth without end)
    LaunchedEffect(Unit) {
        var lastTarget: String? = null
        androidx.compose.runtime.snapshotFlow { (DragDrop.active && DragDrop.lifted) to DragDrop.pos }.collect { (on, p) ->
            if (!on) { lastTarget = null; return@collect }
            val k = DragDrop.pinnedKey() ?: return@collect
            val pins = Repo.pinnedList
            val target = pins.firstOrNull { t -> t != k && (DragDrop.rowBounds[if (t.startsWith("f")) t else "i$t"]?.let { c -> c.isAttached && c.boundsInWindow().contains(p) } == true) }
            if (target == null) { lastTarget = null; return@collect }
            if (target == lastTarget) return@collect
            lastTarget = target
            Repo.movePin(k, target)
            kotlinx.coroutines.delay(250)          // let the list settle before the next swap
        }
    }
    // podcasts heard more than 5 days ago go to the Papierkorb (only in folders sorted by listening state)
    LaunchedEffect(sel?.id, Repo.items.size, Waves.rev) { kotlinx.coroutines.delay(1500); sel?.let { Repo.trashHeard(it.id) } }
    SideEffect { Tabs.overlayOpen = viewer != null || post != null || settingsPage != null || drawer || Repo.composing != null || Repo.playing != null || Repo.tutorialOpen }
    BackHandler(enabled = DragDrop.active) { DragDrop.cancel() }
    val dragView = androidx.compose.ui.platform.LocalView.current
    fun startDrag(item: Item?, folder: Folder?, rowKey: String? = null) {
        if (inTrashView) return
        val its = entries.filter { it.id in picked || it.id == item?.id }
        val fs = subfolders.filter { ("f${it.id}" in picked || it.id == folder?.id) && !it.isSaved && it.id != Repo.trashChatId() }
        DragDrop.begin(its, fs) { selMode = false; picked.clear() }
        DragDrop.startSystem(dragView, rowKey ?: if (folder != null) "f${folder.id}" else "i${item?.id}")
    }
    val shift = rememberTabShift()
    val local = rememberGlassSource()      // the list, for the glass of the title bar and the plus button
    val bottomPad = LocalBottomPad.current
    // inside a folder the page takes on a light tint of the folder's colour (top level, Papierkorb: neutral)
    val pageBg = MaterialTheme.colorScheme.surfaceContainer
    val tintTarget = if (sel != null && !sel.isSaved && sel.id != Repo.trashChatId()) androidx.compose.ui.graphics.lerp(pageBg, folderColor(sel.id), if (androidx.compose.foundation.isSystemInDarkTheme()) 0.10f else 0.08f) else pageBg
    val tinted by androidx.compose.animation.animateColorAsState(tintTarget, tween(260), label = "folderTint")
    Box(Modifier.fillMaxSize().background(tinted).grainBehind(0.40f, 0).windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))) {
        Column(Modifier.fillMaxSize().tabLayer(shift)) {
            val mainLevel = sel == null || sel.isSaved
            // the search is opened from the magnifier in the tab (inside a folder) or in the title row (top level); a new folder starts without it
            var searching by Tabs::filesSearch
            LaunchedEffect(sel?.id) { if (Repo.searchText.isEmpty()) Tabs.filesSearch = false }
            LaunchedEffect(Tabs.emptyTrashAsk) { if (Tabs.emptyTrashAsk) { dialog = Dialog2.EmptyTrash; Tabs.emptyTrashAsk = false } }
            // inside a folder, back arrow, name and magnifier are in the tab: the title row only shows at the top level and while searching
            val showBar = true      // (the tabs moved to the bottom: back arrow, name and magnifier are here again)
            // room for the floating audio player: while the top bar is shown it sits below the player; once you scroll down
            // (top bar gone) the list starts right under the player and its rows run on underneath it
            val dockPad = LocalDockPad.current
            val dockAbove = if (selMode) dockPad else 0.dp          // the selection bar stays fixed below the player
            var barH by remember { mutableStateOf(0) }
            val listTop = if (selMode) 0.dp else dockPad + (if (showBar) with(androidx.compose.ui.platform.LocalDensity.current) { barH.toDp() } else 6.dp)
            Spacer(Modifier.height(dockAbove))
            // Back gesture while searching: close the search first (declared last, so it wins over the folder-up handler).
            BackHandler(enabled = !selMode && (searching || Repo.searchText.isNotEmpty())) { searching = false; Repo.searchText = "" }
            if (selMode) {
                val chosen = entries.filter { it.id in picked }
                val chosenF = subfolders.filter { "f${it.id}" in picked }
                val onlyItems = chosenF.isEmpty()
                val onlyFolders = chosen.isEmpty()
                Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton({ selMode = false; picked.clear() }) { Icon(Icons.Filled.Close, tr("Auswahl beenden")) }
                    // how many of how many, and how big they are together
                    val bytes = chosen.sumOf { Repo.itemBytes(it) } + chosenF.sumOf { Repo.folderTotalBytes(it.id) ?: 0L }
                    Column(Modifier.weight(1f).padding(start = 4.dp)) {
                        Text(tr("{0} von {1} ausgewählt", chosen.size + chosenF.size, entries.size + subfolders.size), style = MaterialTheme.typography.titleMedium, maxLines = 1)
                        if (bytes > 0) Text(Repo.formatSize(bytes), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                    }
                    // all actions are in one sheet from below (like the ⋮ on every row), not a row of small buttons
                    IconButton({ sheet = ActSheet(chosen, chosenF, true) }) { Icon(Icons.Filled.MoreVert, tr("Aktionen")) }
                }
            }
            // the search / path bar is the first row of the list: it scrolls away with the page instead of jumping out
            val topBar: @Composable () -> Unit = { Column(Modifier.fillMaxWidth()) {
            // ---- Top: search pill, or back + title inside a folder (slides away while scrolling down, like the bar at the bottom)
            if (false) {          // (the old search pill; the top level now looks like every folder: title and a magnifier)
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Surface(shape = RoundedCornerShape(28.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh, modifier = Modifier.weight(1f).height(52.dp)) {
                    Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (mainLevel) {
                            Icon(Icons.Filled.Menu, tr("Menü"), Modifier.clickable { drawer = true }, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            Spacer(Modifier.width(12.dp))
                        }
                        Box(Modifier.weight(1f)) {
                            if (Repo.searchText.isEmpty()) Text(if (sel == null || sel.isSaved) tr("In Telefiles suchen") else tr("In „{0}“ suchen", sel.title), color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            androidx.compose.foundation.text.BasicTextField(Repo.searchText, { Repo.searchText = it }, singleLine = true,
                                textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
                                cursorBrush = androidx.compose.ui.graphics.SolidColor(MaterialTheme.colorScheme.primary), modifier = Modifier.fillMaxWidth())
                        }
                        if (Repo.searchText.isNotEmpty()) IconButton({ Repo.searchText = "" }) { Icon(Icons.Filled.Close, tr("Löschen")) }
                        else IconButton({ if (sel != null) Repo.reload() else scope.launch { Repo.scanFolders() } }) { Icon(Icons.Filled.Refresh, tr("Aktualisieren")) }
                    }
                }
            }
            } else {
                val focus = remember { androidx.compose.ui.focus.FocusRequester() }
                LaunchedEffect(searching) { if (searching) runCatching { focus.requestFocus() } }
                Row(Modifier.fillMaxWidth().padding(horizontal = 2.dp, vertical = 0.dp).height(52.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (mainLevel && !searching && Repo.searchText.isEmpty()) IconButton({ drawer = true }) { Icon(Icons.Filled.Menu, tr("Menü")) }
                    else IconButton({ if (searching) { searching = false; Repo.searchText = "" } else Repo.up() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, tr("Zurück")) }
                    if (searching || Repo.searchText.isNotEmpty()) {
                        // where it searches: a chip with the folder's name; its ✕ makes it search everywhere
                        val root = Repo.searchRoot()
                        if (root != null) Row(Modifier.padding(end = 8.dp).widthIn(max = 150.dp).clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.secondaryContainer)
                            .padding(start = 10.dp, end = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Filled.Folder, null, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.onSecondaryContainer)
                            Spacer(Modifier.width(4.dp))
                            Text(root.title, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSecondaryContainer, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Box(Modifier.size(36.dp).clip(CircleShape).clickable { Repo.searchEverywhere = true }, contentAlignment = Alignment.Center) {
                                Icon(Icons.Filled.Close, tr("Überall suchen"), Modifier.size(14.dp), tint = MaterialTheme.colorScheme.onSecondaryContainer)
                            }
                        }
                        Box(Modifier.weight(1f)) {
                            if (Repo.searchText.isEmpty()) Text(if (root != null) tr("In diesem Ordner suchen") else tr("Überall suchen"), color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                            androidx.compose.foundation.text.BasicTextField(Repo.searchText, { Repo.searchText = it }, singleLine = true,
                                textStyle = MaterialTheme.typography.titleMedium.copy(color = MaterialTheme.colorScheme.onSurface),
                                cursorBrush = androidx.compose.ui.graphics.SolidColor(MaterialTheme.colorScheme.primary), modifier = Modifier.fillMaxWidth().focusRequester(focus))
                        }
                        IconButton({ searching = false; Repo.searchText = ""; Repo.searchEverywhere = false }) { Icon(Icons.Filled.Close, tr("Suche beenden")) }
                    } else {
                        if (mainLevel) {
                            Text(tr("Meine Dateien"), Modifier.weight(1f).padding(start = 6.dp), style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            IconButton({ if (sel != null) Repo.reload() else scope.launch { Repo.scanFolders() } }) { Icon(Icons.Filled.Refresh, tr("Aktualisieren")) }
                        } else {
                        val crumbs = Repo.pathFolders(sel!!)
                        val crumbScroll = rememberScrollState()
                        LaunchedEffect(sel.id) { crumbScroll.scrollTo(crumbScroll.maxValue) }
                        LaunchedEffect(crumbScroll.maxValue) { crumbScroll.scrollTo(crumbScroll.maxValue) }
                        Row(Modifier.weight(1f).horizontalScroll(crumbScroll), verticalAlignment = Alignment.CenterVertically) {
                            crumbs.forEachIndexed { i, f ->
                                if (i > 0) Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
                                val last = i == crumbs.lastIndex
                                Text(f.title, Modifier.clip(RoundedCornerShape(8.dp)).clickable(enabled = !last) { Repo.select(f) }.padding(horizontal = 6.dp, vertical = 6.dp),
                                    style = if (last) MaterialTheme.typography.titleLarge else MaterialTheme.typography.titleMedium,
                                    color = if (last) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                            }
                        }
                        if (Repo.trashChatId() != null && sel.id == Repo.trashChatId()) IconButton({ dialog = Dialog2.EmptyTrash }) { Icon(Icons.Filled.DeleteForever, tr("Papierkorb leeren")) }
                        }
                        IconButton({ searching = true }) { Icon(Icons.Filled.Search, tr("Suchen")) }
                    }
                }
            } } }
            sheet?.let { sh ->
                val chosen = sh.items; val chosenF = sh.folders
                fun endSel() { if (sh.fromSel) { selMode = false; picked.clear() } }
                val onlyItems = chosenF.isEmpty(); val onlyFolders = chosen.isEmpty()
                val one = chosen.singleOrNull().takeIf { onlyItems }
                val fOne = chosenF.singleOrNull().takeIf { onlyFolders }
                val inTrashView = Repo.trashChatId() != null && sel?.id == Repo.trashChatId()
                val fTrash = chosenF.isNotEmpty() && chosenF.all { it.id in Repo.trashedFolders }
                val fNormal = chosenF.none { it.id in Repo.trashedFolders }
                val fEdit = onlyFolders && fNormal && chosenF.none { it.isSaved || Repo.trashChatId() == it.id }
                val keys = chosen.map { it.id } + chosenF.map { "f${it.id}" }
                val allPinned = keys.isNotEmpty() && keys.all { Repo.isPinned(it) }
                val shareCtx = LocalContext.current
                val canEdit = one?.isPost == true
                val mediaCount = one?.messages?.count { it.d("content")?.type != "messageText" } ?: 0
                val canSplit = one != null && one.isPost && mediaCount >= 1
                val share = buildList {
                    if (onlyItems && !inTrashView) add(Act(tr("Teilen"), Icons.Filled.Share) {
                        scope.launch {
                            val fl = ArrayList<Pair<String, String?>>(); val tx = ArrayList<String>()
                            for (it in chosen) { val id = it.mainFileId; if (id != null) Repo.path(id)?.let { p -> fl.add(p to it.mime) } else if (it.text.isNotEmpty()) tx.add(it.text) }
                            if (fl.isNotEmpty() || tx.isNotEmpty()) shareItems(shareCtx, fl, tx) else Repo.error = tr("Nichts zum Teilen.")
                        }
                        endSel()
                    })
                    if (fEdit && fOne != null) add(Act(tr("Teilen & Zugriff verwalten"), Icons.Filled.PersonAdd) { dialog = Dialog2.ShareFolder(fOne) })
                    if (fEdit && chosenF.size >= 2) add(Act(tr("Teilen & Zugriff verwalten"), Icons.Filled.PersonAdd) { dialog = Dialog2.ShareFolders(chosenF) { endSel() } })
                    if (one != null) add(Act(tr("Informationen"), Icons.Filled.Info) { dialog = Dialog2.Info(one) })
                }
                val edit = buildList {
                    if (keys.isNotEmpty() && !inTrashView && fNormal) add(Act(if (allPinned) tr("Nicht mehr anpinnen") else tr("Oben anpinnen"), Icons.Filled.PushPin) { Repo.setPinned(keys, !allPinned); endSel() })
                    if (one != null && !inTrashView) add(Act(tr("Umbenennen"), Icons.Filled.Edit) { dialog = Dialog2.RenameItem(one) })
                    if (fEdit && fOne != null) add(Act(tr("Umbenennen"), Icons.Filled.Edit) { dialog = Dialog2.RenameFolder(fOne) })
                    if (fEdit && fOne != null) add(Act(tr("Farbe ändern"), Icons.Filled.Palette) { dialog = Dialog2.FolderColor(fOne) })
                    if (fEdit && chosenF.size >= 2) add(Act(tr("Farbe ändern"), Icons.Filled.Palette) { dialog = Dialog2.FolderColors(chosenF) { endSel() } })
                    if (onlyItems && chosen.any { Repo.tidyName(it.title) != it.title }) add(Act(tr("Namen aufräumen"), Icons.Filled.AutoFixHigh) { Repo.tidyNames(chosen); endSel() })
                    if (onlyItems && chosen.size >= 2 && !inTrashView) add(Act(tr("Zu einem Post zusammenfügen"), Icons.Filled.CallMerge) { Repo.startCompose(chosen); endSel() })
                    if (canEdit && !inTrashView) add(Act(tr("Als Dokument bearbeiten"), Icons.Filled.EditNote) { Repo.startCompose(listOf(one!!)); endSel() })
                    if (canSplit && !inTrashView) add(Act(if (mediaCount >= 2) tr("In einzelne Dateien ausbauen") else tr("Datei aus Post herauslösen"), Icons.Filled.CallSplit) { Repo.splitItem(one!!); endSel() })
                    if (onlyItems && !inTrashView) add(Act(tr("Verschieben"), Icons.Filled.DriveFileMove) { dialog = if (chosen.size == 1) Dialog2.MoveItem(chosen[0]) else Dialog2.MoveItems(chosen) })
                    if (fEdit && fOne != null) add(Act(tr("Verschieben"), Icons.Filled.DriveFileMove) { dialog = Dialog2.MoveFolder(fOne) })
                    if (fEdit && chosenF.size >= 2) add(Act(tr("Verschieben"), Icons.Filled.DriveFileMove) { dialog = Dialog2.MoveFolders(chosenF) { endSel() } })
                    if (fEdit) add(Act(tr("Ausblenden"), Icons.Filled.VisibilityOff) { chosenF.forEach { Repo.setHidden(it.id, true) }; endSel() })
                    // podcasts: what you have heard goes into the Papierkorb after 5 days (only in folders where this is on)
                    if (fEdit && fOne != null) add(Act(if (Repo.autoTrashOn(fOne.id)) tr("Gehörtes nicht mehr automatisch löschen") else tr("Gehörtes nach 5 Tagen löschen"), Icons.Filled.AutoDelete) { Repo.setAutoTrash(fOne.id, !Repo.autoTrashOn(fOne.id)); endSel() })
                    if (!sh.fromSel) add(Act(tr("Auswählen"), Icons.Filled.CheckCircle) { selMode = true; keys.forEach { if (it !in picked) picked.add(it) } })
                }
                // offline (like Dropbox): kept on the phone for good, opens without a connection
                val offlineActs = buildList {
                    if (onlyItems && chosen.isNotEmpty() && !inTrashView && chosen.none { Offline.folderOn(it.chatId) }) {
                        val allOn = chosen.all { Offline.itemDirect(it) }
                        add(Act(if (allOn) tr("Nicht mehr offline verfügbar") else tr("Offline verfügbar machen"), if (allOn) Icons.Filled.CloudOff else Icons.Filled.OfflinePin) { Offline.set(chosen.map { it.id }, !allOn); endSel() })
                    }
                    if (onlyFolders && chosenF.isNotEmpty() && fNormal && chosenF.none { it.isSaved || Repo.trashChatId() == it.id } && chosenF.none { f -> Repo.parent(f.id)?.let { Offline.folderOn(it) } == true }) {
                        val allOn = chosenF.all { Offline.folderDirect(it.id) }
                        add(Act(if (allOn) tr("Nicht mehr offline verfügbar") else tr("Offline verfügbar machen"), if (allOn) Icons.Filled.CloudOff else Icons.Filled.OfflinePin) { Offline.set(chosenF.map { "f${it.id}" }, !allOn); endSel() })
                    }
                }
                // the folder open in the other tab: copy or move there in one step (or open a folder in the other tab)
                val other = Tabs.otherFolder()?.takeIf { o -> o.id != sel?.id && o.id != Repo.trashChatId() }
                val tabActs = buildList {
                    if (fOne != null && fNormal && !fOne.isSaved && Repo.trashChatId() != fOne.id) add(Act(if (Tabs.list.size < 2) tr("In zweitem Tab öffnen") else tr("Im anderen Tab öffnen"), Icons.Filled.Tab) { Tabs.openInOther(fOne); endSel() })
                    if (other != null && !inTrashView) {
                        val on = if (other.isSaved) tr("Meine Dateien") else other.title
                        if (onlyItems) {
                            add(Act(tr("Nach „{0}“ kopieren", on), Icons.Filled.FileCopy) { Repo.copyItems(chosen, other.id); endSel() })
                            add(Act(tr("Nach „{0}“ verschieben", on), Icons.Filled.DriveFileMove) { Repo.moveItems(chosen, other.id); endSel() })
                        } else if (fEdit && chosenF.none { f -> generateSequence(other.id) { Repo.parent(it) }.take(40).any { it == f.id } }) {
                            add(Act(tr("Nach „{0}“ verschieben", on), Icons.Filled.DriveFileMove) { chosenF.forEach { Repo.moveFolder(it.id, if (other.isSaved) null else other.id) }; endSel() })
                        }
                    }
                }
                val remove = buildList {
                    if (onlyItems && inTrashView) add(Act(tr("Wiederherstellen"), Icons.Filled.Restore) { Repo.restoreFromTrash(chosen); endSel() })
                    if (onlyFolders && fTrash) add(Act(tr("Wiederherstellen"), Icons.Filled.Restore) { chosenF.forEach { Repo.restoreFolder(it) }; endSel() })
                    if (chosenF.none { it.isSaved || Repo.trashChatId() == it.id }) add(Act(if (inTrashView || fTrash) tr("Endgültig löschen") else tr("Löschen"), Icons.Filled.Delete, danger = true) {
                        if (fTrash && onlyFolders) { chosenF.firstOrNull()?.let { dialog = Dialog2.DeleteFolder(it) } }
                        else {
                            val fl = chosenF.filter { it.id !in Repo.trashedFolders }
                            // a folder is always asked about (its subfolders go with it); files alone are not
                            if (fl.isNotEmpty()) dialog = Dialog2.TrashFolders(fl, chosen) { endSel() }
                            else if (chosen.size == 1 && !sh.fromSel) dialog = Dialog2.DeleteItem(chosen[0])
                            else if (chosen.isNotEmpty()) dialog = Dialog2.DeleteItems(chosen)
                            else endSel()
                        }
                    })
                }
                ActionSheet(head = {
                    when {
                        one != null -> { FileTile(one, 40); Spacer(Modifier.width(14.dp)); Text(one.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                        fOne != null -> { FolderIcon(fOne, 40); Spacer(Modifier.width(14.dp)); Text(fOne.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                        else -> Text(keys.size.let { n -> if (n == 1) tr("1 Eintrag ausgewählt") else tr("{0} Einträge ausgewählt", n) }, style = MaterialTheme.typography.titleMedium)
                    }
                }, groups = listOf(share, tabActs, offlineActs, edit, remove), onDismiss = { sheet = null })
            }
            if (showHidden) GlassAlertDialog(onDismissRequest = { showHidden = false }, shape = RoundedCornerShape(28.dp),
                confirmButton = { TextButton({ showHidden = false }) { Text(tr("Fertig")) } },
                dismissButton = { if (Repo.hidden.size > 1) TextButton({ Repo.hidden.toList().forEach { Repo.setHidden(it, false) }; showHidden = false }) { Text(tr("Alle einblenden")) } },
                icon = { Icon(Icons.Filled.VisibilityOff, null) },
                title = { Text(tr("Ausgeblendete Ordner")) },
                text = {
                    val hf = Repo.folders.filter { it.id in Repo.hidden }
                    if (hf.isEmpty()) Text(tr("Keine Ordner ausgeblendet."), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    else Column(Modifier.heightIn(max = 380.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(tr("Diese Ordner erscheinen nicht in der Liste."), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(bottom = 6.dp))
                        hf.forEach { f ->
                            Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                                Row(Modifier.fillMaxWidth().padding(start = 10.dp, end = 6.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                                    FolderIcon(f, 36)
                                    Spacer(Modifier.width(10.dp))
                                    Text(f.title, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge)
                                    FilledTonalButton({ Repo.setHidden(f.id, false); if (Repo.hidden.isEmpty()) showHidden = false }, contentPadding = PaddingValues(horizontal = 14.dp)) { Text(tr("Einblenden")) }
                                }
                            }
                        }
                    }
                })
            val header: @Composable () -> Unit = {
            if (false && sel != null && mainLevel) {      // the glass title bar above already says it
                Text(Repo.pathName(sel!!), style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
            }
            // ---- who is there (shared folders): three faces, "Anna und 12 weitere sind online"
            if (sel != null && !sel.isSaved) PresencePill(sel.id, Modifier.padding(start = 4.dp, bottom = 2.dp))
            // ---- Sort row
            Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp), color = cardColor()) {
                // 8 dp above (to the title bar) and, with the list's 2 dp spacing, 8 dp below (to the first entry)
                Row(Modifier.padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    val (key, asc) = if (sel != null) Repo.sortOf(sel.id) else ("name" to true)
                    Box {
                        Row(Modifier.clip(RoundedCornerShape(16.dp)).clickable(enabled = sel != null) { sortMenu = true }.padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(when (key) { "name" -> tr("Name"); "size" -> tr("Größe"); "type" -> tr("Dateityp"); "listen" -> tr("Hörstand"); else -> tr("Datum") }, style = MaterialTheme.typography.titleSmall)
                            Spacer(Modifier.width(8.dp))
                            if (key != "listen") Surface(shape = CircleShape, color = MaterialTheme.colorScheme.surfaceContainerHighest) {
                                Icon(if (asc) Icons.Filled.ArrowUpward else Icons.Filled.ArrowDownward, null, Modifier.padding(6.dp).size(18.dp))
                            }
                        }
                        GlassDropdownMenu(sortMenu, { sortMenu = false }) {
                            sel?.let { f ->
                                listOf("name" to tr("Name"), "date" to tr("Datum"), "size" to tr("Größe"), "type" to tr("Dateityp")).forEach { (k, label) ->
                                    DropdownMenuItem(text = { Text(label) }, onClick = { Repo.setSort(f.id, k, if (k == key) !asc else (k == "name")); sortMenu = false },
                                        trailingIcon = { if (k == key) Icon(if (asc) Icons.Filled.ArrowUpward else Icons.Filled.ArrowDownward, null) })
                                }
                                // podcasts: what you are listening to first, then the new ones, the heard ones at the end
                                if (entries.any { Repo.audioKey(it) != null }) {
                                    DropdownMenuItem(text = { Text(tr("Hörstand")) }, leadingIcon = { Icon(Icons.Filled.Headphones, null) }, onClick = { Repo.setSort(f.id, "listen", false); sortMenu = false },
                                        trailingIcon = { if (key == "listen") Icon(Icons.Filled.Check, null) })
                                }
                                if (entries.any { Repo.audioKey(it) != null || it.symbol == "video" }) {
                                    DropdownMenuItem(text = { Text(tr("Gehörtes / Angesehenes nach 5 Tagen löschen")) },
                                        leadingIcon = { Checkbox(Repo.autoTrashOn(f.id), null) }, onClick = { Repo.setAutoTrash(f.id, !Repo.autoTrashOn(f.id)) })
                                }
                            }
                        }
                    }
                    var filterMenu by remember { mutableStateOf(false) }
                    val filterNames = listOf("all" to tr("Alle Typen"), "image" to tr("Bilder"), "video" to tr("Videos"), "audio" to tr("Audio"), "doc" to tr("Dokumente"), "archive" to tr("Archive"), "post" to tr("Posts & Notizen"))
                    Box {
                        Row(Modifier.clip(RoundedCornerShape(16.dp)).clickable { filterMenu = true }.padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Filled.FilterList, tr("Nach Dateityp filtern"), tint = if (Repo.typeFilter == "all") MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.primary)
                            if (Repo.typeFilter != "all") { Spacer(Modifier.width(4.dp)); Text(filterNames.first { it.first == Repo.typeFilter }.second, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary) }
                        }
                        GlassDropdownMenu(filterMenu, { filterMenu = false }) {
                            filterNames.forEach { (k, label) ->
                                DropdownMenuItem(text = { Text(label) }, onClick = { Repo.typeFilter = k; filterMenu = false },
                                    trailingIcon = { if (k == Repo.typeFilter) Icon(Icons.Filled.Check, null) })
                            }
                        }
                    }
                    Spacer(Modifier.weight(1f))
                    Row(Modifier.clip(RoundedCornerShape(20.dp))) {
                        ViewToggle(Icons.AutoMirrored.Filled.ViewList, mode == 0) { Repo.columnsView = false; Repo.setViewMode(sel?.id, 0) }
                        ViewToggle(Icons.Filled.ViewColumn, mode == 3) { Repo.columnsView = true }
                        ViewToggle(Icons.Filled.PhotoLibrary, mode == 2) { Repo.columnsView = false; Repo.setViewMode(sel?.id, 2) }
                    }
                }
            }
            }
            // ---- Content
            // Entering a folder: the new list fades in while growing slightly (back: shrinking), like Google Drive.
            val enter = remember { androidx.compose.animation.core.Animatable(1f) }
            var enterFrom by remember { mutableFloatStateOf(1f) }
            var prevDepth by remember { mutableIntStateOf(0) }
            LaunchedEffect(sel?.id) {
                val depth = if (sel == null) 0 else Repo.pathFolders(sel).size
                enterFrom = if (depth >= prevDepth) 0.93f else 1.06f
                prevDepth = depth
                enter.snapTo(0f)
                enter.animateTo(1f, tween(320, easing = androidx.compose.animation.core.FastOutSlowInEasing))
            }
            val ptr = rememberPullToRefreshState()
            val refreshing = Repo.loading || Repo.scanning
            PullToRefreshBox(isRefreshing = refreshing, state = ptr, indicator = {
                GlassRefresh(ptr, refreshing, listTop + 4.dp, local)
            }, onRefresh = { if (sel != null) Repo.reload() else scope.launch { Repo.scanFolders() } },
                // clipped: the floating bar slides out of sight at the top edge instead of over the tabs
                modifier = Modifier.weight(1f).fillMaxWidth().clipToBounds().graphicsLayer {
                    if (mode == 3) { alpha = 0.4f + 0.6f * enter.value; translationX = (1f - enter.value) * (if (enterFrom < 1f) 1f else -1f) * size.width * 0.35f }   // columns: deeper slides in from the right
                    else { alpha = enter.value; scaleX = enterFrom + (1f - enterFrom) * enter.value; scaleY = scaleX } }) {
                Box(Modifier.fillMaxSize().glassSource(local)) {
                androidx.compose.animation.Crossfade(mode, animationSpec = tween(220), label = "view") { g ->
                if (g == 0 || g == 3) {
                    // columns: the folder above stays visible at the left (a narrow strip), the open folder fills the rest; a swipe to the right goes back
                    val colDrag = remember { androidx.compose.animation.core.Animatable(0f) }
                    val dragScope = rememberCoroutineScope()
                    val dens = androidx.compose.ui.platform.LocalDensity.current
                    val canUp = g == 3 && sel != null && !sel.isSaved
                    // (swiping a row moves or deletes it, like in the list; back: the strip at the left – tap or swipe it – or Android's back)
                    Row(Modifier.fillMaxSize().graphicsLayer { translationX = colDrag.value }) {
                    if (canUp) ColumnsParent(sel!!, listTop, bottomPad)
                    Box(Modifier.weight(1f).fillMaxHeight()) {
                    ReportFits(listState)
                    LazyColumn(Modifier.fillMaxSize().fadeTop(), state = listState, contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = listTop, bottom = 72.dp + bottomPad), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        val total = subfolders.size + entries.size
                        val bounce = Modifier
                        item(key = "header") { Column { header() } }
                        if (DragDrop.active && DragDrop.lifted && sel != null && !sel.isSaved && sel.id != Repo.trashChatId()) item(key = "dragUp") {
                            val up = Repo.parent(sel.id)?.let { id -> Repo.folders.firstOrNull { it.id == id } } ?: Repo.savedFolder()
                            if (up != null) {
                                val hot = DragDrop.hover == up.id
                                Row(Modifier.animateItem(fadeInSpec = tween(200), placementSpec = spring(Spring.DampingRatioMediumBouncy, Spring.StiffnessMediumLow)).fillMaxWidth().padding(vertical = 4.dp).dropTarget(up.id)
                                    .clip(RoundedCornerShape(18.dp)).background(if (hot) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.6f))
                                    .border(if (hot) 2.dp else 1.dp, if (hot) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(18.dp))
                                    .padding(horizontal = 16.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Icon(Icons.AutoMirrored.Filled.ArrowBack, null, Modifier.size(22.dp))
                                    Spacer(Modifier.width(12.dp))
                                    Column {
                                        Text(tr("Zurück"), style = MaterialTheme.typography.titleMedium)
                                        Text(tr("hierher ziehen: {0}", if (up.isSaved) tr("Meine Dateien") else up.title), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                            }
                        }
                        val folderRow: @Composable androidx.compose.foundation.lazy.LazyItemScope.(Int, Folder) -> Unit = { i, f ->
                            Box(Modifier.animateItem(fadeInSpec = tween(200), placementSpec = spring(Spring.DampingRatioMediumBouncy, Spring.StiffnessMediumLow), fadeOutSpec = tween(160)).dropTarget(f.id).dragRow("f${f.id}", if (i == 0) 22f else 4f, if (i == total - 1) 22f else 4f).then(if (f.id in DragDrop.goneFolders) Modifier.graphicsLayer { alpha = 0.3f } else Modifier)
                                .then(if (DragDrop.hover == f.id) Modifier.border(2.dp, MaterialTheme.colorScheme.primary, rowShape(i, total)) else Modifier)) {
                                CompositionLocalProvider(LocalRowShape provides rowShape(i, total)) { FolderCard(f, onOpen = { if (selMode) toggleF(f) else Repo.select(f) }, onDialog = { dialog = it }, picked = if (selMode) "f${f.id}" in picked else null, onSelect = { if (!f.isSaved && Repo.trashChatId() != f.id) { if (selMode) toggleF(f) else { selMode = true; picked.add("f${f.id}") }; startDrag(null, f) } }, onMore = if (f.isSaved || Repo.trashChatId() == f.id) null else { { sheet = ActSheet(emptyList(), listOf(f), false) } }) }
                            }
                        }
                        val itemRow: @Composable androidx.compose.foundation.lazy.LazyItemScope.(Int, Item) -> Unit = { j, item ->
                            Box(Modifier.animateItem(fadeInSpec = tween(200), placementSpec = spring(Spring.DampingRatioMediumBouncy, Spring.StiffnessMediumLow), fadeOutSpec = tween(160)).then(if (item.chatId == Repo.trashChatId() && !inTrashView) Modifier.graphicsLayer { alpha = 0.42f } else Modifier).then(if (item.id in DragDrop.goneItems) Modifier.graphicsLayer { alpha = 0.3f } else Modifier).dragRow("i${item.id}", if (j == 0) 22f else 4f, if (j == total - 1) 22f else 4f)) {
                                CompositionLocalProvider(LocalRowShape provides rowShape(j, total)) {
                                    ItemCard(item, onOpen = { open(item) }, onDialog = { dialog = it }, picked = if (selMode) item.id in picked else null, onSelect = { selMode = true; if (item.id !in picked) picked.add(item.id); startDrag(item, null) }, onEdit = { Repo.startCompose(listOf(item)) }, onMore = { sheet = ActSheet(listOf(item), emptyList(), false) })
                                }
                            }
                        }
                        if (mixed != null) itemsIndexed(mixed, key = { _, x -> x.first?.let { "f${it.id}" } ?: "i${x.second!!.id}" }) { k, x -> x.first?.let { folderRow(k, it) } ?: itemRow(k, x.second!!) }
                        else {
                            itemsIndexed(subfolders, key = { _, f -> "f${f.id}" }) { i, f -> folderRow(i, f) }
                            // what is coming into this folder right now (from the web or from the phone): a row with a ring around its icon
                            items(incomingJobs, key = { "pj" + System.identityHashCode(it) }) { pj ->
                                Box(Modifier.animateItem().padding(vertical = 1.dp)) { PendingRow(pj.name, pj.symbol, pj.frac.takeIf { it > 0f }, pj.phase,
                                    onOpen = pj.localPath?.takeIf { java.io.File(it).isFile }?.let { p -> { openFile(ctx, p, android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(pj.name.substringAfterLast('.', "").lowercase())) } }) { Repo.cancelPack(pj) } }
                            }
                            items(incomingUploads, key = { "up${it.id}" }) { u ->
                                val f = if (u.size > 0) (u.uploaded.toFloat() / u.size).coerceIn(0f, 1f) else 0f
                                // it is on the phone already: a tap opens it while it is still being sent
                                Box(Modifier.animateItem().padding(vertical = 1.dp)) { PendingRow(u.name, symbolOfName(u.name), f.takeIf { it > 0f }, tr("Wird hochgeladen · {0} %", (f * 100).toInt()),
                                    onOpen = u.path?.takeIf { java.io.File(it).isFile }?.let { p -> { openFile(ctx, p, android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(u.name.substringAfterLast('.', "").lowercase())) } }) { Repo.cancelUpload(u) } }
                            }
                            // runs of files that differ only in a number (slide_1 … slide_6) are one row, opened with a tap
                            val runs = itemRuns(entries, openRuns.toSet(), null)
                            items(runs, key = { r -> if (r is Int) "i${entries[r].id}" else (r as FileGroup).key }) { r ->
                                if (r is FileGroup) {
                                    val its = r.idx.map { entries[it] }
                                    Box(Modifier.animateItem(fadeInSpec = tween(200), placementSpec = spring(Spring.DampingRatioMediumBouncy, Spring.StiffnessMediumLow), fadeOutSpec = tween(160)).dragRow(r.key)) {
                                        CompositionLocalProvider(LocalRowShape provides rowShape(subfolders.size + r.idx.first(), total)) {
                                            ItemGroupRow(r, its, open = r.key in openRuns, picked = if (selMode) its.all { it.id in picked } else null,
                                                onToggle = { if (selMode) { val all = its.all { it.id in picked }; its.forEach { x -> if (all) picked.remove(x.id) else if (x.id !in picked) picked.add(x.id) } }
                                                             else if (r.key in openRuns) openRuns.remove(r.key) else openRuns.add(r.key) },
                                                // holding the pile picks all of its files and lifts them together (drag them anywhere)
                                                onLong = { selMode = true; its.forEach { x -> if (x.id !in picked) picked.add(x.id) }; startDrag(its.first(), null, r.key) },
                                                onMore = { sheet = ActSheet(its, emptyList(), false) },
                                                onMove = { if (!inTrashView) dialog = Dialog2.MoveItems(its) }, onDelete = { dialog = Dialog2.DeleteItems(its) })
                                        }
                                    }
                                } else itemRow(subfolders.size + (r as Int), entries[r])
                            }
                        }
                    }
                    }
                    }
                } else {
                    ReportFits(gridState)
                    LazyVerticalGrid(GridCells.Fixed(3), Modifier.fillMaxSize().fadeTop(), state = gridState, contentPadding = PaddingValues(start = 2.dp, end = 2.dp, top = listTop, bottom = 72.dp + bottomPad),
                        horizontalArrangement = Arrangement.spacedBy(2.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        item(key = "header", span = { androidx.compose.foundation.lazy.grid.GridItemSpan(maxLineSpan) }) { Box(Modifier.padding(horizontal = 10.dp)) { Column { header() } } }
                        items(subfolders, key = { "f${it.id}" }, span = { androidx.compose.foundation.lazy.grid.GridItemSpan(maxLineSpan) }) { f ->
                            Box(Modifier.padding(horizontal = 10.dp, vertical = 2.dp)) { FolderGridCard(f, if (selMode) "f${f.id}" in picked else null, { if (!f.isSaved && Repo.trashChatId() != f.id) { if (selMode) toggleF(f) else { selMode = true; picked.add("f${f.id}") } } }) { if (selMode) toggleF(f) else Repo.select(f) } }
                        }
                        items(entries, key = { "i${it.id}" }) { item -> ItemGalleryCard(item, if (selMode) item.id in picked else null, { selMode = true; picked.add(item.id) }) { open(item) } }
                    }
                }
                }
                }
                // the search / path bar floats over the top of the list: it slides away while you scroll down and comes back as soon as you
                // scroll up (like the bar at the bottom) – the list itself never moves
                if (!selMode && showBar) {
                    val hide = Tabs.railHidden && !searching && Repo.searchText.isEmpty()
                    val dens = androidx.compose.ui.platform.LocalDensity.current
                    val bg = MaterialTheme.colorScheme.surfaceContainer
                    val barShift by androidx.compose.animation.core.animateFloatAsState(if (hide) -(barH + with(dens) { (dockPad + 8.dp).toPx() }) else 0f,
                        androidx.compose.animation.core.spring(stiffness = androidx.compose.animation.core.Spring.StiffnessMediumLow), label = "bar")
                    // liquid glass, like the tabs above it: the list shows through while it runs on underneath
                    Box(Modifier.align(Alignment.TopCenter).padding(top = dockPad).fillMaxWidth().onGloballyPositioned { barH = it.size.height }.graphicsLayer { translationY = barShift; alpha = (1f + barShift / (barH.coerceAtLeast(1) * 1.2f)).coerceIn(0f, 1f) }
                        .padding(start = 10.dp, end = 10.dp)) { Box(Modifier.fillMaxWidth().glass(local, 26.dp)) { topBar() } }
                }
                if (!Repo.loading && !Repo.scanning && subfolders.isEmpty() && entries.isEmpty() && sel != null) Text(tr("Keine Einträge"), Modifier.align(Alignment.Center), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (drawer) {
            BackHandler { drawer = false }
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.4f)).clickable { drawer = false })
            Surface(Modifier.fillMaxHeight().width(300.dp), color = MaterialTheme.colorScheme.surface, shape = RoundedCornerShape(topEnd = 24.dp, bottomEnd = 24.dp)) {
                Column(Modifier.padding(12.dp)) {
                    Spacer(Modifier.height(16.dp))
                    NavigationDrawerItem(label = { Text(tr("Meine Dateien")) }, icon = { Icon(Icons.Filled.Folder, null) },
                        badge = { Repo.allBytes()?.let { Text(Repo.formatSize(it), style = MaterialTheme.typography.labelMedium) } }, selected = sel?.isSaved == true, onClick = { drawer = false; Repo.trashReturn = null; Repo.savedFolder()?.let { Repo.select(it) } })
                    if (Repo.trashChatId() != null) NavigationDrawerItem(label = { Text(tr("Papierkorb")) }, icon = { Icon(Icons.Filled.Delete, null) },
                        badge = { Repo.trashBytes()?.let { Text(Repo.formatSize(it), style = MaterialTheme.typography.labelMedium) } }, selected = sel?.id == Repo.trashChatId(), onClick = { drawer = false; Repo.openTrash() })
                    NavigationDrawerItem(label = { Text(tr("Ausgeblendete Ordner") + if (Repo.hidden.isNotEmpty()) " (${Repo.hidden.size})" else "") }, icon = { Icon(Icons.Filled.VisibilityOff, null) }, selected = false, onClick = { drawer = false; showHidden = true })
                    HorizontalDivider(Modifier.padding(vertical = 8.dp))
                    val logCtx = LocalContext.current
                    NavigationDrawerItem(label = { Text(tr("Protokoll als Datei teilen")) }, icon = { Icon(Icons.Filled.Share, null) }, selected = false, onClick = { drawer = false; Repo.logFileForSharing()?.let { shareItems(logCtx, listOf(it to "text/plain"), emptyList()) } })
                    NavigationDrawerItem(label = { Text(tr("Handy-Ordner synchronisieren")) }, icon = {
                        // a folder with the sync arrows on it
                        Box { Icon(Icons.Filled.Folder, null); Icon(Icons.Filled.Sync, null, Modifier.size(13.dp).align(Alignment.BottomEnd).offset(x = 3.dp, y = 3.dp).background(MaterialTheme.colorScheme.surface, androidx.compose.foundation.shape.CircleShape)) }
                    }, selected = false, onClick = { drawer = false; showPhoneSync = true })
                    NavigationDrawerItem(label = { Text(tr("Tutorial")) }, icon = { Icon(Icons.Filled.School, null) }, selected = false, onClick = { drawer = false; Repo.tutorialOpen = true })
                    NavigationDrawerItem(label = { Text(tr("Einstellungen")) }, icon = { Icon(Icons.Filled.Settings, null) }, selected = false, onClick = { drawer = false; settingsPage = "settings" })
                }
            }
        }
        settingsPage?.let { SettingsOverlay(it) { p -> settingsPage = p } }
        // ---- global progress line: something is loading
        // One look for everything that works: thin line on top + a label pill at the bottom (like the Mac app).
        // A file download that is visible in the list shows its progress under the file name instead.
        var showDownloads by remember { mutableStateOf(false) }
        val dl = Repo.fileFractions
        val shownInList = dl.isNotEmpty() && Repo.items.any { it.mainFileId in dl.keys }
        val zd = Repo.zipDl?.takeIf { !it.finished }
        val busyLabel: String? = when {
            zd != null -> zd.phase
            ZipOpt.working != null -> ZipOpt.status ?: tr("Optimiere ZIP …")
            dl.isNotEmpty() && !shownInList -> tr("Lädt Datei · {0} %", (dl.values.sum() / dl.size * 100).toInt())
            Repo.loading || Repo.scanning -> tr("Lädt …")
            else -> null
        }
        val busyFraction: Float? = when {
            zd != null -> zd.fraction
            ZipOpt.working != null -> ZipOpt.fraction
            dl.isNotEmpty() && !shownInList -> dl.values.sum() / dl.size
            else -> null
        }
        if (busyLabel != null) {
            if (busyFraction != null) LinearProgressIndicator(progress = { busyFraction }, Modifier.align(Alignment.TopCenter).fillMaxWidth().height(3.dp))
            else LinearProgressIndicator(Modifier.align(Alignment.TopCenter).fillMaxWidth().height(3.dp))
            // a tap on "Lädt Datei …" shows what is loading, where, how fast – and stops it
            val canOpen = Repo.dlStats.isNotEmpty()
            Text(busyLabel, Modifier.align(Alignment.BottomCenter).padding(start = 16.dp, end = 16.dp, bottom = 24.dp + Chrome.bottomNow).clip(RoundedCornerShape(50)).background(MaterialTheme.colorScheme.surfaceContainerHigh)
                .then(if (canOpen) Modifier.clickable { showDownloads = true } else Modifier).padding(horizontal = 12.dp, vertical = 5.dp), style = MaterialTheme.typography.labelMedium, maxLines = 1)
        }
        if (showDownloads) DownloadsSheet { showDownloads = false }
        // ---- FAB
        // a folder you may only look at has no plus button
        if (!drawer && settingsPage == null && !Repo.isReadOnly(sel?.id)) {
            BackHandler(enabled = plusMenu) { plusMenu = false }
            // the plus menu closes by itself: tap beside it, scroll, open something else, leave the app
            if (plusMenu) Box(Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { plusMenu = false } })
            LaunchedEffect(listState.isScrollInProgress, gridState.isScrollInProgress) { if (listState.isScrollInProgress || gridState.isScrollInProgress) plusMenu = false }
            LaunchedEffect(sel?.id, viewer, post, dialog, Repo.composing, Repo.playing) { plusMenu = false }
            val lifeOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
            DisposableEffect(lifeOwner) {
                val ob = androidx.lifecycle.LifecycleEventObserver { _, e -> if (e == androidx.lifecycle.Lifecycle.Event.ON_PAUSE) plusMenu = false }
                lifeOwner.lifecycle.addObserver(ob); onDispose { lifeOwner.lifecycle.removeObserver(ob) }
            }
            // the plus button and its menu: one glass card with all entries (instead of single floating pills)
            Column(Modifier.align(Alignment.BottomEnd).padding(start = 8.dp, end = 12.dp, top = 8.dp, bottom = 12.dp + Chrome.bottomNow),
                horizontalAlignment = Alignment.End) {
                androidx.compose.animation.AnimatedVisibility(plusMenu,
                    enter = fadeIn(tween(140)) + androidx.compose.animation.scaleIn(tween(160, easing = androidx.compose.animation.core.FastOutSlowInEasing), initialScale = 0.92f, transformOrigin = androidx.compose.ui.graphics.TransformOrigin(1f, 1f)),
                    exit = fadeOut(tween(110)) + androidx.compose.animation.scaleOut(tween(110), targetScale = 0.95f, transformOrigin = androidx.compose.ui.graphics.TransformOrigin(1f, 1f))) {
                    // two groups, each opens its choices right here in the card (only one open at a time);
                    // a group with a single choice does it at once
                    val webLink = { (ctx.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager)?.primaryClip?.getItemAt(0)?.text?.toString() }
                    val groups = listOf(
                        Triple(Icons.Filled.CloudUpload, tr("Hochladen"), listOfNotNull(
                            if (sel != null) Triple(Icons.Filled.Description, tr("Dateien")) { picker.launch(arrayOf("*/*")) } else null,   // files only inside a folder (as before)
                            Triple(Icons.Filled.Folder, tr("Ordner")) { treePicker.launch(null) },
                            Triple(Icons.Filled.Language, "Web") { WebImport.open(webLink()) })),
                        Triple(Icons.Filled.AddCircleOutline, tr("Erstellen"), listOfNotNull(
                            if (sel != null) Triple(Icons.Filled.EditNote, tr("Dokument")) { Repo.newDocument() } else null,
                            Triple(Icons.Filled.CreateNewFolder, tr("Ordner")) { dialog = Dialog2.NewFolder(sel?.id) })))
                    var openGroup by remember { mutableStateOf<String?>(null) }
                    Column(Modifier.padding(bottom = 12.dp).width(236.dp).glass(local, 24.dp, shadow = 12.dp).padding(vertical = 6.dp)) {
                        groups.forEach { (icon, label, choices) ->
                            val single = choices.size == 1
                            val open = openGroup == label && !single
                            Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp).clip(RoundedCornerShape(18.dp)).clickable {
                                    if (single) { plusMenu = false; choices[0].third() } else openGroup = if (open) null else label
                                }.padding(horizontal = 12.dp, vertical = 11.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                Icon(icon, null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.primary)
                                Spacer(Modifier.width(14.dp))
                                Text(if (single) "${label}: ${choices[0].second}" else label, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface, maxLines = 1)
                                if (!single) Icon(if (open) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            androidx.compose.animation.AnimatedVisibility(open, enter = expandVertically(tween(150)) + fadeIn(tween(150)), exit = shrinkVertically(tween(120)) + fadeOut(tween(120))) {
                                Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 2.dp, bottom = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    choices.forEach { (ic, t, go) ->
                                        Column(Modifier.weight(1f).clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.8f)).clickable { plusMenu = false; go() }.padding(vertical = 8.dp),
                                            horizontalAlignment = Alignment.CenterHorizontally) {
                                            Icon(ic, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSecondaryContainer)
                                            Spacer(Modifier.height(3.dp))
                                            Text(t, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSecondaryContainer, maxLines = 1)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                // a round glass button, like the tabs and the bars
                val turn by androidx.compose.animation.core.animateFloatAsState(if (plusMenu) 45f else 0f, tween(160), label = "plus")
                Box(Modifier.size(60.dp).glass(local, 30.dp).clickable { plusMenu = !plusMenu }, contentAlignment = Alignment.Center) {
                    Icon(Icons.Filled.Add, if (plusMenu) tr("Schließen") else tr("Neu"), Modifier.size(28.dp).rotate(turn), tint = MaterialTheme.colorScheme.primary)
                }
            }
        }
        if (!Repo.tutorialOpen) Repo.composing?.let { EnterFade { Box(Modifier.fillMaxSize()) { ComposerScreen(it) } } }
        viewer?.let { v -> if (viewables.isNotEmpty()) EnterFade { FileViewer(viewables, v, onEdit = { p -> viewer = null; Repo.startCompose(listOf(p)) }) { viewer = null } } }
        Repo.playing?.let { EnterFade { PlayerOverlay(it) { Repo.playing = null } } }
        if (showPhoneSync || PhoneSync.plan != null) PhoneSyncDialog(onAdd = { syncPicker.launch(null) }) { showPhoneSync = false }
        // after a restore: where it landed, and a way to go there
        Repo.restoredNote?.let { n ->
            LaunchedEffect(n) { kotlinx.coroutines.delay(8000); if (Repo.restoredNote === n) Repo.restoredNote = null }
            Surface(Modifier.align(Alignment.BottomCenter).padding(bottom = 104.dp, start = 16.dp, end = 16.dp), shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.inverseSurface, shadowElevation = 6.dp) {
                Row(Modifier.padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(n.text, color = MaterialTheme.colorScheme.inverseOnSurface, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f, fill = false).padding(vertical = 8.dp))
                    TextButton({ Repo.restoredNote = null; Repo.trashReturn = null; Repo.select(n.target) }) { Text(tr("Öffnen"), color = MaterialTheme.colorScheme.inversePrimary) }
                }
            }
        }
        // keep the screen on while a ZIP is being worked on (the app must stay open and awake)
        val actv = androidx.compose.ui.platform.LocalContext.current as? android.app.Activity
        val awake = ZipOpt.working != null
        DisposableEffect(awake) {
            if (awake) actv?.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            onDispose { actv?.window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
        }
        // ZIP hint at the bottom left, like on the Mac: "N nicht optimierte ZIP-Dateien"
        LaunchedEffect(Repo.chats.size > 0) { if (Repo.chats.isNotEmpty() && ZipOpt.candidates.isEmpty() && !ZipOpt.scanning) { kotlinx.coroutines.delay(4000); ZipOpt.scan(); ZipOpt.indexAll() } }
        val zipTodo = ZipOpt.candidates.count { it.id !in ZipOpt.finished }
        if (ZipOpt.working == null && (ZipOpt.scanning || zipTodo > 0)) {
            Surface(Modifier.align(Alignment.BottomStart).padding(start = 12.dp, bottom = 10.dp).clickable { settingsPage = "zip" }, shape = RoundedCornerShape(50), color = MaterialTheme.colorScheme.surfaceContainerHigh, shadowElevation = 2.dp) {
                Row(Modifier.padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (ZipOpt.scanning && zipTodo == 0) CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp) else Icon(Icons.Filled.FolderZip, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.width(8.dp))
                    Text(if (zipTodo == 0) tr("Prüfe ZIP-Dateien …") else tr("{0} nicht optimierte ZIP-{1}", zipTodo, if (zipTodo == 1) tr("Datei") else tr("Dateien")), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                }
            }
        }
        Repo.bigAsk?.let { a ->
            fun gb(x: Long) = Repo.formatSize(x)
            val mins = (a.download / (5L * 1024 * 1024) / 60).coerceAtLeast(1)
            GlassAlertDialog(onDismissRequest = { a.result.complete(false) },
                title = { Text(if (a.blocked) tr("Nicht genug Speicherplatz") else if (a.repack) tr("ZIP neu verpacken?") else tr("Große Datei laden?")) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (a.blocked) {
                            Text(tr("Dafür müssen {0} geladen und {1} gespeichert werden. Auf dem Gerät sind aber nur {2} frei.", gb(a.download), gb(a.write), gb(a.free)))
                            Text(tr("Bitte schaffe Platz (zum Beispiel Cache leeren in den Einstellungen) und versuche es noch einmal."))
                        } else if (a.repack) {
                            val secs = a.download / (5L * 1024 * 1024) + a.download / (20L * 1024 * 1024) + a.download / (3L * 1024 * 1024)
                            val t = if (secs < 3600) "${(secs / 60).coerceAtLeast(1)} Min." else "${secs / 3600} Std. ${(secs % 3600) / 60} Min."
                            Text(tr("Diese ZIP wird neu verpackt: {0} laden, entpacken, neu packen und wieder hochladen. Das dauert länger, grob {1} (bei durchschnittlicher Verbindung).", gb(a.download), t))
                            Text(tr("Die alten Dateien kommen erst in den Papierkorb, wenn alles neu hochgeladen ist (30 Tage wiederherstellbar). Alle Zwischendateien (bis zu {0}) werden danach automatisch gelöscht, der Platz wird wieder frei. Frei auf dem Gerät: {1}.", gb(a.download + a.write), gb(a.free)))
                            Text(tr("Bitte lass die App geöffnet. Der Bildschirm bleibt dabei an (er darf dunkler werden). Schließt du die App, wird abgebrochen und alles bleibt wie vorher."), fontWeight = androidx.compose.ui.text.font.FontWeight.Medium)
                        } else {
                            Text(tr("Es werden {0} aus Telegram geladen. Bei etwa 5 MB/s dauert das grob {1} Min.; bei langsamer Verbindung länger.", gb(a.download), mins))
                            Text(tr("Frei auf dem Gerät: {0}. Das Cache-Limit ({1}) gilt dafür nicht: Die geladenen Teile liegen nur für diese Aktion auf dem Gerät und werden danach automatisch gelöscht, der Platz wird wieder frei. Es bleiben nur die entpackten Dateien in „Downloads“.", gb(a.free), CacheSettings.sizeOptions.firstOrNull { it.second == CacheSettings.maxSize }?.first ?: "—"))
                            Text(tr("Bitte lass die App geöffnet und schließe sie nicht, bis es fertig ist."), fontWeight = androidx.compose.ui.text.font.FontWeight.Medium)
                        }
                    }
                },
                confirmButton = { if (!a.blocked) TextButton({ a.result.complete(true) }) { Text(if (a.repack) tr("Starten") else tr("Laden")) } else TextButton({ a.result.complete(false) }) { Text("OK") } },
                dismissButton = { if (!a.blocked) TextButton({ a.result.complete(false) }) { Text(tr("Abbrechen")) } })
        }
        Repo.treeStatus?.let { Surface(Modifier.align(Alignment.BottomCenter).padding(bottom = 96.dp + Chrome.bottomNow, start = 16.dp, end = 16.dp), shape = RoundedCornerShape(50), color = MaterialTheme.colorScheme.inverseSurface) { Text(it, color = MaterialTheme.colorScheme.inverseOnSurface, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.labelLarge) } }
        Repo.pendingTree?.let { p ->
            val eta = (p.channels - 1).coerceAtLeast(0) * Repo.CHANNEL_SPACING_S
            GlassAlertDialog(onDismissRequest = { Repo.cancelTree() },
                title = { Text(tr("Ordner „{0}“ hochladen?", p.root.name)) },
                text = { Text(tr("{0} Dateien in {1} Ordnern (jeder Ordner wird ein eigener Telegram-Kanal). Heute können noch {2} Kanäle sicher angelegt werden. Zwischen zwei Kanälen wartet die App {3} s", p.files, p.channels, Repo.channelsLeftToday(), Repo.CHANNEL_SPACING_S) + (if (eta > 0) tr(" – ca. {0} min nur dafür.", eta / 60) else ".") + tr(" Die App muss dabei geöffnet bleiben.")) },
                confirmButton = { TextButton({ Repo.runFolderUpload() }) { Text(tr("Hochladen")) } },
                dismissButton = { TextButton({ Repo.cancelTree() }) { Text(tr("Abbrechen")) } })
        }
        Repo.error?.let { Snackbar(Modifier.align(Alignment.BottomCenter).padding(start = 16.dp, end = 16.dp, bottom = 16.dp + Chrome.bottomNow), action = { TextButton({ Repo.error = null }) { Text("OK") } }) { Text(it) } }
    }

    dialog?.let { d -> Dialogs(d) { dialog = null } }
    Repo.pendingShare?.let { sh ->
        PickFolder(if (sh.uris.isNotEmpty()) tr("{0} {1} speichern in…", sh.uris.size, if (sh.uris.size == 1) tr("Datei") else tr("Dateien")) else tr("Text speichern in…"),
            Repo.moveTargets(setOfNotNull(Repo.trashChatId())), false, { Repo.pendingShare = null }, tr("Hier speichern")) { id ->
            if (id != null) { if (sh.uris.isNotEmpty()) Repo.upload(sh.uris, id) else sh.text?.let { Repo.sendText(id, it) } }
        }
    }
}

/** Columns: the folder above, as a narrow strip at the left (about 15 %): half of each icon and the start of each name show.
 *  The open folder is marked; a tap on another folder opens it, a tap elsewhere or a swipe to the right goes one level up.
 *  Its folders take dropped files like everywhere. */
@Composable
private fun ColumnsParent(sel: Folder, top: androidx.compose.ui.unit.Dp, bottom: androidx.compose.ui.unit.Dp) {
    val cs = MaterialTheme.colorScheme
    val parentId = Repo.parent(sel.id) ?: Repo.savedFolder()?.id ?: return
    val parent = Repo.folders.firstOrNull { it.id == parentId } ?: return
    // exactly the folders the normal view shows there (no deleted or hidden ones), in the same order (pinned first)
    val subs = (if (parent.isSaved) Repo.visibleChildren(parentId) + Repo.visibleChildren(null).filter { !it.isSaved && it.id != Repo.trashChatId() && it.id != parentId && Repo.visibleChildren(parentId).none { c -> c.id == it.id } }
        else Repo.visibleChildren(parentId)).sortedBy { Repo.pinIndex("f${it.id}") }
    val files by produceState(Repo.previewCached(parentId) ?: emptyList(), parentId) { value = runCatching { Repo.previewItems(parentId) }.getOrDefault(value) }
    val w = (androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp * 0.15f).dp
    val state = androidx.compose.foundation.lazy.rememberLazyListState()
    LaunchedEffect(parentId, sel.id) { subs.indexOfFirst { it.id == sel.id }.takeIf { it > 2 }?.let { state.scrollToItem(it - 2) } }
    val dens = androidx.compose.ui.platform.LocalDensity.current
    Box(Modifier.width(w).fillMaxHeight().clipToBounds().background(cs.surfaceContainerHighest.copy(alpha = 0.5f))
        .pointerInput(sel.id) { var sum = 0f; detectHorizontalDragGestures(onDragStart = { sum = 0f }, onDragEnd = { if (sum > with(dens) { 32.dp.toPx() }) Repo.up() }) { ch, dx -> ch.consume(); sum += dx } }
        .clickable(indication = null, interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }) { Repo.up() }) {
        LazyColumn(Modifier.fillMaxSize(), state = state, contentPadding = PaddingValues(top = top, bottom = 72.dp + bottom), userScrollEnabled = true) {
            items(subs, key = { "pf${it.id}" }) { f ->
                val on = f.id == sel.id
                Row(Modifier.requiredWidth(220.dp).offset(x = 110.dp - w / 2 - 20.dp).padding(vertical = 2.dp).dropTarget(f.id).clip(RoundedCornerShape(12.dp))
                    .background(if (on) cs.secondaryContainer else if (DragDrop.hover == f.id) cs.primaryContainer else Color.Transparent).clickable { Repo.select(f) }
                    .padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Spacer(Modifier.width(0.dp))
                    FolderIcon(f, 40)
                    Spacer(Modifier.width(8.dp))
                    Text(f.title, maxLines = 1, style = MaterialTheme.typography.bodyMedium, color = if (on) cs.onSecondaryContainer else cs.onSurface)
                }
            }
            items(files.take(60), key = { "pi${it.id}" }) { it2 ->
                Row(Modifier.requiredWidth(220.dp).offset(x = 110.dp - w / 2 - 20.dp).padding(vertical = 2.dp).padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    FileTile(it2, 40)
                    Spacer(Modifier.width(8.dp))
                    Text(it2.title, maxLines = 1, style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant)
                }
            }
        }
        // a soft edge towards the open folder
        Box(Modifier.align(Alignment.CenterEnd).width(6.dp).fillMaxHeight().background(androidx.compose.ui.graphics.Brush.horizontalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.08f)))))
    }
}

@Composable
fun ViewToggle(icon: androidx.compose.ui.graphics.vector.ImageVector, active: Boolean, onClick: () -> Unit) {
    Box(Modifier.background(if (active) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerHighest).clickable(onClick = onClick)
        .padding(horizontal = 18.dp, vertical = 10.dp)) { Icon(icon, null, Modifier.size(22.dp)) }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun CardRow(onClick: () -> Unit, onLongClick: (() -> Unit)? = null, leading: @Composable () -> Unit, title: String, sub: String, menu: (@Composable ColumnScope.(close: () -> Unit) -> Unit)? = null, trailing: String? = null, action: (@Composable () -> Unit)? = null, pinned: Boolean = false, onMore: (() -> Unit)? = null) {
    var open by remember { mutableStateOf(false) }
    val rs = LocalRowShape.current
    Surface(Modifier.fillMaxWidth().clip(rs).combinedClickable(onClick = onClick, onLongClick = onLongClick).grain(0.40f, title.hashCode()), shape = rs, color = cardColor()) {
        Row(Modifier.padding(start = 10.dp, top = 8.dp, bottom = 8.dp, end = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            leading()
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                // e-ink look: the ink density varies a little across the letters (barely noticeable)
                val inkTitle = inkBrushOf(MaterialTheme.colorScheme.onSurface); val inkSub = inkBrushOf(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f))
                Text(title, style = MaterialTheme.typography.titleMedium.copy(brush = inkTitle), maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (sub.isNotEmpty()) Text(sub, style = MaterialTheme.typography.bodySmall.copy(brush = inkSub), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (pinned) Icon(Icons.Filled.PushPin, tr("Angepinnt"), Modifier.padding(start = 6.dp).size(16.dp).rotate(35f), tint = MaterialTheme.colorScheme.primary)
            action?.invoke()
            if (trailing != null) Text(trailing, color = Color(0xFFD93025), style = MaterialTheme.typography.labelLarge, maxLines = 1, modifier = Modifier.padding(start = 8.dp))
            if (onMore != null) Box(Modifier.size(40.dp).clip(CircleShape).clickable(onClick = onMore), contentAlignment = Alignment.Center) {
                Icon(Icons.Filled.MoreVert, tr("Aktionen"), Modifier.size(22.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            } else if (menu != null) Box {
                IconButton({ open = true }) { Icon(Icons.Filled.MoreVert, tr("Mehr")) }
                GlassDropdownMenu(open, { open = false }) { menu { open = false } }
            } else Spacer(Modifier.width(12.dp))
        }
    }
}

@Composable
fun FolderIcon(f: Folder, size: Int = 44) {
    val shared = f.id in Repo.sharedIds
    if (!f.isSaved && Repo.trashChatId() != f.id) {
        Box(Modifier.size(size.dp)) {
            PaperFolder(folderColor(f.id), size.dp, age = ageOf(Repo.folderLast[f.id]), seed = f.id)
            if (size >= 32 && Offline.folderOn(f.id)) OfflineBadge(2, Modifier.align(Alignment.BottomEnd).offset(x = 3.dp, y = 3.dp))
            if (shared) Icon(Icons.Filled.Person, tr("Geteilt"), Modifier.align(Alignment.BottomEnd).padding(end = (size * 0.07f).dp, bottom = (size * 0.14f).dp).size((size * 0.4f).dp), tint = Color.White.copy(alpha = 0.92f))
        }
        return
    }
    Icon(if (f.isSaved) Icons.Filled.Bookmark else if (Repo.trashChatId() == f.id) Icons.Filled.Delete else if (shared) Icons.Filled.FolderShared else Icons.Filled.Folder, null,
        Modifier.size(size.dp).padding(2.dp), tint = if (f.isSaved) Color(0xFFFDD663) else folderColor(f.id))
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FolderCard(f: Folder, onOpen: () -> Unit, onDialog: (Dialog2) -> Unit, picked: Boolean?, onSelect: () -> Unit, onMore: (() -> Unit)? = null) {
    BounceSwipe(enabled = picked == null && !f.isSaved && Repo.trashChatId() != f.id, onMove = { if (f.id in Repo.trashedFolders) Repo.restoreFolder(f) else onDialog(Dialog2.MoveFolder(f)) }, onDelete = { if (f.id in Repo.trashedFolders) onDialog(Dialog2.DeleteFolder(f)) else onDialog(Dialog2.TrashFolders(listOf(f), emptyList()) {}) },
        moveIcon = if (f.id in Repo.trashedFolders) Icons.Filled.Restore else Icons.Filled.DriveFileMove) {
        val faded = Repo.offlineNow && !f.isSaved && !Offline.hasAny(f.id)
        Box(Modifier.graphicsLayer { alpha = if (faded) 0.42f else 1f }.clip(LocalRowShape.current).background(rowBg())) {
        CardRow(onOpen, onSelect, { PickLead(picked) { FolderIcon(f) } }, f.title, if (f.id in Repo.trashedFolders) tr("Gelöscht am ") + deletedDate(Repo.trashedFolders[f.id] ?: 0L) + (Repo.folderTotalBytes(f.id)?.let { " · " + Repo.formatSize(it) } ?: "") else if (Repo.searchText.isNotBlank()) Repo.parent(f.id)?.let { pid -> Repo.folders.firstOrNull { it.id == pid }?.let { Repo.pathName(it) } } ?: "" else folderSub(f),
            trailing = if (Repo.selected?.id == Repo.trashChatId() && Repo.trashChatId() != null && f.id in Repo.trashedFolders) {
                daysLeftText(Math.ceil(((Repo.trashedFolders[f.id] ?: 0L) + 30L * 86400 - System.currentTimeMillis() / 1000) / 86400.0).toInt())
            } else null, pinned = Repo.isPinned("f${f.id}"), onMore = onMore.takeIf { picked == null })
        }
    }
}

/** Leading part of a row: while selecting, a checkbox slides in to the left of the icon (the icon stays visible). */
@Composable
fun PickLead(picked: Boolean?, icon: @Composable () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        androidx.compose.animation.AnimatedVisibility(picked != null, enter = androidx.compose.animation.expandHorizontally(spring(Spring.DampingRatioMediumBouncy, Spring.StiffnessMedium)) + androidx.compose.animation.fadeIn(),
            exit = androidx.compose.animation.shrinkHorizontally() + androidx.compose.animation.fadeOut()) {
            Checkbox(picked == true, null, Modifier.padding(start = 2.dp, end = 10.dp))
        }
        icon()
    }
}

/** Same tile as [FileTile], but only from a kind of file (for entries inside a ZIP, which have no thumbnail). */
@Composable
fun SymbolTile(symbol: String, size: Int = 44) {
    val (bg, fg) = tile(symbol)
    Box(Modifier.size(size.dp).shadow(3.dp, SquircleShape, clip = false).clip(SquircleShape).background(androidx.compose.ui.graphics.Brush.verticalGradient(listOf(androidx.compose.ui.graphics.lerp(bg, Color.White, 0.10f), bg))).grain(0.60f, symbol.hashCode()), contentAlignment = Alignment.Center) {
        Icon(iconFor(symbol), null, tint = fg)
    }
}

@Composable
fun FileTile(item: Item, size: Int = 44) {
    val (bg, fg) = tile(item.symbol)
    val mini = remember(item.id) { Repo.miniThumb(item)?.asImageBitmap() }
    val bmp by produceState<androidx.compose.ui.graphics.ImageBitmap?>(mini, item.thumbFileId, item.mainFileId, Repo.thumbRev) {
        val fid = item.thumbFileId
        if (fid != null) Repo.thumbBitmap(fid)?.let { b -> value = b.asImageBitmap() }
        if (value == null || value === mini) Repo.pdfThumb(item)?.let { value = it.asImageBitmap() }
        if (value == null || value === mini) Repo.imageDocThumb(item)?.let { value = it.asImageBitmap() }
        if (item.symbol == "video") Repo.videoThumb(item)?.let { value = it.asImageBitmap() }
    }
    val offline = remember(item.id, Offline.rev, Offline.marked) { Offline.stateOf(item) }
    Box(Modifier.size(size.dp)) {
    Box(Modifier.size(size.dp).shadow(3.dp, SquircleShape, clip = false).clip(SquircleShape).background(androidx.compose.ui.graphics.Brush.verticalGradient(listOf(androidx.compose.ui.graphics.lerp(bg, Color.White, 0.10f), bg))).grain(0.60f, item.title.hashCode()), contentAlignment = Alignment.Center) {
        val b = bmp
        if (b != null) Image(b, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else Icon(iconFor(item.symbol), null, tint = fg)
    }
    if (size >= 32) OfflineBadge(offline, Modifier.align(Alignment.BottomEnd).offset(x = 3.dp, y = 3.dp))
    }
}

/** The small mark of an offline entry (like Dropbox): a green tick when it is on the phone, a grey arrow while it is being fetched. */
@Composable
fun OfflineBadge(state: Int, modifier: Modifier = Modifier, size: Int = 16) {
    if (state == 0) return
    val ready = state == 2
    Box(modifier.size(size.dp).shadow(1.dp, CircleShape).clip(CircleShape).background(if (ready) Color(0xFF34A853) else Color(0xFF8A8A8A)), contentAlignment = Alignment.Center) {
        Icon(if (ready) Icons.Filled.Check else Icons.Filled.ArrowDownward, if (ready) tr("Offline verfügbar") else tr("Wird offline verfügbar"), Modifier.size((size * 0.68f).dp), tint = Color.White)
    }
}

/** Small, quiet second line of a row: date plus what is useful for this kind of entry (size, length, number of files, ...). */
private fun shortDate(sec: Long): String {
    val cal = java.util.Calendar.getInstance(); val thisYear = cal.get(java.util.Calendar.YEAR); val today = cal.get(java.util.Calendar.DAY_OF_YEAR)
    cal.timeInMillis = sec * 1000
    val d = java.util.Date(sec * 1000)
    if (cal.get(java.util.Calendar.YEAR) == thisYear && cal.get(java.util.Calendar.DAY_OF_YEAR) == today)
        return tr("Heute, ") + java.text.SimpleDateFormat("HH:mm", I18n.locale).format(d)
    return java.text.SimpleDateFormat(if (cal.get(java.util.Calendar.YEAR) == thisYear) tr("d. MMM") else tr("d. MMM yyyy"), I18n.locale).format(d)
}

/** Quiet second line of a folder: when something last changed in it, and how many subfolders it has. */
private fun folderSub(f: Folder): String {
    if (Repo.trashChatId() == f.id) return Repo.trashBytes()?.let { tr("Belegt ") + Repo.formatSize(it) } ?: ""
    val parts = ArrayList<String>()
    if (Repo.isReadOnly(f.id)) parts.add(tr("Nur ansehen"))
    // how much is in it (with its subfolders); while that is not counted yet: when it last changed
    val bytes = Repo.folderTotalBytes(f.id)
    if (bytes != null) parts.add(if (bytes == 0L) tr("Leer") else Repo.formatSize(bytes))
    else Repo.folderLast[f.id]?.let { parts.add(tr("Geändert ") + shortDate(it)) }
    val n = Repo.children(f.id).size
    // a folder full of videos (a course): how much is watched, how long is left
    val course = Repo.courseProgress(f.id)
    if (course != null && (course.watchedMs > 0 || course.seen > 0)) {
        parts.add(if (course.fraction >= 0.995f) tr("Alles angesehen") else "${(course.fraction * 100).toInt()} % gesehen" + (if (course.totalMs > 0) tr(" · noch {0}", Repo.hoursText(course.leftMs)) else ""))
    } else if (n > 0) parts.add(if (n == 1) tr("1 Unterordner") else tr("{0} Unterordner", n))
    return parts.joinToString(" · ")
}

/** "9. Nov., 13:03" (with the year when it is not this year). */
private fun deletedDate(sec: Long): String {
    val c = java.util.Calendar.getInstance(); val y = c.get(java.util.Calendar.YEAR); c.timeInMillis = sec * 1000
    return java.text.SimpleDateFormat(if (c.get(java.util.Calendar.YEAR) == y) tr("d. MMM, HH:mm") else tr("d. MMM yyyy, HH:mm"), I18n.locale).format(java.util.Date(sec * 1000))
}
private fun daysLeftText(left: Int) = if (left <= 0) tr("noch heute") else if (left == 1) tr("noch 1 Tag") else tr("noch {0} Tage", left)

private fun itemSub(i: Item, deleted: Boolean = false): String {
    val date = if (deleted) tr("Gelöscht am ") + deletedDate(i.dateSec) else shortDate(i.dateSec)
    fun len(sec: Int) = if (sec >= 3600) "%d:%02d:%02d".format(sec / 3600, sec / 60 % 60, sec % 60) else "%d:%02d".format(sec / 60, sec % 60)
    val media = i.messages.filter { it.d("content")?.type != "messageText" }
    if (i.isPost) {
        val kinds = media.map { parseContent(it.d("content") ?: J()).symbol }
        val what = when {
            media.isEmpty() -> { val w = i.text.trim().split(Regex("\\s+")).count { it.isNotEmpty() }; if (w > 0) tr("Notiz · {0} {1}", w, if (w == 1) tr("Wort") else tr("Wörter")) else tr("Notiz") }
            kinds.all { it == "photo" } -> tr("Post · {0} {1}", media.size, if (media.size == 1) tr("Foto") else tr("Fotos"))
            else -> tr("Post · {0} {1}", media.size, if (media.size == 1) tr("Datei") else tr("Dateien"))
        }
        return "$date · $what"
    }
    val c = media.firstOrNull()?.d("content")
    val parts = ArrayList<String>(); parts.add(date)
    when (c?.type) {
        "messageVideo" -> c.d("video")?.i("duration")?.toInt()?.takeIf { it > 0 }?.let { parts.add(len(it)) }
        "messageAnimation" -> c.d("animation")?.i("duration")?.toInt()?.takeIf { it > 0 }?.let { parts.add(len(it)) }
        "messageAudio" -> c.d("audio")?.i("duration")?.toInt()?.takeIf { it > 0 }?.let { parts.add(len(it)) }
        "messageVoiceNote" -> c.d("voice_note")?.i("duration")?.toInt()?.takeIf { it > 0 }?.let { parts.add(len(it)) }
        "messagePhoto" -> c.d("photo")?.a("sizes")?.lastOrNull()?.let { s -> if (s.i("width") > 0) parts.add("${s.i("width")} × ${s.i("height")}") }
    }
    if (i.size > 0) parts.add(Repo.formatSize(i.size))
    val ext = (i.fileName ?: i.title).substringAfterLast('.', "").uppercase()
    if (i.symbol !in setOf("photo", "video", "audio") && ext.length in 1..4) parts.add(ext)
    return parts.joinToString(" · ")
}

private fun dateText(sec: Long) = DateFormat.getDateInstance(DateFormat.MEDIUM, I18n.locale).format(Date(sec * 1000))

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ItemCard(item: Item, onOpen: () -> Unit, onDialog: (Dialog2) -> Unit, picked: Boolean?, onSelect: () -> Unit, onEdit: () -> Unit, onMore: (() -> Unit)? = null) {
    val inTrash = item.chatId == Repo.trashChatId()
    if (item.symbol == "video") LaunchedEffect(item.mainFileId) { kotlinx.coroutines.delay(700); Repo.preloadVideo(item) }
    if (Waves.isAudio(item)) LaunchedEffect(item.mainFileId) { kotlinx.coroutines.delay(1500); Waves.background(item) }   // waveform in the background (WLAN, up to 100 MB)   // only when it stays on the screen a moment
    val sub0 = remember(item.id, item.dateSec, item.size, inTrash) { itemSub(item, inTrash) }
    val dlNow = Repo.fileFractions
    val dlF = item.mainFileId?.let { dlNow[it] }
    // podcasts: how much is left, or a green tick when heard
    val wrev = Waves.rev
    // every audio and video: how much is left (where you stopped), or a green tick when watched / heard to the end
    val listen = remember(item.id, wrev) { Repo.mediaListen(item) }
    val leftFrac = listen?.takeIf { it.started && it.pos > 0 }?.left(Repo.mediaLength(item))
    val heard = (listen?.done ?: 0L) > 0L
    val isVid = item.symbol == "video"
    val sub1 = when {
        heard -> (if (isVid) tr("Angesehen · ") else tr("Gehört · ")) + (Repo.heardDaysLeft(item)?.let { d -> if (d <= 0) tr("wird heute gelöscht · ") else if (d == 1) tr("wird morgen gelöscht · ") else tr("wird in {0} Tagen gelöscht · ", d) } ?: "") + sub0
        leftFrac != null -> { val leftMs = Repo.mediaLength(item).coerceAtLeast(listen!!.len) - listen.pos
            val left = if (leftMs >= 60_000L) "${leftMs / 60_000L} min" else "${(leftMs / 1000L).coerceAtLeast(1)} s"
            tr("Noch {0} % · {1} · ", (leftFrac * 100).toInt().coerceAtLeast(1), left) + sub0 }
        else -> sub0
    }
    val sub = if (dlF != null) tr("Lädt Datei · {0} %", (dlF * 100).toInt()) else sub1
    // without a connection: what is not on the phone looks faded (it cannot open now)
    val offState = remember(item.id, Offline.rev, Offline.marked) { Offline.stateOf(item) }
    val faded = Repo.offlineNow && offState != 2 && !item.isPost
    BounceSwipe(enabled = picked == null, onMove = { if (inTrash) Repo.restoreFromTrash(listOf(item)) else onDialog(Dialog2.MoveItem(item)) }, onDelete = { onDialog(Dialog2.DeleteItem(item)) },
        moveIcon = if (inTrash) Icons.Filled.Restore else Icons.Filled.DriveFileMove) {
        Box(Modifier.graphicsLayer { alpha = if (faded) 0.42f else 1f }.clip(LocalRowShape.current).background(rowBg())) {
        CardRow(onOpen, onSelect, { PickLead(picked) { Box(contentAlignment = Alignment.Center) { FileTile(item); item.mainFileId?.let { DownloadRing(it) } } } }, item.title, sub,
            trailing = if (Repo.selected?.id == Repo.trashChatId() && Repo.trashChatId() != null) {
                val left = Math.ceil((item.dateSec + 30L * 86400 - System.currentTimeMillis() / 1000) / 86400.0).toInt()
                daysLeftText(left)
            } else null, pinned = Repo.isPinned(item.id), action = if (heard) { {
                Icon(Icons.Filled.CheckCircle, tr("Gehört"), Modifier.padding(start = 6.dp).size(22.dp), tint = Color(0xFF34A853))
            } } else if (leftFrac != null) { {
                // a small ring: how much you have heard
                Box(Modifier.padding(start = 6.dp).size(22.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(progress = { 1f - leftFrac }, Modifier.fillMaxSize(), strokeWidth = 3.dp, trackColor = MaterialTheme.colorScheme.surfaceContainerHighest)
                }
            } } else null, onMore = onMore.takeIf { picked == null })
        }
    }
}

/** While a file loads, a ring turns around its icon and the X in the middle stops the download (like Telegram). */
@Composable
fun DownloadRing(fileId: Int) {
    val frac = Repo.fileFractions[fileId] ?: return
    val spin by androidx.compose.animation.core.rememberInfiniteTransition(label = "dl").animateFloat(0f, 360f,
        androidx.compose.animation.core.infiniteRepeatable(tween(1100, easing = androidx.compose.animation.core.LinearEasing)), label = "spin")
    val sweep by androidx.compose.animation.core.animateFloatAsState(maxOf(frac, 0.08f) * 360f, label = "sweep")
    Box(Modifier.size(44.dp).clip(androidx.compose.foundation.shape.CircleShape).background(Color.Black.copy(alpha = 0.5f)).clickable { Repo.cancelDownload(fileId) },
        contentAlignment = Alignment.Center) {
        androidx.compose.foundation.Canvas(Modifier.size(34.dp)) {
            drawArc(Color.White.copy(alpha = 0.25f), 0f, 360f, false, style = androidx.compose.ui.graphics.drawscope.Stroke(width = 2.5.dp.toPx()))
            drawArc(Color.White, spin - 90f, sweep, false, style = androidx.compose.ui.graphics.drawscope.Stroke(width = 2.5.dp.toPx(), cap = androidx.compose.ui.graphics.StrokeCap.Round))
        }
        Icon(Icons.Filled.Close, tr("Download abbrechen"), Modifier.size(16.dp), tint = Color.White)
    }
}

@Composable
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
private fun FolderGridCard(f: Folder, picked: Boolean?, onSelect: () -> Unit, onOpen: () -> Unit) {
    Surface(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).combinedClickable(onClick = onOpen, onLongClick = onSelect).grain(0.40f, f.id.toInt()), shape = RoundedCornerShape(16.dp), color = if (picked == true) MaterialTheme.colorScheme.primaryContainer else cardColor()) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            if (picked != null) Checkbox(picked, null) else FolderIcon(f, 36); Spacer(Modifier.width(10.dp))
            Text(f.title, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
        }
    }
}

@Composable
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
private fun ItemGridCard(item: Item, picked: Boolean, onSelect: () -> Unit, onOpen: () -> Unit) {
    Surface(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).combinedClickable(onClick = onOpen, onLongClick = onSelect).grain(0.40f, 5), shape = RoundedCornerShape(16.dp), color = if (picked) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerLow) {
        Column {
            Box(Modifier.fillMaxWidth().height(110.dp), contentAlignment = Alignment.Center) {
                Box(Modifier.fillMaxSize()) { FileTileFill(item) }
            }
            Text(item.title, Modifier.padding(12.dp), maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
        }
    }
}

/** Google-Photos-like tile: square, edge to edge, picture only (name only for files without a picture). */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun ItemGalleryCard(item: Item, picked: Boolean?, onSelect: () -> Unit, onOpen: () -> Unit) {
    val hasPic = item.thumbFileId != null
    Box(Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(if (picked == true) 14.dp else 4.dp)).combinedClickable(onClick = onOpen, onLongClick = onSelect)) {
        Box(Modifier.fillMaxSize().padding(if (picked == true) 10.dp else 0.dp)) { FileTileFill(item) }
        if (!hasPic) {
            // dark fade under the name, so it stays readable on any picture
            Box(Modifier.align(Alignment.BottomStart).fillMaxWidth().background(androidx.compose.ui.graphics.Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.78f)))).padding(start = 7.dp, end = 7.dp, top = 18.dp, bottom = 6.dp)) {
                Text(item.title, color = Color.White, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelMedium.copy(shadow = androidx.compose.ui.graphics.Shadow(Color.Black, blurRadius = 4f)))
            }
        }
        if (item.symbol == "video") Icon(Icons.Filled.PlayCircle, null, Modifier.align(Alignment.Center).size(34.dp), tint = Color.White.copy(alpha = 0.9f))
        if (picked != null) Checkbox(picked, null, Modifier.align(Alignment.TopStart).padding(2.dp))
    }
}

@Composable
private fun FileTileFill(item: Item) {
    val (bg, fg) = tile(item.symbol)
    val bmp by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, item.thumbFileId, item.mainFileId) {
        val fid = item.thumbFileId
        if (fid != null) Repo.thumbBitmap(fid)?.let { b -> value = b.asImageBitmap() }
        if (value == null) Repo.pdfThumb(item)?.let { value = it.asImageBitmap() }
        if (value == null) Repo.imageDocThumb(item)?.let { value = it.asImageBitmap() }
        if (item.symbol == "video") Repo.videoThumb(item)?.let { value = it.asImageBitmap() }
    }
    Box(Modifier.fillMaxSize().background(bg).grain(0.60f, item.title.hashCode()), contentAlignment = Alignment.Center) {
        val b = bmp
        if (b != null) Image(b, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else Icon(iconFor(item.symbol), null, Modifier.size(40.dp), tint = fg)
    }
}

@Composable
fun Dialogs(d: Dialog2, close: () -> Unit) {
    when (d) {
        is Dialog2.FolderColors -> GlassAlertDialog(onDismissRequest = close, confirmButton = { TextButton({ d.done(); close() }) { Text(tr("Fertig")) } },
            dismissButton = { TextButton({ d.folders.forEach { Repo.setFolderColor(it.id, null) }; d.done(); close() }) { Text(tr("Zurücksetzen")) } },
            title = { Text(tr("Farbe für {0} Ordner", d.folders.size)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    folderColors.chunked(5).forEachIndexed { r, row ->
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            row.forEachIndexed { c, col ->
                                val idx = r * 5 + c
                                Box(Modifier.size(44.dp).clip(CircleShape).background(col).clickable { d.folders.forEach { Repo.setFolderColor(it.id, idx) } }, contentAlignment = Alignment.Center) {
                                    if (d.folders.all { folderColor(it.id) == col }) Icon(Icons.Filled.Check, null, tint = Color.Black.copy(alpha = 0.7f))
                                }
                            }
                        }
                    }
                }
            })
        is Dialog2.FolderColor -> GlassAlertDialog(onDismissRequest = close, confirmButton = { TextButton(close) { Text(tr("Fertig")) } },
            dismissButton = { TextButton({ Repo.setFolderColor(d.folder.id, null); close() }) { Text(tr("Zurücksetzen")) } },
            title = { Text(tr("Farbe für „{0}“", d.folder.title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    folderColors.chunked(5).forEachIndexed { r, row ->
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            row.forEachIndexed { c, col ->
                                val idx = r * 5 + c
                                Box(Modifier.size(44.dp).clip(CircleShape).background(col).clickable { Repo.setFolderColor(d.folder.id, idx) }, contentAlignment = Alignment.Center) {
                                    if (folderColor(d.folder.id) == col) Icon(Icons.Filled.Check, null, tint = Color.Black.copy(alpha = 0.7f))
                                }
                            }
                        }
                    }
                }
            })
        is Dialog2.Info -> {
            val i = d.item
            val rows = buildList {
                add(tr("Art") to if (i.isPost) tr("Telegram-Post") else (i.mime ?: i.symbol))
                if (!i.isPost && i.size > 0) add(tr("Größe") to Repo.formatSize(i.size))
                val media = i.messages.count { it.d("content")?.type != "messageText" }
                if (media > 1) add(tr("Dateien") to "$media")
                add(tr("Datum") to java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.LONG, java.text.DateFormat.SHORT, I18n.locale).format(java.util.Date(i.dateSec * 1000)))
                Repo.folders.firstOrNull { it.id == i.chatId }?.let { add(tr("Ort") to Repo.pathName(it)) }
                i.fileName?.takeIf { !i.isPost && it != i.title }?.let { add(tr("Dateiname") to it) }
                if (i.isPost && i.subtitle.isNotEmpty()) add(tr("Quelle") to i.subtitle)
                add(tr("Nachrichten-ID") to "${i.messageIds.firstOrNull() ?: 0}")
            }
            GlassAlertDialog(onDismissRequest = close, confirmButton = { TextButton(close) { Text(tr("Fertig")) } },
                title = { Text(i.title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                text = { Column { rows.forEach { (k, v) -> Row(Modifier.padding(vertical = 4.dp)) { Text(k, Modifier.width(120.dp), color = MaterialTheme.colorScheme.onSurfaceVariant); Text(v, Modifier.weight(1f)) } } } })
        }
        is Dialog2.ShareFolder -> ShareFolderDialog(listOf(d.folder), close)
        is Dialog2.ShareFolders -> ShareFolderDialog(d.folders) { d.done(); close() }
        is Dialog2.RenameItem -> TextDialog(tr("Umbenennen"), d.item.title, tr("Name"), close) { Repo.renameItem(d.item, it) }
        is Dialog2.RenameFolder -> TextDialog(tr("Ordner umbenennen"), d.folder.title, tr("Name"), close) { Repo.renameFolder(d.folder.id, it) }
        is Dialog2.NewFolder -> TextDialog(if (d.parent == null) tr("Neuer Ordner") else tr("Neuer Unterordner"), "", tr("Name"), close) { Repo.createFolder(it, d.parent) }
        is Dialog2.MoveItem -> PickFolder(tr("Verschieben nach…"), remember(d) { Repo.moveTargets(setOf(d.item.chatId)) }, false, close) { Repo.moveItems(listOf(d.item), it!!) }
        is Dialog2.MoveItems -> PickFolder(tr("Verschieben nach…"), remember(d) { Repo.moveTargets(d.items.map { it.chatId }.toSet()) }, false, close) { Repo.moveItems(d.items, it!!) }
        is Dialog2.DeleteItems -> if (d.items.none { it.chatId == Repo.trashChatId() }) {
            // Goes to the Papierkorb anyway, so no question.
            LaunchedEffect(d) { d.items.forEach { Repo.delete(it) }; close() }
        } else ConfirmDelete(if (d.items.size == 1) tr("„{0}“ löschen?", d.items[0].title) else tr("{0} Einträge löschen?", d.items.size), if (d.items.all { it.chatId == Repo.trashChatId() }) tr("Werden für immer aus Telegram gelöscht.") else tr("Kommen in den Ordner „Papierkorb“ und werden dort nach 30 Tagen gelöscht."), close) { d.items.forEach { Repo.delete(it) } }
        is Dialog2.MoveFolder -> {
            val bad = HashSet<Long>().apply { add(d.folder.id); Repo.folders.forEach { f -> if (Repo.isDescendantOf(f.id, d.folder.id)) add(f.id) }; Repo.parent(d.folder.id)?.let { add(it) } }
            PickFolder(tr("Ordner verschieben nach…"), Repo.moveTargets(bad), true, close) { Repo.moveFolder(d.folder.id, it) }
        }
        is Dialog2.TrashFolders -> {
            val nf = d.folders.size; val ni = d.items.size
            val what = (if (nf == 1) tr("den Ordner „{0}“", d.folders[0].title) else tr("{0} Ordner", nf)) + (if (ni > 0) tr(" und {0} {1}", ni, if (ni == 1) tr("Datei") else tr("Dateien")) else "")
            ConfirmDelete(tr("Wirklich {0} und alle Unterordner löschen?", what),
                tr("Alles darin (Unterordner, Dateien und Posts) kommt in den Papierkorb und wird dort nach 30 Tagen endgültig gelöscht. Bis dahin kannst du es wiederherstellen."), close) {
                d.folders.forEach { Repo.trashFolder(it) }; d.items.forEach { Repo.delete(it) }; d.onDone()
            }
        }
        is Dialog2.MoveFolders -> {
            // not into one of the selected folders or anything below them
            val bad = HashSet<Long>().apply { d.folders.forEach { sf -> add(sf.id); Repo.folders.forEach { f -> if (Repo.isDescendantOf(f.id, sf.id)) add(f.id) } } }
            PickFolder(tr("{0} Ordner verschieben nach…", d.folders.size), Repo.moveTargets(bad), true, close) { to -> d.folders.forEach { Repo.moveFolder(it.id, to) }; d.onDone() }
        }
        is Dialog2.DeleteItem -> if (d.item.chatId != Repo.trashChatId()) {
            LaunchedEffect(d) { Repo.delete(d.item); close() }
        } else ConfirmDelete(tr("„{0}“ löschen?", d.item.title), if (d.item.chatId == Repo.trashChatId()) tr("Wird für immer aus Telegram gelöscht.") else tr("Kommt in den Ordner „Papierkorb“ und wird dort nach 30 Tagen gelöscht."), close) { Repo.delete(d.item) }
        is Dialog2.DeleteFolder -> ConfirmDelete(tr("Ordner „{0}“ endgültig löschen?", d.folder.title), tr("Der Telegram-Kanal mit allen Unterordnern, Dateien und Posts darin wird für immer gelöscht, auch auf deinem Handy. Das lässt sich nicht rückgängig machen."), close) { Repo.deleteFolder(d.folder) }
        Dialog2.EmptyTrash -> ConfirmDelete(tr("Papierkorb leeren?"), tr("Alle Einträge und Ordner im Papierkorb") + (Repo.trashBytes()?.let { " (" + Repo.formatSize(it) + ")" } ?: "") + tr(" werden für immer aus Telegram gelöscht. Das lässt sich nicht rückgängig machen."), close) { Repo.emptyTrash() }
        Dialog2.NewDoc -> { LaunchedEffect(Unit) { Repo.newDocument(); close() } }
    }
}

@Composable
private fun TextDialog(title: String, initial: String, label: String, close: () -> Unit, onOk: (String) -> Unit) {
    var v by remember { mutableStateOf(initial) }
    GlassAlertDialog(onDismissRequest = close, title = { Text(title) },
        text = { OutlinedTextField(v, { v = it }, label = { Text(label) }, singleLine = true) },
        dismissButton = { TextButton(close) { Text(tr("Abbrechen")) } },
        confirmButton = { TextButton({ onOk(v); close() }, enabled = v.isNotBlank()) { Text("OK") } })
}

@Composable
private fun ConfirmDelete(title: String, msg: String, close: () -> Unit, onYes: () -> Unit) {
    GlassAlertDialog(onDismissRequest = close, title = { Text(title) }, text = { Text(msg) },
        dismissButton = { TextButton(close) { Text(tr("Nein")) } },
        confirmButton = { TextButton({ onYes(); close() }) { Text(tr("Ja, löschen"), color = MaterialTheme.colorScheme.error) } })
}

@Composable
fun PickFolder(title: String, targets: List<Folder>, allowRoot: Boolean, close: () -> Unit, confirmLabel: String = tr("Hierher verschieben"), startAt: Long? = null, onPick: (Long?) -> Unit) {
    // a whole page like the normal file view (not a small window): you go into the folder you want and put it there
    val saved = Repo.savedFolder()
    val trash = Repo.trashChatId()
    var cur by remember { mutableStateOf(startAt?.let { s -> Repo.folders.firstOrNull { it.id == s } } ?: Repo.selected?.takeIf { it.id != trash && !Repo.inTrashedTree(it.id) } ?: saved) }
    val ok = targets.map { it.id }.toSet()
    val c = cur ?: return
    val rows = (if (c.isSaved) Repo.visibleChildren(c.id) + Repo.visibleChildren(null).filter { !it.isSaved && it.id != trash && it.id != c.id && Repo.visibleChildren(c.id).none { x -> x.id == it.id } }
        else Repo.visibleChildren(c.id)).filter { it.id != trash }.sortedBy { Repo.pinIndex("f${it.id}") }
    val files by produceState(Repo.previewCached(c.id) ?: emptyList(), c.id) { value = runCatching { Repo.previewItems(c.id) }.getOrDefault(value) }
    val canHere = if (c.isSaved) allowRoot || c.id in ok else c.id in ok
    fun up() { cur = Repo.parent(c.id)?.let { pid -> Repo.folders.firstOrNull { it.id == pid } } ?: saved }
    val cs = MaterialTheme.colorScheme
    androidx.compose.ui.window.Dialog(onDismissRequest = close, properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        BackHandler { if (c.isSaved) close() else up() }
        Box(Modifier.fillMaxSize().background(cs.surfaceContainer).grainBehind(0.40f, 0).windowInsetsPadding(WindowInsets.safeDrawing)) {
            Column(Modifier.fillMaxSize()) {
                // what is happening, and where you are
                Text(title, Modifier.padding(start = 20.dp, top = 12.dp), style = MaterialTheme.typography.labelLarge, color = cs.primary)
                Row(Modifier.padding(horizontal = 10.dp, vertical = 6.dp).fillMaxWidth().glass(null, 26.dp).height(52.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton({ if (c.isSaved) close() else up() }) { Icon(if (c.isSaved) Icons.Filled.Close else Icons.AutoMirrored.Filled.ArrowBack, if (c.isSaved) tr("Abbrechen") else tr("Zurück")) }
                    Text(if (c.isSaved) tr("Meine Dateien") else c.title, Modifier.weight(1f).padding(end = 12.dp), style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 6.dp, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    if (rows.isEmpty() && files.isEmpty()) item { Text(tr("Leer"), Modifier.padding(24.dp), color = cs.onSurfaceVariant) }
                    itemsIndexed(rows, key = { _, f -> "f${f.id}" }) { i, f ->
                        val enabled = f.id in ok || Repo.visibleChildren(f.id).isNotEmpty()
                        CompositionLocalProvider(LocalRowShape provides rowShape(i, rows.size + files.size)) {
                            Box(Modifier.alpha(if (enabled) 1f else 0.4f)) {
                                CardRow({ if (enabled) cur = f }, null, { FolderIcon(f) }, f.title,
                                    Repo.folderTotalBytes(f.id)?.let { b -> if (b == 0L) tr("Leer") else Repo.formatSize(b) } ?: "",
                                    pinned = Repo.isPinned("f${f.id}"), action = { Icon(Icons.Filled.ChevronRight, null, Modifier.padding(end = 4.dp), tint = cs.onSurfaceVariant) })
                            }
                        }
                    }
                    // the files already there, faded (only to see where you are)
                    itemsIndexed(files.take(80), key = { _, it -> "i${it.id}" }) { k, it ->
                        CompositionLocalProvider(LocalRowShape provides rowShape(rows.size + k, rows.size + files.size)) {
                            Box(Modifier.alpha(0.45f)) { CardRow({}, null, { FileTile(it) }, it.title, Repo.formatSize(it.size).takeIf { _ -> it.size > 0 } ?: "") }
                        }
                    }
                }
                // put it here
                Row(Modifier.padding(horizontal = 12.dp, vertical = 10.dp).fillMaxWidth().glass(null, 28.dp).padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(close) { Text(tr("Abbrechen")) }
                    Spacer(Modifier.weight(1f))
                    Button({ onPick(if (c.isSaved && allowRoot) null else c.id); close() }, enabled = canHere) {
                        Text(if (c.isSaved && allowRoot) "$confirmLabel (oberste Ebene)" else confirmLabel, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}



/** Upload progress at the bottom of the list: one line for all running uploads, plus failures with a reason. */
@Composable
fun UploadsBar(shown: List<Repo.Upl> = Repo.uploads, src: GlassSource? = null) {
    val active = shown.filter { it.failure == null }
    val failed = shown.filter { it.failure != null }
    val waiting = Repo.waiting
    val work = BigFiles.work ?: Offline.work
    androidx.compose.animation.AnimatedVisibility(shown.isNotEmpty() || waiting.isNotEmpty() || work != null) {
        // a floating glass card with round corners, like the player and the bars
        Box(Modifier.fillMaxWidth().glass(src, 20.dp)) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                // a too big file being made smaller or split into ZIP parts
                work?.let { (label, f) ->
                    Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                    LinearProgressIndicator(progress = { f }, modifier = Modifier.fillMaxWidth())
                }
                if (active.isNotEmpty() || waiting.isNotEmpty()) {
                    val ctx = androidx.compose.ui.platform.LocalContext.current
                    fun sz(b: Long) = android.text.format.Formatter.formatShortFileSize(ctx, b)
                    fun clock(s: Long) = if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
                    // the whole run: finished + running + waiting (percent and time left are for everything, not only the running file)
                    val total = Repo.uploadDone + active.sumOf { maxOf(it.size, 1L) } + waiting.sumOf { it.size }
                    val filesAll = Repo.uploadDoneCount + active.size + waiting.size
                    val sent = Repo.uploadDone + active.sumOf { minOf(it.uploaded, maxOf(it.size, 1L)) }
                    val p by androidx.compose.animation.core.animateFloatAsState(if (total > 0) sent.toFloat() / total else 0f, label = "upload")
                    // speed over the last ~8 seconds, refreshed every second
                    val samples = remember { ArrayList<Pair<Long, Long>>() }
                    var now by remember { mutableStateOf(System.currentTimeMillis()) }
                    LaunchedEffect(Unit) { while (true) { kotlinx.coroutines.delay(1000); now = System.currentTimeMillis() } }
                    val sentNow by rememberUpdatedState(sent)
                    LaunchedEffect(now) {
                        samples.add(now to sentNow); samples.removeAll { now - it.first > 8000 }
                    }
                    val first = samples.firstOrNull()
                    val speed = if (first != null && now > first.first) ((sent - first.second) * 1000.0 / (now - first.first)).coerceAtLeast(0.0) else 0.0
                    val elapsed = ((now - Repo.uploadStart) / 1000).coerceAtLeast(0)
                    val left = if (speed > 1024) ((total - sent) / speed).toLong() else -1L
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Filled.CloudUpload, null, tint = MaterialTheme.colorScheme.primary)
                        Column(Modifier.weight(1f)) {
                            if (filesAll > 1) Text(tr("Datei {0} von {1}", minOf(filesAll, Repo.uploadDoneCount + 1), filesAll), style = MaterialTheme.typography.labelLarge)
                            Text(active.firstOrNull()?.name ?: waiting.firstOrNull()?.name ?: "", maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                        }
                        Text("${(p * 100).toInt()} %", style = MaterialTheme.typography.titleSmall)
                    }
                    LinearProgressIndicator(progress = { p }, modifier = Modifier.fillMaxWidth())
                    // one line that fits the small card: done / total · speed · time left
                    Text(listOf(tr("{0} von {1}", sz(sent), sz(total)), if (speed > 0) "${sz(speed.toLong())}/s" else null, if (waiting.isNotEmpty()) tr("{0} warten", waiting.size) else null, if (left >= 0) tr("noch {0}", clock(left)) else null).filterNotNull().joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"), color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                failed.take(3).forEach { u ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Filled.Warning, null, tint = MaterialTheme.colorScheme.error)
                        Column(Modifier.weight(1f).padding(start = 8.dp)) {
                            Text(u.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(u.failure ?: "", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, maxLines = 2)
                        }
                        TextButton({ Repo.uploads = Repo.uploads.filter { it.id != u.id } }) { Text("OK") }
                    }
                }
            }
        }
    }
}


private val isDarkScheme @Composable get() = MaterialTheme.colorScheme.surface.luminance() < 0.5f

/** Like Dropbox: white page, entries without a card behind them. */
@Composable fun pageColor(): Color = MaterialTheme.colorScheme.surface
@Composable fun cardColor(): Color = Color.Transparent
/** Background behind a file row (like Google Drive: a soft card per row). */
@Composable fun rowBg(): Color = MaterialTheme.colorScheme.background
/** Corner shape of the row currently being drawn: big corners for the first and last row of the list, small ones in between. */
val LocalRowShape = androidx.compose.runtime.compositionLocalOf<androidx.compose.ui.graphics.Shape> { RoundedCornerShape(16.dp) }
fun rowShape(i: Int, n: Int): androidx.compose.ui.graphics.Shape {
    val big = 22.dp; val small = 4.dp
    return RoundedCornerShape(topStart = if (i == 0) big else small, topEnd = if (i == 0) big else small,
        bottomStart = if (i == n - 1) big else small, bottomEnd = if (i == n - 1) big else small)
}


/** Apple-style "squircle": a superellipse whose curvature flows smoothly into the straight edges (not a plain rounded rectangle). */
val SquircleShape: androidx.compose.ui.graphics.Shape = object : androidx.compose.ui.graphics.Shape {
    override fun createOutline(size: androidx.compose.ui.geometry.Size, layoutDirection: androidx.compose.ui.unit.LayoutDirection, density: androidx.compose.ui.unit.Density): androidx.compose.ui.graphics.Outline {
        val path = androidx.compose.ui.graphics.Path()
        val a = size.width / 2f; val b = size.height / 2f
        val n = 5.0   // exponent: 2 = ellipse, higher = squarer; 5 is close to the iOS icon shape
        val steps = 180
        for (i in 0..steps) {
            val t = 2.0 * Math.PI * i / steps
            val c = Math.cos(t); val s = Math.sin(t)
            val x = a + a * Math.signum(c).toFloat() * Math.pow(Math.abs(c), 2.0 / n).toFloat()
            val y = b + b * Math.signum(s).toFloat() * Math.pow(Math.abs(s), 2.0 / n).toFloat()
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        path.close()
        return androidx.compose.ui.graphics.Outline.Generic(path)
    }
}


/** Swipe a row: the row follows the finger, a strip with an icon shows behind it. Dragged most of the way across and released = action
 *  (a short drag or flick does nothing). The row always springs back with a bounce; the icon pops when the action is armed. */
@Composable
fun BounceSwipe(enabled: Boolean, onMove: () -> Unit, onDelete: () -> Unit, moveIcon: androidx.compose.ui.graphics.vector.ImageVector = Icons.Filled.DriveFileMove, deleteIcon: androidx.compose.ui.graphics.vector.ImageVector = Icons.Filled.Delete, content: @Composable () -> Unit) {
    val widthPx = with(androidx.compose.ui.platform.LocalDensity.current) { androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp.dp.toPx() }
    val x = remember { androidx.compose.animation.core.Animatable(0f) }
    val scope = rememberCoroutineScope()
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    val move by rememberUpdatedState(onMove)
    val delete by rememberUpdatedState(onDelete)
    var armed by remember { mutableStateOf(false) }
    // the finger's position is kept right here: x is moved in a coroutine, and a release right after a fast drag read a value that was not there yet (the first swipe did nothing)
    val pos = remember { floatArrayOf(0f) }
    fun settle() {
        val v = pos[0]
        val fire = kotlin.math.abs(v) >= widthPx * 0.6f
        armed = false
        scope.launch {
            if (fire) { if (v > 0) move() else delete() }
            pos[0] = 0f
            x.animateTo(0f, spring(Spring.DampingRatioMediumBouncy, Spring.StiffnessLow))
        }
    }
    Box {
        val off = x.value
        if (off != 0f) {
            val moveDir = off > 0
            val stripDp = with(androidx.compose.ui.platform.LocalDensity.current) { kotlin.math.abs(off).toDp() }
            // the coloured layer behind has exactly the size and the corners of the row: what shows beside it is the same rounded shape
            Box(Modifier.matchParentSize()) {
                Box(Modifier.matchParentSize()
                    .clip(LocalRowShape.current)
                    .background(if (moveDir) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.errorContainer),
                    contentAlignment = if (moveDir) Alignment.CenterStart else Alignment.CenterEnd) {
                    val show = (stripDp.value / 64f).coerceIn(0f, 1f)
                    val pop by androidx.compose.animation.core.animateFloatAsState(if (armed) 1.3f else 1f, spring(Spring.DampingRatioMediumBouncy, Spring.StiffnessMedium), label = "pop")
                    Icon(if (moveDir) moveIcon else deleteIcon, null,
                        Modifier.padding(horizontal = 24.dp).graphicsLayer { alpha = show; val sc = (0.6f + 0.4f * show) * pop; scaleX = sc; scaleY = sc })
                }
            }
        }
        Box(Modifier.graphicsLayer { translationX = x.value }.pointerInput(enabled) {
            if (!enabled) return@pointerInput
            detectHorizontalDragGestures(onDragEnd = { settle() }, onDragCancel = { settle() }) { change, dx ->
                change.consume()
                val nx = (pos[0] + dx).coerceIn(-widthPx * 0.9f, widthPx * 0.9f)
                pos[0] = nx
                scope.launch { x.snapTo(nx) }
                val a = kotlin.math.abs(nx) >= widthPx * 0.6f
                if (a != armed) { armed = a; if (a) haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress) }
            }
        }) { content() }
    }
}


/** Full-screen layers (viewer, player, editor) fade in while growing slightly. */
@Composable
fun EnterFade(content: @Composable () -> Unit) {
    val st = remember { androidx.compose.animation.core.MutableTransitionState(false).apply { targetState = true } }
    androidx.compose.animation.AnimatedVisibility(st, enter = androidx.compose.animation.fadeIn(tween(180)) + androidx.compose.animation.scaleIn(spring(Spring.DampingRatioLowBouncy, Spring.StiffnessMediumLow), initialScale = 0.92f)) { content() }
}


/** The three kinds of access a folder can be shared with. */
private val shareRoles = listOf(
    Triple("view", tr("Nur ansehen"), tr("Sieht und öffnet die Dateien, kann aber nichts hinzufügen, ändern oder löschen.")),
    Triple("add", tr("Hinzufügen"), tr("Kann neue Dateien hinzufügen, aber nichts ändern oder löschen.")),
    Triple("full", tr("Alles"), tr("Kann Dateien hinzufügen, umbenennen, verschieben und löschen.")))
private fun roleName(r: String) = when (r) { "owner" -> tr("Eigentümer"); "view" -> tr("Nur ansehen"); "add" -> tr("Hinzufügen"); else -> tr("Alles") }
private fun roleIcon(r: String) = when (r) { "owner" -> Icons.Filled.Star; "view" -> Icons.Filled.Visibility; "add" -> Icons.Filled.AddCircleOutline; else -> Icons.Filled.Edit }

/** A round picture with the first letter of the name, in a colour of its own. */
@Composable
private fun Initials(name: String, id: Long, size: Int = 36) {
    val c = folderColors[(Math.abs(id) % folderColors.size).toInt()]
    Box(Modifier.size(size.dp).clip(CircleShape).background(c.copy(alpha = 0.85f)), contentAlignment = Alignment.Center) {
        Text(name.trim().firstOrNull { it.isLetterOrDigit() }?.uppercase() ?: "?", color = Color.White, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun ShareFolderDialog(folders: List<Folder>, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    val ctx = LocalContext.current
    val one = folders.singleOrNull()
    val cs = MaterialTheme.colorScheme
    var contacts by remember { mutableStateOf<List<Repo.Contact>?>(null) }
    var members by remember { mutableStateOf<List<Repo.Member>?>(null) }
    var query by remember { mutableStateOf("") }
    var pick by remember { mutableStateOf<Repo.Contact?>(null) }
    var role by remember { mutableStateOf("full") }
    var busy by remember { mutableStateOf(false) }
    var fail by remember { mutableStateOf<Pair<String, String?>?>(null) }
    var done by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { contacts = runCatching { Repo.loadContacts() }.getOrDefault(emptyList()) }
    LaunchedEffect(one?.id) { if (one != null) members = runCatching { Repo.folderMembers(one.id) }.getOrDefault(emptyList()) }
    androidx.compose.ui.window.Dialog(onDismissRequest = { if (!busy) close() }, properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)) {
        GlassWindow()
        Surface(Modifier.fillMaxWidth(0.92f).heightIn(max = 680.dp).glassSheet(28.dp), shape = RoundedCornerShape(28.dp), color = Color.Transparent) {
            Column(Modifier.padding(top = 20.dp, bottom = 12.dp)) {
                // ---- header: the folder
                Row(Modifier.padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (one != null) FolderIcon(one, 40) else Icon(Icons.Filled.FolderShared, null, Modifier.size(36.dp), tint = cs.primary)
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text(if (one != null) one.title else tr("{0} Ordner", folders.size), style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(tr("Teilen"), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                    }
                    IconButton({ if (!busy) close() }) { Icon(Icons.Filled.Close, tr("Schließen")) }
                }
                Spacer(Modifier.height(8.dp))
                Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp)) {
                    done?.let { msg ->
                        Row(Modifier.fillMaxWidth().padding(vertical = 8.dp).clip(RoundedCornerShape(16.dp)).background(cs.primaryContainer).padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Filled.CheckCircle, null, tint = cs.onPrimaryContainer)
                            Spacer(Modifier.width(12.dp))
                            Text(msg, style = MaterialTheme.typography.bodyMedium, color = cs.onPrimaryContainer)
                        }
                    }
                    fail?.let { (msg, link) ->
                        Column(Modifier.fillMaxWidth().padding(vertical = 8.dp).clip(RoundedCornerShape(16.dp)).background(cs.errorContainer).padding(14.dp)) {
                            Text(msg, color = cs.onErrorContainer, style = MaterialTheme.typography.bodyMedium)
                            if (link != null) {
                                Text(tr("Schick ihr stattdessen diesen Einladungslink. Nach dem Beitritt kannst du hier ihre Rechte einstellen."), style = MaterialTheme.typography.bodySmall, color = cs.onErrorContainer, modifier = Modifier.padding(top = 6.dp))
                                TextButton({ (ctx.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager).setPrimaryClip(android.content.ClipData.newPlainText(tr("Link"), link)) }) { Text(tr("Link kopieren")) }
                            }
                        }
                    }
                    // ---- who has access, each with their rights (changeable)
                    if (one != null) {
                        Text(tr("Hat Zugriff"), style = MaterialTheme.typography.titleSmall, color = cs.primary, modifier = Modifier.padding(top = 8.dp, bottom = 6.dp))
                        val ms = members
                        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(cs.surfaceContainerLowest)) {
                            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                                Initials("Du", Repo.myUserId); Spacer(Modifier.width(12.dp))
                                Text("Du", Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                                Text(tr("Eigentümer"), style = MaterialTheme.typography.labelLarge, color = cs.onSurfaceVariant)
                            }
                            when {
                                ms == null -> Box(Modifier.fillMaxWidth().padding(12.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator(Modifier.size(20.dp)) }
                                else -> ms.forEach { m ->
                                    HorizontalDivider(Modifier.padding(start = 60.dp), color = cs.outlineVariant.copy(alpha = 0.5f))
                                    var menu by remember(m.id) { mutableStateOf(false) }
                                    Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                                        Initials(m.name, m.id); Spacer(Modifier.width(12.dp))
                                        Text(m.name, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        if (m.role == "owner") Text(tr("Eigentümer"), Modifier.padding(end = 10.dp), style = MaterialTheme.typography.labelLarge, color = cs.onSurfaceVariant)
                                        else Box {
                                            Row(Modifier.clip(RoundedCornerShape(12.dp)).background(cs.secondaryContainer).clickable { menu = true }.padding(start = 10.dp, end = 6.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                                                Icon(roleIcon(m.role), null, Modifier.size(16.dp), tint = cs.onSecondaryContainer)
                                                Spacer(Modifier.width(6.dp))
                                                Text(roleName(m.role), style = MaterialTheme.typography.labelLarge, color = cs.onSecondaryContainer)
                                                Icon(Icons.Filled.ArrowDropDown, null, Modifier.size(18.dp), tint = cs.onSecondaryContainer)
                                            }
                                            GlassDropdownMenu(menu, { menu = false }) {
                                                shareRoles.forEach { (k, label, info) ->
                                                    DropdownMenuItem(text = { Column { Text(label); Text(info, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant) } },
                                                        leadingIcon = { Icon(roleIcon(k), null) }, trailingIcon = { if (k == m.role) Icon(Icons.Filled.Check, null) },
                                                        onClick = { menu = false; if (k != m.role) scope.launch {
                                                            val err = Repo.setFolderRole(one.id, m.id, k)
                                                            if (err == null) members = members?.map { if (it.id == m.id) Repo.Member(it.id, it.name, it.owner, k) else it } else Repo.error = err
                                                        } })
                                                }
                                                HorizontalDivider()
                                                DropdownMenuItem(text = { Text(tr("Zugriff entfernen"), color = cs.error) }, leadingIcon = { Icon(Icons.Filled.PersonRemove, null, tint = cs.error) },
                                                    onClick = { menu = false; scope.launch { if (Repo.unshareFolder(one.id, m.id)) members = members?.filter { it.id != m.id } else Repo.error = tr("Entfernen nicht möglich.") } })
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    // ---- add someone
                    Text(tr("Person hinzufügen"), style = MaterialTheme.typography.titleSmall, color = cs.primary, modifier = Modifier.padding(top = 16.dp, bottom = 6.dp))
                    OutlinedTextField(query, { query = it }, singleLine = true, placeholder = { Text(tr("Kontakt suchen")) }, leadingIcon = { Icon(Icons.Filled.Search, null) },
                        shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth())
                    val list = contacts
                    val have = members.orEmpty().map { it.id }.toSet()
                    if (list == null) Box(Modifier.fillMaxWidth().padding(20.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator(Modifier.size(24.dp)) }
                    else {
                        val shown = list.filter { it.id !in have && (query.isBlank() || it.name.contains(query, ignoreCase = true)) }.take(if (query.isBlank()) 30 else 100)
                        if (shown.isEmpty()) Text(tr("Keine Kontakte gefunden."), Modifier.padding(vertical = 14.dp), color = cs.onSurfaceVariant)
                        Column(Modifier.padding(top = 6.dp)) {
                            shown.forEach { c ->
                                val on = pick?.id == c.id
                                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(if (on) cs.secondaryContainer else Color.Transparent).clickable(enabled = !busy) { pick = if (on) null else c; done = null; fail = null }
                                    .padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Initials(c.name, c.id, 34); Spacer(Modifier.width(12.dp))
                                    Text(c.name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge)
                                    if (on) Icon(Icons.Filled.CheckCircle, null, tint = cs.primary)
                                }
                            }
                        }
                    }
                }
                // ---- rights for the chosen person, and the button
                androidx.compose.animation.AnimatedVisibility(pick != null) {
                    Column(Modifier.padding(horizontal = 20.dp).padding(top = 10.dp)) {
                        Text(tr("Rechte für {0}", pick?.name?.substringBefore("  ·") ?: ""), style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(top = 8.dp)) {
                            shareRoles.forEachIndexed { i, (k, label, _) ->
                                SegmentedButton(role == k, { role = k }, SegmentedButtonDefaults.itemShape(i, shareRoles.size), icon = {}) { Text(label, maxLines = 1, style = MaterialTheme.typography.labelMedium) }
                            }
                        }
                        Text(shareRoles.first { it.first == role }.third, Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                    }
                }
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(top = 10.dp), horizontalArrangement = Arrangement.End) {
                    TextButton({ close() }, enabled = !busy) { Text(if (done != null) tr("Fertig") else tr("Abbrechen")) }
                    Spacer(Modifier.width(8.dp))
                    Button({
                        val p = pick ?: return@Button; busy = true; fail = null
                        scope.launch {
                            var first: Pair<String, String?>? = null
                            for (f in folders) { val r = Repo.shareFolder(f.id, p.id, role); if (r != null && first == null) first = if (folders.size > 1) ("„${f.title}“: " + r.first) to null else r }
                            busy = false
                            if (first == null) {
                                done = tr("{0} hat jetzt Zugriff: {1}.", p.name.substringBefore("  ·"), roleName(role))
                                pick = null
                                if (one != null) members = runCatching { Repo.folderMembers(one.id) }.getOrDefault(members ?: emptyList())
                            } else fail = first
                        }
                    }, enabled = pick != null && !busy) { Text(if (busy) tr("Teile …") else tr("Teilen")) }
                }
            }
        }
    }
}

private fun symbolOfName(n: String): String {
    val e = n.substringAfterLast('.', "").lowercase()
    return when (e) {
        in setOf("mp3", "m4a", "aac", "wav", "ogg", "opus", "flac") -> "audio"
        in setOf("mp4", "mov", "m4v", "webm", "mkv") -> "video"
        in setOf("jpg", "jpeg", "png", "webp", "heic", "gif") -> "photo"
        else -> "doc"
    }
}

/** A file that is still on its way into the folder: its kind's tile with a turning ring (the share done so far), what is happening, and a cross to stop it. */
@Composable
private fun PendingRow(name: String, symbol: String, frac: Float?, sub: String, onOpen: (() -> Unit)? = null, onCancel: () -> Unit) {
    val spin by androidx.compose.animation.core.rememberInfiniteTransition(label = "pend").animateFloat(0f, 360f,
        androidx.compose.animation.core.infiniteRepeatable(tween(1100, easing = androidx.compose.animation.core.LinearEasing)), label = "spin")
    val sweep by androidx.compose.animation.core.animateFloatAsState(maxOf(frac ?: 0.12f, 0.06f) * 360f, label = "sweep")
    CompositionLocalProvider(LocalRowShape provides RoundedCornerShape(18.dp)) {
        CardRow(onOpen ?: {}, null, {
            Box(contentAlignment = Alignment.Center) {
                SymbolTile(symbol, 44)
                Box(Modifier.size(44.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.45f)), contentAlignment = Alignment.Center) {
                    androidx.compose.foundation.Canvas(Modifier.size(34.dp)) {
                        drawArc(Color.White.copy(alpha = 0.25f), 0f, 360f, false, style = androidx.compose.ui.graphics.drawscope.Stroke(width = 2.5.dp.toPx()))
                        // known share: from the top; not known yet: a short piece turning
                        drawArc(Color.White, if (frac != null) -90f else spin - 90f, sweep, false, style = androidx.compose.ui.graphics.drawscope.Stroke(width = 2.5.dp.toPx(), cap = androidx.compose.ui.graphics.StrokeCap.Round))
                    }
                }
            }
        }, name, sub, action = { IconButton(onCancel) { Icon(Icons.Filled.Close, tr("Abbrechen"), Modifier.size(20.dp)) } })
    }
}

/** A run of folder files in one row: their pictures as a small pile, "slide 1 bis 6", how many, how big, when. */
@Composable
private fun ItemGroupRow(g: FileGroup, items: List<Item>, open: Boolean, picked: Boolean?, onToggle: () -> Unit, onLong: () -> Unit, onMore: (() -> Unit)? = null,
                         onMove: (() -> Unit)? = null, onDelete: (() -> Unit)? = null) {
    val ctx = LocalContext.current
    val ext = (items.first().fileName ?: "").substringAfterLast('.', "").uppercase()
    val sub = listOf(tr("{0} Dateien", items.size), ext, android.text.format.Formatter.formatShortFileSize(ctx, items.sumOf { it.size }), shortDate(items.maxOf { it.dateSec })).filter { it.isNotEmpty() }.joinToString(" · ")
    // a swipe moves (right) or deletes (left) the whole pile, like a single file
    BounceSwipe(enabled = picked == null && onMove != null, onMove = { onMove?.invoke() }, onDelete = { onDelete?.invoke() }) {
    Box(Modifier.clip(LocalRowShape.current).background(rowBg())) {
        CardRow(onToggle, onLong, {
            PickLead(picked) {
                Box(Modifier.size(44.dp)) {
                    items.take(3).reversed().forEachIndexed { k, it2 ->
                        val n = minOf(items.size, 3) - 1 - k
                        Box(Modifier.align(Alignment.Center).offset(x = (n * 3).dp, y = (-n * 3).dp).graphicsLayer { rotationZ = n * 6f; scaleX = 1f - n * 0.08f; scaleY = scaleX }) { FileTile(it2, 40) }
                    }
                }
            }
        }, g.title, sub, action = {
            Icon(if (open) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore, if (open) tr("Zuklappen") else tr("Aufklappen"), Modifier.padding(end = 8.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }, onMore = onMore.takeIf { picked == null })
    }
    }
}

/** What is loading right now: each file with its folder, progress, speed and time left, and an X to stop it. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DownloadsSheet(onDismiss: () -> Unit) {
    val list = Repo.dlStats.entries.sortedBy { it.value.started }
    LaunchedEffect(list.isEmpty()) { if (list.isEmpty()) onDismiss() }
    val state = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val ctx = androidx.compose.ui.platform.LocalContext.current
    fun fmt(b: Long) = android.text.format.Formatter.formatShortFileSize(ctx, b)
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = state, containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
        Text("Downloads", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp))
        androidx.compose.foundation.lazy.LazyColumn(Modifier.fillMaxWidth().heightIn(max = 480.dp), contentPadding = PaddingValues(bottom = 24.dp)) {
            items(list, key = { it.key }) { (id, st) ->
                val frac = if (st.size > 0) (st.have.toFloat() / st.size).coerceIn(0f, 1f) else 0f
                val folder = st.chatId?.let { c -> Repo.folders.firstOrNull { it.id == c } }
                Row(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(st.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.MiddleEllipsis)
                        if (folder != null) Text(Repo.pathName(folder), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary, maxLines = 1,
                            modifier = Modifier.clickable { onDismiss(); Repo.select(folder) })
                        Spacer(Modifier.height(6.dp))
                        LinearProgressIndicator(progress = { frac }, Modifier.fillMaxWidth())
                        Spacer(Modifier.height(4.dp))
                        val left = if (st.speed > 1024) tr(" · {0}/s · noch {1}", fmt(st.speed.toLong()), Repo.hoursText(((st.size - st.have) / st.speed * 1000).toLong())) else if (st.size > 1) tr(" · warte auf Telegram …") else ""
                        Text(if (st.size > 1) tr("{0} von {1} · {2} %{3}", fmt(st.have), fmt(st.size), (frac * 100).toInt(), left) else tr("Startet …"),
                            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    IconButton({ Repo.cancelDownload(id) }) { Icon(Icons.Filled.Close, tr("Download abbrechen")) }
                }
            }
        }
    }
}

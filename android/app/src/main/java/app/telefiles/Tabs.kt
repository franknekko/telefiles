package app.telefiles

import androidx.compose.animation.*
import androidx.compose.animation.core.Spring
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.spring
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.material.icons.filled.RssFeed
import androidx.compose.material.icons.filled.SmartDisplay
import androidx.compose.ui.layout.layout
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.foundation.border
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.draw.clip
import androidx.compose.material3.IconButton
import androidx.compose.material.icons.filled.Tab
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.material.icons.filled.Forum
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DeleteForever
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.composed
import androidx.compose.foundation.draganddrop.dragAndDropSource
import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.ui.draganddrop.toAndroidDragEvent
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

/**
 * Tabs without a tab bar: while you hold files, the neighbouring tab peeks in at the screen edge (80 % / 20 %).
 * Only the open tab is live (Repo.selected); the other tabs just remember their folder.
 */
class TabState(folder: Long, mode: Int = 0, chat: Long = 0L) {
    var folder by mutableLongStateOf(folder)      // files mode: the folder that is open
    var mode by mutableIntStateOf(mode)           // 0 files, 1 chats
    var chat by mutableLongStateOf(chat)          // chats mode: the open chat (0 = the chat list)
    var snap by mutableStateOf<android.graphics.Bitmap?>(null)   // picture of the screen, shown when the tab peeks in
}

object Tabs {
    val list = mutableStateListOf(TabState(0L))    // always at least one tab; the open one is "live" (Repo.selected)
    var active by mutableIntStateOf(0)
    var tick by mutableIntStateOf(0)               // counts switches, for the slide-in animation
    var dir by mutableIntStateOf(0)                // -1 came from the left, 1 from the right
    /** Dateien: the search of the open folder (opened from the magnifier in the tab) and the "Papierkorb leeren" question. */
    var filesSearch by mutableStateOf(false)
    var emptyTrashAsk by mutableStateOf(false)
    var railHidden by mutableStateOf(false)        // the Dateien/Chats rail slides away while a list is scrolled down
    var listFits by mutableStateOf(true)           // everything of the open list is on the screen: then nothing collapses
    var overlayOpen by mutableStateOf(false)       // a viewer / editor / settings page covers the screen: the bottom bar hides
    const val MAX = 2
    var overview by mutableStateOf(false)          // the tab overview (all tabs as pictures) is open

    val cur get() = list[active.coerceIn(0, list.lastIndex)]
    val hasLeft get() = active > 0
    val hasRight get() = active < list.size - 1
    /** The right edge offers "new tab" while there is no right neighbour. */
    val canNew get() = !hasRight && list.size < MAX

    fun sync() { val s = Repo.selected ?: return; if (cur.mode == 0) { cur.folder = s.id; Repo.notePreview() } }

    private fun folderOf(id: Long): Folder? = Repo.folders.firstOrNull { it.id == id }
    fun titleOf(t: TabState): String = if (t.mode == 3) "YouTube" else if (t.mode == 2) tr("Kanäle") else if (t.mode == 1) (if (t.chat == 0L) tr("Chats") else Repo.chats[t.chat]?.s("title") ?: tr("Chat"))
        else folderOf(t.folder)?.let { if (it.isSaved) tr("Meine Dateien") else it.title } ?: tr("Ordner")

    private fun open(i: Int, d: Int) {
        railHidden = false
        active = i; dir = d; tick++
        val t = list[i]
        if (t.mode == 0) Repo.select(folderOf(t.folder) ?: Repo.savedFolder())
    }

    /** dir = -1: left neighbour, 1: right neighbour (or a new tab at the top level when there is none). */
    fun go(d: Int, mode: Int = 0) {
        sync()
        if (d > 0 && !hasRight) {
            if (list.size >= MAX) return
            val sid = Repo.savedFolder()?.id ?: return
            list.add(TabState(sid, mode).also { t -> t.snap = list.firstOrNull { it.mode == mode && (mode == 1 || it.folder == sid) && it.chat == 0L && it.snap != null }?.snap })
            open(list.size - 1, 1)
        } else if (d < 0 && hasLeft) open(active - 1, -1)
        else if (d > 0 && hasRight) open(active + 1, 1)
    }

    fun goTo(i: Int) {
        if (i == active || i !in list.indices) return
        sync(); open(i, if (i > active) 1 else -1)
    }

    fun closeAt(i: Int) {
        if (list.size < 2 || i !in list.indices || i == 0) return
        sync()
        if (i == active) { list.removeAt(i); open(i.coerceAtMost(list.size - 1), -1) }
        else { list.removeAt(i); if (i < active) active-- }
    }

    /** Takes a picture of the open tab first, then shows the overview. */
    fun showOverview(view: android.view.View) {
        sync()
        var done = false
        fun go() { if (!done) { done = true; overview = true } }
        Snap.grab(view, android.graphics.Rect(0, 0, view.rootView.width, view.rootView.height), 0.5f) { cur.snap = it; go() }
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ go() }, 500)
    }

    /** New tab with the current folder (from the plus menu). */
    fun newTab() {
        sync()
        if (list.size >= MAX) return
        val c = cur
        list.add(active + 1, TabState(if (c.mode == 0) c.folder else (Repo.savedFolder()?.id ?: c.folder), 0).also { if (c.mode == 0) it.snap = c.snap })
        open(active + 1, 1)
    }

    fun closeActive() {
        if (list.size < 2 || active == 0) return
        sync()
        list.removeAt(active)
        open(active.coerceAtMost(list.size - 1), -1)
    }

    /** The bottom bar: "Dateien" always lives in the first tab; Chats and Kanäle open in the second one, so your files stay on the left. */
    fun setMode(m: Int) {
        railHidden = false
        sync()
        if (m == 0) {
            if (cur.mode == 0) return
            if (active != 0 && list[0].mode == 0) { open(0, -1); return }
            val t = cur; t.mode = 0; tick++; dir = -1
            Repo.select(folderOf(t.folder) ?: Repo.savedFolder())
            return
        }
        if (list.size < 2) {
            val sid = Repo.savedFolder()?.id ?: return
            list.add(TabState(sid, m)); open(1, 1); return
        }
        val i = if (list[0].mode != 0) 0 else 1
        val t = list[i]
        if (i == active && t.mode == m) return
        t.mode = m
        if (i != active) open(i, if (i > active) 1 else -1) else { tick++; dir = 1 }
    }

    /** The folder icon on the right of the bottom bar: a second files tab (the folder it showed last time, or the one on the left). */
    fun openSecondFiles() {
        sync()
        if (list.size < 2) { list.add(TabState(list[0].folder, 0)); open(1, 1); return }
        val t = list[1]; t.mode = 0
        if (active != 1) open(1, 1) else { tick++; dir = 1; Repo.select(folderOf(t.folder) ?: Repo.savedFolder()) }
    }
    /** The "Dateien" chip on the left: always your first tab, always files. */
    fun openFirst() {
        sync()
        val t = list[0]
        if (t.mode != 0) { t.mode = 0; if (active == 0) { tick++; dir = -1; Repo.select(folderOf(t.folder) ?: Repo.savedFolder()); return } }
        if (active != 0) open(0, -1)
    }

    /** "In anderem Tab öffnen": the folder opens next to the one you are in (a second tab is made when there is none). */
    fun openInOther(f: Folder) {
        sync()
        if (list.size < MAX) { list.add(TabState(f.id, 0)); open(list.size - 1, 1); return }
        val i = if (active == 0) 1 else 0
        list[i].mode = 0; list[i].folder = f.id
        open(i, if (i > active) 1 else -1)
    }

    /** The folder open in the other tab (null when the other tab shows chats, or there is none). */
    fun otherFolder(): Folder? {
        if (list.size < 2) return null
        val o = list[if (active == 0) 1 else 0]
        return if (o.mode == 0) folderOf(o.folder) else null
    }

    // the one-time hint: as soon as two folders are open side by side, show once how to copy between them
    var hintShown by mutableStateOf(runCatching { Repo.app.getSharedPreferences("telefiles", android.content.Context.MODE_PRIVATE).getBoolean("hint_dragtabs", false) }.getOrDefault(false))
    fun hintDone() { hintShown = true; runCatching { Repo.app.getSharedPreferences("telefiles", android.content.Context.MODE_PRIVATE).edit().putBoolean("hint_dragtabs", true).apply() } }
    /** Where each tab is on the screen (window coordinates): dragged files that rest on a tab switch to it. */
    val tabRects = java.util.concurrent.ConcurrentHashMap<Int, androidx.compose.ui.geometry.Rect>()
    fun tabAt(p: Offset): Int? = tabRects.entries.firstOrNull { it.value.contains(p) }?.key?.let { if (it >= 1) 1 else 0 }?.takeIf { it < list.size }
}

/** The tabs at the bottom: "Dateien" on its own on the left; on the right what the second tab shows – a second folder, Chats or
 *  Kanäle. What is open shows its word, the rest only its icon. */
@Composable
fun RowScope.BottomTabs(enabled: Boolean, src: GlassSource? = null) {
    val cs = MaterialTheme.colorScheme
    val a = Tabs.active
    val t1 = Tabs.list.getOrNull(1)
    val right = a == 1
    val m1 = t1?.mode
    fun nameOf(i: Int): String {
        val t = Tabs.list.getOrNull(i) ?: return tr("Dateien")
        // the tab you are in shows the folder that is open right now
        if (i == a && t.mode == 0) Repo.selected?.let { return if (it.isSaved) tr("Meine Dateien") else it.title }
        return Tabs.titleOf(t)
    }
    val leftName = nameOf(0)
    // the chosen thing on the right is always written (a second folder, a chat, Kanäle, YouTube); nothing chosen there: only icons
    val rightName: String? = when (m1) { null -> null; 0 -> nameOf(1); 1 -> if (right) nameOf(1) else Tabs.titleOf(t1); 2 -> tr("Kanäle"); else -> "YouTube" }
    val base = MaterialTheme.typography.labelLarge
    val tm = androidx.compose.ui.text.rememberTextMeasurer()
    val density = androidx.compose.ui.platform.LocalDensity.current
    // the two bubbles share the width by what they hold; when it is tight the words get smaller and the icons move together –
    // the words stay whole (only on a really tiny screen they are shortened)
    BoxWithConstraints(Modifier.weight(1f).fillMaxHeight()) {
        val gap = 10.dp
        val avail = maxWidth - gap
        fun textW(t: String) = with(density) { tm.measure(t, base, maxLines = 1, softWrap = false).size.width.toDp() }
        val lt = textW(leftName)
        val rt = rightName?.let { textW(it) } ?: 0.dp
        // what is not text: bubble padding, chip padding, icons, the space between icon and word
        fun fixedL(pad: androidx.compose.ui.unit.Dp) = 8.dp + pad * 2 + 20.dp + 8.dp
        fun fixedR(pad: androidx.compose.ui.unit.Dp, namedPad: androidx.compose.ui.unit.Dp) = 8.dp + (20.dp + pad * 2) * 4 + (if (rightName != null) (namedPad - pad) * 2 + 8.dp else 0.dp)
        var pad = 8.dp; var namedPad = 12.dp; var scale = 1f
        var needL = fixedL(namedPad) + lt; var needR = fixedR(pad, namedPad) + rt
        if (needL + needR > avail) {
            // first closer together, then smaller words
            pad = 4.dp; namedPad = 8.dp
            val fixed = fixedL(namedPad) + fixedR(pad, namedPad)
            val k = ((avail - fixed) / (lt + rt).coerceAtLeast(1.dp)).coerceIn(0.62f, 1f)
            scale = k
            needL = fixedL(namedPad) + lt * k; needR = fixedR(pad, namedPad) + rt * k
        }
        // both fit in half: equal halves (calm); otherwise each gets what it needs and the rest goes to the other
        val wL = when {
            needL <= avail / 2 && needR <= avail / 2 -> avail / 2
            needL + needR <= avail -> if (needL > needR) avail - needR else needL
            else -> avail * (needL / (needL + needR))
        }
        val style = base.copy(fontSize = base.fontSize * scale)

        // [on]: this tab is the one you are in (strong colour); [named]: its word is written
        @Composable
        fun Chip(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, on: Boolean, plus: Boolean = false, named: Boolean = on, modifier: Modifier = Modifier, onTap: () -> Unit) {
            val bg by androidx.compose.animation.animateColorAsState(if (on) cs.secondaryContainer.copy(alpha = 0.9f) else if (named) cs.onSurface.copy(alpha = 0.07f) else androidx.compose.ui.graphics.Color.Transparent, label = "chip")
            Row(modifier.fillMaxHeight().clip(RoundedCornerShape(20.dp)).background(bg).clickable(enabled = enabled, onClick = onTap)
                .padding(horizontal = if (named) namedPad else pad), verticalAlignment = Alignment.CenterVertically) {
                Box {
                    Icon(icon, label, Modifier.size(20.dp), tint = if (on) cs.onSecondaryContainer else cs.onSurface)
                    if (plus) Box(Modifier.align(Alignment.BottomEnd).offset(x = 4.dp, y = 3.dp).size(11.dp).clip(androidx.compose.foundation.shape.CircleShape).background(cs.primary), contentAlignment = Alignment.Center) {
                        Icon(Icons.Filled.Add, null, Modifier.size(9.dp), tint = cs.onPrimary)
                    }
                }
                if (named) { Spacer(Modifier.width(8.dp)); Text(label, Modifier.weight(1f, fill = false), style = style, color = if (on) cs.onSecondaryContainer else cs.onSurface, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) }
            }
        }
        Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(gap)) {
            val wAnim by androidx.compose.animation.core.animateDpAsState(wL, spring(0.85f, Spring.StiffnessMediumLow), label = "tabsplit")
            Row(Modifier.width(wAnim).fillMaxHeight().glass(src, 24.dp).padding(4.dp).onGloballyPositioned { Tabs.tabRects[0] = it.boundsInWindow() }, horizontalArrangement = Arrangement.Center) {
                val t0 = Tabs.list.getOrNull(0)
                Chip(if (t0?.mode == 1) Icons.Filled.Forum else Icons.Filled.Folder, leftName, a == 0 || Tabs.list.size < 2, named = true, modifier = Modifier.weight(1f, fill = false)) {
                    if (a == 0 && Tabs.cur.mode == 0) { Repo.searchText = ""; Repo.trashReturn = null; Repo.savedFolder()?.let { Repo.select(it) } }   // a second tap: back to the start
                    else Tabs.openFirst()
                }
            }
            // the second tab – each of its buttons counts as the right tab when files are dragged onto it
            fun Modifier.rightTab(k: Int) = this.onGloballyPositioned { Tabs.tabRects[k] = it.boundsInWindow() }
            Row(Modifier.weight(1f).fillMaxHeight().glass(src, 24.dp).padding(4.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                fun Modifier.slot(sel: Boolean) = if (sel) this.weight(1f, fill = false) else this
                Box(Modifier.slot(m1 == 0).fillMaxHeight().rightTab(1)) {
                    if (t1 != null && t1.mode == 0) Chip(Icons.Filled.Folder, rightName ?: "", right, named = true) {
                        if (right) { Repo.searchText = ""; Repo.savedFolder()?.let { Repo.select(it) } } else Tabs.goTo(1)
                    } else Chip(Icons.Filled.Folder, tr("Zweiter Ordner"), false, plus = true) { Tabs.openSecondFiles() }
                }
                Box(Modifier.slot(m1 == 1).fillMaxHeight().rightTab(11)) { Chip(Icons.Filled.Forum, if (m1 == 1) rightName ?: tr("Chats") else tr("Chats"), right && m1 == 1, named = m1 == 1) { if (right && m1 == 1) Tabs.cur.chat = 0L else Tabs.setMode(1) } }
                Box(Modifier.slot(m1 == 2).fillMaxHeight().rightTab(12)) { Chip(Icons.Filled.RssFeed, tr("Kanäle"), right && m1 == 2, named = m1 == 2) { if (!(right && m1 == 2)) Tabs.setMode(2) } }
                Box(Modifier.slot(m1 == 3).fillMaxHeight().rightTab(13)) { Chip(Icons.Filled.SmartDisplay, "YouTube", right && m1 == 3, named = m1 == 3) { if (!(right && m1 == 3)) Tabs.setMode(3) } }
            }
        }
    }
}

/** Shown once, as soon as two folders are open in the two tabs: how to copy between them. */
@Composable
fun TabHint(src: GlassSource? = null) {
    val two = Tabs.list.size == 2 && Tabs.list.all { it.mode == 0 }
    androidx.compose.animation.AnimatedVisibility(two && !Tabs.hintShown && !DragDrop.active, enter = androidx.compose.animation.fadeIn() + androidx.compose.animation.slideInVertically { -it / 2 },
        exit = androidx.compose.animation.fadeOut()) {
        val cs = MaterialTheme.colorScheme
        Row(Modifier.padding(horizontal = 16.dp, vertical = 6.dp).fillMaxWidth().glass(src, 20.dp).padding(start = 14.dp, end = 4.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Filled.Tab, null, Modifier.size(20.dp), tint = cs.primary)
            Spacer(Modifier.width(10.dp))
            Text(tr("Zwei Ordner offen: halte eine Datei und zieh sie unten auf den anderen Ordner – er öffnet sich, loslassen kopiert sie hinein. Oder ⋮ → „Nach … kopieren“."),
                Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = cs.onSurface)
            androidx.compose.material3.TextButton({ Tabs.hintDone() }) { Text("OK") }
        }
    }
}

/** Holding files: they follow the finger over the whole screen; drop on a folder, or in the folder of the open tab. */
const val BUILD_STAMP = "23.11. 15:00"

object DragDrop {
    var active by mutableStateOf(false)
    var pos by mutableStateOf(Offset.Zero)
    var lastPos = Offset.Zero                      // last finger position, also while nothing is dragged
    var items by mutableStateOf<List<Item>>(emptyList())
    var folders by mutableStateOf<List<Folder>>(emptyList())
    var origin: Long? = null
    var startPos = Offset.Zero
    var started = 0L
    var zone by mutableIntStateOf(0)               // -1 left edge, 1 right edge, 0 middle
    var areaX by mutableFloatStateOf(0f)           // the content area in the window (the mode rail sits left of it)
    var areaW by mutableFloatStateOf(1f)
    var newKind by mutableIntStateOf(0)            // "Neuer Tab" card: 0 = Dateien (upper button), 1 = Chats (lower)
    val chatBounds = mutableStateMapOf<Long, LayoutCoordinates>()
    var hoverChat by mutableStateOf<Long?>(null)
    class Send(val chatId: Long, val items: List<Item>, val folders: List<Folder> = emptyList())
    var sendTo by mutableStateOf<Send?>(null)      // files dropped on a person: the little "add a message" dialog
    fun chatAt(p: Offset): Long? {
        for ((id, c) in chatBounds) if (c.isAttached && c.boundsInRoot().contains(p)) return id
        return null
    }
    var peekL by mutableFloatStateOf(0f)           // how far the neighbours peek in (px), follows the finger
    var peekR by mutableFloatStateOf(0f)
    var hover by mutableStateOf<Long?>(null)       // folder under the finger
    val bounds = mutableStateMapOf<Long, LayoutCoordinates>()
    var afterDrop: (() -> Unit)? = null
    var switched = false                           // a tab switch happened during this drag

    val rowBounds = mutableMapOf<String, LayoutCoordinates>()   // rows that can be picked up
    var ghost by mutableStateOf<android.graphics.Bitmap?>(null) // picture of the row under the finger
    var ghostShadow by mutableStateOf<android.graphics.Bitmap?>(null)
    var ghostMask: android.graphics.Bitmap? = null   // the glass outline (rounded), bent together with the picture
    var ghostRim: android.graphics.Bitmap? = null    // light on the rim of the glass
    val rowRadii = mutableMapOf<String, Pair<Float, Float>>()   // corner radius (dp) at the top / bottom of a row
    var ghostOrigin = Offset.Zero
    var lifted by mutableStateOf(false)            // the finger has really moved: only then the drag shows (a long press alone just selects)
    var flyBack by mutableStateOf(false)          // nothing was moved: the picture flies back to its place
    var goneItems by mutableStateOf<Set<String>>(emptySet())   // lifted out of the list while they are held
    var goneFolders by mutableStateOf<Set<Long>>(emptySet())
    private fun returnHome() {
        goneItems = emptySet(); goneFolders = emptySet()          // the rows open up again ...
        if (lifted && ghost != null && pos.x > -500f) flyBack = true else ghost = null   // ... and the picture flies into the gap
        lifted = false
    }
    var copy = false                               // files from a chat are copied, not moved
    private var gotStart = false

    /** The system drag & drop reports the finger: every screen has one of these as drop target. */
    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    val target = object : androidx.compose.ui.draganddrop.DragAndDropTarget {
        private fun track(e: androidx.compose.ui.draganddrop.DragAndDropEvent) {
            val a = e.toAndroidDragEvent()
            pos = Offset(a.x, a.y)
            if (!gotStart) { gotStart = true; startPos = pos }
            if (!lifted && (pos - startPos).getDistance() > 28f * Repo.app.resources.displayMetrics.density) {
                lifted = true
                if (!copy) { goneItems = items.map { it.id }.toSet(); goneFolders = folders.map { it.id }.toSet() }
            }
        }
        override fun onEntered(event: androidx.compose.ui.draganddrop.DragAndDropEvent) = track(event)
        override fun onMoved(event: androidx.compose.ui.draganddrop.DragAndDropEvent) = track(event)
        override fun onDrop(event: androidx.compose.ui.draganddrop.DragAndDropEvent): Boolean { track(event); drop(); return true }
        override fun onEnded(event: androidx.compose.ui.draganddrop.DragAndDropEvent) { if (active) cancel() }
    }

    fun begin(items: List<Item>, folders: List<Folder>, copy: Boolean = false, onDone: () -> Unit) {
        this.copy = copy
        if (items.isEmpty() && folders.isEmpty()) return
        this.items = items; this.folders = folders
        origin = Repo.selected?.id; afterDrop = onDone
        pos = Offset(-1000f, -1000f); startPos = pos; gotStart = false; zone = 0; hover = null; switched = false
        active = true; ghost = null; flyBack = false; lifted = false
    }

    /** Starts Android's own drag (the finger stays down after the long press). Its own shadow is invisible: DragLayer draws the real row. */
    fun startSystem(view: android.view.View, key: String) {
        if (!active) return
        ghost = null; ghostShadow = null
        val c = rowBounds[key]
        if (c != null && c.isAttached) {
            val r = c.boundsInWindow()
            ghostOrigin = Offset(r.left, r.top)
            val d = view.resources.displayMetrics.density
            val (rt, rb) = rowRadii[key] ?: (14f to 14f)
            Snap.grab(view, android.graphics.Rect(r.left.toInt(), r.top.toInt(), r.right.toInt(), r.bottom.toInt()), 1f) { raw ->
                // the held file becomes a piece of glass: round corners, its own background taken out, the page shows through
                if (active) {
                    val R = 20f * d
                    ghostMask = Snap.rounded(Snap.solid(raw.width, raw.height), R, R)
                    ghostRim = Snap.rim(raw.width, raw.height, R, 1.3f * d)
                    ghost = Snap.rounded(Snap.keyed(raw), R, R); ghostShadow = Snap.shadow(raw.width, raw.height, R, R, 14f * d)
                }
            }
        }
        Snap.grab(view, android.graphics.Rect(0, 0, view.rootView.width, view.rootView.height), 0.6f) { Tabs.cur.snap = it }
        val shadow = object : android.view.View.DragShadowBuilder(view) {
            override fun onProvideShadowMetrics(size: android.graphics.Point, touch: android.graphics.Point) { size.set(1, 1); touch.set(0, 0) }
            override fun onDrawShadow(canvas: android.graphics.Canvas) {}
        }
        val ok = view.startDragAndDrop(android.content.ClipData.newPlainText("telefiles", "drag"), shadow, null, 0)
        if (!ok) cancel()
    }

    private fun validTarget(f: Folder): Boolean {
        if (f.id == Repo.trashChatId()) return false
        if (folders.any { it.id == f.id || Repo.isDescendantOf(f.id, it.id) }) return false
        return true
    }

    /** The one entry being dragged, when it is pinned (its pin key: "f<id>" for a folder, the item id for a file). */
    fun pinnedKey(): String? {
        if (items.size + folders.size != 1) return null
        val k = folders.firstOrNull()?.let { "f${it.id}" } ?: items.first().id
        return k.takeIf { Repo.isPinned(it) }
    }
    fun folderAt(p: Offset): Folder? {
        for ((id, c) in bounds) {
            if (!c.isAttached) continue
            if (c.boundsInRoot().contains(p)) return Repo.folders.firstOrNull { it.id == id }?.takeIf { validTarget(it) }
        }
        return null
    }

    private fun moveInto(f: Folder) {
        // dropped on the Papierkorb: deleted, the same as "Löschen" (kept there 30 days)
        if (f.id == Repo.trashChatId()) {
            if (!copy) { items.filter { it.chatId != f.id }.forEach { Repo.delete(it) }; folders.filter { !it.isSaved && it.id != f.id }.forEach { Repo.trashFolder(it) } }
            return
        }
        if (items.isNotEmpty()) { if (copy) Repo.copyItems(items, f.id) else Repo.moveItems(items, f.id) }
        if (!copy) for (d in folders) Repo.moveFolder(d.id, if (f.isSaved) null else f.id)
    }

    fun drop() {
        val p = pos
        val cur = Repo.selected
        active = false; hover = null
        // a long press that was just lifted again only selects: nothing moves, the selection stays
        if (!switched && (p - startPos).getDistance() < 40f) { afterDrop = null; returnHome(); return }
        // chats tab: dropped on a person in the list, or anywhere in an open chat -> send dialog (copies, nothing leaves its folder)
        if (Tabs.cur.mode == 1 && (items.isNotEmpty() || folders.isNotEmpty()) && zone == 0) {
            val chat = chatAt(p) ?: Tabs.cur.chat.takeIf { it != 0L }
            if (chat != null) {
                sendTo = Send(chat, items, folders)
                goneItems = emptySet(); goneFolders = emptySet(); ghost = null; lifted = false
                afterDrop?.invoke(); afterDrop = null
                return
            }
        }
        val over = folderAt(p)
        var moved = true
        when {
            over != null -> moveInto(over)
            zone == 0 && Tabs.cur.mode == 0 && cur != null && (cur.id != origin || copy) && cur.id != Repo.trashChatId() && validTarget(cur) -> moveInto(cur)
            else -> moved = false
        }
        if (moved) {
            ghost = null; lifted = false
            // the moved rows stay hidden until the folder has reloaded (no flash of the old rows)
            val gi = goneItems; val gf = goneFolders
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ if (goneItems == gi && goneFolders == gf && !active) { goneItems = emptySet(); goneFolders = emptySet() } }, 4000)
        } else returnHome()
        afterDrop?.invoke(); afterDrop = null
    }

    fun cancel() { active = false; hover = null; returnHome(); afterDrop?.invoke(); afterDrop = null }
}

/** Pictures of parts of the screen (PixelCopy). */
object Snap {
    private fun path(w: Float, h: Float, top: Float, bottom: Float, dx: Float = 0f, dy: Float = 0f): android.graphics.Path {
        val p = android.graphics.Path()
        p.addRoundRect(dx, dy, dx + w, dy + h, floatArrayOf(top, top, top, top, bottom, bottom, bottom, bottom), android.graphics.Path.Direction.CW)
        return p
    }
    /** The picture with the same corners the row has in the list. */
    fun rounded(src: android.graphics.Bitmap, top: Float, bottom: Float): android.graphics.Bitmap {
        val out = android.graphics.Bitmap.createBitmap(src.width, src.height, android.graphics.Bitmap.Config.ARGB_8888)
        val c = android.graphics.Canvas(out)
        c.clipPath(path(src.width.toFloat(), src.height.toFloat(), top, bottom))
        c.drawBitmap(src, 0f, 0f, null)
        return out
    }
    fun solid(w: Int, h: Int): android.graphics.Bitmap = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.WHITE) }
    /** The row without its own card background: pixels of the background colour become see-through (soft at text edges). */
    fun keyed(src: android.graphics.Bitmap): android.graphics.Bitmap {
        val w = src.width; val h = src.height
        val px = IntArray(w * h); src.getPixels(px, 0, w, 0, 0, w, h)
        val bg = px[(h / 2) * w + (w - 4).coerceAtLeast(0)]
        val br = (bg shr 16) and 255; val bgG = (bg shr 8) and 255; val bb = bg and 255
        for (i in px.indices) {
            val c = px[i]
            val r = (c shr 16) and 255; val g = (c shr 8) and 255; val b = c and 255
            val dist = maxOf(Math.abs(r - br), Math.abs(g - bgG), Math.abs(b - bb))
            val a = ((dist - 6) / 60f).coerceIn(0f, 1f)
            if (a <= 0f) { px[i] = 0; continue }
            if (a >= 1f) continue
            // take the background back out of the mixed edge pixel, so text stays crisp on the glass
            fun un(x: Int, k: Int) = ((x - k * (1f - a)) / a).toInt().coerceIn(0, 255)
            px[i] = ((a * 255).toInt() shl 24) or (un(r, br) shl 16) or (un(g, bgG) shl 8) or un(b, bb)
        }
        return android.graphics.Bitmap.createBitmap(px, w, h, android.graphics.Bitmap.Config.ARGB_8888)
    }
    /** The light catching the rim of a glass card: bright top left, fading, a little again bottom right. */
    fun rim(w: Int, h: Int, r: Float, stroke: Float): android.graphics.Bitmap {
        val out = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
        val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            style = android.graphics.Paint.Style.STROKE; strokeWidth = stroke
            shader = android.graphics.LinearGradient(0f, 0f, w.toFloat(), h.toFloat(), intArrayOf(android.graphics.Color.argb(190, 255, 255, 255), android.graphics.Color.argb(15, 255, 255, 255), android.graphics.Color.argb(100, 255, 255, 255)), null, android.graphics.Shader.TileMode.CLAMP)
        }
        android.graphics.Canvas(out).drawRoundRect(stroke / 2, stroke / 2, w - stroke / 2, h - stroke / 2, r, r, p)
        return out
    }
    /** Soft blurred shadow, [blur] px wide; the bitmap is larger than the row by [blur]*2 on every side. */
    fun shadow(w: Int, h: Int, top: Float, bottom: Float, blur: Float): android.graphics.Bitmap {
        val m = blur * 2
        val out = android.graphics.Bitmap.createBitmap((w + 2 * m).toInt(), (h + 2 * m).toInt(), android.graphics.Bitmap.Config.ARGB_8888)
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        paint.color = android.graphics.Color.argb(120, 0, 0, 0)
        paint.maskFilter = android.graphics.BlurMaskFilter(blur, android.graphics.BlurMaskFilter.Blur.NORMAL)
        android.graphics.Canvas(out).drawPath(path(w.toFloat(), h.toFloat(), top, bottom, m, m), paint)
        return out
    }
    private fun window(view: android.view.View): android.view.Window? {
        var c: android.content.Context? = view.context
        while (c is android.content.ContextWrapper) { if (c is android.app.Activity) return c.window; c = c.baseContext }
        return null
    }
    fun grab(view: android.view.View, src: android.graphics.Rect, scale: Float, done: (android.graphics.Bitmap) -> Unit) {
        val w = window(view) ?: return
        if (src.width() < 2 || src.height() < 2) return
        try {
            val bmp = android.graphics.Bitmap.createBitmap((src.width() * scale).toInt().coerceAtLeast(1), (src.height() * scale).toInt().coerceAtLeast(1), android.graphics.Bitmap.Config.ARGB_8888)
            android.view.PixelCopy.request(w, src, bmp, { r -> if (r == android.view.PixelCopy.SUCCESS) done(bmp) }, android.os.Handler(android.os.Looper.getMainLooper()))
        } catch (_: Throwable) {}
    }
}

/** Marks a row that can be picked up (its picture follows the finger). */
fun Modifier.dragRow(key: String, top: Float = 14f, bottom: Float = 14f): Modifier = composed {
    DragDrop.rowRadii[key] = top to bottom
    DisposableEffect(key) { onDispose { DragDrop.rowBounds.remove(key) } }
    this.onGloballyPositioned { DragDrop.rowBounds[key] = it }
}

/** Marks a chat row as a place to drop files on (they are sent to that person). */
fun Modifier.chatDropTarget(chatId: Long): Modifier = composed {
    DisposableEffect(chatId) { onDispose { DragDrop.chatBounds.remove(chatId) } }
    this.onGloballyPositioned { DragDrop.chatBounds[chatId] = it }
}

/** Marks a folder row as a place to drop on. */
fun Modifier.dropTarget(folderId: Long): Modifier = composed {
    DisposableEffect(folderId) { onDispose { DragDrop.bounds.remove(folderId) } }
    this.onGloballyPositioned { DragDrop.bounds[folderId] = it }
}

/** Edge strips, the finger chip, hover timers. Place it last inside the full-screen Box. */
@Composable
fun BoxScope.DragLayer() {
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current
    val wDp = LocalConfiguration.current.screenWidthDp
    val wPx = with(density) { wDp.dp.toPx() }
    val showing = DragDrop.active && DragDrop.lifted
    val pos = DragDrop.pos

    val leftOn = Tabs.hasLeft
    val rightOn = Tabs.hasRight || Tabs.canNew
    // the neighbour on the side of the finger opens up (to 25 %), the other one shrinks (to 5 %)
    var areaX by remember { mutableStateOf(0f) }; var areaW by remember { mutableStateOf(wPx) }; var areaY by remember { mutableStateOf(0f) }; var areaH by remember { mutableStateOf(1f) }
    Spacer(Modifier.matchParentSize().onGloballyPositioned { val q = it.positionInWindow(); areaX = q.x; areaY = q.y; areaW = it.size.width.toFloat().coerceAtLeast(1f); areaH = it.size.height.toFloat() })
    SideEffect { DragDrop.areaX = areaX; DragDrop.areaW = areaW }
    val x = pos.x - areaX
    val tRaw = if (showing && pos.x > -500f) (x / areaW).coerceIn(0f, 1f) else 0.5f
    val t by animateFloatAsState(tRaw, spring(0.85f, Spring.StiffnessMediumLow), label = "peek")
    val peekL = areaW * (0.05f + 0.20f * (1f - t)); val peekR = areaW * (0.05f + 0.20f * t)
    val open by animateFloatAsState(if (showing) 1f else 0f, spring(0.9f, Spring.StiffnessMediumLow), label = "open")
    // read here (not only inside the SideEffect), so the last step of the closing animation – back to full size – is really applied
    val openNow = open
    SideEffect { DragDrop.peekL = if (leftOn && openNow > 0.001f) peekL * openNow else 0f; DragDrop.peekR = if (rightOn && openNow > 0.001f) peekR * openNow else 0f }
    LaunchedEffect(showing, DragDrop.flyBack) { if (!showing && !DragDrop.flyBack) { delay(700); if (!DragDrop.active || !DragDrop.lifted) { DragDrop.peekL = 0f; DragDrop.peekR = 0f } } }
    val zone = if (!showing) 0 else when {
        leftOn && x < peekL -> -1
        rightOn && x > areaW - peekR -> 1
        else -> 0
    }
    SideEffect { DragDrop.zone = zone }
    val newKind = if (pos.y < areaY + areaH / 2f) 0 else 1
    SideEffect { DragDrop.newKind = newKind }
    val kindNow by rememberUpdatedState(newKind)

    // switching tabs: the finger has to rest in the strip for a moment, and has to leave it before the next switch
    var armed by remember { mutableStateOf(true) }
    LaunchedEffect(zone, showing) {
        if (!showing || zone == 0) { armed = true; return@LaunchedEffect }
        if (!armed) return@LaunchedEffect
        delay(350)
        armed = false
        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        DragDrop.switched = true
        Tabs.go(zone, if (zone > 0 && !Tabs.hasRight) kindNow else 0)
    }

    // resting on a tab at the top switches to it (like the tabs in the Finder): drop the files in the folder that opens
    val overTab = if (showing) Tabs.tabAt(pos)?.takeIf { it != Tabs.active } else null
    LaunchedEffect(overTab) {
        val i = overTab ?: return@LaunchedEffect
        delay(450)
        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        DragDrop.switched = true
        Tabs.goTo(i)
    }

    // hovering over a folder for a while opens it (like in the Finder), the files stay in your hand
    // a pinned entry dragged over another pinned folder only changes the order, it is not put into it
    val over = if (showing && zone == 0 && Tabs.cur.mode == 0) DragDrop.folderAt(pos)?.takeUnless { f -> DragDrop.pinnedKey() != null && Repo.isPinned("f${f.id}") } else null
    val overChat = if (showing && zone == 0 && Tabs.cur.mode == 1) DragDrop.chatAt(pos) else null
    SideEffect { DragDrop.hoverChat = overChat }
    SideEffect { DragDrop.hover = over?.id }
    LaunchedEffect(over?.id) {
        val f = over ?: return@LaunchedEffect
        delay(800)
        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        Repo.select(f)
    }

    val stripL = with(density) { peekL.toDp() }; val stripR = with(density) { peekR.toDp() }
    val pop = spring<Float>(Spring.DampingRatioMediumBouncy, Spring.StiffnessMediumLow)
    AnimatedVisibility(showing && leftOn, Modifier.align(Alignment.CenterStart),
        enter = slideInHorizontally(spring(Spring.DampingRatioMediumBouncy, Spring.StiffnessMediumLow)) { -it } + fadeIn(),
        exit = slideOutHorizontally { -it } + fadeOut()) {
        Strip(Tabs.list.getOrNull(Tabs.active - 1), false, true, zone == -1, stripL)
    }
    AnimatedVisibility(showing && rightOn, Modifier.align(Alignment.CenterEnd),
        enter = slideInHorizontally(spring(Spring.DampingRatioMediumBouncy, Spring.StiffnessMediumLow)) { it } + fadeIn(),
        exit = slideOutHorizontally { it } + fadeOut()) {
        Strip(if (Tabs.hasRight) Tabs.list.getOrNull(Tabs.active + 1) else null, !Tabs.hasRight, false, zone == 1, stripR)
    }

    LaunchedEffect(DragDrop.flyBack) {
        if (!DragDrop.flyBack) return@LaunchedEffect
        val from = DragDrop.pos; val to = DragDrop.startPos
        val a = androidx.compose.animation.core.Animatable(0f)
        a.animateTo(1f, spring(0.62f, Spring.StiffnessMediumLow)) { DragDrop.pos = Offset(from.x + (to.x - from.x) * value, from.y + (to.y - from.y) * value) }
        DragDrop.flyBack = false; DragDrop.ghost = null
    }
    if (showing || DragDrop.flyBack) Ghost()
}

@Composable
private fun Strip(tab: TabState?, plus: Boolean, left: Boolean, hot: Boolean, width: androidx.compose.ui.unit.Dp) {
    // the neighbour is a card of the same size as the open tab (see tabLayer), lying beside it; only its inner part is on the screen
    val snap = tab?.snap ?: tab?.let { t -> Tabs.list.firstOrNull { it !== t && it.mode == t.mode && it.folder == t.folder && it.chat == t.chat && it.snap != null }?.snap }
    val title = if (plus) tr("Neuer Tab") else tab?.let { Tabs.titleOf(it) } ?: ""
    val view = androidx.compose.ui.platform.LocalView.current
    var top by remember { mutableStateOf(0f) }
    val cs = MaterialTheme.colorScheme
    val img = remember(snap) { snap?.asImageBitmap() }
    Box(Modifier.width(width).fillMaxHeight().clipToBounds().onGloballyPositioned { top = it.positionInWindow().y }) {
        // the neighbour is drawn live (what is really in it now), at full size, then shrunk like the open tab
        if (tab != null && !plus) Box(Modifier.layout { m, c ->
            val fw = DragDrop.areaW.toInt().coerceAtLeast(1); val fh = c.maxHeight
            val pl = m.measure(androidx.compose.ui.unit.Constraints.fixed(fw, fh))
            layout(c.maxWidth, fh) {
                pl.placeWithLayer(if (left) c.maxWidth - fw else 0, 0) {
                    val sw = DragDrop.areaW; val l = DragDrop.peekL; val r = DragDrop.peekR
                    val gap = 12.dp.toPx() * ((l + r) / (0.1f * sw)).coerceIn(0f, 1f)
                    val sc = ((sw - l - r - 2 * gap) / sw).coerceIn(0.5f, 1f)
                    transformOrigin = androidx.compose.ui.graphics.TransformOrigin(if (left) 1f else 0f, 0.5f)
                    scaleX = sc; scaleY = sc
                    shape = RoundedCornerShape(28.dp); clip = true
                }
            }
        }) { TabPreview(tab) }
        androidx.compose.foundation.Canvas(Modifier.fillMaxSize()) {
            val sw = DragDrop.areaW
            val l = DragDrop.peekL; val r = DragDrop.peekR
            val gap = 12.dp.toPx() * ((l + r) / (0.1f * sw)).coerceIn(0f, 1f)
            val sc = ((sw - l - r - 2 * gap) / sw).coerceIn(0.5f, 1f)
            val cw = sw * sc; val ch = size.height * sc
            val y0 = (size.height - ch) / 2f
            val x0 = if (left) size.width - cw else 0f
            val rad = 28.dp.toPx() * sc
            val card = androidx.compose.ui.graphics.Path().apply { addRoundRect(androidx.compose.ui.geometry.RoundRect(x0, y0, x0 + cw, y0 + ch, androidx.compose.ui.geometry.CornerRadius(rad))) }
            if (plus) clipPath(card) { drawRect(cs.surfaceContainer) }
            drawPath(card, if (hot) cs.primary else cs.outlineVariant, style = androidx.compose.ui.graphics.drawscope.Stroke(if (hot) 3.dp.toPx() else 1.dp.toPx()))
        }
        if (plus) {
            // a new tab: hold the file on "Dateien" or on "Chats" to open it as that
            Column(Modifier.align(Alignment.Center).padding(horizontal = 6.dp), verticalArrangement = Arrangement.spacedBy(14.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                listOf(0 to (Icons.Filled.Folder to tr("Dateien")), 1 to (Icons.Filled.Forum to tr("Chats"))).forEach { (k, v) ->
                    val on = hot && DragDrop.newKind == k
                    val sc by animateFloatAsState(if (on) 1.08f else 1f, spring(Spring.DampingRatioMediumBouncy, Spring.StiffnessMedium), label = "kind")
                    Surface(Modifier.graphicsLayerScale(sc), shape = RoundedCornerShape(18.dp), color = if (on) cs.primaryContainer else cs.surfaceContainerHighest,
                        border = androidx.compose.foundation.BorderStroke(if (on) 2.dp else 1.dp, if (on) cs.primary else cs.outlineVariant)) {
                        Column(Modifier.padding(horizontal = 8.dp, vertical = 12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            Icon(v.first, null, tint = if (on) cs.onPrimaryContainer else cs.onSurfaceVariant)
                            Spacer(Modifier.height(4.dp))
                            Text(v.second, fontSize = 11.sp, maxLines = 1, color = if (on) cs.onPrimaryContainer else cs.onSurface)
                        }
                    }
                }
            }
        } else if (false) Column(Modifier.align(if (img != null) Alignment.BottomCenter else Alignment.Center).padding(bottom = 24.dp, start = 4.dp, end = 4.dp),
            horizontalAlignment = Alignment.CenterHorizontally) {
            if (img == null) { Icon(Icons.Filled.Folder, null, tint = cs.onSurfaceVariant); Spacer(Modifier.height(6.dp)) }
            Surface(shape = RoundedCornerShape(10.dp), color = if (img != null) cs.surface.copy(alpha = 0.9f) else androidx.compose.ui.graphics.Color.Transparent) {
                Text(title, Modifier.padding(horizontal = 5.dp, vertical = 3.dp), fontSize = 11.sp, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis, color = cs.onSurface)
            }
        }
    }
}

/** A simple, live page of a tab (title, folders, files or chats), used for the neighbour card while files are held. */
@Composable
private fun TabPreview(t: TabState) {
    val cs = MaterialTheme.colorScheme
    Surface(Modifier.fillMaxSize(), color = cs.surfaceContainer) {
        Column(Modifier.fillMaxSize().padding(horizontal = 12.dp).padding(top = 16.dp)) {
            Text(Tabs.titleOf(t).let { if (it == tr("Meine Dateien")) tr("Meine Dateien") else it }, style = MaterialTheme.typography.headlineSmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 8.dp, top = 8.dp, bottom = 14.dp))
            val rowMod = Modifier.fillMaxWidth().padding(vertical = 1.dp).clip(RoundedCornerShape(14.dp)).background(cs.surfaceContainerLow).padding(horizontal = 10.dp, vertical = 8.dp)
            if (t.mode == 2) {
                Feed.items.take(12).forEach { it2 -> Row(rowMod, verticalAlignment = Alignment.CenterVertically) { FileTile(it2, 40); Spacer(Modifier.width(12.dp)); Text(Feed.textOf(it2).ifEmpty { it2.title }, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis) } }
            } else if (t.mode == 1) {
                val rev = Repo.chatsRev
                val list = remember(rev) { Repo.chats.values.filter { !Repo.isFolderChat(it) && it.i("id") != Repo.myUserId && it.s("title") != Repo.SETTINGS_TITLE }
                    .sortedByDescending { ChatData.order(it, "chatListMain") }.take(14) }
                val open = Repo.chats[t.chat]
                if (open != null) Row(rowMod, verticalAlignment = Alignment.CenterVertically) { Avatar(open, 40); Spacer(Modifier.width(12.dp)); Text(open.s("title") ?: tr("Chat"), style = MaterialTheme.typography.titleMedium, maxLines = 1) }
                else list.forEach { c -> Row(rowMod, verticalAlignment = Alignment.CenterVertically) { Avatar(c, 40); Spacer(Modifier.width(12.dp)); Text(c.s("title") ?: tr("Chat"), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis) } }
            } else {
                val f = Repo.folders.firstOrNull { it.id == t.folder }
                val subs = when {
                    f == null -> emptyList()
                    f.isSaved -> Repo.visibleChildren(f.id) + Repo.visibleChildren(null).filter { it.id != Repo.trashChatId() && !it.isSaved && it.id != f.id && Repo.visibleChildren(f.id).none { c -> c.id == it.id } }
                    else -> Repo.visibleChildren(f.id)
                }
                val items by produceState(Repo.previewCached(t.folder), t.folder) { runCatching { Repo.previewItems(t.folder) }.getOrNull()?.let { value = it } }
                subs.take(14).forEach { sf -> Row(rowMod, verticalAlignment = Alignment.CenterVertically) { FolderIcon(sf, 40); Spacer(Modifier.width(12.dp)); Text(sf.title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis) } }
                items.orEmpty().take((14 - subs.size).coerceAtLeast(0)).forEach { it2 -> Row(rowMod, verticalAlignment = Alignment.CenterVertically) { FileTile(it2, 40); Spacer(Modifier.width(12.dp)); Text(it2.title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis) } }
            }
        }
    }
}

/** The picked-up row follows the finger like a piece of silicone: the part under the finger moves first, the rest trails behind and swings back. */
@Composable
private fun Ghost() {
    val bmp = DragDrop.ghost ?: return
    val pop = remember { androidx.compose.animation.core.Animatable(0.965f) }
    LaunchedEffect(bmp) { pop.animateTo(1f, spring(Spring.DampingRatioLowBouncy, Spring.StiffnessMedium)) }
    var lag by remember { mutableStateOf(DragDrop.pos) }
    // held still for a while, the glass slowly melts like ice: the lower edge sags and now and then a drop falls off.
    // Any movement of the finger makes it firm again at once.
    var melt by remember { androidx.compose.runtime.mutableFloatStateOf(0f) }
    var frameTick by remember { androidx.compose.runtime.mutableLongStateOf(0L) }
    val drops = remember { ArrayList<MeltDrop>() }
    val dpx = LocalDensity.current.density
    LaunchedEffect(bmp) {
        var vx = 0f; var vy = 0f
        var last = androidx.compose.runtime.withFrameNanos { it }
        lag = DragDrop.pos
        var anchor = DragDrop.pos; var stillSince = last; var nextDrop = 0L
        while (true) {
            val now = androidx.compose.runtime.withFrameNanos { it }
            val dt = ((now - last) / 1e9f).coerceIn(0.001f, 0.03f); last = now
            val t = DragDrop.pos
            // stiffer and well damped: it follows closely and settles without swinging back and forth
            vx += (480f * (t.x - lag.x) - 34f * vx) * dt
            vy += (480f * (t.y - lag.y) - 34f * vy) * dt
            lag = Offset(lag.x + vx * dt, lag.y + vy * dt)
            if ((t - anchor).getDistance() > 8f * dpx || DragDrop.flyBack) { anchor = t; stillSince = now }
            val still = (now - stillSince) / 1e9f
            val want = ((still - 1.2f) / 1.6f).coerceIn(0f, 1f)
            melt = if (want > melt) melt + (want - melt) * (dt * 4f).coerceAtMost(1f) else melt + (want - melt) * (dt * 14f).coerceAtMost(1f)
            if (melt > 0.35f && now > nextDrop && drops.count { it.hang } == 0) {
                drops.add(MeltDrop(col = (4..10).random(), born = now, r = (4.5f + Math.random().toFloat() * 2f) * dpx, stop = (34f + Math.random().toFloat() * 30f) * dpx))
                nextDrop = now + 1_100_000_000L + (Math.random() * 600_000_000L).toLong()
            }
            for (d in drops) if (!d.hang && d.splashAt == 0L) {
                d.vy += 2400f * dpx * dt; d.y += d.vy * dt; d.fell += d.vy * dt
                if (d.fell >= d.stop) d.splashAt = now
            }
            drops.removeAll { it.splashAt != 0L && now - it.splashAt > 380_000_000L }
            if (melt > 0.001f || drops.isNotEmpty()) frameTick = now
        }
    }
    val count = DragDrop.items.size + DragDrop.folders.size
    val density = LocalDensity.current.density
    val paint = remember { android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG or android.graphics.Paint.FILTER_BITMAP_FLAG) }
    // the finger positions are window coordinates; this layer starts below the tab bar, so it is shifted back by its own place in the window
    var here by remember { mutableStateOf(Offset.Zero) }
    val src = LocalGlass.current
    val glassPainter = rememberGlassPainter()
    val maskPaint = remember { android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG or android.graphics.Paint.FILTER_BITMAP_FLAG).apply { xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.DST_IN) } }
    val inMask = remember { android.graphics.Paint().apply { xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.SRC_IN) } }
    val base = MaterialTheme.colorScheme.surfaceContainerHighest
    val dark = androidx.compose.foundation.isSystemInDarkTheme()
    val wash = if (android.os.Build.VERSION.SDK_INT >= 33) (if (dark) androidx.compose.ui.graphics.Color(0xFF121212).copy(alpha = 0.40f) else androidx.compose.ui.graphics.Color(0xFFFAFAFA).copy(alpha = 0.45f)) else base.copy(alpha = 0.7f)
    androidx.compose.foundation.Canvas(Modifier.fillMaxSize().onGloballyPositioned { here = it.positionInWindow() }) {
        val p0 = DragDrop.pos
        if (p0.x < -500f) return@Canvas
        val p = p0 - here
        val W = bmp.width.toFloat(); val H = bmp.height.toFloat()
        val gx = (DragDrop.startPos.x - DragDrop.ghostOrigin.x).coerceIn(0f, W)
        val gy = (DragDrop.startPos.y - DragDrop.ghostOrigin.y).coerceIn(0f, H)
        var tx = lag.x - p0.x; var ty = lag.y - p0.y
        val tl = kotlin.math.hypot(tx, ty); val maxT = 26f * density
        if (tl > maxT) { tx *= maxT / tl; ty *= maxT / tl }
        val cols = 14; val rows = 6
        val verts = FloatArray((cols + 1) * (rows + 1) * 2)
        val maxD = kotlin.math.hypot(W, H) / 2f
        val sw = DragDrop.areaW; val l = DragDrop.peekL; val r = DragDrop.peekR
        val gap = 12.dp.toPx() * ((l + r) / (0.1f * sw)).coerceIn(0f, 1f)
        val card = ((sw - l - r - 2 * gap) / sw).coerceIn(0.5f, 1f)     // the same size as the files in the smaller tab card
        val s = pop.value * card
        var i = 0
        for (r in 0..rows) for (c in 0..cols) {
            val dx = W * c / cols - gx; val dy = H * r / rows - gy
            val w = Math.pow((kotlin.math.hypot(dx, dy) / maxD).coerceAtMost(1.4f).toDouble(), 1.2).toFloat()
            // melting: the lower part sags, most in the middle, the top edge stays where it is
            val fy = r.toFloat() / rows
            val sag = melt * 12f * density * fy * fy * (0.55f + 0.45f * kotlin.math.sin(Math.PI * c / cols).toFloat())
            verts[i++] = p.x + dx * s + tx * w * 0.7f
            verts[i++] = p.y + dy * s + ty * w * 0.7f + sag
        }
        frameTick
        var L = Float.MAX_VALUE; var T = Float.MAX_VALUE; var Rr = -Float.MAX_VALUE; var B = -Float.MAX_VALUE
        for (k in verts.indices step 2) { L = minOf(L, verts[k]); Rr = maxOf(Rr, verts[k]); T = minOf(T, verts[k + 1]); B = maxOf(B, verts[k + 1]) }
        // soft shadow under the row
        DragDrop.ghostShadow?.let { sh ->
            val m = 28f * density
            drawIntoCanvas { c -> c.nativeCanvas.save(); c.nativeCanvas.scale(s, s, p.x, p.y); c.nativeCanvas.drawBitmap(sh, p.x - gx - m + tx * 0.5f / s, p.y - gy - m + 6f * density + ty * 0.5f / s, paint); c.nativeCanvas.restore() }
        }
        // liquid glass: the page behind, bent at the rim and blurred, cut to the (bent) rounded outline of the card
        val mask = DragDrop.ghostMask; val rim = DragDrop.ghostRim
        if (src != null && mask != null && Rr > L && B > T) {
            // first the (bent) rounded outline, then the glass drawn only INTO it: nothing of the square box around it
            // can show (a cut afterwards would only reach where the bent outline lies, not the box corners beside it)
            drawIntoCanvas {
                it.nativeCanvas.saveLayer(L - 2f, T - 2f, Rr + 2f, B + 2f, null)
                it.nativeCanvas.drawBitmapMesh(mask, cols, rows, verts, 0, null, 0, paint)
                it.nativeCanvas.saveLayer(L - 2f, T - 2f, Rr + 2f, B + 2f, inMask)
            }
            drawRect(base, Offset(L, T), androidx.compose.ui.geometry.Size(Rr - L, B - T))
            with(glassPainter) { paintAt(src, here, Offset(L, T), Rr - L, B - T, 20f * density * s) }
            drawRect(wash, Offset(L, T), androidx.compose.ui.geometry.Size(Rr - L, B - T))
            drawIntoCanvas { it.nativeCanvas.restore(); it.nativeCanvas.restore() }
            rim?.let { rb -> drawIntoCanvas { it.nativeCanvas.drawBitmapMesh(rb, cols, rows, verts, 0, null, 0, paint) } }
        }
        // the row itself, cut to the same rounded outline (its own square card edge must not show around the glass)
        if (mask != null && Rr > L && B > T) drawIntoCanvas {
            it.nativeCanvas.saveLayer(L - 2f, T - 2f, Rr + 2f, B + 2f, null)
            it.nativeCanvas.drawBitmapMesh(bmp, cols, rows, verts, 0, null, 0, paint)
            it.nativeCanvas.drawBitmapMesh(mask, cols, rows, verts, 0, null, 0, maskPaint)
            it.nativeCanvas.restore()
        } else drawIntoCanvas { it.nativeCanvas.drawBitmapMesh(bmp, cols, rows, verts, 0, null, 0, paint) }
        // the drops: they swell at the lower edge, let go, fall a little and burst on what lies below
        val nowNs = System.nanoTime()
        for (d in drops) {
            val bi = (rows * (cols + 1) + d.col) * 2
            if (d.hang) {
                val age = (nowNs - d.born) / 1e9f
                if (age > 0.45f) { d.hang = false; d.x = verts[bi]; d.y = verts[bi + 1] + d.r }
                else { glassDrop(Offset(verts[bi], verts[bi + 1] + d.r * 0.5f * (age / 0.45f)), d.r * (age / 0.45f).coerceIn(0.2f, 1f), d.r * (1f + 0.3f * (age / 0.45f)), dark); continue }
            }
            if (d.splashAt == 0L) glassDrop(Offset(d.x, d.y), d.r, d.r * (1f + (d.vy / (900f * density)).coerceIn(0f, 0.5f)), dark)
            else {
                val k = ((nowNs - d.splashAt) / 380_000_000f).coerceIn(0f, 1f)
                val a = (1f - k) * 0.55f
                drawOval(androidx.compose.ui.graphics.Color.White.copy(alpha = a), Offset(d.x - d.r * (1f + 3f * k), d.y - d.r * 0.4f * (1f + k)), androidx.compose.ui.geometry.Size(d.r * 2f * (1f + 3f * k), d.r * 0.8f * (1f + k)), style = androidx.compose.ui.graphics.drawscope.Stroke(1.2f * density))
                for (side in listOf(-1f, 1f)) drawCircle(androidx.compose.ui.graphics.Color.White.copy(alpha = a), d.r * 0.35f * (1f - k), Offset(d.x + side * d.r * (1f + 4f * k), d.y - d.r * 2.5f * k * (1.2f - k)))
            }
        }
        if (count > 1) {
            val cx = p.x - gx * s + W * s - 10f * density + tx; val cy = p.y - gy * s + 8f * density + ty
            drawCircle(androidx.compose.ui.graphics.Color(0xFF3F7BFF), 13f * density, Offset(cx, cy))
            drawIntoCanvas {
                val tp = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
                tp.color = android.graphics.Color.WHITE; tp.textSize = 13f * density; tp.textAlign = android.graphics.Paint.Align.CENTER; tp.isFakeBoldText = true
                it.nativeCanvas.drawText(count.toString(), cx, cy + 4.5f * density, tp)
            }
        }
    }
}

class MeltDrop(val col: Int, val born: Long, val r: Float, val stop: Float) {
    var hang = true; var x = 0f; var y = 0f; var vy = 0f; var fell = 0f; var splashAt = 0L
}

/** One drop of glass: clear body, a dark lower rim and a bright spot of light. [rx]/[ry]: width/height radii. */
private fun androidx.compose.ui.graphics.drawscope.DrawScope.glassDrop(c: Offset, rx: Float, ry: Float, dark: Boolean) {
    val tl = Offset(c.x - rx, c.y - ry); val sz = androidx.compose.ui.geometry.Size(rx * 2, ry * 2)
    drawOval(androidx.compose.ui.graphics.Brush.verticalGradient(listOf(androidx.compose.ui.graphics.Color.White.copy(alpha = if (dark) 0.40f else 0.45f), androidx.compose.ui.graphics.Color(0xFF8FB4E0).copy(alpha = if (dark) 0.55f else 0.5f)), startY = tl.y, endY = tl.y + sz.height), tl, sz)
    drawOval(if (dark) androidx.compose.ui.graphics.Color.White.copy(alpha = 0.55f) else androidx.compose.ui.graphics.Color.Black.copy(alpha = 0.25f), tl, sz, style = androidx.compose.ui.graphics.drawscope.Stroke(1f * density))
    drawCircle(androidx.compose.ui.graphics.Color.White.copy(alpha = 0.85f), rx * 0.28f, Offset(c.x - rx * 0.35f, c.y - ry * 0.35f))
}

private fun Modifier.graphicsLayerScale(s: Float): Modifier = this.graphicsLayer(scaleX = s, scaleY = s)


/** The whole screen can receive dragged files. */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
fun Modifier.dragObserver(): Modifier = this.dragAndDropTarget(shouldStartDragAndDrop = { DragDrop.active }, target = DragDrop.target)

/** Long press and keep the finger down: the row becomes a drag. [onStart] collects what is held. */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
fun Modifier.dragSource(onStart: () -> Unit): Modifier = this.dragAndDropSource(
    drawDragDecoration = { drawRoundRect(androidx.compose.ui.graphics.Color(0x883F7BFF), cornerRadius = androidx.compose.ui.geometry.CornerRadius(24f, 24f)) }
) { _ ->
    onStart()
    if (DragDrop.active) androidx.compose.ui.draganddrop.DragAndDropTransferData(android.content.ClipData.newPlainText("telefiles", "drag")) else null
}

/** Slide-in of the open tab after a switch (springy). The peeking while files are held is done in [tabLayer], without recomposing the screen. */
@Composable
fun rememberTabShift(): androidx.compose.animation.core.Animatable<Float, androidx.compose.animation.core.AnimationVector1D> {
    val w = with(LocalDensity.current) { LocalConfiguration.current.screenWidthDp.dp.toPx() }
    val shift = remember { androidx.compose.animation.core.Animatable(0f) }
    var seenTick by remember { mutableIntStateOf(Tabs.tick - 1) }
    LaunchedEffect(Tabs.tick) {
        if (seenTick == Tabs.tick) return@LaunchedEffect
        seenTick = Tabs.tick
        // calm and short: the new page comes in from a little to the side and fades in, no bouncing
        shift.snapTo(Tabs.dir * 0.08f * w)
        shift.animateTo(0f, androidx.compose.animation.core.tween(170, easing = androidx.compose.animation.core.FastOutSlowInEasing))
    }
    return shift
}

/** The open tab: while files are held it becomes a smaller card between the two neighbours, so nothing of it is covered. Read in the draw phase only (smooth, no recomposition). */
fun Modifier.tabLayer(slide: androidx.compose.animation.core.Animatable<Float, androidx.compose.animation.core.AnimationVector1D>): Modifier = this.graphicsLayer {
    val w = size.width
    val l = DragDrop.peekL; val r = DragDrop.peekR
    val gap = 12.dp.toPx() * ((l + r) / (0.1f * w)).coerceIn(0f, 1f)
    val sc = if (w > 0f) ((w - l - r - 2 * gap) / w).coerceIn(0.5f, 1f) else 1f
    scaleX = sc; scaleY = sc
    translationX = slide.value + (l - r) / 2f
    if (slide.value != 0f && w > 0f) alpha = 1f - (Math.abs(slide.value) / (0.08f * w)).coerceIn(0f, 1f) * 0.6f
    if (sc < 0.999f) { shape = RoundedCornerShape(28.dp); clip = true }
}


/** All tabs as pictures in a row you can scroll; tap opens, the cross closes, the last card makes a new tab. */
@Composable
fun TabOverview() {
    if (!Tabs.overview) return
    androidx.activity.compose.BackHandler { Tabs.overview = false }
    val wDp = LocalConfiguration.current.screenWidthDp
    val cardW = (wDp * 0.58f).dp
    val state = androidx.compose.foundation.lazy.rememberLazyListState(initialFirstVisibleItemIndex = (Tabs.active - 0).coerceAtLeast(0))
    Box(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color.Black.copy(alpha = 0.55f)).clickable(indication = null, interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }) { Tabs.overview = false }) {
        androidx.compose.foundation.lazy.LazyRow(Modifier.align(Alignment.Center).fillMaxWidth().fillMaxHeight(0.82f), state = state,
            contentPadding = PaddingValues(horizontal = ((wDp - wDp * 0.58f) / 2f).dp), horizontalArrangement = Arrangement.spacedBy(14.dp),
            flingBehavior = androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior(state)) {
            itemsIndexed(Tabs.list.toList()) { i, t ->
                val isCur = i == Tabs.active
                Surface(Modifier.width(cardW).fillMaxHeight().clickable { if (!isCur) Tabs.goTo(i); Tabs.overview = false },
                    shape = RoundedCornerShape(26.dp), color = MaterialTheme.colorScheme.surfaceContainer, shadowElevation = 10.dp,
                    border = androidx.compose.foundation.BorderStroke(if (isCur) 3.dp else 1.dp, if (isCur) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant)) {
                    Box(Modifier.fillMaxSize()) {
                        val snap = t.snap
                        if (snap != null) androidx.compose.foundation.Image(snap.asImageBitmap(), null, Modifier.fillMaxSize(), alignment = Alignment.TopCenter, contentScale = androidx.compose.ui.layout.ContentScale.Crop)
                        else Icon(if (t.mode == 1) Icons.Filled.Forum else Icons.Filled.Folder, null, Modifier.align(Alignment.Center).size(48.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        Surface(Modifier.align(Alignment.BottomCenter).padding(10.dp), shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f)) {
                            Text(Tabs.titleOf(t), Modifier.padding(horizontal = 12.dp, vertical = 6.dp), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                        }
                        if (Tabs.list.size > 1 && i > 0) Surface(Modifier.align(Alignment.TopEnd).padding(10.dp).size(40.dp).clickable { Tabs.closeAt(i) }, shape = androidx.compose.foundation.shape.CircleShape, color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f)) {
                            Box(contentAlignment = Alignment.Center) { Icon(Icons.Filled.Close, tr("Tab schließen"), Modifier.size(18.dp)) }
                        }
                    }
                }
            }
            if (Tabs.list.size < Tabs.MAX) item {
                Surface(Modifier.width(cardW * 0.6f).fillMaxHeight().clickable { Tabs.newTab(); Tabs.overview = false }, shape = RoundedCornerShape(26.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.9f), border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
                    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                        Icon(Icons.Filled.Add, null, Modifier.size(40.dp)); Spacer(Modifier.height(8.dp)); Text(tr("Neuer Tab"))
                    }
                }
            }
        }
    }
}


/** The tabs at the top: one pill with (at most) two tabs side by side; the open one is filled. A plus while there is only one. */
@Composable
fun TabStrip(view: android.view.View, src: GlassSource? = null) {
    val cs = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.statusBars.only(WindowInsetsSides.Top)).padding(start = 12.dp, end = 12.dp, top = 6.dp, bottom = 2.dp).height(44.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).fillMaxHeight().glass(src, 22.dp).padding(4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Tabs.list.toList().forEachIndexed { i, t ->
                val on = i == Tabs.active
                val bg by androidx.compose.animation.animateColorAsState(if (on) cs.surfaceContainerLowest else androidx.compose.ui.graphics.Color.Transparent, label = "tab")
                Surface(onClick = { Tabs.goTo(i) }, modifier = Modifier.weight(1f).fillMaxHeight().onGloballyPositioned { c -> Tabs.tabRects[i] = c.boundsInWindow() }, shape = RoundedCornerShape(18.dp), color = bg, shadowElevation = if (on) 2.dp else 0.dp) {
                    // an open chat: back arrow and the person's picture sit right in the tab (no extra header line in the chat)
                    val openChat = if (t.mode == 1 && t.chat != 0L) Repo.chats[t.chat] else null
                    if (on && openChat != null) {
                        // an open chat: the back arrow at the left edge of the tab, picture and name in the middle
                        Row(Modifier.padding(start = 4.dp, end = if (Tabs.list.size > 1) 4.dp else 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.size(40.dp).clip(androidx.compose.foundation.shape.CircleShape).clickable { t.chat = 0L }, contentAlignment = Alignment.Center) {
                                Icon(Icons.AutoMirrored.Filled.ArrowBack, tr("Zurück"), Modifier.size(18.dp), tint = cs.onSurface)
                            }
                            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Avatar(openChat, 24)
                                    Spacer(Modifier.width(8.dp))
                                    Text(Tabs.titleOf(t), style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis, color = cs.onSurface)
                                }
                            }
                            if (Tabs.list.size > 1 && i > 0) Box(Modifier.padding(start = 2.dp).size(36.dp).clip(androidx.compose.foundation.shape.CircleShape).clickable { Tabs.closeAt(i) }, contentAlignment = Alignment.Center) {
                                Icon(Icons.Filled.Close, tr("Tab schließen"), Modifier.size(15.dp), tint = cs.onSurfaceVariant)
                            } else Spacer(Modifier.width(if (Tabs.list.size > 1) 0.dp else 40.dp))      // keeps the name in the true middle
                        }
                    } else if (on && t.mode == 0 && Repo.selected?.let { !it.isSaved } == true) {
                        // an open folder: like a chat – back arrow, the folder's name in the middle, the magnifier (no extra title line in the page)
                        val f = Repo.selected!!
                        val isTrash = f.id == Repo.trashChatId()
                        Row(Modifier.padding(start = 4.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.size(40.dp).clip(androidx.compose.foundation.shape.CircleShape).clickable { if (Tabs.filesSearch) { Tabs.filesSearch = false; Repo.searchText = "" } else Repo.up() }, contentAlignment = Alignment.Center) {
                                Icon(Icons.AutoMirrored.Filled.ArrowBack, tr("Zurück"), Modifier.size(18.dp), tint = cs.onSurface)
                            }
                            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(if (isTrash) Icons.Filled.Delete else Icons.Filled.Folder, null, Modifier.size(16.dp), tint = if (isTrash) cs.onSurfaceVariant else folderColor(f.id))
                                    Spacer(Modifier.width(6.dp))
                                    Text(f.title, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis, color = cs.onSurface)
                                }
                            }
                            if (isTrash) Box(Modifier.size(40.dp).clip(androidx.compose.foundation.shape.CircleShape).clickable { Tabs.emptyTrashAsk = true }, contentAlignment = Alignment.Center) {
                                Icon(Icons.Filled.DeleteForever, tr("Papierkorb leeren"), Modifier.size(18.dp), tint = cs.onSurface)
                            }
                            Box(Modifier.size(40.dp).clip(androidx.compose.foundation.shape.CircleShape).clickable { if (Tabs.filesSearch) { Tabs.filesSearch = false; Repo.searchText = "" } else Tabs.filesSearch = true }, contentAlignment = Alignment.Center) {
                                Icon(if (Tabs.filesSearch) Icons.Filled.Close else Icons.Filled.Search, if (Tabs.filesSearch) tr("Suche beenden") else tr("Suchen"), Modifier.size(18.dp), tint = cs.onSurface)
                            }
                            if (Tabs.list.size > 1 && i > 0) Box(Modifier.size(36.dp).clip(androidx.compose.foundation.shape.CircleShape).clickable { Tabs.closeAt(i) }, contentAlignment = Alignment.Center) {
                                Icon(Icons.Filled.Close, tr("Tab schließen"), Modifier.size(15.dp), tint = cs.onSurfaceVariant)
                            }
                        }
                    } else
                    Row(Modifier.padding(start = 12.dp, end = if (on && Tabs.list.size > 1) 4.dp else 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
                        Icon(when (t.mode) { 1 -> Icons.Filled.Forum; 2 -> Icons.Filled.RssFeed; else -> Icons.Filled.Folder }, null, Modifier.size(16.dp), tint = if (on) cs.primary else cs.onSurfaceVariant)
                        Spacer(Modifier.width(8.dp))
                        Text(Tabs.titleOf(t), Modifier.weight(1f, fill = false), style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            color = if (on) cs.onSurface else cs.onSurfaceVariant)
                        if (on && Tabs.list.size > 1 && i > 0) Box(Modifier.padding(start = 2.dp).size(36.dp).clip(androidx.compose.foundation.shape.CircleShape).clickable { Tabs.closeAt(i) }, contentAlignment = Alignment.Center) {
                            Icon(Icons.Filled.Close, tr("Tab schließen"), Modifier.size(15.dp), tint = cs.onSurfaceVariant)
                        }
                    }
                }
            }
        }
        if (Tabs.list.size < Tabs.MAX) {
            Spacer(Modifier.width(8.dp))
            // a second folder next to the first one (to drag files between them)
            Box(Modifier.size(44.dp).glass(src, 22.dp).clickable { Tabs.newTab() }, contentAlignment = Alignment.Center) {
                Icon(Icons.Filled.Add, tr("Zweiten Ordner öffnen"), Modifier.size(20.dp), tint = cs.onSurface)
            }
        }
    }
}


/** Height of the floating audio player: pages leave this much room at the top (and give it up while you scroll down, so the page runs under the player). */
val LocalDockPad = androidx.compose.runtime.compositionLocalOf { 0.dp }

@Composable
fun DockSpace() {
    // the room stays the same while the player gets flatter: the page never jumps, it only moves when the player appears or goes away
    val pad = LocalDockPad.current
    val h by androidx.compose.animation.core.animateDpAsState(pad, spring(stiffness = Spring.StiffnessMediumLow), label = "dockspace")
    Spacer(Modifier.height(h))
}


/** A list does not end with a hard edge at the top: its first few pixels fade out (the bottom has the same in the main screen). */
fun Modifier.fadeTop(height: androidx.compose.ui.unit.Dp = 24.dp): Modifier = this
    .graphicsLayer(compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.Offscreen)
    .drawWithContent {
        drawContent()
        val h = height.toPx()
        drawRect(androidx.compose.ui.graphics.Brush.verticalGradient(0f to androidx.compose.ui.graphics.Color.Transparent, 1f to androidx.compose.ui.graphics.Color.Black, startY = 0f, endY = h),
            size = androidx.compose.ui.geometry.Size(size.width, h), blendMode = androidx.compose.ui.graphics.BlendMode.DstIn)
    }


/** The open list tells whether all of it is on the screen. If so, scrolling a little (the room left for the bars) collapses nothing
 *  and whatever was collapsed comes back. Only lists with more entries than fit let the player and the bars slide away. */
@Composable
fun ReportFits(state: androidx.compose.foundation.lazy.LazyListState) {
    LaunchedEffect(state) {
        androidx.compose.runtime.snapshotFlow { val li = state.layoutInfo; li.totalItemsCount > 0 && li.visibleItemsInfo.size >= li.totalItemsCount }
            .collect { Tabs.listFits = it; if (it) Tabs.railHidden = false }
    }
}
@Composable
fun ReportFits(state: androidx.compose.foundation.lazy.grid.LazyGridState) {
    LaunchedEffect(state) {
        androidx.compose.runtime.snapshotFlow { val li = state.layoutInfo; li.totalItemsCount > 0 && li.visibleItemsInfo.size >= li.totalItemsCount }
            .collect { Tabs.listFits = it; if (it) Tabs.railHidden = false }
    }
}

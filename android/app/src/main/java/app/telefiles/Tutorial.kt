package app.telefiles

import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.composed
import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.foundation.rememberScrollState
import androidx.compose.animation.core.animateFloat
import androidx.compose.ui.text.withStyle
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.focus.focusRequester
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.ViewList
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.*
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import kotlinx.coroutines.withContext
import androidx.compose.ui.unit.dp

/** One entry of the practice folder. [parts] are filled for a post that was merged from several (so it can be split again). */
private class TI(val id: Int, val title: String, val kind: String, val sub: String, val parts: List<TI> = emptyList())

private class Step(val title: String, val info: String, val task: String = "", val event: String? = null)

/** **bold** markup -> AnnotatedString. */
private fun md(t: String, bold: Color? = null): androidx.compose.ui.text.AnnotatedString = androidx.compose.ui.text.buildAnnotatedString {
    t.split("**").forEachIndexed { i, part ->
        if (i % 2 == 1) withStyle(androidx.compose.ui.text.SpanStyle(fontWeight = FontWeight.Bold, color = bold ?: Color.Unspecified)) { append(part) } else append(part)
    }
}

private val steps = listOf(
    Step(tr("Willkommen bei Telefiles"), tr("Telefiles macht aus **Telegram** einen Dateispeicher.\n\n• Jeder **Ordner** ist ein Telegram-Kanal\n• „Meine Dateien“ ist die oberste Ebene\n• Alles bleibt bei Telegram – auf keinem fremden Server"), tr("Übe in zwei Minuten alles an **Beispieldaten**. Deine echten Dateien bleiben unberührt.")),
    Step(tr("Ordner öffnen"), tr("Ordner funktionieren wie Verzeichnisse. Mit dem **Pfeil** oben links oder der **Zurück-Geste** gehst du eine Ebene hoch."), tr("Tippe auf **Beispiel-Ordner**."), "open"),
    Step(tr("Datei ansehen"), tr("Bilder, Videos, PDFs und Audios öffnen direkt in der App, Videos per **Stream**. Bei schlechter Verbindung hilft oben der **Papierflieger**: Er öffnet die Datei in der **Telegram-App**."), tr("Tippe auf **Urlaubsfoto.jpg** und probiere die Wischgesten."), "preview"),
    Step(tr("Mehrere auswählen"), tr("Mit einem **langen Druck** startest du die Auswahl. Danach genügt ein Tipp pro Eintrag."), tr("Halte **Notiz A** gedrückt, tippe dann auf **Notiz B**."), "sel2"),
    Step(tr("Posts zusammenfügen"), tr("Aus mehreren Posts wird einer – mit allen Texten und Dateien."), tr("Tippe oben auf das Symbol **Zusammenfügen** (zwei Pfeile)."), "merge"),
    Step(tr("Post bearbeiten"), tr("Du änderst Texte, ergänzt Dateien und nutzt Telegrams **KI-Werkzeuge** zum Korrigieren oder Übersetzen."), tr("Halte den neuen Post gedrückt, tippe oben auf die **drei Punkte** und wähle **Als Dokument bearbeiten**."), "edit"),
    Step(tr("Post wieder aufteilen"), tr("Was zusammengehört, lässt sich auch wieder trennen."), tr("Halte den Post gedrückt, tippe oben auf die **drei Punkte** und wähle **In einzelne Dateien ausbauen**."), "split"),
    Step(tr("Löschen"), tr("Gelöschtes landet im **Papierkorb** und ist **30 Tage** wiederherstellbar. Ein kurzes Wischen löst nichts aus – du musst die Zeile weit genug ziehen."), tr("Wische **Einkaufsliste** nach **links** und lass los."), "delete"),
    Step(tr("Verschieben"), tr("Genauso verschiebst du Einträge in einen anderen Ordner."), tr("Wische **Rechnung.pdf** nach **rechts**, lass los, öffne einen Ordner und tippe auf **Hierher verschieben**."), "move"),
    Step(tr("Suchen"), tr("Die Suche findet Dateien, Posts und Ordner in **allen** Ordnern – auch in Texten und im Inhalt von ZIP-Dateien."), tr("Tippe oben rechts auf die **Lupe** und gib **foto** ein."), "search"),
    Step(tr("Neu anlegen"), tr("Hier legst du Neues an: Ordner, Dokumente, Uploads."), tr("Tippe auf den **Plus-Knopf** unten rechts."), "plus"),
    Step(tr("ZIP-Dateien optimieren"), tr("Eine ZIP mit **Inhaltsverzeichnis** öffnest du wie einen Ordner: Du siehst alle Dateien darin und lädst **einzelne** herunter, ohne die ganze ZIP zu laden.\n\nFehlt das Verzeichnis, legst du es an: in der ZIP-Ansicht auf **Inhaltsverzeichnis anlegen** oder gesammelt unter **Menü → Einstellungen → ZIP-Dateien optimieren**. Das Handy liest dafür nur das **Ende** der Datei.\n\nGeteilte ZIPs (mehrere Teile) packt die **Mac-App** neu."), tr("Probier es später mit deinen ZIPs aus.")),
    Step(tr("Ordner teilen"), tr("Du kannst einen Ordner mit Freunden oder Kollegen teilen: **Ordner lange drücken** und oben auf das Symbol **Person mit Plus** tippen. Dann wählst du jemanden aus deinen **Telegram-Kontakten**.\n\nDie Person wird **Admin** des Ordners: Sie kann Dateien **hinzufügen, bearbeiten und löschen**, aber den Ordner selbst weder löschen noch umbenennen. Geteilte Ordner erkennst du an der **Person im Ordner-Symbol**.")),
    Step(tr("Gut zu wissen"), tr("• **Ordner lange drücken:** umbenennen, Farbe, teilen, ausblenden, in den Papierkorb\n• **Papierflieger in der Vorschau:** öffnet die Datei direkt in Telegram – hilft bei schwacher Verbindung\n• **Menü links oben:** ausgeblendete Ordner und Einstellungen\n• **Download:** Ein Tipp lädt die Datei. Der Ring mit **X** zeigt den Fortschritt und bricht ab\n• **Einstellungen:** Cache leeren und Limits\n• **Mac-App:** dieselben Funktionen, alles bleibt synchron")),
    Step(tr("Fertig!"), tr("Du kannst jetzt alles Wichtige.\n\nDen Rundgang findest du jederzeit unter **Menü → Tutorial**.")),
)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun TutorialScreen() {
    var step by remember { mutableIntStateOf(0) }
    var nextId by remember { mutableIntStateOf(100) }
    val today = remember { java.text.SimpleDateFormat(tr("d. MMM"), I18n.locale).format(java.util.Date()) }
    val older = remember { java.text.SimpleDateFormat(tr("d. MMM"), I18n.locale).format(java.util.Date(System.currentTimeMillis() - 6L * 86400_000)) }
    val items = remember {
        mutableStateListOf(
            TI(1, tr("Einkaufsliste"), "post", tr("{0} · Notiz · 12 Wörter", today)),
            TI(2, tr("Notiz A"), "post", tr("{0} · Notiz · 4 Wörter", today)),
            TI(3, tr("Notiz B"), "post", tr("{0} · Notiz · 6 Wörter", today)),
            TI(4, tr("Urlaubsfoto.jpg"), "image", "$today · 4032 × 3024 · 2,4 MB"),
            TI(5, tr("Rechnung.pdf"), "doc", "$today · 180 KB · PDF"),
            TI(6, tr("Fotos Sommer.zip"), "doc", "$today · 86 MB · ZIP"),
        )
    }
    var inFolder by remember { mutableStateOf(false) }
    var search by remember { mutableStateOf("") }
    val picked = remember { mutableStateListOf<Int>() }
    var previewOf by remember { mutableStateOf<TI?>(null) }
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val samples by produceState<List<Item>?>(null) { value = withContext(kotlinx.coroutines.Dispatchers.IO) { makeSamples(ctx) } }
    /** Opens the real editor on practice data; "Speichern" calls [onSaved] instead of sending to Telegram. */
    fun openEditor(title: String, name: String, text: String, onSaved: (String) -> Unit) {
        Repo.demoSaved = { n -> onSaved(n) }
        Repo.composing = ComposerModel(Repo.DEMO_CHAT, title, emptyList(), if (text.isBlank()) null else req("@type" to "formattedText", "text" to text, "entities" to emptyList<J>()), emptyList(), 1024, name)
    }
    DisposableEffect(Unit) { onDispose { Repo.composing = null; Repo.demoSaved = null } }
    var moveOf by remember { mutableStateOf<TI?>(null) }
    var searching by remember { mutableStateOf(false) }
    var moreMenu by remember { mutableStateOf(false) }
    var plusDialog by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf<String?>(null) }
    val s = steps[step]
    fun done(ev: String) { if (steps[step].event == ev) step++ }
    BackHandler { if (inFolder) { inFolder = false; picked.clear() } }
    val focusMgr = androidx.compose.ui.platform.LocalFocusManager.current
    val kb = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    LaunchedEffect(search) { if (search.trim().contains(tr("foto"), true) && steps[step].event == "search") { focusMgr.clearFocus(); kb?.hide(); done("search") } }
    val targets = remember { mutableStateMapOf<String, androidx.compose.ui.geometry.Rect>() }
    fun Modifier.mark(key: String) = this.onGloballyPositioned { targets[key] = it.boundsInRoot() }
    val mergedRow = items.firstOrNull { it.parts.isNotEmpty() }?.id

    Box(Modifier.fillMaxSize()) {
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.fillMaxSize().safeDrawingPadding()) {
            // ---- instruction card
            val dark = androidx.compose.foundation.isSystemInDarkTheme()
            val accent = if (dark) Color(0xFF8AB4F8) else Color(0xFF1A66D6)
            Card(Modifier.fillMaxWidth().padding(12.dp).mark("card").animateContentSize(spring(Spring.DampingRatioMediumBouncy, Spring.StiffnessMediumLow)),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.background.copy(alpha = 1f)), shape = RoundedCornerShape(24.dp),
                elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
                Column(Modifier.padding(horizontal = 18.dp, vertical = 14.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(tr("SCHRITT {0} / {1}", step + 1, steps.size), style = MaterialTheme.typography.labelSmall, color = accent, fontWeight = FontWeight.Bold,
                            modifier = Modifier.clip(RoundedCornerShape(50)).background(accent.copy(alpha = 0.14f)).padding(horizontal = 10.dp, vertical = 4.dp))
                        Spacer(Modifier.weight(1f))
                        if (step < steps.size - 1) TextButton({ Repo.finishTutorial() }) { Text(tr("Überspringen"), color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    }
                    LinearProgressIndicator(progress = { (step + 1f) / steps.size }, Modifier.fillMaxWidth().padding(vertical = 8.dp).height(4.dp).clip(RoundedCornerShape(50)),
                        color = accent, trackColor = accent.copy(alpha = 0.15f), gapSize = 0.dp, drawStopIndicator = {})
                    Column(Modifier.heightIn(max = 190.dp).verticalScroll(rememberScrollState())) {
                        Text(s.title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface)
                        Spacer(Modifier.height(6.dp))
                        Text(md(s.info), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, lineHeight = MaterialTheme.typography.bodyMedium.lineHeight * 1.15f)
                    }
                    if (s.task.isNotEmpty()) {
                        Spacer(Modifier.height(12.dp))
                        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(accent.copy(alpha = 0.12f)).padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(if (s.event == null) Icons.Filled.Lightbulb else Icons.Filled.TouchApp, null, tint = accent)
                            Spacer(Modifier.width(10.dp))
                            Column {
                                Text(if (s.event == null) tr("ZUM START") else tr("DEINE AUFGABE"), style = MaterialTheme.typography.labelSmall, color = accent, fontWeight = FontWeight.Bold)
                                Text(md(s.task, accent), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
                            }
                        }
                    }
                    Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                        if (s.event != null) TextButton({ step++ }) { Text(tr("Schritt überspringen"), color = MaterialTheme.colorScheme.onSurfaceVariant) }
                        if (s.event == null) Button({ if (step == steps.size - 1) Repo.finishTutorial() else step++ }, modifier = Modifier.mark("weiter"), colors = ButtonDefaults.buttonColors(containerColor = accent, contentColor = if (dark) Color(0xFF062E6F) else Color.White)) {
                            Text(if (step == steps.size - 1) tr("Los geht’s") else tr("Weiter"))
                        }
                    }
                }
            }

            // ---- practice area (looks like the real list)
            val sel = picked.mapNotNull { id -> items.firstOrNull { it.id == id } }
            if (picked.isNotEmpty()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton({ picked.clear() }) { Icon(Icons.Filled.Close, tr("Auswahl beenden")) }
                    Text("${picked.size}", style = MaterialTheme.typography.titleLarge, maxLines = 1, modifier = Modifier.weight(1f).padding(start = 4.dp))
                    IconButton({ note = tr("Öffnet das Android-Teilen-Menü") }) { Icon(Icons.Filled.Share, tr("Teilen")) }
                    if (sel.size == 1) IconButton({ note = tr("Zeigt Größe, Datum und Typ") }) { Icon(Icons.Filled.Info, tr("Informationen")) }
                    if (sel.size == 1) IconButton({ note = tr("Hier würdest du den Namen ändern") }) { Icon(Icons.Filled.Edit, tr("Umbenennen")) }
                    if (sel.size >= 2) IconButton({
                        val chosen = sel.toList()
                        openEditor(tr("Posts zusammenfügen"), "", chosen.joinToString("\n\n") { it.title }) { n ->
                            val merged = TI(nextId++, n.ifBlank { chosen.joinToString(" + ") { it.title } }, "post", tr("{0} · Post · {1} Dateien", today, chosen.size), chosen)
                            items.removeAll(chosen.toSet()); items.add(0, merged); picked.clear(); done("merge")
                        }
                    }, Modifier.mark("merge")) { Icon(Icons.Filled.CallMerge, tr("Zusammenfügen")) }
                    IconButton({ moveOf = sel.firstOrNull() }) { Icon(Icons.Filled.DriveFileMove, tr("Verschieben")) }
                    IconButton({ items.removeAll(sel.toSet()); picked.clear(); note = tr("Im Papierkorb – 30 Tage wiederherstellbar") }) { Icon(Icons.Filled.Delete, tr("Löschen")) }
                    if (sel.size == 1 && sel[0].kind == "post") Box {
                        IconButton({ moreMenu = true }, Modifier.mark("more")) { Icon(Icons.Filled.MoreVert, tr("Mehr")) }
                        GlassDropdownMenu(moreMenu, { moreMenu = false }) {
                            if (sel[0].parts.isNotEmpty()) DropdownMenuItem(modifier = Modifier.tutPulse(s.event == "split", 8.dp), text = { Text(tr("In einzelne Dateien ausbauen")) }, leadingIcon = { Icon(Icons.Filled.CallSplit, null) }, onClick = {
                                moreMenu = false
                                val at = items.indexOf(sel[0]); val parts = sel[0].parts
                                items.removeAt(at); items.addAll(at, parts); picked.clear(); done("split")
                            })
                            DropdownMenuItem(modifier = Modifier.tutPulse(s.event == "edit", 8.dp), text = { Text(tr("Als Dokument bearbeiten…")) }, leadingIcon = { Icon(Icons.Filled.EditNote, null) }, onClick = { moreMenu = false; val e = sel[0]; openEditor(tr("Post bearbeiten"), e.title, tr("Hier steht der Text des Posts.")) { n -> val at = items.indexOf(e); if (at >= 0) items[at] = TI(e.id, n.ifBlank { e.title }, e.kind, e.sub, e.parts); picked.clear(); done("edit") } })
                        }
                    }
                }
            } else {
                if (inFolder) {
                    val focus = remember { androidx.compose.ui.focus.FocusRequester() }
                    LaunchedEffect(searching) { if (searching) runCatching { focus.requestFocus() } }
                    Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 8.dp).height(52.dp), verticalAlignment = Alignment.CenterVertically) {
                        IconButton({ if (searching) { searching = false; search = "" } else inFolder = false }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, tr("Zurück")) }
                        if (searching || search.isNotEmpty()) {
                            Box(Modifier.weight(1f)) {
                                if (search.isEmpty()) Text(if (steps[step].event == "search") tr("Tippe: foto") else tr("Suchen"), color = MaterialTheme.colorScheme.onSurfaceVariant)
                                androidx.compose.foundation.text.BasicTextField(search, { search = it }, singleLine = true,
                                    textStyle = MaterialTheme.typography.titleMedium.copy(color = MaterialTheme.colorScheme.onSurface),
                                    cursorBrush = androidx.compose.ui.graphics.SolidColor(MaterialTheme.colorScheme.primary), modifier = Modifier.fillMaxWidth().focusRequester(focus))
                            }
                            IconButton({ searching = false; search = "" }) { Icon(Icons.Filled.Close, tr("Suche beenden")) }
                        } else {
                            Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                                Text("Telefiles", Modifier.padding(horizontal = 6.dp, vertical = 6.dp), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                                Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
                                Text(tr("Beispiel-Ordner"), Modifier.padding(horizontal = 6.dp, vertical = 6.dp), style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onSurface, maxLines = 1)
                            }
                            IconButton({ searching = true }, Modifier.mark("search")) { Icon(Icons.Filled.Search, tr("Suchen")) }
                        }
                    }
                } else {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Surface(shape = RoundedCornerShape(28.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh, modifier = Modifier.weight(1f).height(52.dp)) {
                            Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Filled.Menu, tr("Menü"), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                Spacer(Modifier.width(12.dp))
                                Text(tr("In Telefiles suchen"), Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                                Icon(Icons.Filled.Refresh, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                val rows: List<TI> = if (!inFolder) listOf(TI(-1, tr("Beispiel-Ordner"), "folder", tr("Geändert {0}", today)), TI(-2, tr("Archiv"), "folder", tr("Geändert {0}", older)))
                    else items.filter { search.isBlank() || it.title.contains(search.trim(), true) }
                val listState = androidx.compose.foundation.lazy.rememberLazyListState()
                // bring the row you have to touch into view
                LaunchedEffect(step, inFolder, rows.size) {
                    val id = when (s.event) { "preview" -> 4; "sel2" -> 2; "delete" -> 1; "move" -> 5; "edit", "split" -> mergedRow; else -> null }
                    val idx = rows.indexOfFirst { it.id == id }
                    if (id != null && idx >= 0) listState.animateScrollToItem(idx)
                }
                LazyColumn(state = listState, modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 96.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    // the same bar as in the real list: sorting, type filter, list / gallery
                    item(key = "header") {
                        Surface(Modifier.padding(vertical = 4.dp).fillMaxWidth(), shape = RoundedCornerShape(20.dp), color = cardColor()) {
                            Row(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                                Row(Modifier.padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Text(tr("Name"), style = MaterialTheme.typography.titleSmall)
                                    Spacer(Modifier.width(8.dp))
                                    Surface(shape = androidx.compose.foundation.shape.CircleShape, color = MaterialTheme.colorScheme.surfaceContainerHighest) { Icon(Icons.Filled.ArrowUpward, null, Modifier.padding(6.dp).size(18.dp)) }
                                }
                                Icon(Icons.Filled.FilterList, null, Modifier.padding(horizontal = 8.dp, vertical = 6.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                Spacer(Modifier.weight(1f))
                                Row(Modifier.clip(RoundedCornerShape(20.dp))) {
                                    ViewToggle(Icons.AutoMirrored.Filled.ViewList, true) { note = tr("Hier wechselst du zwischen Liste und Galerie") }
                                    ViewToggle(Icons.Filled.PhotoLibrary, false) { note = tr("Hier wechselst du zwischen Liste und Galerie") }
                                }
                            }
                        }
                    }
                    itemsIndexed(rows, key = { _, it -> it.id }) { i, it ->
                        Box(Modifier.animateItem(fadeInSpec = tween(200), placementSpec = spring(Spring.DampingRatioMediumBouncy, Spring.StiffnessMediumLow), fadeOutSpec = tween(160)).mark("row:${it.id}")) {
                            CompositionLocalProvider(LocalRowShape provides rowShape(i, rows.size)) {
                                BounceSwipe(enabled = inFolder && picked.isEmpty(), onMove = { moveOf = it }, onDelete = {
                                    items.remove(it); note = tr("„{0}“ liegt jetzt im Papierkorb", it.title); done("delete")
                                }) {
                                    Box(Modifier.clip(LocalRowShape.current).background(rowBg())) {
                                        CardRow(onClick = {
                                            when {
                                                it.kind == "folder" -> if (it.id == -1) { inFolder = true; done("open") }
                                                picked.isNotEmpty() -> { if (it.id in picked) picked.remove(it.id) else picked.add(it.id); if (picked.size >= 2) done("sel2") }
                                                it.kind == "image" -> { if (samples != null) previewOf = it else note = tr("Einen Moment …") }
                                                else -> note = tr("Im Tutorial kannst du das Foto öffnen")
                                            }
                                        }, onLongClick = { if (it.kind != "folder") { if (it.id in picked) picked.remove(it.id) else picked.add(it.id); if (picked.size >= 2) done("sel2") } },
                                            leading = { PickLead(if (picked.isNotEmpty() && it.kind != "folder") it.id in picked else null) { TutIcon(it) } }, title = it.title, sub = it.sub)
                                    }
                                }
                            }
                        }
                    }
                }
                // the same expanding plus menu as in the real app
                BackHandler(enabled = plusDialog) { plusDialog = false; done("plus") }
                FloatingActionButtonMenu(expanded = plusDialog, modifier = Modifier.align(Alignment.BottomEnd).padding(8.dp), button = {
                    ToggleFloatingActionButton(checked = plusDialog, onCheckedChange = { plusDialog = it; if (!it) done("plus") }, modifier = Modifier.mark("fab"), containerColor = ToggleFloatingActionButtonDefaults.containerColor(tile("doc").first, tile("doc").second)) {
                        val icon by remember { derivedStateOf { if (checkedProgress > 0.5f) Icons.Filled.Close else Icons.Filled.Add } }
                        Icon(icon, tr("Neu"), tint = if (checkedProgress > 0.5f) tile("doc").first else tile("doc").second)
                    }
                }) {
                    FloatingActionButtonMenuItem(onClick = { plusDialog = false; note = tr("Legt einen neuen Telegram-Kanal als Ordner an"); done("plus") }, icon = { Icon(Icons.Filled.CreateNewFolder, null) }, text = { Text(tr("Neuer Ordner")) }, containerColor = tile("doc").first, contentColor = tile("doc").second)
                    FloatingActionButtonMenuItem(onClick = { plusDialog = false; note = tr("Lädt einen ganzen Ordner samt Unterordnern hoch"); done("plus") }, icon = { Icon(Icons.Filled.CloudUpload, null) }, text = { Text(tr("Ordner hochladen")) }, containerColor = tile("doc").first, contentColor = tile("doc").second)
                    if (inFolder) {
                        FloatingActionButtonMenuItem(onClick = { plusDialog = false; note = tr("Schreibt einen Post mit Text und Medien"); done("plus") }, icon = { Icon(Icons.Filled.EditNote, null) }, text = { Text(tr("Neues Dokument")) }, containerColor = tile("doc").first, contentColor = tile("doc").second)
                        FloatingActionButtonMenuItem(onClick = { plusDialog = false; note = tr("Lädt Dateien in den geöffneten Ordner"); done("plus") }, icon = { Icon(Icons.Filled.CloudUpload, null) }, text = { Text(tr("Dateien hochladen")) }, containerColor = tile("doc").first, contentColor = tile("doc").second)
                    }
                }
                if (plusDialog && s.event == "plus") TutHint(tr("Tippe auf einen Eintrag – oder auf ✕ zum Schließen"), Modifier.align(Alignment.Center).padding(24.dp))
                note?.let { n ->
                    LaunchedEffect(n) { kotlinx.coroutines.delay(2500); if (note == n) note = null }
                    Surface(Modifier.align(Alignment.BottomCenter).padding(bottom = 24.dp, start = 16.dp, end = 88.dp), shape = RoundedCornerShape(50), color = MaterialTheme.colorScheme.inverseSurface) {
                        Text(n, color = MaterialTheme.colorScheme.inverseOnSurface, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.labelLarge)
                    }
                }
            }
        }
    }

    // ---- spotlight: everything except the thing to press is dimmed
    val anyDialog = previewOf != null || Repo.composing != null || moveOf != null || plusDialog || moreMenu
    val tKey: String? = when (s.event) {
        "open" -> "row:-1"; "preview" -> "row:4"
        "sel2" -> if (picked.isEmpty()) "row:2" else "row:3"
        "merge" -> "merge"
        "edit" -> if (picked.isEmpty()) "row:$mergedRow" else "more"
        "split" -> if (picked.isEmpty()) "row:$mergedRow" else "more"
        "delete" -> "row:1"; "move" -> "row:5"; "search" -> if (searching) null else "search"; "plus" -> "fab"
        else -> if (s.event == null) "weiter" else null
    }
    val tRect = tKey?.let { targets[it] }
    // info steps: the practice list below is not touchable, only "Weiter" is
    if (s.event == null && !anyDialog) targets["card"]?.let { c ->
        Box(Modifier.offset { androidx.compose.ui.unit.IntOffset(0, c.bottom.toInt()) }.fillMaxSize().pointerInput(Unit) {
            awaitPointerEventScope { while (true) { awaitPointerEvent().changes.forEach { it.consume() } } }
        })
    }
    if (tRect != null && !anyDialog) Spotlight(tRect, targets["card"], when (s.event) { "delete" -> tr("◀  Nach links wischen"); "move" -> tr("Nach rechts wischen  ▶"); "sel2", "edit", "split" -> if (picked.isEmpty()) tr("Lange drücken") else null; else -> null })
    }

    // the real viewer (zoom, swipe to the next picture, swipe up for details, swipe down to close) with sample pictures
    if (previewOf != null) samples?.let { s -> FileViewer(s, s.indexOfFirst { it.title == previewOf!!.title }.coerceAtLeast(0), tutHint = tr("Wische nach LINKS: nächstes Bild\nnach OBEN: Details · nach UNTEN: schließen")) { previewOf = null; done("preview") } }
    // the real editor
    Repo.composing?.let { m -> Box(Modifier.fillMaxSize().safeDrawingPadding()) { ComposerScreen(m) } }
    // inside the editor: point at the send button (the paper plane, top right)
    if (Repo.composing != null && (s.event == "merge" || s.event == "edit")) tutSendRect?.let { Spotlight(it, null, tr("Zum Posten tippen")) }
    moveOf?.let { m ->
        TutPickFolder(close = { moveOf = null }) { name ->
            items.removeAll(items.filter { x -> x.id in picked }.toSet()); items.remove(m); picked.clear(); moveOf = null; note = tr("Verschoben nach „{0}“", name); done("move")
        }
    }
}

@Composable
private fun TutIcon(t: TI) {
    // same icons and tile colors as the real list
    if (t.kind == "folder") { PaperFolder(if (t.id == -1) Color(0xFF8AB4F8) else Color(0xFFA1887F), 44.dp); return }
    val symbol = when (t.kind) { "post" -> "post"; "image" -> "photo"; else -> "doc" }
    val (bg, fg) = tile(symbol)
    Box(Modifier.size(44.dp).clip(SquircleShape).background(bg), contentAlignment = Alignment.Center) { Icon(iconFor(symbol), null, tint = fg) }
}

@Composable
private fun Spotlight(target: androidx.compose.ui.geometry.Rect, card: androidx.compose.ui.geometry.Rect?, hint: String?) {
    val density = androidx.compose.ui.platform.LocalDensity.current
    val pad = with(density) { 6.dp.toPx() }
    val screenW = with(density) { androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp.dp.toPx() }
    val goal = androidx.compose.ui.geometry.Rect(target.left - pad, target.top - pad, target.right + pad, target.bottom + pad)
    val r by androidx.compose.animation.core.animateRectAsState(goal, spring(Spring.DampingRatioMediumBouncy, Spring.StiffnessLow), label = "spot")
    val anim = androidx.compose.animation.core.rememberInfiniteTransition(label = "pulse")
    val pulse by anim.animateFloat(0f, 1f, androidx.compose.animation.core.infiniteRepeatable(tween(1300)), label = "p")
    val nudge by anim.animateFloat(0f, 1f, androidx.compose.animation.core.infiniteRepeatable(tween(900), androidx.compose.animation.core.RepeatMode.Reverse), label = "n")
    androidx.compose.foundation.Canvas(Modifier.fillMaxSize()) {
        val corner = androidx.compose.ui.geometry.CornerRadius(18.dp.toPx())
        val path = androidx.compose.ui.graphics.Path().apply {
            fillType = androidx.compose.ui.graphics.PathFillType.EvenOdd
            addRect(androidx.compose.ui.geometry.Rect(0f, 0f, size.width, size.height))
            addRoundRect(androidx.compose.ui.geometry.RoundRect(r, corner))
            card?.let { addRoundRect(androidx.compose.ui.geometry.RoundRect(it, androidx.compose.ui.geometry.CornerRadius(24.dp.toPx()))) }
        }
        drawPath(path, Color.Black.copy(alpha = 0.62f))
        drawRoundRect(Color.White, r.topLeft, r.size, corner, style = androidx.compose.ui.graphics.drawscope.Stroke(width = 2.5.dp.toPx()))
        val g = pulse * 16.dp.toPx()
        drawRoundRect(Color.White.copy(alpha = (1f - pulse) * 0.7f), androidx.compose.ui.geometry.Offset(r.left - g, r.top - g),
            androidx.compose.ui.geometry.Size(r.width + 2 * g, r.height + 2 * g), androidx.compose.ui.geometry.CornerRadius(18.dp.toPx() + g),
            style = androidx.compose.ui.graphics.drawscope.Stroke(width = 2.dp.toPx()))
    }
    if (hint != null) {
        // only the swipe hints move sideways; other hints (e.g. long press) just breathe
        val swipe = hint.contains(tr("wischen"))
        val dx = if (swipe) (nudge - 0.5f) * with(density) { 14.dp.toPx() } else 0f
        val breathe = if (swipe) 1f else 0.94f + 0.12f * nudge
        Text(hint, color = Color.Black, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold,
            modifier = Modifier.offset { androidx.compose.ui.unit.IntOffset((r.center.x - 90.dp.toPx() + dx).coerceIn(8.dp.toPx(), screenW - 190.dp.toPx()).toInt(), (r.bottom + 8.dp.toPx()).toInt()) }
                .graphicsLayer { scaleX = breathe; scaleY = breathe; alpha = if (swipe) 1f else 0.82f + 0.18f * nudge }
                .clip(RoundedCornerShape(50)).background(Color.White).padding(horizontal = 14.dp, vertical = 6.dp))
    }
}

/** Full-screen sample preview (like the real viewer): a drawn photo, a document page or a post. */

/** Same dialog as the real "Verschieben nach…" picker, with practice folders. */
@Composable
private fun TutPickFolder(close: () -> Unit, onPick: (String) -> Unit) {
    var cur by remember { mutableStateOf<String?>(null) }
    val rows = if (cur == null) listOf(tr("Meine Dateien"), tr("Archiv"), tr("Dokumente"), tr("Reisen")) else emptyList()
    androidx.activity.compose.BackHandler(enabled = cur != null) { cur = null }
    GlassAlertDialog(onDismissRequest = close, title = { Text(tr("Verschieben nach…")) },
        text = {
            Column {
                Text(if (cur == null) tr("① Tippe auf den Ordner „Archiv“") else tr("② Tippe auf „Hierher verschieben“"), color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(bottom = 8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (cur != null) IconButton({ cur = null }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, tr("Zurück")) }
                    Text(cur ?: tr("Alle Ordner"), style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                HorizontalDivider()
                LazyColumn(Modifier.heightIn(max = 340.dp)) {
                    if (rows.isEmpty()) item { Text(tr("Keine Unterordner"), Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    rows.forEach { f -> item(key = f) {
                        ListItem(headlineContent = { Text(f, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                            leadingContent = { Icon(if (f == tr("Meine Dateien")) Icons.Filled.Bookmark else Icons.Filled.Folder, null, tint = if (f == tr("Meine Dateien")) Color(0xFFFDD663) else Color(0xFF8AB4F8)) },
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent), modifier = Modifier.tutPulse(f == tr("Archiv")).clickable { cur = f })
                    } }
                }
            }
        },
        confirmButton = { Button({ onPick(cur ?: ""); close() }, Modifier.tutPulse(cur != null, 20.dp), enabled = cur != null) { Text(if (cur == null) tr("Oberste Ebene") else tr("Hierher verschieben")) } },
        dismissButton = { TextButton(close) { Text(tr("Abbrechen")) } })
}

/** Three generated sample pictures (with camera data and a location, so the details panel has something to show). */
private fun makeSamples(ctx: android.content.Context): List<Item>? = runCatching {
    val dir = java.io.File(ctx.cacheDir, "tutorial").apply { mkdirs() }
    val specs = listOf(
        Triple(tr("Urlaubsfoto.jpg"), intArrayOf(0xFF2B3A67.toInt(), 0xFFE8710A.toInt(), 0xFFFFC56B.toInt()), 0.30f),
        Triple(tr("Bergsee.jpg"), intArrayOf(0xFF0B3D5C.toInt(), 0xFF2E86AB.toInt(), 0xFFBFE3F0.toInt()), 0.50f),
        Triple(tr("Waldweg.jpg"), intArrayOf(0xFF1B2B1F.toInt(), 0xFF5E8C4A.toInt(), 0xFFE3EFB5.toInt()), 0.70f))
    specs.mapIndexed { i, (name, sky, sunX) ->
        val f = java.io.File(dir, "s$i.jpg")
        if (!f.exists()) {
            val w = 1200; val h = 1500
            val bmp = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
            val c = android.graphics.Canvas(bmp); val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
            p.shader = android.graphics.LinearGradient(0f, 0f, 0f, h * 0.62f, sky, floatArrayOf(0f, 0.55f, 1f), android.graphics.Shader.TileMode.CLAMP); c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), p)
            p.shader = null; p.color = 0xFFFFF3C4.toInt(); c.drawCircle(w * sunX, h * 0.42f, w * 0.11f, p)
            fun mountain(x0: Float, x1: Float, px: Float, py: Float, col: Int) { val path = android.graphics.Path(); path.moveTo(x0, h * 0.68f); path.lineTo(px, py); path.lineTo(x1, h * 0.68f); path.close(); p.color = col; c.drawPath(path, p) }
            mountain(-w * 0.1f, w * 0.7f, w * 0.30f, h * 0.30f, 0xFF3B2F4A.toInt()); mountain(w * 0.35f, w * 1.15f, w * 0.78f, h * 0.40f, 0xFF241B33.toInt())
            p.shader = android.graphics.LinearGradient(0f, h * 0.68f, 0f, h.toFloat(), 0xFF1B6C9E.toInt(), 0xFF0E3A5C.toInt(), android.graphics.Shader.TileMode.CLAMP); c.drawRect(0f, h * 0.68f, w.toFloat(), h.toFloat(), p)
            java.io.FileOutputStream(f).use { bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 88, it) }
            val ex = android.media.ExifInterface(f.path)
            ex.setAttribute(android.media.ExifInterface.TAG_MAKE, "Telefiles"); ex.setAttribute(android.media.ExifInterface.TAG_MODEL, tr("Beispielkamera"))
            ex.setAttribute(android.media.ExifInterface.TAG_DATETIME_ORIGINAL, "2026:07:14 18:42:10")
            ex.setAttribute(android.media.ExifInterface.TAG_F_NUMBER, "1.8"); ex.setAttribute(android.media.ExifInterface.TAG_EXPOSURE_TIME, "0.004")
            ex.setAttribute(android.media.ExifInterface.TAG_ISO_SPEED_RATINGS, "100"); ex.setAttribute(android.media.ExifInterface.TAG_FOCAL_LENGTH, "24/1")
            ex.setAttribute(android.media.ExifInterface.TAG_GPS_LATITUDE, "47/1,25/1,1596/100"); ex.setAttribute(android.media.ExifInterface.TAG_GPS_LATITUDE_REF, "N")
            ex.setAttribute(android.media.ExifInterface.TAG_GPS_LONGITUDE, "10/1,59/1,1068/100"); ex.setAttribute(android.media.ExifInterface.TAG_GPS_LONGITUDE_REF, "E")
            ex.saveAttributes()
        }
        Repo.demoPaths[-101 - i] = f.path
        Item("tut-$i", Repo.DEMO_CHAT, emptyList(), false, name, "", "", System.currentTimeMillis() / 1000, "photo", null, -101 - i, name, f.length(), "image/jpeg")
    }
}.getOrNull()


/** A pulsing outline around the thing to press (works inside dialogs and menus, where the dimming spotlight cannot reach). */
fun Modifier.tutPulse(on: Boolean = true, radius: androidx.compose.ui.unit.Dp = 14.dp): Modifier = if (!on) this else composed {
    val anim = androidx.compose.animation.core.rememberInfiniteTransition(label = "tp")
    val p by anim.animateFloat(0f, 1f, androidx.compose.animation.core.infiniteRepeatable(tween(1200)), label = "tpp")
    val col = MaterialTheme.colorScheme.primary
    drawWithContent {
        drawContent()
        val rr = androidx.compose.ui.geometry.CornerRadius(radius.toPx())
        drawRoundRect(col, Offset.Zero, size, rr, style = androidx.compose.ui.graphics.drawscope.Stroke(2.5.dp.toPx()))
        val g = p * 8.dp.toPx()
        drawRoundRect(col.copy(alpha = (1f - p) * 0.6f), Offset(-g, -g), androidx.compose.ui.geometry.Size(size.width + 2 * g, size.height + 2 * g), androidx.compose.ui.geometry.CornerRadius(radius.toPx() + g), style = androidx.compose.ui.graphics.drawscope.Stroke(2.dp.toPx()))
    }
}

/** The tutorial's instruction pill, shown where the dimming overlay cannot be (inside dialogs and the viewer). */
@Composable
fun TutHint(text: String, modifier: Modifier = Modifier) {
    Text(text, color = Color.Black, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.labelLarge, textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        modifier = modifier.clip(RoundedCornerShape(18.dp)).background(Color.White).padding(horizontal = 16.dp, vertical = 10.dp))
}

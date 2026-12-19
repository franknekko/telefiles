package app.telefiles

import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.draw.blur
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.offset
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Edit
import android.graphics.BitmapFactory
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.material3.*
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.filled.TextFields
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/** Full-screen viewer for the files of a folder; swipe left/right to move to the next/previous file. */
@Composable
fun FileViewer(files: List<Item>, start: Int, onEdit: ((Item) -> Unit)? = null, tutHint: String? = null, onClose: () -> Unit) {
    var sub by remember { mutableStateOf<Pair<List<Item>, Int>?>(null) }
    BackHandler(enabled = sub == null, onBack = onClose)
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val pager = rememberPagerState(initialPage = start.coerceIn(0, files.lastIndex)) { files.size }
    // Own window, edge to edge: the picture goes behind the status and navigation bar like in Telegram.
    androidx.compose.ui.window.Dialog(onDismissRequest = { if (sub != null) sub = null else onClose() }, properties = androidx.compose.ui.window.DialogProperties(
        usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
    val cur = files.getOrNull(pager.currentPage.coerceAtMost(files.lastIndex)) ?: run { LaunchedEffect(Unit) { onClose() }; return@Dialog }
    // Swipe up on any file: the file moves up and an info panel slides in; swipe down closes the panel, or the preview.
    var zoomed by remember { mutableStateOf(false) }
    var rev by remember { mutableFloatStateOf(0f) }
    var dismissY by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(pager.currentPage) { rev = 0f; zoomed = false }
    // while one video plays, the start of the next and the previous one is loaded as well, so swiping on goes without a pause
    LaunchedEffect(pager.currentPage) {
        val page = pager.currentPage
        val curVideo = Repo.videoFileOf(files[page])?.first
        for (n in 0 until 400) {
            kotlinx.coroutines.delay(1500)
            if (curVideo == null || Repo.streamComfortable(curVideo)) { files.getOrNull(page + 1)?.let { Repo.preloadNeighbor(it) }; files.getOrNull(page - 1)?.let { Repo.preloadNeighbor(it) }; break }
        }
    }
    val density = LocalDensity.current
    val panelPx = with(density) { 380.dp.toPx() }
    val closePx = with(density) { 130.dp.toPx() }
    fun anim(from: Float, to: Float, set: (Float) -> Unit) { scope.launch { androidx.compose.animation.core.animate(from, to, animationSpec = androidx.compose.animation.core.spring(0.85f, 380f)) { v, _ -> set(v) } } }
    val scrolls = cur.isPost || Repo.isZip(cur) || PreviewDoc.kindOf(cur) != null || (cur.mainFileId != null && (cur.mime == "application/pdf" || cur.title.endsWith(".pdf", true) || cur.fileName?.endsWith(".pdf", true) == true))
    BackHandler(enabled = rev > 0.01f) { anim(rev, 0f) { rev = it } }
    val light = (cur.isPost && zipPostItem(cur) == null) || Repo.isZip(cur) || zipPostItem(cur) != null
    val fg = if (light) MaterialTheme.colorScheme.onSurface else Color.White
    val fg2 = fg.copy(alpha = 0.7f)
    Box(Modifier.fillMaxSize().background((if (light) MaterialTheme.colorScheme.surface else Color.Black).copy(alpha = (1f - dismissY / (closePx * 4f)).coerceIn(0.3f, 1f))).let { if (light) it.grainBehind(0.45f, 0) else it }) {
        HorizontalPager(pager, Modifier.fillMaxSize()
            .pointerInput(cur.id, scrolls) {
                if (!scrolls) detectVerticalDragGestures(
                    onDragEnd = { if (dismissY > closePx) onClose() else { anim(dismissY, 0f) { dismissY = it }; anim(rev, if (rev > 0.35f) 1f else 0f) { rev = it } } },
                    onDragCancel = { anim(dismissY, 0f) { dismissY = it }; anim(rev, if (rev > 0.35f) 1f else 0f) { rev = it } },
                    onVerticalDrag = { c, dy ->
                        if (!zoomed) {
                            c.consume()
                            if (rev > 0f || (dy < 0f && dismissY <= 0f)) rev = (rev - dy / panelPx).coerceIn(0f, 1f)
                            else dismissY = (dismissY + dy).coerceAtLeast(0f)
                        }
                    })
            }
            .graphicsLayer { val k = 1f - 0.18f * rev - 0.1f * (dismissY / (closePx * 3f)).coerceIn(0f, 1f); scaleX = k; scaleY = k; translationY = dismissY - rev * panelPx * 0.42f },
            // the list can get shorter while the viewer is open (a file deleted or moved elsewhere): never ask for a page that is gone
            beyondViewportPageCount = 1, key = { files.getOrNull(it)?.id ?: "gone$it" }) { page ->
            val f = files.getOrNull(page) ?: return@HorizontalPager
            ViewerPage(f, active = pager.currentPage == page, onOpenMedia = { l, i -> sub = l to i }, onClose = onClose, onZoomed = { z -> if (pager.currentPage == page) zoomed = z }) { d ->
                val t = pager.currentPage + d
                if (t in files.indices) scope.launch { pager.scrollToPage(t) }
            }
        }
        val postBar = cur.isPost && zipPostItem(cur) == null     // a post: no bar, the picture's colours run to the top and the buttons are glass
        @Composable fun IconButton(onClick: () -> Unit, content: @Composable () -> Unit) {
            if (postBar) Box(Modifier.padding(horizontal = 3.dp).size(42.dp).softGlass(CircleShape).clickable(onClick = onClick), contentAlignment = Alignment.Center) { content() }
            else androidx.compose.material3.IconButton(onClick, content = content)
        }
        Row(Modifier.fillMaxWidth().let { if (postBar) it else it.background(if (light) MaterialTheme.colorScheme.surface.copy(alpha = 0.92f) else Color.Black.copy(alpha = 0.45f)) }.statusBarsPadding().padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClose) { Icon(Icons.Filled.Close, tr("Schließen"), tint = fg) }
            Column(Modifier.weight(1f).let { if (postBar) it.padding(horizontal = 10.dp).softGlass(RoundedCornerShape(21.dp)).padding(horizontal = 14.dp, vertical = 3.dp) else it }) {
                Text(if (cur.isPost) cur.subtitle.ifEmpty { tr("Post") } else cur.title, color = fg, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
                Text("${pager.currentPage + 1} / ${files.size}" + (if (cur.isPost) " · " + java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT, I18n.locale).format(java.util.Date(cur.dateSec * 1000)) else ""),
                    color = fg2, style = MaterialTheme.typography.bodySmall, maxLines = 1)
            }
            if (scrolls && (!cur.isPost || zipPostItem(cur) != null)) IconButton({ anim(rev, if (rev > 0.5f) 0f else 1f) { rev = it } }) { Icon(Icons.Filled.Info, tr("Details"), tint = fg) }
            // save the post into "Meine Dateien" (Saved Messages)
            if (cur.isPost && cur.chatId != Repo.DEMO_CHAT && Repo.savedFolder()?.let { it.id != cur.chatId } == true) IconButton({
                Repo.savedFolder()?.let { Repo.copyItems(listOf(cur), it.id); android.widget.Toast.makeText(ctx, tr("In „Meine Dateien“ gespeichert"), android.widget.Toast.LENGTH_SHORT).show() }
            }) { Icon(Icons.Filled.BookmarkBorder, tr("In Meine Dateien speichern"), tint = fg) }
            if (cur.chatId != Repo.DEMO_CHAT) IconButton({ Repo.openInTelegram(ctx, cur) }) { Icon(androidx.compose.material.icons.Icons.Filled.Send, tr("In Telegram öffnen"), tint = fg) }
            if (cur.isPost && onEdit != null) IconButton({ onEdit(cur) }) { Icon(Icons.Filled.Edit, tr("Bearbeiten"), tint = fg) }
            else if (!cur.isPost && cur.chatId != Repo.DEMO_CHAT) IconButton({ cur.mainFileId?.let { f -> scope.launch { Repo.path(f)?.let { openFile(ctx, it, cur.mime) } } } }) {
                Icon(Icons.AutoMirrored.Filled.OpenInNew, tr("In anderer App öffnen"), tint = fg)
            }
        }
        if (rev > 0.01f) InfoPanel(cur, Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(380.dp).graphicsLayer { translationY = (1f - rev) * panelPx; alpha = minOf(1f, rev * 3f) })
        sub?.let { (l, i) -> FileViewer(l, i) { sub = null } }
        if (tutHint != null && rev < 0.05f) TutHint(tutHint, Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 24.dp, start = 16.dp, end = 16.dp))
    }
    }
}

/** A post whose files are all ZIP parts: shown directly as the ZIP content view (treated like one ZIP made of several parts). */
fun zipPostItem(post: Item): Item? {
    if (!post.isPost) return null
    val media = post.messages.mapNotNull { m -> parseContent(m.d("content") ?: J()).takeIf { it.file != null }?.let { m to it } }
    if (media.isEmpty()) return null
    fun zipName(n: String?): Boolean { val ext = (n ?: "").substringAfterLast('.', "").lowercase(); return ext == "zip" || (ext.length == 3 && ext[0] == 'z' && ext.drop(1).toIntOrNull() != null) }
    if (!media.all { zipName(it.second.name) }) return null
    val first = media.first().second
    return Item(post.id, post.chatId, media.map { it.first }, false, first.name ?: post.title, "", "", post.dateSec, "doc", first.thumb, first.file, first.name, media.sumOf { it.second.size }, first.mime)
}

/** A post as a page: its text on the plain page, followed by its files. */
@Composable
private fun PostPage(item: Item, active: Boolean, onOpenMedia: (List<Item>, Int) -> Unit, onClose: () -> Unit) {
    val medias = remember(item.id) {
        item.messages.mapNotNull { m ->
            val p = parseContent(m.d("content") ?: J()); val fid = p.file ?: return@mapNotNull null
            Item("${item.chatId}-${m.i("id")}", item.chatId, listOf(m), false, p.name ?: item.title, "", "", item.dateSec, p.symbol,
                p.thumb, fid, p.name, p.size, p.mime)
        }
    }
    val dk = androidx.compose.foundation.isSystemInDarkTheme()
    val paper = if (dk) Color(0xFF2B2824) else Color(0xFFFAF7F0)
    val ink = if (dk) 0xFFE9E3D6.toInt() else 0xFF26231E.toInt()
    val inkBrush = remember(ink) { androidx.compose.ui.graphics.ShaderBrush(PrintInk.shader(ink)) }
    val topAudio = remember(item.id) { item.messages.firstNotNullOfOrNull { m -> val p = parseContent(m.d("content") ?: J()); Repo.streamOf(p, p.name ?: item.title)?.takeIf { !it.isVideo } } }
    val postScroll = rememberScrollState()
    val dens = androidx.compose.ui.platform.LocalDensity.current
    // the colours of the first picture glow around it, like the ambient light of a TV: three colours (top, middle, bottom) and a blurred copy
    val glowPic by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, item.id) {
        val pr = item.messages.firstNotNullOfOrNull { m -> parseContent(m.d("content") ?: J()).takeIf { it.symbol == "photo" || it.symbol == "video" } }
        val fid = pr?.let { if (it.symbol == "photo") it.file else it.thumb }
        if (fid != null) value = Repo.path(fid)?.let { path -> withContext(Dispatchers.IO) {
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, o)
            var sample = 1
            while (o.outWidth / (sample * 2) >= 300 && o.outHeight / (sample * 2) >= 300) sample *= 2
            BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })?.asImageBitmap()
        } }
    }
    var liveFrame by remember(item.id) { mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null) }     // the playing video's current picture: the glow moves with it
    val bands = remember(glowPic) {
        glowPic?.let { g -> runCatching {
            val sm = Bitmap.createScaledBitmap(g.asAndroidBitmap().copy(Bitmap.Config.ARGB_8888, false), 1, 3, true)
            List(3) { sm.getPixel(0, it) }
        }.getOrNull() }
    }
    val tinted = false      // no glow any more: only the paper takes the picture's colour
    fun tone(c: Int, v: Float, sMul: Float = 1.2f): Color {
        val hsv = FloatArray(3); android.graphics.Color.colorToHSV(c, hsv)
        hsv[1] = (hsv[1] * sMul).coerceIn(0f, 1f); hsv[2] = v
        return Color(android.graphics.Color.HSVToColor(hsv))
    }
    // paper in the picture's hue: as light as paper (dark theme: as dark), only the colour comes from the picture
    val paperTint = glowPic?.let { g -> runCatching { paperColor(g.asAndroidBitmap(), dk) }.getOrNull() } ?: paper
    val textBrush: androidx.compose.ui.graphics.Brush = inkBrush
    var textTop by remember(item.id) { mutableStateOf(0f) }      // where the text starts (in the page's own coordinates): the glow ends there
    var origin by remember { mutableStateOf(androidx.compose.ui.geometry.Offset.Zero) }
    var mediaBox by remember(item.id) { mutableStateOf<androidx.compose.ui.geometry.Rect?>(null) }      // where the picture / video is, in the page's own coordinates (scroll included)
    Box(Modifier.fillMaxSize().onGloballyPositioned { origin = it.positionInRoot() }.background(paperTint).grainBehind(0.5f, 2)) {
    val glowOn = false
    if (bands != null && glowOn) {
        // the glow: the picture itself, lightly blurred and a bit bigger than the real one; it scrolls with the page and only fades out shortly before the text
        // only 5 % bigger than the picture itself and blurred: the edge of the picture melts into it, there is no line to see
        val mb = mediaBox
        // The glow runs from the top of the screen to a little below the picture, over the whole width: no edge at the top or at the sides.
        // At the bottom paper colour fades over it (no separate layer: a layer cuts the blur off and big ones are drawn in pieces on some phones).
        val gb = 24.dp
        val glowH = if (mb != null) with(dens) { (mb.bottom - origin.y).toDp() } + gb else if (textTop > 0f) with(dens) { textTop.toDp() } else 560.dp
        if (mb == null) Box(Modifier.fillMaxWidth().height(glowH).graphicsLayer { translationY = -postScroll.value.toFloat(); if (mb == null) compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.Offscreen }.drawWithContent {
            drawContent()
            if (mb == null) {
                val fade = 56.dp.toPx().coerceAtMost(size.height)
                drawRect(androidx.compose.ui.graphics.Brush.verticalGradient(0f to Color.Black, ((size.height - fade) / size.height).coerceAtLeast(0f) to Color.Black, 1f to Color.Transparent),
                    blendMode = androidx.compose.ui.graphics.BlendMode.DstIn)
            }
        }) {
            Image(liveFrame ?: glowPic!!, null, Modifier.fillMaxSize().graphicsLayer { if (mb == null) { scaleX = 1.25f; scaleY = 1.1f }; alpha = 0.9f }
                .let { if (android.os.Build.VERSION.SDK_INT >= 31) it.blur(if (mb != null) 28.dp else 26.dp, androidx.compose.ui.draw.BlurredEdgeTreatment.Unbounded) else it },
                contentScale = if (mb != null) ContentScale.FillBounds else ContentScale.Crop)
            // without blur support (old phones): plain colour washes instead
            if (android.os.Build.VERSION.SDK_INT < 31) Box(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Brush.verticalGradient(listOf(tone(bands[0], 0.8f), tone(bands[1], 0.75f), tone(bands[2], 0.7f)))))
        }
        // the picture itself (blurred), and its top 5 % stretched up to the top edge of the screen
        if (mb != null) GlowCanvas(liveFrame ?: glowPic!!, mb.left - origin.x, mb.top - origin.y, mb.width, mb.height,
            Modifier.fillMaxWidth().height(glowH + 340.dp).offset(y = -100.dp).graphicsLayer { translationY = -postScroll.value.toFloat() })
        if (mb != null) Box(Modifier.fillMaxWidth().height(180.dp).offset(y = glowH - 40.dp).graphicsLayer { translationY = -postScroll.value.toFloat() }
            .background(androidx.compose.ui.graphics.Brush.verticalGradient(0f to paperTint.copy(alpha = 0f), 0.2f to paperTint.copy(alpha = 0.04f), 0.4f to paperTint.copy(alpha = 0.2f), 0.6f to paperTint.copy(alpha = 0.5f), 0.8f to paperTint.copy(alpha = 0.85f), 1f to paperTint)))
    }
    CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface) {
    Column(Modifier.fillMaxSize().statusBarsPadding().padding(top = 60.dp).verticalScroll(postScroll).navigationBarsPadding().padding(top = if (topAudio != null) 168.dp else 0.dp).padding(start = 20.dp, end = 20.dp, top = 20.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)) {
        // photos and videos first, packed like Telegram's album
        val visual = item.messages.mapNotNull { m ->
            val p = parseContent(m.d("content") ?: J()); val fid = p.file ?: return@mapNotNull null
            if (p.symbol != "photo" && p.symbol != "video") return@mapNotNull null
            Triple(fid, p, Repo.streamOf(p, p.name ?: item.title))
        }
        val collage = visual.size >= 2 || (visual.size == 1 && visual[0].third == null)
        val solo = if (visual.size == 1 && visual[0].third != null) visual[0].third else null
        val onTop = if (collage || solo != null) visual.map { it.first }.toSet() else emptySet()
        if (solo != null || collage) Box(Modifier.fillMaxWidth().onGloballyPositioned { c -> val r = c.boundsInRoot(); mediaBox = androidx.compose.ui.geometry.Rect(r.left, r.top + postScroll.value, r.right, r.bottom + postScroll.value) }) {
        if (solo != null) {
            // the frame has the video's own shape: no black bars, rounded corners like the photos
            val vid = item.messages.firstOrNull { parseContent(it.d("content") ?: J()).file == solo.fileId }?.d("content")?.d("video")
            val vw = vid?.i("width") ?: 0L; val vh = vid?.i("height") ?: 0L
            val ratio = if (vw > 0 && vh > 0) (vw.toFloat() / vh).coerceIn(0.75f, 2.0f) else 16f / 9f
            Box(Modifier.fillMaxWidth().aspectRatio(ratio).let { if (tinted) it.softEdges(40.dp) else it.clip(RoundedCornerShape(14.dp)).background(Color.Black) }) {
                if (active) StreamPlayer(solo, Modifier.fillMaxSize(), autoplay = true, tgHint = true, onFrame = if (tinted) ({ b -> liveFrame = b.asImageBitmap() }) else null) else Box(Modifier.fillMaxSize())
            }
        }
        if (collage) {
            val cells = visual.map { (fid, p, stream) ->
                val mi = medias.indexOfFirst { it.mainFileId == fid }
                Triple(medias[mi], p, { if (stream != null) { onClose(); Repo.showStream(stream) } else onOpenMedia(medias, mi) })
            }
            if (cells.size == 1) PostMediaCard(cells[0].first, cells[0].second, tinted, cells[0].third) else PostCollage(cells, soft = tinted)
        }
        }
        var firstPlayable = true
        item.messages.forEach { m ->
            val p = parseContent(m.d("content") ?: J())
            val fid = p.file ?: return@forEach
            if (fid in onTop) return@forEach
            if (topAudio != null && fid == topAudio.fileId) return@forEach
            val stream = Repo.streamOf(p, p.name ?: item.title)
            val mi = medias.indexOfFirst { it.mainFileId == fid }
            if (stream != null && firstPlayable) {
                firstPlayable = false
                Surface(shape = SquircleShape, color = Color.Black, modifier = Modifier.fillMaxWidth()) {
                    // only the post that is on screen plays: the neighbouring page of the pager must stay silent
                    if (active) StreamPlayer(stream, Modifier.fillMaxWidth().height(if (stream.isVideo) 240.dp else 90.dp), autoplay = true, tgHint = true)
                    else Box(Modifier.fillMaxWidth().height(if (stream.isVideo) 240.dp else 90.dp))
                }
            } else if (mi >= 0) {
                PostMediaCard(medias[mi], p, tinted) { if (stream != null) { onClose(); Repo.showStream(stream) } else onOpenMedia(medias, mi) }
            }
        }
        if (item.text.isNotEmpty()) {
            androidx.compose.foundation.text.selection.SelectionContainer {
                Column(Modifier.onGloballyPositioned { textTop = it.positionInRoot().y + postScroll.value }) {
                    readingParagraphs(item.text).forEachIndexed { pi, pr ->
                        val para = pr.text
                        Spacer(Modifier.height(if (pi == 0) 0.dp else if (pr.afterBlank) 22.dp else 9.dp))
                        Text(linkedPara(para, MaterialTheme.colorScheme.primary), style = MaterialTheme.typography.bodyLarge.copy(fontSize = 17.sp, lineHeight = 28.sp, letterSpacing = 0.15.sp, brush = textBrush,
                            lineBreak = androidx.compose.ui.text.style.LineBreak.Paragraph, hyphens = androidx.compose.ui.text.style.Hyphens.Auto))
                    }
                }
            }
        }
    }
    }
    // the audio player floats over the page at the top of the screen (like on the OKTAVS website): see-through, it gets flatter while you scroll
    if (topAudio != null && active) Box(Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(start = 4.dp, end = 4.dp, top = 54.dp)) {
        AudioCard(topAudio, collapse = (postScroll.value / with(dens) { 140.dp.toPx() }).coerceIn(0f, 1f))
    }
    }
}

@Composable
private fun ViewerPage(item: Item, active: Boolean, onOpenMedia: (List<Item>, Int) -> Unit, onClose: () -> Unit, onZoomed: (Boolean) -> Unit, onStep: (Int) -> Unit) {
    zipPostItem(item)?.let { ZipPage(it); return }
    if (item.isPost) { PostPage(item, active, onOpenMedia, onClose); return }
    if (Repo.isZip(item)) { ZipPage(item); return }
    val stream = Repo.streamOf(Parsed(file = item.mainFileId, size = item.size, mime = item.mime, symbol = item.symbol), item.title)
    when {
        stream != null && !stream.isVideo -> Box(Modifier.fillMaxSize().statusBarsPadding().padding(top = 60.dp)) {
            // a big file sign on the page, the player floats over the top
            Column(Modifier.align(Alignment.Center).padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                FileTile(item, 120)
                Spacer(Modifier.height(16.dp))
                Text(item.title, style = MaterialTheme.typography.titleMedium, color = Color.White, maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            }
            if (active) Box(Modifier.align(Alignment.TopCenter).padding(horizontal = 10.dp)) { AudioCard(stream) }
        }
        stream != null -> if (active) StreamPlayer(stream, Modifier.fillMaxSize(), tgHint = true) else Box(Modifier.fillMaxSize())
        item.mainFileId != null && (item.symbol == "photo" || item.mime?.startsWith("image/") == true || item.fileName?.substringAfterLast('.', "")?.lowercase() in setOf("png", "jpg", "jpeg", "gif", "webp", "bmp")) -> {
            val bmp by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, item.id) {
                Repo.path(item.mainFileId)?.let { p -> value = withContext(Dispatchers.IO) { decodeScaled(p) } }
            }
            var scale by remember(item.id) { mutableStateOf(1f) }
            var off by remember(item.id) { mutableStateOf(androidx.compose.ui.geometry.Offset.Zero) }
            val zscope = rememberCoroutineScope()
            var lastTap by remember(item.id) { mutableStateOf(0L) }
            LaunchedEffect(scale) { onZoomed(scale > 1.01f) }
            fun zoomTo(target: Float, p: androidx.compose.ui.geometry.Offset, w: Float, h: Float) {
                val s0 = scale; val o0 = off
                val c = androidx.compose.ui.geometry.Offset(w / 2, h / 2)
                val o1 = if (target <= 1f) androidx.compose.ui.geometry.Offset.Zero else {
                    val raw = (p - c) * (1f - target)
                    androidx.compose.ui.geometry.Offset(raw.x.coerceIn(-w * (target - 1) / 2, w * (target - 1) / 2), raw.y.coerceIn(-h * (target - 1) / 2, h * (target - 1) / 2))
                }
                zscope.launch {
                    androidx.compose.animation.core.animate(0f, 1f, animationSpec = androidx.compose.animation.core.spring(dampingRatio = 0.8f, stiffness = 300f)) { t, _ ->
                        scale = s0 + (target - s0) * t
                        off = androidx.compose.ui.geometry.Offset(o0.x + (o1.x - o0.x) * t, o0.y + (o1.y - o0.y) * t)
                    }
                }
            }
            Box(Modifier.fillMaxSize()
                .pointerInput(item.id) {
                    // Own tap handling: a tap on the left / right third switches file at once (no waiting for a possible double tap);
                    // a double tap in the middle (or any time while zoomed) zooms in / out.
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        var moved = false
                        do {
                            val ev = awaitPointerEvent(androidx.compose.ui.input.pointer.PointerEventPass.Initial)
                            if (ev.changes.size > 1) moved = true
                            val c = ev.changes.first()
                            if ((c.position - down.position).getDistance() > viewConfiguration.touchSlop) moved = true
                            if (scale > 1f || ev.changes.size > 1) {
                                val z = ev.calculateZoom(); val pan = ev.calculatePan()
                                scale = (scale * z).coerceIn(1f, 6f)
                                val mx = size.width * (scale - 1f) / 2f; val my = size.height * (scale - 1f) / 2f
                                off = if (scale <= 1f) androidx.compose.ui.geometry.Offset.Zero
                                      else androidx.compose.ui.geometry.Offset((off.x + pan.x).coerceIn(-mx, mx), (off.y + pan.y).coerceIn(-my, my))
                                ev.changes.forEach { if (it.positionChanged()) it.consume() }
                            }
                        } while (ev.changes.any { it.pressed })
                        if (!moved) {
                            val now = System.currentTimeMillis()
                            val w = size.width.toFloat(); val h = size.height.toFloat()
                            val side = down.position.x < w / 3f || down.position.x > w * 2f / 3f
                            if (scale <= 1f && side) onStep(if (down.position.x < w / 3f) -1 else 1)
                            else {
                                if (now - lastTap < 320) { zoomTo(if (scale > 1f) 1f else 2.5f, down.position, w, h); lastTap = 0 } else lastTap = now
                            }
                        }
                    }
                }, contentAlignment = Alignment.Center) {
                val b = bmp
                if (b != null) Image(b, item.title, Modifier.fillMaxSize().graphicsLayer { scaleX = scale; scaleY = scale; translationX = off.x; translationY = off.y }, contentScale = ContentScale.Fit) else CircularProgressIndicator(color = Color.White)
            }
        }
        PreviewDoc.kindOf(item) != null -> DocPage(item)
        item.mainFileId != null && (item.mime == "application/pdf" || item.title.endsWith(".pdf", true) || item.fileName?.endsWith(".pdf", true) == true) ->
            PdfPage(item.mainFileId)
        else -> {
        val octx = androidx.compose.ui.platform.LocalContext.current
        val scope2 = rememberCoroutineScope()
        val fid = item.mainFileId
        // No preview possible: hand the file straight to the phone (APK -> installer, others -> matching app).
        LaunchedEffect(item.id, active) {
            if (active && fid != null && !item.isPost) Repo.path(fid)?.let { openFile(octx, it, item.mime) }
        }
        Column(Modifier.fillMaxSize().clickable { if (fid != null) scope2.launch { Repo.path(fid)?.let { openFile(octx, it, item.mime) } } }, verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(iconFor(item.symbol), null, Modifier.size(96.dp), tint = Color.White)
            Spacer(Modifier.height(12.dp))
            Text(item.title, color = Color.White, style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(horizontal = 32.dp))
            Text(tr("Zum erneuten Öffnen tippen"), color = Color.White.copy(alpha = 0.7f), modifier = Modifier.padding(top = 8.dp))
        }
        }
    }
}

/** One character of a PDF page with its box as fractions of the page size (separators have no width). */
private data class PdfChar(val ch: String, val x: Float, val y: Float, val w: Float, val h: Float)
private data class PdfSel(val page: Int, val s: Int, val e: Int)

private class PdfCollector(val pw: Float, val ph: Float) : com.tom_roush.pdfbox.text.PDFTextStripper() {
    val out = ArrayList<PdfChar>()
    override fun writeString(text: String?, textPositions: MutableList<com.tom_roush.pdfbox.text.TextPosition>?) {
        for (tp in textPositions ?: return) {
            val h = tp.heightDir
            out.add(PdfChar(tp.unicode ?: "", tp.xDirAdj / pw, (tp.yDirAdj - h) / ph, tp.widthDirAdj / pw, h / ph))
        }
    }
    private fun sep(s: String) { val l = out.lastOrNull(); out.add(PdfChar(s, if (l == null) 0f else l.x + l.w, l?.y ?: 0f, 0f, l?.h ?: 0f)) }
    override fun writeWordSeparator() { sep(" ") }
    override fun writeLineSeparator() { sep("\n") }
}

private fun extractChars(d: com.tom_roush.pdfbox.pdmodel.PDDocument, i: Int): List<PdfChar> = runCatching {
    val page = d.getPage(i)
    if (page.rotation != 0) return@runCatching emptyList<PdfChar>()
    val box = page.cropBox
    val col = PdfCollector(box.width, box.height)
    col.sortByPosition = true; col.startPage = i + 1; col.endPage = i + 1
    col.getText(d)
    col.out
}.onFailure { android.util.Log.e("PDFSEL", "extract failed", it) }.getOrDefault(emptyList())

/** Nearest character to a point (given as fractions of the page); aspect = page height / width so distances are round. */
private fun nearestChar(cs: List<PdfChar>, fx: Float, fy: Float, aspect: Float): Pair<Int, Float> {
    var best = -1; var bd = Float.MAX_VALUE
    for ((i, c) in cs.withIndex()) {
        if (c.w <= 0f) continue
        val dx = maxOf(c.x - fx, 0f, fx - (c.x + c.w)); val dy = maxOf(c.y - fy, 0f, fy - (c.y + c.h)) * aspect
        val d = kotlin.math.hypot(dx, dy) + (if (dy > 0f) dy else 0f)   // the right line counts more than the right column
        if (d < bd) { bd = d; best = i }
    }
    return best to bd
}

/** In-app PDF reader: pages are rendered with the system PdfRenderer; pinch to zoom, drag in every direction, page number, long-press text selection. */
@Composable
private fun PdfPage(fileId: Int) {
    var attempt by remember(fileId) { mutableIntStateOf(0) }
    val path by produceState<String?>(null, fileId, attempt) { value = null; value = Repo.path(fileId, fresh = attempt > 0) }
    val p = path
    if (p == null) { Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = Color.White) }; return }
    val doc = remember(p) {
        runCatching { PdfRenderer(ParcelFileDescriptor.open(File(p), ParcelFileDescriptor.MODE_READ_ONLY)) }.getOrNull()
    }
    DisposableEffect(doc) { onDispose { runCatching { doc?.close() } } }
    // unreadable (e.g. damaged by clearing the cache): fetch it again from Telegram once
    if (doc == null && attempt == 0) { LaunchedEffect(p) { attempt = 1 }; return }
    if (doc == null) { Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text(tr("PDF konnte nicht gelesen werden"), color = Color.White) }; return }
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    // Loaded in the background as soon as the PDF opens; selection waits for it instead of failing.
    val textDocJob = remember(p) {
        scope.async(Dispatchers.IO) {
            runCatching {
                com.tom_roush.pdfbox.android.PDFBoxResourceLoader.init(ctx.applicationContext)
                com.tom_roush.pdfbox.pdmodel.PDDocument.load(File(p))
            }.onFailure { android.util.Log.e("PDFSEL", "load failed", it) }.getOrNull()
        }
    }
    DisposableEffect(textDocJob) { onDispose { textDocJob.cancel(); runCatching { if (textDocJob.isCompleted) textDocJob.getCompleted()?.close() } } }
    val charCache = remember(p) { HashMap<Int, List<PdfChar>>() }
    var cacheTick by remember(p) { mutableStateOf(0) }
    val textLock = remember(p) { Mutex() }
    var sel by remember { mutableStateOf<PdfSel?>(null) }
    var handleDrag by remember { mutableStateOf(false) }
    val lock = remember(doc) { Mutex() }
    val widthPx = with(LocalDensity.current) { LocalConfiguration.current.screenWidthDp.dp.toPx() }.toInt() * 2
    var scale by remember { mutableStateOf(1f) }
    var offX by remember { mutableStateOf(0f) }
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    val page by remember {
        derivedStateOf {
            val info = listState.layoutInfo
            val mid = (info.viewportStartOffset + info.viewportEndOffset) / 2
            (info.visibleItemsInfo.firstOrNull { mid >= it.offset && mid <= it.offset + it.size }?.index ?: listState.firstVisibleItemIndex) + 1
        }
    }
    suspend fun charsFor(i: Int): List<PdfChar> {
        charCache[i]?.let { return it }
        val d = textDocJob.await() ?: return emptyList()
        val r = withContext(Dispatchers.IO) { textLock.withLock { extractChars(d, i) } }
        charCache[i] = r; cacheTick++
        return r
    }
    var lastTapT by remember { mutableStateOf(0L) }
    fun zoomTo(target: Float, tapX: Float, w: Float) {
        val s0 = scale; val o0 = offX
        val o1 = if (target <= 1f) 0f else ((tapX - w / 2) * (1f - target)).coerceIn(-w * (target - 1) / 2, w * (target - 1) / 2)
        scope.launch {
            androidx.compose.animation.core.animate(0f, 1f, animationSpec = androidx.compose.animation.core.spring(dampingRatio = 0.8f, stiffness = 300f)) { t, _ ->
                scale = s0 + (target - s0) * t
                offX = o0 + (o1 - o0) * t
            }
        }
    }
    Box(Modifier.fillMaxSize().pointerInput(Unit) {
        awaitEachGesture {
            val first = awaitFirstDown(requireUnconsumed = false)
            val t0 = System.currentTimeMillis()
            var moved = false
            do {
                val ev = awaitPointerEvent(androidx.compose.ui.input.pointer.PointerEventPass.Initial)
                if (ev.changes.size > 1 || ev.changes.any { (it.position - first.position).getDistance() > 24.dp.toPx() }) moved = true
                val multi = ev.changes.size > 1
                if (!handleDrag && (multi || scale > 1f)) {
                    val z = ev.calculateZoom(); val pan = ev.calculatePan()
                    scale = (scale * z).coerceIn(1f, 5f)
                    val max = size.width * (scale - 1f) / 2f
                    offX = if (scale <= 1f) 0f else (offX + pan.x).coerceIn(-max, max)
                    // while zoomed, the finger also moves the page up and down (the list scrolls by the matching distance)
                    if (scale > 1f) listState.dispatchRawDelta(-pan.y / scale)
                    ev.changes.forEach { if (it.positionChanged()) it.consume() }
                }
            } while (ev.changes.any { it.pressed })
            // two quick taps: zoom in at the tap, or back out
            val now = System.currentTimeMillis()
            if (!moved && !handleDrag && now - t0 < 300) {
                if (now - lastTapT < 350) { zoomTo(if (scale > 1.05f) 1f else 2.5f, first.position.x, size.width.toFloat()); lastTapT = 0 } else lastTapT = now
            }
        }
    }) {
        LazyColumn(Modifier.fillMaxSize().graphicsLayer { scaleX = scale; scaleY = scale; translationX = offX }.padding(top = 64.dp),
            state = listState, verticalArrangement = Arrangement.spacedBy(8.dp),
            // zoomed, the page is enlarged around the middle of the screen: its top and the end of the last page would lie beyond the screen's edge
            // and the list cannot scroll further than its own start – so it gets room above and below that makes them reachable
            contentPadding = PaddingValues(top = (LocalConfiguration.current.screenHeightDp * (1f - 1f / scale) / 2f).dp, bottom = (LocalConfiguration.current.screenHeightDp * (1f - 1f / scale) / 2f).dp)) {
            items(doc.pageCount) { i ->
                val bmp by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, i) {
                    value = withContext(Dispatchers.IO) {
                        lock.withLock {
                            runCatching {
                                doc.openPage(i).use { pg ->
                                    // sharp enough for zooming, but never bigger than the screen can draw (landscape and long pages crashed)
                                    var w = widthPx.coerceAtMost(4096)
                                    var h = (w.toFloat() * pg.height / pg.width).toInt()
                                    val maxPx = 12_000_000f
                                    if (w.toFloat() * h > maxPx) { val k = kotlin.math.sqrt(maxPx / (w.toFloat() * h)); w = (w * k).toInt().coerceAtLeast(1); h = (h * k).toInt().coerceAtLeast(1) }
                                    val b = Bitmap.createBitmap(w, h.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                                    b.eraseColor(android.graphics.Color.WHITE)
                                    pg.render(b, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                    b.asImageBitmap()
                                }
                            }.getOrNull()
                        }
                    }
                }
                cacheTick
                PdfPageView(bmp, i, sel?.takeIf { it.page == i }, charCache[i],
                    onLongPress = { pos, size ->
                        scope.launch {
                            val cs = charsFor(i)
                            if (cs.isEmpty()) { android.widget.Toast.makeText(ctx, tr("In diesem PDF gibt es keinen auswählbaren Text."), android.widget.Toast.LENGTH_SHORT).show(); return@launch }
                            val (idx, dist) = nearestChar(cs, pos.x / size.width, pos.y / size.height, size.height.toFloat() / size.width)
                            if (idx < 0 || dist > 0.08f) return@launch
                            var a = idx; var b = idx
                            fun blank(k: Int) = cs[k].ch.isBlank()
                            while (a > 0 && !blank(a - 1)) a--
                            while (b < cs.size - 1 && !blank(b + 1)) b++
                            sel = PdfSel(i, a, b)
                        }
                    },
                    onSelChange = { a, b -> sel = PdfSel(i, a, b) },
                    onClear = { sel = null },
                    onHandleDrag = { handleDrag = it })
            }
        }
        Surface(Modifier.align(Alignment.BottomCenter).padding(bottom = 28.dp), shape = androidx.compose.foundation.shape.RoundedCornerShape(50), color = Color.Black.copy(alpha = 0.65f)) {
            Text("$page / ${doc.pageCount}", color = Color.White, modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp), style = MaterialTheme.typography.labelLarge)
        }
        val cur = sel
        if (cur != null) {
            val cs = charCache[cur.page] ?: emptyList()
            Surface(Modifier.align(Alignment.TopCenter).padding(top = 72.dp), shape = androidx.compose.foundation.shape.RoundedCornerShape(50), color = Color(0xFF2B2B2B), shadowElevation = 6.dp) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton({
                        val text = cs.subList(cur.s, minOf(cur.e + 1, cs.size)).joinToString("") { it.ch }
                        val cm = ctx.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                        cm.setPrimaryClip(android.content.ClipData.newPlainText("PDF", text))
                        android.widget.Toast.makeText(ctx, tr("Kopiert"), android.widget.Toast.LENGTH_SHORT).show()
                        sel = null
                    }) { Text(tr("Kopieren"), color = Color.White) }
                    TextButton({ if (cs.isNotEmpty()) sel = PdfSel(cur.page, 0, cs.size - 1) }) { Text(tr("Alles"), color = Color.White) }
                    IconButton({ sel = null }) { Icon(androidx.compose.material.icons.Icons.Filled.Close, tr("Auswahl beenden"), tint = Color.White) }
                }
            }
        }
    }
}

/** One page picture with text selection on top: long press selects a word, the two handles extend it. */
@Composable
private fun PdfPageView(
    bmp: androidx.compose.ui.graphics.ImageBitmap?, pageIndex: Int, sel: PdfSel?, chars: List<PdfChar>?,
    onLongPress: (androidx.compose.ui.geometry.Offset, androidx.compose.ui.unit.IntSize) -> Unit,
    onSelChange: (Int, Int) -> Unit, onClear: () -> Unit, onHandleDrag: (Boolean) -> Unit,
) {
    var size by remember { mutableStateOf(androidx.compose.ui.unit.IntSize.Zero) }
    val selState by rememberUpdatedState(sel)
    val charsState by rememberUpdatedState(chars)
    val changeState by rememberUpdatedState(onSelChange)
    val dragState by rememberUpdatedState(onHandleDrag)
    val handleColor = MaterialTheme.colorScheme.primary
    Box(Modifier.fillMaxWidth()
        .onSizeChanged { size = it }
        .pointerInput(Unit) {
            detectTapGestures(onLongPress = { onLongPress(it, size) }, onTap = { onClear() })
        }
        .pointerInput(Unit) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                val s = selState; val cs = charsState
                if (s == null || cs == null || s.e >= cs.size) return@awaitEachGesture
                val w = size.width.toFloat(); val h = size.height.toFloat()
                val a = cs[s.s]; val b = cs[s.e]
                val startPt = androidx.compose.ui.geometry.Offset(a.x * w, (a.y + a.h) * h)
                val endPt = androidx.compose.ui.geometry.Offset((b.x + b.w) * w, (b.y + b.h) * h)
                val reach = 36.dp.toPx()
                val ds = (down.position - startPt).getDistance(); val de = (down.position - endPt).getDistance()
                val which = when { ds < reach && ds <= de -> 0; de < reach -> 1; else -> return@awaitEachGesture }
                val fixed = if (which == 0) s.e else s.s
                dragState(true); down.consume()
                do {
                    val ev = awaitPointerEvent()
                    val c = ev.changes.first()
                    // the finger sits under the text line, so the touched line is a bit higher than the finger
                    val (idx, _) = nearestChar(cs, c.position.x / w, (c.position.y - 22.dp.toPx()) / h, h / w)
                    if (idx >= 0) changeState(minOf(idx, fixed), maxOf(idx, fixed))
                    c.consume()
                } while (ev.changes.any { it.pressed })
                dragState(false)
            }
        }) {
        if (bmp != null) Image(bmp, null, Modifier.fillMaxWidth(), contentScale = ContentScale.FillWidth)
        else Box(Modifier.fillMaxWidth().height(400.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = Color.White) }
        if (sel != null && chars != null && sel.e < chars.size) {
            androidx.compose.foundation.Canvas(Modifier.matchParentSize()) {
                val w = this.size.width; val h = this.size.height
                for (k in sel.s..sel.e) {
                    val c = chars[k]
                    if (c.w <= 0f) continue
                    drawRect(Color(0x555B9BF5), androidx.compose.ui.geometry.Offset(c.x * w, c.y * h), androidx.compose.ui.geometry.Size(c.w * w, c.h * h))
                }
                val a = chars[sel.s]; val b = chars[sel.e]
                val r = 9.dp.toPx()
                fun handle(x: Float, y: Float) {
                    drawLine(handleColor, androidx.compose.ui.geometry.Offset(x, y - 2.dp.toPx()), androidx.compose.ui.geometry.Offset(x, y + r), strokeWidth = 2.dp.toPx())
                    drawCircle(handleColor, r, androidx.compose.ui.geometry.Offset(x, y + r))
                }
                handle(a.x * w, (a.y + a.h) * h)
                handle((b.x + b.w) * w, (b.y + b.h) * h)
            }
        }
    }
}


/** Decodes an image no larger than ~2.5x the screen, so big photos open quickly. */
private fun decodeScaled(path: String): androidx.compose.ui.graphics.ImageBitmap? {
    val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(path, o)
    var sample = 1
    while (o.outWidth / (sample * 2) >= 2800 || o.outHeight / (sample * 2) >= 2800) sample *= 2
    return BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })?.asImageBitmap()
}

/** Read-only content of a ZIP: folders can be opened and closed, files cannot be opened (the ZIP is not unpacked). */
@Composable
private fun ZipPage(item: Item) {
    var loaded by remember(item.id) { mutableStateOf(false) }
    var reload by remember(item.id) { mutableIntStateOf(0) }
    val entries by produceState<List<Repo.ZipFileEntry>?>(null, item.id, reload) { value = Repo.zipContents(item); loaded = true }
    val open = remember(item.id) { mutableStateListOf<String>() }
    val picked = remember(item.id) { mutableStateListOf<String>() }
    LaunchedEffect(item.id) { Repo.zipDl = null }
    val e = entries
    Column(Modifier.fillMaxSize().statusBarsPadding().padding(top = 64.dp)) {
        if (e == null) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                if (!loaded) CircularProgressIndicator()
                else Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(32.dp)) {
                    Icon(iconFor(item.symbol), null, Modifier.size(80.dp), tint = MaterialTheme.colorScheme.onSurface)
                    Spacer(Modifier.height(12.dp))
                    Text(item.title, color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.titleMedium)
                    val single = item.messages.count { parseContent(it.d("content") ?: J()).file != null } == 1
                    Text(if (single) tr("Für dieses ZIP gibt es noch kein Inhaltsverzeichnis. Das Handy kann es anlegen: Es liest nur das Ende der Datei. Danach kannst du hineinschauen und einzelne Dateien laden.") else tr("Für dieses ZIP gibt es kein Inhaltsverzeichnis. Geteilte ZIPs verpackt die Mac-App neu (Einstellungen → ZIP-Dateien optimieren)."), color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
                    if (single) {
                        val os = rememberCoroutineScope(); var busyIdx by remember { mutableStateOf(false) }
                        Button({ busyIdx = true; os.launch { val ok = ZipOpt.indexItem(item); busyIdx = false; if (ok) reload++ } }, enabled = !busyIdx, modifier = Modifier.padding(top = 12.dp)) {
                            Text(if (busyIdx) tr("Lese Verzeichnis …") else tr("Inhaltsverzeichnis anlegen"))
                        }
                    }
                    val zs = rememberCoroutineScope(); val zc = LocalContext.current
                    val pc = item.messages.count { parseContent(it.d("content") ?: J()).file != null }
                    Button({ zs.launch { val n = Repo.unpackZipToDownloads(item); android.widget.Toast.makeText(zc, when { n > 0 -> tr("{0} Dateien in „Downloads“ entpackt", n); n < 0 -> tr("Teile in „Downloads“ gespeichert"); else -> if (Repo.bigDeclined) tr("Abgebrochen") else tr("Download nicht möglich") }, android.widget.Toast.LENGTH_LONG).show() } },
                        Modifier.padding(top = 16.dp)) { Text(if (pc > 1) tr("Alle {0} ZIP-Teile laden und entpacken", pc) else tr("ZIP laden und entpacken")) }
                }
            }
            return@Column
        }
        // folders first, then files; a folder shows when all its parents are open
        val dirs = HashMap<String, Long>()
        for (en in e) { val parts = en.path.split('/'); for (i in 1 until parts.size) { val d = parts.take(i).joinToString("/"); dirs[d] = (dirs[d] ?: 0) + en.size } }
        val rows = ArrayList<Triple<String, Boolean, Long>>()   // path, isDir, size
        dirs.keys.forEach { rows.add(Triple(it, true, dirs[it]!!)) }
        e.forEach { rows.add(Triple(it.path, false, it.size)) }
        fun parentOpen(p: String): Boolean { val parts = p.split('/'); return (1 until parts.size).all { parts.take(it).joinToString("/") in open } }
        val visible = rows.filter { parentOpen(it.first) }.sortedWith(Comparator { a, b ->
            val pa = a.first.split('/'); val pb = b.first.split('/')
            var i = 0
            while (i < pa.size && i < pb.size) {
                if (pa[i] != pb[i]) {
                    val da = a.second || i < pa.size - 1; val db = b.second || i < pb.size - 1
                    return@Comparator if (da != db) (if (da) -1 else 1) else pa[i].lowercase().compareTo(pb[i].lowercase())
                }
                i++
            }
            pa.size - pb.size
        })
        val ctx = LocalContext.current
        val zscope = rememberCoroutineScope()
        val parts = item.messages.count { parseContent(it.d("content") ?: J()).file != null }
        Button({ zscope.launch { val n = Repo.unpackZipToDownloads(item); android.widget.Toast.makeText(ctx, when { n > 0 -> tr("{0} Dateien in „Downloads“ entpackt", n); n < 0 -> tr("Teile in „Downloads“ gespeichert (zum Entpacken zusammen in einen Ordner legen)"); else -> if (Repo.bigDeclined) tr("Abgebrochen") else tr("Download nicht möglich") }, android.widget.Toast.LENGTH_LONG).show() } },
            Modifier.padding(horizontal = 20.dp, vertical = 6.dp)) {
            Text(if (parts > 1) tr("Alle {0} ZIP-Teile laden und entpacken", parts) else tr("ZIP laden und entpacken"))
        }
        Text(tr("{0} Dateien · {1}", e.size, android.text.format.Formatter.formatShortFileSize(ctx, e.sumOf { it.size })), color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp))
        Text(tr("Mit dem Pfeil bei einer Datei oder einem Ordner lädst du nur die nötigen ZIP-Teile und speicherst sie in „Downloads“."), color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f), style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 20.dp, vertical = 2.dp))
        val busy = Repo.zipDl?.finished == false
        fun pickedEntries(): List<Repo.ZipFileEntry> = e.filter { en -> picked.any { p -> en.path == p || en.path.startsWith("$p/") } }
        if (picked.isNotEmpty()) {
            val sel = pickedEntries()
            Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(tr("{0} Datei(en) · {1}", sel.size, android.text.format.Formatter.formatShortFileSize(ctx, sel.sumOf { it.size })), color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f))
                TextButton({ picked.clear() }) { Text(tr("Aufheben")) }
                Button({
                    zscope.launch {
                        val n = Repo.downloadZipEntries(item, zipKeyOf(item), sel)
                        android.widget.Toast.makeText(ctx, if (n > 0) tr("{0} Datei(en) in „Downloads“ gespeichert", n) else if (n < 0) tr("Alles entpackt in „Downloads“") else tr("Download nicht möglich"), android.widget.Toast.LENGTH_LONG).show()
                    }
                }, enabled = !busy && sel.isNotEmpty()) { Text(tr("Herunterladen")) }
            }
        }
        Repo.zipDl?.let { d ->
            Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp)) {
                if (d.finished) Text(d.phase, color = if (d.failed) Color(0xFFFF6B6B) else Color(0xFF7BD88F), style = MaterialTheme.typography.bodyMedium)
                else {
                    val f = d.fraction
                    if (f != null && f > 0f) LinearProgressIndicator(progress = { f }, Modifier.fillMaxWidth()) else LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text(d.phase, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp))
                }
            }
        }
        val dirCnt = HashMap<String, Int>()
        for (en in e) { val ps = en.path.split('/'); for (i in 1 until ps.size) { val d = ps.take(i).joinToString("/"); dirCnt[d] = (dirCnt[d] ?: 0) + 1 } }
        androidx.compose.foundation.lazy.LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(top = 6.dp, bottom = 24.dp)) {
            items(visible.size, key = { visible[it].first + visible[it].second }) { i ->
                val (path, isDir, size) = visible[i]
                val depth = path.count { it == '/' }
                val selMode = picked.isNotEmpty()
                fun togglePick() { if (path in picked) picked.remove(path) else picked.add(path) }
                val ext = path.substringAfterLast('.', "").lowercase()
                val symbol = when (ext) { "jpg", "jpeg", "png", "gif", "webp", "heic", "bmp", "tif", "tiff", "raw", "dng" -> "photo"; "mp4", "mov", "mkv", "avi", "webm", "m4v" -> "video"; "mp3", "wav", "m4a", "aac", "flac", "ogg" -> "audio"; else -> "doc" }
                val sizeText = android.text.format.Formatter.formatShortFileSize(ctx, size)
                val sub = if (isDir) tr("{0} Dateien · {1}", dirCnt[path] ?: 0, sizeText) else sizeText + (if (ext.isNotEmpty()) " · ${ext.uppercase()}" else "")
                androidx.compose.runtime.CompositionLocalProvider(LocalRowShape provides rowShape(i, visible.size)) {
                    Box(Modifier.padding(horizontal = 12.dp).padding(start = (depth * 14).dp, top = 1.dp, bottom = 1.dp)) {
                        Box(Modifier.clip(LocalRowShape.current).background(rowBg())) {
                            CardRow(
                                onClick = { if (selMode) togglePick() else if (isDir) { if (path in open) open.removeAll { it == path || it.startsWith("$path/") } else open.add(path) } },
                                onLongClick = { togglePick() },
                                leading = { PickLead(if (selMode) path in picked else null) { if (isDir) PaperFolder(Color(0xFF8AB4F8), 44.dp, seed = path.hashCode().toLong()) else SymbolTile(symbol) } },
                                title = path.substringAfterLast('/'), sub = sub,
                                action = {
                                    IconButton({
                                        val pick = if (isDir) e.filter { it.path.startsWith("$path/") } else e.filter { it.path == path }
                                        zscope.launch {
                                            val n = Repo.downloadZipEntries(item, zipKeyOf(item), pick)
                                            android.widget.Toast.makeText(ctx, if (n > 0) tr("{0} Datei(en) in „Downloads“ gespeichert", n) else if (n < 0) tr("Alles entpackt in „Downloads“") else tr("Download nicht möglich"), android.widget.Toast.LENGTH_LONG).show()
                                        }
                                    }, enabled = !busy) { Icon(Icons.Filled.Download, if (isDir) tr("Ordner herunterladen") else tr("Datei herunterladen"), tint = MaterialTheme.colorScheme.onSurfaceVariant) }
                                })
                        }
                    }
                }
            }
        }
    }
}


private fun zipKeyOf(item: Item): String = (item.fileName ?: item.title).substringBeforeLast('.').replace(Regex(""" \(Teil \d+ von \d+\)$"""), "")

/** True for what the viewer can show itself: posts, ZIPs, audio/video, images and PDFs. Everything else is opened by another app directly. */
fun needsViewer(item: Item): Boolean {
    if (item.isPost || Repo.isZip(item) || PreviewDoc.kindOf(item) != null) return true
    if (Repo.streamOf(Parsed(file = item.mainFileId, size = item.size, mime = item.mime, symbol = item.symbol), item.title) != null) return true
    val ext = item.fileName?.substringAfterLast('.', "")?.lowercase() ?: ""
    return item.symbol == "photo" || item.mime?.startsWith("image/") == true || ext in setOf("png", "jpg", "jpeg", "gif", "webp", "bmp", "pdf") || item.mime == "application/pdf"
}


/** Information panel under a picture: name, date, size, dimensions, camera data and location (read from the file's EXIF data). */
@Composable
private fun InfoPanel(item: Item, modifier: Modifier) {
    val ctx = LocalContext.current
    class Meta(val rows: List<Triple<androidx.compose.ui.graphics.vector.ImageVector, String, String?>>, val lat: Double?, val lon: Double?)
    val meta by produceState<Meta?>(null, item.id) {
        value = withContext(Dispatchers.IO) {
            val rows = ArrayList<Triple<androidx.compose.ui.graphics.vector.ImageVector, String, String?>>()
            var lat: Double? = null; var lon: Double? = null
            val isPhoto = item.symbol == "photo" || item.mime?.startsWith("image/") == true
            // Only look into the file when it is a picture (it is open anyway) or already on the phone; never download a video / archive just for this.
            val path = item.mainFileId?.let { fid -> if (isPhoto || fid in Repo.localFiles) Repo.path(fid) else null }
            var duration: String? = null
            val dateFmt = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.LONG, java.text.DateFormat.SHORT, I18n.locale)
            var date = dateFmt.format(java.util.Date(item.dateSec * 1000))
            var dim: String? = null; var cam: String? = null; var tech: String? = null
            if (path != null) runCatching {
                val ex = android.media.ExifInterface(path)
                ex.getAttribute(android.media.ExifInterface.TAG_DATETIME_ORIGINAL)?.let { d ->
                    runCatching { java.text.SimpleDateFormat("yyyy:MM:dd HH:mm:ss", java.util.Locale.US).parse(d) }.getOrNull()?.let { date = dateFmt.format(it) }
                }
                if (item.symbol == "video") runCatching {
                    val mr = android.media.MediaMetadataRetriever(); mr.setDataSource(path)
                    val ms = mr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                    val vw = mr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull(); val vh = mr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull()
                    if (ms > 0) duration = "%d:%02d".format(ms / 60000, ms / 1000 % 60) + if (ms >= 3600000) "" else ""
                    if (vw != null && vh != null) dim = "$vw × $vh"
                    mr.release()
                }
                val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }; BitmapFactory.decodeFile(path, o)
                if (o.outWidth > 0) { val mp = o.outWidth * o.outHeight / 1_000_000.0; dim = "${o.outWidth} × ${o.outHeight}" + if (mp >= 1) "  ·  %.1f MP".format(java.util.Locale.GERMANY, mp) else "" }
                val make = ex.getAttribute(android.media.ExifInterface.TAG_MAKE)?.trim(); val model = ex.getAttribute(android.media.ExifInterface.TAG_MODEL)?.trim()
                cam = listOfNotNull(make?.takeIf { model == null || !model.startsWith(it, true) }, model).joinToString(" ").ifBlank { null }
                val parts = ArrayList<String>()
                ex.getAttribute(android.media.ExifInterface.TAG_F_NUMBER)?.toDoubleOrNull()?.let { parts.add("f/%.1f".format(java.util.Locale.US, it)) }
                ex.getAttribute(android.media.ExifInterface.TAG_EXPOSURE_TIME)?.toDoubleOrNull()?.let { parts.add(if (it < 1) "1/${Math.round(1 / it)} s" else "%.1f s".format(java.util.Locale.US, it)) }
                ex.getAttribute(android.media.ExifInterface.TAG_ISO_SPEED_RATINGS)?.let { parts.add("ISO $it") }
                ex.getAttribute(android.media.ExifInterface.TAG_FOCAL_LENGTH)?.let { f -> runCatching { f.split("/").let { p -> if (p.size == 2) p[0].toDouble() / p[1].toDouble() else f.toDouble() } }.getOrNull()?.let { parts.add("%.0f mm".format(java.util.Locale.US, it)) } }
                tech = parts.joinToString("  ·  ").ifBlank { null }
                val ll = FloatArray(2); if (ex.getLatLong(ll)) { lat = ll[0].toDouble(); lon = ll[1].toDouble() }
            }
            rows.add(Triple(Icons.Filled.Event, date, item.fileName ?: item.title))
            rows.add(Triple(when (item.symbol) { "video" -> Icons.Filled.Movie; "audio" -> Icons.Filled.MusicNote; "photo" -> Icons.Filled.Image; else -> Icons.Filled.Description }, item.title, listOfNotNull(dim, duration, if (item.size > 0) Repo.formatSize(item.size) else null).joinToString("  ·  ").ifBlank { null }))
            if (cam != null) rows.add(Triple(Icons.Filled.CameraAlt, cam!!, tech))
            Repo.folders.firstOrNull { it.id == item.chatId }?.let { rows.add(Triple(Icons.Filled.Folder, Repo.pathName(it), tr("Ordner in Telefiles"))) }
            Meta(rows, lat, lon)
        }
    }
    val place by produceState<String?>(null, meta) {
        val m = meta; val la = m?.lat; val lo = m?.lon
        if (la != null && lo != null) value = withContext(Dispatchers.IO) {
            runCatching {
                @Suppress("DEPRECATION") val a = android.location.Geocoder(ctx, java.util.Locale.getDefault()).getFromLocation(la, lo, 1)?.firstOrNull()
                listOfNotNull(a?.thoroughfare, a?.locality, a?.countryName).joinToString(", ").ifBlank { null }
            }.getOrNull()
        }
    }
    Surface(modifier, shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 24.dp).padding(top = 10.dp, bottom = 32.dp)) {
            Box(Modifier.align(Alignment.CenterHorizontally).width(36.dp).height(4.dp).clip(RoundedCornerShape(50)).background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)))
            Spacer(Modifier.height(14.dp))
            Text(tr("Details"), style = MaterialTheme.typography.titleLarge)
            Spacer(Modifier.height(10.dp))
            val m = meta
            if (m == null) CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
            else {
                m.rows.forEach { (icon, t, sub) ->
                    Row(Modifier.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(icon, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.width(18.dp))
                        Column { Text(t, style = MaterialTheme.typography.bodyLarge); if (sub != null) Text(sub, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    }
                }
                val la = m.lat; val lo = m.lon
                Row(Modifier.padding(vertical = 8.dp).then(if (la != null && lo != null) Modifier.clip(RoundedCornerShape(12.dp)).clickable {
                    runCatching { ctx.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse("geo:$la,$lo?q=$la,$lo(${android.net.Uri.encode(item.title)})")).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }
                } else Modifier), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.LocationOn, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.width(18.dp))
                    Column {
                        if (la != null && lo != null) {
                            Text(place ?: "%.5f, %.5f".format(java.util.Locale.US, la, lo), style = MaterialTheme.typography.bodyLarge)
                            Text((if (place != null) "%.5f, %.5f  ·  ".format(java.util.Locale.US, la, lo) else "") + tr("In Karten öffnen"), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
                        } else Text(tr("Kein Standort gespeichert"), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}


/** Re-flows a post for reading, like an e-book: blank lines and single line breaks become paragraphs with space between them,
 *  but lines that were only hard-wrapped in the middle of a sentence are joined again. */
class ReadPara(val text: String, val afterBlank: Boolean)

/** Paragraphs for reading: a line break gives a small gap, an empty line a bigger one; lines that were only wrapped are joined. */
fun readingParagraphs(text: String): List<ReadPara> {
    val out = ArrayList<ReadPara>(); val cur = StringBuilder(); var blank = false; var curBlank = false
    fun flush() { if (cur.isNotBlank()) out.add(ReadPara(cur.toString().trim(), curBlank)); cur.setLength(0) }
    val listStart = Regex("^([-•*–—]|\\d+[.)])\\s")
    for (raw in text.replace("\r", "").split("\n")) {
        val line = raw.trim()
        if (line.isEmpty()) { flush(); blank = true; continue }
        val prevEnd = cur.lastOrNull()
        val wrapped = cur.isNotEmpty() && prevEnd != null && prevEnd !in ".!?:;…)\"»”" && line[0].isLowerCase() && !listStart.containsMatchIn(line)
        if (wrapped) cur.append(' ').append(line) else { flush(); cur.append(line); curBlank = blank; blank = false }
    }
    flush()
    return out
}


/** Links in a paragraph of a post: a tap opens the page in the browser (t.me opens Telegram). */
fun linkedPara(body: String, color: Color): androidx.compose.ui.text.AnnotatedString = androidx.compose.ui.text.buildAnnotatedString {
    append(body)
    val style = androidx.compose.ui.text.TextLinkStyles(androidx.compose.ui.text.SpanStyle(color = color, textDecoration = androidx.compose.ui.text.style.TextDecoration.Underline))
    Regex("""(https?://|www\.|t\.me/|youtu\.be/)[^\s<>"]+""").findAll(body).forEach { m ->
        var v = m.value; var end = m.range.last + 1
        while (v.isNotEmpty() && v.last() in ".,;:!?)»”\"'") { v = v.dropLast(1); end-- }
        if (v.length < 4) return@forEach
        addLink(androidx.compose.ui.text.LinkAnnotation.Url(if (v.startsWith("http")) v else "https://$v", style), m.range.first, end)
    }
}

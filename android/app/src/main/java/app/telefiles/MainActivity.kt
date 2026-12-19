package app.telefiles

import androidx.compose.ui.draw.drawWithContent
import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Bundle
import android.webkit.MimeTypeMap
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.ui.unit.sp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.foundation.background
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Article
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import kotlinx.coroutines.launch
import java.io.File
import java.text.DateFormat
import java.util.Date

class TelefilesApp : Application() {
    override fun onCreate() {
        super.onCreate(); I18n.load(this); Repo.init(this)
        // a crash is written into the log with where it happened (menu → "Protokoll teilen"), then Android ends the app as usual
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            runCatching { Repo.dlLog("ABSTURZ (Build $BUILD_STAMP) in ${t.name}:\n" + android.util.Log.getStackTraceString(e).take(8000)) }
            prev?.uncaughtException(t, e)
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
class MainActivity : ComponentActivity() {
    /** Files or text sent here with "Teilen" from another app. */
    private fun takeShare(i: Intent?) {
        if (i == null || (i.action != Intent.ACTION_SEND && i.action != Intent.ACTION_SEND_MULTIPLE)) return
        @Suppress("DEPRECATION")
        val uris: List<Uri> = if (i.action == Intent.ACTION_SEND) listOfNotNull(i.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))
            else i.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM) ?: emptyList()
        val text = i.getStringExtra(Intent.EXTRA_TEXT)?.takeIf { it.isNotBlank() }
        // a link shared from YouTube, Instagram, TikTok, the browser …: offer to fetch its video or audio
        if (uris.isEmpty() && WebImport.linkIn(text) != null) { WebImport.open(text); i.action = null; return }
        if (uris.isNotEmpty() || text != null) Repo.pendingShare = Repo.Share(uris, if (uris.isEmpty()) text else null)
        i.action = null
    }
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); takeShare(intent) }
    override fun onStart() { super.onStart(); Repo.onAppResumed() }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // opened anew (not just turned): always in "Meine Dateien", also when the app was still alive in the background
        if (savedInstanceState == null && Repo.selected != null) {
            // one tab only: a second tab of before is not opened again
            Tabs.active = 0; Tabs.list[0].mode = 0
            while (Tabs.list.size > 1) Tabs.list.removeAt(Tabs.list.size - 1)
            Repo.searchText = ""; Repo.trashReturn = null
            Repo.savedFolder()?.let { Repo.select(it) }
        }
        takeShare(intent)
        setContent {
            val dark = androidx.compose.foundation.isSystemInDarkTheme()
            val scheme = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (dark) dynamicDarkColorScheme(this) else dynamicLightColorScheme(this)
            } else if (dark) darkColorScheme() else lightColorScheme()
            val preview = if (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0) intent.getStringExtra("preview")?.let { n -> Stage.values().firstOrNull { it.name == n } } else null
            TextScaled { MaterialExpressiveTheme(colorScheme = scheme, motionScheme = MotionScheme.expressive()) { Box(Modifier.fillMaxSize()) { Surface(Modifier.fillMaxSize(), color = pageColor()) { Box(Modifier.fillMaxSize().grainBehind(0.45f, 0)) { if (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0 && intent.getStringExtra("doc") != null) { val dp = intent.getStringExtra("doc")!!; Repo.demoPaths[-201] = dp; FileViewer(listOf(Item("dbg", -1L, emptyList(), false, dp.substringAfterLast('/'), "", "", 0L, "doc", null, -201, dp.substringAfterLast('/'), java.io.File(dp).length(), null)), 0) { finish() } } else if (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0 && intent.getBooleanExtra("tutorial", false)) { LaunchedEffect(Unit) { Repo.tutorialOpen = true }; if (Repo.tutorialOpen) TutorialScreen() } else Root(preview) } } } } }
        }
    }
}

@Composable
fun Root(preview: Stage? = null) {
    when (preview ?: Repo.stage) {
        Stage.Credentials -> CredentialsScreen()
        Stage.Starting -> Centered { CircularProgressIndicator() }
        Stage.Phone -> SingleFieldScreen(tr("Telefonnummer"), tr("Mit Ländervorwahl, z. B. +49…"), KeyboardType.Phone, false, extra = { TextButton({ Repo.startQr() }) { Text(tr("Stattdessen mit QR-Code anmelden")) } }) { Repo.submitPhone(it) }
        Stage.Code -> SingleFieldScreen(tr("Code"), Repo.codeHint, KeyboardType.Number, false, extra = { Column { if (Repo.canResend) TextButton({ Repo.resendCode() }) { Text(tr("Code anders senden (z. B. per SMS)")) }; TextButton({ Repo.startQr() }) { Text(tr("Stattdessen mit QR-Code anmelden")) } } }) { Repo.submitCode(it) }
        Stage.Qr -> QrScreen()
        Stage.Password -> SingleFieldScreen(tr("Passwort"), tr("Dein Zwei-Faktor-Passwort von Telegram."), KeyboardType.Password, true) { Repo.submitPassword(it) }
        Stage.Unsupported -> Centered { Text(Repo.authError ?: tr("Nicht unterstützt"), modifier = Modifier.padding(24.dp)) }
        Stage.Ready -> {
            Box(Modifier.fillMaxSize()) { MainScreen(); if (Repo.tutorialOpen) TutorialScreen() }
            UpdateDialog()
            LaunchedEffect(Repo.settingsLoaded, Repo.tutorialDone) { if (Repo.settingsLoaded && !Repo.tutorialDone) Repo.tutorialOpen = true }
        }
    }
}

@Composable
fun Centered(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxSize().safeDrawingPadding(), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally, content = content)
}

@Composable
fun AuthFrame(title: String, hint: String, below: (@Composable ColumnScope.() -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Box(Modifier.size(88.dp).clip(RoundedCornerShape(28.dp)).background(MaterialTheme.colorScheme.primary), contentAlignment = Alignment.Center) {
            Icon(Icons.Filled.FolderOpen, null, Modifier.size(46.dp), tint = MaterialTheme.colorScheme.onPrimary)
        }
        Spacer(Modifier.height(16.dp))
        Text("Telefiles", style = MaterialTheme.typography.headlineLarge, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
        Text(tr("Deine Dateien in Telegram"), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(32.dp))
        Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(28.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
            Column(Modifier.padding(24.dp)) {
                Text(title, style = MaterialTheme.typography.headlineSmall)
                Spacer(Modifier.height(8.dp))
                Text(hint, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(20.dp))
                content()
            }
        }
        below?.let { Spacer(Modifier.height(8.dp)); it() }
    }
}

@Composable
private fun AuthError() {
    Repo.authError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 12.dp)) }
}

@Composable
fun CredentialsScreen() {
    var id by remember { mutableStateOf("") }
    var hash by remember { mutableStateOf("") }
    val uri = androidx.compose.ui.platform.LocalUriHandler.current
    AuthFrame(tr("Telegram-Zugang einrichten"), tr("Telefiles braucht einmalig deinen eigenen Telegram-Zugang (api_id und api_hash). Die Werte bleiben nur auf diesem Gerät."),
        below = { TextButton({ runCatching { uri.openUri("https://my.telegram.org/apps") } }) { Icon(Icons.AutoMirrored.Filled.OpenInNew, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text(tr("my.telegram.org öffnen")) } }) {
        // short guide: where the two values come from
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh).padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(tr("So kommst du an die Werte (kostenlos, ca. 2 Minuten):"), style = MaterialTheme.typography.labelLarge)
            @Composable fun step(n: String, t: String) {
                Row(verticalAlignment = Alignment.Top) {
                    Text(n, color = MaterialTheme.colorScheme.primary, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold, modifier = Modifier.width(22.dp))
                    Text(t, style = MaterialTheme.typography.bodyMedium)
                }
            }
            step("1", tr("Öffne unten my.telegram.org und melde dich mit deiner Telefonnummer an. Telegram schickt dir einen Code."))
            step("2", tr("Wähle „API development tools“ und lege eine App an. Name und Kurzname sind frei, zum Beispiel „Telefiles“."))
            step("3", tr("Dort stehen „App api_id“ (eine Zahl) und „App api_hash“ (lange Buchstaben und Zahlen). Kopiere beide hierher."))
        }
        Spacer(Modifier.height(16.dp))
        OutlinedTextField(id, { id = it }, label = { Text("api_id") }, singleLine = true, shape = RoundedCornerShape(16.dp),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = androidx.compose.ui.text.input.ImeAction.Next), modifier = Modifier.fillMaxWidth())
        Spacer(Modifier.height(12.dp))
        OutlinedTextField(hash, { hash = it }, label = { Text("api_hash") }, singleLine = true, shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth())
        AuthError()
        Spacer(Modifier.height(20.dp))
        Button(onClick = { Repo.saveCredentials(id, hash) }, enabled = id.isNotBlank() && hash.isNotBlank(), modifier = Modifier.fillMaxWidth().height(52.dp)) { Text(tr("Weiter")) }
    }
}

@Composable
fun SingleFieldScreen(title: String, hint: String, kb: KeyboardType, secret: Boolean, extra: (@Composable () -> Unit)? = null, onSubmit: (String) -> Unit) {
    var value by remember { mutableStateOf("") }
    val submit = { if (value.isNotBlank() && !Repo.busy) onSubmit(value.trim()) }
    AuthFrame(title, hint, below = extra?.let { e -> { e() } }) {
        OutlinedTextField(value, { value = it }, singleLine = true, shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth(),
            keyboardOptions = KeyboardOptions(keyboardType = kb, imeAction = androidx.compose.ui.text.input.ImeAction.Done),
            keyboardActions = androidx.compose.foundation.text.KeyboardActions(onDone = { submit() }),
            visualTransformation = if (secret) PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None)
        AuthError()
        Spacer(Modifier.height(20.dp))
        Button(onClick = { submit() }, enabled = value.isNotBlank() && !Repo.busy, modifier = Modifier.fillMaxWidth().height(52.dp)) {
            if (Repo.busy) CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onPrimary) else Text(tr("Weiter"))
        }
    }
}

fun openFile(ctx: Context, path: String, mime: String?) {
    val file = File(path)
    val uri = FileProvider.getUriForFile(ctx, "app.telefiles.files", file)
    val ext = MimeTypeMap.getFileExtensionFromUrl(file.name)
    val type = mime?.takeIf { it.isNotEmpty() && it != "application/octet-stream" }
        ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext.lowercase()) ?: "*/*"
    val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, type).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    if (type == "application/vnd.android.package-archive" || file.extension.equals("apk", true)) {
        intent.setDataAndType(uri, "application/vnd.android.package-archive")
        runCatching { ctx.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    } else runCatching { ctx.startActivity(Intent.createChooser(intent, null)) }
}

/** Share files (and the text of text-only posts) with other apps, Telegram included. */
fun shareItems(ctx: Context, files: List<Pair<String, String?>>, texts: List<String>) {
    val uris = ArrayList(files.map { FileProvider.getUriForFile(ctx, "app.telefiles.files", File(it.first)) })
    val intent = Intent(if (uris.size > 1) Intent.ACTION_SEND_MULTIPLE else Intent.ACTION_SEND).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    val types = files.map { (p, m) ->
        m?.takeIf { it.isNotEmpty() && it != "application/octet-stream" }
            ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(File(p).extension.lowercase()) ?: "*/*"
    }.distinct()
    intent.type = when { types.isEmpty() -> "text/plain"; types.size == 1 -> types[0]; types.all { it.substringBefore('/') == types[0].substringBefore('/') } -> types[0].substringBefore('/') + "/*"; else -> "*/*" }
    if (texts.isNotEmpty()) {
        // Line breaks survive in several forms: plain text with \n, HTML with <br>/<p> for apps that read rich text, the first line as title.
        val plain = texts.joinToString("\n\n").replace("\r\n", "\n").replace('\r', '\n')
        val html = plain.split("\n\n").joinToString("") { para ->
            "<p>" + android.text.TextUtils.htmlEncode(para).replace("\n", "<br>") + "</p>"
        }
        intent.putExtra(Intent.EXTRA_TEXT, plain)
        intent.putExtra(Intent.EXTRA_HTML_TEXT, html)
        plain.lineSequence().firstOrNull { it.isNotBlank() }?.let { intent.putExtra(Intent.EXTRA_SUBJECT, it.take(120)); intent.putExtra(Intent.EXTRA_TITLE, it.take(120)) }
        intent.clipData = android.content.ClipData.newHtmlText("Telefiles", plain, html)
    }
    if (uris.size == 1) intent.putExtra(Intent.EXTRA_STREAM, uris[0]) else if (uris.size > 1) intent.putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
    runCatching { ctx.startActivity(Intent.createChooser(intent, null)) }
}

fun iconFor(symbol: String): ImageVector = when (symbol) {
    "photo" -> Icons.Filled.Image
    "video" -> Icons.Filled.Movie
    "audio" -> Icons.Filled.AudioFile
    "post" -> Icons.AutoMirrored.Filled.Article
    else -> Icons.AutoMirrored.Filled.InsertDriveFile
}

@Composable
fun PostDialog(item: Item, onClose: () -> Unit, onEdit: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var viewIdx by remember { mutableStateOf<Int?>(null) }
    val medias = remember(item.id) {
        item.messages.mapNotNull { m ->
            val p = parseContent(m.d("content") ?: J()); val fid = p.file ?: return@mapNotNull null
            Item("${item.chatId}-${m.i("id")}", item.chatId, listOf(m), false, p.name ?: item.title, "", "", item.dateSec, p.symbol,
                p.thumb, fid, p.name, p.size, p.mime)
        }
    }
    Dialog(onDismissRequest = { if (viewIdx != null) viewIdx = null else onClose() }, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
      Box(Modifier.fillMaxSize()) {
        Surface(Modifier.fillMaxSize(), color = pageColor()) {
            Column(Modifier.fillMaxSize()) {
                // Top bar (sits under the status bar)
                Row(Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 4.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClose) { Icon(Icons.Filled.Close, tr("Schließen")) }
                    Column(Modifier.weight(1f).padding(horizontal = 4.dp)) {
                        Text(item.subtitle.ifEmpty { tr("Post") }, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(dateTextFull(item.dateSec) + (if (medias.isNotEmpty()) tr(" · {0} {1}", medias.size, if (medias.size == 1) tr("Datei") else tr("Dateien")) else ""),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                    }
                    IconButton({ Repo.openInTelegram(ctx, item) }) { Icon(androidx.compose.material.icons.Icons.Filled.Send, tr("In Telegram öffnen")) }
                    IconButton(onEdit) { Icon(Icons.Filled.Edit, tr("Bearbeiten")) }
                }
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(top = 4.dp, bottom = 24.dp).navigationBarsPadding(),
                    verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    if (item.text.isNotEmpty()) {
                        Surface(Modifier.fillMaxWidth(), shape = SquircleShape, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                            SelectionContainer {
                                Text(item.text, Modifier.padding(horizontal = 20.dp, vertical = 18.dp),
                                    style = MaterialTheme.typography.bodyLarge.copy(lineHeight = 26.sp))
                            }
                        }
                    }
                    var firstPlayable = true
                    item.messages.forEach { m ->
                        val p = parseContent(m.d("content") ?: J())
                        val fid = p.file ?: return@forEach
                        val stream = Repo.streamOf(p, p.name ?: item.title)
                        val mi = medias.indexOfFirst { it.mainFileId == fid }
                        if (stream != null && firstPlayable) {
                            firstPlayable = false
                            Surface(shape = SquircleShape, color = Color.Black, modifier = Modifier.fillMaxWidth()) {
                                StreamPlayer(stream, Modifier.fillMaxWidth().height(if (stream.isVideo) 240.dp else 90.dp), autoplay = true)
                            }
                        } else if (mi >= 0) {
                            PostMediaCard(medias[mi], p) { if (stream != null) { onClose(); Repo.showStream(stream) } else viewIdx = mi }
                        }
                    }
                }
            }
        }
        viewIdx?.let { i -> FileViewer(medias, i) { viewIdx = null } }
      }
    }
}

/** A "shape" that clips nothing visible (a huge rectangle): lets a picture's soft edge reach beyond its frame. */
val WideOpenShape = object : androidx.compose.ui.graphics.Shape {
    override fun createOutline(size: androidx.compose.ui.geometry.Size, layoutDirection: androidx.compose.ui.unit.LayoutDirection, density: androidx.compose.ui.unit.Density) =
        androidx.compose.ui.graphics.Outline.Rectangle(androidx.compose.ui.geometry.Rect(-2000f, -2000f, size.width + 2000f, size.height + 2000f))
}

/** Fades the edges of a picture out (the border is not seen: the picture melts into the glow around it). */
fun Modifier.softEdges(r: androidx.compose.ui.unit.Dp): Modifier = this
    // the fade is centred on the edge of the picture: half of it (r / 2) inside, half outside – so the picture is drawn that much larger than its frame
    .layout { m, c ->
        val pad = (r.toPx() / 2).toInt(); val w = c.maxWidth; val h = c.maxHeight
        val p = m.measure(androidx.compose.ui.unit.Constraints.fixed(w + 2 * pad, h + 2 * pad))
        layout(w, h) { p.place(-pad, -pad) }
    }
    .graphicsLayer { compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.Offscreen }
    .drawWithContent {
        drawContent()
        val f = r.toPx()
        val fx = (f / size.width).coerceIn(0.01f, 0.49f); val fy = (f / size.height).coerceIn(0.01f, 0.49f)
        // smooth ease (no visible rim): the transparency follows an S curve over the whole width of the fade
        fun ease(f0: Float) = listOf(0f to 0f, 0.15f to 0.03f, 0.3f to 0.13f, 0.5f to 0.5f, 0.7f to 0.87f, 0.85f to 0.97f, 1f to 1f).map { (t, a) -> (f0 * t) to Color.Black.copy(alpha = a) }
        fun stops(fr: Float): Array<Pair<Float, Color>> = (ease(fr) + ease(fr).reversed().map { (t, c) -> (1f - t) to c }).toTypedArray()
        drawRect(androidx.compose.ui.graphics.Brush.horizontalGradient(*stops(fx)), blendMode = androidx.compose.ui.graphics.BlendMode.DstIn)
        drawRect(androidx.compose.ui.graphics.Brush.verticalGradient(*stops(fy)), blendMode = androidx.compose.ui.graphics.BlendMode.DstIn)
    }

/** Photos and videos of a post as one block, like Telegram's album: rows of 1-3 pictures, tightly packed, rounded outside. */
@Composable
fun PostCollage(cells: List<Triple<Item, Parsed, () -> Unit>>, soft: Boolean = false) {
    val n = cells.size
    val rows: List<Int> = when {
        n <= 2 -> listOf(n); n == 3 -> listOf(1, 2); n == 4 -> listOf(2, 2); n == 5 -> listOf(2, 3); n == 6 -> listOf(3, 3)
        n == 7 -> listOf(2, 2, 3); n == 8 -> listOf(2, 3, 3); n == 9 -> listOf(3, 3, 3); n == 10 -> listOf(2, 2, 3, 3)
        else -> List(n / 3) { 3 } + (if (n % 3 > 0) listOf(n % 3) else emptyList())
    }
    // several pictures: stacked into one square block (rows share its height)
    BoxWithConstraints(Modifier.fillMaxWidth().aspectRatio(1f).let { if (soft) it.softEdges(40.dp) else it.clip(RoundedCornerShape(14.dp)) }) {
        val w = maxWidth
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            var at = 0
            rows.forEach { k ->
                val h = (w - 2.dp * (rows.size - 1)) / rows.size
                Row(Modifier.fillMaxWidth().height(h), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    for (j in 0 until k) {
                        val (it, p, open) = cells[at + j]
                        CollageCell(it, p, Modifier.weight(1f).fillMaxHeight(), open)
                    }
                }
                at += k
            }
        }
    }
}

@Composable
private fun CollageCell(it: Item, p: Parsed, modifier: Modifier, onOpen: () -> Unit) {
    val bmp by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, it.id) {
        val fid = if (p.symbol == "photo") it.mainFileId else it.thumbFileId
        if (fid != null) value = Repo.path(fid)?.let { path -> kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, o)
            var sample = 1
            while (o.outWidth / (sample * 2) >= 900 && o.outHeight / (sample * 2) >= 900) sample *= 2
            BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })?.asImageBitmap()
        } }
    }
    Box(modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh).clickable { onOpen() }) {
        val b = bmp
        if (b != null) Image(b, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else Icon(iconFor(p.symbol), null, Modifier.align(Alignment.Center).size(32.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        if (p.symbol == "video") Box(Modifier.align(Alignment.Center).size(46.dp).clip(androidx.compose.foundation.shape.CircleShape).background(Color.Black.copy(alpha = 0.5f)), contentAlignment = Alignment.Center) {
            Icon(Icons.Filled.PlayArrow, null, Modifier.size(30.dp), tint = Color.White)
        }
    }
}

/** A file of a post as a rounded container: photos show their picture, other files a tile with name and size. */
@Composable
fun PostMediaCard(it: Item, p: Parsed, soft: Boolean = false, onOpen: () -> Unit) {
    val bmp by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, it.id) {
        val fid = if (p.symbol == "photo") it.mainFileId else it.thumbFileId
        if (fid != null) value = Repo.path(fid)?.let { path -> kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { Repo.decodeCapped(path)?.asImageBitmap() } }
    }
    val b = bmp
    Surface(Modifier.fillMaxWidth().let { if (soft) it else it.clip(RoundedCornerShape(12.dp)) }.clickable { onOpen() }, shape = if (soft) WideOpenShape else RoundedCornerShape(12.dp), color = Color.Transparent) {
        if (b != null && p.symbol == "photo") {
            // the picture's own shape; very tall ones get narrower instead of taller than the screen
            BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                val ratio = (b.width.toFloat() / b.height.coerceAtLeast(1)).coerceIn(0.2f, 5f)
                val maxH = androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp.dp * 0.7f
                val h = minOf(maxWidth / ratio, maxH)
                Image(b, null, Modifier.size(h * ratio, h).let { m -> if (soft) m.softEdges(40.dp) else m.clip(RoundedCornerShape(12.dp)) }, contentScale = ContentScale.Crop)
            }
        } else {
            Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                FileTile(it, 56)
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(p.name ?: it.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (p.size > 0) Text(Repo.formatSize(p.size), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

private fun dateTextFull(sec: Long) = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT, I18n.locale).format(Date(sec * 1000))

@Composable
fun PostMedia(p: Parsed, fileId: Int, onOpen: () -> Unit) {
    val bmp by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, fileId) {
        if (p.symbol == "photo") Repo.path(fileId)?.let { value = Repo.decodeCapped(it)?.asImageBitmap() }
        else p.thumb?.let { t -> Repo.path(t)?.let { value = Repo.decodeCapped(it)?.asImageBitmap() } }
    }
    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp).clickable { onOpen() }) {
        val b = bmp
        if (b != null) Image(b, null, Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)), contentScale = ContentScale.FillWidth)
        Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(iconFor(p.symbol), null)
            Spacer(Modifier.width(8.dp))
            Text(listOfNotNull(p.name, p.size.takeIf { it > 0 }?.let { Repo.formatSize(it) }).joinToString(" · "), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}


@Composable
fun QrScreen() {
    val bmp = remember(Repo.qrLink) {
        runCatching {
            val m = com.google.zxing.qrcode.QRCodeWriter().encode(Repo.qrLink, com.google.zxing.BarcodeFormat.QR_CODE, 600, 600,
                mapOf(com.google.zxing.EncodeHintType.MARGIN to 2))
            val b = android.graphics.Bitmap.createBitmap(600, 600, android.graphics.Bitmap.Config.RGB_565)
            for (x in 0 until 600) for (y in 0 until 600) b.setPixel(x, y, if (m[x, y]) android.graphics.Color.BLACK else android.graphics.Color.WHITE)
            b.asImageBitmap()
        }.getOrNull()
    }
    Column(Modifier.fillMaxSize().safeDrawingPadding().padding(24.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(tr("Mit QR-Code anmelden"), style = MaterialTheme.typography.headlineMedium)
        Spacer(Modifier.height(12.dp))
        Text(tr("Öffne Telegram auf einem anderen Gerät, in dem du angemeldet bist: Einstellungen → Geräte → Gerät verbinden, und scanne diesen Code."))
        Spacer(Modifier.height(16.dp))
        bmp?.let { Image(it, null, Modifier.size(260.dp)) }
        Repo.authError?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 8.dp)) }
        Spacer(Modifier.height(12.dp))
        TextButton({ Repo.backToPhone() }) { Text(tr("Zurück zur Telefonnummer")) }
    }
}

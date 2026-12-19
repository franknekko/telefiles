package app.telefiles

import android.graphics.Color as AColor
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import androidx.compose.foundation.background
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.launch

/** One file of a merged post. Files are re-sent by their remote id, so nothing is uploaded again. */
class MediaPart(
    val kind: Kind, val remoteId: String, val name: String, val thumbFileId: Int?,
    val width: Int = 0, val height: Int = 0, val duration: Int = 0,
) {
    enum class Kind { Photo, Video, Audio, Document }
    val id = java.util.UUID.randomUUID().toString()
    /** The file on this phone (TDLib id): a photo / video / audio sent as a document in a mixed post has to be loaded and sent again. */
    var fileId = 0

    companion object {
        fun from(m: J): MediaPart? = fromRaw(m)?.also { p ->
            val c = m.d("content")
            p.fileId = when (c?.type) {
                "messagePhoto" -> c.d("photo")?.a("sizes")?.lastOrNull()?.d("photo")?.i("id")
                "messageVideo" -> c.d("video")?.d("video")?.i("id")
                "messageAudio" -> c.d("audio")?.d("audio")?.i("id")
                "messageDocument" -> c.d("document")?.d("document")?.i("id")
                "messageAnimation" -> c.d("animation")?.d("animation")?.i("id")
                "messageVoiceNote" -> c.d("voice_note")?.d("voice")?.i("id")
                else -> null
            }?.toInt() ?: 0
        }
        private fun fromRaw(m: J): MediaPart? {
            val c = m.d("content") ?: return null
            fun remote(f: J?) = f?.d("remote")?.s("id") ?: ""
            fun fid(f: J?) = f?.i("id")?.toInt()
            return when (c.type) {
                "messagePhoto" -> {
                    val sizes = c.d("photo")?.a("sizes") ?: return null
                    val big = sizes.lastOrNull() ?: return null
                    if (remote(big.d("photo")).isEmpty()) return null
                    val thumb = sizes.minByOrNull { Math.abs(it.i("width") - 320) }
                    MediaPart(Kind.Photo, remote(big.d("photo")), tr("Foto"), fid(thumb?.d("photo")), big.i("width").toInt(), big.i("height").toInt())
                }
                "messageVideo" -> {
                    val v = c.d("video"); if (remote(v?.d("video")).isEmpty()) return null
                    MediaPart(Kind.Video, remote(v?.d("video")), v?.s("file_name") ?: "Video", fid(v?.d("thumbnail")?.d("file")),
                        v?.i("width")?.toInt() ?: 0, v?.i("height")?.toInt() ?: 0, v?.i("duration")?.toInt() ?: 0)
                }
                "messageAudio" -> {
                    val a = c.d("audio"); if (remote(a?.d("audio")).isEmpty()) return null
                    MediaPart(Kind.Audio, remote(a?.d("audio")), a?.s("file_name") ?: a?.s("title") ?: "Audio", fid(a?.d("album_cover_thumbnail")?.d("file")), duration = a?.i("duration")?.toInt() ?: 0)
                }
                "messageDocument" -> {
                    val d = c.d("document"); if (remote(d?.d("document")).isEmpty()) return null
                    MediaPart(Kind.Document, remote(d?.d("document")), d?.s("file_name") ?: tr("Datei"), fid(d?.d("thumbnail")?.d("file")))
                }
                "messageAnimation", "messageVoiceNote" -> {
                    val f = if (c.type == "messageAnimation") c.d("animation")?.d("animation") else c.d("voice_note")?.d("voice")
                    if (remote(f).isEmpty()) null
                    else MediaPart(Kind.Document, remote(f), if (c.type == "messageAnimation") "Animation" else "Sprachnachricht", null)
                }
                else -> null
            }
        }
    }
}

class ComposerModel(
    val chatId: Long, val title: String, initialParts: List<MediaPart>, val initialText: J?,
    val deleteIds: List<Long>, val limit: Int, name: String = "",
) {
    var name by mutableStateOf(name)
    val parts: SnapshotStateList<MediaPart> = mutableStateListOf<MediaPart>().apply { addAll(initialParts) }
    var deleteOriginals by mutableStateOf(true)
    var busy by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    var charCount by mutableIntStateOf(0)
    val controller = RichController()
    val effectiveLimit get() = if (parts.isEmpty()) 4096 else limit
    val overLimit get() = charCount + (if (name.isBlank()) 0 else name.length + 2) > effectiveLimit
    val tooManyFiles get() = parts.size > 10
    val mixedNote: String? get() {
        if (parts.size < 2) return null
        val photoVideo = parts.all { it.kind == MediaPart.Kind.Photo || it.kind == MediaPart.Kind.Video }
        val audio = parts.all { it.kind == MediaPart.Kind.Audio }
        return if (photoVideo || audio) null else tr("Gemischte Dateiarten: alle Dateien werden als Dokumente gesendet.")
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ComposerScreen(model: ComposerModel) {
    val scope = rememberCoroutineScope()
    val c = model.controller
    var showLink by remember { mutableStateOf(false) }
    var linkText by remember { mutableStateOf("") }
    var aiBusy by remember { mutableStateOf(false) }
    var aiMenu by remember { mutableStateOf(false) }
    val canSave = !(model.busy || model.overLimit || model.tooManyFiles)

    fun runAI(action: String, language: String = "", style: String = "") {
        val src = c.aiSource()
        if (src == null) { model.error = tr("Kein Text für die KI vorhanden."); return }
        aiBusy = true; model.error = null
        scope.launch {
            val (res, err) = Repo.aiText(action, src.first, language, style)
            aiBusy = false
            if (res != null) c.replace(src.second, res) else model.error = tr("KI nicht möglich: {0}", err ?: "")
        }
    }
    fun save() {
        model.busy = true; model.error = null
        scope.launch {
            val ok = Repo.publish(model)
            model.busy = false
            if (ok) Repo.composing = null
        }
    }

    androidx.activity.compose.BackHandler { Repo.composing = null }
    run {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().imePadding()) {
                Row(Modifier.padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton({ Repo.composing = null }) { Icon(Icons.Filled.Close, tr("Schließen")) }
                    androidx.compose.foundation.text.BasicTextField(
                        model.name, { model.name = it }, singleLine = true, modifier = Modifier.weight(1f),
                        textStyle = MaterialTheme.typography.titleLarge.copy(color = MaterialTheme.colorScheme.onSurface),
                        cursorBrush = androidx.compose.ui.graphics.SolidColor(MaterialTheme.colorScheme.primary),
                        decorationBox = { inner -> Box { if (model.name.isEmpty()) Text(model.title, style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onSurfaceVariant); inner() } })
                    if (model.busy) CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                    IconButton(::save, Modifier.onGloballyPositioned { if (model.chatId == Repo.DEMO_CHAT) tutSendRect = it.boundsInRoot() }, enabled = canSave) { Icon(Icons.Filled.Send, tr("Speichern"), tint = if (canSave) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant) }
                }
                // Formatting toolbar
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    FmtButton(Icons.Filled.FormatBold, tr("Fett")) { c.bold() }
                    FmtButton(Icons.Filled.FormatItalic, tr("Kursiv")) { c.italic() }
                    FmtButton(Icons.Filled.FormatUnderlined, tr("Unterstrichen")) { c.underline() }
                    FmtButton(Icons.Filled.StrikethroughS, tr("Durchgestrichen")) { c.strike() }
                    FmtButton(Icons.Filled.Code, tr("Code")) { c.code() }
                    FmtButton(Icons.Filled.VisibilityOff, "Spoiler") { c.spoiler() }
                    FmtButton(Icons.Filled.FormatQuote, tr("Zitat")) { c.quote() }
                    FmtButton(Icons.Filled.Link, tr("Link")) { if (c.hasSelection()) showLink = true else model.error = tr("Markiere zuerst den Text, der zum Link werden soll.") }
                    Box {
                        if (aiBusy) Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp) }
                        else FmtButton(Icons.Filled.AutoAwesome, "KI") { aiMenu = true }
                        GlassDropdownMenu(aiMenu, { aiMenu = false }) {
                            DropdownMenuItem(text = { Text(tr("Korrigieren")) }, onClick = { aiMenu = false; runAI("fix") })
                            DropdownMenuItem(text = { Text(tr("Emojis hinzufügen")) }, onClick = { aiMenu = false; runAI("emojis") })
                            listOf("de" to tr("Deutsch"), "en" to tr("Englisch"), "uk" to tr("Ukrainisch"), "ru" to tr("Russisch")).forEach { (code, label) ->
                                DropdownMenuItem(text = { Text(tr("Übersetzen: {0}", label)) }, onClick = { aiMenu = false; runAI("translate", code) })
                            }
                            Repo.aiStyles.forEach { (n, t) -> DropdownMenuItem(text = { Text(tr("Stil: {0}", t)) }, onClick = { aiMenu = false; runAI("compose", style = n) }) }
                        }
                    }
                }
                HorizontalDivider(Modifier.padding(top = 4.dp))
                // Editor
                val dk = androidx.compose.foundation.isSystemInDarkTheme()
                val paper = if (dk) Color(0xFF2B2824) else Color(0xFFFAF7F0)
                val ink = if (dk) 0xFFE9E3D6.toInt() else 0xFF26231E.toInt()
                val fg = ink
                Surface(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp), shape = androidx.compose.foundation.shape.RoundedCornerShape(14.dp), color = paper, shadowElevation = 6.dp) {
                Box(Modifier.fillMaxSize().drawBehind {
                    // soft shadow near the spine, like a book page
                    drawRect(androidx.compose.ui.graphics.Brush.horizontalGradient(listOf(Color.Black.copy(alpha = if (dk) 0.25f else 0.09f), Color.Transparent), 0f, 22.dp.toPx()), size = androidx.compose.ui.geometry.Size(22.dp.toPx(), size.height))
                }) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        PaperEditText(ctx).apply {
                            background = null
                            setPadding(64, 40, 48, 40)
                            paint.shader = PrintInk.shader(ink)
                            gravity = android.view.Gravity.TOP or android.view.Gravity.START
                            textSize = 17f
                            setTextColor(fg)
                            setHintTextColor(AColor.GRAY)
                            hint = tr("Text…")
                            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                            setText(RichText.toSpannable(model.initialText))
                            c.edit = this
                            model.charCount = text.length
                            addTextChangedListener(object : android.text.TextWatcher {
                                override fun beforeTextChanged(s: CharSequence?, st: Int, c1: Int, a: Int) {}
                                override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c2: Int) {}
                                override fun afterTextChanged(s: android.text.Editable?) { model.charCount = s?.length ?: 0; s?.let { ParaGap.apply(it, resources.displayMetrics.density * 5f) } }
                            })
                            text?.let { ParaGap.apply(it, resources.displayMetrics.density * 5f) }
                        }
                    },
                    onRelease = { c.edit = null })
                }
                }
                HorizontalDivider()
                Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                    if (model.parts.isNotEmpty()) {
                        Text(tr("Dateien · Reihenfolge mit den Pfeilen ändern"), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Column(Modifier.heightIn(max = 180.dp).verticalScroll(rememberScrollState())) {
                            model.parts.forEachIndexed { i, p ->
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    val tb by androidx.compose.runtime.produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, p.thumbFileId) {
                                        p.thumbFileId?.let { f -> Repo.thumbPath(f)?.let { pa -> value = Repo.decodeCapped(pa)?.asImageBitmap() } }
                                    }
                                    Box(Modifier.padding(end = 10.dp).size(44.dp).clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh), contentAlignment = Alignment.Center) {
                                        val t = tb
                                        if (t != null) Image(t, null, Modifier.fillMaxSize(), contentScale = androidx.compose.ui.layout.ContentScale.Crop)
                                        else Icon(when (p.kind) { MediaPart.Kind.Photo -> Icons.Filled.Image; MediaPart.Kind.Video -> Icons.Filled.Movie; MediaPart.Kind.Audio -> Icons.Filled.AudioFile; else -> Icons.Filled.Description }, null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    Text(p.name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    IconButton({ if (i > 0) { val x = model.parts.removeAt(i); model.parts.add(i - 1, x) } }, enabled = i > 0) { Icon(Icons.Filled.KeyboardArrowUp, tr("Nach oben")) }
                                    IconButton({ if (i < model.parts.size - 1) { val x = model.parts.removeAt(i); model.parts.add(i + 1, x) } }, enabled = i < model.parts.size - 1) { Icon(Icons.Filled.KeyboardArrowDown, tr("Nach unten")) }
                                    IconButton({ model.parts.removeAt(i) }) { Icon(Icons.Filled.Close, tr("Entfernen")) }
                                }
                            }
                        }
                        model.mixedNote?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                        if (model.tooManyFiles) Text(tr("Telegram erlaubt höchstens 10 Dateien pro Post."), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    }
                    model.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (model.deleteIds.isNotEmpty()) {
                            Checkbox(model.deleteOriginals, { model.deleteOriginals = it }, Modifier.size(32.dp).scale(0.7f))
                            Text(tr("Originale danach löschen"), Modifier.clickable { model.deleteOriginals = !model.deleteOriginals }, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f))
                        }
                        Spacer(Modifier.weight(1f))
                        Text("${model.charCount} / ${model.effectiveLimit}", style = MaterialTheme.typography.labelMedium,
                            color = if (model.overLimit) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
    if (showLink) {
        GlassAlertDialog(onDismissRequest = { showLink = false }, title = { Text(tr("Link einfügen")) },
            text = { OutlinedTextField(linkText, { linkText = it }, label = { Text("https://…") }, singleLine = true) },
            dismissButton = { TextButton({ c.link(null); showLink = false; linkText = "" }) { Text(tr("Link entfernen")) } },
            confirmButton = { TextButton({
                var u = linkText.trim(); if (u.isNotEmpty() && !u.contains("://") && !u.startsWith("tg:")) u = "https://$u"
                c.link(u); showLink = false; linkText = ""
            }) { Text(tr("Einfügen")) } })
    }
}

@Composable
private fun FmtButton(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, onClick: () -> Unit) {
    IconButton(onClick, Modifier.size(40.dp)) { Icon(icon, label) }
}


/** Printed-ink look for the text: a tiny tile with slightly uneven ink density and a few weak specks. Barely visible at first glance. */
object PrintInk {
    fun shader(ink: Int, baseAlpha: Float = 1f): android.graphics.Shader {
        val n = 128
        val rnd = java.util.Random(5)
        val coarse = Array(9) { FloatArray(9) { 0.88f + rnd.nextFloat() * 0.12f } } // slow variation: lighter / darker areas
        val px = IntArray(n * n)
        for (y in 0 until n) for (x in 0 until n) {
            val fx = x / 16f; val fy = y / 16f
            val x0 = fx.toInt(); val y0 = fy.toInt(); val tx = fx - x0; val ty = fy - y0
            val a = coarse[y0][x0] * (1 - tx) + coarse[y0][x0 + 1] * tx
            val b = coarse[y0 + 1][x0] * (1 - tx) + coarse[y0 + 1][x0 + 1] * tx
            var alpha = (a * (1 - ty) + b * ty) * (0.93f + rnd.nextFloat() * 0.07f)
            if (rnd.nextFloat() < 0.025f) alpha *= 0.55f // weak specks where toner is missing
            px[y * n + x] = (ink and 0xFFFFFF) or ((alpha * baseAlpha * 255).toInt().coerceIn(0, 255) shl 24)
        }
        val bmp = android.graphics.Bitmap.createBitmap(px, n, n, android.graphics.Bitmap.Config.ARGB_8888)
        return android.graphics.BitmapShader(bmp, android.graphics.Shader.TileMode.REPEAT, android.graphics.Shader.TileMode.REPEAT)
    }
}


/** EditText that paints paper grain onto its own (scrolling) content area, so the paper texture scrolls together with the text. */
/** A little extra space above a line that starts after a line break (an empty line in between stays bigger than that). */
class ParaGap(private val extra: Int) : android.text.style.LineHeightSpan {
    override fun chooseHeight(text: CharSequence, start: Int, end: Int, spanstartv: Int, lineHeight: Int, fm: android.graphics.Paint.FontMetricsInt) {
        val sp = text as? android.text.Spanned ?: return
        if (start == sp.getSpanStart(this)) { fm.ascent -= extra; fm.top -= extra }
    }
    companion object {
        fun apply(s: android.text.Editable, extra: Float) {
            s.getSpans(0, s.length, ParaGap::class.java).forEach { s.removeSpan(it) }
            var i = 0
            while (i < s.length) {
                if (s[i] == '\n' && i + 1 < s.length) {
                    val e = s.indexOf('\n', i + 1).let { if (it < 0) s.length else it }
                    if (e > i + 1) s.setSpan(ParaGap(extra.toInt()), i + 1, e, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                i++
            }
        }
    }
}

class PaperEditText(ctx: android.content.Context) : EditText(ctx) {
    private val grainPaint = android.graphics.Paint().apply { shader = grainShader(2); alpha = 255 }
    override fun onDraw(canvas: android.graphics.Canvas) {
        canvas.drawRect(scrollX.toFloat(), scrollY.toFloat(), (scrollX + width).toFloat(), (scrollY + height).toFloat(), grainPaint)
        super.onDraw(canvas)
    }
}


/** Text brush with the e-ink / printed density variation, in the given colour (cached per colour). */
@androidx.compose.runtime.Composable
fun inkBrushOf(color: androidx.compose.ui.graphics.Color): androidx.compose.ui.graphics.Brush =
    androidx.compose.runtime.remember(color) { androidx.compose.ui.graphics.ShaderBrush(PrintInk.shader(color.copy(alpha = 1f).toArgb(), color.alpha)) }


/** Position of the "send" button in the editor while the tutorial runs it (so the tutorial can point at it). */
var tutSendRect by androidx.compose.runtime.mutableStateOf<androidx.compose.ui.geometry.Rect?>(null)

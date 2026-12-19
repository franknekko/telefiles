package app.telefiles

import androidx.compose.ui.layout.layout
import androidx.compose.ui.draw.blur
import androidx.compose.ui.graphics.graphicsLayer
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The newest reactions of messages, as Telegram reports them (so they change on screen at once). */
object ChatReactions { val map = androidx.compose.runtime.mutableStateMapOf<Long, List<J>>() }

/** The reactions under a message (👍 3 …); tap one to give or take back yours. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ReactionsRow(chatId: Long, m: J) {
    fun read(x: J): List<J> = x.d("interaction_info")?.d("reactions")?.a("reactions")?.takeIf { it.isNotEmpty() } ?: x.d("reactions")?.a("reactions") ?: emptyList()
    var list by remember(m.i("id")) { mutableStateOf(read(m)) }
    val scope = rememberCoroutineScope()
    val shown = ChatReactions.map[m.i("id")] ?: list
    if (shown.isEmpty()) return
    val cs = MaterialTheme.colorScheme
    FlowRow(Modifier.padding(top = 4.dp, bottom = 14.dp), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        shown.forEach { r ->
            val emoji = r.d("type")?.s("emoji") ?: "⭐"
            val chosen = r.b("is_chosen")
            Row(Modifier.clip(RoundedCornerShape(50)).background(cs.primary.copy(alpha = if (chosen) 0.30f else 0.12f)).clickable {
                scope.launch {
                    val type = req("@type" to "reactionTypeEmoji", "emoji" to emoji)
                    TdClient.call(if (chosen) req("@type" to "removeMessageReaction", "chat_id" to chatId, "message_id" to m.i("id"), "reaction_type" to type)
                                  else req("@type" to "addMessageReaction", "chat_id" to chatId, "message_id" to m.i("id"), "reaction_type" to type, "is_big" to false, "update_recent_reactions" to true))
                    val nm = TdClient.call(req("@type" to "getMessage", "chat_id" to chatId, "message_id" to m.i("id")))
                    if (nm.type != "error") list = read(nm)
                }
            }.padding(horizontal = 8.dp, vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(emoji, fontSize = 14.sp); Text(" ${r.i("total_count")}", style = MaterialTheme.typography.labelMedium, color = cs.onSurface)
            }
        }
    }
}

/** A sticker: a picture, or moving (.tgs animations through Lottie, video stickers looping without sound). */
@Composable
fun StickerView(c: J) {
    val st = c.d("sticker")
    val fid = st?.d("sticker")?.i("id")?.toInt()
    val thumb = st?.d("thumbnail")?.d("file")?.i("id")?.toInt()
    val fmt = st?.d("format")?.type
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val path by produceState<String?>(null, fid) { value = fid?.let { Repo.path(it) } }
    val bmp by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, fid, path) {
        value = if (fmt == "stickerFormatWebp") path?.let { p -> withContext(Dispatchers.IO) { Repo.decodeCapped(p)?.asImageBitmap() } }
        else thumb?.let { Repo.thumbBitmap(it)?.asImageBitmap() }
    }
    val json by produceState<String?>(null, path) {
        value = if (fmt == "stickerFormatTgs") path?.let { p -> withContext(Dispatchers.IO) { runCatching { java.util.zip.GZIPInputStream(java.io.File(p).inputStream()).bufferedReader().readText() }.getOrNull() } } else null
    }
    Box(Modifier.size(150.dp), contentAlignment = Alignment.Center) {
        val j = json
        if (j != null) {
            val comp by com.airbnb.lottie.compose.rememberLottieComposition(com.airbnb.lottie.compose.LottieCompositionSpec.JsonString(j))
            com.airbnb.lottie.compose.LottieAnimation(comp, Modifier.fillMaxSize(), iterations = com.airbnb.lottie.compose.LottieConstants.IterateForever)
        } else if (fmt == "stickerFormatWebm" && path != null) {
            val player = remember(path) { androidx.media3.exoplayer.ExoPlayer.Builder(ctx).build().apply {
                setMediaItem(androidx.media3.common.MediaItem.fromUri(android.net.Uri.fromFile(java.io.File(path!!)))); repeatMode = androidx.media3.common.Player.REPEAT_MODE_ALL; volume = 0f; prepare(); playWhenReady = true } }
            DisposableEffect(player) { onDispose { player.release() } }
            androidx.compose.ui.viewinterop.AndroidView(modifier = Modifier.fillMaxSize(), factory = { cc ->
                androidx.media3.ui.PlayerView(cc).apply { this.player = player; useController = false; setShutterBackgroundColor(android.graphics.Color.TRANSPARENT); resizeMode = androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT } })
        } else bmp?.let { Image(it, null, Modifier.fillMaxSize()) } ?: Text(st?.s("emoji") ?: "", fontSize = 48.sp)
    }
}

/** Your stickers and saved GIFs: tap one to send it. */
@Composable
fun StickerGifPicker(chatId: Long, replyTo: Any?, close: () -> Unit) {
    var tab by remember { mutableStateOf(0) }
    val scope = rememberCoroutineScope()
    val items by produceState<List<J>?>(null, tab) {
        value = null
        val r = if (tab == 0) TdClient.call(req("@type" to "getStickers", "sticker_type" to req("@type" to "stickerTypeRegular"), "query" to "", "limit" to 120, "chat_id" to chatId))
                else TdClient.call(req("@type" to "getSavedAnimations"))
        value = if (tab == 0) r.a("stickers") else r.a("animations")
    }
    GlassAlertDialog(onDismissRequest = close, confirmButton = {}, dismissButton = { TextButton(close) { Text(tr("Schließen")) } }, title = {
        GlassSegmented(listOf("Sticker", "GIFs"), tab, Modifier.fillMaxWidth()) { tab = it }
    }, text = {
        val l = items
        if (l == null) Box(Modifier.fillMaxWidth().height(120.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        else if (l.isEmpty()) Text(if (tab == 0) tr("Keine Sticker gefunden. Füge in Telegram Sticker-Pakete hinzu.") else tr("Keine gespeicherten GIFs. Speichere in Telegram ein GIF."))
        else LazyVerticalGrid(GridCells.Fixed(4), Modifier.heightIn(max = 380.dp), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            items(l.size) { i ->
                val x = l[i]
                val thumbId = (if (tab == 0) x.d("thumbnail") else x.d("thumbnail"))?.d("file")?.i("id")?.toInt()
                val bmp by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, thumbId) { value = thumbId?.let { Repo.thumbBitmap(it)?.asImageBitmap() } }
                Box(Modifier.aspectRatio(1f).clip(RoundedCornerShape(10.dp)).clickable {
                    close()
                    scope.launch {
                        val content = if (tab == 0) req("@type" to "inputMessageSticker", "sticker" to req("@type" to "inputFileId", "id" to x.d("sticker")!!.i("id")),
                                "width" to x.i("width"), "height" to x.i("height"), "emoji" to (x.s("emoji") ?: ""))
                            else req("@type" to "inputMessageAnimation", "animation" to req("@type" to "inputFileId", "id" to x.d("animation")!!.i("id")),
                                "duration" to x.i("duration"), "width" to x.i("width"), "height" to x.i("height"))
                        val q = req("@type" to "sendMessage", "chat_id" to chatId, "input_message_content" to content)
                        if (replyTo != null) q.put("reply_to", replyTo)
                        TdClient.call(q)
                    }
                }, contentAlignment = Alignment.Center) {
                    bmp?.let { Image(it, null, Modifier.fillMaxSize()) } ?: Text(x.s("emoji") ?: "GIF", fontSize = 24.sp)
                }
            }
        }
    })
}

/** Link a file you already have in Telefiles into this chat (it is copied there, nothing is uploaded again). */
@Composable
fun LinkFileDialog(chatId: Long, close: () -> Unit) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    var folder by remember { mutableStateOf<Folder?>(null) }
    val f = folder
    val files by produceState<List<J>?>(null, f?.id) {
        value = null
        if (f != null) {
            val r = TdClient.call(req("@type" to "getChatHistory", "chat_id" to f.id, "from_message_id" to 0, "offset" to 0, "limit" to 100, "only_local" to false))
            value = r.a("messages").filter { parseContent(it.d("content") ?: J()).file != null }
        }
    }
    GlassAlertDialog(onDismissRequest = close, confirmButton = {}, dismissButton = { TextButton(if (f == null) close else ({ folder = null })) { Text(if (f == null) tr("Abbrechen") else tr("Zurück")) } },
        title = { Text(f?.title ?: tr("Ordner wählen")) }, text = {
        if (f == null) LazyColumn(Modifier.heightIn(max = 420.dp)) {
            items(Repo.folders.filter { !it.isSaved || true }) { fo ->
                Text(fo.title, Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable { folder = fo }.padding(vertical = 12.dp, horizontal = 8.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        } else {
            val l = files
            if (l == null) Box(Modifier.fillMaxWidth().height(100.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            else if (l.isEmpty()) Text(tr("In diesem Ordner liegen keine Dateien."))
            else LazyColumn(Modifier.heightIn(max = 420.dp)) {
                items(l) { msg ->
                    val p = parseContent(msg.d("content") ?: J())
                    Text(p.name ?: p.text.ifBlank { tr("Datei") }, Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable {
                        close()
                        scope.launch {
                            val r = TdClient.call(req("@type" to "forwardMessages", "chat_id" to chatId, "from_chat_id" to f.id, "message_ids" to listOf(msg.i("id")), "send_copy" to true, "remove_caption" to false))
                            android.widget.Toast.makeText(ctx, if (r.type == "error") tr("Nicht möglich") else tr("Datei gesendet"), android.widget.Toast.LENGTH_SHORT).show()
                        }
                    }.padding(vertical = 12.dp, horizontal = 8.dp), maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    })
}

/** The colour that shows most in the picture (not the average, which turns teal + red + white into a muddy pink): the strongest hue among the
 *  coloured pixels, as light as paper (dark theme: as dark). A grey picture gives almost white paper. */
fun paperColor(src: android.graphics.Bitmap, dk: Boolean): Color {
    val sm = android.graphics.Bitmap.createScaledBitmap(src.copy(android.graphics.Bitmap.Config.ARGB_8888, false), 48, 48, true)
    val w = FloatArray(36); val sSum = FloatArray(36); val hSum = FloatArray(36)
    val hsv = FloatArray(3)
    for (y in 0 until 48) for (x in 0 until 48) {
        android.graphics.Color.colorToHSV(sm.getPixel(x, y), hsv)
        if (hsv[2] < 0.15f || hsv[1] < 0.12f) continue
        val wt = hsv[1] * hsv[1] * hsv[2]; val b = ((hsv[0] / 10f).toInt()).coerceIn(0, 35)
        w[b] += wt; sSum[b] += hsv[1] * wt; hSum[b] += hsv[0] * wt
    }
    var best = 0; var bw = 0f
    for (b in 0 until 36) { val v = w[(b + 35) % 36] * 0.5f + w[b] + w[(b + 1) % 36] * 0.5f; if (v > bw) { bw = v; best = b } }
    val out = FloatArray(3)
    if (bw < 1.5f || w[best] <= 0f) { out[0] = 40f; out[1] = 0.04f }
    else { out[0] = hSum[best] / w[best]; out[1] = (sSum[best] / w[best] * 0.5f).coerceIn(0.06f, 0.2f) }
    if (dk) out[1] = (out[1] * 0.9f).coerceAtMost(0.28f)
    out[2] = if (dk) 0.17f else 0.96f
    return Color(android.graphics.Color.HSVToColor(out))
}

/** The picture of a post for its ambient light, and the paper colour in the picture's hue (as light as paper, only the colour from the picture). */
@Composable
fun postGlow(item: Item, enable: Boolean): Pair<androidx.compose.ui.graphics.ImageBitmap?, Color?> {
    val dk = androidx.compose.foundation.isSystemInDarkTheme()
    val pic by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, item.id, enable) {
        if (!enable) { value = null; return@produceState }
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
    val paper = remember(pic, dk) { pic?.let { g -> runCatching { paperColor(g.asAndroidBitmap(), dk) }.getOrNull() } }
    return pic to paper
}


/** Live location: the position of this phone is sent to the chat again and again (while the app is open) until the time is up or you stop it. */
object LiveLocation {
    var active by mutableStateOf<Long?>(null)
    private var listener: android.location.LocationListener? = null
    private var mgr: android.location.LocationManager? = null

    fun stop() {
        listener?.let { l -> runCatching { mgr?.removeUpdates(l) } }
        listener = null; active = null
        runCatching { Repo.app.stopService(android.content.Intent(Repo.app, LiveLocationService::class.java)) }
    }

    @android.annotation.SuppressLint("MissingPermission")
    fun start(ctx: android.content.Context, chatId: Long, msgId: Long, seconds: Int) {
        stop()
        val lm = ctx.getSystemService(android.content.Context.LOCATION_SERVICE) as android.location.LocationManager
        mgr = lm; active = chatId
        runCatching { androidx.core.content.ContextCompat.startForegroundService(ctx, android.content.Intent(ctx, LiveLocationService::class.java)) }
        var last = 0L
        val l = android.location.LocationListener { loc ->
            val now = System.currentTimeMillis()
            if (now - last < 10_000) return@LocationListener
            last = now
            kotlinx.coroutines.GlobalScope.launch {
                TdClient.call(req("@type" to "editMessageLiveLocation", "chat_id" to chatId, "message_id" to msgId,
                    "location" to req("@type" to "location", "latitude" to loc.latitude, "longitude" to loc.longitude, "horizontal_accuracy" to loc.accuracy.toDouble()),
                    "live_period" to 0, "heading" to 0, "proximity_alert_radius" to 0))
            }
        }
        listener = l
        for (p in listOf(android.location.LocationManager.GPS_PROVIDER, android.location.LocationManager.NETWORK_PROVIDER))
            runCatching { lm.requestLocationUpdates(p, 5000L, 5f, l, android.os.Looper.getMainLooper()) }
        kotlinx.coroutines.GlobalScope.launch { kotlinx.coroutines.delay(seconds * 1000L); if (listener === l) kotlinx.coroutines.withContext(Dispatchers.Main) { stop() } }
    }
}


/** Keeps the live location running when the app is in the background (shows a small notice while it runs). */
class LiveLocationService : android.app.Service() {
    override fun onBind(i: android.content.Intent?): android.os.IBinder? = null
    override fun onStartCommand(i: android.content.Intent?, flags: Int, id: Int): Int {
        val nm = getSystemService(android.content.Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        if (android.os.Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(android.app.NotificationChannel("live", tr("Live-Standort"), android.app.NotificationManager.IMPORTANCE_LOW))
        val n = androidx.core.app.NotificationCompat.Builder(this, "live").setContentTitle(tr("Live-Standort wird gesendet")).setSmallIcon(android.R.drawable.ic_menu_mylocation).setOngoing(true).build()
        if (android.os.Build.VERSION.SDK_INT >= 29) startForeground(7117, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION) else startForeground(7117, n)
        return START_NOT_STICKY
    }
}


/** The ambient light of a post: the picture itself, a little wider than the real one, blurred – and its top 5 % stretched upwards (100 dp above
 *  the box, out of the screen) so the glow reaches the top edge without showing the picture twice. Geometry in px, relative to the box's
 *  parent; the box starts 100 dp above the parent. */
@Composable
fun GlowCanvas(img: androidx.compose.ui.graphics.ImageBitmap, left: Float, top: Float, w: Float, h: Float, modifier: Modifier) {
    // No GPU blur (RenderEffect) here: on big layers it draws in tiles and leaves hard blocks and lines. Instead the whole glow is
    // painted small (1/12 of the size), blurred on the CPU with the edges clamped (so it never fades to paper at the screen edge),
    // and drawn back up with smooth filtering.
    val d = androidx.compose.ui.platform.LocalDensity.current.density
    androidx.compose.foundation.Canvas(modifier) {
        val small = runCatching { glowSmall(img.asAndroidBitmap(), left, top, w, h, size.width, size.height, d) }.getOrNull() ?: return@Canvas
        drawImage(small.asImageBitmap(), androidx.compose.ui.unit.IntOffset.Zero, androidx.compose.ui.unit.IntSize(small.width, small.height),
            androidx.compose.ui.unit.IntOffset.Zero, androidx.compose.ui.unit.IntSize(size.width.toInt(), size.height.toInt()),
            alpha = 0.9f, filterQuality = androidx.compose.ui.graphics.FilterQuality.High)
    }
}

/** Halves (2 × 2 average) until at most [max] px wide: a proper small copy, no flicker from skipped pixels. */
private fun shrink(src: android.graphics.Bitmap, max: Int): android.graphics.Bitmap {
    var b = if (src.config == android.graphics.Bitmap.Config.HARDWARE) src.copy(android.graphics.Bitmap.Config.ARGB_8888, false) else src
    while (b.width > max && b.height > 2) b = android.graphics.Bitmap.createScaledBitmap(b, maxOf(1, b.width / 2), maxOf(1, b.height / 2), true)
    return b
}

private fun glowSmall(src: android.graphics.Bitmap, left: Float, top: Float, w: Float, h: Float, cw: Float, ch: Float, d: Float): android.graphics.Bitmap {
    val scale = 12f
    val bw = maxOf(4, (cw / scale).toInt()); val bh = maxOf(4, (ch / scale).toInt())
    val k = bw / cw
    val out = android.graphics.Bitmap.createBitmap(bw, bh, android.graphics.Bitmap.Config.ARGB_8888)
    val c = android.graphics.Canvas(out)
    val p = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG)
    val mid = shrink(src, 128)
    val tiny = shrink(mid, 8)
    // 1) ambient: the whole picture, tiny, spread over everything (also the sides and below)
    c.drawBitmap(tiny, null, android.graphics.RectF(0f, 0f, bw.toFloat(), bh.toFloat()), p)
    // 2) the picture where it is (a little bigger) and its top 5 % stretched up to the top edge
    val gl = 18 * d; val up = 100 * d; val extra = 24 * d
    val x0 = (left - gl) * k; val x1 = (left + w + gl) * k; val y = (top + up) * k
    val strip = maxOf(1, (mid.height * 0.05f).toInt())
    c.drawBitmap(mid, android.graphics.Rect(0, 0, mid.width, strip), android.graphics.RectF(x0, 0f, x1, y + 6 * d * k), p)
    c.drawBitmap(mid, null, android.graphics.RectF(x0, y, x1, y + (h + extra) * k), p)
    // 3) blur (three box passes ≈ gaussian of about 28 dp), edges clamped
    val r = maxOf(1, Math.round(28 * d * k / 2.2f))
    val px = IntArray(bw * bh); out.getPixels(px, 0, bw, 0, 0, bw, bh)
    repeat(3) { boxBlur(px, bw, bh, r, true); boxBlur(px, bw, bh, r, false) }
    out.setPixels(px, 0, bw, 0, 0, bw, bh)
    return out
}

private fun boxBlur(px: IntArray, w: Int, h: Int, r: Int, horizontal: Boolean) {
    val n = if (horizontal) w else h; val lines = if (horizontal) h else w
    val line = IntArray(n); val div = 2 * r + 1
    for (l in 0 until lines) {
        for (i in 0 until n) line[i] = px[if (horizontal) l * w + i else i * w + l]
        var a = 0; var rr = 0; var g = 0; var b = 0
        for (j in -r..r) { val v = line[j.coerceIn(0, n - 1)]; a += v ushr 24; rr += (v shr 16) and 255; g += (v shr 8) and 255; b += v and 255 }
        for (i in 0 until n) {
            px[if (horizontal) l * w + i else i * w + l] = ((a / div) shl 24) or ((rr / div) shl 16) or ((g / div) shl 8) or (b / div)
            val o = line[(i - r).coerceIn(0, n - 1)]; val ni = line[(i + r + 1).coerceIn(0, n - 1)]
            a += (ni ushr 24) - (o ushr 24); rr += ((ni shr 16) and 255) - ((o shr 16) and 255); g += ((ni shr 8) and 255) - ((o shr 8) and 255); b += (ni and 255) - (o and 255)
        }
    }
}

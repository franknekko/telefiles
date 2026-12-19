package app.telefiles

import kotlinx.coroutines.launch

import android.net.Uri
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.unit.sp
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.Forward30
import androidx.compose.material.icons.filled.Replay
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.Forward10
import androidx.compose.material.icons.filled.Replay10
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.clickable
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.io.IOException

/** Reads a Telegram file through TDLib while it is still being downloaded: "td://file/<id>?size=<bytes>". */
@OptIn(UnstableApi::class)
class TdDataSource : BaseDataSource(true) {
    private var uri: Uri? = null
    private var fileId = 0
    private var position = 0L
    private var remaining = 0L
    private var opened = false

    override fun open(dataSpec: DataSpec): Long {
        dataSpec.uri.lastPathSegment?.toIntOrNull()?.let { if (Offline.byFid[it] == null) Repo.ensureStream(it) }
        uri = dataSpec.uri
        fileId = dataSpec.uri.lastPathSegment?.toIntOrNull() ?: throw IOException(tr("Ungültige Datei"))
        val size = dataSpec.uri.getQueryParameter("size")?.toLongOrNull() ?: throw IOException(tr("Dateigröße fehlt"))
        transferInitializing(dataSpec)
        position = dataSpec.position
        remaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) dataSpec.length else size - position
        opened = true
        transferStarted(dataSpec)
        return remaining
    }

    // the file is read directly on the player's own thread; TDLib is only asked when bytes are missing (see Repo.streamReady)
    private var raf: java.io.RandomAccessFile? = null
    private var rafPath: String? = null

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining <= 0L) return C.RESULT_END_OF_INPUT
        // kept offline: read straight from the phone
        val (path, ready) = Offline.byFid[fileId]?.takeIf { java.io.File(it).isFile }?.let { it to Long.MAX_VALUE } ?: Repo.streamReady(fileId, position) ?: throw IOException(tr("Telegram-Datei nicht lesbar"))
        if (path != rafPath) { raf?.close(); raf = java.io.RandomAccessFile(path, "r"); rafPath = path }
        val want = minOf(length.toLong(), remaining, ready).toInt()
        val f = raf!!
        f.seek(position)
        val n = f.read(buffer, offset, want)
        if (n <= 0) throw IOException(tr("Telegram-Datei nicht lesbar"))
        position += n; remaining -= n
        bytesTransferred(n)
        return n
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        uri = null
        runCatching { raf?.close() }; raf = null; rafPath = null
        if (opened) { opened = false; transferEnded() }
    }
}

@OptIn(UnstableApi::class)
@Composable
fun StreamPlayer(s: StreamRef, modifier: Modifier = Modifier, autoplay: Boolean = true, active: Boolean = true, tgHint: Boolean = false, onFrame: ((android.graphics.Bitmap) -> Unit)? = null) {
    val ctx = LocalContext.current
    val player = remember(s.fileId) {
        if (s.web == null) Repo.prefetchStream(s.fileId)
        ExoPlayer.Builder(ctx).build().apply {
            if (s.web == null) {
                val item = MediaItem.Builder().setUri("td://file/${s.fileId}?size=${s.size}").setMimeType(s.mime).build()
                setMediaSource(ProgressiveMediaSource.Factory(DataSource.Factory { TdDataSource() }).createMediaSource(item))
                prepare()
            }
            playWhenReady = autoplay && active
        }
    }
    // a page that is only prepared (the next one in a pager) loads its start but stays on pause until it is the one you look at
    LaunchedEffect(player, active) { if (!active) player.pause() else if (autoplay && !player.isPlaying) player.play() }
    DisposableEffect(player) { onDispose { player.release(); if (s.web == null) Repo.stopStream(s.fileId) } }
    // a YouTube video: its file's address comes from yt-dlp first (no YouTube player, so no ads); then it plays like any other
    var webFailed by remember(player) { mutableStateOf(false) }
    val yt = s.ytId
    if (s.web != null) {
        LaunchedEffect(player) {
            val u = WebImport.streamUrl(s.web)
            if (u == null) { webFailed = true; return@LaunchedEffect }
            val b = MediaItem.Builder().setUri(u)
            if (u.contains(".m3u8") || u.contains("/manifest/hls")) b.setMimeType(androidx.media3.common.MimeTypes.APPLICATION_M3U8)
            runCatching { player.setMediaItem(b.build()); player.prepare() }.onFailure { webFailed = true; return@LaunchedEffect }
            if (yt != null) { val at = YouTube.posFor(yt); if (at > 5_000) player.seekTo((at - 3_000).coerceAtLeast(0)) }
        }
        DisposableEffect(player) {
            val l = object : androidx.media3.common.Player.Listener { override fun onPlayerError(error: androidx.media3.common.PlaybackException) { webFailed = true } }
            player.addListener(l); onDispose { player.removeListener(l) }
        }
        if (yt != null) {
            LaunchedEffect(player) { while (true) { kotlinx.coroutines.delay(10_000); if (player.isPlaying) YouTube.savePos(yt, player.currentPosition) } }
            DisposableEffect(player) {
                val l = object : androidx.media3.common.Player.Listener { override fun onIsPlayingChanged(isPlaying: Boolean) { if (!isPlaying && player.currentPosition > 0) YouTube.savePos(yt, player.currentPosition) } }
                player.addListener(l)
                onDispose { player.removeListener(l); if (player.currentPosition > 0) YouTube.savePos(yt, player.currentPosition) }
            }
        }
    }
    // the shape of the video at the top: decides whether full screen turns sideways
    if (s.isVideo) DisposableEffect(player) {
        val l = object : androidx.media3.common.Player.Listener { override fun onVideoSizeChanged(v: androidx.media3.common.VideoSize) {
            if (v.width <= 0 || v.height <= 0 || Repo.videoNow?.fileId != s.fileId) return
            val turned = v.unappliedRotationDegrees % 180 != 0
            Repo.videoWide = if (turned) v.height > v.width else v.width > v.height
        } }
        player.addListener(l); onDispose { player.removeListener(l) }
    }
    // videos (longer than half a minute) go on where you stopped. The place is yours alone: it is kept on this phone and in your own
    // settings channel, never in the (maybe shared) folder – someone you share the folder with has their own place.
    if (s.isVideo && s.web == null) {
        LaunchedEffect(player) { val at = Waves.posFor(s.fileId); if (at > 5_000 && player.currentPosition < 3_000) player.seekTo(at) }
        LaunchedEffect(player) { while (true) { kotlinx.coroutines.delay(10_000); if (player.isPlaying && player.duration > 30_000) Waves.savePos(s.fileId, player.currentPosition, length = player.duration) } }
        DisposableEffect(player) {
            val l = object : androidx.media3.common.Player.Listener { override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (!isPlaying && player.duration > 30_000) { val p = player.currentPosition; val d = player.duration; kotlinx.coroutines.GlobalScope.launch { Waves.savePos(s.fileId, p, length = d) } } } }
            player.addListener(l)
            // declared after the release above, so this runs first: the place is read while the player still exists
            onDispose { player.removeListener(l); if (player.duration > 30_000) { val p = player.currentPosition; val d = player.duration; kotlinx.coroutines.GlobalScope.launch { Waves.savePos(s.fileId, p, length = d) } } }
        }
    }
    // one sound at a time: starting this one pauses the others; another one starting pauses this one
    DisposableEffect(player) {
        val l = object : androidx.media3.common.Player.Listener { override fun onIsPlayingChanged(isPlaying: Boolean) { if (isPlaying) Repo.claimSound(s.fileId) } }
        player.addListener(l); onDispose { player.removeListener(l) }
    }
    val claim = Repo.soundClaim
    LaunchedEffect(claim) { if (claim.first > 0 && claim.second != s.fileId && player.isPlaying) player.pause() }
    var loading by remember(player) { mutableStateOf(true) }
    DisposableEffect(player) {
        val l = object : androidx.media3.common.Player.Listener {
            override fun onPlaybackStateChanged(state: Int) { loading = state != androidx.media3.common.Player.STATE_READY && state != androidx.media3.common.Player.STATE_ENDED }
        }
        player.addListener(l)
        onDispose { player.removeListener(l) }
    }
    // like YouTube: double tap on the right/left half jumps 10 s, holding plays at 2× until you let go
    var skip by remember(player) { mutableStateOf<Pair<Boolean, Int>?>(null) }      // (forward?, seconds so far)
    var skipTick by remember(player) { androidx.compose.runtime.mutableIntStateOf(0) }
    var fast by remember(player) { mutableStateOf(false) }
    LaunchedEffect(skipTick) { if (skipTick > 0) { kotlinx.coroutines.delay(800); skip = null } }
    // the ambient light of the post follows the picture: a small copy of the current frame, a few times a second
    val hostView = remember(player) { arrayOfNulls<PlayerView>(1) }
    if (onFrame != null) LaunchedEffect(player) {
        while (true) {
            kotlinx.coroutines.delay(40)
            val tv = hostView[0]?.videoSurfaceView as? android.view.TextureView ?: continue
            if (!player.isPlaying || tv.width < 8 || tv.height < 8) continue
            val w = 96; val h = (96f * tv.height / tv.width).toInt().coerceIn(16, 256)
            runCatching { tv.getBitmap(android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)) }.getOrNull()?.let(onFrame)
        }
    }
    Box(modifier) {
        androidx.compose.runtime.key(onFrame != null) { AndroidView(modifier = Modifier.fillMaxSize(), factory = { c ->
            (if (onFrame != null) (android.view.LayoutInflater.from(c).inflate(R.layout.player_texture, null) as PlayerView) else PlayerView(c)).apply {
                this.player = player
                hostView[0] = this
                useController = true
                setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
                if (!s.isVideo) { controllerShowTimeoutMs = 0; controllerHideOnTouch = false }
                if (s.isVideo) {
                    val view = this
                    val gd = android.view.GestureDetector(c, object : android.view.GestureDetector.SimpleOnGestureListener() {
                        override fun onDown(e: android.view.MotionEvent) = true
                        override fun onDoubleTap(e: android.view.MotionEvent): Boolean {
                            val fwd = e.x > view.width / 2f
                            val dur = player.duration.takeIf { it > 0 } ?: Long.MAX_VALUE
                            player.seekTo((player.currentPosition + if (fwd) 10_000 else -10_000).coerceIn(0L, dur))
                            val before = skip
                            skip = fwd to (if (before != null && before.first == fwd) before.second + 10 else 10)
                            skipTick++
                            view.hideController()
                            return true
                        }
                        override fun onLongPress(e: android.view.MotionEvent) {
                            fast = true; player.setPlaybackSpeed(2f); if (!player.isPlaying) player.play()
                            view.hideController()
                        }
                    })
                    setOnTouchListener { _, ev ->
                        gd.onTouchEvent(ev)
                        if ((ev.actionMasked == android.view.MotionEvent.ACTION_UP || ev.actionMasked == android.view.MotionEvent.ACTION_CANCEL) && fast) {
                            fast = false; player.setPlaybackSpeed(1f)
                            view.postDelayed({ view.hideController() }, 50)
                        }
                        false
                    }
                }
            }
        }, update = { v -> v.useController = !loading }) }
        if (webFailed) Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
            Text(tr("Das Video ließ sich nicht laden."), color = Color.White)
        } else if (loading && s.web != null) Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
            androidx.compose.material3.CircularProgressIndicator(color = Color.White)
        } else if (loading) StreamLoading(s.fileId, s.size, Modifier.fillMaxSize(), tgHint)
        // feedback: the jump on its side, "2×" at the top while held
        skip?.let { (fwd, secs) ->
            Box(Modifier.fillMaxHeight().fillMaxWidth(0.4f).align(if (fwd) Alignment.CenterEnd else Alignment.CenterStart)
                .background(Color.White.copy(alpha = 0.12f), if (fwd) androidx.compose.foundation.shape.RoundedCornerShape(topStartPercent = 50, bottomStartPercent = 50) else androidx.compose.foundation.shape.RoundedCornerShape(topEndPercent = 50, bottomEndPercent = 50)),
                contentAlignment = Alignment.Center) {
                Text(if (fwd) "▶▶  $secs s" else "$secs s  ◀◀", color = Color.White, style = androidx.compose.material3.MaterialTheme.typography.titleMedium)
            }
        }
        if (fast) Box(Modifier.align(Alignment.TopCenter).padding(top = 16.dp).background(Color.Black.copy(alpha = 0.55f), androidx.compose.foundation.shape.RoundedCornerShape(50)).padding(horizontal = 14.dp, vertical = 6.dp)) {
            Text("2×  ▶▶", color = Color.White, style = androidx.compose.material3.MaterialTheme.typography.labelLarge)
        }
        // the others who watch this video right now: their face at their place (shared folders)
        if (s.web == null) {
            var vpos by remember { androidx.compose.runtime.mutableLongStateOf(0L) }
            var vdur by remember { androidx.compose.runtime.mutableLongStateOf(0L) }
            var vplay by remember { mutableStateOf(false) }
            LaunchedEffect(player) { while (true) { vpos = player.currentPosition; vdur = player.duration.coerceAtLeast(0L); vplay = player.isPlaying; kotlinx.coroutines.delay(1000) } }
            PlayMarkers(s.fileId, vpos, vdur, vplay, Modifier.align(Alignment.BottomCenter).padding(start = 12.dp, end = 12.dp, bottom = 64.dp), light = true)
        }
    }
}

/** Shown while a video/audio has not started yet: turning ring with the share already loaded, speed and a rough time until the start. */
@Composable
fun StreamLoading(fileId: Int, size: Long, modifier: Modifier = Modifier, tgHint: Boolean = false) {
    val ctx = LocalContext.current
    var downloaded by remember { androidx.compose.runtime.mutableLongStateOf(0L) }
    var prefix by remember { androidx.compose.runtime.mutableLongStateOf(0L) }
    var speed by remember { androidx.compose.runtime.mutableFloatStateOf(0f) }
    var stalled by remember { mutableStateOf(false) }
    LaunchedEffect(fileId) {
        var last = -1L; var lastT = System.nanoTime(); var lastMove = System.nanoTime()
        while (true) {
            val local = TdClient.call(req("@type" to "getFile", "file_id" to fileId)).d("local")
            val d = local?.i("downloaded_size") ?: 0L
            prefix = local?.i("downloaded_prefix_size") ?: 0L
            val now = System.nanoTime()
            if (last >= 0) { val inst = (d - last) / ((now - lastT) / 1e9f); speed = if (speed == 0f) inst else speed * 0.6f + inst * 0.4f }
            if (d != last) lastMove = now
            stalled = (now - lastMove) / 1e9 > 8
            downloaded = d; last = d; lastT = now
            kotlinx.coroutines.delay(500)
        }
    }
    // The player needs only the first few MB (not the whole file) before it can start.
    val need = minOf(size, 5L * 1024 * 1024)
    val frac = if (need > 0) (prefix.toFloat() / need).coerceIn(0f, 1f) else 0f
    val ready = prefix >= need
    val secs = if (speed > 20_000f && !ready) Math.ceil(((need - prefix) / speed).toDouble()).toInt() else null
    val spin by androidx.compose.animation.core.rememberInfiniteTransition(label = "sl").animateFloat(0f, 360f,
        androidx.compose.animation.core.infiniteRepeatable(androidx.compose.animation.core.tween(1100, easing = androidx.compose.animation.core.LinearEasing)), label = "spin")
    val sweep by androidx.compose.animation.core.animateFloatAsState(maxOf(frac, 0.08f) * 360f, label = "sweep")
    val mb = { b: Long -> String.format("%.1f", b / 1048576.0) }
    Box(modifier) {
        Box(Modifier.size(72.dp).align(Alignment.Center), contentAlignment = Alignment.Center) {
            androidx.compose.foundation.Canvas(Modifier.fillMaxSize()) {
                drawArc(Color.White.copy(alpha = 0.25f), 0f, 360f, false, style = androidx.compose.ui.graphics.drawscope.Stroke(width = 4.dp.toPx()))
                drawArc(Color.White, spin - 90f, sweep, false, style = androidx.compose.ui.graphics.drawscope.Stroke(width = 4.dp.toPx(), cap = androidx.compose.ui.graphics.StrokeCap.Round))
            }
            Text(if (ready) "…" else secs?.toString() ?: "", color = Color.White, style = androidx.compose.material3.MaterialTheme.typography.headlineMedium)
        }
        androidx.compose.foundation.layout.Column(Modifier.align(Alignment.Center).offset(y = 74.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(if (ready) tr("Gleich geht’s los …") else if (stalled) tr("Schwache Verbindung – Telegram liefert gerade kaum Daten.") + (if (tgHint) tr("\nTipp: Tippe oben auf den Papierflieger, um die Datei direkt in der Telegram-App zu öffnen.") else "") else if (secs != null) tr("Startet in ca. {0} s", secs) else if (prefix > 0) tr("Lade Anfang … {0} von {1} MB", mb(prefix), mb(need)) else tr("Verbinde mit Telegram …"), color = Color.White, style = androidx.compose.material3.MaterialTheme.typography.bodyLarge, textAlign = androidx.compose.ui.text.style.TextAlign.Center, modifier = Modifier.widthIn(max = 300.dp))
        if (!ready && !stalled && secs != null) Text(tr("{0} von {1} MB", mb(prefix), mb(need)), color = Color.White.copy(alpha = 0.75f), style = androidx.compose.material3.MaterialTheme.typography.bodySmall)
        if (speed > 20_000f) Text("${android.text.format.Formatter.formatFileSize(ctx, speed.toLong())}/s", color = Color.White.copy(alpha = 0.75f), style = androidx.compose.material3.MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
fun PlayerOverlay(s: StreamRef, onClose: () -> Unit) {
    androidx.activity.compose.BackHandler(onBack = onClose)
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        if (s.isVideo) StreamPlayer(s, Modifier.fillMaxSize())
        else AudioCard(s, Modifier.align(Alignment.Center).padding(16.dp))
        Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClose) { Icon(Icons.Filled.Close, tr("Schließen"), tint = Color.White) }
            Text(s.title, color = Color.White, maxLines = 1)
        }
    }
}


// ======================= Audio player in the OKTAVS style =======================
// Dark card, waveform of thin rounded bars (grey, the played part orange with a soft gradient), skip ±10 s, round orange play button.
// [collapse] 0…1: while the page scrolls, the card gets flatter (waveform 72 → 34 dp) and the title line fades out.

private val OkInk = Color(0xFF15130F)
private val OkPaper = Color(0xFFF4F0E8)
private val OkGrey = Color(0xFF8E8676)
private val OkTime = Color(0xFFCFC8BA)
private val OkAccent = Color(0xFFFF4C1F)

@OptIn(UnstableApi::class)
@Composable
fun AudioCard(s: StreamRef, modifier: Modifier = Modifier, collapse: Float = 0f, autoplay: Boolean = true, onClose: (() -> Unit)? = null, onPrev: (() -> Unit)? = null, onNext: (() -> Unit)? = null, backdrop: (androidx.compose.ui.graphics.drawscope.DrawScope.(androidx.compose.ui.geometry.Offset) -> Unit)? = null) {
    val ctx = LocalContext.current
    // the one shared player lives in PlaybackService (lock screen, notification, Android Auto); this card shows and steers it
    LaunchedEffect(Unit) { AudioCtl.connect(ctx.applicationContext) }
    val player = AudioCtl.controller
    LaunchedEffect(s.fileId, player != null) {
        // a piece that is loaded and paused (e.g. stopped when you left the car) stays paused when the app opens – it only goes on when you press play
        val already = player?.currentMediaItem?.mediaId == AudioIds.of(s)
        if (player != null && autoplay && (!already || System.currentTimeMillis() - Repo.playRequestAt < 5_000)) AudioCtl.play(s, Repo.audioList.takeIf { l -> l.any { it.fileId == s.fileId } } ?: emptyList())
    }
    // one sound at a time: a video (or other sound) that starts pauses the music
    val claim = Repo.soundClaim
    LaunchedEffect(claim) { val p = player ?: return@LaunchedEffect; if (claim.first > 0 && claim.second != s.fileId && AudioIds.parse(p.currentMediaItem?.mediaId)?.fileId != claim.second && p.isPlaying) p.pause() }
    var pos by remember { androidx.compose.runtime.mutableLongStateOf(0L) }
    var dur by remember { androidx.compose.runtime.mutableLongStateOf(0L) }
    var playing by remember { mutableStateOf(false) }
    var hasPrev by remember { mutableStateOf(false) }
    var hasNext by remember { mutableStateOf(false) }
    var speed by remember { mutableStateOf(1f) }
    var scrub by remember { mutableStateOf<Float?>(null) }
    LaunchedEffect(player) {
        val p = player ?: return@LaunchedEffect
        while (true) {
            pos = p.currentPosition; dur = p.duration.coerceAtLeast(0L); playing = p.isPlaying || (p.playWhenReady && p.playbackState == androidx.media3.common.Player.STATE_BUFFERING)
            hasPrev = p.hasPreviousMediaItem(); hasNext = p.hasNextMediaItem(); speed = p.playbackParameters.speed
            kotlinx.coroutines.delay(100)
        }
    }
    // podcasts (over 4 minutes) play at the speed chosen last time, music at normal speed
    val podcast = dur > 240_000L
    LaunchedEffect(podcast, player, s.fileId) { val p = player ?: return@LaunchedEffect; if (dur > 0) p.setPlaybackSpeed(if (podcast) Podcast.speed else 1f) }
    // the waveform: known from before (this or another device), otherwise computed as soon as the file is completely here
    val wrev = Waves.rev
    val peaks by androidx.compose.runtime.produceState<FloatArray?>(null, s.fileId, wrev) {
        value = Waves.forFile(s.fileId)
        while (value == null) {
            val l = TdClient.call(req("@type" to "getFile", "file_id" to s.fileId)).d("local")
            if (l?.b("is_downloading_completed") == true) { value = Waves.ensure(s.fileId, l.s("path") ?: break); break }
            kotlinx.coroutines.delay(2000)
        }
    }
    fun seekTo(f: Float) { if (dur > 0) player?.seekTo((f.coerceIn(0f, 1f) * dur).toLong()) }
    val c = collapse.coerceIn(0f, 1f)
    val waveH = (72f - 38f * c).dp
    val frac = scrub ?: if (dur > 0) (pos.toFloat() / dur) else 0f
    val t = { ms: Long -> val sec = (ms / 1000).toInt(); if (sec >= 3600) "%d:%02d:%02d".format(sec / 3600, sec / 60 % 60, sec % 60) else "%d:%02d".format(sec / 60, sec % 60) }
    val cs = androidx.compose.material3.MaterialTheme.colorScheme
    val fg = cs.onSurface; val sub = cs.onSurfaceVariant
    var own by remember { mutableStateOf(androidx.compose.ui.geometry.Offset.Zero) }
    val glass = cs.surfaceContainerHighest
    val dark = androidx.compose.foundation.isSystemInDarkTheme()
    androidx.compose.material3.Surface(modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp), color = if (backdrop != null) androidx.compose.ui.graphics.Color.Transparent else glass.copy(alpha = 0.86f), shadowElevation = 10.dp,
        border = androidx.compose.foundation.BorderStroke(1.dp, cs.outlineVariant.copy(alpha = 0.5f))) {
      Box {
        // frosted glass: the page behind, blurred, under a light tint of the card colour
        if (backdrop != null) Box(Modifier.matchParentSize().onGloballyPositioned { own = it.positionInWindow() }.drawBehind {
            drawRect(glass); backdrop(own)
            // a light (or dark) wash over the glass keeps the player readable on any page
            if (android.os.Build.VERSION.SDK_INT >= 33) drawRect(if (dark) androidx.compose.ui.graphics.Color(0xFF121212).copy(alpha = 0.45f) else androidx.compose.ui.graphics.Color(0xFFFAFAFA).copy(alpha = 0.55f))
            else drawRect(glass.copy(alpha = if (android.os.Build.VERSION.SDK_INT >= 31) 0.62f else 0.9f))
            // light catching the rim of the glass: bright at the top left, fading, a little again at the bottom right
            val r = 16.dp.toPx(); val w = 1.4.dp.toPx()
            drawRoundRect(androidx.compose.ui.graphics.Brush.linearGradient(listOf(androidx.compose.ui.graphics.Color.White.copy(alpha = 0.7f), androidx.compose.ui.graphics.Color.White.copy(alpha = 0.05f), androidx.compose.ui.graphics.Color.White.copy(alpha = 0.35f)),
                start = androidx.compose.ui.geometry.Offset.Zero, end = androidx.compose.ui.geometry.Offset(size.width, size.height)),
                topLeft = androidx.compose.ui.geometry.Offset(w / 2, w / 2), size = androidx.compose.ui.geometry.Size(size.width - w, size.height - w),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(r), style = androidx.compose.ui.graphics.drawscope.Stroke(w))
        })
        Column(Modifier.padding(start = 14.dp, end = 14.dp, top = (14f - 7f * c).dp, bottom = 12.dp)) {
            if (c < 0.98f) Row(Modifier.graphicsLayer { alpha = (1f - c * 1.7f).coerceIn(0f, 1f) }.height((26f * (1f - c)).dp), verticalAlignment = Alignment.CenterVertically) {
                Text(s.title, Modifier.weight(1f), color = fg, style = androidx.compose.material3.MaterialTheme.typography.titleSmall, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                if (onClose != null) Box(Modifier.size(36.dp).clip(androidx.compose.foundation.shape.CircleShape).clickable(onClick = onClose), contentAlignment = Alignment.Center) {
                    Icon(Icons.Filled.Close, tr("Player schließen"), tint = sub, modifier = Modifier.size(16.dp))
                }
            }
            if (s.web == null) PlayMarkers(s.fileId, pos, dur, playing)          // the others in a shared folder who listen to it right now
            val shape = remember(peaks) { peaks }
            androidx.compose.foundation.Canvas(Modifier.fillMaxWidth().height(waveH)
                .pointerInput(dur) { detectTapGestures { o -> seekTo(o.x / size.width) } }
) {
                val bw = 2.2.dp.toPx(); val gap = 0.6.dp.toPx()
                val nb = (size.width / bw).toInt().coerceAtLeast(8)
                val path = androidx.compose.ui.graphics.Path()
                val pk = shape
                for (i in 0 until nb) {
                    var v = 0.08f
                    if (pk != null && pk.isNotEmpty()) { val a0 = i * pk.size / nb; val a1 = maxOf(a0 + 1, (i + 1) * pk.size / nb); v = 0f; for (j in a0 until minOf(a1, pk.size)) if (pk[j] > v) v = pk[j] }
                    val h = maxOf(bw, v * size.height)
                    val x = i * bw; val y = (size.height - h) / 2f
                    path.addRoundRect(androidx.compose.ui.geometry.RoundRect(x, y, x + bw - gap, y + h, androidx.compose.ui.geometry.CornerRadius((bw - gap) / 2f)))
                }
                drawPath(path, sub.copy(alpha = 0.35f))
                val px = frac.coerceIn(0f, 1f) * size.width
                if (px > 0f) clipRect(right = px) {
                    drawPath(path, androidx.compose.ui.graphics.Brush.horizontalGradient(listOf(cs.primary, cs.tertiary), 0f, size.width))
                }
            }
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(t(if (scrub != null) (scrub!! * dur).toLong() else pos), Modifier.weight(1f), color = sub, style = androidx.compose.material3.MaterialTheme.typography.labelMedium)
                val long = dur > 240_000L || (!hasPrev && !hasNext)
                if (long) Box(Modifier.size(40.dp).clip(androidx.compose.foundation.shape.CircleShape).clickable { player?.let { it.seekTo((it.currentPosition - 15_000).coerceAtLeast(0)) } }, contentAlignment = Alignment.Center) {
                    Icon(Icons.Filled.Replay, tr("15 Sekunden zurück"), tint = fg, modifier = Modifier.size(26.dp))
                    Text("15", color = fg, fontSize = 8.sp, modifier = Modifier.padding(top = 3.dp))
                } else Box(Modifier.size(40.dp).clip(androidx.compose.foundation.shape.CircleShape).then(if (hasPrev) Modifier.clickable { player?.seekToPreviousMediaItem() } else Modifier), contentAlignment = Alignment.Center) {
                    Icon(Icons.Filled.SkipPrevious, tr("Vorheriges Audio"), tint = if (hasPrev) fg else fg.copy(alpha = 0.3f), modifier = Modifier.size(26.dp))
                }
                Spacer(Modifier.width(8.dp))
                Box(Modifier.size(48.dp).clip(androidx.compose.foundation.shape.CircleShape).background(cs.primary).clickable { player?.let { p -> if (p.isPlaying) p.pause() else { if (p.playbackState == androidx.media3.common.Player.STATE_ENDED) p.seekTo(0); if (p.currentMediaItem == null) AudioCtl.play(s, Repo.audioList) else p.play() } } },
                    contentAlignment = Alignment.Center) {
                    Icon(if (playing) Icons.Filled.Pause else Icons.Filled.PlayArrow, if (playing) tr("Pause") else tr("Abspielen"), tint = cs.onPrimary, modifier = Modifier.size(28.dp))
                }
                Spacer(Modifier.width(8.dp))
                if (long) Box(Modifier.size(40.dp).clip(androidx.compose.foundation.shape.CircleShape).clickable { player?.let { it.seekTo(it.currentPosition + 30_000) } }, contentAlignment = Alignment.Center) {
                    Icon(Icons.Filled.Forward30, tr("30 Sekunden vor"), tint = fg, modifier = Modifier.size(26.dp))
                } else Box(Modifier.size(40.dp).clip(androidx.compose.foundation.shape.CircleShape).then(if (hasNext) Modifier.clickable { player?.seekToNextMediaItem() } else Modifier), contentAlignment = Alignment.Center) {
                    Icon(Icons.Filled.SkipNext, tr("Nächstes Audio"), tint = if (hasNext) fg else fg.copy(alpha = 0.3f), modifier = Modifier.size(26.dp))
                }
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (podcast) Text(Podcast.label(speed), Modifier.padding(end = 8.dp).clip(RoundedCornerShape(50)).background(sub.copy(alpha = 0.14f))
                            .clickable { val n = Podcast.next(speed); Podcast.speed = n; player?.setPlaybackSpeed(n) }.padding(horizontal = 8.dp, vertical = 3.dp),
                            color = fg, style = androidx.compose.material3.MaterialTheme.typography.labelMedium)
                        Text(if (dur > 0) t(dur) else "–:––", color = sub, style = androidx.compose.material3.MaterialTheme.typography.labelMedium, textAlign = androidx.compose.ui.text.style.TextAlign.End)
                    }
                }
            }
        }
      }
    }
}


/** Speed for podcasts (audio over 4 minutes), remembered. */
object Podcast {
    private val steps = listOf(1f, 1.25f, 1.5f, 1.75f, 2f, 0.75f)
    private val prefs get() = Repo.app.getSharedPreferences("telefiles", android.content.Context.MODE_PRIVATE)
    var speed: Float
        get() = runCatching { prefs.getFloat("podcast_speed", 1f) }.getOrDefault(1f)
        set(v) { runCatching { prefs.edit().putFloat("podcast_speed", v).apply() } }
    fun next(cur: Float): Float = steps[(steps.indexOfFirst { Math.abs(it - cur) < 0.01f } + 1).mod(steps.size)]
    fun label(v: Float): String = (if (v % 1f == 0f) v.toInt().toString() else v.toString().replace('.', ',')) + "×"
}

/** Full screen with a video wider than tall: the screen turns sideways (whichever side the phone is held). Leaving full screen
 *  turns it back upright at once, even while the phone is still held sideways – it stays upright until you turn the phone back,
 *  then the phone decides again as usual. A tall video never turns anything. */
@Composable
fun VideoRotation(full: Boolean, wide: Boolean?) {
    val act = LocalContext.current as? android.app.Activity ?: return
    val watcher = remember { arrayOfNulls<android.view.OrientationEventListener>(1) }
    var turned by remember { mutableStateOf(false) }
    LaunchedEffect(full, wide) {
        watcher[0]?.disable(); watcher[0] = null
        if (full && wide == true) {
            act.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE; turned = true
        } else if (turned) {
            turned = false
            act.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            // hand the screen back to the phone once it is held upright again
            val w = object : android.view.OrientationEventListener(act) {
                override fun onOrientationChanged(o: Int) {
                    if (o == ORIENTATION_UNKNOWN) return
                    if (o < 25 || o > 335) { act.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED; disable(); watcher[0] = null }
                }
            }
            if (w.canDetectOrientation()) { watcher[0] = w; w.enable() } else act.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }
    DisposableEffect(Unit) { onDispose { watcher[0]?.disable() } }
}

/** The video at the top of the page: plays right there; full screen and back with one button (the same player, nothing restarts). */
@Composable
fun VideoDock(s: StreamRef, full: Boolean, onFull: (Boolean) -> Unit, onClose: () -> Unit) {
    androidx.activity.compose.BackHandler(enabled = full) { onFull(false) }
    Box(Modifier.fillMaxSize()) {
        StreamPlayer(s, Modifier.fillMaxSize(), autoplay = true)
        Row(Modifier.align(Alignment.TopEnd).then(if (full) Modifier.statusBarsPadding() else Modifier).padding(6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf((if (full) Icons.Filled.FullscreenExit else Icons.Filled.Fullscreen) to (if (full) tr("Vollbild verlassen") else tr("Vollbild")), Icons.Filled.Close to tr("Schließen")).forEach { (ic, label) ->
                Box(Modifier.size(34.dp).clip(androidx.compose.foundation.shape.CircleShape).background(Color.Black.copy(alpha = 0.5f))
                    .clickable { if (ic == Icons.Filled.Close) onClose() else onFull(!full) }, contentAlignment = Alignment.Center) {
                    Icon(ic, label, Modifier.size(20.dp), tint = Color.White)
                }
            }
        }
    }
}
